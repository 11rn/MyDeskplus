package com.rn.twindesk

/**
 * Voice wake phrase (rn v1.0.9): default "Hey Desk",
 * Settings se badla ja sakta hai. Phrase sunte hi
 * voice command activate hota hai — usi boli mein
 * command ho to wahi chalta hai, sirf phrase ho to
 * agli boli command maani jaati hai.
 *
 * Pure logic, JVM-testable (tests/TestWakePhrase.kt).
 */
object WakePhrase {
    const val DEFAULT_PHRASE = "Hey Desk"
    const val PREF_ENABLED = "wake_enabled"
    const val PREF_PHRASE = "wake_phrase"

    /** Chhote akshar, punctuation hata kar, ek space. */
    fun normalize(raw: String): String = raw
        .lowercase()
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    fun isValidPhrase(raw: String): Boolean =
        normalize(raw).length >= 3

    /**
     * Suni hui boli mein wake phrase hai to uske baad
     * ka command hissa lautao (khaali = sirf phrase
     * bola gaya, command agli boli mein aayega).
     * Phrase na ho to null.
     */
    fun commandAfterPhrase(
        heard: String, phrase: String
    ): String? {
        val h = normalize(heard)
        val p = normalize(phrase)
        if (h.isBlank() || p.isBlank()) return null
        if (h == p) return ""
        val idx = (" $h ").indexOf(" $p ")
        if (idx < 0) {
            // Boli ke bilkul aakhir mein phrase ho to
            // upar wala padded match use pakad lega;
            // yahan sirf exact phrase bacha hai.
            return if (h == p) "" else null
        }
        return h.substring(idx + p.length + 1).trim()
            .removePrefix("please ").trim()
    }

    fun matches(heard: String, phrase: String): Boolean =
        commandAfterPhrase(heard, phrase) != null
}
