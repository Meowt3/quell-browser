package org.quell.browser.gecko

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.quell.browser.net.UserScriptSource
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import org.quell.browser.core.EngineEffect
import org.quell.browser.core.TabRecord
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class UserExtensionInfo(
    val id: String,
    val name: String,
    val version: String,
    val enabled: Boolean,
    val hasAction: Boolean,
    val optionsPageUrl: String?,
    val allowedInPrivateBrowsing: Boolean,
    val incognitoMode: String = "",
    val requiredPermissions: List<String> = emptyList(),
    val requiredOrigins: List<String> = emptyList(),
    val optionalPermissions: List<String> = emptyList(),
    val grantedOptionalPermissions: List<String> = emptyList(),
    val optionalOrigins: List<String> = emptyList(),
    val grantedOptionalOrigins: List<String> = emptyList(),
    val iconBitmap: Bitmap? = null,
)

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
        fun onUserScriptLink(uri: String): Boolean
        fun onUserScriptStatus(failed: JSONArray)
        fun onUserScriptsReady()
        fun onExternalScheme(uri: String, isPrivate: Boolean): Boolean
        fun onAudioStateChanged(tabId: Long, isPlaying: Boolean)
        fun shouldBlockSubframe(tabId: Long, url: String, triggerUri: String?): Boolean
        fun shouldBlockNavigation(tabId: Long, url: String, triggerUri: String?, isPopup: Boolean): Boolean = false
        fun onShieldBlocked(count: Long, source: String)
        fun isProtectionEnabledForUrl(url: String?, isPrivate: Boolean): Boolean
        fun onDownloadRequest(
            url: String,
            mimeType: String,
            contentDisposition: String?,
            contentLength: Long,
            isPrivate: Boolean
        )
        fun onRequestContentPermission(
            origin: String,
            permissionLabel: String,
            isPrivate: Boolean,
            onDecision: (Boolean) -> Unit
        )
        fun onRequestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit)
        fun onExtensionsChanged()
        fun onOpenExtensionPopup(extId: String, title: String, session: GeckoSession)
        fun onCloseExtensionPopup(session: GeckoSession)
        fun onOpenExtensionTab(url: String)
        fun isCurrentTabPrivate(): Boolean
        fun onExtensionInstallPrompt(
            name: String,
            permissions: List<String>,
            origins: List<String>,
            dataCollection: List<String>,
            onDecision: (Boolean) -> Unit
        )
        fun onStorePageReady(pageUrl: String, isPrivate: Boolean)
        fun onStoreButtonStatus(replaced: Boolean, pageUrl: String, isPrivate: Boolean)
        fun onStoreInstallClick(pageUrl: String, action: String, isPrivate: Boolean)
        fun onAutofillFormState(origin: String, webTab: Int, docKey: String, stage: String, focused: Boolean, isPrivate: Boolean) {}
        fun onAutofillResult(request: String, status: String, isPrivate: Boolean) {}
        fun onAutofillSaveCandidate(origin: String, username: String, password: String, isPrivate: Boolean) {}
        fun onScrollChanged(tabId: Long, scrollY: Int) {}
        fun onClosePopupTabRequest(tabId: Long) {}
        fun onTranslateBatch(reqId: String, targetLang: String, segments: JSONArray, isPrivate: Boolean) {}
        fun onTranslateDone(ok: Boolean, count: Int, targetLang: String) {}
    }

    private val appContext = context.applicationContext

    private var currentConfigYaml: String = geckoConfigYaml

    private val runtime: GeckoRuntime by lazy {
        obtainRuntime(appContext, currentConfigYaml)
    }

    init {
        activeCallbacks = callbacks
        activeHost = this
        latestShieldConfig = initialShieldConfig
        if (sharedRuntime != null) {
            pushShieldConfigToPort(shieldPort, initialShieldConfig)
            sharedRuntime?.let { syncUserExtensions(it) }
        }
    }

    fun detachCallbacks() {
        if (activeCallbacks === callbacks) {
            activeCallbacks = null
        }
        if (activeHost === this) {
            activeHost = null
        }
        promptDelegate = null
        for (s in sessions.values) {
            s.promptDelegate = null
        }
    }
    private var promptDelegate: GeckoSession.PromptDelegate? = null
    private val popupTabIds = HashSet<Long>()
    private val sessions = HashMap<Long, GeckoSession>()
    fun attachPromptDelegate(delegate: GeckoSession.PromptDelegate) {
        promptDelegate = delegate
        for (s in sessions.values) {
            s.promptDelegate = delegate
        }
    }
    fun isSessionAttached(session: GeckoSession): Boolean =
        attachedTabId != 0L && sessions[attachedTabId] === session
    fun isShieldConfigLoaded(): Boolean = shieldPort != null && lastConfigPushedPort === shieldPort
    private val canGoBackMap = HashMap<Long, Boolean>()
    private val canGoForwardMap = HashMap<Long, Boolean>()
    private val historyIndexMap = HashMap<Long, Int>()
    private val historySizeMap = HashMap<Long, Int>()
    private val scrollYMap = HashMap<Long, Double>()
    private var geckoView: GeckoView? = null
    private var surfaceBgColor: Int = 0xFF0D0E12.toInt()
    // Normal tab IDs are >= 1, private tab IDs are <= -1; 0L means no tab attached.
    private var attachedTabId: Long = 0L
    private var activeExtSession: GeckoSession? = null

    fun listUserExtensions(): List<UserExtensionInfo> =
        userExtensions.values
            .filter { it.id != SHIELD_EXT_ID }
            .sortedBy { (it.metaData.name ?: it.id).lowercase() }
            .map { ext ->
                val action = userActions[ext.id]
                val meta = ext.metaData
                UserExtensionInfo(
                    id = ext.id,
                    name = meta.name?.takeIf { it.isNotBlank() } ?: ext.id,
                    version = meta.version,
                    enabled = meta.enabled,
                    hasAction = action != null && (action.enabled != false),
                    optionsPageUrl = meta.optionsPageUrl?.takeIf { it.isNotBlank() },
                    allowedInPrivateBrowsing = meta.allowedInPrivateBrowsing,
                    incognitoMode = meta.incognito.orEmpty(),
                    requiredPermissions = meta.requiredPermissions.orEmpty().toList(),
                    requiredOrigins = meta.requiredOrigins.orEmpty().toList(),
                    optionalPermissions = meta.optionalPermissions.orEmpty().toList(),
                    grantedOptionalPermissions = meta.grantedOptionalPermissions.orEmpty().toList(),
                    optionalOrigins = meta.optionalOrigins.orEmpty().toList(),
                    grantedOptionalOrigins = meta.grantedOptionalOrigins.orEmpty().toList(),
                    iconBitmap = extensionIcons[ext.id],
                )
            }

    fun loadExtensionRegistry() {
        syncUserExtensions(runtime)
    }

    fun installExtensionFromFile(
        xpiPath: String,
        expectedExtId: String,
        permissions: List<String>,
        onResult: (Result<UserExtensionInfo>) -> Unit
    ) {
        val file = File(xpiPath)
        if (!file.isFile || expectedExtId.equals(SHIELD_EXT_ID, true)) {
            onResult(Result.failure(IllegalStateException("Недопустимый файл или ID расширения")))
            return
        }
        val fileUri = Uri.fromFile(file).toString()
        val rt = runtime
        if (installInProgress) {
            onResult(Result.failure(IllegalStateException("Дождитесь завершения установки")))
            return
        }
        installInProgress = true
        fun finish(result: Result<UserExtensionInfo>) {
            pendingInstalls.remove(fileUri)
            installInProgress = false
            onResult(result)
        }
        fun fail(error: Throwable?) {
            finish(Result.failure(IllegalStateException(formatInstallError(error), error)))
        }
        // Installing an existing ID is a replacement in Gecko. Never implicitly grant
        // a new package access to the previous extension's data.
        rt.webExtensionController.list().accept({ installed ->
            if (installed == null) return@accept fail(null)
            val ids = installed.map { it.id }.toSet()
            if (expectedExtId in ids) {
                return@accept fail(IllegalStateException("Расширение с таким ID уже установлено"))
            }
            val approval = Approval(expectedExtId, permissions.toSet(), ids)
            pendingInstalls[fileUri] = approval
            try {
                rt.webExtensionController.install(fileUri, WebExtensionController.INSTALLATION_METHOD_FROM_FILE)
                    .accept({ ext ->
                        if (ext == null || ext.isBuiltIn || !approval.matches(ext.id)) {
                            fail(IllegalStateException("Не подтверждён ID расширения"))
                        } else {
                            registerUserExtension(ext)
                            finish(runCatching { listUserExtensions().first { it.id == ext.id } })
                        }
                    }, { fail(it) })
            } catch (e: Exception) {
                fail(e)
            }
        }, { fail(it) })
    }

    fun setExtensionEnabled(extId: String, enabled: Boolean, onDone: (Boolean) -> Unit) {
        val rt = runtime
        val ext = userExtensions[extId]
        if (ext == null) {
            syncUserExtensions(rt) {
                val refreshed = userExtensions[extId]
                if (refreshed == null) {
                    onDone(false)
                } else {
                    toggleExtensionInternal(rt, refreshed, enabled, onDone)
                }
            }
            return
        }
        toggleExtensionInternal(rt, ext, enabled, onDone)
    }

    private fun toggleExtensionInternal(
        rt: GeckoRuntime,
        ext: WebExtension,
        enabled: Boolean,
        onDone: (Boolean) -> Unit
    ) {
        val res = if (enabled) {
            rt.webExtensionController.enable(ext, WebExtensionController.EnableSource.USER)
        } else {
            rt.webExtensionController.disable(ext, WebExtensionController.EnableSource.USER)
        }
        res.accept(
            { updated ->
                if (updated == null) {
                    android.util.Log.w("QuellDiag", "toggleExtension($enabled) returned null")
                    syncUserExtensions(rt) { onDone(false) }
                    return@accept
                }
                registerUserExtension(updated)
                if (!enabled) {
                    userActions.remove(ext.id)
                }
                onDone(true)
            },
            { err ->
                android.util.Log.e("QuellDiag", "toggleExtension($enabled) failed: ${err?.message}", err)
                onDone(false)
            }
        )
    }

    fun uninstallExtension(extId: String, onDone: (Boolean) -> Unit) {
        val rt = runtime
        if (extId.equals(SHIELD_EXT_ID, ignoreCase = true)) return onDone(false)
        rt.webExtensionController.list().accept({ installed ->
            if (installed == null) return@accept onDone(false)
            val ext = installed.firstOrNull { it.id == extId }
            fun removed() {
                userExtensions.remove(extId)
                userActions.remove(extId)
                extensionIcons.remove(extId)
                activeCallbacks?.onExtensionsChanged()
                onDone(true)
            }
            if (ext == null) removed()
            else rt.webExtensionController.uninstall(ext).accept({ removed() }, { onDone(false) })
        }, { onDone(false) })
    }

    fun triggerExtensionAction(extId: String): Boolean {
        if (activeExtSession?.isOpen != true) return false
        val ext = userExtensions[extId] ?: return false
        if (!canUseExtension(ext)) return false
        val action = userActions[extId] ?: return false
        return try {
            action.click()
            true
        } catch (e: Exception) {
            android.util.Log.e("QuellDiag", "action.click failed for $extId: ${e.message}", e)
            false
        }
    }

    fun openExtensionOptions(extId: String): Boolean {
        val ext = userExtensions[extId] ?: return false
        val url = ext.metaData.optionsPageUrl ?: return false
        if (!canUseExtension(ext) || !isExtensionUrl(ext, url)) return false
        callbacks.onOpenExtensionTab(url)
        return true
    }

    fun setExtensionPrivateAllowed(extId: String, allowed: Boolean, onDone: (Boolean) -> Unit) {
        if (extId.equals(SHIELD_EXT_ID, ignoreCase = true)) return onDone(false)
        val rt = runtime
        val ext = userExtensions[extId]
        if (ext == null) {
            syncUserExtensions(rt) {
                val refreshed = userExtensions[extId]
                if (refreshed == null) onDone(false) else setPrivateAllowedInternal(rt, refreshed, allowed, onDone)
            }
            return
        }
        setPrivateAllowedInternal(rt, ext, allowed, onDone)
    }

    private fun setPrivateAllowedInternal(
        rt: GeckoRuntime,
        ext: WebExtension,
        allowed: Boolean,
        onDone: (Boolean) -> Unit
    ) {
        if (allowed && ext.metaData.incognito.equals("not_allowed", ignoreCase = true)) {
            return onDone(false)
        }
        rt.webExtensionController.setAllowedInPrivateBrowsing(ext, allowed).accept(
            { updated ->
                if (updated == null) {
                    syncUserExtensions(rt) { onDone(false) }
                    return@accept
                }
                registerUserExtension(updated)
                onDone(true)
            },
            { err ->
                android.util.Log.w("QuellDiag", "setAllowedInPrivateBrowsing(${ext.id}, $allowed) failed: ${err?.message}")
                onDone(false)
            }
        )
    }

    fun setExtensionOptionalAccess(
        extId: String,
        permissions: Array<String> = emptyArray(),
        origins: Array<String> = emptyArray(),
        grant: Boolean,
        onDone: (Boolean) -> Unit
    ) {
        if (extId.equals(SHIELD_EXT_ID, ignoreCase = true)) return onDone(false)
        if (permissions.isEmpty() && origins.isEmpty()) return onDone(false)
        val rt = runtime
        val ext = userExtensions[extId]
        if (ext == null) {
            syncUserExtensions(rt) {
                val refreshed = userExtensions[extId]
                if (refreshed == null) onDone(false) else setOptionalAccessInternal(rt, refreshed, permissions, origins, grant, onDone)
            }
            return
        }
        setOptionalAccessInternal(rt, ext, permissions, origins, grant, onDone)
    }

    private fun setOptionalAccessInternal(
        rt: GeckoRuntime,
        ext: WebExtension,
        permissions: Array<String>,
        origins: Array<String>,
        grant: Boolean,
        onDone: (Boolean) -> Unit
    ) {
        val extId = ext.id
        // A site-specific grant can be narrower than the declared wildcard.
        // Only add declared permissions, but remove precisely what Gecko granted.
        val meta = ext.metaData
        val allowedPerms = if (grant) meta.optionalPermissions else meta.grantedOptionalPermissions
        val allowedOrigins = if (grant) meta.optionalOrigins else meta.grantedOptionalOrigins
        if (!permissions.all { it in allowedPerms.orEmpty() } || !origins.all { it in allowedOrigins.orEmpty() }) {
            return onDone(false)
        }
        val req = if (grant) {
            rt.webExtensionController.addOptionalPermissions(extId, permissions, origins, emptyArray())
        } else {
            rt.webExtensionController.removeOptionalPermissions(extId, permissions, origins, emptyArray())
        }
        req.accept(
            { updated ->
                if (updated == null) {
                    syncUserExtensions(rt) { onDone(false) }
                    return@accept
                }
                registerUserExtension(updated)
                onDone(true)
            },
            { err ->
                android.util.Log.w("QuellDiag", "optionalAccess($extId, grant=$grant) failed: ${err?.message}")
                onDone(false)
            }
        )
    }

    fun listSitePermissions(onResult: (List<GeckoSession.PermissionDelegate.ContentPermission>) -> Unit) {
        val rt = runtime
        rt.storageController.allPermissions.accept(
            { list ->
                val filtered = list.orEmpty().filter {
                    it.value != GeckoSession.PermissionDelegate.ContentPermission.VALUE_PROMPT &&
                        !it.privateMode
                }
                onResult(filtered)
            },
            { err ->
                android.util.Log.w("QuellDiag", "getAllPermissions failed: ${err?.message}")
                onResult(emptyList())
            }
        )
    }

    fun resetSitePermission(perm: GeckoSession.PermissionDelegate.ContentPermission, onDone: (Boolean) -> Unit) {
        val rt = sharedRuntime ?: return onDone(false)
        try {
            rt.storageController.setPermission(
                perm,
                GeckoSession.PermissionDelegate.ContentPermission.VALUE_PROMPT
            )
            onDone(true)
        } catch (e: Exception) {
            android.util.Log.w("QuellDiag", "setPermission failed: ${e.message}")
            onDone(false)
        }
    }

    private fun markActiveExtensionSession(session: GeckoSession?) {
        val rt = sharedRuntime ?: return
        if (activeExtSession === session && (session == null || !session.isOpen)) return
        if (activeExtSession === session) {
            // Re-affirm only if previously skipped while unopened
            return
        }
        activeExtSession?.let { prev ->
            if (prev.isOpen) {
                try {
                    rt.webExtensionController.setTabActive(prev, false)
                } catch (_: Exception) {}
            }
        }
        if (session != null && !session.isOpen) {
            activeExtSession = null
            return
        }
        activeExtSession = session
        if (session != null) {
            try {
                rt.webExtensionController.setTabActive(session, true)
            } catch (_: Exception) {}
        }
    }

    private fun formatInstallError(err: Throwable?): String {
        val ex = err as? WebExtension.InstallException
        if (ex != null) {
            return when (ex.code) {
                WebExtension.InstallException.ErrorCodes.ERROR_CORRUPT_FILE -> "Повреждённый архив расширения"
                WebExtension.InstallException.ErrorCodes.ERROR_INCORRECT_HASH -> "Контрольная сумма расширения не совпала"
                WebExtension.InstallException.ErrorCodes.ERROR_SIGNEDSTATE_REQUIRED -> "Требуется подпись расширения"
                WebExtension.InstallException.ErrorCodes.ERROR_INCOMPATIBLE -> "Расширение несовместимо с этой версией GeckoView"
                WebExtension.InstallException.ErrorCodes.ERROR_BLOCKLISTED -> "Расширение заблокировано списком безопасности"
                WebExtension.InstallException.ErrorCodes.ERROR_USER_CANCELED -> "Установка отменена"
                else -> "Ошибка установки (код ${ex.code})"
            }
        }
        return err?.message ?: "Неизвестная ошибка установки"
    }

    fun setSurfaceBackgroundColor(color: Int) {
        surfaceBgColor = color
        geckoView?.setBackgroundColor(color)
    }

    fun attachView(view: GeckoView) {
        geckoView = view
        view.setBackgroundColor(surfaceBgColor)
        if (attachedTabId != 0L) {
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

    fun captureActiveTabPixels(expectedTabId: Long, onResult: (Bitmap?) -> Unit) {
        val view = geckoView ?: return onResult(null)
        val expectedSession = sessions[expectedTabId]
        if (attachedTabId != expectedTabId || expectedSession == null || !expectedSession.isOpen || view.session !== expectedSession) {
            return onResult(null)
        }
        try {
            view.capturePixels().accept(
                { bmp ->
                    if (attachedTabId == expectedTabId && geckoView?.session === expectedSession && sessions[expectedTabId] === expectedSession) {
                        onResult(bmp)
                    } else {
                        bmp?.recycle()
                        onResult(null)
                    }
                },
                { onResult(null) }
            )
        } catch (_: Exception) {
            onResult(null)
        }
    }

    fun activeSessionCount(): Int = sessions.size

    fun hasLiveSession(tabId: Long): Boolean = sessions.containsKey(tabId)

    fun canGoBack(tabId: Long): Boolean = canGoBackMap[tabId] == true

    fun canGoForward(tabId: Long): Boolean = canGoForwardMap[tabId] == true

    fun updateShieldConfig(config: JSONObject) {
        latestShieldConfig = config
        pushShieldConfigToPort(shieldPort, config)
    }

    fun pushUserScripts(scripts: JSONArray, changedId: Long?) {
        try {
            shieldPort?.postMessage(JSONObject().put("type", "user_scripts").put("items", scripts).put("changedId", changedId))
        } catch (_: Exception) {
            android.util.Log.w("QuellDiag", "Could not sync user scripts")
        }
    }

    fun startPageTranslation(targetLang: String): Boolean {
        val port = shieldPort ?: return false
        return try {
            port.postMessage(JSONObject().put("type", "translate_start").put("targetLang", targetLang))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun restorePageTranslation() {
        try {
            shieldPort?.postMessage(JSONObject().put("type", "translate_restore"))
        } catch (_: Exception) {}
    }

    fun replyTranslateBatch(reqId: String, translations: JSONArray, detectedLang: String?) {
        try {
            val payload = JSONObject()
                .put("type", "translate_batch_result")
                .put("reqId", reqId)
                .put("translations", translations)
            if (detectedLang != null) payload.put("detectedLang", detectedLang)
            shieldPort?.postMessage(payload)
        } catch (_: Exception) {}
    }

    fun deleteUserScriptStorage(id: Long) {
        try {
            shieldPort?.postMessage(JSONObject().put("type", "delete_script_storage").put("id", id))
        } catch (_: Exception) {}
    }

    fun pushStoreState(state: JSONObject) {
        latestStoreState = if (state.optBoolean("isPrivate", true)) null else state
        pushStoreStateToPort(shieldPort, state)
    }

    fun pushDarkConfig(config: JSONObject) {
        latestDarkConfig = config
        pushDarkConfigToPort(shieldPort, config)
    }

    fun cancelAutofill(webTab: Int, docKey: String, request: String?) {
        try {
            shieldPort?.postMessage(JSONObject().put("type", "autofill_cancel").put("request", request)
                .put("webTab", webTab).put("docKey", docKey))
        } catch (_: Exception) {}
    }

    fun scanAutofill() {
        try { shieldPort?.postMessage(JSONObject().put("type", "autofill_scan")) } catch (_: Exception) {}
    }

    fun applyAutofill(origin: String, isPrivate: Boolean, username: String, password: String,
                      webTab: Int, docKey: String, request: String, continuation: Boolean): Boolean {
        val port = shieldPort ?: return false
        return try {
            val payload = JSONObject()
                .put("type", "autofill_apply")
                .put("webTab", webTab)
                .put("docKey", docKey)
                .put("request", request)
                .put("continuation", continuation)
                .put("origin", origin)
                .put("isPrivate", isPrivate)
                .put("username", username)
                .put("password", password)
            port.postMessage(payload)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setTrackingProtection(tabId: Long, enabled: Boolean) {
        sessions[tabId]?.settings?.useTrackingProtection = enabled
    }

    private val desktopModeTabs = HashSet<Long>()

    fun isDesktopMode(tabId: Long): Boolean =
        desktopModeTabs.contains(tabId) ||
            sessions[tabId]?.settings?.userAgentMode == GeckoSessionSettings.USER_AGENT_MODE_DESKTOP

    fun setDesktopMode(tabId: Long, desktop: Boolean) {
        if (desktop) desktopModeTabs.add(tabId) else desktopModeTabs.remove(tabId)
        val s = sessions[tabId] ?: return
        s.settings.userAgentMode = if (desktop) {
            GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
        } else {
            GeckoSessionSettings.USER_AGENT_MODE_MOBILE
        }
        s.settings.viewportMode = if (desktop) {
            GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
        } else {
            GeckoSessionSettings.VIEWPORT_MODE_MOBILE
        }
        s.reload()
    }

    fun findInPage(tabId: Long, query: String, backwards: Boolean = false, onResult: (Int, Int) -> Unit) {
        val s = sessions[tabId] ?: return
        val flags = if (backwards) GeckoSession.FINDER_FIND_BACKWARDS else 0
        s.finder.find(query, flags).accept(
            { res ->
                if (res != null) {
                    onResult(res.current, res.total)
                }
            },
            { err ->
                android.util.Log.w("QuellDiag", "finder failed: ${err?.message}")
            }
        )
    }

    fun clearFind(tabId: Long) {
        sessions[tabId]?.finder?.clear()
    }

    fun applyPrivacySettings(httpsOnly: Boolean, resistFingerprinting: Boolean) {
        latestHttpsOnly = httpsOnly
        latestResistFp = resistFingerprinting
        val rt = sharedRuntime ?: return
        rt.settings.setAllowInsecureConnections(
            if (httpsOnly) GeckoRuntimeSettings.HTTPS_ONLY else GeckoRuntimeSettings.ALLOW_ALL
        )
        rt.settings.setFingerprintingProtection(resistFingerprinting)
        rt.settings.setFingerprintingProtectionPrivateBrowsing(resistFingerprinting)
        rt.settings.setBaselineFingerprintingProtection(true)
    }

    fun setPreferredColorScheme(isLight: Boolean) {
        latestIsLight = isLight
        val rt = sharedRuntime ?: return
        rt.settings.setPreferredColorScheme(
            if (isLight) GeckoRuntimeSettings.COLOR_SCHEME_LIGHT else GeckoRuntimeSettings.COLOR_SCHEME_DARK
        )
    }

    fun clearAllBrowserData(onDone: (Boolean) -> Unit) {
        // Trigger lazy runtime if not yet created so disk-persisted cookies/cache/DOM storage are genuinely cleared!
        val rt = runtime
        val flags = StorageController.ClearFlags.COOKIES or
            StorageController.ClearFlags.ALL_CACHES or
            StorageController.ClearFlags.DOM_STORAGES or
            StorageController.ClearFlags.AUTH_SESSIONS or
            StorageController.ClearFlags.PERMISSIONS or
            StorageController.ClearFlags.SITE_SETTINGS
        rt.storageController.clearData(flags).accept(
            { onDone(true) },
            { err ->
                android.util.Log.e("QuellDiag", "clearData failed: ${err?.message}", err)
                onDone(false)
            }
        )
    }

    fun closePrivateSessions() {
        val privIds = sessions.keys.filter { it < 0L }
        for (id in privIds) {
            evictSession(id)
        }
        desktopModeTabs.removeAll { it < 0L }
        latestStoreState = null
    }

    fun clearPrivateDesktopModes() {
        desktopModeTabs.removeAll { it < 0L }
        latestStoreState = null
    }

    fun persistConfigYaml(geckoConfigYaml: String) {
        currentConfigYaml = geckoConfigYaml
        File(appContext.filesDir, "geckoview-config.yaml").writeText(geckoConfigYaml)
    }

    fun loadUrl(tabId: Long, isPrivate: Boolean, url: String) {
        val protect = callbacks.isProtectionEnabledForUrl(url, isPrivate)
        val session = getOrCreateSession(tabId, isPrivate, initialTrackingProtection = protect)
        session.settings.useTrackingProtection = protect
        session.settings.suspendMediaWhenInactive = false
        (session.mediaSessionDelegate as? TabPlayback)?.hidden = false
        attachedTabId = tabId
        session.setActive(true)
        markActiveExtensionSession(session)
        geckoView?.let { bindSessionToView(it, session) }
        session.loadUri(url)
    }

    // Back from a child window is a dismissal. A normal tab switch or
    // minimizing the app still allows intentional background playback.
    private inner class TabPlayback(val tabId: Long) : MediaSession.Delegate {
        var current: MediaSession? = null
        var hidden = false

        override fun onActivated(s: GeckoSession, mediaSession: MediaSession) {
            if (sessions[tabId] === s) current = mediaSession
        }

        override fun onPlay(s: GeckoSession, mediaSession: MediaSession) {
            if (sessions[tabId] !== s) return
            current = mediaSession
            if (hidden) {
                mediaSession.pause()
                return
            }
            callbacks.onAudioStateChanged(tabId, true)
        }

        override fun onPause(s: GeckoSession, mediaSession: MediaSession) {
            if (sessions[tabId] === s && current === mediaSession) callbacks.onAudioStateChanged(tabId, false)
        }

        override fun onStop(s: GeckoSession, mediaSession: MediaSession) = onPause(s, mediaSession)

        override fun onDeactivated(s: GeckoSession, mediaSession: MediaSession) {
            onPause(s, mediaSession)
            if (current === mediaSession) current = null
        }
    }

    fun pauseMedia(tabId: Long) {
        val session = sessions[tabId] ?: return
        // Short clips and Web Audio may not have an active MediaSession.
        // Have Gecko suspend the whole document when we leave via Back.
        session.settings.suspendMediaWhenInactive = true
        val playback = session.mediaSessionDelegate as? TabPlayback ?: return
        playback.hidden = true
        playback.current?.pause()
    }

    private fun stopMedia(session: GeckoSession) {
        val playback = session.mediaSessionDelegate as? TabPlayback ?: return
        playback.hidden = true
        playback.current?.stop()
        playback.current = null
    }

    fun setHomeVisible(id: Long, home: Boolean) {
        if (attachedTabId != id) return
        val session = sessions[id]
        if (!home && session != null) {
            session.settings.suspendMediaWhenInactive = false
            (session.mediaSessionDelegate as? TabPlayback)?.hidden = false
        }
        session?.setActive(!home)
        markActiveExtensionSession(if (home) null else session)
    }

    fun warmUp() {
        // Trigger lazy GeckoRuntime creation when user opens omnibox so first Enter is instant
        runtime.warmUp()
    }

    fun applyEffects(
        effects: List<EngineEffect>,
        skipActivateTabId: Long = 0L,
        tabLookup: (Long) -> TabRecord?
    ) {
        val hasActivate = effects.any { it is EngineEffect.ActivateOrRestore && it.tabId != skipActivateTabId }
        for (effect in effects) {
            when (effect) {
                is EngineEffect.Deactivate -> {
                    sessions[effect.tabId]?.let { s ->
                        s.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
                        s.setActive(false)
                    }
                    if (attachedTabId == effect.tabId && !hasActivate) {
                        markActiveExtensionSession(null)
                        geckoView?.releaseSession()
                        attachedTabId = 0L
                    }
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
        val session = sessions[tabId]?.takeIf { it.isOpen } ?: return false
        if (!canGoBack(tabId)) return false
        // userInteraction=false steps back by exact 1 entry in Gecko's authoritative shistory
        // without triggering history-manipulation skipping or relying on stale cached indices.
        session.goBack(false)
        return true
    }

    fun goForward(tabId: Long): Boolean {
        val session = sessions[tabId]?.takeIf { it.isOpen } ?: return false
        if (!canGoForward(tabId)) return false
        session.goForward(false)
        return true
    }

    fun reload(tabId: Long) {
        sessions[tabId]?.reload()
    }

    fun exitFullScreen(tabId: Long) {
        sessions[tabId]?.exitFullScreen()
    }

    fun trimBackgroundCaches() {
        for ((id, session) in sessions) {
            if (id != attachedTabId) {
                session.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
                session.setActive(false)
            }
        }
    }

    fun closeAllSessions() {
        markActiveExtensionSession(null)
        geckoView?.releaseSession()
        for (id in sessions.keys.toList()) evictSession(id)
        popupTabIds.clear()
        canGoBackMap.clear()
        canGoForwardMap.clear()
        historyIndexMap.clear()
        historySizeMap.clear()
        scrollYMap.clear()
        attachedTabId = 0L
    }


    private fun activateTab(tabId: Long, tab: TabRecord?) {
        attachedTabId = tabId
        val existing = sessions[tabId]
        if (existing != null) {
            existing.settings.suspendMediaWhenInactive = false
            (existing.mediaSessionDelegate as? TabPlayback)?.hidden = false
            existing.setPriorityHint(GeckoSession.PRIORITY_HIGH)
            existing.setActive(true)
            markActiveExtensionSession(existing)
            geckoView?.let { bindSessionToView(it, existing) }
            return
        }

        // Blank New Tab: do NOT spawn a GeckoSession/content process until user actually navigates.
        if (tab == null || (tab.url.isNullOrEmpty() && tab.sessionState.isNullOrEmpty())) {
            markActiveExtensionSession(null)
            geckoView?.releaseSession()
            return
        }

        val restored = getOrCreateSession(
            tabId,
            tab.isPrivate,
            initialTrackingProtection = callbacks.isProtectionEnabledForUrl(tab.url, tab.isPrivate)
        )
        restored.setPriorityHint(GeckoSession.PRIORITY_HIGH)
        restored.setActive(true)
        markActiveExtensionSession(restored)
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

    private fun clearSessionDelegates(session: GeckoSession) {
        session.navigationDelegate = null
        session.historyDelegate = null
        session.contentDelegate = null
        session.progressDelegate = null
        session.permissionDelegate = null
        session.promptDelegate = null
        session.scrollDelegate = null
        session.mediaSessionDelegate = null
        session.selectionActionDelegate = null
    }

    private fun evictSession(tabId: Long) {
        popupTabIds.remove(tabId)
        val session = sessions.remove(tabId) ?: return
        if (activeExtSession === session) {
            markActiveExtensionSession(null)
        }
        if (attachedTabId == tabId) {
            geckoView?.releaseSession()
            attachedTabId = 0L
        }
        stopMedia(session)
        clearSessionDelegates(session)
        if (session.isOpen) {
            session.close()
        }
        callbacks.onAudioStateChanged(tabId, false)
        canGoBackMap.remove(tabId)
        canGoForwardMap.remove(tabId)
        historyIndexMap.remove(tabId)
        historySizeMap.remove(tabId)
        scrollYMap.remove(tabId)
    }

    private fun bindSessionToView(view: GeckoView, session: GeckoSession) {
        if (view.session !== session) {
            view.coverUntilFirstPaint(surfaceBgColor)
            if (view.session != null) {
                view.releaseSession()
            }
            view.setSession(session)
        }
    }

    fun removeDesktopMode(tabId: Long) {
        desktopModeTabs.remove(tabId)
    }

    private fun headerIgnoreCase(headers: Map<String, String>, name: String): String? {
        headers[name]?.let { return it }
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private fun getOrCreateSession(
        tabId: Long,
        isPrivate: Boolean,
        openImmediately: Boolean = true,
        initialTrackingProtection: Boolean = true
    ): GeckoSession {
        sessions[tabId]?.let { return it }

        val isDesk = desktopModeTabs.contains(tabId)
        val settings = GeckoSessionSettings.Builder()
            .usePrivateMode(isPrivate)
            .useTrackingProtection(initialTrackingProtection)
            .userAgentMode(
                if (isDesk) GeckoSessionSettings.USER_AGENT_MODE_DESKTOP
                else GeckoSessionSettings.USER_AGENT_MODE_MOBILE
            )
            .viewportMode(
                if (isDesk) GeckoSessionSettings.VIEWPORT_MODE_DESKTOP
                else GeckoSessionSettings.VIEWPORT_MODE_MOBILE
            )
            .build()
        val session = GeckoSession(settings)
        var navigationSerial = 0L
        promptDelegate?.let { session.promptDelegate = it }

        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                s: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                if (attachedTabId == tabId && request.hasUserGesture && UserScriptSource.isInstallLink(uri) &&
                    callbacks.onUserScriptLink(uri)) {
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                val lowerUri = uri.lowercase()
                if (attachedTabId == tabId && request.hasUserGesture && (lowerUri.startsWith("mailto:") || lowerUri.startsWith("tel:") ||
                        lowerUri.startsWith("sms:") || lowerUri.startsWith("market:") ||
                        lowerUri.startsWith("geo:") || lowerUri.startsWith("intent:"))) {
                    if (callbacks.onExternalScheme(uri, s.settings.usePrivateMode)) {
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                }
                if (lowerUri.startsWith("http://") || lowerUri.startsWith("https://")) {
                    val isPopupTab = tabId in popupTabIds
                    if (isPopupTab) {
                        if (callbacks.shouldBlockNavigation(tabId, uri, request.triggerUri, isPopup = true)) {
                            callbacks.onClosePopupTabRequest(tabId)
                            return GeckoResult.fromValue(AllowOrDeny.DENY)
                        }
                    } else if (request.isRedirect || !request.triggerUri.isNullOrBlank()) {
                        if (callbacks.shouldBlockNavigation(tabId, uri, request.triggerUri, isPopup = false)) {
                            return GeckoResult.fromValue(AllowOrDeny.DENY)
                        }
                    }
                    s.settings.useTrackingProtection = callbacks.isProtectionEnabledForUrl(uri, s.settings.usePrivateMode)
                }
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }

            override fun onSubframeLoadRequest(
                s: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                val lowerUri = uri.lowercase()
                if (lowerUri.startsWith("http://") || lowerUri.startsWith("https://")) {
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
                if (!url.isNullOrEmpty()) {
                    navigationSerial++
                    if (sessions[tabId] === s) callbacks.onLocationChange(tabId, url)
                }
            }

            override fun onCanGoBack(s: GeckoSession, canGoBack: Boolean) {
                if (sessions[tabId] !== s) return
                canGoBackMap[tabId] = canGoBack
                callbacks.onNavigationStateChange(tabId, canGoBack(tabId), canGoForward(tabId))
            }

            override fun onCanGoForward(s: GeckoSession, canGoForward: Boolean) {
                if (sessions[tabId] !== s) return
                canGoForwardMap[tabId] = canGoForward
                callbacks.onNavigationStateChange(tabId, canGoBack(tabId), canGoForward(tabId))
            }

            override fun onNewSession(s: GeckoSession, uri: String): GeckoResult<GeckoSession> {
                if (attachedTabId != tabId) {
                    return GeckoResult.fromValue(null)
                }
                val lowerUri = uri.lowercase()
                val allowedPopup = lowerUri == "about:blank" ||
                    lowerUri.startsWith("https://") ||
                    lowerUri.startsWith("http://")
                if (!allowedPopup) {
                    return GeckoResult.fromValue(null)
                }
                if ((lowerUri.startsWith("https://") || lowerUri.startsWith("http://")) &&
                    callbacks.shouldBlockNavigation(tabId, uri, null, isPopup = true)
                ) {
                    return GeckoResult.fromValue(null)
                }
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (nowMs - lastPopupTabOpenMs < 350L) {
                    return GeckoResult.fromValue(null)
                }
                lastPopupTabOpenMs = nowMs
                val newId = callbacks.onOpenNewTabRequest(uri, isPrivate)
                // Normal tab IDs are >= 1, private tab IDs are <= -1; 0L is the failure sentinel.
                if (newId == 0L) {
                    return GeckoResult.fromValue(null)
                }
                popupTabIds.add(newId)
                // GeckoView requires onNewSession to return an UNOPENED GeckoSession;
                // GeckoView calls newSession.open(runtime, newSessionId) itself right after.
                val newSession = getOrCreateSession(
                    newId,
                    isPrivate,
                    openImmediately = false,
                    initialTrackingProtection = callbacks.isProtectionEnabledForUrl(uri, isPrivate)
                )
                attachedTabId = newId
                geckoView?.post {
                    if (sessions[newId] === newSession && attachedTabId == newId) {
                        newSession.setActive(true)
                        markActiveExtensionSession(newSession)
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
                val isLight = latestIsLight
                val bg = if (isLight) "#f4f5f7" else "#1a1b1f"
                val cardBg = if (isLight) "#ffffff" else "#22242a"
                val fg = if (isLight) "#14161c" else "#eef0f4"
                val muted = if (isLight) "#5a6070" else "#9397a3"
                val border = if (isLight) "rgba(0,0,0,.10)" else "rgba(255,255,255,.10)"
                val btnBg = if (isLight) "#14161c" else "#ffffff"
                val btnFg = if (isLight) "#ffffff" else "#0c0d10"
                val html = """
                    <!doctype html>
                    <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                    <style>
                    body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;
                    background:$bg;color:$fg;font-family:system-ui,-apple-system,sans-serif;padding:24px;box-sizing:border-box;}
                    .card{max-width:420px;width:100%;background:$cardBg;border:1px solid $border;
                    border-radius:18px;padding:22px;}
                    h1{margin:0 0 8px;font-size:18px;font-weight:600;}
                    p{margin:0 0 14px;color:$muted;font-size:13px;word-break:break-word;line-height:1.45;}
                    .btn{display:inline-block;background:$btnBg;color:$btnFg;border:none;border-radius:999px;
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
                    if (sessions[tabId] === s) callbacks.onTitleChange(tabId, title)
                }
            }

            override fun onCloseRequest(s: GeckoSession) {
                if (popupTabIds.remove(tabId)) {
                    callbacks.onClosePopupTabRequest(tabId)
                }
            }

            override fun onFullScreen(s: GeckoSession, fullScreen: Boolean) {
                callbacks.onFullScreen(tabId, fullScreen)
            }

            override fun onKill(s: GeckoSession) {
                if (sessions[tabId] !== s) return
                if (activeExtSession === s) markActiveExtensionSession(null)
                if (attachedTabId == tabId) {
                    geckoView?.releaseSession()
                    attachedTabId = 0L
                }
                sessions.remove(tabId)
                stopMedia(s)
                clearSessionDelegates(s)
                if (s.isOpen) s.close()
                popupTabIds.remove(tabId)
                canGoBackMap.remove(tabId)
                canGoForwardMap.remove(tabId)
                historyIndexMap.remove(tabId)
                historySizeMap.remove(tabId)
                scrollYMap.remove(tabId)
                callbacks.onAudioStateChanged(tabId, false)
                callbacks.onContentProcessKilled(tabId)
            }

            override fun onCrash(s: GeckoSession) {
                if (sessions[tabId] !== s) return
                if (activeExtSession === s) markActiveExtensionSession(null)
                if (attachedTabId == tabId) {
                    geckoView?.releaseSession()
                    attachedTabId = 0L
                }
                sessions.remove(tabId)
                stopMedia(s)
                clearSessionDelegates(s)
                if (s.isOpen) s.close()
                popupTabIds.remove(tabId)
                canGoBackMap.remove(tabId)
                canGoForwardMap.remove(tabId)
                historyIndexMap.remove(tabId)
                historySizeMap.remove(tabId)
                scrollYMap.remove(tabId)
                callbacks.onAudioStateChanged(tabId, false)
                callbacks.onContentProcessKilled(tabId)
            }

            override fun onExternalResponse(s: GeckoSession, response: WebResponse) {
                if (attachedTabId != tabId) return
                val uri = response.uri
                val lowerUri = uri.lowercase()
                if (lowerUri.startsWith("http://") || lowerUri.startsWith("https://")) {
                    val mime = headerIgnoreCase(response.headers, "content-type") ?: ""
                    val disp = headerIgnoreCase(response.headers, "content-disposition")
                    val len = headerIgnoreCase(response.headers, "content-length")?.toLongOrNull() ?: 0L
                    callbacks.onDownloadRequest(uri, mime, disp, len, s.settings.usePrivateMode)
                }
            }
        }

        session.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onAndroidPermissionsRequest(
                s: GeckoSession,
                permissions: Array<out String>?,
                callback: GeckoSession.PermissionDelegate.Callback
            ) {
                if (attachedTabId != tabId) {
                    callback.reject()
                    return
                }
                if (permissions.isNullOrEmpty()) {
                    callback.grant()
                    return
                }
                @Suppress("UNCHECKED_CAST")
                callbacks.onRequestAndroidPermissions(permissions as Array<String>) { granted ->
                    if (granted) callback.grant() else callback.reject()
                }
            }

            override fun onContentPermissionRequest(
                s: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int> {
                if (attachedTabId != tabId) {
                    return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                }
                val label = when (perm.permission) {
                    GeckoSession.PermissionDelegate.PERMISSION_GEOLOCATION -> "геолокацию"
                    GeckoSession.PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> "уведомления"
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> return GeckoResult.fromValue(
                        GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                    )
                    GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE -> return GeckoResult.fromValue(
                        GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                    )
                    GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> {
                        if (s.settings.usePrivateMode) {
                            return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                        }
                        "постоянное хранилище"
                    }
                    GeckoSession.PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS -> "защищённый медиаконтент (DRM)"
                    GeckoSession.PermissionDelegate.PERMISSION_STORAGE_ACCESS -> {
                        val thirdParty = org.quell.browser.passwords.Vault.exactOrigin(perm.thirdPartyOrigin)
                        if (thirdParty == null || org.quell.browser.passwords.Vault.exactOrigin(perm.uri) == null) {
                            return GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)
                        }
                        "cookie стороннего сайта $thirdParty"
                    }
                    else -> return GeckoResult.fromValue(
                        GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                    )
                }
                val serial = navigationSerial
                val origin = formatOrigin(perm.uri)
                val result = GeckoResult<Int>()
                val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                callbacks.onRequestContentPermission(origin, label, s.settings.usePrivateMode) { allow ->
                    if (answered.compareAndSet(false, true)) {
                        result.complete(
                            if (allow && isSessionAttached(s) && serial == navigationSerial) GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                            else GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY
                        )
                    }
                }
                return result
            }

            override fun onMediaPermissionRequest(
                s: GeckoSession,
                uri: String,
                video: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                callback: GeckoSession.PermissionDelegate.MediaCallback
            ) {
                if (attachedTabId != tabId) {
                    callback.reject()
                    return
                }
                val parts = ArrayList<String>()
                if (!video.isNullOrEmpty()) parts.add("камеру")
                if (!audio.isNullOrEmpty()) parts.add("микрофон")
                if (parts.isEmpty()) {
                    callback.reject()
                    return
                }
                val origin = formatOrigin(uri)
                val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                callbacks.onRequestContentPermission(origin, parts.joinToString(" и "), s.settings.usePrivateMode) { allow ->
                    if (answered.compareAndSet(false, true)) {
                        if (allow) {
                            callback.grant(video?.firstOrNull(), audio?.firstOrNull())
                        } else {
                            callback.reject()
                        }
                    }
                }
            }
        }

        session.historyDelegate = object : GeckoSession.HistoryDelegate {
            override fun onHistoryStateChange(
                s: GeckoSession,
                historyList: GeckoSession.HistoryDelegate.HistoryList
            ) {
                if (sessions[tabId] !== s) return
                historyIndexMap[tabId] = historyList.currentIndex
                historySizeMap[tabId] = historyList.size
                canGoBackMap[tabId] = historyList.currentIndex > 0
                canGoForwardMap[tabId] = historyList.currentIndex + 1 < historyList.size
                if (tabId > 0L) {
                    android.util.Log.i("QuellDiag", "hist tab=$tabId idx=${historyList.currentIndex} size=${historyList.size} back=${canGoBack(tabId)} fwd=${canGoForward(tabId)}")
                }
                callbacks.onNavigationStateChange(tabId, canGoBack(tabId), canGoForward(tabId))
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
                    if (sessions[tabId] === s) callbacks.onSessionStateChange(tabId, serialized, scrollYMap[tabId] ?: 0.0)
                }
            }
        }

        session.scrollDelegate = object : GeckoSession.ScrollDelegate {
            override fun onScrollChanged(s: GeckoSession, scrollX: Int, scrollY: Int) {
                scrollYMap[tabId] = scrollY.toDouble()
                callbacks.onScrollChanged(tabId, scrollY)
            }
        }

        session.mediaSessionDelegate = TabPlayback(tabId)

        session.contentBlockingDelegate = object : ContentBlocking.Delegate {
            override fun onContentBlocked(
                s: GeckoSession,
                event: ContentBlocking.BlockEvent
            ) {
                // Do not persist private-browsing block counters to SQLite
                if (!s.settings.usePrivateMode) {
                    callbacks.onShieldBlocked(1L, "cb")
                }
            }
        }

        if (openImmediately) {
            session.open(runtime)
        }
        sessions[tabId] = session
        return session
    }

    private fun formatOrigin(raw: String): String {
        val cleanRaw = raw.replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u200E\\u200F\\u061C\\u202A-\\u202E\\u2066-\\u2069]"), "")
        return try {
            val u = Uri.parse(cleanRaw)
            val scheme = u.scheme
            val host = u.host
            if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) {
                val port = if (u.port > 0) ":${u.port}" else ""
                "$scheme://$host$port"
            } else {
                cleanRaw.take(80)
            }
        } catch (_: Exception) {
            cleanRaw.take(80)
        }
    }

    private fun escapeHtml(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

    companion object {
        fun stripControlsAndBidi(raw: String, maxChars: Int = 120): String =
            raw.replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F-\\u009F\\u00AD\\u061C\\u200B-\\u200F\\u2028-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]"), "")
                .trim()
                .take(maxChars)

        @Volatile
        private var lastPopupTabOpenMs: Long = 0L

        private const val SHIELD_EXT_ID = "quell-shield@quell.browser"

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
        private var latestStoreState: JSONObject? = null
        @Volatile
        private var latestDarkConfig: JSONObject? = null
        @Volatile
        private var activeCallbacks: Callbacks? = null
        @Volatile
        private var activeHost: GeckoHost? = null
        @Volatile
        private var latestHttpsOnly: Boolean = true
        @Volatile
        private var latestResistFp: Boolean = false
        @Volatile
        private var lastExtTabOpenMs: Long = 0L
        @Volatile
        private var latestIsLight: Boolean = false
        private val userExtensions = ConcurrentHashMap<String, WebExtension>()
        private val userActions = ConcurrentHashMap<String, WebExtension.Action>()
        private val extensionIcons = ConcurrentHashMap<String, Bitmap>()
        private var installInProgress = false
        private data class Approval(val id: String, val permissions: Set<String>, val existing: Set<String>) {
            fun matches(actual: String): Boolean =
                actual !in existing && !actual.equals(SHIELD_EXT_ID, true) && (id == actual ||
                    (id.endsWith("@local.quell.browser", true) && !actual.endsWith("@crx.quell.browser", true)))
        }
        private val pendingInstalls = ConcurrentHashMap<String, Approval>()

        private fun canUseExtension(ext: WebExtension): Boolean =
            ext.metaData.enabled && (activeCallbacks?.isCurrentTabPrivate() == false ||
                ext.metaData.allowedInPrivateBrowsing)

        private fun isExtensionUrl(ext: WebExtension, raw: String): Boolean {
            val base = ext.metaData.baseUrl
            val parsedBase = try { Uri.parse(base) } catch (_: Exception) { return false }
            if (!parsedBase.scheme.equals("moz-extension", true) || parsedBase.host.isNullOrBlank()) return false
            return raw.startsWith("moz-extension://", ignoreCase = true) &&
                raw.startsWith(base.trimEnd('/') + "/")
        }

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
                .preferredColorScheme(
                    if (latestIsLight) GeckoRuntimeSettings.COLOR_SCHEME_LIGHT else GeckoRuntimeSettings.COLOR_SCHEME_DARK
                )
                .allowInsecureConnections(
                    if (latestHttpsOnly) GeckoRuntimeSettings.HTTPS_ONLY else GeckoRuntimeSettings.ALLOW_ALL
                )
                .contentBlocking(contentBlocking)
                .fissionEnabled(fissionEnabled)
                .lowMemoryDetection(true)
                .extensionsProcessEnabled(geckoConfigYaml.contains("dom.ipc.keepProcessesAlive.extension: 1"))
                .consoleOutput(false)
                .debugLogging(false)
                .build()
            settings.setFingerprintingProtection(latestResistFp)
            settings.setFingerprintingProtectionPrivateBrowsing(latestResistFp)
            settings.setBaselineFingerprintingProtection(true)
            if (!fissionEnabled) {
                settings.setWebContentIsolationStrategy(GeckoRuntimeSettings.STRATEGY_ISOLATE_NOTHING)
            }

            return GeckoRuntime.create(appContext, settings).also { rt ->
                sharedRuntime = rt
                wireWebExtensionDelegates(rt)
                installBuiltInShield(rt)
                syncUserExtensions(rt)
            }
        }

        private fun wireWebExtensionDelegates(rt: GeckoRuntime) {
            rt.webExtensionController.setPromptDelegate(object : WebExtensionController.PromptDelegate {
                override fun onInstallPromptRequest(
                    extension: WebExtension,
                    permissions: Array<out String>,
                    origins: Array<out String>,
                    dataCollectionPermissions: Array<out String>
                ): GeckoResult<WebExtension.PermissionPromptResponse> {
                    // Consume only an exact, single-use file approval. A site cannot install by ID.
                    val approval = pendingInstalls.remove(extension.location)
                    if (approval == null || !approval.matches(extension.id) || extension.isBuiltIn) {
                        return GeckoResult.fromValue(WebExtension.PermissionPromptResponse(false, false, false))
                    }
                    if (approval.id == extension.id && dataCollectionPermissions.isEmpty() &&
                        permissions.all { it in approval.permissions } && origins.all { it in approval.permissions }) {
                        return GeckoResult.fromValue(WebExtension.PermissionPromptResponse(true, false, false))
                    }
                    val cb = activeCallbacks
                        ?: return GeckoResult.fromValue(
                            WebExtension.PermissionPromptResponse(false, false, false)
                        )
                    val result = GeckoResult<WebExtension.PermissionPromptResponse>()
                    val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                    val name = extension.metaData.name?.takeIf { it.isNotBlank() } ?: extension.id
                    cb.onExtensionInstallPrompt(
                        name = name,
                        permissions = permissions.toList(),
                        origins = origins.toList(),
                        dataCollection = dataCollectionPermissions.toList()
                    ) { allow ->
                        if (answered.compareAndSet(false, true)) {
                            result.complete(
                                WebExtension.PermissionPromptResponse(allow, false, false)
                            )
                        }
                    }
                    return result
                }

                override fun onUpdatePrompt(
                    extension: WebExtension,
                    permissions: Array<out String>,
                    origins: Array<out String>,
                    dataCollectionPermissions: Array<out String>
                ): GeckoResult<AllowOrDeny> {
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }

                override fun onOptionalPrompt(
                    extension: WebExtension,
                    permissions: Array<out String>,
                    origins: Array<out String>,
                    dataCollectionPermissions: Array<out String>
                ): GeckoResult<AllowOrDeny> {
                    val cb = activeCallbacks ?: return GeckoResult.fromValue(AllowOrDeny.DENY)
                    val result = GeckoResult<AllowOrDeny>()
                    val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                    val name = extension.metaData.name?.takeIf { it.isNotBlank() } ?: extension.id
                    cb.onExtensionInstallPrompt(
                        name = "$name (доп. разрешения)",
                        permissions = permissions.toList(),
                        origins = origins.toList(),
                        dataCollection = dataCollectionPermissions.toList()
                    ) { allow ->
                        if (answered.compareAndSet(false, true)) {
                            result.complete(if (allow) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
                        }
                    }
                    return result
                }
            })

            rt.webExtensionController.setAddonManagerDelegate(object : WebExtensionController.AddonManagerDelegate {
                override fun onInstalled(extension: WebExtension) {
                    if (extension.id != SHIELD_EXT_ID) {
                        registerUserExtension(extension)
                        activeCallbacks?.onExtensionsChanged()
                    }
                }

                override fun onReady(extension: WebExtension) {
                    if (extension.id != SHIELD_EXT_ID) {
                        registerUserExtension(extension)
                        activeCallbacks?.onExtensionsChanged()
                    }
                }

                override fun onEnabled(extension: WebExtension) {
                    if (extension.id != SHIELD_EXT_ID) {
                        registerUserExtension(extension)
                        activeCallbacks?.onExtensionsChanged()
                    }
                }

                override fun onDisabled(extension: WebExtension) {
                    if (extension.id != SHIELD_EXT_ID) {
                        userExtensions[extension.id] = extension
                        userActions.remove(extension.id)
                        activeCallbacks?.onExtensionsChanged()
                    }
                }

                override fun onUninstalled(extension: WebExtension) {
                    if (extension.id != SHIELD_EXT_ID) {
                        userExtensions.remove(extension.id)
                        userActions.remove(extension.id)
                        extensionIcons.remove(extension.id)
                        activeCallbacks?.onExtensionsChanged()
                    }
                }

                override fun onOptionalPermissionsChanged(extension: WebExtension) {
                    if (extension.id != SHIELD_EXT_ID) {
                        registerUserExtension(extension)
                        activeCallbacks?.onExtensionsChanged()
                    }
                }
            })
        }

        private fun syncUserExtensions(rt: GeckoRuntime, onDone: (() -> Unit)? = null) {
            rt.webExtensionController.list().accept(
                { list ->
                    val seen = HashSet<String>()
                    if (list != null) {
                        for (ext in list) {
                            if (ext.id == SHIELD_EXT_ID) continue
                            seen.add(ext.id)
                            registerUserExtension(ext)
                        }
                    }
                    userExtensions.keys.retainAll(seen)
                    userActions.keys.retainAll(seen)
                    extensionIcons.keys.retainAll(seen)
                    activeCallbacks?.onExtensionsChanged()
                    onDone?.invoke()
                },
                { err ->
                    android.util.Log.w("QuellDiag", "webExtensionController.list failed: ${err?.message}")
                    onDone?.invoke()
                }
            )
        }

        private fun loadExtensionIcon(extId: String, image: org.mozilla.geckoview.Image?) {
            if (image == null || extensionIcons.containsKey(extId)) return
            try {
                image.getBitmap(96).accept(
                    { bmp ->
                        if (bmp != null && userExtensions.containsKey(extId)) {
                            val prev = extensionIcons.put(extId, bmp)
                            if (prev == null) activeCallbacks?.onExtensionsChanged()
                        }
                    },
                    {}
                )
            } catch (_: Exception) {}
        }

        private fun registerUserExtension(ext: WebExtension) {
            if (ext.id == SHIELD_EXT_ID) return
            userExtensions[ext.id] = ext
            loadExtensionIcon(ext.id, ext.metaData.icon)
            ext.setActionDelegate(object : WebExtension.ActionDelegate {
                override fun onBrowserAction(
                    extension: WebExtension,
                    session: GeckoSession?,
                    action: WebExtension.Action
                ) {
                    if (session == null) {
                        userActions[extension.id] = action
                        if (!extensionIcons.containsKey(extension.id)) {
                            loadExtensionIcon(extension.id, action.icon)
                        }
                        activeCallbacks?.onExtensionsChanged()
                    }
                }

                override fun onPageAction(
                    extension: WebExtension,
                    session: GeckoSession?,
                    action: WebExtension.Action
                ) {
                    if (session == null && !userActions.containsKey(extension.id)) {
                        userActions[extension.id] = action
                        activeCallbacks?.onExtensionsChanged()
                    }
                }

                override fun onTogglePopup(
                    extension: WebExtension,
                    action: WebExtension.Action
                ): GeckoResult<GeckoSession> = openExtensionPopupSession(extension)

                override fun onOpenPopup(
                    extension: WebExtension,
                    action: WebExtension.Action
                ): GeckoResult<GeckoSession> = openExtensionPopupSession(extension)
            })

            ext.setTabDelegate(object : WebExtension.TabDelegate {
                override fun onNewTab(
                    source: WebExtension,
                    createDetails: WebExtension.CreateTabDetails
                ): GeckoResult<GeckoSession> {
                    if (createDetails.active == false || !canUseExtension(source)) return GeckoResult.fromValue(null)
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    val prevMs = lastExtTabOpenMs
                    if (nowMs - prevMs < 750L) return GeckoResult.fromValue(null)
                    lastExtTabOpenMs = nowMs
                    val rawUrl = createDetails.url.orEmpty().trim()
                    val lower = rawUrl.lowercase()
                    val allowed = rawUrl.isEmpty() ||
                        lower == "about:blank" ||
                        lower.startsWith("http://") ||
                        lower.startsWith("https://") ||
                        isExtensionUrl(source, rawUrl)
                    if (!allowed) {
                        return GeckoResult.fromValue(null)
                    }
                    val host = activeHost ?: return GeckoResult.fromValue(null)
                    val cb = activeCallbacks ?: return GeckoResult.fromValue(null)
                    val privateTab = cb.isCurrentTabPrivate()
                    val newId = cb.onOpenNewTabRequest(rawUrl, privateTab)
                    if (newId == 0L) return GeckoResult.fromValue(null)
                    val newSession = host.getOrCreateSession(
                        newId,
                        isPrivate = privateTab,
                        openImmediately = false,
                        initialTrackingProtection = cb.isProtectionEnabledForUrl(rawUrl, privateTab)
                    )
                    host.attachedTabId = newId
                    host.geckoView?.post {
                        if (host.sessions[newId] === newSession && host.attachedTabId == newId) {
                            newSession.setActive(true)
                            host.markActiveExtensionSession(newSession)
                            host.geckoView?.let { host.bindSessionToView(it, newSession) }
                        }
                    }
                    return GeckoResult.fromValue(newSession)
                }

                override fun onOpenOptionsPage(source: WebExtension) {
                    val url = source.metaData.optionsPageUrl?.takeIf { it.isNotBlank() } ?: return
                    if (canUseExtension(source) && isExtensionUrl(source, url)) activeCallbacks?.onOpenExtensionTab(url)
                }
            })
        }

        private fun openExtensionPopupSession(extension: WebExtension): GeckoResult<GeckoSession> {
            val rt = sharedRuntime ?: return GeckoResult.fromValue(null)
            val cb = activeCallbacks ?: return GeckoResult.fromValue(null)
            if (!canUseExtension(extension)) return GeckoResult.fromValue(null)
            val popupSession = GeckoSession(
                GeckoSessionSettings.Builder()
                    .usePrivateMode(cb.isCurrentTabPrivate())
                    .useTrackingProtection(false)
                    .build()
            )
            popupSession.contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onCloseRequest(session: GeckoSession) {
                    cb.onCloseExtensionPopup(session)
                }
            }
            popupSession.navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest
                ): GeckoResult<AllowOrDeny> {
                    val uri = request.uri
                    val lower = uri.lowercase()
                    if (lower.startsWith("http://") || lower.startsWith("https://")) {
                        if (request.hasUserGesture) {
                            cb.onOpenExtensionTab(uri)
                            cb.onCloseExtensionPopup(session)
                        }
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }
                    val allowed = lower == "about:blank" || isExtensionUrl(extension, uri)
                    return GeckoResult.fromValue(if (allowed) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
                }
            }
            popupSession.open(rt)
            val title = extension.metaData.name?.takeIf { it.isNotBlank() } ?: extension.id
            cb.onOpenExtensionPopup(extension.id, title, popupSession)
            return GeckoResult.fromValue(popupSession)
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
                        val allowedPriv = ext.metaData.allowedInPrivateBrowsing
                        android.util.Log.i("QuellDiag", "shield installed id=${ext.id} builtIn=${ext.isBuiltIn} priv=$allowedPriv")
                        if (!allowedPriv) {
                            rt.webExtensionController.setAllowedInPrivateBrowsing(ext, true).accept(
                                { updated ->
                                    android.util.Log.i("QuellDiag", "shield enabled in private browsing=${updated?.metaData?.allowedInPrivateBrowsing}")
                                },
                                { e ->
                                    android.util.Log.w("QuellDiag", "setAllowedInPrivateBrowsing failed: ${e?.message}")
                                }
                            )
                        }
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
                                                    latestStoreState?.let { pushStoreStateToPort(p, it) }
                                                    latestDarkConfig?.let { pushDarkConfigToPort(p, it) }
                                                    activeCallbacks?.onUserScriptsReady()
                                                }
                                                "script_status" -> {
                                                    if (shieldPort === p) obj.optJSONArray("failed")?.let { failures ->
                                                        android.util.Log.i("QuellDiag", "userscripts: registration errors=${failures.length()}")
                                                        activeCallbacks?.onUserScriptStatus(failures)
                                                    }
                                                }
                                                "translate_batch" -> {
                                                    if (shieldPort === p) {
                                                        val reqId = obj.optString("reqId")
                                                        val targetLang = obj.optString("targetLang", "ru")
                                                        val segments = obj.optJSONArray("segments")
                                                        val isPriv = obj.optBoolean("isPrivate", false)
                                                        if (reqId.isNotEmpty() && segments != null) {
                                                            activeCallbacks?.onTranslateBatch(reqId, targetLang, segments, isPriv)
                                                        }
                                                    }
                                                }
                                                "translate_done" -> {
                                                    if (shieldPort === p) {
                                                        activeCallbacks?.onTranslateDone(
                                                            obj.optBoolean("ok", false),
                                                            obj.optInt("count", 0),
                                                            obj.optString("targetLang", "ru")
                                                        )
                                                    }
                                                }
                                                "store_page_ready" -> {
                                                    if (obj.opt("isPrivate") !is Boolean) return
                                                    activeCallbacks?.onStorePageReady(obj.optString("url"), obj.optBoolean("isPrivate"))
                                                }
                                                "store_button_status" -> {
                                                    if (obj.opt("isPrivate") !is Boolean) return
                                                    val replaced = obj.optBoolean("replaced", false)
                                                    val pageUrl = obj.optString("url")
                                                    activeCallbacks?.onStoreButtonStatus(replaced, pageUrl, obj.optBoolean("isPrivate"))
                                                }
                                                "store_install_click" -> {
                                                    if (obj.opt("isPrivate") !is Boolean) return
                                                    val pageUrl = obj.optString("url")
                                                    activeCallbacks?.onStoreInstallClick(pageUrl, obj.optString("action"), obj.optBoolean("isPrivate"))
                                                }
                                                "autofill_form_detected" -> {
                                                    if (obj.opt("isPrivate") !is Boolean) return
                                                    val origin = obj.optString("origin")
                                                    if (origin.isNotEmpty()) {
                                                        activeCallbacks?.onAutofillFormState(
                                                            origin,
                                                            obj.optInt("webTab", -1),
                                                            obj.optString("docKey"),
                                                            obj.optString("stage"),
                                                            obj.optBoolean("focused", false),
                                                            obj.optBoolean("isPrivate")
                                                        )
                                                    }
                                                }
                                                "autofill_result" -> {
                                                    if (obj.opt("isPrivate") !is Boolean) return
                                                    activeCallbacks?.onAutofillResult(
                                                        obj.optString("request"),
                                                        obj.optString("status"),
                                                        obj.optBoolean("isPrivate")
                                                    )
                                                }
                                                "autofill_save_candidate" -> {
                                                    if (obj.opt("isPrivate") != false) return
                                                    val origin = obj.optString("origin")
                                                    val password = obj.optString("password")
                                                    if (origin.isNotEmpty() && password.isNotEmpty() && password.length <= 512) {
                                                        activeCallbacks?.onAutofillSaveCandidate(
                                                            origin,
                                                            obj.optString("username").take(256),
                                                            password,
                                                            false
                                                        )
                                                    }
                                                }
                                                "debug" -> {
                                                    val safe = stripControlsAndBidi(obj.optString("msg"), 240)
                                                    android.util.Log.i("QuellDiag", "ext: $safe")
                                                }
                                                "blocked" -> {
                                                    val count = obj.optLong("count", 0L).coerceIn(0L, 500L)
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
                                    latestDarkConfig?.let { pushDarkConfigToPort(port, it) }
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
                android.util.Log.i("QuellDiag", "pushShieldConfig ok")
            } catch (e: Exception) {
                android.util.Log.e("QuellDiag", "pushShieldConfig failed: ${e.message}", e)
            }
        }

        private fun pushDarkConfigToPort(port: WebExtension.Port?, config: JSONObject) {
            if (port == null) return
            try {
                port.postMessage(JSONObject().put("type", "dark_config").put("config", config))
                android.util.Log.i("QuellDiag", "pushDarkConfig en=${config.optBoolean("enabled")} eng=${config.optString("engine")} pre=${config.optString("preset")}")
            } catch (_: Exception) {}
        }

        private fun pushStoreStateToPort(port: WebExtension.Port?, state: JSONObject) {
            if (port == null) return
            try {
                val payload = JSONObject().put("type", "store_state").put("state", state)
                port.postMessage(payload)
            } catch (e: Exception) {
                android.util.Log.w("QuellDiag", "pushStoreState failed: ${e.message}")
            }
        }
    }
}
