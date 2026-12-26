package org.quell.browser.gecko

import android.content.Context
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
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

    private fun getOrCreateSession(tabId: Long, isPrivate: Boolean): GeckoSession {
        sessions[tabId]?.let { return it }

        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(isPrivate)
            .build()
        val session = GeckoSession(settings)

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLocationChange(
                s: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                if (!url.isNullOrEmpty() && url != "about:blank") {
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
                val newSession = getOrCreateSession(newId, isPrivate)
                attachedTabId = newId
                newSession.setActive(true)
                geckoView?.let { bindSessionToView(it, newSession) }
                return GeckoResult.fromValue(newSession)
            }
        }

        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onTitleChange(s: GeckoSession, title: String?) {
                if (!title.isNullOrEmpty()) {
                    callbacks.onTitleChange(tabId, title)
                }
            }

            override fun onKill(s: GeckoSession) {
                sessions.remove(tabId)
            }

            override fun onCrash(s: GeckoSession) {
                sessions.remove(tabId)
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

        session.open(runtime)
        sessions[tabId] = session
        return session
    }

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
