package com.rn.twindesk

/** JVM test for Live Activity bar sizing (rn v1.0.9:
 *  badi activity par bar automatic bada, khatam hote
 *  hi wapas original compact size).
 *  Run: tests/run_live_activity_bar_test.sh */
fun main() {
    var fails = 0
    var total = 0
    fun check(name: String, cond: Boolean) {
        total++
        println((if (cond) "PASS " else "FAIL ") + name)
        if (!cond) fails++
    }
    val now = 1_000_000L

    // Compact original size is the resting state.
    check("idle stays compact",
        !LiveActivityBar.isExpanded("", false, false,
            now, now))
    check("short status stays compact",
        !LiveActivityBar.isExpanded("Connected ✓",
            false, false, now, now))
    check("compact height is original size",
        LiveActivityBar.heightDp(false) ==
            LiveActivityBar.COMPACT_HEIGHT_DP &&
            LiveActivityBar.maxLines(false) == 1)

    // Big activity expands automatically.
    check("transfer active expands",
        LiveActivityBar.isExpanded(
            "Sending photo.jpg — 42%", true, true,
            now, now))
    check("held progress expands while fresh",
        LiveActivityBar.isExpanded(
            "Receiving file — 80%", true, false,
            now, now))
    check("connecting expands",
        LiveActivityBar.isExpanded(
            "Searching for your Windows PC on Wi-Fi…",
            false, false, now, now))
    check("waiting for Allow expands",
        LiveActivityBar.isExpanded(
            "Waiting for Allow on MacBook…",
            false, false, now, now))
    check("long status expands",
        LiveActivityBar.isExpanded(
            "That pairing code does not match your " +
                "Windows PC. Check the code shown there.",
            false, false, now, now))
    check("expanded height bigger, 3 lines",
        LiveActivityBar.heightDp(true) >
            LiveActivityBar.heightDp(false) &&
            LiveActivityBar.maxLines(true) == 3)

    // ...and returns to the original size by itself.
    check("big status shrinks back after expand window",
        !LiveActivityBar.isExpanded(
            "Searching for your Windows PC on Wi-Fi…",
            false, false, now,
            now + LiveActivityBar.EXPAND_MS))
    check("still expanded just inside window",
        LiveActivityBar.isExpanded(
            "Searching for your Windows PC on Wi-Fi…",
            false, false, now,
            now + LiveActivityBar.EXPAND_MS - 1))
    check("stale held progress shrinks back",
        !LiveActivityBar.isExpanded(
            "Sending photo.jpg — 42%", true, false,
            now, now + LiveActivityBar.HOLD_STALE_MS))
    check("transfer end + short done status compact",
        !LiveActivityBar.isExpanded("File sent ✓",
            false, false, now, now))
    check("blank status never expands",
        !LiveActivityBar.isExpanded("", true, true,
            now, now))

    println()
    if (fails > 0) {
        println("$fails of $total FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ALL $total PASS")
}
