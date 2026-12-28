package com.rn.twindesk

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.app.NotificationManager
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.text.InputType
import android.view.*
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.core.content.FileProvider
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlin.concurrent.thread

open class MainActivity : Activity() {
    companion object {
        // Shelf overlay WindowManager se juda hai, activity se
        // nahi (rn repeat: sirf app open par work karta tha).
        // Activity band/home ho jaye, shelf doosri app/home
        // par bhi rehti hai; shake service yahin se band kare.
        @Volatile var dropOverlayView: View? = null
        @Volatile var dropOverlayOwner: MainActivity? = null
        fun isDropOverlayShowing(): Boolean =
            dropOverlayView?.parent != null
        fun closeDropOverlay(ctx: Context): Boolean {
            val v = dropOverlayView ?: return false
            try {
                (ctx.getSystemService(Context.WINDOW_SERVICE)
                    as WindowManager).removeView(v)
            } catch (_: Exception) {}
            dropOverlayView = null
            dropOverlayOwner?.let {
                it.stopDropLiveRefresh()
                it.dropList = null; it.dropStatus = null }
            dropOverlayOwner = null
            Hub.prefs(ctx).edit()
                .putBoolean("drop_open", false).apply()
            return true
        }
        fun refreshDropOverlay() {
            // Picker se file add par shelf mein show na hona
            // (rn repeat): ek hi refresh kabhi prefs likhne
            // se pehle chal jaata tha. Ab turant + thodi der
            // baad dobara, dono baar prefs se taaza padho.
            val o = dropOverlayOwner ?: return
            for (delay in longArrayOf(0L, 350L)) {
                o.handler.postDelayed({
                    o.dropLoaded = false
                    o.dropItems.clear()
                    o.dropSelected.clear(); o.dropSelectMode = false
                    o.loadDrop(); o.paintDrop()
                }, delay)
            }
        }
    }
    // Theme rang AppTheme se (Dark/Light, v6.05 rn) —
    // getter isliye taaki har baar current choice mile.
    private val BG: Int get() = AppTheme.bg(this@MainActivity)
    private val CARD: Int get() = AppTheme.card(this@MainActivity)
    private val CARD2: Int get() = AppTheme.card2(this@MainActivity)
    private val INK: Int get() = AppTheme.ink(this@MainActivity)
    private val MUTED: Int get() = AppTheme.muted(this@MainActivity)
    private val TEAL: Int get() = AppTheme.teal(this@MainActivity)
    private val BLUE: Int get() = AppTheme.blue(this@MainActivity)
    private val GREEN: Int get() = AppTheme.green(this@MainActivity)
    private val AMBER: Int get() = AppTheme.amber(this@MainActivity)
    private val RED: Int get() = AppTheme.red(this@MainActivity)

    // Dashboard/Settings ScrollView hain, Browser page
    // FrameLayout — isliye common type View (CI fix:
    // List<ScrollView> par browserPage assign nahi hota tha).
    private lateinit var pages: List<View>
    private var pageIdx = 0
    private var prevPageIdx = 0
    private lateinit var connPill: TextView
    private lateinit var connectPanel: LinearLayout
    private lateinit var connectActions: LinearLayout
    private lateinit var connectTitle: TextView
    private lateinit var connectSub: TextView
    private lateinit var connectHint: TextView
    private lateinit var connectBtn: Button
    private lateinit var pairCodeInput: EditText
    private lateinit var pairCodeBtn: Button
    // Code verify chalte waqt dobara tap / slot badal
    // kar purana code doosre slot par na jaye.
    private var pairCodeBusy = false
    private var pairCodeSlot = "mac"
    private var headerLogo: ImageView? = null
    private var connectPanelOpen = false
    private var macLocked = false
    private var pcLocked = false
    private var pollCount = 0
    private lateinit var macCard: LinearLayout
    private lateinit var macNameTv: TextView
    private lateinit var macSubTv: TextView
    private lateinit var batteryPill: TextView
    private lateinit var storagePill: TextView
    private var macWifiBtn: ImageButton? = null
    private var macBtBtn: ImageButton? = null
    private lateinit var internetPill: TextView
    private lateinit var transferCancelBtn: Button
    // Dashboard (v6.03 design, v6.05 naam): left PC, link
    // symbol centre, right Mac. PC abhi paired nahi hai,
    // isliye PC hamesha saaf Offline dikhta hai.
    private var selectedDevice = "mac" // "mac" | "pc"
    private var pickDest = "mac"
    // rn (27 Dec 2026, 1.0.8): Settings me Mac / Windows
    // PC ke alag on/off — off wala dashboard par dikhe hi
    // nahi. Prefs me save, app band karke kholne par yaad.
    private fun showMac(): Boolean =
        AppState.getBool(this, "show_mac", true)
    private fun showPc(): Boolean =
        AppState.getBool(this, "show_pc", true)
    private fun noDeviceShown(): Boolean =
        !showMac() && !showPc()
    // Selected device hide ho jaye to dusra visible
    // device select ho; dono hide hon to selection waisa
    // hi rahe (dashboard saaf message dikhayega).
    private fun ensureVisibleSelection() {
        if (selectedDevice == "mac" && !showMac() && showPc())
            selectedDevice = "pc"
        else if (selectedDevice == "pc" && !showPc() &&
            showMac()) selectedDevice = "mac"
    }
    private var meshSignature = ""
    // Swipe se window/tab nahi badalta (rn, 28 Dec
    // 2026): Dashboard right-to-left swipe delete.
    private lateinit var pcNode: LinearLayout
    private lateinit var macNode: LinearLayout
    private lateinit var deviceRow: LinearLayout
    private lateinit var linkCol: LinearLayout
    private lateinit var activeHeadRow: LinearLayout
    private lateinit var sendRow: LinearLayout
    private lateinit var noDeviceTv: TextView
    private var macLinkIv: ImageView? = null
    private var pcLinkIv: ImageView? = null
    private lateinit var pcNodeSub: TextView
    private lateinit var pcNodePill: TextView
    private lateinit var pcBadge: TextView
    private lateinit var macNodeName: TextView
    private lateinit var macNodeSub: TextView
    private lateinit var macBadge: TextView
    private lateinit var pcNodeName: TextView
    private lateinit var macStatsHost: LinearLayout
    private lateinit var pcStatsHost: LinearLayout
    private lateinit var topControlRow: LinearLayout
    private lateinit var topDynamicHost: LinearLayout
    private lateinit var controlsHost: LinearLayout
    private lateinit var primaryHost: LinearLayout
    private lateinit var sendFilesBtn: Button
    private lateinit var sendPhotoBtn: Button
    private lateinit var pcStoragePill: TextView
    private var pcPollBusy = false
    private var pcFailCount = 0
    private var pcLastOkAt = 0L
    private var pcLastStatsAt = 0L
    private val pcLatencySamples = mutableListOf<Long>()
    private var clipSwitch: Switch? = null
    private var dndSwitch: Switch? = null
    private var dndSub: TextView? = null
    private var connDevicesSub: TextView? = null
    private var tabBarView: View? = null
    // Status box (rn, 28 Dec 2026: "Live Activity"
    // label delete): page ke neeche compact original
    // size; badi activity par automatic bada, khatam
    // hote hi wapas compact (LiveActivityBar). File
    // received/sent par tap se file khulti hai.
    private var liveBarView: LinearLayout? = null
    private var liveBarTextTv: TextView? = null
    private var liveBarExpanded = false
    private var liveBarLastText: String? = null
    private var liveBarAnimator:
        android.animation.ValueAnimator? = null
    // Universal Search live typing (rn v1.0.9):
    // header me type karte hi debounce par results.
    private var universalSearchDebounce: Runnable? = null
    // Same-window live search (rn, 28 Dec 2026):
    // results header ke neeche isi window mein,
    // nayi screen/activity nahi khulti.
    private var searchBoxView: EditText? = null
    private var searchPanelView: ScrollView? = null
    private var searchResultsCol: LinearLayout? = null
    private var searchStatusTv: TextView? = null
    private var searchActive = false
    @Volatile private var inlineSearchSeq = 0
    private val inlineSearchListener: () -> Unit = {
        if (searchActive) runOnUiThread {
            paintInlineSearch() }
    }
    private var lastLiveSearchQuery = ""
    private var lastLiveSearchAt = 0L
    // Settings search result -> usi option tak scroll
    // + highlight (rn v1.0.9).
    private val settingsRows =
        mutableMapOf<String, LinearLayout>()
    private var settingsScroll: ScrollView? = null
    private var highlightedSettingRow: LinearLayout? = null
    private var headerView: View? = null
    private var tabBarHost: LinearLayout? = null
    private var speechVoice: SpeechVoice? = null
    private var wakeListener: WakeListener? = null
    private var browserSection: BrowserSection? = null
    private var browserHost: FrameLayout? = null
    private var aboutDlg: AlertDialog? = null
    private var aboutStatusTv: TextView? = null
    private var devicesDlg: AlertDialog? = null
    private var devicesDetailTv: TextView? = null
    private var suppressSwitch = false
    private var pendingCameraUri: Uri? = null
    private var pendingCameraFile: File? = null
    private var pendingCameraName: String = ""
    private lateinit var muteBtn: Button
    private var updateTv: TextView? = null
    private var updateProgressBar: ProgressBar? = null
    private var notifStatusTv: TextView? = null
    private var secondMonitorStatusTv: TextView? = null
    private var bluetoothStatusTv: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private val stateListener: () -> Unit = { refreshUi() }
    @Volatile private var browserTabHandling = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    // Mac Wi-Fi/Bluetooth symbol (rn screenshot): Bluetooth
    // on patla dotted dikhta tha, Wi-Fi jaisa mota nahi.
    // Dono ek hi mote shape par rang se: on = hara,
    // off = dark mein safed, light mein kaala.
    private fun paintRadioIcons() {
        val night = AppTheme.isDark(this@MainActivity)
        val offColor = if (night) Color.WHITE else Color.BLACK
        val green = Color.parseColor("#22C55E")
        val pc = selectedDevice == "pc"
        val wifiOn = Hub.prefs(this)
            .getBoolean(if (pc) "pc_wifi_on" else "mac_wifi_on", true)
        val btOn = Hub.prefs(this)
            .getBoolean(if (pc) "pc_bt_on" else "mac_bt_on", true)
        macWifiBtn?.apply {
            setImageResource(R.drawable.wifi_off)
            setColorFilter(if (wifiOn) green else offColor)
        }
        macBtBtn?.apply {
            // Proper Bluetooth glyph (vector), tint se
            // on = green, off = white/black. Purani PNG
            // Wi-Fi ke bagal dikhti hi nahi thi (rn).
            setImageResource(R.drawable.ic_bluetooth)
            setColorFilter(if (btOn) green else offColor)
        }
    }
    private fun rounded(fill: Int, r: Int = 18, stroke: Int = 0,
                        strokeWidth: Int = 1) =
        GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(r).toFloat()
        if (stroke != 0) setStroke(dp(strokeWidth), stroke)
    }
    private fun label(t: String, size: Float = 14f, color: Int = INK, bold: Boolean = false) =
        TextView(this).apply {
            text = t; textSize = size; setTextColor(color)
            includeFontPadding = true
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
    private fun btn(t: String, primary: Boolean = false, click: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 14f
        setTextColor(if (primary) AppTheme.onPrimary(this@MainActivity) else INK)
        background = rounded(if (primary) TEAL else CARD2, 14, AppTheme.stroke(this@MainActivity))
        setPadding(dp(10), dp(8), dp(10), dp(8))
        setOnClickListener { click() }
    }
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CARD, 22, AppTheme.strokeSoft(this@MainActivity))
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) }
    }
    private fun row(vararg views: View, weights: List<Float>? = null, gap: Int = 8) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        views.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(
                if (weights != null) 0 else -2, -2, weights?.getOrNull(i) ?: 0f).apply {
                if (i > 0) leftMargin = dp(gap)
            })
        }
    }
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    private fun live(msg: String) { AppState.setLiveStatus(msg); refreshUi() }
    private fun liveHold(msg: String) {
        AppState.setLiveStatus(msg, hold = true); refreshUi()
    }

    // Direct share shortcuts (rn): Send to Shelf / Send to
    // Mac share sheet mein alag-alag, submenu nahi.
    private fun publishShareShortcuts() {
        if (android.os.Build.VERSION.SDK_INT < 25) return
        try {
            val sm = getSystemService(
                android.content.pm.ShortcutManager::class.java)
                ?: return
            fun shortcut(id: String, label: String,
                         category: String, target: String) =
                android.content.pm.ShortcutInfo.Builder(this, id)
                    .setShortLabel(label)
                    .setLongLabel(label)
                    .setIcon(android.graphics.drawable.Icon
                        .createWithResource(
                            this, R.mipmap.ic_launcher))
                    .setCategories(setOf(category))
                    .setIntent(Intent(
                        Intent.ACTION_SEND, null, this,
                        MainActivity::class.java)
                        .putExtra("share_target", target))
                    .build()
            sm.dynamicShortcuts = listOf(
                shortcut("send_to_drop", "Send to Shelf",
                    "com.rn.twindesk.category.DROP", "drop"),
                shortcut("send_to_mac", "Send to Mac",
                    "com.rn.twindesk.category.MAC", "mac"))
        } catch (_: Exception) {}
    }

    private var dropOnly = false
    // DropActivity (alag task) hamesha sirf Shelf kholti hai;
    // MainActivity ka task saamne kabhi nahi aata (rn repeat:
    // app khulta tha, phir uske upar Shelf).
    open fun dropOnlyLaunch(): Boolean =
        intent?.getBooleanExtra("open_drop", false) == true

    override fun onCreate(savedInstanceState: Bundle?) {

        super.onCreate(savedInstanceState)
        // Shake Shelf (rn): sirf Shelf, poora app
        // peeche nahi khulega. Translucent khaali screen
        // par mini Shelf, band karte hi activity finish.
        if (dropOnlyLaunch()) {
            dropOnly = true
            window.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(
                    Color.TRANSPARENT))
            setContentView(android.widget.FrameLayout(this)
                .apply { setBackgroundColor(Color.TRANSPARENT) })
            handler.post {
                showDrop()
                dropDlg?.setOnDismissListener {
                    dropDlg = null; dropList = null
                    dropStatus = null
                    Hub.prefs(this@MainActivity).edit()
                        .putBoolean("drop_open", false).apply()
                    finishAndRemoveTask()
                    overridePendingTransition(0, 0)
                }
            }
            return
        }
        cleanupPendingUpdate()
        publishShareShortcuts()
        AppTheme.applyWindow(this@MainActivity)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BG)
        }
        // Header (rn, 28 Dec 2026, approved preview):
        // logo left, bagal bold "MyDesk Plus by RN",
        // uske neeche Mac/PC offline-online pill,
        // top-right End-to-End Encrypted pill. Tagline
        // header se delete. Neeche full-width
        // "Search file & settings" bar (round search
        // button delete), phir Dashboard/Tools/
        // Settings teen-tab ek bar search ke seedha
        // neeche. Side padding har jagah 16dp, taaki
        // search/tab bar ke kinare logo aur Encrypted
        // pill se align rahein; chhoti screen par
        // title/pill ellipsize ho, kuch clip na ho.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(16), dp(8), dp(16), dp(2))
        }
        headerLogo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            contentDescription = "MyDesk Plus logo"
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        }
        topRow.addView(headerLogo)
        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        meta.addView(label("MyDesk Plus by RN", 14.5f, INK, true).apply {
            maxLines = 1
            ellipsize =
                android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
        })
        // Plain text, pill nahi (rn final design):
        // laal/hara dot + Mac/PC haalat, rang
        // refreshUi live paint karta hai.
        connPill = label("● Mac offline · PC offline", 10f, MUTED).apply {
            maxLines = 1
            ellipsize =
                android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(-2, -2)
                .apply { topMargin = dp(3) }
        }
        meta.addView(connPill)
        topRow.addView(meta, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
        val encryptedPill = label(
            "\uD83D\uDD12 End-to-End Encrypted",
            9.5f, GREEN, true).apply {
            maxLines = 1
            ellipsize =
                android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
            // Plain green text, pill nahi (rn final).
            gravity = Gravity.CENTER
            contentDescription = "End-to-End Encrypted"
            layoutParams = LinearLayout.LayoutParams(-2, -2)
                .apply {
                    leftMargin = dp(6)
                    topMargin = dp(2)
                }
        }
        topRow.addView(encryptedPill)
        header.addView(topRow)
        val universalSearchBox = EditText(this).apply {
            hint = "Search file & settings"
            contentDescription = "Search file & settings"
            setTextColor(INK); setHintTextColor(MUTED)
            textSize = 11f; maxLines = 1
            setSingleLine(true)
            background = rounded(CARD, 22,
                AppTheme.stroke(this@MainActivity))
            setPadding(dp(8), dp(9), dp(6), dp(9))
            // Search symbol bar ke andar (preview jaisa);
            // alag round button nahi hai.
            // Icon nahi: jagah placeholder ke liye
            // (rn: "Search file & settings" poora dikhe).
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, event ->
                if (actionId ==
                        EditorInfo.IME_ACTION_SEARCH ||
                    (event?.keyCode ==
                        KeyEvent.KEYCODE_ENTER &&
                        event.action ==
                        KeyEvent.ACTION_DOWN)) {
                    openUniversalSearch(
                        text.toString())
                    true
                } else false
            }
        }
        // Live typing (rn v1.0.9): type karte hi,
        // debounce ke baad, bina Enter/search button
        // ke results khul jaate hain aur focus results
        // screen ke box me chala jaata hai taaki
        // typing live jaari rahe. Enter turant search
        // ke liye waisa hi hai, required nahi.
        universalSearchBox.addTextChangedListener(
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
                    universalSearchDebounce?.let {
                        handler.removeCallbacks(it) }
                    if (!LiveSearch.shouldSearch(q)) {
                        // Query saaf/chhoti: results band,
                        // wapas Dashboard/Settings page.
                        if (searchActive) hideInlineSearch()
                        return
                    }
                    val runnable = Runnable {
                        openUniversalSearchLive(q) }
                    universalSearchDebounce = runnable
                    handler.postDelayed(runnable,
                        LiveSearch.DEBOUNCE_MS)
                }
            })
        searchBoxView = universalSearchBox
        // Search alag row mein nahi: wahi field
        // tab+search wali ek bar ke andar right
        // side jaata hai (paintTabBar, rn final).
        tabBarHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        header.addView(tabBarHost)
        paintTabBar()
        headerView = header
        root.addView(header)
        // Browser/AI/Devices/Social/Files tab aur
        // Voice Control delete (rn, 28 Dec 2026).
        // Browser feature received tab/QR se usi
        // window ke section (page 2) mein khulta hai;
        // uska tab option nahi hai.
        val home = buildHome(); val settings = buildSettings()
        val browserPage = FrameLayout(this).apply {
            setBackgroundColor(BG)
        }
        browserHost = browserPage
        pages = listOf(home, settings, browserPage)
        val pageHost = FrameLayout(this)
        pages.forEach { pageHost.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        // Live search results isi window mein header/
        // tab bar ke neeche (rn): page ke upar panel,
        // query saaf/back/tab par panel band.
        val searchCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(20))
        }
        searchStatusTv = label("", 12.5f, MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        searchCol.addView(searchStatusTv)
        searchResultsCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        searchCol.addView(searchResultsCol)
        searchPanelView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(BG)
            visibility = View.GONE
            addView(searchCol)
        }
        pageHost.addView(searchPanelView,
            FrameLayout.LayoutParams(-1, -1))
        root.addView(pageHost, LinearLayout.LayoutParams(-1, 0, 1f))
        // Status box (rn, 28 Dec 2026): "Live
        // Activity" label delete, sirf status text.
        // Badi activity par automatic bada hokar
        // poora text, khatam hote hi wapas compact
        // — paintLiveActivity. File received/sent
        // wala status tap karne par file khulti hai.
        val liveBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(
                AppTheme.panelBg(this@MainActivity), 16,
                AppTheme.stroke(this@MainActivity))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            contentDescription = "Status"
            isClickable = true
            setOnClickListener { openLiveFile() }
            layoutParams = LinearLayout.LayoutParams(
                -1, dp(LiveActivityBar.COMPACT_HEIGHT_DP))
                .apply {
                    leftMargin = dp(12)
                    rightMargin = dp(12)
                    topMargin = dp(4)
                    bottomMargin = dp(12)
                }
        }
        liveBarTextTv = label("No recent activity",
            12f, INK).apply {
            maxLines = 1
            ellipsize =
                android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        liveBar.addView(liveBarTextTv)
        liveBarView = liveBar
        liveBar.visibility = View.GONE
        // Bottom status box delete (rn, 28 Dec 2026):
        // root me add hi nahi hota; status toast/dialog
        // se aayega (paintLiveActivity).
        // Teen-tab bar header mein search ke neeche
        // hai; yahan neeche koi tab bar nahi (rn).
        setContentView(root)
        // Theme badalne par recreate ke baad Settings
        // wahin khuli mile jahan switch dabaya tha.
        if (Hub.prefs(this).getBoolean("reopen_settings", false)) {
            Hub.prefs(this).edit()
                .putBoolean("reopen_settings", false).apply()
            showPage(1)
        } else showPage(0)
        AppState.addListener(stateListener)
        UniversalSearch.addListener(inlineSearchListener)
        MyDeskWidgetProvider.ensureHook(this)
        handleIntent(intent)
        requestBasicPermissions()
        // Voice Wake delete (rn, 28 Dec 2026): pehle
        // on raha ho to pref yahin band kar do taaki
        // chhupa listener sunta na rahe; service ko
        // bhi wake_refresh se rukne ko bolo.
        Hub.prefs(this).edit().putBoolean(
            WakePhrase.PREF_ENABLED, false).apply()
        AppState.setWakeListening(false)
        notifyServiceWake()
        // Auto sync dono (rn): paired ho to sync khud start; paired
        // na ho to bhi service waiting mode mein rehti hai taaki
        // Mac ka Wi-Fi auto-discovery phone ko detect kar sake.
        startSync()
        handler.post(pollRunnable)
    }

    override fun onPause() {
        // Voice Wake delete (rn): koi listener
        // foreground/background mein nahi sunta.
        // uiVisible pehle false karo.
        wakeListener?.stop()
        AppState.uiVisible = false
        notifyServiceWake()
        browserSection?.onPause()
        AppState.uiVisible = false
        AppState.uiHiddenAt = System.currentTimeMillis()
        super.onPause()
    }
    override fun onDestroy() {
        liveBarAnimator?.cancel(); liveBarAnimator = null
        wakeListener?.stop(); wakeListener = null
        speechVoice?.destroy(); speechVoice = null
        browserSection?.destroy()
        browserSection = null
        AppState.uiVisible = false
        AppState.uiHiddenAt = System.currentTimeMillis()
        AppState.removeListener(stateListener)
        UniversalSearch.removeListener(inlineSearchListener)
        handler.removeCallbacks(pollRunnable)
        super.onDestroy()
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }
    override fun onResume() {
        super.onResume()
        AppState.uiVisible = true
        // Wi-Fi auto-connect (rn): app khulte hi service
        // discovery/reconnect try karegi.
        if (!dropOnly) startSync()
        browserSection?.onResume()
        drainBrowserTabs()
        captureClipboardToHistory()
        // App khulte hi listener juda hai ya nahi pakdo — access
        // on ho par listener mara ho to dobara bind karwao.
        thread { NotifListener.ensureBound(this) }
        startWakeIfEnabled()
        refreshUi()
    }

    // Copy kiya text history mein save (existing behavior;
    // rn v4.07 clipboard change cancel — naya sync nahi).
    private fun captureClipboardToHistory() {
        try {
            if (!AppState.autoClipboardSyncEnabled(this)) return
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
                ?.trim().orEmpty()
            if (text.isBlank()) return
            val isNew = AppState.clipboardHistory(this)
                .firstOrNull() != text
            AppState.addClipboardHistory(this, text, force = true)
            if (isNew && AppState.connected) thread {
                Hub.sendCommandDetailed(this, "desktop",
                    "clipboard_history_item", JSONObject()
                        .put("text", text)
                        .put("at", System.currentTimeMillis()))
            }
        } catch (_: Exception) {}
    }

    // Tools kholna ek hi rasta: search bar ke neeche
    // wali teen-tab bar ka Tools tab. Swipe se
    // window/tab nahi badalta (rn, 28 Dec 2026).
    /**
     * Status box paint (rn): asal
     * liveStatus dikhao; badi activity par bar
     * automatic bada (poora text, 3 line tak), activity
     * khatam / status purana hote hi wapas compact
     * original size. refreshUi ke 250 ms poll se ye
     * khud shrink bhi ho jaata hai, tap nahi chahiye.
     * Size ka faisla LiveActivityBar (testable) karta
     * hai; yahan sirf animation/render hai.
     */
    private var lastStatusToast = ""
    private var lastStatusToastAt = 0L
    private fun paintLiveActivity() {
        // Bottom status box delete (rn): important
        // status toast se, file wala dialog se (Open
        // button ke saath). Transfer progress spam
        // nahi: % wale status toast nahi honge.
        val status0 = AppState.liveStatus.trim()
        if (status0.isNotBlank() &&
            status0 != lastStatusToast &&
            System.currentTimeMillis() -
                AppState.liveStatusAt < 4000) {
            val isFile = AppState.liveFileName
                .isNotBlank()
            val isProgress = status0.contains("%") &&
                AppState.transferActive
            if (isFile) {
                lastStatusToast = status0
                AlertDialog.Builder(this,
                    AppTheme.dialogTheme(this))
                    .setTitle(AppState.liveFileName)
                    .setMessage(status0 +
                        if (AppState.liveFileLocation
                            .isNotBlank())
                            "\n" + AppState
                                .liveFileLocation
                        else "")
                    .setPositiveButton("Open") { _, _ ->
                        openLiveFile() }
                    .setNegativeButton("Close", null)
                    .show()
            } else if (!isProgress &&
                System.currentTimeMillis() -
                    lastStatusToastAt > 2500) {
                lastStatusToast = status0
                lastStatusToastAt =
                    System.currentTimeMillis()
                toast(status0)
            }
        }
        val bar = liveBarView ?: return
        val textTv = liveBarTextTv ?: return
        val status = AppState.liveStatus.trim()
        val expanded = LiveActivityBar.isExpanded(
            status, AppState.liveStatusHold,
            AppState.transferActive,
            AppState.liveStatusAt,
            System.currentTimeMillis())
        val shown = status.ifBlank { "No recent activity" }
        // "Live Activity" label delete (rn): sirf
        // status text dikhta hai, koi title row nahi.
        if (shown != liveBarLastText ||
            expanded != liveBarExpanded) {
            liveBarLastText = shown
            textTv.text = shown
            textTv.maxLines =
                LiveActivityBar.maxLines(expanded)
            textTv.textSize = if (expanded) 13f else 12f
        }
        if (expanded == liveBarExpanded) return
        liveBarExpanded = expanded
        val target = dp(LiveActivityBar.heightDp(expanded))
        val start = bar.layoutParams?.height
            ?.takeIf { it > 0 }
            ?: dp(LiveActivityBar.COMPACT_HEIGHT_DP)
        liveBarAnimator?.cancel()
        if (start == target) return
        liveBarAnimator =
            android.animation.ValueAnimator
                .ofInt(start, target).apply {
                    duration = 220
                    addUpdateListener { anim ->
                        val lp = bar.layoutParams
                            ?: return@addUpdateListener
                        lp.height =
                            anim.animatedValue as Int
                        bar.layoutParams = lp
                    }
                    start()
                }
    }

    /**
     * Status box tap (rn, 28 Dec 2026): file
     * received/sent wala status ho to wahi file
     * kholo (location mile). Aam status par kuch
     * nahi hota. File na khule to jagah batao,
     * jhootha success nahi.
     */
    private fun openLiveFile() {
        val uriText = AppState.liveFileUri.trim()
        if (uriText.isBlank()) return
        val name = AppState.liveFileName
            .ifBlank { "file" }
        val uri = try { Uri.parse(uriText) }
            catch (_: Exception) { null }
        val openUri = when {
            uri == null -> null
            uri.scheme == "file" ->
                mediaUriForPath(uri.path.orEmpty(), name)
            else -> uri
        }
        if (openUri != null) {
            val mime = try {
                contentResolver.getType(openUri)
            } catch (_: Exception) { null }
                ?: android.webkit.MimeTypeMap
                    .getSingleton()
                    .getMimeTypeFromExtension(
                        name.substringAfterLast('.', "")
                            .lowercase())
                ?: "*/*"
            try {
                startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(openUri, mime)
                    .addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION))
                return
            } catch (_: Exception) {}
            // Koi app file na khole to folder/location
            // wala VIEW try karo.
            try {
                startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(openUri,
                        "vnd.android.document/directory")
                    .addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION))
                return
            } catch (_: Exception) {}
        }
        val where = AppState.liveFileLocation
            .ifBlank { "Downloads" }
        toast("Could not open $name. " +
            "It is in $where.")
    }

    /** Local path ki MediaStore content uri, mile to. */
    private fun mediaUriForPath(path: String,
                                name: String): Uri? {
        return try {
            val external = android.provider.MediaStore
                .Files.getContentUri("external")
            contentResolver.query(external,
                arrayOf(android.provider.MediaStore
                    .MediaColumns._ID),
                android.provider.MediaStore
                    .MediaColumns.DATA + " = ?",
                arrayOf(path), null)?.use { c ->
                if (c.moveToFirst())
                    Uri.withAppendedPath(external,
                        c.getLong(0).toString())
                else null
            } ?: contentResolver.query(
                android.provider.MediaStore.Downloads
                    .EXTERNAL_CONTENT_URI,
                arrayOf(android.provider.MediaStore
                    .Downloads._ID),
                android.provider.MediaStore.Downloads
                    .DISPLAY_NAME + " = ?",
                arrayOf(name),
                android.provider.MediaStore.Downloads
                    .DATE_MODIFIED + " DESC")?.use { c ->
                if (c.moveToFirst())
                    Uri.withAppendedPath(
                        android.provider.MediaStore
                            .Downloads
                            .EXTERNAL_CONTENT_URI,
                        c.getLong(0).toString())
                else null
            }
        } catch (_: Exception) { null }
    }

    /** Teen-tab bar dobara banao: active sahi dikhe.
     *  Browser page par koi tab active nahi (Browser
     *  tab delete hai; header wahan hide rehta hai). */
    private fun paintTabBar() {
        val host = tabBarHost ?: return
        host.removeAllViews()
        val active = when (pageIdx) {
            1 -> "settings"
            2 -> ""
            else -> "dashboard"
        }
        tabBarView = BottomNav.build(this, active,
            searchBoxView) { key ->
            when (key) {
                "dashboard" -> showPage(0)
                "settings" -> showPage(1)
                else -> openCategory(key)
            }
        }
        host.addView(tabBarView)
    }

    /** Received tab/QR se Browser usi window/section
     *  mein khule (Browser tab option delete hai). */
    private fun openBrowser() {
        if (browserSection == null) {
            // Browser ke Home button se Dashboard wapas.
            val section = BrowserSection(this,
                onHome = { showPage(0) })
            browserSection = section
            browserHost?.addView(section.build(),
                FrameLayout.LayoutParams(-1, -1))
        } else {
            browserSection?.onBrowserOpened()
        }
        showPage(2)
    }

    /**
     * Desktop se aaya tab (browserTabUrl queue): Browser
     * me wahi page kholo, phir usi desktop ko
     * POST /api/browser/tab-ack bhejo. Ack ke jawab me
     * agla queued tab aaye to wo bhi isi tarah khulta
     * hai. Ek baar me ek hi tab handle hota hai.
     */
    private fun drainBrowserTabs() {
        if (dropOnly || browserTabHandling) return
        val item = AppState.peekBrowserTab() ?: return
        browserTabHandling = true
        handler.post {
            try {
                if (!::pages.isInitialized) {
                    browserTabHandling = false
                    return@post
                }
                openBrowser()
                val opened = browserSection
                    ?.openReceivedTab(item.second) == true
                if (!opened) {
                    // Browser ban hi nahi paya: queue me
                    // rehne do, agle resume/poll par phir
                    // koshish hogi; ack bilkul nahi.
                    browserTabHandling = false
                    return@post
                }
                AppState.popBrowserTab(item.first,
                    item.second)
                browserTabHandling = false
                val source = item.first
                val url = item.second
                // Phone ke apne QR scan se khula tab:
                // kisi desktop ko ack nahi jaata.
                if (source == "phone") {
                    drainBrowserTabs()
                    return@post
                }
                thread {
                    val acked = if (source == "pc")
                        Hub.ackBrowserTabTo(
                            Hub.pcIp(this@MainActivity),
                            Hub.pcPort(this@MainActivity),
                            Hub.pcPin(this@MainActivity),
                            url)
                    else Hub.ackBrowserTab(
                        this@MainActivity, url)
                    if (!acked) {
                        // Ek retry; phir bhi na ho to
                        // desktop queue me tab rehta hai
                        // aur agla poll dobara dega.
                        Thread.sleep(2000)
                        if (source == "pc")
                            Hub.ackBrowserTabTo(
                                Hub.pcIp(this@MainActivity),
                                Hub.pcPort(
                                    this@MainActivity),
                                Hub.pcPin(this@MainActivity),
                                url)
                        else Hub.ackBrowserTab(
                            this@MainActivity, url)
                    }
                }
                // Queue me aur tab hon to agla bhi kholo.
                drainBrowserTabs()
            } catch (e: Exception) {
                browserTabHandling = false
            }
        }
    }

    private fun openCategory(key: String) {
        startActivity(Intent(this,
            ToolsHubActivity::class.java)
            .putExtra("category", key))
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun openTools() = openCategory("tools")

    // "Search file & settings" live results isi
    // window mein (rn, 28 Dec 2026): header ke
    // neeche panel khulta hai, nayi screen nahi.
    // Scope wahi: phone files + connected Mac/PC
    // files + app ki asal Settings options.
    private fun openUniversalSearch(raw: String) {
        val q = raw.trim()
        if (q.isBlank()) {
            toast("Type a file name to search")
            return
        }
        universalSearchDebounce?.let {
            handler.removeCallbacks(it) }
        lastLiveSearchQuery = q
        lastLiveSearchAt = System.currentTimeMillis()
        searchActive = true
        searchPanelView?.visibility = View.VISIBLE
        runInlineSearch(q)
    }

    /** Type karte hi live results (debounce ke baad);
     *  ek hi query par dobara search nahi. */
    private fun openUniversalSearchLive(raw: String) {
        val q = raw.trim()
        if (!LiveSearch.shouldSearch(q)) return
        val now = System.currentTimeMillis()
        if (q == lastLiveSearchQuery &&
            now - lastLiveSearchAt < 2_000L &&
            searchActive) return
        openUniversalSearch(q)
    }

    private fun hideInlineSearch() {
        searchActive = false
        inlineSearchSeq++
        searchPanelView?.visibility = View.GONE
    }

    private fun runInlineSearch(raw: String) {
        val q = raw.trim()
        val seq = ++inlineSearchSeq
        val requestId = UniversalSearch.newId()
        UniversalSearch.begin(requestId, q)
        UniversalSearch.setStatus("phone",
            "Phone: searching…")
        val devices = mutableListOf<String>()
        if (AppState.connected) devices.add("mac")
        if (AppState.pcConnected) devices.add("pc")
        listOf("mac", "pc").forEach { device ->
            if (device !in devices)
                UniversalSearch.setStatus(device,
                    "${UniversalSearch.deviceLabel(device)}: " +
                        "not connected — not searched")
            else UniversalSearch.setStatus(device,
                "${UniversalSearch.deviceLabel(device)}: " +
                    "searching…")
        }
        paintInlineSearch()
        thread(name = "mydesk-search-phone") {
            val (list, note) = UniversalSearch.searchPhone(
                this, q, 100)
            if (seq != inlineSearchSeq ||
                LiveSearch.isStale(requestId,
                    UniversalSearch.requestId))
                return@thread
            UniversalSearch.addHits("phone", list)
            UniversalSearch.setStatus("phone",
                "Phone: " + (if (list.isEmpty())
                    "no matches"
                else "${list.size} " +
                    (if (list.size == 1) "result"
                    else "results")) +
                    (if (note != null) "\n$note" else ""))
        }
        devices.forEach { device ->
            thread(name = "mydesk-search-$device") {
                val r = UniversalSearch.sendToDesktop(
                    this, device, "file_search_request",
                    JSONObject()
                        .put("requestId", requestId)
                        .put("query", q)
                        .put("limit", 100))
                if (r is Hub.Result.Err) {
                    if (seq == inlineSearchSeq)
                        UniversalSearch.setStatus(device,
                            "${UniversalSearch.deviceLabel(device)}: " +
                                "search could not start — " +
                                r.message)
                    return@thread
                }
                if (device == "pc") {
                    // PC jawab yahin poll (Mac jawab
                    // SyncService command poll se).
                    val deadline =
                        System.currentTimeMillis() + 20_000L
                    while (System.currentTimeMillis() <
                            deadline &&
                        UniversalSearch.requestId ==
                            requestId &&
                        UniversalSearch.status("pc")
                            .contains("searching")) {
                        val commands =
                            Hub.pollCommandsFrom(
                                Hub.pcIp(this@MainActivity),
                                Hub.pcPort(this@MainActivity),
                                Hub.pcPin(this@MainActivity),
                                waitMs = 4_000L)
                        for (cmd in commands)
                            DesktopCommandDispatch.handle(
                                this@MainActivity, "pc",
                                cmd.action, cmd.data)
                        if (commands.isEmpty())
                            Thread.sleep(300L)
                    }
                }
                Thread.sleep(20_000L)
                if (UniversalSearch.requestId == requestId &&
                    UniversalSearch.status(device)
                        .contains("searching"))
                    UniversalSearch.setStatus(device,
                        "${UniversalSearch.deviceLabel(device)}: " +
                            "no reply. MyDesk Plus there " +
                            "may be an older version — " +
                            "update it and search again.")
            }
        }
    }

    private fun paintInlineSearch() {
        if (!searchActive) return
        val col = searchResultsCol ?: return
        val q = lastLiveSearchQuery
        searchStatusTv?.text = listOf(
            listOf("phone", "mac", "pc")
                .map { UniversalSearch.status(it) }
                .filter { it.isNotBlank() }
                .joinToString("\n"),
            UniversalSearch.copyStatus,
            UniversalSearch.revealStatus)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        col.removeAllViews()
        // Settings results pehle (local index, turant).
        val entries = SettingsIndex.search(q)
        if (entries.isNotEmpty()) {
            col.addView(label("Settings", 13f, MUTED, true)
                .apply {
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(14) }
                })
            for (entry in entries) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = rounded(CARD, 14,
                        AppTheme.strokeSoft(this@MainActivity))
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    isClickable = true
                    contentDescription =
                        "${entry.title} in Settings"
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(8) }
                    setOnClickListener {
                        searchBoxView?.setText("")
                        hideInlineSearch()
                        highlightSetting(entry.title)
                    }
                }
                row.addView(label("⚙️ " + entry.title,
                    15f, INK, true))
                row.addView(label(
                    entry.sub + "  ·  Settings",
                    12.5f, MUTED))
                col.addView(row)
            }
        }
        val hits = UniversalSearch.allHits()
        if (hits.isNotEmpty()) {
            col.addView(label("Files", 13f, MUTED, true)
                .apply {
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(14) }
                })
        }
        for (hit in hits) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(CARD, 14,
                    AppTheme.strokeSoft(this@MainActivity))
                setPadding(dp(14), dp(10), dp(14), dp(10))
                isClickable = true
                contentDescription =
                    "${hit.name} on ${hit.deviceName}"
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(8) }
                setOnClickListener { showHitActions(hit) }
            }
            row.addView(label(
                (if (hit.isDir) "📁 " else "📄 ") + hit.name,
                15f, INK, true).apply {
                maxLines = 1
                ellipsize =
                    android.text.TextUtils.TruncateAt.END
            })
            row.addView(label(
                "On ${hit.deviceName}" +
                    if (hit.folder.isNotBlank())
                        "  ·  ${hit.folder}" else "",
                12.5f, MUTED).apply {
                maxLines = 1
                ellipsize =
                    android.text.TextUtils.TruncateAt.END
            })
            col.addView(row)
        }
    }

    /** File result tap: Send sirf connected device
     *  ko (source kabhi nahi) + Find location. */
    private fun showHitActions(hit: UniversalSearch.Hit) {
        val dests = SendDestinations.forSource(
            hit.device, AppState.connected,
            AppState.pcConnected)
        lateinit var dialog: AlertDialog
        val host = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(label("On ${hit.deviceName}" +
                if (hit.folder.isNotBlank())
                    "\nFolder: ${hit.folder}" else "",
                13f, MUTED))
            for (dest in dests) {
                addView(btn(SendDestinations.label(dest),
                    primary = true) {
                    dialog.dismiss()
                    UniversalSearch.saveCopy(
                        this@MainActivity, hit, dest.device)
                }.apply {
                    contentDescription =
                        SendDestinations.label(dest)
                    layoutParams =
                        LinearLayout.LayoutParams(-1, -2)
                            .apply { topMargin = dp(10) }
                })
            }
            addView(btn("Find") {
                dialog.dismiss()
                findHit(hit)
            }.apply {
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(10) }
            })
            if (dests.isEmpty()) addView(label(
                "No device is connected right now. " +
                    "Connect your Mac or Windows PC " +
                    "first, then search again.",
                12.5f, MUTED).apply {
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                        .apply { topMargin = dp(10) }
            })
        }
        dialog = AlertDialog.Builder(
            this, AppTheme.dialogTheme(this))
            .setTitle(hit.name)
            .setView(host)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    private fun findHit(hit: UniversalSearch.Hit) {
        when (hit.device) {
            "phone" -> {
                val file = UniversalSearch.phoneFile(hit.path)
                if (file == null || !file.exists()) {
                    toast("\"${hit.name}\" was not found " +
                        "on this phone any more.")
                    return
                }
                val folderRel = if (hit.isDir) hit.path
                    else hit.folder
                try {
                    val docId = "primary:" +
                        folderRel.trim('/')
                    val uri = android.provider
                        .DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage" +
                                ".documents", docId)
                    startActivity(
                        Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri,
                                "vnd.android.document" +
                                    "/directory")
                            addFlags(Intent
                                .FLAG_GRANT_READ_URI_PERMISSION)
                        })
                } catch (_: Exception) {
                    // Files app initial-uri, phir file
                    // khud, phir path dialog + Copy.
                    var opened = false
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        try {
                            val docId2 = "primary:" +
                                folderRel.trim('/')
                            val uri2 = android.provider
                                .DocumentsContract
                                .buildDocumentUri(
                                    "com.android" +
                                        ".externalstorage" +
                                        ".documents", docId2)
                            startActivity(Intent(
                                Intent.ACTION_OPEN_DOCUMENT_TREE)
                                .putExtra(
                                    android.provider
                                        .DocumentsContract
                                        .EXTRA_INITIAL_URI,
                                    uri2))
                            opened = true
                        } catch (_: Exception) {}
                    }
                    if (!opened) {
                        val loc = folderRel.ifBlank {
                            "Phone storage" } +
                            " / " + hit.name
                        AlertDialog.Builder(this,
                            AppTheme.dialogTheme(this))
                            .setTitle(hit.name)
                            .setMessage("Location:\n" + loc +
                                "\n\n" + file.absolutePath)
                            .setPositiveButton(
                                "Copy path") { _, _ ->
                                val cm = getSystemService(
                                    CLIPBOARD_SERVICE)
                                    as ClipboardManager
                                cm.setPrimaryClip(
                                    ClipData.newPlainText(
                                        "path",
                                        file.absolutePath))
                                toast("Path copied ✓")
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    }
                }
            }
            "mac", "pc" ->
                UniversalSearch.revealOnDesktop(this, hit)
            else -> toast(
                "\"${hit.name}\" is on an unknown device.")
        }
    }

    // ---- Voice Control delete (rn, 28 Dec 2026):
    // koi visible mic/card/option nahi hai. Neeche
    // wala code dormant hai (protocol/compile ke
    // liye rakha), koi entry point use nahi bulata.
    private fun handleHeardVoice(heard: List<String>) {
        val cmd = heard.firstNotNullOfOrNull {
            parseVoiceCommand(it) }
        if (cmd == null) {
            AlertDialog.Builder(this)
                .setTitle("Voice control")
                .setMessage(
                    voiceUnknownMessage(
                        heard.firstOrNull().orEmpty()))
                .setPositiveButton("OK", null)
                .show()
        } else executeVoice(cmd)
    }

    private fun startVoice() {
        if (speechVoice == null) {
            speechVoice = SpeechVoice(this,
                onHeard = { heard ->
                    handleHeardVoice(heard) },
                onMessage = { toast(it) })
        }
        speechVoice?.start()
    }

    // ---- Voice Wake delete (rn, 28 Dec 2026):
    // Settings rows gayi, wake hamesha OFF hai.
    // Pehle on raha ho to onCreate pref band karta
    // hai aur listener/service dono rukte hain —
    // chhupa mic kabhi nahi sunta.
    private fun wakePhrase(): String =
        Hub.prefs(this).getString(
            WakePhrase.PREF_PHRASE,
            WakePhrase.DEFAULT_PHRASE)
            ?: WakePhrase.DEFAULT_PHRASE

    // Hamesha false: purani pref on ho tab bhi wake
    // nahi chalega (rn ne option delete kiya hai).
    private fun wakeEnabled(): Boolean = false

    private fun ensureWakeListener(): WakeListener {
        if (wakeListener == null) {
            wakeListener = WakeListener(this,
                onCommand = { heard ->
                    runOnUiThread {
                        handleHeardVoice(heard) } },
                onState = { on ->
                    AppState.setWakeListening(on)
                    runOnUiThread { paintLiveActivity() }
                },
                onMessage = { msg ->
                    runOnUiThread { toast(msg) } })
        }
        return wakeListener!!
    }

    private fun notifyServiceWake() {
        try {
            val i = Intent(this, SyncService::class.java)
                .setAction("wake_refresh")
            if (Build.VERSION.SDK_INT >= 26)
                startForegroundService(i)
            else startService(i)
        } catch (_: Exception) {}
    }

    private fun startWakeIfEnabled() {
        // Wake delete hai: listener hamesha band,
        // service wala bhi wake_refresh se rukta hai.
        wakeListener?.stop()
        AppState.setWakeListening(false)
        notifyServiceWake()
    }

    @Suppress("UNUSED_PARAMETER")
    private fun setWakeEnabled(on: Boolean) {
        // Dormant: on maanga jaye tab bhi band hi
        // rahega, pref bhi false likha jata hai.
        Hub.prefs(this).edit().putBoolean(
            WakePhrase.PREF_ENABLED, false).apply()
        wakeListener?.stop()
        AppState.setWakeListening(false)
        notifyServiceWake()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults)
        // Mic permission Allow hote hi sunna shuru.
        speechVoice?.handlePermissionResult(
            requestCode, grantResults)
        if (requestCode == WakeListener.REQ_WAKE_MIC) {
            if (grantResults.firstOrNull() ==
                android.content.pm.PackageManager
                    .PERMISSION_GRANTED)
                startWakeIfEnabled()
            else {
                Hub.prefs(this).edit().putBoolean(
                    WakePhrase.PREF_ENABLED, false)
                    .apply()
                AppState.setWakeListening(false)
                toast("Microphone permission nahi mili.")
                refreshUi()
            }
        }
        if (requestCode == SocialLinks.REQ_CONTACTS)
            toast(if (grantResults.firstOrNull() ==
                    android.content.pm.PackageManager
                        .PERMISSION_GRANTED)
                "Contacts Allow ho gaya — ab " +
                    "dobara bolo: WhatsApp par " +
                    "<naam> ko Hello message karo"
            else "Contacts permission nahi mili " +
                "— voice se contact nahi " +
                "dhoondh sakte, WhatsApp " +
                "chooser wala rasta chalega.")
    }

    private fun executeVoice(cmd: VoiceCommand) {
        when (cmd.kind) {
            VoiceKind.DASHBOARD -> {
                showPage(0); toast("Dashboard") }
            VoiceKind.TOOLS -> openTools()
            VoiceKind.BROWSER -> openBrowser()
            VoiceKind.SETTINGS -> {
                showPage(1); toast("Settings") }
            VoiceKind.AI_CHAT ->
                if (pageIdx == 2)
                    browserSection?.openAiChatPanel()
                else AiChat.show(this)
            VoiceKind.PDF_TOOL -> startActivity(
                Intent(this, ToolsActivity::class.java)
                    .putExtra("mode", "pdf"))
            VoiceKind.IMAGE_TOOL -> startActivity(
                Intent(this,
                    ImageToolActivity::class.java))
            VoiceKind.SEARCH -> {
                openBrowser()
                browserSection?.voiceSearch(cmd.arg) }
            VoiceKind.NEW_TAB -> {
                openBrowser()
                browserSection?.voiceNewTab() }
            VoiceKind.CLOSE_TAB -> {
                openBrowser()
                browserSection?.voiceCloseTab() }
            VoiceKind.NEXT_TAB -> {
                openBrowser()
                browserSection?.voiceNextTab() }
            VoiceKind.PREV_TAB -> {
                openBrowser()
                browserSection?.voicePrevTab() }
            VoiceKind.SELECT_TAB -> {
                openBrowser()
                browserSection?.voiceSelectTab(
                    cmd.arg.toIntOrNull() ?: 0) }
            VoiceKind.WHATSAPP_MESSAGE -> {
                val parts = cmd.arg.split("\u0001",
                    limit = 2)
                SocialLinks.whatsappVoiceMessage(
                    this, parts.firstOrNull().orEmpty(),
                    parts.getOrNull(1).orEmpty())
            }
            VoiceKind.OPEN_SOCIAL ->
                SocialApp.fromKey(cmd.arg)?.let {
                    SocialLinks.open(this, it) }
            VoiceKind.BACK, VoiceKind.FORWARD,
            VoiceKind.RELOAD ->
                if (pageIdx != 2) toast(
                    "Ye command Browser khule par " +
                        "chalega — pehle bolo " +
                        "\"Browser\"")
                else when (cmd.kind) {
                    VoiceKind.BACK ->
                        browserSection?.voiceBack()
                    VoiceKind.FORWARD ->
                        browserSection?.voiceForward()
                    else -> browserSection?.voiceReload()
                }
        }
    }

    // Swipe se window/tab change band (rn, 28 Dec
    // 2026): koi dispatchTouchEvent swipe-nav nahi
    // hai. Scroll, tap, Shelf gestures aur system
    // back waisi hi chalte hain.

    private fun showPage(i: Int) {
        if (searchActive) hideInlineSearch()
        if (!::pages.isInitialized || pages.isEmpty()) return
        val target = i.coerceIn(0, pages.size - 1)
        if (target != pageIdx && pageIdx != 1)
            prevPageIdx = pageIdx
        val prevIdx = pageIdx
        // Browser band hua (Dashboard/Settings gaye):
        // Temp mode ho to browser data yahin delete.
        if (prevIdx == 2 && target != 2)
            browserSection?.onBrowserClosed()
        // Browser par wapas (Settings back samet):
        // Temp clear ke baad fresh tab khul jaye,
        // khaali screen na aaye.
        if (target == 2 && prevIdx != 2)
            browserSection?.onBrowserOpened()
        pageIdx = target
        pages.forEachIndexed { j, p -> p.visibility = if (j == pageIdx) View.VISIBLE else View.GONE }
        // Browser khulne par header (naam, search,
        // teen-tab bar) hide — sirf browser dikhe.
        // Dashboard/Settings par wapas aate hi dikhe.
        val chromeVis = if (target == 2) View.GONE
            else View.VISIBLE
        headerView?.visibility = chromeVis
        tabBarHost?.visibility = chromeVis
        // Browser full-screen par status box bhi
        // hide; Dashboard/Settings par wapas.
        liveBarView?.visibility = chromeVis
        if (target != prevIdx) {
            val page = pages[pageIdx]
            val dir = if (target > prevIdx) 1f else -1f
            page.translationX = dir * page.width.coerceAtLeast(1)
            page.animate().translationX(0f).setDuration(220)
                .start()
        }
        // Teen-tab bar Dashboard/Settings par dikhe;
        // Browser par header ke saath hide hai.
        if (target != 2) paintTabBar()
    }

    // System back from Settings returns to the previous
    // screen (v6.09) instead of leaving the app.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (searchActive) {
            searchBoxView?.setText("")
            hideInlineSearch()
        } else if (::pages.isInitialized && pageIdx == 2 &&
                browserSection?.handleBack() == true) {
            // Browser page history mein peeche gaya.
        } else if (::pages.isInitialized && pageIdx == 2) {
            showPage(0)
        } else if (::pages.isInitialized && pageIdx == 1) {
            showPage(prevPageIdx)
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun pageScroll(content: LinearLayout, pad: Int = 16) = ScrollView(this).apply {
        // v1.0.5 (rn): scroll chale, scrollbar na dikhe.
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(BG); isFillViewport = true
        // Upar heading cut na ho (rn screenshot): padding
        // clip nahi, content ko saans ki jagah.
        clipToPadding = false
        content.setPadding(dp(pad), dp(12), dp(pad), dp(20))
        addView(content)
    }

    // ------------------------------------------------------------- Home
    // Dashboard (v6.03 design, v6.05 naam): upar ek-line label,
    // left Windows PC, beech mein sirf link symbol, right
    // Mac. Neeche selected device ke controls, chhota Send
    // Files + Camera/Gallery bagal mein, Auto Clipboard
    // Sync card. Neeche ke 4 shortcut nahi hain. PC abhi
    // paired nahi — saaf Offline, koi mock live value nahi.
    private fun smallBtn(t: String, click: () -> Unit) =
        Button(this).apply {
            text = t; isAllCaps = false; textSize = 11f
            setTextColor(INK); maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            background = rounded(CARD2, 12,
                AppTheme.stroke(this@MainActivity))
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setOnClickListener { click() }
        }

    private fun buildHome(): ScrollView {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL }

        // ---- Device card ----
        // v1.0.9 (rn): har device card apna poora haal
        // dikhata hai — upar device ka naam + link symbol
        // (tap = connect/disconnect, sirf usi device ka),
        // device symbol ke left battery %, right storage,
        // aur neeche usi device ke live CPU/GPU/RAM.
        // Storage ke neeche wala Disconnect button gaya.
        macCard = card()

        fun node(key: String, icon: String, iconBg: Int,
                 name: String, sub: String,
                 pillText: String,
                 onTap: () -> Unit):
                Triple<LinearLayout, TextView, TextView> {
            val pc = key == "pc"
            val n = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = rounded(CARD2, 18,
                    AppTheme.stroke(this@MainActivity))
                setPadding(dp(10), dp(10), dp(10), dp(12))
                isClickable = true
                setOnClickListener { onTap() }
            }
            // Upar wali line: link symbol ke left side
            // saamne device ka asal naam (rn), right
            // corner par link symbol. Naam sirf yahin —
            // symbol ke neeche dohra naam nahi.
            val nameTv = label(name, 13f, INK, true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils
                    .TruncateAt.END
            }
            if (pc) pcNodeName = nameTv else macNodeName = nameTv
            // Link symbol tap = connect/disconnect (rn):
            // connected ho to disconnect, na ho to usi
            // device ka Connect + Allow flow. Card tap
            // (select/panel) isse alag rehta hai — link
            // ka click card tak nahi jaata.
            // Connected = green, disconnected = red —
            // paintMesh tint badalta hai.
            val linkIv = ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_link)
                contentDescription =
                    "Connect or disconnect $name"
                setColorFilter(RED)
                background = rounded(
                    AppTheme.dangerBg(this@MainActivity),
                    20, RED)
                setPadding(dp(7), dp(5), dp(7), dp(5))
                isClickable = true
                setOnClickListener { onLinkTap(key) }
            }
            if (pc) pcLinkIv = linkIv else macLinkIv = linkIv
            n.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams =
                    LinearLayout.LayoutParams(-1, -2)
                addView(nameTv, LinearLayout.LayoutParams(
                    0, -2, 1f))
                addView(linkIv, LinearLayout.LayoutParams(
                    dp(38), dp(32)).apply {
                    leftMargin = dp(6) })
            })
            // Device symbol ke left battery %, right
            // storage (rn) — dono real value, na mile to
            // dash. Storage lamba ho to wrap hota hai,
            // cut nahi.
            val battPill = label(pillText, 10f, MUTED, true)
                .apply {
                    gravity = Gravity.CENTER; maxLines = 1
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    background = rounded(
                        AppTheme.pillBg(this@MainActivity),
                        16, AppTheme.stroke(this@MainActivity))
                    setPadding(dp(6), dp(3), dp(6), dp(3))
                }
            val storPill = label("💾 Storage —", 9.5f,
                MUTED, true).apply {
                gravity = Gravity.CENTER; maxLines = 1
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                background = rounded(
                    AppTheme.pillBg(this@MainActivity),
                    16, AppTheme.stroke(this@MainActivity))
                setPadding(dp(6), dp(3), dp(6), dp(3))
            }
            if (pc) {
                pcNodePill = battPill
                pcStoragePill = storPill
            } else {
                batteryPill = battPill
                storagePill = storPill
            }
            n.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    -1, -2).apply { topMargin = dp(8) }
                addView(battPill, LinearLayout.LayoutParams(
                    0, -2, 1f))
                addView(label(icon, 22f, INK).apply {
                    gravity = Gravity.CENTER
                    background = rounded(iconBg, 14,
                        AppTheme.stroke(this@MainActivity))
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }, LinearLayout.LayoutParams(-2, -2).apply {
                    leftMargin = dp(6); rightMargin = dp(6) })
                addView(storPill, LinearLayout.LayoutParams(
                    0, -2, 1f))
            })
            val subTv = label(sub, 10f, MUTED).apply {
                gravity = Gravity.CENTER; maxLines = 1
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    -1, -2).apply { topMargin = dp(6) }
            }
            n.addView(subTv)
            val badge = label("● Selected", 10f, BLUE, true)
                .apply {
                    gravity = Gravity.CENTER
                    visibility = View.INVISIBLE
                    layoutParams =
                        LinearLayout.LayoutParams(-2, -2)
                            .apply { topMargin = dp(4) }
                }
            n.addView(badge)
            // Disconnect hatne se bachi jagah: isi device
            // ke CPU/GPU/RAM live (rn). Disconnected ya
            // data na aaye to dash, purani value kabhi
            // nahi — paintCardStats bharta hai.
            val stats = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    -1, -2).apply { topMargin = dp(8) }
            }
            if (pc) pcStatsHost = stats
            else macStatsHost = stats
            n.addView(stats)
            return Triple(n, subTv, battPill).also {
                n.tag = badge
                if (pc) pcBadge = badge else macBadge = badge
            }
        }
        val pc = node("pc", "🖥️",
            AppTheme.skyBg(this@MainActivity), "Windows PC",
            "Not paired", "Offline") { selectDevice("pc") }
        pcNode = pc.first; pcNodeSub = pc.second
        pcNodePill = pc.third
        val mac = node("mac", "💻",
            AppTheme.indigoBg(this@MainActivity), "MacBook",
            "Not connected", "Battery —") {
            selectDevice("mac") }
        macNode = mac.first; macNodeSub = mac.second
        batteryPill = mac.third

        // Link symbol beech se gaya (rn 1.0.8) — ab har
        // device card ke corner me hai. linkCol khaali
        // spacer hai taaki row layout waisa hi rahe.
        linkCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        deviceRow = row(pcNode, linkCol, macNode,
            weights = listOf(1f, 0f, 1f), gap = 8).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            linkCol.layoutParams =
                LinearLayout.LayoutParams(0, -2)
        }
        macCard.addView(deviceRow)
        // Dono device Settings se off: saaf message,
        // khaali dashboard/crash nahi.
        noDeviceTv = label(
            "No device shown\nMacBook and Windows PC are " +
                "both turned off in Settings. Turn one on " +
                "to show it here.", 13f, MUTED).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(12) }
        }
        macCard.addView(noDeviceTv)

        // v6.05 (rn): connect alag page/card par nahi —
        // jis device card par click karo, usi Dashboard
        // page ke andar, topology ke seedha neeche chhota
        // connect panel khulta hai: QR scanner button +
        // Tap to connect (Allow doosre device par).
        connectHint = label(
            "Tap the link symbol on MacBook or Windows PC " +
                "to connect",
            11f, MUTED, true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        }
        macCard.addView(connectHint)
        connectPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(AppTheme.panelBg(this@MainActivity),
                16, Color.parseColor("#1F766E"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
            visibility = View.GONE
        }
        connectTitle = label("Connect MacBook", 16f, INK, true)
            .apply { gravity = Gravity.CENTER }
        connectPanel.addView(connectTitle)
        connectSub = label(
            "Keep MyDesk Plus open on your MacBook on " +
                "the same Wi-Fi (or this phone's " +
                "hotspot), tap Connect below, then " +
                "tap Allow on your MacBook. Or scan its " +
                "QR code, or enter the 6-digit pairing " +
                "code shown there.", 12f, MUTED).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(2) }
        }
        connectPanel.addView(connectSub)
        // Teen raaste (rn v1.0.9): QR scan, desktop par
        // dikha 6-digit pairing code type karke, ya
        // Connect + Allow. Teeno selected slot par hi
        // verify karke save karte hain.
        connectActions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        connectActions.addView(
            btn("Scan QR code") { scanQr() }.apply {
                maxLines = 1
                setTextColor(Color.parseColor("#0F172A"))
                background = rounded(Color.WHITE, 12,
                    AppTheme.stroke(this@MainActivity))
                layoutParams =
                    LinearLayout.LayoutParams(dp(180), dp(42))
                        .apply { topMargin = dp(10) }
            })
        // Pairing code entry: desktop par dikha 6-digit
        // code (123-456 bhi chalega). Numeric keyboard,
        // zyada se zyada 7 character (6 digit + hyphen).
        pairCodeSlot = selectedDevice
        pairCodeInput = EditText(this).apply {
            hint = "6-digit pairing code"
            contentDescription = "6-digit pairing code"
            setTextColor(INK); setHintTextColor(MUTED)
            textSize = 16f; maxLines = 1
            gravity = Gravity.CENTER
            background = rounded(
                AppTheme.fieldBg(this@MainActivity), 12,
                AppTheme.fieldStroke(this@MainActivity))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            inputType = InputType.TYPE_CLASS_NUMBER
            keyListener =
                android.text.method.DigitsKeyListener
                    .getInstance("0123456789- ")
            filters = arrayOf(
                android.text.InputFilter.LengthFilter(7))
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId ==
                        EditorInfo.IME_ACTION_DONE) {
                    connectWithCode(); true
                } else false
            }
            layoutParams =
                LinearLayout.LayoutParams(dp(180), dp(48))
                    .apply { topMargin = dp(8) }
        }
        connectActions.addView(pairCodeInput)
        pairCodeBtn = btn("Connect with code") {
            connectWithCode() }.apply {
            maxLines = 1
            layoutParams =
                LinearLayout.LayoutParams(dp(180), dp(48))
                    .apply { topMargin = dp(8) }
        }
        connectActions.addView(pairCodeBtn)
        connectBtn = btn("Tap to connect", true) {
            connectTap() }.apply {
            layoutParams =
                LinearLayout.LayoutParams(dp(180), dp(48))
                    .apply { topMargin = dp(8) }
        }
        connectActions.addView(connectBtn)
        connectPanel.addView(connectActions)
        macCard.addView(connectPanel)

        macCard.addView(View(this).apply {
            setBackgroundColor(AppTheme.strokeSoft(this@MainActivity))
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
                .apply { topMargin = dp(14); bottomMargin = dp(12) }
        })

        // Device naam heading controls ke upar nahi
        // (rn, 28 Dec 2026): naam sirf device card
        // par hai. Neeche sirf status line bachi,
        // khaali gap nahi.
        macNameTv = label("", 15f, INK, true).apply {
            visibility = View.GONE
        }
        macSubTv = label("Not connected", 11f, MUTED).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val activeTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(macSubTv)
        }
        // Naam ke bagal type pill nahi (rn photo): naam ek
        // hi baar. Disconnect link symbol tap se hai
        // (v1.0.9), naam ke bagal nahi.
        activeHeadRow = row(activeTexts,
            weights = listOf(1f), gap = 6)
        macCard.addView(activeHeadRow)
        // Controls upar, device naam ke paas (rn):
        // Lock/Unlock toggle, Mute/Unmute, Volume, phir
        // Wi-Fi aur Bluetooth symbol — ek hi row mein.
        // Sleep control dono tab se gaya (rn v6.10).
        topDynamicHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // v6.08 (rn): Bluetooth symbol aadha dikhta tha —
            // fixed-width buttons card se bahar ja rahe the.
            // Ab saare 5 controls barabar weight mein, row
            // kabhi overflow/clip nahi hogi. Host weight =
            // andar ke 3 buttons (Lock/Mute/Volume), taaki
            // Wi-Fi/Bluetooth ke barabar size rahe (v6.10).
            layoutParams = LinearLayout.LayoutParams(0, -2, 3f)
        }
        topControlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(8) }
            addView(topDynamicHost)
        }
        macCard.addView(topControlRow)

        internetPill = label("", 11f, MUTED)
            .apply { visibility = View.GONE }
        macCard.addView(internetPill)

        controlsHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        }
        macCard.addView(controlsHost)

        // Send Files + Send Photo bagal mein, seedha
        // selected device ko. Koi glow nahi.
        // v6.08 (rn): naam sirf "Send Files"; click =
        // seedha multi-file picker, beech mein koi
        // option-choice step bilkul nahi.
        sendFilesBtn = smallBtn("📁 Send Files") {
            when {
                selectedDevice == "pc" &&
                    !AppState.pcConnected ->
                    toast("Connect to your Windows PC first")
                selectedDevice != "pc" &&
                    !AppState.connected ->
                    toast("Connect to your MacBook first")
                else -> pickFile()
            }
        }
        // Camera + Gallery ek hi option (v6.09):
        // "Send Photo" tap par Camera/Gallery choice.
        sendPhotoBtn = smallBtn("📷 Send Photo") {
            when {
                selectedDevice == "pc" &&
                    !AppState.pcConnected ->
                    toast("Connect to your Windows PC first")
                selectedDevice != "pc" &&
                    !AppState.connected ->
                    toast("Connect to your MacBook first")
                else -> sendPhotoChoice()
            }
        }
        sendRow = row(sendFilesBtn, sendPhotoBtn,
            weights = listOf(1f, 1f), gap = 8).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        }
        macCard.addView(sendRow)
        primaryHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(8) }
        }
        macCard.addView(primaryHost)

        // Mac Wi-Fi / Bluetooth symbol bhi upar wali
        // controls row mein, device naam ke paas (rn).
        val wifiBtn = ImageButton(this).apply {
            setImageResource(R.drawable.wifi_off)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            cropToPadding = false
            setPadding(dp(9), dp(8), dp(9), dp(8))
            background = rounded(CARD2, 12,
                AppTheme.stroke(this@MainActivity))
            contentDescription = "Wi-Fi on/off"
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
                .apply { leftMargin = dp(6) }
        }
        wifiBtn.setOnClickListener {
            val pc = selectedDevice == "pc"
            val devName = if (pc) "Windows PC" else "MacBook"
            val key = if (pc) "pc_wifi_on" else "mac_wifi_on"
            val on = !Hub.prefs(this).getBoolean(key, true)
            fun applyWifi() {
                Hub.prefs(this).edit()
                    .putBoolean(key, on).apply()
                paintRadioIcons()
                deviceCmd("mac_wifi",
                    if (on) "$devName Wi-Fi on"
                    else "$devName Wi-Fi off",
                    JSONObject().put("on", on))
            }
            if (!on) {
                AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
                    .setTitle("Turn $devName Wi-Fi off?")
                    .setMessage("MyDesk Plus will disconnect. " +
                        "Turn Wi-Fi back on from the " +
                        "$devName to reconnect.")
                    .setPositiveButton("Turn off") { _, _ ->
                        applyWifi() }
                    .setNegativeButton("Cancel", null).show()
            } else applyWifi()
        }
        macWifiBtn = wifiBtn
        topControlRow.addView(wifiBtn)
        val btBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_bluetooth)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            cropToPadding = false
            setPadding(dp(9), dp(8), dp(9), dp(8))
            background = rounded(CARD2, 12,
                AppTheme.stroke(this@MainActivity))
            contentDescription = "Bluetooth on/off"
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
                .apply { leftMargin = dp(6) }
        }
        btBtn.setOnClickListener {
            val pc = selectedDevice == "pc"
            val devName = if (pc) "Windows PC" else "MacBook"
            val key = if (pc) "pc_bt_on" else "mac_bt_on"
            val on = !Hub.prefs(this).getBoolean(key, true)
            Hub.prefs(this).edit()
                .putBoolean(key, on).apply()
            paintRadioIcons()
            deviceCmd("mac_bluetooth",
                if (on) "$devName Bluetooth on"
                else "$devName Bluetooth off",
                JSONObject().put("on", on))
        }
        macBtBtn = btBtn
        topControlRow.addView(btBtn)
        paintRadioIcons()

        // Clipboard ke neeche wala explanatory
        // paragraph delete (rn, 28 Dec 2026): koi
        // text view nahi, khaali gap bhi nahi.

        transferCancelBtn = btn("Cancel transfer") {
            AppState.requestTransferCancel()
            macCmd("transfer_cancel", "Transfer cancelled",
                quiet = true)
        }.apply {
            setTextColor(RED)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, dp(48))
                .apply { topMargin = dp(8) }
        }
        macCard.addView(transferCancelBtn)
        col.addView(macCard)

        // WhatsApp / Instagram / Facebook Social tab
        // mein hai (v1.0.9 main tab bar); Dashboard par
        // duplicate card nahi.

        // Connect panel ab macCard ke andar hai (v6.05),
        // alag Pair card gaya.

        // Auto Clipboard Sync dashboard section gaya
        // (rn v6.06) — clipboard feature aur Settings >
        // Clipboard waisi hi kaam karte hain.

        meshSignature = ""
        paintMesh()
        return pageScroll(col)
    }

    private fun pcOfflineToast() {
        toast("Windows PC is not connected yet — tap the " +
            "Windows PC card above and connect first")
    }

    private fun selectedConnected(): Boolean =
        if (selectedDevice == "pc") AppState.pcConnected
        else AppState.connected

    private fun selectDevice(key: String) {
        if (key == "mac" && !showMac()) return
        if (key == "pc" && !showPc()) return
        // Usi device par dobara click = panel band,
        // dusre device par click = uska panel khula.
        connectPanelOpen =
            !(selectedDevice == key && connectPanelOpen)
        selectedDevice = key
        meshSignature = ""
        paintMesh()
        paintConnectPanel()
        // Naam/status/controls turant selected device ke.
        if (::macNameTv.isInitialized) paintSelectedPanel()
    }

    // Link symbol tap (v1.0.9 rn): usi device ka
    // connect/disconnect. Pehle wahi device select
    // hota hai, phir connected ho to wahi purana
    // disconnect()/disconnectPc(), na ho to wahi
    // Connect + Allow flow (connectTap selected slot
    // par hi chalta hai, galat device kabhi nahi).
    private fun onLinkTap(key: String) {
        if (key == "mac" && !showMac()) return
        if (key == "pc" && !showPc()) return
        selectedDevice = key
        val conn = if (key == "pc") AppState.pcConnected
            else AppState.connected
        if (conn) {
            connectPanelOpen = false
            meshSignature = ""
            paintMesh(); paintConnectPanel()
            if (::macNameTv.isInitialized)
                paintSelectedPanel()
            if (key == "pc") disconnectPc() else disconnect()
        } else {
            connectPanelOpen = true
            meshSignature = ""
            paintMesh(); paintConnectPanel()
            if (::macNameTv.isInitialized)
                paintSelectedPanel()
            connectTap()
        }
    }

    private fun paintConnectPanel() {
        if (!::connectPanel.isInitialized) return
        ensureVisibleSelection()
        if (noDeviceShown()) {
            connectPanel.visibility = View.GONE
            connectHint.visibility = View.GONE
            return
        }
        val mac = selectedDevice == "mac"
        val devConnected =
            if (mac) AppState.connected else AppState.pcConnected
        val show = connectPanelOpen && !devConnected
        connectPanel.visibility =
            if (show) View.VISIBLE else View.GONE
        connectHint.visibility =
            if ((AppState.connected && AppState.pcConnected) ||
                connectPanelOpen)
                View.GONE else View.VISIBLE
        connectTitle.text =
            if (mac) "Connect MacBook" else "Connect Windows PC"
        connectSub.text = if (mac)
            "Keep MyDesk Plus open on your MacBook on " +
                "the same Wi-Fi (or this phone's " +
                "hotspot), tap Connect below, then " +
                "tap Allow on your MacBook. Or scan its " +
                "QR code, or enter the 6-digit pairing " +
                "code shown there."
        else "Keep MyDesk Plus open on your Windows PC " +
            "on the same Wi-Fi (or this phone's " +
            "hotspot), tap Connect below, then " +
            "tap Allow on your Windows PC. Or scan its " +
            "QR code, or enter the 6-digit pairing " +
            "code shown there."
        // Windows panel: "Tap to connect" nahi, "Connect".
        connectBtn.text = if (mac) "Tap to connect"
            else "Connect"
        // Slot badla to purana typed code saaf: ek
        // device ka code doosre slot par na jaye.
        // Verify chalte waqt input/button band rahein.
        if (::pairCodeInput.isInitialized) {
            if (pairCodeSlot != selectedDevice &&
                !pairCodeBusy) {
                pairCodeSlot = selectedDevice
                pairCodeInput.setText("")
            }
            pairCodeInput.isEnabled = !pairCodeBusy
            pairCodeInput.alpha =
                if (pairCodeBusy) 0.5f else 1f
        }
        if (::pairCodeBtn.isInitialized) {
            pairCodeBtn.isEnabled = !pairCodeBusy
            pairCodeBtn.alpha =
                if (pairCodeBusy) 0.5f else 1f
            pairCodeBtn.text = if (pairCodeBusy)
                "Connecting…" else "Connect with code"
        }
        connectActions.visibility = View.VISIBLE
    }

    private fun confirmCmd(title: String, message: String,
                           action: String, okMsg: String) {
        AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
            .setTitle(title).setMessage(message)
            .setPositiveButton(title.substringBefore(" ")) { _, _ ->
                deviceCmd(action, okMsg) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun volumeDialog() {
        val pc = selectedDevice == "pc"
        val devName = if (pc) "Windows PC" else "MacBook"
        if (!selectedConnected()) {
            toast("Connect to your $devName first"); return
        }
        val volKey = if (pc) "pc_volume" else "mac_volume"
        val cur = Hub.prefs(this).getInt(volKey, 50)
            .coerceIn(0, 100)
        val valueTv = label("$devName volume $cur%", 15f, INK, true)
        val bar = SeekBar(this).apply {
            max = 100; progress = cur
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        sb: SeekBar?, v: Int, fromUser: Boolean) {
                        valueTv.text = "$devName volume $v%"
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        val v = sb?.progress ?: return
                        Hub.prefs(this@MainActivity).edit()
                            .putInt(volKey, v).apply()
                        deviceCmd("mac_volume",
                            "$devName volume $v%",
                            JSONObject().put("volume", v))
                    }
                })
        }
        val host = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
            addView(valueTv); addView(bar)
        }
        AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
            .setTitle("Volume").setView(host)
            .setPositiveButton("Done", null).show()
    }

    private fun controlCell(icon: String, text: String,
                            enabled: Boolean,
                            click: () -> Unit): Button =
        Button(this).apply {
            this.text = "$icon\n$text"; isAllCaps = false
            textSize = 10.5f; maxLines = 2
            gravity = Gravity.CENTER
            setTextColor(if (enabled) INK else MUTED)
            background = rounded(CARD2, 12,
                AppTheme.stroke(this@MainActivity))
            setPadding(dp(2), dp(8), dp(2), dp(8))
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
            setOnClickListener { if (enabled) click() }
        }

    // Har device card ke CPU/GPU/RAM (v1.0.9 rn):
    // Disconnect button ki jagah, usi device ke live
    // values. Disconnected ho ya data taaza na aaya ho
    // to dash (red) — purani/stale value kabhi nahi,
    // mock kabhi nahi. PC GPU bhi asal value hi
    // dikhta hai jab PC app bheje.
    private fun paintCardStats(host: LinearLayout,
                               mac: Boolean) {
        val fresh = if (mac) AppState.connected &&
            System.currentTimeMillis() -
                AppState.macStatusAt < 15000
        else AppState.pcConnected &&
            System.currentTimeMillis() -
                AppState.pcStatusAt < 20000
        fun v(x: Int) = if (fresh && x in 0..100) x else -1
        val stats = if (mac) listOf(
            Triple("CPU", v(AppState.macCpu),
                AppTheme.statCpu(this@MainActivity)),
            Triple("GPU", v(AppState.macGpu),
                AppTheme.statGpu(this@MainActivity)),
            Triple("RAM", v(AppState.macRam),
                AppTheme.statRam(this@MainActivity)))
        else listOf(
            Triple("CPU", v(AppState.pcCpu),
                AppTheme.statCpu(this@MainActivity)),
            Triple("GPU", v(AppState.pcGpu),
                AppTheme.statGpu(this@MainActivity)),
            Triple("RAM", v(AppState.pcRam),
                AppTheme.statRam(this@MainActivity)))
        val sig = stats.joinToString(",") { "${it.second}" }
        if (host.tag == sig) return
        host.tag = sig
        host.removeAllViews()
        stats.forEachIndexed { i, (name, value, color) ->
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = rounded(CARD2, 10,
                    AppTheme.stroke(this@MainActivity))
                setPadding(dp(4), dp(6), dp(4), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    0, -2, 1f).apply {
                    if (i > 0) leftMargin = dp(6) }
            }
            box.addView(label(name, 8.5f, MUTED, true)
                .apply { gravity = Gravity.CENTER })
            box.addView(label(
                if (value >= 0) "$value%" else "—",
                13f, if (value >= 0) color else RED, true)
                .apply { gravity = Gravity.CENTER })
            val track = FrameLayout(this).apply {
                background = rounded(
                    AppTheme.track(this@MainActivity), 4)
                layoutParams = LinearLayout.LayoutParams(
                    -1, dp(3)).apply { topMargin = dp(3) }
            }
            if (value > 0) track.addView(View(this).apply {
                background = rounded(color, 4)
                layoutParams = FrameLayout.LayoutParams(
                    0, -1).apply {
                    width = (resources.displayMetrics
                        .widthPixels * 0.11f * value / 100f)
                        .toInt().coerceAtLeast(dp(3))
                }
            })
            box.addView(track)
            host.addView(box)
        }
    }

    private fun symbolBtn(icon: String, desc: String,
                          enabled: Boolean,
                          click: () -> Unit) = Button(this).apply {
        text = icon; isAllCaps = false; textSize = 17f
        contentDescription = desc
        gravity = Gravity.CENTER
        setTextColor(INK)
        background = rounded(CARD2, 12,
            AppTheme.stroke(this@MainActivity))
        setPadding(dp(4), dp(6), dp(4), dp(6))
        alpha = if (enabled) 1f else 0.45f
        isEnabled = enabled
        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            .apply { leftMargin = dp(6) }
        setOnClickListener { if (enabled) click() }
    }

    // Galat-device contamination guard: PC slot me Mac ka
    // hostname (.local / MacBook) save ho gaya tha, isliye
    // PC select par neeche MacBook naam aata tha.
    private fun cleanDeviceName(raw: String, pc: Boolean): String {
        val n = raw.trim()
        val low = n.lowercase()
        val looksMac = low.endsWith(".local") ||
            low.contains("macbook") || low.contains("imac") ||
            low.contains("mac mini") || low.contains("mac pro")
        val looksPc = low.contains("windows") ||
            low.contains("desktop-") || low.contains("laptop-")
        return when {
            n.isBlank() -> if (pc) "Windows PC" else "MacBook"
            pc && looksMac -> "Windows PC"
            !pc && looksPc -> "MacBook"
            else -> n.removeSuffix(".local")
        }
    }

    private fun paintSelectedPanel() {
        ensureVisibleSelection()
        if (noDeviceShown()) {
            macNameTv.text = "No device shown"
            macSubTv.text =
                "Turn on MacBook or Windows PC in Settings"
            topControlRow.visibility = View.GONE
            controlsHost.visibility = View.GONE
            primaryHost.visibility = View.GONE
            return
        }
        topControlRow.visibility = View.VISIBLE
        controlsHost.visibility = View.VISIBLE
        primaryHost.visibility = View.VISIBLE
        // MacBook tab aur Windows PC tab ek hi UI/features
        // (rn v6.06): upar Lock/Unlock toggle,
        // Mute/Unmute, Volume, Wi-Fi, Bluetooth; neeche
        // Send Files/Send Photo, Extend + Clipboard.
        // PC tab Mac tab jaisa hi hai.
        // Device connected na ho to uske saare features
        // greyed + disabled; connect action hamesha on.
        val mac = selectedDevice == "mac"
        val connected = selectedConnected()
        val devName = cleanDeviceName(
            if (mac) AppState.macName.ifBlank {
                Hub.prefs(this).getString("mac_name", "MacBook")
                    ?: "MacBook" }
            else AppState.pcName.ifBlank {
                Hub.prefs(this).getString("pc_name", "Windows PC")
                    ?: "Windows PC" }, pc = !mac)
        macNameTv.text = devName
        macSubTv.text = when {
            !connected -> if (mac) "Not connected"
                else if (Hub.pcIp(this).isBlank())
                    "Not paired · Offline" else "Not connected"
            mac && AppState.transport == "Bluetooth" ->
                "Connected by Bluetooth" +
                    if (AppState.latencyMs > 0)
                        " · ${AppState.latencyMs} ms" else ""
            mac && AppState.latencyMs > 0 ->
                "Connected on Wi-Fi · ${AppState.latencyMs} ms"
            !mac && AppState.pcLatencyMs > 0 ->
                "Connected on Wi-Fi · ${AppState.pcLatencyMs} ms"
            else -> "Connected on Wi-Fi"
        }
        topControlRow.visibility = View.VISIBLE
        sendFilesBtn.text = "📁 Send Files"
        val featAlpha = if (connected) 1f else 0.45f
        for (b in listOf(sendFilesBtn, sendPhotoBtn)) {
            b.alpha = featAlpha
            b.isEnabled = connected
        }
        macWifiBtn?.apply {
            isEnabled = connected; alpha = featAlpha }
        macBtBtn?.apply {
            isEnabled = connected; alpha = featAlpha }
        paintRadioIcons()

        val en = connected
        val locked = if (mac) macLocked else pcLocked
        val muted = if (mac) AppState.macMuted
            else AppState.pcMuted
        topDynamicHost.removeAllViews()
        val lockBtn = symbolBtn(
            if (locked) "🔓" else "🔒",
            if (locked) "Unlock" else "Lock", en) {
            if (locked) {
                // Unlock phone se mumkin nahi (Mac/Windows
                // password maangte hain) — icon locked hi
                // rahega, jhootha unlocked nahi dikhega.
                deviceCmd("mac_unlock",
                    "Unlock from the phone is not " +
                        "possible — unlock the $devName " +
                        "on the $devName itself.")
            } else {
                if (mac) macLocked = true else pcLocked = true
                meshSignature = ""; refreshUi()
                deviceCmd("mac_lock", "$devName locked")
            }
        }.apply {
            layoutParams =
                LinearLayout.LayoutParams(0, dp(44), 1f)
        }
        topDynamicHost.addView(lockBtn)
        // Sleep control Mac + Windows dono tab se gaya
        // (rn v6.10); backend command unused reh sakta hai.
        muteBtn = symbolBtn(
            if (muted == true) "🔇" else "🔊",
            if (muted == true) "Unmute" else "Mute", en) {
            val target = !(muted ?: false)
            if (mac) AppState.macMuted = target
            else AppState.pcMuted = target
            meshSignature = ""; refreshUi()
            deviceCmd("mac_mute",
                if (target) "$devName muted"
                else "$devName unmuted",
                JSONObject().put("muted", target))
        }
        topDynamicHost.addView(muteBtn)
        // Volume Mute ke bagal mein, proper speaker/
        // volume icon (vector), slider wala symbol nahi.
        topDynamicHost.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_volume)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            cropToPadding = false
            setPadding(dp(9), dp(8), dp(9), dp(8))
            setColorFilter(INK)
            background = rounded(CARD2, 12,
                AppTheme.stroke(this@MainActivity))
            contentDescription = "Volume"
            alpha = if (en) 1f else 0.45f
            isEnabled = en
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
                .apply { leftMargin = dp(6) }
            setOnClickListener { if (en) volumeDialog() }
        })

        controlsHost.removeAllViews()
        primaryHost.removeAllViews()
        // Change 25 (rn correction): Extend option Android
        // se remove — premium nahi karna tha.
        // Second Monitor ka auto-open rasta alag hai, woh
        // band nahi hua.
        val primary: List<Button> = buildList {
            add(smallBtn("📋 Clipboard") {
                if (mac) clipboardHistoryDialog()
                else sendClipboardToPc()
            })
            // Shutdown PC (rn, 28 Dec 2026): sirf PC
            // controls me, confirmation ke baad.
            if (!mac) add(smallBtn("⏻ Shutdown PC") {
                AlertDialog.Builder(this@MainActivity,
                    AppTheme.dialogTheme(this@MainActivity))
                    .setTitle("Shutdown Windows PC?")
                    .setMessage("Your PC will shut down " +
                        "in 5 seconds. Save your work " +
                        "on the PC first.")
                    .setPositiveButton("Shutdown") { _, _ ->
                        deviceCmd("pc_shutdown",
                            "PC is shutting down in " +
                                "5 seconds ✓")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }.apply { setTextColor(RED) })
        }
        primary.forEachIndexed { i, b ->
            b.textSize = 12f
            b.alpha = featAlpha
            b.isEnabled = connected
            primaryHost.addView(b,
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (i > 0) leftMargin = dp(8) })
        }
    }

    private fun paintMesh() {
        if (!::macNode.isInitialized) return
        ensureVisibleSelection()
        val showMacNow = showMac()
        val showPcNow = showPc()
        val noneShown = !showMacNow && !showPcNow
        macNode.visibility =
            if (showMacNow) View.VISIBLE else View.GONE
        pcNode.visibility =
            if (showPcNow) View.VISIBLE else View.GONE
        linkCol.visibility =
            if (showMacNow && showPcNow) View.VISIBLE
            else View.GONE
        deviceRow.visibility =
            if (noneShown) View.GONE else View.VISIBLE
        noDeviceTv.visibility =
            if (noneShown) View.VISIBLE else View.GONE
        activeHeadRow.visibility =
            if (noneShown) View.GONE else View.VISIBLE
        sendRow.visibility =
            if (noneShown) View.GONE else View.VISIBLE
        val connected = AppState.connected
        val pcConnected = AppState.pcConnected
        val mac = selectedDevice == "mac"
        // rn (27 Dec 2026): Mac connect = green, PC
        // connect = green, connect nahi = red — selected
        // ho ya na ho. Selected moti border se alag
        // samajh aayega, colour rule nahi tootega.
        macNode.background = rounded(
            if (connected) AppTheme.greenBg(this@MainActivity)
            else AppTheme.dangerBg(this@MainActivity), 18,
            if (connected) GREEN else RED,
            if (mac) 3 else 1)
        pcNode.background = rounded(
            if (pcConnected)
                AppTheme.greenBg(this@MainActivity)
            else AppTheme.dangerBg(this@MainActivity), 18,
            if (pcConnected) GREEN else RED,
            if (!mac) 3 else 1)
        // GONE nahi, INVISIBLE: dono cards ki unchai
        // barabar, CPU/GPU/RAM row aligned rahe.
        macBadge.visibility =
            if (mac) View.VISIBLE else View.INVISIBLE
        pcBadge.visibility =
            if (!mac) View.VISIBLE else View.INVISIBLE
        macBadge.setTextColor(
            if (connected) GREEN else RED)
        pcBadge.setTextColor(
            if (pcConnected) GREEN else RED)
        macLinkIv?.apply {
            setColorFilter(if (connected) GREEN else RED)
            background = rounded(
                if (connected)
                    AppTheme.greenBg(this@MainActivity)
                else AppTheme.dangerBg(this@MainActivity),
                20, if (connected) GREEN else RED)
        }
        pcLinkIv?.apply {
            setColorFilter(if (pcConnected) GREEN else RED)
            background = rounded(
                if (pcConnected)
                    AppTheme.greenBg(this@MainActivity)
                else AppTheme.dangerBg(this@MainActivity),
                20, if (pcConnected) GREEN else RED)
        }
        val name = cleanDeviceName(
            AppState.macName.ifBlank {
                Hub.prefs(this).getString("mac_name", "MacBook")
                    ?: "MacBook" }, pc = false)
        macNodeName.text = name
        // PC card par bhi saamne wale device ka asal
        // naam (v1.0.9 rn), sirf "Windows PC" nahi.
        pcNodeName.text = cleanDeviceName(
            AppState.pcName.ifBlank {
                Hub.prefs(this).getString("pc_name",
                    "Windows PC") ?: "Windows PC" },
            pc = true)
        macLinkIv?.contentDescription =
            if (connected) "Disconnect $name"
            else "Connect $name"
        pcLinkIv?.contentDescription =
            if (pcConnected)
                "Disconnect ${pcNodeName.text}"
            else "Connect ${pcNodeName.text}"
        macNodeSub.text = when {
            !connected -> "● Offline"
            AppState.latencyMs > 0 ->
                "● Connected · Wi-Fi · ${AppState.latencyMs} ms"
            else -> "● Connected · Wi-Fi"
        }
        batteryPill.text = "Battery " +
            if (connected && AppState.macBattery >= 0)
                "${AppState.macBattery}%" +
                    if (AppState.macCharging) " ⚡" else ""
            else "—"
        macNodeSub.setTextColor(
            if (connected)
                AppTheme.greenInk(this@MainActivity)
            else AppTheme.dangerInk(this@MainActivity))
        batteryPill.setTextColor(
            if (connected)
                AppTheme.greenInk(this@MainActivity)
            else AppTheme.dangerInk(this@MainActivity))
        pcNodeSub.text = when {
            pcConnected && AppState.pcLatencyMs > 0 ->
                "● Connected · Wi-Fi · ${AppState.pcLatencyMs} ms"
            pcConnected -> "● Connected · Wi-Fi"
            else -> "● Offline"
        }
        pcNodePill.text = "Battery " + when {
            pcConnected && AppState.pcBattery >= 0 ->
                "${AppState.pcBattery}%" +
                    if (AppState.pcCharging) " ⚡" else ""
            else -> "—"
        }
        pcNodeSub.setTextColor(
            if (pcConnected)
                AppTheme.greenInk(this@MainActivity)
            else AppTheme.dangerInk(this@MainActivity))
        pcNodePill.setTextColor(
            if (pcConnected)
                AppTheme.greenInk(this@MainActivity)
            else AppTheme.dangerInk(this@MainActivity))
        storagePill.text = "Storage " + when {
            connected && AppState.macStoragePct >= 0 ->
                "${AppState.macStoragePct}%"
            connected && AppState.macDiskPct >= 0 ->
                "${AppState.macDiskPct}%"
            connected && AppState.macDisk >= 0 ->
                "${AppState.macDisk}%"
            else -> "—"
        }
        pcStoragePill.text = "Storage " + when {
            pcConnected && AppState.pcStoragePct >= 0 ->
                "${AppState.pcStoragePct}%"
            pcConnected && AppState.pcDiskPct >= 0 ->
                "${AppState.pcDiskPct}%"
            else -> "—"
        }
        storagePill.setTextColor(
            if (connected)
                AppTheme.greenInk(this@MainActivity)
            else AppTheme.dangerInk(this@MainActivity))
        pcStoragePill.setTextColor(
            if (pcConnected)
                AppTheme.greenInk(this@MainActivity)
            else AppTheme.dangerInk(this@MainActivity))
        // v1.0.9 (rn): dono cards ke apne CPU/GPU/RAM,
        // selected ho ya na ho.
        paintCardStats(macStatsHost, mac = true)
        paintCardStats(pcStatsHost, mac = false)
        val clipOn =
            AppState.autoClipboardSyncEnabled(this)
        clipSwitch?.let {
            if (it.isChecked != clipOn) {
                suppressSwitch = true
                it.isChecked = clipOn
                suppressSwitch = false
            }
        }
        // DND switch asal haalat dikhaye (system ya
        // fallback), Mac/PC/system se badle to bhi.
        DndSync.checkSystemChanged(this)
        dndSwitch?.let {
            val on = DndSync.state(this).effectiveOn
            if (it.isChecked != on) {
                suppressSwitch = true
                it.isChecked = on
                suppressSwitch = false
            }
        }
        dndSub?.text = DndSync.statusText(this)
        connDevicesSub?.text =
            "Mac: " + (if (connected) "Connected"
                       else "Disconnected") +
                " · Windows PC: " +
                if (pcConnected) "Connected" else "Offline"
        AppState.macLocked?.let { macLocked = it }
        AppState.pcLocked?.let { pcLocked = it }
        val sig = listOf(selectedDevice, showMacNow,
            showPcNow, connected,
            pcConnected, AppState.macMuted, AppState.pcMuted,
            AppState.macCpu < 0, AppState.pcCpu < 0,
            AppState.transport, name, macLocked, pcLocked)
            .joinToString("|")
        if (sig != meshSignature) {
            meshSignature = sig
            paintSelectedPanel()
        }
    }

    private fun requestTaskManager() {
        if (selectedDevice != "mac" || !AppState.connected) return
        thread {
            Hub.sendCommandDetailed(this, "desktop",
                "task_manager_request", JSONObject())
        }
    }

    private fun showAccessibilityGuide() {
        AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
            .setTitle("Allow Live Control — guide")
            .setMessage(
                "Live control lets your MacBook tap, scroll and type on " +
                "this phone from your MacBook. Android asks once:\n\n" +
                "1. Tap Open Accessibility Settings below.\n" +
                "2. Open Installed apps (some phones: Downloaded apps).\n" +
                "3. Tap MyDesk Plus Live Control, turn the switch ON, tap Allow.\n" +
                "4. Come back to MyDesk. It will say " +
                "\u201CLive control is on\u201D.\n\n" +
                "Switch greyed out or \u201CRestricted setting\u201D?\n" +
                "Phone Settings > Apps > MyDesk Plus > top-right menu (\u22EE) > " +
                "Allow restricted settings. Then repeat steps 1-3.\n\n" +
                "Still denied? Turn MyDesk Live Control OFF and ON again " +
                "in Accessibility settings, then reopen MyDesk Plus.")
            .setPositiveButton("Open Accessibility Settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // Banking mode (rn, 25 Dec 2026): YONO SBI jaise bank
    // apps on accessibility service ko "suspicious" bolkar
    // ruk jaate hain. MyDesk pehle hi banking/payment apps
    // ke bahar rehta hai, phir bhi koi bank app roke to
    // yahan se Live Control ek tap mein band karke bank app
    // kholo; kaam ke baad Accessibility settings se dobara
    // on karna padta hai (Android ka niyam, app khud on
    // nahi kar sakti).
    private fun showBankingMode() {
        if (!LiveControlService.isRunning()) {
            AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
                .setTitle("Banking mode")
                .setMessage(
                    "Live Control is already off (it pauses " +
                    "itself when a banking app opens), so " +
                    "MyDesk is not the reason a banking app " +
                    "is stopping. Reopen the bank app. " +
                    "To turn Live Control back on: tap " +
                    "below, Installed apps > MyDesk Plus Live " +
                    "Control > ON. " +
                    "If it still shows a suspicious accessibility " +
                    "service, another app has Accessibility on: " +
                    "phone Settings > Accessibility > Installed " +
                    "apps, and turn off the one you do not need.")
                .setPositiveButton("Open Accessibility Settings") { _, _ ->
                    startActivity(Intent(
                        Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton("Close", null)
                .show()
            return
        }
        AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
            .setTitle("Banking mode — pause Live Control?")
            .setMessage(
                "Some banking apps (like YONO SBI) stop if any " +
                "accessibility service is on. MyDesk Live " +
                "Control is gesture-only (it cannot read your " +
                "screen) and now pauses itself the moment a " +
                "banking app opens — reopen the bank app " +
                "after that and it should open. You can also " +
                "pause it here first, then open the bank " +
                "app.\n\n" +
                "While paused, your MacBook cannot tap, scroll " +
                "or type on this phone. Everything else keeps " +
                "working. To turn Live Control back on later: " +
                "phone Settings > Accessibility > Installed " +
                "apps > MyDesk Plus Live Control > ON.")
            .setPositiveButton("Pause for banking") { _, _ ->
                if (LiveControlService.pauseForBanking()) {
                    live("Live Control paused for banking — " +
                        "open your bank app now")
                    toast("Live Control paused. Open your bank app.")
                } else {
                    toast("Could not pause here — turn MyDesk " +
                        "Live Control off in Accessibility settings")
                    startActivity(Intent(
                        Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --------------------------------------------------------- Settings
    private fun settingRow(icon: String, title: String,
                           sub: String, trailing: View? = null,
                           subRef: ((TextView) -> Unit)? = null,
                           click: (() -> Unit)? = null):
            LinearLayout {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(CARD2, 16,
                AppTheme.stroke(this@MainActivity))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(8) }
            if (click != null) {
                isClickable = true
                setOnClickListener { click() }
            }
        }
        r.addView(label(icon, 15f, INK).apply {
            gravity = Gravity.CENTER
            background = rounded(AppTheme.pillBg(this@MainActivity), 12,
                AppTheme.stroke(this@MainActivity))
            setPadding(0, dp(7), 0, dp(7))
            // Har row ka icon box ek chaudaai: title
            // sab rows mein ek line se shuru.
            layoutParams =
                LinearLayout.LayoutParams(dp(40), -2)
        })
        val subTv = label(sub, 11f, MUTED).apply { maxLines = 2 }
        subRef?.invoke(subTv)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 13.5f, INK, true))
            addView(subTv)
        }
        r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f)
            .apply { leftMargin = dp(10) })
        if (trailing != null) r.addView(trailing)
        else if (click != null) r.addView(
            label("›", 18f, MUTED))
        // Universal Search ke Settings result se yahi
        // row scroll + highlight hoti hai (title hi
        // index ki key hai, SettingsIndex).
        r.tag = title
        settingsRows[title] = r
        return r
    }

    /**
     * Settings kholkar usi option tak scroll +
     * highlight (Universal Search Settings result,
     * rn v1.0.9). Option na mile to sirf Settings
     * khulti hai, galat jagah highlight nahi hota.
     */
    private fun highlightSetting(title: String) {
        showPage(1)
        val row = settingsRows[title] ?: return
        val scroll = settingsScroll ?: return
        highlightedSettingRow?.background =
            rounded(CARD2, 16, AppTheme.stroke(this))
        highlightedSettingRow = row
        row.background = rounded(
            AppTheme.greenBg(this), 16, GREEN, 2)
        scroll.post {
            // Row ki asal jagah: head card + row offset.
            var y = row.top
            var parent = row.parent as? View
            while (parent != null &&
                parent != scroll.getChildAt(0)) {
                y += parent.top
                parent = parent.parent as? View
            }
            scroll.smoothScrollTo(0,
                (y - dp(16)).coerceAtLeast(0))
        }
        handler.postDelayed({
            if (highlightedSettingRow == row) {
                row.background = rounded(CARD2, 16,
                    AppTheme.stroke(this))
                highlightedSettingRow = null
            }
        }, 2_500L)
    }

    private fun settingSwitch(key: String, def: Boolean,
                              title: String): Switch =
        Switch(this).apply {
            isChecked = AppState.getBool(
                this@MainActivity, key, def)
            setOnCheckedChangeListener { _, v ->
                if (suppressSwitch) return@setOnCheckedChangeListener
                AppState.setBool(this@MainActivity, key, v)
                toast("$title ${if (v) "on" else "off"}")
                refreshUi()
            }
        }

    // Phone detail (Connected Devices ke liye) —
    // naam, model, Android version, battery, app
    // version. Sab device se live padha, mock nahi.
    private fun phoneDeviceName(): String {
        val n = try {
            Settings.Global.getString(contentResolver,
                Settings.Global.DEVICE_NAME)
        } catch (_: Exception) { null }
        return n?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    private fun phoneBatteryText(): String {
        return try {
            val bm = getSystemService(
                Context.BATTERY_SERVICE)
                as android.os.BatteryManager
            val pct = bm.getIntProperty(
                android.os.BatteryManager
                    .BATTERY_PROPERTY_CAPACITY)
            val sticky = registerReceiver(null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = sticky?.getIntExtra(
                android.os.BatteryManager.EXTRA_STATUS, -1)
                ?: -1
            val charging = status ==
                android.os.BatteryManager
                    .BATTERY_STATUS_CHARGING || status ==
                android.os.BatteryManager
                    .BATTERY_STATUS_FULL
            if (pct in 0..100)
                "$pct%" + if (charging) " · Charging" else ""
            else "—"
        } catch (_: Exception) { "—" }
    }

    // Connected Devices (v6.05 rn): har device ka real
    // live status — Mac connected/disconnected (transport
    // + latency + battery jab Mac bheje), Windows PC
    // abhi paired nahi isliye saaf Offline, mock nahi.
    private fun connectedDevicesText(): String {
        val name = AppState.macName.ifBlank {
            Hub.prefs(this).getString("mac_name", "MacBook")
                ?: "MacBook" }
        val macLine = if (AppState.connected) {
            val via = if (AppState.transport == "Bluetooth")
                "Bluetooth" else "Wi-Fi"
            val lat = if (AppState.latencyMs > 0)
                " · ${AppState.latencyMs} ms" else ""
            val bat = if (AppState.macBattery >= 0)
                "\n   Battery: ${AppState.macBattery}%" +
                    if (AppState.macCharging)
                        " · Charging" else ""
            else ""
            "💻 $name (Mac)\n   ● Connected · $via$lat$bat"
        } else if (Hub.ip(this).isNotBlank())
            "💻 $name (Mac)\n   ○ Disconnected"
        else
            "💻 MacBook (Mac)\n   ○ Not paired yet"
        val pcName = AppState.pcName.ifBlank {
            Hub.prefs(this).getString("pc_name", "Windows PC")
                ?: "Windows PC" }
        val pcLine = when {
            AppState.pcConnected -> {
                val lat = if (AppState.pcLatencyMs > 0)
                    " · ${AppState.pcLatencyMs} ms" else ""
                val bat = if (AppState.pcBattery >= 0)
                    "\n   Battery: ${AppState.pcBattery}%" +
                        if (AppState.pcCharging)
                            " · Charging" else ""
                else ""
                "🖥️ $pcName (Windows PC)\n" +
                    "   ● Connected · Wi-Fi$lat$bat"
            }
            Hub.pcIp(this).isNotBlank() ->
                "🖥️ $pcName (Windows PC)\n   ○ Disconnected"
            else ->
                "🖥️ Windows PC\n   ○ Offline · Not paired yet"
        }
        return macLine + "\n\n" + pcLine +
            "\n\n📱 ${phoneDeviceName()} (This phone)\n" +
            "   Battery: ${phoneBatteryText()}"
    }

    // Add Device (v1.0.9 rn): pehle device chuno
    // (MacBook / Windows PC), phir network. Same Wi-Fi
    // aur phone hotspot dono ek hi local network hain
    // — wahi purana discovery + Connect + Allow flow
    // chalta hai, aur Connected tabhi dikhta hai jab
    // Allow ke baad ping se verify ho jaye (connectTap).
    // Other network par relay chahiye jo abhi hai hi
    // nahi: saaf message, koi connect koshish nahi,
    // koi jhootha Connected nahi. Data har haalat me
    // AES-256-GCM encrypted (Allow pairing token).
    private fun showAddDeviceDialog() {
        val macState = if (AppState.connected)
            " · Connected" else ""
        val pcState = if (AppState.pcConnected)
            " · Connected" else ""
        AlertDialog.Builder(
            this, AppTheme.dialogTheme(this))
            .setTitle("Add Device")
            .setItems(arrayOf(
                "💻 MacBook$macState",
                "🖥️ Windows PC$pcState")) { _, which ->
                addDeviceNetworkChoice(pc = which == 1)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addDeviceNetworkChoice(pc: Boolean) {
        val devName = if (pc) "Windows PC" else "MacBook"
        val already = if (pc) AppState.pcConnected
            else AppState.connected
        if (already) {
            // Pehle se connected hai — dobara jhootha
            // connect flow nahi, saaf batao.
            AlertDialog.Builder(
                this, AppTheme.dialogTheme(this))
                .setTitle("Add Device")
                .setMessage("Your $devName is already " +
                    "connected. To connect a different " +
                    "$devName, disconnect this one " +
                    "first from the Dashboard.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        AlertDialog.Builder(
            this, AppTheme.dialogTheme(this))
            .setTitle("Add $devName")
            .setMessage("How is your $devName connected " +
                "to this phone? Your data stays " +
                "end-to-end encrypted (AES-256-GCM) " +
                "either way.")
            .setItems(arrayOf(
                "Same Wi-Fi",
                "This phone's hotspot",
                "Other network (different Wi-Fi / " +
                    "mobile data)")) { _, which ->
                val network = when (which) {
                    0 -> AddDevice.Network.SAME_WIFI
                    1 -> AddDevice.Network.PHONE_HOTSPOT
                    else -> AddDevice.Network.OTHER_NETWORK
                }
                val plan = AddDevice.plan(network, devName)
                if (!plan.attemptLocalConnect) {
                    // Other network: Mac/PC dono ke liye
                    // saved address par asal direct try;
                    // relay na hone ki limit saaf, aur
                    // verify hue bina Connected kabhi nahi.
                    if (plan.attemptDirectConnect)
                        tryOtherNetwork(pc, devName, plan)
                    return@setItems
                }
                // Device Dashboard par dikhe (Settings
                // on/off off ho to on kar do), wahi slot
                // select, phir asal Connect + Allow flow.
                AppState.setBool(this,
                    if (pc) "show_pc" else "show_mac", true)
                selectedDevice = if (pc) "pc" else "mac"
                connectPanelOpen = true
                meshSignature = ""
                showPage(0)
                paintMesh(); paintConnectPanel()
                if (::macNameTv.isInitialized)
                    paintSelectedPanel()
                live(plan.message)
                connectTap()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // Other network direct try (v1.0.9 rn): Mac aur
    // Windows PC dono slot ke liye usi slot ke saved
    // address par seedha Allow request. VPN/routed
    // network par address reachable ho to Allow + ping
    // verify ke baad hi save/Connected; warna relay
    // na hone ki limit saaf message me, kuch connected
    // nahi dikhta. Doosre slot ka address kabhi nahi.
    private fun tryOtherNetwork(pc: Boolean,
                                devName: String,
                                plan: AddDevice.Plan) {
        val savedIp = if (pc) Hub.pcIp(this) else Hub.ip(this)
        val otherIp = if (pc) Hub.ip(this) else Hub.pcIp(this)
        val savedPort = if (pc) Hub.pcPort(this)
            else Hub.port(this)
        fun failDialog(message: String) {
            AlertDialog.Builder(
                this, AppTheme.dialogTheme(this))
                .setTitle("Add $devName")
                .setMessage(message)
                .setPositiveButton("OK", null)
                .show()
        }
        if (savedIp.isBlank() || savedIp == otherIp) {
            failDialog(
                AddDevice.noSavedAddressMessage(devName))
            return
        }
        live(plan.message)
        toast("Trying your $devName on this network…")
        thread {
            val outcome = Hub.requestConnect(
                this, savedIp, savedPort,
                timeoutMs = 45_000L,
                targetPlatform =
                    ConnectTarget.wantedPlatform(pc))
            val verified = outcome.status == "allowed" &&
                (outcome.platform.isBlank() ||
                    outcome.platform ==
                        ConnectTarget.wantedPlatform(pc))
            val ping = if (verified) Hub.pingAt(
                savedIp, savedPort, outcome.token,
                timeoutMs = 2500) else false to ""
            runOnUiThread {
                if (verified && ping.first) {
                    AppState.setBool(this,
                        if (pc) "show_pc" else "show_mac",
                        true)
                    selectedDevice = if (pc) "pc" else "mac"
                    val name = outcome.name
                        .ifBlank { ping.second }
                        .ifBlank { devName }
                        .let { if (it == "Computer")
                            devName else it }
                    saveConnection(pc, savedIp,
                        outcome.token, savedPort, name,
                        outcome.deviceId)
                    showPage(0)
                    live("Connected to $name ✓")
                    refreshUi()
                } else {
                    val detail = when (outcome.status) {
                        "denied" -> "Connection was " +
                            "denied on your $devName."
                        "timeout" -> "No Allow answer " +
                            "came from your $devName."
                        "allowed" -> "Allow was tapped, " +
                            "but the connection could " +
                            "not be verified."
                        else -> outcome.message
                    }
                    live(AddDevice
                        .otherNetworkFailedMessage(
                            devName, detail))
                    failDialog(AddDevice
                        .otherNetworkFailedMessage(
                            devName, detail))
                    refreshUi()
                }
            }
        }
    }

    private fun showConnectedDevicesDialog() {
        val tv = label(connectedDevicesText(), 14f, INK).apply {
            setPadding(dp(20), dp(16), dp(20), dp(8))
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        devicesDetailTv = tv
        devicesDlg = AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
            .setTitle("Connected Devices")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("OK", null)
            .show()
    }

    // About (v6.05 rn): logo, naam, tagline, version +
    // wahin Check and Install Updates, Previous Version
    // (existing updater logic hi use hota hai).
    private fun showAboutDialog() {
        val host = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(20), dp(24), dp(8))
        }
        host.addView(ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            contentDescription = "MyDesk Plus logo"
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
        })
        host.addView(label("MyDesk Plus", 22f, INK, true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-2, -2)
                .apply { topMargin = dp(10) }
        })
        host.addView(label(
            "MyDesk Plus by RN", 13f, MUTED)
            .apply { gravity = Gravity.CENTER })
        host.addView(label(
            "Version ${currentVersionName()} " +
                "(${currentVersionCode()}) · Android",
            13f, MUTED).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-2, -2)
                .apply { topMargin = dp(6) }
        })
        fun liveVer(connectedNow: Boolean, ver: String): String =
            when {
                !connectedNow -> "not connected"
                ver.isBlank() -> "version unknown"
                ver.startsWith("v") -> ver
                else -> "v$ver"
            }
        host.addView(label(
            "This phone: v${currentVersionName()} · " +
                "Mac: " + liveVer(AppState.connected,
                    AppState.macVersion) + " · " +
                "PC: " + liveVer(AppState.pcConnected,
                    AppState.pcVersion),
            13f, MUTED).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(6) }
        })
        aboutStatusTv = label("", 13f, TEAL).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(10) }
        }
        host.addView(aboutStatusTv)
        // Update status About mein hi dikhe (Settings list
        // About par khatm hoti hai, alag Updates card nahi).
        updateTv = aboutStatusTv
        updateProgressBar = ProgressBar(this, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0; visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, dp(10))
                .apply { topMargin = dp(8) }
        }
        host.addView(updateProgressBar)
        // Ek hi update button (rn sudhaar): pehle check,
        // naya ho to confirmation, phir progress ke saath
        // download/install; naya na ho to up to date.
        // Previous Version uske bagal me (ek hi row).
        host.addView(row(
            btn("Check and Install Updates", true) {
                checkUpdate()
            }.apply {
                textSize = 13f; minHeight = dp(56)
            },
            btn("Previous Version") {
                // Confirmation -> previous release APK
                // progress ke saath download -> Android
                // installer. Android purana versionCode
                // lagane se rok sakta hai; woh pabandi
                // confirmation/status me saaf dikhti hai,
                // jhootha success kabhi nahi.
                confirmPreviousVersion()
            }.apply {
                textSize = 13f; minHeight = dp(56)
            },
            weights = listOf(1f, 1f)
        ).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(12) }
        })
        host.addView(label(
            "Check and Install Updates checks first; if a " +
                "newer version exists it asks for " +
                "confirmation, then downloads with live " +
                "progress and installs. Previous Version " +
                "downloads the release before this one; " +
                "Android may refuse to install an older " +
                "version over a newer one.",
            12f, MUTED).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(8) }
        })
        aboutDlg = AlertDialog.Builder(
            this, AppTheme.dialogTheme(this@MainActivity))
            .setTitle("About")
            .setView(ScrollView(this).apply { addView(host) })
            .setPositiveButton("Close", null)
            .show()
    }

    private fun buildSettings(): ScrollView {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL }

        // Settings panel (rn final design list), saare purane
        // kaam ke controls neeche waisi hi rakhe hain.
        val head = card()
        val closeBtn = Button(this).apply {
            text = "✕"; isAllCaps = false; textSize = 18f
            setTextColor(INK); gravity = Gravity.CENTER
            contentDescription = "Close settings"
            background = rounded(CARD2, 12,
                AppTheme.stroke(this@MainActivity))
            setPadding(0, 0, 0, 0)
            minWidth = 0; minimumWidth = 0
            layoutParams =
                LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { showPage(prevPageIdx) }
        }
        val headTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("Settings", 18f, INK, true))
            addView(label(
                "MyDesk Plus by RN",
                11f, MUTED))
        }
        head.addView(row(headTexts, closeBtn,
            weights = listOf(1f, 0f)))
        // Theme (rn, 28 Dec 2026): Connected Devices
        // ke upar, Settings mein sabse pehli row.
        // Dark/Light switch asal mein poora app
        // badalta hai, choice save rehti hai;
        // recreate ke baad Settings wahin khulti hai
        // (reopen_settings).
        val themeSwitch = Switch(this).apply {
            isChecked = AppTheme.isDark(this@MainActivity)
            contentDescription = "Dark theme"
            setOnCheckedChangeListener { _, dark ->
                AppTheme.setDark(this@MainActivity, dark)
                Hub.prefs(this@MainActivity).edit()
                    .putBoolean("reopen_settings", true).apply()
                toast(if (dark) "Dark theme" else "Light theme")
                recreate()
            }
        }
        head.addView(settingRow("🌙", "Theme",
            if (AppTheme.isDark(this@MainActivity))
                "Dark theme · switch off for Light"
            else "Light theme · switch on for Dark",
            trailing = themeSwitch))
        head.addView(settingRow("🔗", "Connected Devices",
            "Mac: Disconnected · Windows PC: Offline",
            subRef = { connDevicesSub = it }) {
            showConnectedDevicesDialog()
        })
        // Add Device sirf Settings me (v1.0.9 rn) —
        // Dashboard par plus button nahi hai. Same
        // Wi-Fi / phone hotspot par asal Connect +
        // Allow flow; other network par relay na hone
        // ka saaf message, jhootha connect nahi.
        head.addView(settingRow("➕", "Add Device",
            "MacBook or Windows PC · same Wi-Fi or " +
                "this phone's hotspot") {
            showAddDeviceDialog()
        })
        // rn (27 Dec 2026, 1.0.8): Mac / Windows PC
        // dashboard par dikhe ya nahi — do alag on/off.
        head.addView(settingRow("💻", "Show MacBook",
            "Show on dashboard",
            trailing = settingSwitch("show_mac", true,
                "Show MacBook")))
        head.addView(settingRow("🖥️", "Show Windows PC",
            "Show on dashboard",
            trailing = settingSwitch("show_pc", true,
                "Show Windows PC")))
        head.addView(settingRow("📶", "Network · Auto-connect",
            "Same Wi-Fi or phone hotspot · other " +
                "networks need a relay (not available yet)",
            trailing = settingSwitch("auto_connect", true,
                "Auto-connect")))
        // File Transfer (v6.05 rn correction): on/off
        // toggle NAHI — click par storage/file access
        // permission Allow karne ko bole, bas.
        head.addView(settingRow("📁", "File Transfer",
            "Tap to allow storage / file access permission") {
            requestFileTransferPermission()
        })
        clipSwitch = settingSwitch("clipboard_sync", true,
            "Auto Clipboard Sync")
        head.addView(settingRow("📋", "Clipboard · Auto Sync",
            "Tap for history · switch for auto sync",
            trailing = clipSwitch) { clipboardHistoryDialog() })
        // Clipboard ke neeche wala explanatory
        // paragraph delete (rn, 28 Dec 2026): sirf
        // row + switch + history tap bacha hai.
        // Shelf on/off (rn): default ON, prefs mein saved.
        // Off karte hi khuli Shelf band, edge strip hat
        // jaati hai (startSync se service ko pata chalta
        // hai); shake/share par bhi nahi khulti. On karne
        // par shake/edge/share wapas kaam karte hain.
        val shelfSwitch = Switch(this).apply {
            isChecked = AppState.shelfEnabled(this@MainActivity)
            contentDescription = "Shelf"
            setOnCheckedChangeListener { _, on ->
                if (suppressSwitch) return@setOnCheckedChangeListener
                AppState.setBool(
                    this@MainActivity, "shelf_enabled", on)
                toast(if (on) "Shelf on" else "Shelf off")
                if (!on) closeDropShelf()
                startSync()
                refreshUi()
            }
        }
        head.addView(settingRow("🗂️", "Shelf",
            "Triple-shake to open · switch off to disable",
            trailing = shelfSwitch))
        head.addView(settingRow("🔔", "Notifications",
            "Phone notifications on Mac & PC · " +
                "tap for access, switch on/off",
            trailing = settingSwitch(
                "notifications_enabled", true,
                "Notifications")) {
            startActivity(Intent(
                Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        // Do Not Disturb teeno device ek saath (rn
        // v1.0.9): switch phone par lagaye + Mac/PC
        // sync kare. Permission na ho to system DND
        // on nahi hoga — sirf MyDesk notification
        // silent, aur dialog mein saaf maang.
        val dndSw = Switch(this).apply {
            isChecked = DndSync.state(
                this@MainActivity).effectiveOn
            contentDescription = "Do Not Disturb"
            setOnCheckedChangeListener { _, on ->
                if (suppressSwitch)
                    return@setOnCheckedChangeListener
                val result = DndSync.applyFromPhone(
                    this@MainActivity, on)
                if (!result.ok) {
                    // Jhootha success nahi: asal haalat
                    // + permission ka seedha rasta.
                    AlertDialog.Builder(
                        this@MainActivity,
                        AppTheme.dialogTheme(
                            this@MainActivity))
                        .setTitle("Do Not Disturb")
                        .setMessage(result.message)
                        .setPositiveButton(
                            "Open DND access settings") { _, _ ->
                            try {
                                startActivity(Intent(
                                    Settings
                                        .ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                            } catch (_: Exception) {
                                toast("Open phone Settings " +
                                    "> Do Not Disturb " +
                                    "access > MyDesk Plus")
                            }
                        }
                        .setNegativeButton("Later", null)
                        .show()
                } else {
                    toast(result.message)
                }
                refreshUi()
            }
        }
        dndSwitch = dndSw
        head.addView(settingRow("🔕", "Do Not Disturb",
            DndSync.statusText(this),
            trailing = dndSw,
            subRef = { dndSub = it }) {
            // Row tap: permission na ho to seedha wahi
            // settings; ho to haalat batao.
            if (!DndSync.permissionGranted(this)) {
                AlertDialog.Builder(
                    this, AppTheme.dialogTheme(this))
                    .setTitle("Do Not Disturb access")
                    .setMessage(
                        "MyDesk Plus needs Do Not " +
                            "Disturb access to turn " +
                            "system DND on/off and keep " +
                            "phone, Mac and PC in sync. " +
                            "Without it, only MyDesk " +
                            "notifications go silent — " +
                            "system DND stays as it is.")
                    .setPositiveButton(
                        "Open DND access settings") { _, _ ->
                        try {
                            startActivity(Intent(
                                Settings
                                    .ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                        } catch (_: Exception) {
                            toast("Open phone Settings " +
                                "> Do Not Disturb " +
                                "access > MyDesk Plus")
                        }
                    }
                    .setNegativeButton("Later", null)
                    .show()
            } else {
                toast(DndSync.statusText(this))
            }
        })
        // Voice Wake + Wake Phrase rows delete
        // (rn, 28 Dec 2026): wake hamesha band hai,
        // search index mein bhi ye rows nahi hain.
        head.addView(settingRow("🔒", "Privacy & Security",
            "End-to-end encrypted · Allow pairing",
            trailing = label("E2EE ON", 9f,
                AppTheme.greenInk(this@MainActivity), true).apply {
                background = rounded(
                    AppTheme.greenBg(this@MainActivity), 8)
                setPadding(dp(6), dp(3), dp(6), dp(3))
            }) {
            AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
                .setTitle("Privacy & Security")
                .setMessage("Files, clipboard, notifications " +
                    "and remote commands are end-to-end " +
                    "encrypted (AES-256-GCM) with your " +
                    "Allow pairing key. Only your " +
                    "paired devices can read them.")
                .setPositiveButton("OK", null).show()
        })
        head.addView(settingRow("ℹ️", "About",
            "MyDesk Plus v${currentVersionName()} · " +
                "check and install updates") { showAboutDialog() })
        col.addView(head)
        // Settings list About par khatm (rn v6.06): About
        // ke neeche kuch nahi — Other/Updates/Connection/
        // Permissions cards gaye. Check and Install
        // Updates aur Previous Version About ke andar
        // hain; permission
        // maangne wale feature apni jagah prompt karte hain.
        val scroll = pageScroll(col)
        settingsScroll = scroll
        return scroll
    }

    // ---------------------------------------------------------- Actions
    private fun startSync() {
        try {
            val i = Intent(this, SyncService::class.java).setAction("start")
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (e: Exception) { live("Background service could not start: ${e.message}") }
    }
    private fun macCmd(action: String, okMsg: String,
                       data: JSONObject = JSONObject(), quiet: Boolean = false) {
        if (!AppState.connected && Hub.ip(this).isBlank()) {
            toast("Connect to your MacBook first"); return
        }
        thread {
            val r = Hub.sendCommandDetailed(this, "desktop", action, data)
            runOnUiThread {
                when (r) {
                    is Hub.Result.Ok -> if (!quiet) live(okMsg)
                    is Hub.Result.Err -> { live(r.message); toast(r.message) }
                }
            }
        }
    }
    /** Selected device ko command: Mac = purana rasta,
     *  PC = alag slot se seedha hub protocol (Mac
     *  connection saath-saath chalti rehti hai). */
    private fun deviceCmd(action: String, okMsg: String,
                          data: JSONObject = JSONObject(),
                          quiet: Boolean = false) {
        if (selectedDevice != "pc") {
            macCmd(action, okMsg, data, quiet); return
        }
        if (!AppState.pcConnected) {
            toast("Connect to your Windows PC first"); return
        }
        val host = Hub.pcIp(this); val port = Hub.pcPort(this)
        val code = Hub.pcPin(this)
        thread {
            val r = Hub.sendCommandTo(host, port, code, action, data)
            runOnUiThread {
                when (r) {
                    is Hub.Result.Ok -> if (!quiet) live(okMsg)
                    is Hub.Result.Err -> {
                        live(r.message); toast(r.message) }
                }
            }
        }
    }

    private fun disconnectPc() {
        val host = Hub.pcIp(this); val port = Hub.pcPort(this)
        val code = Hub.pcPin(this)
        thread {
            if (host.isNotBlank() && Hub.isValidSecret(code))
                Hub.sendCommandTo(host, port, code,
                    "phone_disconnecting", JSONObject())
        }
        Hub.clearPcPin(this)
        AppState.pcConnected = false
        AppState.pcCpu = -1; AppState.pcGpu = -1
        AppState.pcRam = -1
        meshSignature = ""
        live("Windows PC disconnected — new pairing needed " +
            "to reconnect. MacBook connection is unchanged.")
        refreshUi()
    }

    private fun sendClipboardToPc() {
        val cm = getSystemService(CLIPBOARD_SERVICE)
            as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
            .orEmpty()
        if (text.isBlank()) {
            toast("Copy some text first, then tap Clipboard")
            return
        }
        AppState.addClipboardHistory(this, text)
        val host = Hub.pcIp(this); val port = Hub.pcPort(this)
        val code = Hub.pcPin(this)
        thread {
            val r = Hub.sendClipTo(host, port, code, text)
            if (r is Hub.Result.Ok) Hub.sendCommandTo(
                host, port, code, "clipboard_history_item",
                JSONObject().put("text", text)
                    .put("at", System.currentTimeMillis()))
            runOnUiThread {
                when (r) {
                    is Hub.Result.Ok ->
                        live("Clipboard sent to Windows PC ✓")
                    is Hub.Result.Err -> {
                        live(r.message); toast(r.message) }
                }
            }
        }
    }

    // Percent value int, float ya string — teeno roop
    // me aa sakta hai; -1 = data nahi (dash). Field
    // hi na ho to null, purani value bani rahe.
    private fun parsePct(d: JSONObject, key: String): Int? {
        if (d.isNull(key)) return null
        return when (val v = d.opt(key)) {
            is Number -> Math.round(v.toDouble())
                .toInt().coerceIn(-1, 100)
            is String -> v.trim().removeSuffix("%")
                .toDoubleOrNull()?.let {
                    Math.round(it).toInt().coerceIn(-1, 100) }
            else -> null
        }
    }

    /** PC live status: ping + status/stats poll, Mac wali
     *  connection se alag. PC app mac_status/task_manager
     *  bheje to CPU/GPU/RAM asal values dikhte hain. */
    private fun pollPc() {
        if (pcPollBusy) return
        val host = Hub.pcIp(this); val code = Hub.pcPin(this)
        if (host.isBlank() || !Hub.isValidSecret(code)) return
        // Dono slot mein ek hi IP = purane wrong-device
        // bug ki contamination; Mac ko PC samajh kar
        // connected kabhi mat dikhao (v6.10). PC tab se
        // Connect karke sahi PC dobara pair hoga.
        if (host == Hub.ip(this)) {
            if (AppState.pcConnected) {
                AppState.pcConnected = false
                AppState.pcLatencyMs = -1
            }
            return
        }
        pcPollBusy = true
        val port = Hub.pcPort(this)
        thread {
            try {
                val t0 = System.nanoTime()
                // 1.0.9 latency: PC latency halke lite ping
                // se; stats alag request me aate hain.
                val (ok, name) = Hub.pingAt(host, port, code,
                    timeoutMs = 2000, lite = true)
                if (ok) {
                    pcFailCount = 0
                    pcLastOkAt = System.currentTimeMillis()
                    AppState.pcConnected = true
                    // Honest latency: last 3 lite-ping
                    // samples ka median (rn: 2021 ms
                    // timeout-boundary spike fix).
                    val sample =
                        (System.nanoTime() - t0) / 1_000_000
                    synchronized(pcLatencySamples) {
                        pcLatencySamples.add(sample)
                        while (pcLatencySamples.size > 3)
                            pcLatencySamples.removeAt(0)
                        AppState.pcLatencyMs =
                            pcLatencySamples.sorted()[
                                pcLatencySamples.size / 2]
                    }
                    if (name.isNotBlank() &&
                        name != "Computer") {
                        AppState.pcName = name
                        Hub.prefs(this).edit()
                            .putString("pc_name", cleanDeviceName(name, true)).apply()
                    }
                    // Stats har poll nahi: 15s throttle,
                    // warna PC par bojh + ping late.
                    if (System.currentTimeMillis() -
                            pcLastStatsAt > 15_000) {
                        pcLastStatsAt =
                            System.currentTimeMillis()
                        Hub.sendCommandTo(host, port, code,
                            "task_manager_request",
                            JSONObject())
                    }
                    // Windows par stats banne me der lag
                    // sakti hai — jawab ke liye thoda zyada
                    // intezaar, warna GPU/CPU/RAM agle poll
                    // tak atke rehte the.
                    for (cmd in Hub.pollCommandsFrom(
                        host, port, code, waitMs = 1500)) {
                        val d = cmd.data
                        when (cmd.action) {
                            "mac_status", "task_manager" -> {
                                parsePct(d, "cpu")?.let {
                                    AppState.pcCpu = it }
                                parsePct(d, "gpu")?.let {
                                    AppState.pcGpu = it }
                                parsePct(d, "ram")?.let {
                                    AppState.pcRam = it }
                                run {
                                    parsePct(d, "disk")?.let {
                                        AppState.pcDiskPct = it
                                        AppState.pcStoragePct = it }
                                    val used = d.optLong(
                                        "storage_used", -1)
                                    val total = d.optLong(
                                        "storage_total", -1)
                                    if (used >= 0 && total > 0)
                                        AppState.pcStoragePct =
                                            (used * 100 / total)
                                                .toInt()
                                    parsePct(d, "battery")
                                        ?.let {
                                            AppState.pcBattery =
                                                it }
                                    // Halka mac_status (sirf
                                    // naam/version) battery/
                                    // storage/charging nahi
                                    // bhejta — usse asal
                                    // values mitni nahi
                                    // chahiye.
                                    if (!d.isNull("charging"))
                                        AppState.pcCharging =
                                            d.optBoolean(
                                                "charging", false)
                                    val stor =
                                        d.optString("storage")
                                    if (stor.isNotBlank())
                                        AppState.pcStorage =
                                            stor
                                    if (d.has("appVersion"))
                                        AppState.pcVersion =
                                            d.optString("appVersion")
                                    if (!d.isNull("locked"))
                                        AppState.pcLocked =
                                            d.optBoolean("locked")
                                    if (!d.isNull("muted"))
                                        AppState.pcMuted =
                                            d.optBoolean("muted")
                                }
                                AppState.pcStatusAt =
                                    System.currentTimeMillis()
                            }
                            // PC ke baaki command yahan
                            // khaaye na jayein (v1.0.9):
                            // Find Phone, Universal Search,
                            // Notes, camera — Mac wala hi
                            // dispatch.
                            else -> DesktopCommandDispatch
                                .handle(this@MainActivity,
                                    "pc", cmd.action, d)
                        }
                    }
                } else {
                    // Ek fail par disconnect nahi (rn:
                    // PC baar-baar disconnect): 3 fail
                    // ya 10s se koi success nahi tabhi.
                    pcFailCount++
                    if (AppState.pcConnected &&
                        (pcFailCount >= 3 ||
                         System.currentTimeMillis() -
                             pcLastOkAt > 10_000)) {
                        AppState.pcConnected = false
                        AppState.pcLatencyMs = -1
                        AppState.pcCpu = -1
                        AppState.pcGpu = -1
                        AppState.pcRam = -1
                        synchronized(pcLatencySamples) {
                            pcLatencySamples.clear() }
                    }
                }
            } catch (_: Exception) {
            } finally {
                pcPollBusy = false
                runOnUiThread { meshSignature = ""; refreshUi() }
            }
        }
    }

    private fun disconnect() {
        // Pehle Mac ko batao (purani pairing se), phir phone par
        // pairing clear karke waiting mode: disconnect ke baad
        // new pairing lagegi (Connect + Allow, ya QR).
        thread {
            Hub.sendCommandDetailed(
                this, "desktop", "phone_disconnecting", JSONObject())
            runOnUiThread {
                try {
                    val i = Intent(this, SyncService::class.java)
                        .setAction("disconnect_wait")
                    if (Build.VERSION.SDK_INT >= 26)
                        startForegroundService(i) else startService(i)
                } catch (e: Exception) {
                    live("Disconnected. New pairing needed.")
                }
            }
        }
        AppState.connected = false
        AppState.macCpu = -1; AppState.macGpu = -1
        AppState.macRam = -1
        AppState.notifyChanged()
        live("Disconnected — new pairing needed. Tap Connect " +
            "and tap Allow on the MacBook, scan its QR " +
            "code, or enter its 6-digit pairing code.")
        refreshUi()
    }
    // Sirf diya gaya ek text Mac ko (rn Change 22: latest
    // history item hi jaye, poori history nahi).
    private fun sendClipboardTextToMac(text: String) {
        if (text.isBlank()) { toast("Clipboard history is empty"); return }
        thread {
            val r = Hub.sendClipDetailed(this, text)
            Hub.sendCommandDetailed(this, "desktop", "clipboard_history_item",
                JSONObject().put("text", text).put("at", System.currentTimeMillis()))
            runOnUiThread {
                when (r) {
                    is Hub.Result.Ok -> live("Clipboard sent to MacBook ✓")
                    is Hub.Result.Err -> { live(r.message); toast(r.message) }
                }
            }
        }
    }
    private fun sendClipboardOneClick() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) { toast("Copy some text first, then tap Send"); return }
        AppState.addClipboardHistory(this, text)
        thread {
            val r = Hub.sendClipDetailed(this, text)
            Hub.sendCommandDetailed(this, "desktop", "clipboard_history_item",
                JSONObject().put("text", text).put("at", System.currentTimeMillis()))
            runOnUiThread {
                when (r) {
                    is Hub.Result.Ok -> live("Clipboard sent to MacBook ✓")
                    is Hub.Result.Err -> { live(r.message); toast(r.message) }
                }
            }
        }
    }
    private fun clipboardHistoryDialog() {
        captureClipboardToHistory()
        val items = AppState.clipboardHistory(this)
        if (items.isEmpty()) {
            toast("Clipboard history is empty — copy something and " +
                "it will be saved here automatically")
            return
        }
        // Har item par tap ya Copy button = text phone clipboard
        // par wapas (Hindi samet, restart ke baad bhi history rahti hai).
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        lateinit var dlg: AlertDialog
        fun copyBack(text: String) {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("MyDesk", text))
            AppState.addClipboardHistory(this, text, force = true)
            toast("Copied ✓")
            dlg.dismiss()
        }
        items.forEach { item ->
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(CARD2, 14, AppTheme.strokeSoft(this@MainActivity))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { topMargin = dp(8) }
                isClickable = true
                setOnClickListener { copyBack(item) }
            }
            rowView.addView(label(item.take(160), 14f, INK),
                LinearLayout.LayoutParams(0, -2, 1f))
            rowView.addView(btn("Copy", true) { copyBack(item) }.apply {
                layoutParams = LinearLayout.LayoutParams(-2, dp(44))
                    .apply { leftMargin = dp(10) }
            })
            list.addView(rowView)
        }
        // Clear + Close TOP par (rn): header row mein title
        // ke bagal, list ke neeche nahi.
        // v1.0.5 (rn): title ek line me pura, buttons
        // neeche barabar — title akshar-akshar nahi tutega.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
        }
        header.addView(label("Clipboard History", 18f, INK, true)
            .apply { maxLines = 1 },
            LinearLayout.LayoutParams(-1, -2))
        val headerBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(8) }
        }
        header.addView(headerBtns)
        // Send to Mac TOP par (rn Change 22): neeche wala
        // dialog button hata; click par sirf latest history
        // item (items.first) Mac ko jata hai, poori history nahi.
        // Send to Mac sirf Mac connected ho tab dikhe
        // (save/send rule): disconnected ka option gayab.
        if (AppState.connected) headerBtns.addView(
            smallBtn("Send to Mac") {
            val latest = AppState.clipboardHistory(this)
                .firstOrNull()
            if (latest.isNullOrBlank()) {
                toast("Clipboard history is empty")
            } else {
                sendClipboardTextToMac(latest)
                dlg.dismiss()
            }
            }.apply {
                layoutParams =
                    LinearLayout.LayoutParams(0, -2, 1f)
            })
        headerBtns.addView(smallBtn("Clear") {
            val cm = getSystemService(CLIPBOARD_SERVICE)
                as ClipboardManager
            val current = cm.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)
                ?.toString().orEmpty()
            AppState.clearClipboardHistory(this, current)
            list.removeAllViews()
            toast("History cleared")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply {
                    if (AppState.connected)
                        leftMargin = dp(8)
                }
        })
        headerBtns.addView(smallBtn("✕") { dlg.dismiss() }.apply {
            contentDescription = "Close"
            layoutParams = LinearLayout.LayoutParams(dp(44), -2)
                .apply { leftMargin = dp(8) }
        })
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header)
            addView(ScrollView(this@MainActivity).apply {
                addView(list) })
        }
        dlg = AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
            .setView(body)
            .show()
    }
    // MacBook wallpaper click = Mac ki live screen full-screen,
    // wahi se full control (tap=click, long-press=right-click,
    // drag, two-finger scroll, typing). Band karne ka button upar.
    private var secondMonitorViewOpen = false
    // Kis desktop ne second monitor khola (mac|pc):
    // frame/input/status usi ko (v1.0.10).
    private var secondMonitorSource = "mac"
    private var secondMonitorDlg: Dialog? = null

    private fun macControlFullscreen(secondMonitor: Boolean = false) {
        if (secondMonitor && secondMonitorViewOpen &&
            secondMonitorDlg?.isShowing == true) return
        val smPc = secondMonitor &&
            secondMonitorSource == "pc"
        if (smPc) {
            if (!AppState.pcConnected &&
                Hub.pcIp(this).isBlank()) {
                secondMonitorViewOpen = false
                toast("Connect to your Windows PC first")
                return
            }
        } else if (!AppState.connected &&
            Hub.ip(this).isBlank()) {
            // Flag yahan set mat karo: pehle flag set karke return
            // ho jaata tha, phir view kabhi khulta hi nahi tha.
            if (secondMonitor) secondMonitorViewOpen = false
            toast("Connect to your MacBook first"); return
        }
        // Command usi desktop ko jisne khola (v1.0.10).
        fun sendSmCmd(action: String,
                      data: JSONObject): Hub.Result =
            if (smPc) Hub.sendCommandTo(Hub.pcIp(this),
                Hub.pcPort(this), Hub.pcPin(this),
                action, data)
            else Hub.sendCommandDetailed(this, "desktop",
                action, data)
        if (secondMonitor) secondMonitorViewOpen = true
        val status = label(
            if (smPc) "Loading Windows PC screen…"
            else "Loading MacBook screen…", 13f, MUTED)
        var statusOverlay: TextView? = null
        val iv = ImageView(this).apply {
            // Second monitor zoom fix (rn 25 Dec 03:45):
            // CENTER_CROP 16:9 frame ko phone ki lambi screen
            // par bada karke upar-neeche kaat deta tha — screen
            // zoom lagti thi. FIT_CENTER poori screen sahi
            // scale par dikhata hai; virtual display ab phone
            // ke aspect par banta hai, isliye kaale hisse bhi
            // nahi aate.
            // Dobara zoom report (rn 25 Dec 04:06): second
            // monitor par FIT_XY — poora frame poori phone
            // screen par, na crop/zoom, na kaale hisse.
            // Virtual display phone aspect par banta hai,
            // isliye stretch na ke barabar rehta hai; aspect
            // kabhi mismatch ho tab bhi poori screen dikhegi.
            scaleType = if (secondMonitor)
                ImageView.ScaleType.FIT_XY
            else ImageView.ScaleType.FIT_CENTER
            if (secondMonitor) { scaleX = 0.86f; scaleY = 0.86f }
            adjustViewBounds = false
            setBackgroundColor(Color.BLACK)
        }
        var alive = true
        // Ek hi thread, order bana rahe: har scroll par naya
        // thread commandon ko ulta-pulta aur flood kar deta tha.
        // Scroll jodkar (coalesce) bhejo, baaki input turant.
        val inputExec = java.util.concurrent.Executors
            .newSingleThreadExecutor { r ->
                Thread(r, "mydesk-mac-input").apply { isDaemon = true }
            }
        var pendingScroll: JSONObject? = null
        var scrollFlushAt = 0L
        var controlErrorUntil = 0L
        val scrollHandler = android.os.Handler(
            android.os.Looper.getMainLooper())
        var scrollFlushScheduled = false
        fun sendInputNow(data: JSONObject) {
            inputExec.execute {
                val r = if (smPc) Hub.sendCommandTo(
                        Hub.pcIp(this), Hub.pcPort(this),
                        Hub.pcPin(this), "mac_input", data)
                    else Hub.sendCommandDetailed(
                        this, "desktop", "mac_input", data,
                        connectTimeoutMs = 3000,
                        readTimeoutMs = 6000)
                if (r is Hub.Result.Err) runOnUiThread {
                    if (alive) {
                        // Error frame-hint se turant mit jaata tha:
                        // 4 second tak error hi dikhega.
                        controlErrorUntil =
                            System.currentTimeMillis() + 4000
                        status.text =
                            "Control could not reach the Mac: ${r.message}"
                    }
                }
            }
        }
        fun sendInput(data: JSONObject) {
            // Second monitor touch control (rn): har touch
            // input ke saath nishaan jaaye taaki Mac use
            // second monitor ki screen par hi lagaye, main
            // screen par nahi.
            data.put("second_monitor", secondMonitor)
            if (data.optString("type") == "scroll") {
                synchronized(this) {
                    val p = pendingScroll
                    if (p == null) pendingScroll = data
                    else {
                        p.put("dy", p.optInt("dy") + data.optInt("dy"))
                        p.put("dx", p.optInt("dx") + data.optInt("dx"))
                        p.put("x", data.optDouble("x"))
                        p.put("y", data.optDouble("y"))
                    }
                    val now = System.currentTimeMillis()
                    if (now - scrollFlushAt < 70) {
                        // Aakhiri chunk atka na rahe (jad): timer
                        // se flush pakka, ungli rukne par bhi.
                        if (!scrollFlushScheduled) {
                            scrollFlushScheduled = true
                            scrollHandler.postDelayed({
                                scrollFlushScheduled = false
                                synchronized(this@MainActivity) {
                                    val out = pendingScroll
                                    pendingScroll = null
                                    scrollFlushAt =
                                        System.currentTimeMillis()
                                    if (out != null)
                                        sendInputNow(out)
                                }
                            }, 80)
                        }
                        return
                    }
                    scrollFlushAt = now
                    val out = pendingScroll; pendingScroll = null
                    if (out != null) sendInputNow(out)
                }
                return
            }
            // Click/type se pehle bacha scroll bhej do (order).
            synchronized(this) {
                pendingScroll?.let { sendInputNow(it) }
                pendingScroll = null
            }
            sendInputNow(data)
        }
        // Zoom/pan (rn): two fingers zoom in/out, drag pans when
        // zoomed. frac() undoes the view transform so control
        // always lands on the right Mac spot at any zoom.
        var zoom = 1f
        var panX = 0f
        var panY = 0f
        // Zoom par control bar hide ho jate the (rn): zoomed
        // image bar ke upar draw ho jati thi. Upar wala bar
        // overlay hai aur har zoom par sabse upar laaya jata
        // hai. Neeche koi control nahi (rn 25 Dec).
        val controlOverlays = mutableListOf<View>()
        var openKeyboard: () -> Unit = {}
        // Mac focused editable signal (rn): content nahi,
        // sirf haan/na Mac se aata hai.
        var macEditable = false
        var setTypeEnabled: (Boolean) -> Unit = {}
        // Second monitor base scale (rn dobara, 25 Dec):
        // pehle applyZoom scale ko 1.0 kar deta tha, 0.92
        // wala chhota size touch par ud jaata tha aur
        // screen zoom + chaaron taraf curve mein kati
        // dikhti thi. Ab base 0.86 hamesha bana rehta hai:
        // poori screen phone ke curve ke andar dikhegi,
        // curve aur tight nahi hoga.
        val baseScale = if (secondMonitor) 0.86f else 1f
        fun applyZoom() {
            // Pan bandha rahe: image screen se bahar ud jaati
            // thi aur control kho jaata tha.
            if (iv.width > 0 && iv.height > 0) {
                val mx = iv.width * (zoom - 1f) / 2f + dp(40)
                val my = iv.height * (zoom - 1f) / 2f + dp(40)
                panX = panX.coerceIn(-mx, mx)
                panY = panY.coerceIn(-my, my)
            }
            iv.scaleX = zoom * baseScale
            iv.scaleY = zoom * baseScale
            iv.translationX = panX; iv.translationY = panY
            controlOverlays.forEach { it.bringToFront() }
        }
        fun fracXY(px: Float, py: Float): Pair<Float, Float> {
            // Jad (rn 25 Dec 14:52, click dusri jagah):
            // Android touch coordinates view ke LOCAL space
            // mein deta hai — scale/translation parent pehle
            // hi ulta karke deta hai. Pehle code 0.86 aur
            // zoom/pan ka hisaab dobara lagata tha, isliye
            // beech sahi aur kinare ki taraf click khisakta
            // jaata tha. Local px seedha frame ka hissa hai.
            if (secondMonitor && iv.width > 0 && iv.height > 0)
                return (px / iv.width).coerceIn(0f, 1f) to
                    (py / iv.height).coerceIn(0f, 1f)
            val d = iv.drawable ?: return 0.5f to 0.5f
            val iw = d.intrinsicWidth.toFloat().coerceAtLeast(1f)
            val ih = d.intrinsicHeight.toFloat().coerceAtLeast(1f)
            val scale = minOf(iv.width / iw, iv.height / ih)
            val w = iw * scale; val h = ih * scale
            val ox = (iv.width - w) / 2; val oy = (iv.height - h) / 2
            return ((px - ox) / w).coerceIn(0f, 1f) to
                ((py - oy) / h).coerceIn(0f, 1f)
        }
        fun frac(e: MotionEvent): Pair<Float, Float> =
            fracXY(e.x, e.y)
        fun inImage(px: Float, py: Float): Boolean {
            // Kaale kinare (letterbox) par tap Mac ke kinare
            // par click ban jaata tha — wahan control nahi.
            if (secondMonitor) return true
            val d = iv.drawable ?: return false
            val iw = d.intrinsicWidth.toFloat().coerceAtLeast(1f)
            val ih = d.intrinsicHeight.toFloat().coerceAtLeast(1f)
            val scale = minOf(iv.width / iw, iv.height / ih)
            val w = iw * scale; val h = ih * scale
            val ox = (iv.width - w) / 2; val oy = (iv.height - h) / 2
            // Local coordinates (upar fracXY wali jad).
            return px in ox..(ox + w) && py in oy..(oy + h)
        }
        var downAt: Triple<Float, Float, Long>? = null
        var downPx: Pair<Float, Float>? = null
        var lastPx: Pair<Float, Float>? = null
        var moved = false
        var pinchDist = 0f
        var pinchMid: Pair<Float, Float>? = null
        var pinching = false
        var lastScrollAt = 0L
        var dragging = false
        var lastDragMoveAt = 0L
        var scrollAccumX = 0f
        var scrollAccumY = 0f
        var closeSecondMonitor: () -> Unit = {}
        var twoFingerDownAt = 0L
        var twoFingerMoved = false
        var lastTwoFingerTapAt = 0L
        var pinchStartDist = 0f
        var pinchMode = 0 // 0 undecided, 1 zoom, 2 scroll
        var pinchScrollAccumY = 0f
        iv.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = Triple(frac(e).first, frac(e).second,
                        System.currentTimeMillis())
                    downPx = e.x to e.y; lastPx = e.x to e.y
                    moved = false; pinching = false
                    if (secondMonitor) {
                        // Touch jahan, cursor wahin (rn):
                        // second monitor phone touch se control.
                        val (x, y) = frac(e)
                        sendInput(JSONObject()
                            .put("type", "move")
                            .put("x", x).put("y", y))
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Second monitor par pinch-zoom band (rn:
                    // screen zoom ho gayi, full nahi dikhi) —
                    // zoom state atak kar screen badi reh
                    // jaati thi aur controls bhi nahi the
                    // reset karne ko. Hamesha full screen.
                    if (secondMonitor) {
                        zoom = 1f; panX = 0f; panY = 0f
                        applyZoom(); moved = true
                        twoFingerDownAt =
                            System.currentTimeMillis()
                        twoFingerMoved = false
                    } else if (e.pointerCount >= 2) {
                        pinching = true; moved = true
                        pinchDist = kotlin.math.hypot(
                            e.getX(0) - e.getX(1),
                            e.getY(0) - e.getY(1))
                        pinchMid = (e.getX(0) + e.getX(1)) / 2 to
                            (e.getY(0) + e.getY(1)) / 2
                        pinchStartDist = pinchDist
                        pinchMode = 0; pinchScrollAccumY = 0f
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (secondMonitor && e.pointerCount >= 2)
                        twoFingerMoved = true
                    if (pinching && e.pointerCount >= 2) {
                        val dist = kotlin.math.hypot(
                            e.getX(0) - e.getX(1),
                            e.getY(0) - e.getY(1))
                        val mid = (e.getX(0) + e.getX(1)) / 2 to
                            (e.getY(0) + e.getY(1)) / 2
                        if (pinchMode == 0 && pinchStartDist > 0f) {
                            // Do ungli saath ghaseetna = scroll
                            // (zoom par bhi), faasla badalna = zoom.
                            if (kotlin.math.abs(dist - pinchStartDist) >
                                    dp(28)) pinchMode = 1
                            else if (pinchMid != null &&
                                kotlin.math.abs(mid.second -
                                    pinchMid!!.second) > dp(10) &&
                                zoom > 1.01f) pinchMode = 2
                        }
                        if (pinchMode == 2 && pinchMid != null) {
                            pinchScrollAccumY +=
                                mid.second - pinchMid!!.second
                            if (kotlin.math.abs(pinchScrollAccumY) >
                                    12f) {
                                val (x, y) = fracXY(mid.first,
                                    mid.second)
                                sendInput(JSONObject()
                                    .put("type", "scroll")
                                    .put("x", x).put("y", y)
                                    .put("dy", (-pinchScrollAccumY)
                                        .toInt().coerceIn(-160, 160))
                                    .put("dx", 0))
                                pinchScrollAccumY = 0f
                            }
                        } else if (pinchDist > 0f) {
                            val oldZoom = zoom
                            zoom = (zoom * dist / pinchDist)
                                .coerceIn(1f, 4f)
                            if (zoom <= 1.01f) {
                                zoom = 1f; panX = 0f; panY = 0f
                            } else {
                                // Zoom ungliyon ke beech se ho,
                                // screen centre se nahi — jagah
                                // bhaag jaati thi.
                                val cx = iv.width / 2f
                                val cy = iv.height / 2f
                                // mid local hai: pehle purane
                                // transform se screen jagah
                                // nikaalo, phir naya pan wahi
                                // jagah banaye rakhe.
                                val sx = cx + panX +
                                    oldZoom * (mid.first - cx)
                                val sy = cy + panY +
                                    oldZoom * (mid.second - cy)
                                panX = sx - cx -
                                    zoom * (mid.first - cx)
                                panY = sy - cy -
                                    zoom * (mid.second - cy)
                            }
                            applyZoom()
                        }
                        pinchDist = dist; pinchMid = mid
                    } else if (e.pointerCount == 1 &&
                        lastPx != null && downPx != null) {
                        val dxPx = e.x - lastPx!!.first
                        val dyPx = e.y - lastPx!!.second
                        val total = kotlin.math.hypot(
                            e.x - downPx!!.first, e.y - downPx!!.second)
                        if (total > dp(14)) moved = true
                        val heldMs = System.currentTimeMillis() -
                            (downAt?.third ?: System.currentTimeMillis())
                        if (!dragging && moved && heldMs >= 450) {
                            // Zoom par bhi hold+drag = Mac drag
                            // (pehle zoom par drag band tha).
                            // Hold karke ghaseetna = Mac par drag
                            // (window ghaseetna, text select).
                            // Pehle har move scroll ban jaata tha,
                            // drag tha hi nahi.
                            dragging = true
                            val d0 = downAt
                            if (d0 != null) sendInput(JSONObject()
                                .put("type", "drag_start")
                                .put("x", d0.first).put("y", d0.second))
                        }
                        if (dragging) {
                            val now = System.currentTimeMillis()
                            if (now - lastDragMoveAt > 50) {
                                lastDragMoveAt = now
                                val (x, y) = frac(e)
                                sendInput(JSONObject()
                                    .put("type", "drag_move")
                                    .put("x", x).put("y", y))
                            }
                        } else if (moved) {
                            if (zoom > 1.01f) {
                                // Zoomed: one finger pans. Touch
                                // delta local hai, translation
                                // screen px hai — zoom se guna.
                                panX += dxPx * zoom
                                panY += dyPx * zoom
                                applyZoom()
                            } else {
                                // One finger = scroll. Chhote move
                                // jodkar bhejo — pehle har move ka
                                // dy int mein 0 ho jaata tha aur
                                // scroll mara hua lagta tha.
                                scrollAccumX += dxPx
                                scrollAccumY += dyPx
                                val now = System.currentTimeMillis()
                                if (now - lastScrollAt > 50 &&
                                    (kotlin.math.abs(scrollAccumY) > 10f ||
                                     kotlin.math.abs(scrollAccumX) > 10f)) {
                                    lastScrollAt = now
                                    val (x, y) = frac(e)
                                    // Reverse scrolling sirf
                                    // touch se (rn): second
                                    // monitor par ungli jis
                                    // disha ghaseete, page usi
                                    // ke ulta ghume. Mac mouse/
                                    // trackpad scrolling normal
                                    // rahegi — ye sirf phone
                                    // touch ka sign hai, Mac
                                    // setting nahi badli.
                                    val sign =
                                        if (secondMonitor) 1f else -1f
                                    // Pixel scroll: pehle /5 aur
                                    // max 20 pixel jaata tha, page
                                    // hilta hi nahi tha (jad).
                                    sendInput(JSONObject()
                                        .put("type", "scroll")
                                        .put("x", x).put("y", y)
                                        .put("dy", (sign *
                                            scrollAccumY)
                                            .toInt().coerceIn(-160, 160))
                                        .put("dx", (sign *
                                            scrollAccumX)
                                            .toInt().coerceIn(-160, 160)))
                                    scrollAccumX = 0f
                                    scrollAccumY = 0f
                                }
                            }
                        }
                        lastPx = e.x to e.y
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    // Pinch khatm: bachi ungli click/scroll na kare.
                    downAt = null; downPx = null; lastPx = null
                    // Do finger do baar tap = second monitor
                    // band (rn). Ek do-finger tap kuch nahi
                    // karega, doosra turant tap band karega.
                    if (secondMonitor && !twoFingerMoved &&
                        twoFingerDownAt > 0L &&
                        System.currentTimeMillis() -
                            twoFingerDownAt < 350L) {
                        val nowTap = System.currentTimeMillis()
                        if (nowTap - lastTwoFingerTapAt < 600L) {
                            lastTwoFingerTapAt = 0L
                            closeSecondMonitor()
                        } else lastTwoFingerTapAt = nowTap
                    }
                    twoFingerDownAt = 0L
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val d = downAt
                    val dp0 = downPx
                    downAt = null; downPx = null; lastPx = null
                    // Bacha scroll UP par bhej do, khoye nahi.
                    if (!dragging && !pinching &&
                        (kotlin.math.abs(scrollAccumY) > 6f ||
                         kotlin.math.abs(scrollAccumX) > 6f)) {
                        val (sx, sy) = frac(e)
                        val sign = if (secondMonitor) 1f else -1f
                        sendInput(JSONObject()
                            .put("type", "scroll")
                            .put("x", sx).put("y", sy)
                            .put("dy", (sign * scrollAccumY)
                                .toInt().coerceIn(-160, 160))
                            .put("dx", (sign * scrollAccumX)
                                .toInt().coerceIn(-160, 160)))
                    }
                    scrollAccumX = 0f; scrollAccumY = 0f
                    if (dragging) {
                        dragging = false
                        val (x, y) = frac(e)
                        sendInput(JSONObject()
                            .put("type", "drag_end")
                            .put("x", x).put("y", y))
                    } else if (!pinching && d != null &&
                        inImage(e.x, e.y) &&
                        (dp0 == null || kotlin.math.hypot(
                            e.x - dp0.first, e.y - dp0.second) <
                            dp(28))) {
                        // Halki hilne par bhi tap/hold chale:
                        // pehle 14dp hilte hi right-click mar
                        // jaata tha.
                        val (x, y) = frac(e)
                        val dur = System.currentTimeMillis() - d.third
                        if (dur >= 500) sendInput(
                            JSONObject().put("type", "right_click")
                                .put("x", x).put("y", y))
                        else {
                            sendInput(
                                JSONObject().put("type", "click")
                                    .put("x", x).put("y", y))
                            // Double-tap par keyboard NAHI (rn):
                            // keyboard sirf upar Type click par.
                        }
                    }
                    pinching = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        val (x, y) = frac(e)
                        sendInput(JSONObject()
                            .put("type", "drag_end")
                            .put("x", x).put("y", y))
                    }
                    downAt = null; pinching = false; true
                }
                else -> true
            }
        }
        val dlg = android.app.Dialog(this,
            android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        status.apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 2
        }
        bar.addView(status, LinearLayout.LayoutParams(0, dp(44), 1f))
        val fixPermBtn = btn("Fix permission") {
            thread {
                val r = Hub.sendCommandDetailed(this, "desktop",
                    "mac_perm_open",
                    JSONObject().put("which", "accessibility"))
                runOnUiThread {
                    if (alive) status.text = when (r) {
                        is Hub.Result.Ok ->
                            "Mac Accessibility settings opened on " +
                                "the Mac — turn ON MyDesk Plus (and " +
                                "python3/node if shown), then quit " +
                                "and reopen MyDesk Plus on the Mac."
                        is Hub.Result.Err ->
                            "Could not open Mac settings: ${r.message}"
                    }
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44))
                .apply { leftMargin = dp(8) }
            setPadding(dp(12), 0, dp(12), 0)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        bar.addView(fixPermBtn)
        var landscape = false
        bar.addView(btn("⟳ Rotate") {
            landscape = !landscape
            requestedOrientation = if (landscape)
                android.content.pm.ActivityInfo
                    .SCREEN_ORIENTATION_LANDSCAPE
            else
                android.content.pm.ActivityInfo
                    .SCREEN_ORIENTATION_PORTRAIT
        }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44))
                .apply { leftMargin = dp(8) }
            setPadding(dp(12), 0, dp(12), 0)
            gravity = Gravity.CENTER
        })
        // Type sirf Mac text field focus par (rn): pehle
        // disabled, Mac se editable signal aaye tab enable.
        var typeBtn: Button? = null
        // Button clickable rahega (rn: permanently off lagta
        // tha) — field focus na ho to wajah toast mein,
        // keyboard sirf editable signal par hi khulega.
        bar.addView(btn("⌨ Type") { openKeyboard() }
            .also { typeBtn = it; it.alpha = 0.45f })
        // Type button alignment: same height as Rotate/Close.
        (bar.getChildAt(bar.childCount - 1) as? Button)?.apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44))
                .apply { leftMargin = dp(8) }
            setPadding(dp(12), 0, dp(12), 0)
            gravity = Gravity.CENTER
        }
        bar.addView(btn("✕") { dlg.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(-2, dp(44))
                .apply { leftMargin = dp(8) }
            setPadding(dp(12), 0, dp(12), 0)
            gravity = Gravity.CENTER
        })
        // Bar column mein nahi, overlay hai: zoomed image uske
        // upar draw hokar bar chhupa deti thi (rn).
        // Image upar wale bar ke peeche nahi jayegi (rn:
        // window close nahi hoti thi — Mac window ka close
        // button phone ke bar ke neeche dhak jaata tha, tap
        // bar par padta tha image par nahi).
        // Neeche ke saare control hata diye (rn 25 Dec):
        // MacBook screen par sirf upar teen control —
        // Rotate, Type, ✕. Neeche koi keys row/handle nahi,
        // isliye image neeche tak poori jagah legi.
        column.setPadding(0, dp(62), 0, 0)
        column.addView(iv, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(column, android.widget.FrameLayout.LayoutParams(-1, -1))
        // Personal/custom cursor hata diya (rn): phone par
        // alag overlay cursor nahi ghumega — Mac ka asal
        // cursor frame ke andar hi aata hai (capture worker
        // system cursor frame mein jodta hai, screencapture
        // fallback -C se asal cursor laata hai).
        bar.setBackgroundColor(AppTheme.panelBg(this@MainActivity))
        bar.elevation = dp(10).toFloat()
        root.addView(bar, android.widget.FrameLayout.LayoutParams(
            -1, -2, Gravity.TOP))
        controlOverlays.add(bar)
        // Real-time typing, extra bar nahi (rn): upar Type
        // sirf upar Type click se keyboard khule, har akshar
        // turant Mac par type ho. Input 1dp adrishya hai,
        // screen par koi typing bar nahi dikhega.
        val typeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 0)
            background = null
            alpha = 0f
            visibility = View.VISIBLE
        }
        val typeInput = EditText(this).apply {
            hint = ""
            setTextColor(Color.TRANSPARENT)
            setHintTextColor(Color.TRANSPARENT)
            background = null
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            maxLines = 1
        }
        var lastTyped = ""
        typeInput.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(
                    s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(
                    s: android.text.Editable?) {
                    val now = s?.toString() ?: ""
                    if (now == lastTyped) return
                    var common = 0
                    while (common < minOf(now.length,
                            lastTyped.length) &&
                        now[common] == lastTyped[common]) common++
                    repeat(lastTyped.length - common) {
                        sendInput(JSONObject().put("type", "key")
                            .put("key", "backspace"))
                    }
                    val added = now.substring(common)
                    if (added.isNotEmpty()) sendInput(
                        JSONObject().put("type", "text")
                            .put("text", added))
                    lastTyped = now
                }
            })
        typeInput.setOnEditorActionListener { _, _, _ ->
            sendInput(JSONObject().put("type", "key")
                .put("key", "enter"))
            lastTyped = ""; typeInput.setText("")
            true
        }
        typeInput.setOnKeyListener { _, keyCode, ev ->
            // Khaali box mein backspace Mac tak jaaye.
            if (keyCode == android.view.KeyEvent.KEYCODE_DEL &&
                ev.action == android.view.KeyEvent.ACTION_DOWN &&
                typeInput.text.isEmpty()) {
                sendInput(JSONObject().put("type", "key")
                    .put("key", "backspace")); true
            } else false
        }
        typeBar.addView(typeInput,
            LinearLayout.LayoutParams(1, 1))
        val imm = getSystemService(
            android.content.Context.INPUT_METHOD_SERVICE)
            as android.view.inputmethod.InputMethodManager
        // Done button bhi nahi — extra bar hi nahi hai.
        root.addView(typeBar, android.widget.FrameLayout.LayoutParams(
            1, 1, Gravity.BOTTOM or Gravity.START))
        controlOverlays.add(typeBar)
        setTypeEnabled = { editable ->
            macEditable = editable
            typeBtn?.alpha = if (editable) 1f else 0.45f
            if (!editable) {
                // Field se focus gaya: keyboard band.
                imm.hideSoftInputFromWindow(
                    typeInput.windowToken, 0)
                typeInput.clearFocus()
            }
        }
        openKeyboard = {
            if (!macEditable) {
                // Text/search field focus nahi: keyboard
                // khulega hi nahi (rn).
                toast("Tap a text or search field on the " +
                    "Mac screen first")
            } else if (secondMonitor) {
                // Second monitor mein control bar nahi (rn):
                // typing Mac keyboard se hogi.
            } else {
            // Purana typed text saaf: dobara khulne par diff
            // se Mac par backspace ki baadh aa jaati thi.
            lastTyped = ""
            if (typeInput.text.isNotEmpty()) typeInput.setText("")
            typeBar.visibility = View.VISIBLE
            controlOverlays.forEach { it.bringToFront() }
            typeInput.requestFocus()
            typeInput.postDelayed({
                imm.showSoftInput(typeInput,
                    android.view.inputmethod
                        .InputMethodManager.SHOW_FORCED)
            }, 120)
            }
        }
        if (secondMonitor) {
            // Sirf screen dikhe (rn): upar/neeche ke saare
            // control hata do, cross bhi nahi. Mac se band
            // karne par view apne aap band ho jata hai.
            bar.visibility = View.GONE
            typeBar.visibility = View.GONE
            column.setPadding(0, 0, 0, 0)
            requestedOrientation = android.content.pm.ActivityInfo
                .SCREEN_ORIENTATION_LANDSCAPE
            // Cross option hata diya (rn): second monitor
            // par koi ✕ button nahi dikhega. Band karna Mac
            // se ek click, ya phone Back button se — dono par
            // Mac ko band haalat pahunchti hai aur windows
            // Desktop 2 par jaati hain.
            // Sirf dikkat ho tab chhota message upar dikhe,
            // warna sirf screen.
            // Asal full screen: status/nav bar aur camera
            // cutout ke peeche bhi screen bhare, warna
            // kinare kaale reh jaate hain.
            dlg.window?.let { w ->
                w.addFlags(android.view.WindowManager
                    .LayoutParams.FLAG_FULLSCREEN)
                if (android.os.Build.VERSION.SDK_INT >= 28)
                    w.attributes = w.attributes.apply {
                        layoutInDisplayCutoutMode =
                            android.view.WindowManager.LayoutParams
                                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                @Suppress("DEPRECATION")
                w.decorView.systemUiVisibility =
                    android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            }
            zoom = 1f; panX = 0f; panY = 0f; applyZoom()
            statusOverlay = label("", 12f, INK).apply {
                background = rounded(AppTheme.panelBg(this@MainActivity), 12,
                    AppTheme.stroke(this@MainActivity))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                visibility = View.GONE
                elevation = dp(12).toFloat()
            }
            root.addView(statusOverlay,
                android.widget.FrameLayout.LayoutParams(
                    -2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                    .apply { topMargin = dp(10) })
            controlOverlays.add(statusOverlay!!)
        }
        dlg.setContentView(root)
        // Poori screen bhare (rn): dialog window chhoti reh
        // jaye to screen beech mein strip jaisi dikhti hai.
        dlg.window?.setLayout(
            android.view.WindowManager.LayoutParams.MATCH_PARENT,
            android.view.WindowManager.LayoutParams.MATCH_PARENT)
        dlg.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams
                .SOFT_INPUT_ADJUST_RESIZE)
        dlg.setOnDismissListener {
            alive = false
            if (secondMonitor) {
                secondMonitorViewOpen = false
                if (secondMonitorDlg === dlg) secondMonitorDlg = null
            }
            try { inputExec.shutdown() } catch (_: Exception) {}
            requestedOrientation = android.content.pm.ActivityInfo
                .SCREEN_ORIENTATION_UNSPECIFIED
            thread {
                sendSmCmd("mac_screen_stop", JSONObject())
                if (secondMonitor)
                    sendSmCmd("second_monitor_phone_status",
                        JSONObject().put("state", "closed"))
            }
        }
        dlg.show()
        if (secondMonitor) {
            secondMonitorDlg = dlg
            closeSecondMonitor = { dlg.dismiss() }
            // View asal mein khul gaya: retry band ho aur Mac ko
            // pata chale ki phone khul gaya hai (rn ek click).
            AppState.secondMonitorViewOpenedAt =
                System.currentTimeMillis()
            thread {
                sendSmCmd("second_monitor_phone_status",
                    JSONObject().put("state", "opened"))
            }
        }
        thread {
            sendSmCmd("mac_screen_start", JSONObject())
            var since = 0L
            var cursorSince = 0L
            var focusSince = 0L
            val openedAt = System.currentTimeMillis()
            while (alive) {
                if (secondMonitor &&
                    AppState.secondMonitorCloseAt > openedAt) {
                    runOnUiThread { if (alive) dlg.dismiss() }
                    break
                }
                val frame = if (smPc) Hub.getFrameFrom(
                    Hub.pcIp(this), Hub.pcPort(this),
                    Hub.pcPin(this), since, cursorSince,
                    focusSince)
                else Hub.getMacFrame(this, since,
                    cursorSince, focusSince)
                if (frame != null) {
                    val seq = frame.optLong("seq", 0)
                    if (seq > 0) since = seq
                    val cSeq = frame.optLong("cursorSeq", 0)
                    if (cSeq > 0) cursorSince = cSeq
                    val fSeq = frame.optLong("focusSeq", 0)
                    if (fSeq > 0) focusSince = fSeq
                    if (frame.has("editable")) {
                        val editable =
                            frame.optBoolean("editable", false)
                        runOnUiThread {
                            if (alive) setTypeEnabled(editable)
                        }
                    }
                    val state = frame.optString("state")
                    val message = frame.optString("message")
                    val image = frame.optString("image")
                    if (image.isNotBlank()) {
                        val bytes = android.util.Base64.decode(
                            image, android.util.Base64.DEFAULT)
                        val bmp = BitmapFactory.decodeByteArray(
                            bytes, 0, bytes.size)
                        val accOff = frame.has("accessibility") &&
                            !frame.optBoolean("accessibility", true)
                        runOnUiThread {
                            if (alive) fixPermBtn.visibility =
                                if (accOff || message.contains(
                                        "Accessibility"))
                                    View.VISIBLE else View.GONE
                            if (alive && bmp != null) {
                                iv.setImageBitmap(bmp)
                                statusOverlay?.let { ov ->
                                    val problem = when {
                                        message.isNotBlank() -> message
                                        accOff ->
                                            "Mac Accessibility " +
                                            "permission is OFF — " +
                                            "turn MyDesk Plus ON in Mac " +
                                            "Settings > Privacy & " +
                                            "Security > Accessibility"
                                        else -> ""
                                    }
                                    ov.text = problem
                                    ov.visibility =
                                        if (problem.isBlank())
                                            View.GONE else View.VISIBLE
                                }
                                if (System.currentTimeMillis() >
                                        controlErrorUntil)
                                status.text = when {
                                    message.isNotBlank() -> message
                                    accOff ->
                                        "Mac Accessibility permission " +
                                        "is OFF — control will not " +
                                        "work. Turn MyDesk ON in Mac " +
                                        "Settings > Privacy & " +
                                        "Security > Accessibility, " +
                                        "then reopen MyDesk Plus."
                                    else ->
                                        "MacBook live · tap = click, " +
                                        "hold = right-click, " +
                                        "one finger = scroll, " +
                                        "hold + drag = drag, " +
                                        "two fingers = zoom"
                                }
                            }
                        }
                    } else if (message.isNotBlank()) {
                        runOnUiThread {
                            if (alive) status.text = message
                        }
                    } else if (state == "waiting") {
                        runOnUiThread {
                            if (alive) status.text =
                                "Loading MacBook screen…"
                        }
                    }
                }
                // Long-poll jawab naya frame/cursor par hi aata
                // hai; khaali jawab par halki der, warna turant
                // agla frame maango. Purana frame chhod do —
                // server hamesha sabse taaza hi bhejta hai.
                Thread.sleep(if (frame == null) 150 else 2)
            }
        }
    }

    // ---------------------------------------------------------- Pairing
    /**
     * Manual Bluetooth connect (rn): tap karte hi Bluetooth
     * fallback on, permission/Bluetooth-on ka ek-tap rasta,
     * MyDesk Bluetooth service dobara sunna shuru, aur phone
     * kuch der discoverable taaki Mac pair/connect kar sake.
     * Mac par bhi "Connect by Bluetooth" button hai — wahan
     * tap karne se Mac turant is phone se judta hai.
     */
    private fun toggleBluetoothSymbol() {
        val on = AppState.getBool(this, "bluetooth_fallback", true)
        if (on && (BtLink.connected ||
                BtLink.systemConnected(this))) {
            AppState.setBool(this, "bluetooth_fallback", false)
            BtLink.restart(this)
            liveHold("Bluetooth off — tap the ᛒ symbol to " +
                "turn it on and connect again.")
            refreshUi()
        } else {
            connectBluetoothManually()
        }
    }

    private fun connectBluetoothManually() {
        AppState.setBool(this, "bluetooth_fallback", true)
        if (Build.VERSION.SDK_INT >= 31 &&
            !BtLink.hasPermission(this)) {
            requestPerms(arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE))
            liveHold("Allow Bluetooth permission, then tap " +
                "the ᛒ symbol again.")
            return
        }
        if (!BtLink.bluetoothOn(this)) {
            liveHold("Turn Bluetooth on, then tap Connect " +
                "the ᛒ symbol again.")
            try {
                startActivity(Intent(
                    android.bluetooth.BluetoothAdapter
                        .ACTION_REQUEST_ENABLE))
            } catch (e: Exception) {
                try {
                    startActivity(Intent(
                        Settings.ACTION_BLUETOOTH_SETTINGS))
                } catch (_: Exception) {
                    toast("Turn Bluetooth on in phone Settings")
                }
            }
            return
        }
        BtLink.restart(this)
        if (BtLink.connected) {
            liveHold("Bluetooth is already connected" +
                (if (BtLink.deviceName.isNotBlank())
                    " to ${BtLink.deviceName} ✓" else " ✓"))
            refreshUi()
            return
        }
        // Phone discoverable karo taaki Mac Bluetooth settings
        // mein phone dikhe aur pair ho sake (ek baar ka kaam).
        try {
            startActivity(Intent(
                android.bluetooth.BluetoothAdapter
                    .ACTION_REQUEST_DISCOVERABLE).apply {
                putExtra(android.bluetooth.BluetoothAdapter
                    .EXTRA_DISCOVERABLE_DURATION, 300)
            })
        } catch (_: Exception) { /* pehle se paired ho sakta hai */ }
        liveHold("Bluetooth is ready on this phone. Now tap " +
            "the ᛒ symbol on the Mac — if asked, pair " +
            "the phone and Mac once. No Wi-Fi or internet needed.")
        refreshUi()
    }

    // Connect (Mac ya PC, v6.09 Allow pairing):
    // same-Wi-Fi discovery se candidate, POST
    // /api/connect-request, doosre device par Allow,
    // token mile to ping se verify karke hi save —
    // pairing pehle kabhi overwrite nahi hoti.
    private fun connectTap() {
        val pc = selectedDevice == "pc"
        val devName = if (pc) "Windows PC" else "MacBook"
        live("Searching nearby devices on Wi-Fi\u2026")
        thread {
            // Wrong-device guard (v6.10): the selected
            // slot decides the target kind and Connect
            // NEVER falls back to the other device. The
            // old filter fell back to the unfiltered
            // discovery list, so Windows PC + Connect
            // could request Allow from the Mac.
            val found = Hub.discover(this)
            val macIp = Hub.ip(this); val pcIp = Hub.pcIp(this)
            val macDevId = Hub.prefs(this)
                .getString("mac_device_id", "") ?: ""
            val pcDevId = Hub.prefs(this)
                .getString("pc_device_id", "") ?: ""
            var candidates = ConnectTarget.select(
                pc, found.map {
                    ConnectTarget.Candidate(it.name, it.ip,
                        it.port, it.platform, it.deviceId)
                }, macIp, pcIp, macDevId, pcDevId)
            if (candidates.isEmpty() && found.isEmpty()) {
                // Discovery miss ho to isi slot ka yaad
                // rakha hua address try karo (same Wi-Fi
                // par aksar wahi rehta hai) — doosre slot
                // ka address kabhi nahi, aur dono slot mein
                // ek hi IP (purani galti) ho to bhi nahi.
                val savedIp = if (pc) pcIp else macIp
                val otherIp = if (pc) macIp else pcIp
                val savedPort = if (pc) Hub.pcPort(this)
                    else Hub.port(this)
                if (savedIp.isNotBlank() &&
                    savedIp != otherIp) candidates = listOf(
                    ConnectTarget.Candidate(devName, savedIp,
                        savedPort,
                        ConnectTarget.wantedPlatform(pc)))
            }
            if (candidates.isEmpty()) {
                val ambiguous = found.isNotEmpty()
                runOnUiThread {
                    if (ambiguous) {
                        live("Your $devName could not be " +
                            "identified on this Wi-Fi. Keep " +
                            "MyDesk Plus open on your " +
                            "$devName, scan its QR code, " +
                            "or enter its 6-digit " +
                            "pairing code.")
                        toast("Could not identify your " +
                            "$devName — scan its QR code " +
                            "or enter its pairing code")
                    } else {
                        live("No computer found. Keep " +
                            "MyDesk Plus open on your " +
                            "$devName on the same Wi-Fi, " +
                            "then scan its QR code or " +
                            "enter its 6-digit pairing " +
                            "code.")
                        toast("No computer found on this Wi-Fi")
                    }
                    refreshUi()
                }
                return@thread
            }
            var lastError = ""
            for (candidate in candidates) {
                runOnUiThread {
                    live("Waiting for Allow on " +
                        "${candidate.name.ifBlank { devName }}\u2026")
                }
                val outcome = Hub.requestConnect(
                    this, candidate.ip, candidate.port,
                    targetPlatform =
                        ConnectTarget.wantedPlatform(pc))
                when (outcome.status) {
                    "allowed" -> {
                        // Responder apna platform bataye aur
                        // wo selected slot se alag ho to
                        // galat slot mein kabhi save nahi.
                        if (outcome.platform.isNotBlank() &&
                            outcome.platform !=
                                ConnectTarget
                                    .wantedPlatform(pc)) {
                            runOnUiThread {
                                live("That was not your " +
                                    "$devName, so nothing " +
                                    "was connected. Keep " +
                                    "MyDesk Plus open on " +
                                    "your $devName and tap " +
                                    "Connect again, scan its " +
                                    "QR code, or enter its " +
                                    "6-digit pairing code.")
                                toast("Wrong device — " +
                                    "nothing connected")
                                refreshUi()
                            }
                            return@thread
                        }
                        val (ok, pingName) = Hub.pingAt(
                            candidate.ip, candidate.port,
                            outcome.token, timeoutMs = 2500)
                        if (ok) {
                            val name = outcome.name
                                .ifBlank { pingName }
                                .ifBlank { candidate.name }
                                .ifBlank { devName }
                                .let { if (it == "Computer")
                                    devName else it }
                            runOnUiThread {
                                saveConnection(pc,
                                    candidate.ip, outcome.token,
                                    candidate.port, name,
                                    outcome.deviceId)
                                live("Connected to $name \u2713")
                                refreshUi()
                            }
                            return@thread
                        }
                        lastError = "Allow was tapped on " +
                            "$devName, but the connection " +
                            "could not be verified. Tap " +
                            "Connect again."
                    }
                    "denied" -> {
                        runOnUiThread {
                            live("Connection was denied on " +
                                "your $devName.")
                            toast("Connection denied on $devName")
                            refreshUi()
                        }
                        return@thread
                    }
                    "timeout" -> {
                        runOnUiThread {
                            live(outcome.message)
                            toast("Tap Allow on your $devName, " +
                                "then tap Connect again")
                            refreshUi()
                        }
                        return@thread
                    }
                    else -> lastError = outcome.message
                }
            }
            runOnUiThread {
                live(lastError.ifBlank {
                    "Could not connect to your $devName. " +
                        "Check both devices are on the same " +
                        "Wi-Fi and MyDesk Plus is open there." })
                toast("Connection failed \u2014 check both are " +
                    "on the same Wi-Fi")
                refreshUi()
            }
        }
    }

    // Pairing code se connect (rn v1.0.9): desktop par
    // dikha 6-digit code type karo. Candidate sirf
    // selected slot ke (ConnectTarget; saved-IP
    // fallback bhi sirf usi slot ka), code se ping
    // verify ho tabhi save — galat code / device na
    // mile to purani pairing bilkul nahi badalti, aur
    // code galat device ko bheja hi nahi jaata.
    private fun connectWithCode() {
        if (pairCodeBusy) return
        val pc = selectedDevice == "pc"
        val devName = if (pc) "Windows PC" else "MacBook"
        val code = PairingCode.normalize(
            pairCodeInput.text?.toString().orEmpty())
        if (code == null) {
            live("Enter the 6-digit pairing code shown " +
                "on your $devName (for example 123-456), " +
                "or scan its QR code.")
            toast("Enter the 6-digit pairing code shown " +
                "on your $devName")
            return
        }
        pairCodeBusy = true
        pairCodeSlot = selectedDevice
        paintConnectPanel()
        live("Searching for your $devName on Wi-Fi…")
        thread {
            try {
                val found = Hub.discover(this)
                val macIp = Hub.ip(this)
                val pcIp = Hub.pcIp(this)
                val macDevId = Hub.prefs(this)
                    .getString("mac_device_id", "") ?: ""
                val pcDevId = Hub.prefs(this)
                    .getString("pc_device_id", "") ?: ""
                val candidates =
                    PairingCode.candidatesForCode(
                        pc, found.map {
                            ConnectTarget.Candidate(
                                it.name, it.ip, it.port,
                                it.platform, it.deviceId)
                        }, macIp, pcIp, macDevId, pcDevId,
                        savedPort = if (pc) Hub.pcPort(this)
                            else Hub.port(this),
                        devName = devName)
                if (candidates.isEmpty()) {
                    runOnUiThread {
                        if (found.isNotEmpty()) {
                            live("Your $devName could not " +
                                "be identified on this " +
                                "Wi-Fi, so the code was " +
                                "not sent to any other " +
                                "device. Keep MyDesk Plus " +
                                "open on your $devName on " +
                                "the same Wi-Fi, scan its " +
                                "QR code, or check the " +
                                "code and try again.")
                            toast("Could not identify " +
                                "your $devName — scan its " +
                                "QR code")
                        } else {
                            live("No $devName found on " +
                                "this Wi-Fi. Keep MyDesk " +
                                "Plus open on your " +
                                "$devName on the same " +
                                "Wi-Fi (or this phone's " +
                                "hotspot), then enter the " +
                                "code again or scan its " +
                                "QR code.")
                            toast("No $devName found on " +
                                "this Wi-Fi")
                        }
                        refreshUi()
                    }
                    return@thread
                }
                val (hit, wrongCode) = Hub.pingCandidates(
                    candidates.map { it.ip to it.port },
                    code)
                runOnUiThread {
                    if (hit != null) {
                        val hitCandidate =
                            candidates.firstOrNull {
                                it.ip == hit.first }
                        val name = hitCandidate?.name
                            ?.takeIf {
                                it.isNotBlank() &&
                                    it != "Computer" }
                            ?: hit.third.takeIf {
                                it.isNotBlank() &&
                                    it != "Computer" }
                            ?: devName
                        // Saved-IP fallback par deviceId
                        // khaali hota hai — purana slot
                        // deviceId mitao mat.
                        val deviceId = hitCandidate
                            ?.deviceId?.ifBlank {
                                if (pc) pcDevId
                                else macDevId }
                            ?: if (pc) pcDevId else macDevId
                        pairCodeInput.setText("")
                        saveConnection(pc, hit.first, code,
                            hit.second, name, deviceId)
                        live("Connected to $name ✓")
                    } else if (wrongCode) {
                        live("That pairing code does not " +
                            "match your $devName. Check " +
                            "the 6-digit code shown " +
                            "there and try again, or " +
                            "scan its QR code. Nothing " +
                            "was changed.")
                        toast("Wrong pairing code — " +
                            "check the code on your " +
                            "$devName")
                    } else {
                        live("Your $devName did not " +
                            "respond. Keep this phone " +
                            "and your $devName on the " +
                            "same Wi-Fi, keep MyDesk " +
                            "Plus open there, then try " +
                            "the code again or scan its " +
                            "QR code.")
                        toast("Connection failed — check " +
                            "both are on the same Wi-Fi")
                    }
                    refreshUi()
                }
            } finally {
                runOnUiThread {
                    pairCodeBusy = false
                    paintConnectPanel()
                }
            }
        }
    }

    private fun saveConnection(pc: Boolean, ip: String,
                               code: String, port: Int,
                               name: String,
                               deviceId: String = "") {
        if (deviceId.isNotBlank()) Hub.rememberDevice(
            this, deviceId, code,
            if (pc) "windows" else "mac", ip, port, name)
        if (pc) {
            Hub.savePc(this, ip, code, port)
            Hub.prefs(this).edit()
                .putString("pc_name", cleanDeviceName(name, true))
                .putString("pc_device_id", deviceId).apply()
            AppState.pcName = cleanDeviceName(name, true)
            AppState.pcConnected = true
            connectPanelOpen = false
            meshSignature = ""
            pollPc()
        } else {
            Hub.save(this, ip, code, port)
            Hub.prefs(this).edit()
                .putString("mac_name", cleanDeviceName(name, false))
                .putString("mac_device_id", deviceId).apply()
            AppState.connected = true
            AppState.macName = cleanDeviceName(name, false)
            connectPanelOpen = false
            meshSignature = ""
            startSync()
        }
        AppState.notifyChanged()
        refreshUi()
    }

    private fun scanQr() {
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .enableAutoZoom().build()
            val scanner =
                GmsBarcodeScanning.getClient(this, options)
            // Pehli baar scanner module phone par
            // download hona hota hai (v1.0.10): pehle
            // seedha startScan fail ho jaata tha aur
            // wajah samajh nahi aati thi. Module na ho
            // to pehle install maango, phir scan.
            try {
                val install = com.google.android.gms
                    .common.moduleinstall.ModuleInstall
                    .getClient(this)
                install.areModulesAvailable(scanner)
                    .addOnSuccessListener { resp ->
                        if (resp.areModulesAvailable())
                            startQrScan(scanner)
                        else {
                            toast("Downloading the QR " +
                                "scanner once…")
                            install.installModules(
                                com.google.android.gms
                                    .common.moduleinstall
                                    .ModuleInstallRequest
                                    .newBuilder()
                                    .addApi(scanner)
                                    .build())
                                .addOnSuccessListener {
                                    startQrScan(scanner) }
                                .addOnFailureListener {
                                    toast("QR scanner " +
                                        "could not " +
                                        "download. Enter " +
                                        "the 6-digit " +
                                        "pairing code " +
                                        "instead.") }
                        }
                    }
                    .addOnFailureListener {
                        startQrScan(scanner) }
            } catch (_: Exception) {
                startQrScan(scanner)
            }
        } catch (e: Exception) {
            toast("QR scanner unavailable: ${e.message}. " +
                "Tap Connect and tap Allow on the " +
                "computer, or enter its 6-digit " +
                "pairing code instead.")
        }
    }

    private fun startQrScan(
        scanner: com.google.mlkit.vision.codescanner
            .GmsBarcodeScanner
    ) {
        try {
            scanner.startScan()
                .addOnSuccessListener { barcode ->
                    val raw = barcode.rawValue.orEmpty()
                    if (raw.isBlank()) toast("QR code was empty")
                    else applyPairUri(raw)
                }
                .addOnCanceledListener {
                    toast("QR scan cancelled") }
                .addOnFailureListener { e ->
                    toast("QR scan failed: ${e.message}. " +
                        "Tap Connect and tap Allow on " +
                        "the computer, or enter its " +
                        "6-digit pairing code instead.")
                }
        } catch (e: Exception) {
            toast("QR scanner unavailable: ${e.message}. " +
                "Tap Connect and tap Allow on the " +
                "computer, or enter its 6-digit " +
                "pairing code instead.")
        }
    }

    private fun applyPairUri(raw: String) {
        val payload = PairPayloadParser.parse(raw)
        // QR platform routing (v6.07, v6.10 sakht;
        // v1.0.9 desktop QR platform=mac|windows bhejta
        // hai): QR ka apna platform slot tay karta hai,
        // phone par selected slot nahi — Windows QR
        // hamesha PC slot mein, Mac QR Mac slot mein,
        // chahe us waqt doosra device selected ho.
        // Platform na ho to wo purana Mac QR hai
        // (Windows QR hamesha platform bhejta hai).
        val pc = PairingCode.qrSlotIsPc(payload.platform)
        val devName = if (pc) "Windows PC" else "MacBook"
        if (!Hub.isValidSecret(payload.code)) {
            toast("This QR code could not be read. Scan " +
                "the fresh QR on your $devName, enter " +
                "its 6-digit pairing code, or tap " +
                "Connect and tap Allow there.")
            return
        }
        live("QR code found \u2014 connecting\u2026")
        thread {
            var hitIp = ""; var hitPort = payload.port
            var hitName = payload.name
            var wrongCode = false
            // 1) QR ke SAARE address parallel ping, LAN
            //    IPv4 pehle ranked; koi candidate pairing
            //    overwrite nahi karta, sirf verified
            //    wala save hota hai.
            val (qrHit, qrWrong) = Hub.pingCandidates(
                payload.hosts.map { it to payload.port },
                payload.code)
            if (qrHit != null) {
                hitIp = qrHit.first; hitPort = qrHit.second
                if (qrHit.third.isNotBlank() &&
                    qrHit.third != "Computer")
                    hitName = qrHit.third
            }
            wrongCode = qrWrong
            // 2) QR address stale/unreachable ho to Wi-Fi
            //    discovery fallback, wahi QR code, saare
            //    discovered candidate bhi parallel — par
            //    doosre slot ka address / doosri platform
            //    wala device kabhi nahi (galat slot mein
            //    save na ho, chahe code mil bhi jaye).
            if (hitIp.isEmpty()) {
                val otherIp =
                    if (pc) Hub.ip(this) else Hub.pcIp(this)
                val wanted =
                    ConnectTarget.wantedPlatform(pc)
                val found = Hub.discover(this)
                    .filter {
                        it.ip != otherIp &&
                            (it.platform.isBlank() ||
                                it.platform == wanted)
                    }
                val (dHit, dWrong) = Hub.pingCandidates(
                    found.map { it.ip to it.port },
                    payload.code)
                if (dHit != null) {
                    hitIp = dHit.first; hitPort = dHit.second
                    hitName = found.firstOrNull {
                        it.ip == dHit.first }?.name
                        ?: dHit.third
                }
                wrongCode = wrongCode || dWrong
            }
            runOnUiThread {
                if (hitIp.isNotEmpty()) {
                    selectedDevice = if (pc) "pc" else "mac"
                    saveConnection(pc, hitIp, payload.code,
                        hitPort,
                        hitName.ifBlank { devName })
                    live("Connected to " +
                        "${hitName.ifBlank { devName }} \u2713")
                } else if (wrongCode) {
                    live("This QR code is old or does not " +
                        "match. Scan the fresh QR on your " +
                        "$devName, enter its 6-digit " +
                        "pairing code, or tap Connect " +
                        "and tap Allow there.")
                    toast("QR code does not match \u2014 scan " +
                        "the fresh QR or enter its " +
                        "pairing code")
                } else {
                    live("QR code found but your $devName " +
                        "did not respond. Keep phone and " +
                        "$devName on the same Wi-Fi, keep " +
                        "MyDesk Plus open there, and try " +
                        "again or enter its 6-digit " +
                        "pairing code.")
                    toast("Connection failed \u2014 check both " +
                        "are on the same Wi-Fi")
                }
                refreshUi()
            }
        }
    }
    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(
                "open_browser_tab", false)) {
            intent.removeExtra("open_browser_tab")
            handler.post { drainBrowserTabs() }
            return
        }
        // Voice Control delete (rn, 28 Dec 2026):
        // voice_command intent bhi entry point nahi
        // hai — aaye to ignore, kuch execute nahi.
        intent.removeExtra("voice_command")
        intent.removeExtra("voice_arg")
        val openSearch = intent
            .getStringExtra("open_search")
        if (!openSearch.isNullOrBlank()) {
            intent.removeExtra("open_search")
            handler.post {
                searchBoxView?.setText(openSearch)
                searchBoxView?.setSelection(
                    openSearch.length)
                openUniversalSearch(openSearch)
            }
            return
        }
        if (intent.getBooleanExtra("open_browser", false)) {
            intent.removeExtra("open_browser")
            handler.post { openBrowser() }
            return
        }
        if (intent.getBooleanExtra("open_settings", false)) {
            intent.removeExtra("open_settings")
            // Universal Search Settings result: Settings
            // khulkar usi option tak scroll + highlight.
            val highlight = intent
                .getStringExtra("settings_highlight")
            intent.removeExtra("settings_highlight")
            handler.post {
                if (highlight.isNullOrBlank())
                    showPage(1)
                else highlightSetting(highlight)
            }
            return
        }
        // Shake toggle (rn): Shelf khula ho to dobara shake
        // par band ho jaye.
        if (intent.getBooleanExtra("close_drop", false)) {
            Hub.prefs(this).edit().putBoolean("drop_open", false)
                .apply()
            if (closeDropOverlay(this)) {
                if (dropOnly) { finishAndRemoveTask()
                    overridePendingTransition(0, 0) } }
            else if (dropDlg?.isShowing == true) dropDlg?.dismiss()
            else if (dropOnly) { finishAndRemoveTask()
                overridePendingTransition(0, 0) }
            return
        }
        if (intent.getBooleanExtra("open_drop", false) &&
                !dropOnly && dropDlg?.isShowing != true &&
                !isDropOverlayShowing()) {
            handler.post { showDrop() }
            return
        }
        when {
            intent.action == Intent.ACTION_VIEW && intent.data != null ->
                applyPairUri(intent.data.toString())
            intent.action == Intent.ACTION_SEND ||
                intent.action == Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val shared = mutableListOf<Uri>()
                try {
                    (intent.getParcelableExtra<Uri>(
                        Intent.EXTRA_STREAM))?.let { shared.add(it) }
                } catch (_: Exception) {}
                try {
                    intent.getParcelableArrayListExtra<Uri>(
                        Intent.EXTRA_STREAM)?.let { shared.addAll(it) }
                } catch (_: Exception) {}
                if (shared.isNotEmpty()) {
                    // Share sheet: pehla Send to Shelf, dusra
                    // Send to Mac (rn). Order Android tay
                    // karta hai, naam dono pakke hain.
                    val toMac = intent.component?.className
                        ?.contains("SendToMac") == true ||
                        intent.getStringExtra("share_target") ==
                            "mac"
                    if (toMac) sendUrisToMac(shared)
                    else if (!AppState.shelfEnabled(this)) {
                        toast("Shelf is off. " +
                            "Turn it on in Settings.")
                    } else {
                        addToDrop(shared)
                        handler.postDelayed({ showDrop() }, 250)
                    }
                }
                val text = if (shared.isEmpty())
                    intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                    else ""
                if (text.isNotBlank() &&
                        AppState.shelfEnabled(this)) {
                    addTextToDrop(text)
                    handler.postDelayed({ showDrop() }, 250)
                }
                if (text.isNotBlank()) {
                    AppState.addClipboardHistory(this, text)
                    thread {
                        val r = Hub.sendClipDetailed(this, text)
                        runOnUiThread {
                            live(if (r is Hub.Result.Ok) "Shared text sent to MacBook ✓"
                                 else (r as Hub.Result.Err).message)
                        }
                    }
                }
            }
            intent.getBooleanExtra("open_drop", false) -> {
                handler.postDelayed({ showDrop() }, 200)
            }
            intent.getBooleanExtra(
                    "drop_overlay_permissions", false) -> {
                showPage(1)
                toast("Allow Display over other apps so Shelf " +
                    "opens on home and other apps")
                handler.postDelayed({ openOverlaySettings() }, 400)
            }
            intent.getBooleanExtra("send_clipboard", false) -> {
                // Notification one-click: background mein clipboard
                // nahi padha gaya, foreground aate hi padhkar bhejo.
                handler.postDelayed({ sendClipboardOneClick() }, 350)
            }
            intent.getBooleanExtra("mirror", false) -> {
                // Stop ke baad bacha hua purana prompt tap sharing
                // dobara shuru na kare.
                if (AppState.mirrorRequestedAt > 0L) askMirrorPermission()
            }
            intent.getBooleanExtra("call_permissions", false) -> {
                // Mac call card se ek-tap (rn): seedha permission
                // dialog, settings mein bhatakna nahi.
                handler.postDelayed({
                    requestPerms(arrayOf(
                        Manifest.permission.READ_PHONE_STATE,
                        Manifest.permission.ANSWER_PHONE_CALLS,
                        Manifest.permission.CALL_PHONE,
                        Manifest.permission.READ_CALL_LOG,
                        Manifest.permission.RECORD_AUDIO))
                }, 350)
            }
            intent.getBooleanExtra("second_monitor_permissions", false) -> {
                // Mac se ek-tap Allow route (rn): Settings khule,
                // Second monitor auto-open card wahi hai.
                showPage(1)
                toast("Allow full-screen opening and display " +
                    "over other apps below, then tap Second " +
                    "monitor on the Mac again")
            }
            intent.getBooleanExtra("second_monitor", false) -> {
                // Desktop se ek button (rn): view apne aap
                // khule, phone par tap/Allow na lage.
                secondMonitorSource = intent
                    .getStringExtra("second_monitor_source")
                    ?.takeIf { it == "pc" } ?: "mac"
                handler.postDelayed(
                    { macControlFullscreen(secondMonitor = true) }, 250)
            }
            // Purana screenshot prompt: ignore (auto file band hai).
            intent.getBooleanExtra("screenshot", false) -> {}
        }
    }

    // ------------------------------------------------------ Permissions
    private fun requestPerms(perms: Array<String>) {
        val missing = perms.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) toast("Already allowed ✓")
        else requestPermissions(missing.toTypedArray(), 41)
    }
    private fun requestBasicPermissions() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            want += Manifest.permission.POST_NOTIFICATIONS
            // Wallpaper Mac par dikhane ke liye.
            want += Manifest.permission.READ_MEDIA_IMAGES
        }
        want += Manifest.permission.READ_PHONE_STATE
        want += Manifest.permission.ANSWER_PHONE_CALLS
        // Mac se number dial karke call (rn).
        want += Manifest.permission.CALL_PHONE
        // Caller number + name Mac par dikhane ke liye.
        want += Manifest.permission.READ_CALL_LOG
        // Contacts permission disallow (rn v3.78): kabhi nahi maangni.
        want += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 31) want += Manifest.permission.BLUETOOTH_CONNECT
        val missing = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 42)
    }
    private fun askBatteryExemption() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                toast("Background running already allowed ✓"); return
            }
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
    private fun requestFileTransferPermission() {
        // Pehle runtime storage/media permission ka system
        // Allow prompt, wo ho to All Files Access ki
        // Allow screen, dono ho to saaf batao allowed hai.
        val runtime = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_AUDIO)
        else arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE)
        val missing = runtime.filter {
            checkSelfPermission(it) !=
                PackageManager.PERMISSION_GRANTED
        }
        when {
            missing.isNotEmpty() ->
                requestPermissions(missing.toTypedArray(), 41)
            Build.VERSION.SDK_INT >= 30 &&
                !android.os.Environment
                    .isExternalStorageManager() ->
                openAllFilesAccessSettings()
            else -> toast(
                "File access permission is already allowed ✓")
        }
    }
    private fun openAllFilesAccessSettings() {
        // Mac se phone storage poori access (rn): All Files
        // Access on ho tabhi Mac folder ghum sakta hai.
        try {
            if (Build.VERSION.SDK_INT >= 30 &&
                !android.os.Environment.isExternalStorageManager()) {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")))
            } else {
                toast("All Files Access is already allowed ✓")
            }
        } catch (e: Exception) {
            try {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Exception) {
                toast("Could not open Settings: ${e.message}")
            }
        }
    }
    private fun openFullScreenIntentSettings() {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:$packageName")))
            } else {
                toast("This permission is not needed on this Android version")
            }
        } catch (e: Exception) {
            try {
                startActivity(Intent(
                    Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            } catch (_: Exception) {
                toast("Could not open Settings: ${e.message}")
            }
        }
    }
    private fun openOverlaySettings() {
        // Display over other apps allowed ho to Android
        // background se activity kholne ki rok hata deta hai —
        // Mac click par second monitor khud khul jata hai.
        try {
            if (Settings.canDrawOverlays(this)) {
                toast("Display over other apps is already allowed ✓")
                return
            }
            startActivity(Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            toast("Could not open Settings: ${e.message}")
        }
    }
    private fun openAutoStartSettings() {
        // ColorOS auto-start band ho to background open rukta
        // hai. Pehle OPPO/ColorOS ke page, warna app details.
        val candidates = listOf(
            "com.coloros.safecenter" to
                "com.coloros.safecenter.permission.startup." +
                "StartupAppListActivity",
            "com.oppo.safe" to
                "com.oppo.safe.permission.startup." +
                "StartupAppListActivity",
            "com.coloros.safecenter" to
                "com.coloros.safecenter.startupapp." +
                "StartupAppListActivity"
        )
        for ((pkg, cls) in candidates) {
            try {
                startActivity(Intent().setClassName(pkg, cls))
                toast("Turn auto-start ON for MyDesk Plus")
                return
            } catch (_: Exception) { /* agla rasta */ }
        }
        try {
            startActivity(Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
            toast("Open Battery / Auto-start and allow MyDesk")
        } catch (e: Exception) {
            toast("Could not open Settings: ${e.message}")
        }
    }
    private fun secondMonitorAutoOpenText(): String {
        val nm = getSystemService(NotificationManager::class.java)
        val fsi = if (Build.VERSION.SDK_INT >= 34)
            nm?.canUseFullScreenIntent() == true else true
        val notif = nm?.areNotificationsEnabled() == true
        val overlay = Settings.canDrawOverlays(this)
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val battery = pm.isIgnoringBatteryOptimizations(packageName)
        fun yn(b: Boolean) = if (b) "Allowed ✓" else "Not allowed"
        return "Full-screen opening: ${yn(fsi)}\n" +
            "Display over other apps: ${yn(overlay)}\n" +
            "Notifications: ${yn(notif)}\n" +
            "Background running: " +
            if (battery) "Allowed ✓" else "Restricted"
    }
    private var lastMirrorPromptAt = 0L
    private fun askMirrorPermission() {
        if (MirrorService.isRunning()) {
            live("Phone screen is already live on the MacBook")
            return
        }
        AppState.mirrorRequestedAt = System.currentTimeMillis()
        if (AppState.mirrorSession.isBlank() ||
            AppState.mirrorState == "stopped" ||
            AppState.mirrorState.isBlank())
            AppState.mirrorSession =
                "phone-" + System.currentTimeMillis()
        AppState.setMirror("waiting_allow", AppState.mirrorMode)
        // Preview turant shuru: Allow dabne se pehle bhi
        // Accessibility frame Mac jaye, blank na rahe.
        AccessibilityMirror.start(this, "Show phone screen button")
        // Notification tap + background open dono se ek hi prompt
        // do baar na khule.
        val now = System.currentTimeMillis()
        if (now - lastMirrorPromptAt < 4000L) return
        lastMirrorPromptAt = now
        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), 51)
        } catch (e: Exception) { toast("Allow dialog could not open: ${e.message}") }
    }


    // ------------------------------------------------------ Shelf (phone)
    // Shelf phone ke liye bhi (rn 25 Dec, naam Mac+phone dono
    // "Shelf"): file/text shelf — Gallery/Files/Paste se jodo,
    // chuno, neeche bottom se sate symbol: recycle bin
    // (clear), share, Mac par bhejo, Drive upload, WhatsApp,
    // Telegram. Har file ke right side copy option. File
    // left/right swipe = shelf se remove. History 7 din
    // save, usse purani khud hat jaye. Upar sirf cross.
    // Shake se khule — saare app mein, financial bhi
    // (SyncService sunta hai, app band ho tab bhi).
    private data class DropItem(
        val uri: Uri?, val text: String?, val at: Long)
    private val dropItems = mutableListOf<DropItem>()
    private val dropSelected = mutableSetOf<Int>()
    private var dropSelectMode = false
    private var dropDlg: Dialog? = null
    private var dropList: LinearLayout? = null
    private var dropStatus: TextView? = null
    private var dropBar: LinearLayout? = null
    private var dropTitle: TextView? = null
    private var dropSendRow: LinearLayout? = null
    private var dropSendMacBtn: Button? = null
    private var dropSendPcBtn: Button? = null
    private var dropSending = false
    private var dropStatusText = ""
    private var dropLoaded = false
    private var dropDragListener: View.OnDragListener? = null
    private var dropAutoRecentDone = false
    private var dropLiveRefresh: Runnable? = null

    // Call recording pehchan (rn v4.11 repeat: v4.10 ke
    // baad bhi Shelf recent mein show ho rahi thi). Naam/
    // path ko normalize karke (separator _ - . / sab ek
    // jaise) strong pattern; audio file record/call wale
    // folder ya naam mein ho to call recording hi maano.
    private fun isCallRecording(name: String, path: String,
                                mime: String): Boolean {
        fun norm(s: String) = s.lowercase()
            .replace(Regex("[_\\-.+/\\\\]+"), " ")
            .replace(Regex("\\s+"), " ").trim()
        val n = norm(name)
        val p = norm(path)
        val joined = "$p $n"
        val audioExt = listOf("m4a", "amr", "mp3", "aac",
            "wav", "ogg", "opus", "3gp", "awb", "flac")
            .any { name.lowercase().endsWith(".$it") }
        val audio = mime.lowercase().startsWith("audio/") ||
            audioExt
        val strong = listOf("call recording",
            "call recordings", "callrecord", "call record",
            "phone record", "phonerecord", "voice call",
            "call audio", "recordings call", "recording call",
            "calls recording", "call rec", "rec call",
            "callrecording")
            .any { joined.contains(it) }
        if (strong) return true
        if (!audio) return false
        val segments = p.split(" ").toSet()
        if (segments.any { it in setOf("call", "calls",
                "callrecordings", "phonerecord") }) return true
        if (p.contains("record") || n.contains("record") ||
            n.split(" ").contains("call")) return true
        // Naam sirf phone number jaisa + audio (ColorOS
        // kabhi aise hi save karta hai, path khaali aata hai).
        val digits = name.filter { it.isDigit() }
        if (digits.length >= 10 &&
            name.count { it.isLetter() } <= 3) return true
        return false
    }

    // MP3/WAV Android Shelf mein support hi nahi (rn
    // v4.11): naam extension ya mime, dono se roko —
    // call recording aksar inhi format mein aati hai.
    private fun isMp3Wav(name: String, mime: String): Boolean {
        val n = name.lowercase()
        if (n.endsWith(".mp3") || n.endsWith(".wav"))
            return true
        return mime.lowercase() in setOf("audio/mpeg",
            "audio/mp3", "audio/wav", "audio/x-wav",
            "audio/wave", "audio/vnd.wave")
    }

    // Persisted Shelf uri se naam/path/mime nikaal kar
    // blocked-file check (call recording + MP3/WAV;
    // purani saved list bhi saaf ho).
    private fun uriIsBlockedDropFile(uri: Uri): Boolean {
        var name = ""
        var path = ""
        var mime = ""
        try {
            mime = contentResolver.getType(uri) ?: ""
        } catch (_: Exception) {}
        try {
            contentResolver.query(uri, arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATA),
                null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0) ?: ""
                    path = c.getString(1) ?: ""
                    if (mime.isBlank()) mime = c.getString(2) ?: ""
                    val data = c.getString(3) ?: ""
                    if (data.isNotBlank()) path = "$path $data"
                }
            }
        } catch (_: Exception) {}
        if (name.isBlank())
            name = try {
                Uri.decode(uri.lastPathSegment ?: "")
            } catch (_: Exception) { "" }
        // Document uri ke andar encoded poora path bhi check.
        val raw = try { Uri.decode(uri.toString()) }
            catch (_: Exception) { uri.toString() }
        return isMp3Wav(name, mime) ||
            isCallRecording(name, "$path $raw", mime)
    }

    // Shelf top 4 recent auto (rn v4.05 confirm):
    // phone ki sabse nayi 4 file by default top par,
    // har open par refresh; plus wali files rehti hain.
    private fun autoRecentTop4(): Boolean {
        dropAutoRecentDone = true
        loadDrop()
        val before = dropItems.map { it.uri?.toString() ?: it.text }
        try {
            val uri = MediaStore.Files
                .getContentUri("external")
            val cols = arrayOf(MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DATE_MODIFIED,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.RELATIVE_PATH,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.DATA)
            val fresh = mutableListOf<Uri>()
            contentResolver.query(uri, cols,
                "${MediaStore.Files.FileColumns.SIZE} > 0",
                null,
                "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC")
                ?.use { c ->
                    while (c.moveToNext() && fresh.size < 4) {
                        // v4.11 (rn repeat): call recording
                        // recent mein bilkul nahi — strong
                        // naam/path/mime check (DATA bhi,
                        // RELATIVE_PATH kabhi khaali aata hai).
                        val name = c.getString(3) ?: ""
                        val path = (c.getString(4) ?: "") +
                            " " + (c.getString(6) ?: "")
                        val mime = c.getString(5) ?: ""
                        if (isMp3Wav(name, mime) ||
                            isCallRecording(name, path, mime))
                            continue
                        val id = c.getLong(0)
                        val u = android.content.ContentUris
                            .withAppendedId(uri, id)
                        if (u !in fresh) fresh.add(u)
                    }
                }
            // Duplicate nahi: pehle se ho to upar lao.
            dropItems.removeAll { it.uri in fresh }
            for (u in fresh.reversed())
                dropItems.add(0, DropItem(u, null,
                    System.currentTimeMillis()))
            if (fresh.isNotEmpty()) saveDrop()
        } catch (_: Exception) {}
        return before != dropItems.map {
            it.uri?.toString() ?: it.text }
    }

    private fun loadDrop() {
        if (dropLoaded) return
        dropLoaded = true
        val cutoff = System.currentTimeMillis() -
            7L * 24 * 60 * 60 * 1000
        try {
            val arr = JSONArray(Hub.prefs(this)
                .getString("drop_items", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val at = o.optLong("at", System.currentTimeMillis())
                if (at < cutoff) continue
                val uriText = o.optString("uri")
                val text = o.optString("text")
                val parsed = if (uriText.isNotBlank())
                    Uri.parse(uriText) else null
                // v4.11: pehle se saved call recording /
                // MP3 / WAV bhi Shelf se hate (sirf nayi
                // recent rokna kaafi nahi tha).
                if (parsed != null &&
                    uriIsBlockedDropFile(parsed)) continue
                dropItems.add(DropItem(parsed,
                    if (text.isNotBlank()) text else null, at))
            }
        } catch (_: Exception) {}
        saveDrop()
    }
    private fun saveDrop() {
        val arr = JSONArray()
        dropItems.forEach {
            arr.put(JSONObject()
                .put("uri", it.uri?.toString() ?: "")
                .put("text", it.text ?: "")
                .put("at", it.at))
        }
        Hub.prefs(this).edit()
            .putString("drop_items", arr.toString()).apply()
    }
    private fun addToDrop(uris: List<Uri>) {
        loadDrop()
        var added = 0
        var blocked = 0
        for (u in uris.reversed()) {
            // MP3/WAV (aur call recording) Shelf mein
            // support hi nahi — plus/share/drag, har
            // raaste se roko (rn v4.11).
            if (uriIsBlockedDropFile(u)) {
                blocked++
                continue
            }
            try {
                contentResolver.takePersistableUriPermission(u,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            // Plus file show na hona (rn repeat): nayi
            // file neeche judti thi, list upar scroll
            // hoti thi — dikhti hi nahi thi. Ab nayi
            // file sabse upar; pehle se ho to upar lao.
            val old = dropItems.firstOrNull { it.uri == u }
            if (old != null) dropItems.remove(old)
            dropItems.add(0, DropItem(u, null,
                System.currentTimeMillis()))
            added++
        }
        saveDrop(); paintDrop()
        if (added > 0 && blocked > 0)
            toast("$added file(s) in Shelf · " +
                "MP3/WAV not supported")
        else if (added > 0) toast("$added file(s) in Shelf")
        else if (blocked > 0)
            toast("MP3/WAV files are not supported in Shelf")
    }
    private fun addTextToDrop(text: String) {
        if (text.isBlank()) return
        loadDrop()
        if (dropItems.none { it.text == text }) {
            dropItems.add(0, DropItem(null, text,
                System.currentTimeMillis()))
            saveDrop(); paintDrop()
        }
    }
    private fun dropPicked(): List<DropItem> =
        dropSelected.sorted()
            .mapNotNull { dropItems.getOrNull(it) }
    private fun dropPickedUris(): List<Uri> =
        dropPicked().mapNotNull { it.uri }

    private fun copyDropItem(item: DropItem) {
        try {
            val cm = getSystemService(CLIPBOARD_SERVICE)
                as ClipboardManager
            if (item.text != null) {
                cm.setPrimaryClip(ClipData.newPlainText(
                    "MyDesk Shelf", item.text))
            } else if (item.uri != null) {
                cm.setPrimaryClip(ClipData.newUri(
                    contentResolver, "MyDesk Shelf", item.uri))
            }
            toast("Copied — paste anywhere")
        } catch (e: Exception) {
            toast("Copy failed: ${e.message}")
        }
    }

    private var lastDropTapAt = 0L
    private var lastDropTapItem: DropItem? = null

    // Shelf file double tap preview (rn): photo badi dikhe,
    // text poora dikhe, baaki file apni app mein khule.
    private var dropPreviewDlg: AlertDialog? = null
    private var dropPreviewItem: DropItem? = null
    private fun previewDropItem(item: DropItem) {
        // rn: double click sirf image, PDF, folder open;
        // other file/text open nahi.
        val uri = item.uri ?: return
        val name = try { queryName(uri) } catch (_: Exception) { "" }
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = try { contentResolver.getType(uri) ?: "" }
            catch (_: Exception) { "" }
        val openable = mime.startsWith("image/") ||
            ext in listOf("jpg","jpeg","png","gif","webp","bmp","heic") ||
            mime == "application/pdf" || ext == "pdf" ||
            mime == "vnd.android.document/directory"
        if (!openable) return
        // Double tap preview (rn repeat: work nahi kar raha).
        // Jad: shake se khuli Shelf ki activity finish ho
        // jaati hai (sirf shelf rehti hai), aur preview
        // AlertDialog usi finished activity par banta tha —
        // Android use kholne hi nahi deta tha. Ab preview
        // apni chhoti activity mein khulta hai, wahan
        // double tap / Close se band hota hai.
        try {
            startActivity(Intent(this,
                DropPreviewActivity::class.java).apply {
                putExtra("uri", item.uri?.toString() ?: "")
                putExtra("text", item.text ?: "")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (item.uri != null) clipData =
                    ClipData.newUri(contentResolver,
                        "MyDesk Shelf", item.uri)
            })
        } catch (e: Exception) {
            toast("Preview could not open: ${e.message}")
        }
    }


    // Type symbol/preview (rn v4.06): PDF=PDF badge, image=
    // thumbnail, zip/video/audio/text/folder apna symbol.
    private fun dropIconView(item: DropItem, name: String): View {
        val ext = name.substringAfterLast('.', "")
            .lowercase()
        val mime = try { item.uri?.let {
            contentResolver.getType(it) } } catch (_: Exception) {
            null } ?: ""
        fun badge(text: String, color: String): View =
            label(text, 9f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER
                background = rounded(Color.parseColor(color),
                    8, Color.parseColor(color))
                layoutParams = LinearLayout.LayoutParams(
                    dp(32), dp(26))
            }
        fun sym(text: String): View =
            label(text, 17f, BLUE, true).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    dp(32), dp(26))
            }
        if (item.text != null) return sym("✎")
        if (mime == "vnd.android.document/directory" ||
            ext.isEmpty() && mime.isEmpty()) return sym("📁")
        if (ext == "pdf" || mime == "application/pdf")
            return badge("PDF", "#DC2626")
        if (ext in listOf("jpg", "jpeg", "png", "gif",
                "webp", "bmp", "heic") ||
            mime.startsWith("image/")) {
            try {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = 8 }
                val bmp = contentResolver
                    .openInputStream(item.uri!!)?.use {
                        BitmapFactory.decodeStream(it, null, opts) }
                if (bmp != null) return ImageView(this).apply {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = LinearLayout.LayoutParams(
                        dp(32), dp(26))
                }
            } catch (_: Exception) { }
            return sym("🖼")
        }
        if (ext in listOf("mp4", "mov", "mkv", "webm", "3gp") ||
            mime.startsWith("video/")) return sym("▶")
        if (ext in listOf("mp3", "wav", "ogg", "opus", "m4a",
                "flac") || mime.startsWith("audio/"))
            return sym("♪")
        if (ext in listOf("zip", "rar", "7z", "tar", "gz"))
            return badge("ZIP", "#7C3AED")
        if (ext in listOf("txt", "md", "log", "csv", "rtf"))
            return badge("TXT", "#2563EB")
        if (ext in listOf("doc", "docx")) return badge("DOC", "#1D4ED8")
        if (ext in listOf("xls", "xlsx")) return badge("XLS", "#16A34A")
        if (ext in listOf("ppt", "pptx")) return badge("PPT", "#EA580C")
        if (ext == "apk") return badge("APK", "#059669")
        return sym("▤")
    }

    private fun paintDrop(preserveScroll: Boolean = false) {
        val list = dropList ?: return
        // rn: neeche toolbar sirf selected file ke liye.
        dropBar?.visibility = if (dropSelected.isNotEmpty())
            View.VISIBLE else View.GONE
        // rn: ek select par upar Shelf ki jagah Select All.
        dropTitle?.text = if (dropSelected.isNotEmpty())
            "Select All" else "Shelf"
        val savedScroll = if (preserveScroll)
            (list.parent as? ScrollView)?.scrollY ?: 0 else 0
        list.removeAllViews()
        dropItems.forEachIndexed { i, item ->
            val isText = item.text != null
            val name = if (isText) item.text!!.replace("\n", " ")
                else try { queryName(item.uri!!) }
                catch (_: Exception) {
                    item.uri?.lastPathSegment ?: "file" }
            val size = if (isText) 0L
                else try { querySize(item.uri!!) }
                catch (_: Exception) { 0L }
            val sizeText = when {
                size >= 1024 * 1024 ->
                    String.format(java.util.Locale.US,
                        "%.1f MB", size / 1048576.0)
                size > 0 -> "${size / 1024} KB"
                else -> ""
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(1), dp(4), dp(1))
                background = rounded(
                    if (i in dropSelected)
                        Color.parseColor("#1D4ED8") else CARD2,
                    14, AppTheme.stroke(this@MainActivity))
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .apply { bottomMargin = dp(3) }
                isClickable = true
                // Long-press karke file shelf se bahar
                // drag karo — dusri app mein drop (rn).
                setOnLongClickListener { v ->
                    // Long press pehli file select (rn v4.06),
                    // phir ek tap se baaki select/deselect.
                    // Select mode mein long press = drag-out.
                    if (!dropSelectMode) {
                        dropSelectMode = true
                        dropSelected.add(i); paintDrop()
                        toast("Selected — tap more files")
                        return@setOnLongClickListener true
                    }
                    try {
                        val clip = if (item.text != null)
                            ClipData.newPlainText(
                                "MyDesk Shelf", item.text)
                        else ClipData.newUri(contentResolver,
                            "MyDesk Shelf", item.uri)
                        v.startDragAndDrop(clip,
                            View.DragShadowBuilder(v), null,
                            View.DRAG_FLAG_GLOBAL or
                                View.DRAG_FLAG_GLOBAL_URI_READ)
                        true
                    } catch (_: Exception) { false }
                }
                setOnClickListener {
                    // rn: one click file select/deselect;
                    // double click image/PDF/folder open.
                    val now = System.currentTimeMillis()
                    if (now - lastDropTapAt < 650 &&
                        lastDropTapItem === item) {
                        lastDropTapAt = 0L
                        previewDropItem(item)
                    } else {
                        lastDropTapAt = now
                        lastDropTapItem = item
                        dropSelectMode = true
                        if (i in dropSelected)
                            dropSelected.remove(i)
                        else dropSelected.add(i)
                        if (dropSelected.isEmpty())
                            dropSelectMode = false
                        paintDrop(preserveScroll = true)
                    }
                }
                // File left/right slide = remove (rn dobara:
                // proper nahi tha). Jad: 90dp threshold bahut
                // zyada tha aur ScrollView beech mein touch
                // kheench leta tha. Ab thoda (48dp) slide hi
                // remove karega, horizontal hote hi parent
                // ko rok do, vertical par scroll chalne do.
                var downX = 0f; var downY = 0f
                var sliding = false
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            downX = e.rawX; downY = e.rawY
                            sliding = false; false
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val dx = e.rawX - downX
                            val dy = e.rawY - downY
                            if (!sliding &&
                                kotlin.math.abs(dx) > dp(12) &&
                                kotlin.math.abs(dx) >
                                    kotlin.math.abs(dy) * 1.4f) {
                                sliding = true
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            if (sliding) {
                                v.translationX = dx
                                v.alpha = (1f -
                                    kotlin.math.abs(dx) /
                                        dp(160).toFloat())
                                    .coerceIn(0.25f, 1f)
                                true
                            } else false
                        }
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL -> {
                            val dx = e.rawX - downX
                            val wasSliding = sliding
                            sliding = false
                            v.parent?.requestDisallowInterceptTouchEvent(false)
                            if (wasSliding &&
                                kotlin.math.abs(dx) > dp(48) &&
                                e.actionMasked ==
                                    android.view.MotionEvent.ACTION_UP &&
                                i < dropItems.size &&
                                dropItems[i] === item) {
                                v.animate()
                                    .translationX(
                                        if (dx > 0) dp(420).toFloat()
                                        else -dp(420).toFloat())
                                    .alpha(0f).setDuration(140)
                                    .withEndAction {
                                        dropItems.remove(item)
                                        dropSelected.clear(); dropSelectMode = false
                                        saveDrop(); paintDrop()
                                    }.start()
                                true
                            } else {
                                v.animate().translationX(0f)
                                    .alpha(1f)
                                    .setDuration(120).start()
                                wasSliding
                            }
                        }
                        else -> false
                    }
                }
            }
            row.addView(dropIconView(item, name))
            row.addView(label(name, 13f, INK).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils
                    .TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    .apply { leftMargin = dp(10) }
            })
            if (sizeText.isNotEmpty())
                row.addView(label(sizeText, 10.5f, MUTED))
            // Android copy symbol chhota (rn v4.06 exact;
            // Mac par bada copy confirmed, waisa hi rahega),
            // row patli, naam ko zyada jagah.
            row.addView(btn("⧉") { copyDropItem(item) }.apply {
                textSize = 18f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(32))
                    .apply { leftMargin = dp(6) }
            })
            dropDragListener?.let { row.setOnDragListener(it) }
            list.addView(row)
        }
        // Shelf par helper text nahi (rn); sirf bhejne ka
        // progress/success/failure dikhta hai, aur woh
        // live-refresh paint se mite nahi.
        dropStatus?.text = dropStatusText
        dropStatus?.visibility =
            if (dropStatusText.isBlank()) View.GONE
            else View.VISIBLE
        paintShelfSendButtons()
        // Nayi file add par show na hona (rn repeat): list
        // rebuild ke baad layout pakka karo aur upar le
        // jao, warna rows fold ke neeche atki rehti thi.
        list.requestLayout()
        (list.parent as? ScrollView)?.post {
            (list.parent as? ScrollView)?.scrollTo(0, savedScroll)
            list.requestLayout()
        }
    }

    /** Bhejne ka status Shelf ke andar hi (rn). */
    private fun shelfStatus(msg: String) {
        dropStatusText = msg
        dropStatus?.text = msg
        dropStatus?.visibility =
            if (msg.isBlank()) View.GONE else View.VISIBLE
    }

    /**
     * Send button sirf connected device ka dikhe (rn):
     * jo connected nahi uska button poori tarah hide,
     * grey/red nahi. Dono disconnected hon to koi send
     * button nahi; Shelf baaki waise hi chalta hai.
     * Selection na ho tab bhi row hide (toolbar jaisa).
     */
    private fun paintShelfSendButtons() {
        val mac = AppState.connected
        val pc = AppState.pcConnected
        dropSendMacBtn?.visibility =
            if (mac) View.VISIBLE else View.GONE
        dropSendPcBtn?.visibility =
            if (pc) View.VISIBLE else View.GONE
        dropSendRow?.visibility =
            if (dropSelected.isNotEmpty() && (mac || pc))
                View.VISIBLE else View.GONE
        val enabled = !dropSending
        dropSendMacBtn?.isEnabled = enabled
        dropSendPcBtn?.isEnabled = enabled
        dropSendMacBtn?.alpha = if (enabled) 1f else 0.5f
        dropSendPcBtn?.alpha = if (enabled) 1f else 0.5f
    }

    // rn: Android Shelf live refresh every 3 seconds —
    // latest files top par, sirf Shelf khula ho tab.
    private fun startDropLiveRefresh() {
        stopDropLiveRefresh()
        val r = object : Runnable {
            override fun run() {
                if (!isDropOverlayShowing() &&
                        dropDlg?.isShowing != true) {
                    dropLiveRefresh = null; return
                }
                // Refresh backend mein, front visible nahi
                // (rn): change ho tabhi bina flicker/scroll
                // jump ke paint, warna front bilkul same.
                if (!dropSelectMode) thread {
                    val changed = autoRecentTop4()
                    if (changed) runOnUiThread {
                        if (isDropOverlayShowing() ||
                                dropDlg?.isShowing == true)
                            paintDrop(preserveScroll = true)
                    }
                }
                handler.postDelayed(this, 3000)
            }
        }
        dropLiveRefresh = r
        handler.postDelayed(r, 3000)
    }
    private fun stopDropLiveRefresh() {
        dropLiveRefresh?.let { handler.removeCallbacks(it) }
        dropLiveRefresh = null
    }
    private fun showDrop() {
        // Shelf off (Settings): shake/share/edge kahin se
        // bhi nahi khulegi. Shake wali alag task ho to
        // khaali translucent screen par atke bina band.
        if (!AppState.shelfEnabled(this)) {
            toast("Shelf is off. Turn it on in Settings.")
            if (dropOnly) {
                finishAndRemoveTask()
                overridePendingTransition(0, 0)
            }
            return
        }
        // Clipboard copy Shelf sync (rn v4.06): Android
        // background mein clipboard padhne nahi deta, isliye
        // Shelf khulte hi current clipboard pakdo — copy
        // karke Shelf khola to text top par dikhega.
        captureClipboardToHistory()
        if (!dropSending) dropStatusText = ""
        loadDrop()
        autoRecentTop4()
        startDropLiveRefresh()
        if (isDropOverlayShowing()) { paintDrop(); return }
        if (dropDlg?.isShowing == true) { paintDrop(); return }
        val overlayOk = Settings.canDrawOverlays(this)
        // Shake par full screen nahi — Mac jaisi mini
        // floating shelf (rn 25 Dec): chhoti card,
        // header pakad kar ghumao, file drag-drop karo.
        val dlg = Dialog(this,
            android.R.style.Theme_Translucent_NoTitleBar)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // Photo jaisa floating rounded black window
            // (rn): top three dots nahi, close/pencil nahi.
            background = rounded(Color.BLACK, 28,
                Color.parseColor("#2A2A2A"))
            setPadding(dp(12), dp(8), dp(12), dp(4))
            elevation = dp(12).toFloat()
        }
        // File/text drag karke shelf mein drop (rn).
        val dropDrag = View.OnDragListener { v, e ->
            when (e.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENTERED -> {
                    v.alpha = 0.82f; true }
                DragEvent.ACTION_DRAG_EXITED,
                DragEvent.ACTION_DRAG_ENDED -> {
                    v.alpha = 1f; true }
                DragEvent.ACTION_DROP -> {
                    v.alpha = 1f
                    // Text drag-drop save nahi hua (rn v4.05):
                    // doosri app ka text aksar htmlText /
                    // coerceToText mein aata hai, sirf
                    // it.text dekhne se khaali reh jaata tha.
                    try { requestDragAndDropPermissions(e) }
                    catch (_: Exception) {}
                    val clip = e.clipData
                    val uris = mutableListOf<Uri>()
                    var text = ""
                    if (clip != null) {
                        for (i in 0 until clip.itemCount) {
                            val it = clip.getItemAt(i)
                            val u = it.uri
                            if (u != null &&
                                (u.scheme == "http" ||
                                 u.scheme == "https")) {
                                if (text.isBlank())
                                    text = u.toString()
                            } else if (u != null) uris.add(u)
                            if (text.isBlank()) {
                                val raw = it.htmlText
                                    ?.replace(
                                        Regex("<[^>]+>"), " ")
                                    ?: it.text?.toString()
                                    ?: try {
                                        it.coerceToText(
                                            this@MainActivity)
                                            ?.toString()
                                    } catch (_: Exception) {
                                        null }
                                if (!raw.isNullOrBlank())
                                    text = raw.trim()
                            }
                        }
                    }
                    if (uris.isNotEmpty()) addToDrop(uris)
                    else if (text.isNotBlank()) {
                        addTextToDrop(text)
                        toast("Text saved in Shelf")
                    }
                    // Kaam complete: Shelf apne aap gayab (rn).
                    if (uris.isNotEmpty() || text.isNotBlank())
                        handler.postDelayed(
                            { closeDropShelf() }, 900)
                    true
                }
                else -> true
            }
        }
        dropDragListener = dropDrag
        root.setOnDragListener(dropDrag)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dropTitle = label("Shelf", 17f, INK, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener {
                if (dropSelected.isNotEmpty()) {
                    dropSelected.clear()
                    dropSelected.addAll(dropItems.indices)
                    dropSelectMode = true
                    paintDrop(preserveScroll = true)
                }
            }
        }
        head.addView(dropTitle)
        // v4.07 (rn): pencil icon removed; clipboard text still saves to Shelf.
        val dropPlus = btn("+") {
            // Plus = seedha file picker (rn): Gallery/Files/
            // Paste teen option nahi, koi option nahi.
            // Overlay shelf activity ke bina bhi rehti hai,
            // isliye picker apni chhoti activity se khule.
            if (overlayOk) {
                startActivity(Intent(this@MainActivity,
                    DropPickerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return@btn
            }
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }, 66)
        }.apply {
            // Plus icon WhatsApp jaisa (rn Change 17):
            // hara gola, beech me safed bold plus.
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            gravity = Gravity.CENTER
            background = rounded(
                Color.parseColor("#25D366"), 20)
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 0)
        }
        // Plus bottom-right corner mein (rn v1.0.10,
        // teeno device ek jaise): sabse neeche wali
        // row mein dahine kone par, resize handle ke
        // bagal. Neeche jodte hain (resizeStrip ke
        // saath FrameLayout mein).
        // v4.07 (rn): top close/pencil/three dots nahi.
        // Shelf kahin bhi move + resize (rn 25 Dec): header
        // ya khaali jagah pakad kar screen par kahin bhi
        // ghaseeto; neeche-dahine kone ke handle se chhota-
        // bada karo. Jagah aur size yaad rehte hain.
        val dropPrefs = Hub.prefs(this)
        fun saveDropWindow() {
            val lp = (root.layoutParams as?
                WindowManager.LayoutParams)
                ?: dlg.window?.attributes ?: return
            dropPrefs.edit()
                .putInt("drop_x", lp.x).putInt("drop_y", lp.y)
                .putInt("drop_w", lp.width)
                .apply()
        }
        var headDownX = 0f; var headDownY = 0f
        var winStartX = 0; var winStartY = 0
        val moveTouch = View.OnTouchListener { _, e ->
            val lp = (root.layoutParams as?
                WindowManager.LayoutParams)
                ?: dlg.window?.attributes
                ?: return@OnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    headDownX = e.rawX; headDownY = e.rawY
                    winStartX = lp.x; winStartY = lp.y; true }
                MotionEvent.ACTION_MOVE -> {
                    val dm = resources.displayMetrics
                    lp.x = (winStartX +
                        (e.rawX - headDownX).toInt())
                        .coerceIn(0, maxOf(0,
                            dm.widthPixels - dp(120)))
                    lp.y = (winStartY +
                        (e.rawY - headDownY).toInt())
                        .coerceIn(0, maxOf(0,
                            dm.heightPixels - dp(120)))
                    if (overlayOk && root.parent != null)
                        try { (getSystemService(WINDOW_SERVICE)
                            as WindowManager)
                            .updateViewLayout(root, lp) }
                        catch (_: Exception) {}
                    else dlg.window?.attributes = lp
                    true }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    saveDropWindow(); true }
                else -> false
            }
        }
        head.setOnTouchListener(moveTouch)
        root.setOnTouchListener(moveTouch)
        root.addView(head)
        val scroll = ScrollView(this).apply {
            // Scroll bar show na ho (rn); zyada file par
            // upar-neeche scroll phir bhi chalega.
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            // Har open par sabse chhoti window (rn):
            // list minimum height se shuru, baad mein
            // resize handle se bada kar sakte hain.
            layoutParams = LinearLayout.LayoutParams(
                -1, dp(180))
                .apply { topMargin = dp(6) }
            setOnDragListener(dropDrag)
        }
        dropList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(dropList)
        root.addView(scroll)
        dropStatus = label("", 13f, MUTED).apply {
            setPadding(0, 0, 0, 0)
            visibility = View.GONE
        }
        root.addView(dropStatus)
        // Send to Mac / Send to PC (rn): selected file ek
        // tap mein usi device ko, extra menu nahi. Sirf
        // connected device ka button dikhta hai (paint
        // ShelfSendButtons); disconnected ka hide.
        val sendRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(-1, -2)
                .apply { topMargin = dp(6) }
        }
        dropSendRow = sendRow
        dropSendMacBtn = btn("Send to Mac", primary = true) {
            sendShelfToMac()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { rightMargin = dp(4) }
        }
        dropSendPcBtn = btn("Send to PC", primary = true) {
            sendShelfToPc()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                .apply { leftMargin = dp(4) }
        }
        sendRow.addView(dropSendMacBtn)
        sendRow.addView(dropSendPcBtn)
        root.addView(sendRow)
        // Symbol neeche bottom se sate hue (rn).
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = if (dropSelected.isNotEmpty())
                View.VISIBLE else View.GONE
        }
        dropBar = bar
        fun sym(text: String, bg: Int?, click: () -> Unit) =
            btn(text, click = click).apply {
                // Chhote symbol, peeche background nahi (rn):
                // bas symbol, rang brand wala.
                textSize = 17f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 0)
                background = null
                if (bg != null) setTextColor(bg)
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                    .apply { leftMargin = dp(4); rightMargin = dp(4) }
            }
        // Clear rn photo: file outline andar dustbin,
        // background nahi, 3D glow.
        bar.addView(ImageButton(this).apply {
            setImageResource(R.drawable.clear_file)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = null
            contentDescription = "Clear files"
            layoutParams = LinearLayout.LayoutParams(
                dp(42), dp(42)).apply {
                leftMargin = dp(4); rightMargin = dp(4) }
            setOnClickListener { dropItems.clear(); dropSelected.clear(); dropSelectMode = false; saveDrop(); paintDrop() }
        })
        // One click Drive upload (rn): download kiya
        // hua Drive 3D icon, ▲ wala nishan band.
        bar.addView(ImageButton(this).apply {
            setImageResource(R.drawable.drive_3d)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(9), dp(9), dp(9), dp(9))
            background = null
            contentDescription = "Upload to Google Drive"
            layoutParams = LinearLayout.LayoutParams(
                dp(42), dp(42)).apply {
                leftMargin = dp(4); rightMargin = dp(4) }
            setOnClickListener {
                dropShare(
                    listOf("com.google.android.apps.docs"),
                    "Google Drive")
            }
        })
        // Shelf chhota karne par neeche ke saare symbol
        // auto chhote hokar poore show hon (rn): har
        // symbol ko barabar hissa (weight) milta hai aur
        // size window width ke hisaab se ghata-badhta hai,
        // koi symbol kinare se katkar hide nahi hoga.
        fun fitDropBar(winW: Int) {
            val inner = (winW - dp(20)).coerceAtLeast(dp(168))
            val size = (inner / maxOf(1, bar.childCount))
                .coerceIn(dp(28), dp(50))
            val padFrac = listOf(0.12f, 0.21f)
            for (i in 0 until bar.childCount) {
                val child = bar.getChildAt(i)
                child.layoutParams = LinearLayout.LayoutParams(
                    0, size, 1f).apply {
                    leftMargin = dp(2); rightMargin = dp(2) }
                val pad = (size * padFrac.getOrElse(i) { 0.12f })
                    .toInt()
                child.setPadding(pad, pad, pad, pad)
                if (child is Button) child.textSize =
                    (size / resources.displayMetrics.density *
                        0.42f).coerceIn(11f, 20f)
            }
            bar.requestLayout()
        }
        // Har open par minimum width (rn).
        fitDropBar(dp(200))
        root.addView(bar)
        // Bottom-centre handle (rn photo jaisa): drag se
        // size kam/zyada, tez upar swipe se Shelf close.
        // Top three dots / close / pencil nahi.
        val resizeHandle = View(this).apply {
            background = rounded(Color.parseColor("#8A8A8A"), 3)
            contentDescription = "Resize Shelf; swipe up to close"
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(5))
        }
        var rsDownX = 0f; var rsDownY = 0f; var rsDownAt = 0L
        var rsStartW = 0; var rsStartH = 0; var rsClosed = false
        var rsStartTotalH = 0; var rsCenterX = 0f; var rsCenterY = 0f
        var rsLastW = 0; var rsLastH = 0
        val resizeTouch = View.OnTouchListener { _, e ->
            val lp = (root.layoutParams as?
                WindowManager.LayoutParams)
                ?: dlg.window?.attributes
                ?: return@OnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    rsDownX = e.rawX; rsDownY = e.rawY
                    rsDownAt = System.currentTimeMillis()
                    rsClosed = false
                    rsStartW = if (lp.width > 0) lp.width else root.width
                    rsStartH = (scroll.layoutParams as
                        LinearLayout.LayoutParams).height
                    rsStartTotalH = if (root.height > 0) root.height
                        else rsStartH + dp(150)
                    rsCenterX = lp.x + rsStartW / 2f
                    rsCenterY = lp.y + rsStartTotalH / 2f
                    rsLastW = rsStartW; rsLastH = rsStartH
                    true }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - rsDownY
                    val elapsed = System.currentTimeMillis() - rsDownAt
                    // Tez upar swipe = close. Dheere upar
                    // drag = size kam (resize), close nahi.
                    if (!rsClosed && dy < -dp(90) && elapsed < 450) {
                        rsClosed = true
                        closeDropShelf()
                        return@OnTouchListener true
                    }
                    val dm = resources.displayMetrics
                    // v4.10 (rn): chaaro corners link,
                    // center anchored symmetric resize.
                    // Sirf right side nahi badhega: left+
                    // right dono, top+bottom dono ek saath
                    // proportional badhenge/kam honge.
                    // Bottom handle finger ke saath rahe,
                    // isliye total height delta = 2*dy.
                    // Minimum open retain; screen cap.
                    val maxDropW = (dm.widthPixels - dp(16))
                        .coerceAtLeast(dp(200))
                    val maxTotalH = (dm.heightPixels - dp(16))
                        .coerceAtLeast(rsStartTotalH)
                    val otherH = (rsStartTotalH - rsStartH)
                        .coerceAtLeast(dp(90))
                    // Bottom-right corner se resize
                    // (rn v1.0.10): dahine ghaseetna
                    // (dx) bhi size badhata hai, sirf
                    // neeche (dy) nahi.
                    val dx = e.rawX - rsDownX
                    var scale = (rsStartTotalH + 2f * dy +
                        dx) /
                        rsStartTotalH.coerceAtLeast(1)
                    val minScale = maxOf(dp(200).toFloat() /
                        rsStartW.coerceAtLeast(1),
                        dp(180).toFloat() /
                        rsStartH.coerceAtLeast(1))
                    val maxScale = minOf(maxDropW.toFloat() /
                        rsStartW.coerceAtLeast(1),
                        maxTotalH.toFloat() /
                        rsStartTotalH.coerceAtLeast(1),
                        (dp(640) + otherH).toFloat() /
                        rsStartTotalH.coerceAtLeast(1))
                    scale = scale.coerceIn(minScale,
                        maxOf(minScale, maxScale))
                    val newW = (rsStartW * scale).toInt()
                        .coerceIn(dp(200), maxDropW)
                    val lh = (rsStartH * scale).toInt()
                        .coerceIn(dp(180), dp(640))
                    val newTotalH = lh + otherH
                    // Smooth: 1px se kam badlav par layout
                    // dobara nahi; bar fit drag ke dauraan
                    // freeze, warna handle finger se bhaagta.
                    if (kotlin.math.abs(newW - rsLastW) < 1 &&
                        kotlin.math.abs(lh - rsLastH) < 1)
                        return@OnTouchListener true
                    rsLastW = newW; rsLastH = lh
                    lp.width = newW
                    lp.x = (rsCenterX - newW / 2f).toInt()
                        .coerceIn(dp(8), maxOf(dp(8),
                            dm.widthPixels - newW - dp(8)))
                    lp.y = (rsCenterY - newTotalH / 2f).toInt()
                        .coerceIn(dp(8), maxOf(dp(8),
                            dm.heightPixels - newTotalH - dp(8)))
                    scroll.layoutParams =
                        (scroll.layoutParams as
                            LinearLayout.LayoutParams).apply { height = lh }
                    if (overlayOk && root.parent != null)
                        try { (getSystemService(WINDOW_SERVICE)
                            as WindowManager).updateViewLayout(root, lp) }
                        catch (_: Exception) {}
                    else dlg.window?.attributes = lp
                    true }
                MotionEvent.ACTION_UP -> {
                    val dy = e.rawY - rsDownY
                    val elapsed = System.currentTimeMillis() - rsDownAt
                    if (!rsClosed && dy < -dp(70) && elapsed < 400) {
                        closeDropShelf(); true
                    } else {
                        fitDropBar(lp.width)
                        Hub.prefs(this@MainActivity).edit()
                            .putInt("drop_w", lp.width)
                            .putInt("drop_list_h",
                                (scroll.layoutParams as
                                    LinearLayout.LayoutParams).height)
                            .putInt("drop_x", lp.x)
                            .putInt("drop_y", lp.y)
                            .apply()
                        true
                    } }
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
        val resizeStrip = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(44))
            contentDescription = "Resize Shelf; swipe up to close"
        }
        resizeHandle.setOnTouchListener(resizeTouch)
        resizeStrip.setOnTouchListener(resizeTouch)
        resizeStrip.addView(resizeHandle,
            FrameLayout.LayoutParams(dp(72), dp(5),
                Gravity.CENTER))
        // Plus: bottom-right corner (rn v1.0.10).
        resizeStrip.addView(dropPlus,
            FrameLayout.LayoutParams(dp(40), dp(40),
                Gravity.BOTTOM or Gravity.END))
        root.addView(resizeStrip)
        if (overlayOk) {
            // Asli overlay: WindowManager.addView, Dialog
            // nahi. Dialog activity se bandha tha — home/
            // doosri app par shelf gayab ho jaati thi (rn
            // repeat). Ab activity finish ho jaye tab bhi
            // shelf home/doosri app/financial app par rehti
            // hai (sirf shelf, app read/write nahi).
            val dm = resources.displayMetrics
            // Har open par sabse chhoti width (rn);
            // resize ke baad bhi agla open minimum se.
            val dropW = dp(200).coerceAtMost(
                dm.widthPixels - dp(16))
            val lp = WindowManager.LayoutParams(
                dropW,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams
                    .TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                android.graphics.PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.LEFT
            val sx = Hub.prefs(this).getInt("drop_x", -1)
            val sy = Hub.prefs(this).getInt("drop_y", -1)
            lp.x = if (sx >= 0) sx.coerceIn(0,
                    maxOf(0, dm.widthPixels - dp(120)))
                else maxOf(0, (dm.widthPixels - dropW) / 2)
            lp.y = if (sy >= 0) sy.coerceIn(0,
                    maxOf(0, dm.heightPixels - dp(120)))
                else maxOf(0, dm.heightPixels - dp(430))
            try {
                (getSystemService(WINDOW_SERVICE)
                    as WindowManager).addView(root, lp)
                dropOverlayView = root
                dropOverlayOwner = this
                Hub.prefs(this).edit()
                    .putBoolean("drop_open", true).apply()
                paintDrop()
                // Shake se khula tha to activity turant band:
                // peeche wali app/home wapas, sirf shelf upar.
                // Task hi hata do — app open nahi rehna (rn).
                if (dropOnly) { finishAndRemoveTask()
                    overridePendingTransition(0, 0) }
                return
            } catch (e: Exception) {
                toast("Shelf overlay could not open: " +
                    (e.message ?: "allow Display over other apps"))
            }
        }
        dlg.setContentView(root)
        // Shelf har app/home par (rn): overlay permission ho to
        // dialog window TYPE_APPLICATION_OVERLAY bane, taaki
        // doosri app ya home screen par bhi shelf dikhe aur
        // kaam kare. Financial app mein bhi sirf shelf hai —
        // app ko read/write nahi karta. Permission na ho to
        // seedha usi Settings par bhejo, warna Shelf sirf
        // MyDesk ke andar hi dikhega.
        if (!overlayOk) {
            toast("Allow Display over other apps so Shelf " +
                "shows on every app and the home screen")
            openOverlaySettings()
        }
        dlg.window?.apply {
            if (overlayOk) {
                setType(android.view.WindowManager.LayoutParams
                    .TYPE_APPLICATION_OVERLAY)
                addFlags(android.view.WindowManager.LayoutParams
                    .FLAG_NOT_TOUCH_MODAL)
            }
            setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(
                    Color.TRANSPARENT))
            val dm = resources.displayMetrics
            val dropW = dp(200).coerceAtMost(
                dm.widthPixels - dp(16))
            setLayout(dropW,
                android.view.WindowManager.LayoutParams
                    .WRAP_CONTENT)
            setGravity(Gravity.TOP or Gravity.LEFT)
            attributes = attributes.apply {
                val sx = Hub.prefs(this@MainActivity)
                    .getInt("drop_x", -1)
                val sy = Hub.prefs(this@MainActivity)
                    .getInt("drop_y", -1)
                x = if (sx >= 0) sx.coerceIn(0,
                        maxOf(0, dm.widthPixels - dp(120)))
                    else maxOf(0,
                        (dm.widthPixels - dropW) / 2)
                y = if (sy >= 0) sy.coerceIn(0,
                        maxOf(0, dm.heightPixels - dp(120)))
                    else maxOf(0, dm.heightPixels - dp(430))
                dimAmount = if (overlayOk) 0f else 0.18f }
            if (!overlayOk) addFlags(android.view.WindowManager
                .LayoutParams.FLAG_DIM_BEHIND)
        }
        dlg.setOnDismissListener {
            stopDropLiveRefresh()
            if (dropDlg === dlg) dropDlg = null
            dropList = null; dropStatus = null
            Hub.prefs(this@MainActivity).edit()
                .putBoolean("drop_open", false).apply()
        }
        dropDlg = dlg
        Hub.prefs(this).edit().putBoolean("drop_open", true)
            .apply()
        dlg.show()
        paintDrop()
    }

    // Action ke baad Shelf auto close (rn): Share/
    // WhatsApp/Telegram/Drive/Mac click par shelf band.
    private fun closeDropShelf() {
        if (!closeDropOverlay(this)) dropDlg?.dismiss()
    }

    private fun dropShare(packages: List<String>?, labelText: String) {
        // rn: Share/Drive/WhatsApp/Telegram selected only.
        val picked = dropPicked()
        if (picked.isEmpty()) {
            toast("Tap items to select them first"); return
        }
        // WhatsApp unsupported error fix (rn): folder/
        // unknown type seedha jaane par mana hota tha.
        // Unknown/folder ko zip karke bhejo, sahi mime do.
        var uris = picked.mapNotNull { it.uri }
            .map { prepareShareUri(it) }
        var texts = picked.mapNotNull { it.text }
        // WhatsApp phir bhi unsupported (rn v4.06 audit):
        // multiple file, text+file, heic/webp/mov ya mime
        // mismatch par WhatsApp mana karta hai. Aisi haalat
        // mein sab ek zip mein, EXTRA_TEXT nahi.
        if (labelText == "WhatsApp" &&
            (uris.size != 1 || texts.isNotEmpty())) {
            val z = zipDropPicked(picked)
            if (z != null) { uris = listOf(z); texts = emptyList() }
        }
        val intent = Intent(
            if (uris.size <= 1) Intent.ACTION_SEND
            else Intent.ACTION_SEND_MULTIPLE).apply {
            type = when {
                uris.isEmpty() -> "text/plain"
                uris.size == 1 ->
                    contentResolver.getType(uris[0])
                        ?: "application/zip"
                else -> {
                    val types = uris.mapNotNull {
                        contentResolver.getType(it) }.toSet()
                    if (types.size == 1) types.first()
                    else "*/*"
                }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (texts.isNotEmpty()) putExtra(Intent.EXTRA_TEXT,
                texts.joinToString("\n"))
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0])
            else if (uris.size > 1)
                putParcelableArrayListExtra(Intent.EXTRA_STREAM,
                    ArrayList(uris))
            if (uris.isNotEmpty()) {
                clipData = ClipData.newUri(contentResolver,
                    "MyDesk Shelf", uris[0]).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
            }
        }
        if (packages == null) {
            startActivity(Intent.createChooser(intent,
                "Share ${picked.size} item(s)")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            closeDropShelf()
            return
        }
        for (pkg in packages) {
            try {
                startActivity(Intent(intent).setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                closeDropShelf()
                return
            } catch (_: Exception) {}
        }
        // App na ho to raw error nahi — share sheet kholo.
        try {
            startActivity(Intent.createChooser(intent,
                "Share ${picked.size} item(s)")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            closeDropShelf()
        } catch (_: Exception) {
            toast("$labelText is not installed on this phone")
        }
    }

    private fun zipDropPicked(picked: List<DropItem>): Uri? {
        return try {
            val dir = java.io.File(cacheDir, "drop-share")
                .apply { mkdirs() }
            val zipFile = java.io.File(dir,
                "MyDesk-Shelf-${System.currentTimeMillis()}.zip")
            java.util.zip.ZipOutputStream(
                java.io.FileOutputStream(zipFile)).use { z ->
                var textN = 0
                for (item in picked) {
                    if (item.text != null) {
                        z.putNextEntry(java.util.zip.ZipEntry(
                            "text-${++textN}.txt"))
                        z.write(item.text.toByteArray(
                            Charsets.UTF_8))
                        z.closeEntry()
                    } else if (item.uri != null) {
                        val name = queryName(item.uri)
                            .replace("/", "_")
                            .ifBlank { "file" }
                        z.putNextEntry(
                            java.util.zip.ZipEntry(name))
                        contentResolver
                            .openInputStream(item.uri)
                            ?.use { it.copyTo(z) }
                        z.closeEntry()
                    }
                }
            }
            FileProvider.getUriForFile(this,
                "$packageName.fileprovider", zipFile)
        } catch (_: Exception) { null }
    }

    private fun prepareShareUri(uri: Uri): Uri {
        return try {
            val mime = contentResolver.getType(uri)
            val name = queryName(uri)
            val ext = name.substringAfterLast('.', "")
                .lowercase()
            val okExt = setOf("jpg", "jpeg", "png", "gif",
                "mp4", "mp3", "pdf", "txt", "doc", "docx",
                "xls", "xlsx", "ppt", "pptx", "zip")
            if (mime != null && ext in okExt &&
                mime != "application/octet-stream" &&
                !mime.contains("directory")) return uri
            val dir = java.io.File(cacheDir, "drop-share")
                .apply { mkdirs() }
            val safe = name.ifBlank { "MyDesk-file" }
            val zipFile = java.io.File(dir, "$safe.zip")
            java.util.zip.ZipOutputStream(
                java.io.FileOutputStream(zipFile)).use { z ->
                z.putNextEntry(
                    java.util.zip.ZipEntry(safe))
                contentResolver.openInputStream(uri)
                    ?.use { it.copyTo(z) }
                z.closeEntry()
            }
            FileProvider.getUriForFile(this,
                "$packageName.fileprovider", zipFile)
        } catch (_: Exception) { uri }
    }

    private fun sendShelfToMac() {
        // rn: Send to Mac selected only, ek tap, Shelf
        // khula rahe taaki progress/success/failure yahin
        // dikhe. Button sirf connected par dikhta hai;
        // phir bhi tap ke pal dobara jaancho — disconnected
        // ho to file kahin nahi jayegi.
        if (dropSending) return
        if (!AppState.connected) {
            shelfStatus("Mac is not connected. " +
                "Connect to your Mac first, then send again.")
            paintShelfSendButtons(); return
        }
        val macIp = Hub.ip(this).trim()
        val pcIp = Hub.pcIp(this).trim()
        if (macIp.isBlank() || (pcIp.isNotBlank() &&
                macIp.equals(pcIp, ignoreCase = true))) {
            // Slot contamination guard: Mac aur PC ka
            // address ek ho gaya ho to galat device ko
            // file jaane ke badle saaf mana karo.
            shelfStatus("Mac connection looks mixed up " +
                "with the PC. Reconnect to your Mac, " +
                "then send again.")
            return
        }
        val uris = dropPickedUris()
        if (uris.isEmpty()) {
            shelfStatus("Tap files to select them first")
            return
        }
        dropSending = true; paintShelfSendButtons()
        sendUrisToMac(uris) {
            dropSending = false; paintShelfSendButtons()
        }
    }

    private fun sendShelfToPc() {
        // rn: Send to PC selected only, ek tap. Sirf PC
        // slot (Hub.saveToPcFile pc_ip/pc_pin/pc_port hi
        // use karta hai) — Mac ko kabhi nahi jayegi.
        if (dropSending) return
        if (!AppState.pcConnected) {
            shelfStatus("PC is not connected. " +
                "Connect to your PC first, then send again.")
            paintShelfSendButtons(); return
        }
        val pcIp = Hub.pcIp(this).trim()
        val macIp = Hub.ip(this).trim()
        if (pcIp.isBlank() || (macIp.isNotBlank() &&
                pcIp.equals(macIp, ignoreCase = true))) {
            shelfStatus("PC connection looks mixed up " +
                "with the Mac. Reconnect to your PC, " +
                "then send again.")
            return
        }
        val uris = dropPickedUris()
        if (uris.isEmpty()) {
            shelfStatus("Tap files to select them first")
            return
        }
        dropSending = true; paintShelfSendButtons()
        shelfStatus("Sending ${uris.size} file(s) to PC 0%")
        liveHold("Sending ${uris.size} file(s) to PC 0%")
        thread {
            var sent = 0
            var firstSentUri: Uri? = null
            var firstSentName = ""
            val failed = mutableListOf<String>()
            for ((index, uri) in uris.withIndex()) {
                val name = queryName(uri)
                val size = querySize(uri)
                val r = try {
                    Hub.saveToPcFile(this, name, size,
                        { contentResolver.openInputStream(uri) },
                        { done, total ->
                            val pct = if (total > 0)
                                (done * 100 / total).toInt()
                                    .coerceIn(0, 100) else 0
                            runOnUiThread {
                                shelfStatus("Sending " +
                                    "${index + 1}/${uris.size} " +
                                    "to PC $pct% · $name")
                                liveHold("Sending " +
                                    "${index + 1}/${uris.size} " +
                                    "to PC $pct% · $name")
                            }
                        })
                } catch (e: Exception) {
                    Hub.Result.Err(
                        "File send failed: ${e.message}")
                }
                if (r is Hub.Result.Ok) {
                    sent++
                    if (firstSentUri == null) {
                        firstSentUri = uri
                        firstSentName = name
                    }
                } else failed.add(name)
            }
            runOnUiThread {
                val destName = AppState.pcName
                    .ifBlank { "Windows PC" }
                // Ek file: naam + kahan bheji (rn);
                // zyada file: summary waisa hi, status
                // box tap par pehli bheji file khulti hai.
                val summary = when {
                    sent == 1 && failed.isEmpty() &&
                        uris.size == 1 ->
                        "$firstSentName (sent to $destName)"
                    failed.isEmpty() ->
                        "Sent $sent of ${uris.size} file(s) " +
                            "100% → PC Downloads ✓"
                    else ->
                        "Sent $sent of ${uris.size} file(s) " +
                            "to PC. Failed: " +
                            failed.joinToString(", ")
                }
                dropSending = false
                shelfStatus(summary)
                if (firstSentUri != null) {
                    AppState.setLiveFileStatus(summary,
                        firstSentName,
                        firstSentUri.toString(),
                        "this phone")
                    refreshUi()
                } else live(summary)
                toast(summary)
                paintShelfSendButtons()
            }
        }
    }
    private fun sendUrisToMac(uris: List<Uri>,
                               onDone: () -> Unit = {}) {
        if (!AppState.connected && Hub.ip(this).isBlank()) {
            toast("Connect to your MacBook first")
            shelfStatus("Mac is not connected. " +
                "Connect to your Mac first, then send again.")
            onDone(); return
        }
        liveHold("Sending ${uris.size} file(s) to MacBook 0%")
        shelfStatus("Sending ${uris.size} file(s) to Mac 0%")
        thread {
            var sent = 0
            var firstSentUri: Uri? = null
            var firstSentName = ""
            val failed = mutableListOf<String>()
            for ((index, uri) in uris.withIndex()) {
                val name = queryName(uri)
                val size = querySize(uri)
                val r = try {
                    Hub.uploadDetailed(this, name, size,
                        { contentResolver.openInputStream(uri) },
                        { done, total ->
                            val pct = if (total > 0)
                                (done * 100 / total).toInt()
                                    .coerceIn(0, 100) else 0
                            runOnUiThread {
                                liveHold("Sending " +
                                    "${index + 1}/${uris.size} " +
                                    "to MacBook $pct% · $name")
                                shelfStatus("Sending " +
                                    "${index + 1}/${uris.size} " +
                                    "to Mac $pct% · $name")
                            }
                        })
                } catch (e: Exception) {
                    Hub.Result.Err("File send failed: ${e.message}")
                }
                if (r !is Hub.Result.Ok) {
                    // Ek file fail = baaki rukti nahi;
                    // aakhir mein honest summary milega.
                    failed.add(name)
                    continue
                }
                Hub.sendCommandDetailed(this, "desktop",
                    "file_ready", JSONObject().put("name", name))
                sent++
                if (firstSentUri == null) {
                    firstSentUri = uri
                    firstSentName = name
                }
            }
            runOnUiThread {
                val destName = AppState.macName
                    .ifBlank { "MacBook" }
                // Ek file: naam + kahan bheji (rn);
                // zyada file: summary waisa hi, status
                // box tap par pehli bheji file khulti hai.
                val summary = when {
                    sent == 1 && failed.isEmpty() &&
                        uris.size == 1 ->
                        "$firstSentName (sent to $destName)"
                    failed.isEmpty() ->
                        "Sent $sent of ${uris.size} file(s) " +
                            "100% → MacBook Downloads ✓"
                    else ->
                        "Sent $sent of ${uris.size} file(s) " +
                            "to MacBook. Failed: " +
                            failed.joinToString(", ")
                }
                if (firstSentUri != null) {
                    AppState.setLiveFileStatus(summary,
                        firstSentName,
                        firstSentUri.toString(),
                        "this phone")
                    refreshUi()
                } else live(summary)
                toast(summary)
                shelfStatus(summary)
                onDone()
            }
        }
    }

    // ------------------------------------------------------------ Files
    // Send photo (rn): ek option, andar Camera / Gallery choice.
    private fun sendPhotoChoice() {
        pickDest = selectedDevice
        if (pickDest == "pc" && !AppState.pcConnected) {
            toast("Connect to your Windows PC first"); return
        }
        if (pickDest != "pc" && !AppState.connected &&
            Hub.ip(this).isBlank()) {
            toast("Connect to your MacBook first"); return
        }
        AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
            .setTitle("Send Photo")
            .setItems(arrayOf("Camera", "Gallery")) { _, which ->
                when (which) {
                    0 -> takePhotoCamera()
                    else -> pickPhotoGallery()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
    private fun pickPhotoGallery() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, 64)
    }
    private fun takePhotoCamera() {
        // Photo app ke apne folder mein banti hai aur
        // FileProvider URI camera ko milta hai (rn: camera se
        // photo Mac nahi ja rahi thi). Pehle MediaStore
        // IS_PENDING row banti thi — ColorOS camera us par
        // photo likhta hi nahi tha / SIZE 0 rehta tha, isliye
        // photo kheenchne ke baad bhi "cancel" maan kar row
        // delete ho jaati thi aur Mac kuch nahi jaata tha.
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss",
            java.util.Locale.US).format(java.util.Date())
        pendingCameraName = "MyDesk-photo-$stamp.jpg"
        val dir = File(
            getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                ?: cacheDir, "MyDesk")
        dir.mkdirs()
        val file = File(dir, pendingCameraName)
        pendingCameraFile = file
        pendingCameraUri = try {
            FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file)
        } catch (e: Exception) {
            toast("Camera could not open: ${e.message}")
            return
        }
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        pendingCameraUri?.let { uri ->
            intent.putExtra(MediaStore.EXTRA_OUTPUT, uri)
            intent.clipData = ClipData.newUri(
                contentResolver, pendingCameraName, uri)
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // Camera package ko seedha grant bhi do — kuch
            // camera app intent flag/ClipData ignore karte hain.
            try {
                val camPkg = packageManager.resolveActivity(
                    intent, PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName
                if (!camPkg.isNullOrBlank()) grantUriPermission(
                    camPkg, uri,
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
        }
        // Camera khule mein app process mar jaye to pending
        // photo yaad rahe, cancel na maana jaye.
        Hub.prefs(this).edit()
            .putString("pending_camera_uri",
                pendingCameraUri?.toString() ?: "")
            .putString("pending_camera_path", file.absolutePath)
            .putString("pending_camera_name", pendingCameraName)
            .commit()
        try {
            startActivityForResult(intent, 65)
        } catch (e: Exception) {
            pendingCameraUri = null
            pendingCameraFile = null
            toast("Camera could not open: ${e.message}")
        }
    }

    /** Camera photo ko gallery (Pictures/MyDesk) mein bhi rakho —
     *  best effort, Mac bhejna is par nirbhar nahi. */
    private fun publishCameraPhoto(file: File, name: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        thread {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/MyDesk")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return@thread
                contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
                contentResolver.update(uri, ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }, null, null)
            } catch (_: Exception) {}
        }
    }

    private fun sendPhotoUri(uri: Uri, name: String) {
        val pc = pickDest == "pc"
        val devName = if (pc) "Windows PC" else "MacBook"
        liveHold("Sending photo to $devName 0%")
        thread {
            val size = querySize(uri)
            val r = try {
                if (pc) Hub.saveToPcFile(this, name, size,
                    { contentResolver.openInputStream(uri) },
                    { done, total ->
                        val pct = if (total > 0)
                            (done * 100 / total).toInt()
                                .coerceIn(0, 100) else 0
                        runOnUiThread {
                            liveHold("Sending photo to " +
                                "$devName $pct%")
                        }
                    })
                else Hub.uploadDetailed(this, name, size,
                    { contentResolver.openInputStream(uri) },
                    { done, total ->
                        val pct = if (total > 0)
                            (done * 100 / total).toInt()
                                .coerceIn(0, 100) else 0
                        runOnUiThread {
                            liveHold("Sending photo to " +
                                "$devName $pct%")
                        }
                    })
            } catch (e: Exception) {
                Hub.Result.Err("Photo send failed: ${e.message}")
            }
            if (r is Hub.Result.Ok) {
                if (!pc) Hub.sendCommandDetailed(
                    this, "desktop", "file_ready",
                    JSONObject().put("name", name))
                runOnUiThread {
                    AppState.setLiveFileStatus(
                        "$name (sent to $devName)", name,
                        uri.toString(), "this phone")
                    refreshUi()
                    toast("Photo sent to $devName Downloads ✓")
                }
            } else {
                val msg = (r as Hub.Result.Err).message
                runOnUiThread { live("Photo not sent: $msg"); toast(msg) }
            }
        }
    }
    /** Picker files seedha PC slot par (Hub.saveToPcFile,
     *  Shelf wala hi rasta): Mac slot kabhi nahi. */
    private fun sendPickedToPc(uris: List<Uri>) {
        if (!AppState.pcConnected) {
            toast("Connect to your Windows PC first"); return
        }
        liveHold("Sending ${uris.size} file(s) to Windows PC 0%")
        thread {
            var sent = 0
            var firstUri: Uri? = null
            var firstName = ""
            val failed = mutableListOf<String>()
            for ((index, uri) in uris.withIndex()) {
                val name = queryName(uri)
                val size = querySize(uri)
                val r = try {
                    Hub.saveToPcFile(this, name, size,
                        { contentResolver.openInputStream(uri) },
                        { done, total ->
                            val pct = if (total > 0)
                                (done * 100 / total).toInt()
                                    .coerceIn(0, 100) else 0
                            runOnUiThread {
                                liveHold("Sending " +
                                    "${index + 1}/${uris.size} " +
                                    "to Windows PC $pct% · $name")
                            }
                        })
                } catch (e: Exception) {
                    Hub.Result.Err(
                        "File send failed: ${e.message}")
                }
                if (r is Hub.Result.Ok) {
                    sent++
                    if (firstUri == null) {
                        firstUri = uri; firstName = name
                    }
                } else failed.add(name)
            }
            runOnUiThread {
                val summary = when {
                    sent == 1 && failed.isEmpty() &&
                        uris.size == 1 ->
                        "$firstName (sent to Windows PC)"
                    failed.isEmpty() ->
                        "Sent $sent of ${uris.size} file(s) " +
                            "100% → Windows PC Downloads ✓"
                    else ->
                        "Sent $sent of ${uris.size} file(s) " +
                            "to Windows PC. Failed: " +
                            failed.joinToString(", ")
                }
                if (firstUri != null) {
                    AppState.setLiveFileStatus(summary,
                        firstName, firstUri.toString(),
                        "this phone")
                    refreshUi()
                } else live(summary)
                toast(summary)
            }
        }
    }
    private fun pickFile() {
        // Selected device hi destination hai (rn PC
        // controls bug): PC selected ho to file PC
        // slot par jayegi, Mac par kabhi nahi.
        pickDest = selectedDevice
        if (pickDest == "pc" && !AppState.pcConnected) {
            toast("Connect to your Windows PC first"); return
        }
        if (pickDest != "pc" && !AppState.connected &&
            Hub.ip(this).isBlank()) {
            toast("Connect to your MacBook first"); return
        }
        // Multi-select: kai files ek saath chuno, saari
        // ek-ek karke Mac jaati hain (rn v6.07).
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, 61)
    }
    private fun pickUpdateFile() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        }, 62)
    }
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        // Browser Send se chuni file/photo wahi bhejegi.
        if (browserSection?.handleActivityResult(
                req, res, data) == true) return
        if (req == 65) {
            // Faisla asal file se hoga, result code / MediaStore
            // SIZE se nahi (rn: photo kheenchne ke baad bhi
            // cancel ho jaata tha, Mac kuch nahi jaata tha).
            if (pendingCameraFile == null) {
                val savedPath = Hub.prefs(this)
                    .getString("pending_camera_path", "") ?: ""
                if (savedPath.isNotBlank())
                    pendingCameraFile = File(savedPath)
                pendingCameraName = Hub.prefs(this)
                    .getString("pending_camera_name", "") ?: ""
            }
            val file = pendingCameraFile
            val name = pendingCameraName.ifBlank { "MyDesk-photo.jpg" }
            pendingCameraUri = null
            pendingCameraFile = null
            Hub.prefs(this).edit()
                .remove("pending_camera_uri")
                .remove("pending_camera_path")
                .remove("pending_camera_name").apply()
            @Suppress("DEPRECATION")
            val bmp = data?.extras?.get("data") as? Bitmap
            thread {
                // Camera kabhi-kabhi result ke turant baad file
                // likhna poora karta hai — thoda intezaar karo.
                var waited = 0
                while ((file == null || !file.exists() ||
                        file.length() == 0L) && waited < 2000) {
                    Thread.sleep(200); waited += 200
                }
                if (file != null && file.exists() && file.length() > 0) {
                    publishCameraPhoto(file, name)
                    sendPhotoUri(Uri.fromFile(file), name)
                } else if (bmp != null) {
                    val f = File(cacheDir, name)
                    try {
                        f.outputStream().use { out ->
                            bmp.compress(
                                Bitmap.CompressFormat.JPEG, 92, out)
                        }
                        sendPhotoUri(Uri.fromFile(f), name)
                    } catch (e: Exception) {
                        runOnUiThread {
                            toast("Photo could not be saved: " +
                                e.message)
                        }
                    }
                } else {
                    runOnUiThread {
                        toast("Photo cancelled — nothing was sent")
                    }
                }
            }
            return
        }
        if (res != RESULT_OK || data == null) {
            if (req == 51) {
                toast("Allow was not tapped — Accessibility preview is running")
                AccessibilityMirror.start(this, "Allow denied, fallback")
                // Mac window mein bhi dikhe ki Allow nahi dabaa,
                // warna preview blank aur wajah gayab rehti thi.
                thread {
                    Hub.sendCommandDetailed(this, "desktop",
                        "mirror_status", JSONObject()
                            .put("status", "denied")
                            .put("state", "denied")
                            .put("session", AppState.mirrorSession)
                            .put("message",
                                "Allow was not tapped on the phone. In MyDesk, tap " +
                                "Settings > Show phone screen on Mac (Allow), then " +
                                "Start now / Allow. The Accessibility " +
                                "preview is running meanwhile."))
                }
            }
            return
        }
        when (req) {
            51 -> {
                MirrorService.start(this, res, data!!)
                live("Phone screen is live on the MacBook ✓")
            }
            61, 64 -> {
                // Direct picker result: one/many files, or a
                // folder on pickers that return one.
                val uris = mutableListOf<Uri>()
                data?.clipData?.let { cd ->
                    for (i in 0 until cd.itemCount)
                        cd.getItemAt(i).uri?.let { uris.add(it) }
                }
                if (uris.isEmpty()) data?.data?.let { uris.add(it) }
                if (uris.isEmpty()) return
                val firstMime = try {
                    contentResolver.getType(uris[0])
                } catch (_: Exception) { null }
                if (uris.size == 1 &&
                    firstMime == android.provider.DocumentsContract
                        .Document.MIME_TYPE_DIR) {
                    sendFolder(uris[0]); return
                }
                if (pickDest == "pc") {
                    sendPickedToPc(uris); return
                }
                liveHold("Sending ${uris.size} file(s) to MacBook 0%")
                thread {
                    var sent = 0
                    val failed = mutableListOf<String>()
                    val totalBytes = uris.sumOf {
                        querySize(it).coerceAtLeast(0L) }
                    var doneBytes = 0L
                    for (uri in uris) {
                        val name = queryName(uri)
                        val size = querySize(uri)
                        runOnUiThread {
                            liveHold("Sending ${sent + 1}/${uris.size}: " +
                                "$name")
                        }
                        val baseDone = doneBytes
                        val r = try {
                            Hub.uploadDetailed(this, name, size,
                                { contentResolver.openInputStream(uri) },
                                { done, _ ->
                                    val pct = if (totalBytes > 0)
                                        ((baseDone + done) * 100 /
                                            totalBytes).toInt()
                                            .coerceIn(0, 100) else 0
                                    runOnUiThread {
                                        liveHold("Sending to MacBook " +
                                            "$pct% · $name")
                                    }
                                })
                        } catch (e: Exception) {
                            Hub.Result.Err("File send failed: ${e.message}")
                        }
                        if (r !is Hub.Result.Ok) {
                            failed.add(name)
                            doneBytes += size.coerceAtLeast(0L)
                            continue
                        }
                        Hub.sendCommandDetailed(this, "desktop",
                            "file_ready", JSONObject().put("name", name))
                        sent++
                        doneBytes += size.coerceAtLeast(0L)
                    }
                    runOnUiThread {
                        val summary = if (failed.isEmpty())
                            "Sent $sent of ${uris.size} " +
                                "file(s) 100% → MacBook " +
                                "Downloads ✓"
                        else "Sent $sent of ${uris.size} " +
                            "file(s) to MacBook. Failed: " +
                            failed.joinToString(", ")
                        live(summary)
                        toast(summary)
                    }
                }
            }
            66 -> {
                val uris = mutableListOf<Uri>()
                data?.clipData?.let { cd ->
                    for (i in 0 until cd.itemCount)
                        cd.getItemAt(i).uri?.let { uris.add(it) }
                }
                if (uris.isEmpty()) data?.data?.let { uris.add(it) }
                if (uris.isNotEmpty()) addToDrop(uris)
            }
            62 -> {
                val uri = data?.data ?: return
                handleUpdateFile(uri)
            }
            63 -> {
                val treeUri = data?.data ?: return
                sendFolder(treeUri)
            }
            65 -> {
                val uri = pendingCameraUri
                if (uri != null) {
                    if (Build.VERSION.SDK_INT >=
                            Build.VERSION_CODES.Q) {
                        try {
                            contentResolver.update(uri,
                                ContentValues().apply {
                                    put(MediaStore.Images.Media
                                        .IS_PENDING, 0)
                                }, null, null)
                        } catch (_: Exception) {}
                    }
                    val name = pendingCameraName
                        .ifBlank { "MyDesk-photo.jpg" }
                    pendingCameraUri = null
                    sendPhotoUri(uri, name)
                } else {
                    // Purana Android: camera sirf chhoti photo
                    // deta hai, use file bana kar bhejo.
                    @Suppress("DEPRECATION")
                    val bmp = data?.extras?.get("data") as? Bitmap
                    if (bmp == null) {
                        toast("No photo came from the camera")
                        return
                    }
                    val name = pendingCameraName
                        .ifBlank { "MyDesk-photo.jpg" }
                    thread {
                        val f = File(cacheDir, name)
                        try {
                            f.outputStream().use { out ->
                                bmp.compress(
                                    Bitmap.CompressFormat.JPEG, 92, out)
                            }
                        } catch (e: Exception) {
                            runOnUiThread {
                                toast("Photo could not be saved: " +
                                    e.message)
                            }
                            return@thread
                        }
                        sendPhotoUri(Uri.fromFile(f), name)
                    }
                }
            }
        }
    }
    // Poora folder (subfolder samet) Mac ko: har file relative
    // path ke saath streaming upload, Mac Downloads mein waisa hi
    // folder banta hai. Progress file count + % mein dikhta hai.
    private fun sendFolder(treeUri: Uri) {
        live("Reading folder…")
        thread {
            val items = mutableListOf<Triple<Uri, String, Long>>()
            try {
                val rootId = android.provider.DocumentsContract
                    .getTreeDocumentId(treeUri)
                fun walk(docId: String, prefix: String) {
                    val childrenUri = android.provider.DocumentsContract
                        .buildChildDocumentsUriUsingTree(treeUri, docId)
                    contentResolver.query(childrenUri, arrayOf(
                        android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE,
                        android.provider.DocumentsContract.Document.COLUMN_SIZE
                    ), null, null, null)?.use { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0) ?: continue
                            val name = c.getString(1) ?: continue
                            val mime = c.getString(2) ?: ""
                            val size = if (c.isNull(3)) 0L else c.getLong(3)
                            val rel = if (prefix.isEmpty()) name
                                else "$prefix/$name"
                            if (mime == android.provider.DocumentsContract
                                    .Document.MIME_TYPE_DIR) {
                                walk(id, rel)
                            } else {
                                val docUri = android.provider.DocumentsContract
                                    .buildDocumentUriUsingTree(treeUri, id)
                                items.add(Triple(docUri, rel, size))
                            }
                        }
                    }
                }
                // Root folder ka naam path ka pehla hissa bane.
                val rootName = queryName(
                    android.provider.DocumentsContract
                        .buildDocumentUriUsingTree(treeUri, rootId))
                    .ifBlank { "Folder" }
                walk(rootId, rootName)
            } catch (e: Exception) {
                runOnUiThread {
                    live("Could not read folder: ${e.message}")
                }
                return@thread
            }
            if (items.isEmpty()) {
                runOnUiThread { live("Folder is empty — nothing was sent") }
                return@thread
            }
            val totalBytes = items.sumOf { it.third }
            var doneBytes = 0L
            var sent = 0
            for ((uri, rel, size) in items) {
                val pct = if (totalBytes > 0)
                    (doneBytes * 100 / totalBytes).toInt() else 0
                runOnUiThread {
                    liveHold("Sending folder ${sent + 1}/${items.size}: " +
                        "$rel ($pct%)")
                }
                val baseDone = doneBytes
                val r = try {
                    Hub.uploadDetailed(this, rel, size,
                        { contentResolver.openInputStream(uri) },
                        { done, _ ->
                            val p2 = if (totalBytes > 0)
                                ((baseDone + done) * 100 /
                                    totalBytes).toInt()
                                    .coerceIn(0, 100) else 0
                            runOnUiThread {
                                liveHold("Sending folder $p2% · $rel")
                            }
                        })
                } catch (e: Exception) {
                    Hub.Result.Err("Send failed: ${e.message}")
                }
                if (r !is Hub.Result.Ok) {
                    val msg = (r as Hub.Result.Err).message
                    runOnUiThread {
                        live("Folder stopped at $rel: $msg")
                    }
                    return@thread
                }
                Hub.sendCommandDetailed(this, "desktop", "file_ready",
                    JSONObject().put("name", rel))
                doneBytes += size
                sent++
            }
            runOnUiThread {
                live("Folder sent 100%: ${items.size} file(s) → " +
                    "MacBook Downloads ✓")
            }
        }
    }
    private fun queryName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) return c.getString(i) ?: "file"
        }
        return uri.lastPathSegment ?: "file"
    }

    private fun querySize(uri: Uri): Long {
        if (uri.scheme == "file") {
            val len = uri.path?.let { File(it).length() } ?: 0L
            if (len > 0) return len
        }
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(
                    android.provider.OpenableColumns.SIZE)
                if (i >= 0 && c.moveToFirst() && !c.isNull(i)) {
                    val v = c.getLong(i)
                    if (v > 0) return v
                }
            }
        } catch (e: Exception) { /* size unknown: progress in MB */ }
        // MediaStore SIZE kabhi 0 rehta hai (pending row) —
        // asal descriptor length se pata karo.
        try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0) return afd.length
            }
        } catch (_: Exception) {}
        return -1L
    }

    // ----------------------------------------------------------- Update
    // v6.13 (rn): update check GitHub Releases (public
    // repo) se latest version dekhta hai; naya mile to
    // confirmation, haan par hi APK apne aap download +
    // install (signature verify installApk me hota hai).
    // GitHub na mile to purana Mac wala raasta.
    private fun checkUpdate() {
        updateTv?.text = "Checking for updates…"
        thread {
            val info = try {
                val conn = java.net.URL(
                    "https://github.com/11rn/MyDeskplus/releases" +
                    "/latest/download/version.json")
                    .openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 8000; conn.readTimeout = 8000
                conn.setRequestProperty("User-Agent", "MyDeskPlus")
                if (conn.responseCode != 200) null
                else JSONObject(conn.inputStream.bufferedReader()
                    .readText())
            } catch (e: Exception) { null }
            if (info == null) { checkUpdateViaMac(); return@thread }
            val code = info.optLong("androidVersionCode", 0)
            val name = info.optString("androidVersionName", "")
            val assetName = info.optString("androidAsset", "")
            runOnUiThread {
                if (code > currentVersionCode()) {
                    updateTv?.text = "Update available: $name " +
                        "(you have ${currentVersionName()})"
                    AlertDialog.Builder(this,
                        AppTheme.dialogTheme(this@MainActivity))
                        .setTitle("Update available")
                        .setMessage("Download and install MyDesk Plus $name now? " +
                            "The app will restart after installing.")
                        .setPositiveButton("Download & Install") { _, _ ->
                            downloadUpdateWithProgress(name, assetName)
                        }
                        .setNegativeButton("Cancel") { _, _ ->
                            updateTv?.text = "Update cancelled — " +
                                "nothing was downloaded."
                        }
                        .show()
                } else updateTv?.text =
                    "MyDesk Plus is up to date " +
                    "(${currentVersionName()}) ✓"
            }
        }
    }

    // v5.0.7 (rn): download progress bar percent ke saath
    // saamne dikhe, pura hone par install step saaf dikhe,
    // error bhi saaf dikhe.
    private fun downloadUpdateWithProgress(
        name: String, assetName: String = "",
        previousUrl: String? = null
    ) {
        val previous = previousUrl != null
        val what = if (previous) "previous version" else "update"
        updateTv?.text = "Downloading $what $name… 0%"
        updateProgressBar?.apply {
            visibility = View.VISIBLE
            isIndeterminate = false; progress = 0
        }
        thread {
            var bytes: ByteArray? = null
            var error: String? = null
            // rn (27 Dec 2026): file naam me version —
            // MyDesk-Plus-v1.0.2-Android.apk. version.json me
            // androidAsset ho to wahi, warna version se bana
            // naam, aur purana bina-version naam fallback
            // (1.0.1 jaisi purani release ke liye).
            val candidates = listOf(assetName,
                "MyDesk-Plus-v$name-Android.apk",
                "MyDesk-Plus-Android.apk")
                .filter { it.isNotEmpty() }.distinct()
            // Previous Version: usi purani release ka seedha
            // asset URL (latest/download kabhi nahi, warna
            // naya version hi aa jayega).
            val urls = if (previous) listOf(previousUrl!!)
                else candidates.map {
                    "https://github.com/11rn/MyDeskplus/releases" +
                        "/latest/download/" + it }
            try {
                var c: java.net.HttpURLConnection? = null
                var lastCode = 0
                for (url in urls) {
                    val conn = java.net.URL(url)
                        .openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 10000
                    conn.readTimeout = 120000
                    conn.setRequestProperty("User-Agent", "MyDeskPlus")
                    lastCode = conn.responseCode
                    if (lastCode == 200) { c = conn; break }
                    conn.disconnect()
                }
                if (c == null) {
                    error = "⚠ Download failed (HTTP " +
                        "$lastCode) — try again. Nothing was installed."
                } else {
                    val conn = c!!
                    val total = conn.contentLengthLong
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    conn.inputStream.use { inp ->
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n); got += n
                            if (total > 0) {
                                val pct = (got * 100 / total)
                                    .toInt().coerceIn(0, 99)
                                runOnUiThread {
                                    updateProgressBar?.progress = pct
                                    updateTv?.text =
                                        "Downloading $what $name… $pct%"
                                }
                            }
                        }
                    }
                    bytes = out.toByteArray()
                    if (total > 0 && got != total) {
                        error = "⚠ Download incomplete — " +
                            "check the internet connection and try again. " +
                            "Nothing was installed."
                        bytes = null
                    }
                }
            } catch (e: Exception) {
                error = "⚠ Download failed: ${e.message}. " +
                    "Nothing was installed."
            }
            runOnUiThread {
                val b = bytes
                if (b != null && b.size > 100000) {
                    updateProgressBar?.progress = 100
                    if (previous) {
                        updateTv?.text =
                            "Download complete (100%). Opening the " +
                            "Android installer for previous version " +
                            "$name… Android may refuse an older " +
                            "version — it is not installed yet."
                        installPreviousApk(b, name)
                    } else {
                        updateTv?.text =
                            "Download complete (100%). Installing update $name…"
                        installApk(b)
                    }
                } else {
                    updateProgressBar?.visibility = View.GONE
                    updateTv?.text = error
                        ?: "⚠ Download failed — check the internet " +
                            "connection and try again. Nothing was installed."
                }
            }
        }
    }

    private fun checkUpdateViaMac() {
        val (info, err) = Hub.updateInfo(this)
        runOnUiThread {
            if (info == null) {
                updateTv?.text = err
                    ?: "Update check failed — internet ya MacBook connection check karo"
                return@runOnUiThread
            }
            val code = info.optInt("versionCode", 0)
            val name = info.optString("versionName", "")
            if (code > currentVersionCode()) {
                updateTv?.text = "Update available: $name " +
                    "(you have ${currentVersionName()})"
                AlertDialog.Builder(this,
                    AppTheme.dialogTheme(this@MainActivity))
                    .setTitle("Update available")
                    .setMessage("Download and install MyDesk Plus $name now? The app will restart after installing.")
                    .setPositiveButton("Download & Install") { _, _ ->
                        updateTv?.text = "Downloading update $name…"
                        updateProgressBar?.apply {
                            visibility = View.VISIBLE
                            isIndeterminate = true
                        }
                        thread {
                            val (bytes, e2) = Hub.downloadUpdate(this)
                            runOnUiThread {
                                updateProgressBar?.visibility = View.GONE
                                if (bytes != null) {
                                    updateTv?.text =
                                        "Download complete (100%). Installing update $name…"
                                    installApk(bytes)
                                } else updateTv?.text = e2
                                    ?: "⚠ Update download failed"
                            }
                        }
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        updateTv?.text =
                            "Update cancelled — nothing was downloaded."
                    }
                    .show()
            } else updateTv?.text =
                "MyDesk Plus is up to date (${currentVersionName()}) ✓"
        }
    }

    // --------------------------------------- Previous Version
    // rn: current se turant pehle wali GitHub release ka
    // Android APK. Click -> confirmation -> progress ke
    // saath download -> Android installer intent.
    // Android purana versionCode (downgrade) lagane se
    // rokta hai: ye baat confirmation aur installer ke
    // baad wale status dono me saaf likhi hai, success
    // tabhi mana jayega jab Android asal me laga de.
    // Uninstall wala rasta app khud kabhi nahi chalata;
    // sirf warning ke saath batata hai ki usse pairing/
    // settings/data ja sakta hai.
    private fun parseVersion(v: String): List<Int>? {
        val clean = v.trim().removePrefix("v")
            .substringBefore("-")
        if (clean.isEmpty()) return null
        val parts = clean.split(".").map { it.toIntOrNull() }
        if (parts.any { it == null }) return null
        return parts.filterNotNull()
    }

    private fun compareVersions(
        a: List<Int>, b: List<Int>
    ): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = (a.getOrNull(i) ?: 0) -
                (b.getOrNull(i) ?: 0)
            if (d != 0) return d
        }
        return 0
    }

    private fun downgradeMessage(prevName: String): String =
        "Android does not allow installing an older " +
            "version ($prevName) over the newer version " +
            "already on this phone " +
            "(${currentVersionName()}), so the installer " +
            "may refuse or fail. If it fails, " +
            "${currentVersionName()} stays installed — " +
            "the previous version was NOT installed. " +
            "The only way past this is usually " +
            "uninstalling MyDesk Plus first, but that " +
            "can delete pairing, settings and app data, " +
            "so this option does not uninstall anything. " +
            "Only uninstall yourself if you accept " +
            "losing pairing and settings."

    private fun canInstallOrPrompt(): Boolean {
        if (Build.VERSION.SDK_INT < 26 ||
            packageManager.canRequestPackageInstalls())
            return true
        updateProgressBar?.visibility = View.GONE
        updateTv?.text = "Allow 'Install unknown apps' " +
            "for MyDesk Plus, then tap Previous Version " +
            "again. Nothing was installed."
        toast("First allow the 'Install unknown apps' " +
            "permission, then try again")
        try {
            startActivity(Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")))
        } catch (e: Exception) { /* settings nahi khula */ }
        return false
    }

    private fun confirmPreviousVersion() {
        updateTv?.text = "Finding previous version…"
        thread {
            var foundName = ""
            var foundUrl = ""
            var error: String? = null
            try {
                val conn = java.net.URL(
                    "https://api.github.com/repos/11rn/" +
                    "MyDeskplus/releases?per_page=30")
                    .openConnection()
                    as java.net.HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty(
                    "User-Agent", "MyDeskPlus")
                conn.setRequestProperty("Accept",
                    "application/vnd.github+json")
                if (conn.responseCode != 200) {
                    error = "Previous version check failed " +
                        "(HTTP ${conn.responseCode}) — " +
                        "try again. Nothing was downloaded."
                } else {
                    val releases = JSONArray(
                        conn.inputStream.bufferedReader()
                            .readText())
                    val cur = parseVersion(
                        currentVersionName())
                    var best: List<Int>? = null
                    for (i in 0 until releases.length()) {
                        val rel = releases.optJSONObject(i)
                            ?: continue
                        if (rel.optBoolean("draft") ||
                            rel.optBoolean("prerelease"))
                            continue
                        val tag = rel.optString("tag_name", "")
                        val parts = parseVersion(tag)
                            ?: continue
                        if (cur == null ||
                            compareVersions(parts, cur) >= 0)
                            continue
                        if (best != null &&
                            compareVersions(parts, best!!) <= 0)
                            continue
                        val ver = tag.trim()
                            .removePrefix("v")
                            .substringBefore("-")
                        var exact = ""; var android = ""
                        var anyApk = ""
                        val assets =
                            rel.optJSONArray("assets")
                        if (assets != null) {
                            for (j in 0 until assets.length()) {
                                val a = assets
                                    .optJSONObject(j) ?: continue
                                val n = a.optString("name", "")
                                val u = a.optString(
                                    "browser_download_url", "")
                                if (n == "MyDesk-Plus-v$ver" +
                                    "-Android.apk") exact = u
                                else if (n.endsWith(
                                    "-Android.apk")) android = u
                                else if (n.endsWith(".apk"))
                                    anyApk = u
                            }
                        }
                        val url = exact.ifEmpty {
                            android.ifEmpty { anyApk } }
                        // Sirf apni repo ki release file.
                        if (!url.startsWith(
                            "https://github.com/11rn/" +
                            "MyDeskplus/releases/download/"))
                            continue
                        best = parts
                        foundName = ver
                        foundUrl = url
                    }
                    if (foundUrl.isEmpty()) error =
                        "No previous Android version was " +
                        "found before " +
                        "${currentVersionName()}. " +
                        "Nothing was downloaded."
                }
            } catch (e: Exception) {
                error = "Previous version check failed: " +
                    "${e.message}. Nothing was downloaded."
            }
            runOnUiThread {
                val err = error
                if (err != null || foundUrl.isEmpty()) {
                    updateTv?.text = err
                        ?: "No previous version found."
                    return@runOnUiThread
                }
                AlertDialog.Builder(this,
                    AppTheme.dialogTheme(this@MainActivity))
                    .setTitle("Install previous version?")
                    .setMessage(
                        "Download MyDesk Plus $foundName " +
                        "(you have ${currentVersionName()}) " +
                        "and open the Android installer?\n\n" +
                        downgradeMessage(foundName))
                    .setPositiveButton("Download") { _, _ ->
                        if (canInstallOrPrompt())
                            downloadUpdateWithProgress(
                                foundName,
                                previousUrl = foundUrl)
                    }
                    .setNegativeButton("Cancel") { _, _ ->
                        updateTv?.text =
                            "Previous version cancelled — " +
                            "nothing was downloaded."
                    }
                    .show()
            }
        }
    }

    private fun failPrevious(msg: String) {
        runOnUiThread {
            updateProgressBar?.visibility = View.GONE
            updateTv?.text = msg
            AlertDialog.Builder(this,
                AppTheme.dialogTheme(this@MainActivity))
                .setTitle("Previous version not installed")
                .setMessage(msg)
                .setPositiveButton("OK", null).show()
        }
    }

    // Download hua purana APK: package + signature +
    // asal me purana versionCode hai, ye teeno verify
    // karke hi installer intent khulta hai. verifyUpdateFile
    // yahan nahi chalega — woh purane version ko reject
    // karta hai (update ke liye sahi, rollback ke liye nahi).
    private fun installPreviousApk(
        bytes: ByteArray, expectedName: String
    ) {
        if (!canInstallOrPrompt()) return
        thread {
            try {
                val tmp = File(cacheDir,
                    "downloaded-previous.apk")
                if (tmp.exists()) tmp.delete()
                tmp.writeBytes(bytes)
                val info = packageManager
                    .getPackageArchiveInfo(tmp.absolutePath,
                        PackageManager
                            .GET_SIGNING_CERTIFICATES)
                if (info == null) {
                    failPrevious("The downloaded previous " +
                        "version could not be read — the " +
                        "file looks damaged. " +
                        "${currentVersionName()} stays " +
                        "installed.")
                    return@thread
                }
                if (info.packageName != packageName) {
                    failPrevious("The downloaded file is " +
                        "for another app " +
                        "(${info.packageName}), not MyDesk " +
                        "Plus. Nothing was installed.")
                    return@thread
                }
                val prevName = info.versionName
                    ?: expectedName
                if (info.longVersionCode >=
                    currentVersionCode()) {
                    failPrevious("The downloaded file " +
                        "($prevName) is not older than " +
                        "the installed version " +
                        "(${currentVersionName()}), so " +
                        "the installer was not opened. " +
                        "Nothing was installed.")
                    return@thread
                }
                val curInfo = packageManager.getPackageInfo(
                    packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES)
                val mine = certDigests(curInfo.signingInfo)
                val theirs = certDigests(info.signingInfo)
                if (mine.isEmpty() ||
                    theirs.intersect(mine).isEmpty()) {
                    failPrevious("The previous version " +
                        "signature does not match MyDesk " +
                        "Plus — install was blocked for " +
                        "safety. Nothing was installed.")
                    return@thread
                }
                val dir = File(cacheDir, "updates")
                if (!dir.exists()) dir.mkdirs()
                val target = File(dir, "MyDesk-previous.apk")
                if (target.exists()) target.delete()
                tmp.inputStream().use { inp ->
                    target.outputStream().use { out ->
                        inp.copyTo(out, 256 * 1024) } }
                if (target.length() != tmp.length()) {
                    failPrevious("The previous version " +
                        "file could not be saved fully — " +
                        "try again. Nothing was installed.")
                    return@thread
                }
                runOnUiThread {
                    // Installer khulne se pehle hi status
                    // me downgrade pabandi likh do: fail
                    // hokar wapas aane par yahi dikhega,
                    // jhootha success kabhi nahi.
                    updateProgressBar?.visibility = View.GONE
                    updateTv?.text = "Opening the Android " +
                        "installer for previous version " +
                        "$prevName. " +
                        downgradeMessage(prevName)
                    try {
                        launchInstaller(target)
                    } catch (e: Exception) {
                        failPrevious("The Android " +
                            "installer could not be " +
                            "opened: ${e.message}. " +
                            "The previous version was " +
                            "NOT installed; " +
                            "${currentVersionName()} " +
                            "stays installed.")
                    }
                }
            } catch (e: Exception) {
                failPrevious("Previous version install " +
                    "could not start: ${e.message}. " +
                    "The previous version was NOT " +
                    "installed; ${currentVersionName()} " +
                    "stays installed.")
            }
        }
    }

    // ------------------------------------------- Update from file
    private fun currentVersionCode(): Long = try {
        packageManager.getPackageInfo(packageName, 0).longVersionCode
    } catch (e: Exception) { 0L }
    private fun currentVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) { "?" }

    private fun certDigests(signingInfo: android.content.pm.SigningInfo?): Set<String> {
        if (signingInfo == null) return emptySet()
        val certs = if (signingInfo.hasMultipleSigners())
            signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
        return certs.map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /** Result of verifying a picked update file. */
    private class UpdateCheck(val apkFile: File?, val versionName: String,
                              val error: String?)

    /**
     * Accepts (a) MyDesk Android update zip: version.json + MyDesk.apk,
     * or (b) a raw APK file (naam .bin ho tab bhi). Verifies package,
     * version newer than current, and signing certificate match.
     * Never throws; galat file par saaf error string deta hai.
     */
    private fun verifyUpdateFile(input: File): UpdateCheck {
        fun fail(msg: String) = UpdateCheck(null, "", msg)
        return try {
            val zip = try { ZipFile(input) } catch (e: Exception) {
                return fail("This is not a MyDesk update file (it may be damaged). " +
                    "Choose a MyDesk-vX.Y-Android-Update.zip or APK file.")
            }
            val entries = zip.entries().toList()
            val names = entries.map { it.name }
            val apkEntry = entries.firstOrNull {
                it.name.endsWith(".apk", true) && !it.name.contains("/") }
                ?: entries.firstOrNull { it.name.endsWith(".apk", true) }
            val apkFile = File(cacheDir, "MyDesk-update.apk")
            var declaredCode = -1L
            if (apkEntry != null) {
                // Update zip: version.json (agar hai) padho, APK nikalo
                zip.getEntry("version.json")?.let { ve ->
                    val txt = zip.getInputStream(ve).bufferedReader().readText()
                    declaredCode = JSONObject(txt).optLong("versionCode", -1L)
                }
                zip.getInputStream(apkEntry).use { inp ->
                    apkFile.outputStream().use { out -> inp.copyTo(out, 256 * 1024) }
                }
            } else if ("AndroidManifest.xml" in names) {
                // Raw APK (extension kuch bhi ho, .bin bhi chalega)
                input.copyTo(apkFile, overwrite = true)
            } else {
                zip.close()
                return fail("No MyDesk update was found in this file. " +
                    "Choose a MyDesk-vX.Y-Android-Update.zip or APK file.")
            }
            zip.close()
            val info = packageManager.getPackageArchiveInfo(
                apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
                ?: return fail("The APK inside the update file could not be read — the file looks damaged.")
            if (info.packageName != packageName)
                return fail("This is an update for another app (${info.packageName}), not MyDesk.")
            val newCode = info.longVersionCode
            val newName = info.versionName ?: newCode.toString()
            if (declaredCode > 0 && declaredCode != newCode)
                return fail("The update file version info does not match the APK — the file is damaged.")
            val curCode = currentVersionCode()
            if (newCode <= curCode)
                return fail("This update is older: the file has version $newName, " +
                    "the phone already has ${currentVersionName()}. Choose a newer update file.")
            val curInfo = packageManager.getPackageInfo(
                packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val mine = certDigests(curInfo.signingInfo)
            val theirs = certDigests(info.signingInfo)
            if (mine.isEmpty() || theirs.intersect(mine).isEmpty())
                return fail("The update signature does not match MyDesk — " +
                    "install was blocked for safety.")
            UpdateCheck(apkFile, newName, null)
        } catch (e: Exception) {
            fail("Could not check the update file: ${e.message}")
        }
    }

    private fun handleUpdateFile(uri: Uri) {
        updateTv?.text = "Checking update file…"
        thread {
            val tmp = File(cacheDir, "picked-update.bin")
            val copied = try {
                contentResolver.openInputStream(uri)?.use { inp ->
                    tmp.outputStream().use { out -> inp.copyTo(out, 256 * 1024) }
                } != null
            } catch (e: Exception) { false }
            if (!copied) {
                runOnUiThread {
                    updateTv?.text = "Could not read the update file — choose it again."
                    toast("Could not read the update file")
                }
                return@thread
            }
            val check = verifyUpdateFile(tmp)
            runOnUiThread {
                if (check.error != null || check.apkFile == null) {
                    updateTv?.text = check.error ?: "The update file is not valid."
                    AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
                        .setTitle("Cannot update")
                        .setMessage(check.error ?: "The update file is not valid.")
                        .setPositiveButton("OK", null).show()
                } else {
                    updateTv?.text = "Update ${check.versionName} is ready ✓"
                    AlertDialog.Builder(this, AppTheme.dialogTheme(this@MainActivity))
                        .setTitle("MyDesk update ${check.versionName}")
                        .setMessage("The phone currently has version ${currentVersionName()}. " +
                            "Install version ${check.versionName}? Pairing and data will be kept.")
                        .setPositiveButton("Install") { _, _ ->
                            installVerifiedApk(check.apkFile)
                        }
                        .setNegativeButton("Not now", null).show()
                }
            }
        }
    }

    // Update install (v6.04 fix, rn screenshot 26 Dec 2026):
    // purana updater APK ko MediaStore Downloads mein fixed
    // naam "MyDesk-update.apk" se insert karta tha. Downloads
    // mein usi naam ki purani file/row bachi ho to Android
    // (ColorOS) "Failed to build unique file:
    // /storage/emulated/0/Download/MyDesk-update.apk" dekar
    // install rok deta tha — v6.02 se v6.03 yahi par atka.
    // Ab APK app ke apne cache/updates folder mein overwrite
    // hota hai (existing file ho to pehle delete, phir likho)
    // aur FileProvider URI se installer khulta hai. Downloads
    // chhoota hi nahi, isliye purani file kabhi rok nahi
    // sakti. Purani bachi Downloads row best-effort saaf.
    private fun updateApkTarget(): File {
        val dir = File(cacheDir, "updates")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "MyDesk-update.apk")
    }

    private fun clearStaleDownloadsUpdate() {
        try {
            contentResolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf("MyDesk-update.apk"))
        } catch (_: Exception) { /* apni row na ho to chhodo */ }
    }

    private fun launchInstaller(apk: File) {
        val uri = FileProvider.getUriForFile(
            this, "$packageName.fileprovider", apk)
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri,
                "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    // rn (27 Dec 2026): update lagne ke baad download ki
    // hui APK apne aap delete ho. Installer khulne par
    // pending version yaad rakho; nayi app pehli baar khule
    // to cache ki update files saaf. Install fail/cancel
    // ho (purani app khule) to file rakhi rahe, dobara try
    // ho sake.
    private fun cleanupPendingUpdate() {
        try {
            val prefs = Hub.prefs(this)
            val pending = prefs.getLong("pending_update_code", 0)
            if (pending <= 0 || currentVersionCode() < pending)
                return
            File(cacheDir, "downloaded-update.apk").delete()
            File(cacheDir, "picked-update.bin").delete()
            File(cacheDir, "updates").listFiles()
                ?.forEach { it.delete() }
            prefs.edit().remove("pending_update_code").apply()
        } catch (_: Exception) { /* saaf na ho to agle start par */ }
    }

    private fun installVerifiedApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= 26 &&
            !packageManager.canRequestPackageInstalls()) {
            toast("First allow the 'Allow Install Updates' permission, then try again")
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")))
            } catch (e: Exception) { /* settings nahi khula */ }
            return
        }
        thread {
            try {
                clearStaleDownloadsUpdate()
                val target = updateApkTarget()
                if (target.exists()) target.delete()
                apkFile.inputStream().use { inp ->
                    target.outputStream().use { out ->
                        inp.copyTo(out, 256 * 1024) } }
                if (target.length() != apkFile.length())
                    throw Exception("Update file could not be saved fully — try again")
                val code = packageManager.getPackageArchiveInfo(
                    apkFile.path, 0)?.longVersionCode ?: 0
                if (code > 0) Hub.prefs(this).edit()
                    .putLong("pending_update_code", code).apply()
                runOnUiThread { launchInstaller(target) }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("Update install failed: ${e.message}")
                    updateTv?.text =
                        "Update install failed: ${e.message}" }
            }
        }
    }

    private fun installApk(bytes: ByteArray) {
        // Mac se download hua APK bhi pehle verify (package,
        // naya version, signature), phir wahi cache wala rasta.
        thread {
            try {
                val tmp = File(cacheDir, "downloaded-update.apk")
                if (tmp.exists()) tmp.delete()
                tmp.writeBytes(bytes)
                val check = verifyUpdateFile(tmp)
                runOnUiThread {
                    if (check.error != null || check.apkFile == null) {
                        updateTv?.text = check.error
                            ?: "The update file is not valid."
                        toast(check.error
                            ?: "The update file is not valid.")
                    } else {
                        updateTv?.text =
                            "Update ${check.versionName} downloaded — installing…"
                        installVerifiedApk(check.apkFile)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("Update install failed: ${e.message}")
                    updateTv?.text =
                        "Update install failed: ${e.message}" }
            }
        }
    }

    // -------------------------------------------------------------- Poll
    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            // CPU/GPU/RAM live (rn): har 2 second Mac se
            // taaza values maango; jawab mac_status /
            // task_manager se aata hai, mock kabhi nahi.
            pollCount++
            if (pollCount % 8 == 0 && AppState.connected &&
                pageIdx == 0) requestTaskManager()
            // PC bhi live: har ~4s ping/status (Mac ke
            // saath-saath, alag connection).
            if (pollCount % 8 == 0 && pageIdx == 0) pollPc()
            handler.postDelayed(this, 250)   // saare status live
        }
    }
    private fun fmtMs(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "${s / 60}:${"%02d".format(s % 60)}"
    }
    private fun refreshUi() {
        // Desktop se aaya tab queue me ho to Browser
        // me kholo + ack (guard andar hai).
        drainBrowserTabs()
        // Browser ka Send option sirf connected device
        // ho tab dikhe; disconnect par turant hide.
        browserSection?.refreshConnected()
        paintShelfSendButtons()
        if (!::connPill.isInitialized) return
        val connected = AppState.connected
        // Connected wali jagah Wi-Fi + Bluetooth dono status (rn).
        val wifiSt = if (connected &&
            AppState.transport != "Bluetooth") "Connected"
            else "Not connected"
        // System Bluetooth juda ho to bhi green dot (rn),
        // sirf MyDesk link ka intezaar nahi.
        val btSt = if (BtLink.connected ||
            BtLink.systemConnected(this)) "Connected"
            else "Not connected"
        // Pill chhota rakho (UI jad): lamba text header phula
        // deta tha. Wi-Fi/Bluetooth status neeche chip mein hai.
        // Symbol + dot (rn): 📱 phone, 📶 Wi-Fi, ᛒ Bluetooth;
        // green dot connected, red dot not. refreshUi har
        // 250 ms chalta hai — dot turant badalta hai.
        val pcConn = AppState.pcConnected
        ensureVisibleSelection()
        // v1.0.5 (rn): online green, offline red — alag rang.
        // Settings se off device pill me bhi nahi dikhega.
        val pillText = when {
            noDeviceShown() -> "○ No device shown"
            showMac() && showPc() && connected && pcConn ->
                "● Mac online · PC online"
            showMac() && showPc() && connected ->
                "● Mac online · PC offline"
            showMac() && showPc() && pcConn ->
                "● PC online · Mac offline"
            showMac() && showPc() ->
                "○ Mac offline · PC offline"
            showMac() && connected -> "● Mac online"
            showMac() -> "○ Mac offline"
            pcConn -> "● PC online"
            else -> "○ PC offline"
        }
        val span = android.text.SpannableString(pillText)
        val green = AppTheme.greenInk(this@MainActivity)
        val red = android.graphics.Color.rgb(248, 113, 113)
        fun paintPart(part: String, color: Int) {
            val i = pillText.indexOf(part)
            if (i >= 0) span.setSpan(
                android.text.style.ForegroundColorSpan(color),
                i, i + part.length,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        paintPart("●", if (connected || pcConn) green else red)
        paintPart("○", red)
        paintPart("Mac online", green)
        paintPart("PC online", green)
        paintPart("Mac offline", red)
        paintPart("PC offline", red)
        connPill.text = span
        connPill.setTextColor(MUTED)
        // Dono online = green, dono offline = red,
        // ek-ek ho to neutral border + upar wale
        // green/red text spans hi status batayenge.
        val visConn = (showMac() && connected) ||
            (showPc() && pcConn)
        val visOff = (showMac() && !connected) ||
            (showPc() && !pcConn)
        // Plain text hai: koi pill background/border
        // nahi (rn final design), sirf dot+shabd rang.
        paintConnectPanel()
        paintLiveActivity()
        if (devicesDlg?.isShowing == true)
            devicesDetailTv?.text = connectedDevicesText()
        if (aboutDlg?.isShowing == true)
            updateTv?.text?.let { aboutStatusTv?.text = it }
        macCard.visibility = View.VISIBLE
        paintMesh()
        paintRadioIcons()
        // Notification status card (Settings): access, listener,
        // aakhri bheja gaya notification, pending, aakhri error.
        notifStatusTv?.let { tv ->
            val prefs = Hub.prefs(this)
            fun whenText(at: Long): String =
                if (at <= 0) "never"
                else java.text.SimpleDateFormat("d MMM, h:mm a",
                    java.util.Locale.ENGLISH)
                    .format(java.util.Date(at))
            val access = NotifListener.hasAccess(this)
            val listener = NotifListener.isConnected()
            val seenAt = prefs.getLong("notif_last_seen_at", 0L)
            val seenApp = prefs.getString("notif_last_seen_app", "")
            val sentAt = prefs.getLong("notif_last_sent_at", 0L)
            val error = prefs.getString("notif_last_error", "")
            val pending = Hub.pendingNotificationCount(this)
            tv.text = buildString {
                append("Mac connection: ")
                append(if (AppState.connected) "Connected ✓"
                    else "Not connected")
                val macIp = Hub.ip(this@MainActivity)
                if (macIp.isNotBlank()) append(" ($macIp)")
                append("\nNotification Access: ")
                append(if (access) "ON" else "OFF — tap the button below and turn MyDesk on")
                append("\nListener: ")
                append(if (listener) "Connected ✓"
                    else "Not connected — open Notification Access below and turn MyDesk off and on again")
                val connectedAt = prefs.getLong(
                    "notif_listener_connected_at", 0L)
                append("\nListener connected: ")
                append(whenText(connectedAt))
                val postedAt = prefs.getLong(
                    "notif_last_posted_at", 0L)
                val postedApp = prefs.getString(
                    "notif_last_posted_app", "")
                append("\nLast notification given to MyDesk: ")
                append(whenText(postedAt))
                if (!postedApp.isNullOrBlank() && postedAt > 0)
                    append(" ($postedApp)")
                append("\nLast notification seen on phone: ")
                append(whenText(seenAt))
                if (!seenApp.isNullOrBlank() && seenAt > 0)
                    append(" ($seenApp)")
                append("\nLast notification sent to Mac: ")
                append(whenText(sentAt))
                append("\nWaiting to send: $pending")
                val activeCount = NotifListener.activeCount()
                append("\nNotifications on phone now: ")
                append(if (activeCount < 0) "listener not connected"
                    else activeCount.toString())
                if (!error.isNullOrBlank())
                    append("\nLast problem: $error")
                // Saaf verdict (rn): photo bhejne par wajah
                // ek line mein pakki dikhe, andaza nahi.
                val sentAtMs = prefs.getLong(
                    "notif_last_sent_at", 0L)
                append("\nVerdict: ")
                append(when {
                    !access ->
                        "Notification Access is OFF. Tap Open " +
                        "Notification Access below and turn " +
                        "MyDesk on."
                    !listener ->
                        "Access is ON but the listener is not " +
                        "connected. Tap Open Notification " +
                        "Access below, turn MyDesk off and on " +
                        "again, and allow auto-start."
                    pending > 0 ->
                        "$pending notification(s) are waiting " +
                        "and could not reach the Mac. Check " +
                        "Wi-Fi/Bluetooth connection to the Mac."
                    postedAt == 0L && activeCount > 0 ->
                        "Android is not giving notifications " +
                        "to MyDesk (callback silent). Turn " +
                        "MyDesk off and on in Notification " +
                        "Access and allow auto-start / " +
                        "background running."
                    postedAt == 0L ->
                        "No notification has reached MyDesk " +
                        "yet. Send yourself a WhatsApp " +
                        "message and watch this card."
                    sentAtMs < postedAt ->
                        "MyDesk saw a notification but it did " +
                        "not reach the Mac. Check the Mac " +
                        "connection, then tap Send a test " +
                        "notification."
                    else ->
                        "Notifications are reaching the Mac ✓ " +
                        "Last sent: " + whenText(sentAtMs)
                })
            }
        }
        secondMonitorStatusTv?.text = secondMonitorAutoOpenText()
        bluetoothStatusTv?.text = buildString {
            append("Connection now: ")
            append(when {
                AppState.connected &&
                    AppState.transport == "Bluetooth" ->
                    "Connected by Bluetooth ✓ (no Wi-Fi or " +
                        "internet needed)"
                AppState.connected -> "Connected on Wi-Fi ✓"
                BtLink.connected ->
                    "Bluetooth linked, connecting…"
                else -> "Not connected"
            })
            append("\nBluetooth fallback: ")
            append(if (BtLink.enabled(this@MainActivity)) "ON"
                else "OFF — turn it on above")
            append("\nBluetooth on phone: ")
            append(if (BtLink.bluetoothOn(this@MainActivity))
                "ON" else "OFF — turn Bluetooth on")
            append("\nBluetooth permission: ")
            append(if (BtLink.hasPermission(this@MainActivity))
                "Allowed ✓" else "Not allowed — tap Allow below")
            append("\nMac Bluetooth link: ")
            append(if (BtLink.connected)
                "Connected ✓" +
                    (if (BtLink.deviceName.isNotBlank())
                        " (${BtLink.deviceName})" else "")
                else "Not connected yet — keep Bluetooth on " +
                    "on both devices and pair them once in " +
                    "Bluetooth settings")
            if (BtLink.lastError.isNotBlank() && !BtLink.connected)
                append("\nLast problem: ${BtLink.lastError}")
        }
        if (::transferCancelBtn.isInitialized)
            transferCancelBtn.visibility =
                if (AppState.transferActive) View.VISIBLE
                else View.GONE
    }
}

/**
 * Sirf Shelf (rn repeat): shake/kinare se ye alag-task
 * translucent activity khulti hai, shelf overlay bankar
 * turant finishAndRemoveTask ho jaati hai — peeche wali
 * app/home waisi rehti hai, poora MyDesk kabhi saamne
 * nahi aata. Dobara shake par service overlay band kar
 * deta hai, app open reh hi nahi sakta.
 */
class DropActivity : MainActivity() {
    override fun dropOnlyLaunch(): Boolean = true
}
