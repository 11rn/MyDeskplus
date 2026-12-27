package com.rn.twindesk

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Restarts sync after reboot / app update when the phone is already paired.
 * Without a saved pairing there is nothing to sync, so we stay off.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        if (!Hub.hasValidPin(context)) {
            Log.i(TAG, "Boot/update received but phone is not paired; sync not started")
            return
        }
        try {
            SyncService.start(context)
            Log.i(TAG, "Sync service started after $action")
        } catch (e: Exception) {
            // Android may refuse a foreground-service start from the
            // background on some versions; the user can open the app.
            Log.e(TAG, "Could not start sync service after $action", e)
        }
    }

    companion object {
        private const val TAG = "MyDeskBoot"
    }
}

/**
 * Quick Settings tile: one tap sends the phone clipboard to the MacBook.
 * Manual only — clipboard is never sent automatically.
 */
class ClipTileService : TileService() {

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mydesk-clip-tile").apply { isDaemon = true }
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { sendClipboard() }
        } else {
            sendClipboard()
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.label = "Clipboard to Mac"
        tile.state = if (Hub.hasValidPin(this)) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (Hub.hasValidPin(this)) "One click send" else "Not paired"
        }
        tile.updateTile()
    }

    private fun sendClipboard() {
        if (!Hub.hasValidPin(this)) {
            toast("Phone is not paired with a Mac yet. Open MyDesk and connect first.")
            updateTile()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) {
            // Android restricts background clipboard reads; say so plainly
            // instead of pretending something was sent.
            toast("Clipboard is empty or could not be read. Copy something and try again.")
            return
        }
        val appContext = applicationContext
        executor.execute {
            val result = try {
                Hub.sendClipDetailed(appContext, text)
            } catch (e: Exception) {
                Log.e(TAG, "Sending clipboard from tile failed", e)
                null
            }
            if (result is Hub.Result.Ok) {
                try {
                    Hub.sendCommandDetailed(
                        appContext,
                        "desktop",
                        "clipboard_history_item",
                        JSONObject().put("text", text)
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Sending clipboard history item failed", e)
                }
                AppState.addClipboardHistory(appContext, text)
                AppState.setLiveStatus("Clipboard sent to MacBook")
                toast("Clipboard sent to MacBook")
            } else {
                val message = (result as? Hub.Result.Err)?.message?.takeIf { it.isNotBlank() }
                    ?: "Could not reach the Mac. Check both devices are on the same Wi-Fi."
                AppState.setLiveStatus("Clipboard not sent: $message")
                toast("Clipboard not sent: $message")
            }
            AppState.notifyChanged()
        }
    }

    private fun toast(message: String) {
        // Tile callbacks run on the main thread, but sendClipboard's network
        // result arrives on the executor thread.
        android.os.Handler(mainLooper).post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val TAG = "MyDeskClipTile"
    }
}

/**
 * Notification "Send clipboard to Mac" (rn): click turant send,
 * app open nahi. Android background service ko clipboard padhne
 * nahi deta, isliye ye adrishya (NoDisplay) activity ek pal
 * focus lekar clipboard padhti hai, SyncService ko bhejkar
 * turant finish ho jaati hai — screen par app nahi dikhta.
 */
class ClipboardSendActivity : Activity() {
    private var done = false
    private var tries = 0
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setWindowAnimations(0)
        // Focus aaye ya na aaye, baar-baar padhkar dekho —
        // ek hi koshish par khaali milta tha aur clipboard
        // Mac jaata hi nahi tha (rn repeat).
        android.os.Handler(mainLooper).postDelayed(
            { trySend() }, 150)
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) trySend()
    }
    private fun trySend() {
        if (done) return
        val text = try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
                ?.trim().orEmpty()
        } catch (_: Exception) { "" }
        if (text.isEmpty() && ++tries < 8) {
            android.os.Handler(mainLooper).postDelayed(
                { trySend() }, 200)
            return
        }
        done = true
        try {
            startService(Intent(this, SyncService::class.java)
                .setAction("send_clipboard_text")
                .putExtra("text", text))
        } catch (e: Exception) {
            Log.e("MyDeskClipSend", "Send failed", e)
            Toast.makeText(this,
                "Clipboard not sent. Copy something and " +
                    "tap Send clipboard to Mac again.",
                Toast.LENGTH_LONG).show()
        }
        // Task hi hata do taaki MyDesk ka purana task
        // saamne na aaye — peeche wali app/home hi rahe.
        finishAndRemoveTask()
        overridePendingTransition(0, 0)
    }
}

/**
 * Shelf plus picker (rn): overlay shelf activity ke bina
 * rehti hai, isliye plus dabane par ye chhoti activity
 * seedha file picker kholti hai (koi option menu nahi),
 * chuni file Shelf mein jodkar shelf refresh karke band.
 */
class DropPickerActivity : Activity() {
    private var launched = false
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setWindowAnimations(0)
        if (!AppState.shelfEnabled(this)) {
            Toast.makeText(this,
                "Shelf is off. Turn it on in Settings.",
                Toast.LENGTH_LONG).show()
            finish(); return
        }
        if (!launched) {
            launched = true
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addFlags(
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }, 66)
            } catch (e: Exception) {
                Toast.makeText(this,
                    "File picker could not open: ${e.message}",
                    Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }
    @Deprecated("picker result")
    override fun onActivityResult(
        req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 66 && data != null) {
            val uris = mutableListOf<android.net.Uri>()
            data.clipData?.let { cd ->
                for (i in 0 until cd.itemCount)
                    cd.getItemAt(i).uri?.let { uris.add(it) }
            }
            if (uris.isEmpty()) data.data?.let { uris.add(it) }
            if (uris.isNotEmpty()) {
                try {
                    val arr = org.json.JSONArray(
                        Hub.prefs(this).getString("drop_items", "[]"))
                    val existing = mutableSetOf<String>()
                    for (i in 0 until arr.length())
                        existing.add(arr.optJSONObject(i)
                            ?.optString("uri") ?: "")
                    var added = 0
                    // Nayi file sabse upar (rn: plus file
                    // show nahi hoti thi, neeche judti thi).
                    val fresh = mutableListOf<org.json.JSONObject>()
                    for (u in uris) {
                        try {
                            contentResolver
                                .takePersistableUriPermission(u,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } catch (_: Exception) {}
                        // Pehle se Shelf mein ho tab bhi
                        // sabse upar lao (rn: plus file
                        // add/show nahi hoti thi).
                        if (true) {
                            fresh.add(org.json.JSONObject()
                                .put("uri", u.toString())
                                .put("text", "")
                                .put("at", System.currentTimeMillis()))
                            added++
                        }
                    }
                    val merged = org.json.JSONArray()
                    val freshUris = fresh.map {
                        it.optString("uri") }.toSet()
                    fresh.forEach { merged.put(it) }
                    for (i in 0 until arr.length()) {
                        val old = arr.optJSONObject(i)
                        if (old == null ||
                            old.optString("uri") !in freshUris)
                            merged.put(arr.get(i))
                    }
                    Hub.prefs(this).edit()
                        .putString("drop_items", merged.toString())
                        .commit()
                    MainActivity.refreshDropOverlay()
                    Toast.makeText(this,
                        "$added file(s) in Shelf",
                        Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Log.e("MyDeskShelfPicker", "Add failed", e)
                }
            }
        }
        finish()
        overridePendingTransition(0, 0)
    }
}

/**
 * Shelf file preview (rn): double tap par khule, double tap
 * ya Close par band. Apni activity isliye, kyunki shake
 * wali Shelf activity finish ho chuki hoti hai aur us par
 * dialog khulta hi nahi tha.
 */
class DropPreviewActivity : Activity() {
    private var lastTapAt = 0L
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val uriText = intent.getStringExtra("uri") ?: ""
        val text = intent.getStringExtra("text") ?: ""
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color
                .parseColor("#101E36"))
            setPadding(24, 24, 24, 24)
        }
        val close = android.widget.Button(this).apply {
            this.text = "Close"
            setOnClickListener { finish() }
        }
        if (text.isNotBlank()) {
            root.addView(android.widget.TextView(this).apply {
                this.text = text
                setTextColor(android.graphics.Color.WHITE)
                textSize = 16f
                layoutParams = android.widget.LinearLayout
                    .LayoutParams(-1, 0, 1f)
            })
        } else if (uriText.isNotBlank()) {
            val uri = android.net.Uri.parse(uriText)
            val type = try { contentResolver.getType(uri) ?: "" }
                catch (_: Exception) { "" }
            val bmp = if (type.startsWith("image/")) try {
                contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(it) }
            } catch (_: Exception) { null } else null
            if (bmp != null) {
                root.addView(android.widget.ImageView(this).apply {
                    setImageBitmap(bmp)
                    scaleType = android.widget.ImageView
                        .ScaleType.FIT_CENTER
                    layoutParams = android.widget.LinearLayout
                        .LayoutParams(-1, 0, 1f)
                })
            } else {
                // Baaki file apni app mein (rn pehle jaisa).
                try {
                    startActivity(android.content.Intent(
                        android.content.Intent.ACTION_VIEW).apply {
                        setDataAndType(uri,
                            type.ifBlank { "*/*" })
                        addFlags(android.content.Intent
                            .FLAG_GRANT_READ_URI_PERMISSION)
                    })
                } catch (e: Exception) {
                    android.widget.Toast.makeText(this,
                        "Preview could not open: ${e.message}",
                        android.widget.Toast.LENGTH_LONG).show()
                }
                finish(); return
            }
        }
        root.addView(close)
        root.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastTapAt < 650) finish()
            lastTapAt = now
        }
        setContentView(root)
    }
}

