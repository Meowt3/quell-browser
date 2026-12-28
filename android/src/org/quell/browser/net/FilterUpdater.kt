package org.quell.browser.net

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight subscription filter updater using Android's built-in BoringSSL HttpsURLConnection
 * (zero OkHttp/Retrofit bloat). Writes atomic .tmp -> .txt files under filesDir/filters/ for Rust
 * `adblock-net` to merge and compile.
 */
object FilterUpdater {
    private const val MAX_BYTES_PER_LIST = 5 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000

    private val SOURCES = listOf(
        "pgl_adservers.txt" to "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=adblockplus&showintro=0&mimetype=plaintext",
        "adguard_ru.txt" to "https://raw.githubusercontent.com/AdguardTeam/FiltersRegistry/master/filters/filter_1_Russian/filter.txt",
        "adguard_mobile.txt" to "https://raw.githubusercontent.com/AdguardTeam/FiltersRegistry/master/filters/filter_11_Mobile/filter.txt",
        "ublock_filters.txt" to "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
        "ublock_badware.txt" to "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/badware.txt"
    )
    private val ALLOWED_HOSTS = setOf("pgl.yoyo.org", "raw.githubusercontent.com", "filters.adtidy.org")

    private fun validateHttpsUrl(raw: String): URL {
        val parsed = URL(raw)
        if (!parsed.protocol.equals("https", ignoreCase = true)) {
            throw IllegalStateException("refused non-HTTPS URL")
        }
        if (parsed.userInfo != null) {
            throw IllegalStateException("refused URL with userinfo")
        }
        if (parsed.port != -1 && parsed.port != 443) {
            throw IllegalStateException("refused non-443 port")
        }
        val host = parsed.host.lowercase()
        if (host !in ALLOWED_HOSTS) {
            throw IllegalStateException("refused redirect host: $host")
        }
        return parsed
    }

    private const val AUTO_REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L

    fun existingFilterPaths(context: Context): List<String> {
        val dir = File(context.filesDir, "filters")
        if (!dir.isDirectory) return emptyList()
        return SOURCES.mapNotNull { (name, _) ->
            val f = File(dir, name)
            if (f.isFile && f.length() > 0L) f.absolutePath else null
        }
    }

    fun needsAutoRefresh(context: Context): Boolean {
        val dir = File(context.filesDir, "filters")
        if (!dir.isDirectory) return true
        val now = System.currentTimeMillis()
        for ((name, _) in SOURCES) {
            val f = File(dir, name)
            if (!f.isFile || f.length() == 0L) return true
            if (now - f.lastModified() > AUTO_REFRESH_INTERVAL_MS) return true
        }
        return false
    }

    /**
     * Fetches subscription lists synchronously (call from a background thread).
     * Returns pair of (downloadedFilePaths, errorSummaryOrNull).
     */
    fun fetchAll(context: Context): Pair<List<String>, String?> {
        val dir = File(context.filesDir, "filters")
        if (!dir.exists() && !dir.mkdirs()) {
            return emptyList<String>() to "Не удалось создать каталог фильтров"
        }
        val okPaths = ArrayList<String>()
        val errors = ArrayList<String>()
        for ((filename, urlStr) in SOURCES) {
            val target = File(dir, filename)
            val tmp = File(dir, "$filename.tmp")
            var conn: HttpURLConnection? = null
            try {
                var currentUrl = urlStr
                var hops = 0
                while (true) {
                    val safeUrl = validateHttpsUrl(currentUrl)
                    conn?.disconnect()
                    val c = (safeUrl.openConnection() as HttpURLConnection).apply {
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "QuellBrowser/0.3")
                    }
                    conn = c
                    val code = c.responseCode
                    if (code in 301..308 && code != 304) {
                        if (++hops > 3) throw IllegalStateException("too many redirects")
                        val loc = c.getHeaderField("Location") ?: throw IllegalStateException("empty redirect")
                        currentUrl = URL(URL(currentUrl), loc).toString()
                        continue
                    }
                    break
                }
                val activeConn = conn
                val code = activeConn.responseCode
                if (code !in 200..299) {
                    errors.add("$filename: HTTP $code")
                    if (target.isFile && target.length() > 0L) okPaths.add(target.absolutePath)
                    continue
                }
                val cType = activeConn.contentType?.lowercase().orEmpty()
                if (cType.contains("text/html")) {
                    errors.add("$filename: unexpected HTML response")
                    if (target.isFile && target.length() > 0L) okPaths.add(target.absolutePath)
                    continue
                }
                var total = 0
                val headBuf = ByteArray(128)
                var headLen = 0
                activeConn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (headLen < headBuf.size) {
                                val take = minOf(n, headBuf.size - headLen)
                                System.arraycopy(buf, 0, headBuf, headLen, take)
                                headLen += take
                            }
                            total += n
                            if (total > MAX_BYTES_PER_LIST) {
                                throw IllegalStateException("exceeded 5 MB cap")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                val headStr = String(headBuf, 0, headLen, Charsets.UTF_8).trimStart().lowercase()
                if (total > 0 && !headStr.startsWith("<!doctype html") && !headStr.startsWith("<html")) {
                    // POSIX rename(2) atomically replaces existing target without a delete window
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    okPaths.add(target.absolutePath)
                } else {
                    tmp.delete()
                    errors.add("$filename: empty or HTML response")
                    if (target.isFile && target.length() > 0L) okPaths.add(target.absolutePath)
                }
            } catch (e: Exception) {
                tmp.delete()
                errors.add("$filename: ${e.message ?: "network error"}")
                if (target.isFile && target.length() > 0L) okPaths.add(target.absolutePath)
            } finally {
                conn?.disconnect()
            }
        }
        return okPaths to if (errors.isEmpty()) null else errors.joinToString("; ")
    }
}
