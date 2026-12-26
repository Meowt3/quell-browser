package org.quell.browser.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.quell.browser.core.BrowserCore
import org.quell.browser.core.PrivacyConfig
import org.quell.browser.core.ShieldState
import org.quell.browser.core.ThemeConfig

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
                list.addView(
                    buildInfoCard(
                        pal = pal,
                        primary = "Магазины Firefox (.xpi) и Chrome (.crx)",
                        secondary = "Установка сторонних расширений подключается в Фазе 4 (0 лишних процессов сейчас)."
                    )
                )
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
