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
        "adguard_ru.txt" to "https://raw.githubusercontent.com/AdguardTeam/FiltersRegistry/master/filters/filter_1_Russian/filter.txt"
    )

    fun existingFilterPaths(context: Context): List<String> {
        val dir = File(context.filesDir, "filters")
        if (!dir.isDirectory) return emptyList()
        return SOURCES.mapNotNull { (name, _) ->
            val f = File(dir, name)
            if (f.isFile && f.length() > 0L) f.absolutePath else null
        }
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
                    if (!currentUrl.startsWith("https://", ignoreCase = true)) {
                        throw IllegalStateException("refused non-HTTPS redirect")
                    }
                    conn?.disconnect()
                    val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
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
                val activeConn = conn ?: throw IllegalStateException("no connection")
                val code = activeConn.responseCode
                if (code !in 200..299) {
                    errors.add("$filename: HTTP $code")
                    if (target.isFile && target.length() > 0L) okPaths.add(target.absolutePath)
                    continue
                }
                var total = 0
                activeConn.inputStream.use { input ->
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > MAX_BYTES_PER_LIST) {
                                throw IllegalStateException("exceeded 5 MB cap")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                if (total > 0) {
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    okPaths.add(target.absolutePath)
                } else {
                    tmp.delete()
                    errors.add("$filename: empty response")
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
