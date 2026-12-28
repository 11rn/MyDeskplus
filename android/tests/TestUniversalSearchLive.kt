package com.rn.twindesk

/** JVM test for Universal Search live typing +
 *  Settings index + Send destinations (rn v1.0.9).
 *  Run: tests/run_universal_search_live_test.sh */
fun main() {
    var fails = 0
    var total = 0
    fun check(name: String, cond: Boolean) {
        total++
        println((if (cond) "PASS " else "FAIL ") + name)
        if (!cond) fails++
    }
    fun titles(q: String) =
        SettingsIndex.search(q).map { it.title }
    fun dests(source: String, mac: Boolean, pc: Boolean) =
        SendDestinations.forSource(source, mac, pc)
            .map { it.device }
    fun labels(source: String, mac: Boolean, pc: Boolean) =
        SendDestinations.forSource(source, mac, pc)
            .map { SendDestinations.label(it) }

    // --- live typing gate + stale guard ---
    check("debounce set", LiveSearch.DEBOUNCE_MS in 200..800)
    check("1 char no live file search",
        !LiveSearch.shouldSearch("a"))
    check("2 chars live search",
        LiveSearch.shouldSearch("ab"))
    check("spaces trimmed",
        !LiveSearch.shouldSearch(" a ") &&
            LiveSearch.shouldSearch(" ab "))
    check("same request not stale",
        !LiveSearch.isStale("r1", "r1"))
    check("old request stale",
        LiveSearch.isStale("r1", "r2"))
    check("blank request stale",
        LiveSearch.isStale("", "r2"))

    // --- Settings index: asal options hi ---
    check("index has 13 real options",
        SettingsIndex.ENTRIES.size == 13)
    check("theme first, above Connected Devices",
        SettingsIndex.ENTRIES.first().title == "Theme" &&
            SettingsIndex.ENTRIES[1].title ==
                "Connected Devices")
    check("theme search", titles("theme") ==
        listOf("Theme"))
    check("dark search finds Theme",
        "Theme" in titles("dark"))
    check("clipboard search",
        titles("clipboard") ==
            listOf("Clipboard · Auto Sync"))
    check("dnd search", titles("dnd") ==
        listOf("Do Not Disturb"))
    check("wifi search finds Network",
        "Network · Auto-connect" in titles("wifi"))
    check("update search finds About",
        "About" in titles("update"))
    check("shelf search", titles("shelf") ==
        listOf("Shelf"))
    check("multi-token search",
        titles("show windows") ==
            listOf("Show Windows PC"))
    check("no match empty",
        titles("zzzz").isEmpty())
    check("short query empty",
        titles("t").isEmpty() && titles("").isEmpty())
    check("title match ranks first",
        titles("show").first().startsWith("Show"))

    // --- Send destinations (sabse naya correction):
    // button tabhi jab device connected; disconnected
    // bilkul hide; source ka button nahi. ---
    check("phone file, both connected -> two buttons",
        labels("phone", true, true) == listOf(
            "Send to Mac", "Send to Windows PC"))
    check("phone file, only Mac -> one button",
        labels("phone", true, false) ==
            listOf("Send to Mac"))
    check("phone file, only PC -> one button",
        labels("phone", false, true) ==
            listOf("Send to Windows PC"))
    check("phone file, none connected -> no button",
        dests("phone", false, false).isEmpty())
    check("phone source has no Phone button",
        "phone" !in dests("phone", true, true))
    check("mac file, PC connected -> Phone + PC",
        dests("mac", true, true) ==
            listOf("phone", "pc"))
    check("mac file, PC offline -> Phone only",
        dests("mac", true, false) == listOf("phone"))
    check("pc file, Mac connected -> Phone + Mac",
        dests("pc", true, true) ==
            listOf("phone", "mac"))
    check("pc file, Mac offline -> Phone only",
        dests("pc", false, true) == listOf("phone"))
    check("source never duplicated",
        listOf("phone", "mac", "pc").all { src ->
            src !in dests(src, true, true) })

    // Voice Wake / Wake Phrase delete (rn,
    // 28 Dec 2026): search mein bhi nahi aayein.
    check("voice wake setting deleted",
        SettingsIndex.search("voice wake")
            .none { it.title == "Voice Wake" } &&
            SettingsIndex.ENTRIES
                .none { it.title == "Voice Wake" })
    check("wake phrase setting deleted",
        SettingsIndex.search("wake phrase")
            .none { it.title == "Wake Phrase" } &&
            SettingsIndex.ENTRIES
                .none { it.title == "Wake Phrase" })

    println()
    if (fails > 0) {
        println("$fails of $total FAILED")
        kotlin.system.exitProcess(1)
    }
    println("ALL $total PASS")
}
