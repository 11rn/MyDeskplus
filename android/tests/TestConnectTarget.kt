package com.rn.twindesk

/** JVM regression test for the connect-target guard
 *  (v6.10 wrong-device bug: Windows PC selected +
 *  Connect requested Allow from the Mac).
 *  Run: tests/run_connect_target_test.sh */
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

    val mac = c("MacBook", "192.168.1.20")
    val pc = c("DESKTOP-PC", "192.168.1.30")

    // The reported bug: PC selected, only the known Mac
    // awake -> nobody may receive the Allow request.
    check("PC selected, only known Mac found -> empty",
        ConnectTarget.select(true, listOf(mac),
            "192.168.1.20", "", "", "").isEmpty())
    check("Mac selected, only known PC found -> empty",
        ConnectTarget.select(false, listOf(pc),
            "", "192.168.1.30", "", "").isEmpty())

    // Both awake, both known: only the selected one.
    check("PC selected, both known -> only PC",
        ips(ConnectTarget.select(true, listOf(mac, pc),
            "192.168.1.20", "192.168.1.30", "", "")) ==
            listOf("192.168.1.30"))
    check("Mac selected, both known -> only Mac",
        ips(ConnectTarget.select(false, listOf(mac, pc),
            "192.168.1.20", "192.168.1.30", "", "")) ==
            listOf("192.168.1.20"))

    // Platform-tagged discovery, nothing saved yet.
    val macP = c("MacBook", "192.168.1.20", "mac")
    val pcP = c("DESKTOP-PC", "192.168.1.30", "windows")
    check("PC selected, platform tags -> only Windows",
        ips(ConnectTarget.select(true, listOf(macP, pcP),
            "", "", "", "")) == listOf("192.168.1.30"))
    check("Mac selected, platform tags -> only Mac",
        ips(ConnectTarget.select(false, listOf(macP, pcP),
            "", "", "", "")) == listOf("192.168.1.20"))
    check("PC selected, only Mac platform found -> empty",
        ConnectTarget.select(true, listOf(macP),
            "", "", "", "").isEmpty())
    check("platform spellings normalised",
        ConnectTarget.normalizePlatform("Windows 11") ==
            "windows" &&
            ConnectTarget.normalizePlatform("darwin") ==
                "mac" &&
            ConnectTarget.normalizePlatform("android") == "")

    // Positive identity beats unidentified candidates:
    // no guessing at the unknown box beside the real PC.
    val unknown = c("Computer", "192.168.1.40")
    check("PC known + unknown beside it -> only PC",
        ips(ConnectTarget.select(true, listOf(unknown, pc),
            "192.168.1.20", "192.168.1.30", "", "")) ==
            listOf("192.168.1.30"))

    // Fresh pairing: one unidentified computer awake.
    check("PC selected, single unknown -> that one",
        ips(ConnectTarget.select(true, listOf(pc),
            "192.168.1.20", "", "", "")) ==
            listOf("192.168.1.30"))
    check("Mac selected, single unknown -> that one",
        ips(ConnectTarget.select(false, listOf(mac),
            "", "192.168.1.30", "", "")) ==
            listOf("192.168.1.20"))

    // Two unidentified computers, nothing saved:
    // ambiguous, never guess (QR scan instead).
    check("PC selected, two unknown -> empty",
        ConnectTarget.select(true, listOf(mac, pc),
            "", "", "", "").isEmpty())
    check("Mac selected, two unknown -> empty",
        ConnectTarget.select(false, listOf(mac, pc),
            "", "", "", "").isEmpty())
    check("ambiguous flag set",
        ConnectTarget.isAmbiguous(true, listOf(mac, pc),
            "", "", "", ""))

    // deviceId identity (remembered pairing, IP changed).
    val macMoved = c("MacBook", "192.168.1.99", "",
        "mac-id-1")
    val pcMoved = c("DESKTOP-PC", "192.168.1.98", "",
        "pc-id-1")
    check("PC selected, deviceIds -> only PC (new IP)",
        ips(ConnectTarget.select(true,
            listOf(macMoved, pcMoved),
            "192.168.1.20", "192.168.1.30",
            "mac-id-1", "pc-id-1")) ==
            listOf("192.168.1.98"))
    check("Mac selected, only PC deviceId -> empty",
        ConnectTarget.select(false, listOf(pcMoved),
            "192.168.1.20", "192.168.1.30",
            "mac-id-1", "pc-id-1").isEmpty())

    // Contamination from the old bug: same IP in both
    // slots identifies neither; platform still can.
    check("shared IP, PC selected, no platform -> empty",
        ConnectTarget.select(true, listOf(mac),
            "192.168.1.20", "192.168.1.20", "", "")
            .isEmpty())
    check("shared IP but Windows platform -> PC allowed",
        ips(ConnectTarget.select(true,
            listOf(c("DESKTOP-PC", "192.168.1.20",
                "windows")),
            "192.168.1.20", "192.168.1.20", "", "")) ==
            listOf("192.168.1.20"))
    check("shared IP, Mac platform, PC selected -> empty",
        ConnectTarget.select(true, listOf(macP),
            "192.168.1.20", "192.168.1.20", "", "")
            .isEmpty())

    // Nothing found / blank IPs.
    check("nothing found -> empty",
        ConnectTarget.select(true, emptyList(),
            "192.168.1.20", "192.168.1.30", "", "")
            .isEmpty())
    check("blank IP candidate ignored",
        ConnectTarget.select(true,
            listOf(c("Ghost", "")), "", "", "", "")
            .isEmpty())

    println()
    if (fails > 0) {
        println("$fails of $total FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ALL $total PASS")
}
