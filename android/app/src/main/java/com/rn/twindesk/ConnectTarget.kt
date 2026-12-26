package com.rn.twindesk

/**
 * Connect-target identity guard (v6.10, wrong-device bug).
 *
 * The Dashboard has two slots — MacBook and Windows PC.
 * Tapping Connect on one slot must only ever send the
 * Allow request to that kind of device, never to the
 * other one. The old connectTap() filtered the other
 * slot's IP out of the discovery list and then fell back
 * to the UNFILTERED list when the filter emptied it
 * (`.ifEmpty { found }`), so with only the Mac awake,
 * "Windows PC + Connect" sent the Allow request to the
 * Mac and saved the Mac into the PC slot.
 *
 * This object is the single place that decides which
 * discovered computers may receive an Allow request for
 * the selected slot. It never falls back to the other
 * device:
 *
 *  - A candidate positively identified as the selected
 *    kind (discovery platform, saved deviceId, or saved
 *    slot IP) is eligible; when any such candidate
 *    exists, ONLY those are eligible.
 *  - A candidate positively identified as the OTHER
 *    kind (platform, other slot's deviceId or IP) is
 *    never eligible.
 *  - A candidate with no identity signal at all is
 *    eligible only when it is the single remaining
 *    candidate (fresh pairing, one computer awake).
 *    Two or more unidentified candidates are ambiguous:
 *    none is eligible and the user is told to scan the
 *    QR code instead of guessing which is which.
 *  - An IP saved in BOTH slots (contamination from the
 *    old bug) identifies neither slot by itself.
 *
 * No Android dependencies, so it is unit-testable on the
 * JVM (tests/TestConnectTarget.kt).
 */
object ConnectTarget {

    data class Candidate(
        val name: String,
        val ip: String,
        val port: Int,
        val platform: String = "",
        val deviceId: String = ""
    )

    /** "windows" | "mac" | "" from any peer spelling. */
    fun normalizePlatform(raw: String): String {
        val p = raw.trim().lowercase()
        return when {
            // "darwin" contains "win" — Mac check first.
            p.contains("mac") || p.contains("darwin") ||
                p.contains("osx") -> "mac"
            p.contains("win") || p == "pc" -> "windows"
            else -> ""
        }
    }

    fun wantedPlatform(pcSelected: Boolean): String =
        if (pcSelected) "windows" else "mac"

    /**
     * Eligible Allow-request targets for the selected
     * slot, best identity first. Empty means: do not
     * send an Allow request to anyone.
     */
    fun select(
        pcSelected: Boolean,
        found: List<Candidate>,
        macIp: String,
        pcIp: String,
        macDeviceId: String,
        pcDeviceId: String
    ): List<Candidate> {
        val wanted = wantedPlatform(pcSelected)
        val other = if (pcSelected) "mac" else "windows"
        val wantedIp = (if (pcSelected) pcIp else macIp).trim()
        val otherIp = (if (pcSelected) macIp else pcIp).trim()
        val wantedId =
            (if (pcSelected) pcDeviceId else macDeviceId).trim()
        val otherId =
            (if (pcSelected) macDeviceId else pcDeviceId).trim()
        // Same IP in both slots = old-bug contamination;
        // it proves nothing about either slot.
        val sharedIp = wantedIp.isNotBlank() &&
            wantedIp == otherIp

        fun platformOf(c: Candidate) =
            normalizePlatform(c.platform)

        fun isOther(c: Candidate): Boolean {
            if (platformOf(c) == other) return true
            if (otherId.isNotBlank() &&
                c.deviceId.trim() == otherId &&
                c.deviceId.trim() != wantedId) return true
            if (otherIp.isNotBlank() && c.ip.trim() == otherIp &&
                platformOf(c) != wanted &&
                !(wantedId.isNotBlank() &&
                    c.deviceId.trim() == wantedId)) return true
            return false
        }

        // Identity strength: platform 3, deviceId 2, IP 1.
        fun strength(c: Candidate): Int = when {
            platformOf(c) == wanted -> 3
            wantedId.isNotBlank() &&
                c.deviceId.trim() == wantedId -> 2
            wantedIp.isNotBlank() && !sharedIp &&
                c.ip.trim() == wantedIp -> 1
            else -> 0
        }

        val usable = found.filter {
            it.ip.isNotBlank() && !isOther(it)
        }.distinctBy { it.ip.trim() to it.port }
        val positive = usable.filter { strength(it) > 0 }
        if (positive.isNotEmpty()) {
            return positive.sortedByDescending { strength(it) }
        }
        // No positive identity: a single unidentified
        // candidate is the fresh-pairing case. More than
        // one is ambiguous — never guess, never fall
        // back to the other device.
        return if (usable.size == 1) usable else emptyList()
    }

    /** True when discovery found computers but none could
     *  be identified as the selected kind (ambiguous). */
    fun isAmbiguous(
        pcSelected: Boolean,
        found: List<Candidate>,
        macIp: String,
        pcIp: String,
        macDeviceId: String,
        pcDeviceId: String
    ): Boolean = found.isNotEmpty() && select(
        pcSelected, found, macIp, pcIp,
        macDeviceId, pcDeviceId).isEmpty()
}
