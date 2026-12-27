package com.rn.twindesk

/**
 * Add Device network plan (v1.0.9, rn): Settings me
 * "Add Device" — Dashboard par koi plus button nahi.
 *
 * Teen network haalat, teeno sach:
 *  - SAME_WIFI: phone aur computer ek hi Wi-Fi par —
 *    purana discovery + Connect + Allow flow chalta hai.
 *  - PHONE_HOTSPOT: computer is phone ke hotspot se
 *    juda hai — ye bhi ek hi local network hai, wahi
 *    discovery (saare interface par broadcast) + Allow
 *    flow chalta hai.
 *  - OTHER_NETWORK: alag Wi-Fi / mobile data. Mac
 *    aur Windows PC dono ke liye asal try hoti hai:
 *    us slot ke saved address par seedha Allow
 *    request (VPN / routed network par ye chal
 *    sakta hai). Lekin internet relay abhi hai hi
 *    nahi (PROTOCOL.md: remote relay non-goal, koi
 *    server nahi), isliye aam alag network par ye
 *    try fail hogi — tab limit saaf shabdon me
 *    dikhti hai, jhootha "Connected" kabhi nahi.
 *    Connected tabhi, jab Allow + ping verify ho.
 *
 * Data hamesha encrypted rehta hai: Allow pairing ke
 * baad mila token hi AES-256-GCM key banata hai
 * (Hub.kt), isliye jo bhi network ho, beech wala
 * data padh nahi sakta. Relay aaye to bhi yahi
 * encryption rahega — relay sirf encrypted data
 * aage bhejega.
 *
 * No Android dependencies, so it is unit-testable on
 * the JVM (tests/TestAddDevice.kt).
 */
object AddDevice {

    enum class Network { SAME_WIFI, PHONE_HOTSPOT, OTHER_NETWORK }

    /** Internet relay abhi maujood nahi hai. Jab asal
     *  relay bane, sirf ye true hoga aur OTHER_NETWORK
     *  ka rasta wahi se khulega — usse pehle nahi. */
    const val RELAY_AVAILABLE = false

    data class Plan(
        /** True = local discovery + Allow flow chalao. */
        val attemptLocalConnect: Boolean,
        /** True = saved address par seedha Allow
         *  request try karo (other network, dono
         *  device). Verify na ho to connected nahi. */
        val attemptDirectConnect: Boolean = false,
        /** User ko dikhne wala saaf English message. */
        val message: String
    )

    fun plan(network: Network, deviceName: String): Plan =
        when (network) {
            Network.SAME_WIFI -> Plan(
                attemptLocalConnect = true,
                message = "Keep MyDesk Plus open on your " +
                    "$deviceName on the same Wi-Fi, then " +
                    "tap Allow there. Your data stays " +
                    "end-to-end encrypted (AES-256-GCM).")
            Network.PHONE_HOTSPOT -> Plan(
                attemptLocalConnect = true,
                message = "Join your $deviceName to this " +
                    "phone's hotspot, keep MyDesk Plus " +
                    "open there, then tap Allow there. " +
                    "Your data stays end-to-end " +
                    "encrypted (AES-256-GCM).")
            Network.OTHER_NETWORK ->
                if (RELAY_AVAILABLE) Plan(
                    attemptLocalConnect = false,
                    attemptDirectConnect = true,
                    message = "Connecting over another " +
                        "network goes through the relay; " +
                        "your data stays end-to-end " +
                        "encrypted (AES-256-GCM), so the " +
                        "relay cannot read it.")
                else Plan(
                    attemptLocalConnect = false,
                    attemptDirectConnect = true,
                    message = "Trying your $deviceName " +
                        "directly at its saved address. " +
                        "Limit: MyDesk Plus does not " +
                        "have an internet relay yet, so " +
                        "this only works if that address " +
                        "is reachable from this network " +
                        "(for example over a VPN). If it " +
                        "is not reachable, nothing will " +
                        "be connected. Your data stays " +
                        "end-to-end encrypted " +
                        "(AES-256-GCM).")
        }

    /** Other-network try ke liye saved address hi nahi. */
    fun noSavedAddressMessage(deviceName: String): String =
        "Your $deviceName has no saved address on this " +
            "phone yet, so there is nothing to try on " +
            "another network. Limit: MyDesk Plus does " +
            "not have an internet relay yet. Add your " +
            "$deviceName once on the same Wi-Fi or " +
            "this phone's hotspot first — nothing was " +
            "connected. Your data stays end-to-end " +
            "encrypted (AES-256-GCM)."

    /** Other-network direct try fail: limit saaf. */
    fun otherNetworkFailedMessage(
        deviceName: String, detail: String = ""): String =
        "Could not connect to your $deviceName on " +
            "this network, so nothing was connected. " +
            "Limit: MyDesk Plus does not have an " +
            "internet relay yet, so across different " +
            "networks it can only connect when your " +
            "$deviceName's saved address is directly " +
            "reachable (for example over a VPN). Put " +
            "both devices on the same Wi-Fi, or join " +
            "your $deviceName to this phone's " +
            "hotspot, and try again." +
            if (detail.isBlank()) "" else "\n\n$detail"
}
