package com.rn.twindesk

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Tools screen (rn, 28 Dec 2026): main tab bar mein
 * sirf Dashboard, Tools, Settings bache hain —
 * Browser, AI, Devices, Social, Files tab aur
 * Voice Control permanently delete hain, isliye
 * yahan sirf Tools category ka content hai.
 * Wahi teen-tab wali ek bar is screen ke upar bhi
 * hai (search/header wali jagah ke neeche wali
 * MainActivity bar jaisi), neeche duplicate bar
 * nahi. Swipe se window/tab nahi badalta (rn) —
 * sirf tab tap ya system back.
 * PDF/Image offline aur disconnected par bhi
 * chalte hain.
 */
class ToolsHubActivity : Activity() {
    private val bg: Int get() = AppTheme.bg(this@ToolsHubActivity)
    private val card: Int get() = AppTheme.card(this@ToolsHubActivity)
    private val card2: Int get() = AppTheme.card2(this@ToolsHubActivity)
    private val ink: Int get() = AppTheme.ink(this@ToolsHubActivity)
    private val muted: Int get() = AppTheme.muted(this@ToolsHubActivity)

    private fun dp(v: Int) =
        (v * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, r: Int, stroke: Int = 0) =
        GradientDrawable().apply {
            setColor(fill); cornerRadius = dp(r).toFloat()
            if (stroke != 0) setStroke(dp(1), stroke)
        }

    private fun label(t: String, size: Float, color: Int,
                      bold: Boolean = false) =
        TextView(this).apply {
            text = t; textSize = size; setTextColor(color)
            includeFontPadding = true
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun toolCard(iconRes: Int, title: String,
                         sub: String, open: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(card, 20,
                AppTheme.strokeSoft(this@ToolsHubActivity))
            setPadding(dp(16), dp(16), dp(16), dp(16))
            isClickable = true
            contentDescription = title
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(14) }
            setOnClickListener { open() }
            addView(ImageView(this@ToolsHubActivity).apply {
                setImageResource(iconRes)
                layoutParams =
                    LinearLayout.LayoutParams(dp(52), dp(52))
            })
            addView(LinearLayout(this@ToolsHubActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { leftMargin = dp(14) }
                addView(label(title, 19f, ink, true))
                addView(label(sub, 12.5f, muted).apply {
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(2) }
                })
            })
            addView(label("›", 26f, muted, true).apply {
                gravity = Gravity.CENTER
                background = rounded(card2, 14,
                    AppTheme.stroke(this@ToolsHubActivity))
                setPadding(dp(12), dp(4), dp(12), dp(6))
            })
        }

    private fun goDashboard() = goMain(null)

    // Dashboard / Settings tab: MainActivity ke usi
    // window/section mein khulega.
    private fun goMain(extra: String?) {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (extra != null) intent.putExtra(extra, true)
        startActivity(intent)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    // Khuli hui category: ab sirf Tools hai.
    private var category = "tools"
    private lateinit var titleTv: TextView
    private lateinit var content: LinearLayout
    private lateinit var navHost: LinearLayout
    private var connPill: TextView? = null
    private var searchBoxView: EditText? = null
    private val searchHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private var searchDebounce: Runnable? = null

    // Header MainActivity jaisa hi (rn design):
    // logo, "MyDesk Plus by RN", Mac/PC pill,
    // Encrypted pill, search bar, phir tab bar —
    // Dashboard se Tools aane par screen na badle
    // jaisi lage. Search live results kholta hai.
    private fun buildHeader(): LinearLayout {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(16), dp(8), dp(16), dp(2))
        }
        topRow.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            contentDescription = "MyDesk Plus logo"
            layoutParams =
                LinearLayout.LayoutParams(dp(34), dp(34))
        })
        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        meta.addView(label("MyDesk Plus by RN", 14.5f,
            ink, true).apply {
            maxLines = 1
            ellipsize =
                android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
        })
        // Plain text, pill nahi (rn final design).
        connPill = label("", 10f, muted).apply {
            maxLines = 1
            ellipsize =
                android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            layoutParams =
                LinearLayout.LayoutParams(-2, -2)
                    .apply { topMargin = dp(3) }
        }
        meta.addView(connPill)
        topRow.addView(meta,
            LinearLayout.LayoutParams(0, -2, 1f)
                .apply { leftMargin = dp(8) })
        topRow.addView(label(
            "\uD83D\uDD12 End-to-End Encrypted", 9.5f,
            AppTheme.green(this), true).apply {
            maxLines = 1
            ellipsize =
                android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER
            contentDescription = "End-to-End Encrypted"
            layoutParams =
                LinearLayout.LayoutParams(-2, -2)
                    .apply {
                        leftMargin = dp(6)
                        topMargin = dp(2)
                    }
        })
        header.addView(topRow)
        val searchBox = EditText(this).apply {
            hint = "Search file & settings"
            contentDescription = "Search file & settings"
            setTextColor(ink); setHintTextColor(muted)
            textSize = 12f; maxLines = 1
            background = rounded(card, 22,
                AppTheme.stroke(this@ToolsHubActivity))
            setPadding(dp(10), dp(9), dp(8), dp(9))
            val searchIcon = getDrawable(
                android.R.drawable.ic_menu_search)
            searchIcon?.mutate()?.setTint(muted)
            setCompoundDrawablesWithIntrinsicBounds(
                searchIcon, null, null, null)
            compoundDrawablePadding = dp(5)
            inputType =
                android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod
                .EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == android.view.inputmethod
                        .EditorInfo.IME_ACTION_SEARCH) {
                    openSearch(text.toString()); true
                } else false
            }
            addTextChangedListener(
                object : android.text.TextWatcher {
                    override fun beforeTextChanged(
                        s: CharSequence?, a: Int,
                        b: Int, c: Int) {}
                    override fun onTextChanged(
                        s: CharSequence?, a: Int,
                        b: Int, c: Int) {}
                    override fun afterTextChanged(
                        s: android.text.Editable?) {
                        val q = s?.toString().orEmpty()
                        searchDebounce?.let {
                            searchHandler
                                .removeCallbacks(it) }
                        if (!LiveSearch.shouldSearch(q))
                            return
                        val runnable = Runnable {
                            openSearch(q) }
                        searchDebounce = runnable
                        searchHandler.postDelayed(runnable,
                            LiveSearch.DEBOUNCE_MS)
                    }
                })
        }
        // Search tab+search ek bar ke andar
        // (paintNav), alag row nahi (rn final).
        searchBoxView = searchBox
        paintConnPill()
        return header
    }

    private fun paintConnPill() {
        val pill = connPill ?: return
        val mac = AppState.connected
        val pc = AppState.pcConnected
        pill.text = when {
            mac && pc -> "● Mac online · PC online"
            mac -> "● Mac online · PC offline"
            pc -> "● PC online · Mac offline"
            else -> "○ Mac offline · PC offline"
        }
        pill.setTextColor(when {
            mac && pc ->
                AppTheme.greenInk(this)
            !mac && !pc ->
                AppTheme.dangerInk(this)
            else -> muted
        })
        // Plain text: pill background nahi.
    }

    private fun openSearch(raw: String) {
        val q = raw.trim()
        if (q.isBlank()) return
        searchDebounce?.let {
            searchHandler.removeCallbacks(it) }
        // Results MainActivity ki isi-window wali
        // live search mein khulte hain.
        startActivity(Intent(this,
            MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("open_search", q))
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onResume() {
        super.onResume()
        paintConnPill()
    }

    private fun categoryTitle(key: String): String =
        BottomNav.TABS.firstOrNull { it.first == key }
            ?.second ?: "Tools"

    // Teen-tab bar dobara banao taaki active Tools
    // tab sahi highlight ho.
    private fun paintNav() {
        if (!::navHost.isInitialized) return
        navHost.removeAllViews()
        navHost.addView(BottomNav.build(this, category,
            searchBoxView) { key ->
            when (key) {
                "dashboard" -> goDashboard()
                "settings" -> goMain("open_settings")
                else -> showCategory(key)
            }
        })
    }

    private fun remote(mode: String) {
        startActivity(Intent(this,
            RemoteToolsActivity::class.java)
            .putExtra("mode", mode))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppTheme.applyWindow(this@ToolsHubActivity)
        // Main tab bar se jo category aayi wahi khule;
        // delete hue tab ki purani key aaye to Tools.
        val wanted = intent.getStringExtra("category")
        if (wanted in BottomNav.CATEGORIES)
            category = wanted!!
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(20))
            setBackgroundColor(bg)
            // ScrollView ke andar poori chaudaai pakki:
            // wrap-content par card sikud/blank na hon.
            layoutParams =
                android.widget.FrameLayout.LayoutParams(-1, -2)
        }
        titleTv = label(categoryTitle(category), 26f,
            ink, true)
        col.addView(titleTv)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        col.addView(content)
        showCategory(category)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }
        // Teen-tab bar screen ke upar (rn, 28 Dec
        // 2026): MainActivity mein search bar ke
        // neeche wali bar jaisi hi, yahan content ke
        // upar. Neeche duplicate bar nahi hai.
        root.addView(buildHeader())
        navHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(navHost)
        paintNav()
        // Upar wala section slide hokar aaye, tab bar
        // fixed rahe (hile nahi).
        val contentScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setBackgroundColor(bg); addView(col)
        }
        root.addView(contentScroll,
            LinearLayout.LayoutParams(-1, 0, 1f))
        contentScroll.post {
            contentScroll.translationX =
                contentScroll.width.toFloat()
            // Animation cancel/end dono par translation
            // pakka 0: content screen ke bahar atka reh
            // kar category blank kabhi na dikhe.
            contentScroll.animate().translationX(0f)
                .setDuration(220)
                .withEndAction {
                    contentScroll.translationX = 0f }
                .start()
        }
        setContentView(root)
    }

    // Category ka content: ab sirf Tools. Delete hue
    // tab ki key yahan kabhi content nahi kholti.
    private fun showCategory(key: String) {
        if (key !in BottomNav.CATEGORIES) return
        category = key
        if (::titleTv.isInitialized)
            titleTv.text = categoryTitle(key)
        paintNav()
        if (!::content.isInitialized) return
        content.removeAllViews()
        // tools
        content.addView(toolCard(
            android.R.drawable.ic_menu_edit,
            "OCR — Photo & PDF to Text",
            "Read text from a photo or PDF on " +
                "this phone; Copy saves it " +
                "as a synced note") {
            remote("ocr") })
        content.addView(toolCard(
            android.R.drawable.ic_menu_edit,
            "Notes",
            "Notes sync with the connected " +
                "Mac/PC over local network " +
                "— no cloud") {
            remote("notes") })
        content.addView(toolCard(
            R.drawable.pdf_symbol, "PDF Tool",
            "Compress PDF to your Custom " +
                "KB size — works offline") {
            startActivity(Intent(this,
                ToolsActivity::class.java)
                .putExtra("mode", "pdf")) })
        content.addView(toolCard(
            R.drawable.image_symbol,
            "Image Tool",
            "Compress images " +
                "to Custom KB — works " +
                "offline") {
            startActivity(Intent(this,
                ImageToolActivity::class.java)) })
    }
}
