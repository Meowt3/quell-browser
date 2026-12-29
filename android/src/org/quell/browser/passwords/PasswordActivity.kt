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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.*
import org.quell.browser.core.ThemeConfig
import org.quell.browser.ui.ThemePalette
import java.util.concurrent.Executors

/** Separate, non-exported screen. No secrets in intents, saved state or the clipboard. */
open class PasswordActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var rows = emptyList<Login>()
    private var dialog: AlertDialog? = null
    private var pending = 0
    private var transfer: Uri? = null
    private var operation = 0
    private var expires = 0L
    private var autofillToken: String? = null
    private var autofillOrigin: String? = null
    private var saveToken: String? = null
    private var saveOrigin: String? = null
    @Volatile private var generation = 0
    private val transferStream = java.util.concurrent.atomic.AtomicReference<java.io.OutputStream?>()
    private val vault by lazy { Vault(applicationContext) }
    private val lock = Runnable { clear(); finish() }
    private val padding get() = (16 * resources.displayMetrics.density).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (this !is AutofillActivity) window.setBackgroundDrawableResource(android.R.color.black)
        if (state != null) { finish(); return }
        if (this is AutofillActivity) {
            val sToken = intent.getStringExtra(EXTRA_SAVE_TOKEN)
            if (sToken != null) {
                val sOrigin = AutofillBridge.expectSave(sToken)
                if (sOrigin == null) {
                    finish()
                    return
                }
                saveToken = sToken
                saveOrigin = sOrigin
            } else {
                val token = intent.getStringExtra(EXTRA_TOKEN)
                val expected = AutofillBridge.expect(token)
                if (token == null || expected == null) {
                    finish()
                    return
                }
                autofillToken = token
                autofillOrigin = expected.second
            }
        }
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

    override fun onSaveInstanceState(outState: Bundle) {
        // Never persist passwords or UI state into Activity instance state.
    }

    override fun onPause() {
        clear()
        if (pending == 0) finish()
        super.onPause()
    }

    override fun onDestroy() {
        autofillToken?.let { AutofillBridge.cancel(it) }
        saveToken?.let { AutofillBridge.cancelSave(it) }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun authenticate() {
        val km = getSystemService(KeyguardManager::class.java)
        val prompt = if (km.isDeviceSecure) km.createConfirmDeviceCredentialIntent(
            "Пароли Quell",
            when {
                saveOrigin != null -> "Сохранить пароль для $saveOrigin"
                autofillOrigin != null -> "Автозаполнение для ${autofillOrigin}"
                operation == EXPORT -> "Подтвердите экспорт незашифрованного CSV"
                else -> "Подтвердите доступ"
            }
        ) else null
        if (prompt == null) {
            autofillToken?.let { AutofillBridge.cancel(it) }
            saveToken?.let { AutofillBridge.cancelSave(it) }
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
        if (resultCode != RESULT_OK) {
            autofillToken?.let { AutofillBridge.cancel(it) }
            saveToken?.let { AutofillBridge.cancelSave(it) }
            finish()
            return
        }
        if (requestCode != AUTH) {
            val uri = data?.data
            if (uri?.scheme != "content" || uri.authority.isNullOrEmpty() || uri.userInfo != null ||
                uri.authority == packageName || uri.authority?.startsWith("$packageName.") == true) {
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
            val sToken = saveToken
            if (sToken != null) {
                commitSavedPassword(sToken, it)
                return@work
            }
            val origin = autofillOrigin
            val token = autofillToken
            if (origin != null && token != null) {
                pickForAutofill(token, origin, it)
                return@work
            }
            render()
            if (uri != null && op == IMPORT) importCsv(uri)
            if (uri != null && op == EXPORT) exportCsv(uri)
        }
    }

    private fun commitSavedPassword(token: String, existing: List<Login>) {
        saveToken = null
        val grant = AutofillBridge.consumeSave(token)
        if (grant == null) {
            message("Запрос на сохранение истёк")
            finish()
            return
        }
        val entry = try {
            Csv.login(grant.origin, grant.user, grant.passwordString())
        } catch (_: Exception) {
            null
        } finally {
            grant.wipe()
        }
        if (entry == null) {
            message("Некорректные данные пароля")
            finish()
            return
        }
        val sameIdx = existing.indexOfFirst { it.origin == entry.origin && it.user == entry.user }
        if (sameIdx >= 0 && existing[sameIdx].password == entry.password) {
            message("Пароль уже сохранён")
            setResult(RESULT_OK)
            finish()
            return
        }
        val next = if (sameIdx >= 0) {
            existing.mapIndexed { idx, row -> if (idx == sameIdx) entry else row }
        } else {
            if (existing.size >= 5000) {
                message("Достигнут лимит в 5000 записей")
                finish()
                return
            }
            existing + entry
        }
        val msg = if (sameIdx >= 0) "Пароль обновлён" else "Пароль сохранён"
        work("Не удалось сохранить пароль", { vault.write(next) }) {
            rows = next
            message(msg)
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun pickForAutofill(token: String, origin: String, all: List<Login>) {
        val matches = all.filter { it.origin == origin }
        if (matches.isEmpty()) {
            AutofillBridge.cancel(token)
            message("Для этого сайта нет сохранённых паролей")
            finish()
            return
        }
        if (matches.size == 1) {
            finishAutofill(token, matches[0])
            return
        }
        val pal = ThemePalette.from(ThemeConfig(theme = intent.getStringExtra(AutofillActivity.EXTRA_THEME) ?: "dark"))
        val backdrop = FrameLayout(this).apply {
            setOnClickListener { finish() }
            filterTouchesWhenObscured = true
        }
        applySystemInsets(backdrop)
        val dim = View(this).apply {
            setBackgroundColor(0x7A000000)
            alpha = 0f
        }
        // Keep the browser visible until the authenticated chooser is ready.
        // Draw the dim layer behind the padded content area as well.
        val container = FrameLayout(this)
        container.addView(dim, FrameLayout.LayoutParams(-1, -1))
        container.addView(backdrop, FrameLayout.LayoutParams(-1, -1))
        val root = column().apply {
            isClickable = true
            alpha = 0f
            translationY = dp(24).toFloat()
            setPadding(padding, dp(10), padding, padding)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(pal.sheetBase)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), pal.divider)
            }
        }
        root.addView(View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(pal.dividerStrong)
                cornerRadius = dp(2).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(36), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val title = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        title.addView(TextView(this).apply {
            text = "Выберите аккаунт"
            textSize = 19f
            paint.isFakeBoldText = true
            setTextColor(pal.textPrimary)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        title.addView(TextView(this).apply {
            text = "×"
            contentDescription = "Отмена"
            gravity = Gravity.CENTER
            textSize = 22f
            setTextColor(pal.textMuted)
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(title)
        root.addView(TextView(this).apply {
            text = origin
            textSize = 13.5f
            setTextColor(pal.textMuted)
            setPadding(0, 0, 0, dp(14))
        })
        val list = ListView(this).apply {
            divider = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(8)
            filterTouchesWhenObscured = true
        }
        list.adapter = object : ArrayAdapter<Login>(this, android.R.layout.simple_list_item_1, matches) {
            override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
                val tv = (convert as? TextView) ?: TextView(this@PasswordActivity).apply {
                    textSize = 15.5f
                    setTextColor(pal.textPrimary)
                    setPadding(dp(16), dp(14), dp(16), dp(14))
                    minimumHeight = dp(48)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(pal.cardBase)
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), pal.divider)
                    }
                }
                tv.text = getItem(position)!!.user.ifEmpty { "Без логина" }
                return tv
            }
        }
        list.setOnItemClickListener { _, _, i, _ ->
            if (unlocked()) finishAutofill(token, matches[i])
        }
        val height = minOf(dp(60) * minOf(matches.size, 5), resources.displayMetrics.heightPixels / 2)
        root.addView(list, LinearLayout.LayoutParams(-1, height, 1f))
        backdrop.addView(root, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(container)
        backdrop.requestApplyInsets()
        val easing = DecelerateInterpolator()
        dim.animate().alpha(1f).setInterpolator(easing).setDuration(220L).start()
        root.animate().alpha(1f).translationY(0f).setInterpolator(easing).setDuration(220L).start()
    }

    private fun finishAutofill(token: String, chosen: Login) {
        if (AutofillBridge.fulfill(token, chosen.user, chosen.password)) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_TOKEN, token))
        } else {
            message("Время запроса истекло")
        }
        autofillToken = null
        autofillOrigin = null
        finish()
    }

    private fun unlocked() = !isFinishing && !isDestroyed && SystemClock.elapsedRealtime() < expires

    private fun <T> work(
        error: String,
        run: () -> T,
        executor: java.util.concurrent.ExecutorService = io,
        closeOnError: Boolean = true,
        done: (T) -> Unit
    ) {
        val ticket = generation
        if (this !is AutofillActivity) setContentView(ProgressBar(this))
        executor.execute {
            val result = runCatching { run() }
            handler.post {
                if (ticket != generation || !unlocked()) return@post
                result.fold(done) { err ->
                    val msg = when (err) {
                        is android.security.keystore.KeyPermanentlyInvalidatedException ->
                            "Ключ шифрования устарел после смены блокировки экрана"
                        is CsvFormatException -> err.message ?: error
                        else -> error
                    }
                    message(msg)
                    if (closeOnError) finish() else render()
                }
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

    private fun applySystemInsets(view: View) {
        val base = padding
        view.setPadding(base, base, base, base)
        view.setOnApplyWindowInsetsListener { v, insets ->
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() or
                        android.view.WindowInsets.Type.displayCutout() or
                        android.view.WindowInsets.Type.ime()
                )
                v.setPadding(base + bars.left, base + bars.top, base + bars.right, base + bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    base + insets.systemWindowInsetLeft,
                    base + insets.systemWindowInsetTop,
                    base + insets.systemWindowInsetRight,
                    base + insets.systemWindowInsetBottom
                )
            }
            insets
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                v.requestApplyInsets()
            }
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun action(title: String, primary: Boolean = false, click: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        textSize = 14.5f
        setTextColor(if (primary) 0xFF0C0D10.toInt() else 0xFFEEF0F4.toInt())
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(if (primary) Color.WHITE else 0xFF23262E.toInt())
            cornerRadius = dp(16).toFloat()
            if (!primary) setStroke(dp(1), 0x24FFFFFF)
        }
        minimumHeight = dp(46)
        stateListAnimator = null
        filterTouchesWhenObscured = true
        setOnClickListener { if (unlocked()) click() }
    }

    private fun render() {
        val root = column()
        root.setBackgroundColor(0xFF141518.toInt())
        applySystemInsets(root)
        root.addView(TextView(this).apply {
            text = "Пароли · ${rows.size}"
            textSize = 23f
            paint.isFakeBoldText = true
            setTextColor(0xFFEEF0F4.toInt())
            setPadding(0, dp(4), 0, dp(14))
        })
        root.addView(action("＋  Добавить пароль", primary = true) { edit(null) }.apply { minimumHeight = dp(48) },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        val bar = LinearLayout(this)
        bar.addView(action("Импорт CSV") { pick(false) }.apply { minimumHeight = dp(48) },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        bar.addView(action("Экспорт CSV") { warnExport() }.apply {
            minimumHeight = dp(48)
            isEnabled = rows.isNotEmpty()
            alpha = if (rows.isNotEmpty()) 1f else 0.45f
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        root.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        val search = field("Поиск по сайту или логину", "").apply {
            textSize = 15f
            minimumHeight = dp(48)
            setTextColor(0xFFEEF0F4.toInt())
            setHintTextColor(0xFF9397A3.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF1E2026.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0x24FFFFFF)
            }
        }
        root.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        val list = ListView(this).apply {
            divider = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(8)
            filterTouchesWhenObscured = true
        }
        val adapter = object : ArrayAdapter<Login>(this, android.R.layout.simple_list_item_2) {
            override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
                val card = (convert as? LinearLayout) ?: LinearLayout(this@PasswordActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(0xFF1E2026.toInt())
                        cornerRadius = dp(16).toFloat()
                        setStroke(dp(1), 0x1EFFFFFF)
                    }
                    addView(TextView(this@PasswordActivity).apply {
                        id = android.R.id.text1
                        textSize = 15f
                        setTextColor(0xFFEEF0F4.toInt())
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    addView(TextView(this@PasswordActivity).apply {
                        id = android.R.id.text2
                        textSize = 12.5f
                        setTextColor(0xFF9397A3.toInt())
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, dp(2), 0, 0)
                    })
                }
                val entry = getItem(position)!!
                card.findViewById<TextView>(android.R.id.text1).text = entry.origin
                card.findViewById<TextView>(android.R.id.text2).text = entry.user.ifEmpty { "Без логина" }
                return card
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
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dp(10) })
        root.addView(action("Закрыть и заблокировать") { finish() }.apply { minimumHeight = dp(48) })
        root.isFocusableInTouchMode = true
        root.requestFocus()
        setContentView(root)
        root.requestApplyInsets()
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
        dialog?.dismiss()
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

    private fun styleDialogField(et: EditText) = et.apply {
        textSize = 15f
        minimumHeight = dp(48)
        setTextColor(0xFFEEF0F4.toInt())
        setHintTextColor(0xFF9397A3.toInt())
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(0xFF1E2026.toInt())
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), 0x24FFFFFF)
        }
    }

    private fun edit(old: Login?) {
        val body = column().apply { setBackgroundColor(0xFF141518.toInt()) }
        val site = styleDialogField(field("https://example.org", old?.origin ?: "https://"))
        val user = styleDialogField(field("Логин", old?.user.orEmpty()))
        val pass = styleDialogField(object : EditText(this) {
            override fun onTextContextMenuItem(id: Int): Boolean =
                if (id == android.R.id.copy || id == android.R.id.cut) false else super.onTextContextMenuItem(id)
        }.apply {
            hint = "Пароль"
            isSaveEnabled = false
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(old?.password.orEmpty())
            isLongClickable = false
            setTextIsSelectable(false)
            customSelectionActionModeCallback = object : android.view.ActionMode.Callback {
                override fun onCreateActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?) = false
                override fun onPrepareActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?) = false
                override fun onActionItemClicked(mode: android.view.ActionMode?, item: android.view.MenuItem?) = false
                override fun onDestroyActionMode(mode: android.view.ActionMode?) = Unit
            }
        })
        body.addView(site, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        body.addView(user, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        body.addView(pass, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        body.addView(CheckBox(this).apply {
            text = "Показать пароль"
            setTextColor(0xFFEEF0F4.toInt())
            buttonTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                val sel = pass.selectionStart.coerceAtLeast(0)
                pass.transformationMethod = if (checked) null else android.text.method.PasswordTransformationMethod.getInstance()
                pass.setSelection(minOf(sel, pass.text?.length ?: 0))
            }
        })
        if (old != null && old.user.isNotEmpty()) {
            body.addView(action("Скопировать логин") {
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                val clip = android.content.ClipData.newPlainText("Логин", old.user)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = android.os.PersistableBundle().apply {
                        putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                cm?.setPrimaryClip(clip)
                message("Логин скопирован")
            }.apply { minimumHeight = dp(44) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (old == null) "Новый пароль" else "Изменить пароль")
            .setView(ScrollView(this).apply { addView(body) })
            .setNegativeButton("Отмена", null).setPositiveButton("Сохранить", null)
        if (old != null) builder.setNeutralButton("Удалить") { _, _ ->
            secure(AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Удалить пароль для ${old.origin}?")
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
        secure(AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Экспорт без шифрования")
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
        work("Не удалось импортировать CSV (проверьте кодировку UTF-8/UTF-16 и формат).", {
            val bytes = requireNotNull(contentResolver.openInputStream(uri)).use { Vault.bounded(it) }
            try { Csv.decodeImport(bytes) } finally { bytes.fill(0) }
        }, executor = safIo, closeOnError = false) { res ->
            render()
            val incoming = res.logins
            val skipParts = ArrayList<String>()
            if (res.skippedNonHttp > 0) skipParts.add("не HTTP(S): ${res.skippedNonHttp}")
            if (res.skippedEmptyPass > 0) skipParts.add("без пароля: ${res.skippedEmptyPass}")
            if (res.skippedInvalid > 0) {
                val rowsHint = if (res.badRows.isNotEmpty()) " (стр. ${res.badRows.joinToString(", ")})" else ""
                skipParts.add("некорректных строк: ${res.skippedInvalid}$rowsHint")
            }
            val skipNote = if (skipParts.isNotEmpty()) " Пропущено (${skipParts.joinToString(", ")})." else ""
            if (incoming.isEmpty()) {
                return@work message("Подходящих HTTP(S)-паролей не найдено.$skipNote")
            }
            val uniqueIncoming = incoming.distinctBy { it.origin to it.user }
            val merged = runCatching { Csv.merge(rows, uniqueIncoming) }.getOrNull()
                ?: return@work message("В хранилище помещается до 5000 записей")
            val added = merged.size - rows.size
            val existingMatches = uniqueIncoming.size - added
            val fileDups = incoming.size - uniqueIncoming.size
            val dupNote = if (fileDups > 0) " Дубликатов внутри файла — $fileDups." else ""
            secure(AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Импорт паролей")
                .setMessage("Новых записей — $added. Совпадений с хранилищем — $existingMatches.$dupNote$skipNote Существующие пароли сохранятся.")
                .setNegativeButton("Отмена", null).setPositiveButton("Добавить") { _, _ -> if (added > 0) save(merged) })
        }
    }

    private fun exportCsv(uri: Uri) {
        val snapshot = rows
        val deadline = expires
        val token = generation
        fun checkActive() = check(token == generation && SystemClock.elapsedRealtime() < deadline)
        work("Экспорт прерван. Удалите неполный CSV.", {
            val bytes = Csv.encode(snapshot).toByteArray(Charsets.UTF_8)
            var wroteOk = false
            try {
                require(bytes.size <= Csv.MAX_BYTES)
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
                wroteOk = true
            } finally {
                transferStream.set(null)
                bytes.fill(0)
                if (!wroteOk) {
                    try {
                        android.provider.DocumentsContract.deleteDocument(contentResolver, uri)
                    } catch (_: Exception) {
                        // Best-effort cleanup of incomplete plaintext export.
                    }
                }
            }
        }, executor = safIo, closeOnError = false) { message("Пароли экспортированы без шифрования"); render() }
    }

    companion object {
        const val EXTRA_TOKEN = "token"
        const val EXTRA_SAVE_TOKEN = "save_token"
        private const val AUTH = 51
        private const val IMPORT = 52
        private const val EXPORT = 53
        private val io = Executors.newSingleThreadExecutor()
        private val safIo = Executors.newSingleThreadExecutor()
    }
}

/** The picker has a translucent window. The vault manager remains opaque. */
class AutofillActivity : PasswordActivity() {
    companion object { const val EXTRA_THEME = "theme" }
}
