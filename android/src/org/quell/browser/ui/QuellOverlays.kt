package org.quell.browser.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.quell.browser.core.BrowserCore
import org.quell.browser.core.ExtensionRecord
import org.quell.browser.core.PrivacyConfig
import org.quell.browser.core.ShieldState
import org.quell.browser.core.ThemeConfig
import org.quell.browser.gecko.UserExtensionInfo

/**
 * 5-section Panel Overlay (Закладки / История / Расширения / Перевод / Загрузки)
 * and Shield, Privacy & RAM Preset Sheet — strictly driven by Rust SQLite core & ThemePalette.
 */
class QuellOverlays(
    private val context: Context,
    private val rootContainer: FrameLayout,
    private val core: BrowserCore,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onOpenUrl(url: String)
        fun onShieldStateChanged(state: ShieldState, reloadActivePage: Boolean)
        fun onPrivacyChanged(cfg: PrivacyConfig)
        fun onRamPresetSelected(preset: String)
        fun onUpdateFilterLists()
        fun onClearAllBrowserData()
        fun onOpenAppearance()
        fun onBookmarksChanged()
        fun trackDialog(dlg: AlertDialog)
        fun currentHost(): String?
        fun currentUrl(): String?
        fun activeSessionCount(): Int
        fun totalTabCount(): Int
        fun currentPreset(): String
        fun currentTheme(): ThemeConfig
        fun currentPrivacy(): PrivacyConfig
        fun isCoreOpen(): Boolean
        fun onVisibilityChanged(anyVisible: Boolean)
        fun isCurrentTabPrivate(): Boolean = false
        fun listLiveExtensions(): List<UserExtensionInfo> = emptyList()
        fun onInstallExtensionInput(rawInput: String) {}
        fun onPickExtensionFile() {}
        fun onToggleExtension(extId: String, enabled: Boolean) {}
        fun onUninstallExtension(extId: String) {}
        fun onTriggerExtensionAction(extId: String) {}
        fun onOpenExtensionOptions(extId: String) {}
    }

    enum class PanelTab { BOOKMARKS, HISTORY, EXTENSIONS, TRANSLATE, DOWNLOADS }

    private var panelOverlay: FrameLayout? = null
    private var panelCol: LinearLayout? = null
    private var panelTitle: TextView? = null
    private var panelClose: TextView? = null
    private var panelSwitcher: LinearLayout? = null
    private var panelList: LinearLayout? = null
    private val panelTabBtns = HashMap<PanelTab, TextView>()
    private var btnClearAction: TextView? = null
    private var currentPanelTab: PanelTab = PanelTab.BOOKMARKS

    private var shieldOverlay: FrameLayout? = null
    private var shieldCol: LinearLayout? = null
    private var shieldTitle: TextView? = null
    private var shieldClose: TextView? = null
    private var shieldBody: LinearLayout? = null
    private var updatingFilters: Boolean = false
    private var extBusyStatus: String? = null
    private var extInputDraft: String = ""

    private var topInset: Int = 0
    private var bottomInset: Int = 0
    private var leftInset: Int = 0
    private var rightInset: Int = 0

    fun updateInsets(statusTop: Int, navBottom: Int, insetLeft: Int = 0, insetRight: Int = 0) {
        topInset = statusTop
        bottomInset = navBottom
        leftInset = insetLeft
        rightInset = insetRight
        panelCol?.setPadding(leftInset + dp(16), topInset + dp(16), rightInset + dp(16), bottomInset + dp(16))
        shieldCol?.setPadding(leftInset + dp(16), topInset + dp(16), rightInset + dp(16), bottomInset + dp(16))
    }

    fun isAnyVisible(): Boolean =
        panelOverlay?.visibility == View.VISIBLE || shieldOverlay?.visibility == View.VISIBLE

    fun closeAll() {
        panelOverlay?.visibility = View.GONE
        shieldOverlay?.visibility = View.GONE
        callbacks.onVisibilityChanged(false)
    }

    fun refreshThemeIfVisible() {
        if (panelOverlay?.visibility == View.VISIBLE) refreshPanel()
        if (shieldOverlay?.visibility == View.VISIBLE) refreshShieldSheet()
    }

    fun setExtensionBusy(status: String?, clearDraft: Boolean = false) {
        extBusyStatus = status
        if (clearDraft) extInputDraft = ""
        if (panelOverlay?.visibility == View.VISIBLE && currentPanelTab == PanelTab.EXTENSIONS) {
            refreshPanel()
        }
    }

    fun refreshExtensionsIfVisible() {
        if (panelOverlay?.visibility == View.VISIBLE && currentPanelTab == PanelTab.EXTENSIONS) {
            refreshPanel()
        }
    }

    // --- 5-Section Panel ---

    fun openPanel(tab: PanelTab = PanelTab.BOOKMARKS) {
        shieldOverlay?.visibility = View.GONE
        if (panelOverlay == null) buildPanelOverlay()
        currentPanelTab = tab
        refreshPanel()
        panelOverlay?.visibility = View.VISIBLE
        callbacks.onVisibilityChanged(true)
    }

    private fun buildPanelOverlay() {
        val pal = ThemePalette.from(callbacks.currentTheme())
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(pal.sheetFill)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(leftInset + dp(16), topInset + dp(16), rightInset + dp(16), bottomInset + dp(16))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val title = TextView(context).apply {
            text = "Панель"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val clearBtn = TextView(context).apply {
            text = "Очистить"
            contentDescription = "Очистить список"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            setOnClickListener { confirmClearCurrentPanel() }
        }

        val closeBtn = TextView(context).apply {
            text = "×"
            contentDescription = "Закрыть панель"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener {
                overlay.visibility = View.GONE
                callbacks.onVisibilityChanged(isAnyVisible())
            }
        }

        header.addView(title)
        header.addView(clearBtn)
        header.addView(closeBtn)
        col.addView(header)

        // 5-section capsule switcher
        val switcher = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42)
            ).apply { bottomMargin = dp(12) }
        }

        val defs = listOf(
            PanelTab.BOOKMARKS to "Закл.",
            PanelTab.HISTORY to "Истор.",
            PanelTab.EXTENSIONS to "Расш.",
            PanelTab.TRANSLATE to "Перев.",
            PanelTab.DOWNLOADS to "Загр."
        )
        for ((tab, label) in defs) {
            val btn = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener {
                    currentPanelTab = tab
                    refreshPanel()
                }
            }
            panelTabBtns[tab] = btn
            switcher.addView(btn)
        }
        col.addView(switcher)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        col.addView(scroll)

        overlay.addView(col)
        rootContainer.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        panelOverlay = overlay
        panelCol = col
        panelTitle = title
        panelClose = closeBtn
        panelSwitcher = switcher
        panelList = list
        btnClearAction = clearBtn
    }

    private fun confirmClearCurrentPanel() {
        val isHistory = currentPanelTab == PanelTab.HISTORY
        val msg = if (isHistory) {
            "Все записи истории посещений будут удалены."
        } else {
            "Список загрузок в браузере будет очищен (файлы на диске останутся)."
        }
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (isHistory) "Очистить историю?" else "Очистить загрузки?")
            .setMessage(msg)
            .setPositiveButton("Очистить") { _, _ ->
                if (!callbacks.isCoreOpen()) return@setPositiveButton
                if (isHistory) core.clearHistory() else core.clearDownloads()
                refreshPanel()
            }
            .setNegativeButton("Отмена", null)
            .create()
        if (callbacks.isCurrentTabPrivate()) {
            dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        dlg.show()
        callbacks.trackDialog(dlg)
    }

    private fun refreshPanel() {
        val list = panelList ?: return
        val pal = ThemePalette.from(callbacks.currentTheme())
        panelOverlay?.setBackgroundColor(pal.sheetFill)
        panelTitle?.setTextColor(pal.textPrimary)
        panelClose?.setTextColor(pal.textMuted)
        btnClearAction?.setTextColor(pal.textMuted)
        panelSwitcher?.background = GradientDrawable().apply {
            setColor(pal.cardFill)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), pal.dividerStrong)
        }
        for ((tab, btn) in panelTabBtns) {
            styleCapsuleTab(pal, btn, tab == currentPanelTab)
        }
        val historyItems = if (currentPanelTab == PanelTab.HISTORY) core.listHistory("", 100) else emptyList()
        val downloadItems = if (currentPanelTab == PanelTab.DOWNLOADS) core.listDownloads(100) else emptyList()
        btnClearAction?.visibility = when (currentPanelTab) {
            PanelTab.HISTORY -> if (historyItems.isNotEmpty()) View.VISIBLE else View.GONE
            PanelTab.DOWNLOADS -> if (downloadItems.isNotEmpty()) View.VISIBLE else View.GONE
            else -> View.GONE
        }

        list.removeAllViews()
        when (currentPanelTab) {
            PanelTab.BOOKMARKS -> {
                val bookmarks = core.listBookmarks(100)
                if (bookmarks.isEmpty()) {
                    list.addView(emptyStateText(pal, "Закладок пока нет — добавьте страницу через меню ⋮"))
                    return
                }
                for (b in bookmarks) {
                    list.addView(
                        buildLinkCard(
                            pal = pal,
                            primary = b.title.ifBlank { b.url },
                            secondary = b.url,
                            onOpen = {
                                panelOverlay?.visibility = View.GONE
                                callbacks.onVisibilityChanged(isAnyVisible())
                                callbacks.onOpenUrl(b.url)
                            },
                            onRemove = {
                                core.toggleBookmark(b.url, b.title)
                                callbacks.onBookmarksChanged()
                                refreshPanel()
                            }
                        )
                    )
                }
            }
            PanelTab.HISTORY -> {
                if (historyItems.isEmpty()) {
                    list.addView(emptyStateText(pal, "История посещений пуста"))
                    return
                }
                for (h in historyItems) {
                    list.addView(
                        buildLinkCard(
                            pal = pal,
                            primary = h.title.ifBlank { h.url },
                            secondary = "${h.url} • ${h.visitCount}×",
                            onOpen = {
                                panelOverlay?.visibility = View.GONE
                                callbacks.onVisibilityChanged(isAnyVisible())
                                callbacks.onOpenUrl(h.url)
                            },
                            onRemove = null
                        )
                    )
                }
            }
            PanelTab.EXTENSIONS -> {
                renderExtensionsTab(pal, list)
            }
            PanelTab.TRANSLATE -> {
                val host = callbacks.currentHost()
                val fullUrl = callbacks.currentUrl()
                list.addView(
                    buildInfoCard(
                        pal = pal,
                        primary = "Переводчик страниц",
                        secondary = if (host != null) {
                            "Текущая страница: $host. Встроенный оффлайн-перевод Gecko отключён ради экономии ОЗУ (~45 МБ)."
                        } else {
                            "Откройте страницу для перевода. Локальный движок перевода выключен для экономии ОЗУ."
                        }
                    )
                )
                val translateUrl = fullUrl?.takeIf {
                    it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
                }
                if (translateUrl != null) {
                    val isPriv = callbacks.isCurrentTabPrivate()
                    list.addView(
                        buildActionCard(
                            pal = pal,
                            title = "Открыть в Google Translate",
                            subtitle = if (isPriv) {
                                "Внимание: полный URL приватной вкладки будет отправлен в Google"
                            } else {
                                "Перевод текущей страницы на русский"
                            },
                            pillText = "Перевести",
                            onClick = {
                                val openTranslate = {
                                    val target = "https://translate.google.com/translate?sl=auto&tl=ru&u=" +
                                        android.net.Uri.encode(translateUrl)
                                    panelOverlay?.visibility = View.GONE
                                    callbacks.onVisibilityChanged(isAnyVisible())
                                    callbacks.onOpenUrl(target)
                                }
                                if (isPriv) {
                                    val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                        .setTitle("Перевести приватную вкладку?")
                                        .setMessage("Полный адрес текущей приватной страницы (включая параметры) будет передан сервису translate.google.com.")
                                        .setPositiveButton("Перевести") { _, _ -> openTranslate() }
                                        .setNegativeButton("Отмена", null)
                                        .create()
                                    dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                                    dlg.show()
                                    callbacks.trackDialog(dlg)
                                } else {
                                    openTranslate()
                                }
                            }
                        )
                    )
                }
            }
            PanelTab.DOWNLOADS -> {
                if (downloadItems.isEmpty()) {
                    list.addView(emptyStateText(pal, "Загрузок пока нет"))
                    return
                }
                for (d in downloadItems) {
                    val sizeKb = if (d.sizeBytes > 0) "${d.sizeBytes / 1024} КБ" else d.status
                    list.addView(
                        buildInfoCard(
                            pal = pal,
                            primary = d.filename,
                            secondary = "$sizeKb • ${d.url}"
                        )
                    )
                }
            }
        }
    }

    private fun renderExtensionsTab(pal: ThemePalette, list: LinearLayout) {
        // 1. Store & local file installer card
        val installCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = cardDrawable(pal, false)
            layoutParams = cardLayoutParams()
        }
        installCard.addView(TextView(context).apply {
            text = "Установить расширение"
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        })
        installCard.addView(TextView(context).apply {
            text = "Firefox AMO (URL или slug), Chrome Web Store (URL или ID) или файл .xpi / .crx"
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(3), 0, dp(10))
        })

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val privateInput = callbacks.isCurrentTabPrivate()
        val input = EditText(context).apply {
            hint = "darkreader, URL AMO / CWS или ID"
            if (!privateInput) setText(extInputDraft)
            setTextColor(pal.textPrimary)
            setHintTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            val baseIme = EditorInfo.IME_ACTION_GO
            imeOptions = if (callbacks.isCurrentTabPrivate() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                baseIme or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            } else {
                baseIme
            }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(pal.chromeFill)
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), pal.dividerStrong)
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (!privateInput) extInputDraft = s?.toString().orEmpty()
                }
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })
        }
        val isBusy = extBusyStatus != null
        val submitAction = {
            if (!isBusy) {
                val raw = input.text?.toString().orEmpty().trim()
                if (raw.isNotEmpty()) {
                    context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        ?.hideSoftInputFromWindow(input.windowToken, 0)
                    callbacks.onInstallExtensionInput(raw)
                }
            }
        }
        input.setOnEditorActionListener { _, actionId, event ->
            val go = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (go) {
                submitAction()
                true
            } else {
                false
            }
        }
        val findBtn = TextView(context).apply {
            text = if (isBusy) "…" else "Найти"
            contentDescription = "Найти и установить расширение"
            setTextColor(pal.accentOn)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            alpha = if (isBusy) 0.55f else 1f
            background = GradientDrawable().apply {
                setColor(pal.accent)
                cornerRadius = dp(999).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42))
            setOnClickListener { submitAction() }
        }
        inputRow.addView(input)
        inputRow.addView(findBtn)
        installCard.addView(inputRow)

        val fileBtn = TextView(context).apply {
            text = "Выбрать локальный файл (.xpi / .crx)"
            contentDescription = "Выбрать файл расширения"
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            gravity = Gravity.CENTER
            alpha = if (isBusy) 0.55f else 1f
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), pal.dividerStrong)
                cornerRadius = dp(999).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                if (!isBusy) callbacks.onPickExtensionFile()
            }
        }
        installCard.addView(fileBtn)

        extBusyStatus?.let { msg ->
            installCard.addView(TextView(context).apply {
                text = msg
                setTextColor(pal.accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(8), 0, 0)
            })
        }
        list.addView(installCard)

        // 2. Installed user extensions (merged SQLite metadata + live GeckoView state)
        val savedRecords = core.listExtensions().first
        val savedById = savedRecords.associateBy { it.extId }
        val liveList = callbacks.listLiveExtensions()
        val liveById = liveList.associateBy { it.id }
        val allIds = LinkedHashSet<String>().apply {
            for (l in liveList) add(l.id)
            for (r in savedRecords) add(r.extId)
        }

        if (allIds.isEmpty()) {
            list.addView(
                buildInfoCard(
                    pal = pal,
                    primary = "Сторонних расширений нет",
                    secondary = "Фоновый процесс расширений отключён (0 лишних МБ ОЗУ)."
                )
            )
        } else {
            for (extId in allIds) {
                val live = liveById[extId]
                val saved = savedById[extId]
                list.addView(buildInstalledExtensionCard(pal, extId, live, saved))
            }
        }

        // 3. Built-in Quell modules
        val state = core.getShieldState(callbacks.currentHost())
        list.addView(
            buildToggleCard(
                pal = pal,
                title = "Quell Shield (встроенный)",
                subtitle = "Правил в Rust: ${state.ruleCount} • Заблокировано: ${state.totalBlocked}",
                isActive = state.enabled,
                onClick = {
                    val updated = core.toggleShieldGlobal()
                    callbacks.onShieldStateChanged(updated, reloadActivePage = true)
                    refreshPanel()
                }
            )
        )
        list.addView(
            buildActionCard(
                pal = pal,
                title = "Настройки защиты и ОЗУ",
                subtitle = "HTTPS-Only, подписки фильтров, очистка данных",
                pillText = "Открыть",
                onClick = { openShieldSheet() }
            )
        )
        list.addView(
            buildActionCard(
                pal = pal,
                title = "Внешний вид Quell",
                subtitle = "Обои, прозрачность, темы Dark/OLED/Light, позиция бара",
                pillText = "Настроить",
                onClick = {
                    closeAll()
                    callbacks.onOpenAppearance()
                }
            )
        )
    }

    private fun buildInstalledExtensionCard(
        pal: ThemePalette,
        extId: String,
        live: UserExtensionInfo?,
        saved: ExtensionRecord?
    ): View {
        val name = live?.name?.takeIf { it.isNotBlank() } ?: saved?.name?.takeIf { it.isNotBlank() } ?: extId
        val version = live?.version?.takeIf { it.isNotBlank() } ?: saved?.version.orEmpty()
        val enabled = live?.enabled ?: saved?.enabled ?: true
        val sourceTag = when (saved?.source) {
            "crx" -> "Chrome → XPI"
            "local_xpi" -> "Файл .xpi"
            "amo" -> "Firefox AMO"
            else -> "Источник неизвестен"
        }
        val compatNote = if (saved?.convertedFromCrx == true) {
            val cLabel = when (saved.compatibility) {
                "full" -> "полная"
                "partial" -> "частичная"
                else -> "ограниченная"
            }
            " • Совместимость: $cLabel"
        } else ""
        val statusText = if (enabled) "Активно" else "Отключено"
        val verPart = if (version.isNotBlank()) "v$version • " else ""

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(14), dp(12))
            background = cardDrawable(pal, enabled)
            layoutParams = cardLayoutParams()

            val headRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleCol.addView(TextView(context).apply {
                text = name
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            titleCol.addView(TextView(context).apply {
                text = "$verPart$sourceTag$compatNote • $statusText"
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, dp(2), dp(8), 0)
            })

            val removeBtn = TextView(context).apply {
                text = "×"
                contentDescription = "Удалить $name"
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                setOnClickListener {
                    val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Удалить расширение?")
                        .setMessage("«$name» будет полностью удалено из Quell.")
                        .setPositiveButton("Удалить") { _, _ ->
                            if (callbacks.isCoreOpen()) callbacks.onUninstallExtension(extId)
                        }
                        .setNegativeButton("Отмена", null)
                        .create()
                    if (callbacks.isCurrentTabPrivate()) {
                        dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    dlg.show()
                    callbacks.trackDialog(dlg)
                }
            }
            headRow.addView(titleCol)
            headRow.addView(removeBtn)
            addView(headRow)

            if (!saved?.warnings.isNullOrEmpty()) {
                addView(TextView(context).apply {
                    text = saved.warnings.take(2).joinToString(" • ")
                    setTextColor(pal.textMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setPadding(0, dp(4), 0, 0)
                })
            }

            val actionsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }

            val canUse = enabled && (!callbacks.isCurrentTabPrivate() || live?.allowedInPrivateBrowsing == true)
            if (live?.hasAction == true && canUse) {
                actionsRow.addView(buildMiniPill(pal, "Popup", highlighted = true) {
                    closeAll()
                    callbacks.onTriggerExtensionAction(extId)
                })
            }
            if (!live?.optionsPageUrl.isNullOrBlank() && canUse) {
                actionsRow.addView(buildMiniPill(pal, "Настр.", highlighted = false) {
                    closeAll()
                    callbacks.onOpenExtensionOptions(extId)
                })
            }
            actionsRow.addView(View(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
            actionsRow.addView(buildMiniPill(pal, if (enabled) "ВКЛ" else "ВЫКЛ", highlighted = enabled, endMargin = 0) {
                callbacks.onToggleExtension(extId, !enabled)
            })
            addView(actionsRow)
        }
    }

    private fun buildMiniPill(
        pal: ThemePalette,
        label: String,
        highlighted: Boolean,
        endMargin: Int = dp(8),
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(if (highlighted) pal.accentOn else pal.textPrimary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = GradientDrawable().apply {
            setColor(if (highlighted) pal.accent else Color.TRANSPARENT)
            if (!highlighted) setStroke(dp(1), pal.dividerStrong)
            cornerRadius = dp(999).toFloat()
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(32)
        ).apply { marginEnd = endMargin }
        setOnClickListener { onClick() }
    }

    // --- Shield, Privacy & RAM Preset Sheet ---

    fun openShieldSheet() {
        panelOverlay?.visibility = View.GONE
        if (shieldOverlay == null) buildShieldOverlay()
        refreshShieldSheet()
        shieldOverlay?.visibility = View.VISIBLE
        callbacks.onVisibilityChanged(true)
    }

    private fun buildShieldOverlay() {
        val pal = ThemePalette.from(callbacks.currentTheme())
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(pal.sheetFill)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(leftInset + dp(16), topInset + dp(16), rightInset + dp(16), bottomInset + dp(16))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val title = TextView(context).apply {
            text = "Щит Quell, приватность и ОЗУ"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "×"
            contentDescription = "Закрыть окно защиты"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener {
                overlay.visibility = View.GONE
                callbacks.onVisibilityChanged(isAnyVisible())
            }
        }
        header.addView(title)
        header.addView(closeBtn)
        col.addView(header)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        col.addView(scroll)

        overlay.addView(col)
        rootContainer.addView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        shieldOverlay = overlay
        shieldCol = col
        shieldTitle = title
        shieldClose = closeBtn
        shieldBody = body
    }

    private fun refreshShieldSheet() {
        val body = shieldBody ?: return
        val pal = ThemePalette.from(callbacks.currentTheme())
        shieldOverlay?.setBackgroundColor(pal.sheetFill)
        shieldTitle?.setTextColor(pal.textPrimary)
        shieldClose?.setTextColor(pal.textMuted)
        body.removeAllViews()

        val host = callbacks.currentHost()
        val state = core.getShieldState(host)
        val privacy = callbacks.currentPrivacy()

        // Stat card
        val rulesFmt = String.format(java.util.Locale.US, "%,d", state.ruleCount).replace(',', '\u00A0')
        body.addView(
            buildInfoCard(
                pal = pal,
                primary = "Заблокировано: ${state.totalBlocked}",
                secondary = "Правил: $rulesFmt • Вкл.: ${callbacks.totalTabCount()} • Сессий: ${callbacks.activeSessionCount()}"
            )
        )

        // Global Shield toggle
        body.addView(
            buildToggleCard(
                pal = pal,
                title = "Блокировщик рекламы и трекеров",
                subtitle = if (state.enabled) "Активен (EasyList + EasyPrivacy + RuAdList + ETP Strict)" else "Отключён глобально",
                isActive = state.enabled,
                onClick = {
                    val updated = core.toggleShieldGlobal()
                    callbacks.onShieldStateChanged(updated, reloadActivePage = true)
                    refreshShieldSheet()
                }
            )
        )

        // Per-site toggle
        if (!host.isNullOrBlank()) {
            val siteProtected = state.enabled && !state.hostWhitelisted
            val subtitle = when {
                !state.enabled -> "Глобальная защита отключена"
                state.hostWhitelisted -> "Сайт в исключениях"
                else -> "Реклама и трекеры блокируются"
            }
            body.addView(
                buildToggleCard(
                    pal = pal,
                    title = "Защита для $host",
                    subtitle = subtitle,
                    isActive = siteProtected,
                    onClick = {
                        if (!state.enabled) return@buildToggleCard
                        val updated = core.toggleShieldSite(host)
                        callbacks.onShieldStateChanged(updated, reloadActivePage = true)
                        refreshShieldSheet()
                    }
                )
            )
        }

        // Subscription updater
        body.addView(
            buildActionCard(
                pal = pal,
                title = "Обновить подписки фильтров",
                subtitle = "Peter Lowe Adservers + AdGuard Russian (хранение локально)",
                pillText = if (updatingFilters) "…" else "Обновить",
                onClick = {
                    if (updatingFilters) return@buildActionCard
                    updatingFilters = true
                    refreshShieldSheet()
                    callbacks.onUpdateFilterLists()
                }
            )
        )

        // HTTPS-Only toggle
        body.addView(
            buildToggleCard(
                pal = pal,
                title = "Режим HTTPS-Only",
                subtitle = if (privacy.httpsOnly) "Принудительное шифрование (кроме локальной сети)" else "Разрешать незащищённый HTTP",
                isActive = privacy.httpsOnly,
                onClick = {
                    val next = privacy.copy(httpsOnly = !privacy.httpsOnly)
                    callbacks.onPrivacyChanged(next)
                    refreshShieldSheet()
                }
            )
        )

        // Resist Fingerprinting (optional)
        body.addView(
            buildToggleCard(
                pal = pal,
                title = "Защита от фингерпринтинга",
                subtitle = if (privacy.resistFingerprinting) "Усиленная (может менять часовой пояс/шрифты сайтов)" else "Выкл по умолчанию (рекомендуется для совместимости)",
                isActive = privacy.resistFingerprinting,
                onClick = {
                    val next = privacy.copy(resistFingerprinting = !privacy.resistFingerprinting)
                    callbacks.onPrivacyChanged(next)
                    refreshShieldSheet()
                }
            )
        )

        // Hide history in private mode
        body.addView(
            buildToggleCard(
                pal = pal,
                title = "Скрывать историю в приватном режиме",
                subtitle = if (privacy.privateHideHistorySuggestions) "В приватной вкладке подсказки только из закладок" else "Показывать обычную историю в подсказках",
                isActive = privacy.privateHideHistorySuggestions,
                onClick = {
                    val next = privacy.copy(privateHideHistorySuggestions = !privacy.privateHideHistorySuggestions)
                    callbacks.onPrivacyChanged(next)
                    refreshShieldSheet()
                }
            )
        )

        // RAM / Fission preset toggle
        val isMinRam = callbacks.currentPreset() == "min_ram"
        body.addView(
            buildToggleCard(
                pal = pal,
                title = "Режим ОЗУ: ${if (isMinRam) "Минимум ОЗУ" else "Баланс"}",
                subtitle = if (isMinRam) {
                    "До 2 живых вкладок, Fission выкл. Нажмите для «Баланс»"
                } else {
                    "До 3 живых вкладок, Fission вкл. Нажмите для «Минимум ОЗУ»"
                },
                isActive = isMinRam,
                pillLabel = if (isMinRam) "МИН" else "БАЛАНС",
                onClick = {
                    val next = if (isMinRam) "balance" else "min_ram"
                    callbacks.onRamPresetSelected(next)
                    refreshShieldSheet()
                }
            )
        )

        // Clear all browser data
        body.addView(
            buildActionCard(
                pal = pal,
                title = "Очистить все данные браузера",
                subtitle = "Куки, кэш, хранилища сайтов, история и список загрузок",
                pillText = "Очистить",
                onClick = {
                    val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Очистить все данные?")
                        .setMessage("Будут удалены куки, кэш, хранилища сайтов, история и список загрузок. Закладки сохранятся.")
                        .setPositiveButton("Очистить") { _, _ ->
                            if (callbacks.isCoreOpen()) {
                                callbacks.onClearAllBrowserData()
                                refreshShieldSheet()
                            }
                        }
                        .setNegativeButton("Отмена", null)
                        .create()
                    if (callbacks.isCurrentTabPrivate()) {
                        dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    dlg.show()
                    callbacks.trackDialog(dlg)
                }
            )
        )
    }

    fun onFilterUpdateFinished() {
        updatingFilters = false
        if (shieldOverlay?.visibility == View.VISIBLE) {
            refreshShieldSheet()
        }
    }

    private fun styleCapsuleTab(pal: ThemePalette, btn: TextView, active: Boolean) {
        if (active) {
            btn.setTextColor(pal.accentOn)
            btn.background = GradientDrawable().apply {
                setColor(pal.accent)
                cornerRadius = dp(999).toFloat()
            }
        } else {
            btn.setTextColor(pal.textMuted)
            btn.background = null
        }
    }

    private fun buildInfoCard(pal: ThemePalette, primary: String, secondary: String): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = cardDrawable(pal, false)
            layoutParams = cardLayoutParams()
            addView(TextView(context).apply {
                text = primary
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            })
            addView(TextView(context).apply {
                text = secondary
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, 0)
            })
        }

    private fun buildActionCard(
        pal: ThemePalette,
        title: String,
        subtitle: String,
        pillText: String,
        onClick: () -> Unit
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(12), dp(14), dp(12))
        background = cardDrawable(pal, false)
        layoutParams = cardLayoutParams()
        setOnClickListener { onClick() }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), dp(8), 0)
        })
        val pill = TextView(context).apply {
            text = pillText
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(1), pal.dividerStrong)
                cornerRadius = dp(999).toFloat()
            }
        }
        addView(textCol)
        addView(pill)
    }

    private fun buildToggleCard(
        pal: ThemePalette,
        title: String,
        subtitle: String,
        isActive: Boolean,
        pillLabel: String? = null,
        onClick: () -> Unit
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(12), dp(14), dp(12))
        background = cardDrawable(pal, isActive)
        layoutParams = cardLayoutParams()
        setOnClickListener { onClick() }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), dp(8), 0)
        })

        val showAccent = pillLabel != null || isActive
        val pill = TextView(context).apply {
            text = pillLabel ?: if (isActive) "ВКЛ" else "ВЫКЛ"
            setTextColor(if (showAccent) pal.accentOn else pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                setColor(if (showAccent) pal.accent else Color.TRANSPARENT)
                if (!showAccent) setStroke(dp(1), pal.dividerStrong)
                cornerRadius = dp(999).toFloat()
            }
        }
        addView(textCol)
        addView(pill)
    }

    private fun buildLinkCard(
        pal: ThemePalette,
        primary: String,
        secondary: String,
        onOpen: () -> Unit,
        onRemove: (() -> Unit)?
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(10), dp(10), dp(10))
        background = cardDrawable(pal, false)
        layoutParams = cardLayoutParams()
        setOnClickListener { onOpen() }

        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(context).apply {
            text = primary
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        col.addView(TextView(context).apply {
            text = secondary
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        addView(col)

        if (onRemove != null) {
            addView(TextView(context).apply {
                text = "×"
                contentDescription = "Удалить закладку"
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                setOnClickListener { onRemove() }
            })
        }
    }

    private fun emptyStateText(pal: ThemePalette, msg: String): View = TextView(context).apply {
        text = msg
        setTextColor(pal.textMuted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(40), dp(20), dp(40))
    }

    private fun cardDrawable(pal: ThemePalette, highlighted: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(pal.cardFill)
        cornerRadius = dp(16).toFloat()
        setStroke(dp(1), if (highlighted) pal.accent else pal.dividerStrong)
    }

    private fun cardLayoutParams(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = dp(8) }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
}
