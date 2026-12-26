package org.quell.browser.gecko

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import org.quell.browser.core.EngineEffect
import org.quell.browser.core.TabRecord
import java.io.File

/**
 * Thin GeckoView runtime + session pool controlled exclusively by Rust's memory-governor
 * and adblock-net crates. Lazily instantiates GeckoRuntime on first real navigation so
 * Blank New Tab stays ~50 MB with 1 process.
 */
class GeckoHost(
    context: Context,
    geckoConfigYaml: String,
    initialShieldConfig: JSONObject,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onLocationChange(tabId: Long, url: String)
        fun onTitleChange(tabId: Long, title: String)
        fun onProgressChange(tabId: Long, progress: Int)
        fun onNavigationStateChange(tabId: Long, canGoBack: Boolean, canGoForward: Boolean)
        fun onSessionStateChange(tabId: Long, serializedState: String, scrollY: Double)
        fun onOpenNewTabRequest(url: String, isPrivate: Boolean): Long
        fun onFullScreen(tabId: Long, fullScreen: Boolean)
        fun onContentProcessKilled(tabId: Long)
        fun onExternalScheme(uri: String): Boolean
        fun onAudioStateChanged(tabId: Long, isPlaying: Boolean)
        fun shouldBlockSubframe(tabId: Long, url: String, triggerUri: String?): Boolean
        fun onShieldBlocked(count: Long, source: String)
        fun isProtectionEnabledForUrl(url: String?): Boolean
    }

    private val appContext = context.applicationContext

    private val runtime: GeckoRuntime by lazy {
        obtainRuntime(appContext, geckoConfigYaml)
    }

    init {
        activeCallbacks = callbacks
        latestShieldConfig = initialShieldConfig
        if (sharedRuntime != null) {
            pushShieldConfigToPort(shieldPort, initialShieldConfig)
        }
    }

    fun detachCallbacks() {
        if (activeCallbacks === callbacks) {
            activeCallbacks = null
        }
    }
    private val sessions = HashMap<Long, GeckoSession>()
    private val canGoBackMap = HashMap<Long, Boolean>()
    private val canGoForwardMap = HashMap<Long, Boolean>()
    private val scrollYMap = HashMap<Long, Double>()
    private var geckoView: GeckoView? = null
    private var attachedTabId: Long = -1L

    fun attachView(view: GeckoView) {
        geckoView = view
        if (attachedTabId != -1L) {
            val session = sessions[attachedTabId]
            if (session != null) {
                bindSessionToView(view, session)
            }
        }
    }

    fun detachView() {
        geckoView?.releaseSession()
        geckoView = null
    }

    fun activeSessionCount(): Int = sessions.size

    fun hasLiveSession(tabId: Long): Boolean = sessions.containsKey(tabId)

    fun canGoBack(tabId: Long): Boolean = canGoBackMap[tabId] == true

    fun canGoForward(tabId: Long): Boolean = canGoForwardMap[tabId] == true

    fun updateShieldConfig(config: JSONObject) {
        latestShieldConfig = config
        pushShieldConfigToPort(shieldPort, config)
    }

    fun setTrackingProtection(tabId: Long, enabled: Boolean) {
        sessions[tabId]?.settings?.useTrackingProtection = enabled
    }

    fun persistConfigYaml(geckoConfigYaml: String) {
        File(appContext.filesDir, "geckoview-config.yaml").writeText(geckoConfigYaml)
    }

    fun loadUrl(tabId: Long, isPrivate: Boolean, url: String) {
        val protect = callbacks.isProtectionEnabledForUrl(url)
        val session = getOrCreateSession(tabId, isPrivate, initialTrackingProtection = protect)
        session.settings.useTrackingProtection = protect
        attachedTabId = tabId
        session.setActive(true)
        geckoView?.let { bindSessionToView(it, session) }
        session.loadUri(url)
    }

    fun warmUp() {
        // Trigger lazy GeckoRuntime creation when user opens omnibox so first Enter is instant
        runtime.warmUp()
    }

    fun applyEffects(
        effects: List<EngineEffect>,
        skipActivateTabId: Long = -1L,
        tabLookup: (Long) -> TabRecord?
    ) {
        for (effect in effects) {
            when (effect) {
                is EngineEffect.Deactivate -> {
                    sessions[effect.tabId]?.setActive(false)
                }
                is EngineEffect.EvictAndClose -> {
                    evictSession(effect.tabId)
                }
                is EngineEffect.ActivateOrRestore -> {
                    if (effect.tabId == skipActivateTabId) continue
                    val tab = tabLookup(effect.tabId)
                    activateTab(effect.tabId, tab)
                }
            }
        }
    }

    fun goBack(tabId: Long): Boolean {
        if (canGoBack(tabId)) {
            sessions[tabId]?.goBack()
            return true
        }
        return false
    }

    fun goForward(tabId: Long): Boolean {
        if (canGoForward(tabId)) {
            sessions[tabId]?.goForward()
            return true
        }
        return false
    }

    fun reload(tabId: Long) {
        sessions[tabId]?.reload()
    }

    fun exitFullScreen(tabId: Long) {
        sessions[tabId]?.exitFullScreen()
    }

    fun closeAllSessions() {
        geckoView?.releaseSession()
        for (session in sessions.values) {
            if (session.isOpen) {
                session.close()
            }
        }
        sessions.clear()
        canGoBackMap.clear()
        canGoForwardMap.clear()
        scrollYMap.clear()
        attachedTabId = -1L
    }


    private fun activateTab(tabId: Long, tab: TabRecord?) {
        attachedTabId = tabId
        val existing = sessions[tabId]
        if (existing != null) {
            existing.setActive(true)
            geckoView?.let { bindSessionToView(it, existing) }
            return
        }

        // Blank New Tab: do NOT spawn a GeckoSession/content process until user actually navigates.
        if (tab == null || (tab.url.isNullOrEmpty() && tab.sessionState.isNullOrEmpty())) {
            geckoView?.releaseSession()
            return
        }

        val restored = getOrCreateSession(
            tabId,
            tab.isPrivate,
            initialTrackingProtection = callbacks.isProtectionEnabledForUrl(tab.url)
        )
        restored.setActive(true)
        geckoView?.let { bindSessionToView(it, restored) }

        val savedState = tab.sessionState
        if (!savedState.isNullOrEmpty()) {
            val parsed = GeckoSession.SessionState.fromString(savedState)
            if (parsed != null) {
                restored.restoreState(parsed)
                return
            }
        }
        if (!tab.url.isNullOrEmpty()) {
            restored.loadUri(tab.url)
        }
    }

    private fun evictSession(tabId: Long) {
        val session = sessions.remove(tabId) ?: return
        if (attachedTabId == tabId) {
            geckoView?.releaseSession()
            attachedTabId = -1L
        }
        if (session.isOpen) {
            session.close()
        }
        canGoBackMap.remove(tabId)
        canGoForwardMap.remove(tabId)
        scrollYMap.remove(tabId)
    }

    private fun bindSessionToView(view: GeckoView, session: GeckoSession) {
        if (view.session !== session) {
            if (view.session != null) {
                view.releaseSession()
            }
            view.setSession(session)
        }
    }

    private fun getOrCreateSession(
        tabId: Long,
        isPrivate: Boolean,
        openImmediately: Boolean = true,
        initialTrackingProtection: Boolean = true
    ): GeckoSession {
        sessions[tabId]?.let { return it }

        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(isPrivate)
            .useTrackingProtection(initialTrackingProtection)
            .build()
        val session = GeckoSession(settings)

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                s: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                if (request.hasUserGesture && (uri.startsWith("mailto:") || uri.startsWith("tel:"))) {
                    if (callbacks.onExternalScheme(uri)) {
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                }
                if (uri.startsWith("http://") || uri.startsWith("https://")) {
                    s.settings.useTrackingProtection = callbacks.isProtectionEnabledForUrl(uri)
                }
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }

            override fun onSubframeLoadRequest(
                s: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                if (uri.startsWith("http://") || uri.startsWith("https://")) {
                    if (callbacks.shouldBlockSubframe(tabId, uri, request.triggerUri)) {
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                }
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }

            override fun onLocationChange(
                s: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                if (!url.isNullOrEmpty() && (url.startsWith("http://") || url.startsWith("https://"))) {
                    callbacks.onLocationChange(tabId, url)
                }
            }

            override fun onCanGoBack(s: GeckoSession, canGoBack: Boolean) {
                canGoBackMap[tabId] = canGoBack
                callbacks.onNavigationStateChange(tabId, canGoBack, canGoForward(tabId))
            }

            override fun onCanGoForward(s: GeckoSession, canGoForward: Boolean) {
                canGoForwardMap[tabId] = canGoForward
                callbacks.onNavigationStateChange(tabId, canGoBack(tabId), canGoForward)
            }

            override fun onNewSession(s: GeckoSession, uri: String): GeckoResult<GeckoSession> {
                val newId = callbacks.onOpenNewTabRequest(uri, isPrivate)
                if (newId < 0L) {
                    return GeckoResult.fromValue(null)
                }
                // GeckoView requires onNewSession to return an UNOPENED GeckoSession;
                // GeckoView calls newSession.open(runtime, newSessionId) itself right after.
                val newSession = getOrCreateSession(
                    newId,
                    isPrivate,
                    openImmediately = false,
                    initialTrackingProtection = callbacks.isProtectionEnabledForUrl(uri)
                )
                attachedTabId = newId
                geckoView?.post {
                    if (sessions[newId] === newSession) {
                        newSession.setActive(true)
                        geckoView?.let { bindSessionToView(it, newSession) }
                    }
                }
                return GeckoResult.fromValue(newSession)
            }

            override fun onLoadError(
                s: GeckoSession,
                uri: String?,
                error: WebRequestError
            ): GeckoResult<String> {
                val targetUri = uri.orEmpty()
                val safeUri = escapeHtml(targetUri)
                val retryBlock = if (targetUri.startsWith("http://") || targetUri.startsWith("https://")) {
                    """<a class="btn" href="$safeUri">Повторить</a>"""
                } else {
                    ""
                }
                val html = """
                    <!doctype html>
                    <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                    <style>
                    body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;
                    background:#1a1b1f;color:#eef0f4;font-family:system-ui,-apple-system,sans-serif;padding:24px;box-sizing:border-box;}
                    .card{max-width:420px;width:100%;background:#22242a;border:1px solid rgba(255,255,255,.10);
                    border-radius:18px;padding:22px;}
                    h1{margin:0 0 8px;font-size:18px;font-weight:600;}
                    p{margin:0 0 14px;color:#9397a3;font-size:13px;word-break:break-word;line-height:1.45;}
                    .btn{display:inline-block;background:#ffffff;color:#0c0d10;border:none;border-radius:999px;
                    padding:10px 18px;font-size:14px;font-weight:600;text-decoration:none;}
                    </style></head><body><div class="card">
                    <h1>Не удалось открыть страницу</h1>
                    <p>$safeUri</p>
                    <p>Код ошибки: ${error.code}</p>
                    $retryBlock
                    </div></body></html>
                """.trimIndent()
                return GeckoResult.fromValue("data:text/html;charset=utf-8,${Uri.encode(html)}")
            }
        }

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(s: GeckoSession, title: String?) {
                if (!title.isNullOrEmpty()) {
                    callbacks.onTitleChange(tabId, title)
                }
            }

            override fun onFullScreen(s: GeckoSession, fullScreen: Boolean) {
                callbacks.onFullScreen(tabId, fullScreen)
            }

            override fun onKill(s: GeckoSession) {
                if (sessions[tabId] !== s) return
                if (attachedTabId == tabId) {
                    geckoView?.releaseSession()
                    attachedTabId = -1L
                }
                sessions.remove(tabId)
                canGoBackMap.remove(tabId)
                canGoForwardMap.remove(tabId)
                scrollYMap.remove(tabId)
                callbacks.onAudioStateChanged(tabId, false)
                callbacks.onContentProcessKilled(tabId)
            }

            override fun onCrash(s: GeckoSession) {
                if (sessions[tabId] !== s) return
                if (attachedTabId == tabId) {
                    geckoView?.releaseSession()
                    attachedTabId = -1L
                }
                sessions.remove(tabId)
                canGoBackMap.remove(tabId)
                canGoForwardMap.remove(tabId)
                scrollYMap.remove(tabId)
                callbacks.onAudioStateChanged(tabId, false)
                callbacks.onContentProcessKilled(tabId)
            }
        }

        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onProgressChange(s: GeckoSession, progress: Int) {
                callbacks.onProgressChange(tabId, progress)
            }

            override fun onPageStop(s: GeckoSession, success: Boolean) {
                callbacks.onProgressChange(tabId, 100)
            }

            override fun onSessionStateChange(
                s: GeckoSession,
                sessionState: GeckoSession.SessionState
            ) {
                val serialized = sessionState.toString()
                if (serialized.isNotEmpty()) {
                    callbacks.onSessionStateChange(tabId, serialized, scrollYMap[tabId] ?: 0.0)
                }
            }
        }

        session.scrollDelegate = object : GeckoSession.ScrollDelegate {
            override fun onScrollChanged(s: GeckoSession, scrollX: Int, scrollY: Int) {
                scrollYMap[tabId] = scrollY.toDouble()
            }
        }

        session.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onPlay(s: GeckoSession, mediaSession: MediaSession) {
                callbacks.onAudioStateChanged(tabId, true)
            }

            override fun onPause(s: GeckoSession, mediaSession: MediaSession) {
                callbacks.onAudioStateChanged(tabId, false)
            }

            override fun onStop(s: GeckoSession, mediaSession: MediaSession) {
                callbacks.onAudioStateChanged(tabId, false)
            }

            override fun onDeactivated(s: GeckoSession, mediaSession: MediaSession) {
                callbacks.onAudioStateChanged(tabId, false)
            }
        }

        session.contentBlockingDelegate = object : ContentBlocking.Delegate {
            override fun onContentBlocked(
                s: GeckoSession,
                event: ContentBlocking.BlockEvent
            ) {
                callbacks.onShieldBlocked(1L, "cb")
            }
        }

        if (openImmediately) {
            session.open(runtime)
        }
        sessions[tabId] = session
        return session
    }

    private fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

    companion object {
        @Volatile
        private var sharedRuntime: GeckoRuntime? = null
        @Volatile
        private var shieldInstalled: Boolean = false
        @Volatile
        private var shieldPort: WebExtension.Port? = null
        @Volatile
        private var lastConfigPushedPort: WebExtension.Port? = null
        @Volatile
        private var latestShieldConfig: JSONObject = JSONObject()
        @Volatile
        private var activeCallbacks: Callbacks? = null

        @Synchronized
        private fun obtainRuntime(
            appContext: Context,
            geckoConfigYaml: String
        ): GeckoRuntime {
            sharedRuntime?.let { rt ->
                if (!shieldInstalled) {
                    installBuiltInShield(rt)
                } else {
                    pushShieldConfigToPort(shieldPort, latestShieldConfig)
                }
                return rt
            }

            val configFile = File(appContext.filesDir, "geckoview-config.yaml")
            configFile.writeText(geckoConfigYaml)

            val fissionEnabled = geckoConfigYaml.contains("fission.autostart: true")
            val contentBlocking = ContentBlocking.Settings.Builder()
                .antiTracking(ContentBlocking.AntiTracking.STRICT)
                .enhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.STRICT)
                .strictSocialTrackingProtection(true)
                .cookiePurging(true)
                .queryParameterStrippingEnabled(true)
                .build()

            val settings = GeckoRuntimeSettings.Builder()
                .configFilePath(configFile.absolutePath)
                .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_DARK)
                .contentBlocking(contentBlocking)
                .fissionEnabled(fissionEnabled)
                .lowMemoryDetection(true)
                .extensionsProcessEnabled(false)
                .consoleOutput(false)
                .debugLogging(false)
                .build()
            if (!fissionEnabled) {
                settings.setWebContentIsolationStrategy(GeckoRuntimeSettings.STRATEGY_ISOLATE_NOTHING)
            }

            return GeckoRuntime.create(appContext, settings).also {
                sharedRuntime = it
                installBuiltInShield(it)
            }
        }

        private fun installBuiltInShield(rt: GeckoRuntime) {
            shieldInstalled = true
            rt.webExtensionController
                .ensureBuiltIn("resource://android/assets/extensions/quell_shield/", "quell-shield@quell.browser")
                .accept(
                    { ext ->
                        if (ext == null) {
                            shieldInstalled = false
                            android.util.Log.e("QuellDiag", "ensureBuiltIn returned null extension")
                            return@accept
                        }
                        android.util.Log.i("QuellDiag", "shield installed id=${ext.id} builtIn=${ext.isBuiltIn}")
                        ext.setMessageDelegate(
                            object : WebExtension.MessageDelegate {
                                override fun onConnect(port: WebExtension.Port) {
                                    shieldPort = port
                                    android.util.Log.i("QuellDiag", "shield nativePort connected")
                                    port.setDelegate(object : WebExtension.PortDelegate {
                                        override fun onPortMessage(message: Any, p: WebExtension.Port) {
                                            val obj = message as? JSONObject ?: return
                                            when (obj.optString("type")) {
                                                "ready" -> {
                                                    if (lastConfigPushedPort !== p) {
                                                        pushShieldConfigToPort(p, latestShieldConfig)
                                                    }
                                                }
                                                "debug" -> android.util.Log.i("QuellDiag", "ext: ${obj.optString("msg")}")
                                                "blocked" -> {
                                                    val count = obj.optLong("count", 0L)
                                                    if (count > 0L) {
                                                        activeCallbacks?.onShieldBlocked(count, "ext")
                                                    }
                                                }
                                            }
                                        }

                                        override fun onDisconnect(p: WebExtension.Port) {
                                            if (shieldPort === p) {
                                                shieldPort = null
                                            }
                                            if (lastConfigPushedPort === p) {
                                                lastConfigPushedPort = null
                                            }
                                        }
                                    })
                                    pushShieldConfigToPort(port, latestShieldConfig)
                                }
                            },
                            "quell_shield"
                        )
                    },
                    { err ->
                        shieldInstalled = false
                        android.util.Log.e("QuellDiag", "ensureBuiltIn failed: ${err?.message}", err)
                    }
                )
        }

        private fun pushShieldConfigToPort(port: WebExtension.Port?, config: JSONObject) {
            if (port == null) return
            try {
                val payload = JSONObject().put("type", "config").put("config", config)
                port.postMessage(payload)
                lastConfigPushedPort = port
                android.util.Log.i("QuellDiag", "pushShieldConfig ok chars=${payload.toString().length}")
            } catch (e: Exception) {
                android.util.Log.e("QuellDiag", "pushShieldConfig failed: ${e.message}", e)
            }
        }
    }
}
