package org.quell.browser.gecko

import android.content.Context
import android.net.Uri
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import org.quell.browser.core.EngineEffect
import org.quell.browser.core.TabRecord
import java.io.File

/**
 * Thin GeckoView runtime + session pool controlled exclusively by Rust's memory-governor effects.
 * Holds zero state of its own beyond live GeckoSession handles.
 */
class GeckoHost(
    context: Context,
    geckoConfigYaml: String,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onLocationChange(tabId: Long, url: String)
        fun onTitleChange(tabId: Long, title: String)
        fun onProgressChange(tabId: Long, progress: Int)
        fun onNavigationStateChange(tabId: Long, canGoBack: Boolean, canGoForward: Boolean)
        fun onSessionStateChange(tabId: Long, serializedState: String)
        fun onOpenNewTabRequest(url: String): Long
        fun onFullScreen(tabId: Long, fullScreen: Boolean)
        fun onContentProcessKilled(tabId: Long)
        fun onExternalScheme(uri: String): Boolean
    }

    private val appContext = context.applicationContext
    private val runtime: GeckoRuntime by lazy { obtainRuntime(appContext, geckoConfigYaml) }
    private val sessions = HashMap<Long, GeckoSession>()
    private val canGoBackMap = HashMap<Long, Boolean>()
    private val canGoForwardMap = HashMap<Long, Boolean>()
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

    fun loadUrl(tabId: Long, isPrivate: Boolean, url: String) {
        val session = getOrCreateSession(tabId, isPrivate)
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

    fun setActiveSessionActive(tabId: Long, active: Boolean) {
        sessions[tabId]?.setActive(active)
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

        val restored = getOrCreateSession(tabId, tab.isPrivate)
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
        openImmediately: Boolean = true
    ): GeckoSession {
        sessions[tabId]?.let { return it }

        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(isPrivate)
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
                val newId = callbacks.onOpenNewTabRequest(uri)
                // GeckoView requires onNewSession to return an UNOPENED GeckoSession;
                // GeckoView calls newSession.open(runtime, newSessionId) itself right after.
                val newSession = getOrCreateSession(newId, isPrivate, openImmediately = false)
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
                if (attachedTabId == tabId) {
                    geckoView?.releaseSession()
                    attachedTabId = -1L
                }
                sessions.remove(tabId)
                callbacks.onContentProcessKilled(tabId)
            }

            override fun onCrash(s: GeckoSession) {
                if (attachedTabId == tabId) {
                    geckoView?.releaseSession()
                    attachedTabId = -1L
                }
                sessions.remove(tabId)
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
                    callbacks.onSessionStateChange(tabId, serialized)
                }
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

        @Synchronized
        private fun obtainRuntime(appContext: Context, geckoConfigYaml: String): GeckoRuntime {
            sharedRuntime?.let { return it }

            val configFile = File(appContext.filesDir, "geckoview-config.yaml")
            configFile.writeText(geckoConfigYaml)

            val fissionEnabled = geckoConfigYaml.contains("fission.autostart: true")
            val settings = GeckoRuntimeSettings.Builder()
                .configFilePath(configFile.absolutePath)
                .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_DARK)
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
            }
        }
    }
}
