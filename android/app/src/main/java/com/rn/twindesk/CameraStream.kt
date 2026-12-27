package com.rn.twindesk

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.OutputStream
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phone camera as a webcam for the connected Mac/PC
 * (v1.0.9). Camera2 (framework API — no CameraX
 * dependency added) feeds JPEG frames to an MJPEG
 * endpoint served by SyncService on the phone's
 * existing hub port:
 *
 *   GET http://<phone-ip>:8765/camera.mjpeg?token=<t>
 *
 * The desktop opens that URL inside MyDesk Plus.
 * This does NOT create a system virtual camera:
 * Zoom/Meet/OBS etc. will not see the phone as a
 * camera — the stream only shows inside the MyDesk
 * app on the Mac/PC. Android does not let a normal
 * app register a system-wide virtual camera.
 *
 * Access: the per-session token (sent to the desktop
 * over the encrypted command channel) or a request
 * from the paired Mac/PC address itself. Other
 * devices on the Wi-Fi get 403.
 */
object CameraStream {

    private const val TAG = "MyDeskCamera"
    const val PATH = "/camera.mjpeg"
    const val PORT = 8765

    @Volatile var isRunning: Boolean = false
        private set
    @Volatile var token: String = ""
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var facingFront: Boolean = false
        private set
    @Volatile var frameWidth: Int = 0
        private set
    @Volatile var frameHeight: Int = 0
        private set

    private val lock = Object()
    private var latestJpeg: ByteArray? = null
    private var frameSeq: Long = 0L
    private val clients = AtomicInteger(0)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var appCtx: Context? = null

    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    /** Phone ka Wi-Fi IPv4, desktop URL ke liye. */
    fun phoneIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val host = addr.hostAddress ?: continue
                    if (addr.isLoopbackAddress) continue
                    if (host.contains(':')) continue // IPv4 only
                    if (addr.isSiteLocalAddress) return host
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "phoneIp failed", e)
        }
        return ""
    }

    fun streamUrl(): String {
        val ip = phoneIp()
        if (ip.isBlank() || token.isBlank()) return ""
        return "http://$ip:$PORT$PATH?token=$token"
    }

    /**
     * Camera on karo. [preview] phone screen par
     * preview ke liye (null ho to bina preview).
     * Result callback main thread par nahi — caller
     * apne UI thread par le jaye.
     */
    @Synchronized
    fun start(
        ctx: Context,
        front: Boolean,
        preview: Surface?,
        onResult: (Boolean, String) -> Unit
    ) = startInternal(ctx, front, preview, "", onResult)

    /** Preview surface aaya/gaya: stream dobara chalao
     *  par wahi token rakho, taaki desktop ka khula
     *  MJPEG URL na toote. */
    @Synchronized
    fun restart(
        ctx: Context,
        front: Boolean,
        preview: Surface?,
        onResult: (Boolean, String) -> Unit
    ) {
        val keepToken = token
        stopInternal("")
        startInternal(ctx, front, preview, keepToken, onResult)
    }

    @Synchronized
    private fun startInternal(
        ctx: Context,
        front: Boolean,
        preview: Surface?,
        reuseToken: String,
        onResult: (Boolean, String) -> Unit
    ) {
        if (isRunning) {
            onResult(true, "Phone camera is already on")
            return
        }
        if (!hasPermission(ctx)) {
            onResult(false,
                "Camera permission is not allowed. " +
                    "Allow Camera for MyDesk Plus first.")
            return
        }
        appCtx = ctx.applicationContext
        facingFront = front
        previewSurface = preview
        lastError = ""
        if (reuseToken.isNotBlank()) {
            token = reuseToken
        } else {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            token = bytes.joinToString("") { "%02x".format(it) }
        }
        synchronized(lock) {
            latestJpeg = null
            frameSeq = 0L
        }
        val manager = ctx.getSystemService(
            Context.CAMERA_SERVICE) as? CameraManager
        if (manager == null) {
            onResult(false, "This phone has no camera service.")
            return
        }
        val cameraId = try {
            pickCamera(manager, front)
        } catch (e: Exception) {
            null
        }
        if (cameraId == null) {
            onResult(false,
                if (front) "Front camera was not found on this phone."
                else "Back camera was not found on this phone.")
            return
        }
        val size = try {
            pickJpegSize(manager, cameraId)
        } catch (e: Exception) {
            Size(1280, 720)
        }
        frameWidth = size.width
        frameHeight = size.height
        val bg = HandlerThread("mydesk-camera").apply { start() }
        thread = bg
        val h = Handler(bg.looper)
        handler = h
        val imgReader = ImageReader.newInstance(
            size.width, size.height, ImageFormat.JPEG, 3)
        reader = imgReader
        imgReader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val buffer = image.planes[0].buffer
                val data = ByteArray(buffer.remaining())
                buffer.get(data)
                synchronized(lock) {
                    latestJpeg = data
                    frameSeq++
                    lock.notifyAll()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Camera frame read failed", e)
            } finally {
                try { image.close() } catch (_: Exception) {}
            }
        }, h)
        try {
            @Suppress("MissingPermission")
            manager.openCamera(cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(cam: CameraDevice) {
                        device = cam
                        createSession(cam, imgReader, onResult)
                    }

                    override fun onDisconnected(cam: CameraDevice) {
                        Log.w(TAG, "Camera disconnected")
                        stopInternal("Camera disconnected")
                    }

                    override fun onError(cam: CameraDevice, error: Int) {
                        val msg = "Camera could not open (error $error). " +
                            "Close other camera apps and try again."
                        lastError = msg
                        stopInternal(msg)
                        onResult(false, msg)
                    }
                }, h)
        } catch (e: Exception) {
            val msg = "Camera could not open: " +
                (e.message ?: "unknown error")
            lastError = msg
            stopInternal(msg)
            onResult(false, msg)
        }
    }

    private fun createSession(
        cam: CameraDevice,
        imgReader: ImageReader,
        onResult: (Boolean, String) -> Unit
    ) {
        val targets = mutableListOf(imgReader.surface)
        previewSurface?.let { if (it.isValid) targets.add(it) }
        try {
            @Suppress("DEPRECATION")
            cam.createCaptureSession(targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(
                        s: CameraCaptureSession
                    ) {
                        session = s
                        try {
                            val req = cam.createCaptureRequest(
                                CameraDevice.TEMPLATE_PREVIEW)
                            req.addTarget(imgReader.surface)
                            previewSurface?.let {
                                if (it.isValid) req.addTarget(it)
                            }
                            req.set(
                                CaptureRequest.JPEG_QUALITY,
                                80.toByte())
                            // Desktop par seedhi tasveer:
                            // sensor orientation ke hisaab
                            // se JPEG ghumao.
                            req.set(
                                CaptureRequest.JPEG_ORIENTATION,
                                jpegOrientation())
                            req.set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest
                                    .CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            s.setRepeatingRequest(
                                req.build(), null, handler)
                            isRunning = true
                            AppState.setLiveStatus(
                                "Phone camera is on — " +
                                    "streaming to MyDesk")
                            AppState.notifyChanged()
                            onResult(true,
                                "Phone camera is on")
                        } catch (e: Exception) {
                            val msg = "Camera stream could " +
                                "not start: " +
                                (e.message ?: "unknown error")
                            lastError = msg
                            stopInternal(msg)
                            onResult(false, msg)
                        }
                    }

                    override fun onConfigureFailed(
                        s: CameraCaptureSession
                    ) {
                        val msg = "Camera stream could not " +
                            "start on this phone."
                        lastError = msg
                        stopInternal(msg)
                        onResult(false, msg)
                    }
                }, handler)
        } catch (e: Exception) {
            val msg = "Camera stream could not start: " +
                (e.message ?: "unknown error")
            lastError = msg
            stopInternal(msg)
            onResult(false, msg)
        }
    }

    private fun jpegOrientation(): Int {
        // Phone aam taur par portrait pakda jata hai;
        // back camera sensor 90°, front 270° hota hai.
        // Asal sensor orientation characteristics se
        // milti hai, par yahan seedha hisaab kaafi hai:
        // galat ho to desktop par tasveer ghumi dikhegi,
        // stream phir bhi chalega.
        return if (facingFront) 270 else 90
    }

    private fun pickCamera(
        manager: CameraManager, front: Boolean
    ): String? {
        val want = if (front)
            CameraCharacteristics.LENS_FACING_FRONT
        else CameraCharacteristics.LENS_FACING_BACK
        var fallback: String? = null
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            val facing = chars.get(
                CameraCharacteristics.LENS_FACING)
            if (fallback == null) fallback = id
            if (facing == want) return id
        }
        return fallback
    }

    private fun pickJpegSize(
        manager: CameraManager, cameraId: String
    ): Size {
        val chars = manager.getCameraCharacteristics(cameraId)
        val map = chars.get(
            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.JPEG)
            ?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        // 1280x720 ke sabse paas, usse bada nahi to
        // sabse chhota bada wala — Wi-Fi par halka rahe.
        val target = 1280 * 720
        return sizes
            .filter { it.width <= 1920 && it.height <= 1080 }
            .minByOrNull {
                kotlin.math.abs(it.width * it.height - target)
            } ?: sizes.minByOrNull { it.width * it.height }
            ?: Size(1280, 720)
    }

    @Synchronized
    fun stop() {
        stopInternal("")
    }

    private fun stopInternal(reason: String) {
        val wasRunning = isRunning
        isRunning = false
        token = ""
        synchronized(lock) {
            latestJpeg = null
            lock.notifyAll()
        }
        try { session?.stopRepeating() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        previewSurface = null
        try { thread?.quitSafely() } catch (_: Exception) {}
        thread = null
        handler = null
        if (wasRunning) {
            AppState.setLiveStatus(
                if (reason.isBlank())
                    "Phone camera is off"
                else reason)
            AppState.notifyChanged()
        }
    }

    fun clientCount(): Int = clients.get()

    /**
     * MJPEG stream ek socket par likho. Caller
     * (SyncService HTTP server) token/IP jaanch ke
     * baad bulata hai. Desktop band kare ya camera
     * band ho to wapas laut aata hai.
     */
    fun serveMjpeg(out: OutputStream) {
        if (clients.incrementAndGet() > 3) {
            clients.decrementAndGet()
            val body = "Too many camera viewers"
            out.write(
                ("HTTP/1.1 503 Service Unavailable\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: ${body.length}\r\n" +
                    "Connection: close\r\n\r\n" + body)
                    .toByteArray(Charsets.UTF_8))
            out.flush()
            return
        }
        try {
            val boundary = "mydeskframe"
            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; " +
                    "boundary=$boundary\r\n" +
                    "Cache-Control: no-cache, no-store\r\n" +
                    "Pragma: no-cache\r\n" +
                    "Connection: close\r\n\r\n")
                    .toByteArray(Charsets.UTF_8))
            out.flush()
            var sentSeq = -1L
            while (isRunning) {
                val frame: ByteArray?
                synchronized(lock) {
                    var waited = 0L
                    while (isRunning &&
                        (latestJpeg == null ||
                            frameSeq == sentSeq) &&
                        waited < 5_000L
                    ) {
                        lock.wait(500L)
                        waited += 500L
                    }
                    frame = latestJpeg
                    sentSeq = frameSeq
                }
                if (!isRunning) break
                if (frame == null) continue
                out.write(
                    ("--$boundary\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${frame.size}\r\n" +
                        "\r\n").toByteArray(Charsets.UTF_8))
                out.write(frame)
                out.write("\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } finally {
            clients.decrementAndGet()
        }
    }
}
