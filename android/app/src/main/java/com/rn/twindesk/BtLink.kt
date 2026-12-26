package com.rn.twindesk

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Bluetooth fallback link (rn, 25 Dec 2026): Wi-Fi na ho to bhi
 * Mac-phone connect rahe, file/notification/call sab chale, aur
 * internet bilkul na chahiye — ye seedha device-se-device link hai.
 *
 * Phone ek secure RFCOMM service "MyDesk" sunta hai; Mac ka MyDesk
 * (native window) paired devices mein ye service dhoondh kar judta
 * hai. Phone usi link par wahi HTTP-style request bhejta hai jo
 * Wi-Fi par jaati thi; Mac use apne local server (127.0.0.1:8765)
 * ko dekar jawab wapas bhej deta hai. Pairing secret wahi rehta hai
 * (X-Auth har request mein jaata hai), dobara pair nahi karna padta.
 * Bluetooth ek baar phone-Mac ke beech system settings se pair
 * hona chahiye — secure socket usi bharose par chalta hai.
 *
 * Frame: [4B big-endian length][JSON]. Body base64 chunks mein.
 *   phone -> Mac: {"t":"req","id":N,"method","path","auth",
 *                  "ctype","headers":{},"body":"b64","more":bool}
 *                 {"t":"req-end","id":N}
 *   Mac -> phone: {"t":"res","id":N,"status":200,"body":"b64",
 *                  "more":bool}
 *                 {"t":"res-end","id":N,"status":200}
 *                 {"t":"res-error","id":N,"error":"..."}
 */
object BtLink {

    private const val TAG = "MyDeskBt"
    val SERVICE_UUID: UUID =
        UUID.fromString("9c2f4a10-7b3d-4e21-9a55-6d1c8b0e5f42")
    private const val CHUNK = 32 * 1024
    private const val MAX_FRAME = 4 * 1024 * 1024

    @Volatile var connected: Boolean = false
        private set
    @Volatile var deviceName: String = ""
        private set
    @Volatile var lastError: String = ""
        private set
    // System Bluetooth juda hai ya nahi (rn: Bluetooth connect
    // hone par bhi disconnect dikha raha tha — dot sirf MyDesk
    // RFCOMM link dekhta tha, system connection nahi).
    @Volatile var aclConnected: Boolean = false
        private set
    @Volatile private var aclReceiverOn: Boolean = false

    fun systemConnected(ctx: Context): Boolean {
        if (connected || aclConnected) return true
        return try {
            val adapter = adapter(ctx) ?: return false
            if (!adapter.isEnabled || !hasPermission(ctx))
                return false
            adapter.bondedDevices?.any { dev ->
                try {
                    val m = dev.javaClass.getMethod("isConnected")
                    m.invoke(dev) == true
                } catch (_: Exception) { false }
            } == true
        } catch (_: Exception) { false }
    }

    private fun registerAclReceiver(ctx: Context) {
        if (aclReceiverOn) return
        aclReceiverOn = true
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    when (i.action) {
                        BluetoothDevice.ACTION_ACL_CONNECTED -> {
                            aclConnected = true
                            AppState.notifyChanged()
                        }
                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                            aclConnected = false
                            AppState.notifyChanged()
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
            ctx.applicationContext.registerReceiver(receiver, filter)
        } catch (e: Exception) {
            Log.w(TAG, "ACL receiver failed", e)
        }
    }

    private val started = java.util.concurrent.atomic.AtomicBoolean(false)
    // Ek hi accept loop (jad): har symbol tap par restart()
    // naya loop khada kar deta tha, do loop ek hi server
    // socket par ladte the aur Bluetooth judta hi nahi tha.
    private val loopRunning =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var out: DataOutputStream? = null
    private val writeLock = Any()
    private val nextId = AtomicLong(1)

    private class Pending(
        val onChunk: (ByteArray) -> Unit,
        val onStatus: (Int) -> Unit = {}
    ) {
        val latch = CountDownLatch(1)
        @Volatile var status: Int = -1
        @Volatile var error: String = ""
    }

    private val pending = ConcurrentHashMap<Long, Pending>()

    fun enabled(ctx: Context): Boolean =
        false // Bluetooth feature hata diya (rn: work nahi kar raha)

    fun hasPermission(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

    private fun adapter(ctx: Context): BluetoothAdapter? = try {
        val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE)
            as? BluetoothManager
        manager?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    } catch (e: Exception) {
        Log.w(TAG, "Bluetooth adapter read failed", e)
        null
    }

    fun bluetoothOn(ctx: Context): Boolean =
        try { adapter(ctx)?.isEnabled == true } catch (_: Exception) { false }

    /** Sunna shuru karo (ek hi baar). Permission/Bluetooth band ho
     *  to wajah lastError mein saaf English mein rehti hai. */
    fun ensureStarted(ctx: Context) {
        if (!enabled(ctx)) {
            lastError = "Bluetooth fallback is off in Settings."
            return
        }
        started.set(true)
        val appCtx = ctx.applicationContext
        registerAclReceiver(appCtx)
        if (loopRunning.compareAndSet(false, true)) {
            Thread({
                try { acceptLoop(appCtx) }
                finally { loopRunning.set(false) }
            }, "mydesk-bt-accept").apply { isDaemon = true }
                .start()
        }
    }

    fun restart(ctx: Context) {
        try { serverSocket?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        serverSocket = null; socket = null; out = null
        connected = false; deviceName = ""
        // Loop wahi purana chalega, band socket dekh kar woh
        // khud naya server socket bana lega — dusra loop nahi.
        ensureStarted(ctx)
    }

    private fun acceptLoop(ctx: Context) {
        while (true) {
            try {
                if (!enabled(ctx)) {
                    lastError = "Bluetooth fallback is off in Settings."
                    closeServer()
                    Thread.sleep(5_000)
                    continue
                }
                if (!hasPermission(ctx)) {
                    lastError = "Allow Bluetooth permission in " +
                        "MyDesk Settings > Bluetooth fallback."
                    Thread.sleep(5_000)
                    continue
                }
                val adapter = adapter(ctx)
                if (adapter == null) {
                    lastError = "This phone has no Bluetooth."
                    Thread.sleep(30_000)
                    continue
                }
                if (!adapter.isEnabled) {
                    lastError = "Bluetooth is off on the phone. " +
                        "Turn Bluetooth on to connect without Wi-Fi."
                    Thread.sleep(5_000)
                    continue
                }
                if (serverSocket == null) {
                    serverSocket = adapter
                        .listenUsingRfcommWithServiceRecord(
                            "MyDesk", SERVICE_UUID)
                    Log.i(TAG, "Bluetooth service listening (MyDesk)")
                    lastError = ""
                }
                val accepted = serverSocket!!.accept()
                handleSocket(accepted)
            } catch (e: SecurityException) {
                lastError = "Allow Bluetooth permission in " +
                    "MyDesk Settings > Bluetooth fallback."
                Log.w(TAG, "Bluetooth accept blocked: ${e.message}")
                closeServer()
                sleepQuiet(5_000)
            } catch (e: Exception) {
                if (enabled(ctx)) {
                    lastError = "Bluetooth link stopped: " +
                        (e.message ?: e.javaClass.simpleName)
                    Log.w(TAG, "Bluetooth accept loop", e)
                }
                closeServer()
                sleepQuiet(3_000)
            }
        }
    }

    private fun closeServer() {
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun sleepQuiet(ms: Long) {
        try { Thread.sleep(ms) } catch (_: Exception) {}
    }

    private fun handleSocket(accepted: BluetoothSocket) {
        // Ek hi Mac link: naya aaye to purana band.
        try { socket?.close() } catch (_: Exception) {}
        socket = accepted
        out = DataOutputStream(accepted.outputStream)
        deviceName = try {
            accepted.remoteDevice?.name ?: ""
        } catch (_: Exception) { "" }
        connected = true
        aclConnected = true
        lastError = ""
        Log.i(TAG, "Bluetooth connected: $deviceName")
        AppState.btConnected = true
        AppState.btDevice = deviceName
        AppState.notifyChanged()
        Thread({ readLoop(accepted) }, "mydesk-bt-read")
            .apply { isDaemon = true }.start()
    }

    private fun readLoop(sock: BluetoothSocket) {
        try {
            val input = DataInputStream(sock.inputStream)
            while (true) {
                val len = input.readInt()
                if (len <= 0 || len > MAX_FRAME)
                    throw Exception("Bad Bluetooth frame size $len")
                val buf = ByteArray(len)
                input.readFully(buf)
                val obj = JSONObject(String(buf, Charsets.UTF_8))
                val id = obj.optLong("id", -1)
                val p = pending[id] ?: continue
                when (obj.optString("t")) {
                    "res" -> {
                        if (obj.has("status")) {
                            val st = obj.optInt("status", -1)
                            if (st > 0 && p.status != st) {
                                p.status = st
                                try { p.onStatus(st) } catch (_: Exception) {}
                            }
                        }
                        val body = obj.optString("body")
                        if (body.isNotEmpty()) {
                            p.onChunk(Base64.decode(body, Base64.DEFAULT))
                        }
                    }
                    "res-end" -> {
                        if (obj.has("status"))
                            p.status = obj.optInt("status", p.status)
                        pending.remove(id)
                        p.latch.countDown()
                    }
                    "res-error" -> {
                        p.error = obj.optString("error")
                            .ifBlank { "Bluetooth link error on the Mac." }
                        pending.remove(id)
                        p.latch.countDown()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bluetooth read loop ended: ${e.message}")
        } finally {
            if (socket === sock) {
                socket = null; out = null
                connected = false; deviceName = ""
                AppState.btConnected = false
                AppState.btDevice = ""
                AppState.notifyChanged()
            }
            try { sock.close() } catch (_: Exception) {}
            // Atki requests ko turant jawab do, latke na rahein.
            for ((id, p) in pending) {
                p.error = "Bluetooth connection to the Mac was lost. " +
                    "Keep both devices close with Bluetooth on."
                pending.remove(id)
                p.latch.countDown()
            }
        }
    }

    private fun writeFrame(obj: JSONObject) {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        synchronized(writeLock) {
            val stream = out
                ?: throw Exception(
                    "Bluetooth is not connected to the Mac yet. " +
                    "Keep Bluetooth on on both devices and pair " +
                    "them once in Bluetooth settings.")
            stream.writeInt(bytes.size)
            stream.write(bytes)
            stream.flush()
        }
    }

    class BtResponse(val status: Int, val body: ByteArray)

    /**
     * Ek request Bluetooth par bhejo. [bodyProducer] body chunks
     * deta hai (file upload streaming ke liye), [onChunk] jawab ke
     * chunks leta hai (file download ke liye). Jawab ka status
     * return hota hai; galti par Exception saaf English mein.
     */
    fun requestStreaming(
        method: String,
        path: String,
        auth: String,
        contentType: String,
        headers: Map<String, String> = emptyMap(),
        bodyProducer: ((ByteArray) -> Unit) -> Unit = {},
        onChunk: (ByteArray) -> Unit,
        onStatus: (Int) -> Unit = {},
        timeoutMs: Long = 60_000
    ): Int {
        if (!connected) throw Exception(
            "Bluetooth is not connected to the Mac yet. " +
            "Keep Bluetooth on on both devices and pair them " +
            "once in Bluetooth settings.")
        val id = nextId.getAndIncrement()
        val p = Pending(onChunk, onStatus)
        pending[id] = p
        try {
            val head = JSONObject()
                .put("t", "req").put("id", id)
                .put("method", method).put("path", path)
                .put("auth", auth).put("ctype", contentType)
                .put("headers", JSONObject(headers))
                .put("more", true)
            writeFrame(head)
            bodyProducer { chunk ->
                var off = 0
                while (off < chunk.size) {
                    val n = minOf(CHUNK, chunk.size - off)
                    writeFrame(JSONObject()
                        .put("t", "req").put("id", id)
                        .put("body", Base64.encodeToString(
                            chunk, off, n, Base64.NO_WRAP))
                        .put("more", true))
                    off += n
                }
            }
            writeFrame(JSONObject().put("t", "req-end").put("id", id))
        } catch (e: Exception) {
            pending.remove(id)
            throw e
        }
        val done = p.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) {
            pending.remove(id)
            throw Exception(
                "The Mac did not answer over Bluetooth in time. " +
                "Bluetooth is slow — keep both devices close.")
        }
        if (p.error.isNotBlank()) throw Exception(p.error)
        return if (p.status > 0) p.status else 200
    }

    /** Chhoti request ka poora jawab ek saath. */
    fun request(
        method: String,
        path: String,
        auth: String,
        contentType: String,
        body: ByteArray?,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 60_000
    ): BtResponse {
        val collected = ByteArrayOutputStream()
        val status = requestStreaming(
            method, path, auth, contentType, headers,
            bodyProducer = { send ->
                if (body != null && body.isNotEmpty()) send(body)
            },
            onChunk = { chunk ->
                synchronized(collected) { collected.write(chunk) }
                if (collected.size() > 32 * 1024 * 1024)
                    throw Exception("Answer from the Mac is too " +
                        "large for Bluetooth. Connect Wi-Fi for " +
                        "this.")
            },
            timeoutMs = timeoutMs)
        return BtResponse(status, collected.toByteArray())
    }

    /** File upload jaisi lambi body InputStream se, progress ke saath. */
    fun requestWithStream(
        method: String,
        path: String,
        auth: String,
        contentType: String,
        input: InputStream,
        onSent: (Long) -> Unit = {},
        timeoutMs: Long = 30 * 60_000
    ): BtResponse {
        val collected = ByteArrayOutputStream()
        var sent = 0L
        val status = requestStreaming(
            method, path, auth, contentType,
            bodyProducer = { send ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    send(buf.copyOf(n))
                    sent += n
                    onSent(sent)
                }
            },
            onChunk = { chunk ->
                synchronized(collected) { collected.write(chunk) }
            },
            timeoutMs = timeoutMs)
        return BtResponse(status, collected.toByteArray())
    }
}
