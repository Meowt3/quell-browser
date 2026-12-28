package org.quell.browser.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

internal object UserScriptSource {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_REDIRECTS = 5
    private const val DEADLINE_NS = 20_000_000_000L
    private val BLOCKED_SUFFIXES = listOf(".localhost", ".local", ".lan", ".internal", ".home.arpa", ".test", ".invalid")

    fun isInstallLink(raw: String): Boolean {
        val clean = raw.trim()
        if (clean.isEmpty() || clean.length > 8192 || clean.any { it <= ' ' }) return false
        val url = runCatching { URI(clean) }.getOrNull() ?: return false
        return url.scheme.equals("https", true) &&
            url.host != null && url.userInfo == null &&
            (url.port == -1 || url.port == 443) &&
            url.path.orEmpty().endsWith(".user.js", ignoreCase = true)
    }

    private fun stripBidi(raw: String, maxLen: Int = 512): String =
        raw.replace(Regex("[\\r\\n\\t\\u0000-\\u001F\\u007F-\\u009F\\u00AD\\u061C\\u200B-\\u200F\\u2028-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]"), "")
            .trim()
            .take(maxLen)

    private fun isPrivateOrReserved(addr: InetAddress): Boolean {
        val b = addr.address
        val isIpv4Reserved = b.size == 4 && run {
            val b0 = b[0].toInt() and 0xff
            val b1 = b[1].toInt() and 0xff
            b0 == 0 ||
                (b0 == 100 && (b1 and 0xc0) == 64) || // CGNAT 100.64.0.0/10
                (b0 == 198 && (b1 == 18 || b1 == 19)) || // Benchmarking 198.18.0.0/15
                b0 >= 240 // Reserved / future use 240.0.0.0/4
        }
        val isIpv6Reserved = b.size == 16 && run {
            val b0 = b[0].toInt() and 0xff
            val b1 = b[1].toInt() and 0xff
            val b2 = b[2].toInt() and 0xff
            val b3 = b[3].toInt() and 0xff
            val isUla = (b0 and 0xfe) == 0xfc
            val isNat64 = b0 == 0x00 && b1 == 0x64 && b2 == 0xff && b3 == 0x9b
            val is6to4 = b0 == 0x20 && b1 == 0x02
            val isTeredo = b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00
            val isIpv4Compat = (0 until 12).all { b[it].toInt() == 0 }
            val isIpv4Mapped = (0 until 10).all { b[it].toInt() == 0 } &&
                (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff
            isUla || isNat64 || is6to4 || isTeredo || isIpv4Compat || isIpv4Mapped
        }
        return addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress || isIpv4Reserved || isIpv6Reserved
    }

    private fun httpsUrl(uri: URI): URI {
        val host = uri.host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)
        require(
            uri.scheme.equals("https", true) &&
                !host.isNullOrEmpty() &&
                uri.userInfo == null &&
                (uri.port == -1 || uri.port == 443)
        ) {
            "Для установки нужна ссылка HTTPS (порт 443) без логина и пароля"
        }
        require(host != "localhost" && BLOCKED_SUFFIXES.none { host.endsWith(it) }) {
            "Локальные и внутренние адреса запрещены"
        }
        val literal = host.removePrefix("[").removeSuffix("]")
        val isIp = literal.all { it in '0'..'9' || it == '.' } ||
            (literal.contains(':') && literal.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' })
        if (isIp) {
            val addr = InetAddress.getByName(literal)
            require(!isPrivateOrReserved(addr)) { "Локальные и внутренние адреса запрещены" }
        }
        return uri
    }

    private fun assertPublicHost(host: String) {
        val addrs = InetAddress.getAllByName(host)
        require(addrs.isNotEmpty() && addrs.none(::isPrivateOrReserved)) {
            "Запрещено перенаправление на локальный адрес"
        }
    }

    fun download(raw: String): Pair<String, String> {
        val clean = raw.trim()
        require(clean.length <= 8192 && clean.none { it <= ' ' }) { "Некорректная ссылка" }
        var uri = httpsUrl(URI(clean))
        val requested = uri
        val deadline = System.nanoTime() + DEADLINE_NS
        repeat(MAX_REDIRECTS + 1) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            require(remainingMs > 0) { "Истекло время загрузки скрипта" }
            assertPublicHost(uri.host.removePrefix("[").removeSuffix("]"))
            val connection = uri.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                val timeoutMs = minOf(8000, remainingMs)
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.setRequestProperty("Accept", "text/javascript, application/javascript, text/plain, */*;q=0.1")
                when (val status = connection.responseCode) {
                    HttpsURLConnection.HTTP_OK -> {
                        require(connection.contentLengthLong <= MAX_BYTES) { "Скрипт больше 4 МБ" }
                        val code = connection.inputStream.use { read(it, deadline) }
                        // Keep the initial URL's secrets (query, fragment) out of persistent storage.
                        fun display(url: URI) = stripBidi(
                            URI(url.scheme, null, url.host, -1, url.path, null, null).toASCIIString(),
                            900
                        )
                        val source = (if (requested.host.equals(uri.host, true)) display(uri)
                            else display(requested) + " → " + stripBidi(uri.host, 120)).take(1024)
                        return code to source
                    }
                    301, 302, 303, 307, 308 -> {
                        val target = connection.getHeaderField("Location")
                        require(!target.isNullOrBlank() && target.length <= 8192) { "Некорректное перенаправление" }
                        uri = httpsUrl(uri.resolve(target))
                    }
                    else -> error("Сервер ответил HTTP $status")
                }
            } finally {
                connection.disconnect()
            }
        }
        error("Слишком много перенаправлений")
    }

    fun read(input: InputStream, deadlineNs: Long = 0L): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var zeroReads = 0
        while (true) {
            if (deadlineNs != 0L && System.nanoTime() > deadlineNs) {
                error("Истекло время загрузки скрипта")
            }
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) {
                require(++zeroReads < 64) { "Поток загрузки завис" }
                continue
            }
            zeroReads = 0
            require(bytes.size() + count <= MAX_BYTES) { "Скрипт больше 4 МБ" }
            bytes.write(buffer, 0, count)
        }
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    }
}
