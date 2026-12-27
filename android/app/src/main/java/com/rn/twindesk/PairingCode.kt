package com.rn.twindesk

/**
 * 6-digit pairing code entry (rn, v1.0.9): the desktop
 * shows a QR code AND a 6-digit pairing code
 * (phoneCode); the phone can scan the QR or type the
 * code. Typing the code must be exactly as safe as
 * scanning:
 *
 *  - Candidates come from [ConnectTarget.select] for
 *    the SELECTED slot only, so the code is never sent
 *    to the other device (wrong-device guard, v6.10).
 *  - The only fallback is the saved IP of that same
 *    slot, and only when it is not also saved in the
 *    other slot (old-bug contamination) and discovery
 *    has not positively identified that address as
 *    the other kind of device.
 *  - The caller pings the candidates with the typed
 *    code and saves the pairing only after a verified
 *    answer, so a wrong code changes nothing.
 *
 * No Android dependencies, so it is unit-testable on
 * the JVM (tests/TestPairingCode.kt).
 */
object PairingCode {

    /**
     * "123456" / "123-456" / "123 456" -> "123456".
     * Anything that is not exactly 6 digits after
     * removing spaces and hyphens is rejected (null),
     * so the caller can show a clear error and send
     * nothing anywhere. Leading zeros are kept.
     */
    fun normalize(raw: String): String? {
        val cleaned = raw.trim()
            .replace("-", "").replace(" ", "")
            .replace("\t", "")
        return if (cleaned.length == 6 &&
            cleaned.all { it.isDigit() }) cleaned
        else null
    }

    fun isValid(raw: String): Boolean =
        normalize(raw) != null

    /**
     * Which slot a scanned QR belongs to: true = the
     * Windows PC slot, false = the Mac slot. The QR's
     * own platform decides, never the slot selected on
     * the phone, so scanning the other device's QR
     * still saves into that device's slot. A QR with
     * no platform is a legacy Mac QR (Windows QRs have
     * always carried platform=windows; new desktop QRs
     * carry platform=mac|windows explicitly).
     */
    fun qrSlotIsPc(platform: String): Boolean =
        ConnectTarget.normalizePlatform(platform) ==
            "windows"

    /**
     * Candidates that may be pinged with the typed
     * code for the selected slot, best identity first.
     * Empty means: do not send the code to anyone.
     */
    fun candidatesForCode(
        pcSelected: Boolean,
        found: List<ConnectTarget.Candidate>,
        macIp: String,
        pcIp: String,
        macDeviceId: String,
        pcDeviceId: String,
        savedPort: Int,
        devName: String
    ): List<ConnectTarget.Candidate> {
        val selected = ConnectTarget.select(
            pcSelected, found, macIp, pcIp,
            macDeviceId, pcDeviceId)
        if (selected.isNotEmpty()) return selected

        // Saved-IP fallback, selected slot only. The
        // same address saved in both slots proves
        // nothing (contamination), and an address
        // discovery positively identified as the other
        // device must never receive this slot's code.
        val savedIp = (if (pcSelected) pcIp else macIp)
            .trim()
        val otherIp = (if (pcSelected) macIp else pcIp)
            .trim()
        if (savedIp.isBlank() || savedIp == otherIp)
            return emptyList()
        val other = if (pcSelected) "mac" else "windows"
        val wantedId = (if (pcSelected) pcDeviceId
            else macDeviceId).trim()
        val otherId = (if (pcSelected) macDeviceId
            else pcDeviceId).trim()
        val identifiedAsOther = found.any { c ->
            c.ip.trim() == savedIp &&
                (ConnectTarget.normalizePlatform(
                    c.platform) == other ||
                    (otherId.isNotBlank() &&
                        c.deviceId.trim() == otherId &&
                        c.deviceId.trim() != wantedId))
        }
        if (identifiedAsOther) return emptyList()
        return listOf(ConnectTarget.Candidate(
            devName, savedIp,
            if (savedPort in 1..65535) savedPort else 8765,
            ConnectTarget.wantedPlatform(pcSelected)))
    }
}
