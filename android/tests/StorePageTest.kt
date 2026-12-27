package org.quell.browser.net

fun main() {
    val amo = "https://addons.mozilla.org"
    val chrome = "https://chromewebstore.google.com"
    val id = "eimadpbcbfnmbkopoojfekhnkhdbieeh"
    val valid = mapOf(
        "$amo/ru/firefox/addon/darkreader/?src=test" to "amo:darkreader",
        "$amo/android/addon/uBlock-Origin/" to "amo:ublock-origin",
        "$chrome/detail/dark-reader/$id?hl=ru" to "crx:$id",
        "$chrome/detail/$id" to "crx:$id",
    )
    for ((url, key) in valid) check(StorePage.parse(url)?.key == key) { url }
    val rejected = listOf(
        "$amo.evil.test/firefox/addon/name", "$amo@evil.test/firefox/addon/name",
        "https://user@addons.mozilla.org/firefox/addon/name", "$amo:8080/firefox/addon/name",
        "http://addons.mozilla.org/firefox/addon/name", "$amo/firefox/addon/name/reviews/",
        "$amo/firefox/addon/../", "$amo/firefox/addon/%2f", "$amo/firefox/addon/a%2Fb",
        "$amo/firefox/downloads/file/123/file.xpi", "$amo/search?q=/firefox/addon/name",
        "$chrome/detail/demo/$id/extra", "$chrome/anything/$id", "$chrome/detail/demo/xyz",
        "https://evil.test/?url=$chrome/detail/name/$id", "data:text/html,$amo/firefox/addon/name",
        "about:blank", "", "$amo//firefox/addon/name", "$chrome/detail/demo/${id}a"
    )
    for (url in rejected) check(StorePage.parse(url) == null) { url }
    println("StorePage: ${valid.size + rejected.size} cases passed")
}
