package org.quell.browser.net

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import org.quell.browser.core.BrowserCore
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID

data class PreparedExtension(
    val extId: String,
    val name: String,
    val version: String,
    val source: String, // "amo" | "crx" | "local_xpi"
    val convertedFromCrx: Boolean,
    val compatibility: String, // "full" | "partial" | "limited"
    val verificationLabel: String,
    val permissions: List<String>,
    val unsupportedApis: List<String>,
    val warnings: List<String>,
    val xpiFilePath: String,
    val storeKey: String? = null
) {
    fun discard() {
        val file = File(xpiFilePath)
        file.delete()
        file.parentFile?.delete() // Only an empty, per-install directory.
    }
}

/**
 * Downloads and prepares Firefox AMO (.xpi), Chrome Web Store (.crx CRX3), and local (.xpi/.crx)
 * extensions strictly over HTTPS with host allowlists, 35 MB caps, and Rust verification/conversion.
 */
object ExtensionInstaller {
    private const val MAX_EXT_BYTES = 35L * 1024L * 1024L
    private const val MAX_JSON_BYTES = 2 * 1024 * 1024
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000

    private val AMO_ALLOWED_HOSTS = setOf(
        "addons.mozilla.org",
        "addons.cdn.mozilla.net"
    )
    private val CHROME_ALLOWED_HOSTS = setOf(
        "clients2.google.com",
        "clients2.googleusercontent.com",
        "edge.gvt1.com"
    )

    // Each operation owns a fresh directory, even when two downloads have the same ID.
    private inline fun stage(context: Context, prepare: (File) -> PreparedExtension): PreparedExtension {
        val dir = File(context.filesDir, "extensions/stage-${UUID.randomUUID()}")
        check(dir.mkdirs()) { "Не удалось создать каталог расширения" }
        return try {
            prepare(dir)
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    private var cleaned = false

    @Synchronized
    fun cleanAfterProcessRestart(context: Context) {
        if (cleaned) return
        cleaned = true
        val root = File(context.filesDir, "extensions")
        val stageName = Regex("stage-[a-f0-9-]{36}")
        root.listFiles()?.forEach { dir ->
            if (stageName.matches(dir.name) && dir.canonicalFile == dir.absoluteFile) {
                dir.deleteRecursively()
            }
        }
    }

    fun prepareFromStoreInput(context: Context, core: BrowserCore, rawInput: String) = stage(context) { dir ->
        val parsed = core.parseExtensionInput(rawInput)
        when (parsed.kind) {
            "amo_slug" -> {
                val api = "https://addons.mozilla.org/api/v5/addons/addon/${Uri.encode(parsed.value)}/"
                val addon = JSONObject(fetchText(api, AMO_ALLOWED_HOSTS))
                val file = addon.getJSONObject("current_version").getJSONObject("file")
                val hash = file.getString("hash")
                check(hash.startsWith("sha256:")) { "AMO не предоставил SHA-256" }
                val xpi = File(dir, "addon.xpi")
                downloadFile(file.getString("url"), AMO_ALLOWED_HOSTS, xpi)
                val prepared = inspect(core, xpi, "amo", hash)
                val guid = addon.getString("guid")
                check(
                    guid.isNotBlank() &&
                        !guid.equals("quell-shield@quell.browser", ignoreCase = true) &&
                        !guid.endsWith("@crx.quell.browser", ignoreCase = true) &&
                        (prepared.extId == guid || prepared.extId.endsWith("@local.quell.browser"))
                ) {
                    "Идентификатор AMO не совпадает с манифестом"
                }
                prepared.copy(extId = guid, storeKey = "amo:${parsed.value.lowercase(Locale.ROOT)}")
            }
            "amo_direct_xpi" -> {
                val xpi = File(dir, "addon.xpi")
                downloadFile(parsed.value, AMO_ALLOWED_HOSTS, xpi)
                inspect(core, xpi, "amo", null)
            }
            "chrome_id" -> {
                val url = "https://clients2.google.com/service/update2/crx?response=redirect&prodversion=131.0.6778.200&acceptformat=crx3&x=id%3D${parsed.value}%26installsource%3Dondemand%26uc"
                val crx = File(dir, "addon.crx")
                downloadFile(url, CHROME_ALLOWED_HOSTS, crx)
                convert(core, crx, dir, parsed.value).copy(storeKey = "crx:${parsed.value}")
            }
            else -> throw IllegalArgumentException(parsed.value)
        }
    }

    fun prepareFromLocalUri(context: Context, core: BrowserCore, uri: Uri) = stage(context) { dir ->
        require(uri.scheme == "content") { "Выберите файл через системный диалог" }
        val auth = uri.authority.orEmpty().substringAfterLast('@')
        require(auth != context.packageName && !auth.startsWith("${context.packageName}.")) {
            "Внутренние файлы приложения недоступны"
        }
        val tmp = File(dir, "addon.xpi")
        context.contentResolver.openInputStream(uri)?.use { copyBounded(it, tmp) }
            ?: error("Не удалось открыть выбранный файл")
        val magic = java.io.DataInputStream(tmp.inputStream()).use { it.readInt() }
        when (magic) {
            0x43723234 -> convert(core, tmp, dir, null) // Cr24
            0x504b0304 -> inspect(core, tmp, "local_xpi", null)
            else -> error("Ожидается архив XPI или CRX3")
        }
    }

    private fun inspect(core: BrowserCore, xpi: File, source: String, hash: String?): PreparedExtension {
        val report = core.inspectXpi(xpi.absolutePath, hash)
        val label = when {
            report.sha256Verified -> "Firefox AMO • SHA-256 проверен"
            source == "amo" -> "Firefox AMO • без сверки с API"
            else -> "Локальный XPI • источник не проверен"
        }
        return PreparedExtension(
            extId = report.extId, name = report.name, version = report.version,
            source = source, convertedFromCrx = false, compatibility = "full",
            verificationLabel = if (hash == null) "$label • SHA-256 ${report.sha256Hex.take(12)}…" else label,
            permissions = report.permissions, unsupportedApis = emptyList(),
            warnings = report.warnings, xpiFilePath = xpi.absolutePath
        )
    }

    private fun convert(core: BrowserCore, file: File, dir: File, storeId: String?): PreparedExtension {
        val report = core.verifyAndConvertCrx(file.absolutePath, dir.absolutePath, storeId)
        file.delete()
        val label = if (storeId == null) "Локальный CRX3 • подпись автора проверена"
            else "Chrome Web Store CRX3 • подписи магазина и автора проверены"
        return PreparedExtension(
            extId = report.geckoId, name = report.name, version = report.version,
            source = "crx", convertedFromCrx = true, compatibility = report.compatibility,
            verificationLabel = "$label (${report.proofCount})", permissions = report.permissions,
            unsupportedApis = report.unsupportedApis, warnings = report.warnings,
            xpiFilePath = report.outputXpiPath
        )
    }

    private fun validateUrl(raw: String, allowedHosts: Set<String>): URL {
        val parsed = URL(raw)
        if (!parsed.protocol.equals("https", ignoreCase = true)) {
            throw IllegalStateException("Запрещён небезопасный URL (только HTTPS)")
        }
        if (parsed.userInfo != null) {
            throw IllegalStateException("Запрещён URL с userinfo")
        }
        val host = parsed.host.lowercase(Locale.ROOT)
        val ok = host in allowedHosts && (parsed.port == -1 || parsed.port == 443)
        if (!ok) {
            throw IllegalStateException("Запрещённый хост загрузки: $host")
        }
        return parsed
    }

    private fun openChecked(urlStr: String, allowedHosts: Set<String>): HttpURLConnection {
        var current = urlStr
        var hops = 0
        var conn: HttpURLConnection? = null
        try {
            while (true) {
                val safe = validateUrl(current, allowedHosts)
                conn?.disconnect()
                val c = (safe.openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "QuellBrowser/0.5 (Android)")
                }
                conn = c
                val code = c.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    if (++hops > 4) throw IllegalStateException("Слишком много редиректов")
                    val loc = c.getHeaderField("Location") ?: throw IllegalStateException("Пустой редирект")
                    current = URL(URL(current), loc).toString()
                    continue
                }
                if (code == 204) error("Магазин не предоставил файл для этого расширения")
                if (code != 200) {
                    throw IllegalStateException("Сервер вернул HTTP $code")
                }
                return c
            }
        } catch (e: Exception) {
            conn?.disconnect()
            throw e
        }
    }

    private fun fetchText(urlStr: String, allowedHosts: Set<String>): String {
        val conn = openChecked(urlStr, allowedHosts)
        try {
            val out = java.io.ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                var total = 0
                var zeroReads = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) {
                        check(++zeroReads < 64) { "Поток ответа API завис" }
                        continue
                    }
                    zeroReads = 0
                    total += n
                    if (total > MAX_JSON_BYTES) throw IllegalStateException("Ответ API слишком велик")
                    out.write(buf, 0, n)
                }
            }
            return out.toString("UTF-8")
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadFile(urlStr: String, allowedHosts: Set<String>, target: File) {
        val conn = openChecked(urlStr, allowedHosts)
        try {
            conn.inputStream.use { copyBounded(it, target) }
        } finally {
            conn.disconnect()
        }
    }

    private fun copyBounded(input: java.io.InputStream, target: File) {
        var total = 0L
        var zeroReads = 0
        FileOutputStream(target).use { out ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) {
                    check(++zeroReads < 64) { "Поток загрузки завис" }
                    continue
                }
                zeroReads = 0
                total += n
                check(total <= MAX_EXT_BYTES) { "Файл превышает лимит 35 МБ" }
                out.write(buf, 0, n)
            }
        }
        check(total >= 4) { "Пустой или неполный файл расширения" }
    }
}
