package com.rn.twindesk

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Screen mirroring to the Mac. MainActivity obtains the MediaProjection
 * permission (createScreenCaptureIntent) and hands the result to
 * [start]; this service runs as a mediaProjection foreground service,
 * captures at up to 720x1280 and streams JPEG frames (base64) to the
 * desktop as `mirror_frame` commands roughly every 120 ms.
 */
class MirrorService : Service() {

    companion object {
        private const val TAG = "MyDeskMirror"
        private const val CHANNEL_ID = "mydesk_quiet"
        private const val NOTIFICATION_ID = 1002
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"
        private const val ACTION_STOP = "stop"
        private const val FRAME_INTERVAL_MS = 120L
        private const val JPEG_QUALITY = 50

        @Volatile
        private var instance: MirrorService? = null

        // Sirf instance hona kaafi nahi: service zinda ho lekin
        // streaming band ho to Mac ko "started" milta tha aur frame
        // kabhi nahi aata tha. Asli streaming hi running hai.
        fun isRunning(): Boolean =
            instance?.streaming?.get() == true

        /** Start mirroring with a fresh MediaProjection permission result. */
        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val intent = Intent(ctx, MirrorService::class.java).apply {
                action = "start"
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }

        fun stop(ctx: Context? = null) {
            // Dono raaste band: Accessibility fallback + MediaProjection.
            // Kuch chal hi nahi raha ho tab bhi Mac ko 'stopped'
            // pakka bhejo — pehle aise mein koi jawab nahi jaata tha
            // aur Mac window LIVE/stuck dikhti rehti thi.
            val session = AppState.mirrorSession
            AccessibilityMirror.stop(notifyDesktop = false)
            val running = instance
            if (running != null) {
                running.stopMirroring(notifyDesktop = true, reason = "stopped")
            } else if (ctx != null) {
                AppState.setMirror("stopped", "")
                AppState.mirrorRequestedAt = 0L
                Thread {
                    try {
                        Hub.sendCommandDetailed(ctx, "desktop",
                            "mirror_status", JSONObject()
                                .put("status", "stopped")
                                .put("state", "stopped")
                                .put("session", session)
                                .put("message", "Stopped"))
                    } catch (e: Exception) {
                        Log.w(TAG, "Mirror stopped status failed", e)
                    }
                }.start()
            }
            AppState.mirrorSession = ""
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val streaming = AtomicBoolean(false)
    private val frameInFlight = AtomicBoolean(false)
    private var lastFrameAt = 0L
    @Volatile private var lastJpeg: ByteArray? = null
    @Volatile private var lastSentAt = 0L
    @Volatile private var framesSent = 0L
    @Volatile private var frameFailures = 0
    @Volatile private var lastFailureStatusAt = 0L
    private var heartbeatHandler: Handler? = null
    private var frameWidth = 0
    private var frameHeight = 0

    private val sendExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mydesk-mirror-send").apply { isDaemon = true }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            stopMirroring(notifyDesktop = true, reason = "stopped")
        }

        // Single-app cast (Android 14): user ek hi app share
        // karta hai to captured content app window jitna hota
        // hai, poori screen jitna nahi. Pehle ye callback hi
        // nahi tha — frame purane full-screen size mein
        // letterbox hota tha aur Mac ke tap app ke andar galat
        // jagah padte the (rn: single app control sahi nahi).
        // Ab content size par capture resize hota hai aur
        // AppState mein single-app haalat rehti hai, jisse
        // LiveControlService tap ko app window par map karta hai.
        override fun onCapturedContentResize(width: Int, height: Int) {
            Log.i(TAG, "Captured content resized: ${width}x$height")
            onContentSize(width, height)
        }

        override fun onCapturedContentVisibilityChanged(
            isVisible: Boolean) {
            Log.i(TAG, "Captured content visible: $isVisible")
            if (!isVisible) {
                sendDesktopStatus("started",
                    "The shared app is not visible on the phone " +
                    "right now. Open it on the phone to see and " +
                    "control it here.")
            }
        }
    }

    @Volatile private var contentW = 0
    @Volatile private var contentH = 0

    private fun onContentSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        contentW = width; contentH = height
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels.coerceAtLeast(1)
        val screenH = metrics.heightPixels.coerceAtLeast(1)
        // Content poori screen se chhota = single-app cast.
        AppState.mirrorContentW = width
        AppState.mirrorContentH = height
        AppState.mirrorSingleApp =
            width < screenW * 0.98 || height < screenH * 0.98
        if (!streaming.get()) return
        // Capture ko content ke aspect par resize karo taaki
        // frame mein kaale kinare (letterbox) na aayein aur
        // Mac ka click seedha app par pade.
        val scale = minOf(540f / width, 1080f / height, 1f)
        var newW = (width * scale).toInt().coerceAtLeast(2)
        var newH = (height * scale).toInt().coerceAtLeast(2)
        if (newW % 2 == 1) newW--
        if (newH % 2 == 1) newH--
        if (newW == frameWidth && newH == frameHeight) return
        val handler = captureHandler ?: return
        handler.post {
            try {
                val reader = ImageReader.newInstance(
                    newW, newH, PixelFormat.RGBA_8888, 2)
                reader.setOnImageAvailableListener(
                    imageListener, handler)
                frameWidth = newW; frameHeight = newH
                virtualDisplay?.resize(newW, newH,
                    metrics.densityDpi)
                virtualDisplay?.setSurface(reader.surface)
                imageReader?.close()
                imageReader = reader
                lastJpeg = null
                Log.i(TAG, "Capture resized to ${newW}x$newH " +
                    "(singleApp=${AppState.mirrorSingleApp})")
            } catch (e: Exception) {
                Log.e(TAG, "Capture resize failed", e)
            }
        }
    }

    private val imageListener =
        ImageReader.OnImageAvailableListener { r ->
            val now = System.currentTimeMillis()
            if (now - lastFrameAt < FRAME_INTERVAL_MS) {
                r.acquireLatestImage()?.close()
                return@OnImageAvailableListener
            }
            val image = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                Log.e(TAG, "Acquiring mirror frame failed", e)
                null
            } ?: return@OnImageAvailableListener
            lastFrameAt = now
            try {
                val jpeg = imageToJpeg(image)
                if (jpeg != null) sendFrame(jpeg)
            } catch (e: Exception) {
                Log.e(TAG, "Encoding mirror frame failed", e)
            } finally {
                image.close()
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMirroring(notifyDesktop = true, reason = "stopped")
            return START_NOT_STICKY
        }
        // Foreground first: Android 14+ requires the mediaProjection
        // foreground service to be running before getMediaProjection().
        startInForeground()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultData == null) {
            fail("Screen mirror permission data was missing. Start mirroring again from the phone.")
            return START_NOT_STICKY
        }
        if (streaming.get()) {
            Log.i(TAG, "Mirror already running; ignoring duplicate start")
            return START_STICKY
        }
        try {
            val manager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("MediaProjection was null")
            projection = proj
            proj.registerCallback(projectionCallback, Handler(mainLooper))
            startCapture(proj)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start screen mirror", e)
            fail("Screen mirroring could not start: ${e.message ?: "permission denied"}")
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun startCapture(proj: MediaProjection) {
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels.coerceAtLeast(1)
        val screenH = metrics.heightPixels.coerceAtLeast(1)
        // Fit inside 540x1080: smaller frames = live preview stays
        // smooth on Wi-Fi instead of queueing/dropping big JPEGs.
        val scale = minOf(540f / screenW, 1080f / screenH, 1f)
        frameWidth = (screenW * scale).toInt().coerceAtLeast(2)
        frameHeight = (screenH * scale).toInt().coerceAtLeast(2)
        if (frameWidth % 2 == 1) frameWidth--
        if (frameHeight % 2 == 1) frameHeight--

        captureThread = HandlerThread("mydesk-mirror-capture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)

        contentW = 0; contentH = 0
        AppState.mirrorContentW = 0
        AppState.mirrorContentH = 0
        AppState.mirrorSingleApp = false
        val reader = ImageReader.newInstance(
            frameWidth, frameHeight, PixelFormat.RGBA_8888, 2
        )
        imageReader = reader
        reader.setOnImageAvailableListener(imageListener, captureHandler)

        virtualDisplay = proj.createVirtualDisplay(
            "MyDeskMirror",
            frameWidth,
            frameHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        ) ?: throw IllegalStateException("VirtualDisplay could not be created")

        framesSent = 0
        frameFailures = 0
        streaming.set(true)
        AccessibilityMirror.stop(notifyDesktop = false, reason = "started")
        AppState.setMirror("started", "mediaprojection")
        startHeartbeat()
        AppState.setLiveStatus("Screen mirroring to MacBook")
        AppState.notifyChanged()
        sendDesktopStatus("started", null)
        Log.i(TAG, "Mirror streaming ${frameWidth}x$frameHeight")
    }

    private fun imageToJpeg(image: Image): ByteArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * frameWidth
        val bitmapWidth = frameWidth + rowPadding / pixelStride
        val bitmap = Bitmap.createBitmap(bitmapWidth, frameHeight, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(buffer)
            val cropped = if (bitmapWidth == frameWidth) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, 0, frameWidth, frameHeight)
            }
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (cropped !== bitmap) cropped.recycle()
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    // Static screen par VirtualDisplay naye frames nahi deta. Agar
    // pehla frame network par drop ho gaya to Mac preview hamesha
    // blank rehta tha. Heartbeat last frame dobara bhejta hai jab
    // 900 ms se koi frame Mac tak nahi gaya.
    private fun startHeartbeat() {
        val handler = Handler(mainLooper)
        heartbeatHandler = handler
        val tick = object : Runnable {
            override fun run() {
                if (!streaming.get()) return
                val jpeg = lastJpeg
                if (jpeg != null &&
                    System.currentTimeMillis() - lastSentAt > 900L) {
                    sendFrame(jpeg, force = true)
                }
                handler.postDelayed(this, 700L)
            }
        }
        handler.postDelayed(tick, 700L)
    }

    private fun sendFrame(jpeg: ByteArray, force: Boolean = false) {
        lastJpeg = jpeg
        // If the network is slower than the frame rate, drop frames
        // instead of queueing stale ones (heartbeat retries latest).
        if (!force && !frameInFlight.compareAndSet(false, true)) return
        if (force && !frameInFlight.compareAndSet(false, true)) return
        val width = frameWidth
        val height = frameHeight
        val at = System.currentTimeMillis()
        sendExecutor.execute {
            // Stop ke baad queue mein pada frame Mac na jaye.
            if (!streaming.get()) { frameInFlight.set(false); return@execute }
            try {
                val payload = JSONObject()
                    .put("image", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                    .put("width", width)
                    .put("height", height)
                    .put("at", at)
                    .put("session", AppState.mirrorSession)
                    .put("mode", "mediaprojection")
                    .put("singleApp", AppState.mirrorSingleApp)
                    .put("contentWidth", AppState.mirrorContentW)
                    .put("contentHeight", AppState.mirrorContentH)
                // Short timeout: ek atka frame 10 s tak baaki frames
                // na roke; drop karke heartbeat taaza frame bhejega.
                val result = Hub.sendCommandDetailed(
                    this, "desktop", "mirror_frame", payload,
                    connectTimeoutMs = 2500, readTimeoutMs = 3000)
                if (result is Hub.Result.Err) {
                    Log.w(TAG, "Mirror frame not delivered: ${result.message}")
                    frameFailures++
                    // Frame Mac tak nahi pahunch raha to Mac window
                    // mein wajah dikhe, blank preview nahi.
                    val nowMs = System.currentTimeMillis()
                    if (frameFailures >= 5 &&
                        nowMs - lastFailureStatusAt > 10000L) {
                        lastFailureStatusAt = nowMs
                        sendDesktopStatus("error",
                            "Preview frames from the phone are not reaching " +
                            "the Mac: ${result.message}. Keep the phone " +
                            "and MacBook on the same Wi-Fi.")
                    }
                } else {
                    lastSentAt = System.currentTimeMillis()
                    frameFailures = 0
                    framesSent++
                    if (framesSent == 1L) {
                        Log.i(TAG, "First mirror frame delivered to Mac")
                        sendDesktopStatus("started",
                            "Preview frame received by the Mac")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Sending mirror frame failed", e)
            } finally {
                frameInFlight.set(false)
            }
        }
    }

    private fun sendDesktopStatus(status: String, message: String?) {
        val session = AppState.mirrorSession
        sendExecutor.execute {
            try {
                // Dono naam bhejo: server pehle sirf "state" padhta
                // tha, phone "status" bhejta tha — started bhi error
                // ban jata tha.
                val payload = JSONObject()
                    .put("status", status).put("state", status)
                    .put("session", session)
                    .put("mode", "mediaprojection")
                if (!message.isNullOrBlank()) payload.put("message", message)
                Hub.sendCommandDetailed(this, "desktop", "mirror_status", payload)
            } catch (e: Exception) {
                Log.e(TAG, "Sending mirror status failed", e)
            }
        }
    }

    private fun fail(message: String) {
        AppState.setLiveStatus(message)
        AppState.notifyChanged()
        sendDesktopStatus("error", message)
        stopMirroring(notifyDesktop = false, reason = "error")
    }

    @Synchronized
    private fun stopMirroring(notifyDesktop: Boolean, reason: String) {
        val wasStreaming = streaming.getAndSet(false)
        heartbeatHandler?.removeCallbacksAndMessages(null)
        heartbeatHandler = null
        lastJpeg = null
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Releasing virtual display failed", e)
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Closing image reader failed", e)
        }
        imageReader = null
        try {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Stopping projection failed", e)
        }
        projection = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        AppState.setMirror(reason, "")
        AppState.mirrorSingleApp = false
        AppState.mirrorContentW = 0
        AppState.mirrorContentH = 0
        if (reason == "stopped") AppState.mirrorRequestedAt = 0L
        if (notifyDesktop) {
            sendDesktopStatus(reason, null)
        }
        if (wasStreaming) {
            AppState.setLiveStatus("Screen mirroring stopped")
            AppState.notifyChanged()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        // Release capture resources without trying to notify the desktop
        // from a dying service; stopMirroring already handled the normal path.
        streaming.set(false)
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        captureThread?.quitSafely()
        sendExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "MyDesk background",
                    // MIN: no status-bar icon while mirroring (rn);
                    // Stop action stays in the shade notification.
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = "MyDesk connection (no status bar icon)"
                    setShowBadge(false)
                }
            )
        }
    }

    private fun startInForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.apply {
            setPriority(Notification.PRIORITY_MIN)
            setShowWhen(false)
            setContentTitle("MyDesk screen mirroring")
            setContentText("Your phone screen is being mirrored to the MacBook")
            setSmallIcon(android.R.drawable.ic_menu_share)
            setContentIntent(openIntent)
            setOngoing(true)
            addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_media_pause,
                    "Stop mirroring",
                    stopIntent
                ).build()
            )
        }.build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Starting mirror foreground service failed", e)
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
