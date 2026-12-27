package com.rn.twindesk

/** JVM test for QR pairing payload parsing (v6.06 bug fix).
 *  Run: tests/run_pair_payload_test.sh */
fun main() {
    var fails = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS " else "FAIL ") + name)
        if (!cond) fails++
    }

    // Classic Mac QR shape
    var p = PairPayloadParser.parse(
        "mydesk://pair?code=123456&ip=192.168.1.20&port=8765")
    check("classic code", p.code == "123456")
    check("classic ip", p.hosts == listOf("192.168.1.20"))
    check("classic port", p.port == 8765)

    // ips list: LAN IPv4 first, .local + link-local last
    p = PairPayloadParser.parse(
        "twindesk://pair?code=012345&port=8765&ips=" +
            "MacBook.local,169.254.9.9,10.0.0.5,192.168.0.8")
    check("leading-zero code kept", p.code == "012345")
    check("LAN ip first", p.hosts.first() == "192.168.0.8")
    check(".local last", p.hosts.last() == "169.254.9.9" ||
        p.hosts.last() == "MacBook.local")
    check("all candidates kept", p.hosts.size == 4)

    // Semicolon / pipe separators + embedded host:port
    p = PairPayloadParser.parse(
        "mydesk://pair?code=123-456&ips=192.168.1.9:9000;10.0.0.2")
    check("dashed code cleaned", p.code == "123456")
    check("embedded port used", p.port == 9000)
    check("embedded port stripped from host",
        p.hosts.first() == "192.168.1.9")

    // Authority host form
    p = PairPayloadParser.parse(
        "mydesk://192.168.1.30:8765/pair?code=654321")
    check("authority host", p.hosts == listOf("192.168.1.30"))
    check("authority code", p.code == "654321")

    // Repeated ip= fields + host= alias
    p = PairPayloadParser.parse(
        "mydesk://pair?pin=111222&ip=10.0.0.9&host=PC.local")
    check("pin alias", p.code == "111222")
    check("repeated hosts", p.hosts.size == 2 &&
        p.hosts.first() == "10.0.0.9")

    // JSON payload with ips array
    p = PairPayloadParser.parse(
        "{\"code\":\"222333\",\"port\":8765,\"name\":\"MacBook\"," +
            "\"ips\":[\"MacBook.local\",\"192.168.1.40\"]}")
    check("json code", p.code == "222333")
    check("json name", p.name == "MacBook")
    check("json LAN first", p.hosts.first() == "192.168.1.40")

    // URL-encoded separators
    p = PairPayloadParser.parse(
        "mydesk://pair?code=333444&ips=192.168.1.50%2C10.0.0.7")
    check("url-encoded comma split", p.hosts.size == 2)

    // Old QR (no 6-digit code) stays invalid for caller
    p = PairPayloadParser.parse(
        "mydesk://pair?code=ABC123&ip=192.168.1.20")
    check("old code not 6 digits",
        !(p.code.length == 6 && p.code.all { it.isDigit() }))

    // No address at all -> empty hosts (discovery fallback)
    p = PairPayloadParser.parse("mydesk://pair?code=123456")
    check("no hosts", p.hosts.isEmpty() && p.code == "123456")

    // Real Windows QR (hub.js pairingUri)
    p = PairPayloadParser.parse(
        "mydesk://pair?ip=192.168.1.20&port=8765" +
            "&code=123456&platform=windows")
    check("windows platform", p.platform == "windows")
    check("windows ip+code", p.hosts == listOf("192.168.1.20")
        && p.code == "123456" && p.port == 8765)

    // Real Mac QR (server.js qrMatrix): no platform
    p = PairPayloadParser.parse(
        "mydesk://pair?ip=192.168.1.20&port=8765&code=123456")
    check("mac qr no platform", p.platform == "")
    check("mac qr ip+code", p.hosts == listOf("192.168.1.20")
        && p.code == "123456")

    // Semicolon-separated query pairs
    p = PairPayloadParser.parse(
        "mydesk://pair?code=123456;ip=10.0.0.3;port=8765")
    check("semicolon query", p.code == "123456" &&
        p.hosts == listOf("10.0.0.3"))

    // Bare ip:port:code and code@ip shapes
    p = PairPayloadParser.parse("192.168.1.9:8765:123456")
    check("bare ip port code", p.code == "123456" &&
        p.hosts.contains("192.168.1.9"))
    p = PairPayloadParser.parse("123456@192.168.1.9")
    check("bare code@ip", p.code == "123456" &&
        p.hosts == listOf("192.168.1.9"))

    // JSON with platform
    p = PairPayloadParser.parse(
        "{\"code\":\"123456\",\"platform\":\"windows\"," +
            "\"ip\":\"192.168.1.7\",\"port\":8765}")
    check("json platform", p.platform == "windows" &&
        p.hosts == listOf("192.168.1.7"))

    // New desktop QR (rn v1.0.9): code + ips list +
    // port + platform=mac|windows + name, dono slot.
    p = PairPayloadParser.parse(
        "mydesk://pair?code=123456&ips=192.168.1.20," +
            "10.0.0.5&port=8765&platform=mac" +
            "&name=MacBook%20Air")
    check("desktop mac qr platform", p.platform == "mac")
    check("desktop mac qr name decoded",
        p.name == "MacBook Air")
    check("desktop mac qr ips ranked",
        p.hosts == listOf("192.168.1.20", "10.0.0.5"))
    check("desktop mac qr code+port",
        p.code == "123456" && p.port == 8765)
    p = PairPayloadParser.parse(
        "mydesk://pair?code=654321&ips=192.168.1.30" +
            "&port=8765&platform=windows&name=DESKTOP-PC")
    check("desktop windows qr platform",
        p.platform == "windows")
    check("desktop windows qr name+ip",
        p.name == "DESKTOP-PC" &&
            p.hosts == listOf("192.168.1.30"))

    if (fails > 0) {
        println("$fails FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ALL PASS")
}
