package org.quell.browser

import org.mozilla.geckoview.PanZoomController
import android.animation.ValueAnimator
import android.animation.ObjectAnimator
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
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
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
import org.quell.browser.ui.PlumeSheet
import org.quell.browser.net.StorePage
import org.json.JSONArray
import org.json.JSONObject
import org.quell.browser.net.UserScriptSource
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.quell.browser.core.AppLocale
import org.quell.browser.core.AppLocale.t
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
 * Quell Browser MainActivity — Phase 5.
 *
 * Implements approved Plume visual system with full customization, 5-section Panel,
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
        private const val REQ_PICK_SCRIPT = 3009
        private const val REQ_AUTOFILL = 3005
        private const val REQ_PICK_SITE_FILE = 3010
        private const val REQ_DEFAULT_BROWSER = 3011
    }

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val translateExecutor = Executors.newFixedThreadPool(2)

    private lateinit var core: BrowserCore
    private lateinit var geckoHost: GeckoHost
    private lateinit var overlays: QuellOverlays
    private lateinit var appearance: AppearanceSheet
    private lateinit var onboarding: org.quell.browser.ui.OnboardingSheet
    private var geckoView: GeckoView? = null

    private lateinit var rootContainer: FrameLayout
    private lateinit var wallpaperImage: ImageView
    private lateinit var wallpaperScrim: View
    private lateinit var defaultLogoGroup: LinearLayout
    private lateinit var speedDialContainer: LinearLayout
    private lateinit var geckoContainer: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var urlCapsule: LinearLayout
    private lateinit var btnEnginePicker: LinearLayout
    private lateinit var engineChevron: ImageView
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
    private var cachedPaletteConfig: ThemeConfig? = null
    private var cachedPalette: ThemePalette? = null
    private fun palette(): ThemePalette {
        val cur = cachedPalette
        if (cur != null && cachedPaletteConfig == themeConfig) return cur
        val next = ThemePalette.from(themeConfig)
        cachedPaletteConfig = themeConfig
        cachedPalette = next
        return next
    }
    private var pendingSiteFileCallback: ((Array<Uri>?) -> Unit)? = null
    private var scriptInstalling = false
    private val activeDialogs = ArrayList<AlertDialog>()
    private var pendingDownloadAction: (() -> Unit)? = null

    private enum class TabsCategory { NORMAL, PRIVATE, CLOSED }
    private var tabsCategory: TabsCategory = TabsCategory.NORMAL
    private var tabsOverlay: FrameLayout? = null
    private var tabsContentCol: LinearLayout? = null
    private var tabsLayoutButton: ImageView? = null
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
    private val openers = mutableMapOf<Long, Long>()
    private val popupChildTabs = mutableSetOf<Long>()
    private val homeTabs = mutableSetOf<Long>()
    private val backHomeTabs = mutableSetOf<Long>()
    private val storePages = mutableMapOf<Long, StorePage>()
    private val replacedStoreKeys = mutableMapOf<Long, String>()
    private var storeFallbackReadyKey: String? = null
    private var storeFallbackPendingKey: String? = null
    private val storeFallbackTimer = Runnable {
        if (isDestroyedFlag) return@Runnable
        storeFallbackReadyKey = storeFallbackPendingKey
        storeFallbackPendingKey = null
        syncInstallButton(pushState = false)
    }
    private val translatedTabs = mutableMapOf<Long, String>()
    private val dismissedTranslateBar = mutableSetOf<Long>()
    private lateinit var translateBar: LinearLayout
    private data class LoginForm(val origin: String, val webTab: Int, val docKey: String, val stage: String)
    private val autofillFormOrigins = mutableMapOf<Long, LoginForm>()
    private var selectedForm: LoginForm? = null
    private var lastRoleRequestMs: Long = 0L
    private var enterRequested = false
    private var stepAdvanced = false
    private var secondDocument: String? = null
    private var awaitingPassword = false
    private var sentStage: String? = null
    private var fillRequest: String? = null
    private val autofillTimeout = Runnable { cancelFill(); syncAutofillBar() }
    private val dismissedAutofill = mutableMapOf<Long, String>()
    private val vault by lazy { org.quell.browser.passwords.Vault(applicationContext) }
    private var pendingAutofillToken: String? = null
    private var pendingAutofillGrant: org.quell.browser.passwords.AutofillBridge.Grant? = null
    private var pendingAutofillExpiresAt: Long = 0L
    private var pendingSavePasswordDialog: AlertDialog? = null
    private var pendingSavePasswordChars: CharArray? = null
    private var pendingSavePassView: TextView? = null
    private var lastSavePromptOrigin: String? = null
    private var lastSavePromptMs: Long = 0L
    private lateinit var autofillBar: LinearLayout
    private var cachedInstalledByStoreKey: Map<String, String> = emptyMap()
    private var cachedInstalledLegacyCrxIds: Set<String> = emptySet()
    private lateinit var installButton: TextView
    private var preparing = false
    private var installing = false
    private var uninstalling = false
    private var themeConfig: ThemeConfig = ThemeConfig()
    private var privacyConfig: PrivacyConfig = PrivacyConfig()
    private var currentPreset: String = "min_ram"
    private var shieldEnabled: Boolean = true
    private var shieldWhitelist: Set<String> = emptySet()
    private var privateShieldWhitelist: Set<String> = emptySet()
    private var shieldTotalBlocked: Long = 0L
    private var shieldDirty: Boolean = false
    private val tabTitles = HashMap<Long, String>()
    private val tabUrls = HashMap<Long, String>()
    private val tabThumbnails = android.util.LruCache<Long, android.graphics.Bitmap>(24)
    private val thumbDiskLoading = java.util.Collections.synchronizedSet(HashSet<Long>())
    private var lastThumbCaptureTabId: Long = 0L
    private var lastThumbCaptureMs: Long = 0L

    private fun thumbCacheDir(): File = File(cacheDir, "tab_thumbs")

    private fun thumbFile(tabId: Long): File = File(thumbCacheDir(), "tab_$tabId.jpg")

    private fun deleteTabThumbFile(tabId: Long) {
        if (tabId <= 0L) return
        bgExecutor.execute {
            runCatching { thumbFile(tabId).delete() }
        }
    }

    private fun clearAllTabThumbFiles() {
        bgExecutor.execute {
            runCatching { thumbCacheDir().listFiles()?.forEach { it.delete() } }
        }
    }

    private fun loadTabThumbFromDiskAsync(tabId: Long) {
        if (tabId <= 0L || tabThumbnails.get(tabId) != null) return
        if (!thumbDiskLoading.add(tabId)) return
        bgExecutor.execute {
            val bmp = try {
                val f = thumbFile(tabId)
                if (f.isFile && f.length() in 100L..512_000L) {
                    val opts = BitmapFactory.Options().apply {
                        inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                    }
                    BitmapFactory.decodeFile(f.path, opts)
                } else null
            } catch (_: Throwable) {
                null
            } finally {
                thumbDiskLoading.remove(tabId)
            }
            if (bmp != null) {
                runOnUiThread {
                    if (isDestroyedFlag || !core.isOpen()) {
                        runCatching { bmp.recycle() }
                        return@runOnUiThread
                    }
                    if (tabThumbnails.get(tabId) == null) {
                        tabThumbnails.put(tabId, bmp)
                        if (tabsOverlay?.visibility == View.VISIBLE) refreshTabsOverlayList()
                    } else {
                        runCatching { bmp.recycle() }
                    }
                }
            }
        }
    }
    // Only the UI thread accesses the map. Jobs retain their own cancellation flag.
    private val tabWrites = HashMap<Long, java.util.concurrent.atomic.AtomicBoolean>()

    private fun enqueueTabWrite(id: Long, write: () -> Unit) {
        val valid = tabWrites.getOrPut(id) { java.util.concurrent.atomic.AtomicBoolean(true) }
        bgExecutor.execute {
            synchronized(core) {
                if (valid.get() && !isDestroyedFlag && core.isOpen()) {
                    runCatching(write).onFailure {
                        android.util.Log.w("QuellDiag", "Could not persist tab state")
                    }
                }
            }
        }
    }

    private fun invalidateTabWrites(id: Long) {
        tabWrites.remove(id)?.set(false)
    }
    private val tabScrollY = HashMap<Long, Int>()
    private var toolbarMaxPx = 0
    private var topBarOffsetPx = 0f
    private var snapTarget = 0f
    private var toolbarSnap: ValueAnimator? = null
    private var gestureTab: Long? = null
    private var gestureSerial = 0L
    private var canPullHere = false
    private var pullDecisionPending = false
    private val toolbarCrop = android.graphics.Rect()
    private var renderedTab: Long? = null
    private var draggingToolbar = false
    private var lastTouchY = 0f
    private var contentSurface: android.view.SurfaceView? = null
    private val surfaceCrop = android.graphics.Rect()
    private var refreshingTab: Long? = null
    private var refreshSpin: ObjectAnimator? = null
    private val refreshTimeout = Runnable { finishRefresh() }
    private var pullRefreshView: FrameLayout? = null
    private var pullRefreshIcon: ImageView? = null
    private var pullTracking: Boolean = false
    private var pullActive: Boolean = false
    private var pullArmed: Boolean = false
    private var pullStartX: Float = 0f
    private var pullStartY: Float = 0f
    private val tabAudioPlaying = HashMap<Long, Boolean>()
    private val lastRecoveryMs = HashMap<Long, Long>()
    private var pendingPermCallback: ((Boolean) -> Unit)? = null
    @Volatile
    private var isDestroyedFlag: Boolean = false
    private var isResumedFlag: Boolean = false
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

        AppLocale.init(this)
        bindViews()
        setupInsets()

        val dbFile = File(filesDir, "quell.db")
        core = BrowserCore(dbFile.absolutePath)
        val boot = core.bootstrap()
        if (AppLocale.consumeFirstBootTranslateInit(this)) {
            runCatching { core.setTranslateTarget(AppLocale.deviceTranslateTarget()) }
        }
        activeTab = boot.activeTab
        themeConfig = boot.theme
        privacyConfig = boot.privacy
        currentPreset = boot.preset
        shieldEnabled = boot.shieldEnabled
        shieldWhitelist = parseWhitelist(boot.shieldExportJson)
        privateShieldWhitelist = parseWhitelist(boot.shieldExportJson, "private_whitelist")
        shieldTotalBlocked = boot.shieldTotalBlocked

        geckoHost = GeckoHost(this, boot.geckoConfigYaml, boot.shieldExportJson, this)
        geckoHost.applyPrivacySettings(privacyConfig.httpsOnly, privacyConfig.resistFingerprinting)
        geckoHost.setPreferredColorScheme(themeConfig.theme.equals("light", ignoreCase = true))
        geckoHost.pushDarkConfig(org.quell.browser.core.DarkReaderPrefs.toJson(this))

        appearance = AppearanceSheet(this, rootContainer, object : AppearanceSheet.Callbacks {
            override fun currentTheme(): ThemeConfig = themeConfig
            override fun onThemeChanged(next: ThemeConfig) = applyAndPersistTheme(next)
            override fun onPickWallpaper() = launchWallpaperPicker()
            override fun onResetWallpaper() {
                File(filesDir, "wallpaper.webp").delete()
                applyAndPersistTheme(themeConfig.copy(wallpaperPath = null))
                appearance.refreshIfVisible()
            }
            override fun onOpenTabs() = openTabsOverlay()
            override fun onVisibilityChanged() = syncChromeVisibility()
        })

        onboarding = org.quell.browser.ui.OnboardingSheet(this, rootContainer, object : org.quell.browser.ui.OnboardingSheet.Callbacks {
            override fun currentTheme(): ThemeConfig = themeConfig
            override fun onThemeChanged(next: ThemeConfig) = applyAndPersistTheme(next)
            override fun onPickWallpaper() = launchWallpaperPicker()
            override fun onResetWallpaper() {
                File(filesDir, "wallpaper.webp").delete()
                applyAndPersistTheme(themeConfig.copy(wallpaperPath = null))
                appearance.refreshIfVisible()
                onboarding.refreshIfVisible()
            }
            override fun currentSearchEngine(): String = core.preferences().engine
            override fun onSelectSearchEngine(engineId: String) {
                core.setSearchEngine(engineId, false)
                syncSearchEngineIcons()
            }
            override fun onLanguageChanged(mode: String) {
                AppLocale.setLanguage(this@MainActivity, mode)
                activeTab?.let { renderActiveTab(it, siteTabCount()) }
            }
            override fun isDefaultBrowser(): Boolean = isQuellDefaultBrowser()
            override fun onRequestDefaultBrowser() = requestDefaultBrowserRole()
            override fun isDarkReaderEnabled(): Boolean = org.quell.browser.core.DarkReaderPrefs.isEnabled(this@MainActivity)
            override fun onToggleDarkReader(enabled: Boolean) {
                org.quell.browser.core.DarkReaderPrefs.setEnabled(this@MainActivity, enabled)
                geckoHost.pushDarkConfig(org.quell.browser.core.DarkReaderPrefs.toJson(this@MainActivity))
            }
            override fun onFinishOnboarding() {
                AppLocale.setOnboardingDone(this@MainActivity, true)
                activeTab?.let { renderActiveTab(it, siteTabCount()) }
            }
            override fun onVisibilityChanged() = syncChromeVisibility()
        })

        overlays = QuellOverlays(this, rootContainer, core, object : QuellOverlays.Callbacks {
            override fun onOpenUrl(url: String) {
                if (url == StorePage.FIREFOX || url == StorePage.CHROME) {
                    activeDialogs.filter { it.isShowing }.forEach { it.dismiss() }
                    createAndSwitchNewTab(activeTab?.isPrivate == true)
                }
                navigateInput(url)
            }
            override fun onShieldStateChanged(state: ShieldState, reloadActivePage: Boolean) {
                shieldEnabled = state.enabled
                shieldWhitelist = parseWhitelist(state.exportJson)
                privateShieldWhitelist = parseWhitelist(state.exportJson, "private_whitelist")
                shieldTotalBlocked = state.totalBlocked
                shieldDirty = false
                geckoHost.updateShieldConfig(state.exportJson)
                activeTab?.let { tab ->
                    geckoHost.setTrackingProtection(tab.id, isProtectionEnabledForUrl(tab.url, tab.isPrivate))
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
                trackUiDialog(dlg)
            }
            override fun currentHost(): String? = currentUrl()?.let { extractCleanHost(it) }
            override fun currentUrl(): String? = activeTab?.takeUnless { it.id in homeTabs }?.url?.takeIf { it.isNotBlank() }
            override fun activeSessionCount(): Int = geckoHost.activeSessionCount()
            override fun totalTabCount(): Int = siteTabCount()
            override fun currentPreset(): String = currentPreset
            override fun currentTheme(): ThemeConfig = themeConfig
            override fun currentPrivacy(): PrivacyConfig = privacyConfig
            override fun isCoreOpen(): Boolean = !isDestroyedFlag && core.isOpen()
            override fun onVisibilityChanged(anyVisible: Boolean) = syncChromeVisibility()
            override fun isCurrentTabPrivate(): Boolean = activeTab?.isPrivate == true
            override fun listLiveExtensions(): List<UserExtensionInfo> = geckoHost.listUserExtensions()
            override fun onInstallExtensionInput(rawInput: String) = startExtensionInstallFromInput(rawInput)
            override fun onPickExtensionFile() = launchExtensionPicker()
            override fun onOpenUserScripts(fromQuickPanel: Boolean) = showUserScripts {
                if (fromQuickPanel) overlays.openExtensions()
                else overlays.openPanel(QuellOverlays.PanelTab.EXTENSIONS)
            }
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
            override fun onSetExtensionPrivateAllowed(extId: String, allowed: Boolean) {
                geckoHost.setExtensionPrivateAllowed(extId, allowed) { ok ->
                    runOnUiThread {
                        if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                        if (!ok) {
                            Toast.makeText(this@MainActivity, "Не удалось изменить доступ в приватных вкладках", Toast.LENGTH_SHORT).show()
                        }
                        overlays.refreshExtensionsIfVisible()
                    }
                }
            }
            override fun onSetExtensionOptionalAccess(
                extId: String,
                permissions: Array<String>,
                origins: Array<String>,
                grant: Boolean
            ) {
                geckoHost.setExtensionOptionalAccess(extId, permissions, origins, grant) { ok ->
                    runOnUiThread {
                        if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                        if (!ok) {
                            Toast.makeText(this@MainActivity, "Не удалось изменить разрешение расширения", Toast.LENGTH_SHORT).show()
                        }
                        overlays.refreshExtensionsIfVisible()
                    }
                }
            }
            override fun onListSitePermissions(
                onResult: (List<org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission>) -> Unit
            ) {
                geckoHost.listSitePermissions { list ->
                    runOnUiThread {
                        if (!isDestroyedFlag) onResult(list)
                    }
                }
            }
            override fun onResetSitePermission(
                perm: org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission,
                onDone: (Boolean) -> Unit
            ) {
                geckoHost.resetSitePermission(perm) { ok ->
                    runOnUiThread {
                        if (!isDestroyedFlag) onDone(ok)
                    }
                }
            }
            override fun onTranslatePageInline(targetLang: String) {
                val tab = activeTab ?: return
                if (tab.id in homeTabs || tab.url.isNullOrBlank()) {
                    Toast.makeText(this@MainActivity, "Откройте веб-страницу для перевода", Toast.LENGTH_SHORT).show()
                    return
                }
                if (geckoHost.startPageTranslation(targetLang)) {
                    translatedTabs[tab.id] = targetLang
                    dismissedTranslateBar.remove(tab.id)
                    syncTranslateBar()
                    Toast.makeText(this@MainActivity, "Переводим страницу…", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "Переводчик ещё запускается, попробуйте снова", Toast.LENGTH_SHORT).show()
                }
            }
            override fun onRestorePageTranslation() {
                val tab = activeTab ?: return
                geckoHost.restorePageTranslation()
                translatedTabs.remove(tab.id)
                dismissedTranslateBar.remove(tab.id)
                syncTranslateBar()
                Toast.makeText(this@MainActivity, "Показан оригинал", Toast.LENGTH_SHORT).show()
            }
            override fun currentTabTranslatedLang(): String? = activeTab?.id?.let { translatedTabs[it] }
            override fun isDarkReaderEnabled(): Boolean = org.quell.browser.core.DarkReaderPrefs.isEnabled(this@MainActivity)
            override fun darkReaderSummary(): String = this@MainActivity.darkReaderSummary()
            override fun onToggleDarkReader(enabled: Boolean) {
                org.quell.browser.core.DarkReaderPrefs.setEnabled(this@MainActivity, enabled)
                geckoHost.pushDarkConfig(org.quell.browser.core.DarkReaderPrefs.toJson(this@MainActivity))
            }
            override fun onOpenDarkReader() = showDarkReaderSheet()
        })

        ExtensionInstaller.cleanAfterProcessRestart(applicationContext)
        geckoHost.attachPromptDelegate(
            org.quell.browser.gecko.QuellPromptDelegate(
                activity = this,
                isPrivateTab = { s -> s.settings.usePrivateMode },
                isAttached = { s -> geckoHost.isSessionAttached(s) },
                trackDialog = ::trackUiDialog,
                onPickFiles = { mimeTypes, multiple, isPrivate, cb ->
                    runOnUiThread {
                        if (isDestroyedFlag || isFinishing) return@runOnUiThread cb(null)
                        if (pendingSiteFileCallback != null) return@runOnUiThread cb(null)
                        pendingSiteFileCallback = cb
                        try {
                            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = if (mimeTypes.size == 1 && mimeTypes[0].contains('/')) mimeTypes[0] else "*/*"
                                if (mimeTypes.size > 1) {
                                    putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
                                }
                                if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                                if (isPrivate) putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                            }
                            @Suppress("DEPRECATION")
                            startActivityForResult(intent, REQ_PICK_SITE_FILE)
                        } catch (_: Exception) {
                            pendingSiteFileCallback = null
                            cb(null)
                            Toast.makeText(this, "Не найден файловый менеджер", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            )
        )
        if (core.listExtensions().first.isNotEmpty()) geckoHost.loadExtensionRegistry()
        wireControls()
        registerBackNavigation()
        applyThemeVisuals()
        renderActiveTab(boot.activeTab, siteTabCount())
        // A recreated task already has the destination in its saved tab.
        val launchIntent = intent?.takeIf {
            savedInstanceState == null && (it.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
        }
        handleIntentNavigation(launchIntent, isLaunch = true, boot = boot)
        preloadCachedFilterListsAsync()
        if (!AppLocale.isOnboardingDone(this) && launchIntent?.dataString.isNullOrBlank()) {
            onboarding.open()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        cancelFill()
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
            activeDialogs.filter { it.isShowing }.forEach { it.dismiss() }
            closeFindBar()
            closeExtensionPopup()
            if (searchOverlay.visibility == View.VISIBLE) closeSearchOverlay()
            if (tabsOverlay?.visibility == View.VISIBLE) closeTabsOverlay()
            if (overlays.isAnyVisible()) overlays.closeAll()
            appearance.close()
            if (::onboarding.isInitialized) onboarding.close()
            if (isFullScreen) {
                activeTab?.let { geckoHost.exitFullScreen(it.id) }
                resetFullScreenIfNeeded()
            }
            if (UserScriptSource.isInstallLink(incoming)) {
                if (isLaunch && boot != null && !boot.activeTab.url.isNullOrBlank()) {
                    ensureGeckoViewAttached()
                    geckoHost.applyEffects(listOf(EngineEffect.ActivateOrRestore(boot.activeTab.id))) {
                        findTabById(it)
                    }
                }
                val safeLink = GeckoHost.stripControlsAndBidi(incoming.trim(), 200)
                val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Проверить скрипт по ссылке?")
                    .setMessage(safeLink)
                    .setPositiveButton("Проверить") { _, _ -> onUserScriptLink(incoming.trim()) }
                    .setNegativeButton("Отмена", null)
                    .create()
                dlg.window?.decorView?.filterTouchesWhenObscured = true
                if (activeTab?.isPrivate == true) dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                trackUiDialog(dlg)
                dlg.show()
                return
            }
            val reuseTab = intent.getBooleanExtra("org.quell.browser.REUSE_TAB", false)
            val cur = activeTab
            val hasOpenSite = cur != null && (cur.isPrivate || !cur.url.isNullOrBlank() || !cur.sessionState.isNullOrBlank())
            val sameUrl = cur != null && !cur.isPrivate && cur.url.equals(incoming.trim(), ignoreCase = false)
            // Chrome / Firefox / Vivaldi standard: external links open in a NEW tab when an active
            // site is already open, instead of overwriting the user's current page.
            val openNew = intent.getBooleanExtra("org.quell.browser.OPEN_NEW_TAB", false) ||
                cur?.isPrivate == true || (!reuseTab && hasOpenSite && !sameUrl)
            if (openNew && hasOpenSite) {
                createAndSwitchNewTab(isPrivate = false)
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
        val appCtx = applicationContext
        val existing = FilterUpdater.existingFilterPaths(appCtx)
        val shouldRefresh = FilterUpdater.needsAutoRefresh(appCtx)
        if (existing.isEmpty() && !shouldRefresh) return
        bgExecutor.execute {
            if (isDestroyedFlag || !core.isOpen()) return@execute
            try {
                if (existing.isNotEmpty()) {
                    val updated = core.reloadFilterLists(existing)
                    runOnUiThread {
                        if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                        val fresh = core.getShieldState(null)
                        shieldEnabled = fresh.enabled
                        shieldWhitelist = parseWhitelist(fresh.exportJson)
                        privateShieldWhitelist = parseWhitelist(fresh.exportJson, "private_whitelist")
                        geckoHost.updateShieldConfig(fresh.exportJson)
                        android.util.Log.i("QuellDiag", "cached filters loaded rules=${updated.ruleCount}")
                    }
                }
                if (shouldRefresh && !isDestroyedFlag && core.isOpen()) {
                    val (paths, err) = FilterUpdater.fetchAll(appCtx)
                    if (paths.isNotEmpty() && !isDestroyedFlag && core.isOpen()) {
                        val updated = core.reloadFilterLists(paths)
                        runOnUiThread {
                            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                            val fresh = core.getShieldState(null)
                            shieldEnabled = fresh.enabled
                            shieldWhitelist = parseWhitelist(fresh.exportJson)
                            privateShieldWhitelist = parseWhitelist(fresh.exportJson, "private_whitelist")
                            geckoHost.updateShieldConfig(fresh.exportJson)
                            android.util.Log.i("QuellDiag", "auto-updated filters rules=${updated.ruleCount} err=${err ?: "none"}")
                        }
                    }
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
                    act.privateShieldWhitelist = act.parseWhitelist(fresh.exportJson, "private_whitelist")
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
        tabThumbnails.evictAll()
        clearAllTabThumbFiles()
        core.clearAllBrowserData()
        val clearedShield = core.getShieldState(currentWebUrl()?.let { extractCleanHost(it) })
        shieldWhitelist = parseWhitelist(clearedShield.exportJson)
        privateShieldWhitelist = emptySet()
        geckoHost.updateShieldConfig(clearedShield.exportJson)
        activeTab?.let { tab ->
            geckoHost.setTrackingProtection(tab.id, isProtectionEnabledForUrl(tab.url, tab.isPrivate))
        }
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
        val bg = ThemePalette.from(themeConfig).bg
        geckoHost.setSurfaceBackgroundColor(bg)
        val gv = GeckoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bg)
            coverUntilFirstPaint(bg)
        }
        // Dispatch DOWN exactly once. Gecko knows whether an inner scroller or
        // a page touch listener owns this gesture even when the document is at 0.
        gv.setOnTouchListener { _, event ->
            if (event.actionMasked != MotionEvent.ACTION_DOWN || !pullTracking) {
                false
            } else {
                val serial = gestureSerial
                pullDecisionPending = true
                gv.onTouchEventForDetailResult(event).accept({ detail ->
                    if (serial == gestureSerial && pullTracking) {
                        pullDecisionPending = false
                        if (detail != null) {
                            val atTop = detail.scrollableDirections() and PanZoomController.SCROLLABLE_FLAG_TOP == 0
                            val pageAllows = detail.handledResult() != PanZoomController.INPUT_RESULT_HANDLED_CONTENT &&
                                detail.overscrollDirections() and PanZoomController.OVERSCROLL_FLAG_VERTICAL != 0
                            // Gemini suppresses vertical overscroll even at the start of its chat.
                            // Preserve scrolling inside the conversation whenever it can move up.
                            val url = activeTab?.let { tabUrls[it.id] ?: it.url }
                            val gemini = url?.let { Uri.parse(it) }?.let {
                                it.scheme.equals("https", ignoreCase = true) &&
                                    it.host?.trimEnd('.').equals("gemini.google.com", ignoreCase = true) &&
                                    it.port in listOf(-1, 443)
                            } == true
                            canPullHere = atTop && (pageAllows || gemini)
                        }
                    }
                }, {
                    if (serial == gestureSerial) pullDecisionPending = false
                })
                true
            }
        }
        geckoContainer.addView(gv)
        geckoView = gv
        geckoHost.attachView(gv)
        contentSurface = (0 until gv.childCount).map { gv.getChildAt(it) }
            .filterIsInstance<android.view.SurfaceView>().firstOrNull()
        gv.setDynamicToolbarMaxHeight(toolbarMaxPx)
        gv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyToolbarOffset(topBarOffsetPx)
        }
        applyToolbarOffset(topBarOffsetPx)
    }

    override fun onResume() {
        super.onResume()
        isResumedFlag = true
        syncAutofillBar()
        // Wait for a fresh report from a visible document after device authentication.
        geckoHost.scanAutofill()
        if (::onboarding.isInitialized) onboarding.refreshIfVisible()
    }

    private fun cancelFill() {
        rootContainer.removeCallbacks(autofillTimeout)
        selectedForm?.let { geckoHost.cancelAutofill(it.webTab, it.docKey, fillRequest) }
        secondDocument = null
        enterRequested = false
        stepAdvanced = false
        pendingAutofillGrant?.wipe()
        pendingAutofillGrant = null
        pendingAutofillExpiresAt = 0L
        selectedForm = null
        awaitingPassword = false
        sentStage = null
        fillRequest = null
    }

    private fun deliverFill() {
        val grant = pendingAutofillGrant ?: return
        val tab = activeTab
        val selected = selectedForm
        if (isDestroyedFlag || !core.isOpen() || android.os.SystemClock.elapsedRealtime() >= pendingAutofillExpiresAt ||
            tab == null || tab.id != grant.tabId || tab.isPrivate != grant.isPrivate ||
            currentOrigin() != grant.origin || selected == null || isStoreActionBlocked()) {
            cancelFill()
            return
        }
        if (fillRequest != null) return
        val current = autofillFormOrigins[tab.id]
        if (awaitingPassword && current == null) return
        if (current == null || current.origin != grant.origin || current.webTab != selected.webTab ||
            (!awaitingPassword && current != selected)) {
            cancelFill()
            return
        }
        if (awaitingPassword && (!stepAdvanced || current.stage != "password")) return
        val request = java.util.UUID.randomUUID().toString()
        sentStage = current.stage
        fillRequest = request
        // Only the username crosses the extension port on the first step.
        val password = if (current.stage == "password") grant.passwordString() else ""
        val ok = geckoHost.applyAutofill(grant.origin, tab.isPrivate, grant.user, password,
            current.webTab, current.docKey, request, awaitingPassword)
        if (current.stage == "password") grant.wipe()
        if (!ok) {
            cancelFill()
            Toast.makeText(this, "Не удалось заполнить форму", Toast.LENGTH_SHORT).show()
        }
    }

    private fun wipePendingSavePrompt() {
        pendingSavePassView?.text = ""
        pendingSavePassView = null
        pendingSavePasswordChars?.fill('\u0000')
        pendingSavePasswordChars = null
        pendingSavePasswordDialog?.let { if (it.isShowing) it.dismiss() }
        pendingSavePasswordDialog = null
    }

    override fun onPause() {
        isResumedFlag = false
        captureActiveTabThumbnail(force = true)
        wipePendingSavePrompt()
        if (pendingAutofillToken == null) cancelFill()
        flushShieldCounter()
        super.onPause()
    }

    override fun onDestroy() {
        isDestroyedFlag = true
        wipePendingSavePrompt()
        if (::rootContainer.isInitialized) rootContainer.removeCallbacks(storeFallbackTimer)
        cancelFill()
        resetPageGestures()
        flushShieldCounter()
        closeExtensionPopup()
        for (dlg in activeDialogs.toList()) {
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
        pendingAutofillToken?.let { org.quell.browser.passwords.AutofillBridge.cancel(it) }
        pendingAutofillToken = null
        pendingAutofillGrant?.wipe()
        pendingAutofillGrant = null
        pendingAutofillExpiresAt = 0L
        pendingSiteFileCallback?.invoke(null)
        pendingSiteFileCallback = null
        if (::geckoHost.isInitialized) {
            geckoHost.detachCallbacks()
            geckoHost.detachView()
            geckoHost.closeAllSessions()
        }
        bgExecutor.shutdown()
        try { bgExecutor.awaitTermination(1500, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        downloadExecutor.shutdownNow()
        translateExecutor.shutdownNow()
        translatedTabs.clear()
        dismissedTranslateBar.clear()
        if (::core.isInitialized) core.close()
        cachedWallpaperBitmap = null
        tabThumbnails.evictAll()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val shouldTrim = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (shouldTrim && !isDestroyedFlag && ::core.isInitialized && core.isOpen() && ::geckoHost.isInitialized) {
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
            ) {
                tabThumbnails.evictAll()
            }
            if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN &&
                ::wallpaperImage.isInitialized && wallpaperImage.visibility != View.VISIBLE
            ) {
                wallpaperImage.setImageDrawable(null)
                wallpaperImage.tag = null
                cachedWallpaperBitmap = null
            }
            val effects = core.onTrimMemory()
            geckoHost.applyEffects(effects) { id -> findTabById(id) }
            geckoHost.trimBackgroundCaches()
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
                        if (::onboarding.isInitialized) onboarding.refreshIfVisible()
                    } else {
                        Toast.makeText(this, t("Не удалось загрузить изображение", "Could not load image"), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        } else if (requestCode == REQ_DEFAULT_BROWSER) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - lastRoleRequestMs
            if (resultCode != RESULT_OK && !isQuellDefaultBrowser() && elapsed < 450L) {
                // OEM ROM silently rejected or suppressed RoleManager dialog — open system Default Apps directly.
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                }
            }
            if (::onboarding.isInitialized) onboarding.refreshIfVisible()
        } else if (requestCode == REQ_PICK_SCRIPT && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            importUserScript {
                require(uri.scheme == "content") { "Выберите файл через системный диалог" }
                val auth = uri.authority.orEmpty().substringAfterLast('@')
                require(auth != packageName && !auth.startsWith("$packageName.")) {
                    "Внутренние файлы приложения недоступны"
                }
                val code = contentResolver.openInputStream(uri)?.use(UserScriptSource::read)
                    ?: error("Не удалось прочитать файл")
                code to "file"
            }
        } else if (requestCode == REQ_PICK_SITE_FILE) {
            val cb = pendingSiteFileCallback
            pendingSiteFileCallback = null
            if (cb != null) {
                if (resultCode != RESULT_OK || data == null) {
                    cb(null)
                } else {
                    val clip = data.clipData
                    val uris = if (clip != null && clip.itemCount > 0) {
                        Array(clip.itemCount) { i -> clip.getItemAt(i).uri }.filterNotNull().toTypedArray()
                    } else {
                        data.data?.let { arrayOf(it) }
                    }
                    val safe = uris?.filter { u ->
                        val auth = u.authority.orEmpty().substringAfterLast('@')
                        u.scheme == "content" && auth != packageName && !auth.startsWith("$packageName.")
                    }?.toTypedArray()
                    cb(safe?.takeIf { it.isNotEmpty() })
                }
            }
        } else if (requestCode == REQ_PICK_EXTENSION && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            startExtensionInstallFromUri(uri)
        } else if (requestCode == REQ_AUTOFILL) {
            val returnedToken = data?.getStringExtra(org.quell.browser.passwords.PasswordActivity.EXTRA_TOKEN)
            val savedToken = pendingAutofillToken
            pendingAutofillToken = null
            if (savedToken != null && (resultCode != RESULT_OK || returnedToken != savedToken)) {
                org.quell.browser.passwords.AutofillBridge.cancel(savedToken)
            }
            if (resultCode != RESULT_OK || savedToken == null || returnedToken != savedToken) {
                cancelFill()
                returnedToken?.let { org.quell.browser.passwords.AutofillBridge.cancel(it) }
                return
            }
            val grant = org.quell.browser.passwords.AutofillBridge.consume(savedToken) ?: run {
                cancelFill()
                return
            }
            pendingAutofillGrant?.wipe()
            pendingAutofillGrant = grant
            pendingAutofillExpiresAt = android.os.SystemClock.elapsedRealtime() + 15_000L
            rootContainer.postDelayed(autofillTimeout, 15_000L)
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

    private fun startExtensionInstallFromInput(rawInput: String) {
        val clean = rawInput.trim()
        if (UserScriptSource.isInstallLink(clean)) onUserScriptLink(clean)
        else prepareExtension { ExtensionInstaller.prepareFromStoreInput(applicationContext, core, clean) }
    }

    private var scriptImportRunning = false

    override fun onUserScriptLink(uri: String): Boolean {
        runOnUiThread { importUserScript { UserScriptSource.download(uri) } }
        return true
    }

    override fun onUserScriptsReady() {
        runOnUiThread { syncUserScripts() }
    }

    override fun onUserScriptStatus(failed: JSONArray) {
        if (failed.length() == 0) return
        val ids = (0 until minOf(failed.length(), 8)).joinToString(",") { failed.optString(it) }
        android.util.Log.w("QuellDiag", "userscripts: failed ids=[$ids]")
        runOnUiThread {
            if (!isDestroyedFlag) scriptMessage("Gecko не смог применить скрипты ($ids). Проверьте правила адресов.")
        }
    }

    private fun syncUserScripts(changedId: Long? = null) {
        if (isDestroyedFlag || !::geckoHost.isInitialized || !core.isOpen()) return
        bgExecutor.execute {
            val result = runCatching { core.listScripts(runtime = true, id = changedId) }
            runOnUiThread {
                if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                result.onSuccess { geckoHost.pushUserScripts(it, changedId) }
                    .onFailure { scriptMessage("Не удалось загрузить сохранённые скрипты") }
            }
        }
    }

    private fun scriptMessage(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun scriptError(error: Throwable) {
        val text = error.message.orEmpty()
        val safeMessage = text.removePrefix("Rust core error: ")
        scriptMessage(GeckoHost.stripControlsAndBidi(safeMessage.ifBlank { "Не удалось открыть скрипт" }, 200))
    }

    private fun importUserScript(read: () -> Pair<String, String>) {
        if (isDestroyedFlag || isFinishing) return
        if (activeTab?.isPrivate == true) {
            scriptMessage("Устанавливайте скрипты в обычной вкладке")
            return
        }
        if (scriptImportRunning) return
        scriptImportRunning = true
        val originTab = activeTab?.id
        scriptMessage("Проверяем скрипт…")
        downloadExecutor.execute {
            val result = runCatching {
                val (sourceCode, source) = read()
                Triple(sourceCode, source, core.inspectScript(sourceCode))
            }
            runOnUiThread {
                scriptImportRunning = false
                if (isDestroyedFlag || isFinishing || activeTab?.id != originTab || activeTab?.isPrivate == true) {
                    if (!isDestroyedFlag && !isFinishing && result.isSuccess) {
                        scriptMessage("Вкладка изменена — откройте скрипт ещё раз")
                    }
                    return@runOnUiThread
                }
                result.onSuccess { (code, source, preview) -> confirmUserScript(code, source, preview) }
                    .onFailure(::scriptError)
            }
        }
    }

    private fun confirmUserScript(code: String, source: String, preview: JSONObject) {
        val meta = preview.getJSONObject("meta")
        val existing = preview.optJSONObject("existing")
        val replace = existing?.getLong("id")
        fun showConfirmation() {
            val panel = sheet(if (replace == null) "Установить скрипт?" else "Заменить скрипт?")
            panel.caption(meta.getString("name") + meta.optString("version").let { if (it.isBlank()) "" else " · $it" })
            panel.caption(if (source == "file") "Источник — локальный файл" else "Источник — $source")
            if (existing != null && existing.optString("source") != source) {
                panel.caption("Прежний источник — " + existing.optString("source"))
            }
            fun permissions(title: String, key: String) {
                val list = meta.optJSONArray(key) ?: return
                if (list.length() == 0) return
                panel.row("$title · ${list.length()}", R.drawable.ic_globe, list.getString(0)) {
                    val details = sheet(title)
                    details.backButton(::showConfirmation)
                    details.caption((0 until list.length()).joinToString("\n") { list.getString(it) })
                    details.show(full = true)
                }
            }
            permissions("Доступ к страницам", "matches")
            permissions("Сетевые запросы", "connect")
            permissions("Функции скрипта", "grants")
            panel.caption("Скрипт сможет читать и изменять страницы в обычных вкладках и отправлять данные на указанные серверы.")
            if (code.length > 24_000) {
                val sha = try {
                    java.security.MessageDigest.getInstance("SHA-256")
                        .digest(code.toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                        .take(16)
                } catch (_: Exception) { "?" }
                panel.caption("Крупный скрипт (${code.length} симв.), SHA-256: $sha… — проверен только фрагмент.")
            }
            panel.row("Посмотреть код", R.drawable.ic_file) {
                val codePanel = sheet("Исходный код")
                codePanel.backButton(::showConfirmation)
                codePanel.caption(code.take(24_000) + if (code.length > 24_000) "\n… Показаны первые 24 000 символов" else "")
                codePanel.show(full = true)
            }
            panel.row(if (replace == null) "Установить" else "Заменить", R.drawable.ic_plus) {
                if (scriptInstalling) return@row
                scriptInstalling = true
                bgExecutor.execute {
                    val result = runCatching { core.installScript(code, source, replace) }
                    runOnUiThread {
                        scriptInstalling = false
                        if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                        result.onSuccess {
                            syncUserScripts(it)
                            scriptMessage("Скрипт сохранён. Чтобы применить его, обновите страницу.")
                        }.onFailure(::scriptError)
                    }
                }
            }
            panel.show()
        }
        showConfirmation()
    }

    private fun showUserScripts(onBack: () -> Unit) {
        if (isDestroyedFlag || !core.isOpen()) return
        bgExecutor.execute {
            val loaded = runCatching { core.listScripts() }
            runOnUiThread {
                if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                val entries = loaded.getOrElse { scriptError(it); return@runOnUiThread }
                renderUserScriptsSheet(entries, onBack)
            }
        }
    }

    private fun renderUserScriptsSheet(entries: JSONArray, onBack: () -> Unit) {
        val panel = sheet("Скрипты")
        panel.backButton(onBack)
        panel.row("Добавить по ссылке", R.drawable.ic_globe, "Ссылка HTTPS на скрипт") { showUserScriptUrlInput(onBack) }
        panel.row("Импорт из файла", R.drawable.ic_file, "Файл .user.js") {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }, REQ_PICK_SCRIPT)
            } catch (_: Exception) {
                scriptMessage("Не найден файловый менеджер")
            }
        }
        panel.divider()
        if (entries.length() == 0) panel.caption("Установленных скриптов пока нет")
        for (index in 0 until entries.length()) {
            val script = entries.getJSONObject(index)
            val id = script.getLong("id")
            val name = script.getString("name")
            val matches = script.getJSONArray("matches")
            val detail = (0 until minOf(matches.length(), 2)).joinToString("\n") { matches.getString(it) } +
                if (matches.length() > 2) "\nи ещё ${matches.length() - 2}" else ""
            panel.switchRow(name, R.drawable.ic_file, script.getBoolean("enabled"), detail, onLabelClick = {
                val options = sheet(name)
                options.backButton { showUserScripts(onBack) }
                options.caption("Источник — " + script.getString("source").let { if (it == "file") "локальный файл" else it })
                options.row("Удалить скрипт", R.drawable.ic_trash, danger = true) {
                    val dialog = AlertDialog.Builder(this).setTitle("Удалить скрипт?")
                        .setMessage(name).setNegativeButton("Отмена") { _, _ -> showUserScripts(onBack) }
                        .setPositiveButton("Удалить") { _, _ ->
                            updateUserScript(id, null) { showUserScripts(onBack) }
                        }.create()
                    trackUiDialog(dialog)
                    dialog.show()
                }
                options.show()
            }) {
                updateUserScript(id, it) { showUserScripts(onBack) }
            }
        }
        panel.show(full = true)
    }

    private fun updateUserScript(id: Long, enabled: Boolean?, onDone: (() -> Unit)? = null) {
        bgExecutor.execute {
            val res = runCatching { core.changeScript(id, enabled) }
            runOnUiThread {
                if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                res.onSuccess {
                    if (enabled == null) geckoHost.deleteUserScriptStorage(id)
                    syncUserScripts(id)
                    onDone?.invoke()
                }.onFailure(::scriptError)
            }
        }
    }

    private fun showUserScriptUrlInput(onBack: () -> Unit) {
        val field = EditText(this).apply {
            hint = "https://…/script.user.js"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val dialog = AlertDialog.Builder(this).setTitle("Ссылка на скрипт").setView(field)
            .setNegativeButton("Назад") { _, _ -> showUserScripts(onBack) }
            .setPositiveButton("Проверить") { _, _ ->
                val url = field.text.toString().trim()
                importUserScript { UserScriptSource.download(url) }
            }.create()
        if (activeTab?.isPrivate == true) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        trackUiDialog(dialog)
        dialog.show()
    }

    private fun startExtensionInstallFromUri(uri: Uri) =
        prepareExtension { ExtensionInstaller.prepareFromLocalUri(applicationContext, core, uri) }

    private fun extToken(raw: String): String =
        raw.lowercase().filter { it.isLetterOrDigit() }

    private fun amoSlugToken(storeKey: String?): String? =
        storeKey?.takeIf { it.startsWith("amo:") }?.removePrefix("amo:")?.let { extToken(it) }

    private fun sourceLabel(source: String): String = when (source) {
        "amo" -> "Firefox Add-ons"
        "crx" -> "Chrome Web Store"
        "local_xpi" -> "локальный файл"
        else -> "другой источник"
    }

    private fun findDuplicateExtension(
        extId: String?,
        name: String?,
        storeKey: String?
    ): ExtensionRecord? {
        val saved = core.listExtensions().first
        val pName = name?.let { extToken(it) }.orEmpty()
        val pSlug = amoSlugToken(storeKey)
        for (existing in saved) {
            if (extId != null && existing.extId.equals(extId, ignoreCase = true)) return existing
            if (storeKey != null && existing.storeKey == storeKey) return existing
            val eName = extToken(existing.name)
            val eSlug = amoSlugToken(existing.storeKey)
            val sameByName = pName.length >= 5 && pName == eName
            val sameByPSlug = !pSlug.isNullOrEmpty() && pSlug.length >= 5 && pSlug == eName
            val sameByESlug = !eSlug.isNullOrEmpty() && eSlug.length >= 5 && eSlug == pName
            if (sameByName || sameByPSlug || sameByESlug) return existing
        }
        return null
    }

    private fun prepareExtension(
        origin: Long? = null,
        key: String? = null,
        autoInstallVerified: Boolean = false,
        prepare: () -> PreparedExtension
    ) {
        if (preparing || installing || uninstalling) return
        preparing = true
        syncInstallButton()
        overlays.setExtensionBusy("Загрузка и проверка…")
        bgExecutor.execute {
            if (isDestroyedFlag || !core.isOpen()) return@execute
            val result = runCatching(prepare)
            runOnUiThread {
                if (isDestroyedFlag || !core.isOpen()) {
                    result.getOrNull()?.discard()
                    return@runOnUiThread
                }
                preparing = false
                overlays.setExtensionBusy(null)
                syncInstallButton()
                if (origin != null && (activeTab?.id != origin || currentListing()?.key != key)) {
                    result.getOrNull()?.discard()
                    return@runOnUiThread
                }
                result.onSuccess { prepared ->
                    val dup = findDuplicateExtension(prepared.extId, prepared.name, prepared.storeKey)
                    if (dup != null) {
                        prepared.discard()
                        Toast.makeText(
                            this,
                            "«${GeckoHost.stripControlsAndBidi(dup.name, 60)}» уже установлено (${sourceLabel(dup.source)}).",
                            Toast.LENGTH_LONG
                        ).show()
                        return@onSuccess
                    }
                    if (autoInstallVerified && origin != null && key != null && prepared.storeKey == key) {
                        installPreparedExtension(prepared)
                    } else {
                        showExtensionConfirmDialog(prepared, origin, key)
                    }
                }.onFailure { err ->
                    Toast.makeText(this, err.message ?: "Ошибка проверки расширения", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showExtensionConfirmDialog(prepared: PreparedExtension, origin: Long?, key: String?) {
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
        var accepted = false
        val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Установить «${GeckoHost.stripControlsAndBidi(prepared.name, 80)}»?")
            .setMessage("ID: ${GeckoHost.stripControlsAndBidi(prepared.extId, 80)}\n" + sb.toString().trim())
            .setPositiveButton("Установить") { _, _ ->
                if (origin != null && (activeTab?.id != origin || currentListing()?.key != key)) {
                    Toast.makeText(this, "Страница изменилась. Установка отменена", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                accepted = true
                installPreparedExtension(prepared)
            }
            .setNegativeButton("Отмена", null)
            .create()
        if (activeTab?.isPrivate == true) {
            dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        dlg.show()
        trackUiDialog(dlg) { if (!accepted) prepared.discard() }
    }

    private fun installPreparedExtension(prepared: PreparedExtension) {
        installing = true
        syncInstallButton()
        overlays.setExtensionBusy("Установка в GeckoView…")
        geckoHost.installExtensionFromFile(
            xpiPath = prepared.xpiFilePath,
            expectedExtId = prepared.extId,
            permissions = prepared.permissions,
            onResult = { result ->
                prepared.discard()
                runOnUiThread {
                    if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                    installing = false
                    result.onSuccess { info ->
                        val rec = ExtensionRecord(
                            extId = info.id,
                            name = GeckoHost.stripControlsAndBidi(info.name.ifBlank { prepared.name }, 80),
                            version = info.version.ifBlank { prepared.version },
                            source = prepared.source,
                            enabled = info.enabled,
                            convertedFromCrx = prepared.convertedFromCrx,
                            compatibility = prepared.compatibility,
                            warnings = (prepared.unsupportedApis + prepared.warnings).distinct(),
                            localPath = null,
                            storeKey = prepared.storeKey,
                            installedMs = System.currentTimeMillis()
                        )
                        val (_, yaml) = core.upsertExtension(rec)
                        geckoHost.persistConfigYaml(yaml)
                        refreshInstalledExtensionCache()
                        overlays.setExtensionBusy(null)
                        syncInstallButton()
                        Toast.makeText(this, "Установлено: ${rec.name}", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        overlays.setExtensionBusy(null)
                        syncInstallButton()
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
        if (preparing || installing || uninstalling) return
        uninstalling = true
        syncInstallButton()
        overlays.setExtensionBusy("Удаление…")
        geckoHost.uninstallExtension(extId) { ok ->
            runOnUiThread {
                uninstalling = false
                if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
                overlays.setExtensionBusy(null)
                if (ok) {
                    val (_, yaml) = core.removeExtension(extId)
                    geckoHost.persistConfigYaml(yaml)
                    refreshInstalledExtensionCache()
                    syncInstallButton()
                    Toast.makeText(this, "Расширение удалено", Toast.LENGTH_SHORT).show()
                } else {
                    syncInstallButton()
                    Toast.makeText(this, "Не удалось удалить расширение", Toast.LENGTH_SHORT).show()
                }
                overlays.refreshExtensionsIfVisible()
            }
        }
    }

    private fun showExtensionPopup(title: String, session: GeckoSession) {
        closeExtensionPopup()
        val pal = palette()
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
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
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
            text = GeckoHost.stripControlsAndBidi(title, 80)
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
                systemBack()
            }
        }
    }

    private fun systemBack() {
        if (!handleBackAction() && !moveTaskToBack(true)) finish()
    }

    private fun rememberOpener(child: TabRecord) {
        val parent = activeTab ?: return
        if (parent.id != child.id && parent.isPrivate == child.isPrivate) openers[child.id] = parent.id
    }

    private fun returnToOpener(): Boolean {
        val tab = activeTab ?: return false
        val openerId = openers.remove(tab.id) ?: return false
        val isChildPopup = popupChildTabs.remove(tab.id)
        if (findTabById(openerId)?.isPrivate != tab.isPrivate) return false
        geckoHost.pauseMedia(tab.id)
        if (isChildPopup) {
            closeTabById(tab.id)
            if (activeTab?.id != openerId && findTabById(openerId) != null) {
                selectTabById(openerId)
            }
        } else {
            selectTabById(openerId)
        }
        return true
    }

    private fun handleBackAction(): Boolean {
        val tab = activeTab
        return when {
            extPopupOverlay?.visibility == View.VISIBLE -> {
                closeExtensionPopup()
                true
            }
            isFullScreen && tab != null -> {
                geckoHost.exitFullScreen(tab.id)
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
                appearance.navigateBack()
                true
            }
            ::onboarding.isInitialized && onboarding.isVisible() -> {
                onboarding.navigateBack()
                true
            }
            overlays.isAnyVisible() -> {
                overlays.navigateBack()
                true
            }
            tab != null && tab.id in homeTabs && tab.id !in backHomeTabs && leaveHome() -> true
            tab != null && tab.id !in homeTabs && geckoHost.goBack(tab.id) -> true
            returnToOpener() -> true
            tab != null && tab.id !in homeTabs && !tab.url.isNullOrBlank() -> {
                // At the root of a tab's history, return to Home instead of exiting the browser;
                // pressing Back once more from Home cleanly minimizes the app.
                backHomeTabs.add(tab.id)
                homeTabs.add(tab.id)
                renderActiveTab(tab, siteTabCount())
                true
            }
            else -> false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = systemBack()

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
        btnEnginePicker = findViewById(R.id.btnEnginePicker)
        engineChevron = findViewById(R.id.engineChevron)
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
            val keyboardWasVisible = imeInsetPx > 0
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
                val bottom = insets.systemWindowInsetBottom
                @Suppress("DEPRECATION")
                val stable = insets.stableInsetBottom
                imeInsetPx = if (bottom > stable + dp(48)) bottom else 0
                navBarInsetPx = if (imeInsetPx > 0) stable else bottom
                @Suppress("DEPRECATION")
                leftInsetPx = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                rightInsetPx = insets.systemWindowInsetRight
            }
            applyChromeInsets()
            if (keyboardWasVisible != (imeInsetPx > 0)) syncInstallButton()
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

        // The dock has a fixed layout height. Use its top edge instead of a
        // second rounded dp estimate, which exposed wallpaper above the dock.
        dockLp.bottomMargin = navBarInsetPx + pad12
        dockLp.leftMargin = leftInsetPx + pad12
        dockLp.rightMargin = rightInsetPx + pad12
        val dockTopInset = dockLp.bottomMargin + dockLp.height
        val findOpen = findBar?.visibility == View.VISIBLE
        if (isBottomBar) {
            topLp.gravity = Gravity.BOTTOM
            topLp.bottomMargin = dockTopInset + dp(4)
            topLp.topMargin = 0
            topBar.setPadding(leftInsetPx + pad12, pad8, rightInsetPx + pad12, pad8)
            progLp.gravity = Gravity.TOP
            progLp.topMargin = if (findOpen) statusBarInsetPx + dp(60) else statusBarInsetPx
            progLp.leftMargin = leftInsetPx
            progLp.rightMargin = rightInsetPx
            geckoLp.topMargin = when {
                isFullScreen -> 0
                findOpen -> statusBarInsetPx + dp(62)
                else -> statusBarInsetPx
            }
            geckoLp.leftMargin = if (isFullScreen) 0 else leftInsetPx
            geckoLp.rightMargin = if (isFullScreen) 0 else rightInsetPx
        } else {
            topLp.gravity = Gravity.TOP
            topLp.topMargin = 0
            topLp.bottomMargin = 0
            topBar.setPadding(leftInsetPx + pad12, statusBarInsetPx + pad8, rightInsetPx + pad12, pad8)
            progLp.gravity = Gravity.TOP
            progLp.topMargin = statusBarInsetPx + dp(60)
            progLp.leftMargin = leftInsetPx
            progLp.rightMargin = rightInsetPx
            geckoLp.topMargin = if (isFullScreen) 0 else statusBarInsetPx
            geckoLp.leftMargin = if (isFullScreen) 0 else leftInsetPx
            geckoLp.rightMargin = if (isFullScreen) 0 else rightInsetPx
        }
        // Gecko receives the keyboard height to compute its layout viewport.
        // Its physical surface must also end at the visible edge of the IME.
        val chromeInset = when {
            isFullScreen -> 0
            isBottomBar -> topLp.bottomMargin + dp(46) + 2 * pad8
            else -> dockTopInset
        }
        geckoLp.bottomMargin = maxOf(chromeInset, imeInsetPx)
        if (imeInsetPx == 0 && ::installButton.isInitialized && installButton.visibility == View.VISIBLE) {
            val lp = installButton.layoutParams as FrameLayout.LayoutParams
            lp.bottomMargin = maxOf(geckoLp.bottomMargin, if (themeConfig.barPosition == "bottom") navBarInsetPx + topBar.height else 0) + dp(4)
            lp.leftMargin = leftInsetPx + pad12
            lp.rightMargin = rightInsetPx + pad12
            installButton.layoutParams = lp
            geckoLp.bottomMargin = lp.bottomMargin + dp(50)
        }
        if (::autofillBar.isInitialized && autofillBar.visibility == View.VISIBLE) {
            // Float as an overlay without resizing geckoLp.bottomMargin (avoids viewport-height oracle).
            val lp = autofillBar.layoutParams as FrameLayout.LayoutParams
            lp.bottomMargin = maxOf(imeInsetPx, geckoLp.bottomMargin) + dp(8)
            lp.leftMargin = leftInsetPx + pad12
            lp.rightMargin = rightInsetPx + pad12
            autofillBar.layoutParams = lp
        }
        if (::translateBar.isInitialized && translateBar.visibility == View.VISIBLE) {
            val lp = translateBar.layoutParams as FrameLayout.LayoutParams
            lp.bottomMargin = maxOf(imeInsetPx, geckoLp.bottomMargin) + dp(8)
            lp.leftMargin = leftInsetPx + pad12
            lp.rightMargin = rightInsetPx + pad12
            translateBar.layoutParams = lp
        }
        topBar.layoutParams = topLp
        pageProgress.layoutParams = progLp
        bottomDock.layoutParams = dockLp
        geckoContainer.layoutParams = geckoLp
        configureViewport()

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
        if (::onboarding.isInitialized) onboarding.updateInsets(statusBarInsetPx, overlayBottomPx, leftInsetPx, rightInsetPx)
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
        syncAutofillBar()
        if (!themeConfig.autoHideToolbar || themeConfig.barPosition == "bottom") {
            resetPageGestures()
        }
        applyChromeInsets()
        if (::overlays.isInitialized) overlays.refreshThemeIfVisible()
    }

    private fun applyThemeVisuals() {
        val pal = palette()
        applySystemBarIcons(pal.isLight)

        rootContainer.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(pal.wpCenter, pal.wpMid, pal.wpEdge)
        )
        geckoView?.setBackgroundColor(pal.bg)
        geckoHost.setSurfaceBackgroundColor(pal.bg)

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
        val showHomeBg = activeTab?.let {
            it.id in homeTabs || (it.url.isNullOrEmpty() && it.sessionState.isNullOrEmpty())
        } ?: true
        if (!showHomeBg) {
            wallpaperImage.setImageDrawable(null)
            wallpaperImage.tag = null
            wallpaperImage.visibility = View.GONE
            wallpaperScrim.visibility = View.GONE
        } else if (wpPath == "builtin:abbey") {
            cachedWallpaperBitmap = null
            cachedWallpaperPath = null
            if (wallpaperImage.tag != wpPath) wallpaperImage.setImageResource(R.drawable.wp_abbey)
            wallpaperImage.tag = wpPath
            wallpaperImage.visibility = View.VISIBLE
            wallpaperScrim.visibility = View.VISIBLE
        } else if (wpFile != null) {
            val mtime = wpFile.lastModified()
            if (cachedWallpaperPath != wpFile.path || cachedWallpaperMtime != mtime || cachedWallpaperBitmap == null) {
                val wpOpts = BitmapFactory.Options().apply {
                    inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                }
                cachedWallpaperBitmap = BitmapFactory.decodeFile(wpFile.path, wpOpts)
                cachedWallpaperPath = wpFile.path
                cachedWallpaperMtime = mtime
            }
            if (cachedWallpaperBitmap != null) {
                wallpaperImage.setImageBitmap(cachedWallpaperBitmap)
                wallpaperImage.tag = wpPath
                wallpaperImage.visibility = View.VISIBLE
                wallpaperScrim.visibility = View.VISIBLE
            } else {
                wallpaperImage.setImageDrawable(null)
                wallpaperImage.tag = null
                wallpaperImage.visibility = View.GONE
                wallpaperScrim.visibility = View.GONE
            }
        } else {
            cachedWallpaperBitmap = null
            cachedWallpaperPath = null
            cachedWallpaperMtime = -1L
            wallpaperImage.setImageDrawable(null)
            wallpaperImage.tag = wpPath
            wallpaperImage.visibility = View.GONE
            wallpaperScrim.visibility = View.VISIBLE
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
        syncSearchEngineIcons()
        engineChevron.setColorFilter(pal.textMuted)
        pullRefreshView?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(pal.cardBase)
            setStroke(dp(1), pal.dividerStrong)
        }
        pullRefreshIcon?.setColorFilter(if (pullArmed) pal.accent else pal.textPrimary)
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
        syncSearchEngineIcons()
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
        val logo = wpPath == "builtin:logo"
        (defaultLogoGroup.getChildAt(0) as? ImageView)?.apply {
            val icon = if (logo) R.drawable.ic_quell_mark else R.drawable.ic_plume
            if (tag != icon) {
                setImageResource(icon)
                tag = icon
                layoutParams = layoutParams.apply { width = if (logo) dp(86) else -1 }
            }
            setColorFilter(pal.textPrimary)
        }
        defaultLogoGroup.alpha = when {
            wallpaperImage.visibility == View.VISIBLE -> 0f
            logo -> .34f
            else -> 1f
        }
        refreshSpeedDial()
    }

    private fun refreshSpeedDial() {
        val mode = themeConfig.speedDialMode
        speedDialContainer.removeAllViews()
        val isBlankNewTab = activeTab?.let { it.id in homeTabs || (it.url.isNullOrEmpty() && it.sessionState.isNullOrEmpty()) } ?: true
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
        val pal = palette()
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

    private fun showHome() {
        val tab = activeTab ?: return
        captureActiveTabThumbnail(force = true)
        closeFindBar()
        backHomeTabs.remove(tab.id)
        homeTabs.add(tab.id)
        renderActiveTab(tab, siteTabCount())
    }

    private fun leaveHome(): Boolean {
        val tab = activeTab ?: return false
        backHomeTabs.remove(tab.id)
        if (!homeTabs.remove(tab.id)) return false
        ensureGeckoViewAttached()
        geckoHost.applyEffects(listOf(EngineEffect.ActivateOrRestore(tab.id))) { tab }
        renderActiveTab(tab, siteTabCount())
        return true
    }

    private fun currentListing(): StorePage? {
        val tab = activeTab ?: return null
        if (tab.id in homeTabs || !geckoHost.hasLiveSession(tab.id)) return null
        val listing = storePages[tab.id] ?: return null
        return listing.takeIf { StorePage.parse(tab.url)?.key == it.key }
    }

    private fun refreshInstalledExtensionCache() {
        if (!core.isOpen()) return
        val exts = core.listExtensions().first
        val byStore = HashMap<String, String>()
        val legacyCrx = HashSet<String>()
        for (ext in exts) {
            val sk = ext.storeKey
            if (!sk.isNullOrBlank()) {
                byStore[sk] = ext.extId
            } else if (ext.extId.endsWith("@crx.quell.browser", ignoreCase = true)) {
                legacyCrx.add(ext.extId)
            }
        }
        cachedInstalledByStoreKey = byStore
        cachedInstalledLegacyCrxIds = legacyCrx
    }

    private fun installedExtIdForListing(listing: StorePage): String? {
        cachedInstalledByStoreKey[listing.key]?.let { return it }
        if (listing.key.startsWith("crx:")) {
            val legacyId = listing.input + "@crx.quell.browser"
            if (legacyId in cachedInstalledLegacyCrxIds) return legacyId
        }
        return null
    }

    private fun colorHex(color: Int): String = String.format("#%06X", color and 0xFFFFFF)

    private fun pushCurrentStoreState(listing: StorePage?) {
        if (!::geckoHost.isInitialized || isDestroyedFlag || !core.isOpen()) return
        val tab = activeTab ?: return
        if (listing == null) {
            geckoHost.pushStoreState(
                org.json.JSONObject()
                    .put("key", "")
                    .put("isPrivate", tab.isPrivate)
            )
            return
        }
        val installed = installedExtIdForListing(listing) != null
        val pal = palette()
        val status = when {
            preparing -> "preparing"
            installing -> "installing"
            uninstalling -> "uninstalling"
            installed -> "installed"
            else -> "ready"
        }
        val label = when (status) {
            "preparing" -> "Проверка…"
            "installing" -> "Установка…"
            "uninstalling" -> "Удаление…"
            "installed" -> "Удалить из Quell"
            else -> "Установить в Quell"
        }
        val busy = status == "preparing" || status == "installing" || status == "uninstalling"
        val bgColor = if (installed) Color.parseColor("#FF2E1E22") else pal.accent
        val fgColor = if (installed) Color.parseColor("#FFF08181") else pal.accentOn
        val borderColor = if (installed) Color.parseColor("#66F08181") else pal.dividerStrong
        val state = org.json.JSONObject()
            .put("key", listing.key)
            .put("isPrivate", tab.isPrivate)
            .put("status", status)
            .put("label", label)
            .put("enabled", !busy)
            .put("bg", colorHex(bgColor))
            .put("fg", colorHex(fgColor))
            .put("border", colorHex(borderColor))
        geckoHost.pushStoreState(state)
    }

    private fun isStoreActionBlocked(): Boolean =
        isOverlayBlockingGestures() || activeDialogs.any { it.isShowing } || isFullScreen

    private fun handleStoreActionClick(tabId: Long, listing: StorePage, action: String) {
        if (preparing || installing || uninstalling || isStoreActionBlocked()) return
        val expected = if (installedExtIdForListing(listing) == null) "install" else "remove"
        if (action != expected) {
            syncInstallButton()
            return
        }
        val installedExtId = installedExtIdForListing(listing)
        if (activeTab?.isPrivate == false) android.util.Log.i("QuellDiag", if (installedExtId == null) "store: install tap" else "store: remove tap")
        if (installedExtId != null) {
            uninstallUserExtension(installedExtId)
            return
        }
        val preDup = findDuplicateExtension(null, null, listing.key)
        if (preDup != null) {
            Toast.makeText(
                this,
                "«${GeckoHost.stripControlsAndBidi(preDup.name, 60)}» уже установлено (${sourceLabel(preDup.source)}).",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        prepareExtension(tabId, listing.key, autoInstallVerified = true) {
            ExtensionInstaller.prepareFromStoreInput(applicationContext, core, listing.input)
        }
    }

    private fun syncInstallButton(pushState: Boolean = true) {
        if (!::installButton.isInitialized || isDestroyedFlag) return
        val tab = activeTab
        val listing = currentListing()
        if (pushState) pushCurrentStoreState(listing)
        val inPageReplaced = tab != null && listing != null && replacedStoreKeys[tab.id] == listing.key
        val loading = tab != null && (tabProgress[tab.id] ?: 100) < 100
        if (listing == null || inPageReplaced) {
            rootContainer.removeCallbacks(storeFallbackTimer)
            storeFallbackPendingKey = null
            storeFallbackReadyKey = null
        } else if (loading) {
            rootContainer.removeCallbacks(storeFallbackTimer)
            storeFallbackPendingKey = null
            if (storeFallbackReadyKey != listing.key) storeFallbackReadyKey = null
        } else if (storeFallbackReadyKey != listing.key && storeFallbackPendingKey != listing.key) {
            rootContainer.removeCallbacks(storeFallbackTimer)
            storeFallbackPendingKey = listing.key
            rootContainer.postDelayed(storeFallbackTimer, 1800L)
        }
        val allowFallback = listing != null && !loading && storeFallbackReadyKey == listing.key
        val show = allowFallback && !inPageReplaced && !isFullScreen && bottomDock.visibility == View.VISIBLE &&
            findBar?.visibility != View.VISIBLE && imeInsetPx == 0
        val changed = show != (installButton.visibility == View.VISIBLE)
        installButton.visibility = if (show) View.VISIBLE else View.GONE
        if (changed) applyChromeInsets()
        syncAutofillBar()
        if (!show) return
        val installed = installedExtIdForListing(listing) != null
        val busy = preparing || installing || uninstalling
        val pal = palette()
        installButton.text = when {
            preparing -> "Проверка…"
            installing -> "Установка…"
            uninstalling -> "Удаление…"
            installed -> "Удалить из Quell"
            else -> "Установить в Quell"
        }
        installButton.isEnabled = !busy
        installButton.alpha = if (busy) 0.78f else 1f
        installButton.tag = if (installed) "remove" else "install"
        installButton.setTextColor(if (installed) Color.parseColor("#FFF08181") else pal.accentOn)
        installButton.background = GradientDrawable().apply {
            cornerRadius = dp(25).toFloat()
            setColor(if (installed) Color.parseColor("#FF2E1E22") else pal.accent)
            if (installed) setStroke(dp(1), Color.parseColor("#66F08181"))
        }
    }

    private fun wireControls() {
        refreshInstalledExtensionCache()
        installButton = TextView(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            textSize = 15f
            filterTouchesWhenObscured = true
            setOnClickListener {
                val page = currentListing() ?: return@setOnClickListener
                val id = activeTab?.id ?: return@setOnClickListener
                handleStoreActionClick(id, page, tag as? String ?: return@setOnClickListener)
            }
        }
        val geckoIdx = rootContainer.indexOfChild(geckoContainer)
        rootContainer.addView(
            installButton,
            if (geckoIdx >= 0) geckoIdx + 1 else -1,
            FrameLayout.LayoutParams(-1, dp(46), Gravity.BOTTOM)
        )
        autofillBar = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            filterTouchesWhenObscured = true
            elevation = dp(8).toFloat()
            val icon = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_key)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) }
            }
            val label = TextView(this@MainActivity).apply {
                text = "Заполнить пароль"
                textSize = 13.5f
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(-2, -1, 1f)
            }
            val dismiss = TextView(this@MainActivity).apply {
                text = "×"
                contentDescription = "Скрыть"
                textSize = 20f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                setOnClickListener {
                    val tab = activeTab ?: return@setOnClickListener
                    val origin = currentOrigin() ?: return@setOnClickListener
                    cancelFill()
                    dismissedAutofill[tab.id] = origin
                    syncAutofillBar()
                }
            }
            addView(icon)
            addView(label)
            addView(dismiss)
            setOnClickListener { launchAutofillForCurrentTab() }
        }
        rootContainer.addView(
            autofillBar,
            if (geckoIdx >= 0) geckoIdx + 1 else -1,
            FrameLayout.LayoutParams(-2, dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )
        translateBar = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            filterTouchesWhenObscured = true
            elevation = dp(8).toFloat()
            val icon = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_globe)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) }
            }
            val langLabel = TextView(this@MainActivity).apply {
                text = "Перевод"
                textSize = 13f
                isSingleLine = true
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(0, 0, dp(10), 0)
                layoutParams = LinearLayout.LayoutParams(-2, -1)
                setOnClickListener { overlays.openPanel(QuellOverlays.PanelTab.TRANSLATE) }
            }
            val origBtn = TextView(this@MainActivity).apply {
                text = "Оригинал"
                textSize = 13f
                isSingleLine = true
                paint.isFakeBoldText = true
                gravity = Gravity.CENTER
                setPaddingRelative(dp(10), 0, dp(10), 0)
                layoutParams = LinearLayout.LayoutParams(-2, -1)
                setOnClickListener {
                    val tab = activeTab ?: return@setOnClickListener
                    geckoHost.restorePageTranslation()
                    translatedTabs.remove(tab.id)
                    dismissedTranslateBar.remove(tab.id)
                    syncTranslateBar()
                    Toast.makeText(this@MainActivity, "Показан оригинал", Toast.LENGTH_SHORT).show()
                }
            }
            val dismiss = TextView(this@MainActivity).apply {
                text = "×"
                contentDescription = "Скрыть панель перевода"
                textSize = 19f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(48))
                setOnClickListener {
                    activeTab?.id?.let { dismissedTranslateBar.add(it) }
                    syncTranslateBar()
                }
            }
            addView(icon)
            addView(langLabel)
            addView(origBtn)
            addView(dismiss)
        }
        rootContainer.addView(
            translateBar,
            if (geckoIdx >= 0) geckoIdx + 1 else -1,
            FrameLayout.LayoutParams(-2, dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        )
        val spinnerIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_reload)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        val spinner = FrameLayout(this).apply {
            visibility = View.GONE
            alpha = 0f
            elevation = dp(12).toFloat()
            addView(spinnerIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }
        val topIdx = rootContainer.indexOfChild(topBar)
        rootContainer.addView(
            spinner,
            if (topIdx >= 0) topIdx + 1 else -1,
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )
        pullRefreshView = spinner
        pullRefreshIcon = spinnerIcon
        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (topBarOffsetPx > 0f) applyToolbarOffset(topBarOffsetPx)
        }
        urlCapsule.setOnClickListener { openSearchOverlay() }
        btnEnginePicker.setOnClickListener {
            showSearchEnginePicker(isPrivate = activeTab?.isPrivate == true, returnToSettings = false)
        }
        navSearch.setOnClickListener { if (geckoContainer.visibility == View.VISIBLE) showHome() else openSearchOverlay() }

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

        navBack.setOnClickListener { handleBackAction() }
        navForward.setOnClickListener { if (activeTab?.id !in homeTabs) activeTab?.let { geckoHost.goForward(it.id) } }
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
            overlays.openExtensions()
        }
        navTabs.setOnClickListener {
            closeFindBar()
            closeSearchOverlay()
            overlays.closeAll()
            appearance.close()
            openTabsOverlay()
        }
        btnMenu.setOnClickListener { showQuickMenu() }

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

    private fun openAppearanceSheet(
        section: AppearanceSheet.Section = AppearanceSheet.Section.LOOK,
        onBack: (() -> Unit)? = null
    ) {
        closeFindBar()
        closeSearchOverlay()
        closeTabsOverlay()
        overlays.closeAll()
        appearance.open(section, onBack)
    }

    // A dismissed sheet can retain a full script through its confirmation callbacks.
    private fun trackUiDialog(dialog: AlertDialog, onDismiss: () -> Unit = {}) {
        activeDialogs.add(dialog)
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
            onDismiss()
        }
    }

    private fun sheet(title: String) = PlumeSheet(
        this,
        ThemePalette.from(themeConfig),
        title,
        activeTab?.isPrivate == true
    ) {
        trackUiDialog(it)
    }.apply {
        insets(statusBarInsetPx, maxOf(navBarInsetPx, imeInsetPx), leftInsetPx, rightInsetPx)
    }

    private fun currentWebUrl(): String? = activeTab
        ?.takeUnless { it.id in homeTabs }
        ?.url
        ?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }

    private fun showQuickMenu() {
        val menu = sheet("Quell")
        menu.buttons({ createAndSwitchNewTab() }, { createAndSwitchNewTab(true) })
        if (geckoContainer.visibility == View.VISIBLE) {
            val webUrl = currentWebUrl()
            val bookmarked = webUrl != null && core.pageState(webUrl).bookmarked
            menu.pageActionStrip(
                listOf(
                    PlumeSheet.Shortcut("Домой", R.drawable.ic_home),
                    PlumeSheet.Shortcut("Обновить", R.drawable.ic_reload),
                    PlumeSheet.Shortcut(
                        label = if (bookmarked) "В закл." else "Закладка",
                        icon = if (bookmarked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmarks,
                        highlighted = bookmarked,
                        description = if (bookmarked) "Убрать закладку" else "Добавить в закладки"
                    ),
                    PlumeSheet.Shortcut("Копия", R.drawable.ic_layers, description = "Дублировать вкладку"),
                    PlumeSheet.Shortcut("Ещё", R.drawable.ic_menu_dots, description = "Действия со страницей")
                )
            ) {
                when (it) {
                    0 -> showHome()
                    1 -> menuAction(2)
                    2 -> menuAction(6)
                    3 -> duplicatePage()
                    else -> showPageMenu()
                }
            }
        }
        val tabs = listOf(QuellOverlays.PanelTab.BOOKMARKS, QuellOverlays.PanelTab.HISTORY,
            QuellOverlays.PanelTab.NOTES, QuellOverlays.PanelTab.READING, QuellOverlays.PanelTab.DOWNLOADS)
        menu.shortcuts(listOf(
            t("Закладки", "Bookmarks") to R.drawable.ic_bookmarks,
            t("История", "History") to R.drawable.ic_history,
            t("Заметки", "Notes") to R.drawable.ic_note,
            t("Чтение", "Reading") to R.drawable.ic_read,
            t("Загрузки", "Downloads") to R.drawable.ic_download
        )) {
            closeFindBar()
            overlays.openPanel(tabs[it])
        }
        menu.row(t("Недавно закрытые", "Recently Closed"), R.drawable.ic_history) {
            openTabsOverlay()
            tabsCategory = TabsCategory.CLOSED
            refreshTabsOverlayList()
        }
        menu.row(t("Настройки", "Settings"), R.drawable.ic_prefs) { showSettingsMenu() }
        menu.show()
    }

    private fun duplicatePage() {
        val tab = activeTab ?: return
        val url = currentWebUrl()
        if (url == null) {
            Toast.makeText(this, "Можно скопировать только веб-страницу", Toast.LENGTH_SHORT).show()
            return
        }
        val (newTab, createEffects) = core.createTab(tab.isPrivate, initialUrl = null)
        val res = core.resolveAndNavigate(newTab.id, url)
        if (res.kind == "blocked" || res.url.isNullOrEmpty()) {
            core.selectTab(tab.id)
            core.closeTab(newTab.id)
            Toast.makeText(this, "Заблокировано: ${res.reason ?: "недопустимый URL"}", Toast.LENGTH_SHORT).show()
            return
        }
        rememberOpener(newTab)
        activeTab = newTab.copy(url = res.url)
        homeTabs.remove(newTab.id)
        storePages.remove(newTab.id)
        replacedStoreKeys.remove(newTab.id)
        tabScrollY.remove(newTab.id)
        resetPageGestures()
        geckoHost.applyEffects((createEffects + res.effects).distinct(), skipActivateTabId = newTab.id) { id -> findTabById(id) }
        ensureGeckoViewAttached()
        geckoHost.loadUrl(newTab.id, newTab.isPrivate, res.url)
        renderActiveTab(activeTab!!, siteTabCount())
    }

    private fun copyCurrentUrl() {
        val url = activeTab?.takeUnless { it.id in homeTabs }?.url
            ?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
        if (url == null) {
            Toast.makeText(this, "Сначала откройте веб-страницу", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return
        val clip = android.content.ClipData.newPlainText("URL", url)
        if (activeTab?.isPrivate == true && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        Toast.makeText(this, "Адрес скопирован", Toast.LENGTH_SHORT).show()
    }

    private val searchEngines = linkedMapOf(
        "duck_duck_go" to "DuckDuckGo",
        "google" to "Google",
        "yandex" to "Яндекс",
        "bing" to "Bing",
        "brave" to "Brave Search",
        "startpage" to "Startpage",
        "qwant" to "Qwant",
        "ecosia" to "Ecosia",
        "kagi" to "Kagi",
        "mojeek" to "Mojeek"
    )

    private fun searchEngineIconRes(id: String?): Int = when (id) {
        "google" -> R.drawable.ic_engine_google
        "yandex" -> R.drawable.ic_engine_yandex
        "bing" -> R.drawable.ic_engine_bing
        "brave" -> R.drawable.ic_engine_brave
        "startpage" -> R.drawable.ic_engine_startpage
        "qwant" -> R.drawable.ic_engine_qwant
        "ecosia" -> R.drawable.ic_engine_ecosia
        "kagi" -> R.drawable.ic_engine_kagi
        "mojeek" -> R.drawable.ic_engine_mojeek
        else -> R.drawable.ic_engine_duckduckgo
    }

    private fun syncSearchEngineIcons() {
        if (!::core.isInitialized || !core.isOpen()) return
        val prefs = core.preferences()
        val engId = if (activeTab?.isPrivate == true) prefs.privateEngine else prefs.engine
        val res = searchEngineIconRes(engId)
        val roundIcon: (ImageView) -> Unit = { iv ->
            iv.clearColorFilter()
            iv.setImageResource(res)
            iv.scaleType = ImageView.ScaleType.FIT_CENTER
            if (!iv.clipToOutline) {
                iv.clipToOutline = true
                iv.outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: android.graphics.Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, dp(6).toFloat())
                    }
                }
            }
        }
        if (::btnEnginePicker.isInitialized) {
            (btnEnginePicker.getChildAt(0) as? ImageView)?.let(roundIcon)
        }
        if (::searchCapsule.isInitialized) {
            (searchCapsule.getChildAt(0) as? ImageView)?.let(roundIcon)
        }
    }

    private fun showSearchEnginePicker(isPrivate: Boolean = activeTab?.isPrivate == true, returnToSettings: Boolean = false) {
        val prefs = core.preferences()
        val currentId = if (isPrivate) prefs.privateEngine else prefs.engine
        val title = if (isPrivate) "Поиск (приватные)" else "Поисковая система"
        val picker = sheet(title)
        if (returnToSettings) {
            picker.backButton { showSettingsMenu() }
        }
        for ((id, name) in searchEngines) {
            picker.choice(name, id == currentId, iconRes = searchEngineIconRes(id)) {
                core.setSearchEngine(id, isPrivate)
                syncSearchEngineIcons()
                if (returnToSettings) showSettingsMenu()
                else Toast.makeText(
                    this,
                    if (isPrivate) "Поиск (приватные): $name" else "Поиск: $name",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        picker.show(atTop = !returnToSettings && themeConfig.barPosition != "bottom")
    }

    private fun isQuellDefaultBrowser(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(android.app.role.RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER)) {
                return rm.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)
            }
        }
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.org"))
        val resolved = packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        return resolved?.activityInfo?.packageName == packageName
    }

    private fun requestDefaultBrowserRole() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = getSystemService(android.app.role.RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_BROWSER)) {
                    if (rm.isRoleHeld(android.app.role.RoleManager.ROLE_BROWSER)) {
                        Toast.makeText(this, t("Quell уже установлен по умолчанию", "Quell is already the default browser"), Toast.LENGTH_SHORT).show()
                        return
                    }
                    lastRoleRequestMs = android.os.SystemClock.elapsedRealtime()
                    @Suppress("DEPRECATION")
                    startActivityForResult(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_BROWSER), REQ_DEFAULT_BROWSER)
                    return
                }
            }
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } catch (_: Exception) {
            Toast.makeText(this, t("Откройте системные настройки приложений по умолчанию", "Open Android Default Apps settings"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun darkReaderSummary(): String {
        val prefs = org.quell.browser.core.DarkReaderPrefs
        if (!prefs.isEnabled(this)) return t("Выкл · 0 МБ RAM", "Off · 0 MB RAM")
        val pName = when (prefs.preset(this)) {
            prefs.PRESET_AMOLED -> "AMOLED"
            prefs.PRESET_WARM -> t("Тёплый", "Warm")
            else -> t("Стандарт", "Standard")
        }
        val eName = if (prefs.engine(this) == prefs.ENGINE_FILTER) t("Фильтр+", "Filter+") else t("Динамический", "Dynamic")
        return "${t("Вкл", "On")} · $eName · $pName"
    }

    private fun showDarkReaderSheet(onBack: (() -> Unit)? = null) {
        val prefs = org.quell.browser.core.DarkReaderPrefs
        val dlg = sheet(t("Тёмный режим сайтов", "Dark Reader"))
        if (onBack != null) dlg.backButton(onBack)
        val enabled = prefs.isEnabled(this)
        val curEngine = prefs.engine(this)
        val curPreset = prefs.preset(this)

        dlg.switchRow(
            t("Включить Dark Reader", "Enable Dark Reader"),
            R.drawable.ic_palette,
            enabled,
            t("Умная тёмная тема для светлых сайтов (авто-пропуск уже тёмных)", "Smart dark theme for light sites (auto-skips native dark sites)")
        ) { next ->
            prefs.setEnabled(this, next)
            geckoHost.pushDarkConfig(prefs.toJson(this))
            overlays.refreshExtensionsIfVisible()
            showDarkReaderSheet(onBack)
        }

        val isPrivateTab = activeTab?.isPrivate == true
        val webUrl = currentWebUrl()
        val host = webUrl?.let { runCatching { Uri.parse(it).host.orEmpty() }.getOrDefault("") }.orEmpty()
        if (enabled && host.isNotBlank() && !isPrivateTab) {
            val isExcl = prefs.isHostExcluded(this, host)
            dlg.switchRow(
                t("Для этого сайта ($host)", "Enabled for $host"),
                R.drawable.ic_globe,
                !isExcl,
                if (isExcl) t("Сайт в списке исключений", "Excluded from Dark Reader") else t("Тёмная тема активна на сайте", "Active on this site")
            ) { _ ->
                prefs.toggleHostExcluded(this, host)
                geckoHost.pushDarkConfig(prefs.toJson(this))
                overlays.refreshExtensionsIfVisible()
                showDarkReaderSheet(onBack)
            }
        } else if (enabled && isPrivateTab) {
            dlg.caption(t("В приватной вкладке исключения по сайтам не сохраняются на диск", "Per-site exclusions are not saved to disk in private tabs"))
        }

        dlg.divider()
        dlg.caption(t("Движок затемнения", "Darkening Engine"))
        dlg.choice(
            t("Динамический (чёткий текст, как Dark Reader Dynamic)", "Dynamic (sharp text, Dark Reader Dynamic style)"),
            curEngine == prefs.ENGINE_DYNAMIC
        ) {
            prefs.setEngine(this, prefs.ENGINE_DYNAMIC)
            geckoHost.pushDarkConfig(prefs.toJson(this))
            overlays.refreshExtensionsIfVisible()
            showDarkReaderSheet(onBack)
        }
        dlg.choice(
            t("Фильтр+ (мгновенный, сохраняет фото и видео)", "Filter+ (instant, preserves photos & video)"),
            curEngine == prefs.ENGINE_FILTER
        ) {
            prefs.setEngine(this, prefs.ENGINE_FILTER)
            geckoHost.pushDarkConfig(prefs.toJson(this))
            overlays.refreshExtensionsIfVisible()
            showDarkReaderSheet(onBack)
        }

        dlg.divider()
        dlg.caption(t("Палитра", "Palette"))
        for ((id, label) in listOf(
            prefs.PRESET_STANDARD to t("Стандарт (графит #15171C)", "Standard (graphite #15171C)"),
            prefs.PRESET_AMOLED to t("AMOLED (чистый чёрный #000000)", "AMOLED (pure black #000000)"),
            prefs.PRESET_WARM to t("Тёплый (ночное чтение)", "Warm (night reading)")
        )) {
            dlg.choice(label, curPreset == id) {
                prefs.setPreset(this, id)
                geckoHost.pushDarkConfig(prefs.toJson(this))
                overlays.refreshExtensionsIfVisible()
                showDarkReaderSheet(onBack)
            }
        }
        dlg.show()
    }

    private fun showLanguagePicker(onBack: () -> Unit) {
        val picker = sheet(t("Язык интерфейса", "App Language"))
        picker.backButton(onBack)
        val cur = AppLocale.currentMode
        val choices = buildList {
            add(AppLocale.MODE_SYSTEM to AppLocale.systemLanguageLabel())
            for (opt in AppLocale.SUPPORTED_LANGUAGES) {
                add(opt.code to "${opt.nativeName} · ${opt.subtitle}")
            }
        }
        for ((mode, label) in choices) {
            picker.choice(label, cur == mode) {
                AppLocale.setLanguage(this, mode)
                activeTab?.let { renderActiveTab(it, siteTabCount()) }
                showSettingsMenu()
            }
        }
        picker.show()
    }

    private fun showAboutSheet(onBack: () -> Unit) {
        val about = sheet(t("О Quell", "About Quell"))
        about.backButton(onBack)
        about.caption(
            t(
                "Quell v1.0.0 · Android-браузер на кастомном GeckoView Lite 162 + Rust",
                "Quell v1.0.0 · Android browser powered by custom GeckoView Lite 162 + Rust"
            )
        )
        about.caption(
            t("Открыто вкладок — ", "Open tabs — ") + siteTabCount() +
                t("\nАктивных сессий — ", "\nActive sessions — ") + geckoHost.activeSessionCount() +
                t("\nЗаблокировано запросов — ", "\nBlocked requests — ") + shieldTotalBlocked
        )
        about.show()
    }

    private fun showSettingsMenu() {
        val menu = sheet(t("Настройки", "Settings"))
        val prefs = core.preferences()
        val mode = when (themeConfig.theme) {
            "light" -> t("Светлая", "Light")
            "oled" -> "AMOLED"
            else -> t("Тёмная", "Dark")
        }
        val barSummary = if (themeConfig.barPosition == "bottom") {
            t("Снизу", "Bottom")
        } else if (themeConfig.autoHideToolbar) {
            t("Сверху · автоскрытие", "Top · auto-hide")
        } else {
            t("Сверху · закреплена", "Top · pinned")
        }
        val backToSettings: () -> Unit = { showSettingsMenu() }
        menu.heroCard(
            t("Внешний вид", "Appearance"),
            R.drawable.ic_palette,
            "$mode · ${t("цвет и прозрачность", "accent & opacity")}"
        ) {
            openAppearanceSheet(AppearanceSheet.Section.LOOK, backToSettings)
        }
        menu.group(
            listOf(
                PlumeSheet.GroupRow(t("Стартовая страница", "Home Screen"), R.drawable.ic_home, t("Обои и экспресс-панель", "Wallpaper & Speed Dial")) {
                    openAppearanceSheet(AppearanceSheet.Section.START, backToSettings)
                },
                PlumeSheet.GroupRow(t("Адресная строка", "Address Bar"), R.drawable.ic_prefs, barSummary) {
                    openAppearanceSheet(AppearanceSheet.Section.ADDRESS, backToSettings)
                },
                PlumeSheet.GroupRow(
                    t("Вкладки", "Tabs"),
                    R.drawable.ic_layers,
                    if (themeConfig.tabsView == "grid") t("Сетка", "Grid") else t("Список", "List")
                ) {
                    openAppearanceSheet(AppearanceSheet.Section.TABS, backToSettings)
                },
                PlumeSheet.GroupRow(t("Тёмный режим сайтов", "Dark Reader"), R.drawable.ic_palette, darkReaderSummary()) {
                    showDarkReaderSheet(backToSettings)
                },
                PlumeSheet.GroupRow(t("Язык интерфейса", "App Language"), R.drawable.ic_globe, AppLocale.currentLanguageLabel()) {
                    showLanguagePicker(backToSettings)
                }
            )
        )
        menu.group(
            listOf(
                PlumeSheet.GroupRow(t("Поиск (обычные вкладки)", "Search (normal tabs)"), searchEngineIconRes(prefs.engine), searchEngines[prefs.engine], rawColor = true) {
                    showSearchEnginePicker(isPrivate = false, returnToSettings = true)
                },
                PlumeSheet.GroupRow(t("Поиск (приватные вкладки)", "Search (private tabs)"), searchEngineIconRes(prefs.privateEngine), searchEngines[prefs.privateEngine], rawColor = true) {
                    showSearchEnginePicker(isPrivate = true, returnToSettings = true)
                },
                PlumeSheet.GroupRow(
                    t("Приватность и защита", "Privacy & Shield"),
                    R.drawable.ic_shield,
                    if (prefs.pauseHistory) t("Запись истории отключена", "History paused")
                    else t("Adblock v2, история и очистка данных", "Adblock v2, history & clear data")
                ) {
                    closeFindBar()
                    overlays.openShieldSheet(backToSettings)
                },
                PlumeSheet.GroupRow(t("Пароли", "Passwords"), R.drawable.ic_key, t("Логины, импорт и экспорт CSV", "Logins, CSV import & export")) {
                    startActivity(Intent(this, org.quell.browser.passwords.PasswordActivity::class.java))
                },
                PlumeSheet.GroupRow(t("Пользовательские скрипты", "UserScripts"), R.drawable.ic_file, t("Установка и управление", "Install & manage")) {
                    showUserScripts(backToSettings)
                },
                PlumeSheet.GroupRow(t("Расширения", "Extensions"), R.drawable.ic_modules) {
                    closeFindBar()
                    overlays.openPanel(QuellOverlays.PanelTab.EXTENSIONS, backToSettings)
                }
            )
        )
        menu.group(
            listOf(
                PlumeSheet.GroupRow(
                    t("Браузер по умолчанию", "Default Browser"),
                    R.drawable.ic_globe,
                    if (isQuellDefaultBrowser()) t("Установлен", "Active") else t("Выбрать в системе", "Set in Android")
                ) { requestDefaultBrowserRole() },
                PlumeSheet.GroupRow(t("Мастер быстрой настройки", "Setup Wizard"), R.drawable.ic_plume) {
                    onboarding.open()
                },
                PlumeSheet.GroupRow(t("Освободить память", "Free Memory"), R.drawable.ic_reload) { menuAction(3) },
                PlumeSheet.GroupRow(t("О Quell", "About Quell"), R.drawable.ic_quell_mark) { showAboutSheet(backToSettings) }
            )
        )
        menu.show(full = true)
    }

    private fun currentOrigin(): String? =
        org.quell.browser.passwords.Vault.exactOrigin(currentWebUrl())

    private fun launchAutofillForCurrentTab() {
        val tab = activeTab ?: return
        if (tab.id in homeTabs || isStoreActionBlocked()) return
        val origin = currentOrigin() ?: return
        if (!vault.canOfferLogin(origin)) {
            Toast.makeText(this, "Для этого сайта нет сохранённых паролей", Toast.LENGTH_SHORT).show()
            return
        }
        pendingAutofillToken?.let { org.quell.browser.passwords.AutofillBridge.cancel(it) }
        cancelFill()
        val form = autofillFormOrigins[tab.id]?.takeIf { it.origin == origin }
        if (form == null) {
            geckoHost.scanAutofill()
            Toast.makeText(this, "Сначала выберите поле входа на странице", Toast.LENGTH_SHORT).show()
            return
        }
        selectedForm = form
        val token = org.quell.browser.passwords.AutofillBridge.begin(tab.id, tab.isPrivate, origin)
        pendingAutofillToken = token
        syncAutofillBar()
        val intent = Intent(this, org.quell.browser.passwords.AutofillActivity::class.java)
            .putExtra(org.quell.browser.passwords.AutofillActivity.EXTRA_THEME, themeConfig.theme)
            .putExtra(org.quell.browser.passwords.PasswordActivity.EXTRA_TOKEN, token)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_AUTOFILL)
        } catch (_: Exception) {
            org.quell.browser.passwords.AutofillBridge.cancel(token)
            pendingAutofillToken = null
            cancelFill()
            syncAutofillBar()
            Toast.makeText(this, "Не удалось открыть пароли", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncAutofillBar() {
        if (!::autofillBar.isInitialized || isDestroyedFlag) return
        val tab = activeTab
        val origin = currentOrigin()
        val storeVisible = ::installButton.isInitialized && installButton.visibility == View.VISIBLE
        val show = tab != null && origin != null &&
            (origin.startsWith("https://") || isLocalHttpUrl(origin)) &&
            pendingAutofillToken == null && pendingAutofillGrant == null && !storeVisible &&
            !isFullScreen &&
            bottomDock.visibility == View.VISIBLE &&
            findBar?.visibility != View.VISIBLE &&
            autofillFormOrigins[tab.id]?.origin == origin &&
            dismissedAutofill[tab.id] != origin &&
            vault.canOfferLogin(origin)
        val changed = show != (autofillBar.visibility == View.VISIBLE)
        autofillBar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            val pal = palette()
            val surface = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(pal.sheetBase)
                setStroke(dp(1), pal.dividerStrong)
            }
            // Keep a 48dp touch target around the 40dp surface.
            autofillBar.background = android.graphics.drawable.InsetDrawable(surface, 0, dp(4), 0, dp(4))
            autofillBar.setPaddingRelative(dp(12), 0, 0, 0)
            (autofillBar.getChildAt(0) as? ImageView)?.setColorFilter(pal.textPrimary)
            (autofillBar.getChildAt(1) as? TextView)?.apply {
                setTextColor(pal.textPrimary)
                text = if (autofillFormOrigins[tab.id]?.stage == "username") "Логин и пароль" else "Заполнить пароль"
            }
            (autofillBar.getChildAt(2) as? TextView)?.setTextColor(pal.textMuted)
        }
        if (changed) {
            autofillBar.animate().cancel()
            if (show) {
                autofillBar.alpha = 0f
                autofillBar.translationY = dp(6).toFloat()
                autofillBar.animate().alpha(1f).translationY(0f)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .setDuration(160L).start()
            }
            applyChromeInsets()
        }
        syncTranslateBar()
    }

    private fun syncTranslateBar() {
        if (!::translateBar.isInitialized || isDestroyedFlag) return
        val tab = activeTab
        val lang = tab?.id?.let { translatedTabs[it] }
        val autofillVisible = ::autofillBar.isInitialized && autofillBar.visibility == View.VISIBLE
        val storeVisible = ::installButton.isInitialized && installButton.visibility == View.VISIBLE
        val show = tab != null && lang != null &&
            tab.id !in homeTabs &&
            tab.id !in dismissedTranslateBar &&
            !autofillVisible && !storeVisible &&
            !isFullScreen && imeInsetPx == 0 &&
            bottomDock.visibility == View.VISIBLE &&
            findBar?.visibility != View.VISIBLE
        val changed = show != (translateBar.visibility == View.VISIBLE)
        translateBar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            val pal = palette()
            val surface = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(pal.sheetBase)
                setStroke(dp(1), pal.dividerStrong)
            }
            translateBar.background = android.graphics.drawable.InsetDrawable(surface, 0, dp(4), 0, dp(4))
            translateBar.setPaddingRelative(dp(12), 0, 0, 0)
            (translateBar.getChildAt(0) as? ImageView)?.setColorFilter(pal.textPrimary)
            (translateBar.getChildAt(1) as? TextView)?.apply {
                setTextColor(pal.textPrimary)
                text = "Перевод · ${lang.uppercase(java.util.Locale.ROOT)}"
            }
            (translateBar.getChildAt(2) as? TextView)?.setTextColor(pal.accent)
            (translateBar.getChildAt(3) as? TextView)?.setTextColor(pal.textMuted)
        }
        if (changed) {
            translateBar.animate().cancel()
            if (show) {
                translateBar.alpha = 0f
                translateBar.translationY = dp(6).toFloat()
                translateBar.animate().alpha(1f).translationY(0f)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .setDuration(160L).start()
            }
            applyChromeInsets()
        }
    }

    private fun showPageMenu() {
        val menu = sheet("Страница")
        val webUrl = currentWebUrl()
        val origin = org.quell.browser.passwords.Vault.exactOrigin(webUrl)
        if (origin != null && vault.canOfferLogin(origin)) {
            val fillLabel = if (activeTab?.let { autofillFormOrigins[it.id]?.stage } == "username") {
                "Логин и пароль"
            } else {
                "Заполнить пароль"
            }
            if (origin.startsWith("https://") || isLocalHttpUrl(origin)) {
                menu.row(fillLabel, R.drawable.ic_key, showChevron = false) {
                    launchAutofillForCurrentTab()
                }
            } else {
                menu.row("$fillLabel (HTTP)", R.drawable.ic_key, showChevron = false) {
                    val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Незащищённое соединение")
                        .setMessage("Сайт $origin использует HTTP без шифрования. Всё равно заполнить пароль?")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Заполнить") { d, _ ->
                            d.dismiss()
                            if (currentOrigin() == origin) launchAutofillForCurrentTab()
                        }
                        .create()
                    dlg.window?.decorView?.filterTouchesWhenObscured = true
                    if (activeTab?.isPrivate == true) dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    dlg.show()
                    trackUiDialog(dlg)
                }
            }
        } else if (origin != null && activeTab?.let { autofillFormOrigins[it.id]?.origin == origin } == true) {
            menu.row("Пароли", R.drawable.ic_key) {
                startActivity(Intent(this, org.quell.browser.passwords.PasswordActivity::class.java))
            }
        }
        menu.row(t("Тёмный режим сайтов", "Dark Reader"), R.drawable.ic_palette, darkReaderSummary()) {
            showDarkReaderSheet { showPageMenu() }
        }
        if (activeTab?.isPrivate == false && webUrl != null) {
            val readingId = core.pageState(webUrl).readingId
            if (readingId != null) {
                menu.row("Убрать из списка для чтения", R.drawable.ic_read, showChevron = false) {
                    overlays.removeCurrentPageFromReading(readingId)
                }
            } else {
                menu.row("В список для чтения", R.drawable.ic_read, showChevron = false) {
                    overlays.saveCurrentPage()
                }
            }
        }
        if (webUrl != null) {
            menu.row("Скопировать адрес", R.drawable.ic_copy, showChevron = false) { copyCurrentUrl() }
        }
        menu.row("Найти на странице", R.drawable.ic_search, showChevron = false) { menuAction(8) }
        menu.row("Перевести страницу", R.drawable.ic_translate) {
            closeFindBar()
            overlays.openPanel(QuellOverlays.PanelTab.TRANSLATE)
        }
        val desktop = activeTab?.let { geckoHost.isDesktopMode(it.id) } == true
        menu.row(if (desktop) "Мобильная версия" else "Версия для ПК", R.drawable.ic_globe, showChevron = false) { menuAction(9) }
        menu.row("Поделиться", R.drawable.ic_share, showChevron = false) { menuAction(10) }
        menu.row("Защита сайта", R.drawable.ic_shield) { menuAction(7) }
        menu.show()
    }

    private fun menuAction(action: Int) {
        val tab = activeTab
        val webUrl = currentWebUrl()
        val isDesktop = tab != null && geckoHost.isDesktopMode(tab.id)
        when (action) {
            6 -> {
                if (tab != null && webUrl != null) {
                    val saved = core.toggleBookmark(webUrl, tab.title.ifBlank { displayHost(webUrl) })
                    refreshSpeedDial()
                    Toast.makeText(
                        this,
                        if (saved) "Добавлено в закладки" else "Удалено из закладок",
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(this, "Сначала откройте веб-страницу", Toast.LENGTH_SHORT).show()
                }
            }
            8 -> { openFindBar() }
            9 -> {
                if (tab != null && webUrl != null) {
                    geckoHost.setDesktopMode(tab.id, !isDesktop)
                } else {
                    Toast.makeText(this, "Сначала откройте веб-страницу", Toast.LENGTH_SHORT).show()
                }
            }
            10 -> {
                if (webUrl != null) {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, webUrl)
                    }
                    try {
                        startActivity(Intent.createChooser(send, "Поделиться ссылкой"))
                    } catch (_: android.content.ActivityNotFoundException) {
                        Toast.makeText(this, "Нет приложения для отправки ссылки", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(this, "Сначала откройте веб-страницу", Toast.LENGTH_SHORT).show()
                }
            }
            7 -> { closeFindBar(); overlays.openShieldSheet() }
            2 -> { tab?.let { reloadOrRestoreTab(it) } }
            3 -> {
                tabThumbnails.evictAll()
                val effects = core.onTrimMemory()
                geckoHost.applyEffects(effects) { id -> findTabById(id) }
                Toast.makeText(
                    this,
                    "Активных сессий — ${geckoHost.activeSessionCount()}",
                    Toast.LENGTH_SHORT
                ).show()
            }

        }
    }

    // --- Find in Page Bar ---

    private fun openFindBar() {
        val tab = activeTab ?: return
        if (tab.id in homeTabs || tab.url.isNullOrBlank()) {
            Toast.makeText(this, "Сначала откройте сайт", Toast.LENGTH_SHORT).show()
            return
        }
        if (findBar == null) {
            val pal = palette()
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
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                background = null
                setTextColor(pal.textPrimary)
                setHintTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                        val q = text?.toString().orEmpty()
                        activeTab?.let { t ->
                            if (q.isNotEmpty()) geckoHost.findInPage(t.id, q, backwards = false) { cur, total ->
                                runOnUiThread {
                                    if (!isDestroyedFlag && findBar?.visibility == View.VISIBLE &&
                                        activeTab?.id == t.id && text?.toString() == q) {
                                        findCounter?.text = "$cur/$total"
                                    }
                                }
                            }
                        }
                        true
                    } else false
                }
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
                                        if (!isDestroyedFlag && findBar?.visibility == View.VISIBLE &&
                                            activeTab?.id == t.id && text?.toString() == q) {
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
                contentDescription = "Предыдущее совпадение"
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    val q = inp.text?.toString().orEmpty()
                    activeTab?.let { t ->
                        if (q.isNotEmpty()) geckoHost.findInPage(t.id, q, backwards = true) { cur, total ->
                            runOnUiThread {
                                if (!isDestroyedFlag && findBar?.visibility == View.VISIBLE &&
                                    activeTab?.id == t.id && inp.text?.toString() == q) {
                                    counter.text = "$cur/$total"
                                }
                            }
                        }
                    }
                }
            }
            val next = TextView(this).apply {
                text = "↓"
                contentDescription = "Следующее совпадение"
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    val q = inp.text?.toString().orEmpty()
                    activeTab?.let { t ->
                        if (q.isNotEmpty()) geckoHost.findInPage(t.id, q, backwards = false) { cur, total ->
                            runOnUiThread {
                                if (!isDestroyedFlag && findBar?.visibility == View.VISIBLE &&
                                    activeTab?.id == t.id && inp.text?.toString() == q) {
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
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
                setOnClickListener { closeFindBar() }
            }
            bar.addView(inp)
            bar.addView(counter)
            bar.addView(prev)
            bar.addView(next)
            bar.addView(close)
            val progIdx = rootContainer.indexOfChild(pageProgress)
            rootContainer.addView(
                bar,
                if (progIdx >= 0) progIdx + 1 else -1,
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
            (::appearance.isInitialized && appearance.isVisible()) ||
            (::onboarding.isInitialized && onboarding.isVisible())
        val findCoversTop = findBar?.visibility == View.VISIBLE &&
            themeConfig.barPosition != "bottom"
        when {
            isFullScreen -> {
                resetPageGestures()
                topBar.visibility = View.GONE
                bottomDock.visibility = View.GONE
                pageProgress.visibility = View.GONE
            }
            overlayOpen -> {
                resetPageGestures()
                topBar.visibility = View.INVISIBLE
                bottomDock.visibility = View.INVISIBLE
            }
            findCoversTop -> {
                resetPageGestures()
                topBar.visibility = View.INVISIBLE
                bottomDock.visibility = View.VISIBLE
            }
            else -> {
                topBar.visibility = View.VISIBLE
                bottomDock.visibility = View.VISIBLE
            }
        }
        syncInstallButton()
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
        searchInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        searchInput.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        searchInput.isSaveEnabled = false
        val prefs = core.preferences()
        val engId = if (isPriv) prefs.privateEngine else prefs.engine
        val engLabel = searchEngines[engId] ?: "DuckDuckGo"
        searchInput.hint = "Поиск в $engLabel или адрес"
        syncSearchEngineIcons()
        searchOverlay.visibility = View.VISIBLE
        syncChromeVisibility()
        val currentUrl = activeTab?.takeUnless { it.id in homeTabs }?.url.orEmpty()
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
        searchInput.text?.clear()
        searchOverlay.visibility = View.GONE
        syncChromeVisibility()
    }

    private fun refreshSuggestions(prefix: String) {
        val includeHistory = !(activeTab?.isPrivate == true && privacyConfig.privateHideHistorySuggestions)
        val items = core.querySuggestions(prefix, 8, includeHistory = includeHistory)
        suggestionsList.removeAllViews()
        for (item in items) suggestionsList.addView(buildSuggestionRow(item))
    }

    private fun buildSuggestionRow(item: SuggestionItem): View {
        val pal = palette()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52)
            )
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
            contentDescription = "Подставить в строку ввода"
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
        if (UserScriptSource.isInstallLink(rawInput.trim())) {
            onUserScriptLink(rawInput.trim())
            return
        }
        val result = synchronized(core) {
            core.resolveAndNavigate(tab.id, rawInput).also {
                if (it.kind != "blocked" && !it.url.isNullOrEmpty()) invalidateTabWrites(tab.id)
            }
        }
        if (result.kind == "blocked" || result.url.isNullOrEmpty()) {
            Toast.makeText(
                this,
                "Заблокировано: ${result.reason ?: "недопустимый URL"}",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        homeTabs.remove(tab.id)
        backHomeTabs.remove(tab.id)
        storePages.remove(tab.id)
        tabScrollY.remove(tab.id)
        resetPageGestures()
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
        val totalTabs = siteTabCount()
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

    private fun siteTabCount(): Int {
        val priv = activeTab?.isPrivate == true
        val tabs = core.listTabs(includePrivate = priv, sitesOnly = false)
        val count = if (priv) tabs.count { it.isPrivate } else tabs.count { !it.isPrivate }
        return if (count > 0) count else if (activeTab != null) 1 else 0
    }

    private fun createAndSwitchNewTab(isPrivate: Boolean = false) {
        captureActiveTabThumbnail(force = true)
        closeFindBar()
        resetFullScreenIfNeeded()
        val current = activeTab
        if (current != null && current.isPrivate == isPrivate &&
            current.url.isNullOrBlank() && current.sessionState.isNullOrEmpty()) {
            return
        }
        val (newTab, effects) = core.createTab(isPrivate)
        activeTab = newTab
        geckoHost.applyEffects(effects) { id -> findTabById(id) }
        renderActiveTab(newTab, siteTabCount())
    }

    private fun selectTabById(tabId: Long) {
        if (activeTab?.id != tabId) captureActiveTabThumbnail(force = true)
        closeFindBar()
        resetFullScreenIfNeeded()
        resetPageGestures()
        val (selected, effects) = core.selectTab(tabId)
        if (selected != null) {
            activeTab = selected
            val isHome = selected.id in homeTabs
            if (!isHome && (!selected.url.isNullOrEmpty() || !selected.sessionState.isNullOrEmpty())) {
                ensureGeckoViewAttached()
            }
            val filteredEffects = if (isHome) effects.filterNot { it is EngineEffect.ActivateOrRestore && it.tabId == selected.id } else effects
            geckoHost.applyEffects(filteredEffects) { id -> findTabById(id) }
            renderActiveTab(selected, siteTabCount())
        }
    }

    private fun closeTabById(tabId: Long) {
        val parentOpenerId = openers[tabId]
        openers.remove(tabId)
        openers.values.removeAll { it == tabId }
        popupChildTabs.remove(tabId)
        backHomeTabs.remove(tabId)
        val wasActive = activeTab?.id == tabId
        val closedWasPrivate = tabId < 0L
        if (wasActive) {
            closeFindBar()
            resetFullScreenIfNeeded()
        }
        invalidateTabWrites(tabId)
        tabThumbnails.remove(tabId)
        deleteTabThumbFile(tabId)
        tabTitles.remove(tabId)
        tabUrls.remove(tabId)
        tabAudioPlaying.remove(tabId)
        tabProgress.remove(tabId)
        homeTabs.remove(tabId)
        storePages.remove(tabId)
        replacedStoreKeys.remove(tabId)
        translatedTabs.remove(tabId)
        dismissedTranslateBar.remove(tabId)
        autofillFormOrigins.remove(tabId)
        dismissedAutofill.remove(tabId)
        tabScrollY.remove(tabId)
        lastRecoveryMs.remove(tabId)
        geckoHost.removeDesktopMode(tabId)
        val (closedNextActive, closedEffects) = core.closeTab(tabId)
        // Chrome / Firefox / Vivaldi standard: closing a child tab returns to its opener if still open in the same group.
        val openerCandidate = if (wasActive && parentOpenerId != null && parentOpenerId != tabId) {
            core.listTabs(true).firstOrNull { it.id == parentOpenerId && it.isPrivate == closedWasPrivate }
        } else null
        val (nextActive, effects) = if (openerCandidate != null && closedNextActive?.id != openerCandidate.id) {
            val (sel, selEffects) = core.selectTab(openerCandidate.id)
            (sel ?: closedNextActive) to (closedEffects.filter { it is EngineEffect.EvictAndClose } + selEffects)
        } else {
            closedNextActive to closedEffects
        }
        if (tabId < 0L && core.listTabs(true).none { it.isPrivate }) {
            privateShieldWhitelist = emptySet()
            val fresh = core.getShieldState(null)
            shieldWhitelist = parseWhitelist(fresh.exportJson)
            geckoHost.updateShieldConfig(fresh.exportJson)
        }
        if (wasActive) {
            if (nextActive != null) {
                activeTab = nextActive
                val isHome = nextActive.id in homeTabs
                if (!isHome && (!nextActive.url.isNullOrEmpty() || !nextActive.sessionState.isNullOrEmpty())) {
                    ensureGeckoViewAttached()
                }
                val filteredEffects = if (isHome) effects.filterNot { it is EngineEffect.ActivateOrRestore && it.tabId == nextActive.id } else effects
                geckoHost.applyEffects(filteredEffects) { id -> findTabById(id) }
                renderActiveTab(nextActive, siteTabCount())
            }
        } else {
            // Only evict the closed background tab; keep the foreground tab and FLAG_SECURE intact!
            geckoHost.applyEffects(effects.filter { it is EngineEffect.EvictAndClose }) { id -> findTabById(id) }
            tabCountBadge.text = siteTabCount().toString()
            activeTab?.let { updateNavButtons(geckoHost.canGoBack(it.id), geckoHost.canGoForward(it.id)) }
        }
        if (tabsOverlay?.visibility == View.VISIBLE) refreshTabsOverlayList()
    }

    private fun renderActiveTab(tab: TabRecord, tabCount: Int) {
        val pal = palette()
        if (renderedTab != tab.id || tab.id in homeTabs) cancelFill()
        if (renderedTab != tab.id) resetPageGestures()
        renderedTab = tab.id
        val isBlankNewTab = tab.id in homeTabs || (tab.url.isNullOrEmpty() && tab.sessionState.isNullOrEmpty())
        geckoHost.setHomeVisible(tab.id, isBlankNewTab)
        syncCenterAction(isBlankNewTab)
        syncInstallButton()
        geckoContainer.visibility = if (isBlankNewTab) View.GONE else View.VISIBLE
        defaultLogoGroup.visibility = if (isBlankNewTab) View.VISIBLE else View.GONE
        if (!isBlankNewTab) {
            wallpaperImage.visibility = View.GONE
            wallpaperScrim.visibility = View.GONE
        } else {
            val wpPath = themeConfig.wallpaperPath
            val expectsImg = wpPath == "builtin:abbey" || (!wpPath.isNullOrBlank() && wpPath != "builtin:logo")
            if (expectsImg && wallpaperImage.drawable == null) {
                applyThemeVisuals()
            } else {
                wallpaperImage.visibility = if (expectsImg) View.VISIBLE else View.GONE
                wallpaperScrim.visibility = View.VISIBLE
            }
        }
        privateBadge.visibility = if (tab.isPrivate) View.VISIBLE else View.GONE

        // FLAG_SECURE blocks screenshots & Recents previews while active tab is private
        // OR while viewing the Приватные tab category in TabsOverlay.
        syncWindowSecurityFlag()

        if (isBlankNewTab) {
            resetPageGestures()
            urlDisplay.text = if (tab.isPrivate) t("Приватная вкладка", "Private tab") else t("Поиск или адрес", "Search or enter URL")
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

        tabCountBadge.text = tabCount.toString()
        syncSearchEngineIcons()
        updateNavButtons(geckoHost.canGoBack(tab.id), geckoHost.canGoForward(tab.id))
    }

    private fun syncCenterAction(home: Boolean) {
        navSearch.setImageResource(if (home) R.drawable.ic_search else R.drawable.ic_home)
        navSearch.contentDescription = if (home) "Поиск" else "На главную"
    }

    private fun updateNavButtons(canBack: Boolean, canForward: Boolean) {
        val tab = activeTab
        val home = tab != null && tab.id in homeTabs
        val canLeaveBack = home && tab != null && tab.id !in backHomeTabs
        val canStepBack = !home && tab != null && (canBack || tab.id in openers || !tab.url.isNullOrBlank())
        navBack.alpha = if (canLeaveBack || canStepBack) 1.0f else 0.34f
        navForward.alpha = if (!home && canForward) 1.0f else 0.34f
    }

    // --- Tabs Switcher (Обычные / Приватные / Закрытые; List / Cards 2x2 with RGB_565 thumbnails) ---

    private fun captureActiveTabThumbnail(force: Boolean = false, refreshOverlayWhenReady: Boolean = false) {
        if (isDestroyedFlag || !::geckoHost.isInitialized) return
        val tab = activeTab ?: return
        if (tab.isPrivate || tab.id in homeTabs || geckoContainer.visibility != View.VISIBLE || tab.url.isNullOrBlank()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && lastThumbCaptureTabId == tab.id && now - lastThumbCaptureMs < 1800L) return
        lastThumbCaptureTabId = tab.id
        lastThumbCaptureMs = now
        val tabId = tab.id
        geckoHost.captureActiveTabPixels(tabId) { raw ->
            if (raw == null || raw.isRecycled) return@captureActiveTabPixels
            bgExecutor.execute {
                val thumb = try {
                    val srcW = raw.width
                    val srcH = raw.height
                    if (srcW <= 0 || srcH <= 0) {
                        null
                    } else {
                        val targetW = 240.coerceAtMost(srcW)
                        val cropH = (srcW * 0.85f).toInt().coerceIn(1, srcH)
                        val targetH = ((cropH.toFloat() / srcW) * targetW).toInt().coerceIn(80, 240)
                        val out = android.graphics.Bitmap.createBitmap(
                            targetW,
                            targetH,
                            android.graphics.Bitmap.Config.RGB_565
                        )
                        val canvas = android.graphics.Canvas(out)
                        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
                        val srcRect = android.graphics.Rect(0, 0, srcW, cropH)
                        val dstRect = android.graphics.Rect(0, 0, targetW, targetH)
                        canvas.drawBitmap(raw, srcRect, dstRect, paint)
                        out
                    }
                } catch (_: Throwable) {
                    null
                } finally {
                    try { raw.recycle() } catch (_: Exception) {}
                }
                if (thumb != null) {
                    // Persist compressed thumbnail to cacheDir for normal tabs so previews survive restarts!
                    if (tabId > 0L) {
                        runCatching {
                            val dir = thumbCacheDir()
                            if (!dir.exists()) dir.mkdirs()
                            val tmp = File(dir, "tab_$tabId.tmp")
                            java.io.FileOutputStream(tmp).use { fos ->
                                thumb.compress(android.graphics.Bitmap.CompressFormat.JPEG, 76, fos)
                            }
                            val dst = thumbFile(tabId)
                            if (!tmp.renameTo(dst)) {
                                tmp.copyTo(dst, overwrite = true)
                                tmp.delete()
                            }
                        }
                    }
                    runOnUiThread {
                        if (isDestroyedFlag || !core.isOpen() ||
                            (tabUrls[tabId].isNullOrBlank() && findTabById(tabId)?.url.isNullOrBlank())
                        ) {
                            try { thumb.recycle() } catch (_: Exception) {}
                            return@runOnUiThread
                        }
                        tabThumbnails.put(tabId, thumb)
                        if (refreshOverlayWhenReady && tabsOverlay?.visibility == View.VISIBLE) {
                            refreshTabsOverlayList()
                        }
                    }
                }
            }
        }
    }

    private fun openTabsOverlay() {
        closeFindBar()
        captureActiveTabThumbnail(force = true, refreshOverlayWhenReady = true)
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
                            closeTabsOverlay()
                            activeTab = restored
                            ensureGeckoViewAttached()
                            geckoHost.applyEffects(effects) { id -> findTabById(id) }
                            renderActiveTab(restored, siteTabCount())
                        } else {
                            refreshTabsOverlayList()
                        }
                    }
                }
            }
        }
        val closeBtn = TextView(this).apply {
            text = "×"
            contentDescription = "Закрыть вкладки"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { closeTabsOverlay() }
        }
        header.addView(title)
        tabsLayoutButton = ImageView(this).apply {
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener {
                val next = if (themeConfig.tabsView == "grid") "list" else "grid"
                applyAndPersistTheme(themeConfig.copy(tabsView = next))
                refreshTabsOverlayList()
            }
        }
        header.addView(tabsLayoutButton, dp(46), dp(46))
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
        val pal = palette()
        tabsOverlay?.setBackgroundColor(pal.sheetFill)
        tabsTitleView?.setTextColor(pal.textPrimary)
        tabsLayoutButton?.apply {
            val grid = themeConfig.tabsView == "grid"
            visibility = if (tabsCategory == TabsCategory.CLOSED) View.GONE else View.VISIBLE
            contentDescription = if (grid) "Показать списком" else "Показать сеткой"
            setImageResource(if (grid) R.drawable.ic_list else R.drawable.ic_grid)
            setColorFilter(pal.textPrimary)
        }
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
        val allOpen = core.listTabs(includePrivate = true, sitesOnly = false)
        val normalCount = allOpen.count { !it.isPrivate }
        val privateCount = allOpen.count { it.isPrivate }
        val closedCount = core.listClosedTabs().size
        tabsCatBtns[TabsCategory.NORMAL]?.text = "${t("Обычные", "Normal")} ($normalCount)"
        tabsCatBtns[TabsCategory.PRIVATE]?.text = "${t("Приватные", "Private")} ($privateCount)"
        tabsCatBtns[TabsCategory.CLOSED]?.text = "${t("Закрытые", "Closed")} ($closedCount)"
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
                val tabs = allOpen.filter { !it.isPrivate }.map { t ->
                    t.copy(
                        url = tabUrls[t.id] ?: t.url,
                        title = tabTitles[t.id]?.takeIf { it.isNotBlank() } ?: t.title
                    )
                }
                if (tabs.size > 1) {
                    val closeAllBtn = TextView(this).apply {
                        text = t("Закрыть все вкладки (${tabs.size})", "Close all tabs (${tabs.size})")
                        gravity = Gravity.CENTER
                        setTextColor(pal.textMuted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setPadding(dp(14), dp(9), dp(14), dp(9))
                        background = GradientDrawable().apply {
                            setColor(pal.cardFill)
                            cornerRadius = dp(14).toFloat()
                            setStroke(dp(1), pal.dividerStrong)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(10) }
                        setOnClickListener {
                            val dlg = AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle(t("Закрыть все обычные вкладки?", "Close all normal tabs?"))
                                .setMessage(t("Они сохранятся в разделе «Закрытые».", "They will remain available under Closed tabs."))
                                .setPositiveButton(t("Закрыть все", "Close all")) { _, _ ->
                                    for (tb in tabs) {
                                        closeTabById(tb.id)
                                    }
                                    refreshTabsOverlayList()
                                }
                                .setNegativeButton(t("Отмена", "Cancel"), null)
                                .create()
                            trackUiDialog(dlg)
                            dlg.show()
                        }
                    }
                    list.addView(closeAllBtn)
                }
                if (tabs.isEmpty()) {
                    list.addView(TextView(this).apply {
                        text = t("Нет открытых вкладок", "No open tabs")
                        setTextColor(pal.textMuted)
                        textSize = 14f
                        gravity = Gravity.CENTER
                        setPadding(dp(20), dp(36), dp(20), dp(36))
                    })
                } else renderTabsCollection(pal, list, tabs)
            }
            TabsCategory.PRIVATE -> {
                val privTabs = core.listTabs(includePrivate = true, sitesOnly = false)
                    .filter { it.isPrivate }
                    .map { t ->
                        t.copy(
                            url = tabUrls[t.id] ?: t.url,
                            title = tabTitles[t.id]?.takeIf { it.isNotBlank() } ?: t.title
                        )
                    }
                if (privTabs.isNotEmpty() || core.listTabs(true).any { it.isPrivate }) {
                    val wipeBtn = TextView(this).apply {
                        text = "Закрыть все приватные"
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
                            tabWrites.keys.filter { it < 0L }.forEach(::invalidateTabWrites)
                            tabUrls.keys.removeAll { it < 0L }
                            tabTitles.keys.removeAll { it < 0L }
                            tabAudioPlaying.keys.removeAll { it < 0L }
                            tabProgress.keys.removeAll { it < 0L }
                            tabScrollY.keys.removeAll { it < 0L }
                            openers.keys.removeAll { it < 0L }
                            popupChildTabs.removeAll { it < 0L }
                            homeTabs.removeAll { it < 0L }
                            backHomeTabs.removeAll { it < 0L }
                            translatedTabs.keys.removeAll { it < 0L }
                            dismissedTranslateBar.removeAll { it < 0L }
                            storePages.keys.removeAll { it < 0L }
                            replacedStoreKeys.keys.removeAll { it < 0L }
                            autofillFormOrigins.keys.removeAll { it < 0L }
                            dismissedAutofill.keys.removeAll { it < 0L }
                            lastRecoveryMs.keys.removeAll { it < 0L }
                            privateShieldWhitelist = emptySet()
                            val freshShield = core.getShieldState(null)
                            shieldWhitelist = parseWhitelist(freshShield.exportJson)
                            geckoHost.updateShieldConfig(freshShield.exportJson)
                            geckoHost.clearPrivateDesktopModes()
                            val filteredEffects = if (next != null && next.id in homeTabs) {
                                effects.filterNot { it is EngineEffect.ActivateOrRestore && it.tabId == next.id }
                            } else effects
                            geckoHost.applyEffects(filteredEffects) { id -> findTabById(id) }
                            if (next != null) {
                                activeTab = next
                                if (!next.url.isNullOrEmpty() || !next.sessionState.isNullOrEmpty()) {
                                    ensureGeckoViewAttached()
                                }
                                renderActiveTab(next, siteTabCount())
                            }
                            refreshTabsOverlayList()
                        }
                    }
                    list.addView(wipeBtn)
                }
                if (privTabs.isEmpty()) {
                    list.addView(TextView(this).apply {
                        text = "Нет открытых сайтов в приватном режиме"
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
                                    homeTabs.remove(restored.id)
                                    backHomeTabs.remove(restored.id)
                                    activeTab = restored
                                    ensureGeckoViewAttached()
                                    geckoHost.applyEffects(effects) { id -> findTabById(id) }
                                    renderActiveTab(restored, siteTabCount())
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
            else -> "выгружена"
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
                homeTabs.remove(tab.id)
                backHomeTabs.remove(tab.id)
                selectTabById(tab.id)
            }

            val thumb = if (tab.isPrivate) null else tabThumbnails.get(tab.id)?.takeUnless { it.isRecycled }
            if (!tab.isPrivate && thumb == null && !tab.url.isNullOrBlank()) {
                loadTabThumbFromDiskAsync(tab.id)
            }
            val tile: View = when {
                tab.isPrivate -> ImageView(context).apply {
                    setImageResource(R.drawable.ic_private)
                    setColorFilter(pal.textMuted)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val inset = dp(if (isGrid) 24 else 10)
                    setPadding(inset, inset, inset, inset)
                }
                thumb != null -> ImageView(context).apply {
                    setImageBitmap(thumb)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    clipToOutline = true
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(v: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, v.width, v.height, dp(12).toFloat())
                        }
                    }
                }
                tab.url.isNullOrBlank() -> ImageView(context).apply {
                    setImageResource(R.drawable.ic_quell_mark)
                    setColorFilter(pal.textMuted)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    val inset = dp(if (isGrid) 28 else 10)
                    setPadding(inset, inset, inset, inset)
                }
                else -> TextView(context).apply {
                    text = displayHost(tab.url.orEmpty()).take(1).uppercase()
                    textSize = if (isGrid) 31f else 17f
                    gravity = Gravity.CENTER
                    setTextColor(pal.textPrimary)
                }
            }
            tile.background = GradientDrawable().apply {
                setColor(pal.sheetBase)
                cornerRadius = dp(12).toFloat()
            }
            addView(tile, LinearLayout.LayoutParams(if (isGrid) -1 else dp(44), dp(if (isGrid) 110 else 44)).apply {
                if (isGrid) bottomMargin = dp(8) else marginEnd = dp(10)
            })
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
                text = titleText
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isGrid) 13.5f else 14.5f)
                maxLines = if (isGrid) 2 else 1
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(context).apply {
                text = when {
                    tab.isPrivate -> "Приватная вкладка"
                    else -> displayHost(tab.url.orEmpty()) + " · " + statusLabel
                }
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
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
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
            if (activeTab?.id == tabId && selectedForm != null &&
                org.quell.browser.passwords.Vault.exactOrigin(url) != selectedForm?.origin) cancelFill()
            val prevKey = storePages.remove(tabId)?.key
            val newPage = StorePage.parse(url)
            if (newPage != null) {
                storePages[tabId] = newPage
                if (prevKey != newPage.key) replacedStoreKeys.remove(tabId)
            } else {
                replacedStoreKeys.remove(tabId)
            }
            val isWeb = url.startsWith("http://", ignoreCase = true) ||
                url.startsWith("https://", ignoreCase = true)
            if (!isWeb) {
                // Ignore GeckoView's initial transient "about:blank" callback when we already have a real web URL
                if (url.equals("about:blank", ignoreCase = true)) {
                    val existing = tabUrls[tabId]
                    if (!existing.isNullOrEmpty() &&
                        (existing.startsWith("http://", ignoreCase = true) || existing.startsWith("https://", ignoreCase = true))
                    ) {
                        return@runOnUiThread
                    }
                }
                val isExtPage = url.startsWith("moz-extension://", ignoreCase = true)
                autofillFormOrigins.remove(tabId)
                translatedTabs.remove(tabId)
                dismissedTranslateBar.remove(tabId)
                if (isExtPage) {
                    tabUrls[tabId] = url
                } else {
                    tabUrls.remove(tabId)
                }
                tabTitles.remove(tabId)
                if (activeTab?.id == tabId) {
                    activeTab = activeTab?.copy(url = url, title = "")
                    syncInstallButton()
                    if (tabId in homeTabs) return@runOnUiThread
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
                        wallpaperImage.visibility = View.GONE
                        wallpaperScrim.visibility = View.GONE
                    }
                }
                return@runOnUiThread
            }
            val prevUrl = tabUrls[tabId]
            if (org.quell.browser.passwords.Vault.exactOrigin(prevUrl) != org.quell.browser.passwords.Vault.exactOrigin(url)) {
                autofillFormOrigins.remove(tabId)
            }
            val titleForUrl = if (prevUrl == url) {
                tabTitles[tabId].orEmpty()
            } else {
                tabTitles.remove(tabId)
                // Keep existing thumbnail visible until the newly loaded page captures a fresh one
                // so SPA / redirect navigations never flash blank letter cards.
                translatedTabs.remove(tabId)
                dismissedTranslateBar.remove(tabId)
                ""
            }
            tabUrls[tabId] = url
            enqueueTabWrite(tabId) {
                core.recordNavigation(tabId, url, titleForUrl)
                if (prevUrl != url) runOnUiThread refresh@{
                    if (isDestroyedFlag || !core.isOpen() || tabUrls[tabId] != url) return@refresh
                    tabCountBadge.text = siteTabCount().toString()
                    if (tabsOverlay?.visibility == View.VISIBLE) refreshTabsOverlayList()
                }
            }
            if (activeTab?.id == tabId) {
                activeTab = activeTab?.copy(url = url, title = titleForUrl)
                syncInstallButton()
                if (tabId in homeTabs) return@runOnUiThread
                syncCenterAction(false)
                urlDisplay.text = displayHost(url)
                urlDisplay.setTextColor(palette().textPrimary)
                geckoContainer.visibility = View.VISIBLE
                defaultLogoGroup.visibility = View.GONE
                wallpaperImage.visibility = View.GONE
                wallpaperScrim.visibility = View.GONE
            }
        }
    }

    override fun onTitleChange(tabId: Long, title: String) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            tabTitles[tabId] = title
            val knownUrl = tabUrls[tabId] ?: if (activeTab?.id == tabId) activeTab?.url else null
            if (!knownUrl.isNullOrEmpty() && !knownUrl.startsWith("moz-extension:", true)) {
                enqueueTabWrite(tabId) { core.recordNavigation(tabId, knownUrl, title) }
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
            if (progress in 80..99 && activeTab?.id == tabId && tabId !in homeTabs && tabThumbnails.get(tabId) == null) {
                captureActiveTabThumbnail(force = false)
            }
            if (progress >= 100 && activeTab?.id == tabId && tabId !in homeTabs) {
                geckoHost.scanAutofill()
                syncInstallButton(pushState = false)
                geckoContainer.postDelayed({
                    if (!isDestroyedFlag && activeTab?.id == tabId && tabId !in homeTabs) {
                        captureActiveTabThumbnail(force = true)
                    }
                }, 450L)
            }
            if (progress >= 100 && refreshingTab == tabId) {
                if (activeTab?.isPrivate == false) android.util.Log.i("QuellDiag", "refresh: page stopped")
                finishRefresh()
            }
            if (activeTab?.id != tabId || tabId in homeTabs) return@runOnUiThread
            if (progress in 1..99 && !isFullScreen && tabId !in homeTabs) {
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
            if (!isDestroyedFlag) enqueueTabWrite(tabId) { core.saveTabState(tabId, serializedState, scrollY) }
        }
    }

    override fun onOpenNewTabRequest(url: String, isPrivate: Boolean): Long {
        if (isDestroyedFlag || !core.isOpen()) return 0L
        val (newTab, effects) = core.createTab(isPrivate, isPopup = true, initialUrl = url)
        rememberOpener(newTab)
        popupChildTabs.add(newTab.id)
        val createdTab = newTab.copy(url = url)
        activeTab = createdTab
        tabUrls[newTab.id] = url
        geckoHost.applyEffects(effects, skipActivateTabId = newTab.id) { id -> findTabById(id) }
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            closeFindBar()
            closeTabsOverlay()
            overlays.closeAll()
            appearance.close()
            closeSearchOverlay()
            resetFullScreenIfNeeded()
            ensureGeckoViewAttached()
            renderActiveTab(createdTab, siteTabCount())
        }
        return newTab.id
    }

    override fun onFullScreen(tabId: Long, fullScreen: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag) return@runOnUiThread
            if (activeTab?.id != tabId || tabId in homeTabs) return@runOnUiThread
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

    override fun onClosePopupTabRequest(tabId: Long) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            // A login popup must return to the tab that opened it, even when
            // another, more recently created tab is next in SQLite order.
            if (activeTab?.id == tabId) returnToOpener()
            closeTabById(tabId)
        }
    }

    override fun onExternalScheme(uri: String, isPrivate: Boolean): Boolean {
        val parsed = try { Uri.parse(uri) } catch (_: Exception) { return false }
        val scheme = parsed.scheme?.lowercase() ?: return false
        if (scheme !in setOf("mailto", "tel", "sms", "market", "geo", "intent")) return false
        var intentFallbackUrl: String? = null
        val targetIntent = if (scheme == "intent") {
            try {
                val rawIntent = Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
                val act = rawIntent.action
                if (act != null && act != Intent.ACTION_VIEW) return false
                intentFallbackUrl = rawIntent.getStringExtra("browser_fallback_url")
                val pkg = rawIntent.`package`
                val s = rawIntent.scheme?.lowercase()
                val blockedSchemes = setOf(
                    "file", "content", "javascript", "data", "blob", "about", "intent",
                    "android-app", "moz-extension", "view-source", "filesystem", "resource", "chrome"
                )
                if (s.isNullOrEmpty() || s in blockedSchemes || pkg == packageName) return false
                if ((s == "http" || s == "https") && pkg.isNullOrBlank()) return false
                Intent(Intent.ACTION_VIEW, rawIntent.data).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    if (!pkg.isNullOrBlank()) setPackage(pkg)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            } catch (_: Exception) {
                return false
            }
        } else {
            Intent(Intent.ACTION_VIEW, parsed).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val launch = {
            try {
                startActivity(targetIntent)
            } catch (_: Exception) {
                val fallbackUri = intentFallbackUrl?.trim()?.let { runCatching { Uri.parse(it) }.getOrNull() }
                val fbScheme = fallbackUri?.scheme?.lowercase()
                if (fallbackUri != null &&
                    (fbScheme == "https" || fbScheme == "http") &&
                    !fallbackUri.host.isNullOrBlank() &&
                    fallbackUri.userInfo == null
                ) {
                    runOnUiThread {
                        if (!isDestroyedFlag && core.isOpen()) {
                            activeTab?.let { tab ->
                                ensureGeckoViewAttached()
                                geckoHost.loadUrl(tab.id, tab.isPrivate, fallbackUri.toString())
                            }
                        }
                    }
                } else {
                    runOnUiThread {
                        if (!isDestroyedFlag) {
                            Toast.makeText(this, "Нет приложения для $scheme:", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        if (isPrivate || activeTab?.isPrivate == true || scheme == "intent") {
            runOnUiThread {
                if (isDestroyedFlag) return@runOnUiThread
                val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Открыть внешнее приложение?")
                    .setMessage("Страница хочет открыть ссылку ($scheme:).")
                    .setPositiveButton("Открыть") { _, _ -> launch() }
                    .setNegativeButton("Отмена", null)
                    .create()
                dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                dlg.show()
                trackUiDialog(dlg)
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
        // Once quell_shield webRequest is connected, it already blocks sub_frame requests without JNI churn.
        if (::geckoHost.isInitialized && geckoHost.isShieldConfigLoaded()) return false
        val pageUrl = triggerUri?.takeIf { it.isNotBlank() } ?: tabUrls[tabId]
        val (blocked, total) = core.checkAdblock(url, pageUrl, isPrivate = tabId < 0L)
        if (blocked && tabId > 0L) {
            shieldTotalBlocked = total
            shieldDirty = true
            android.util.Log.i("QuellDiag", "shield +1 (subframe) total=$shieldTotalBlocked")
        }
        return blocked
    }

    override fun shouldBlockNavigation(tabId: Long, url: String, triggerUri: String?, isPopup: Boolean): Boolean {
        if (isDestroyedFlag || !core.isOpen()) return false
        val effectiveTrigger = triggerUri?.takeIf { it.isNotBlank() }
            ?: if (isPopup) {
                openers[tabId]?.let { tabUrls[it] } ?: tabUrls[tabId]
            } else {
                null
            }
        if (effectiveTrigger.isNullOrBlank()) return false
        val (blocked, total) = core.checkNavigation(
            url = url,
            triggerUrl = effectiveTrigger,
            isPopup = isPopup,
            isPrivate = tabId < 0L
        )
        if (blocked && tabId > 0L) {
            shieldTotalBlocked = total
            shieldDirty = true
            android.util.Log.i("QuellDiag", "shield +1 (${if (isPopup) "popup" else "redirect"}) total=$shieldTotalBlocked")
        }
        return blocked
    }

    override fun onShieldBlocked(count: Long, source: String) {
        bgExecutor.execute {
            if (isDestroyedFlag || !core.isOpen()) return@execute
            val total = runCatching { core.recordShieldBlocked(count) }.getOrNull() ?: return@execute
            runOnUiThread {
                if (isDestroyedFlag) return@runOnUiThread
                shieldTotalBlocked = total
                shieldDirty = false
                android.util.Log.i("QuellDiag", "shield +$count ($source) total=$shieldTotalBlocked")
            }
        }
    }

    private fun isOverlayBlockingGestures(): Boolean =
        searchOverlay.visibility == View.VISIBLE ||
            tabsOverlay?.visibility == View.VISIBLE ||
            extPopupOverlay?.visibility == View.VISIBLE ||
            findBar?.visibility == View.VISIBLE ||
            (::onboarding.isInitialized && onboarding.isVisible()) ||
            (::overlays.isInitialized && overlays.isAnyVisible()) ||
            (::appearance.isInitialized && appearance.isVisible())

    // The host has a fixed viewport. Move the full-height surface behind the dock,
    // clipping the actual SurfaceView as well as its parent (which only clips Views).
    private fun configureViewport() {
        val max = if (isFullScreen || themeConfig.barPosition == "bottom") 0 else dp(62)
        if (max != toolbarMaxPx) {
            toolbarSnap?.cancel()
            toolbarMaxPx = max
            geckoView?.setDynamicToolbarMaxHeight(max)
        }
        if (imeInsetPx > 0) {
            toolbarSnap?.cancel()
            applyToolbarOffset(0f)
        } else {
            applyToolbarOffset(topBarOffsetPx)
        }
    }

    private fun applyToolbarOffset(value: Float) {
        val max = toolbarMaxPx
        topBarOffsetPx = value.coerceIn(0f, max.toFloat())
        val hidden = kotlin.math.round(topBarOffsetPx).toInt()
        topBar.translationY = -topBarOffsetPx
        if (hidden == 0) topBar.clipBounds = null
        else {
            toolbarCrop.set(0, statusBarInsetPx + hidden, topBar.width, topBar.height)
            topBar.clipBounds = toolbarCrop
        }
        val shown = if (max == 0) 1f else 1f - topBarOffsetPx / max
        topBar.alpha = 0.65f * shown + 0.35f * shown * shown * (3f - 2f * shown)
        pageProgress.translationY = -minOf(topBarOffsetPx, dp(60).toFloat())
        val gv = geckoView ?: return
        val visible = max - hidden
        gv.translationY = visible.toFloat()
        // Gecko's clipping convention is 0 for shown, -max for fully hidden.
        gv.setVerticalClipping(-hidden)
        val surface = contentSurface
        if (surface != null && surface.height > 0) {
            if (visible == 0) surface.clipBounds = null
            else {
                surfaceCrop.set(0, 0, surface.width, (surface.height - visible).coerceAtLeast(0))
                surface.clipBounds = surfaceCrop
            }
        }
    }

    private fun showToolbarNow() {
        toolbarSnap?.cancel()
        applyToolbarOffset(0f)
    }

    private fun settleToolbar(hide: Boolean) {
        val target = if (hide && themeConfig.autoHideToolbar) toolbarMaxPx.toFloat() else 0f
        if (toolbarSnap?.isRunning == true && snapTarget == target) return
        toolbarSnap?.cancel()
        if (topBarOffsetPx == target) return
        snapTarget = target
        val remaining = kotlin.math.abs(target - topBarOffsetPx) / toolbarMaxPx.coerceAtLeast(1)
        toolbarSnap = ValueAnimator.ofFloat(topBarOffsetPx, target).apply {
            duration = (120 + 100 * remaining).toLong()
            interpolator = android.view.animation.PathInterpolator(0.2f, 0.05f, 0.25f, 1f)
            addUpdateListener { applyToolbarOffset(it.animatedValue as Float) }
            start()
        }
    }

    override fun onScrollChanged(tabId: Long, scrollY: Int) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val previous = tabScrollY.put(tabId, scrollY) ?: scrollY
            if (activeTab?.id != tabId || tabId in homeTabs || isFullScreen) return@runOnUiThread
            if (scrollY > 2) pullTracking = false
            if (!themeConfig.autoHideToolbar || toolbarMaxPx == 0 || isOverlayBlockingGestures()) return@runOnUiThread
            // APZ may deliver the end of a fling after the next DOWN. Keep
            // the viewport stable until Gecko receives UP or CANCEL.
            if (gestureTab != null) return@runOnUiThread
            if ((previous > 0 && scrollY <= 0) || imeInsetPx > 0) {
                settleToolbar(false)
            } else if (previous != scrollY &&
                topBarOffsetPx > 0f && topBarOffsetPx < toolbarMaxPx && toolbarSnap?.isRunning != true) {
                settleToolbar(scrollY > previous)
            }
        }
    }

    private fun refreshTop() = (statusBarInsetPx + toolbarMaxPx).toFloat()

    private fun finishRefresh(immediate: Boolean = false) {
        refreshingTab = null
        rootContainer.removeCallbacks(refreshTimeout)
        refreshSpin?.cancel()
        refreshSpin = null
        val spinner = pullRefreshView ?: return
        spinner.animate().cancel()
        if (immediate) {
            spinner.visibility = View.GONE
            spinner.alpha = 0f
        } else {
            spinner.animate().translationY(refreshTop() - dp(44)).alpha(0f)
                .scaleX(.6f).scaleY(.6f).setDuration(160).withEndAction {
                    if (!pullActive && refreshingTab == null) spinner.visibility = View.GONE
                }.start()
        }
    }

    private fun resetPageGestures() {
        gestureTab = null
        pullTracking = false
        pullActive = false
        pullArmed = false
        draggingToolbar = false
        finishRefresh(immediate = true)
        showToolbarNow()
    }

    private fun startRefresh(tab: TabRecord, spinner: View, icon: ImageView) {
        refreshingTab = tab.id
        if (!tab.isPrivate) android.util.Log.i("QuellDiag", "refresh: pull committed")
        spinner.animate().cancel()
        spinner.animate().translationY(refreshTop() + dp(20)).alpha(1f)
            .scaleX(1f).scaleY(1f).setDuration(130).start()
        refreshSpin = ObjectAnimator.ofFloat(icon, View.ROTATION, icon.rotation, icon.rotation + 360f).apply {
            duration = 720
            repeatCount = ValueAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            start()
        }
        rootContainer.postDelayed(refreshTimeout, 7500L)
        reloadOrRestoreTab(tab)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val spinner = pullRefreshView
        val icon = pullRefreshIcon
        if (spinner == null || icon == null || isDestroyedFlag) return super.dispatchTouchEvent(ev)
        val tab = activeTab
        val slop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val eligible = tab != null && tab.id !in homeTabs && !isFullScreen &&
                    imeInsetPx == 0 && !isOverlayBlockingGestures() && geckoContainer.isShown &&
                    ev.y > geckoContainer.top + toolbarMaxPx - topBarOffsetPx &&
                    ev.y < geckoContainer.bottom && ev.x >= geckoContainer.left && ev.x < geckoContainer.right
                gestureSerial++
                canPullHere = false
                pullDecisionPending = false
                gestureTab = if (eligible) tab.id else null
                if (eligible) toolbarSnap?.cancel()
                draggingToolbar = false
                pullTracking = eligible && refreshingTab == null && (tabScrollY[tab.id] ?: 0) <= 2
                pullActive = false
                pullArmed = false
                pullStartX = ev.x
                pullStartY = ev.y
                lastTouchY = ev.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (gestureTab != null) {
                    val consumed = pullActive
                    gestureTab = null
                    pullTracking = false
                    pullActive = false
                    if (consumed) finishRefresh()
                    settleToolbar(topBarOffsetPx > toolbarMaxPx / 2f)
                    if (consumed) return true
                }
            }
            MotionEvent.ACTION_MOVE -> if (gestureTab != null && gestureTab == tab?.id && ev.pointerCount == 1) {
                val dx = kotlin.math.abs(ev.x - pullStartX)
                val dy = ev.y - pullStartY
                if (!pullActive && !draggingToolbar) {
                    if (dx > slop && dx > kotlin.math.abs(dy)) {
                        gestureTab = null
                        settleToolbar(topBarOffsetPx > toolbarMaxPx / 2f)
                        return super.dispatchTouchEvent(ev)
                    }
                    if (kotlin.math.abs(dy) <= slop) return super.dispatchTouchEvent(ev)
                    // A first MOVE can arrive before APZ resolves DOWN. Keep passing events to
                    // Gecko until its decision arrives instead of cancelling the entire pull.
                    if (pullTracking && pullDecisionPending && dy > 0) return super.dispatchTouchEvent(ev)
                    if (pullTracking && canPullHere && dy > 0 && dx < dy * .6f && (tabScrollY[tab?.id] ?: 0) <= 2) {
                        pullActive = true
                        showToolbarNow()
                        val cancel = MotionEvent.obtain(ev)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        spinner.animate().cancel()
                        spinner.visibility = View.VISIBLE
                    } else {
                        pullTracking = false
                        draggingToolbar = themeConfig.autoHideToolbar && toolbarMaxPx > 0 &&
                            geckoView?.shouldPinOnScreen() != true
                        if (draggingToolbar) {
                            lastTouchY = pullStartY + if (dy > 0f) slop else -slop
                        }
                    }
                }
                if (pullActive) {
                    val trigger = dp(72).toFloat()
                    val distance = (dy * .55f).coerceIn(0f, dp(104).toFloat())
                    val fraction = (distance / trigger).coerceAtMost(1f)
                    val armed = distance >= trigger
                    if (armed && !pullArmed) spinner.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    if (armed != pullArmed || icon.tag != armed) {
                        val pal = palette()
                        icon.setColorFilter(if (armed) pal.accent else pal.textPrimary)
                        icon.tag = armed
                    }
                    pullArmed = armed
                    spinner.translationY = refreshTop() + distance - dp(44)
                    spinner.alpha = fraction
                    spinner.scaleX = .6f + .4f * fraction
                    spinner.scaleY = spinner.scaleX
                    icon.rotation = 260f * distance / trigger
                    return true
                }
                if (draggingToolbar && refreshingTab == null) {
                    toolbarSnap?.cancel()
                    applyToolbarOffset(topBarOffsetPx + lastTouchY - ev.y)
                }
                lastTouchY = ev.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (gestureTab != null) {
                val sameTab = gestureTab == tab?.id
                gestureTab = null
                pullTracking = false
                draggingToolbar = false
                if (pullActive) {
                    val reload = ev.actionMasked == MotionEvent.ACTION_UP && pullArmed && sameTab
                    pullActive = false
                    pullArmed = false
                    if (reload && tab != null) startRefresh(tab, spinner, icon) else finishRefresh()
                    return true
                }
                val handled = super.dispatchTouchEvent(ev)
                if (sameTab && activeTab?.id == tab?.id && !isDestroyedFlag) {
                    settleToolbar(topBarOffsetPx > toolbarMaxPx / 2f)
                }
                return handled
            }
        }
        return super.dispatchTouchEvent(ev)
    }


    override fun isProtectionEnabledForUrl(url: String?, isPrivate: Boolean): Boolean {
        if (!shieldEnabled) return false
        if (url.isNullOrBlank()) return true
        val host = extractCleanHost(url) ?: return true
        val list = if (isPrivate) privateShieldWhitelist else shieldWhitelist
        var cur = host
        while (cur.isNotEmpty()) {
            if (list.contains(cur)) return false
            val dot = cur.indexOf('.')
            if (dot == -1) break
            cur = cur.substring(dot + 1)
        }
        return true
    }

    private fun streamDownloadChecked(
        initialUrl: String,
        filename: String,
        cleanMime: String,
        isPrivate: Boolean
    ) {
        val httpsOnly = privacyConfig.httpsOnly
        val initialIsHttp = initialUrl.startsWith("http://", ignoreCase = true)
        downloadExecutor.execute {
            var current = initialUrl
            var conn: java.net.HttpURLConnection? = null
            var savedOk = false
            var errMsg: String? = null
            try {
                var hops = 0
                while (true) {
                    val u = java.net.URL(current)
                    val proto = u.protocol.lowercase()
                    if (proto != "https" && proto != "http") throw IllegalStateException("Недопустимый протокол")
                    if (u.userInfo != null) throw IllegalStateException("Учётные данные в URL запрещены")
                    if (proto == "http" && !initialIsHttp) {
                        throw IllegalStateException("Понижение HTTPS до HTTP запрещено")
                    }
                    if (proto == "http" && httpsOnly && !isLocalHttpUrl(current)) {
                        throw IllegalStateException("HTTPS-Only: редирект на HTTP заблокирован")
                    }
                    if (proto == "http" && !android.security.NetworkSecurityPolicy.getInstance()
                            .isCleartextTrafficPermitted(u.host.orEmpty())) {
                        throw IllegalStateException("Редирект на незашифрованный HTTP запрещён")
                    }
                    conn = (u.openConnection() as java.net.HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        setRequestProperty("User-Agent", "QuellBrowser/0.5 (Android)")
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")
                            ?: throw IllegalStateException("Пустой редирект загрузки")
                        conn.disconnect()
                        conn = null
                        if (++hops > 8) throw IllegalStateException("Слишком много редиректов")
                        current = java.net.URL(u, loc).toString()
                        continue
                    }
                    if (code !in 200..299) {
                        throw IllegalStateException("Сервер вернул HTTP $code")
                    }
                    val mime = cleanMime.ifBlank { "application/octet-stream" }
                    var written = 0L
                    conn.inputStream.use { inStream ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val values = android.content.ContentValues().apply {
                                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, filename)
                                put(android.provider.MediaStore.Downloads.MIME_TYPE, mime)
                                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                                put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                            }
                            val resolver = contentResolver
                            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                                ?: throw IllegalStateException("Не удалось создать файл в Загрузках")
                            try {
                                resolver.openOutputStream(uri)?.use { out ->
                                    val buf = ByteArray(32 * 1024)
                                    while (true) {
                                        val n = inStream.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                        written += n
                                    }
                                } ?: throw IllegalStateException("Не удалось открыть поток записи")
                                values.clear()
                                values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                                resolver.update(uri, values, null, null)
                            } catch (e: Exception) {
                                resolver.delete(uri, null, null)
                                throw e
                            }
                        } else {
                            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                            if (!dir.exists()) dir.mkdirs()
                            var dest = File(dir, filename)
                            var idx = 1
                            val base = filename.substringBeforeLast('.', filename)
                            val ext = filename.substringAfterLast('.', "").let { if (it.isNotEmpty() && it != filename) ".$it" else "" }
                            while (!dest.createNewFile()) {
                                if (idx > 100) throw java.io.IOException("Не удалось создать файл")
                                val suffix = if (idx == 100) java.util.UUID.randomUUID().toString() else "($idx)"
                                dest = File(dir, "$base $suffix$ext")
                                idx++
                            }
                            try {
                                java.io.FileOutputStream(dest).use { out ->
                                    written = inStream.copyTo(out, 32 * 1024)
                                }
                            } catch (e: Exception) {
                                dest.delete()
                                throw e
                            }
                        }
                    }
                    savedOk = true
                    if (!isPrivate && core.isOpen()) {
                        runOnUiThread {
                            if (!isDestroyedFlag && core.isOpen()) {
                                core.addDownload(initialUrl, filename, cleanMime, written, "completed")
                            }
                        }
                    }
                    break
                }
            } catch (e: Exception) {
                errMsg = e.message ?: "Ошибка загрузки"
            } finally {
                conn?.disconnect()
            }
            runOnUiThread {
                if (isDestroyedFlag) return@runOnUiThread
                Toast.makeText(
                    this,
                    when {
                        savedOk && isPrivate -> "Файл скачан"
                        savedOk -> "Скачано: $filename"
                        isPrivate -> "Не удалось скачать файл"
                        else -> "Ошибка загрузки: ${errMsg ?: "неизвестно"}"
                    },
                    Toast.LENGTH_LONG
                ).show()
            }
        }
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
            if (!isPrivate && UserScriptSource.isInstallLink(url)) {
                onUserScriptLink(url)
                return@runOnUiThread
            }
            val isHttp = url.startsWith("http://", ignoreCase = true)
            if (isHttp && privacyConfig.httpsOnly && !isLocalHttpUrl(url)) {
                Toast.makeText(this, "HTTPS-Only: небезопасная HTTP-загрузка заблокирована", Toast.LENGTH_LONG).show()
                return@runOnUiThread
            }
            if (isHttp && !android.security.NetworkSecurityPolicy.getInstance()
                    .isCleartextTrafficPermitted(Uri.parse(url).host.orEmpty())) {
                Toast.makeText(this, "Для загрузки файла нужен HTTPS", Toast.LENGTH_LONG).show()
                return@runOnUiThread
            }
            val cleanMime = mimeType.substringBefore(';').trim()
            val guessed = URLUtil.guessFileName(url, contentDisposition, cleanMime.ifBlank { null })
            val filename = sanitizeFilename(guessed)
            val schemeLabel = if (isHttp) "http://" else "https://"
            val origin = extractCleanHost(url)?.let { "$schemeLabel$it" } ?: GeckoHost.stripControlsAndBidi(url, 80)
            val httpWarn = if (isHttp) "\nВнимание: незашифрованное HTTP-соединение" else ""
            val privacyNote = if (isPrivate) {
                "\nПриватный режим: в историю и список загрузок Quell не сохраняется."
            } else ""
            val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Скачать файл?")
                .setMessage("$filename\nИсточник: $origin$httpWarn$privacyNote")
                .setPositiveButton("Скачать") { _, _ ->
                    val startDl = {
                        Toast.makeText(
                            this,
                            if (isPrivate) "Загрузка запущена" else "Загрузка: $filename",
                            Toast.LENGTH_SHORT
                        ).show()
                        streamDownloadChecked(url, filename, cleanMime, isPrivate)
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
            trackUiDialog(dlg)
        }
    }

    private fun sanitizeFilename(raw: String): String {
        val cleaned = GeckoHost.stripControlsAndBidi(raw, 120)
            .replace(Regex("[/\\\\:*?\"<>|]"), "_")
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
            var allowed = false
            val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Запрос разрешения")
                .setMessage("Сайт $origin запрашивает доступ к: $permissionLabel.")
                .setPositiveButton("Разрешить") { _, _ -> allowed = true }
                .setNegativeButton("Запретить", null)
                .create()
            if (isPrivate || activeTab?.isPrivate == true) {
                dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            dlg.show()
            trackUiDialog(dlg) { onDecision(allowed) }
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
            refreshInstalledExtensionCache()
            overlays.refreshExtensionsIfVisible()
            syncInstallButton()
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
            rememberOpener(newTab)
            val created = newTab.copy(url = url)
            activeTab = created
            tabUrls[created.id] = url
            ensureGeckoViewAttached()
            geckoHost.applyEffects(effects, skipActivateTabId = created.id) { id -> findTabById(id) }
            geckoHost.loadUrl(created.id, created.isPrivate, url)
            renderActiveTab(created, siteTabCount())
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
            if (permissions.isNotEmpty()) parts.add("Разрешения: ${permissions.joinToString(", ") { GeckoHost.stripControlsAndBidi(it, 60) }}")
            if (origins.isNotEmpty()) parts.add("Доступ к сайтам: ${origins.joinToString(", ") { GeckoHost.stripControlsAndBidi(it, 60) }}")
            if (dataCollection.isNotEmpty() && dataCollection.any { it != "none" }) parts.add("Сбор данных: ${dataCollection.joinToString(", ") { GeckoHost.stripControlsAndBidi(it, 60) }}")
            val safeName = GeckoHost.stripControlsAndBidi(name, 80)
            val msg = if (parts.isEmpty()) "Разрешить установку расширения «$safeName»?" else parts.joinToString("\n\n")
            var allowed = false
            val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Установить «$safeName»?")
                .setMessage(msg)
                .setPositiveButton("Разрешить") { _, _ -> allowed = true }
                .setNegativeButton("Запретить", null)
                .create()
            if (activeTab?.isPrivate == true) {
                dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            dlg.show()
            trackUiDialog(dlg) { onDecision(allowed) }
        }
    }

    override fun onStorePageReady(pageUrl: String, isPrivate: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val tab = activeTab ?: return@runOnUiThread
            if (isPrivate != tab.isPrivate) return@runOnUiThread
            val listing = currentListing() ?: return@runOnUiThread
            if (StorePage.parse(pageUrl)?.key != listing.key) return@runOnUiThread
            pushCurrentStoreState(listing)
        }
    }

    override fun onStoreButtonStatus(replaced: Boolean, pageUrl: String, isPrivate: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val tab = activeTab ?: return@runOnUiThread
            if (isPrivate != tab.isPrivate) return@runOnUiThread
            val listing = currentListing()
            if (listing == null) {
                if (!tab.isPrivate) android.util.Log.i("QuellDiag", "store: drop status listing_null replaced=$replaced")
                return@runOnUiThread
            }
            val parsedKey = StorePage.parse(pageUrl)?.key
            if (parsedKey != listing.key) {
                if (!tab.isPrivate) android.util.Log.i("QuellDiag", "store: drop status key_mismatch replaced=$replaced")
                return@runOnUiThread
            }
            val prev = replacedStoreKeys[tab.id]
            val next = if (replaced) listing.key else null
            if (prev == next) return@runOnUiThread
            if (!tab.isPrivate) android.util.Log.i("QuellDiag", "store: replaced=$replaced")
            if (next != null) {
                replacedStoreKeys[tab.id] = next
            } else {
                replacedStoreKeys.remove(tab.id)
            }
            syncInstallButton(pushState = false)
        }
    }

    override fun onAutofillFormState(origin: String, webTab: Int, docKey: String, stage: String, focused: Boolean, isPrivate: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val tab = activeTab ?: return@runOnUiThread
            if (isPrivate != tab.isPrivate || tab.id in homeTabs || currentOrigin() != origin ||
                webTab < 0 || docKey.length != 32) return@runOnUiThread
            val prior = autofillFormOrigins[tab.id]
            if (stage == "enter") {
                val grant = pendingAutofillGrant ?: return@runOnUiThread
                val view = geckoView ?: return@runOnUiThread
                if (enterRequested || stepAdvanced || !awaitingPassword || grant.tabId != tab.id ||
                    grant.origin != origin || grant.isPrivate != isPrivate || prior != selectedForm ||
                    prior != LoginForm(origin, webTab, docKey, "username") || !view.hasWindowFocus() ||
                    !view.hasFocus() || !view.isShown || isStoreActionBlocked() ||
                    android.os.SystemClock.elapsedRealtime() >= pendingAutofillExpiresAt) {
                    cancelFill()
                    syncAutofillBar()
                    return@runOnUiThread
                }
                // Only the foreground GeckoView receives Enter. Never send a system-wide key.
                enterRequested = true
                val now = android.os.SystemClock.uptimeMillis()
                view.dispatchKeyEvent(
                    KeyEvent(
                        now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, 0,
                        android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                        android.view.InputDevice.SOURCE_KEYBOARD
                    )
                )
                view.dispatchKeyEvent(
                    KeyEvent(
                        now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0, 0,
                        android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                        android.view.InputDevice.SOURCE_KEYBOARD
                    )
                )
                return@runOnUiThread
            }
            if (stage == "cancel" || stage == "advance") {
                val selected = selectedForm ?: return@runOnUiThread
                if (selected.webTab != webTab) return@runOnUiThread
                if (stage == "cancel") {
                    cancelFill()
                    syncAutofillBar()
                } else if (selected.docKey == docKey) {
                    stepAdvanced = true
                    if (awaitingPassword) deliverFill()
                }
                return@runOnUiThread
            }
            val selected = selectedForm
            if (selected != null && selected.webTab == webTab && docKey != selected.docKey) {
                // A failed login, account chooser or another navigation needs fresh consent.
                if (stage == "username" || (secondDocument != null && secondDocument != docKey)) {
                    cancelFill()
                } else secondDocument = docKey
            }
            if (stage == "username" || stage == "password") {
                if (prior?.docKey != docKey || prior.stage != stage || focused) dismissedAutofill.remove(tab.id)
                autofillFormOrigins[tab.id] = LoginForm(origin, webTab, docKey, stage)
            } else {
                autofillFormOrigins.remove(tab.id)
            }
            syncAutofillBar()
            if (pendingAutofillGrant != null) deliverFill()
        }
    }

    override fun onAutofillResult(request: String, status: String, isPrivate: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag || request != fillRequest || activeTab?.isPrivate != isPrivate) return@runOnUiThread
            fillRequest = null
            if (sentStage == "username" && status == "username" && !awaitingPassword) {
                awaitingPassword = true
                deliverFill()
                return@runOnUiThread
            }
            val success = sentStage == "password" && status == "password"
            cancelFill()
            if (success) activeTab?.let { tab -> currentOrigin()?.let { dismissedAutofill[tab.id] = it } }
            syncAutofillBar()
            Toast.makeText(this, if (success) "Пароль подставлен" else "Не удалось заполнить форму", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStoreInstallClick(pageUrl: String, action: String, isPrivate: Boolean) {
        runOnUiThread {
            if (isDestroyedFlag || !core.isOpen()) return@runOnUiThread
            val tab = activeTab ?: return@runOnUiThread
            if (isPrivate != tab.isPrivate) return@runOnUiThread
            val listing = currentListing()
            if (listing == null) {
                if (!tab.isPrivate) android.util.Log.i("QuellDiag", "store: drop click listing_null")
                return@runOnUiThread
            }
            if (StorePage.parse(pageUrl)?.key != listing.key) {
                if (!tab.isPrivate) android.util.Log.i("QuellDiag", "store: drop click key_mismatch")
                return@runOnUiThread
            }
            handleStoreActionClick(tab.id, listing, action)
        }
    }

    override fun onAutofillSaveCandidate(origin: String, username: String, password: String, isPrivate: Boolean) {
        if (isPrivate || password.isEmpty() || password.length > 512) return
        val passCopy = password.toCharArray()
        runOnUiThread {
            if (isDestroyedFlag || isFinishing || !isResumedFlag || activeTab?.isPrivate == true || activeTab?.id in homeTabs) {
                passCopy.fill('\u0000')
                return@runOnUiThread
            }
            val normOrigin = org.quell.browser.passwords.Vault.exactOrigin(origin)
            if (normOrigin == null) {
                passCopy.fill('\u0000')
                return@runOnUiThread
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (lastSavePromptOrigin == normOrigin && now - lastSavePromptMs < 4000L && pendingSavePasswordDialog?.isShowing == true) {
                passCopy.fill('\u0000')
                return@runOnUiThread
            }
            wipePendingSavePrompt()
            lastSavePromptOrigin = normOrigin
            lastSavePromptMs = now
            pendingSavePasswordChars = passCopy

            val pal = palette()
            val hasExisting = vault.hasOrigin(normOrigin)
            val cleanUser = GeckoHost.stripControlsAndBidi(username.trim(), 160)

            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(14), dp(20), dp(6))
            }
            content.addView(TextView(this).apply {
                text = normOrigin
                setTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, 0, 0, dp(10))
            })
            val userEdit = EditText(this).apply {
                hint = t("Логин или e-mail", "Username or email")
                setText(cleanUser)
                isSingleLine = true
                isSaveEnabled = false
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                    InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
                    EditorInfo.IME_FLAG_NO_EXTRACT_UI
                setTextColor(pal.textPrimary)
                setHintTextColor(pal.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(pal.cardFill)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), pal.dividerStrong)
                }
            }
            content.addView(userEdit, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

            val passRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(pal.cardFill)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), pal.dividerStrong)
                }
            }
            var revealed = false
            val passView = TextView(this).apply {
                text = "•".repeat(passCopy.size.coerceIn(6, 16))
                isSaveEnabled = false
                setTextColor(pal.textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            pendingSavePassView = passView
            val toggleBtn = TextView(this).apply {
                text = t("Показать", "Show")
                setTextColor(pal.accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(10), dp(4), dp(2), dp(4))
                setOnClickListener {
                    val cur = pendingSavePasswordChars ?: return@setOnClickListener
                    revealed = !revealed
                    passView.text = if (revealed) String(cur) else "•".repeat(cur.size.coerceIn(6, 16))
                    text = if (revealed) t("Скрыть", "Hide") else t("Показать", "Show")
                }
            }
            passRow.addView(passView)
            passRow.addView(toggleBtn)
            content.addView(passRow)

            val dlg = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(if (hasExisting) t("Сохранить или обновить пароль?", "Save or update password?") else t("Сохранить пароль?", "Save password?"))
                .setView(content)
                .setPositiveButton(t("Сохранить", "Save")) { _, _ ->
                    val secret = pendingSavePasswordChars
                    if (secret != null && secret.isNotEmpty()) {
                        val chosenUser = userEdit.text?.toString().orEmpty().trim()
                        val token = org.quell.browser.passwords.AutofillBridge.beginSave(
                            normOrigin,
                            chosenUser,
                            secret
                        )
                        secret.fill('\u0000')
                        pendingSavePasswordChars = null
                        passView.text = ""
                        val i = Intent(this, org.quell.browser.passwords.AutofillActivity::class.java)
                            .putExtra(org.quell.browser.passwords.PasswordActivity.EXTRA_SAVE_TOKEN, token)
                            .putExtra(org.quell.browser.passwords.AutofillActivity.EXTRA_THEME, themeConfig.theme)
                        try {
                            startActivity(i)
                        } catch (_: Exception) {
                            org.quell.browser.passwords.AutofillBridge.cancelSave(token)
                            Toast.makeText(this, t("Не удалось открыть хранилище паролей", "Could not open password vault"), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton(t("Не сейчас", "Not now"), null)
                .create()
            dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dlg.window?.decorView?.filterTouchesWhenObscured = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                dlg.window?.decorView?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            pendingSavePasswordDialog = dlg
            trackUiDialog(dlg) {
                passView.text = ""
                if (pendingSavePassView === passView) pendingSavePassView = null
                pendingSavePasswordChars?.fill('\u0000')
                pendingSavePasswordChars = null
                if (pendingSavePasswordDialog === dlg) pendingSavePasswordDialog = null
            }
            dlg.show()
        }
    }

    override fun onTranslateBatch(reqId: String, targetLang: String, segments: JSONArray, isPrivate: Boolean) {
        if (isDestroyedFlag || !core.isOpen()) {
            geckoHost.replyTranslateBatch(reqId, JSONArray(), null)
            return
        }
        try {
            translateExecutor.execute {
                val res = try {
                    if (isDestroyedFlag || !core.isOpen()) {
                        org.quell.browser.net.PageTranslator.BatchResult(JSONArray(), null)
                    } else {
                        org.quell.browser.net.PageTranslator.translateSegments(core, targetLang, segments, isPrivate)
                    }
                } catch (_: Exception) {
                    org.quell.browser.net.PageTranslator.BatchResult(JSONArray(), null)
                }
                runOnUiThread {
                    if (!isDestroyedFlag) {
                        geckoHost.replyTranslateBatch(reqId, res.translations, res.detectedLang)
                    }
                }
            }
        } catch (_: Exception) {
            geckoHost.replyTranslateBatch(reqId, JSONArray(), null)
        }
    }

    override fun onTranslateDone(ok: Boolean, count: Int, targetLang: String) {
        runOnUiThread {
            if (isDestroyedFlag) return@runOnUiThread
            val tabId = activeTab?.id
            if (ok && count > 0) {
                if (tabId != null) {
                    translatedTabs[tabId] = targetLang
                    dismissedTranslateBar.remove(tabId)
                }
                syncTranslateBar()
                android.util.Log.i("QuellDiag", "translate: ok count=$count lang=$targetLang")
                Toast.makeText(this, "Страница переведена", Toast.LENGTH_SHORT).show()
            } else if (ok) {
                if (tabId != null) translatedTabs.remove(tabId)
                syncTranslateBar()
                android.util.Log.i("QuellDiag", "translate: ok count=0 lang=$targetLang")
                Toast.makeText(this, "Страница уже на выбранном языке", Toast.LENGTH_SHORT).show()
            } else {
                if (tabId != null) translatedTabs.remove(tabId)
                syncTranslateBar()
                android.util.Log.i("QuellDiag", "translate: failed count=$count lang=$targetLang")
                Toast.makeText(this, "Не удалось перевести страницу", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun parseWhitelist(exportJson: org.json.JSONObject, key: String = "whitelist"): Set<String> {
        val arr = exportJson.optJSONArray(key) ?: return emptySet()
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
