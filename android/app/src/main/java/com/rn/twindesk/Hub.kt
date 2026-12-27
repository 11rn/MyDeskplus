package com.rn.twindesk

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * MyDesk hub client — talks to the MyDesk desktop server (Mac v3.3).
 *
 * Protocol (must stay compatible with the desktop `crypto.js` / `server.js`):
 *  - Pairing secret (Allow token / legacy QR secret)
 *    normalized to alphanumerics, upper-cased.
 *  - Key = PBKDF2-HMAC-SHA256(code, salt "twindesk-e2e-v1", 100000 rounds, 256-bit).
 *  - Auth header `X-Auth` = HMAC-SHA256(key, "twindesk-auth-v1") as hex.
 *  - Encrypted JSON payloads travel as `{"enc": base64(12B nonce || AES-256-GCM ct+tag)}`.
 *  - File id = first 32 hex chars of HMAC-SHA256(key, "file:" + name).
 *  - File blob = 12B base nonce, then chunks of
 *    [4B big-endian length][ciphertext+tag], 256 KB of plaintext per chunk;
 *    chunk nonce = base nonce XOR chunk index in the last 4 bytes.
 *
 * All functions are blocking — call them from a background thread.
 * Failures are reported with clear English messages (never silently
 * swallowed where the return type can carry an error).
 */
object Hub {

    private const val TAG = "MyDeskHub"
    private const val PREFS_NAME = "twindesk"
    private const val DEFAULT_PORT = 8765
    private const val DISCOVERY_PORT = 8766
    private const val PBKDF2_ROUNDS = 100000
    private const val FILE_CHUNK = 256 * 1024
    private val SALT = "twindesk-e2e-v1".toByteArray(Charsets.UTF_8)

    // ------------------------------------------------------------------ types

    sealed class Result {
        object Ok : Result()
        data class Err(val message: String) : Result()
    }

    data class Command(val action: String, val data: JSONObject)

    data class RemoteFile(val name: String, val size: Long, val origin: String)

    data class FoundComputer(
        val name: String,
        val ip: String,
        val port: Int,
        val version: String,
        val mac: String,
        // Identity for the connect-target guard (v6.10):
        // "windows" | "mac" | "" when the peer's discovery
        // reply carries no platform, plus its deviceId.
        val platform: String = "",
        val deviceId: String = ""
    )

    private class HubException(message: String) : Exception(message)
    class TransferCancelled : Exception("Transfer cancelled")
    fun checkTransferCancel() {
        if (AppState.transferCancelRequested) throw TransferCancelled()
    }

    private class HttpResp(val code: Int, val body: ByteArray) {
        fun text(): String = String(body, Charsets.UTF_8)
        fun json(): JSONObject = JSONObject(text())
    }

    // ------------------------------------------------------------------ prefs

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun ip(ctx: Context): String = prefs(ctx).getString("ip", "")?.trim() ?: ""

    fun pin(ctx: Context): String = prefs(ctx).getString("pin", "")?.trim() ?: ""

    fun port(ctx: Context): Int {
        val p = prefs(ctx).getInt("port", DEFAULT_PORT)
        return if (p in 1..65535) p else DEFAULT_PORT
    }

    fun save(ctx: Context, ip: String, pin: String, port: Int = DEFAULT_PORT) {
        prefs(ctx).edit()
            .putString("ip", ip.trim())
            .putString("pin", cleanCode(pin))
            .putInt("port", if (port in 1..65535) port else DEFAULT_PORT)
            .apply()
    }

    /** Removes the separators a user may type ("123-456" / "123 456" -> "123456"). */
    fun cleanCode(code: String): String =
        code.trim().replace("-", "").replace(" ", "")

    /** 6-digit pairing secret: the desktop QR code and
     *  the typed pairing code both carry it (rn
     *  v1.0.9), and old QR pairings keep working. */
    fun isValidCode(code: String): Boolean {
        val cleaned = cleanCode(code)
        return cleaned.length == 6 && cleaned.all { it.isDigit() }
    }

    /** A stored pairing secret: legacy 6-digit QR secret
     *  or the long token issued after Allow (v6.09).
     *  The crypto layer normalises to alphanumerics, so
     *  tokens are alphanumeric. */
    fun isValidSecret(secret: String): Boolean {
        val cleaned = secret.filter { it.isLetterOrDigit() }
        return cleaned.length >= 6 &&
            (cleaned.length == 6 && cleaned.all { it.isDigit() } ||
                cleaned.length >= 16)
    }

    fun hasValidPin(ctx: Context): Boolean =
        isValidSecret(pin(ctx))

    fun hasValidPcPin(ctx: Context): Boolean =
        isValidSecret(pcPin(ctx))

    /** Disconnect ke baad new pairing (rn): purana pairing
     *  secret phone se clear, taaki auto-connect purani
     *  pairing se na ho. IP/name rehte hain; new pairing
     *  Connect tap karke doosre device par Allow dabane
     *  se, ya QR scan se hogi. */
    fun clearPin(ctx: Context) {
        forgetSlot(ctx, pc = false)
        prefs(ctx).edit().remove("pin").apply()
        cachedCode = ""; cachedKey = null; cachedAuth = ""
    }

    // ---- Windows PC pairing (alag slot, v6.06) ----
    // Mac ki ip/pin/port se bilkul alag, taaki Mac aur PC
    // ek saath connected rahein aur ek ki pairing dusre
    // ko kabhi na mitaye.
    fun pcIp(ctx: Context): String =
        prefs(ctx).getString("pc_ip", "")?.trim() ?: ""
    fun pcPin(ctx: Context): String =
        prefs(ctx).getString("pc_pin", "")?.trim() ?: ""
    fun pcPort(ctx: Context): Int {
        val p = prefs(ctx).getInt("pc_port", DEFAULT_PORT)
        return if (p in 1..65535) p else DEFAULT_PORT
    }
    fun savePc(ctx: Context, ip: String, pin: String,
               port: Int = DEFAULT_PORT) {
        prefs(ctx).edit()
            .putString("pc_ip", ip.trim())
            .putString("pc_pin", cleanCode(pin))
            .putInt("pc_port",
                if (port in 1..65535) port else DEFAULT_PORT)
            .apply()
    }
    fun clearPcPin(ctx: Context) {
        forgetSlot(ctx, pc = true)
        prefs(ctx).edit().remove("pc_pin").apply()
    }

    // ---- Allow-based pairing (v6.09) ----
    // Connect + Allow ke saath QR scan aur 6-digit
    // pairing code entry bhi hai (rn v1.0.9).
    // Connect = same-Wi-Fi discovery, tap Connect, the
    // other device shows Allow/Deny; Allow issues a
    // long random token which becomes the stored
    // pairing secret (same slot/crypto as before, so
    // existing pairings keep working). The pairing is
    // remembered, so later connections auto-connect.
    fun deviceId(ctx: Context): String {
        val saved = prefs(ctx).getString("device_id", "")
            ?.trim() ?: ""
        if (saved.isNotBlank()) return saved
        val fresh = java.util.UUID.randomUUID().toString()
        prefs(ctx).edit().putString("device_id", fresh).apply()
        return fresh
    }

    fun phoneName(ctx: Context): String {
        val global = try {
            Settings.Global.getString(
                ctx.contentResolver, "device_name")
        } catch (_: Exception) { null }
        return global?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    /** Fresh long pairing token (hex, crypto-safe). */
    fun newPairingToken(): String {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // Remembered Allow grants, keyed by the other
    // device's deviceId, so a repeat connect-request
    // from an already-allowed device is auto-allowed
    // with the same token (auto-connect).
    fun rememberedDevice(ctx: Context,
                         deviceId: String): JSONObject? {
        if (deviceId.isBlank()) return null
        val raw = prefs(ctx)
            .getString("allowed_device_$deviceId", "") ?: ""
        if (raw.isBlank()) return null
        return try { JSONObject(raw) } catch (_: Exception) { null }
    }

    fun rememberDevice(ctx: Context, deviceId: String,
                       token: String, platform: String,
                       ip: String, port: Int, name: String) {
        if (deviceId.isBlank() || token.isBlank()) return
        val obj = JSONObject()
            .put("token", token).put("platform", platform)
            .put("ip", ip).put("port", port)
            .put("name", name)
        prefs(ctx).edit()
            .putString("allowed_device_$deviceId",
                obj.toString()).apply()
    }

    fun forgetDevice(ctx: Context, deviceId: String) {
        if (deviceId.isBlank()) return
        prefs(ctx).edit()
            .remove("allowed_device_$deviceId").apply()
    }

    /** Explicit Disconnect forgets that slot's Allow
     *  grant too, so reconnecting asks Allow again. */
    fun forgetSlot(ctx: Context, pc: Boolean) {
        val key = if (pc) "pc_device_id" else "mac_device_id"
        val id = prefs(ctx).getString(key, "") ?: ""
        forgetDevice(ctx, id)
        prefs(ctx).edit().remove(key).apply()
    }

    data class ConnectOutcome(
        val status: String, // allowed | denied | timeout | error
        val token: String = "",
        val name: String = "",
        val message: String = "",
        val deviceId: String = "",
        // Responder's own platform when it reports one;
        // the caller refuses to save a mismatched slot.
        val platform: String = ""
    )

    private fun plainHttp(host: String, port: Int,
                          method: String, path: String,
                          body: String?): Pair<Int, String> {
        val cleanHost = host.trim()
            .removePrefix("http://").removePrefix("https://")
            .trimEnd('/')
        val hostPart = if (cleanHost.contains(':') &&
            !cleanHost.startsWith("["))
            "[$cleanHost]" else cleanHost
        val conn = URL("http://$hostPart:$port$path")
            .openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 4000
            conn.readTimeout = 6000
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "MyDesk-Android")
            conn.useCaches = false
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type",
                    "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299)
                conn.inputStream else conn.errorStream
            val text = stream?.use {
                String(it.readBytes(), Charsets.UTF_8)
            } ?: ""
            return code to text
        } finally {
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Initiator side of Allow pairing (v6.09): POST
     * /api/connect-request {name, platform:"android",
     * deviceId} to the peer's hub port, then poll
     * GET /api/connect-request/status?deviceId= until
     * allowed (with token), denied, or timeout.
     * Blocking — call from a background thread.
     */
    fun requestConnect(ctx: Context, host: String,
                       port: Int,
                       timeoutMs: Long = 90_000L,
                       targetPlatform: String = ""): ConnectOutcome {
        val id = deviceId(ctx)
        val payload = JSONObject()
            .put("name", phoneName(ctx))
            .put("platform", "android")
            .put("deviceId", id)
            // Which slot the user selected ("windows" |
            // "mac"): a peer that is not that kind can
            // refuse without showing Allow (v6.10).
            .put("targetPlatform",
                ConnectTarget.normalizePlatform(targetPlatform))
            .toString()
        fun parse(code: Int, text: String): ConnectOutcome? {
            if (code == 404 || code == 405) return ConnectOutcome(
                "error", message = "Allow-connect is not " +
                    "available on that device yet. Update " +
                    "MyDesk Plus there, scan its QR " +
                    "code, or enter its 6-digit " +
                    "pairing code.")
            if (code !in 200..299) return ConnectOutcome(
                "error", message = "Connect request failed " +
                    "(HTTP $code). Please try again.")
            val obj = try { JSONObject(text) }
                catch (_: Exception) {
                    return ConnectOutcome("error",
                        message = "The other device sent an " +
                            "invalid reply. Please try again.")
                }
            return when (obj.optString("status")) {
                "allowed" -> {
                    val token = obj.optString("token")
                    if (isValidSecret(token)) ConnectOutcome(
                        "allowed", token = token,
                        name = obj.optString("name"),
                        deviceId = obj.optString("deviceId"),
                        platform = ConnectTarget
                            .normalizePlatform(
                                obj.optString("platform")
                                    .ifBlank {
                                        obj.optString("os") }))
                    else ConnectOutcome("error",
                        message = "The other device allowed " +
                            "the connection but sent no valid " +
                            "token. Please try again.")
                }
                "denied" -> ConnectOutcome("denied",
                    name = obj.optString("name"),
                    message = "Connection was denied on " +
                        "the other device.")
                "pending" -> null // keep polling
                else -> ConnectOutcome("error",
                    message = "The other device sent an " +
                        "invalid reply. Please try again.")
            }
        }
        val first = try {
            plainHttp(host, port, "POST",
                "/api/connect-request", payload)
        } catch (e: Exception) {
            return ConnectOutcome("error",
                message = "Could not reach $host:$port. " +
                    "Check both devices are on the same " +
                    "Wi-Fi and MyDesk Plus is open there.")
        }
        parse(first.first, first.second)?.let { return it }
        val deadline = System.currentTimeMillis() + timeoutMs
        val statusPath = "/api/connect-request/status?deviceId=" +
            URLEncoder.encode(id, "UTF-8")
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(1_500L) }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ConnectOutcome("error",
                    message = "Connect request was cancelled.")
            }
            val resp = try {
                plainHttp(host, port, "GET", statusPath, null)
            } catch (_: Exception) { continue }
            parse(resp.first, resp.second)?.let { return it }
        }
        return ConnectOutcome("timeout",
            message = "No answer yet. Tap Allow on the " +
                "other device, then tap Connect again.")
    }

    // ----------------------------------------------------------------- crypto

    @Volatile private var cachedCode: String = ""
    @Volatile private var cachedKey: ByteArray? = null
    @Volatile private var cachedAuth: String = ""
    private val keyLock = Any()
    private val random = SecureRandom()

    private fun normalizeCode(code: String): String =
        code.filter { it.isLetterOrDigit() }.uppercase()

    private fun key(ctx: Context): ByteArray {
        val code = normalizeCode(pin(ctx))
        cachedKey?.let { if (code == cachedCode) return it }
        synchronized(keyLock) {
            cachedKey?.let { if (code == cachedCode) return it }
            val spec = PBEKeySpec(code.toCharArray(), SALT, PBKDF2_ROUNDS, 256)
            val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            cachedCode = code
            cachedKey = derived
            cachedAuth = hmacHex(derived, "twindesk-auth-v1")
            return derived
        }
    }

    private fun authToken(ctx: Context): String {
        key(ctx) // fills the cache
        return cachedAuth
    }

    /** Key for an explicit code (PC slot / QR candidate
     *  check) without touching the saved Mac pairing. */
    // Small cache: QR candidate checks + PC polling call
    // keyForCode repeatedly; PBKDF2 (100k rounds) each
    // time was pure added latency on every ping.
    private val explicitKeys =
        java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    private fun keyForCode(code: String): ByteArray {
        val normalized = normalizeCode(code)
        cachedKey?.let { if (normalized == cachedCode) return it }
        explicitKeys[normalized]?.let { return it }
        val spec = PBEKeySpec(normalized.toCharArray(),
            SALT, PBKDF2_ROUNDS, 256)
        val derived = SecretKeyFactory
            .getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        if (explicitKeys.size > 4) explicitKeys.clear()
        explicitKeys[normalized] = derived
        return derived
    }

    private fun authTokenForCode(code: String): String =
        hmacHex(keyForCode(code), "twindesk-auth-v1")

    private fun encObjWithKey(key: ByteArray,
                              obj: JSONObject): String {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, nonce))
        val ct = cipher.doFinal(
            obj.toString().toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(nonce + ct, Base64.NO_WRAP)
    }

    private fun decObjWithKey(key: ByteArray,
                              token: String): JSONObject {
        val raw = Base64.decode(token, Base64.DEFAULT)
        if (raw.size <= 12 + 16) throw HubException(
            "Encrypted data from the computer is damaged.")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        val plain = try {
            cipher.doFinal(raw.copyOfRange(12, raw.size))
        } catch (e: Exception) {
            throw HubException(
                "Could not decrypt data from the computer. " +
                    "Reconnect and tap Allow on both devices.")
        }
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    private fun hmacHex(key: ByteArray, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun fileId(ctx: Context, name: String): String =
        hmacHex(key(ctx), "file:$name").substring(0, 32)

    private fun encObj(ctx: Context, obj: JSONObject): String {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key(ctx), "AES"),
            GCMParameterSpec(128, nonce)
        )
        val ct = cipher.doFinal(obj.toString().toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(nonce + ct, Base64.NO_WRAP)
    }

    private fun decObj(ctx: Context, token: String): JSONObject {
        val raw = Base64.decode(token, Base64.DEFAULT)
        if (raw.size <= 12 + 16) throw HubException("Encrypted data from the computer is damaged.")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key(ctx), "AES"),
            GCMParameterSpec(128, raw.copyOfRange(0, 12))
        )
        val plain = try {
            cipher.doFinal(raw.copyOfRange(12, raw.size))
        } catch (e: Exception) {
            throw HubException(
                "Could not decrypt data from the computer. " +
                    "Reconnect and tap Allow on both devices."
            )
        }
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    // Streaming file crypto: one 256 KB chunk in memory at a time, so
    // files of any size (50 GB+) never load into RAM. Same wire format
    // as before: 12B base nonce, then [4B length][ciphertext+tag] frames.

    private fun encryptChunk(ctx: Context, base: ByteArray, index: Long,
                             buffer: ByteArray, filled: Int): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key(ctx), "AES"),
            GCMParameterSpec(128, chunkNonce(base, index))
        )
        return cipher.doFinal(buffer, 0, filled)
    }

    private fun decryptChunk(ctx: Context, base: ByteArray, index: Long,
                             ct: ByteArray): ByteArray =
        decryptChunkWithKey(key(ctx), base, index, ct)

    private fun decryptChunkWithKey(
        keyBytes: ByteArray, base: ByteArray, index: Long,
        ct: ByteArray
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, chunkNonce(base, index))
        )
        return try {
            cipher.doFinal(ct)
        } catch (e: Exception) {
            throw HubException(
                "Could not decrypt the downloaded file. " +
                    "Reconnect and tap Allow on both devices."
            )
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray,
                          offset: Int, length: Int): Int {
        var filled = 0
        while (filled < length) {
            val n = input.read(buffer, offset + filled, length - filled)
            if (n < 0) break
            filled += n
        }
        return filled
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var left = bytes
        val scratch = ByteArray(64 * 1024)
        while (left > 0) {
            val skipped = try { input.skip(left) } catch (e: Exception) { 0L }
            if (skipped > 0) { left -= skipped; continue }
            val n = input.read(scratch, 0,
                minOf(scratch.size.toLong(), left).toInt())
            if (n < 0) throw HubException(
                "The file ended before the resume point. " +
                    "Please send the file again.")
            left -= n
        }
    }

    private fun chunkNonce(base: ByteArray, index: Long): ByteArray {
        val nonce = base.copyOf()
        nonce[8] = (nonce[8].toInt() xor (index ushr 24).toInt()).toByte()
        nonce[9] = (nonce[9].toInt() xor (index ushr 16).toInt()).toByte()
        nonce[10] = (nonce[10].toInt() xor (index ushr 8).toInt()).toByte()
        nonce[11] = (nonce[11].toInt() xor index.toInt()).toByte()
        return nonce
    }

    // ------------------------------------------------------------------- http

    private fun baseUrl(ctx: Context): String {
        val host = ip(ctx)
            .removePrefix("http://").removePrefix("https://")
            .trimEnd('/')
        if (host.isEmpty()) {
            throw HubException(
                "Computer is not paired yet. Tap Connect and tap " +
                    "Allow on the computer, scan its QR code, " +
                    "or enter its 6-digit pairing code."
            )
        }
        if (!hasValidPin(ctx)) {
            throw HubException(
                "Not paired yet. Tap Connect and tap Allow on " +
                    "the computer."
            )
        }
        return "http://$host:${port(ctx)}"
    }

    // ------------------------------------------------- transport (Wi-Fi / BT)
    // Rn: Wi-Fi na ho to Bluetooth se connect ho jaye, file bhi
    // Bluetooth se jaye, internet bilkul na chahiye (offline bhi
    // chale). Tez rasta pehle: Wi-Fi hamesha pehle try hota hai;
    // Wi-Fi fail ho aur Bluetooth juda ho to wahi request
    // Bluetooth par jaati hai. Wi-Fi wapas aate hi ping use pakad
    // leta hai aur sab apne aap Wi-Fi par aa jaata hai.
    @Volatile private var wifiFailAt: Long = 0L
    @Volatile private var wifiOkAt: Long = 0L

    fun transportName(): String = AppState.transport
    fun onBluetooth(): Boolean = AppState.transport == "Bluetooth"
    fun bluetoothConnected(): Boolean = BtLink.connected

    private fun markWifiOk() {
        wifiOkAt = System.currentTimeMillis()
        if (AppState.transport != "Wi-Fi") {
            AppState.transport = "Wi-Fi"
            AppState.notifyChanged()
        }
    }

    private fun markBluetooth() {
        if (AppState.transport != "Bluetooth") {
            AppState.transport = "Bluetooth"
            AppState.notifyChanged()
        }
    }

    private fun wifiRecentlyFailed(): Boolean =
        wifiFailAt > wifiOkAt &&
            System.currentTimeMillis() - wifiFailAt < 20_000L

    /** Bhaari cheezein (screen video) Bluetooth par slow hongi. */
    private fun heavyPath(path: String): Boolean =
        path.startsWith("/api/mac-screen")

    @Volatile private var btSlowWarnedAt: Long = 0L
    private fun warnBluetoothSlowOnce() {
        val now = System.currentTimeMillis()
        if (now - btSlowWarnedAt < 60_000L) return
        btSlowWarnedAt = now
        AppState.setLiveStatus(
            "Connected by Bluetooth — screen will be slow. " +
            "Clipboard, notifications, calls, media and files " +
            "work normally. No internet needed.")
    }

    private fun btRequest(
        ctx: Context, method: String, path: String,
        body: ByteArray?, contentType: String,
        readTimeoutMs: Int
    ): HttpResp {
        if (!hasValidPin(ctx)) throw HubException(
            "Not paired yet. Tap Connect and tap Allow on " +
                    "the computer.")
        BtLink.ensureStarted(ctx)
        val resp = try {
            BtLink.request(method, path, authToken(ctx), contentType,
                body, timeoutMs = maxOf(readTimeoutMs, 30_000).toLong() + 30_000L)
        } catch (e: Exception) {
            throw HubException(e.message
                ?: "Bluetooth connection to the Mac failed.")
        }
        if (resp.status == 403) throw HubException(
            "Connection was not accepted. Tap Connect and " +
                    "tap Allow on the computer.")
        if (resp.status !in 200..299) {
            val serverError = try {
                JSONObject(String(resp.body, Charsets.UTF_8))
                    .optString("error")
            } catch (e: Exception) { "" }
            throw HubException(
                if (serverError.isNotBlank())
                    "Computer said: $serverError"
                else "Computer returned an error " +
                    "(HTTP ${resp.status}). Please try again.")
        }
        markBluetooth()
        return HttpResp(resp.status, resp.body)
    }

    private fun request(
        ctx: Context,
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String = "application/json",
        connectTimeoutMs: Int = 5000,
        readTimeoutMs: Int = 10000
    ): HttpResp {
        val isPing = path.startsWith("/api/ping")
        // Screen/second-monitor Bluetooth par bhi chalega (rn:
        // saare feature Bluetooth par chalein), bas slow hoga —
        // Live status mein saaf bata do, band mat karo.
        if (heavyPath(path) && wifiRecentlyFailed() &&
            BtLink.connected) {
            warnBluetoothSlowOnce()
        }
        // Wi-Fi abhi-abhi fail hua aur Bluetooth juda hai: seedha
        // Bluetooth, har baar Wi-Fi timeout ka intezaar nahi.
        // Ping hamesha Wi-Fi pehle try karta hai taaki Wi-Fi
        // wapas aate hi apne aap tez raste par aa jayein.
        if (!isPing && wifiRecentlyFailed() && BtLink.connected &&
            BtLink.enabled(ctx)) {
            return btRequest(ctx, method, path, body,
                contentType, readTimeoutMs)
        }
        return try {
            val resp = httpRequest(ctx, method, path, body,
                contentType, connectTimeoutMs, readTimeoutMs)
            markWifiOk()
            resp
        } catch (e: HubException) {
            val msg = e.message ?: ""
            val networkFail = msg.startsWith("Computer did not respond") ||
                msg.startsWith("Could not connect") ||
                msg.startsWith("Computer address") ||
                msg.startsWith("Network error") ||
                msg.startsWith("Computer is not paired")
            if (!networkFail) throw e
            wifiFailAt = System.currentTimeMillis()
            // Notification duplicate guard (rn): Wi-Fi
            // timeout/network error par ho sakta hai Mac
            // ko notification mil chuki ho, sirf jawab
            // na aaya ho — Bluetooth se wahi POST dobara
            // bhejne se Mac par duplicate aayega. Aise
            // ambiguous fail par doosra route nahi;
            // pending queue wahi stable notifId ke saath
            // baad mein bhejegi (desktop dedupe karega).
            // Connect-refused/address fail par delivery
            // hui hi nahi, wahan BT fallback waisa hi.
            val ambiguousDelivery =
                msg.startsWith("Computer did not respond") ||
                    msg.startsWith("Network error")
            if (path == "/api/notifications" &&
                ambiguousDelivery) throw e
            BtLink.ensureStarted(ctx)
            if (BtLink.connected && BtLink.enabled(ctx)) {
                // Screen/second-monitor bhi offline Bluetooth
                // par chalega (rn: saare feature offline), bas
                // slow — warnBluetoothSlowOnce bata deta hai.
                if (heavyPath(path)) warnBluetoothSlowOnce()
                Log.i(TAG, "Wi-Fi failed, using Bluetooth for $path")
                return btRequest(ctx, method, path, body,
                    contentType, readTimeoutMs)
            }
            if (heavyPath(path) && BtLink.connected)
                warnBluetoothSlowOnce()
            throw HubException(
                msg + " Bluetooth fallback: " +
                (if (!BtLink.enabled(ctx))
                    "it is off in MyDesk Settings."
                 else if (BtLink.lastError.isNotBlank())
                    BtLink.lastError
                 else "keep Bluetooth on on both devices and " +
                    "pair them once in Bluetooth settings; " +
                    "then MyDesk connects by itself, no " +
                    "internet needed."))
        }
    }

    private fun httpRequest(
        ctx: Context,
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String = "application/json",
        connectTimeoutMs: Int = 5000,
        readTimeoutMs: Int = 10000
    ): HttpResp {
        val url = URL(baseUrl(ctx) + path)
        val conn = url.openConnection() as HttpURLConnection
        var completed = false
        try {
            conn.requestMethod = method
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("X-Auth", authToken(ctx))
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "MyDesk-Android")
        conn.setRequestProperty("Connection", "keep-alive")
        conn.useCaches = false
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", contentType)
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (code == 403) {
                throw HubException(
                    "Connection was not accepted. Tap Connect and " +
                    "tap Allow on the computer."
                )
            }
            if (code !in 200..299) {
                val serverError = try {
                    JSONObject(String(bytes, Charsets.UTF_8)).optString("error")
                } catch (e: Exception) {
                    ""
                }
                throw HubException(
                    if (serverError.isNotBlank()) "Computer said: $serverError"
                    else "Computer returned an error (HTTP $code). Please try again."
                )
            }
            completed = true
            return HttpResp(code, bytes)
        } catch (e: HubException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw HubException(
                "Computer did not respond in time. Check that both devices " +
                    "are on the same Wi-Fi and MyDesk is open on the computer."
            )
        } catch (e: ConnectException) {
            throw HubException(
                "Could not connect to the computer at ${ip(ctx)}:${port(ctx)}. " +
                    "Check that both devices are on the same Wi-Fi and MyDesk " +
                    "is open on the computer."
            )
        } catch (e: UnknownHostException) {
            throw HubException(
                "Computer address ${ip(ctx)} was not found. " +
                    "Check the IP address, or scan the QR code again."
            )
        } catch (e: Exception) {
            throw HubException("Network error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            // Only a failed connection is torn down; a
            // fully-read response returns its socket to
            // the keep-alive pool for the next request
            // (no new TCP handshake per command/ping).
            if (!completed)
                try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    /** POSTs `{"enc": ...}` plus any extra plain fields the server expects. */
    private fun postEnc(
        ctx: Context,
        path: String,
        obj: JSONObject,
        extraPlain: JSONObject? = null,
        connectTimeoutMs: Int = 5000,
        readTimeoutMs: Int = 10000
    ): HttpResp {
        val body = JSONObject().put("enc", encObj(ctx, obj))
        if (extraPlain != null) {
            val keys = extraPlain.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                body.put(k, extraPlain.get(k))
            }
        }
        return request(ctx, "POST", path,
            body.toString().toByteArray(Charsets.UTF_8),
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs)
    }

    private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

    // ------------------------------------------------------------------- ping

    /** Returns (true, computer name) when reachable and the code matches. */
    fun ping(ctx: Context): Pair<Boolean, String> {
        return try {
            val resp = request(ctx, "GET", "/api/ping",
                connectTimeoutMs = if (BtLink.connected) 1500 else 4000,
                readTimeoutMs = if (BtLink.connected) 2000 else 4000)
            val obj = resp.json()
            // Send Tab: ping response me queued tab bhi
            // aa sakta hai (browserTabUrl) — queue karo,
            // MainActivity Browser me kholkar ack karega.
            AppState.offerBrowserTab(
                "mac", obj.optString("browserTabUrl"))
            val name = obj.optString("name").ifBlank { "Computer" }
            val mac = obj.optString("mac")
            if (mac.isNotBlank()) {
                prefs(ctx).edit().putString("mac", mac).putString("name", name).apply()
            }
            Pair(true, name)
        } catch (e: HubException) {
            Pair(false, e.message ?: "Computer is not reachable.")
        } catch (e: Exception) {
            Pair(false, "Computer is not reachable: ${e.message ?: "unknown error"}")
        }
    }

    /** rn (27 Dec 2026, 1.0.9 latency): sabse halka ping —
     *  /api/ping?lite=1, server sirf {"ok":true} turant bhejta
     *  hai, koi stats/hostname scan nahi. Keep-alive pool se
     *  wahi connection reuse hota hai (naya handshake nahi),
     *  saved IP seedha use hota hai (discovery/DNS nahi).
     *  Latency isi se naapi jaati hai; reading asal hi
     *  rehti hai, cap/fake kabhi nahi. */
    fun pingLite(ctx: Context): Boolean {
        return try {
            request(ctx, "GET", "/api/ping?lite=1",
                connectTimeoutMs = if (BtLink.connected) 1500 else 4000,
                readTimeoutMs = if (BtLink.connected) 2000 else 4000)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Round-trip time of a ping in milliseconds, or -1 when unreachable. */
    fun pingLatencyMs(ctx: Context): Long {
        val start = System.nanoTime()
        val (ok, _) = ping(ctx)
        if (!ok) return -1L
        return (System.nanoTime() - start) / 1_000_000
    }

    // -------------------------------------------------------------- clipboard

    fun sendClipDetailed(ctx: Context, text: String): Result {
        return try {
            postEnc(ctx, "/api/clip", JSONObject()
                .put("text", text)
                .put("from", "phone")
                .put("ts", nowSeconds()))
            Result.Ok
        } catch (e: Exception) {
            Result.Err(e.message ?: "Could not send clipboard to the computer.")
        }
    }

    // ------------------------------------------------------- browser tab
    // Send Tab contract (1.0.9): desktop hub par
    // POST /api/browser/open-tab {"url":"..."} wahi
    // X-Auth auth ke saath jo baaki hub use karta hai.
    // Phone par tab mile (browserTabUrl) to Browser me
    // kholkar POST /api/browser/tab-ack {"url":"..."} —
    // jawab me agla queued tab (browserTabUrl) aa sakta
    // hai, wo bhi queue ho jata hai.

    private fun validTabUrl(url: String): Boolean {
        val clean = url.trim()
        return clean.startsWith("http://", true) ||
            clean.startsWith("https://", true)
    }

    /** Current tab/link Mac (primary slot) ko bhejo. */
    fun sendBrowserTab(ctx: Context, url: String): Result {
        if (!validTabUrl(url)) return Result.Err(
            "Only an http/https page can be sent as a tab.")
        return try {
            request(ctx, "POST", "/api/browser/open-tab",
                JSONObject().put("url", url.trim())
                    .toString().toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 4000,
                readTimeoutMs = 8000)
            Result.Ok
        } catch (e: Exception) {
            Result.Err(e.message
                ?: "Tab could not be sent to the computer.")
        }
    }

    /** Current tab/link Windows PC slot ko bhejo. */
    fun sendBrowserTabTo(host: String, port: Int,
                         code: String, url: String): Result {
        if (!validTabUrl(url)) return Result.Err(
            "Only an http/https page can be sent as a tab.")
        return try {
            httpAt(host, port, code, "POST",
                "/api/browser/open-tab",
                JSONObject().put("url", url.trim())
                    .toString().toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 4000,
                readTimeoutMs = 8000)
            Result.Ok
        } catch (e: Exception) {
            Result.Err(e.message
                ?: "Tab could not be sent to the computer.")
        }
    }

    /** Mac ka queued tab khul gaya — ack; agla tab queue. */
    fun ackBrowserTab(ctx: Context, url: String): Boolean {
        return try {
            val obj = request(ctx, "POST",
                "/api/browser/tab-ack",
                JSONObject().put("url", url.trim())
                    .toString().toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 4000,
                readTimeoutMs = 8000).json()
            AppState.offerBrowserTab(
                "mac", obj.optString("browserTabUrl"))
            true
        } catch (e: Exception) {
            Log.w(TAG, "ackBrowserTab failed: ${e.message}")
            false
        }
    }

    /** PC ka queued tab khul gaya — ack; agla tab queue. */
    fun ackBrowserTabTo(host: String, port: Int,
                        code: String, url: String): Boolean {
        return try {
            val obj = httpAt(host, port, code, "POST",
                "/api/browser/tab-ack",
                JSONObject().put("url", url.trim())
                    .toString().toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 4000,
                readTimeoutMs = 8000).json()
            AppState.offerBrowserTab(
                "pc", obj.optString("browserTabUrl"))
            true
        } catch (e: Exception) {
            Log.w(TAG, "ackBrowserTabTo failed: ${e.message}")
            false
        }
    }

    /** Latest shared clipboard text, or null when empty/unreachable. */
    fun getClip(ctx: Context): String? {
        return try {
            val obj = request(ctx, "GET", "/api/clip").json()
            val token = obj.optString("enc")
            if (token.isBlank()) null
            else decObj(ctx, token).optString("text").ifEmpty { null }
        } catch (e: Exception) {
            Log.w(TAG, "getClip failed: ${e.message}")
            null
        }
    }

    // ---------------------------------------------------- Mac live screen
    // Phone par MacBook ki live screen (wallpaper click): server
    // latest frame enc token mein deta hai, seq se pata chalta hai
    // naya frame aaya ya wahi purana hai.
    fun getMacFrame(ctx: Context, since: Long,
                    cursorSince: Long = 0L,
                    focusSince: Long = 0L): JSONObject? {
        return try {
            // Long-poll: server naya frame/cursor aate hi jawab
            // deta hai, khaali poll ki der nahi (rn cursor lag).
            val obj = request(ctx, "GET",
                "/api/mac-screen?since=$since&csince=$cursorSince&fsince=$focusSince",
                connectTimeoutMs = 3000, readTimeoutMs = 4000).json()
            val token = obj.optString("enc")
            if (token.isBlank()) obj else decObj(ctx, token)
        } catch (e: Exception) {
            Log.w(TAG, "getMacFrame failed: ${e.message}")
            null
        }
    }

    /** Second monitor frame Windows PC se bhi
     *  (v1.0.10): wahi /api/mac-screen, PC slot ke
     *  host/code se — Mac slot chhua nahi jaata. */
    fun getFrameFrom(host: String, port: Int, code: String,
                     since: Long, cursorSince: Long = 0L,
                     focusSince: Long = 0L): JSONObject? {
        return try {
            val obj = httpAt(host, port, code, "GET",
                "/api/mac-screen?since=$since" +
                    "&csince=$cursorSince&fsince=$focusSince",
                connectTimeoutMs = 3000,
                readTimeoutMs = 4000).json()
            val token = obj.optString("enc")
            if (token.isBlank()) obj
            else decObjWithKey(keyForCode(code), token)
        } catch (e: Exception) {
            Log.w(TAG, "getFrameFrom failed: ${e.message}")
            null
        }
    }

    // --------------------------------------------------------------- commands

    fun sendCommandDetailed(
        ctx: Context,
        target: String,
        action: String,
        data: JSONObject = JSONObject(),
        connectTimeoutMs: Int = 5000,
        readTimeoutMs: Int = 10000
    ): Result {
        if (target != "phone" && target != "desktop") {
            return Result.Err("Unknown command target: $target")
        }
        if (action.isBlank()) return Result.Err("Command action is empty.")
        // Phone screen video Bluetooth par bhi chalegi (rn),
        // bas slow — saaf bata do, band mat karo.
        if (action == "mirror_frame" && wifiRecentlyFailed() &&
            BtLink.connected) {
            warnBluetoothSlowOnce()
        }
        return try {
            val payload = JSONObject()
                .put("target", target)
                .put("action", action)
                .put("data", data)
                .put("ts", nowSeconds())
            // Server reads the plain "target" field to route the command;
            // the encrypted copy keeps the full payload private.
            postEnc(ctx, "/api/command", payload,
                JSONObject().put("target", target),
                connectTimeoutMs, readTimeoutMs)
            Result.Ok
        } catch (e: Exception) {
            Result.Err(e.message ?: "Could not send command to the computer.")
        }
    }

    /**
     * Long-polls queued commands for [target] ("phone" / "desktop").
     * The server answers `{"commands": ["<enc>", ...]}` where each token
     * decrypts to `{"action": ..., "data": {...}}`; a single
     * `{"enc": ...}` wrapping `{"commands": [...]}` is also accepted.
     * Returns an empty list on timeout or network failure (logged).
     */
    fun pollCommandsLong(
        ctx: Context,
        target: String,
        waitMs: Long = 25000
    ): List<Command> {
        return try {
            val wait = waitMs.coerceIn(0, 25000)
            val path = "/api/commands?target=" +
                URLEncoder.encode(target, "UTF-8") + "&wait=" + wait
            val obj = request(ctx, "GET", path,
                connectTimeoutMs = 5000,
                readTimeoutMs = (wait + 10000).toInt()).json()
            AppState.offerBrowserTab(
                "mac", obj.optString("browserTabUrl"))
            val items = commandItems(ctx, obj)
            items.mapNotNull { item ->
                val action = item.optString("action")
                if (action.isBlank()) null
                else Command(action, item.optJSONObject("data") ?: JSONObject())
            }
        } catch (e: Exception) {
            Log.w(TAG, "pollCommandsLong($target) failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * Long-polls call-control commands ("answer", "end", "mute", ...).
     * Server format mirrors [pollCommandsLong]; each item decrypts to
     * `{"action": "..."}`. Plain action strings are also accepted.
     */
    fun pollCallCommandsLong(ctx: Context, waitMs: Long = 25000): List<String> {
        return try {
            val wait = waitMs.coerceIn(0, 25000)
            val obj = request(ctx, "GET", "/api/call/commands?wait=$wait",
                connectTimeoutMs = 5000,
                readTimeoutMs = (wait + 10000).toInt()).json()
            commandItems(ctx, obj)
                .map { it.optString("action") }
                .filter { it.isNotBlank() }
        } catch (e: Exception) {
            Log.w(TAG, "pollCallCommandsLong failed: ${e.message}")
            emptyList()
        }
    }

    /** Normalizes the server's command-list shapes into decrypted objects. */
    private fun commandItems(ctx: Context, obj: JSONObject): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val wrapped = obj.optString("enc")
        val array: JSONArray? = when {
            wrapped.isNotBlank() -> decObj(ctx, wrapped).optJSONArray("commands")
            else -> obj.optJSONArray("commands")
        }
        if (array == null) return out
        for (i in 0 until array.length()) {
            when (val item = array.opt(i)) {
                is String -> {
                    if (item.isBlank()) continue
                    try {
                        out.add(decObj(ctx, item))
                    } catch (e: Exception) {
                        // Plain action string (call commands in some versions).
                        out.add(JSONObject().put("action", item))
                    }
                }
                is JSONObject -> {
                    val token = item.optString("enc")
                    if (token.isNotBlank()) {
                        try { out.add(decObj(ctx, token)) }
                        catch (e: Exception) {
                            Log.w(TAG, "Undecryptable command skipped: ${e.message}")
                        }
                    } else {
                        out.add(item)
                    }
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------ call state

    fun reportCallState(
        ctx: Context, state: String, number: String,
        name: String = "", speaker: Boolean = false,
        muted: Boolean = false, error: String = ""
    ): Boolean {
        return try {
            val resp = postEnc(ctx, "/api/call/state", JSONObject()
                .put("state", state)
                .put("number", number)
                .put("name", name)
                .put("speaker", speaker)
                .put("muted", muted)
                .put("error", error)
                .put("ts", nowSeconds()))
            resp.code in 200..299
        } catch (e: Exception) {
            Log.w(TAG, "reportCallState failed: ${e.message}")
            false
        }
    }

    // Mac mic/speaker call audio (rn v3.73): encrypted PCM16.
    fun pollMacCallAudio(ctx: Context, since: Long): JSONObject? {
        return try {
            val obj = request(ctx, "GET",
                "/api/call/audio/mac?since=$since",
                connectTimeoutMs = 3000, readTimeoutMs = 4000).json()
            val token = obj.optString("enc")
            if (token.isBlank()) null else decObj(ctx, token)
        } catch (e: Exception) {
            Log.w(TAG, "pollMacCallAudio failed: ${e.message}")
            null
        }
    }

    fun sendPhoneCallAudio(
        ctx: Context, pcm: ByteArray, route: String,
        error: String = "", level: Double = 0.0
    ): Boolean {
        return try {
            val resp = postEnc(ctx, "/api/call/audio/phone", JSONObject()
                .put("pcm", Base64.encodeToString(pcm, Base64.NO_WRAP))
                .put("route", route)
                .put("error", error)
                .put("level", level)
                .put("sampleRate", 16000)
                .put("ts", nowSeconds()),
                connectTimeoutMs = 3000, readTimeoutMs = 4000)
            resp.code in 200..299
        } catch (e: Exception) {
            Log.w(TAG, "sendPhoneCallAudio failed: ${e.message}")
            false
        }
    }

    // ---------------------------------------------------------------- devices

    /**
     * Reports this phone's state (name, battery, storage, toggles, ...).
     * The server keys the encrypted blob by the plain `id` field, so we send
     * id = first 32 hex chars of HMAC(key, "device:" + name) — the same id
     * the desktop derives for its own reports.
     */
    fun reportDevice(ctx: Context, obj: JSONObject): Boolean {
        return try {
            val payload = JSONObject(obj.toString())
            if (!payload.has("ts")) payload.put("ts", nowSeconds())
            val deviceId = hmacHex(key(ctx), "device:${payload.optString("name")}")
                .substring(0, 32)
            val resp = postEnc(ctx, "/api/device", payload,
                JSONObject().put("id", deviceId).put("deviceId", deviceId))
            try {
                AppState.offerBrowserTab("mac",
                    resp.json().optString("browserTabUrl"))
            } catch (_: Exception) {}
            true
        } catch (e: Exception) {
            Log.w(TAG, "reportDevice failed: ${e.message}")
            false
        }
    }

    /** Wahi device report Windows PC ko bhi (v1.0.9:
     *  hotspot data usage/speed PC par bhi dikhe).
     *  PC slot ke host/code se, Mac pairing alag. */
    fun reportDeviceToPc(ctx: Context, obj: JSONObject): Boolean {
        val host = pcIp(ctx)
        val code = pcPin(ctx)
        if (host.isBlank() || !isValidSecret(code)) return false
        return try {
            val payload = JSONObject(obj.toString())
            if (!payload.has("ts")) payload.put("ts", nowSeconds())
            val deviceId = hmacHex(
                keyForCode(code),
                "device:${payload.optString("name")}")
                .substring(0, 32)
            val body = JSONObject()
                .put("enc", encObjWithKey(
                    keyForCode(code), payload))
                .put("id", deviceId)
                .put("deviceId", deviceId)
            httpAt(host, pcPort(ctx), code, "POST",
                "/api/device",
                body.toString().toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 3000, readTimeoutMs = 5000)
            true
        } catch (e: Exception) {
            Log.w(TAG, "reportDeviceToPc failed: ${e.message}")
            false
        }
    }

    /**
     * PC hub se file download (Universal Search copy):
     * wahi /files/<id> encrypted chunk protocol jo Mac
     * ka hai, bas PC slot ke code se. Resume/Bluetooth
     * yahan nahi — seedha Wi-Fi download, progress ke
     * saath. Temp file + error laut-ta hai.
     */
    fun downloadFromPcToTempFile(
        ctx: Context,
        name: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Pair<File?, String?> {
        val host = pcIp(ctx)
        val code = pcPin(ctx)
        if (host.isBlank() || !isValidSecret(code))
            return null to "Windows PC is not connected."
        if (name.isBlank())
            return null to "File name is empty."
        AppState.beginTransfer()
        try {
            val keyBytes = keyForCode(code)
            val id = hmacHex(keyBytes, "file:$name")
                .substring(0, 32)
            val cleanHost = host.trim()
                .removePrefix("http://")
                .removePrefix("https://").trimEnd('/')
            val hostPart = if (cleanHost.contains(':') &&
                !cleanHost.startsWith("["))
                "[$cleanHost]" else cleanHost
            val conn = URL(
                "http://$hostPart:${pcPort(ctx)}/files/$id")
                .openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 60000
            conn.setRequestProperty("X-Auth",
                authTokenForCode(code))
            conn.useCaches = false
            val status = conn.responseCode
            if (status !in 200..299) {
                try { conn.disconnect() } catch (_: Exception) {}
                return null to "Windows PC returned an " +
                    "error (HTTP $status) for \"$name\"."
            }
            val totalEnc = conn.contentLengthLong
            val dir = File(ctx.cacheDir, "mydesk-downloads")
                .apply { mkdirs() }
            val temp = File(dir, "pc-$id.part")
            var plainBytes = 0L
            var frameIndex = 0L
            conn.inputStream.use { input ->
                val header = ByteArray(12)
                if (readFully(input, header, 0, 12) < 12)
                    return null to "The downloaded file " +
                        "is damaged or incomplete."
                FileOutputStream(temp).use { out ->
                    val lenBuf = ByteArray(4)
                    while (true) {
                        val got = readFully(input, lenBuf, 0, 4)
                        if (got == 0) break
                        if (got < 4) return null to
                            "Download stopped in the middle."
                        val len = ((lenBuf[0].toInt() and 0xFF) shl 24) or
                            ((lenBuf[1].toInt() and 0xFF) shl 16) or
                            ((lenBuf[2].toInt() and 0xFF) shl 8) or
                            (lenBuf[3].toInt() and 0xFF)
                        if (len < 16 || len > FILE_CHUNK + 16)
                            return null to "The downloaded " +
                                "file is damaged or incomplete."
                        val ct = ByteArray(len)
                        if (readFully(input, ct, 0, len) < len)
                            return null to "Download stopped " +
                                "in the middle."
                        val plain = decryptChunkWithKey(
                            keyBytes, header, frameIndex, ct)
                        out.write(plain)
                        plainBytes += plain.size
                        frameIndex++
                        checkTransferCancel()
                        onProgress(plainBytes,
                            if (totalEnc > 0) totalEnc else -1L)
                        if (plain.size < FILE_CHUNK) break
                    }
                }
            }
            try { conn.disconnect() } catch (_: Exception) {}
            return temp to null
        } catch (e: TransferCancelled) {
            return null to "Transfer cancelled."
        } catch (e: Exception) {
            Log.w(TAG, "downloadFromPc failed", e)
            return null to (e.message
                ?: "Could not download \"$name\" from the PC.")
        } finally {
            AppState.endTransfer()
        }
    }

    /**
     * All reported devices as `{"devices": [ {...}, ... ]}` (decrypted),
     * or null when unreachable.
     */
    fun getDevices(ctx: Context): JSONObject? {
        return try {
            val obj = request(ctx, "GET", "/api/devices").json()
            val wrapped = obj.optString("enc")
            if (wrapped.isNotBlank()) return decObj(ctx, wrapped)
            val devices = JSONArray()
            val array = obj.optJSONArray("devices") ?: JSONArray()
            for (i in 0 until array.length()) {
                when (val item = array.opt(i)) {
                    is String -> if (item.isNotBlank()) {
                        try { devices.put(decObj(ctx, item)) }
                        catch (e: Exception) {
                            Log.w(TAG, "Undecryptable device skipped: ${e.message}")
                        }
                    }
                    is JSONObject -> {
                        val token = item.optString("enc")
                        if (token.isNotBlank()) {
                            try { devices.put(decObj(ctx, token)) }
                            catch (e: Exception) {
                                Log.w(TAG, "Undecryptable device skipped: ${e.message}")
                            }
                        } else devices.put(item)
                    }
                }
            }
            JSONObject().put("devices", devices)
        } catch (e: Exception) {
            Log.w(TAG, "getDevices failed: ${e.message}")
            null
        }
    }

    // ----------------------------------------------------------- notifications

    // Notification status (rn: Mac par notification nahi aa raha,
    // wajah phone par saaf dikhe): aakhri notification kab dekha,
    // kab Mac gaya, aakhri error kya tha. Settings mein dikhta hai
    // taaki rn photo bhej kar bata sake kahan atka.
    fun noteNotificationSeen(ctx: Context, app: String) {
        prefs(ctx).edit()
            .putLong("notif_last_seen_at", System.currentTimeMillis())
            .putString("notif_last_seen_app", app)
            .apply()
    }

    fun noteNotificationError(ctx: Context, error: String) {
        prefs(ctx).edit()
            .putString("notif_last_error", error)
            .putLong("notif_last_error_at", System.currentTimeMillis())
            .apply()
    }

    private fun noteNotificationSent(ctx: Context) {
        prefs(ctx).edit()
            .putLong("notif_last_sent_at", System.currentTimeMillis())
            .remove("notif_last_error")
            .apply()
    }

    fun pendingNotificationCount(ctx: Context): Int = try {
        JSONArray(prefs(ctx).getString(PENDING_NOTIFS_KEY, "[]")).length()
    } catch (_: Exception) { 0 }

    // Ek notification, ek hi logical send (rn duplicate
    // bug): har notification ka stable notifId payload
    // mein jaata hai (queue/flush par bhi wahi), aur
    // delivered/in-flight registry doosra route
    // (active sweep, pending flush, listener rebind)
    // usi notification ko dobara bhejne se rokta hai.
    // Desktop bhi notifId se dedupe kar sakta hai.
    private const val DELIVERED_NOTIFS_KEY =
        "notif_delivered_ids"
    private val notifInFlight = mutableSetOf<String>()

    private fun notificationId(obj: JSONObject): String {
        val existing = obj.optString("notifId")
        if (existing.isNotBlank()) return existing
        val id = obj.optString("key") + "|" +
            obj.optLong("ts") + "|" +
            (obj.optString("title") + "|" +
                obj.optString("text")).hashCode()
        obj.put("notifId", id)
        return id
    }

    /** False = ye notification pehle ja chuki hai ya
     *  abhi ja rahi hai; dobara mat bhejo. */
    @Synchronized
    private fun claimNotification(
        ctx: Context, id: String
    ): Boolean {
        if (id in notifInFlight) return false
        val delivered = try {
            JSONArray(prefs(ctx)
                .getString(DELIVERED_NOTIFS_KEY, "[]"))
        } catch (_: Exception) { JSONArray() }
        for (i in 0 until delivered.length())
            if (delivered.optString(i) == id) return false
        notifInFlight.add(id)
        return true
    }

    @Synchronized
    private fun finishNotification(
        ctx: Context, id: String, delivered: Boolean
    ) {
        notifInFlight.remove(id)
        if (!delivered) return
        val arr = try {
            JSONArray(prefs(ctx)
                .getString(DELIVERED_NOTIFS_KEY, "[]"))
        } catch (_: Exception) { JSONArray() }
        arr.put(id)
        val trimmed = JSONArray()
        for (i in maxOf(0, arr.length() - 80)
                until arr.length())
            trimmed.put(arr.get(i))
        prefs(ctx).edit()
            .putString(DELIVERED_NOTIFS_KEY,
                trimmed.toString()).apply()
    }

    fun postNotification(
        ctx: Context,
        app: String,
        title: String,
        text: String,
        tsSeconds: Long = 0L,
        sender: String = "",
        key: String = "",
        pkg: String = "",
        color: Int = 0,
        canReply: Boolean = false
    ): Boolean {
        val obj = JSONObject()
            .put("app", app)
            .put("title", title)
            .put("text", text)
            .put("sender", sender)
            // Mac se reply + app theme rang (rn): key se phone
            // asal notification dhoondh kar usi ke Reply
            // action se jawab bhejta hai.
            .put("key", key)
            .put("package", pkg)
            .put("color", color)
            .put("canReply", canReply)
            .put("ts", if (tsSeconds > 0) tsSeconds
                else nowSeconds())
        val notifId = notificationId(obj)
        if (!claimNotification(ctx, notifId)) {
            // Pehle ja chuki / ja rahi hai: doosra
            // route dobara nahi bhejega.
            Log.i(TAG, "Duplicate notification " +
                "suppressed ($notifId)")
            return true
        }
        return try {
            postEnc(ctx, "/api/notifications", obj)
            finishNotification(ctx, notifId, true)
            noteNotificationSent(ctx)
            true
        } catch (e: Exception) {
            finishNotification(ctx, notifId, false)
            noteNotificationError(ctx, e.message ?: "Could not reach the Mac")
            // Mac band / hotspot IP badla / Wi-Fi kata: notification
            // girne na do — pending queue mein rakho, SyncService
            // waqt-waqt par dobara bhejega (rn: notification
            // MacBook mein receive hi nahi ho rahe the).
            Log.w(TAG, "postNotification failed, queued: ${e.message}")
            queuePendingNotification(ctx, obj)
            false
        }
    }

    private const val PENDING_NOTIFS_KEY = "pending_notifications"

    @Synchronized
    private fun queuePendingNotification(ctx: Context, obj: JSONObject) {
        try {
            val arr = try {
                JSONArray(prefs(ctx).getString(PENDING_NOTIFS_KEY, "[]"))
            } catch (_: Exception) { JSONArray() }
            // Wahi notification queue mein dobara nahi.
            val id = notificationId(obj)
            for (i in 0 until arr.length()) {
                val queued = arr.optJSONObject(i)
                if (queued != null &&
                    notificationId(queued) == id) return
            }
            arr.put(obj)
            // Sirf aakhri 20 rakho, purane apne aap gir jayein.
            val trimmed = JSONArray()
            for (i in maxOf(0, arr.length() - 20) until arr.length())
                trimmed.put(arr.get(i))
            prefs(ctx).edit()
                .putString(PENDING_NOTIFS_KEY, trimmed.toString()).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Queueing notification failed", e)
        }
    }

    /** Pending notification Mac ko dobara bhejo; jo chale gaye
     *  woh queue se hatein, baaki agle chakkar ke liye rahein. */
    @Synchronized
    fun flushPendingNotifications(ctx: Context) {
        // Notifications off (rn): pending purani
        // notification baad mein bhi na dikhen — queue
        // saaf karke ruk jao.
        if (!AppState.notificationsEnabled(ctx)) {
            prefs(ctx).edit().remove(PENDING_NOTIFS_KEY)
                .apply()
            return
        }
        if (!hasValidPin(ctx)) return
        val arr = try {
            JSONArray(prefs(ctx).getString(PENDING_NOTIFS_KEY, "[]"))
        } catch (_: Exception) { return }
        if (arr.length() == 0) return
        val left = JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val notifId = notificationId(obj)
            if (!claimNotification(ctx, notifId)) {
                // Pehle ja chuki hai (doosra route bhej
                // chuka) — queue se hatao, dobara nahi.
                continue
            }
            try {
                postEnc(ctx, "/api/notifications", obj)
                finishNotification(ctx, notifId, true)
            } catch (e: Exception) {
                finishNotification(ctx, notifId, false)
                left.put(obj)
            }
        }
        prefs(ctx).edit()
            .putString(PENDING_NOTIFS_KEY, left.toString()).apply()
        if (left.length() < arr.length()) {
            noteNotificationSent(ctx)
            Log.i(TAG, "Flushed ${arr.length() - left.length()} " +
                "pending notification(s) to Mac")
        }
    }

    // ------------------------------------------------------------------ media

    fun reportMedia(ctx: Context, obj: JSONObject): Boolean {
        return try {
            val payload = JSONObject(obj.toString())
            if (!payload.has("ts")) payload.put("ts", nowSeconds())
            postEnc(ctx, "/api/media/state", payload)
            true
        } catch (e: Exception) {
            Log.w(TAG, "reportMedia failed: ${e.message}")
            false
        }
    }

    // ------------------------------------------------------------------ files

    /**
     * Shared-file list. Server answers a JSON array of `{"id", "enc"}`
     * where `enc` decrypts to the meta `{name, size, mtime, origin}`.
     * Returns the list plus an error message (null on success).
     */
    fun listFilesDetailed(ctx: Context): Pair<List<RemoteFile>, String?> {
        return try {
            val array = JSONArray(request(ctx, "GET", "/api/files").text())
            val files = mutableListOf<RemoteFile>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val meta = try {
                    val token = item.optString("enc")
                    if (token.isNotBlank()) decObj(ctx, token) else item
                } catch (e: Exception) {
                    Log.w(TAG, "Undecryptable file meta skipped: ${e.message}")
                    continue
                }
                val name = meta.optString("name")
                if (name.isBlank()) continue
                files.add(
                    RemoteFile(
                        name = name,
                        size = meta.optLong("size", 0L),
                        origin = meta.optString("origin")
                    )
                )
            }
            Pair(files, null)
        } catch (e: Exception) {
            Pair(emptyList(), e.message ?: "Could not load the file list from the computer.")
        }
    }

    private fun openConn(ctx: Context, method: String, path: String): HttpURLConnection {
        val conn = URL(baseUrl(ctx) + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15000
        conn.readTimeout = 0 // streaming: no total-time limit (50 GB safe)
        conn.setRequestProperty("X-Auth", authToken(ctx))
        conn.setRequestProperty("User-Agent", "MyDesk-Android")
        conn.setRequestProperty("Connection", "keep-alive")
        conn.useCaches = false
        return conn
    }

    private fun connError(conn: HttpURLConnection, code: Int): HubException {
        val bytes = try {
            conn.errorStream?.use { it.readBytes() } ?: ByteArray(0)
        } catch (e: Exception) { ByteArray(0) }
        if (code == 403) return HubException(
            "Connection was not accepted. Tap Connect and " +
                    "tap Allow on the computer.")
        val serverError = try {
            JSONObject(String(bytes, Charsets.UTF_8)).optString("error")
        } catch (e: Exception) { "" }
        return HubException(
            if (serverError.isNotBlank()) "Computer said: $serverError"
            else "Computer returned an error (HTTP $code). Please try again.")
    }

    /**
     * Downloads + decrypts one shared file into a temp file, streaming
     * chunk by chunk (never whole file in RAM), with resume: if the
     * connection drops, the next attempt continues from the last whole
     * chunk already on disk (HTTP Range). Returns temp file + error;
     * caller copies it to Downloads and deletes it.
     */
    fun downloadToTempFile(
        ctx: Context,
        name: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Pair<File?, String?> {
        AppState.beginTransfer()
        try { return downloadToTempFileInner(ctx, name, onProgress) }
        finally { AppState.endTransfer() }
    }
    private fun downloadToTempFileInner(
        ctx: Context, name: String,
        onProgress: (Long, Long) -> Unit
    ): Pair<File?, String?> {
        val id = fileId(ctx, name)
        val dir = File(ctx.cacheDir, "mydesk-downloads").apply { mkdirs() }
        val temp = File(dir, "$id.part")
        var base: ByteArray? = null
        var plainBytes = 0L
        var frameIndex = 0L
        var lastError: String? = null
        // Resume state from a previous interrupted attempt, if the temp
        // file still holds whole chunks only (we always truncate to a
        // chunk boundary before retrying, and store the base nonce).
        val baseFile = File(dir, "$id.base")
        if (temp.exists() && baseFile.exists()) {
            val saved = try { baseFile.readBytes() } catch (e: Exception) { null }
            if (saved != null && saved.size == 12 && temp.length() > 0) {
                base = saved
                plainBytes = temp.length() -
                    (temp.length() % FILE_CHUNK)
                if (plainBytes == temp.length() && plainBytes > 0 &&
                    temp.length() % FILE_CHUNK == 0L) {
                    // Could be exact-size complete or mid-file; server
                    // Range answer decides (416 = already complete).
                }
                frameIndex = plainBytes / FILE_CHUNK
                RandomAccessFile(temp, "rw").use { it.setLength(plainBytes) }
            }
        }
        for (attempt in 1..6) {
            try {
                val encOffset = if (frameIndex == 0L) 0L
                    else 12L + frameIndex * (4L + FILE_CHUNK + 16L)
                // Wi-Fi nahi, Bluetooth juda hai (rn): file
                // Bluetooth par hi aayegi, progress ke saath,
                // resume wahi. Internet nahi chahiye.
                if (BtLink.connected && BtLink.enabled(ctx) &&
                    (onBluetooth() || wifiRecentlyFailed() ||
                        attempt > 1)) {
                    val pipeIn = java.io.PipedInputStream(256 * 1024)
                    val pipeOut = java.io.PipedOutputStream(pipeIn)
                    val btStatusRef =
                        java.util.concurrent.atomic.AtomicInteger(-1)
                    val btErrorRef =
                        java.util.concurrent.atomic
                            .AtomicReference<String?>(null)
                    val btThread = Thread({
                        try {
                            val headers = if (encOffset > 0)
                                mapOf("Range" to
                                    "bytes=$encOffset-")
                                else emptyMap()
                            btStatusRef.set(BtLink.requestStreaming(
                                "GET", "/files/$id",
                                authToken(ctx),
                                "application/octet-stream",
                                headers = headers,
                                onChunk = { chunk ->
                                    pipeOut.write(chunk)
                                    pipeOut.flush()
                                },
                                onStatus = { st -> btStatusRef.set(st) },
                                timeoutMs = 6L * 60 * 60 * 1000))
                        } catch (e: Exception) {
                            btErrorRef.set(e.message)
                        } finally {
                            try { pipeOut.close() } catch (_: Exception) {}
                        }
                    }, "mydesk-bt-download").apply {
                        isDaemon = true; start()
                    }
                    // Pehla chunk/status aane do taaki 416/404
                    // par decrypt ki koshish na ho.
                    var waited = 0L
                    while (btStatusRef.get() < 0 &&
                        btErrorRef.get() == null &&
                        waited < 120_000L) {
                        Thread.sleep(50); waited += 50
                    }
                    if (btStatusRef.get() == 416 && plainBytes > 0) {
                        try { pipeIn.close() } catch (_: Exception) {}
                        return Pair(temp, null)
                    }
                    if (btStatusRef.get() !in 200..299) {
                        try { pipeIn.close() } catch (_: Exception) {}
                        throw HubException(btErrorRef.get()
                            ?: "Computer returned an error " +
                                "(HTTP ${btStatusRef.get()}) " +
                                "over Bluetooth.")
                    }
                    markBluetooth()
                    val resumedBt = btStatusRef.get() == 206 && encOffset > 0
                    if (!resumedBt) {
                        plainBytes = 0; frameIndex = 0; base = null
                        RandomAccessFile(temp, "rw")
                            .use { it.setLength(0) }
                    }
                    if (base == null) {
                        val header = ByteArray(12)
                        if (readFully(pipeIn, header, 0, 12) < 12)
                            throw HubException(
                                "The downloaded file is damaged " +
                                    "or incomplete.")
                        base = header
                        try { baseFile.writeBytes(header) }
                        catch (e: Exception) {}
                    }
                    FileOutputStream(temp, true).use { out ->
                        val lenBuf = ByteArray(4)
                        while (true) {
                            val got = readFully(pipeIn, lenBuf, 0, 4)
                            if (got == 0) break
                            if (got < 4) throw HubException(
                                "Download stopped in the middle. " +
                                    "It will resume automatically.")
                            val len = ((lenBuf[0].toInt() and 0xFF) shl 24) or
                                ((lenBuf[1].toInt() and 0xFF) shl 16) or
                                ((lenBuf[2].toInt() and 0xFF) shl 8) or
                                (lenBuf[3].toInt() and 0xFF)
                            if (len < 16 || len > FILE_CHUNK + 16)
                                throw HubException(
                                    "The downloaded file is " +
                                        "damaged or incomplete.")
                            val ct = ByteArray(len)
                            if (readFully(pipeIn, ct, 0, len) < len)
                                throw HubException(
                                    "Download stopped in the " +
                                        "middle. It will resume " +
                                        "automatically.")
                            val plain = decryptChunk(
                                ctx, base!!, frameIndex, ct)
                            out.write(plain)
                            plainBytes += plain.size
                            frameIndex++
                            checkTransferCancel()
                            onProgress(plainBytes, -1L)
                            if (plain.size < FILE_CHUNK) break
                        }
                    }
                    try { pipeIn.close() } catch (_: Exception) {}
                    btErrorRef.get()?.let {
                        throw HubException(it) }
                    try { baseFile.delete() } catch (e: Exception) {}
                    return Pair(temp, null)
                }
                val conn = openConn(ctx, "GET", "/files/$id")
                if (encOffset > 0) conn.setRequestProperty(
                    "Range", "bytes=$encOffset-")
                val code = conn.responseCode
                if (code == 416 && plainBytes > 0) {
                    // Already have the whole file.
                    return Pair(temp, null)
                }
                if (code !in 200..299) throw connError(conn, code)
                val resumed = code == 206 && encOffset > 0
                if (!resumed) {
                    plainBytes = 0; frameIndex = 0; base = null
                    RandomAccessFile(temp, "rw").use { it.setLength(0) }
                }
                val totalEnc = conn.contentLengthLong.let {
                    if (it > 0) it + encOffset else -1L
                }
                val input = conn.inputStream
                if (base == null) {
                    val header = ByteArray(12)
                    if (readFully(input, header, 0, 12) < 12)
                        throw HubException(
                            "The downloaded file is damaged or incomplete.")
                    base = header
                    try { baseFile.writeBytes(header) } catch (e: Exception) {}
                }
                val out = FileOutputStream(temp, true)
                try {
                    val lenBuf = ByteArray(4)
                    while (true) {
                        val got = readFully(input, lenBuf, 0, 4)
                        if (got == 0) break
                        if (got < 4) throw HubException(
                            "Download stopped in the middle. " +
                                "It will resume automatically.")
                        val len = ((lenBuf[0].toInt() and 0xFF) shl 24) or
                            ((lenBuf[1].toInt() and 0xFF) shl 16) or
                            ((lenBuf[2].toInt() and 0xFF) shl 8) or
                            (lenBuf[3].toInt() and 0xFF)
                        if (len < 16 || len > FILE_CHUNK + 16)
                            throw HubException(
                                "The downloaded file is damaged or incomplete.")
                        val ct = ByteArray(len)
                        if (readFully(input, ct, 0, len) < len)
                            throw HubException(
                                "Download stopped in the middle. " +
                                    "It will resume automatically.")
                        val plain = decryptChunk(ctx, base!!, frameIndex, ct)
                        out.write(plain)
                        plainBytes += plain.size
                        frameIndex++
                        checkTransferCancel()
                        onProgress(plainBytes,
                            if (totalEnc > 0) totalEnc else -1L)
                        if (plain.size < FILE_CHUNK) break
                    }
                } finally {
                    try { out.close() } catch (e: Exception) {}
                    try { input.close() } catch (e: Exception) {}
                    conn.disconnect()
                }
                try { baseFile.delete() } catch (e: Exception) {}
                return Pair(temp, null)
            } catch (e: TransferCancelled) {
                try { temp.delete() } catch (_: Exception) {}
                try { baseFile.delete() } catch (_: Exception) {}
                AppState.setLiveStatus("Transfer cancelled — partial file removed")
                return Pair(null, "Transfer cancelled — partial file removed.")
            } catch (e: Exception) {
                lastError = e.message ?: "Could not download \"$name\"."
                Log.w(TAG, "Download attempt $attempt failed: $lastError")
                // Keep only whole chunks for the resume.
                try {
                    if (temp.exists()) RandomAccessFile(temp, "rw").use {
                        it.setLength(plainBytes -
                            (plainBytes % FILE_CHUNK).let { r ->
                                if (r == 0L) 0L else r
                            })
                    }
                    plainBytes -= plainBytes % FILE_CHUNK
                    frameIndex = plainBytes / FILE_CHUNK
                } catch (_: Exception) {}
                if (attempt < 6) {
                    try { Thread.sleep(1500L * attempt) }
                    catch (_: Exception) {}
                }
            }
        }
        return Pair(null,
            (lastError ?: "Could not download \"$name\" from the computer.") +
                " Partial download is kept and will resume next time.")
    }

    /**
     * Encrypts + uploads a file streaming chunk by chunk (never whole
     * file in RAM, no size limit), with resume: if the connection
     * drops, the next attempt asks the computer how many whole chunks
     * it already has and continues from there. The computer saves it
     * straight into Downloads and reports that in the response.
     * [openInput] must return a fresh stream on every call (for resume).
     */
    fun uploadDetailed(
        ctx: Context,
        name: String,
        totalSize: Long,
        openInput: () -> InputStream?,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Result {
        AppState.beginTransfer()
        try { return uploadDetailedInner(ctx, name, totalSize, openInput, onProgress) }
        finally { AppState.endTransfer() }
    }
    private fun uploadDetailedInner(
        ctx: Context, name: String, totalSize: Long,
        openInput: () -> InputStream?,
        onProgress: (Long, Long) -> Unit
    ): Result {
        if (name.isBlank()) return Result.Err("File name is empty.")
        val id = fileId(ctx, name)
        var base = ByteArray(12).also { random.nextBytes(it) }
        var lastError: String? = null
        for (attempt in 1..6) {
            try {
                // Ask the computer where a previous attempt stopped.
                var startFrame = 0L
                var startPlain = 0L
                var startOffset = 0L
                try {
                    val st = request(ctx, "GET",
                        "/upload/status?id=" + URLEncoder.encode(id, "UTF-8") +
                            "&size=" + totalSize,
                        connectTimeoutMs = 10000, readTimeoutMs = 15000).json()
                    val frames = st.optLong("frames", 0L)
                    val savedBase = st.optString("base")
                    if (frames > 0 && savedBase.isNotBlank()) {
                        val decoded = Base64.decode(savedBase, Base64.DEFAULT)
                        if (decoded.size == 12) {
                            base = decoded
                            startFrame = frames
                            startPlain = st.optLong("plainBytes", 0L)
                            startOffset = st.optLong("validBytes", 0L)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Upload status check failed: ${e.message}")
                }
                val meta = JSONObject()
                    .put("name", name)
                    .put("size", totalSize)
                    .put("mtime", nowSeconds())
                    .put("origin", "phone")
                val path = "/upload?id=" + URLEncoder.encode(id, "UTF-8") +
                    "&meta=" + URLEncoder.encode(encObj(ctx, meta), "UTF-8") +
                    "&offset=" + startOffset +
                    "&base=" + URLEncoder.encode(
                        Base64.encodeToString(base, Base64.NO_WRAP), "UTF-8")
                val input = openInput()
                    ?: return Result.Err("File could not be opened")
                // Wi-Fi nahi, Bluetooth juda hai (rn): file
                // Bluetooth par hi jayegi — slow hoga, par
                // progress 100% tak dikhega aur resume bhi
                // wahi rahega. Internet bilkul nahi chahiye.
                if (BtLink.connected && BtLink.enabled(ctx) &&
                    (onBluetooth() || wifiRecentlyFailed())) {
                    var plainSentBt = startPlain
                    val collected = java.io.ByteArrayOutputStream()
                    val codeBt = input.use { inp ->
                        if (startPlain > 0) skipFully(inp, startPlain)
                        BtLink.requestStreaming(
                            "POST", path, authToken(ctx),
                            "application/octet-stream",
                            bodyProducer = { send ->
                                if (startOffset == 0L) send(base)
                                val buffer = ByteArray(FILE_CHUNK)
                                var index = startFrame
                                while (true) {
                                    val filled = readFully(
                                        inp, buffer, 0, FILE_CHUNK)
                                    if (filled == 0 &&
                                        index > startFrame) break
                                    if (filled == 0 &&
                                        totalSize > 0 &&
                                        plainSentBt >= totalSize) break
                                    val ct = encryptChunk(
                                        ctx, base, index,
                                        buffer, filled)
                                    send(byteArrayOf(
                                        (ct.size ushr 24).toByte(),
                                        (ct.size ushr 16).toByte(),
                                        (ct.size ushr 8).toByte(),
                                        ct.size.toByte()))
                                    send(ct)
                                    plainSentBt += filled
                                    index++
                                    checkTransferCancel()
                                    onProgress(plainSentBt, totalSize)
                                    if (filled < FILE_CHUNK) break
                                }
                            },
                            onChunk = { chunk ->
                                synchronized(collected) {
                                    collected.write(chunk)
                                }
                            },
                            timeoutMs = 6L * 60 * 60 * 1000)
                    }
                    markBluetooth()
                    val objBt = try {
                        JSONObject(String(collected.toByteArray(),
                            Charsets.UTF_8))
                    } catch (e: Exception) { JSONObject() }
                    if (codeBt !in 200..299) throw HubException(
                        objBt.optString("message").ifBlank {
                            "Computer returned an error " +
                                "(HTTP $codeBt) over Bluetooth." })
                    if (objBt.has("saved") &&
                        !objBt.optBoolean("saved", true)) {
                        return Result.Err(
                            objBt.optString("message").ifBlank {
                                "File reached the computer but " +
                                    "could not be saved there." })
                    }
                    onProgress(totalSize, totalSize)
                    return Result.Ok
                }
                val conn = openConn(ctx, "POST", path)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type",
                    "application/octet-stream")
                conn.setChunkedStreamingMode(FILE_CHUNK)
                var plainSent = startPlain
                try {
                    input.use { inp ->
                        if (startPlain > 0) skipFully(inp, startPlain)
                        conn.outputStream.use { out ->
                            if (startOffset == 0L) out.write(base)
                            val buffer = ByteArray(FILE_CHUNK)
                            var index = startFrame
                            while (true) {
                                val filled = readFully(inp, buffer, 0,
                                    FILE_CHUNK)
                                if (filled == 0 && index > startFrame) break
                                if (filled == 0 && totalSize > 0 &&
                                    plainSent >= totalSize) break
                                val ct = encryptChunk(ctx, base, index,
                                    buffer, filled)
                                out.write(byteArrayOf(
                                    (ct.size ushr 24).toByte(),
                                    (ct.size ushr 16).toByte(),
                                    (ct.size ushr 8).toByte(),
                                    ct.size.toByte()))
                                out.write(ct)
                                plainSent += filled
                                index++
                                checkTransferCancel()
                                onProgress(plainSent, totalSize)
                                if (filled < FILE_CHUNK) break
                            }
                            out.flush()
                        }
                    }
                } catch (e: Exception) {
                    try { conn.disconnect() } catch (_: Exception) {}
                    throw e
                }
                val code = conn.responseCode
                if (code !in 200..299) throw connError(conn, code)
                val obj = try {
                    JSONObject(String(
                        conn.inputStream.use { it.readBytes() },
                        Charsets.UTF_8))
                } catch (e: Exception) { JSONObject() }
                conn.disconnect()
                if (obj.has("saved") && !obj.optBoolean("saved", true)) {
                    val message = obj.optString("message")
                    return Result.Err(message.ifBlank {
                        "File reached the computer but could not be " +
                            "saved there."
                    })
                }
                return Result.Ok
            } catch (e: TransferCancelled) {
                AppState.setLiveStatus("Transfer cancelled")
                return Result.Err("Transfer cancelled")
            } catch (e: Exception) {
                lastError = e.message
                    ?: "Could not send \"$name\" to the computer."
                Log.w(TAG, "Upload attempt $attempt failed: $lastError")
                if (attempt < 6) {
                    try { Thread.sleep(1500L * attempt) }
                    catch (_: Exception) {}
                }
            }
        }
        return Result.Err(
            (lastError ?: "Could not send \"$name\" to the computer.") +
                " The part already sent is kept on the computer and " +
                "sending again will resume from there.")
    }

    // ------------------------------------------- direct device client
    // Ek khaas computer (host/port/code) se seedhi baat,
    // saved Mac pairing ko chhue bina. QR candidate check
    // aur Windows PC (dusri simultaneous connection) isi
    // se chalte hain. Purana QR rasta har candidate ko
    // prefs mein save karke ping karta tha: galat/stale
    // candidate asal pairing overwrite kar deta tha aur
    // SyncService ka auto-reconnect usi aadhi-badli state
    // se race karta tha — QR fail, code se connect (rn).

    private fun httpAt(host: String, port: Int, code: String,
                       method: String, path: String,
                       body: ByteArray? = null,
                       connectTimeoutMs: Int = 2500,
                       readTimeoutMs: Int = 4000): HttpResp {
        val cleanHost = host.trim()
            .removePrefix("http://").removePrefix("https://")
            .trimEnd('/')
        val urlText = if (cleanHost.contains(':') &&
            !cleanHost.startsWith("["))
            "http://[$cleanHost]:$port$path"
        else "http://$cleanHost:$port$path"
        val conn = URL(urlText).openConnection()
            as HttpURLConnection
        var completed = false
        try {
            conn.requestMethod = method
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("X-Auth",
                authTokenForCode(code))
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("User-Agent", "MyDesk-Android")
        conn.setRequestProperty("Connection", "keep-alive")
        conn.useCaches = false
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type",
                    "application/json")
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299)
                conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() }
                ?: ByteArray(0)
            if (status == 403) throw HubException(
                "Connection was not accepted. Tap Connect and " +
                    "tap Allow on the computer.")
            if (status !in 200..299) throw HubException(
                "Computer returned an error (HTTP $status). " +
                    "Please try again.")
            completed = true
            return HttpResp(status, bytes)
        } catch (e: HubException) {
            throw e
        } catch (e: UnknownHostException) {
            throw HubException(
                "Computer address $cleanHost was not found.")
        } catch (e: SocketTimeoutException) {
            throw HubException(
                "Computer at $cleanHost did not respond.")
        } catch (e: ConnectException) {
            throw HubException(
                "Could not connect to $cleanHost:$port.")
        } catch (e: Exception) {
            throw HubException(
                "Network error: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            // Only a failed connection is torn down; a
            // fully-read response returns its socket to
            // the keep-alive pool for the next request
            // (no new TCP handshake per command/ping).
            if (!completed)
                try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    /** Ping one explicit computer; saved pairing untouched.
     *  Returns (ok, computer name or clear error). */
    fun pingAt(host: String, port: Int, code: String,
               timeoutMs: Int = 2500,
               lite: Boolean = false): Pair<Boolean, String> {
        if (!isValidSecret(code)) return Pair(false,
            "Not paired yet. Tap Connect and tap Allow " +
                "on the computer.")
        return try {
            val obj = httpAt(host, port, code, "GET",
                if (lite) "/api/ping?lite=1" else "/api/ping",
                connectTimeoutMs = timeoutMs,
                readTimeoutMs = timeoutMs + 1500).json()
            Pair(true, obj.optString("name")
                .ifBlank { "Computer" })
        } catch (e: Exception) {
            Pair(false, e.message ?: "Computer is not reachable.")
        }
    }

    /**
     * Ping ALL candidate hosts in parallel (QR connect,
     * v6.07): a stale/unreachable first candidate no
     * longer blocks the reachable one behind sequential
     * timeouts. Returns (host, port, name) of the first
     * verified candidate in ranked order among those
     * that answered, plus whether any host answered
     * with a wrong-code rejection. Saved pairing is
     * never touched here.
     */
    fun pingCandidates(
        candidates: List<Pair<String, Int>>, code: String,
        timeoutMs: Int = 1800
    ): Pair<Triple<String, Int, String>?, Boolean> {
        val uniq = candidates.distinct()
        if (uniq.isEmpty()) return Pair(null, false)
        val results = arrayOfNulls<Pair<Boolean, String>>(uniq.size)
        val threads = uniq.mapIndexed { i, (host, port) ->
            Thread {
                results[i] = pingAt(host, port, code, timeoutMs)
            }.apply { isDaemon = true; start() }
        }
        val deadline = System.currentTimeMillis() +
            timeoutMs + 2500L
        for (th in threads) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            try { th.join(left) } catch (_: Exception) {}
        }
        var wrongCode = false
        for (i in uniq.indices) {
            val r = results[i] ?: continue
            if (r.first) return Pair(
                Triple(uniq[i].first, uniq[i].second, r.second),
                wrongCode)
            if (r.second.startsWith("Connection was not accepted"))
                wrongCode = true
        }
        return Pair(null, wrongCode)
    }

    /**
     * Save a file to the Windows PC (Tools > Save to PC,
     * v6.07). Contract with the Windows app: HTTP POST
     * to the paired PC host, path /api/save-to-pc,
     * headers X-MyDesk-Filename (URL-encoded) and
     * X-MyDesk-Token (pairing token = auth token for
     * the PC pairing secret), body = raw file bytes.
     * Success is JSON {"ok":true} only — anything else
     * is reported as a failure, never faked.
     */
    fun saveToPc(ctx: Context, name: String,
                 data: ByteArray): Result {
        val host = pcIp(ctx); val code = pcPin(ctx)
        if (host.isBlank() || !isValidSecret(code))
            return Result.Err(
                "Windows PC is not connected. Connect to " +
                    "your Windows PC first, then save again.")
        return try {
            val cleanHost = host.trim()
                .removePrefix("http://")
                .removePrefix("https://").trimEnd('/')
            val hostPart = if (cleanHost.contains(':') &&
                !cleanHost.startsWith("["))
                "[$cleanHost]" else cleanHost
            val conn = URL(
                "http://$hostPart:${pcPort(ctx)}/api/save-to-pc")
                .openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 4000
            conn.readTimeout = 30000
            conn.doOutput = true
            conn.useCaches = false
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("X-MyDesk-Filename",
                URLEncoder.encode(name, "UTF-8"))
            conn.setRequestProperty("X-MyDesk-Token",
                authTokenForCode(code))
            conn.setRequestProperty("X-Auth",
                authTokenForCode(code))
            conn.setRequestProperty("Content-Type",
                "application/octet-stream")
            conn.setFixedLengthStreamingMode(data.size)
            conn.outputStream.use { it.write(data) }
            val status = conn.responseCode
            val stream = if (status in 200..299)
                conn.inputStream else conn.errorStream
            val text = stream?.use {
                String(it.readBytes(), Charsets.UTF_8)
            } ?: ""
            val ok = status in 200..299 && try {
                JSONObject(text).optBoolean("ok", false)
            } catch (_: Exception) { false }
            if (ok) Result.Ok
            else Result.Err(
                "Windows PC did not accept the file " +
                    "(HTTP $status). Check MyDesk Plus " +
                    "is open and connected on the PC.")
        } catch (e: Exception) {
            Result.Err(
                "Could not save to Windows PC: " +
                    (e.message ?: "PC not reachable") +
                    ". Check the PC is connected on the " +
                    "same Wi-Fi.")
        }
    }

    /**
     * Save one file to the Windows PC, streaming (Shelf
     * Send to PC, v1.0.9): wahi contract jo [saveToPc] ka
     * hai — POST /api/save-to-pc sirf PC slot ke host/
     * token par, X-MyDesk-Filename + X-MyDesk-Token,
     * raw bytes, success sirf JSON {"ok":true}. Fark:
     * poori file RAM mein nahi aati aur [onProgress] se
     * asal percent milta hai. Mac slot yahan chhua hi
     * nahi jaata, isliye file galat device ko nahi ja
     * sakti.
     */
    fun saveToPcFile(ctx: Context, name: String,
                     totalSize: Long,
                     openInput: () -> InputStream?,
                     onProgress: (Long, Long) -> Unit =
                         { _, _ -> }): Result {
        val host = pcIp(ctx); val code = pcPin(ctx)
        if (host.isBlank() || !isValidSecret(code))
            return Result.Err(
                "Windows PC is not connected. Connect to " +
                    "your Windows PC first, then send again.")
        if (name.isBlank())
            return Result.Err("File name is empty.")
        return try {
            val cleanHost = host.trim()
                .removePrefix("http://")
                .removePrefix("https://").trimEnd('/')
            val hostPart = if (cleanHost.contains(':') &&
                !cleanHost.startsWith("["))
                "[$cleanHost]" else cleanHost
            val conn = URL(
                "http://$hostPart:${pcPort(ctx)}/api/save-to-pc")
                .openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 4000
            conn.readTimeout = 60000
            conn.doOutput = true
            conn.useCaches = false
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("X-MyDesk-Filename",
                URLEncoder.encode(name, "UTF-8"))
            conn.setRequestProperty("X-MyDesk-Token",
                authTokenForCode(code))
            conn.setRequestProperty("X-Auth",
                authTokenForCode(code))
            conn.setRequestProperty("Content-Type",
                "application/octet-stream")
            if (totalSize > 0)
                conn.setFixedLengthStreamingMode(totalSize)
            else conn.setChunkedStreamingMode(65536)
            val input = openInput()
                ?: return Result.Err("File could not be opened")
            AppState.beginTransfer()
            try {
                input.use { inp ->
                    conn.outputStream.use { out ->
                        val buffer = ByteArray(65536)
                        var done = 0L
                        while (true) {
                            val filled = inp.read(buffer)
                            if (filled <= 0) break
                            out.write(buffer, 0, filled)
                            done += filled
                            onProgress(done, totalSize)
                        }
                        out.flush()
                    }
                }
            } finally {
                AppState.endTransfer()
            }
            val status = conn.responseCode
            val stream = if (status in 200..299)
                conn.inputStream else conn.errorStream
            val text = stream?.use {
                String(it.readBytes(), Charsets.UTF_8)
            } ?: ""
            val ok = status in 200..299 && try {
                JSONObject(text).optBoolean("ok", false)
            } catch (_: Exception) { false }
            if (ok) {
                onProgress(totalSize, totalSize)
                Result.Ok
            } else Result.Err(
                "Windows PC did not accept the file " +
                    "(HTTP $status). Check MyDesk Plus " +
                    "is open and connected on the PC.")
        } catch (e: Exception) {
            Result.Err(
                "Could not send to Windows PC: " +
                    (e.message ?: "PC not reachable") +
                    ". Check the PC is connected on the " +
                    "same Wi-Fi.")
        }
    }

    /** Send a desktop command to one explicit computer
     *  (Windows PC slot), same hub protocol as the Mac. */
    fun sendCommandTo(host: String, port: Int, code: String,
                      action: String,
                      data: JSONObject = JSONObject()): Result {
        if (action.isBlank())
            return Result.Err("Command action is empty.")
        return try {
            val payload = JSONObject()
                .put("target", "desktop")
                .put("action", action)
                .put("data", data)
                .put("ts", nowSeconds())
            val body = JSONObject()
                .put("enc", encObjWithKey(keyForCode(code), payload))
                .put("target", "desktop")
            httpAt(host, port, code, "POST", "/api/command",
                body.toString().toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 4000, readTimeoutMs = 8000)
            Result.Ok
        } catch (e: Exception) {
            Result.Err(e.message
                ?: "Could not send command to the computer.")
        }
    }

    /** Clipboard text to one explicit computer (/api/clip). */
    fun sendClipTo(host: String, port: Int, code: String,
                   text: String): Result {
        return try {
            val body = JSONObject().put("enc",
                encObjWithKey(keyForCode(code),
                    JSONObject().put("text", text)
                        .put("from", "phone")
                        .put("ts", nowSeconds())))
            httpAt(host, port, code, "POST", "/api/clip",
                body.toString().toByteArray(Charsets.UTF_8),
                connectTimeoutMs = 4000, readTimeoutMs = 8000)
            Result.Ok
        } catch (e: Exception) {
            Result.Err(e.message
                ?: "Could not send clipboard to the computer.")
        }
    }

    /** Short poll of queued phone commands from one explicit
     *  computer (PC status/stats), decrypted with its code. */
    fun pollCommandsFrom(host: String, port: Int, code: String,
                         waitMs: Long = 3000): List<Command> {
        return try {
            val wait = waitMs.coerceIn(0, 10000)
            val obj = httpAt(host, port, code, "GET",
                "/api/commands?target=phone&wait=$wait",
                connectTimeoutMs = 4000,
                readTimeoutMs = (wait + 6000).toInt()).json()
            AppState.offerBrowserTab(
                "pc", obj.optString("browserTabUrl"))
            val key = keyForCode(code)
            val wrapped = obj.optString("enc")
            val array: JSONArray? = when {
                wrapped.isNotBlank() ->
                    decObjWithKey(key, wrapped)
                        .optJSONArray("commands")
                else -> obj.optJSONArray("commands")
            }
            val out = mutableListOf<Command>()
            if (array != null) for (i in 0 until array.length()) {
                val item = array.opt(i)
                val parsed: JSONObject? = when (item) {
                    is String -> try {
                        decObjWithKey(key, item)
                    } catch (e: Exception) {
                        JSONObject().put("action", item)
                    }
                    is JSONObject -> {
                        val token = item.optString("enc")
                        if (token.isNotBlank()) try {
                            decObjWithKey(key, token)
                        } catch (e: Exception) { null }
                        else item
                    }
                    else -> null
                }
                val action = parsed?.optString("action").orEmpty()
                if (action.isNotBlank()) out.add(Command(action,
                    parsed?.optJSONObject("data") ?: JSONObject()))
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "pollCommandsFrom failed: ${e.message}")
            emptyList()
        }
    }

    // -------------------------------------------------------------- discovery

    /**
     * Broadcasts `MYDESK_DISCOVER` on UDP 8766 and collects computer replies
     * `{"app":"MyDesk","name","ip","ips","port","version","mac"}`.
     * The packet's source address is treated as the computer's real IP
     * (the payload IP can be stale on multi-interface machines).
     */
    fun discover(ctx: Context, timeoutMs: Long = 2200): List<FoundComputer> {
        val found = LinkedHashMap<String, FoundComputer>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.broadcast = true
            val targets = broadcastAddresses()
            val payload = "MYDESK_DISCOVER".toByteArray(Charsets.UTF_8)
            fun shout() {
                for (target in targets) {
                    try {
                        socket.send(
                            DatagramPacket(
                                payload, payload.size,
                                InetAddress.getByName(target), DISCOVERY_PORT
                            )
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Discovery send to $target failed: ${e.message}")
                    }
                }
            }
            shout()
            val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(500)
            var reshoutAt = System.currentTimeMillis() + timeoutMs / 2
            val buffer = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                if (System.currentTimeMillis() >= reshoutAt) {
                    shout()
                    reshoutAt = Long.MAX_VALUE
                }
                socket.soTimeout =
                    (deadline - System.currentTimeMillis()).coerceIn(50, 500).toInt()
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                val sourceIp = packet.address?.hostAddress ?: continue
                val obj = try {
                    JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                } catch (e: Exception) {
                    continue
                }
                val app = obj.optString("app")
                if (app != "MyDesk" && app != "TwinDesk") continue
                val computer = FoundComputer(
                    name = obj.optString("name").ifBlank { "Computer" },
                    ip = sourceIp,
                    port = obj.optInt("port", DEFAULT_PORT)
                        .let { if (it in 1..65535) it else DEFAULT_PORT },
                    version = obj.optString("version"),
                    mac = obj.optString("mac"),
                    platform = ConnectTarget.normalizePlatform(
                        obj.optString("platform").ifBlank {
                            obj.optString("os") }.ifBlank {
                            obj.optString("type") }),
                    deviceId = obj.optString("deviceId")
                        .ifBlank { obj.optString("id") }
                )
                found[sourceIp] = computer
                // Remember the MAC for Wake-on-LAN when this is our computer.
                // Never from a Windows PC reply (v6.10).
                if (computer.mac.isNotBlank() &&
                    computer.platform != "windows" &&
                    sourceIp != pcIp(ctx) &&
                    (ip(ctx).isBlank() || ip(ctx) == sourceIp)
                ) {
                    prefs(ctx).edit().putString("mac", computer.mac).apply()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "discover failed: ${e.message}")
        } finally {
            try { socket?.close() } catch (e: Exception) { /* already closed */ }
        }
        return found.values.toList()
    }

    private fun broadcastAddresses(): List<String> {
        val targets = linkedSetOf("255.255.255.255")
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (address in iface.interfaceAddresses) {
                    val broadcast = address.broadcast ?: continue
                    broadcast.hostAddress?.let { targets.add(it) }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "broadcastAddresses failed: ${e.message}")
        }
        return targets.toList()
    }

    // ------------------------------------------------------------ wake-on-lan

    /**
     * Sends a Wake-on-LAN magic packet to the MAC saved from ping/discovery,
     * broadcast on UDP ports 9 and 7. False when no MAC is known yet.
     */
    fun sendWakeOnLan(ctx: Context): Boolean {
        val macText = prefs(ctx).getString("mac", "") ?: ""
        val hex = macText.replace(":", "").replace("-", "").trim()
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            Log.w(TAG, "auto-reconnect: no valid computer MAC saved yet")
            return false
        }
        val mac = ByteArray(6) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (i in 0 until 16) System.arraycopy(mac, 0, packet, 6 + i * 6, 6)
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            socket.broadcast = true
            for (target in broadcastAddresses()) {
                for (wolPort in intArrayOf(9, 7)) {
                    try {
                        socket.send(
                            DatagramPacket(
                                packet, packet.size,
                                InetAddress.getByName(target), wolPort
                            )
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "WOL send to $target:$wolPort failed: ${e.message}")
                    }
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "auto-reconnect packet failed: ${e.message}")
            false
        } finally {
            try { socket?.close() } catch (e: Exception) { /* already closed */ }
        }
    }

    // ----------------------------------------------------------------- update

    /** Update info `{versionCode, versionName, apk, autoUpdate}` plus error. */
    fun updateInfo(ctx: Context): Pair<JSONObject?, String?> {
        return try {
            val obj = request(ctx, "GET", "/update/version",
                connectTimeoutMs = 5000, readTimeoutMs = 10000).json()
            Pair(obj, null)
        } catch (e: Exception) {
            Pair(null, e.message ?: "Could not check for updates on the computer.")
        }
    }

    /** Downloads the phone update APK served by the computer. */
    fun downloadUpdate(ctx: Context): Pair<ByteArray?, String?> {
        return try {
            val resp = request(ctx, "GET", "/update/MyDesk.apk",
                connectTimeoutMs = 10000, readTimeoutMs = 180000)
            if (resp.body.isEmpty()) {
                Pair(null, "Computer sent an empty update file.")
            } else {
                Pair(resp.body, null)
            }
        } catch (e: Exception) {
            Pair(null, e.message ?: "Could not download the update from the computer.")
        }
    }
}
