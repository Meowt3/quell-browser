package org.quell.browser.passwords

import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale

internal class Login(val origin: String, val user: String, val password: String) {
    override fun equals(other: Any?) = other is Login && origin == other.origin &&
        user == other.user && password == other.password
    override fun hashCode() = 31 * origin.hashCode() + user.hashCode()
}

internal object Csv {
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_ROWS = 5000

    fun login(url: String, user: String, password: String): Login {
        val rawUrl = url.trim()
        require(rawUrl.length <= 2048)
        val uri = URI(rawUrl)
        val scheme = requireNotNull(uri.scheme).lowercase(Locale.ROOT)
        require(scheme == "https" || scheme == "http")
        val host = requireNotNull(uri.host).trimEnd('.').lowercase(Locale.ROOT)
        require(host.isNotEmpty() && uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535))
        val port = if (uri.port == -1 || uri.port == (if (scheme == "https") 443 else 80)) "" else ":${uri.port}"
        require(password.isNotEmpty() && password.length <= 16384 && user.length <= 2048)
        require('\u0000' !in password && user.none { isUnsafeDisplayChar(it) })
        return Login("$scheme://$host$port", user, password)
    }

    private fun isUnsafeDisplayChar(ch: Char): Boolean =
        ch.isISOControl() || ch == '\u00AD' || ch == '\u061C' ||
            ch in '\u200B'..'\u200F' || ch in '\u2028'..'\u202E' ||
            ch == '\u2060' || ch in '\u2066'..'\u2069' || ch == '\uFEFF'

    fun merge(old: List<Login>, incoming: List<Login>): List<Login> =
        (old + incoming).distinctBy { it.origin to it.user }.also { require(it.size <= MAX_ROWS) }

    fun encode(rows: List<Login>): String = buildString {
        require(rows.size <= MAX_ROWS)
        var byteLen = 0
        fun appendBounded(s: String) {
            byteLen += s.toByteArray(Charsets.UTF_8).size
            require(byteLen <= MAX_BYTES)
            append(s)
        }
        appendBounded("name,url,username,password\r\n")
        for (row in rows) {
            appendBounded(
                listOf(URI(row.origin).host, row.origin, row.user, row.password)
                    .joinToString(",") { "\"" + it.replace("\"", "\"\"") + "\"" } + "\r\n"
            )
        }
    }

    fun decode(bytes: ByteArray): List<Login> {
        require(bytes.size <= MAX_BYTES)
        return parse(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString())
    }

    // Reject the whole file on structural errors. Never partially replace the vault.
    fun parse(text: String): List<Login> {
        require(text.length <= MAX_BYTES)
        var i = if (text.startsWith('\uFEFF')) 1 else 0
        val rows = ArrayList<Login>()
        var header: List<String>? = null
        while (i < text.length) {
            val fields = ArrayList<String>()
            while (true) {
                require(fields.size < 64)
                val value = StringBuilder()
                if (text.getOrNull(i) == '"') {
                    i++
                    while (true) {
                        require(i < text.length)
                        val ch = text[i++]
                        if (ch == '"') {
                            if (text.getOrNull(i) != '"') break
                            i++
                        }
                        value.append(ch)
                    }
                } else {
                    while (i < text.length && text[i] !in ",\r\n") {
                        require(text[i] != '"')
                        value.append(text[i++])
                    }
                }
                fields.add(value.toString())
                if (i == text.length) break
                when (text[i++]) {
                    ',' -> continue
                    '\r' -> if (text.getOrNull(i) == '\n') i++
                    '\n' -> Unit
                    else -> error("CSV")
                }
                break
            }
            if (fields.size == 1 && fields[0].isBlank()) continue
            val keys = header
            if (keys == null) {
                header = fields.map { it.trim().lowercase(Locale.ROOT) }
                require(header.distinct().size == header.size && header.containsAll(listOf("url","username","password")))
            } else {
                require(fields.size == keys.size && rows.size < MAX_ROWS)
                rows.add(login(fields[keys.indexOf("url")], fields[keys.indexOf("username")], fields[keys.indexOf("password")]))
            }
        }
        require(header != null)
        return rows
    }
}
