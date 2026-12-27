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
        // Default phrase ke aam mishear (v1.0.10):
        // en-IN recognizer "Hey Desk" ko aksar
        // "hay desk" / "hey text" sunta hai — phrase
        // bola phir bhi wake nahi hota tha. Sirf
        // default phrase par ye chhoot hai; user ka
        // apna phrase exact hi chalega.
        val variants = if (p == normalize(DEFAULT_PHRASE))
            listOf(p, "hay desk", "hey text", "a desk")
        else listOf(p)
        for (v in variants) {
            if (h == v) return ""
            val idx = (" $h ").indexOf(" $v ")
            if (idx >= 0)
                return h.substring(idx + v.length + 1)
                    .trim().removePrefix("please ").trim()
        }
        return null
    }

    fun matches(heard: String, phrase: String): Boolean =
        commandAfterPhrase(heard, phrase) != null
}
