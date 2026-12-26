package org.quell.browser

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.URLUtil
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.quell.browser.core.BrowserCore
import org.quell.browser.core.EngineEffect
import org.quell.browser.core.ExtensionRecord
import org.quell.browser.core.PrivacyConfig
import org.quell.browser.core.ShieldState
import org.quell.browser.core.SuggestionItem
import org.quell.browser.core.TabRecord
import org.quell.browser.core.ThemeConfig
import org.quell.browser.gecko.GeckoHost
import org.quell.browser.gecko.UserExtensionInfo
import org.quell.browser.net.ExtensionInstaller
import org.quell.browser.net.FilterUpdater
import org.quell.browser.net.PreparedExtension
import org.quell.browser.ui.AppearanceSheet
import org.quell.browser.ui.QuellOverlays
import org.quell.browser.ui.ThemePalette
import java.io.File
import java.util.concurrent.Executors

/**
 * Quell Browser MainActivity — Phase 3.
 *
 * Implements approved Demo 5 visual system with full customization, 5-section Panel,
 * Tabs switcher (Обычные / Приватные / Закрытые, List 0 MB / Cards 2x2), Speed Dial
 * strictly from real bookmarks, search capsule `×` clear-only UX, private-mode isolation
 * (RAM-only tabs, FLAG_SECURE, IME_FLAG_NO_PERSONALIZED_LEARNING), PermissionDelegate,
 * HTTPS-Only, optional resistFingerprinting, Downloads, Find-in-page, Desktop UA,
 * and auto-updating filter subscriptions. Zero demo data anywhere.
 */
class MainActivity : Activity(), GeckoHost.Callbacks {

    companion object {
        private const val REQ_PICK_WALLPAPER = 3001
        private const val REQ_ANDROID_PERMS = 3002
        private const val REQ_STORAGE_PERM = 3003
        private const val REQ_PICK_EXTENSION = 3004
    }

    private val bgExecutor = Executors.newSingleThreadExecutor()

    private lateinit var core: BrowserCore
    private lateinit var geckoHost: GeckoHost
    private lateinit var overlays: QuellOverlays
    private lateinit var appearance: AppearanceSheet
    private var geckoView: GeckoView? = null

    private lateinit var rootContainer: FrameLayout
    private lateinit var wallpaperImage: ImageView
    private lateinit var wallpaperScrim: View
    private lateinit var defaultLogoGroup: LinearLayout
    private lateinit var speedDialContainer: LinearLayout
    private lateinit var geckoContainer: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var urlCapsule: LinearLayout
    private lateinit var privateBadge: TextView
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
    private lateinit var searchCapsule: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var btnCloseSearch: TextView
    private lateinit var suggestionsScroll: ScrollView
    private lateinit var suggestionsList: LinearLayout

    private var findBar: LinearLayout? = null
    private var findInput: EditText? = null
    private var findCounter: TextView? = null
    private var findPrevBtn: TextView? = null
    private var findNextBtn: TextView? = null
    private var findCloseBtn: TextView? = null
    private var imeInsetPx: Int = 0
    private var cachedWallpaperPath: String? = null
    private var cachedWallpaperMtime: Long = -1L
    private var cachedWallpaperBitmap: android.graphics.Bitmap? = null
    private val activeDialogs = ArrayList<AlertDialog>()
    private var pendingDownloadAction: (() -> Unit)? = null

    private enum class TabsCategory { NORMAL, PRIVATE, CLOSED }
    private var tabsCategory: TabsCategory = TabsCategory.NORMAL
    private var tabsOverlay: FrameLayout? = null
    private var tabsContentCol: LinearLayout? = null
    private var tabsTitleView: TextView? = null
    private var tabsActionBtn: TextView? = null
    private var tabsCloseBtn: TextView? = null
    private var tabsSwitcher: LinearLayout? = null
    private val tabsCatBtns = HashMap<TabsCategory, TextView>()
    private var tabsListContainer: LinearLayout? = null

    private var extPopupOverlay: FrameLayout? = null
    private var extPopupSheet: LinearLayout? = null
    private var extPopupTitle: TextView? = null
    private var extPopupClose: TextView? = null
    private var extPopupGeckoView: GeckoView? = null
    private var extPopupSession: GeckoSession? = null

    private var activeTab: TabRecord? = null
    private var themeConfig: ThemeConfig = ThemeConfig()
    private var privacyConfig: PrivacyConfig = PrivacyConfig()
    private var currentPreset: String = "min_ram"
    private var shieldEnabled: Boolean = true
    private var shieldWhitelist: Set<String> = emptySet()
    private var shieldTotalBlocked: Long = 0L
    private var shieldDirty: Boolean = false
    private val tabTitles = HashMap<Long, String>()
    private val tabUrls = HashMap<Long, String>()
    private val tabAudioPlaying = HashMap<Long, Boolean>()
    private val lastRecoveryMs = HashMap<Long, Long>()
    private var pendingPermCallback: ((Boolean) -> Unit)? = null
    @Volatile
    private var isDestroyedFlag: Boolean = false
    private var isFullScreen: Boolean = false
    private var statusBarInsetPx: Int = 0
    private var navBarInsetPx: Int = 0
    private var leftInsetPx: Int = 0
    private var rightInsetPx: Int = 0
    private val tabProgress = HashMap<Long, Int>()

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
        themeConfig = boot.theme
        privacyConfig = boot.privacy
        currentPreset = boot.preset
        shieldEnabled = boot.shieldEnabled
        shieldWhitelist = parseWhitelist(boot.shieldExportJson)
        shieldTotalBlocked = boot.shieldTotalBlocked

        geckoHost = GeckoHost(this, boot.geckoConfigYaml, boot.shieldExportJson, this)
        geckoHost.applyPrivacySettings(privacyConfig.httpsOnly, privacyConfig.resistFingerprinting)
        geckoHost.setPreferredColorScheme(themeConfig.theme.equals("light", ignoreCase = true))

        appearance = AppearanceSheet(this, rootContainer, object : AppearanceSheet.Callbacks {
            override fun currentTheme(): ThemeConfig = themeConfig
            override fun onThemeChanged(next: ThemeConfig) = applyAndPersistTheme(next)
            override fun onPickWallpaper() = launchWallpaperPicker()
            override fun onResetWallpaper() {
                File(filesDir, "wallpaper.webp").delete()
                applyAndPersistTheme(themeConfig.copy(wallpaperPath = null))
                appearance.refreshIfVisible()
            }
            override fun onVisibilityChanged() = syncChromeVisibility()
        })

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
                    if (reloadActivePage && (!tab.url.isNullOrBlank() || !tab.sessionState.isNullOrBlank())) {
                        reloadOrRestoreTab(tab)
                    }
                }
            }
            override fun onPrivacyChanged(cfg: PrivacyConfig) {
                privacyConfig = core.updatePrivacy(cfg)
                geckoHost.applyPrivacySettings(privacyConfig.httpsOnly, privacyConfig.resistFingerprinting)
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
            override fun onUpdateFilterLists() = updateFilterSubscriptions()
            override fun onClearAllBrowserData() = performClearAllData()
            override fun onOpenAppearance() = openAppearanceSheet()
            override fun onBookmarksChanged() = refreshSpeedDial()
            override fun trackDialog(dlg: AlertDialog) {
                activeDialogs.removeAll { !it.isShowing }
                activeDialogs.add(dlg)
            }
            override fun currentHost(): String? = activeTab?.url?.let { extractCleanHost(it) }
            override fun currentUrl(): String? = activeTab?.url?.takeIf { it.isNotBlank() }
            override fun activeSessionCount(): Int = geckoHost.activeSessionCount()
            override fun totalTabCount(): Int = core.listTabs(true).size
            override fun currentPreset(): String = currentPreset
            override fun currentTheme(): ThemeConfig = themeConfig
            override fun currentPrivacy(): PrivacyConfig = privacyConfig
            override fun isCoreOpen(): Boolean = !isDestroyedFlag && core.isOpen()
            override fun onVisibilityChanged(anyVisible: Boolean) = syncChromeVisibility()
            override fun isCurrentTabPrivate(): Boolean = activeTab?.isPrivate == true
            override fun listLiveExtensions(): List<UserExtensionInfo> = geckoHost.listUserExtensions()
            override fun onInstallExtensionInput(rawInput: String) = startExtensionInstallFromInput(rawInput)
            override fun onPickExtensionFile() = launchExtensionPicker()
            override fun onToggleExtension(extId: String, enabled: Boolean) = toggleUserExtension(extId, enabled)
            override fun onUninstallExtension(extId: String) = uninstallUserExtension(extId)
            override fun onTriggerExtensionAction(extId: String) {
                if (!geckoHost.triggerExtensionAction(extId)) {
                    Toast.makeText(this@MainActivity, "У расширения нет активного всплывающего окна", Toast.LENGTH_SHORT).show()
                }
            }
            override fun onOpenExtensionOptions(extId: String) {
                if (!geckoHost.openExtensionOptions(extId)) {
                    Toast.makeText(this@MainActivity, "У расширения нет страницы настроек", Toast.LENGTH_SHORT).show()
                }
            }
        })

        ExtensionInstaller.cleanAfterProcessRestart(applicationContext)
        if (core.listExtensions().first.isNotEmpty()) geckoHost.loadExtensionRegistry()
        wireControls()
        registerBackNavigation()
        applyThemeVisuals()
        renderActiveTab(boot.activeTab, boot.tabCount)
        handleIntentNavigation(intent, isLaunch = true, boot = boot)
        preloadCachedFilterListsAsync()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentNavigation(intent, isLaunch = false, boot = null)
    }

    private fun handleIntentNavigation(
        intent: Intent?,
        isLaunch: Boolean,
        boot: org.quell.browser.core.BootstrapState?
    ) {
        val incoming = intent?.dataString
        if (!incoming.isNullOrBlank()) {
            closeFindBar()
            closeExtensionPopup()
            if (searchOverlay.visibility == View.VISIBLE) closeSearchOverlay()
            if (tabsOverlay?.visibility == View.VISIBLE) closeTabsOverlay()
            if (overlays.isAnyVisible()) overlays.closeAll()
            appearance.close()
            if (isFullScreen) {
                activeTab?.let { geckoHost.exitFullScreen(it.id) }
                resetFullScreenIfNeeded()
            }
            val openNew = intent.getBooleanExtra("org.quell.browser.OPEN_NEW_TAB", false) ||
                activeTab?.isPrivate == true
            if (openNew) {
                val cur = activeTab
                if (cur != null && (cur.isPrivate || !cur.url.isNullOrBlank() || !cur.sessionState.isNullOrBlank())) {
                    createAndSwitchNewTab(isPrivate = false)
                }
            }
            navigateInput(incoming)
        } else if (isLaunch && boot != null) {
            if (!boot.activeTab.url.isNullOrBlank() || !boot.activeTab.sessionState.isNullOrBlank()) {
                ensureGeckoViewAttached()
                geckoHost.applyEffects(
                    listOf(EngineEffect.ActivateOrRestore(boot.activeTab.id))
                ) { id -> findTabById(id) }
            }
        }
    }

    private fun preloadCachedFilterListsAsync() {
        val existing = FilterUpdater.existingFilterPaths(this)
        if (existing.isEmpty()) return
        bgExecutor.execute {
            if (isDestroyedFlag || !core.isOpen()) return@execute
            try {
                val updated = core.reloadFilterLists(existing)
                runOnUiThread {
                    if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                    // Read fresh ShieldState on UI thread so any newer user Shield/whitelist toggle is preserved
                    val fresh = core.getShieldState(null)
                    shieldEnabled = fresh.enabled
                    shieldWhitelist = parseWhitelist(fresh.exportJson)
                    geckoHost.updateShieldConfig(fresh.exportJson)
                    android.util.Log.i("QuellDiag", "cached filters loaded rules=${updated.ruleCount}")
                }
            } catch (_: Exception) {
                // Core may have closed during fast Activity teardown
            }
        }
    }

    private fun updateFilterSubscriptions() {
        val actRef = java.lang.ref.WeakReference(this)
        val appCtx = applicationContext
        bgExecutor.execute {
            val (paths, err) = FilterUpdater.fetchAll(appCtx)
            val act = actRef.get() ?: return@execute
            val state = if (paths.isNotEmpty() && !act.isDestroyedFlag && act.core.isOpen()) {
                try {
                    act.core.reloadFilterLists(paths)
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            act.runOnUiThread {
                if (act.isDestroyedFlag || !act.core.isOpen()) return@runOnUiThread
                if (state != null) {
                    val fresh = act.core.getShieldState(null)
                    act.shieldEnabled = fresh.enabled
                    act.shieldWhitelist = act.parseWhitelist(fresh.exportJson)
                    act.geckoHost.updateShieldConfig(fresh.exportJson)
                    val msg = if (err == null) {
                        "Фильтры обновлены: ${state.ruleCount} правил"
                    } else {
                        "Частично обновлено (${state.ruleCount}): $err"
                    }
                    Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
                } else {
                    val msg = err ?: "Не удалось загрузить фильтры"
                    Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
                }
                if (act::overlays.isInitialized) {
                    act.overlays.onFilterUpdateFinished()
                }
            }
        }
    }

    private fun performClearAllData() {
        core.clearAllBrowserData()
        geckoHost.clearAllBrowserData { ok ->
            runOnUiThread {
                if (isDestroyedFlag) return@runOnUiThread
                refreshSpeedDial()
                Toast.makeText(
                    this,
                    if (ok) "Данные браузера очищены" else "История очищена, но очистка кэша GeckoView не удалась",
                    Toast.LENGTH_SHORT
                ).show()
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
            setBackgroundColor(ThemePalette.from(themeConfig).bg)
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
        closeExtensionPopup()
        for (dlg in activeDialogs) {
            if (dlg.isShowing) dlg.dismiss()
        }
        activeDialogs.clear()
        if (isFinishing && ::core.isInitialized && core.isOpen()) {
            if (::geckoHost.isInitialized) geckoHost.closePrivateSessions()
            core.closeAllPrivateTabs()
        }
        pendingPermCallback?.invoke(false)
        pendingPermCallback = null
        pendingDownloadAction = null
        if (::geckoHost.isInitialized) {
            geckoHost.detachCallbacks()
            geckoHost.detachView()
            geckoHost.closeAllSessions()
        }
        if (::core.isInitialized) core.close()
        cachedWallpaperBitmap = null
        bgExecutor.shutdownNow()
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

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_WALLPAPER && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            bgExecutor.execute {
                val saved = ThemePalette.saveDownscaledWallpaper(applicationContext, uri)
                runOnUiThread {
                    if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                    if (saved != null) {
                        applyAndPersistTheme(themeConfig.copy(wallpaperPath = saved))
                        appearance.refreshIfVisible()
                    } else {
                        Toast.makeText(this, "Не удалось загрузить изображение", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } else if (requestCode == REQ_PICK_EXTENSION && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            startExtensionInstallFromUri(uri)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE_PERM) {
            val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            val dlAction = pendingDownloadAction
            pendingDownloadAction = null
            if (granted) dlAction?.invoke()
            return
        }
        if (requestCode == REQ_ANDROID_PERMS) {
            var hasLocationReq = false
            var anyLocationGranted = false
            var allNonLocationGranted = true
            for (i in permissions.indices) {
                val p = permissions[i]
                val ok = grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED
                if (p == android.Manifest.permission.ACCESS_FINE_LOCATION ||
                    p == android.Manifest.permission.ACCESS_COARSE_LOCATION
                ) {
                    hasLocationReq = true
                    if (ok) anyLocationGranted = true
                } else if (!ok) {
                    allNonLocationGranted = false
                }
            }
            val granted = grantResults.isNotEmpty() &&
                allNonLocationGranted &&
                (!hasLocationReq || anyLocationGranted)
            val cb = pendingPermCallback
            pendingPermCallback = null
            cb?.invoke(granted)
        }
    }

    private fun launchWallpaperPicker() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_WALLPAPER)
        } catch (_: Exception) {
            Toast.makeText(this, "Не найдена галерея для выбора обоев", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchExtensionPicker() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_EXTENSION)
        } catch (_: Exception) {
            Toast.makeText(this, "Не найден файловый менеджер", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startExtensionInstallFromInput(rawInput: String) =
        prepareExtension { ExtensionInstaller.prepareFromStoreInput(applicationContext, core, rawInput) }

    private fun startExtensionInstallFromUri(uri: Uri) =
        prepareExtension { ExtensionInstaller.prepareFromLocalUri(applicationContext, core, uri) }

    private fun prepareExtension(prepare: () -> PreparedExtension) {
        overlays.setExtensionBusy("Загрузка и проверка…")
        bgExecutor.execute {
            if (isDestroyedFlag || !core.isOpen()) return@execute
            val result = runCatching(prepare)
            runOnUiThread {
                if (isDestroyedFlag || !core.isOpen()) {
                    result.getOrNull()?.discard()
                    return@runOnUiThread
                }
                overlays.setExtensionBusy(null)
                result.onSuccess(::showExtensionConfirmDialog).onFailure { err ->
                    Toast.makeText(this, err.message ?: "Ошибка проверки расширения", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showExtensionConfirmDialog(prepared: PreparedExtension) {
        val sb = StringBuilder()
        sb.append("Версия: ").append(prepared.version.ifBlank { "—" }).append("\n")
        sb.append("Проверка: ").append(prepared.verificationLabel).append("\n")
        if (prepared.convertedFromCrx) {
            val compatRu = when (prepared.compatibility) {
                "full" -> "Полная по статической проверке"
                "partial" -> "Частичная (часть Chrome API отсутствует)"
                else -> "Ограниченная (требует Chrome-only API)"
            }
            sb.append("Совместимость: ").append(compatRu).append("\n")
        }
        if (prepared.unsupportedApis.isNotEmpty()) {
            sb.append("\nНе поддерживаются в GeckoView:\n")
            for (api in prepared.unsupportedApis) {
                sb.append("• ").append(api).append("\n")
            }
        }
        if (prepared.warnings.isNotEmpty()) {
            sb.append("\nПримечания:\n")
            for (w in prepared.warnings) {
                sb.append("• ").append(w).append("\n")
            }
        }
        if (prepared.permissions.isNotEmpty()) {
            sb.append("\nРазрешения: ")
            sb.append(prepared.permissions.joinToString(", "))
        }
        var installing = false
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Установить «${prepared.name}»?")
            .setMessage(sb.toString().trim())
            .setPositiveButton("Установить") { _, _ ->
                installing = true
                installPreparedExtension(prepared)
            }
            .setNegativeButton("Отмена", null)
            .setOnDismissListener { if (!installing) prepared.discard() }
            .create()
        if (activeTab?.isPrivate == true) {
            dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        dlg.show()
        activeDialogs.removeAll { !it.isShowing }
        activeDialogs.add(dlg)
    }

    private fun installPreparedExtension(prepared: PreparedExtension) {
        overlays.setExtensionBusy("Установка в GeckoView…")
        geckoHost.installExtensionFromFile(
            xpiPath = prepared.xpiFilePath,
            expectedExtId = prepared.extId,
            permissions = prepared.permissions,
            onResult = { result ->
                prepared.discard()
                runOnUiThread {
                    if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                    result.onSuccess { info ->
                        val rec = ExtensionRecord(
                            extId = info.id,
                            name = info.name.ifBlank { prepared.name },
                            version = info.version.ifBlank { prepared.version },
                            source = prepared.source,
                            enabled = info.enabled,
                            convertedFromCrx = prepared.convertedFromCrx,
                            compatibility = prepared.compatibility,
                            warnings = (prepared.unsupportedApis + prepared.warnings).distinct(),
                            localPath = null,
                            installedMs = System.currentTimeMillis()
                        )
                        val (_, yaml) = core.upsertExtension(rec)
                        geckoHost.persistConfigYaml(yaml)
                        overlays.setExtensionBusy(null, clearDraft = true)
                        Toast.makeText(this, "Установлено: ${rec.name}", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        overlays.setExtensionBusy(null)
                        Toast.makeText(this, err.message ?: "Ошибка установки", Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    private fun toggleUserExtension(extId: String, enabled: Boolean) {
        geckoHost.setExtensionEnabled(extId, enabled) { ok ->
            runOnUiThread {
                if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                if (ok) {
                    val (_, yaml) = core.setExtensionEnabled(extId, enabled)
                    geckoHost.persistConfigYaml(yaml)
                } else {
                    Toast.makeText(this, "Не удалось изменить состояние расширения", Toast.LENGTH_SHORT).show()
                }
                overlays.refreshExtensionsIfVisible()
            }
        }
    }

    private fun uninstallUserExtension(extId: String) {
        geckoHost.uninstallExtension(extId) { ok ->
            runOnUiThread {
                if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                if (ok) {
                    val (_, yaml) = core.removeExtension(extId)
                    geckoHost.persistConfigYaml(yaml)
                    Toast.makeText(this, "Расширение удалено", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Не удалось удалить расширение", Toast.LENGTH_SHORT).show()
                }
                overlays.refreshExtensionsIfVisible()
            }
        }
    }

    private fun showExtensionPopup(title: String, session: GeckoSession) {
        closeExtensionPopup()
        val pal = ThemePalette.from(themeConfig)
        if (extPopupOverlay == null) {
            val backdrop = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor("#88000000"))
                isClickable = true
                isFocusable = true
                visibility = View.GONE
                setOnClickListener { closeExtensionPopup() }
            }
            val sheet = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                background = GradientDrawable().apply {
                    setColor(pal.sheetFill)
                    cornerRadii = floatArrayOf(
                        dp(22).toFloat(), dp(22).toFloat(),
                        dp(22).toFloat(), dp(22).toFloat(),
                        0f, 0f, 0f, 0f
                    )
                    setStroke(dp(1), pal.dividerStrong)
                }
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.BOTTOM
                ).apply {
                    topMargin = statusBarInsetPx + dp(72)
                    leftMargin = leftInsetPx
                    rightMargin = rightInsetPx
                }
            }
            val hdr = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(12), dp(10), dp(10))
            }
            val titleView = TextView(this).apply {
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val closeBtn = TextView(this).apply {
                text = "×"
                contentDescription = "Закрыть окно расширения"
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                setOnClickListener { closeExtensionPopup() }
            }
            hdr.addView(titleView)
            hdr.addView(closeBtn)
            sheet.addView(hdr)

            val gv = GeckoView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }
            sheet.addView(gv)
            backdrop.addView(sheet)
            rootContainer.addView(
                backdrop,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            extPopupOverlay = backdrop
            extPopupSheet = sheet
            extPopupTitle = titleView
            extPopupClose = closeBtn
            extPopupGeckoView = gv
        }
        extPopupSheet?.let { sh ->
            sh.background = GradientDrawable().apply {
                setColor(pal.sheetFill)
                cornerRadii = floatArrayOf(
                    dp(22).toFloat(), dp(22).toFloat(),
                    dp(22).toFloat(), dp(22).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setStroke(dp(1), pal.dividerStrong)
            }
            sh.setPadding(0, 0, 0, maxOf(navBarInsetPx, imeInsetPx))
            (sh.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = statusBarInsetPx + dp(72)
                lp.leftMargin = leftInsetPx
                lp.rightMargin = rightInsetPx
                sh.layoutParams = lp
            }
        }
        extPopupTitle?.apply {
            text = title
            setTextColor(pal.textPrimary)
        }
        extPopupClose?.setTextColor(pal.textMuted)
        extPopupSession = session
        extPopupGeckoView?.setSession(session)
        extPopupOverlay?.visibility = View.VISIBLE
        syncChromeVisibility()
    }

    private fun closeExtensionPopup() {
        val gv = extPopupGeckoView
        val s = extPopupSession
        extPopupSession = null
        try {
            if (gv?.session != null) gv.releaseSession()
        } catch (_: Exception) {}
        try {
            if (s != null && s.isOpen) s.close()
        } catch (_: Exception) {}
        extPopupOverlay?.visibility = View.GONE
        syncChromeVisibility()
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
        extPopupOverlay?.visibility == View.VISIBLE -> {
            closeExtensionPopup()
            true
        }
        isFullScreen && activeTab != null -> {
            geckoHost.exitFullScreen(activeTab!!.id)
            true
        }
        findBar?.visibility == View.VISIBLE -> {
            closeFindBar()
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
        appearance.isVisible() -> {
            appearance.close()
            true
        }
        overlays.isAnyVisible() -> {
            overlays.closeAll()
            true
        }
        activeTab != null && geckoHost.goBack(activeTab!!.id) -> true
        else -> false
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!handleBackAction()) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun configureEdgeToEdge() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    private fun applySystemBarIcons(isLight: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ctrl = window.insetsController ?: return
            val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            ctrl.setSystemBarsAppearance(if (isLight) mask else 0, mask)
        } else {
            @Suppress("DEPRECATION")
            var vis = window.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            val flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            vis = if (isLight) vis or flags else vis and flags.inv()
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = vis
        }
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        wallpaperImage = findViewById(R.id.wallpaperImage)
        wallpaperScrim = findViewById(R.id.wallpaperScrim)
        defaultLogoGroup = findViewById(R.id.defaultLogoGroup)
        speedDialContainer = findViewById(R.id.speedDialContainer)
        geckoContainer = findViewById(R.id.geckoContainer)
        topBar = findViewById(R.id.topBar)
        urlCapsule = findViewById(R.id.urlCapsule)
        privateBadge = findViewById(R.id.privateBadge)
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
        searchCapsule = searchOverlay.getChildAt(0) as LinearLayout
        searchInput = findViewById(R.id.searchInput)
        btnCloseSearch = findViewById(R.id.btnCloseSearch)
        suggestionsScroll = searchOverlay.getChildAt(1) as ScrollView
        suggestionsList = findViewById(R.id.suggestionsList)
    }

    private fun setupInsets() {
        rootContainer.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                statusBarInsetPx = sys.top
                navBarInsetPx = sys.bottom
                leftInsetPx = sys.left
                rightInsetPx = sys.right
                imeInsetPx = insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION")
                statusBarInsetPx = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                navBarInsetPx = insets.systemWindowInsetBottom
                @Suppress("DEPRECATION")
                leftInsetPx = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                rightInsetPx = insets.systemWindowInsetRight
                imeInsetPx = 0
            }
            applyChromeInsets()
            insets
        }
    }

    private fun applyChromeInsets() {
        val pad12 = dp(12)
        val pad8 = dp(8)
        val isBottomBar = themeConfig.barPosition == "bottom"

        val topLp = topBar.layoutParams as FrameLayout.LayoutParams
        val progLp = pageProgress.layoutParams as FrameLayout.LayoutParams
        val dockLp = bottomDock.layoutParams as FrameLayout.LayoutParams
        val geckoLp = geckoContainer.layoutParams as FrameLayout.LayoutParams

        val findOpen = findBar?.visibility == View.VISIBLE
        if (isBottomBar) {
            topLp.gravity = Gravity.BOTTOM
            topLp.bottomMargin = navBarInsetPx + dp(70)
            topLp.topMargin = 0
            topBar.setPadding(leftInsetPx + pad12, pad8, rightInsetPx + pad12, pad8)
            dockLp.bottomMargin = navBarInsetPx + dp(12)
            dockLp.leftMargin = leftInsetPx + pad12
            dockLp.rightMargin = rightInsetPx + pad12
            progLp.gravity = Gravity.TOP
            progLp.topMargin = if (findOpen) statusBarInsetPx + dp(60) else statusBarInsetPx
            progLp.leftMargin = leftInsetPx
            progLp.rightMargin = rightInsetPx
            geckoLp.topMargin = when {
                isFullScreen -> 0
                findOpen -> statusBarInsetPx + dp(62)
                else -> statusBarInsetPx
            }
            geckoLp.bottomMargin = if (isFullScreen) 0 else navBarInsetPx + dp(132)
            geckoLp.leftMargin = if (isFullScreen) 0 else leftInsetPx
            geckoLp.rightMargin = if (isFullScreen) 0 else rightInsetPx
        } else {
            topLp.gravity = Gravity.TOP
            topLp.topMargin = 0
            topLp.bottomMargin = 0
            topBar.setPadding(leftInsetPx + pad12, statusBarInsetPx + pad8, rightInsetPx + pad12, pad8)
            dockLp.bottomMargin = navBarInsetPx + dp(12)
            dockLp.leftMargin = leftInsetPx + pad12
            dockLp.rightMargin = rightInsetPx + pad12
            progLp.gravity = Gravity.TOP
            progLp.topMargin = statusBarInsetPx + dp(60)
            progLp.leftMargin = leftInsetPx
            progLp.rightMargin = rightInsetPx
            geckoLp.topMargin = if (isFullScreen) 0 else statusBarInsetPx + dp(62)
            geckoLp.bottomMargin = if (isFullScreen) 0 else navBarInsetPx + dp(74)
            geckoLp.leftMargin = if (isFullScreen) 0 else leftInsetPx
            geckoLp.rightMargin = if (isFullScreen) 0 else rightInsetPx
        }
        topBar.layoutParams = topLp
        pageProgress.layoutParams = progLp
        bottomDock.layoutParams = dockLp
        geckoContainer.layoutParams = geckoLp

        val overlayBottomPx = maxOf(navBarInsetPx, imeInsetPx)
        searchOverlay.setPadding(leftInsetPx + pad12, statusBarInsetPx + pad8, rightInsetPx + pad12, overlayBottomPx + pad8)
        tabsContentCol?.setPadding(leftInsetPx + dp(16), statusBarInsetPx + dp(16), rightInsetPx + dp(16), overlayBottomPx + dp(16))
        (findBar?.layoutParams as? FrameLayout.LayoutParams)?.let { flp ->
            flp.topMargin = statusBarInsetPx + dp(8)
            flp.leftMargin = leftInsetPx + pad12
            flp.rightMargin = rightInsetPx + pad12
            findBar?.layoutParams = flp
        }
        if (::overlays.isInitialized) overlays.updateInsets(statusBarInsetPx, overlayBottomPx, leftInsetPx, rightInsetPx)
        if (::appearance.isInitialized) appearance.updateInsets(statusBarInsetPx, overlayBottomPx, leftInsetPx, rightInsetPx)
        extPopupSheet?.let { sh ->
            sh.setPadding(0, 0, 0, overlayBottomPx)
            (sh.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = statusBarInsetPx + dp(72)
                lp.leftMargin = leftInsetPx
                lp.rightMargin = rightInsetPx
                sh.layoutParams = lp
            }
        }
    }

    private fun applyAndPersistTheme(next: ThemeConfig) {
        themeConfig = core.updateTheme(next)
        geckoHost.setPreferredColorScheme(themeConfig.theme.equals("light", ignoreCase = true))
        applyThemeVisuals()
        applyChromeInsets()
        if (::overlays.isInitialized) overlays.refreshThemeIfVisible()
    }

    private fun applyThemeVisuals() {
        val pal = ThemePalette.from(themeConfig)
        applySystemBarIcons(pal.isLight)

        rootContainer.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(pal.wpCenter, pal.wpMid, pal.wpEdge)
        )
        geckoView?.setBackgroundColor(pal.bg)

        val wpPath = themeConfig.wallpaperPath
        val filesRoot = try { filesDir.canonicalFile } catch (_: Exception) { filesDir }
        val wpFile = if (!wpPath.isNullOrBlank()) {
            try {
                val cand = File(wpPath).canonicalFile
                if (cand.path.startsWith(filesRoot.path + File.separator) && cand.isFile) cand else null
            } catch (_: Exception) {
                null
            }
        } else null
        if (wpFile != null) {
            val mtime = wpFile.lastModified()
            if (cachedWallpaperPath != wpPath || cachedWallpaperMtime != mtime || cachedWallpaperBitmap == null) {
                cachedWallpaperBitmap = BitmapFactory.decodeFile(wpPath)
                cachedWallpaperPath = wpPath
                cachedWallpaperMtime = mtime
            }
            if (cachedWallpaperBitmap != null) {
                wallpaperImage.setImageBitmap(cachedWallpaperBitmap)
                wallpaperImage.visibility = View.VISIBLE
            } else {
                wallpaperImage.setImageDrawable(null)
                wallpaperImage.visibility = View.GONE
            }
        } else {
            cachedWallpaperBitmap = null
            cachedWallpaperPath = null
            cachedWallpaperMtime = -1L
            wallpaperImage.setImageDrawable(null)
            wallpaperImage.visibility = View.GONE
        }
        val dimAlpha = (themeConfig.wpDim.coerceIn(0f, 0.7f) * 255f).toInt()
        wallpaperScrim.setBackgroundColor(Color.argb(dimAlpha, 0, 0, 0))

        val capsuleBg = GradientDrawable().apply {
            setColor(pal.chromeFill)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), pal.dividerStrong)
        }
        urlCapsule.background = capsuleBg
        bottomDock.background = GradientDrawable().apply {
            setColor(pal.chromeFill)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), pal.dividerStrong)
        }
        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(pal.withAlpha(pal.chromeBase, (pal.uiAlpha * 0.92f).coerceIn(0.25f, 1.0f)))
            setStroke(dp(1), pal.dividerStrong)
        }
        btnModules.background = circleBg
        btnMenu.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(pal.withAlpha(pal.chromeBase, (pal.uiAlpha * 0.92f).coerceIn(0.25f, 1.0f)))
            setStroke(dp(1), pal.dividerStrong)
        }

        val iconTint = pal.textPrimary
        (urlCapsule.getChildAt(1) as? ImageView)?.setColorFilter(pal.textMuted)
        btnModules.setColorFilter(iconTint)
        btnMenu.setColorFilter(iconTint)
        navPanel.setColorFilter(iconTint)
        navBack.setColorFilter(iconTint)
        navSearch.setColorFilter(iconTint)
        navForward.setColorFilter(iconTint)
        tabCountBadge.setTextColor(iconTint)
        tabCountBadge.background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(7).toFloat()
            setStroke(dp(2), iconTint)
        }
        pageProgress.progressTintList = android.content.res.ColorStateList.valueOf(pal.accent)

        searchOverlay.setBackgroundColor(pal.sheetFill)
        searchCapsule.background = GradientDrawable().apply {
            setColor(pal.cardFill)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), pal.dividerStrong)
        }
        (searchCapsule.getChildAt(0) as? ImageView)?.setColorFilter(pal.textMuted)
        searchInput.setTextColor(pal.textPrimary)
        searchInput.setHintTextColor(pal.textMuted)
        btnCloseSearch.setTextColor(pal.textMuted)
        val opaqueFindBg = Color.rgb(
            Color.red(pal.chromeBase),
            Color.green(pal.chromeBase),
            Color.blue(pal.chromeBase)
        )
        findBar?.background = GradientDrawable().apply {
            setColor(opaqueFindBg)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), pal.dividerStrong)
        }
        findInput?.setTextColor(pal.textPrimary)
        findInput?.setHintTextColor(pal.textMuted)
        findCounter?.setTextColor(pal.textMuted)
        findPrevBtn?.setTextColor(pal.textPrimary)
        findNextBtn?.setTextColor(pal.textPrimary)
        findCloseBtn?.setTextColor(pal.textMuted)

        // Keep Orbit Plume watermark visible & readable across Dark/OLED/Light when no custom wallpaper is active
        (defaultLogoGroup.getChildAt(0) as? ImageView)?.setColorFilter(pal.textPrimary)
        (defaultLogoGroup.getChildAt(1) as? TextView)?.setTextColor(pal.textPrimary)
        defaultLogoGroup.alpha = if (wallpaperImage.visibility == View.VISIBLE) 0f else if (pal.isLight) 0.28f else 0.34f
        refreshSpeedDial()
    }

    private fun refreshSpeedDial() {
        val mode = themeConfig.speedDialMode
        speedDialContainer.removeAllViews()
        val isBlankNewTab = activeTab?.let { it.url.isNullOrEmpty() && it.sessionState.isNullOrEmpty() } ?: true
        if (!isBlankNewTab || mode == "off") {
            speedDialContainer.visibility = View.GONE
            defaultLogoGroup.translationY = 0f
            return
        }
        val bookmarks = core.listBookmarks(if (mode == "row") 4 else 8)
        if (bookmarks.isEmpty()) {
            speedDialContainer.visibility = View.GONE
            defaultLogoGroup.translationY = 0f
            return
        }
        val pal = ThemePalette.from(themeConfig)
        val perRow = 4
        defaultLogoGroup.translationY = -dp(92).toFloat()
        speedDialContainer.translationY = dp(56).toFloat()
        speedDialContainer.visibility = View.VISIBLE
        var idx = 0
        while (idx < bookmarks.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = dp(10) }
            }
            for (c in 0 until perRow) {
                val b = bookmarks.getOrNull(idx + c) ?: break
                val host = extractCleanHost(b.url) ?: b.url
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(10), dp(8), dp(8))
                    background = GradientDrawable().apply {
                        setColor(pal.cardFill)
                        cornerRadius = dp(16).toFloat()
                        setStroke(dp(1), pal.divider)
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                        if (c > 0) marginStart = dp(8)
                    }
                    setOnClickListener { navigateInput(b.url) }
                    addView(TextView(context).apply {
                        text = host.firstOrNull()?.uppercase() ?: "•"
                        setTextColor(pal.accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                        gravity = Gravity.CENTER
                    })
                    addView(TextView(context).apply {
                        text = b.title.ifBlank { host }
                        setTextColor(pal.textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER
                        setPadding(0, dp(4), 0, 0)
                    })
                }
                row.addView(tile)
            }
            speedDialContainer.addView(row)
            idx += perRow
        }
    }

    private fun wireControls() {
        urlCapsule.setOnClickListener { openSearchOverlay() }
        navSearch.setOnClickListener { openSearchOverlay() }

        // User-requested UX: `×` clears all input text without closing search overlay
        btnCloseSearch.setOnClickListener {
            searchInput.text?.clear()
            searchInput.requestFocus()
            refreshSuggestions("")
        }
        // Tapping empty dimmed area below suggestions closes search overlay
        searchOverlay.setOnClickListener { closeSearchOverlay() }
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var scrollDownX = 0f
        var scrollDownY = 0f
        suggestionsScroll.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    scrollDownX = ev.x
                    scrollDownY = ev.y
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val dx = kotlin.math.abs(ev.x - scrollDownX)
                    val dy = kotlin.math.abs(ev.y - scrollDownY)
                    if (dx <= touchSlop && dy <= touchSlop && ev.y > suggestionsList.height) {
                        closeSearchOverlay()
                    }
                }
            }
            false
        }

        navBack.setOnClickListener { activeTab?.let { geckoHost.goBack(it.id) } }
        navForward.setOnClickListener { activeTab?.let { geckoHost.goForward(it.id) } }
        navPanel.setOnClickListener {
            closeFindBar()
            closeSearchOverlay()
            closeTabsOverlay()
            appearance.close()
            overlays.openPanel(QuellOverlays.PanelTab.BOOKMARKS)
        }
        btnModules.setOnClickListener {
            closeFindBar()
            closeSearchOverlay()
            closeTabsOverlay()
            appearance.close()
            overlays.openShieldSheet()
        }
        navTabs.setOnClickListener {
            closeFindBar()
            closeSearchOverlay()
            overlays.closeAll()
            appearance.close()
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

    private fun openAppearanceSheet() {
        closeFindBar()
        closeSearchOverlay()
        closeTabsOverlay()
        overlays.closeAll()
        appearance.open()
    }

    private fun showQuickMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val tab = activeTab
        val isDesktop = tab != null && geckoHost.isDesktopMode(tab.id)
        popup.menu.add(0, 1, 0, "Новая вкладка")
        popup.menu.add(0, 5, 1, "Приватная вкладка")
        popup.menu.add(0, 6, 2, "В закладки / убрать")
        popup.menu.add(0, 8, 3, "Найти на странице")
        popup.menu.add(0, 9, 4, if (isDesktop) "✓ Версия для ПК" else "Версия для ПК")
        popup.menu.add(0, 10, 5, "Поделиться")
        popup.menu.add(0, 11, 6, "Внешний вид")
        popup.menu.add(0, 7, 7, "Щит Quell ($shieldTotalBlocked), защита и ОЗУ")
        popup.menu.add(0, 2, 8, "Обновить страницу")
        popup.menu.add(0, 3, 9, "Освободить ОЗУ (Trim)")
        popup.menu.add(0, 4, 10, "О Quell")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { createAndSwitchNewTab(isPrivate = false); true }
                5 -> { createAndSwitchNewTab(isPrivate = true); true }
                6 -> {
                    val url = tab?.url
                    if (!url.isNullOrBlank()) {
                        val saved = core.toggleBookmark(url, tab.title.ifBlank { displayHost(url) })
                        refreshSpeedDial()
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
                8 -> { openFindBar(); true }
                9 -> {
                    if (tab != null && !tab.url.isNullOrBlank()) {
                        geckoHost.setDesktopMode(tab.id, !isDesktop)
                    } else {
                        Toast.makeText(this, "Сначала откройте сайт", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                10 -> {
                    val url = tab?.url
                    if (!url.isNullOrBlank()) {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, url)
                        }
                        startActivity(Intent.createChooser(send, "Поделиться ссылкой"))
                    }
                    true
                }
                11 -> { openAppearanceSheet(); true }
                7 -> { closeFindBar(); overlays.openShieldSheet(); true }
                2 -> { tab?.let { reloadOrRestoreTab(it) }; true }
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
                        "Quell 0.3 • Вкладок: ${tabs.size}, сессий: ${geckoHost.activeSessionCount()}, заблокировано: $shieldTotalBlocked",
                        Toast.LENGTH_LONG
                    ).show()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    // --- Find in Page Bar ---

    private fun openFindBar() {
        val tab = activeTab ?: return
        if (tab.url.isNullOrBlank()) {
            Toast.makeText(this, "Сначала откройте сайт", Toast.LENGTH_SHORT).show()
            return
        }
        if (findBar == null) {
            val pal = ThemePalette.from(themeConfig)
            val opaqueFindBg = Color.rgb(
                Color.red(pal.chromeBase),
                Color.green(pal.chromeBase),
                Color.blue(pal.chromeBase)
            )
            val bar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    setColor(opaqueFindBg)
                    cornerRadius = dp(999).toFloat()
                    setStroke(dp(1), pal.dividerStrong)
                }
            }
            val inp = EditText(this).apply {
                hint = "Поиск на странице"
                setSingleLine(true)
                background = null
                setTextColor(pal.textPrimary)
                setHintTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                        val q = s?.toString().orEmpty()
                        activeTab?.let { t ->
                            if (q.isEmpty()) {
                                geckoHost.clearFind(t.id)
                                findCounter?.text = ""
                            } else {
                                geckoHost.findInPage(t.id, q) { cur, total ->
                                    runOnUiThread {
                                        if (findBar?.visibility == View.VISIBLE && activeTab?.id == t.id) {
                                            findCounter?.text = "$cur/$total"
                                        }
                                    }
                                }
                            }
                        }
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
            }
            val counter = TextView(this).apply {
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(6), 0, dp(6), 0)
            }
            val prev = TextView(this).apply {
                text = "↑"
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    val q = inp.text?.toString().orEmpty()
                    activeTab?.let { t ->
                        if (q.isNotEmpty()) geckoHost.findInPage(t.id, q, backwards = true) { cur, total ->
                            runOnUiThread {
                                if (findBar?.visibility == View.VISIBLE && activeTab?.id == t.id) {
                                    counter.text = "$cur/$total"
                                }
                            }
                        }
                    }
                }
            }
            val next = TextView(this).apply {
                text = "↓"
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    val q = inp.text?.toString().orEmpty()
                    activeTab?.let { t ->
                        if (q.isNotEmpty()) geckoHost.findInPage(t.id, q, backwards = false) { cur, total ->
                            runOnUiThread {
                                if (findBar?.visibility == View.VISIBLE && activeTab?.id == t.id) {
                                    counter.text = "$cur/$total"
                                }
                            }
                        }
                    }
                }
            }
            val close = TextView(this).apply {
                text = "×"
                contentDescription = "Закрыть поиск на странице"
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setPadding(dp(10), dp(4), dp(8), dp(4))
                setOnClickListener { closeFindBar() }
            }
            bar.addView(inp)
            bar.addView(counter)
            bar.addView(prev)
            bar.addView(next)
            bar.addView(close)
            rootContainer.addView(
                bar,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    dp(48),
                    Gravity.TOP
                ).apply {
                    leftMargin = leftInsetPx + dp(12)
                    rightMargin = rightInsetPx + dp(12)
                    topMargin = statusBarInsetPx + dp(8)
                }
            )
            findBar = bar
            findInput = inp
            findCounter = counter
            findPrevBtn = prev
            findNextBtn = next
            findCloseBtn = close
        }
        val isPriv = activeTab?.isPrivate == true
        findInput?.imeOptions = if (isPriv && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        } else {
            EditorInfo.IME_ACTION_SEARCH
        }
        findBar?.visibility = View.VISIBLE
        syncChromeVisibility()
        applyChromeInsets()
        findInput?.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.restartInput(findInput)
        imm?.showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun closeFindBar() {
        findInput?.let { inp ->
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(inp.windowToken, 0)
            inp.text?.clear()
        }
        activeTab?.let { geckoHost.clearFind(it.id) }
        findCounter?.text = ""
        findBar?.visibility = View.GONE
        syncChromeVisibility()
        applyChromeInsets()
    }

    private fun syncChromeVisibility() {
        val overlayOpen = searchOverlay.visibility == View.VISIBLE ||
            tabsOverlay?.visibility == View.VISIBLE ||
            extPopupOverlay?.visibility == View.VISIBLE ||
            (::overlays.isInitialized && overlays.isAnyVisible()) ||
            (::appearance.isInitialized && appearance.isVisible())
        val findCoversTop = findBar?.visibility == View.VISIBLE &&
            themeConfig.barPosition != "bottom"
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
            findCoversTop -> {
                topBar.visibility = View.INVISIBLE
                bottomDock.visibility = View.VISIBLE
            }
            else -> {
                topBar.visibility = View.VISIBLE
                bottomDock.visibility = View.VISIBLE
            }
        }
    }

    private fun openSearchOverlay() {
        closeFindBar()
        closeTabsOverlay()
        overlays.closeAll()
        appearance.close()
        val isPriv = activeTab?.isPrivate == true
        // Disable keyboard learning in private mode
        val baseIme = EditorInfo.IME_ACTION_GO
        searchInput.imeOptions = if (isPriv && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            baseIme or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        } else {
            baseIme
        }
        searchInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        searchOverlay.visibility = View.VISIBLE
        syncChromeVisibility()
        val currentUrl = activeTab?.url.orEmpty()
        searchInput.setText(currentUrl)
        searchInput.setSelection(currentUrl.length)
        searchInput.requestFocus()
        refreshSuggestions(currentUrl)
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.restartInput(searchInput)
        imm?.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
        searchOverlay.post { geckoHost.warmUp() }
    }

    private fun closeSearchOverlay() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchOverlay.visibility = View.GONE
        syncChromeVisibility()
    }

    private fun refreshSuggestions(prefix: String) {
        val includeHistory = !(activeTab?.isPrivate == true && privacyConfig.privateHideHistorySuggestions)
        val items = core.querySuggestions(prefix, 8, includeHistory = includeHistory)
        suggestionsList.removeAllViews()
        if (items.isEmpty()) return

        val total = items.size
        for (i in 0 until total) {
            suggestionsList.addView(buildSuggestionBlock(items[i], i, total))
        }
    }

    private fun buildSuggestionBlock(item: SuggestionItem, index: Int, total: Int): View {
        val pal = ThemePalette.from(themeConfig)
        val rBig = dp(18).toFloat()
        val rSmall = dp(4).toFloat()
        val radii = when {
            total == 1 -> floatArrayOf(rBig, rBig, rBig, rBig, rBig, rBig, rBig, rBig)
            index == 0 -> floatArrayOf(rBig, rBig, rBig, rBig, rSmall, rSmall, rSmall, rSmall)
            index == total - 1 -> floatArrayOf(rSmall, rSmall, rSmall, rSmall, rBig, rBig, rBig, rBig)
            else -> floatArrayOf(rSmall, rSmall, rSmall, rSmall, rSmall, rSmall, rSmall, rSmall)
        }
        val bg = GradientDrawable().apply {
            setColor(pal.cardFill)
            cornerRadii = radii
            setStroke(dp(1), pal.dividerStrong)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(16), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52)
            ).apply { if (index > 0) topMargin = dp(3) }
            setOnClickListener {
                closeSearchOverlay()
                navigateInput(item.url)
            }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = if (item.title.isNotBlank()) item.title else displayHost(item.url)
            setTextColor(pal.textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(this).apply {
            text = item.url
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(textCol)
        row.addView(TextView(this).apply {
            text = "↖"
            setTextColor(pal.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(14), dp(12), dp(6), dp(12))
            setOnClickListener {
                searchInput.setText(item.url)
                searchInput.setSelection(item.url.length)
            }
        })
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
        val updatedTab = tab.copy(url = targetUrl, title = "", sessionState = null)
        activeTab = updatedTab
        tabTitles.remove(tab.id)
        tabUrls[tab.id] = targetUrl
        tabProgress[tab.id] = 12
        pageProgress.visibility = View.VISIBLE
        pageProgress.progress = 12
        ensureGeckoViewAttached()
        geckoHost.applyEffects(result.effects, skipActivateTabId = tab.id) { id -> findTabById(id) }
        geckoHost.loadUrl(tab.id, tab.isPrivate, targetUrl)
        val totalTabs = core.listTabs(true).size
        renderActiveTab(updatedTab, totalTabs)
        android.util.Log.i("QuellDiag", "nav tabs=$totalTabs liveSessions=${geckoHost.activeSessionCount()} shieldBlocked=$shieldTotalBlocked private=${tab.isPrivate}")
    }

    private fun reloadOrRestoreTab(tab: TabRecord) {
        if (geckoHost.hasLiveSession(tab.id)) {
            geckoHost.reload(tab.id)
        } else if (!tab.url.isNullOrBlank() || !tab.sessionState.isNullOrBlank()) {
            ensureGeckoViewAttached()
            val (selected, effects) = core.selectTab(tab.id)
            if (selected != null) activeTab = selected
            val toApply = if (effects.any { it is EngineEffect.ActivateOrRestore && it.tabId == tab.id }) {
                effects
            } else {
                effects + EngineEffect.ActivateOrRestore(tab.id)
            }
            geckoHost.applyEffects(toApply) { id -> findTabById(id) }
        }
    }

    private fun resetFullScreenIfNeeded() {
        if (!isFullScreen) return
        isFullScreen = false
        syncChromeVisibility()
        applyChromeInsets()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.systemBars())
        }
    }

    private fun createAndSwitchNewTab(isPrivate: Boolean = false) {
        closeFindBar()
        resetFullScreenIfNeeded()
        val (newTab, effects) = core.createTab(isPrivate)
        activeTab = newTab
        geckoHost.applyEffects(effects) { id -> findTabById(id) }
        renderActiveTab(newTab, core.listTabs(true).size)
    }

    private fun selectTabById(tabId: Long) {
        closeFindBar()
        resetFullScreenIfNeeded()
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
        val wasActive = activeTab?.id == tabId
        if (wasActive) {
            closeFindBar()
            resetFullScreenIfNeeded()
        }
        tabTitles.remove(tabId)
        tabUrls.remove(tabId)
        tabAudioPlaying.remove(tabId)
        tabProgress.remove(tabId)
        lastRecoveryMs.remove(tabId)
        geckoHost.removeDesktopMode(tabId)
        val (nextActive, effects) = core.closeTab(tabId)
        if (wasActive) {
            if (nextActive != null) {
                activeTab = nextActive
                if (!nextActive.url.isNullOrEmpty() || !nextActive.sessionState.isNullOrEmpty()) {
                    ensureGeckoViewAttached()
                }
                geckoHost.applyEffects(effects) { id -> findTabById(id) }
                renderActiveTab(nextActive, core.listTabs(true).size)
            }
        } else {
            // Only evict the closed background tab; keep the foreground tab and FLAG_SECURE intact!
            geckoHost.applyEffects(effects.filter { it is EngineEffect.EvictAndClose }) { id -> findTabById(id) }
            tabCountBadge.text = core.listTabs(true).size.coerceAtLeast(1).toString()
        }
        if (tabsOverlay?.visibility == View.VISIBLE) refreshTabsOverlayList()
    }

    private fun renderActiveTab(tab: TabRecord, tabCount: Int) {
        val pal = ThemePalette.from(themeConfig)
        val isBlankNewTab = tab.url.isNullOrEmpty() && tab.sessionState.isNullOrEmpty()
        geckoContainer.visibility = if (isBlankNewTab) View.GONE else View.VISIBLE
        defaultLogoGroup.visibility = if (isBlankNewTab) View.VISIBLE else View.GONE
        privateBadge.visibility = if (tab.isPrivate) View.VISIBLE else View.GONE

        // FLAG_SECURE blocks screenshots & Recents previews while active tab is private
        // OR while viewing the Приватные tab category in TabsOverlay.
        syncWindowSecurityFlag()

        if (isBlankNewTab) {
            urlDisplay.text = if (tab.isPrivate) "Приватная вкладка" else getString(R.string.omnibox_hint)
            urlDisplay.setTextColor(pal.textMuted)
            pageProgress.visibility = View.GONE
            refreshSpeedDial()
        } else {
            speedDialContainer.visibility = View.GONE
            defaultLogoGroup.translationY = 0f
            urlDisplay.text = displayHost(tab.url.orEmpty())
            urlDisplay.setTextColor(pal.textPrimary)
            val prog = tabProgress[tab.id] ?: 100
            if (prog in 1..99 && !isFullScreen) {
                pageProgress.visibility = View.VISIBLE
                pageProgress.progress = prog
            } else {
                pageProgress.visibility = View.GONE
            }
        }

        tabCountBadge.text = tabCount.coerceAtLeast(1).toString()
        updateNavButtons(geckoHost.canGoBack(tab.id), geckoHost.canGoForward(tab.id))
    }

    private fun updateNavButtons(canBack: Boolean, canForward: Boolean) {
        navBack.alpha = if (canBack) 1.0f else 0.34f
        navForward.alpha = if (canForward) 1.0f else 0.34f
    }

    // --- Tabs Switcher (Обычные / Приватные / Закрытые; List 0 MB / Cards 2x2) ---

    private fun openTabsOverlay() {
        closeFindBar()
        if (tabsOverlay == null) buildTabsOverlay()
        tabsCategory = if (activeTab?.isPrivate == true) TabsCategory.PRIVATE else TabsCategory.NORMAL
        refreshTabsOverlayList()
        tabsOverlay?.visibility = View.VISIBLE
        syncChromeVisibility()
    }

    private fun syncWindowSecurityFlag() {
        val shouldSecure = activeTab?.isPrivate == true ||
            (tabsOverlay?.visibility == View.VISIBLE && tabsCategory == TabsCategory.PRIVATE)
        if (shouldSecure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun closeTabsOverlay() {
        tabsOverlay?.visibility = View.GONE
        syncWindowSecurityFlag()
        syncChromeVisibility()
    }

    private fun buildTabsOverlay() {
        val overlay = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(leftInsetPx + dp(16), statusBarInsetPx + dp(16), rightInsetPx + dp(16), maxOf(navBarInsetPx, imeInsetPx) + dp(16))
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val actionBtn = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                when (tabsCategory) {
                    TabsCategory.NORMAL -> {
                        closeTabsOverlay()
                        createAndSwitchNewTab(isPrivate = false)
                    }
                    TabsCategory.PRIVATE -> {
                        closeTabsOverlay()
                        createAndSwitchNewTab(isPrivate = true)
                    }
                    TabsCategory.CLOSED -> {
                        val closed = core.listClosedTabs().firstOrNull() ?: return@setOnClickListener
                        val (restored, effects) = core.restoreClosedTab(closed.id)
                        if (restored != null) {
                            activeTab = restored
                            ensureGeckoViewAttached()
                            geckoHost.applyEffects(effects) { id -> findTabById(id) }
                            renderActiveTab(restored, core.listTabs(true).size)
                        }
                        refreshTabsOverlayList()
                    }
                }
            }
        }
        val closeBtn = TextView(this).apply {
            text = "×"
            contentDescription = "Закрыть вкладки"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener { closeTabsOverlay() }
        }
        header.addView(title)
        header.addView(actionBtn)
        header.addView(closeBtn)
        col.addView(header)

        // Category capsule switcher
        val switcher = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42)
            ).apply { bottomMargin = dp(12) }
        }
        for ((cat, label) in listOf(
            TabsCategory.NORMAL to "Обычные",
            TabsCategory.PRIVATE to "Приватные",
            TabsCategory.CLOSED to "Закрытые"
        )) {
            val btn = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener {
                    tabsCategory = cat
                    refreshTabsOverlayList()
                }
            }
            tabsCatBtns[cat] = btn
            switcher.addView(btn)
        }
        col.addView(switcher)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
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
        tabsTitleView = title
        tabsActionBtn = actionBtn
        tabsCloseBtn = closeBtn
        tabsSwitcher = switcher
        tabsListContainer = list
    }

    private fun refreshTabsOverlayList() {
        val list = tabsListContainer ?: return
        val pal = ThemePalette.from(themeConfig)
        tabsOverlay?.setBackgroundColor(pal.sheetFill)
        tabsTitleView?.setTextColor(pal.textPrimary)
        tabsCloseBtn?.setTextColor(pal.textMuted)
        tabsActionBtn?.apply {
            text = when (tabsCategory) {
                TabsCategory.NORMAL -> "+ Новая"
                TabsCategory.PRIVATE -> "+ Приват."
                TabsCategory.CLOSED -> "Вернуть"
            }
            setTextColor(pal.accentOn)
            background = GradientDrawable().apply {
                setColor(pal.accent)
                cornerRadius = dp(999).toFloat()
            }
        }
        tabsSwitcher?.background = GradientDrawable().apply {
            setColor(pal.cardFill)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), pal.dividerStrong)
        }
        for ((cat, btn) in tabsCatBtns) {
            val active = cat == tabsCategory
            btn.setTextColor(if (active) pal.accentOn else pal.textMuted)
            btn.background = if (active) GradientDrawable().apply {
                setColor(pal.accent)
                cornerRadius = dp(999).toFloat()
            } else null
        }

        list.removeAllViews()
        syncWindowSecurityFlag()
        when (tabsCategory) {
            TabsCategory.NORMAL -> {
                val tabs = core.listTabs(false)
                renderTabsCollection(pal, list, tabs)
            }
            TabsCategory.PRIVATE -> {
                val privTabs = core.listTabs(true).filter { it.isPrivate }
                if (privTabs.isNotEmpty()) {
                    val wipeBtn = TextView(this).apply {
                        text = "Закрыть все приватные (${privTabs.size})"
                        gravity = Gravity.CENTER
                        setTextColor(pal.textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setPadding(dp(14), dp(10), dp(14), dp(10))
                        background = GradientDrawable().apply {
                            setColor(pal.cardFill)
                            cornerRadius = dp(14).toFloat()
                            setStroke(dp(1), Color.parseColor("#66C084FC"))
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(10) }
                        setOnClickListener {
                            val (next, effects) = core.closeAllPrivateTabs()
                            tabUrls.keys.removeAll { it < 0L }
                            tabTitles.keys.removeAll { it < 0L }
                            tabAudioPlaying.keys.removeAll { it < 0L }
                            tabProgress.keys.removeAll { it < 0L }
                            lastRecoveryMs.keys.removeAll { it < 0L }
                            geckoHost.clearPrivateDesktopModes()
                            geckoHost.applyEffects(effects) { id -> findTabById(id) }
                            if (next != null) {
                                activeTab = next
                                if (!next.url.isNullOrEmpty() || !next.sessionState.isNullOrEmpty()) {
                                    ensureGeckoViewAttached()
                                }
                                renderActiveTab(next, core.listTabs(true).size)
                            }
                            refreshTabsOverlayList()
                        }
                    }
                    list.addView(wipeBtn)
                }
                if (privTabs.isEmpty()) {
                    list.addView(TextView(this).apply {
                        text = "Нет открытых приватных вкладок.\nОни живут только в ОЗУ и не сохраняются на диск."
                        setTextColor(pal.textMuted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        gravity = Gravity.CENTER
                        setPadding(dp(20), dp(36), dp(20), dp(36))
                    })
                } else {
                    renderTabsCollection(pal, list, privTabs)
                }
            }
            TabsCategory.CLOSED -> {
                val closed = core.listClosedTabs()
                if (closed.isEmpty()) {
                    list.addView(TextView(this).apply {
                        text = "Нет недавно закрытых вкладок"
                        setTextColor(pal.textMuted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        gravity = Gravity.CENTER
                        setPadding(dp(20), dp(36), dp(20), dp(36))
                    })
                } else {
                    for (t in closed) {
                        val card = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(16), dp(12), dp(16), dp(12))
                            background = GradientDrawable().apply {
                                setColor(pal.cardFill)
                                cornerRadius = dp(16).toFloat()
                                setStroke(dp(1), pal.dividerStrong)
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(8) }
                            setOnClickListener {
                                val (restored, effects) = core.restoreClosedTab(t.id)
                                if (restored != null) {
                                    activeTab = restored
                                    ensureGeckoViewAttached()
                                    geckoHost.applyEffects(effects) { id -> findTabById(id) }
                                    renderActiveTab(restored, core.listTabs(true).size)
                                }
                                closeTabsOverlay()
                            }
                            addView(TextView(context).apply {
                                text = t.title.ifBlank { displayHost(t.url.orEmpty()) }
                                setTextColor(pal.textPrimary)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            })
                            addView(TextView(context).apply {
                                text = t.url.orEmpty()
                                setTextColor(pal.textMuted)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            })
                        }
                        list.addView(card)
                    }
                }
            }
        }
    }

    private fun renderTabsCollection(pal: ThemePalette, list: LinearLayout, tabs: List<TabRecord>) {
        if (themeConfig.tabsView == "grid") {
            var i = 0
            while (i < tabs.size) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
                for (c in 0..1) {
                    val t = tabs.getOrNull(i + c)
                    if (t != null) {
                        val card = buildTabCard(pal, t, isGrid = true)
                        (card.layoutParams as LinearLayout.LayoutParams).apply {
                            width = 0
                            weight = 1f
                            bottomMargin = 0
                            if (c == 1) marginStart = dp(8)
                        }
                        row.addView(card)
                    } else {
                        row.addView(View(this).apply {
                            layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(8) }
                        })
                    }
                }
                list.addView(row)
                i += 2
            }
        } else {
            for (t in tabs) {
                list.addView(buildTabCard(pal, t, isGrid = false))
            }
        }
    }

    private fun buildTabCard(pal: ThemePalette, tab: TabRecord, isGrid: Boolean): LinearLayout {
        val isActive = tab.id == activeTab?.id
        val isLive = geckoHost.hasLiveSession(tab.id)
        val isAudio = tabAudioPlaying[tab.id] == true
        val statusLabel = when {
            isAudio -> "звук"
            isLive -> "в памяти"
            else -> "выгружена (0 МБ)"
        }
        val titleText = when {
            tab.title.isNotBlank() -> tab.title
            !tab.url.isNullOrBlank() -> displayHost(tab.url)
            tab.isPrivate -> "Приватная вкладка"
            else -> "Новая вкладка"
        }
        val strokeColor = when {
            isActive -> pal.accent
            tab.isPrivate -> Color.parseColor("#66C084FC")
            else -> pal.dividerStrong
        }
        return LinearLayout(this).apply {
            orientation = if (isGrid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (isGrid) Gravity.TOP else Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(10), dp(12))
            minimumHeight = if (isGrid) dp(84) else 0
            background = GradientDrawable().apply {
                setColor(pal.cardFill)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(if (isActive) 2 else 1), strokeColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setOnClickListener {
                closeTabsOverlay()
                selectTabById(tab.id)
            }

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = if (isGrid) {
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                } else {
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(context).apply {
                text = if (tab.isPrivate) "● $titleText" else titleText
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isGrid) 13.5f else 14.5f)
                maxLines = if (isGrid) 2 else 1
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(context).apply {
                text = "${tab.url ?: "Пустая"} • $statusLabel"
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
            val closeTab = TextView(context).apply {
                text = "×"
                contentDescription = "Закрыть вкладку"
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                setOnClickListener { closeTabById(tab.id) }
            }
            topRow.addView(textCol)
            topRow.addView(closeTab)
            addView(topRow)
        }
    }

    // --- GeckoHost.Callbacks ---

    override fun onLocationChange(tabId: Long, url: String) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val isWeb = url.startsWith("http://", ignoreCase = true) ||
                url.startsWith("https://", ignoreCase = true)
            if (!isWeb) {
                val isExtPage = url.startsWith("moz-extension://", ignoreCase = true)
                if (isExtPage) {
                    tabUrls[tabId] = url
                    tabTitles.remove(tabId)
                    if (activeTab?.id == tabId) activeTab = activeTab?.copy(url = url, title = "")
                }
                if (activeTab?.id == tabId) {
                    val label = if (isExtPage) {
                        "Расширение"
                    } else {
                        url.substringBefore(':').ifBlank { "page" }.take(24)
                    }
                    urlDisplay.text = label
                    urlDisplay.setTextColor(ThemePalette.from(themeConfig).textMuted)
                    if (isExtPage) {
                        geckoContainer.visibility = View.VISIBLE
                        defaultLogoGroup.visibility = View.GONE
                        speedDialContainer.visibility = View.GONE
                    }
                }
                return@runOnUiThread
            }
            val prevUrl = tabUrls[tabId]
            val titleForUrl = if (prevUrl == url) {
                tabTitles[tabId].orEmpty()
            } else {
                tabTitles.remove(tabId)
                ""
            }
            tabUrls[tabId] = url
            core.recordNavigation(tabId, url, titleForUrl)
            if (activeTab?.id == tabId) {
                activeTab = activeTab?.copy(url = url, title = titleForUrl)
                urlDisplay.text = displayHost(url)
                urlDisplay.setTextColor(ThemePalette.from(themeConfig).textPrimary)
                geckoContainer.visibility = View.VISIBLE
                defaultLogoGroup.visibility = View.GONE
            }
        }
    }

    override fun onTitleChange(tabId: Long, title: String) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            tabTitles[tabId] = title
            val knownUrl = tabUrls[tabId] ?: if (activeTab?.id == tabId) activeTab?.url else null
            if (!knownUrl.isNullOrEmpty() && !knownUrl.startsWith("moz-extension:", true)) {
                core.recordNavigation(tabId, knownUrl, title)
            }
            if (activeTab?.id == tabId) {
                activeTab = activeTab?.copy(title = title)
            }
        }
    }

    override fun onProgressChange(tabId: Long, progress: Int) {
        runOnUiThread {
            if (isDestroyedFlag) return@runOnUiThread
            tabProgress[tabId] = progress
            if (activeTab?.id != tabId) return@runOnUiThread
            if (progress in 1..99 && !isFullScreen) {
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
            if (activeTab?.id == tabId) updateNavButtons(canGoBack, canGoForward)
        }
    }

    override fun onSessionStateChange(tabId: Long, serializedState: String, scrollY: Double) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            core.saveTabState(tabId, serializedState, scrollY)
        }
    }

    override fun onOpenNewTabRequest(url: String, isPrivate: Boolean): Long {
        if (isDestroyedFlag || !core.isOpen()) return 0L
        val (newTab, effects) = core.createTab(isPrivate, isPopup = true, initialUrl = url)
        val createdTab = newTab.copy(url = url)
        activeTab = createdTab
        tabUrls[newTab.id] = url
        geckoHost.applyEffects(effects, skipActivateTabId = newTab.id) { id -> findTabById(id) }
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            closeFindBar()
            resetFullScreenIfNeeded()
            ensureGeckoViewAttached()
            renderActiveTab(createdTab, core.listTabs(true).size)
        }
        return newTab.id
    }

    override fun onFullScreen(tabId: Long, fullScreen: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag) return@runOnUiThread
            if (activeTab?.id != tabId) return@runOnUiThread
            if (fullScreen) closeFindBar()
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
            core.markTabEvicted(tabId)
            if (activeTab?.id == tabId) {
                resetFullScreenIfNeeded()
                val now = android.os.SystemClock.elapsedRealtime()
                val prev = lastRecoveryMs[tabId] ?: 0L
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
                    reloadOrRestoreTab(tab)
                }
            }
        }
    }

    override fun onExternalScheme(uri: String, isPrivate: Boolean): Boolean {
        val parsed = try { Uri.parse(uri) } catch (_: Exception) { return false }
        val scheme = parsed.scheme?.lowercase() ?: return false
        if (scheme !in setOf("mailto", "tel", "sms", "market", "geo")) return false
        val launch = {
            try {
                val intent = Intent(Intent.ACTION_VIEW, parsed).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Нет приложения для $scheme:", Toast.LENGTH_SHORT).show()
            }
        }
        if (isPrivate || activeTab?.isPrivate == true) {
            runOnUiThread {
                if (isDestroyedFlag) return@runOnUiThread
                val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Открыть внешнее приложение?")
                    .setMessage("Приватная вкладка хочет открыть ссылку ($scheme:).")
                    .setPositiveButton("Открыть") { _, _ -> launch() }
                    .setNegativeButton("Отмена", null)
                    .create()
                dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                dlg.show()
                activeDialogs.removeAll { !it.isShowing }
                activeDialogs.add(dlg)
            }
            return true
        }
        launch()
        return true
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
        val (blocked, total) = core.checkAdblock(url, pageUrl, isPrivate = tabId < 0L)
        if (blocked && tabId > 0L) {
            shieldTotalBlocked = total
            shieldDirty = true
            android.util.Log.i("QuellDiag", "shield +1 (subframe) total=$shieldTotalBlocked")
        }
        return blocked
    }

    override fun onShieldBlocked(count: Long, source: String) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            shieldTotalBlocked = core.recordShieldBlocked(count)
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

    override fun onDownloadRequest(
        url: String,
        mimeType: String,
        contentDisposition: String?,
        contentLength: Long,
        isPrivate: Boolean
    ) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val isHttp = url.startsWith("http://", ignoreCase = true)
            if (isHttp && privacyConfig.httpsOnly && !isLocalHttpUrl(url)) {
                Toast.makeText(this, "HTTPS-Only: небезопасная HTTP-загрузка заблокирована", Toast.LENGTH_LONG).show()
                return@runOnUiThread
            }
            val cleanMime = mimeType.substringBefore(';').trim()
            val guessed = URLUtil.guessFileName(url, contentDisposition, cleanMime.ifBlank { null })
            val filename = sanitizeFilename(guessed)
            val schemeLabel = if (isHttp) "http://" else "https://"
            val origin = extractCleanHost(url)?.let { "$schemeLabel$it" } ?: url
            val httpWarn = if (isHttp) "\nВнимание: незашифрованное HTTP-соединение" else ""
            val privacyNote = if (isPrivate) {
                "\nВнимание: системный DownloadManager выполняется вне приватной сессии (в истории Quell не сохраняется)."
            } else ""
            val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Скачать файл?")
                .setMessage("$filename\nИсточник: $origin$httpWarn$privacyNote")
                .setPositiveButton("Скачать") { _, _ ->
                    val startDl = {
                        try {
                            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                            val req = DownloadManager.Request(Uri.parse(url))
                                .setTitle(filename)
                                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                            if (cleanMime.isNotBlank()) req.setMimeType(cleanMime)
                            dm.enqueue(req)
                            if (!isPrivate && core.isOpen()) {
                                core.addDownload(url, filename, cleanMime, contentLength, "queued")
                            }
                            Toast.makeText(
                                this,
                                if (isPrivate) "Загрузка запущена" else "Загрузка: $filename",
                                Toast.LENGTH_SHORT
                            ).show()
                        } catch (e: Exception) {
                            Toast.makeText(this, "Ошибка загрузки: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                        checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                    ) {
                        pendingDownloadAction = startDl
                        requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE_PERM)
                    } else {
                        startDl()
                    }
                }
                .setNegativeButton("Отмена", null)
                .create()
            if (isPrivate || activeTab?.isPrivate == true) {
                dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            dlg.show()
            activeDialogs.removeAll { !it.isShowing }
            activeDialogs.add(dlg)
        }
    }

    private fun sanitizeFilename(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u202A-\\u202E\\u2066-\\u2069/\\\\:*?\"<>|]"), "_")
            .replace("..", "_")
            .trim()
            .trimStart('.')
        return cleaned.ifEmpty { "download.bin" }.take(120)
    }

    override fun onRequestContentPermission(
        origin: String,
        permissionLabel: String,
        isPrivate: Boolean,
        onDecision: (Boolean) -> Unit
    ) {
        runOnUiThread {
            if (isDestroyedFlag) {
                onDecision(false)
                return@runOnUiThread
            }
            val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Запрос разрешения")
                .setMessage("Сайт $origin запрашивает доступ к: $permissionLabel.")
                .setPositiveButton("Разрешить") { _, _ -> onDecision(true) }
                .setNegativeButton("Запретить") { _, _ -> onDecision(false) }
                .setOnDismissListener { onDecision(false) }
                .create()
            if (isPrivate || activeTab?.isPrivate == true) {
                dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            dlg.show()
            activeDialogs.removeAll { !it.isShowing }
            activeDialogs.add(dlg)
        }
    }

    override fun onRequestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) {
        val allowed = setOf(
            android.Manifest.permission.CAMERA,
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
            "android.permission.POST_NOTIFICATIONS"
        )
        runOnUiThread {
            if (isDestroyedFlag) {
                onResult(false)
                return@runOnUiThread
            }
            val filtered = permissions.filter { it in allowed }
            if (filtered.isEmpty()) {
                onResult(false)
                return@runOnUiThread
            }
            val missing = filtered.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isEmpty()) {
                onResult(true)
                return@runOnUiThread
            }
            pendingPermCallback?.invoke(false)
            pendingPermCallback = onResult
            requestPermissions(missing.toTypedArray(), REQ_ANDROID_PERMS)
        }
    }

    override fun onExtensionsChanged() {
        runOnUiThread {
            if (isDestroyedFlag || !::overlays.isInitialized) return@runOnUiThread
            overlays.refreshExtensionsIfVisible()
        }
    }

    override fun onOpenExtensionPopup(extId: String, title: String, session: GeckoSession) {
        runOnUiThread {
            if (isDestroyedFlag) {
                try { if (session.isOpen) session.close() } catch (_: Exception) {}
                return@runOnUiThread
            }
            closeFindBar()
            if (overlays.isAnyVisible()) overlays.closeAll()
            showExtensionPopup(title, session)
        }
    }

    override fun onCloseExtensionPopup(session: GeckoSession) {
        runOnUiThread {
            if (isDestroyedFlag) return@runOnUiThread
            if (extPopupSession === session) {
                closeExtensionPopup()
            }
        }
    }

    override fun isCurrentTabPrivate(): Boolean = activeTab?.isPrivate == true

    override fun onOpenExtensionTab(url: String) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val lower = url.lowercase()
            val allowed = lower.startsWith("http://") ||
                lower.startsWith("https://") ||
                lower.startsWith("moz-extension://")
            if (!allowed) return@runOnUiThread
            closeExtensionPopup()
            closeFindBar()
            if (overlays.isAnyVisible()) overlays.closeAll()
            val (newTab, effects) = core.createTab(isPrivate = isCurrentTabPrivate(), isPopup = false, initialUrl = url)
            val created = newTab.copy(url = url)
            activeTab = created
            tabUrls[created.id] = url
            ensureGeckoViewAttached()
            geckoHost.applyEffects(effects, skipActivateTabId = created.id) { id -> findTabById(id) }
            geckoHost.loadUrl(created.id, created.isPrivate, url)
            renderActiveTab(created, core.listTabs(true).size)
        }
    }

    override fun onExtensionInstallPrompt(
        name: String,
        permissions: List<String>,
        origins: List<String>,
        dataCollection: List<String>,
        onDecision: (Boolean) -> Unit
    ) {
        runOnUiThread {
            if (isDestroyedFlag) {
                onDecision(false)
                return@runOnUiThread
            }
            val parts = ArrayList<String>()
            if (permissions.isNotEmpty()) parts.add("Разрешения: ${permissions.joinToString(", ")}")
            if (origins.isNotEmpty()) parts.add("Доступ к сайтам: ${origins.joinToString(", ")}")
            if (dataCollection.isNotEmpty()) parts.add("Сбор данных: ${dataCollection.joinToString(", ")}")
            val msg = if (parts.isEmpty()) "Разрешить установку расширения «$name»?" else parts.joinToString("\n\n")
            val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Установить «$name»?")
                .setMessage(msg)
                .setPositiveButton("Разрешить") { _, _ -> onDecision(true) }
                .setNegativeButton("Запретить") { _, _ -> onDecision(false) }
                .setOnDismissListener { onDecision(false) }
                .create()
            if (activeTab?.isPrivate == true) {
                dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            dlg.show()
            activeDialogs.removeAll { !it.isShowing }
            activeDialogs.add(dlg)
        }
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
            shieldTotalBlocked = core.recordShieldBlocked(0L)
        }
    }

    private fun findTabById(tabId: Long): TabRecord? {
        if (activeTab?.id == tabId) return activeTab
        return core.listTabs(true).firstOrNull { it.id == tabId }
    }

    private fun isLocalHttpUrl(url: String): Boolean {
        val rawHost = try { Uri.parse(url).host?.trim()?.trimEnd('.')?.lowercase() } catch (_: Exception) { null }
            ?: return false
        if (rawHost == "localhost" || rawHost.endsWith(".local")) return true
        val host = rawHost.removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return false
        val isIpLiteral = host.all { it in '0'..'9' || it == '.' } ||
            (host.contains(':') && host.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' })
        if (!isIpLiteral) return false
        return try {
            val addr = java.net.InetAddress.getByName(host)
            val isIpv6Ula = addr.address.size == 16 && (addr.address[0].toInt() and 0xfe) == 0xfc
            addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || isIpv6Ula
        } catch (_: Exception) {
            false
        }
    }

    private fun extractCleanHost(url: String): String? = try {
        val host = Uri.parse(url).host?.trim()?.trimEnd('.')?.lowercase()
        if (!host.isNullOrBlank()) host.removePrefix("www.") else null
    } catch (_: Exception) {
        null
    }

    private fun displayHost(url: String): String = extractCleanHost(url) ?: url

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}
