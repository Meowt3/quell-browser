package org.quell.browser.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import org.quell.browser.R
import org.quell.browser.net.StorePage
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import org.quell.browser.core.LibraryItem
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
 * Library, extension manager, translation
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
        fun onOpenUserScripts(fromQuickPanel: Boolean) {}
        fun onToggleExtension(extId: String, enabled: Boolean) {}
        fun onUninstallExtension(extId: String) {}
        fun onTriggerExtensionAction(extId: String) {}
        fun onOpenExtensionOptions(extId: String) {}
        fun onSetExtensionPrivateAllowed(extId: String, allowed: Boolean) {}
        fun onSetExtensionOptionalAccess(
            extId: String,
            permissions: Array<String>,
            origins: Array<String>,
            grant: Boolean
        ) {}
        fun onListSitePermissions(
            onResult: (List<org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission>) -> Unit
        ) {
            onResult(emptyList())
        }
        fun onResetSitePermission(
            perm: org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission,
            onDone: (Boolean) -> Unit
        ) {
            onDone(false)
        }
        fun onTranslatePageInline(targetLang: String) {}
        fun onRestorePageTranslation() {}
        fun currentTabTranslatedLang(): String? = null
        fun isDarkReaderEnabled(): Boolean = false
        fun darkReaderSummary(): String = ""
        fun onToggleDarkReader(enabled: Boolean) {}
        fun onOpenDarkReader() {}
    }

    enum class PanelTab { BOOKMARKS, HISTORY, NOTES, READING, EXTENSIONS, TRANSLATE, DOWNLOADS }

    private var panelOverlay: FrameLayout? = null
    private var panelCol: LinearLayout? = null
    private var panelBack: ImageView? = null
    private var panelTitle: TextView? = null
    private var panelClose: TextView? = null
    private var panelSwitcher: LinearLayout? = null
    private var panelList: LinearLayout? = null
    private val panelTabBtns = HashMap<PanelTab, ImageView>()
    private var expanded = false
    private var notesReversed = false
    private var panelSort: ImageView? = null
    private var btnClearAction: TextView? = null
    private var currentPanelTab: PanelTab = PanelTab.BOOKMARKS
    private var panelOnBack: (() -> Unit)? = null

    private var shieldOverlay: FrameLayout? = null
    private var shieldCol: LinearLayout? = null
    private var shieldBack: ImageView? = null
    private var shieldTitle: TextView? = null
    private var shieldClose: TextView? = null
    private var shieldBody: LinearLayout? = null
    private var shieldOnBack: (() -> Unit)? = null
    private var updatingFilters: Boolean = false
    private var extBusyStatus: String? = null
    private var panelAdd: TextView? = null
    private var filter: EditText? = null
    private var filterExtensions: ((String) -> Unit)? = null
    private var panelScroll: ScrollView? = null

    private var topInset: Int = 0
    private var bottomInset: Int = 0
    private var leftInset: Int = 0
    private var rightInset: Int = 0

    fun updateInsets(statusTop: Int, navBottom: Int, insetLeft: Int = 0, insetRight: Int = 0) {
        topInset = statusTop
        bottomInset = navBottom
        leftInset = insetLeft
        rightInset = insetRight
        layoutPanel()
        shieldCol?.setPadding(leftInset + dp(16), topInset + dp(16), rightInset + dp(16), bottomInset + dp(16))
    }

    fun isAnyVisible(): Boolean =
        panelOverlay?.visibility == View.VISIBLE || shieldOverlay?.visibility == View.VISIBLE

    fun closeAll() {
        panelOnBack = null
        shieldOnBack = null
        hidePanel()
        shieldOverlay?.visibility = View.GONE
        callbacks.onVisibilityChanged(false)
    }

    private fun hidePanel() {
        panelOverlay?.visibility = View.GONE
        filterExtensions = null
        panelList?.removeAllViews()
        filter?.clearFocus()
        filter?.text?.clear()
    }

    fun navigateBack(): Boolean {
        if (panelOverlay?.visibility == View.VISIBLE) {
            val back = panelOnBack
            panelOnBack = null
            hidePanel()
            callbacks.onVisibilityChanged(isAnyVisible())
            back?.invoke()
            return true
        }
        if (shieldOverlay?.visibility == View.VISIBLE) {
            val back = shieldOnBack
            shieldOnBack = null
            shieldOverlay?.visibility = View.GONE
            callbacks.onVisibilityChanged(isAnyVisible())
            back?.invoke()
            return true
        }
        return false
    }

    fun refreshThemeIfVisible() {
        if (panelOverlay?.visibility == View.VISIBLE) refreshPanel()
        if (shieldOverlay?.visibility == View.VISIBLE) refreshShieldSheet()
    }

    fun setExtensionBusy(status: String?) {
        extBusyStatus = status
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

    fun openPanel(tab: PanelTab = PanelTab.BOOKMARKS, onBack: (() -> Unit)? = null) {
        shieldOnBack = null
        shieldOverlay?.visibility = View.GONE
        if (panelOverlay == null) buildPanelOverlay()
        panelOnBack = onBack
        expanded = false
        currentPanelTab = tab
        filter?.text?.clear()
        panelScroll?.scrollTo(0, 0)
        refreshPanel()
        panelOverlay?.visibility = View.VISIBLE
        callbacks.onVisibilityChanged(true)
    }

    private fun layoutPanel() {
        val col = panelCol ?: return
        val full = currentPanelTab == PanelTab.EXTENSIONS
        val edge = if (full) 0 else dp(10)
        val available = rootContainer.height - topInset - bottomInset
        val gap = if (expanded || full || available < dp(580)) 0 else available / 4
        col.layoutParams = FrameLayout.LayoutParams(-1, -1, Gravity.BOTTOM).apply {
            setMargins(leftInset + edge, topInset + gap, rightInset + edge, bottomInset + edge)
        }
        col.setPadding(dp(14), dp(10), dp(14), dp(12))
    }

    private fun buildPanelOverlay() {
        val pal = ThemePalette.from(callbacks.currentTheme())
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(pal.sheetBase)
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

        val backBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_left)
            contentDescription = "Назад в настройки"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            visibility = View.GONE
            setOnClickListener { navigateBack() }
        }

        val title = TextView(context).apply {
            text = "Панель"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val sortBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_sort)
            contentDescription = "Порядок заметок"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            visibility = View.GONE
            setOnClickListener {
                notesReversed = !notesReversed
                refreshPanel()
                message(if (notesReversed) "Сначала старые" else "Сначала новые")
            }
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
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            setOnClickListener { closeAll() }
        }

        overlay.setOnClickListener { closeAll() }
        col.isClickable = true
        title.setOnClickListener {
            if (currentPanelTab != PanelTab.EXTENSIONS) {
                expanded = !expanded
                layoutPanel()
            }
        }
        header.addView(backBtn)
        header.addView(title)
        panelAdd = TextView(context).apply {
            text = "＋"
            contentDescription = "Добавить расширение"
            gravity = Gravity.CENTER
            textSize = 24f
            setOnClickListener {
                when (currentPanelTab) {
                    PanelTab.EXTENSIONS -> addSources()
                    PanelTab.NOTES -> editNote(null)
                    PanelTab.READING -> {
                        if (!callbacks.isCoreOpen()) return@setOnClickListener
                        val url = callbacks.currentUrl()
                        val existingId = if (url != null && canSavePage()) core.pageState(url).readingId else null
                        if (existingId != null) removeCurrentPageFromReading(existingId)
                        else saveCurrentPage()
                    }
                    else -> Unit
                }
            }
        }
        header.addView(sortBtn)
        header.addView(panelAdd, dp(48), dp(48))
        header.addView(clearBtn)
        header.addView(closeBtn)
        col.addView(header)

        // 5-section capsule switcher
        val switcher = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(50)
            ).apply { bottomMargin = dp(12) }
        }

        val defs = listOf(
            Triple(PanelTab.BOOKMARKS, "Закладки", R.drawable.ic_bookmarks),
            Triple(PanelTab.HISTORY, "История", R.drawable.ic_history),
            Triple(PanelTab.NOTES, "Заметки", R.drawable.ic_note),
            Triple(PanelTab.READING, "Для чтения", R.drawable.ic_read),
            Triple(PanelTab.DOWNLOADS, "Загрузки", R.drawable.ic_download)
        )
        for ((tab, label, icon) in defs) {
            val btn = ImageView(context).apply {
                contentDescription = label
                setImageResource(icon)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(7), dp(7), dp(7), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, -1, 1f)
                setOnClickListener {
                    if (tab != currentPanelTab) {
                        currentPanelTab = tab
                        panelScroll?.scrollTo(0, 0)
                        if (filter?.text.isNullOrEmpty()) refreshPanel() else filter?.text?.clear()
                    }
                }
            }
            panelTabBtns[tab] = btn
            switcher.addView(btn)
        }
        col.addView(switcher)
        filter = EditText(context).apply {
            hint = "Поиск расширений"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            textSize = 15f
            setPadding(dp(15), 0, dp(15), 0)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (panelOverlay?.visibility != View.VISIBLE || !callbacks.isCoreOpen()) return
                    panelScroll?.scrollTo(0, 0)
                    filterExtensions?.invoke(s?.toString()?.trim().orEmpty()) ?: refreshPanel()
                }
            })
        }
        col.addView(filter, LinearLayout.LayoutParams(-1, dp(46)).apply { bottomMargin = dp(12) })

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
        panelBack = backBtn
        panelTitle = title
        panelSort = sortBtn
        panelClose = closeBtn
        panelSwitcher = switcher
        panelScroll = scroll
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
        layoutPanel()
        val full = currentPanelTab == PanelTab.EXTENSIONS
        panelOverlay?.setBackgroundColor(if (full) pal.sheetBase else 0x73000000)
        panelCol?.background = GradientDrawable().apply {
            setColor(pal.sheetBase)
            if (!full) {
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), pal.divider)
            }
        }
        panelBack?.visibility = if (panelOnBack != null) View.VISIBLE else View.GONE
        panelBack?.setColorFilter(pal.textPrimary)
        panelTitle?.setTextColor(pal.textPrimary)
        panelSort?.visibility = if (currentPanelTab == PanelTab.NOTES) View.VISIBLE else View.GONE
        panelSort?.setColorFilter(if (notesReversed) pal.accent else pal.textMuted)
        val managing = currentPanelTab == PanelTab.EXTENSIONS
        panelTitle?.text = when (currentPanelTab) {
            PanelTab.EXTENSIONS -> "Управление расширениями"
            PanelTab.BOOKMARKS -> "Закладки"
            PanelTab.NOTES -> "Заметки"
            PanelTab.READING -> "Для чтения"
            PanelTab.HISTORY -> "История"
            PanelTab.DOWNLOADS -> "Загрузки"
            PanelTab.TRANSLATE -> "Перевод"
        }
        val translate = currentPanelTab == PanelTab.TRANSLATE
        val query = filter?.text?.toString()?.trim().orEmpty()
        panelSwitcher?.visibility = if (managing || translate) View.GONE else View.VISIBLE
        val curReadingId = if (currentPanelTab == PanelTab.READING && canSavePage()) {
            callbacks.currentUrl()?.let { core.pageState(it).readingId }
        } else null
        val addLabel = when {
            managing -> "Добавить расширение"
            callbacks.isCurrentTabPrivate() -> null
            currentPanelTab == PanelTab.NOTES -> "Новая заметка"
            currentPanelTab == PanelTab.READING && curReadingId != null -> "Убрать текущую страницу"
            currentPanelTab == PanelTab.READING && canSavePage() -> "Сохранить текущую страницу"
            else -> null
        }
        panelAdd?.text = if (currentPanelTab == PanelTab.READING && curReadingId != null) "✓" else "＋"
        panelAdd?.contentDescription = addLabel
        panelAdd?.visibility = if (addLabel != null) View.VISIBLE else View.GONE
        panelAdd?.setTextColor(if (currentPanelTab == PanelTab.READING && curReadingId != null) pal.accent else pal.textPrimary)
        filter?.apply {
            hint = if (managing) "Поиск расширений" else "Поиск в разделе"
            visibility = if (translate) View.GONE else View.VISIBLE
            setTextColor(pal.textPrimary)
            setHintTextColor(pal.textMuted)
            background = cardDrawable(pal, false)
        }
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
        val historyItems = if (currentPanelTab == PanelTab.HISTORY) core.listHistory(query, 100) else emptyList()
        val downloadItems = if (currentPanelTab == PanelTab.DOWNLOADS) core.listDownloads(100).filter { it.filename.contains(query, true) || it.url.contains(query, true) } else emptyList()
        btnClearAction?.visibility = if (query.isNotEmpty()) View.GONE else when (currentPanelTab) {
            PanelTab.HISTORY -> if (historyItems.isNotEmpty()) View.VISIBLE else View.GONE
            PanelTab.DOWNLOADS -> if (downloadItems.isNotEmpty()) View.VISIBLE else View.GONE
            else -> View.GONE
        }

        filterExtensions = null
        list.removeAllViews()
        when (currentPanelTab) {
            PanelTab.NOTES, PanelTab.READING -> renderLibrary(pal, list, query)
            PanelTab.BOOKMARKS -> {
                val bookmarks = core.listBookmarks(100).filter { it.title.contains(query, true) || it.url.contains(query, true) }
                if (bookmarks.isEmpty()) {
                    list.addView(emptyStateText(pal, if (query.isNotEmpty()) "Ничего не найдено" else "Закладок пока нет — добавьте страницу через меню ⋮", R.drawable.ic_bookmarks))
                    return
                }
                for (b in bookmarks) {
                    list.addView(
                        buildLinkCard(
                            pal = pal,
                            primary = b.title.ifBlank { b.url },
                            secondary = b.url,
                            leadingIcon = R.drawable.ic_bookmarks,
                            onOpen = {
                                closeAll()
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
                    list.addView(emptyStateText(pal, if (query.isNotEmpty()) "Ничего не найдено" else "История посещений пуста", R.drawable.ic_history))
                    return
                }
                for (h in historyItems) {
                    list.addView(
                        buildLinkCard(
                            pal = pal,
                            primary = h.title.ifBlank { h.url },
                            secondary = "${h.url} • ${h.visitCount}×",
                            leadingIcon = R.drawable.ic_history,
                            onOpen = {
                                closeAll()
                                callbacks.onOpenUrl(h.url)
                            },
                            onRemove = null
                        )
                    )
                }
            }
            PanelTab.EXTENSIONS -> {
                renderExtensionsTab(pal, list, query)
            }
            PanelTab.TRANSLATE -> {
                val host = callbacks.currentHost()
                val fullUrl = callbacks.currentUrl()
                val (savedLang, allLangs) = if (callbacks.isCoreOpen()) {
                    try { core.getTranslateTarget() } catch (_: Exception) { "ru" to listOf("ru" to "Русский", "en" to "English") }
                } else {
                    "ru" to listOf("ru" to "Русский", "en" to "English")
                }
                val currentLangLabel = allLangs.firstOrNull { it.first == savedLang }?.second ?: savedLang
                val activeTranslated = callbacks.currentTabTranslatedLang()
                list.addView(
                    buildInfoCard(
                        pal = pal,
                        primary = "Переводчик Quell (Rust)",
                        secondary = when {
                            activeTranslated != null && host != null ->
                                "Страница $host переведена ($activeTranslated). Логины и сессии сохранены, 0 МБ ОЗУ в простое."
                            host != null ->
                                "Страница: $host • Язык перевода: $currentLangLabel. Инлайн-перевод прямо на странице с Rust-кэшем."
                            else ->
                                "Откройте веб-страницу для инлайн-перевода на любой язык мира."
                        }
                    )
                )
                val translateUrl = fullUrl?.takeIf {
                    it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
                }
                if (translateUrl != null) {
                    val isPriv = callbacks.isCurrentTabPrivate()
                    if (activeTranslated != null) {
                        list.addView(
                            buildActionCard(
                                pal = pal,
                                title = "Показать оригинал",
                                subtitle = "Мгновенно вернуть исходный текст страницы",
                                pillText = "Оригинал",
                                onClick = {
                                    closeAll()
                                    callbacks.onRestorePageTranslation()
                                }
                            )
                        )
                    }
                    list.addView(
                        buildActionCard(
                            pal = pal,
                            title = "Перевести на $currentLangLabel",
                            subtitle = if (isPriv) {
                                "Текст видимой части приватной вкладки будет отправлен на перевод (кэш отключён)"
                            } else {
                                "Перевод прямо на странице без перезагрузки и потери входа"
                            },
                            pillText = "Перевести",
                            onClick = {
                                val startInline = {
                                    closeAll()
                                    callbacks.onTranslatePageInline(savedLang)
                                }
                                if (isPriv) {
                                    val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                        .setTitle("Перевести приватную вкладку?")
                                        .setMessage("Текст текущей приватной страницы будет отправлен на translate.googleapis.com (без cookies и без сохранения в кэше).")
                                        .setPositiveButton("Перевести") { _, _ -> startInline() }
                                        .setNegativeButton("Отмена", null)
                                        .create()
                                    dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                                    dlg.show()
                                    callbacks.trackDialog(dlg)
                                } else {
                                    startInline()
                                }
                            }
                        )
                    )
                    list.addView(
                        buildActionCard(
                            pal = pal,
                            title = "Язык перевода: $currentLangLabel",
                            subtitle = "Автоопределение с любого языка → выбор из ${allLangs.size} языков",
                            pillText = "Выбрать",
                            onClick = {
                                val container = LinearLayout(context).apply {
                                    orientation = LinearLayout.VERTICAL
                                    setPadding(dp(16), dp(12), dp(16), dp(4))
                                }
                                val searchBox = EditText(context).apply {
                                    hint = "Поиск языка (${allLangs.size})…"
                                    isSingleLine = true
                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                    setTextColor(pal.textPrimary)
                                    setHintTextColor(pal.textMuted)
                                    setPadding(dp(14), dp(10), dp(14), dp(10))
                                    background = GradientDrawable().apply {
                                        setColor(pal.cardFill)
                                        cornerRadius = dp(12).toFloat()
                                        setStroke(dp(1), pal.dividerStrong)
                                    }
                                    layoutParams = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    ).apply { bottomMargin = dp(8) }
                                }
                                val listView = android.widget.ListView(context).apply {
                                    dividerHeight = dp(1)
                                    layoutParams = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        dp(360)
                                    )
                                }
                                container.addView(searchBox)
                                container.addView(listView)

                                var filtered: List<Pair<String, String>> = allLangs
                                val adapter = object : android.widget.BaseAdapter() {
                                    override fun getCount(): Int = filtered.size
                                    override fun getItem(position: Int): Any = filtered[position]
                                    override fun getItemId(position: Int): Long = position.toLong()
                                    override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                                        val tv = (convertView as? TextView) ?: TextView(context).apply {
                                            setPadding(dp(12), dp(13), dp(12), dp(13))
                                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                                        }
                                        val (code, label) = filtered[position]
                                        val isCur = code == savedLang
                                        tv.text = if (isCur) "✓  $label [$code]" else "$label [$code]"
                                        tv.setTextColor(if (isCur) pal.accent else pal.textPrimary)
                                        tv.paint.isFakeBoldText = isCur
                                        return tv
                                    }
                                }
                                listView.adapter = adapter
                                searchBox.addTextChangedListener(object : android.text.TextWatcher {
                                    override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) = Unit
                                    override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {
                                        val q = s?.toString().orEmpty().trim().lowercase()
                                        filtered = if (q.isEmpty()) allLangs else allLangs.filter { (code, label) ->
                                            code.lowercase().contains(q) || label.lowercase().contains(q)
                                        }
                                        adapter.notifyDataSetChanged()
                                    }
                                    override fun afterTextChanged(s: android.text.Editable?) = Unit
                                })

                                val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                    .setTitle("Язык перевода (${allLangs.size})")
                                    .setView(container)
                                    .setNegativeButton("Отмена", null)
                                    .create()
                                listView.setOnItemClickListener { _, _, pos, _ ->
                                    val chosen = filtered.getOrNull(pos)?.first ?: return@setOnItemClickListener
                                    if (callbacks.isCoreOpen()) {
                                        try { core.setTranslateTarget(chosen) } catch (_: Exception) {}
                                    }
                                    dlg.dismiss()
                                    if (activeTranslated != null && !isPriv) {
                                        closeAll()
                                        callbacks.onTranslatePageInline(chosen)
                                    } else {
                                        refreshPanel()
                                    }
                                }
                                dlg.show()
                                callbacks.trackDialog(dlg)
                            }
                        )
                    )
                    list.addView(
                        buildActionCard(
                            pal = pal,
                            title = "Открыть через веб-прокси Google",
                            subtitle = "Запасной режим, если сайт блокирует скрипты",
                            pillText = "Открыть",
                            onClick = {
                                val openProxy = {
                                    val target = "https://translate.google.com/translate?sl=auto&tl=" +
                                        android.net.Uri.encode(savedLang) + "&u=" +
                                        android.net.Uri.encode(translateUrl)
                                    closeAll()
                                    callbacks.onOpenUrl(target)
                                }
                                if (isPriv) {
                                    val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                        .setTitle("Открыть приватную вкладку в Google Translate?")
                                        .setMessage("Полный адрес страницы будет передан сервису translate.google.com.")
                                        .setPositiveButton("Открыть") { _, _ -> openProxy() }
                                        .setNegativeButton("Отмена", null)
                                        .create()
                                    dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                                    dlg.show()
                                    callbacks.trackDialog(dlg)
                                } else {
                                    openProxy()
                                }
                            }
                        )
                    )
                }
            }
            PanelTab.DOWNLOADS -> {
                if (downloadItems.isEmpty()) {
                    list.addView(emptyStateText(pal, if (query.isNotEmpty()) "Ничего не найдено" else "Загрузок пока нет", R.drawable.ic_download))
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

    private fun message(text: String) {
        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun canSavePage(): Boolean {
        val url = callbacks.currentUrl() ?: return false
        return !callbacks.isCurrentTabPrivate() &&
            (url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true))
    }

    fun saveCurrentPage() {
        if (!callbacks.isCoreOpen() || !canSavePage()) return
        runCatching { core.saveReading() }.onSuccess {
            message("Страница сохранена для чтения")
            if (panelOverlay?.visibility == View.VISIBLE && currentPanelTab == PanelTab.READING) {
                filter?.text?.clear()
                refreshPanel()
                panelScroll?.scrollTo(0, 0)
            }
        }.onFailure { message("Не удалось сохранить страницу") }
    }

    fun removeCurrentPageFromReading(id: Long) {
        if (!callbacks.isCoreOpen() || callbacks.isCurrentTabPrivate()) return
        runCatching { core.removeLibrary(id) }.onSuccess {
            message("Убрано из списка для чтения")
            if (panelOverlay?.visibility == View.VISIBLE && currentPanelTab == PanelTab.READING) {
                refreshPanel()
            }
        }.onFailure { message("Не удалось убрать страницу") }
    }

    private fun renderLibrary(pal: ThemePalette, list: LinearLayout, query: String) {
        val reading = currentPanelTab == PanelTab.READING
        val rawItems = runCatching { core.library(reading, query) }.getOrElse {
            list.addView(emptyStateText(pal, "Не удалось открыть список"))
            return
        }
        val items = if (!reading && notesReversed) rawItems.reversed() else rawItems
        if (items.isEmpty()) {
            val label = when {
                query.isNotEmpty() -> "Ничего не найдено"
                reading -> "Сохраняйте страницы через меню «Для чтения»"
                callbacks.isCurrentTabPrivate() -> "Заметок пока нет"
                else -> "Нажмите ＋, чтобы создать заметку"
            }
            list.addView(emptyStateText(pal, label, if (reading) R.drawable.ic_read else R.drawable.ic_note))
            if (reading && query.isEmpty() && canSavePage()) {
                val saveBtn = buildMiniPill(pal, "Сохранить страницу", highlighted = true, endMargin = 0) {
                    saveCurrentPage()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        dp(42)
                    ).apply { gravity = Gravity.CENTER_HORIZONTAL }
                    setPadding(dp(20), 0, dp(20), 0)
                }
                list.addView(saveBtn)
            }
            return
        }
        val dates = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        for (item in items) {
            val url = item.url
            val name = item.text.lineSequence().first().ifBlank { url.orEmpty() }
            val details = url ?: dates.format(java.util.Date(item.updatedMs))
            list.addView(buildLinkCard(
                pal = pal,
                primary = name,
                secondary = details,
                leadingIcon = if (url == null) R.drawable.ic_note else R.drawable.ic_read,
                onOpen = {
                    if (url == null) editNote(item)
                    else {
                        closeAll()
                        callbacks.onOpenUrl(url)
                    }
                },
                onRemove = if (callbacks.isCurrentTabPrivate()) null else ({
                    confirmRemove(item)
                })
            ))
        }
    }

    private fun confirmRemove(item: LibraryItem) {
        if (callbacks.isCurrentTabPrivate()) return
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (item.url == null) "Удалить заметку?" else "Убрать из списка для чтения?")
            .setMessage(item.text.take(120).ifBlank { item.url.orEmpty() })
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                if (callbacks.isCoreOpen() && !callbacks.isCurrentTabPrivate()) {
                    runCatching { core.removeLibrary(item.id) }
                        .onSuccess { refreshPanel() }
                        .onFailure { message("Не удалось удалить запись") }
                }
            }.show()
        callbacks.trackDialog(dialog)
    }

    private fun editNote(item: LibraryItem?) {
        val readOnly = callbacks.isCurrentTabPrivate()
        if (readOnly && item == null) return
        val input = EditText(context).apply {
            hint = "Текст заметки"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            gravity = Gravity.TOP or Gravity.START
            minLines = 6
            maxLines = 14
            setPadding(dp(22), dp(14), dp(22), dp(14))
            background = null
            setText(item?.text.orEmpty())
            filters = arrayOf(android.text.InputFilter.LengthFilter(16000))
            if (readOnly) {
                keyListener = null
                isFocusable = false
            }
        }
        val builder = AlertDialog.Builder(context)
            .setTitle(if (item == null) "Новая заметка" else "Заметка")
            .setView(input)
            .setNegativeButton(if (readOnly) "Закрыть" else "Отмена", null)
        if (!readOnly) builder.setPositiveButton("Сохранить", null)
        val dialog = builder.create()
        if (readOnly) dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        callbacks.trackDialog(dialog)
        if (readOnly) return
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!callbacks.isCoreOpen() || callbacks.isCurrentTabPrivate()) return@setOnClickListener
            val text = input.text.toString().trim()
            if (text.isEmpty()) {
                input.error = "Введите текст"
                return@setOnClickListener
            }
            runCatching { core.saveNote(item?.id, text) }.onSuccess {
                dialog.dismiss()
                if (item == null) filter?.text?.clear()
                refreshPanel()
                panelScroll?.scrollTo(0, 0)
            }.onFailure { input.error = "Не удалось сохранить заметку" }
        }
    }

    private fun sheet(title: String) = PlumeSheet(
        context, ThemePalette.from(callbacks.currentTheme()), title,
        callbacks.isCurrentTabPrivate(), callbacks::trackDialog
    ).apply { insets(topInset, bottomInset, leftInset, rightInset) }

    private fun changeSiteAccess(id: String, name: String, patterns: List<String>, grant: Boolean) {
        if (patterns.isEmpty()) return
        val applyChange = {
            callbacks.onSetExtensionOptionalAccess(id, emptyArray(), patterns.toTypedArray(), grant)
        }
        if (patterns.size == 1 && !isBroadOriginPattern(patterns.first())) {
            applyChange()
            return
        }
        val display = patterns.joinToString("\n") {
            org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(it, 255)
        }
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (grant) "Выдать широкий доступ?" else "Отозвать доступ?")
            .setMessage("«$name»\n$display\n\nИзменение затронет все сайты, подходящие под эти шаблоны.")
            .setPositiveButton(if (grant) "Разрешить" else "Отозвать") { _, _ -> applyChange() }
            .setNegativeButton("Отмена", null)
            .create()
        if (callbacks.isCurrentTabPrivate()) dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        callbacks.trackDialog(dlg)
        dlg.show()
    }

    fun openExtensions() {
        val live = callbacks.listLiveExtensions().associateBy { it.id }
        val saved = core.listExtensions().first.associateBy { it.extId }
        val quick = sheet("Расширения")
        quick.addButton { addSources() }
        val host = callbacks.currentHost()
        val currentUrl = callbacks.currentUrl()
        val isStore = isStoreHost(currentUrl)
        val isPriv = callbacks.isCurrentTabPrivate()
        val safeHost = host?.let { org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(it, 80) }
        val captionText = when {
            isPriv -> "В приватных вкладках работают только разрешённые расширения"
            safeHost == null -> "На стартовой странице расширения неактивны"
            isStore -> "На страницах магазинов доступ ограничен браузером"
            else -> "Сайт: $safeHost · Обязательный доступ задан манифестом"
        }
        quick.caption(captionText)
        val shieldState = runCatching { core.getShieldState(null) }.getOrNull()
        val shieldOn = shieldState?.enabled == true
        val shieldRules = shieldState?.ruleCount ?: 0
        quick.switchRow(
            label = "Quell Shield (Adblock)",
            image = R.drawable.ic_shield,
            checked = shieldOn,
            detail = if (shieldOn) "Встроенный · $shieldRules правил" else "Выключен",
            onLabelClick = { openShieldSheet() }
        ) { _ ->
            val updated = core.toggleShieldGlobal()
            callbacks.onShieldStateChanged(updated, reloadActivePage = true)
            openExtensions()
        }
        val darkOn = callbacks.isDarkReaderEnabled()
        quick.switchRow(
            label = "Quell Dark Reader",
            image = R.drawable.ic_palette,
            checked = darkOn,
            detail = callbacks.darkReaderSummary().ifBlank { if (darkOn) "Встроенный · Вкл" else "Встроенный · Выкл" },
            onLabelClick = { callbacks.onOpenDarkReader() }
        ) { next ->
            callbacks.onToggleDarkReader(next)
            openExtensions()
        }
        quick.divider()
        quick.row("Пользовательские скрипты", R.drawable.ic_script,
            if (isPriv) "Только в обычных вкладках" else "Открыть панель"
        ) { callbacks.onOpenUserScripts(true) }
        val pins = core.preferences().pinned
        for (id in (live.keys + saved.keys).sortedByDescending { it in pins }) {
            val info = live[id]
            val enabled = info?.enabled ?: saved[id]?.enabled ?: false
            val allowed = !isPriv || info?.allowedInPrivateBrowsing == true
            val name = org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(
                info?.name?.ifBlank { null } ?: saved[id]?.name ?: id, 80
            )
            // Explain a separate desktop origin without granting it on the mobile site.
            val desktopOnly = if (safeHost?.startsWith("m.") == true && currentUrl != null && !isStore) {
                val desktop = "https://www." + safeHost.removePrefix("m.") + "/"
                val origins = info?.requiredOrigins.orEmpty() + info?.optionalOrigins.orEmpty() +
                    info?.grantedOptionalOrigins.orEmpty()
                origins.none { matchesOriginForUrl(it, currentUrl) } &&
                    origins.any { matchesOriginForUrl(it, desktop) }
            } else false
            val status = when {
                !enabled -> "Выключено"
                !allowed -> "Недоступно в приватном режиме"
                desktopOnly -> "Для www." + safeHost?.removePrefix("m.") + " · попробуйте версию для ПК"
                currentUrl != null && info?.hasAction == true -> "Открыть расширение"
                !info?.optionsPageUrl.isNullOrBlank() -> "Параметры расширения"
                else -> "Управление"
            }
            val matchingOptOrigins = if (enabled && allowed && currentUrl != null && !isStore) {
                (info?.optionalOrigins.orEmpty() + info?.grantedOptionalOrigins.orEmpty()).distinct()
                    .filter { matchesOriginForUrl(it, currentUrl) }
                    .sortedBy { originBroadnessScore(it) }
            } else emptyList()
            val matchingOptOrigin = matchingOptOrigins.firstOrNull()
            if (matchingOptOrigin != null && info != null) {
                val granted = matchingOptOrigins.filter { it in info.grantedOptionalOrigins }
                val coveringGranted = granted.isNotEmpty()
                val affected = granted.ifEmpty { listOf(matchingOptOrigin) }
                val isBroad = affected.any { isBroadOriginPattern(it) }
                val safeOrigin = affected.joinToString(", ", limit = 6) {
                    org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(it, 100)
                }
                val detailText = if (isBroad) "Широкий доступ ($safeOrigin)" else "Доп. доступ: $safeOrigin"
                quick.switchRow(
                    label = name,
                    image = if (id in pins) R.drawable.ic_pin else R.drawable.ic_modules,
                    checked = coveringGranted,
                    detail = detailText,
                    enabled = extBusyStatus == null,
                    bitmap = info.iconBitmap,
                    onLabelClick = {
                        openExtensionActionOrDetails(id, info)
                    },
                    onDelete = { confirmUninstallExtension(id, name) }
                ) { grant ->
                    changeSiteAccess(id, name, affected, grant)
                }
            } else {
                quick.switchRow(
                    label = name,
                    image = if (id in pins) R.drawable.ic_pin else R.drawable.ic_modules,
                    checked = enabled,
                    detail = status,
                    enabled = extBusyStatus == null,
                    bitmap = info?.iconBitmap,
                    onLabelClick = {
                        openExtensionActionOrDetails(id, info)
                    },
                    onDelete = { confirmUninstallExtension(id, name) }
                ) { next ->
                    callbacks.onToggleExtension(id, next)
                }
            }
        }
        quick.row("Управление расширениями", R.drawable.ic_modules,
            extBusyStatus ?: if (live.isEmpty() && saved.isEmpty()) "Нет установленных расширений" else null
        ) { openPanel(PanelTab.EXTENSIONS) }
        quick.show(atTop = callbacks.currentTheme().barPosition != "bottom")
    }

    private val restrictedHosts = setOf(
        "accounts-static.cdn.mozilla.net", "accounts.firefox.com",
        "addons.cdn.mozilla.net", "addons.mozilla.org",
        "api.accounts.firefox.com", "content.cdn.mozilla.net",
        "discovery.addons.mozilla.org", "oauth.accounts.firefox.com",
        "profile.accounts.firefox.com", "support.mozilla.org",
        "sync.services.mozilla.com", "chromewebstore.google.com",
        "chrome.google.com"
    )

    private fun isStoreHost(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val host = try { java.net.URI(rawUrl).host?.trimEnd('.')?.lowercase() } catch (_: Exception) { null } ?: return false
        return host in restrictedHosts
    }

    private fun extractOriginHost(pattern: String): String {
        val authority = pattern.trim().lowercase().substringAfter("://", "").substringBefore('/')
        return if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end != -1) authority.substring(1, end).trimEnd('.') else authority.trimEnd('.')
        } else {
            authority.substringBefore(':').trimEnd('.')
        }
    }

    private fun isBroadOriginPattern(pattern: String): Boolean {
        val p = pattern.trim().lowercase()
        if (p == "<all_urls>" || p == "*://*/*" || p == "http://*/*" || p == "https://*/*") return true
        val host = extractOriginHost(p)
        return host == "*" || host.startsWith("*.")
    }

    private fun originBroadnessScore(pattern: String): Int {
        val p = pattern.trim().lowercase()
        val host = extractOriginHost(p)
        return when {
            p == "<all_urls>" || p == "*://*/*" || (host == "*" && p.startsWith("*://")) -> 3
            p == "http://*/*" || p == "https://*/*" || host == "*" -> 2
            host.startsWith("*.") -> 1
            else -> 0
        }
    }

    private fun matchesOriginForUrl(pattern: String, rawUrl: String): Boolean {
        val parsed = try { java.net.URI(rawUrl) } catch (_: Exception) { return false }
        val scheme = parsed.scheme?.lowercase() ?: return false
        val host = parsed.host?.trim()?.trimStart('[')?.trimEnd(']')?.trimEnd('.')?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val p = pattern.trim().lowercase()
        if (p == "<all_urls>") return true
        if (!p.contains("://")) return false
        val patScheme = p.substringBefore("://")
        if (patScheme != "*" && patScheme != scheme) return false
        val rest = p.substringAfter("://")
        val authority = rest.substringBefore('/')
        val patPath = if ('/' in rest) "/" + rest.substringAfter('/') else "/*"
        val (patHostRaw, patPortRaw) = if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end == -1) return false
            val h = authority.substring(1, end)
            val after = authority.substring(end + 1)
            h to if (after.startsWith(":")) after.drop(1) else ""
        } else if (':' in authority) {
            authority.substringBefore(':') to authority.substringAfter(':')
        } else {
            authority to ""
        }
        val patHost = patHostRaw.trimEnd('.')
        val hostOk = when {
            patHost == "*" -> true
            patHost.startsWith("*.") -> {
                val root = patHost.removePrefix("*.")
                host == root || host.endsWith(".$root")
            }
            else -> host == patHost
        }
        if (!hostOk) return false
        if (patPortRaw.isNotEmpty() && patPortRaw != "*") {
            val reqPort = if (parsed.port > 0) parsed.port else if (scheme == "https") 443 else 80
            if (patPortRaw.toIntOrNull() != reqPort) return false
        }
        if (patPath != "/*") {
            val reqPath = parsed.rawPath.orEmpty().ifEmpty { "/" }.lowercase()
            if (patPath == "/") {
                if (reqPath != "/") return false
            } else if (!matchWildcard(patPath, reqPath)) {
                return false
            }
        }
        return true
    }

    private fun matchWildcard(pattern: String, text: String): Boolean {
        var pi = 0
        var ti = 0
        var starIdx = -1
        var matchIdx = 0
        while (ti < text.length) {
            if (pi < pattern.length && pattern[pi] == '*') {
                while (pi < pattern.length && pattern[pi] == '*') pi++
                if (pi == pattern.length) return true
                starIdx = pi - 1
                matchIdx = ti
            } else if (pi < pattern.length && pattern[pi] == text[ti]) {
                pi++
                ti++
            } else if (starIdx != -1) {
                pi = starIdx + 1
                matchIdx++
                ti = matchIdx
            } else {
                return false
            }
        }
        while (pi < pattern.length && pattern[pi] == '*') pi++
        return pi == pattern.length
    }

    private fun addSources() {
        if (extBusyStatus != null) {
            message(extBusyStatus!!)
            return
        }
        val sources = sheet("Добавить расширение")
        fun store(url: String) {
            closeAll()
            callbacks.onOpenUrl(url)
        }
        sources.row("Магазин Firefox", R.drawable.ic_globe, "addons.mozilla.org") { store(StorePage.FIREFOX) }
        sources.row("Магазин Chrome", R.drawable.ic_globe, "chromewebstore.google.com") { store(StorePage.CHROME) }
        sources.row("Из файла", R.drawable.ic_file, "Файлы .xpi и .crx") { callbacks.onPickExtensionFile() }
        sources.show()
    }

    private fun extensionAction(pal: ThemePalette, label: String, onClick: () -> Unit) =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(pal.textPrimary)
            background = cardDrawable(pal, false)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = cardLayoutParams()
            setOnClickListener { onClick() }
        }

    private fun confirmUninstallExtension(extId: String, name: String) {
        if (extBusyStatus != null) {
            message(extBusyStatus!!)
            return
        }
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Удалить расширение?")
            .setMessage("«$name» будет удалено из Quell.")
            .setPositiveButton("Удалить") { _, _ ->
                if (callbacks.isCoreOpen()) callbacks.onUninstallExtension(extId)
            }
            .setNegativeButton("Отмена", null).create()
        if (callbacks.isCurrentTabPrivate()) dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        dlg.show()
        callbacks.trackDialog(dlg)
    }

    private fun buildBuiltinModuleCard(
        pal: ThemePalette,
        iconRes: Int,
        title: String,
        subtitle: String,
        checked: Boolean,
        onClick: () -> Unit,
        onToggle: (Boolean) -> Unit
    ): View = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(13), dp(10), dp(10), dp(10))
        background = cardDrawable(pal, false)
        layoutParams = cardLayoutParams()
        setOnClickListener { onClick() }
        addView(ImageView(context).apply {
            setImageResource(iconRes)
            setColorFilter(if (checked) pal.accent else pal.textMuted)
        }, dp(26), dp(26))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(6), dp(4))
            addView(TextView(context).apply {
                text = title
                textSize = 15f
                setTextColor(pal.textPrimary)
            })
            addView(TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(pal.textMuted)
            })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(android.widget.Switch(context).apply {
            isChecked = checked
            PlumeSheet.styleSwitch(this, pal, checked)
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            contentDescription = title
            setOnCheckedChangeListener { _, next ->
                if (next != checked) onToggle(next)
            }
        })
    }

    private fun renderExtensionsTab(pal: ThemePalette, list: LinearLayout, query: String) {
        val saved = core.listExtensions().first.associateBy { it.extId }
        val live = callbacks.listLiveExtensions().associateBy { it.id }
        val pins = core.preferences().pinned
        extBusyStatus?.let { list.addView(emptyStateText(pal, it)) }

        val shieldState = runCatching { core.getShieldState(null) }.getOrNull()
        val shieldOn = shieldState?.enabled == true
        val shieldRules = shieldState?.ruleCount ?: 0
        val builtinShield = buildBuiltinModuleCard(
            pal, R.drawable.ic_shield, "Quell Shield (Adblock)",
            if (shieldOn) "Встроенный · $shieldRules правил" else "Встроенный · Выключен",
            shieldOn,
            onClick = { openShieldSheet { openPanel(PanelTab.EXTENSIONS) } },
            onToggle = { _ ->
                val updated = core.toggleShieldGlobal()
                callbacks.onShieldStateChanged(updated, reloadActivePage = true)
                refreshExtensionsIfVisible()
            }
        )
        val darkOn = callbacks.isDarkReaderEnabled()
        val builtinDark = buildBuiltinModuleCard(
            pal, R.drawable.ic_palette, "Quell Dark Reader",
            callbacks.darkReaderSummary().ifBlank { if (darkOn) "Встроенный · Вкл" else "Встроенный · Выкл" },
            darkOn,
            onClick = { callbacks.onOpenDarkReader() },
            onToggle = { next ->
                callbacks.onToggleDarkReader(next)
                refreshExtensionsIfVisible()
            }
        )
        list.addView(builtinShield)
        list.addView(builtinDark)
        val cards = (live.keys + saved.keys).sortedByDescending { it in pins }.map { id ->
            val info = live[id]
            val record = saved[id]
            val name = org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(
                info?.name?.takeIf { it.isNotBlank() } ?: record?.name ?: id, 80
            )
            val card = buildInstalledExtensionCard(pal, id, name, info, record, id in pins)
            list.addView(card)
            name to card
        }
        val empty = if (cards.isEmpty()) emptyStateText(pal,
            "Пока нет расширений. Нажмите ＋, чтобы добавить первое.", R.drawable.ic_modules
        ).also { list.addView(it) } else null
        val noMatches = emptyStateText(pal, "Ничего не найдено", R.drawable.ic_modules)
        list.addView(noMatches)
        val scripts = extensionAction(pal, "Пользовательские скрипты") {
            closeAll()
            callbacks.onOpenUserScripts(false)
        }
        val install = extensionAction(pal, "Установить по ссылке или ID") {
            val input = EditText(context).apply {
                hint = "Ссылка, AMO slug или Chrome ID"
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
            }
            val dialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Установка по ссылке").setView(input)
                .setPositiveButton("Проверить") { _, _ -> callbacks.onInstallExtensionInput(input.text.toString().trim()) }
                .setNegativeButton("Отмена", null).create()
            if (callbacks.isCurrentTabPrivate()) dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            callbacks.trackDialog(dialog)
            dialog.show()
        }
        list.addView(scripts)
        list.addView(install)

        // Rebuild on registry/theme changes only. Typing reuses the visible panel's snapshot.
        filterExtensions = { term ->
            var found = false
            for ((name, card) in cards) {
                val match = name.contains(term, ignoreCase = true)
                card.visibility = if (match) View.VISIBLE else View.GONE
                if (match) found = true
            }
            val actions = if (term.isEmpty()) View.VISIBLE else View.GONE
            empty?.visibility = actions
            scripts.visibility = actions
            install.visibility = actions
            noMatches.visibility = if (!found && term.isNotEmpty()) View.VISIBLE else View.GONE
        }
        filterExtensions?.invoke(query)
    }

    private fun showExtensionDetails(extId: String) {
        if (!callbacks.isCoreOpen()) return
        val live = callbacks.listLiveExtensions().firstOrNull { it.id == extId }
        val saved = core.listExtensions().first.firstOrNull { it.extId == extId }
        if (live == null && saved == null) return
        val name = org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(
            live?.name?.takeIf { it.isNotBlank() } ?: saved?.name ?: extId, 80
        )
        val enabled = live?.enabled ?: saved?.enabled ?: false
        val pinned = extId in core.preferences().pinned
        val allowed = !callbacks.isCurrentTabPrivate() || live?.allowedInPrivateBrowsing == true
        val detail = sheet(name)
        val version = live?.version?.ifBlank { null } ?: saved?.version.orEmpty()
        detail.caption(listOf(version, extensionSource(saved)).filter { it.isNotBlank() }.joinToString(" · "))
        if (saved?.convertedFromCrx == true) {
            val level = when (saved.compatibility) {
                "full" -> "полная"
                "partial" -> "частичная"
                else -> "ограниченная"
            }
            detail.caption("Совместимость с GeckoView — $level")
        }
        saved?.warnings?.forEach { warning -> detail.caption(warning) }
        if (!allowed) detail.caption("Недоступно в приватном режиме")
        if (callbacks.currentUrl() != null && allowed && enabled && live?.hasAction == true) {
            detail.row("Открыть панель", R.drawable.ic_modules) {
                callbacks.onTriggerExtensionAction(extId)
            }
        }
        if (allowed && enabled && !live?.optionsPageUrl.isNullOrBlank()) {
            detail.row("Параметры расширения", R.drawable.ic_prefs) {
                callbacks.onOpenExtensionOptions(extId)
            }
        }
        detail.divider()
        detail.switchRow(
            label = if (enabled) "Включено" else "Выключено",
            image = R.drawable.ic_modules,
            checked = enabled,
            detail = "Для всех сайтов",
            enabled = extBusyStatus == null
        ) { next -> callbacks.onToggleExtension(extId, next) }
        if (live != null) {
            val incognitoForbidden = live.incognitoMode.equals("not_allowed", ignoreCase = true)
            detail.switchRow(
                label = "В приватных вкладках",
                image = R.drawable.ic_private,
                checked = live.allowedInPrivateBrowsing,
                detail = if (incognitoForbidden) "Запрещено манифестом расширения" else "Разрешает запуск в приватном режиме",
                enabled = !incognitoForbidden
            ) { allow -> callbacks.onSetExtensionPrivateAllowed(extId, allow) }
        }
        if (live != null && (live.optionalOrigins.isNotEmpty() || live.grantedOptionalOrigins.isNotEmpty())) {
            detail.divider()
            detail.caption("Дополнительный доступ к сайтам")
            for (origin in (live.optionalOrigins + live.grantedOptionalOrigins).distinct()) {
                val granted = origin in live.grantedOptionalOrigins
                detail.switchRow(
                    label = org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(origin, 80),
                    image = R.drawable.ic_globe,
                    checked = granted,
                    detail = if (granted) "Разрешено" else "Не разрешено"
                ) { next ->
                    changeSiteAccess(extId, name, listOf(origin), next)
                }
            }
        }
        val allOptPerms = live?.let { (it.optionalPermissions + it.grantedOptionalPermissions).distinct() }.orEmpty()
        if (allOptPerms.isNotEmpty()) {
            detail.divider()
            detail.caption("Дополнительные разрешения")
            for (perm in allOptPerms) {
                val granted = perm in live!!.grantedOptionalPermissions
                detail.switchRow(
                    label = org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(perm, 80),
                    image = R.drawable.ic_shield,
                    checked = granted,
                    detail = if (granted) "Выдано" else "Не выдано"
                ) { next ->
                    callbacks.onSetExtensionOptionalAccess(extId, arrayOf(perm), emptyArray(), next)
                }
            }
        }
        if (live != null && live.requiredOrigins.isNotEmpty()) {
            detail.divider()
            detail.caption(
                "Обязательный доступ: ${live.requiredOrigins.take(6).joinToString(", ") { org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(it, 60) }}" +
                    if (live.requiredOrigins.size > 6) " (+${live.requiredOrigins.size - 6})" else ""
            )
            detail.caption("Задано манифестом расширения — GeckoView не позволяет отключать обязательные сайты по одному.")
        }
        if (saved != null) {
            detail.row(if (pinned) "Открепить" else "В начало списка", R.drawable.ic_pin) {
                runCatching { core.pinExtension(extId, !pinned) }
                    .onSuccess { refreshExtensionsIfVisible() }
                    .onFailure { message("Не удалось изменить порядок") }
            }
        }
        detail.row("Удалить расширение", R.drawable.ic_trash, danger = true) {
            if (extBusyStatus != null) {
                message(extBusyStatus!!)
                return@row
            }
            val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Удалить расширение?")
                .setMessage("«$name» будет удалено из Quell.")
                .setPositiveButton("Удалить") { _, _ ->
                    if (callbacks.isCoreOpen()) callbacks.onUninstallExtension(extId)
                }
                .setNegativeButton("Отмена", null).create()
            if (callbacks.isCurrentTabPrivate()) dlg.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            dlg.show()
            callbacks.trackDialog(dlg)
        }
        detail.show()
    }

    private fun extensionSource(saved: ExtensionRecord?) = when (saved?.source) {
        "crx" -> "Chrome Web Store"
        "local_xpi" -> "Из файла"
        "amo" -> "Firefox Add-ons"
        else -> "GeckoView"
    }

    private fun openExtensionActionOrDetails(extId: String, info: UserExtensionInfo?) {
        when {
            info?.enabled != true || (callbacks.isCurrentTabPrivate() && !info.allowedInPrivateBrowsing) ->
                showExtensionDetails(extId)
            info.hasAction && callbacks.currentUrl() != null -> callbacks.onTriggerExtensionAction(extId)
            !info.optionsPageUrl.isNullOrBlank() -> callbacks.onOpenExtensionOptions(extId)
            else -> showExtensionDetails(extId)
        }
    }

    private fun buildInstalledExtensionCard(
        pal: ThemePalette,
        extId: String,
        name: String,
        live: UserExtensionInfo?,
        saved: ExtensionRecord?,
        pinned: Boolean
    ): View {
        val enabled = live?.enabled ?: saved?.enabled ?: false
        return LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(10), dp(10), dp(10))
            background = cardDrawable(pal, false)
            layoutParams = cardLayoutParams()
            setOnClickListener { openExtensionActionOrDetails(extId, live) }
            addView(ImageView(context).apply {
                val bmp = live?.iconBitmap
                if (bmp != null) {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    alpha = if (enabled) 1f else 0.45f
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(v: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, v.width, v.height, dp(6).toFloat())
                        }
                    }
                } else {
                    setImageResource(if (pinned) R.drawable.ic_pin else R.drawable.ic_modules)
                    setColorFilter(if (enabled) pal.textPrimary else pal.textMuted)
                }
                if (pinned) contentDescription = "Закреплено"
            }, dp(28), dp(28))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(4), dp(6), dp(4))
                addView(TextView(context).apply {
                    text = name
                    textSize = 15f
                    setTextColor(pal.textPrimary)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                addView(TextView(context).apply {
                    text = extensionSource(saved) + if (enabled) " · Включено" else " · Выключено"
                    textSize = 12f
                    setTextColor(pal.textMuted)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_trash)
                setColorFilter(Color.parseColor("#FFF08181"))
                setPadding(dp(11), dp(11), dp(11), dp(11))
                contentDescription = "Удалить: $name"
                setOnClickListener { confirmUninstallExtension(extId, name) }
            }, dp(44), dp(44))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_menu_dots)
                setColorFilter(pal.textPrimary)
                setPadding(dp(11), dp(11), dp(11), dp(11))
                contentDescription = "Управление: $name"
                setOnClickListener { showExtensionDetails(extId) }
            }, dp(42), dp(42))
            addView(android.widget.Switch(context).apply {
                isChecked = enabled
                PlumeSheet.styleSwitch(this, pal, enabled)
                minimumWidth = dp(48)
                contentDescription = "Включить $name для всех сайтов"
                isEnabled = extBusyStatus == null
                minimumHeight = dp(48)
                var reverting = false
                setOnCheckedChangeListener { button, isNowChecked ->
                    if (reverting || isNowChecked == enabled) return@setOnCheckedChangeListener
                    // Show only the state confirmed by Gecko, including after a failed change.
                    reverting = true
                    button.isChecked = enabled
                    reverting = false
                    callbacks.onToggleExtension(extId, isNowChecked)
                }
            })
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

    fun openShieldSheet(onBack: (() -> Unit)? = null) {
        panelOnBack = null
        hidePanel()
        if (shieldOverlay == null) buildShieldOverlay()
        shieldOnBack = onBack
        refreshShieldSheet()
        shieldOverlay?.visibility = View.VISIBLE
        callbacks.onVisibilityChanged(true)
    }

    private fun buildShieldOverlay() {
        val pal = ThemePalette.from(callbacks.currentTheme())
        val overlay = FrameLayout(context).apply {
            setBackgroundColor(pal.sheetBase)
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
        val backBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron_left)
            contentDescription = "Назад в настройки"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            visibility = View.GONE
            setOnClickListener { navigateBack() }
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
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener {
                shieldOnBack = null
                overlay.visibility = View.GONE
                callbacks.onVisibilityChanged(isAnyVisible())
            }
        }
        header.addView(backBtn)
        header.addView(title)
        header.addView(closeBtn)
        col.addView(header)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(24))
        }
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
        shieldBack = backBtn
        shieldTitle = title
        shieldClose = closeBtn
        shieldBody = body
    }

    private fun refreshShieldSheet() {
        val body = shieldBody ?: return
        val pal = ThemePalette.from(callbacks.currentTheme())
        shieldOverlay?.setBackgroundColor(pal.sheetBase)
        shieldBack?.visibility = if (shieldOnBack != null) View.VISIBLE else View.GONE
        shieldBack?.setColorFilter(pal.textPrimary)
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
                callbacks.isCurrentTabPrivate() && state.hostWhitelisted -> "Исключение только на эту приватную сессию"
                state.hostWhitelisted -> "Сайт в исключениях"
                callbacks.isCurrentTabPrivate() -> "Приватный режим: изменение не сохраняется на диск"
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

        // Site permissions manager (backed by GeckoView StorageController)
        body.addView(
            buildActionCard(
                pal = pal,
                title = "Разрешения сайтов",
                subtitle = "Просмотр и отзыв сохранённых разрешений (геолокация, уведомления, автозвук, хранилище и др.)",
                pillText = "Открыть",
                onClick = { openSitePermissionsDialog() }
            )
        )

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

        val paused = core.preferences().pauseHistory
        body.addView(buildToggleCard(pal, "Запоминать страницы",
            if (paused) "История приостановлена. Открытые вкладки сохраняются."
            else "Только в обычных вкладках", !paused) {
            core.pauseHistory(!paused)
            refreshShieldSheet()
        })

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
                    "До 2 живых вкладок, Fission выкл (ниже изоляция). Нажмите для «Баланс»"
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

    private fun styleCapsuleTab(pal: ThemePalette, btn: ImageView, active: Boolean) {
        btn.isSelected = active
        if (active) {
            btn.setColorFilter(pal.accentOn)
            btn.background = GradientDrawable().apply {
                setColor(pal.accent)
                cornerRadius = dp(999).toFloat()
            }
        } else {
            btn.setColorFilter(pal.textMuted)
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

    private fun openSitePermissionsDialog() {
        callbacks.onListSitePermissions { perms ->
            if (!callbacks.isCoreOpen() || shieldOverlay?.visibility != View.VISIBLE) return@onListSitePermissions
            val permsSheet = sheet("Разрешения сайтов")
            if (perms.isEmpty()) {
                permsSheet.caption("Сохранённых разрешений сайтов пока нет.")
            } else {
                permsSheet.caption("Нажмите на запись, чтобы сбросить разрешение к повторному запросу.")
                for (perm in perms) {
                    val label = when (perm.permission) {
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> "Геолокация"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "Уведомления"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> "Постоянное хранилище"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_XR -> "XR / VR-устройства"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> "Автовоспроизведение без звука"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE -> "Автозвук"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS -> "DRM-медиа"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_TRACKING -> "Исключение трекинга"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS -> "Доступ к хранилищу (cookies)"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_LOCAL_DEVICE_ACCESS -> "Локальные устройства"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.PERMISSION_LOCAL_NETWORK_ACCESS -> "Локальная сеть"
                        else -> "Разрешение #${perm.permission}"
                    }
                    val stateText = when (perm.value) {
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW -> "Разрешено"
                        org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY -> "Запрещено"
                        else -> "Запрашивать"
                    }
                    val cleanUri = org.quell.browser.gecko.GeckoHost.stripControlsAndBidi(perm.uri, 80)
                    permsSheet.row(cleanUri, R.drawable.ic_shield, "$label · $stateText") {
                        callbacks.onResetSitePermission(perm) { ok ->
                            message(if (ok) "Разрешение сброшено" else "Не удалось сбросить разрешение")
                        }
                    }
                }
            }
            permsSheet.show()
        }
    }

    private fun buildLinkCard(
        pal: ThemePalette,
        primary: String,
        secondary: String,
        leadingIcon: Int? = null,
        onOpen: () -> Unit,
        onRemove: (() -> Unit)?
    ): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(if (leadingIcon != null) 12 else 16), dp(10), dp(10), dp(10))
        background = cardDrawable(pal, false)
        layoutParams = cardLayoutParams()
        setOnClickListener { onOpen() }

        if (leadingIcon != null) {
            addView(ImageView(context).apply {
                setImageResource(leadingIcon)
                setColorFilter(pal.textMuted)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) }
            })
        }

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
                contentDescription = "Удалить запись"
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                setOnClickListener { onRemove() }
            })
        }
    }

    private fun emptyStateText(pal: ThemePalette, msg: String, iconRes: Int? = null): View {
        if (iconRes == null) {
            return TextView(context).apply {
                text = msg
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(40), dp(20), dp(40))
            }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(44), dp(24), dp(28))
            addView(FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(pal.cardBase)
                    setStroke(dp(1), pal.dividerStrong)
                }
                addView(ImageView(context).apply {
                    setImageResource(iconRes)
                    setColorFilter(pal.textMuted)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                }, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(84), dp(84)).apply { bottomMargin = dp(18) })
            addView(TextView(context).apply {
                text = msg
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
            })
        }
    }

    private fun cardDrawable(pal: ThemePalette, highlighted: Boolean): GradientDrawable = GradientDrawable().apply {
        setColor(pal.cardBase)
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
