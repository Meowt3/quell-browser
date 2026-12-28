package org.quell.browser.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct JNI bridge to `libquell_core.so` (Rust workspace: adblock-net, core-storage,
 * omnibox-sec, memory-governor, ffi-bridge). Uses raw UTF-8 ByteArray across JNI so
 * 4-byte emoji and full Unicode never trigger ART Modified-UTF-8 CheckJNI aborts.
 */
object NativeCore {
    init {
        System.loadLibrary("quell_core")
    }

    @JvmStatic
    external fun nativeOpen(dbPathUtf8: ByteArray): Long

    @JvmStatic
    external fun nativeDispatch(handle: Long, cmdJsonUtf8: ByteArray): ByteArray

    @JvmStatic
    external fun nativeClose(handle: Long)
}

data class TabRecord(
    val id: Long,
    val url: String?,
    val title: String,
    val isPrivate: Boolean,
    val isActive: Boolean,
    val sessionState: String?,
    val scrollY: Double
)

data class BrowserPreferences(
    val engine: String,
    val privateEngine: String,
    val pauseHistory: Boolean,
    val pinned: Set<String>
)

data class LibraryItem(val id: Long, val text: String, val url: String?, val updatedMs: Long)

data class PageLibraryState(val bookmarked: Boolean, val readingId: Long?)

data class BookmarkRecord(
    val id: Long,
    val url: String,
    val title: String,
    val folder: String,
    val createdMs: Long
)

data class HistoryRecord(
    val id: Long,
    val url: String,
    val title: String,
    val visitCount: Long,
    val lastVisitMs: Long
)

data class SuggestionItem(
    val url: String,
    val title: String,
    val source: String
)

data class ShieldState(
    val enabled: Boolean,
    val hostWhitelisted: Boolean,
    val totalBlocked: Long,
    val ruleCount: Int,
    val exportJson: JSONObject
)

sealed class EngineEffect {
    data class ActivateOrRestore(val tabId: Long) : EngineEffect()
    data class Deactivate(val tabId: Long) : EngineEffect()
    data class EvictAndClose(val tabId: Long) : EngineEffect()
}

data class ThemeConfig(
    val theme: String = "dark",
    val accent: String = "#ffffff",
    val barPosition: String = "top",
    val uiAlpha: Float = 0.70f,
    val wpDim: Float = 0.0f,
    val wallpaperPath: String? = null,
    val speedDialMode: String = "off",
    val tabsView: String = "list",
    val autoHideToolbar: Boolean = true
)

data class PrivacyConfig(
    val httpsOnly: Boolean = true,
    val resistFingerprinting: Boolean = false,
    val privateHideHistorySuggestions: Boolean = true
)

data class DownloadRecord(
    val id: Long,
    val url: String,
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
    val status: String,
    val localPath: String?,
    val createdMs: Long
)

data class StoreInputResult(
    val kind: String, // "amo_slug" | "amo_direct_xpi" | "chrome_id" | "invalid"
    val value: String
)

data class XpiInspectReport(
    val extId: String,
    val name: String,
    val version: String,
    val manifestVersion: Int,
    val permissions: List<String>,
    val sha256Hex: String,
    val sha256Verified: Boolean,
    val warnings: List<String>
)

data class CrxConversionReport(
    val chromeId: String,
    val geckoId: String,
    val name: String,
    val version: String,
    val manifestVersion: Int,
    val permissions: List<String>,
    val signatureVerified: Boolean,
    val proofCount: Int,
    val compatibility: String,
    val unsupportedApis: List<String>,
    val warnings: List<String>,
    val outputXpiPath: String
)

data class ExtensionRecord(
    val extId: String,
    val name: String,
    val version: String,
    val source: String, // "amo" | "crx" | "local_xpi"
    val enabled: Boolean,
    val convertedFromCrx: Boolean,
    val compatibility: String,
    val warnings: List<String>,
    val localPath: String?,
    val storeKey: String? = null,
    val installedMs: Long = 0L
)

data class BootstrapState(
    val activeTab: TabRecord,
    val tabCount: Int,
    val preset: String,
    val geckoConfigYaml: String,
    val theme: ThemeConfig,
    val privacy: PrivacyConfig,
    val shieldEnabled: Boolean,
    val shieldTotalBlocked: Long,
    val shieldRuleCount: Int,
    val filtersUpdatedMs: Long,
    val closedTabCount: Int,
    val shieldExportJson: JSONObject
)

data class NavigationResult(
    val kind: String, // "open_url" | "search" | "blocked"
    val url: String?,
    val reason: String?,
    val effects: List<EngineEffect>
)

class BrowserCore(dbPath: String) {
    private var handle: Long = NativeCore.nativeOpen(dbPath.toByteArray(Charsets.UTF_8))

    init {
        require(handle != 0L) { "Failed to initialize Rust QuellCore at $dbPath" }
    }

    @Synchronized
    fun isOpen(): Boolean = handle != 0L

    @Synchronized
    private fun dispatch(cmd: JSONObject): JSONObject {
        val h = handle
        if (h == 0L) {
            throw IllegalStateException("Rust core already closed")
        }
        val rawBytes = NativeCore.nativeDispatch(h, cmd.toString().toByteArray(Charsets.UTF_8))
        val env = JSONObject(String(rawBytes, Charsets.UTF_8))
        if (!env.optBoolean("ok", false)) {
            throw IllegalStateException("Rust core error: ${env.optString("error", "unknown")}")
        }
        return env.optJSONObject("data") ?: JSONObject()
    }

    fun inspectScript(code: String): JSONObject =
        dispatch(JSONObject().put("cmd", "inspect_script").put("code", code)).getJSONObject("result")

    fun listScripts(runtime: Boolean = false, id: Long? = null): JSONArray =
        dispatch(JSONObject().put("cmd", "list_scripts").put("runtime", runtime).put("id", id)).getJSONArray("result")

    fun installScript(code: String, source: String, replace: Long?): Long {
        return dispatch(JSONObject().put("cmd", "install_script").put("code", code)
            .put("source", source).put("replace", replace ?: JSONObject.NULL)).getLong("result")
    }

    fun changeScript(id: Long, enabled: Boolean?) {
        val command = if (enabled == null) "delete_script" else "toggle_script"
        dispatch(JSONObject().put("cmd", command).put("id", id).apply {
            if (enabled != null) put("enabled", enabled)
        })
    }

    fun bootstrap(): BootstrapState {
        val data = dispatch(JSONObject().put("cmd", "bootstrap"))
        val theme = data.getJSONObject("theme")
        val privacy = data.optJSONObject("privacy") ?: JSONObject()
        return BootstrapState(
            activeTab = parseTab(data.getJSONObject("active_tab")),
            tabCount = data.optInt("tab_count", 1),
            preset = data.optString("preset", "min_ram"),
            geckoConfigYaml = data.getString("gecko_config_yaml"),
            theme = parseTheme(theme),
            privacy = parsePrivacy(privacy),
            shieldEnabled = data.optBoolean("shield_enabled", true),
            shieldTotalBlocked = data.optLong("shield_total_blocked", 0L),
            shieldRuleCount = data.optInt("shield_rule_count", 0),
            filtersUpdatedMs = data.optLong("filters_updated_ms", 0L),
            closedTabCount = data.optInt("closed_tab_count", 0),
            shieldExportJson = data.optJSONObject("shield_export") ?: JSONObject()
        )
    }

    fun resolveAndNavigate(tabId: Long, rawInput: String): NavigationResult {
        val data = dispatch(
            JSONObject()
                .put("cmd", "resolve_and_navigate")
                .put("tab_id", tabId)
                .put("raw_input", rawInput)
        )
        val resolved = data.getJSONObject("resolved")
        return NavigationResult(
            kind = resolved.getString("kind"),
            url = if (!resolved.isNull("url")) resolved.getString("url") else null,
            reason = if (!resolved.isNull("reason")) resolved.getString("reason") else null,
            effects = parseEffects(data.optJSONArray("effects"))
        )
    }

    fun recordNavigation(tabId: Long, url: String, title: String) {
        dispatch(
            JSONObject()
                .put("cmd", "record_navigation")
                .put("tab_id", tabId)
                .put("url", url)
                .put("title", title)
        )
    }

    fun querySuggestions(prefix: String, limit: Int = 8, includeHistory: Boolean = true): List<SuggestionItem> {
        val data = dispatch(
            JSONObject()
                .put("cmd", "query_suggestions")
                .put("prefix", prefix)
                .put("limit", limit)
                .put("include_history", includeHistory)
        )
        val arr = data.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<SuggestionItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                SuggestionItem(
                    url = o.getString("url"),
                    title = o.getString("title"),
                    source = o.getString("source")
                )
            )
        }
        return out
    }

    fun createTab(
        isPrivate: Boolean = false,
        isPopup: Boolean = false,
        initialUrl: String? = null
    ): Pair<TabRecord, List<EngineEffect>> {
        val cmd = JSONObject()
            .put("cmd", "create_tab")
            .put("is_private", isPrivate)
            .put("is_popup", isPopup)
        if (!initialUrl.isNullOrBlank()) {
            cmd.put("initial_url", initialUrl)
        }
        val data = dispatch(cmd)
        val tab = parseTab(data.getJSONObject("active_tab"))
        return tab to parseEffects(data.optJSONArray("effects"))
    }

    fun markTabEvicted(tabId: Long) {
        dispatch(JSONObject().put("cmd", "mark_tab_evicted").put("tab_id", tabId))
    }

    fun selectTab(tabId: Long): Pair<TabRecord?, List<EngineEffect>> {
        val data = dispatch(JSONObject().put("cmd", "select_tab").put("tab_id", tabId))
        val tab = if (data.isNull("active_tab")) null else parseTab(data.getJSONObject("active_tab"))
        return tab to parseEffects(data.optJSONArray("effects"))
    }

    fun closeTab(tabId: Long): Pair<TabRecord?, List<EngineEffect>> {
        val data = dispatch(JSONObject().put("cmd", "close_tab").put("tab_id", tabId))
        val tab = if (data.isNull("active_tab")) null else parseTab(data.getJSONObject("active_tab"))
        return tab to parseEffects(data.optJSONArray("effects"))
    }

    fun siteTabCount(): Int = dispatch(JSONObject().put("cmd", "site_tab_count")).getInt("count")

    fun listTabs(includePrivate: Boolean = false, sitesOnly: Boolean = false): List<TabRecord> {
        val data = dispatch(JSONObject().put("cmd", "list_tabs").put("include_private", includePrivate)
            .put("sites_only", sitesOnly))
        val arr = data.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<TabRecord>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(parseTab(arr.getJSONObject(i)))
        }
        return out
    }

    fun saveTabState(tabId: Long, sessionState: String?, scrollY: Double) {
        val cmd = JSONObject()
            .put("cmd", "save_tab_state")
            .put("tab_id", tabId)
            .put("scroll_y", scrollY)
        if (sessionState != null) cmd.put("session_state", sessionState) else cmd.put("session_state", JSONObject.NULL)
        dispatch(cmd)
    }

    fun setTabFlags(
        tabId: Long,
        isPlayingAudio: Boolean? = null,
        hasUnsavedDraft: Boolean? = null,
        keepAwake: Boolean? = null
    ) {
        val cmd = JSONObject()
            .put("cmd", "set_tab_flags")
            .put("tab_id", tabId)
        if (isPlayingAudio != null) cmd.put("is_playing_audio", isPlayingAudio)
        if (hasUnsavedDraft != null) cmd.put("has_unsaved_draft", hasUnsavedDraft)
        if (keepAwake != null) cmd.put("keep_awake", keepAwake)
        dispatch(cmd)
    }

    fun onTrimMemory(): List<EngineEffect> {
        val data = dispatch(JSONObject().put("cmd", "on_trim_memory"))
        return parseEffects(data.optJSONArray("effects"))
    }

    fun setRamPreset(preset: String): String {
        val data = dispatch(JSONObject().put("cmd", "set_ram_preset").put("preset", preset))
        return data.getString("yaml")
    }

    fun checkAdblock(url: String, pageUrl: String?, isPrivate: Boolean = false): Pair<Boolean, Long> {
        val cmd = JSONObject()
            .put("cmd", "check_adblock")
            .put("url", url)
            .put("is_private", isPrivate)
        if (pageUrl != null) cmd.put("page_url", pageUrl)
        val data = dispatch(cmd)
        val blocked = data.getJSONObject("outcome").optBoolean("blocked", false)
        val total = data.optLong("total_blocked", 0L)
        return blocked to total
    }

    fun checkNavigation(
        url: String,
        triggerUrl: String?,
        isPopup: Boolean,
        isPrivate: Boolean = false
    ): Pair<Boolean, Long> {
        val cmd = JSONObject()
            .put("cmd", "check_navigation")
            .put("url", url)
            .put("is_popup", isPopup)
            .put("is_private", isPrivate)
        if (triggerUrl != null) cmd.put("trigger_url", triggerUrl)
        val data = dispatch(cmd)
        val blocked = data.getJSONObject("outcome").optBoolean("blocked", false)
        val total = data.optLong("total_blocked", 0L)
        return blocked to total
    }

    fun getShieldState(host: String? = null): ShieldState {
        val cmd = JSONObject().put("cmd", "get_shield_state")
        if (host != null) cmd.put("host", host)
        return parseShieldState(dispatch(cmd))
    }

    fun toggleShieldGlobal(): ShieldState =
        parseShieldState(dispatch(JSONObject().put("cmd", "toggle_shield_global")))

    fun toggleShieldSite(host: String): ShieldState =
        parseShieldState(dispatch(JSONObject().put("cmd", "toggle_shield_site").put("host", host)))

    fun recordShieldBlocked(count: Long): Long {
        val data = dispatch(JSONObject().put("cmd", "record_shield_blocked").put("count", count))
        return data.optLong("total_blocked", 0L)
    }

    fun preferences(): BrowserPreferences {
        val prefs = dispatch(JSONObject().put("cmd", "get_preferences")).getJSONObject("preferences")
        val pinned = prefs.getJSONArray("pinned")
        return BrowserPreferences(
            engine = prefs.optString("engine", "duck_duck_go"),
            privateEngine = prefs.optString("private_engine", prefs.optString("engine", "duck_duck_go")),
            pauseHistory = prefs.optBoolean("pause_history", false),
            pinned = List(pinned.length()) { pinned.getString(it) }.toSet()
        )
    }

    fun setSearchEngine(engine: String, isPrivate: Boolean = false) {
        dispatch(
            JSONObject()
                .put("cmd", "set_search_engine")
                .put("engine", engine)
                .put("is_private", isPrivate)
        )
    }

    fun pauseHistory(paused: Boolean) {
        dispatch(JSONObject().put("cmd", "pause_history").put("paused", paused))
    }

    fun pinExtension(id: String, pinned: Boolean) {
        dispatch(JSONObject().put("cmd", "pin_extension").put("ext_id", id).put("pinned", pinned))
    }

    fun library(reading: Boolean, query: String): List<LibraryItem> {
        val result = dispatch(JSONObject().put("cmd", "library").put("reading", reading).put("query", query))
        val items = result.getJSONArray("items")
        return List(items.length()) { index ->
            val item = items.getJSONObject(index)
            LibraryItem(item.getLong("id"), item.getString("text"),
                if (item.isNull("url")) null else item.getString("url"), item.getLong("updated_ms"))
        }
    }

    fun saveNote(id: Long?, text: String) {
        dispatch(JSONObject().put("cmd", "save_note").put("id", id ?: JSONObject.NULL).put("text", text))
    }

    fun saveReading() {
        dispatch(JSONObject().put("cmd", "save_reading"))
    }

    fun removeLibrary(id: Long) {
        dispatch(JSONObject().put("cmd", "remove_library").put("id", id))
    }

    fun pageState(url: String): PageLibraryState {
        val state = dispatch(JSONObject().put("cmd", "get_page_state").put("url", url)).getJSONObject("state")
        return PageLibraryState(
            bookmarked = state.optBoolean("bookmarked", false),
            readingId = if (state.isNull("reading_id")) null else state.optLong("reading_id")
        )
    }

    fun toggleBookmark(url: String, title: String): Boolean {
        val data = dispatch(
            JSONObject()
                .put("cmd", "toggle_bookmark")
                .put("url", url)
                .put("title", title)
        )
        return data.optBoolean("saved", false)
    }

    fun listBookmarks(limit: Int = 50): List<BookmarkRecord> {
        val data = dispatch(JSONObject().put("cmd", "list_bookmarks").put("limit", limit))
        val arr = data.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<BookmarkRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                BookmarkRecord(
                    id = o.getLong("id"),
                    url = o.getString("url"),
                    title = o.optString("title", ""),
                    folder = o.optString("folder", "default"),
                    createdMs = o.optLong("created_ms", 0L)
                )
            )
        }
        return out
    }

    fun listHistory(query: String = "", limit: Int = 50): List<HistoryRecord> {
        val data = dispatch(
            JSONObject()
                .put("cmd", "list_history")
                .put("query", query)
                .put("limit", limit)
        )
        val arr = data.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<HistoryRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                HistoryRecord(
                    id = o.getLong("id"),
                    url = o.getString("url"),
                    title = o.optString("title", ""),
                    visitCount = o.optLong("visit_count", 1L),
                    lastVisitMs = o.optLong("last_visit_ms", 0L)
                )
            )
        }
        return out
    }

    fun clearHistory() {
        dispatch(JSONObject().put("cmd", "clear_history"))
    }

    fun updateTheme(cfg: ThemeConfig): ThemeConfig {
        val body = JSONObject()
            .put("theme", cfg.theme)
            .put("accent", cfg.accent)
            .put("bar_position", cfg.barPosition)
            .put("ui_alpha", cfg.uiAlpha.toDouble())
            .put("wp_dim", cfg.wpDim.toDouble())
            .put("speed_dial_mode", cfg.speedDialMode)
            .put("tabs_view", cfg.tabsView)
            .put("auto_hide_toolbar", cfg.autoHideToolbar)
        if (cfg.wallpaperPath != null) body.put("wallpaper_path", cfg.wallpaperPath) else body.put("wallpaper_path", JSONObject.NULL)
        val data = dispatch(JSONObject().put("cmd", "update_theme").put("config", body))
        return parseTheme(data.getJSONObject("config"))
    }

    fun getPrivacy(): PrivacyConfig {
        val data = dispatch(JSONObject().put("cmd", "get_privacy"))
        return parsePrivacy(data.getJSONObject("config"))
    }

    fun updatePrivacy(cfg: PrivacyConfig): PrivacyConfig {
        val body = JSONObject()
            .put("https_only", cfg.httpsOnly)
            .put("resist_fingerprinting", cfg.resistFingerprinting)
            .put("private_hide_history_suggestions", cfg.privateHideHistorySuggestions)
        val data = dispatch(JSONObject().put("cmd", "update_privacy").put("config", body))
        return parsePrivacy(data.getJSONObject("config"))
    }

    fun closeAllPrivateTabs(): Pair<TabRecord?, List<EngineEffect>> {
        val data = dispatch(JSONObject().put("cmd", "close_all_private_tabs"))
        val tab = if (data.isNull("active_tab")) null else parseTab(data.getJSONObject("active_tab"))
        return tab to parseEffects(data.optJSONArray("effects"))
    }

    fun listClosedTabs(): List<TabRecord> {
        val data = dispatch(JSONObject().put("cmd", "list_closed_tabs"))
        val arr = data.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<TabRecord>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(parseTab(arr.getJSONObject(i)))
        }
        return out
    }

    fun restoreClosedTab(tabId: Long): Pair<TabRecord?, List<EngineEffect>> {
        val data = dispatch(JSONObject().put("cmd", "restore_closed_tab").put("tab_id", tabId))
        val tab = if (data.isNull("active_tab")) null else parseTab(data.getJSONObject("active_tab"))
        return tab to parseEffects(data.optJSONArray("effects"))
    }

    fun addDownload(url: String, filename: String, mimeType: String, sizeBytes: Long, status: String): DownloadRecord {
        val data = dispatch(
            JSONObject()
                .put("cmd", "add_download")
                .put("url", url)
                .put("filename", filename)
                .put("mime_type", mimeType)
                .put("size_bytes", sizeBytes)
                .put("status", status)
        )
        return parseDownload(data.getJSONObject("item"))
    }

    fun listDownloads(limit: Int = 50): List<DownloadRecord> {
        val data = dispatch(JSONObject().put("cmd", "list_downloads").put("limit", limit))
        val arr = data.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<DownloadRecord>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(parseDownload(arr.getJSONObject(i)))
        }
        return out
    }

    fun clearDownloads() {
        dispatch(JSONObject().put("cmd", "clear_downloads"))
    }

    fun clearAllBrowserData() {
        dispatch(JSONObject().put("cmd", "clear_all_browser_data"))
    }

    fun reloadFilterLists(paths: List<String>): ShieldState {
        val arr = JSONArray()
        for (p in paths) arr.put(p)
        return parseShieldState(dispatch(JSONObject().put("cmd", "reload_filter_lists").put("paths", arr)))
    }

    fun parseExtensionInput(raw: String): StoreInputResult {
        val data = dispatch(JSONObject().put("cmd", "parse_extension_input").put("raw", raw))
        val p = data.getJSONObject("parsed")
        val kind = p.getString("kind")
        val value = when (kind) {
            "amo_slug" -> p.optString("slug", "")
            "amo_direct_xpi" -> p.optString("url", "")
            "chrome_id" -> p.optString("id", "")
            else -> p.optString("reason", "Неверный формат")
        }
        return StoreInputResult(kind, value)
    }

    fun inspectXpi(xpiPath: String, expectedSha256: String? = null): XpiInspectReport {
        val cmd = JSONObject().put("cmd", "inspect_xpi").put("xpi_path", xpiPath)
        if (!expectedSha256.isNullOrBlank()) cmd.put("expected_sha256", expectedSha256)
        val r = dispatch(cmd).getJSONObject("report")
        return XpiInspectReport(
            extId = r.getString("ext_id"),
            name = r.optString("name", "Расширение"),
            version = r.optString("version", "0.0.0"),
            manifestVersion = r.optInt("manifest_version", 2),
            permissions = parseStringList(r.optJSONArray("permissions")),
            sha256Hex = r.optString("sha256_hex", ""),
            sha256Verified = r.optBoolean("sha256_verified", false),
            warnings = parseStringList(r.optJSONArray("warnings"))
        )
    }

    fun verifyAndConvertCrx(crxPath: String, outDir: String, storeId: String? = null): CrxConversionReport {
        val r = dispatch(
            JSONObject()
                .put("cmd", "verify_and_convert_crx")
                .put("crx_path", crxPath)
                .put("out_dir", outDir)
                .put("store_id", storeId)
        ).getJSONObject("report")
        return CrxConversionReport(
            chromeId = r.getString("chrome_id"),
            geckoId = r.getString("gecko_id"),
            name = r.optString("name", r.getString("chrome_id")),
            version = r.optString("version", "1.0.0"),
            manifestVersion = r.optInt("manifest_version", 3),
            permissions = parseStringList(r.optJSONArray("permissions")),
            signatureVerified = r.optBoolean("signature_verified", false),
            proofCount = r.optInt("proof_count", 0),
            compatibility = r.optString("compatibility", "partial"),
            unsupportedApis = parseStringList(r.optJSONArray("unsupported_apis")),
            warnings = parseStringList(r.optJSONArray("warnings")),
            outputXpiPath = r.getString("output_xpi_path")
        )
    }

    fun upsertExtension(record: ExtensionRecord): Pair<List<ExtensionRecord>, String> {
        val warns = JSONArray()
        for (w in record.warnings) warns.put(w)
        val recObj = JSONObject()
            .put("ext_id", record.extId)
            .put("name", record.name)
            .put("version", record.version)
            .put("source", record.source)
            .put("enabled", record.enabled)
            .put("converted_from_crx", record.convertedFromCrx)
            .put("compatibility", record.compatibility)
            .put("warnings", warns)
            .put("local_path", record.localPath ?: JSONObject.NULL)
            .put("store_key", record.storeKey ?: JSONObject.NULL)
            .put("installed_ms", record.installedMs)
        return parseExtensionsResponse(dispatch(JSONObject().put("cmd", "upsert_extension").put("record", recObj)))
    }

    fun listExtensions(): Pair<List<ExtensionRecord>, String> =
        parseExtensionsResponse(dispatch(JSONObject().put("cmd", "list_extensions")))

    fun setExtensionEnabled(extId: String, enabled: Boolean): Pair<List<ExtensionRecord>, String> =
        parseExtensionsResponse(
            dispatch(
                JSONObject()
                    .put("cmd", "set_extension_enabled")
                    .put("ext_id", extId)
                    .put("enabled", enabled)
            )
        )

    fun removeExtension(extId: String): Pair<List<ExtensionRecord>, String> =
        parseExtensionsResponse(dispatch(JSONObject().put("cmd", "remove_extension").put("ext_id", extId)))

    private fun parseExtensionsResponse(data: JSONObject): Pair<List<ExtensionRecord>, String> {
        val arr = data.optJSONArray("items")
        val out = ArrayList<ExtensionRecord>(arr?.length() ?: 0)
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    ExtensionRecord(
                        extId = o.getString("ext_id"),
                        name = o.optString("name", o.getString("ext_id")),
                        version = o.optString("version", ""),
                        source = o.optString("source", "amo"),
                        enabled = o.optBoolean("enabled", true),
                        convertedFromCrx = o.optBoolean("converted_from_crx", false),
                        compatibility = o.optString("compatibility", "full"),
                        warnings = parseStringList(o.optJSONArray("warnings")),
                        localPath = if (o.isNull("local_path")) null else o.optString("local_path"),
                        storeKey = if (o.isNull("store_key")) null else o.optString("store_key"),
                        installedMs = o.optLong("installed_ms", 0L)
                    )
                )
            }
        }
        return out to data.optString("gecko_config_yaml", "")
    }

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    @Synchronized
    fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            NativeCore.nativeClose(h)
        }
    }

    private fun parseTheme(o: JSONObject): ThemeConfig = ThemeConfig(
        theme = o.optString("theme", "dark"),
        accent = o.optString("accent", "#ffffff"),
        barPosition = o.optString("bar_position", "top"),
        uiAlpha = o.optDouble("ui_alpha", 0.70).toFloat(),
        wpDim = o.optDouble("wp_dim", 0.0).toFloat(),
        wallpaperPath = if (o.isNull("wallpaper_path")) null else o.optString("wallpaper_path"),
        speedDialMode = o.optString("speed_dial_mode", "off"),
        tabsView = o.optString("tabs_view", "list"),
        autoHideToolbar = o.optBoolean("auto_hide_toolbar", true)
    )

    private fun parsePrivacy(o: JSONObject): PrivacyConfig = PrivacyConfig(
        httpsOnly = o.optBoolean("https_only", true),
        resistFingerprinting = o.optBoolean("resist_fingerprinting", false),
        privateHideHistorySuggestions = o.optBoolean("private_hide_history_suggestions", true)
    )

    private fun parseDownload(o: JSONObject): DownloadRecord = DownloadRecord(
        id = o.getLong("id"),
        url = o.getString("url"),
        filename = o.optString("filename", "download"),
        mimeType = o.optString("mime_type", ""),
        sizeBytes = o.optLong("size_bytes", 0L),
        status = o.optString("status", "queued"),
        localPath = if (o.isNull("local_path")) null else o.optString("local_path"),
        createdMs = o.optLong("created_ms", 0L)
    )

    private fun parseShieldState(o: JSONObject): ShieldState = ShieldState(
        enabled = o.optBoolean("enabled", true),
        hostWhitelisted = o.optBoolean("host_whitelisted", false),
        totalBlocked = o.optLong("total_blocked", 0L),
        ruleCount = o.optInt("rule_count", 0),
        exportJson = o.optJSONObject("export") ?: JSONObject()
    )

    private fun parseTab(o: JSONObject): TabRecord = TabRecord(
        id = o.getLong("id"),
        url = if (o.isNull("url")) null else o.optString("url"),
        title = o.optString("title", ""),
        isPrivate = o.optBoolean("is_private", false),
        isActive = o.optBoolean("is_active", false),
        sessionState = if (o.isNull("session_state")) null else o.optString("session_state"),
        scrollY = o.optDouble("scroll_y", 0.0)
    )

    fun getTranslateTarget(): Pair<String, List<Pair<String, String>>> {
        val data = dispatch(JSONObject().put("cmd", "get_translate_target"))
        return parseTranslateTarget(data)
    }

    fun setTranslateTarget(lang: String): Pair<String, List<Pair<String, String>>> {
        val data = dispatch(
            JSONObject()
                .put("cmd", "set_translate_target")
                .put("lang", lang)
        )
        return parseTranslateTarget(data)
    }

    fun planTranslation(targetLang: String, segments: JSONArray): JSONObject {
        val data = dispatch(
            JSONObject()
                .put("cmd", "plan_translation")
                .put("target_lang", targetLang)
                .put("segments", segments)
        )
        return data.getJSONObject("plan")
    }

    fun applyTranslationResponse(
        targetLang: String,
        items: JSONArray,
        rawJson: String,
        isPrivate: Boolean
    ): JSONObject {
        val data = dispatch(
            JSONObject()
                .put("cmd", "apply_translation_response")
                .put("target_lang", targetLang)
                .put("items", items)
                .put("raw_json", rawJson)
                .put("is_private", isPrivate)
        )
        return data.getJSONObject("applied")
    }

    private fun parseTranslateTarget(data: JSONObject): Pair<String, List<Pair<String, String>>> {
        val lang = data.optString("lang", "ru")
        val arr = data.optJSONArray("languages")
        val list = ArrayList<Pair<String, String>>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(o.getString("code") to o.getString("label"))
            }
        }
        return lang to list
    }

    private fun parseEffects(arr: JSONArray?): List<EngineEffect> {
        if (arr == null) return emptyList()
        val out = ArrayList<EngineEffect>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            val id = e.getLong("tab_id")
            when (e.getString("effect")) {
                "activate_or_restore" -> out.add(EngineEffect.ActivateOrRestore(id))
                "deactivate" -> out.add(EngineEffect.Deactivate(id))
                "evict_and_close" -> out.add(EngineEffect.EvictAndClose(id))
            }
        }
        return out
    }
}
