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
import android.view.ViewGroup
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
import org.quell.browser.core.SuggestionItem
import org.quell.browser.core.TabRecord
import org.quell.browser.gecko.GeckoHost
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
    private var tabsListContainer: LinearLayout? = null

    private var activeTab: TabRecord? = null
    private var currentTitle: String = ""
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

        geckoHost = GeckoHost(this, boot.geckoConfigYaml, this)

        wireControls()
        renderActiveTab(boot.activeTab, boot.tabCount)

        // Handle incoming ACTION_VIEW intent if launched from an external link,
        // otherwise restore active tab lazily ONLY if it has a URL (zero Gecko on blank New Tab).
        val initialUri = intent?.dataString
        if (!initialUri.isNullOrBlank()) {
            navigateInput(initialUri)
        } else if (!boot.activeTab.url.isNullOrBlank() || !boot.activeTab.sessionState.isNullOrBlank()) {
            ensureGeckoViewAttached()
            geckoHost.applyEffects(
                listOf(org.quell.browser.core.EngineEffect.ActivateOrRestore(boot.activeTab.id))
            ) { id -> findTabById(id) }
        }
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val incoming = intent?.dataString
        if (!incoming.isNullOrBlank()) {
            navigateInput(incoming)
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

    override fun onDestroy() {
        geckoHost.detachView()
        if (isFinishing) {
            geckoHost.closeAllSessions()
        }
        core.close()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::core.isInitialized && ::geckoHost.isInitialized) {
            val effects = core.onTrimMemory()
            geckoHost.applyEffects(effects) { id -> findTabById(id) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            searchOverlay.visibility == View.VISIBLE -> closeSearchOverlay()
            tabsOverlay?.visibility == View.VISIBLE -> closeTabsOverlay()
            activeTab != null && geckoHost.goBack(activeTab!!.id) -> Unit
            else -> super.onBackPressed()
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

        val progressLp = pageProgress.layoutParams as FrameLayout.LayoutParams
        progressLp.topMargin = statusBarInsetPx + dp(60)
        pageProgress.layoutParams = progressLp

        val dockLp = bottomDock.layoutParams as FrameLayout.LayoutParams
        dockLp.bottomMargin = navBarInsetPx + dp(12)
        bottomDock.layoutParams = dockLp

        // Keep GeckoView content clear of top capsule and bottom floating dock
        val geckoLp = geckoContainer.layoutParams as FrameLayout.LayoutParams
        geckoLp.topMargin = statusBarInsetPx + dp(62)
        geckoLp.bottomMargin = navBarInsetPx + dp(74)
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
            // Phase 1 quick toggle: open a fresh blank New Tab or show status
            Toast.makeText(this, "Панель модулей и закладок — Фаза 3", Toast.LENGTH_SHORT).show()
        }
        btnModules.setOnClickListener {
            Toast.makeText(this, "Расширения Firefox (.xpi) и Chrome (.crx) — Фаза 4", Toast.LENGTH_SHORT).show()
        }
        navTabs.setOnClickListener { openTabsOverlay() }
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
        popup.menu.add(0, 2, 1, "Обновить страницу")
        popup.menu.add(0, 3, 2, "Освободить ОЗУ (Trim)")
        popup.menu.add(0, 4, 3, "О Quell")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    createAndSwitchNewTab()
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
                    val tabs = core.listTabs()
                    Toast.makeText(
                        this,
                        "Quell 0.1 • Вкладок: ${tabs.size}, активных сессий: ${geckoHost.activeSessionCount()}",
                        Toast.LENGTH_LONG
                    ).show()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun openSearchOverlay() {
        searchOverlay.visibility = View.VISIBLE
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
            setColor(Color.parseColor("#CC22242A"))
            cornerRadii = radii
            setStroke(dp(1), Color.parseColor("#18FFFFFF"))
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
            setPadding(dp(10), 0, 0, 0)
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
        val updatedTab = tab.copy(url = targetUrl)
        activeTab = updatedTab
        // Instant visual feedback (<16ms) before Gecko finishes process/TLS startup
        pageProgress.visibility = View.VISIBLE
        pageProgress.progress = 12
        ensureGeckoViewAttached()
        // Skip ActivateOrRestore for target tab so loadUrl() is called strictly ONCE (prevents double TLS/load abort)
        geckoHost.applyEffects(result.effects, skipActivateTabId = tab.id) { id -> findTabById(id) }
        geckoHost.loadUrl(tab.id, tab.isPrivate, targetUrl)
        renderActiveTab(updatedTab, core.listTabs().size)
    }

    private fun createAndSwitchNewTab() {
        val (newTab, effects) = core.createTab(false)
        activeTab = newTab
        geckoHost.applyEffects(effects) { id -> findTabById(id) }
        renderActiveTab(newTab, core.listTabs().size)
    }

    private fun selectTabById(tabId: Long) {
        val (selected, effects) = core.selectTab(tabId)
        if (selected != null) {
            activeTab = selected
            if (!selected.url.isNullOrEmpty() || !selected.sessionState.isNullOrEmpty()) {
                ensureGeckoViewAttached()
            }
            geckoHost.applyEffects(effects) { id -> findTabById(id) }
            renderActiveTab(selected, core.listTabs().size)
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
    }

    private fun closeTabsOverlay() {
        tabsOverlay?.visibility = View.GONE
    }

    private fun buildTabsOverlay() {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#DB141518"))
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
        tabsListContainer = list
    }

    private fun refreshTabsOverlayList() {
        val list = tabsListContainer ?: return
        list.removeAllViews()
        val tabs = core.listTabs()
        for (tab in tabs) {
            val isActive = tab.id == activeTab?.id
            val isLive = geckoHost.hasLiveSession(tab.id)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#CC22242A"))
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

            val label = TextView(this).apply {
                text = when {
                    tab.title.isNotBlank() -> tab.title
                    !tab.url.isNullOrBlank() -> displayHost(tab.url)
                    else -> "Новая вкладка"
                }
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
            card.addView(label)
            card.addView(sub)
            list.addView(card)
        }
    }

    // --- GeckoHost.Callbacks ---

    override fun onLocationChange(tabId: Long, url: String) {
        runOnUiThread {
            core.recordNavigation(tabId, url, currentTitle)
            if (activeTab?.id == tabId) {
                activeTab = activeTab?.copy(url = url)
                geckoContainer.visibility = View.VISIBLE
                defaultLogoGroup.visibility = View.GONE
                urlDisplay.text = displayHost(url)
                urlDisplay.setTextColor(getColor(R.color.quell_text))
            }
        }
    }

    override fun onTitleChange(tabId: Long, title: String) {
        runOnUiThread {
            currentTitle = title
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
            if (activeTab?.id != tabId) return@runOnUiThread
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
            if (activeTab?.id == tabId) {
                updateNavButtons(canGoBack, canGoForward)
            }
        }
    }

    override fun onSessionStateChange(tabId: Long, serializedState: String) {
        runOnUiThread {
            core.saveTabState(tabId, serializedState, 0.0)
        }
    }

    override fun onOpenNewTabRequest(url: String): Long {
        val (newTab, effects) = core.createTab(false)
        activeTab = newTab.copy(url = url)
        geckoHost.applyEffects(effects) { id -> findTabById(id) }
        runOnUiThread {
            renderActiveTab(activeTab!!, core.listTabs().size)
        }
        return newTab.id
    }

    private fun findTabById(tabId: Long): TabRecord? {
        if (activeTab?.id == tabId) return activeTab
        return core.listTabs(true).firstOrNull { it.id == tabId }
    }

    private fun displayHost(url: String): String {
        return try {
            val host = Uri.parse(url).host
            if (!host.isNullOrBlank()) host.removePrefix("www.") else url
        } catch (_: Exception) {
            url
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
