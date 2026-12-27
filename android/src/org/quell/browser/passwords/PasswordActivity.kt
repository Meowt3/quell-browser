package org.quell.browser.passwords

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import java.util.concurrent.Executors

/** Separate, non-exported screen. No secrets in intents, saved state or the clipboard. */
class PasswordActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var rows = emptyList<Login>()
    private var dialog: AlertDialog? = null
    private var pending = 0
    private var transfer: Uri? = null
    private var operation = 0
    private var expires = 0L
    @Volatile private var generation = 0
    private val transferStream = java.util.concurrent.atomic.AtomicReference<java.io.OutputStream?>()
    private val vault by lazy { Vault(applicationContext) }
    private val lock = Runnable { clear(); finish() }
    private val padding get() = (16 * resources.displayMetrics.density).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setBackgroundDrawableResource(android.R.color.black)
        if (state != null) { finish(); return }
        authenticate()
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun clear() {
        generation++
        transferStream.getAndSet(null)?.let { stream ->
            Thread { try { stream.close() } catch (_: java.io.IOException) { } }.start()
        }
        expires = 0
        handler.removeCallbacks(lock)
        dialog?.dismiss()
        dialog = null
        rows = emptyList()
        setContentView(View(this))
    }

    override fun onPause() {
        clear()
        if (pending == 0) finish()
        super.onPause()
    }

    @Suppress("DEPRECATION")
    private fun authenticate() {
        val km = getSystemService(KeyguardManager::class.java)
        val prompt = if (km.isDeviceSecure) km.createConfirmDeviceCredentialIntent(
            "Пароли Quell", if (operation == EXPORT) "Подтвердите экспорт незашифрованного CSV" else "Подтвердите доступ"
        ) else null
        if (prompt == null) {
            message("Для доступа к паролям настройте блокировку экрана")
            finish()
        } else launch(prompt, AUTH)
    }

    private fun launch(intent: Intent, code: Int) {
        pending = code
        try { startActivityForResult(intent, code) }
        catch (_: Exception) {
            pending = 0
            message("Системное окно недоступно")
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (pending != requestCode || isFinishing) return
        pending = 0
        if (resultCode != RESULT_OK) { finish(); return }
        if (requestCode != AUTH) {
            val uri = data?.data
            if (uri?.scheme != "content" || uri.authority.isNullOrEmpty() || uri.userInfo != null) {
                message("Выберите документ в системном проводнике")
                finish()
                return
            }
            transfer = uri
            operation = requestCode
            authenticate()
            return
        }
        expires = SystemClock.elapsedRealtime() + 90_000
        handler.postDelayed(lock, 90_000)
        val uri = transfer
        val op = operation
        transfer = null
        operation = 0
        work("Не удалось открыть хранилище. Проверьте блокировку экрана.", { vault.read() }) {
            rows = it
            render()
            if (uri != null && op == IMPORT) importCsv(uri)
            if (uri != null && op == EXPORT) exportCsv(uri)
        }
    }

    private fun unlocked() = !isFinishing && !isDestroyed && SystemClock.elapsedRealtime() < expires

    private fun <T> work(error: String, run: () -> T, done: (T) -> Unit) {
        val ticket = generation
        setContentView(ProgressBar(this))
        io.execute {
            val result = runCatching { run() }
            handler.post {
                if (ticket != generation || !unlocked()) return@post
                result.fold(done) { message(error); finish() }
            }
        }
    }

    private fun save(next: List<Login>) {
        if (!unlocked()) return
        work("Не удалось сохранить пароли", { vault.write(next) }) {
            rows = next
            render()
        }
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(padding, padding, padding, padding)
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        isSaveFromParentEnabled = false
        filterTouchesWhenObscured = true
    }

    private fun action(title: String, click: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        filterTouchesWhenObscured = true
        setOnClickListener { if (unlocked()) click() }
    }

    private fun render() {
        val root = column()
        root.setBackgroundColor(Color.rgb(20, 23, 30))
        root.addView(TextView(this).apply {
            text = "Пароли · ${rows.size}"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0,padding,0,padding)
        })
        root.addView(action("＋  Добавить пароль") { edit(null) })
        val bar = LinearLayout(this)
        bar.addView(action("Импорт CSV") { pick(false) }, LinearLayout.LayoutParams(0,-2,1f))
        bar.addView(action("Экспорт CSV") { warnExport() }.apply { isEnabled = rows.isNotEmpty() },
            LinearLayout.LayoutParams(0,-2,1f))
        root.addView(bar)
        val search = field("Поиск по сайту или логину", "")
        root.addView(search)
        val list = ListView(this).apply { filterTouchesWhenObscured = true }
        val adapter = object : ArrayAdapter<Login>(this, android.R.layout.simple_list_item_2) {
            override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
                val v = convert ?: layoutInflater.inflate(android.R.layout.simple_list_item_2, parent, false)
                val entry = getItem(position)!!
                v.findViewById<TextView>(android.R.id.text1).text = entry.origin
                v.findViewById<TextView>(android.R.id.text2).text = entry.user.ifEmpty { "Без логина" }
                return v
            }
        }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, i, _ -> if (unlocked()) edit(adapter.getItem(i)) }
        adapter.addAll(rows.sortedBy { it.origin })
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s.toString()
                adapter.clear()
                adapter.addAll(rows.filter { it.origin.contains(q,true) || it.user.contains(q,true) }.sortedBy { it.origin })
            }
        })
        root.addView(list, LinearLayout.LayoutParams(-1,0,1f))
        root.addView(action("Закрыть и заблокировать") { finish() })
        root.isFocusableInTouchMode = true
        root.requestFocus()
        setContentView(root)
    }

    private fun field(label: String, initial: String) = EditText(this).apply {
        hint = label
        isSaveEnabled = false
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        setText(initial)
    }

    private fun secure(builder: AlertDialog.Builder): AlertDialog {
        val d = builder.create()
        d.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            decorView.filterTouchesWhenObscured = true
        }
        dialog = d
        d.show()
        return d
    }

    private fun edit(old: Login?) {
        val body = column()
        val site = field("https://example.org", old?.origin ?: "https://")
        val user = field("Логин", old?.user.orEmpty())
        val pass = field("Пароль", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(old?.password.orEmpty())
            isLongClickable = false
            setTextIsSelectable(false)
        }
        body.addView(site)
        body.addView(user)
        body.addView(pass)
        body.addView(CheckBox(this).apply {
            text = "Показать пароль"
            setOnCheckedChangeListener { _, checked ->
                pass.transformationMethod = if (checked) null else android.text.method.PasswordTransformationMethod.getInstance()
            }
        })
        val builder = AlertDialog.Builder(this).setTitle(if (old == null) "Новый пароль" else "Изменить пароль")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null)
        if (old != null) builder.setNeutralButton("Удалить") { _, _ ->
            secure(AlertDialog.Builder(this).setTitle("Удалить пароль для ${old.origin}?")
                .setNegativeButton("Отмена", null).setPositiveButton("Удалить") { _, _ -> save(rows - old) })
        }
        val d = secure(builder)
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val entry = runCatching { Csv.login(site.text.toString(), user.text.toString(), pass.text.toString()) }
                .getOrNull() ?: return@setOnClickListener message("Проверьте адрес сайта, логин и пароль")
            val rest = rows.filterNot { it === old }
            if (rest.any { it.origin == entry.origin && it.user == entry.user } || rest.size >= 5000) {
                message("Логин уже есть или достигнут лимит в 5000 записей")
            } else {
                d.dismiss()
                save(rest + entry)
            }
        }
    }

    private fun warnExport() {
        secure(AlertDialog.Builder(this).setTitle("Экспорт без шифрования")
            .setMessage("Любой, у кого есть доступ к CSV, увидит пароли. Храните файл в надёжном месте. Не открывайте его в таблицах — поля могут содержать формулы. Удалите файл после переноса.")
            .setNegativeButton("Отмена", null).setPositiveButton("Выбрать файл") { _, _ -> pick(true) })
    }

    private fun pick(export: Boolean) {
        if (!unlocked()) return
        val intent = Intent(if (export) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = if (export) "text/csv" else "*/*"
        if (export) intent.putExtra(Intent.EXTRA_TITLE, "quell-passwords.csv")
        launch(intent, if (export) EXPORT else IMPORT)
    }

    private fun importCsv(uri: Uri) {
        work("Нужен CSV в UTF-8 с url, username, password. До 4 МБ и 5000 записей.", {
            val bytes = requireNotNull(contentResolver.openInputStream(uri)).use { Vault.bounded(it) }
            try { Csv.decode(bytes) } finally { bytes.fill(0) }
        }) { incoming ->
            render()
            val merged = runCatching { Csv.merge(rows, incoming) }.getOrNull()
                ?: return@work message("В хранилище помещается до 5000 записей")
            val count = merged.size - rows.size
            secure(AlertDialog.Builder(this).setTitle("Импорт паролей")
                .setMessage("Новых записей — $count. Совпадений по сайту и логину — ${incoming.size - count}. Существующие пароли сохранятся.")
                .setNegativeButton("Отмена", null).setPositiveButton("Добавить") { _, _ -> if (count > 0) save(merged) })
        }
    }

    private fun exportCsv(uri: Uri) {
        val snapshot = rows
        val deadline = expires
        val token = generation
        fun checkActive() = check(token == generation && SystemClock.elapsedRealtime() < deadline)
        work("Экспорт прерван. Удалите неполный CSV.", {
            val bytes = Csv.encode(snapshot).toByteArray()
            try {
                checkActive()
                requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { stream ->
                    transferStream.set(stream)
                    var pos = 0
                    while (pos < bytes.size) {
                        checkActive()
                        val size = minOf(8192, bytes.size - pos)
                        stream.write(bytes, pos, size)
                        pos += size
                    }
                    checkActive()
                }
            } finally {
                transferStream.set(null)
                bytes.fill(0)
            }
        }) { message("Пароли экспортированы без шифрования"); render() }
    }

    companion object {
        private const val AUTH = 51
        private const val IMPORT = 52
        private const val EXPORT = 53
        private val io = Executors.newSingleThreadExecutor()
    }
}
