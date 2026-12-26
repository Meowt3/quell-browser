package org.quell.browser.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct JNI bridge to `libquell_core.so` (Rust workspace: core-storage, omnibox-sec,
 * memory-governor, ffi-bridge). Uses raw UTF-8 ByteArray across JNI so 4-byte emoji
 * and full Unicode never trigger ART Modified-UTF-8 CheckJNI aborts. Zero demo data.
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

data class SuggestionItem(
    val url: String,
    val title: String,
    val source: String
)

sealed class EngineEffect {
    data class ActivateOrRestore(val tabId: Long) : EngineEffect()
    data class Deactivate(val tabId: Long) : EngineEffect()
    data class EvictAndClose(val tabId: Long) : EngineEffect()
}

data class BootstrapState(
    val activeTab: TabRecord,
    val tabCount: Int,
    val geckoConfigYaml: String,
    val themeMode: String,
    val barPosition: String,
    val uiAlpha: Float,
    val wpDim: Float,
    val wallpaperPath: String?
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
        return BootstrapState(
            activeTab = parseTab(data.getJSONObject("active_tab")),
            tabCount = data.optInt("tab_count", 1),
            geckoConfigYaml = data.getString("gecko_config_yaml"),
            themeMode = theme.optString("theme", "dark"),
            barPosition = theme.optString("bar_position", "top"),
            uiAlpha = theme.optDouble("ui_alpha", 0.70).toFloat(),
            wpDim = theme.optDouble("wp_dim", 0.0).toFloat(),
            wallpaperPath = if (theme.isNull("wallpaper_path")) null else theme.optString("wallpaper_path")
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

    fun querySuggestions(prefix: String, limit: Int = 8): List<SuggestionItem> {
        val data = dispatch(
            JSONObject()
                .put("cmd", "query_suggestions")
                .put("prefix", prefix)
                .put("limit", limit)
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

    fun createTab(isPrivate: Boolean = false): Pair<TabRecord, List<EngineEffect>> {
        val data = dispatch(JSONObject().put("cmd", "create_tab").put("is_private", isPrivate))
        val tab = parseTab(data.getJSONObject("active_tab"))
        return tab to parseEffects(data.optJSONArray("effects"))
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

    fun onTrimMemory(): List<EngineEffect> {
        val data = dispatch(JSONObject().put("cmd", "on_trim_memory"))
        return parseEffects(data.optJSONArray("effects"))
    }

    @Synchronized
    fun close() {
        val h = handle
        if (h != 0L) {
            handle = 0L
            NativeCore.nativeClose(h)
        }
    }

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
