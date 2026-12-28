package org.quell.browser.passwords

import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

internal class Login(val origin: String, val user: String, val password: String) {
    override fun equals(other: Any?) = other is Login && origin == other.origin &&
        user == other.user && password == other.password
    override fun hashCode() = 31 * origin.hashCode() + user.hashCode()
}

internal class CsvFormatException(message: String) : IllegalArgumentException(message)

internal class CsvImportResult(
    val logins: List<Login>,
    val skippedNonHttp: Int,
    val skippedEmptyPass: Int,
    val skippedInvalid: Int,
    val badRows: List<Int> = emptyList()
) {
    val totalSkipped: Int get() = skippedNonHttp + skippedEmptyPass + skippedInvalid
}

internal object Csv {
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_ROWS = 5000

    private val URL_HEADERS = setOf("url", "login_uri", "origin", "website", "site", "адрес", "сайт")
    private val USER_HEADERS = setOf("username", "login_username", "user", "login", "email", "имя пользователя", "логин")
    private val PASS_HEADERS = setOf("password", "login_password", "pass", "пароль")

    /** Returns strict normalized `scheme://host[:port]` for HTTP(S) URLs, or null if unsupported/invalid. */
    fun normalizeOrigin(url: String?): String? {
        if (url == null) return null
        val rawUrl = url.trim()
        if (rawUrl.isEmpty() || rawUrl.length > 2048) return null
        // Strip query/fragment before URI parsing so unescaped chars in Google exports (|, [, spaces) don't fail.
        val cut = rawUrl.indexOfFirst { it == '?' || it == '#' }
        val base = if (cut >= 0) rawUrl.substring(0, cut) else rawUrl
        val uri = try { URI(base) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "https" && scheme != "http") return null
        if (uri.rawUserInfo != null) return null
        val rawHost = uri.host ?: return null
        val host = rawHost.trimEnd('.').lowercase(Locale.ROOT)
        if (host.isEmpty()) return null
        val portNum = uri.port
        if (portNum != -1 && portNum !in 1..65535) return null
        val port = if (portNum == -1 || portNum == (if (scheme == "https") 443 else 80)) "" else ":$portNum"
        return "$scheme://$host$port"
    }

    fun login(url: String, user: String, password: String): Login {
        val origin = normalizeOrigin(url) ?: throw CsvFormatException("Некорректный HTTP(S)-адрес")
        require(password.isNotEmpty() && password.length <= 16384 && user.length <= 2048)
        require('\u0000' !in password && user.none { isUnsafeDisplayChar(it) })
        return Login(origin, user, password)
    }

    private fun isUnsafeDisplayChar(ch: Char): Boolean =
        ch.isISOControl() || ch == '\u00AD' || ch == '\u061C' ||
            ch in '\u200B'..'\u200F' || ch in '\u2028'..'\u202E' ||
            ch == '\u2060' || ch in '\u2066'..'\u2069' || ch == '\uFEFF'

    fun merge(old: List<Login>, incoming: List<Login>): List<Login> =
        (old + incoming).distinctBy { it.origin to it.user }.also { require(it.size <= MAX_ROWS) }

    private fun utf8ByteCount(s: String): Int {
        var bytes = 0
        var i = 0
        while (i < s.length) {
            val ch = s[i++]
            when {
                ch.code < 0x80 -> bytes += 1
                ch.code < 0x800 -> bytes += 2
                Character.isHighSurrogate(ch) && i < s.length && Character.isLowSurrogate(s[i]) -> {
                    i++
                    bytes += 4
                }
                else -> bytes += 3
            }
        }
        return bytes
    }

    fun encode(rows: List<Login>): String = buildString {
        require(rows.size <= MAX_ROWS)
        var byteLen = 0
        fun appendBounded(s: String) {
            byteLen += utf8ByteCount(s)
            require(byteLen <= MAX_BYTES)
            append(s)
        }
        fun appendQuoted(field: String) {
            appendBounded("\"")
            var start = 0
            for (i in field.indices) {
                if (field[i] == '"') {
                    if (i > start) appendBounded(field.substring(start, i))
                    appendBounded("\"\"")
                    start = i + 1
                }
            }
            if (start < field.length) appendBounded(field.substring(start))
            appendBounded("\"")
        }
        appendBounded("name,url,username,password\r\n")
        for (row in rows) {
            val host = URI(row.origin).host.orEmpty()
            appendQuoted(host)
            appendBounded(",")
            appendQuoted(row.origin)
            appendBounded(",")
            appendQuoted(row.user)
            appendBounded(",")
            appendQuoted(row.password)
            appendBounded("\r\n")
        }
    }

    private fun decodeText(bytes: ByteArray): String {
        if (bytes.size > MAX_BYTES) throw CsvFormatException("Файл превышает лимит 4 МБ")
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return try {
                Charsets.UTF_16LE.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 2, bytes.size - 2))
                    .toString()
            } catch (_: Exception) {
                throw CsvFormatException("Не удалось прочитать UTF-16 LE файл")
            }
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return try {
                Charsets.UTF_16BE.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, 2, bytes.size - 2))
                    .toString()
            } catch (_: Exception) {
                throw CsvFormatException("Не удалось прочитать UTF-16 BE файл")
            }
        }
        val off = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, off, bytes.size - off))
                .toString()
        } catch (_: Exception) {
            throw CsvFormatException("Файл не в кодировке UTF-8 (пересохраните в UTF-8 или UTF-16 с BOM)")
        }
    }

    /** Strict decoder for encrypted vault contents — never silently drops corrupted entries. */
    fun decode(bytes: ByteArray): List<Login> {
        require(bytes.size <= MAX_BYTES)
        val charBuf = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        return try {
            parse(charBuf.toString())
        } finally {
            if (charBuf.hasArray()) charBuf.array().fill('\u0000')
        }
    }

    /** Import decoder for Google / Chrome / Firefox / Bitwarden CSV exports. */
    fun decodeImport(bytes: ByteArray): CsvImportResult = parseImport(decodeText(bytes))

    /** Strict parser for vault storage and structural invariant checks. */
    fun parse(text: String): List<Login> {
        if (text.length > MAX_BYTES) throw CsvFormatException("Файл превышает лимит 4 МБ")
        val rows = ArrayList<Login>()
        iterateRows(text, strictHeaders = true) { rowNum, urlCol, userCol, passCol, fields ->
            if (rows.size >= MAX_ROWS) throw CsvFormatException("Превышен лимит 5000 записей")
            val rawUrl = fields[urlCol]
            val user = fields[userCol]
            val pass = fields[passCol]
            // Keep strict URI validation for vault integrity.
            val rawTrim = rawUrl.trim()
            if (rawTrim.length > 2048) throw CsvFormatException("Слишком длинный адрес (строка $rowNum)")
            val uri = try { URI(rawTrim) } catch (_: Exception) { throw CsvFormatException("Некорректный URL (строка $rowNum)") }
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "https" && scheme != "http") throw CsvFormatException("Неподдерживаемая схема URL (строка $rowNum)")
            if (uri.rawUserInfo != null) throw CsvFormatException("URL с логином/паролем запрещён (строка $rowNum)")
            val host = uri.host?.trimEnd('.')?.lowercase(Locale.ROOT).orEmpty()
            if (host.isEmpty() || (uri.port != -1 && uri.port !in 1..65535)) {
                throw CsvFormatException("Некорректный хост (строка $rowNum)")
            }
            val port = if (uri.port == -1 || uri.port == (if (scheme == "https") 443 else 80)) "" else ":${uri.port}"
            if (pass.isEmpty() || pass.length > 16384 || user.length > 2048 || '\u0000' in pass || user.any { isUnsafeDisplayChar(it) }) {
                throw CsvFormatException("Некорректная запись (строка $rowNum)")
            }
            rows.add(Login("$scheme://$host$port", user, pass))
        }
        return rows
    }

    /** Forgiving row-level importer for real-world browser CSVs (`android://`, passkeys/empty pass, extra columns). */
    fun parseImport(text: String): CsvImportResult {
        if (text.length > MAX_BYTES) throw CsvFormatException("Файл превышает лимит 4 МБ")
        val rows = ArrayList<Login>()
        var skippedNonHttp = 0
        var skippedEmptyPass = 0
        var skippedInvalid = 0
        var mismatchedRows = 0
        var totalDataRows = 0
        val badRows = ArrayList<Int>(5)
        fun recordBad(rowNum: Int) {
            skippedInvalid++
            if (badRows.size < 5) badRows.add(rowNum)
        }
        iterateRows(
            text = text,
            strictHeaders = false,
            skipMalformedWidth = true,
            onMismatch = { rowNum, _, _ ->
                totalDataRows++
                mismatchedRows++
                recordBad(rowNum)
            }
        ) { rowNum, urlCol, userCol, passCol, fields ->
            totalDataRows++
            val rawUrl = fields[urlCol].trim()
            val user = fields[userCol]
            val pass = fields[passCol]
            if (rawUrl.isEmpty()) {
                skippedNonHttp++
                return@iterateRows
            }
            val schemeSep = rawUrl.indexOf("://")
            val scheme = if (schemeSep > 0) rawUrl.substring(0, schemeSep).lowercase(Locale.ROOT) else ""
            if (scheme != "http" && scheme != "https") {
                skippedNonHttp++
                return@iterateRows
            }
            if (pass.isEmpty()) {
                skippedEmptyPass++
                return@iterateRows
            }
            val origin = normalizeOrigin(rawUrl)
            if (origin == null || pass.length > 16384 || user.length > 2048 ||
                '\u0000' in pass || user.any { isUnsafeDisplayChar(it) }
            ) {
                recordBad(rowNum)
                return@iterateRows
            }
            if (rows.size >= MAX_ROWS) throw CsvFormatException("Превышен лимит 5000 HTTP(S)-записей")
            rows.add(Login(origin, user, pass))
        }
        if (totalDataRows > 0 && mismatchedRows == totalDataRows) {
            throw CsvFormatException("Нарушена структура CSV: ни одна строка не совпадает с заголовком")
        }
        return CsvImportResult(rows, skippedNonHttp, skippedEmptyPass, skippedInvalid, badRows)
    }

    private fun iterateRows(
        text: String,
        strictHeaders: Boolean,
        skipMalformedWidth: Boolean = false,
        onMismatch: ((rowNum: Int, actual: Int, expected: Int) -> Unit)? = null,
        onRow: (rowNum: Int, urlCol: Int, userCol: Int, passCol: Int, fields: List<String>) -> Unit
    ) {
        var i = if (text.startsWith('\uFEFF')) 1 else 0
        var header: List<String>? = null
        var urlCol = -1
        var userCol = -1
        var passCol = -1
        var rowNum = 0
        while (i < text.length) {
            rowNum++
            if (rowNum > 20_000) throw CsvFormatException("Слишком много строк в CSV (лимит 20 000)")
            val fields = ArrayList<String>()
            while (true) {
                if (fields.size >= 64) throw CsvFormatException("Слишком много колонок в CSV (строка $rowNum)")
                val value = StringBuilder()
                if (text.getOrNull(i) == '"') {
                    i++
                    while (true) {
                        if (i >= text.length) throw CsvFormatException("Незакрытая кавычка в CSV (строка $rowNum)")
                        val ch = text[i++]
                        if (ch == '"') {
                            if (text.getOrNull(i) != '"') break
                            i++
                        }
                        if (value.length >= 65_536) throw CsvFormatException("Слишком длинное поле в CSV (строка $rowNum)")
                        value.append(ch)
                    }
                } else {
                    while (i < text.length && text[i] !in ",\r\n") {
                        if (text[i] == '"') throw CsvFormatException("Лишняя кавычка в CSV (строка $rowNum)")
                        if (value.length >= 65_536) throw CsvFormatException("Слишком длинное поле в CSV (строка $rowNum)")
                        value.append(text[i++])
                    }
                }
                fields.add(value.toString())
                if (i == text.length) break
                when (text[i++]) {
                    ',' -> continue
                    '\r' -> if (text.getOrNull(i) == '\n') i++
                    '\n' -> Unit
                    else -> throw CsvFormatException("Нарушена структура CSV (строка $rowNum)")
                }
                break
            }
            if (fields.size == 1 && fields[0].isBlank()) continue
            val keys = header
            if (keys == null) {
                val parsedHeader = fields.map { it.trim().removePrefix("\uFEFF").lowercase(Locale.ROOT) }
                if (parsedHeader.distinct().size != parsedHeader.size) {
                    throw CsvFormatException("Повторяющиеся названия колонок в заголовке CSV")
                }
                if (strictHeaders) {
                    urlCol = parsedHeader.indexOf("url")
                    userCol = parsedHeader.indexOf("username")
                    passCol = parsedHeader.indexOf("password")
                    if (urlCol < 0 || userCol < 0 || passCol < 0) {
                        throw CsvFormatException("В заголовке CSV не найдены колонки url, username, password")
                    }
                } else {
                    val urlMatches = parsedHeader.indices.filter { parsedHeader[it] in URL_HEADERS }
                    val userMatches = parsedHeader.indices.filter { parsedHeader[it] in USER_HEADERS }
                    val passMatches = parsedHeader.indices.filter { parsedHeader[it] in PASS_HEADERS }
                    if (urlMatches.size != 1 || userMatches.size != 1 || passMatches.size != 1) {
                        throw CsvFormatException("Неоднозначные или отсутствующие колонки url, username, password")
                    }
                    urlCol = urlMatches[0]
                    userCol = userMatches[0]
                    passCol = passMatches[0]
                }
                header = parsedHeader
            } else {
                if (fields.size != keys.size) {
                    if (skipMalformedWidth && onMismatch != null) {
                        onMismatch(rowNum, fields.size, keys.size)
                        continue
                    }
                    throw CsvFormatException("Не совпадает число колонок (строка $rowNum: ${fields.size} вместо ${keys.size})")
                }
                onRow(rowNum, urlCol, userCol, passCol, fields)
            }
        }
        if (header == null) throw CsvFormatException("CSV-файл пуст")
    }
}
