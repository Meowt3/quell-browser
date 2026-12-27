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
        "android://abc@com.app/,x,pw", "https://a.com/x?a=[foo|bar],x,pw",
        "https://a.com,x,\"unterminated", "https://a.com,x,\"p\"x", "https://a.com,x,p,x",
        "https://a.com,x,\u0000", "https://a.com,x,pass\"")) {
        check(runCatching { Csv.parse("url,username,password\n$row") }.isFailure)
    }
    check(runCatching { Csv.parse("url,username,password,password\nhttps://a.org,a,x,y") }.isFailure)
    check(runCatching { Csv.parse("url,username,password\n" + "https://a.org,b,c\n".repeat(5001)) }.isFailure)
    check(runCatching { Csv.decode(byteArrayOf(0xc3.toByte(), 0x28)) }.isFailure)

    // Google Password Manager CSV: android:// entries, empty passkeys, note column with quotes/newlines, unescaped query chars
    val googleCsv = (
        "name,url,username,password,note\r\n" +
            "GitHub,https://github.com/login?return_to=[foo|bar],alice,s3cr3t,\"line1\nline2\"\r\n" +
            "MyApp,android://xyz123@com.example.app/,bob,apppass,\r\n" +
            "PasskeyOnly,https://passkey.example.com/,carol,,\r\n" +
            "ChromePage,chrome://settings,dan,pw,\r\n" +
            "BadUser,https://u:p@evil.example.com/,eve,pw,\r\n"
    ).toByteArray(Charsets.UTF_8)
    val googleRes = Csv.decodeImport(googleCsv)
    check(googleRes.logins.size == 1 && googleRes.logins[0].origin == "https://github.com" && googleRes.logins[0].user == "alice")
    check(googleRes.skippedNonHttp == 2 && googleRes.skippedEmptyPass == 1 && googleRes.skippedInvalid == 1)

    // Bitwarden headers
    val bwCsv = "login_uri,login_username,login_password\nhttps://bw.example.org,u1,p1\n".toByteArray(Charsets.UTF_8)
    check(Csv.decodeImport(bwCsv).logins.single() == Login("https://bw.example.org", "u1", "p1"))

    // Ambiguous synonym headers must be rejected
    check(runCatching { Csv.parseImport("url,website,username,password\nhttps://a.org,https://b.org,u,p\n") }.isFailure)
    check(runCatching { Csv.parseImport("url,email,username,password\nhttps://a.org,e@a.org,u,p\n") }.isFailure)
    check(runCatching { Csv.parseImport("url,username,pass,password\nhttps://a.org,u,p1,p2\n") }.isFailure)

    // UTF-16 LE BOM + UTF-16 BE BOM + odd-length malformed UTF-16 + Russian headers
    val ruCsv = "сайт,логин,пароль\r\nhttps://ru.example.org:443/,иван,пароль123\r\n"
    val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + ruCsv.toByteArray(Charsets.UTF_16LE)
    check(Csv.decodeImport(utf16Le).logins.single() == Login("https://ru.example.org", "иван", "пароль123"))
    val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + ruCsv.toByteArray(Charsets.UTF_16BE)
    check(Csv.decodeImport(utf16Be).logins.single() == Login("https://ru.example.org", "иван", "пароль123"))
    check(runCatching { Csv.decodeImport(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41)) }.isFailure)

    // MAX_ROWS enforced after skipping non-HTTP rows; total row ceiling enforced
    val mixedOk = "url,username,password\n" + "android://a@b/,u,p\n".repeat(100) + "https://ok.org,u,p\n".repeat(5000)
    check(Csv.parseImport(mixedOk).let { it.logins.size == 5000 && it.skippedNonHttp == 100 })
    check(runCatching { Csv.parseImport("url,username,password\n" + "android://a@b/,u,p\n".repeat(20_005)) }.isFailure)

    // UTF-8 BOM + strict UTF-8 error message
    val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "url,username,password\nhttps://a.org,u,p\n".toByteArray(Charsets.UTF_8)
    check(Csv.decodeImport(utf8Bom).logins.single().origin == "https://a.org")
    val badUtf8 = runCatching { Csv.decodeImport(byteArrayOf(0xc3.toByte(), 0x28)) }.exceptionOrNull()
    check(badUtf8 is CsvFormatException && badUtf8.message!!.contains("UTF-8"))

    // Row with extra unquoted comma (e.g. 6 cols instead of 5 in Google CSV) is skipped safely with row number
    val badWidthCsv = (
        "name,url,username,password,note\n" +
            "Ok1,https://ok1.org,u1,p1,\n" +
            "Comma,https://bad.org,u2,p,2,note\n" +
            "Ok2,https://ok2.org,u3,p3,\n"
    ).toByteArray(Charsets.UTF_8)
    val bwWidth = Csv.decodeImport(badWidthCsv)
    check(bwWidth.logins.size == 2 && bwWidth.skippedInvalid == 1 && bwWidth.badRows == listOf(3))
    check(runCatching { Csv.decodeImport("name,url,username,password,note\nA,https://a.org,u,p,n,extra\n".toByteArray(Charsets.UTF_8)) }.isFailure)

    // Origin normalization
    check(Csv.normalizeOrigin("https://EXAMPLE.ORG.:443/login?a=1#b") == "https://example.org")
    check(Csv.normalizeOrigin("http://localhost:8080/auth") == "http://localhost:8080")
    check(Csv.normalizeOrigin("android://hash@com.pkg/") == null)
    check(Csv.normalizeOrigin("https://user@example.org/") == null)
    println("Vault CSV roundtrip, Firefox, Google, Bitwarden, UTF-16 LE/BE BOM, RU headers, synonym/row caps, conflicts and limits OK")
}
