package org.quell.browser.net

import java.net.URI
import java.net.URISyntaxException

/** Only a committed top-level HTTPS listing may supply an install target. */
class StorePage private constructor(val key: String, val input: String) {
    companion object {
        const val FIREFOX = "https://addons.mozilla.org/ru/firefox/extensions/"
        const val CHROME = "https://chromewebstore.google.com/category/extensions"
        private val amo = Regex("/(?:[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*/)?(?:android|firefox)/addon/([A-Za-z0-9_.-]{1,100})/?")
        private val chrome = Regex("/detail/(?:[A-Za-z0-9_.%-]+/)?([a-p]{32})/?")

        fun parse(url: String?): StorePage? {
            if (url == null || url.length > 8192) return null
            val uri = try { URI(url) } catch (_: URISyntaxException) { return null }
            if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.port != -1) return null
            val path = uri.rawPath ?: return null
            return when (uri.rawAuthority?.lowercase()) {
                "addons.mozilla.org" -> {
                    val slug = amo.matchEntire(path)?.groupValues?.get(1)?.lowercase() ?: return null
                    if (slug == "." || ".." in slug) return null
                    StorePage("amo:$slug", "amo:$slug")
                }
                "chromewebstore.google.com" -> {
                    if ("%2f" in path.lowercase() || "%5c" in path.lowercase()) return null
                    val id = chrome.matchEntire(path)?.groupValues?.get(1) ?: return null
                    StorePage("crx:$id", id)
                }
                else -> null
            }
        }
    }
}
