package org.quell.browser

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.mozilla.geckoview.GeckoView
import org.quell.browser.core.BrowserCore
import org.quell.browser.core.ShieldState
import org.quell.browser.core.SuggestionItem
import org.quell.browser.core.TabRecord
import org.quell.browser.gecko.GeckoHost
import org.quell.browser.ui.QuellOverlays
import java.io.File

/**
 * Quell Browser MainActivity — Phase 1 Vertical Slice.
 *
 * UI design strictly follows the approved Demo 5 specification:
 *  - Dark matte grey default wallpaper + centered translucent Orbit Plume watermark
 *  - Pure white (#FFFFFF) default accent
 *  - Transparent top capsule omnibox + 2 circular buttons (Modules, Menu) — zero third-party logos
 *  - Floating translucent 5-icon bottom capsule dock (no highlight bubble on Search)
 *  - Translucent search overlay with 52dp capsule + uniform 52dp segmented suggestion blocks (3dp gaps)
 *  - Zero demo/placeholder data: all state originates strictly from Rust SQLite core.
 */
class MainActivity : Activity(), GeckoHost.Callbacks {

    private lateinit var core: BrowserCore
    private lateinit var geckoHost: GeckoHost
    private lateinit var overlays: QuellOverlays
    private var geckoView: GeckoView? = null

    private lateinit var rootContainer: FrameLayout
    private lateinit var defaultLogoGroup: LinearLayout
    private lateinit var geckoContainer: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var urlCapsule: LinearLayout
    private lateinit var urlDisplay: TextView
    private lateinit var btnModules: ImageButton
    private lateinit var btnMenu: ImageButton
    private lateinit var pageProgress: ProgressBar
    private lateinit var bottomDock: LinearLayout
    private lateinit var navPanel: ImageButton
    private lateinit var navBack: ImageButton
    private lateinit var navSearch: ImageButton
    private lateinit var navForward: ImageButton
    private lateinit var navTabs: FrameLayout
    private lateinit var tabCountBadge: TextView

    private lateinit var searchOverlay: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var btnCloseSearch: TextView
    private lateinit var suggestionsList: LinearLayout

    private var tabsOverlay: FrameLayout? = null
    private var tabsContentCol: LinearLayout? = null
    private var tabsListContainer: LinearLayout? = null

    private var activeTab: TabRecord? = null
    private var currentPreset: String = "min_ram"
    private var shieldEnabled: Boolean = true
    private var shieldWhitelist: Set<String> = emptySet()
    private var shieldTotalBlocked: Long = 0L
    private var shieldDirty: Boolean = false
    private val tabTitles = HashMap<Long, String>()
    private val tabUrls = HashMap<Long, String>()
    private val tabAudioPlaying = HashMap<Long, Boolean>()
    private val lastRecoveryMs = HashMap<Long, Long>()
    private var isDestroyedFlag: Boolean = false
    private var isFullScreen: Boolean = false
    private var statusBarInsetPx: Int = 0
    private var navBarInsetPx: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureEdgeToEdge()
        setContentView(R.layout.activity_main)

        bindViews()
        setupInsets()

        val dbFile = File(filesDir, "quell.db")
        core = BrowserCore(dbFile.absolutePath)
        val boot = core.bootstrap()
        activeTab = boot.activeTab
        currentPreset = boot.preset
        shieldEnabled = boot.shieldEnabled
        shieldWhitelist = parseWhitelist(boot.shieldExportJson)
        shieldTotalBlocked = boot.shieldTotalBlocked

        geckoHost = GeckoHost(this, boot.geckoConfigYaml, boot.shieldExportJson, this)
        overlays = QuellOverlays(this, rootContainer, core, object : QuellOverlays.Callbacks {
            override fun onOpenUrl(url: String) = navigateInput(url)
            override fun onShieldStateChanged(state: ShieldState, reloadActivePage: Boolean) {
                shieldEnabled = state.enabled
                shieldWhitelist = parseWhitelist(state.exportJson)
                shieldTotalBlocked = state.totalBlocked
                shieldDirty = false
                geckoHost.updateShieldConfig(state.exportJson)
                activeTab?.let { tab ->
                    geckoHost.setTrackingProtection(tab.id, isProtectionEnabledForUrl(tab.url))
                    if (reloadActivePage && !tab.url.isNullOrBlank()) {
                        geckoHost.reload(tab.id)
                    }
                }
            }
            override fun onRamPresetSelected(preset: String) {
                currentPreset = preset
                val yaml = core.setRamPreset(preset)
                geckoHost.persistConfigYaml(yaml)
                Toast.makeText(
                    this@MainActivity,
                    "Режим ОЗУ сохранён (Fission применится при следующем запуске)",
                    Toast.LENGTH_SHORT
                ).show()
            }
            override fun currentHost(): String? = activeTab?.url?.let { extractCleanHost(it) }
            override fun activeSessionCount(): Int = geckoHost.activeSessionCount()
            override fun totalTabCount(): Int = core.listTabs(true).size
            override fun currentPreset(): String = currentPreset
            override fun isCoreOpen(): Boolean = !isDestroyedFlag && core.isOpen()
            override fun onVisibilityChanged(anyVisible: Boolean) = syncChromeVisibility()
        })

        wireControls()
        registerBackNavigation()
        renderActiveTab(boot.activeTab, boot.tabCount)

        // Handle incoming ACTION_VIEW intent if launched from an external link,
        // otherwise restore active tab lazily ONLY if it has a URL (zero Gecko on blank New Tab).
        handleIntentNavigation(intent, isLaunch = true, boot = boot)
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentNavigation(intent, isLaunch = false, boot = null)
    }

    private fun handleIntentNavigation(
        intent: android.content.Intent?,
        isLaunch: Boolean,
        boot: org.quell.browser.core.BootstrapState?
    ) {
        val incoming = intent?.dataString
        if (!incoming.isNullOrBlank()) {
            if (searchOverlay.visibility == View.VISIBLE) closeSearchOverlay()
            if (tabsOverlay?.visibility == View.VISIBLE) closeTabsOverlay()
            if (overlays.isAnyVisible()) overlays.closeAll()
            if (isFullScreen) {
                activeTab?.let { geckoHost.exitFullScreen(it.id) }
            }
            if (intent.getBooleanExtra("org.quell.browser.OPEN_NEW_TAB", false)) {
                val cur = activeTab
                if (cur != null && (!cur.url.isNullOrBlank() || !cur.sessionState.isNullOrBlank())) {
                    createAndSwitchNewTab()
                }
            }
            navigateInput(incoming)
        } else if (isLaunch && boot != null) {
            if (!boot.activeTab.url.isNullOrBlank() || !boot.activeTab.sessionState.isNullOrBlank()) {
                ensureGeckoViewAttached()
                geckoHost.applyEffects(
                    listOf(org.quell.browser.core.EngineEffect.ActivateOrRestore(boot.activeTab.id))
                ) { id -> findTabById(id) }
            }
        }
    }

    private fun ensureGeckoViewAttached() {
        if (geckoView != null) return
        val gv = GeckoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#FF090A0C"))
        }
        geckoContainer.addView(gv)
        geckoView = gv
        geckoHost.attachView(gv)
    }

    override fun onPause() {
        flushShieldCounter()
        super.onPause()
    }

    override fun onDestroy() {
        isDestroyedFlag = true
        flushShieldCounter()
        geckoHost.detachCallbacks()
        geckoHost.detachView()
        geckoHost.closeAllSessions()
        core.close()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val shouldTrim = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (shouldTrim && !isDestroyedFlag && ::core.isInitialized && core.isOpen() && ::geckoHost.isInitialized) {
            val effects = core.onTrimMemory()
            geckoHost.applyEffects(effects) { id -> findTabById(id) }
        }
    }

    private fun registerBackNavigation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) {
                if (!handleBackAction()) {
                    finish()
                }
            }
        }
    }

    private fun handleBackAction(): Boolean = when {
        isFullScreen && activeTab != null -> {
            geckoHost.exitFullScreen(activeTab!!.id)
            true
        }
        searchOverlay.visibility == View.VISIBLE -> {
            closeSearchOverlay()
            true
        }
        tabsOverlay?.visibility == View.VISIBLE -> {
            closeTabsOverlay()
            true
        }
        overlays.isAnyVisible() -> {
            overlays.closeAll()
            true
        }
        activeTab != null && geckoHost.goBack(activeTab!!.id) -> true
        else -> false
    }

    @Deprecated("Fallback for API < 33")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!handleBackAction()) {
            super.onBackPressed()
        }
    }

    private fun configureEdgeToEdge() {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        defaultLogoGroup = findViewById(R.id.defaultLogoGroup)
        geckoContainer = findViewById(R.id.geckoContainer)
        topBar = findViewById(R.id.topBar)
        urlCapsule = findViewById(R.id.urlCapsule)
        urlDisplay = findViewById(R.id.urlDisplay)
        btnModules = findViewById(R.id.btnModules)
        btnMenu = findViewById(R.id.btnMenu)
        pageProgress = findViewById(R.id.pageProgress)
        bottomDock = findViewById(R.id.bottomDock)
        navPanel = findViewById(R.id.navPanel)
        navBack = findViewById(R.id.navBack)
        navSearch = findViewById(R.id.navSearch)
        navForward = findViewById(R.id.navForward)
        navTabs = findViewById(R.id.navTabs)
        tabCountBadge = findViewById(R.id.tabCountBadge)

        searchOverlay = findViewById(R.id.searchOverlay)
        searchInput = findViewById(R.id.searchInput)
        btnCloseSearch = findViewById(R.id.btnCloseSearch)
        suggestionsList = findViewById(R.id.suggestionsList)
    }

    private fun setupInsets() {
        rootContainer.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                statusBarInsetPx = sys.top
                navBarInsetPx = sys.bottom
            } else {
                @Suppress("DEPRECATION")
                statusBarInsetPx = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                navBarInsetPx = insets.systemWindowInsetBottom
            }
            applyChromeInsets()
            insets
        }
    }

    private fun applyChromeInsets() {
        val pad12 = dp(12)
        val pad8 = dp(8)
        topBar.setPadding(pad12, statusBarInsetPx + pad8, pad12, pad8)
        searchOverlay.setPadding(pad12, statusBarInsetPx + pad8, pad12, navBarInsetPx + pad8)
        tabsContentCol?.setPadding(dp(16), statusBarInsetPx + dp(16), dp(16), navBarInsetPx + dp(16))
        if (::overlays.isInitialized) {
            overlays.updateInsets(statusBarInsetPx, navBarInsetPx)
        }

        val progressLp = pageProgress.layoutParams as FrameLayout.LayoutParams
        progressLp.topMargin = statusBarInsetPx + dp(60)
        pageProgress.layoutParams = progressLp

        val dockLp = bottomDock.layoutParams as FrameLayout.LayoutParams
        dockLp.bottomMargin = navBarInsetPx + dp(12)
        bottomDock.layoutParams = dockLp

        // Keep GeckoView content clear of top capsule and bottom floating dock (unless fullscreen video)
        val geckoLp = geckoContainer.layoutParams as FrameLayout.LayoutParams
        if (isFullScreen) {
            geckoLp.topMargin = 0
            geckoLp.bottomMargin = 0
        } else {
            geckoLp.topMargin = statusBarInsetPx + dp(62)
            geckoLp.bottomMargin = navBarInsetPx + dp(74)
        }
        geckoContainer.layoutParams = geckoLp
    }

    private fun wireControls() {
        urlCapsule.setOnClickListener { openSearchOverlay() }
        navSearch.setOnClickListener { openSearchOverlay() }
        btnCloseSearch.setOnClickListener { closeSearchOverlay() }

        navBack.setOnClickListener {
            activeTab?.let { geckoHost.goBack(it.id) }
        }
        navForward.setOnClickListener {
            activeTab?.let { geckoHost.goForward(it.id) }
        }
        navPanel.setOnClickListener {
            closeSearchOverlay()
            closeTabsOverlay()
            overlays.openPanel(startOnHistory = false)
        }
        btnModules.setOnClickListener {
            closeSearchOverlay()
            closeTabsOverlay()
            overlays.openShieldSheet()
        }
        navTabs.setOnClickListener {
            closeSearchOverlay()
            overlays.closeAll()
            openTabsOverlay()
        }
        btnMenu.setOnClickListener { showQuickMenu(it) }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshSuggestions(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        searchInput.setOnEditorActionListener { _, actionId, event ->
            val isGo = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isGo) {
                val query = searchInput.text?.toString().orEmpty().trim()
                if (query.isNotEmpty()) {
                    closeSearchOverlay()
                    navigateInput(query)
                }
                true
            } else {
                false
            }
        }
    }

    private fun showQuickMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Новая вкладка")
        popup.menu.add(0, 5, 1, "Приватная вкладка")
        popup.menu.add(0, 6, 2, "В закладки / убрать")
        popup.menu.add(0, 7, 3, "Щит Quell ($shieldTotalBlocked) и ОЗУ")
        popup.menu.add(0, 2, 4, "Обновить страницу")
        popup.menu.add(0, 3, 5, "Освободить ОЗУ (Trim)")
        popup.menu.add(0, 4, 6, "О Quell")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    createAndSwitchNewTab(isPrivate = false)
                    true
                }
                5 -> {
                    createAndSwitchNewTab(isPrivate = true)
                    true
                }
                6 -> {
                    val tab = activeTab
                    val url = tab?.url
                    if (!url.isNullOrBlank()) {
                        val saved = core.toggleBookmark(url, tab.title.ifBlank { displayHost(url) })
                        Toast.makeText(
                            this,
                            if (saved) "Добавлено в закладки" else "Удалено из закладок",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(this, "Сначала откройте сайт", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                7 -> {
                    overlays.openShieldSheet()
                    true
                }
                2 -> {
                    activeTab?.let { geckoHost.reload(it.id) }
                    true
                }
                3 -> {
                    val effects = core.onTrimMemory()
                    geckoHost.applyEffects(effects) { id -> findTabById(id) }
                    Toast.makeText(
                        this,
                        "Trim выполнен: живых GeckoSession = ${geckoHost.activeSessionCount()}",
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
                4 -> {
                    val tabs = core.listTabs(true)
                    Toast.makeText(
                        this,
                        "Quell 0.2 • Вкладок: ${tabs.size}, сессий: ${geckoHost.activeSessionCount()}, заблокировано: $shieldTotalBlocked",
                        Toast.LENGTH_LONG
                    ).show()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun syncChromeVisibility() {
        val overlayOpen = searchOverlay.visibility == View.VISIBLE ||
            tabsOverlay?.visibility == View.VISIBLE ||
            (::overlays.isInitialized && overlays.isAnyVisible())
        when {
            isFullScreen -> {
                topBar.visibility = View.GONE
                bottomDock.visibility = View.GONE
                pageProgress.visibility = View.GONE
            }
            overlayOpen -> {
                topBar.visibility = View.INVISIBLE
                bottomDock.visibility = View.INVISIBLE
            }
            else -> {
                topBar.visibility = View.VISIBLE
                bottomDock.visibility = View.VISIBLE
            }
        }
    }

    private fun openSearchOverlay() {
        closeTabsOverlay()
        overlays.closeAll()
        searchOverlay.visibility = View.VISIBLE
        syncChromeVisibility()
        val currentUrl = activeTab?.url.orEmpty()
        searchInput.setText(currentUrl)
        searchInput.setSelection(currentUrl.length)
        searchInput.requestFocus()
        refreshSuggestions(currentUrl)
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
        // Warm up GeckoRuntime after the overlay draws while user is typing (zero delay on Enter)
        searchOverlay.post { geckoHost.warmUp() }
    }

    private fun closeSearchOverlay() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchOverlay.visibility = View.GONE
        syncChromeVisibility()
    }

    /**
     * Renders uniform 52dp segmented suggestion blocks (3dp gap, 18/4dp corners)
     * strictly from Rust SQLite history/bookmarks — zero demo/hardcoded entries.
     */
    private fun refreshSuggestions(prefix: String) {
        val items = core.querySuggestions(prefix, 8)
        suggestionsList.removeAllViews()
        if (items.isEmpty()) return

        val total = items.size
        for (i in 0 until total) {
            val item = items[i]
            val row = buildSuggestionBlock(item, i, total)
            suggestionsList.addView(row)
        }
    }

    private fun buildSuggestionBlock(item: SuggestionItem, index: Int, total: Int): View {
        val rBig = dp(18).toFloat()
        val rSmall = dp(4).toFloat()
        val radii = when {
            total == 1 -> floatArrayOf(rBig, rBig, rBig, rBig, rBig, rBig, rBig, rBig)
            index == 0 -> floatArrayOf(rBig, rBig, rBig, rBig, rSmall, rSmall, rSmall, rSmall)
            index == total - 1 -> floatArrayOf(rSmall, rSmall, rSmall, rSmall, rBig, rBig, rBig, rBig)
            else -> floatArrayOf(rSmall, rSmall, rSmall, rSmall, rSmall, rSmall, rSmall, rSmall)
        }

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#F21E2026"))
            cornerRadii = radii
            setStroke(dp(1), Color.parseColor("#24FFFFFF"))
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(16), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52)
            ).apply {
                if (index > 0) topMargin = dp(3)
            }
            setOnClickListener {
                closeSearchOverlay()
                navigateInput(item.url)
            }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val primaryText = if (item.title.isNotBlank()) item.title else displayHost(item.url)
        val titleView = TextView(this).apply {
            text = primaryText
            setTextColor(Color.parseColor("#FFEEF0F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val urlView = TextView(this).apply {
            text = item.url
            setTextColor(Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        textCol.addView(titleView)
        textCol.addView(urlView)
        row.addView(textCol)

        val arrowView = TextView(this).apply {
            text = "↖"
            setTextColor(Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(14), dp(12), dp(6), dp(12))
            setOnClickListener {
                searchInput.setText(item.url)
                searchInput.setSelection(item.url.length)
            }
        }
        row.addView(arrowView)

        return row
    }

    private fun navigateInput(rawInput: String) {
        val tab = activeTab ?: return
        val result = core.resolveAndNavigate(tab.id, rawInput)
        if (result.kind == "blocked" || result.url.isNullOrEmpty()) {
            Toast.makeText(
                this,
                "Заблокировано: ${result.reason ?: "недопустимый URL"}",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val targetUrl = result.url
        val updatedTab = tab.copy(url = targetUrl, title = "")
        activeTab = updatedTab
        tabTitles.remove(tab.id)
        tabUrls[tab.id] = targetUrl
        // Instant visual feedback (<16ms) before Gecko finishes process/TLS startup
        pageProgress.visibility = View.VISIBLE
        pageProgress.progress = 12
        ensureGeckoViewAttached()
        // Skip ActivateOrRestore for target tab so loadUrl() is called strictly ONCE (prevents double TLS/load abort)
        geckoHost.applyEffects(result.effects, skipActivateTabId = tab.id) { id -> findTabById(id) }
        geckoHost.loadUrl(tab.id, tab.isPrivate, targetUrl)
        val totalTabs = core.listTabs(true).size
        renderActiveTab(updatedTab, totalTabs)
        android.util.Log.i("QuellDiag", "nav tabs=$totalTabs liveSessions=${geckoHost.activeSessionCount()} shieldBlocked=$shieldTotalBlocked")
    }

    private fun createAndSwitchNewTab(isPrivate: Boolean = false) {
        val (newTab, effects) = core.createTab(isPrivate)
        activeTab = newTab
        geckoHost.applyEffects(effects) { id -> findTabById(id) }
        renderActiveTab(newTab, core.listTabs(true).size)
    }

    private fun selectTabById(tabId: Long) {
        val (selected, effects) = core.selectTab(tabId)
        if (selected != null) {
            activeTab = selected
            if (!selected.url.isNullOrEmpty() || !selected.sessionState.isNullOrEmpty()) {
                ensureGeckoViewAttached()
            }
            geckoHost.applyEffects(effects) { id -> findTabById(id) }
            renderActiveTab(selected, core.listTabs(true).size)
        }
    }

    private fun closeTabById(tabId: Long) {
        tabTitles.remove(tabId)
        tabUrls.remove(tabId)
        tabAudioPlaying.remove(tabId)
        lastRecoveryMs.remove(tabId)
        val (nextActive, effects) = core.closeTab(tabId)
        if (nextActive != null) {
            activeTab = nextActive
            if (!nextActive.url.isNullOrEmpty() || !nextActive.sessionState.isNullOrEmpty()) {
                ensureGeckoViewAttached()
            }
            geckoHost.applyEffects(effects) { id -> findTabById(id) }
            renderActiveTab(nextActive, core.listTabs(true).size)
        }
        if (tabsOverlay?.visibility == View.VISIBLE) {
            refreshTabsOverlayList()
        }
    }

    private fun renderActiveTab(tab: TabRecord, tabCount: Int) {
        val isBlankNewTab = tab.url.isNullOrEmpty() && tab.sessionState.isNullOrEmpty()
        geckoContainer.visibility = if (isBlankNewTab) View.GONE else View.VISIBLE
        defaultLogoGroup.visibility = if (isBlankNewTab) View.VISIBLE else View.GONE

        if (isBlankNewTab) {
            urlDisplay.text = getString(R.string.omnibox_hint)
            urlDisplay.setTextColor(getColor(R.color.quell_muted))
            pageProgress.visibility = View.GONE
        } else {
            urlDisplay.text = displayHost(tab.url.orEmpty())
            urlDisplay.setTextColor(getColor(R.color.quell_text))
        }

        tabCountBadge.text = tabCount.coerceAtLeast(1).toString()
        updateNavButtons(geckoHost.canGoBack(tab.id), geckoHost.canGoForward(tab.id))
    }

    private fun updateNavButtons(canBack: Boolean, canForward: Boolean) {
        navBack.alpha = if (canBack) 1.0f else 0.34f
        navForward.alpha = if (canForward) 1.0f else 0.34f
    }

    // --- Minimal Translucent Tab Switcher (List 0MB Mode) ---

    private fun openTabsOverlay() {
        if (tabsOverlay == null) {
            buildTabsOverlay()
        }
        refreshTabsOverlayList()
        tabsOverlay?.visibility = View.VISIBLE
        syncChromeVisibility()
    }

    private fun closeTabsOverlay() {
        tabsOverlay?.visibility = View.GONE
        syncChromeVisibility()
    }

    private fun buildTabsOverlay() {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#FA111317"))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), statusBarInsetPx + dp(16), dp(16), navBarInsetPx + dp(16))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val title = TextView(this).apply {
            text = "Вкладки"
            setTextColor(Color.parseColor("#FFEEF0F4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val newTabBtn = TextView(this).apply {
            text = "+ Новая"
            setTextColor(Color.parseColor("#FF0C0D10"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(999).toFloat()
            }
            setOnClickListener {
                closeTabsOverlay()
                createAndSwitchNewTab()
            }
        }

        val closeBtn = TextView(this).apply {
            text = "×"
            setTextColor(Color.parseColor("#FF9397A3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(dp(16), dp(4), dp(4), dp(4))
            setOnClickListener { closeTabsOverlay() }
        }

        header.addView(title)
        header.addView(newTabBtn)
        header.addView(closeBtn)
        col.addView(header)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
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
        tabsOverlay = overlay
        tabsContentCol = col
        tabsListContainer = list
    }

    private fun refreshTabsOverlayList() {
        val list = tabsListContainer ?: return
        list.removeAllViews()
        val tabs = core.listTabs(true)
        for (tab in tabs) {
            val isActive = tab.id == activeTab?.id
            val isLive = geckoHost.hasLiveSession(tab.id)
            val isAudio = tabAudioPlaying[tab.id] == true
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(8), dp(10))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F21E2026"))
                    cornerRadius = dp(16).toFloat()
                    setStroke(
                        dp(if (isActive) 2 else 1),
                        if (isActive) Color.WHITE else Color.parseColor("#18FFFFFF")
                    )
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    closeTabsOverlay()
                    selectTabById(tab.id)
                }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val label = TextView(this).apply {
                val baseTitle = when {
                    tab.title.isNotBlank() -> tab.title
                    !tab.url.isNullOrBlank() -> displayHost(tab.url)
                    else -> "Новая вкладка"
                }
                val prefix = buildString {
                    if (tab.isPrivate) append("[Приватная] ")
                    if (isAudio) append("🔊 ")
                }
                text = "$prefix$baseTitle"
                setTextColor(Color.parseColor("#FFEEF0F4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val sub = TextView(this).apply {
                val stateTag = if (isLive) "активна в памяти" else "выгружена (0 МБ)"
                text = if (!tab.url.isNullOrBlank()) "${tab.url} • $stateTag" else stateTag
                setTextColor(Color.parseColor("#FF9397A3"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(label)
            textCol.addView(sub)

            val closeTabBtn = TextView(this).apply {
                text = "×"
                setTextColor(Color.parseColor("#FF9397A3"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                setOnClickListener { closeTabById(tab.id) }
            }

            card.addView(textCol)
            card.addView(closeTabBtn)
            list.addView(card)
        }
    }

    // --- GeckoHost.Callbacks ---

    override fun onLocationChange(tabId: Long, url: String) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            // Clear cached title when navigating to a different URL in the same tab so
            // the previous page's title never pollutes the new URL's history entry.
            val prevUrl = tabUrls[tabId]
            val titleForUrl = if (prevUrl == url) tabTitles[tabId].orEmpty() else {
                tabTitles.remove(tabId)
                ""
            }
            tabUrls[tabId] = url
            core.recordNavigation(tabId, url, titleForUrl)
            if (activeTab?.id == tabId) {
                activeTab = activeTab?.copy(url = url, title = titleForUrl)
                geckoContainer.visibility = View.VISIBLE
                defaultLogoGroup.visibility = View.GONE
                urlDisplay.text = displayHost(url)
                urlDisplay.setTextColor(getColor(R.color.quell_text))
            }
        }
    }

    override fun onTitleChange(tabId: Long, title: String) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            tabTitles[tabId] = title
            val tab = findTabById(tabId)
            val url = tab?.url
            if (!url.isNullOrBlank()) {
                core.recordNavigation(tabId, url, title)
            }
            if (activeTab?.id == tabId) {
                activeTab = activeTab?.copy(title = title)
            }
        }
    }

    override fun onProgressChange(tabId: Long, progress: Int) {
        runOnUiThread {
            if (isDestroyedFlag || activeTab?.id != tabId) return@runOnUiThread
            if (progress in 1..99) {
                pageProgress.visibility = View.VISIBLE
                pageProgress.progress = progress
            } else {
                pageProgress.visibility = View.GONE
            }
        }
    }

    override fun onNavigationStateChange(tabId: Long, canGoBack: Boolean, canGoForward: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag) return@runOnUiThread
            if (activeTab?.id == tabId) {
                updateNavButtons(canGoBack, canGoForward)
            }
        }
    }

    override fun onSessionStateChange(tabId: Long, serializedState: String, scrollY: Double) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            core.saveTabState(tabId, serializedState, scrollY)
        }
    }

    override fun onOpenNewTabRequest(url: String, isPrivate: Boolean): Long {
        if (isDestroyedFlag || !core.isOpen()) return -1L
        val (newTab, effects) = core.createTab(isPrivate)
        val createdTab = newTab.copy(url = url)
        activeTab = createdTab
        geckoHost.applyEffects(effects, skipActivateTabId = newTab.id) { id -> findTabById(id) }
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            ensureGeckoViewAttached()
            renderActiveTab(createdTab, core.listTabs(true).size)
        }
        return newTab.id
    }

    override fun onFullScreen(tabId: Long, fullScreen: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag) return@runOnUiThread
            isFullScreen = fullScreen
            syncChromeVisibility()
            applyChromeInsets()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val controller = window.insetsController
                if (fullScreen) {
                    controller?.hide(WindowInsets.Type.systemBars())
                    controller?.systemBarsBehavior =
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                } else {
                    controller?.show(WindowInsets.Type.systemBars())
                }
            }
        }
    }

    override fun onContentProcessKilled(tabId: Long) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            if (activeTab?.id == tabId) {
                val now = android.os.SystemClock.elapsedRealtime()
                val prev = lastRecoveryMs[tabId] ?: 0L
                // Guard against infinite crash-reload loops (at most 1 automatic recovery per 15s)
                if (now - prev < 15_000L) {
                    Toast.makeText(
                        this,
                        "Процесс страницы завершился — нажмите «Обновить»",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@runOnUiThread
                }
                lastRecoveryMs[tabId] = now
                val tab = findTabById(tabId)
                if (tab != null && (!tab.url.isNullOrBlank() || !tab.sessionState.isNullOrBlank())) {
                    ensureGeckoViewAttached()
                    geckoHost.applyEffects(
                        listOf(org.quell.browser.core.EngineEffect.ActivateOrRestore(tabId))
                    ) { id -> findTabById(id) }
                }
            }
        }
    }

    override fun onExternalScheme(uri: String): Boolean {
        return try {
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(uri))
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onAudioStateChanged(tabId: Long, isPlaying: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            tabAudioPlaying[tabId] = isPlaying
            core.setTabFlags(tabId, isPlayingAudio = isPlaying)
        }
    }

    override fun shouldBlockSubframe(tabId: Long, url: String, triggerUri: String?): Boolean {
        if (isDestroyedFlag || !core.isOpen()) return false
        val pageUrl = triggerUri?.takeIf { it.isNotBlank() } ?: tabUrls[tabId]
        val (blocked, total) = core.checkAdblock(url, pageUrl)
        if (blocked) {
            shieldTotalBlocked = total
            shieldDirty = true
            android.util.Log.i("QuellDiag", "shield +1 (subframe) total=$shieldTotalBlocked")
        }
        return blocked
    }

    override fun onShieldBlocked(count: Long, source: String) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val updated = core.recordShieldBlocked(count)
            shieldTotalBlocked = updated.totalBlocked
            shieldDirty = false
            android.util.Log.i("QuellDiag", "shield +$count ($source) total=$shieldTotalBlocked")
        }
    }

    override fun isProtectionEnabledForUrl(url: String?): Boolean {
        if (!shieldEnabled) return false
        if (url.isNullOrBlank()) return true
        val host = extractCleanHost(url) ?: return true
        var cur = host
        while (cur.isNotEmpty()) {
            if (shieldWhitelist.contains(cur)) return false
            val dot = cur.indexOf('.')
            if (dot == -1) break
            cur = cur.substring(dot + 1)
        }
        return true
    }

    private fun parseWhitelist(exportJson: org.json.JSONObject): Set<String> {
        val arr = exportJson.optJSONArray("whitelist") ?: return emptySet()
        val set = HashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val h = arr.optString(i).trim().trimEnd('.').lowercase().removePrefix("www.")
            if (h.isNotEmpty()) set.add(h)
        }
        return set
    }

    private fun flushShieldCounter() {
        if (shieldDirty && ::core.isInitialized && core.isOpen()) {
            shieldDirty = false
            // Count=0 persists the already-incremented Rust counter without double-counting
            shieldTotalBlocked = core.recordShieldBlocked(0L).totalBlocked
        }
    }

    private fun findTabById(tabId: Long): TabRecord? {
        if (activeTab?.id == tabId) return activeTab
        return core.listTabs(true).firstOrNull { it.id == tabId }
    }

    private fun extractCleanHost(url: String): String? {
        return try {
            val host = Uri.parse(url).host?.trim()?.trimEnd('.')?.lowercase()
            if (!host.isNullOrBlank()) host.removePrefix("www.") else null
        } catch (_: Exception) {
            null
        }
    }

    private fun displayHost(url: String): String = extractCleanHost(url) ?: url

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
