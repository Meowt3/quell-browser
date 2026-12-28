package org.quell.browser.gecko

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clean native GeckoSession.PromptDelegate for web alert/confirm/prompt,
 * <select> dropdowns, <input type="file">, HTTP Auth, beforeunload, and repost confirmation.
 */
internal class QuellPromptDelegate(
    private val activity: Activity,
    private val isPrivateTab: (GeckoSession) -> Boolean,
    private val isAttached: (GeckoSession) -> Boolean,
    private val trackDialog: (AlertDialog, () -> Unit) -> Unit,
    private val onPickFiles: (
        mimeTypes: Array<String>,
        multiple: Boolean,
        isPrivate: Boolean,
        onResult: (Array<Uri>?) -> Unit
    ) -> Unit
) : GeckoSession.PromptDelegate {

    private fun showSecure(
        prompt: GeckoSession.PromptDelegate.BasePrompt,
        dialog: AlertDialog,
        isPrivate: Boolean,
        onDismiss: () -> Unit
    ) {
        if (prompt.isComplete) {
            onDismiss()
            return
        }
        prompt.setDelegate(object : GeckoSession.PromptDelegate.PromptInstanceDelegate {
            override fun onPromptDismiss(prompt: GeckoSession.PromptDelegate.BasePrompt) {
                activity.runOnUiThread {
                    if (!activity.isDestroyed && dialog.isShowing) {
                        try { dialog.dismiss() } catch (_: Exception) {}
                    }
                }
            }
        })
        if (isPrivate) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        trackDialog(dialog) {
            prompt.setDelegate(null)
            if (!prompt.isComplete) onDismiss()
        }
        dialog.show()
        dialog.window?.decorView?.filterTouchesWhenObscured = true
    }

    override fun onAlertPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.AlertPrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (!isAttached(session)) return GeckoResult.fromValue(prompt.dismiss())
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val done = AtomicBoolean(false)
        val finish = { if (done.compareAndSet(false, true)) result.complete(prompt.dismiss()) }
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !isAttached(session)) return@runOnUiThread finish()
            val dlg = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(GeckoHost.stripControlsAndBidi(prompt.title.orEmpty().ifBlank { "Сообщение" }, 80))
                .setMessage(GeckoHost.stripControlsAndBidi(prompt.message.orEmpty(), 1200))
                .setPositiveButton("ОК") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .create()
            showSecure(prompt, dlg, isPrivateTab(session)) { finish() }
        }
        return result
    }

    override fun onButtonPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.ButtonPrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (!isAttached(session)) return GeckoResult.fromValue(prompt.dismiss())
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val done = AtomicBoolean(false)
        fun complete(resp: () -> GeckoSession.PromptDelegate.PromptResponse) {
            if (done.compareAndSet(false, true)) result.complete(resp())
        }
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !isAttached(session)) return@runOnUiThread complete { prompt.dismiss() }
            val dlg = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(GeckoHost.stripControlsAndBidi(prompt.title.orEmpty().ifBlank { "Подтверждение" }, 80))
                .setMessage(GeckoHost.stripControlsAndBidi(prompt.message.orEmpty(), 1200))
                .setPositiveButton("ОК") { _, _ -> complete { prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE) } }
                .setNegativeButton("Отмена") { _, _ -> complete { prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE) } }
                .create()
            showSecure(prompt, dlg, isPrivateTab(session)) { complete { prompt.dismiss() } }
        }
        return result
    }

    override fun onTextPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.TextPrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (!isAttached(session)) return GeckoResult.fromValue(prompt.dismiss())
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val done = AtomicBoolean(false)
        fun complete(resp: () -> GeckoSession.PromptDelegate.PromptResponse) {
            if (done.compareAndSet(false, true)) result.complete(resp())
        }
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !isAttached(session)) return@runOnUiThread complete { prompt.dismiss() }
            val isPrivate = isPrivateTab(session)
            val input = EditText(activity).apply {
                setText(prompt.defaultValue.orEmpty())
                isSaveEnabled = false
                if (isPrivate) {
                    importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
                    imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                }
            }
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 24, 48, 8)
                addView(input)
            }
            val dlg = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(GeckoHost.stripControlsAndBidi(prompt.title.orEmpty().ifBlank { "Введите значение" }, 80))
                .setMessage(GeckoHost.stripControlsAndBidi(prompt.message.orEmpty(), 600))
                .setView(wrap)
                .setPositiveButton("ОК") { _, _ -> complete { prompt.confirm(input.text.toString()) } }
                .setNegativeButton("Отмена") { _, _ -> complete { prompt.dismiss() } }
                .create()
            showSecure(prompt, dlg, isPrivate) { complete { prompt.dismiss() } }
        }
        return result
    }

    override fun onChoicePrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.ChoicePrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (!isAttached(session)) return GeckoResult.fromValue(prompt.dismiss())
        val flat = ArrayList<GeckoSession.PromptDelegate.ChoicePrompt.Choice>()
        val labels = ArrayList<String>()
        fun collect(items: Array<out GeckoSession.PromptDelegate.ChoicePrompt.Choice>?, indent: String) {
            if (items == null) return
            for (c in items) {
                if (c.separator) continue
                if (!c.items.isNullOrEmpty()) {
                    collect(c.items, "$indent  ")
                } else {
                    flat.add(c)
                    labels.add(indent + GeckoHost.stripControlsAndBidi(c.label.orEmpty(), 120))
                }
            }
        }
        collect(prompt.choices, "")
        if (flat.isEmpty()) return GeckoResult.fromValue(prompt.dismiss())
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val done = AtomicBoolean(false)
        fun complete(resp: () -> GeckoSession.PromptDelegate.PromptResponse) {
            if (done.compareAndSet(false, true)) result.complete(resp())
        }
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !isAttached(session)) return@runOnUiThread complete { prompt.dismiss() }
            val title = GeckoHost.stripControlsAndBidi(prompt.title.orEmpty().ifBlank { prompt.message.orEmpty().ifBlank { "Выберите" } }, 80)
            val builder = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title)
            if (prompt.type == GeckoSession.PromptDelegate.ChoicePrompt.Type.MULTIPLE) {
                val checked = BooleanArray(flat.size) { flat[it].selected }
                builder
                    .setMultiChoiceItems(labels.toTypedArray(), checked) { _, which, isChecked ->
                        if (!flat[which].disabled) checked[which] = isChecked
                    }
                    .setPositiveButton("Готово") { _, _ ->
                        val picked = flat.filterIndexed { i, c -> checked[i] && !c.disabled }.toTypedArray()
                        complete { prompt.confirm(picked) }
                    }
                    .setNegativeButton("Отмена") { _, _ -> complete { prompt.dismiss() } }
            } else {
                val selIdx = flat.indexOfFirst { it.selected }
                builder
                    .setSingleChoiceItems(labels.toTypedArray(), selIdx) { dlg, which ->
                        val choice = flat[which]
                        if (!choice.disabled) {
                            dlg.dismiss()
                            complete { prompt.confirm(choice) }
                        }
                    }
                    .setNegativeButton("Отмена") { _, _ -> complete { prompt.dismiss() } }
            }
            val dlg = builder.create()
            showSecure(prompt, dlg, isPrivateTab(session)) { complete { prompt.dismiss() } }
        }
        return result
    }

    override fun onFilePrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.FilePrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (!isAttached(session)) return GeckoResult.fromValue(prompt.dismiss())
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val done = AtomicBoolean(false)
        val multiple = prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
        val mimes = prompt.mimeTypes?.filterNotNull()?.filter { it.isNotBlank() }?.toTypedArray() ?: emptyArray()
        onPickFiles(mimes, multiple, isPrivateTab(session)) { uris ->
            if (!done.compareAndSet(false, true)) return@onPickFiles
            if (uris.isNullOrEmpty() || !isAttached(session)) {
                result.complete(prompt.dismiss())
            } else if (multiple) {
                result.complete(prompt.confirm(activity, uris))
            } else {
                result.complete(prompt.confirm(activity, uris[0]))
            }
        }
        return result
    }

    override fun onBeforeUnloadPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.BeforeUnloadPrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (!isAttached(session)) return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.ALLOW))
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val done = AtomicBoolean(false)
        fun complete(resp: () -> GeckoSession.PromptDelegate.PromptResponse) {
            if (done.compareAndSet(false, true)) result.complete(resp())
        }
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !isAttached(session)) return@runOnUiThread complete { prompt.confirm(AllowOrDeny.ALLOW) }
            val dlg = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Покинуть страницу?")
                .setMessage("Введённые изменения могут быть потеряны.")
                .setPositiveButton("Выйти") { _, _ -> complete { prompt.confirm(AllowOrDeny.ALLOW) } }
                .setNegativeButton("Остаться") { _, _ -> complete { prompt.confirm(AllowOrDeny.DENY) } }
                .create()
            showSecure(prompt, dlg, isPrivateTab(session)) { complete { prompt.confirm(AllowOrDeny.DENY) } }
        }
        return result
    }

    override fun onRepostConfirmPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.RepostConfirmPrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (!isAttached(session)) return GeckoResult.fromValue(prompt.confirm(AllowOrDeny.DENY))
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val done = AtomicBoolean(false)
        fun complete(resp: () -> GeckoSession.PromptDelegate.PromptResponse) {
            if (done.compareAndSet(false, true)) result.complete(resp())
        }
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !isAttached(session)) return@runOnUiThread complete { prompt.confirm(AllowOrDeny.DENY) }
            val dlg = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Повторно отправить форму?")
                .setMessage("Обновление страницы повторно отправит ранее введённые данные.")
                .setPositiveButton("Отправить") { _, _ -> complete { prompt.confirm(AllowOrDeny.ALLOW) } }
                .setNegativeButton("Отмена") { _, _ -> complete { prompt.confirm(AllowOrDeny.DENY) } }
                .create()
            showSecure(prompt, dlg, isPrivateTab(session)) { complete { prompt.confirm(AllowOrDeny.DENY) } }
        }
        return result
    }

    override fun onAuthPrompt(
        session: GeckoSession,
        prompt: GeckoSession.PromptDelegate.AuthPrompt
    ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
        if (!isAttached(session)) return GeckoResult.fromValue(prompt.dismiss())
        val origin = org.quell.browser.passwords.Vault.exactOrigin(prompt.authOptions.uri)
            ?: return GeckoResult.fromValue(prompt.dismiss())
        val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
        val done = AtomicBoolean(false)
        fun complete(resp: () -> GeckoSession.PromptDelegate.PromptResponse) {
            if (done.compareAndSet(false, true)) result.complete(resp())
        }
        val onlyPw = (prompt.authOptions.flags and GeckoSession.PromptDelegate.AuthPrompt.AuthOptions.Flags.ONLY_PASSWORD) != 0
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || !isAttached(session)) return@runOnUiThread complete { prompt.dismiss() }
            val userInput = EditText(activity).apply {
                hint = "Логин"
                setText(prompt.authOptions.username.orEmpty())
                isSingleLine = true
                isSaveEnabled = false
                importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            }
            val passInput = EditText(activity).apply {
                hint = "Пароль"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSingleLine = true
                isSaveEnabled = false
                importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
            }
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 24, 48, 8)
                if (!onlyPw) addView(userInput)
                addView(passInput)
            }
            val dlg = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Авторизация")
                .setMessage(origin)
                .setView(wrap)
                .setPositiveButton("Войти") { _, _ ->
                    val u = userInput.text?.toString().orEmpty()
                    val p = passInput.text?.toString().orEmpty()
                    passInput.text?.clear()
                    complete {
                        if (!isAttached(session)) prompt.dismiss()
                        else if (onlyPw) prompt.confirm(p)
                        else prompt.confirm(u, p)
                    }
                }
                .setNegativeButton("Отмена") { _, _ ->
                    passInput.text?.clear()
                    complete { prompt.dismiss() }
                }
                .create()
            showSecure(prompt, dlg, true) {
                passInput.text?.clear()
                complete { prompt.dismiss() }
            }
        }
        return result
    }
}
