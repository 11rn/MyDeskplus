package com.rn.twindesk

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Ek-tap screenshot phone se connected Mac/PC par
 * (v1.0.9). Android ka niyam: screenshot ke liye
 * MediaProjection permission har baar system dialog
 * se leni padti hai — bina Allow dabaye screenshot
 * nahi ban sakta, aur kuch app (banking/DRM) apni
 * screen kaala dikha sakte hain. Permission milne par
 * 3 second ka waqt milta hai taaki user jis screen ka
 * screenshot chaahe wahan ja sake, phir ek frame
 * pakad kar PNG connected device ko bheja jaata hai
 * (Mac: encrypted upload + file_ready, PC:
 * /api/save-to-pc). Progress/success/failure
 * [ScreenshotSend.status] mein dikhta hai.
 */
object ScreenshotSend {
    @Volatile var status: String = ""
        private set
    @Volatile var progress: Int = -1
        private set
    @Volatile var busy: Boolean = false
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun set(text: String, pct: Int = -1, isBusy: Boolean = true) {
        status = text
        progress = pct
        busy = isBusy
        listeners.forEach { try { it() } catch (_: Exception) {} }
        AppState.setLiveStatus(text, hold = isBusy)
        AppState.notifyChanged()
    }

    fun done(text: String) = set(text, 100, false)
    fun failed(text: String) = set(text, -1, false)
}

class ScreenshotService : Service() {

    companion object {
        private const val TAG = "MyDeskScreenshot"
        private const val CHANNEL_ID = "mydesk_screenshot"
        private const val NOTIFICATION_ID = 1010
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    @Volatile private var captured = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?, flags: Int, startId: Int
    ): Int {
        val dest = intent?.getStringExtra("dest") ?: "mac"
        val resultCode = intent?.getIntExtra(
            "resultCode", Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra("data")
        if (resultCode != Activity.RESULT_OK || data == null) {
            ScreenshotSend.failed(
                "Screen capture permission was not allowed, " +
                    "so no screenshot was taken. Tap again " +
                    "and tap Allow / Start now.")
            stopSelf()
            return START_NOT_STICKY
        }
        if (!UniversalSearch.isConnected(dest) || dest == "phone") {
            ScreenshotSend.failed(
                "${UniversalSearch.deviceLabel(dest)} is not " +
                    "connected. Connect it first, then take " +
                    "the screenshot.")
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        ScreenshotSend.set(
            "Screenshot in 3 seconds — open the screen " +
                "you want to capture…", 0)
        thread(name = "mydesk-screenshot") {
            try {
                Thread.sleep(3_000L)
                captureAndSend(dest, resultCode, data)
            } catch (e: Exception) {
                Log.e(TAG, "Screenshot failed", e)
                ScreenshotSend.failed(
                    "Screenshot failed: " +
                        (e.message ?: "unknown error"))
            } finally {
                cleanup()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(
                NotificationManager::class.java)
            if (manager != null &&
                manager.getNotificationChannel(CHANNEL_ID) == null
            ) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "MyDesk screenshot",
                        NotificationManager.IMPORTANCE_LOW)
                        .apply {
                            description =
                                "Taking a screenshot to send " +
                                    "to your Mac/PC"
                        })
            }
        }
        val builder = if (Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.O
        ) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        val notification = builder
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("MyDesk Plus screenshot")
            .setContentText("Taking screenshot…")
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Screenshot foreground failed", e)
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) {}
        }
    }

    private fun captureAndSend(
        dest: String, resultCode: Int, data: Intent
    ) {
        val manager = getSystemService(
            Context.MEDIA_PROJECTION_SERVICE)
            as MediaProjectionManager
        val proj = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException(
                "Screen capture could not start. " +
                    "Tap again and allow the permission.")
        projection = proj
        proj.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped")
                }
            }, Handler(mainLooper))

        val wm = getSystemService(Context.WINDOW_SERVICE)
            as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        if (width <= 0 || height <= 0)
            throw IllegalStateException(
                "Screen size could not be read.")

        val bg = HandlerThread("mydesk-screenshot-cap")
            .apply { start() }
        thread = bg
        val handler = Handler(bg.looper)
        val imgReader = ImageReader.newInstance(
            width, height, PixelFormat.RGBA_8888, 2)
        reader = imgReader
        val lock = Object()
        var bitmap: Bitmap? = null
        imgReader.setOnImageAvailableListener({ r ->
            if (captured) return@setOnImageAvailableListener
            val image = try {
                r.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val bmp = Bitmap.createBitmap(
                    width + rowPadding / pixelStride, height,
                    Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(buffer)
                bitmap = if (rowPadding == 0) bmp
                else Bitmap.createBitmap(bmp, 0, 0, width, height)
                captured = true
                synchronized(lock) { lock.notifyAll() }
            } catch (e: Exception) {
                Log.e(TAG, "Screenshot frame read failed", e)
            } finally {
                try { image.close() } catch (_: Exception) {}
            }
        }, handler)
        virtualDisplay = proj.createVirtualDisplay(
            "MyDeskScreenshot", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imgReader.surface, null, handler)
        synchronized(lock) {
            var waited = 0L
            while (!captured && waited < 5_000L) {
                lock.wait(250L)
                waited += 250L
            }
        }
        val bmp = bitmap ?: throw IllegalStateException(
            "Screenshot frame did not arrive. Some apps " +
                "block screenshots — try another screen.")
        val stamp = SimpleDateFormat(
            "yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "MyDesk-screenshot-$stamp.png"
        val file = File(cacheDir, name)
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        try { bmp.recycle() } catch (_: Exception) {}
        ScreenshotSend.set(
            "Sending screenshot to " +
                "${UniversalSearch.deviceLabel(dest)}…", 0)
        try {
            val r = if (dest == "mac") {
                val up = Hub.uploadDetailed(
                    this, name, file.length(),
                    { FileInputStream(file) }) { done, total ->
                    val pct = if (total > 0)
                        (done * 100 / total).toInt() else 0
                    ScreenshotSend.set(
                        "Sending screenshot to " +
                            "${UniversalSearch.deviceLabel(dest)}" +
                            "… $pct%", pct)
                }
                if (up is Hub.Result.Ok) {
                    Hub.sendCommandDetailed(
                        this, "desktop", "file_ready",
                        JSONObject().put("name", name))
                } else up
            } else {
                Hub.saveToPcFile(
                    this, name, file.length(),
                    { FileInputStream(file) }) { done, total ->
                    val pct = if (total > 0)
                        (done * 100 / total).toInt() else 0
                    ScreenshotSend.set(
                        "Sending screenshot to " +
                            "${UniversalSearch.deviceLabel(dest)}" +
                            "… $pct%", pct)
                }
            }
            if (r is Hub.Result.Ok) ScreenshotSend.done(
                "Screenshot saved to " +
                    "${UniversalSearch.deviceLabel(dest)} " +
                    "Downloads: $name ✓")
            else ScreenshotSend.failed(
                "Screenshot could not be sent to " +
                    "${UniversalSearch.deviceLabel(dest)}: " +
                    (r as Hub.Result.Err).message)
        } finally {
            try { file.delete() } catch (_: Exception) {}
        }
    }

    private fun cleanup() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { thread?.quitSafely() } catch (_: Exception) {}
        thread = null
        captured = false
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }
}
