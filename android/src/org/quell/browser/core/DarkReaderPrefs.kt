package org.quell.browser.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Built-in Quell Dark Reader preferences & per-site exclusion manager.
 * Zero idle overhead when disabled; synced live to quell_shield over native messaging.
 */
object DarkReaderPrefs {
    private const val PREFS = "quell_app_prefs"
    private const val KEY_ENABLED = "dark_reader_enabled"
    private const val KEY_ENGINE = "dark_reader_engine"   // "dynamic" | "filter"
    private const val KEY_PRESET = "dark_reader_preset"   // "standard" | "amoled" | "warm"
    private const val KEY_EXCLUDED = "dark_reader_excluded"

    const val ENGINE_DYNAMIC = "dynamic"
    const val ENGINE_FILTER = "filter"

    const val PRESET_STANDARD = "standard"
    const val PRESET_AMOLED = "amoled"
    const val PRESET_WARM = "warm"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun engine(context: Context): String =
        when (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ENGINE, ENGINE_DYNAMIC)) {
            ENGINE_FILTER -> ENGINE_FILTER
            else -> ENGINE_DYNAMIC
        }

    fun setEngine(context: Context, value: String) {
        val norm = if (value == ENGINE_FILTER) ENGINE_FILTER else ENGINE_DYNAMIC
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ENGINE, norm).apply()
    }

    fun preset(context: Context): String =
        when (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PRESET, PRESET_STANDARD)) {
            PRESET_AMOLED -> PRESET_AMOLED
            PRESET_WARM -> PRESET_WARM
            else -> PRESET_STANDARD
        }

    fun setPreset(context: Context, value: String) {
        val norm = when (value) {
            PRESET_AMOLED -> PRESET_AMOLED
            PRESET_WARM -> PRESET_WARM
            else -> PRESET_STANDARD
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PRESET, norm).apply()
    }

    fun excludedHosts(context: Context): Set<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_EXCLUDED, emptySet()) ?: emptySet()
        return raw.map { normalizeHost(it) }.filter { it.isNotEmpty() }.toSet()
    }

    fun isHostExcluded(context: Context, host: String): Boolean {
        val norm = normalizeHost(host)
        if (norm.isEmpty()) return false
        return norm in excludedHosts(context)
    }

    fun toggleHostExcluded(context: Context, host: String): Boolean {
        val norm = normalizeHost(host)
        if (norm.isEmpty()) return false
        val next = excludedHosts(context).toMutableSet()
        val excludedNow = if (norm in next) {
            next.remove(norm)
            false
        } else {
            next.add(norm)
            true
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_EXCLUDED, next).apply()
        return excludedNow
    }

    fun normalizeHost(raw: String): String =
        raw.trim().lowercase(Locale.ROOT).removePrefix("www.").trimEnd('.')

    fun toJson(context: Context): JSONObject {
        val arr = JSONArray()
        for (h in excludedHosts(context).sorted()) arr.put(h)
        return JSONObject()
            .put("enabled", isEnabled(context))
            .put("engine", engine(context))
            .put("preset", preset(context))
            .put("excluded", arr)
    }
}
