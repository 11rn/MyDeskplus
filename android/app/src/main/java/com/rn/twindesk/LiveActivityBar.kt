package com.rn.twindesk

/**
 * Live Activity bar sizing (rn, v1.0.9): the bar sits
 * attached above the tab bar at its compact original
 * size. A big activity — a file transfer, connecting,
 * a call, mirroring, an update, or any long status —
 * expands it automatically so the full text fits;
 * when the activity ends (or a short status ages
 * out) it returns to the original compact size on
 * its own. No tap needed either way.
 *
 * Pure logic, no Android dependencies, so it is
 * unit-testable on the JVM (tests/TestLiveActivityBar.kt).
 * MainActivity only renders what this decides.
 */
object LiveActivityBar {

    /** Compact original height / expanded height (dp). */
    const val COMPACT_HEIGHT_DP = 54
    const val EXPANDED_HEIGHT_DP = 96

    /** A non-held big status stays expanded this long. */
    const val EXPAND_MS = 5_000L

    /**
     * A held status (transfer progress) with no fresh
     * update for this long is treated as finished, so
     * the bar can never stay expanded forever.
     */
    const val HOLD_STALE_MS = 8_000L

    private val BIG_WORDS = listOf(
        "transfer", "sending", "receiving", "upload",
        "download", "connecting", "searching",
        "waiting for allow", "ringing", "calling",
        "mirroring", "second monitor", "updating",
        "installing", "screenshot", "recording",
        "pairing", "cancelling", "cancelled transfer")

    /** Is this status a "big activity" worth expanding? */
    fun isBigActivity(
        text: String,
        hold: Boolean,
        transferActive: Boolean
    ): Boolean {
        if (text.isBlank()) return false
        if (hold || transferActive) return true
        if (text.length > 48) return true
        val t = text.lowercase()
        return BIG_WORDS.any { it in t }
    }

    /**
     * Should the bar be expanded right now? Expanded
     * only while the big activity is actually running
     * (transfer active / held progress still fresh)
     * or briefly after a big status arrives; after
     * that it shrinks back to the original size.
     */
    fun isExpanded(
        text: String,
        hold: Boolean,
        transferActive: Boolean,
        statusAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (!isBigActivity(text, hold, transferActive))
            return false
        if (transferActive) return true
        val age = nowMs - statusAtMs
        return if (hold) age in 0 until HOLD_STALE_MS
        else age in 0 until EXPAND_MS
    }

    fun heightDp(expanded: Boolean): Int =
        if (expanded) EXPANDED_HEIGHT_DP
        else COMPACT_HEIGHT_DP

    /** Status lines shown: full text expanded, one
     *  ellipsised line at the original size. */
    fun maxLines(expanded: Boolean): Int =
        if (expanded) 3 else 1
}
