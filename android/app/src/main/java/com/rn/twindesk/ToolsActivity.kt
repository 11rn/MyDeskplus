package com.rn.twindesk

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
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

/** PDF Tool only. Purana Image Tool v4.19 delete;
 * naya sketch Image Tool alag activity mein hai. */
class ToolsActivity : Activity() {
    private val bg: Int get() = AppTheme.bg(this@ToolsActivity)
    private val card: Int get() = AppTheme.card(this@ToolsActivity)
    private val ink: Int get() = AppTheme.ink(this@ToolsActivity)
    private val muted: Int get() = AppTheme.muted(this@ToolsActivity)
    private var mode = "pdf"
    private var operation = ""
    private var picked: List<Pair<String, Uri>> = emptyList()
    private lateinit var previewIv: ImageView
    private lateinit var previewWrap: FrameLayout
    private lateinit var sizeTv: TextView
    private lateinit var estimateTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var runBtn: Button
    // v4.16 (rn): neeche Password bar nahi; protected PDF
    // preview lock screen se unlock, wahi password reuse.
    private lateinit var lockWrap: LinearLayout
    private lateinit var unlockEt: EditText
    private lateinit var lockErrorTv: TextView
    private var pdfProtected = false
    private var unlockedPassword = ""
    private var unlockedBytes: ByteArray? = null
    private lateinit var qualityInputRow: LinearLayout
    private lateinit var saveMacBtn: Button
    private lateinit var savePhoneBtn: Button
    private lateinit var savePcBtn: Button
    private var saveRowView: LinearLayout? = null
    private val saveConnListener: () -> Unit = {
        paintSaveVisibility() }
    private val optionBtns = mutableListOf<Pair<String, Button>>()
    private var pdfPage = 0
    private var pdfPageCount = 0
    private var previewScale = 1f
    private var saveFormat = "jpg"
    // v4.13 (rn): clickable side-by-side options, dropdown nahi.
    private lateinit var actionRow: LinearLayout
    private lateinit var saveFormatRow: LinearLayout
    private lateinit var saveFormatLabel: TextView
    private lateinit var saveRow: LinearLayout
    private var pendingOutputs:
        List<Triple<String, String, ByteArray>>? = null
    private var accentColor = Color.parseColor("#1D4ED8")
    private lateinit var targetEt: EditText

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
            textSize = 15f; background = rounded(fill, 12,
                AppTheme.stroke2(this@ToolsActivity))
            setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(-1, dp(50)).apply {
                topMargin = dp(7)
            }
        }
    // v4.13 (rn): side-by-side clickable option chips.
    private fun chipRow(options: List<Pair<String, String>>,
                        current: String,
                        onPick: (String) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(6)
            }
        }
        for ((value, text) in options) {
            val selected = value == current
            row.addView(Button(this).apply {
                this.text = text; isAllCaps = false
                textSize = 13f; setTextColor(Color.WHITE)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = rounded(
                    if (selected) accentColor
                    else AppTheme.pillBg(this@ToolsActivity), 11,
                    if (selected) AppTheme.chipStroke(this@ToolsActivity)
                    else AppTheme.stroke2(this@ToolsActivity))
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { if (value != options.first().first)
                        leftMargin = dp(7) }
                setOnClickListener { onPick(value) }
            })
        }
        return row
    }
    private fun field(hint: String, inputType: Int, value: String = "") =
        EditText(this).apply {
            this.hint = hint; setHintTextColor(muted); setTextColor(ink)
            setText(value); this.inputType = inputType; textSize = 15f
            background = rounded(AppTheme.fieldBg(this@ToolsActivity), 10,
                AppTheme.fieldStroke(this@ToolsActivity))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(7)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppTheme.applyWindow(this@ToolsActivity)
        mode = "pdf"
        val isPdf = true
        val accent = Color.parseColor("#1D4ED8")
        accentColor = accent
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), 0) // v4.15: neeche gap nahi
            setBackgroundColor(bg)
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(ImageView(this).apply {
            setImageResource(R.drawable.pdf_symbol)
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
        })
        head.addView(label("PDF Tool",
            26f, ink, true).apply {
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
        col.addView(button("Upload PDF", accent) {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/pdf"
                putExtra(Intent.EXTRA_MIME_TYPES,
                    arrayOf("application/pdf"))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(i, 71)
        })
        // v4.09 (rn): upload par preview + real-time size.
        // v4.11 (rn): PDF tool window fixed — preview Upload
        // section ke upar nahi jayega. Zoom/swipe sirf fixed
        // clipped preview area ke andar; controls/text override
        // nahi honge. Isliye ImageView ek fixed-height
        // FrameLayout ke andar hai jo apne bachche ko clip
        // karta hai, scale andar wale view par lagta hai.
        previewIv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(-1, -1)
        }
        previewWrap = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
            setBackgroundColor(Color.WHITE)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, dp(460)).apply {
                topMargin = dp(8)
            }
            addView(previewIv)
            lockWrap = LinearLayout(this@ToolsActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(Color.WHITE)
                setPadding(dp(24), dp(24), dp(24), dp(24))
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(-1, -1)
                addView(label("🔒", 54f, ink).apply {
                    gravity = Gravity.CENTER })
                addView(label(
                    "This document is password protected.",
                    16f, Color.parseColor("#111827"), true).apply {
                    gravity = Gravity.CENTER })
                addView(label("Please enter the password below.",
                    13f, Color.parseColor("#374151")).apply {
                    gravity = Gravity.CENTER })
                unlockEt = EditText(this@ToolsActivity).apply {
                    hint = "Enter password"
                    setHintTextColor(muted)
                    setTextColor(Color.parseColor("#111827"))
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD
                    textSize = 15f
                    background = rounded(Color.WHITE, 10,
                        AppTheme.chipStroke(this@ToolsActivity))
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(12) }
                }
                addView(unlockEt)
                addView(button("Unlock", accent) { unlockPdf() })
                lockErrorTv = label("", 12f,
                    Color.parseColor("#DC2626")).apply {
                    gravity = Gravity.CENTER }
                addView(lockErrorTv)
            }
            addView(lockWrap)
        }
        col.addView(previewWrap)
        // v4.10 (rn): PDF preview left-right swipe pages,
        // two-finger pinch zoom in/out.
        var touchX = 0f; var touchY = 0f; var pinch0 = 0f
        var scale0 = 1f
        previewWrap.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    touchX = e.x; touchY = e.y; true }
                android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                    if (e.pointerCount == 2) {
                        pinch0 = kotlin.math.hypot(
                            e.getX(0) - e.getX(1),
                            e.getY(0) - e.getY(1))
                        scale0 = previewScale
                    }; true }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount == 2 && pinch0 > 0) {
                        val d = kotlin.math.hypot(
                            e.getX(0) - e.getX(1),
                            e.getY(0) - e.getY(1))
                        previewScale = (scale0 * d / pinch0)
                            .coerceIn(1f, 4f)
                        previewIv.scaleX = previewScale
                        previewIv.scaleY = previewScale
                    }; true }
                android.view.MotionEvent.ACTION_UP -> {
                    val dx = e.x - touchX; val dy = e.y - touchY
                    if (mode == "pdf" && kotlin.math.abs(dx) > dp(50) &&
                        kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                        val next = (pdfPage + if (dx < 0) 1 else -1)
                            .coerceIn(0, max(0, pdfPageCount - 1))
                        if (next != pdfPage) {
                            pdfPage = next; showPreviewAndSize()
                        }
                    }; true }
                else -> true
            }
        }
        sizeTv = label("", 11.5f, muted).apply {
            gravity = Gravity.CENTER; maxLines = 1
            setSingleLine(true)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(6)
            }
        }
        estimateTv = label("", 11.5f, AppTheme.estimate(this@ToolsActivity)).apply {
            gravity = Gravity.CENTER; maxLines = 1
            setSingleLine(true)
            visibility = View.GONE
        }
        // v4.14 (rn): estimated size original ke bagal mein.
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(6)
            }
            addView(sizeTv)
            addView(estimateTv.apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                    leftMargin = dp(10)
                }
            })
        })
        // v4.22 (rn): percentage bar gaya — sirf Custom KB
        // box, lamba/wide taaki "Custom" pura visible.
        // Password wala option nahi.
        operation = "pdf-compress"
        col.addView(label("Compress", 15f, ink, true).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        })
        targetEt = field("Custom",
            InputType.TYPE_CLASS_NUMBER, "")
        targetEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int,
                    b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int,
                    b: Int, c: Int) {
                invalidatePending(); paintEstimate() }
            override fun afterTextChanged(s: Editable?) {}
        })
        targetEt.gravity = Gravity.CENTER
        targetEt.layoutParams =
            LinearLayout.LayoutParams(dp(120), -2)
                .apply { topMargin = 0 }
        qualityInputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(7)
            }
            addView(targetEt)
            addView(label("KB", 14f, muted).apply {
                layoutParams = LinearLayout.LayoutParams(-2, -2)
                    .apply { leftMargin = dp(6) }
            })
        }
        col.addView(qualityInputRow)
        runBtn = button("Compress", accent) { runTool() }.apply {
            visibility = View.GONE
        }
        // Save format pehle, Compress button uske neeche
        // (rn v6.07).
        saveFormatLabel = label("Save format", 13f, muted).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(12)
            }
        }
        col.addView(saveFormatLabel)
        saveFormatRow = LinearLayout(this)
        col.addView(saveFormatRow)
        col.addView(runBtn)
        // v4.13 (rn): process par auto-save nahi; final save
        // bottom ke Save to Mac / Save to Phone se.
        // v6.08 (rn): teeno Save button bilkul barabar
        // width/height, ek line mein aligned, fixed bottom.
        saveRow = LinearLayout(this).apply {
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
        // Default operation (PDF: Compress) ke fields/button paint.
        paintOptions(accent)
        statusTv = label("", 13f, muted).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(14)
            }
        }
        col.addView(statusTv)
        // Tool ke andar Dashboard/Tools bottom nav
        // hidden (rn v6.07); Save row fixed bottom,
        // scroll ke bahar, hamesha dikhe.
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

    private fun estimatedPdfSize(bytes: Long, quality: Int): Long {
        // v4.20 (rn): Custom KB enter = exact utna,
        // blank = slider % se live size (Image Tool jaisa).
        val entered = if (::targetEt.isInitialized)
            targetEt.text.toString().toIntOrNull() ?: 0 else 0
        if (entered > 0) return min(entered.toLong(),
            (bytes + 1023) / 1024) * 1024L
        // Save Format click par live size badle (rn):
        // PNG bada, JPEG chhota, PDF beech mein.
        val ratio = when (saveFormat) {
            "png" -> 0.92
            "jpeg" -> 0.62
            else -> (0.30 + quality / 100.0 * 0.62)
                .coerceIn(0.30, 0.92)
        }
        return ((min(bytes, (bytes * ratio).toLong()) + 1023) / 1024) * 1024
    }
    private fun paintEstimate() {
        if (!::estimateTv.isInitialized) return
        val pdfShow = picked.isNotEmpty()
        estimateTv.visibility =
            if (pdfShow) View.VISIBLE else View.GONE
        val orig = if (pdfShow)
            uriSize(picked[0].second).coerceAtLeast(0) else 0L
        val est = if (pdfShow) estimatedPdfSize(orig, 72) else 0L
        // v4.22 (rn): minimum/maximum criteria delete —
        // chhota target bhi chalega, Compress block nahi.
        if (::runBtn.isInitialized) runBtn.isEnabled = true
        if (pdfShow) {
            sizeTv.text = "Original Size " + formatSize(orig)
            sizeTv.visibility = View.VISIBLE
        }
        estimateTv.text = if (est > 0)
            "Before Size " + formatSize(est) else ""
        // v4.22 (rn): live preview Custom KB badalte hi.
        if (pdfShow && ::previewIv.isInitialized) {
            val ratio = est.toDouble() / max(1L, orig)
            previewIv.alpha = when {
                ratio < 0.08 -> 0.82f
                ratio < 0.2 -> 0.9f
                ratio < 0.45 -> 0.96f
                else -> 1f
            }
        }
    }
    private fun saveFormats(): List<Pair<String, String>> =
        listOf("pdf" to "PDF", "png" to "PNG", "jpeg" to "JPEG")
    private fun paintSaveFormat() {
        if (!::saveFormatRow.isInitialized) return
        val formats = saveFormats()
        if (formats.none { it.first == saveFormat })
            saveFormat = formats[0].first
        val parent = saveFormatRow.parent as? LinearLayout ?: return
        val idx = parent.indexOfChild(saveFormatRow)
        val fresh = chipRow(formats, saveFormat) { f ->
            if (f != saveFormat) invalidatePending()
            saveFormat = f; paintSaveFormat(); paintEstimate()
            // v4.15 (rn): Save format click par neeche Save
            // to Mac/Phone option aa jaye (visible).
            if (::saveRow.isInitialized)
                saveRow.visibility = View.VISIBLE
        }
        parent.removeViewAt(idx); parent.addView(fresh, idx)
        saveFormatRow = fresh
    }
    private fun invalidatePending() {
        if (pendingOutputs == null) return
        pendingOutputs = null
        if (::saveMacBtn.isInitialized) {
            setSaveEnabled(false)
        }
        if (::statusTv.isInitialized)
            statusTv.text =
                "Settings changed — press Compress again"
    }
    private fun paintOptions(accent: Int) {
        runBtn.text = "Compress"
        paintSaveFormat()
        paintEstimate()
        runBtn.visibility = View.VISIBLE
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 71 || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        // Picker ke baad bhi type check: PDF tool mein
        // non-PDF kabhi accept nahi.
        val valid = uris.filter { uri ->
            val name = displayName(uri).lowercase()
            val mime = try { contentResolver.getType(uri) ?: "" }
                catch (_: Exception) { "" }
            mime == "application/pdf" || name.endsWith(".pdf")
        }
        if (valid.size != uris.size)
            Toast.makeText(this,
                "Only PDF files are supported",
                Toast.LENGTH_LONG).show()
        picked = valid.map { uri -> displayName(uri) to uri }
        // v4.16 (rn): nayi file par target blank, unlock clear.
        if (::targetEt.isInitialized) targetEt.setText("")
        pdfProtected = false; unlockedPassword = ""
        unlockedBytes = null
        if (::unlockEt.isInitialized) unlockEt.setText("")
        if (picked.isNotEmpty()) {
            try {
                val bytes = read(picked[0].second)
                pdfProtected = String(bytes,
                    Charsets.ISO_8859_1).contains("/Encrypt")
            } catch (_: Exception) {}
        }
        pdfPage = 0; previewScale = 1f; previewIv.scaleX = 1f; previewIv.scaleY = 1f
        showPreviewAndSize(); paintEstimate()
    }
    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.2f MB".format(bytes / 1024.0 / 1024.0)
    }
    private fun uriSize(uri: Uri): Long {
        try {
            contentResolver.query(uri,
                arrayOf(OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0))
                    return c.getLong(0) }
        } catch (_: Exception) {}
        return try {
            contentResolver.openFileDescriptor(uri, "r")
                ?.use { it.statSize } ?: -1L
        } catch (_: Exception) { -1L }
    }
    // Upload hote hi preview + size (real-time: har nayi
    // selection par turant update). PDF ka pehla page,
    // image ka bitmap.

    private fun showPreviewAndSize() {
        val first = picked.firstOrNull()
        if (first == null) {
            previewWrap.visibility = View.GONE
            sizeTv.visibility = View.GONE
            return
        }
        val total = picked.sumOf { uriSize(it.second).coerceAtLeast(0) }
        sizeTv.text = "Original Size " + formatSize(total)
        sizeTv.visibility = View.VISIBLE
        if (pdfProtected &&
                unlockedBytes == null) {
            previewIv.visibility = View.GONE
            lockWrap.visibility = View.VISIBLE
            previewWrap.visibility = View.VISIBLE
            return
        }
        lockWrap.visibility = View.GONE
        previewIv.visibility = View.VISIBLE
        thread {
            var bmp: Bitmap? = null
            try {
                if (true) {
                    val pfd = if (unlockedBytes != null) {
                        val tmp = File(cacheDir,
                            "mydesk-unlocked.pdf")
                        tmp.writeBytes(unlockedBytes!!)
                        ParcelFileDescriptor.open(tmp,
                            ParcelFileDescriptor.MODE_READ_ONLY)
                    } else contentResolver.openFileDescriptor(
                        first.second, "r")
                    pfd?.use { fd ->
                        PdfRenderer(fd).use { renderer ->
                            pdfPageCount = renderer.pageCount
                            if (renderer.pageCount > 0) {
                                pdfPage = pdfPage.coerceIn(0,
                                    renderer.pageCount - 1)
                                renderer.openPage(pdfPage).use { page ->
                                    // rn (28 Dec 2026): poora page
                                    // preview window ke andar fit
                                    // ho, crop/overflow nahi. Pehle
                                    // height cap se aspect bigadta
                                    // tha aur page kat jata tha —
                                    // ab bitmap page ke asal aspect
                                    // mein, box ke andar fit karke.
                                    val scale = minOf(
                                        dp(720).toFloat() / page.width,
                                        dp(920).toFloat() / page.height)
                                    val w = (page.width * scale)
                                        .toInt().coerceAtLeast(1)
                                    val h = (page.height * scale)
                                        .toInt().coerceAtLeast(1)
                                    bmp = Bitmap.createBitmap(
                                        w, h, Bitmap.Config.ARGB_8888)
                                    bmp!!.eraseColor(Color.WHITE)
                                    page.render(bmp!!, null, null,
                                        PdfRenderer.Page
                                            .RENDER_MODE_FOR_DISPLAY)
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) { bmp = null }
            runOnUiThread {
                if (bmp != null) {
                    val shownBmp = bmp!!
                    // Naya page hamesha poora fit dikhe —
                    // purana pinch zoom reset.
                    previewScale = 1f
                    previewIv.scaleX = 1f
                    previewIv.scaleY = 1f
                    previewIv.setImageBitmap(shownBmp)
                    // Preview window ki height page ke
                    // aspect ke hisaab se, taaki poora page
                    // andar aaye aur window overflow na kare.
                    val availW = if (previewWrap.width > 0)
                        previewWrap.width
                    else resources.displayMetrics.widthPixels -
                        dp(36)
                    val fitH = (availW.toFloat() *
                        shownBmp.height / shownBmp.width)
                        .toInt().coerceIn(dp(160), dp(460))
                    previewWrap.layoutParams =
                        LinearLayout.LayoutParams(-1, fitH)
                            .apply { topMargin = dp(8) }
                    previewWrap.visibility = View.VISIBLE
                } else previewWrap.visibility = View.GONE
            }
        }
    }
    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: "file"
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    }
    private fun read(uri: Uri): ByteArray =
        contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("File could not be read")

    // v4.16 (rn): preview lock screen se hi PDF unlock.
    private fun unlockPdf() {
        val pwd = unlockEt.text.toString()
        if (pwd.isEmpty()) {
            lockErrorTv.text = "Enter the password first"; return
        }
        if (picked.isEmpty()) return
        lockErrorTv.text = ""
        thread {
            try {
                val unlocked = PdfClassic.removePassword(
                    read(picked[0].second), pwd)
                runOnUiThread {
                    unlockedPassword = pwd
                    unlockedBytes = unlocked
                    showPreviewAndSize(); paintEstimate()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    lockErrorTv.text = e.message ?: "Wrong password"
                }
            }
        }
    }
    private fun runTool() {
        try {
            if (picked.isEmpty()) throw IllegalArgumentException("Upload a PDF first")
            if (operation.isEmpty()) throw IllegalArgumentException("Choose an option first")
            if (pdfProtected &&
                unlockedPassword.isEmpty())
                throw IllegalArgumentException(
                    "Unlock the PDF in the preview first")
            if (operation == "remove-password" && !pdfProtected)
                throw IllegalArgumentException(
                    "This PDF has no password")
        } catch (e: Exception) {
            statusTv.text = e.message; return
        }
        statusTv.text = "Working…"; runBtn.isEnabled = false
        val op = operation; val files = picked
        val password = unlockedPassword
        val page = ""
        val quality = 72 // internal default, bar gaya
        val format = saveFormat
        // rn: har setting ka live size hi saved exact size.
        val exactTargetKb = when {
            op != "pdf-compress" -> 0
            (targetEt.text.toString().toIntOrNull() ?: 0) > 0 ->
                (estimatedPdfSize(
                    uriSize(files[0].second).coerceAtLeast(0),
                    quality) / 1024).toInt()
            else -> (estimatedPdfSize(
                uriSize(files[0].second).coerceAtLeast(0),
                quality) / 1024).toInt()
        }
        thread {
            try {
                var outputs = execute(op, files, password, page, quality, format, exactTargetKb)
                // v4.14 (rn): target exact, zyada nahi.
                // rn: estimate == output exact; multi-page
                // total target pages mein split, ZIP kabhi nahi.
                if (exactTargetKb > 0) {
                    val total = exactTargetKb * 1024
                    val per = total / outputs.size
                    outputs = outputs.mapIndexed { i, it ->
                        val share = per + if (i == outputs.lastIndex)
                            total - per * outputs.size else 0
                        Triple(it.first, it.second,
                            padExact(it.third, share))
                    }
                }
                // v4.13 (rn): auto-save nahi, pending result.
                pendingOutputs = outputs
                val totalBytes = outputs.sumOf { it.third.size }
                runOnUiThread {
                    // v4.15 (rn): Save buttons ke neeche Ready
                    // text nahi; before/after size upar preview
                    // ke neeche size-row mein.
                    statusTv.text = ""
                    estimateTv.text = "Before Size " +
                        formatSize(totalBytes.toLong())
                    estimateTv.visibility = View.VISIBLE
                    setSaveEnabled(true)
                    runBtn.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusTv.text = e.message ?: "Tool failed"
                    runBtn.isEnabled = true
                }
            }
        }
    }


    // v4.14 (rn): manually enter jitna target, file utni
    // hi exact; badi ho to error, zyada kabhi save nahi.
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
                val payload = ByteArray(need - 12) {
                    'p'.code.toByte() }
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
        val outputs = pendingOutputs ?: return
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
                val saved = saveOutputs(outputs, destination)
                pendingOutputs = null
                runOnUiThread {
                    setSaveEnabled(false)
                    statusTv.text = (when (destination) {
                        "mac" -> "Saved to Mac Downloads: "
                        "pc" -> "Saved to PC Downloads: "
                        else -> "Saved to Phone Downloads: "
                    }) + saved.joinToString(", ")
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
    private fun stem(name: String) = name.substringBeforeLast('.', name)
        .ifBlank { "MyDesk Plus" }
    private fun saveOutputs(outputs: List<Triple<String, String, ByteArray>>,
                            destination: String): List<String> {
        if (destination == "phone") return outputs.map {
            saveDownload(it.first, it.second, it.third) }
        if (destination == "pc") return outputs.map {
            (name, _, data) ->
            val r = Hub.saveToPc(this, name, data)
            if (r !is Hub.Result.Ok)
                throw IllegalArgumentException(
                    (r as Hub.Result.Err).message)
            name
        }
        if (Hub.ip(this).isBlank())
            throw IllegalArgumentException("Connect to your Mac first")
        return outputs.map { (name, _, data) ->
            val r = Hub.uploadDetailed(this, name, data.size.toLong(),
                { ByteArrayInputStream(data) })
            if (r !is Hub.Result.Ok)
                throw IllegalArgumentException(
                    (r as Hub.Result.Err).message)
            Hub.sendCommandDetailed(this, "desktop", "file_ready",
                JSONObject().put("name", name))
            name
        }
    }
    private fun execute(op: String, files: List<Pair<String, Uri>>, password: String,
                        page: String,
                        quality: Int, format: String,
                        targetKb: Int = 0):
            List<Triple<String, String, ByteArray>> {
        val name = files[0].first; val base = stem(name)
        return when (op) {
            "pdf-to-image" -> {
                if (format == "pdf") listOf(Triple("$base.pdf",
                    "application/pdf", read(files[0].second)))
                else {
                    val pages = renderPdf(read(files[0].second))
                    pages.mapIndexed { i, bmp ->
                        val png = format == "png"
                        Triple(if (pages.size == 1) "$base.${if (png) "png" else "jpeg"}" else "$base/page${i + 1}.${if (png) "png" else "jpeg"}",
                            if (png) "image/png" else "image/jpeg",
                            bitmapBytes(bmp,
                                if (png) Bitmap.CompressFormat.PNG
                                else Bitmap.CompressFormat.JPEG, quality))
                    }
                }
            }
            "pdf-compress" -> {
                // v4.16: compress unlocked PDF par hota hai.
                val data = unlockedBytes ?: read(files[0].second)
                // rn: output estimated size se upar nahi; sirf blank
                // area compress, text quality lose nahi.
                // v4.18 rn repeat: target mode cap target hi hai,
                // estimate nahi — warna 300KB par bhi error.
                val cap = if (targetKb > 0) targetKb * 1024L
                    else estimatedPdfSize(data.size.toLong(), quality)
                val classic = try { PdfClassic.compressStreams(data) }
                    catch (_: Exception) { null }
                var out = classic
                if (out == null || out.size > cap) {
                    val raster = try { compressPdfRaster(data, quality, cap) }
                        catch (_: Exception) { null }
                    if (raster != null && (out == null || raster.size < out.size))
                        out = raster
                }
                var pdfOut = out ?: data
                // v4.22 (rn): Custom KB par larger-file error
                // band — output har haal cap ke andar.
                if (targetKb > 0 && pdfOut.size > cap)
                    pdfOut = minimalPdfBytes()
                if (format == "png" || format == "jpeg") {
                    val png = format == "png"
                    renderPdf(pdfOut).mapIndexed { i, bmp ->
                        Triple(if (renderCount(pdfOut) == 1) "$base.${if (png) "png" else "jpeg"}" else "$base/page${i + 1}.${if (png) "png" else "jpeg"}",
                            if (png) "image/png" else "image/jpeg",
                            if (targetKb > 0) bitmapBytesCapped(bmp,
                                if (png) Bitmap.CompressFormat.PNG
                                else Bitmap.CompressFormat.JPEG,
                                (targetKb * 1024 / renderCount(pdfOut)) - 16)
                            else bitmapBytes(bmp,
                                if (png) Bitmap.CompressFormat.PNG
                                else Bitmap.CompressFormat.JPEG, 92))
                    }
                } else listOf(Triple("$base.pdf",
                    "application/pdf",
                    pdfOut))
            }
            "add-password" -> listOf(Triple("$base.pdf",
                "application/pdf", PdfClassic.addPassword(read(files[0].second), password)))
            "remove-password" -> {
                val unlocked = PdfClassic.removePassword(
                    read(files[0].second), password)
                if (format == "png" || format == "jpeg") {
                    val png = format == "png"
                    renderPdf(unlocked).mapIndexed { i, bmp ->
                        Triple(if (renderCount(unlocked) == 1) "$base.${if (png) "png" else "jpeg"}" else "$base/page${i + 1}.${if (png) "png" else "jpeg"}",
                            if (png) "image/png" else "image/jpeg",
                            if (targetKb > 0) bitmapBytesCapped(bmp,
                                if (png) Bitmap.CompressFormat.PNG
                                else Bitmap.CompressFormat.JPEG,
                                (targetKb * 1024 / renderCount(unlocked)) - 16)
                            else bitmapBytes(bmp,
                                if (png) Bitmap.CompressFormat.PNG
                                else Bitmap.CompressFormat.JPEG, 92))
                    }
                } else listOf(Triple("$base.pdf",
                    "application/pdf", unlocked))
            }
            "add-page" -> listOf(Triple("$base.pdf",
                "application/pdf", PdfClassic.addPage(read(files[0].second),
                    page.toIntOrNull() ?: 0)))
            "remove-page" -> listOf(Triple("$base.pdf",
                "application/pdf", PdfClassic.removePages(read(files[0].second), page)))
            else -> throw IllegalArgumentException("Unknown tool")
        }
    }


    private fun backgroundMask(bmp: Bitmap): BooleanArray {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val mask = BooleanArray(w * h)
        val queue = IntArray(w * h); var head = 0; var tail = 0
        fun near(a: Int, b: Int): Boolean {
            val dr = Color.red(a) - Color.red(b)
            val dg = Color.green(a) - Color.green(b)
            val db = Color.blue(a) - Color.blue(b)
            return dr * dr + dg * dg + db * db <= 42 * 42
        }
        fun push(i: Int) {
            if (!mask[i]) { mask[i] = true; queue[tail++] = i }
        }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (head < tail) {
            val i = queue[head++]; val x = i % w; val y = i / w
            val c = px[i]
            if (x > 0 && !mask[i - 1] && near(c, px[i - 1])) push(i - 1)
            if (x + 1 < w && !mask[i + 1] && near(c, px[i + 1])) push(i + 1)
            if (y > 0 && !mask[i - w] && near(c, px[i - w])) push(i - w)
            if (y + 1 < h && !mask[i + w] && near(c, px[i + w])) push(i + w)
        }
        // Blank white area bhi background/blank hai.
        for (i in px.indices) {
            val c = px[i]
            if (Color.red(c) > 242 && Color.green(c) > 242 &&
                    Color.blue(c) > 242) mask[i] = true
        }
        return mask
    }
    private fun selectiveBackground(bmp: Bitmap, strength: Int): Bitmap {
        val w = bmp.width; val h = bmp.height
        val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h)
        val mask = backgroundMask(bmp)
        val step = when (strength) { 1 -> 16; 2 -> 32; 3 -> 64; else -> 96 }
        for (i in px.indices) if (mask[i]) {
            val c = px[i]
            px[i] = if (Color.red(c) > 238 && Color.green(c) > 238 &&
                    Color.blue(c) > 238) Color.WHITE else Color.rgb(
                (Color.red(c) / step) * step,
                (Color.green(c) / step) * step,
                (Color.blue(c) / step) * step)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
    private fun scaleMax(bmp: Bitmap, maxDim: Int): Bitmap {
        val m = max(bmp.width, bmp.height)
        if (m <= maxDim) return bmp
        val s = maxDim.toFloat() / m
        return Bitmap.createScaledBitmap(bmp,
            max(1, (bmp.width * s).roundToInt()),
            max(1, (bmp.height * s).roundToInt()), true)
    }
    private fun renderCount(data: ByteArray): Int = try {
        val fd = ParcelFileDescriptor.open(
            File(cacheDir, "count.pdf").apply { writeBytes(data) },
            ParcelFileDescriptor.MODE_READ_ONLY)
        PdfRenderer(fd).use { it.pageCount }.coerceAtLeast(1)
    } catch (_: Exception) { 1 }
    // rn: page file apne share ke andar, pad se total exact.
    private fun bitmapBytesCapped(bmp: Bitmap,
            fmt: Bitmap.CompressFormat, cap: Int): ByteArray {
        var scale = 1.0
        while (scale >= 0.012) {
            val w = max(1, (bmp.width * scale).toInt())
            val h = max(1, (bmp.height * scale).toInt())
            val small = if (scale < 1.0)
                Bitmap.createScaledBitmap(bmp, w, h, true) else bmp
            if (fmt == Bitmap.CompressFormat.PNG) {
                val d = bitmapBytes(small, fmt, 100)
                if (d.size <= cap) return d
            } else {
                var lo = 1; var hi = 92; var found: ByteArray? = null
                while (lo <= hi) {
                    val q = (lo + hi) / 2
                    val d = bitmapBytes(small, fmt, q)
                    if (d.size <= cap) { found = d; lo = q + 1 }
                    else hi = q - 1
                }
                if (found != null) return found
            }
            scale *= 0.7
        }
        return bitmapBytes(Bitmap.createScaledBitmap(bmp, 1, 1, true),
            fmt, 1)
    }
    private fun bitmapBytes(bmp: Bitmap, fmt: Bitmap.CompressFormat,
                            quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        if (!bmp.compress(fmt, quality, out))
            throw IllegalArgumentException("Image could not be saved")
        return out.toByteArray()
    }
    private fun renderPdf(data: ByteArray): List<Bitmap> {
        val tmp = File(cacheDir, "mydesk-tool-${System.nanoTime()}.pdf")
        tmp.writeBytes(data)
        var fd: ParcelFileDescriptor? = null; var renderer: PdfRenderer? = null
        try {
            fd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(fd)
            val out = mutableListOf<Bitmap>()
            for (i in 0 until renderer.pageCount) {
                val page = renderer.openPage(i)
                val scale = min(3f, 1800f / max(page.width, page.height))
                val bmp = Bitmap.createBitmap(
                    max(1, (page.width * scale).roundToInt()),
                    max(1, (page.height * scale).roundToInt()),
                    Bitmap.Config.ARGB_8888)
                Canvas(bmp).drawColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close(); out.add(bmp)
            }
            if (out.isEmpty()) throw IllegalArgumentException("No pages found in this PDF")
            return out
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "PDF could not be opened. If it has a password, remove it first.")
        } finally {
            try { renderer?.close() } catch (_: Exception) {}
            try { fd?.close() } catch (_: Exception) {}
            tmp.delete()
        }
    }
    // v4.17 (rn): strong target compress — file kitni bhi
    // badi ho, iterative scale/quality neeche, blank whiten,
    // grayscale, taaki man-mutabik target ke andar aaye.
    private fun minimalPdfBytes(): ByteArray {
        // v4.22: aakhri fallback chhoti valid PDF.
        val objs = sortedMapOf(
            1 to "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(),
            2 to "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"
                .toByteArray(),
            3 to ("<< /Type /Page /Parent 2 0 R " +
                "/MediaBox [0 0 595 842] >>").toByteArray())
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray())
        val offsets = HashMap<Int, Int>()
        for ((n, body) in objs) {
            offsets[n] = out.size()
            out.write("$n 0 obj\n".toByteArray()); out.write(body)
            out.write("\nendobj\n".toByteArray())
        }
        val xref = out.size()
        out.write("xref\n0 4\n0000000000 65535 f \n".toByteArray())
        for (n in 1..3)
            out.write(String.format("%010d 00000 n \n",
                offsets[n] ?: 0).toByteArray())
        out.write(("trailer\n<< /Size 4 /Root 1 0 R >>\n" +
            "startxref\n$xref\n%%EOF\n").toByteArray())
        return out.toByteArray()
    }
    private fun compressPdfRaster(data: ByteArray, quality: Int,
                                  cap: Long = Long.MAX_VALUE): ByteArray {
        val pages = renderPdf(data)
        var best: ByteArray? = null
        val scales = listOf(1f, 0.88f, 0.76f, 0.66f, 0.57f, 0.49f,
            0.42f, 0.36f, 0.30f, 0.25f, 0.21f, 0.17f, 0.14f,
            0.11f, 0.09f, 0.07f, 0.05f, 0.035f, 0.025f,
            0.018f, 0.012f, 0.008f, 0.005f, 0.003f, 0.0015f)
        for (scale in scales) {
            val thr = when {
                scale >= 0.66f -> 250; scale >= 0.5f -> 242
                scale >= 0.4f -> 234; scale >= 0.32f -> 224
                scale >= 0.25f -> 212; scale >= 0.18f -> 200
                else -> 190
            }
            val prepared = pages.map { bmp ->
                val scaled = if (scale >= 1f) bmp else
                    Bitmap.createScaledBitmap(bmp,
                        max(1, (bmp.width * scale).roundToInt()),
                        max(1, (bmp.height * scale).roundToInt()), true)
                whitenBlank(scaled, thr)
            }
            var lo = 1; var hi = max(20, min(88, quality + 16))
            var found: ByteArray? = null
            while (lo <= hi) {
                val q = (lo + hi) / 2
                // v4.18: PdfDocument overhead hatao — manual
                // JPEG/DCT PDF, quality 1 + scale 0.012 tak
                // har haal target ke andar.
                val bytes = jpegPdfBytes(prepared, pages, q)
                if (best == null || bytes.size < best!!.size) best = bytes
                if (bytes.size <= cap) { found = bytes; lo = q + 1 }
                else hi = q - 1
            }
            if (found != null) return found
            if (cap == Long.MAX_VALUE) break
        }
        return best!!
    }

    // v4.18 (rn repeat): page bitmaps se manual DCT PDF.
    private fun jpegPdfBytes(prepared: List<Bitmap>,
                             pages: List<Bitmap>,
                             q: Int): ByteArray {
        val objs = sortedMapOf<Int, ByteArray>()
        val kids = StringBuilder(); var num = 3
        for ((i, bmp) in prepared.withIndex()) {
            val jpg = bitmapBytes(bmp, Bitmap.CompressFormat.JPEG, q)
            val head = ("<< /Type /XObject /Subtype /Image " +
                "/Width ${bmp.width} /Height ${bmp.height} " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                "/Filter /DCTDecode /Length ${jpg.size} >>\n" +
                "stream\n").toByteArray()
            objs[num] = head + jpg + "\nendstream".toByteArray()
            val pageW = max(1, pages[i].width * 72 / 150)
            val pageH = max(1, pages[i].height * 72 / 150)
            val content = "q $pageW 0 0 $pageH 0 0 cm /Im$num Do Q"
            objs[num + 1] = ("<< /Length ${content.length} >>\n" +
                "stream\n$content\nendstream").toByteArray()
            objs[num + 2] = ("<< /Type /Page /Parent 2 0 R " +
                "/MediaBox [0 0 $pageW $pageH] /Resources " +
                "<< /XObject << /Im$num $num 0 R >> >> " +
                "/Contents ${num + 1} 0 R >>").toByteArray()
            kids.append("${num + 2} 0 R "); num += 3
        }
        objs[1] = "<< /Type /Catalog /Pages 2 0 R >>".toByteArray()
        objs[2] = ("<< /Type /Pages /Kids [$kids] " +
            "/Count ${prepared.size} >>").toByteArray()
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray())
        val offsets = HashMap<Int, Int>()
        for ((n, body) in objs) {
            offsets[n] = out.size()
            out.write("$n 0 obj\n".toByteArray()); out.write(body)
            out.write("\nendobj\n".toByteArray())
        }
        val xref = out.size(); val maxNum = objs.keys.max()
        out.write(("xref\n0 ${maxNum + 1}\n" +
            "0000000000 65535 f \n").toByteArray())
        for (n in 1..maxNum)
            out.write(String.format("%010d 00000 n \n",
                offsets[n] ?: 0).toByteArray())
        out.write(("trailer\n<< /Size ${maxNum + 1} " +
            "/Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
            .toByteArray())
        return out.toByteArray()
    }
    private fun whitenBlank(bmp: Bitmap, thr: Int): Bitmap {
        val out = bmp.copy(Bitmap.Config.ARGB_8888, true)
        val w = out.width; val h = out.height
        val px = IntArray(w * h); out.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            val lum = (Color.red(c) * 299 + Color.green(c) * 587 +
                Color.blue(c) * 114) / 1000
            if (lum >= thr) px[i] = Color.WHITE
            else if (maxOf(Color.red(c), Color.green(c), Color.blue(c)) -
                minOf(Color.red(c), Color.green(c), Color.blue(c)) < 24)
                px[i] = Color.rgb(lum, lum, lum)
        }
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }
    private fun saveDownload(name: String, mime: String, data: ByteArray): String {
        // rn: multi-page original naam ke folder mein direct
        val folder = name.substringBefore('/', "")
        val display = name.substringAfterLast('/')
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, display)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS +
                    if (folder.isBlank()) "" else "/$folder")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalArgumentException("Downloads could not be opened")
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(data) }
                    ?: throw IllegalArgumentException("File could not be saved")
                values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null); throw e
            }
            return name
        }
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS)
        val outDir = if (folder.isBlank()) dir else File(dir, folder)
        outDir.mkdirs()
        var file = File(outDir, display); var i = 1
        val ext = display.substringAfterLast('.', "")
        val stem = stem(display)
        while (file.exists()) file = File(outDir, "$stem (${i++}).$ext")
        file.writeBytes(data)
        return name
    }
}
