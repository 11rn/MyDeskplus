package com.rn.twindesk

import java.net.URLDecoder

/**
 * QR pairing payload parsing (v6.06, rn QR bug).
 *
 * The old parser only understood `?code=&ips=a,b&port=`
 * and fed every candidate straight into the shared
 * pairing prefs. Real QR payloads can also carry a
 * hostname (`.local`, which Android usually cannot
 * resolve), a `host:port` address, `;`/`|` separated
 * address lists, repeated `ip=` fields, or JSON.
 * This parser accepts all of those shapes, cleans the
 * candidates, and orders them so reachable LAN IPv4
 * addresses are tried first and `.local`/link-local
 * addresses last. No Android dependencies, so it is
 * unit-testable on the JVM (tests/TestPairPayload.kt).
 */
data class PairPayload(
    val code: String,
    val port: Int,
    val hosts: List<String>,
    val name: String = "",
    // "windows" | "mac" | "" (old QRs carry no platform;
    // Windows QRs carry platform=windows, Mac QRs none).
    val platform: String = ""
)

object PairPayloadParser {
    private const val DEFAULT_PORT = 8765

    fun parse(rawInput: String): PairPayload {
        val raw = rawInput.trim()
        var code = ""
        var port = 0
        var name = ""
        var platform = ""
        val hostTexts = mutableListOf<String>()

        fun addField(key: String, value: String) {
            val v = value.trim()
            if (v.isEmpty() || v.equals("null", true)) return
            when (key.lowercase()) {
                "code", "pin", "pairing_code",
                "pairingcode", "token" ->
                    if (code.isEmpty()) code = v
                "port" -> v.toIntOrNull()?.let {
                    if (it in 1..65535) port = it
                }
                "name", "device", "computer" ->
                    if (name.isEmpty()) name = v
                "platform", "os", "type" -> {
                    val pv = v.lowercase()
                    platform = when {
                        pv.contains("win") -> "windows"
                        pv.contains("mac") ||
                            pv.contains("darwin") -> "mac"
                        else -> platform
                    }
                }
                "ip", "ips", "host", "hostname",
                "address", "addresses", "addr" ->
                    hostTexts.add(v)
            }
        }

        if (raw.startsWith("{")) {
            // JSON payload, parsed without a JSON library
            // so this file stays JVM-testable.
            val field = Regex(
                "\"([A-Za-z_]+)\"\\s*:\\s*" +
                    "(?:\"([^\"]*)\"|(\\d+)|\\[([^\\]]*)\\])")
            for (m in field.findAll(raw)) {
                val key = m.groupValues[1]
                val arr = m.groupValues[4]
                if (arr.isNotEmpty()) {
                    Regex("\"([^\"]*)\"").findAll(arr)
                        .forEach { addField(key, it.groupValues[1]) }
                } else {
                    addField(key, m.groupValues[2]
                        .ifEmpty { m.groupValues[3] })
                }
            }
        } else {
            // Authority host: scheme://192.168.1.5:8765/...
            // (but not scheme://pair?... where "pair" is a
            // path word, not a computer address).
            val authority = Regex(
                "^[A-Za-z][A-Za-z0-9+.-]*://([^/?#]+)")
                .find(raw)?.groupValues?.get(1).orEmpty()
            if (authority.isNotEmpty() &&
                authority.lowercase() !in
                setOf("pair", "connect", "mydesk", "twindesk")
            ) hostTexts.add(authority)

            val query = raw.substringAfter('?', raw)
                .substringBefore('#')
            if (!query.contains('=')) {
                // Bare shapes: "192.168.1.5:8765:123456",
                // "123456@192.168.1.5", "192.168.1.5 123456".
                val bare = query.removePrefix("mydesk://")
                    .removePrefix("twindesk://")
                    .removePrefix("pair/").trim('/')
                val at = bare.split('@')
                if (at.size == 2) {
                    addField("code", at[0]); hostTexts.add(at[1])
                } else {
                    val bits = bare.split(':', ' ', ',')
                        .filter { it.isNotBlank() }
                    for (b in bits) {
                        if (b.length == 6 &&
                            b.all { it.isDigit() } &&
                            code.isEmpty()) code = b
                        else hostTexts.add(b)
                    }
                }
            }
            if (query.contains('=')) {
                for (part in query.split('&', ';')) {
                    val eq = part.indexOf('=')
                    if (eq <= 0) continue
                    val key = decode(part.substring(0, eq))
                    val value = decode(part.substring(eq + 1))
                    addField(key, value)
                }
            }
        }

        val hosts = mutableListOf<String>()
        for (text in hostTexts) {
            for (piece in text.split(',', ';', '|', ' ', '\t')) {
                var h = piece.trim().trim('"', '\'')
                if (h.isEmpty()) continue
                h = h.removePrefix("http://")
                    .removePrefix("https://")
                    .substringBefore('/')
                    .trim().trimEnd('.')
                if (h.isEmpty() || h.equals("null", true))
                    continue
                // Embedded host:port (IPv4/hostname only;
                // a bare IPv6 address has many colons).
                if (h.count { it == ':' } == 1) {
                    val hp = h.substringBefore(':')
                    val pp = h.substringAfter(':')
                        .toIntOrNull()
                    if (pp != null && pp in 1..65535 &&
                        hp.isNotEmpty()
                    ) {
                        if (port == 0) port = pp
                        h = hp
                    }
                }
                h = h.removePrefix("[").removeSuffix("]")
                if (h.isNotEmpty() && h !in hosts) hosts.add(h)
            }
        }

        return PairPayload(
            code = code.filter { it.isLetterOrDigit() },
            port = if (port in 1..65535) port else DEFAULT_PORT,
            hosts = hosts.sortedBy { rank(it) },
            name = name,
            platform = platform
        )
    }

    private fun decode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) { s }

    /** Lower = try first. LAN IPv4 first, `.local` last. */
    fun rank(host: String): Int {
        val h = host.lowercase()
        val octets = h.split('.').map { it.toIntOrNull() }
        if (octets.size == 4 && octets.all {
                it != null && it in 0..255 }) {
            val a = octets[0]!!; val b = octets[1]!!
            return when {
                a == 192 && b == 168 -> 0
                a == 10 -> 1
                a == 172 && b in 16..31 -> 2
                a == 169 && b == 254 -> 8   // link-local
                a == 127 || a == 0 -> 9     // loopback
                else -> 3                   // other IPv4
            }
        }
        if (h.contains(':')) return 6       // IPv6
        if (h.endsWith(".local")) return 7  // mDNS name
        return 4                            // plain hostname
    }

    fun isIpv4(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 4 && parts.all {
            val n = it.toIntOrNull()
            n != null && n in 0..255 && it == n.toString()
        }
    }
}
