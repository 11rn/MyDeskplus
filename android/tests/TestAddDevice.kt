package com.rn.twindesk

/** AddDevice plan test: same Wi-Fi/hotspot = asal local
 *  connect koshish; other network = relay nahi, koi
 *  koshish nahi, saaf message. */
fun main() {
    var fails = 0
    fun check(name: String, cond: Boolean) {
        println((if (cond) "PASS " else "FAIL ") + name)
        if (!cond) fails++
    }

    val wifi = AddDevice.plan(
        AddDevice.Network.SAME_WIFI, "MacBook")
    check("same wifi attempts local connect",
        wifi.attemptLocalConnect)
    check("same wifi message encrypted",
        wifi.message.contains("AES-256-GCM"))

    val hotspot = AddDevice.plan(
        AddDevice.Network.PHONE_HOTSPOT, "Windows PC")
    check("hotspot attempts local connect",
        hotspot.attemptLocalConnect)
    check("hotspot message says join hotspot",
        hotspot.message.contains("hotspot"))
    check("hotspot message encrypted",
        hotspot.message.contains("AES-256-GCM"))

    val other = AddDevice.plan(
        AddDevice.Network.OTHER_NETWORK, "MacBook")
    check("relay not available yet",
        !AddDevice.RELAY_AVAILABLE)
    check("other network no local discovery attempt",
        !other.attemptLocalConnect)
    check("other network DOES try direct (Mac/PC dono)",
        other.attemptDirectConnect)
    check("other network limit saaf: relay missing",
        other.message.contains("does not have an internet relay yet"))
    check("other network says may not connect",
        other.message.contains("nothing will be connected"))
    check("other network never claims connected",
        !other.message.contains("Connected ✓") &&
            !other.message.startsWith("Connected"))
    check("other network reachable-only limit",
        other.message.contains("reachable") &&
            other.message.contains("VPN"))
    check("other network message encrypted",
        other.message.contains("AES-256-GCM"))
    for (dev in listOf("MacBook", "Windows PC")) {
        val o = AddDevice.plan(
            AddDevice.Network.OTHER_NETWORK, dev)
        check("other network try for $dev",
            o.attemptDirectConnect &&
                o.message.contains(dev))
        val noAddr = AddDevice.noSavedAddressMessage(dev)
        check("no saved address honest for $dev",
            noAddr.contains("nothing was connected") &&
                noAddr.contains("relay"))
        val failed = AddDevice.otherNetworkFailedMessage(
            dev, "detail-x")
        check("failed try limit saaf for $dev",
            failed.contains("nothing was connected") &&
                failed.contains("does not have an internet relay yet") &&
                failed.contains("same Wi-Fi") &&
                failed.contains("hotspot") &&
                failed.contains("detail-x"))
    }

    if (fails > 0) {
        println("$fails FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ALL PASS")
}
