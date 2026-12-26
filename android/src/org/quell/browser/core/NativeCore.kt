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
    val tabsView: String = "list"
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
            url = if (resolved.has("url")) resolved.getString("url") else null,
            reason = if (resolved.has("reason")) resolved.getString("reason") else null,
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

    fun listTabs(includePrivate: Boolean = false): List<TabRecord> {
        val data = dispatch(JSONObject().put("cmd", "list_tabs").put("include_private", includePrivate))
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
        tabsView = o.optString("tabs_view", "list")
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
