package com.rn.twindesk

/** JVM regression test for 6-digit pairing code entry
 *  (rn v1.0.9: desktop QR + typed code; code must
 *  never go to the wrong device and a wrong code
 *  must change nothing — caller saves only after a
 *  verified ping).
 *  Run: tests/run_pairing_code_test.sh */
fun main() {
    var fails = 0
    var total = 0
    fun check(name: String, cond: Boolean) {
        total++
        println((if (cond) "PASS " else "FAIL ") + name)
        if (!cond) fails++
    }
    fun c(name: String, ip: String, platform: String = "",
          deviceId: String = "") =
        ConnectTarget.Candidate(name, ip, 8765, platform,
            deviceId)
    fun ips(list: List<ConnectTarget.Candidate>) =
        list.map { it.ip }

    // --- normalize: 123456 / 123-456 / spaces ---
    check("plain code", PairingCode.normalize("123456") ==
        "123456")
    check("dashed code", PairingCode.normalize("123-456") ==
        "123456")
    check("spaced code", PairingCode.normalize("123 456") ==
        "123456")
    check("leading zeros kept",
        PairingCode.normalize("012-345") == "012345")
    check("outer spaces trimmed",
        PairingCode.normalize(" 123456 ") == "123456")
    check("5 digits rejected",
        PairingCode.normalize("12345") == null)
    check("7 digits rejected",
        PairingCode.normalize("1234567") == null)
    check("letters rejected",
        PairingCode.normalize("12345a") == null)
    check("empty rejected",
        PairingCode.normalize("") == null &&
            PairingCode.normalize("   ") == null)
    check("isValid mirrors normalize",
        PairingCode.isValid("123-456") &&
            !PairingCode.isValid("1234"))

    // --- QR slot routing: QR platform decides ---
    check("windows QR -> PC slot",
        PairingCode.qrSlotIsPc("windows"))
    check("mac QR -> Mac slot",
        !PairingCode.qrSlotIsPc("mac"))
    check("legacy QR no platform -> Mac slot",
        !PairingCode.qrSlotIsPc(""))
    check("darwin QR -> Mac slot",
        !PairingCode.qrSlotIsPc("darwin"))

    // New desktop QR payloads end to end: parse + slot.
    val macQr = PairPayloadParser.parse(
        "mydesk://pair?code=123456&ips=192.168.1.20," +
            "10.0.0.5&port=8765&platform=mac" +
            "&name=MacBook%20Air")
    check("desktop Mac QR parsed",
        macQr.code == "123456" && macQr.port == 8765 &&
            macQr.platform == "mac" &&
            macQr.name == "MacBook Air" &&
            macQr.hosts.first() == "192.168.1.20")
    check("desktop Mac QR routes to Mac slot",
        !PairingCode.qrSlotIsPc(macQr.platform))
    val pcQr = PairPayloadParser.parse(
        "mydesk://pair?code=654321&ips=192.168.1.30" +
            "&port=8765&platform=windows&name=DESKTOP-PC")
    check("desktop Windows QR parsed",
        pcQr.code == "654321" &&
            pcQr.platform == "windows" &&
            pcQr.name == "DESKTOP-PC" &&
            pcQr.hosts == listOf("192.168.1.30"))
    check("desktop Windows QR routes to PC slot",
        PairingCode.qrSlotIsPc(pcQr.platform))

    // --- candidates: selected slot only ---
    val mac = c("MacBook", "192.168.1.20", "mac")
    val pc = c("DESKTOP-PC", "192.168.1.30", "windows")
    check("PC code, both found -> only PC",
        ips(PairingCode.candidatesForCode(true,
            listOf(mac, pc), "", "", "", "", 8765,
            "Windows PC")) == listOf("192.168.1.30"))
    check("Mac code, both found -> only Mac",
        ips(PairingCode.candidatesForCode(false,
            listOf(mac, pc), "", "", "", "", 8765,
            "MacBook")) == listOf("192.168.1.20"))
    check("PC code, only Mac found, no saved PC -> empty",
        PairingCode.candidatesForCode(true, listOf(mac),
            "192.168.1.20", "", "", "", 8765,
            "Windows PC").isEmpty())
    check("Mac code, only PC found, no saved Mac -> empty",
        PairingCode.candidatesForCode(false, listOf(pc),
            "", "192.168.1.30", "", "", 8765,
            "MacBook").isEmpty())
    val unknown1 = c("Computer", "192.168.1.40")
    val unknown2 = c("Computer", "192.168.1.41")
    check("PC code, two unknown, nothing saved -> empty",
        PairingCode.candidatesForCode(true,
            listOf(unknown1, unknown2), "", "", "", "",
            8765, "Windows PC").isEmpty())
    check("PC code, single unknown -> that one",
        ips(PairingCode.candidatesForCode(true,
            listOf(unknown1), "", "", "", "", 8765,
            "Windows PC")) == listOf("192.168.1.40"))

    // --- saved-IP fallback: same slot only ---
    check("discovery empty -> saved PC IP fallback",
        ips(PairingCode.candidatesForCode(true,
            emptyList(), "192.168.1.20", "192.168.1.30",
            "", "", 8765, "Windows PC")) ==
            listOf("192.168.1.30"))
    check("discovery empty -> saved Mac IP fallback",
        ips(PairingCode.candidatesForCode(false,
            emptyList(), "192.168.1.20", "192.168.1.30",
            "", "", 8765, "MacBook")) ==
            listOf("192.168.1.20"))
    check("only other device found, saved slot IP tried",
        ips(PairingCode.candidatesForCode(true,
            listOf(mac), "192.168.1.20", "192.168.1.30",
            "", "", 8765, "Windows PC")) ==
            listOf("192.168.1.30"))
    check("saved IP is the other device -> empty",
        PairingCode.candidatesForCode(true, listOf(mac),
            "", "192.168.1.20", "", "", 8765,
            "Windows PC").isEmpty())
    check("shared IP both slots -> no fallback",
        PairingCode.candidatesForCode(true, emptyList(),
            "192.168.1.20", "192.168.1.20", "", "",
            8765, "Windows PC").isEmpty())
    check("no saved IP, nothing found -> empty",
        PairingCode.candidatesForCode(false, emptyList(),
            "", "192.168.1.30", "", "", 8765,
            "MacBook").isEmpty())
    check("fallback keeps saved port",
        PairingCode.candidatesForCode(true, emptyList(),
            "", "192.168.1.30", "", "", 9000,
            "Windows PC").first().port == 9000)
    check("fallback bad port -> 8765",
        PairingCode.candidatesForCode(true, emptyList(),
            "", "192.168.1.30", "", "", 0,
            "Windows PC").first().port == 8765)
    // Saved address now answers as the other deviceId.
    val movedMac = c("MacBook", "192.168.1.30", "",
        "mac-id-1")
    check("saved PC IP now Mac deviceId -> empty",
        PairingCode.candidatesForCode(true,
            listOf(movedMac), "192.168.1.20",
            "192.168.1.30", "mac-id-1", "pc-id-1",
            8765, "Windows PC").isEmpty())

    println()
    if (fails > 0) {
        println("$fails of $total FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ALL $total PASS")
}
