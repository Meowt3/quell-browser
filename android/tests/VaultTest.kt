package org.quell.browser.passwords

fun main() {
    val first = Login("https://example.org", "имя,123", "секрет\n\"пароль\", 🔐")
    val other = Login("https://example.org:8443", "", " spaced ")
    val records = listOf(first, other)
    check(Csv.parse(Csv.encode(records)) == records)
    val firefox = "\uFEFF\"url\",\"username\",\"password\",\"httpRealm\"\r\nhttps://EXAMPLE.org:443/path,имя,xx,\r\n"
    check(Csv.parse(firefox).single().origin == first.origin)
    check(Csv.merge(records, records + first).size == 2)
    check(Csv.merge(records, listOf(Login(first.origin, first.user, "conflict"))).first().password == first.password)
    for (row in listOf("https://a.com,x,", "javascript:alert(1),y,x", "https://a@b.org,x,x",
        "https://a.com,x,\"unterminated", "https://a.com,x,\"p\"x", "https://a.com,x,p,x",
        "https://a.com,x,\u0000", "https://a.com,x,pass\"")) {
        check(runCatching { Csv.parse("url,username,password\n$row") }.isFailure)
    }
    check(runCatching { Csv.parse("url,username,password,password\nhttps://a.org,a,x,y") }.isFailure)
    check(runCatching { Csv.parse("url,username,password\n" + "https://a.org,b,c\n".repeat(5001)) }.isFailure)
    check(runCatching { Csv.decode(byteArrayOf(0xc3.toByte(), 0x28)) }.isFailure)
    println("Vault CSV roundtrip, Firefox, conflicts, malformed input and size limits OK")
}
