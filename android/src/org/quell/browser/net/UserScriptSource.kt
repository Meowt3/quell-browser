package org.quell.browser.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal object UserScriptSource {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_REDIRECTS = 5

    fun isInstallLink(raw: String): Boolean {
        if (raw.length > 8192) return false
        val url = runCatching { URI(raw) }.getOrNull() ?: return false
        return url.scheme.equals("https", true) &&
            url.host != null && url.userInfo == null &&
            url.path.orEmpty().endsWith(".user.js", ignoreCase = true)
    }

    private fun httpsUrl(uri: URI): URI {
        require(uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null) {
            "Для установки нужна ссылка HTTPS без логина и пароля"
        }
        return uri
    }

    fun download(raw: String): Pair<String, String> {
        require(raw.length <= 8192) { "Ссылка слишком длинная" }
        var uri = httpsUrl(URI(raw))
        val requested = uri
        repeat(MAX_REDIRECTS + 1) {
            val connection = uri.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 8000
                connection.readTimeout = 8000
                connection.setRequestProperty("Accept", "text/javascript, application/javascript, text/plain, */*;q=0.1")
                when (val status = connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> {
                        require(connection.contentLengthLong <= MAX_BYTES) { "Скрипт больше 4 МБ" }
                        val code = connection.inputStream.use(::read)
                        // Keep the initial URL's secrets (query, fragment) out of persistent storage.
                        fun display(url: URI) = URI(url.scheme, null, url.host, url.port, url.path, null, null).toASCIIString()
                        val source = if (requested.host.equals(uri.host, true)) display(uri)
                            else display(requested) + " → " + uri.host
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

    fun read(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(bytes.size() + count <= MAX_BYTES) { "Скрипт больше 4 МБ" }
            bytes.write(buffer, 0, count)
        }
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    }
}
