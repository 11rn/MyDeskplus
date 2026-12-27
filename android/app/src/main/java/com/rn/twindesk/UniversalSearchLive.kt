package com.rn.twindesk

/**
 * Universal Search live typing (rn, v1.0.9): type
 * karte hi search chale, Enter / search button
 * required nahi. Debounce se har keystroke par
 * desktop ko request nahi jaati, aur stale-result
 * guard se purani query ka jawab nayi query ke
 * results ko kabhi overwrite nahi karta.
 *
 * Scope: phone ki apni files + connected Mac +
 * connected Windows PC ki files (disconnected device
 * search hi nahi hota, uska jhootha result kabhi
 * nahi) AUR phone app ki asal Settings options.
 * Settings result tap karne par Settings khulkar
 * usi option tak scroll + highlight hota hai.
 *
 * Pure logic, no Android dependencies, JVM-testable
 * (tests/TestUniversalSearchLive.kt).
 */
object LiveSearch {
    /** Type rukne ke itne ms baad asal search chale. */
    const val DEBOUNCE_MS = 400L

    /** Isse chhoti query par file search nahi chalta
     *  (1 akshar par teeno device scan bekaar hai);
     *  Enter/button phir bhi turant search karta hai. */
    const val MIN_CHARS = 2

    fun shouldSearch(raw: String): Boolean =
        raw.trim().length >= MIN_CHARS

    /** Purani query ka jawab ab kaam ka nahi. */
    fun isStale(resultRequestId: String,
                currentRequestId: String): Boolean =
        resultRequestId.isBlank() ||
            resultRequestId != currentRequestId
}

/**
 * Search result file ke Send destinations (rn
 * v1.0.9, sabse naya correction): Send button
 * tabhi dikhe jab wo device connected ho;
 * disconnected device ka option bilkul hide
 * (disabled bhi nahi). Phone ki file par dono
 * connected hon to do button ("Send to Mac" +
 * "Send to Windows PC"), ek connected to ek,
 * koi connected na ho to koi Send button nahi.
 * Source device ka button kabhi nahi (phone
 * source par Phone button nahi; desktop file
 * Phone par bheji ja sakti hai).
 */
object SendDestinations {

    data class Dest(
        val device: String   // phone | mac | pc
    )

    fun forSource(
        source: String,
        macConnected: Boolean,
        pcConnected: Boolean
    ): List<Dest> {
        val out = mutableListOf<Dest>()
        if (source != "phone")
            out.add(Dest("phone"))
        if (source != "mac" && macConnected)
            out.add(Dest("mac"))
        if (source != "pc" && pcConnected)
            out.add(Dest("pc"))
        return out
    }

    /** Button ka exact label. */
    fun label(dest: Dest): String = when (dest.device) {
        "mac" -> "Send to Mac"
        "pc" -> "Send to Windows PC"
        else -> "Send to Phone"
    }
}

/**
 * Phone app ki asal Settings options ka index —
 * wahi 13 row jo MainActivity.buildSettings()
 * dikhata hai, usi order mein, asal title/sub ke
 * saath. Yahan koi option invent nahi hota; guard
 * test har title ko buildSettings se milata hai.
 */
object SettingsIndex {

    data class Entry(
        val title: String,
        val sub: String,
        val keywords: String
    )

    val ENTRIES = listOf(
        Entry("Connected Devices",
            "Mac and Windows PC connection status",
            "mac pc windows connected devices status"),
        Entry("Add Device",
            "MacBook or Windows PC · same Wi-Fi or " +
                "this phone's hotspot",
            "add pair connect new device macbook pc " +
                "windows qr pairing code"),
        Entry("Show MacBook",
            "Show on dashboard",
            "show hide macbook dashboard visible"),
        Entry("Show Windows PC",
            "Show on dashboard",
            "show hide windows pc dashboard visible"),
        Entry("Network · Auto-connect",
            "Same Wi-Fi or phone hotspot",
            "network wifi wi-fi hotspot auto connect " +
                "auto-connect reconnect"),
        Entry("File Transfer",
            "Tap to allow storage / file access " +
                "permission",
            "file transfer storage permission access " +
                "allow files"),
        Entry("Clipboard · Auto Sync",
            "Tap for history · switch for auto sync",
            "clipboard copy paste auto sync history"),
        Entry("Shelf",
            "Triple-shake to open · switch off to " +
                "disable",
            "shelf drop shake files text"),
        Entry("Notifications",
            "Phone notifications on Mac & PC",
            "notifications alerts whatsapp instagram " +
                "access listener"),
        Entry("Do Not Disturb",
            "Phone, Mac and PC stay in sync",
            "do not disturb dnd silent focus"),
        Entry("Voice Wake",
            "Say the wake phrase, then command",
            "voice wake hey desk mic listen " +
                "microphone command"),
        Entry("Wake Phrase",
            "Tap to change the wake phrase",
            "wake phrase hey desk change voice"),
        Entry("Privacy & Security",
            "End-to-end encrypted · Allow pairing",
            "privacy security encrypted e2ee pairing " +
                "allow safety"),
        Entry("Theme",
            "Dark theme · switch off for Light",
            "theme dark light appearance colour color"),
        Entry("About",
            "MyDesk Plus · check and install updates",
            "about version update updates check " +
                "install previous")
    )

    /**
     * Query ke saare shabd title/sub/keywords mein
     * milne chahiye. Title match sabse upar, phir
     * asal Settings order. Khaali/chhoti query par
     * koi result nahi.
     */
    fun search(raw: String): List<Entry> {
        val q = raw.trim().lowercase()
        if (q.length < LiveSearch.MIN_CHARS)
            return emptyList()
        val tokens = q.split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        fun rank(e: Entry): Int {
            val title = e.title.lowercase()
            return when {
                title.startsWith(q) -> 0
                title.contains(q) -> 1
                tokens.all { it in title } -> 2
                else -> 3
            }
        }
        return ENTRIES.withIndex()
            .filter { (_, e) ->
                val hay = (e.title + " " + e.sub + " " +
                    e.keywords).lowercase()
                tokens.all { it in hay }
            }
            .sortedWith(compareBy(
                { rank(it.value) }, { it.index }))
            .map { it.value }
    }
}
