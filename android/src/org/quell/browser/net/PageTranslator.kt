package org.quell.browser.net

import org.json.JSONArray
import org.quell.browser.core.BrowserCore
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * Executes Rust-planned translation POST batches strictly over HTTPS (no cookies, no referrer)
 * and feeds raw GTX JSON responses back into Rust for `<div id="K">` extraction & LRU caching.
 */
object PageTranslator {
    private const val MAX_RESPONSE_BYTES = 512 * 1024
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 15_000

    data class BatchResult(
        val translations: JSONArray,
        val detectedLang: String?
    )

    fun translateSegments(
        core: BrowserCore,
        targetLang: String,
        segments: JSONArray,
        isPrivate: Boolean
    ): BatchResult {
        val plan = core.planTranslation(targetLang, segments)
        val out = JSONArray()
        val immediate = plan.optJSONArray("immediate")
        if (immediate != null) {
            for (i in 0 until immediate.length()) {
                out.put(immediate.getJSONObject(i))
            }
        }
        var detected: String? = null
        val batches = plan.optJSONArray("batches")
        if (batches != null) {
            for (i in 0 until batches.length()) {
                val batch = batches.getJSONObject(i)
                val urlStr = batch.optString("url")
                val bodyStr = batch.optString("body")
                val items = batch.optJSONArray("items") ?: continue
                if (urlStr.isEmpty() || items.length() == 0) continue
                val rawJson = fetchGtx(urlStr, bodyStr) ?: continue
                val applied = core.applyTranslationResponse(
                    targetLang = plan.optString("target_lang", targetLang),
                    items = items,
                    rawJson = rawJson,
                    isPrivate = isPrivate
                )
                val lang = applied.optString("detected_lang", "").takeIf { it.isNotEmpty() }
                if (detected == null && lang != null) detected = lang
                val trs = applied.optJSONArray("translations")
                if (trs != null) {
                    for (j in 0 until trs.length()) {
                        out.put(trs.getJSONObject(j))
                    }
                }
            }
        }
        return BatchResult(out, detected)
    }

    private fun fetchGtx(rawUrl: String, formBody: String): String? {
        val parsed = runCatching { URL(rawUrl) }.getOrNull() ?: return null
        if (!parsed.protocol.equals("https", ignoreCase = true)) return null
        if (parsed.host.lowercase(Locale.ROOT) != "translate.googleapis.com") return null
        if (parsed.port != -1 && parsed.port != 443) return null
        val conn = (parsed.openConnection() as? HttpsURLConnection) ?: return null
        return try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android 14; Mobile) Gecko/162.0 Firefox/162.0")
            if (formBody.isNotEmpty()) {
                val payload = formBody.toByteArray(Charsets.UTF_8)
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                conn.setFixedLengthStreamingMode(payload.size)
                conn.outputStream.use { os -> os.write(payload) }
            }
            if (conn.responseCode != HttpsURLConnection.HTTP_OK) return null
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                var total = 0
                var zeroReads = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) {
                        if (++zeroReads >= 64) return null
                        continue
                    }
                    zeroReads = 0
                    total += n
                    if (total > MAX_RESPONSE_BYTES) return null
                    out.write(buf, 0, n)
                }
            }
            out.toString("UTF-8")
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
