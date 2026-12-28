package com.rn.twindesk

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.FrameLayout
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONObject

/** v4.19 (rn sketch): NEW Image Tool. Purana Image Tool
 * aur uski saari settings delete; sirf sketch wali
 * settings: Size Pixel Height/Width, DPI 100/200/300/
 * Custom, sirf Custom KB (v4.22: % bar gaya), JPG/PNG/PDF. */
class ImageToolActivity : Activity() {
    private val bg: Int get() = AppTheme.bg(this@ImageToolActivity)
    private val card: Int get() = AppTheme.card(this@ImageToolActivity)
    private val ink: Int get() = AppTheme.ink(this@ImageToolActivity)
    private val muted: Int get() = AppTheme.muted(this@ImageToolActivity)
    private val accent = Color.parseColor("#0369A1")

    private var pickedName = ""
    private var pickedUri: Uri? = null
    private var originalBytes = 0L
    private var dpiChoice = 0 // 0 none, -1 custom
    private var saveFormat = "jpg"
    private var pending: Triple<String, String, ByteArray>? = null

    private lateinit var previewIv: ImageView
    private lateinit var sizeTv: TextView
    private lateinit var afterTv: TextView
    private lateinit var heightEt: EditText
    private lateinit var widthEt: EditText
    private lateinit var dpiCustomEt: EditText
    private var naturalW = 0
    private var naturalH = 0
    private lateinit var customKbEt: EditText
    private lateinit var statusTv: TextView
    private lateinit var saveMacBtn: Button
    private lateinit var savePhoneBtn: Button
    private lateinit var savePcBtn: Button
    private var saveRowView: LinearLayout? = null
    private val saveConnListener: () -> Unit = {
        paintSaveVisibility() }
    private lateinit var previewWrap: FrameLayout
    private lateinit var cropOverlay: CropOverlayView
    private lateinit var sizeToggle: Switch
    private lateinit var dimRow: LinearLayout
    private lateinit var aspectBtn: Button
    private var sourceBitmap: Bitmap? = null
    private var cropRect = RectF(0f, 0f, 1f, 1f)
    private var aspectPreset = "Original"
    private val aspectPresets = listOf(
        "Original", "1:1", "4:3", "3:2", "16:9", "9:16", "3:4")
    private val dpiBtns = mutableListOf<Pair<String, Button>>()
    private val formatBtns = mutableListOf<Pair<String, Button>>()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rounded(fill: Int, r: Int = 14, stroke: Int = 0) =
        GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(r).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }
    private fun label(t: String, size: Float = 14f, color: Int = ink,
                      bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private fun button(t: String, fill: Int, click: () -> Unit) =
        Button(this).apply {
            text = t; isAllCaps = false; setTextColor(Color.WHITE)
            textSize = 15f
            background = rounded(fill, 12, AppTheme.stroke2(this@ImageToolActivity))
            setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(-1, dp(50)).apply {
                topMargin = dp(7)
            }
        }
    private fun field(hint: String) = EditText(this).apply {
        this.hint = hint; setHintTextColor(muted); setTextColor(ink)
        inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 15f
        background = rounded(AppTheme.fieldBg(this@ImageToolActivity), 10,
            AppTheme.fieldStroke(this@ImageToolActivity))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(7)
        }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int,
                    b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int,
                    b: Int, c: Int) { paint() }
            override fun afterTextChanged(s: Editable?) {}
        })
    }
    private fun chipRow(options: List<Pair<String, String>>,
                        store: MutableList<Pair<String, Button>>,
                        onPick: (String) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(6)
            }
        }
        for ((value, text) in options) {
            val b = Button(this).apply {
                this.text = text; isAllCaps = false; textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { if (value != options.first().first)
                        leftMargin = dp(7) }
                setOnClickListener { onPick(value) }
            }
            store.add(value to b); row.addView(b)
        }
        return row
    }
    private fun paintChips(store: List<Pair<String, Button>>,
                           current: String) {
        for ((value, b) in store) {
            val selected = value == current
            b.background = rounded(
                if (selected) accent else AppTheme.pillBg(this@ImageToolActivity),
                11, if (selected) AppTheme.chipStroke(this@ImageToolActivity)
                else AppTheme.stroke2(this@ImageToolActivity))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppTheme.applyWindow(this@ImageToolActivity)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), 0)
            setBackgroundColor(bg)
        }
        // Title Image Tool + X (sketch)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.image_symbol)
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
        })
        head.addView(label("Image Tool", 26f, ink, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                leftMargin = dp(12)
            }
        })
        head.addView(Button(this).apply {
            text = "✕"; isAllCaps = false; setTextColor(ink)
            background = rounded(card, 12)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            setOnClickListener { finish() }
        })
        col.addView(head)
        col.addView(button("Upload Image", accent) {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                putExtra(Intent.EXTRA_MIME_TYPES,
                    arrayOf("image/jpeg", "image/png"))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(i, 71)
        })
        // Fixed-size preview window (v6.09): height
        // hamesha ek jitni, image andar FIT_CENTER se
        // poori dikhti hai (distortion nahi), crop
        // overlay displayed image par hi map hota hai.
        previewIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        cropOverlay = CropOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            visibility = View.GONE
            onRectChanged = { paint() }
        }
        previewWrap = FrameLayout(this).apply {
            background = rounded(card, 14,
                AppTheme.stroke2(this@ImageToolActivity))
            layoutParams = LinearLayout.LayoutParams(-1, dp(320))
                .apply { topMargin = dp(8) }
            addView(previewIv)
            addView(cropOverlay)
        }
        col.addView(previewWrap)
        // Crop from preview: drag rect/handles, Apply /
        // Reset (rn v6.07).
        val cropRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(6) }
        }
        fun cropBtn(text: String, click: () -> Unit) =
            Button(this).apply {
                this.text = text; isAllCaps = false
                textSize = 13f; setTextColor(Color.WHITE)
                background = rounded(accent, 11,
                    AppTheme.stroke2(this@ImageToolActivity))
                layoutParams =
                    LinearLayout.LayoutParams(0, dp(42), 1f)
                setOnClickListener { click() }
            }
        cropRow.addView(cropBtn("Apply Crop") { applyCrop() })
        cropRow.addView(cropBtn("Reset Crop") {
            resetCrop() }.apply {
            (layoutParams as LinearLayout.LayoutParams)
                .leftMargin = dp(8)
        })
        col.addView(cropRow)
        // Size 500 KB After 50 KB (sketch)
        val sizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(6)
            }
        }
        sizeTv = label("", 13f, muted)
        afterTv = label("", 13f, AppTheme.estimate(this@ImageToolActivity)).apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                leftMargin = dp(12)
            }
        }
        sizeRow.addView(sizeTv); sizeRow.addView(afterTv)
        col.addView(sizeRow)
        // Size Pixel px / Height Width (sketch order)
        val sizeHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        }
        // Enable/Disable toggle Size ke left mein:
        // Size (Height/Width) + DPI dono on/off.
        // Fresh open par default Disable (rn v6.10);
        // Height/Width/DPI tab tak disabled, jab tak
        // user khud Enable na kare. Session mein user
        // ki explicit choice waisi hi rehti hai.
        sizeToggle = Switch(this).apply {
            isChecked = false
            contentDescription = "Enable size and DPI"
            setOnCheckedChangeListener { _, _ -> paint() }
        }
        // Size options delete Android par (rn, 28 Dec 2026): toggle/label/Pixel nahi dikhenge.
        // Size ke right: Aspect Ratio presets only,
        // custom ratio nahi (rn v6.07).
        aspectBtn = Button(this).apply {
            text = "Aspect Ratio: Original"
            isAllCaps = false; textSize = 12.5f
            setTextColor(ink); maxLines = 1
            background = rounded(
                AppTheme.pillBg(this@ImageToolActivity), 10,
                AppTheme.stroke2(this@ImageToolActivity))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener { pickAspectRatio() }
        }
        sizeHead.addView(aspectBtn)
        col.addView(sizeHead)
        dimRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        heightEt = field("Height")
        widthEt = field("Width")
        dimRow.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(label("Height", 13f, muted)); addView(heightEt)
        })
        dimRow.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                leftMargin = dp(10)
            }
            addView(label("Width", 13f, muted)); addView(widthEt)
        })
        dimRow.visibility = View.GONE // Height/Width delete (Android)
        // DPI 100 200 300 Custom (sketch)
        // DPI options bhi delete (Android Size ke saath).
        dpiCustomEt = field("Custom DPI").apply {
            visibility = View.GONE
        }
        // Compress: sirf Custom KB (v4.22 rn, % bar gaya)
        col.addView(label("Compress", 15f, ink, true).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        })
        val compressRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        // Custom KB box chhota, centre mein (rn v6.07).
        customKbEt = field("Custom").apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(120), -2)
                .apply { topMargin = 0 }
        }
        compressRow.addView(customKbEt)
        compressRow.addView(label("KB", 14f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                leftMargin = dp(6)
            }
        })
        col.addView(compressRow)
        // Save format JPG PNG PDF (sketch)
        col.addView(label("Save format", 13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        })
        col.addView(chipRow(listOf("jpg" to "JPG", "png" to "PNG",
            "pdf" to "PDF"), formatBtns) { v ->
            saveFormat = v; paint()
        })
        // Compress button teeno Save Format buttons ke
        // NEECHE (rn v6.07).
        col.addView(button("Compress", accent) { compress() })
        statusTv = label("", 13f, muted).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(10)
            }
        }
        col.addView(statusTv)
        // Save row fixed bottom, scroll ke bahar:
        // Save to Phone | Save to PC | Save to Mac.
        // v6.08 (rn): teeno Save button bilkul barabar
        // width/height, ek line mein aligned, fixed bottom.
        val saveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            weightSum = 3f
            setBackgroundColor(bg)
            setPadding(dp(12), dp(8), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val green = Color.parseColor("#166534")
        fun saveBtn(text: String, dest: String) =
            button(text, green) { savePending(dest) }.apply {
                isEnabled = false; textSize = 12f; maxLines = 1
                setSingleLine(true)
                gravity = Gravity.CENTER
                includeFontPadding = false
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                setPadding(dp(4), 0, dp(4), 0)
                layoutParams =
                    LinearLayout.LayoutParams(0, dp(52), 1f)
            }
        // Har Save button par usi device ka symbol
        // (rn v6.10): phone / PC / Mac, label wahi.
        savePhoneBtn = saveBtn("📱 Save to Phone", "phone")
        savePcBtn = saveBtn("🖥️ Save to PC", "pc").apply {
            (layoutParams as LinearLayout.LayoutParams)
                .leftMargin = dp(8)
        }
        saveMacBtn = saveBtn("💻 Save to Mac", "mac").apply {
            (layoutParams as LinearLayout.LayoutParams)
                .leftMargin = dp(8)
        }
        saveRow.addView(savePhoneBtn)
        saveRow.addView(savePcBtn)
        saveRow.addView(saveMacBtn)
        saveRowView = saveRow
        // Save rule (rn): disconnected device ka Save
        // button pura gayab; Save to Phone hamesha.
        paintSaveVisibility()
        AppState.addListener(saveConnListener)
        paint()
        // Tool ke andar Dashboard/Tools bottom nav
        // hidden (rn v6.07); neeche sirf fixed Save row.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        root.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(bg); addView(col)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(saveRow)
        setContentView(root)
    }

    private fun quality() = 99 // internal default, bar gaya
    private fun afterKb(): Int {
        if (pickedUri == null) return 0
        val custom = if (::customKbEt.isInitialized)
            customKbEt.text.toString().toIntOrNull() ?: 0 else 0
        // v6.00 (rn): size original se zyada kabhi nahi
        if (custom > 0) return min(
            max(1, ((originalBytes + 1023) / 1024).toInt()),
            max(1, custom))
        val sizeOn = ::sizeToggle.isInitialized &&
            sizeToggle.isChecked
        val w = if (sizeOn)
            widthEt.text.toString().toIntOrNull() ?: 0
            else cropPixelW()
        val h = if (sizeOn)
            heightEt.text.toString().toIntOrNull() ?: 0
            else cropPixelH()
        val bpp = if (saveFormat == "png") 1.15
            else 0.06 + 99 / 100.0 * 0.34
        val est = if (w > 0 && h > 0) (w.toLong() * h * bpp).toLong()
            else originalBytes * quality() / 100
        return max(1, ((min(originalBytes, est) + 1023) / 1024).toInt())
    }
    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.2f MB".format(bytes / 1024.0 / 1024.0)
    }
    private fun paint() {
        if (!::sizeTv.isInitialized) return
        // v6.00 (rn repeat): format/setting badalne par
        // purana pending result save nahi hoga (JPG par
        // PDF wala bug); dobara Compress karna hoga.
        if (pending != null) {
            pending = null
            if (::saveMacBtn.isInitialized) {
                setSaveEnabled(false)
            }
            if (::statusTv.isInitialized)
                statusTv.text =
                    "Settings changed — press Compress again"
        }
        sizeTv.text = if (pickedUri != null)
            "Original Size " + formatSize(originalBytes)
            else ""
        // Live size Original ke bagal, label
        // "Before Size" (After nahi, rn v6.07). Custom
        // KB / Save Format badalte hi turant update.
        afterTv.text = if (pickedUri != null)
            "Before Size ${afterKb()} KB" else ""
        // Preview original aspect par fixed; live
        // size badalne par halka alpha hint hi hai,
        // preview ka size/aspect nahi badalta.
        if (pickedUri != null && ::previewIv.isInitialized) {
            val ratio = afterKb() * 1024.0 /
                max(1L, originalBytes)
            previewIv.alpha = when {
                ratio < 0.03 -> 0.82f
                ratio < 0.1 -> 0.9f
                ratio < 0.3 -> 0.96f
                else -> 1f
            }
        }
        // Size switch off = Height/Width bilkul nahi
        // dikhenge (rn 28 Dec 2026: hide, sirf disable
        // nahi); on karne par hi aayenge. DPI disabled.
        if (::sizeToggle.isInitialized) {
            val on = sizeToggle.isChecked
            if (::dimRow.isInitialized)
                dimRow.visibility =
                    if (on) View.VISIBLE else View.GONE
            heightEt.isEnabled = on; widthEt.isEnabled = on
            dpiCustomEt.isEnabled = on
            heightEt.alpha = 1f
            widthEt.alpha = 1f
            for ((_, b) in dpiBtns) {
                b.isEnabled = on
                b.alpha = if (on) 1f else 0.45f
            }
        }
        paintChips(dpiBtns, when (dpiChoice) {
            -1 -> "custom"; 0 -> ""; else -> dpiChoice.toString() })
        dpiCustomEt.visibility =
            if (dpiChoice == -1 &&
                ::sizeToggle.isInitialized &&
                sizeToggle.isChecked)
                View.VISIBLE else View.GONE
        paintChips(formatBtns, saveFormat)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int,
                                  data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 71 || resultCode != RESULT_OK ||
            data?.data == null) return
        val uri = data.data!!
        val name = displayName(uri)
        val mime = try { contentResolver.getType(uri) ?: "" }
            catch (_: Exception) { "" }
        if (!mime.startsWith("image/") &&
            !name.lowercase().endsWith(".jpg") &&
            !name.lowercase().endsWith(".jpeg") &&
            !name.lowercase().endsWith(".png")) {
            Toast.makeText(this, "Only JPG/PNG images are supported",
                Toast.LENGTH_LONG).show(); return
        }
        pickedUri = uri; pickedName = name
        originalBytes = uriSize(uri).coerceAtLeast(0)
        pending = null
        setSaveEnabled(false)
        statusTv.text = ""
        thread {
            var bmp: Bitmap? = null
            try {
                contentResolver.openInputStream(uri)?.use {
                    bmp = BitmapFactory.decodeStream(it)
                }
            } catch (_: Exception) {}
            runOnUiThread {
                if (bmp != null) {
                    naturalW = bmp!!.width; naturalH = bmp!!.height
                    sourceBitmap = bmp
                    cropRect = RectF(0f, 0f, 1f, 1f)
                    aspectPreset = "Original"
                    aspectBtn.text = "Aspect Ratio: Original"
                    cropOverlay.imageAspect =
                        bmp!!.width.toFloat() /
                            max(1, bmp!!.height)
                    cropOverlay.targetAspect = 0f
                    cropOverlay.setRect(cropRect)
                    cropOverlay.visibility = View.VISIBLE
                    previewIv.setImageBitmap(bmp)
                    fixedPreviewWindow()
                    previewWrap.visibility = View.VISIBLE
                    widthEt.setText(bmp!!.width.toString())
                    heightEt.setText(bmp!!.height.toString())
                }
                paint()
            }
        }
    }
    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri,
                arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) return c.getString(0) ?: "image"
                }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/') ?: "image"
    }
    private fun uriSize(uri: Uri): Long {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE),
                null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
            }
        } catch (_: Exception) {}
        return try {
            contentResolver.openFileDescriptor(uri, "r")
                ?.use { it.statSize } ?: -1L
        } catch (_: Exception) { -1L }
    }
    private fun read(uri: Uri): ByteArray =
        contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("File could not be read")

    private fun compress() {
        val uri = pickedUri ?: run {
            statusTv.text = "Upload an image first"; return }
        val sizeOn = sizeToggle.isChecked
        val w = if (sizeOn)
            widthEt.text.toString().toIntOrNull() ?: 0 else 0
        val h = if (sizeOn)
            heightEt.text.toString().toIntOrNull() ?: 0 else 0
        val dpi = if (!sizeOn) 0 else if (dpiChoice == -1)
            dpiCustomEt.text.toString().toIntOrNull() ?: 0
            else dpiChoice
        val crop = RectF(cropRect)
        val targetKb = afterKb()
        val q = quality(); val format = saveFormat
        statusTv.text = "Working…"
        thread {
            try {
                val raw = read(uri)
                var bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                    ?: throw IllegalArgumentException(
                        "Only JPG/PNG images work here")
                // Applied crop pehle, phir resize/compress.
                bmp = cropBitmap(bmp, crop)
                if (w > 0 && h > 0 && (w != bmp.width || h != bmp.height))
                    bmp = Bitmap.createScaledBitmap(bmp, w, h, true)
                bmp = blankAreaCompress(bmp)
                var data = encodeCapped(bmp, format, q,
                    targetKb * 1024L - 16, dpi)
                data = padExact(data, targetKb * 1024)
                val base = pickedName.substringBeforeLast('.', pickedName)
                    .ifBlank { "MyDesk Plus" }
                val mime = when (format) {
                    "png" -> "image/png"
                    "pdf" -> "application/pdf"
                    else -> "image/jpeg"
                }
                // v6.00 (rn repeat): jo format select, wahi
                // save — header match na ho to error, galat
                // format save kabhi nahi, dono destination.
                val headerOk = when (format) {
                    "png" -> data.size > 2 &&
                        data[0] == 0x89.toByte() &&
                        data[1] == 'P'.code.toByte()
                    "pdf" -> data.size > 2 &&
                        data[0] == '%'.code.toByte() &&
                        data[1] == 'P'.code.toByte()
                    else -> data.size > 2 &&
                        data[0] == 0xFF.toByte() &&
                        data[1] == 0xD8.toByte()
                }
                if (!headerOk) throw IllegalArgumentException(
                    "Save format mismatch — try again")
                pending = Triple("$base.$format", mime, data)
                runOnUiThread {
                    statusTv.text = ""
                    afterTv.text = "Before Size " + formatSize(data.size.toLong())
                    setSaveEnabled(true)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusTv.text = e.message ?: "Compress failed"
                }
            }
        }
    }

    // v6.00 (rn): text quality same, blank area zyada
    // compress — near-white pure white, text/subject
    // pixels original.
    private fun blankAreaCompress(src: Bitmap): Bitmap {
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
            ?: return src
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            val r = Color.red(c); val g = Color.green(c)
            val b = Color.blue(c)
            if (r >= 236 && g >= 236 && b >= 236)
                px[i] = Color.WHITE
        }
        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }
    private fun bitmapBytes(bmp: Bitmap, fmt: Bitmap.CompressFormat,
                            quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        if (!bmp.compress(fmt, quality, out))
            throw IllegalArgumentException("Image could not be saved")
        return out.toByteArray()
    }
    private fun encodeCapped(bmp: Bitmap, format: String, quality: Int,
                             cap: Long, dpi: Int): ByteArray {
        var best: ByteArray? = null
        var scale = 1f
        repeat(48) {
            val work = if (scale >= 1f) bmp else
                Bitmap.createScaledBitmap(bmp,
                    max(1, (bmp.width * scale).roundToInt()),
                    max(1, (bmp.height * scale).roundToInt()), true)
            if (format == "png") {
                var data = bitmapBytes(work, Bitmap.CompressFormat.PNG, 100)
                if (dpi > 0) data = setPngDpi(data, dpi)
                if (best == null || data.size < best!!.size) best = data
                if (data.size <= cap) return data
            } else {
                val qualities = listOf(quality) +
                    listOf(90, 86, 82, 78, 74, 70, 66, 62, 58, 54, 50,
                        45, 40, 34, 28, 22, 16, 10, 5, 1)
                        .filter { it < quality }
                for (q in qualities) {
                    var data = bitmapBytes(work,
                        Bitmap.CompressFormat.JPEG, q)
                    if (dpi > 0) data = setJpegDpi(data, dpi)
                    if (format == "pdf") data = jpegPdf(data, work, dpi)
                    if (best == null || data.size < best!!.size)
                        best = data
                    if (data.size <= cap) return data
                }
            }
            scale *= 0.82f
        }
        // v4.22: kitna bhi chhota Custom KB, error nahi.
        if (best == null || best!!.size > cap) {
            val tiny = Bitmap.createScaledBitmap(bmp, 1, 1, true)
            best = if (format == "png")
                bitmapBytes(tiny, Bitmap.CompressFormat.PNG, 100)
            else {
                var d = bitmapBytes(tiny,
                    Bitmap.CompressFormat.JPEG, 1)
                if (format == "pdf") d = jpegPdf(d, tiny, dpi)
                d
            }
        }
        return best!!
    }
    private fun jpegPdf(jpg: ByteArray, bmp: Bitmap, dpi: Int): ByteArray {
        val pw = if (dpi > 0) max(1, bmp.width * 72 / dpi) else 595
        val ph = if (dpi > 0) max(1, bmp.height * 72 / dpi) else 842
        val objs = sortedMapOf<Int, ByteArray>()
        objs[3] = (("<< /Type /XObject /Subtype /Image " +
            "/Width ${bmp.width} /Height ${bmp.height} " +
            "/ColorSpace /DeviceRGB /BitsPerComponent 8 " +
            "/Filter /DCTDecode /Length ${jpg.size} >>\nstream\n")
            .toByteArray() + jpg + "\nendstream".toByteArray())
        val content = "q $pw 0 0 $ph 0 0 cm /Im3 Do Q"
        objs[4] = ("<< /Length ${content.length} >>\nstream\n" +
            "$content\nendstream").toByteArray()
        objs[5] = ("<< /Type /Page /Parent 2 0 R " +
            "/MediaBox [0 0 $pw $ph] /Resources " +
            "<< /XObject << /Im3 3 0 R >> >> /Contents 4 0 R >>")
            .toByteArray()
        objs[1] = "<< /Type /Catalog /Pages 2 0 R >>".toByteArray()
        objs[2] = "<< /Type /Pages /Kids [5 0 R] /Count 1 >>".toByteArray()
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray())
        val offsets = HashMap<Int, Int>()
        for ((n, body) in objs) {
            offsets[n] = out.size()
            out.write("$n 0 obj\n".toByteArray()); out.write(body)
            out.write("\nendobj\n".toByteArray())
        }
        val xref = out.size()
        out.write(("xref\n0 6\n0000000000 65535 f \n").toByteArray())
        for (n in 1..5)
            out.write(String.format("%010d 00000 n \n",
                offsets[n] ?: 0).toByteArray())
        out.write(("trailer\n<< /Size 6 /Root 1 0 R >>\n" +
            "startxref\n$xref\n%%EOF\n").toByteArray())
        return out.toByteArray()
    }
    private fun setJpegDpi(data: ByteArray, dpi: Int): ByteArray {
        if (data.size >= 20 && data[2] == 0xFF.toByte() &&
            data[3] == 0xE0.toByte() &&
            String(data.copyOfRange(6, 11), Charsets.ISO_8859_1) ==
                "JFIF\u0000") {
            val out = data.copyOf()
            out[13] = 1
            out[14] = (dpi shr 8).toByte(); out[15] = dpi.toByte()
            out[16] = (dpi shr 8).toByte(); out[17] = dpi.toByte()
            return out
        }
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0, 16) +
            "JFIF\u0000\u0001\u0001\u0001".toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf((dpi shr 8).toByte(), dpi.toByte(),
                (dpi shr 8).toByte(), dpi.toByte(), 0, 0)
        return data.copyOf(2) + app0 + data.copyOfRange(2, data.size)
    }
    private fun setPngDpi(data: ByteArray, dpi: Int): ByteArray {
        val ppm = max(1, (dpi / 0.0254).roundToInt())
        val payload = byteArrayOf(
            (ppm shr 24).toByte(), (ppm shr 16).toByte(),
            (ppm shr 8).toByte(), ppm.toByte(),
            (ppm shr 24).toByte(), (ppm shr 16).toByte(),
            (ppm shr 8).toByte(), ppm.toByte(), 1)
        val type = "pHYs".toByteArray(Charsets.US_ASCII)
        val crc = CRC32(); crc.update(type); crc.update(payload)
        val chunk = byteArrayOf(0, 0, 0, 9) + type + payload +
            byteArrayOf((crc.value shr 24).toByte(),
                (crc.value shr 16).toByte(), (crc.value shr 8).toByte(),
                crc.value.toByte())
        val out = ByteArrayOutputStream(); out.write(data, 0, 8)
        var pos = 8; var inserted = false
        while (pos + 8 <= data.size) {
            val len = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            val typ = String(data.copyOfRange(pos + 4, pos + 8),
                Charsets.US_ASCII)
            if (typ == "pHYs") {
                if (!inserted) { out.write(chunk); inserted = true }
            } else {
                out.write(data, pos, 12 + len)
                if (typ == "IHDR" && !inserted) {
                    out.write(chunk); inserted = true
                }
            }
            pos += 12 + len
            if (typ == "IEND") break
        }
        return out.toByteArray()
    }
    private fun padExact(data: ByteArray, target: Int): ByteArray {
        if (data.size > target) throw IllegalArgumentException(
            "Could not compress to ${target / 1024} KB")
        val need = target - data.size
        if (need == 0) return data
        val out = ByteArrayOutputStream()
        when {
            data.size >= 4 && data[0] == '%'.code.toByte() -> {
                out.write(data)
                if (need < 9) {
                    out.write('%'.code)
                    repeat(need - 1) { out.write(' '.code) }
                } else {
                    out.write("\n%".toByteArray())
                    repeat(need - 9) { out.write('p'.code) }
                    out.write("\n%%EOF\n".toByteArray())
                }
            }
            data.size >= 2 && data[0] == 0xFF.toByte() &&
                    data[1] == 0xD8.toByte() -> {
                out.write(data, 0, 2)
                var rest = need
                while (rest > 0) {
                    var seg = min(rest, 65535)
                    if (rest - seg in 1..3) seg -= 4 - (rest - seg)
                    if (seg < 4) throw IllegalArgumentException(
                        "Target too close to file size")
                    val payload = seg - 4
                    out.write(0xFF); out.write(0xFE)
                    out.write((payload + 2) shr 8)
                    out.write((payload + 2) and 0xFF)
                    repeat(payload) { out.write('p'.code) }
                    rest -= seg
                }
                out.write(data, 2, data.size - 2)
            }
            data.size >= 8 && data[1] == 'P'.code.toByte() -> {
                if (need < 12) throw IllegalArgumentException(
                    "Target too close to file size")
                val payload = ByteArray(need - 12) { 'p'.code.toByte() }
                val crc = CRC32()
                crc.update("paDd".toByteArray()); crc.update(payload)
                val chunk = ByteArrayOutputStream()
                fun w32(v: Long) {
                    chunk.write((v shr 24).toInt() and 0xFF)
                    chunk.write((v shr 16).toInt() and 0xFF)
                    chunk.write((v shr 8).toInt() and 0xFF)
                    chunk.write(v.toInt() and 0xFF)
                }
                w32(payload.size.toLong())
                chunk.write("paDd".toByteArray())
                chunk.write(payload); w32(crc.value)
                var iend = -1
                for (i in data.size - 8 downTo 0) {
                    if (data[i] == 'I'.code.toByte() &&
                        data[i + 1] == 'E'.code.toByte() &&
                        data[i + 2] == 'N'.code.toByte() &&
                        data[i + 3] == 'D'.code.toByte()) {
                        iend = i - 4; break
                    }
                }
                if (iend < 0) throw IllegalArgumentException(
                    "Target too close to file size")
                out.write(data, 0, iend)
                out.write(chunk.toByteArray())
                out.write(data, iend, data.size - iend)
            }
            else -> { out.write(data); out.write(ByteArray(need)) }
        }
        val result = out.toByteArray()
        check(result.size == target)
        return result
    }
    private fun savePending(destination: String) {
        val item = pending ?: return
        if (destination == "mac" && !AppState.connected) {
            Toast.makeText(this,
                "MacBook is not connected. Connect to " +
                    "your MacBook first, then save again.",
                Toast.LENGTH_LONG).show()
            statusTv.text = "MacBook is not connected"
            paintSaveVisibility()
            return
        }
        if (destination == "pc" && !AppState.pcConnected) {
            Toast.makeText(this,
                "Windows PC is not connected. Connect to " +
                    "your Windows PC first, then save again.",
                Toast.LENGTH_LONG).show()
            statusTv.text = "Windows PC is not connected"
            return
        }
        statusTv.text = "Saving…"
        thread {
            try {
                val saved = if (destination == "pc") {
                    val r = Hub.saveToPc(this, item.first,
                        item.third)
                    if (r !is Hub.Result.Ok)
                        throw IllegalArgumentException(
                            (r as Hub.Result.Err).message)
                    item.first
                } else if (destination == "mac") {
                    if (Hub.ip(this).isBlank())
                        throw IllegalArgumentException(
                            "Connect to your Mac first")
                    val r = Hub.uploadDetailed(this, item.first,
                        item.third.size.toLong(),
                        { ByteArrayInputStream(item.third) })
                    if (r !is Hub.Result.Ok)
                        throw IllegalArgumentException(
                            (r as Hub.Result.Err).message)
                    Hub.sendCommandDetailed(this, "desktop", "file_ready",
                        JSONObject().put("name", item.first))
                    item.first
                } else saveDownload(item.first, item.second, item.third)
                pending = null
                runOnUiThread {
                    setSaveEnabled(false)
                    statusTv.text = (when (destination) {
                        "mac" -> "Saved to Mac Downloads: "
                        "pc" -> "Saved to PC Downloads: "
                        else -> "Saved to Phone Downloads: "
                    }) + saved
                    Toast.makeText(this, statusTv.text,
                        Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusTv.text = e.message ?: "Save failed"
                    Toast.makeText(this, statusTv.text,
                        Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // Save to Phone hamesha; Save to PC/Mac sirf woh
    // device connected ho tab — disconnected ka button
    // GONE (grey/disabled nahi). Connection badalte hi
    // AppState listener se turant repaint.
    private fun paintSaveVisibility() {
        if (!::savePhoneBtn.isInitialized) return
        savePhoneBtn.visibility = View.VISIBLE
        if (::savePcBtn.isInitialized)
            savePcBtn.visibility =
                if (AppState.pcConnected) View.VISIBLE
                else View.GONE
        if (::saveMacBtn.isInitialized)
            saveMacBtn.visibility =
                if (AppState.connected) View.VISIBLE
                else View.GONE
        // Bache hue button poori chaudi baantein.
        val visible = 1 +
            (if (AppState.pcConnected) 1 else 0) +
            (if (AppState.connected) 1 else 0)
        saveRowView?.weightSum = visible.toFloat()
        // Pehle dikhne wale button par left gap nahi.
        var first = true
        listOf(savePhoneBtn, savePcBtn, saveMacBtn)
            .forEach { b ->
                if (b.visibility == View.VISIBLE) {
                    (b.layoutParams as?
                        LinearLayout.LayoutParams)
                        ?.leftMargin = if (first) 0 else dp(8)
                    first = false
                }
            }
        saveRowView?.requestLayout()
    }

    override fun onResume() {
        super.onResume()
        paintSaveVisibility()
    }

    override fun onDestroy() {
        AppState.removeListener(saveConnListener)
        super.onDestroy()
    }

    private fun setSaveEnabled(on: Boolean) {
        if (::savePhoneBtn.isInitialized)
            savePhoneBtn.isEnabled = on
        if (::savePcBtn.isInitialized)
            savePcBtn.isEnabled = on
        if (::saveMacBtn.isInitialized)
            saveMacBtn.isEnabled = on
    }
    private fun cropPixelW(): Int =
        max(1, (naturalW * cropRect.width()).roundToInt())
    private fun cropPixelH(): Int =
        max(1, (naturalH * cropRect.height()).roundToInt())
    /** Preview window size kabhi nahi badalta (v6.09):
     *  upload/crop/aspect par bhi fixed height. */
    private fun fixedPreviewWindow() {
        previewWrap.layoutParams =
            LinearLayout.LayoutParams(-1, dp(320))
                .apply { topMargin = dp(8) }
        previewWrap.visibility = View.VISIBLE
    }
    private fun cropBitmap(src: Bitmap, r: RectF): Bitmap {
        val x = (r.left * src.width).roundToInt()
            .coerceIn(0, src.width - 1)
        val y = (r.top * src.height).roundToInt()
            .coerceIn(0, src.height - 1)
        val w = max(1, (r.width() * src.width).roundToInt())
            .coerceAtMost(src.width - x)
        val h = max(1, (r.height() * src.height).roundToInt())
            .coerceAtMost(src.height - y)
        if (x == 0 && y == 0 && w == src.width &&
            h == src.height) return src
        return Bitmap.createBitmap(src, x, y, w, h)
    }
    private fun aspectValue(preset: String): Float =
        when (preset) {
            "1:1" -> 1f; "4:3" -> 4f / 3f
            "3:2" -> 3f / 2f; "16:9" -> 16f / 9f
            "9:16" -> 9f / 16f; "3:4" -> 3f / 4f
            else -> 0f
        }
    private fun pickAspectRatio() {
        android.app.AlertDialog.Builder(this,
            AppTheme.dialogTheme(this@ImageToolActivity))
            .setTitle("Aspect Ratio")
            .setItems(aspectPresets.toTypedArray()) { _, i ->
                applyAspectPreset(aspectPresets[i])
            }
            .setNegativeButton("Cancel", null).show()
    }
    private fun applyAspectPreset(preset: String) {
        aspectPreset = preset
        aspectBtn.text = "Aspect Ratio: $preset"
        val target = aspectValue(preset)
        cropOverlay.targetAspect = target
        if (naturalW <= 0 || naturalH <= 0) { paint(); return }
        if (target <= 0f) { resetCrop(); return }
        // Preset hamesha original image par lage.
        cropRect = RectF(0f, 0f, 1f, 1f)
        previewIv.setImageBitmap(sourceBitmap)
        fixedPreviewWindow()
        cropOverlay.imageAspect =
            naturalW.toFloat() / max(1, naturalH)
        // Centre mein sabse bada rect us aspect ka.
        val imgAspect = naturalW.toFloat() / naturalH
        val rect = if (imgAspect > target) {
            val wf = target / imgAspect
            RectF((1f - wf) / 2f, 0f, (1f + wf) / 2f, 1f)
        } else {
            val hf = imgAspect / target
            RectF(0f, (1f - hf) / 2f, 1f, (1f + hf) / 2f)
        }
        cropOverlay.setRect(rect)
        applyCrop()
    }
    private fun applyCrop() {
        val src = sourceBitmap ?: run {
            statusTv.text = "Upload an image first"; return }
        // Preview pehle se cropped ho to overlay rect
        // usi cropped hisse ke andar hai: original ke
        // hisaab se compose karo, dobara crop sahi rahe.
        val o = cropOverlay.rect
        cropRect = RectF(
            cropRect.left + o.left * cropRect.width(),
            cropRect.top + o.top * cropRect.height(),
            cropRect.left + o.right * cropRect.width(),
            cropRect.top + o.bottom * cropRect.height())
        val cropped = cropBitmap(src, cropRect)
        previewIv.setImageBitmap(cropped)
        fixedPreviewWindow()
        // Overlay ab cropped preview par full-frame hai;
        // dobara crop ke liye Reset karke original par.
        cropOverlay.imageAspect =
            cropped.width.toFloat() / max(1, cropped.height)
        cropOverlay.setRect(RectF(0f, 0f, 1f, 1f))
        if (sizeToggle.isChecked) {
            widthEt.setText(cropped.width.toString())
            heightEt.setText(cropped.height.toString())
        }
        statusTv.text = "Crop applied: " +
            "${cropped.width} x ${cropped.height} px"
        paint()
    }
    private fun resetCrop() {
        val src = sourceBitmap ?: return
        cropRect = RectF(0f, 0f, 1f, 1f)
        aspectPreset = "Original"
        aspectBtn.text = "Aspect Ratio: Original"
        cropOverlay.targetAspect = 0f
        cropOverlay.imageAspect =
            src.width.toFloat() / max(1, src.height)
        cropOverlay.setRect(cropRect)
        previewIv.setImageBitmap(src)
        fixedPreviewWindow()
        if (sizeToggle.isChecked) {
            widthEt.setText(src.width.toString())
            heightEt.setText(src.height.toString())
        }
        statusTv.text = ""
        paint()
    }
    private fun saveDownload(name: String, mime: String,
                             data: ByteArray): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalArgumentException(
                    "Downloads could not be opened")
            try {
                contentResolver.openOutputStream(uri)?.use {
                    it.write(data) }
                    ?: throw IllegalArgumentException(
                        "File could not be saved")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null); throw e
            }
            return name
        }
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        var file = File(dir, name); var i = 1
        val ext = name.substringAfterLast('.', "")
        val stem = name.substringBeforeLast('.', name)
        while (file.exists()) file = File(dir, "$stem (${i++}).$ext")
        file.writeBytes(data)
        return name
    }
}

/**
 * Draggable crop rectangle over the image preview
 * (rn v6.07): drag inside to move, drag a corner
 * handle to resize. [targetAspect] (width/height in
 * image pixels, 0 = free) constrains resizing when an
 * Aspect Ratio preset is selected. Rect is in
 * fractions of the preview (0..1).
 */
class CropOverlayView(context: android.content.Context) :
    View(context) {
    var rect = RectF(0f, 0f, 1f, 1f)
        private set
    var imageAspect = 1f
    var targetAspect = 0f
    var onRectChanged: (() -> Unit)? = null
    // rn (28 Dec 2026): crop controls dark/light dono
    // theme mein aur photo ke upar saaf dikhne chahiye —
    // kaali outline + safed/teal line, mote corner
    // handle. Sirf safed patli line photo par ghul
    // jaati thi.
    private val dens = context.resources.displayMetrics.density
    private val outlinePaint = Paint().apply {
        color = Color.argb(220, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 7f * dens; isAntiAlias = true
    }
    private val linePaint = Paint().apply {
        color = Color.parseColor("#2DD4BF")
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * dens; isAntiAlias = true
    }
    private val gridPaint = Paint().apply {
        color = Color.argb(150, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * dens; isAntiAlias = true
    }
    private val shadePaint = Paint().apply {
        color = Color.argb(140, 0, 0, 0)
    }
    private val handleOutlinePaint = Paint().apply {
        color = Color.argb(230, 0, 0, 0)
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val handlePaint = Paint().apply {
        color = Color.parseColor("#2DD4BF")
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val handleCorePaint = Paint().apply {
        color = Color.WHITE; style = Paint.Style.FILL
        isAntiAlias = true
    }
    private var dragMode = 0 // 0 none 1 move 2..5 corners
    private var lastX = 0f; private var lastY = 0f

    fun setRect(r: RectF) {
        rect = RectF(r); invalidate()
    }
    /** Displayed image rect inside the fixed window
     *  (FIT_CENTER letterbox): crop fractions map to
     *  this rect, never to the empty window area. */
    private fun imageRect(): RectF {
        if (width == 0 || height == 0 || imageAspect <= 0f)
            return RectF(0f, 0f, width.toFloat(),
                height.toFloat())
        val viewAspect = width.toFloat() / height
        return if (viewAspect > imageAspect) {
            val w = height * imageAspect
            val left = (width - w) / 2f
            RectF(left, 0f, left + w, height.toFloat())
        } else {
            val h = width / imageAspect
            val top = (height - h) / 2f
            RectF(0f, top, width.toFloat(), top + h)
        }
    }
    private fun px(r: RectF): RectF {
        val img = imageRect()
        return RectF(
            img.left + r.left * img.width(),
            img.top + r.top * img.height(),
            img.left + r.right * img.width(),
            img.top + r.bottom * img.height())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val r = px(rect)
        val img = imageRect()
        // Image ke bahar-crop hissa halka kaala, crop
        // saaf dikhe; letterbox area chhua nahi jaata.
        canvas.drawRect(img.left, img.top, img.right,
            r.top, shadePaint)
        canvas.drawRect(img.left, r.bottom, img.right,
            img.bottom, shadePaint)
        canvas.drawRect(img.left, r.top, r.left,
            r.bottom, shadePaint)
        canvas.drawRect(r.right, r.top, img.right,
            r.bottom, shadePaint)
        // Thirds grid (halki safed, kaale shade par
        // bhi dikhe) + dohari outline wali border.
        for (f in listOf(1f / 3f, 2f / 3f)) {
            val gx = r.left + r.width() * f
            val gy = r.top + r.height() * f
            canvas.drawLine(gx, r.top, gx, r.bottom,
                gridPaint)
            canvas.drawLine(r.left, gy, r.right, gy,
                gridPaint)
        }
        canvas.drawRect(r, outlinePaint)
        canvas.drawRect(r, linePaint)
        // Corner handle: kaala bada dabba, uspar teal,
        // beech mein safed — har photo/theme par saaf.
        val hs = 13f * dens
        for ((cx, cy) in listOf(
            r.left to r.top, r.right to r.top,
            r.left to r.bottom, r.right to r.bottom)) {
            canvas.drawRect(cx - hs - 3f * dens,
                cy - hs - 3f * dens, cx + hs + 3f * dens,
                cy + hs + 3f * dens, handleOutlinePaint)
            canvas.drawRect(cx - hs, cy - hs, cx + hs,
                cy + hs, handlePaint)
            val cs = 5f * dens
            canvas.drawRect(cx - cs, cy - cs, cx + cs,
                cy + cs, handleCorePaint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (width == 0 || height == 0) return false
        val img = imageRect()
        if (img.width() <= 0f || img.height() <= 0f)
            return false
        val fx = (e.x - img.left) / img.width()
        val fy = (e.y - img.top) / img.height()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val tolX = 44f / img.width()
                val tolY = 44f / img.height()
                dragMode = when {
                    near(fx, rect.left, tolX) &&
                        near(fy, rect.top, tolY) -> 2
                    near(fx, rect.right, tolX) &&
                        near(fy, rect.top, tolY) -> 3
                    near(fx, rect.left, tolX) &&
                        near(fy, rect.bottom, tolY) -> 4
                    near(fx, rect.right, tolX) &&
                        near(fy, rect.bottom, tolY) -> 5
                    fx in rect.left..rect.right &&
                        fy in rect.top..rect.bottom -> 1
                    else -> 0
                }
                lastX = fx; lastY = fy
                if (dragMode != 0) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode == 0) return false
                val dx = fx - lastX; val dy = fy - lastY
                lastX = fx; lastY = fy
                val r = RectF(rect)
                when (dragMode) {
                    1 -> {
                        val w = r.width(); val h = r.height()
                        r.left = (r.left + dx)
                            .coerceIn(0f, 1f - w)
                        r.top = (r.top + dy)
                            .coerceIn(0f, 1f - h)
                        r.right = r.left + w
                        r.bottom = r.top + h
                    }
                    2 -> { r.left += dx; r.top += dy }
                    3 -> { r.right += dx; r.top += dy }
                    4 -> { r.left += dx; r.bottom += dy }
                    5 -> { r.right += dx; r.bottom += dy }
                }
                if (dragMode in 2..5) {
                    r.left = r.left.coerceIn(0f, r.right - 0.05f)
                    r.right = r.right.coerceIn(r.left + 0.05f, 1f)
                    r.top = r.top.coerceIn(0f, r.bottom - 0.05f)
                    r.bottom = r.bottom.coerceIn(r.top + 0.05f, 1f)
                    if (targetAspect > 0f && imageAspect > 0f) {
                        // Pixel aspect fix: hFrac =
                        // wFrac * imageAspect / target.
                        val needH = r.width() * imageAspect /
                            targetAspect
                        if (dragMode == 2 || dragMode == 3)
                            r.top = (r.bottom - needH)
                                .coerceAtLeast(0f)
                        else r.bottom = (r.top + needH)
                            .coerceAtMost(1f)
                    }
                }
                rect = r; invalidate()
                onRectChanged?.invoke()
                return true
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                dragMode = 0
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(e)
    }
    private fun near(v: Float, target: Float, tol: Float) =
        kotlin.math.abs(v - target) <= tol
}
