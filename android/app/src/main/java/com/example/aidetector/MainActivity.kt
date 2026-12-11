package com.example.aidetector

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.SpannableString
import android.text.style.AbsoluteSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 감독관 앱. 화면 구성은 디자인 캔버스 '앱 UX (탭 구조)' 페이지를 따른다.
 *
 * - 하단 탭 4개: 감시(상태), 기기(새 기기 처리), 기록(감독 보고용), 설정(범위·알림·탐지기)
 * - 할 일이 하나뿐인 순간은 탭을 숨긴 전체 화면: 탐지기 연결(첫 실행), 빈 교실 기억, 경고, 찾기
 * - 시험장을 방해하지 않게 기본 알림은 화면+진동. 소리는 설정에서 켤 때만.
 *
 * 화면은 코드로 만든다(레이아웃 XML 없이). 그리는 부품은 Widgets.kt.
 */
class MainActivity : Activity(), DetectorBle.Listener {

    companion object {
        private const val REQ_PERMS = 1
        private const val UNDO_MS = 4000L

        // 펌웨어 Kind 순서(radio_detector_app.ino) → 아이콘
        private val ICON_OF = intArrayOf(
            R.drawable.ic_bt, R.drawable.ic_phone, R.drawable.ic_bt, R.drawable.ic_phone, R.drawable.ic_router,
            R.drawable.ic_phone, R.drawable.ic_phone, R.drawable.ic_phone, R.drawable.ic_phone, R.drawable.ic_laptop,
            R.drawable.ic_laptop, R.drawable.ic_tag, R.drawable.ic_buds, R.drawable.ic_buds, R.drawable.ic_phone,
            R.drawable.ic_hotspot, R.drawable.ic_hotspot, R.drawable.ic_glasses,
        )
        // 펌웨어 Kind → 감시 화면 칸 (GROUPS 순서)
        private val GROUP_OF = intArrayOf(7, 5, 7, 5, 0, 5, 4, 1, 4, 3, 3, 2, 6, 6, 4, 0, 0, 7)
        private val GROUPS = listOf(
            R.drawable.ic_router to "공유기", R.drawable.ic_phone to "애플 기기", R.drawable.ic_tag to "추적 태그",
            R.drawable.ic_laptop to "노트북·PC", R.drawable.ic_phone to "안드로이드", R.drawable.ic_phone to "와이파이 기기",
            R.drawable.ic_buds to "이어폰·워치", R.drawable.ic_bt to "기타",
        )
        private val NEAR_STEPS = intArrayOf(-72, -65, -60, -55)
        private val NEAR_WORD = arrayOf("넓게", "보통", "좁게", "바로 옆")
        private val NEAR_DESC = arrayOf(
            "교실 전체에서 새 기기를 알립니다. 잘못된 경고가 많을 수 있습니다.",
            "교실 절반 정도 안의 새 기기를 알립니다.",
            "탐지기 2~3m 안에 나타난 새 기기만 알립니다.",
            "탐지기 약 1m 안에 나타난 새 기기만 알립니다. 좁을수록 잘못된 경고가 줄어듭니다.",
        )

        // 기록 종류
        private const val E_INFO = 0
        private const val E_BASE = 1
        private const val E_ALERT = 2
        private const val E_FOUND = 3
        private const val E_ALLOW = 4
    }

    // ---------------------------------------------------------------- 상태
    private lateinit var ble: DetectorBle
    private val ui = Handler(Looper.getMainLooper())
    private var tone: ToneGenerator? = null
    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    private var bleState = DetectorBle.State.IDLE
    private var everConnected = false
    private var devBootAt = 0L  // 탐지기가 켜진 시각 (재시작 알아채기용)
    private var base = 0
    private var left = 0
    private var near = -55
    private var kinds = IntArray(18)
    private var dots = listOf<Pair<Int, Float>>()
    private var monitorSince = 0L

    private val rows = mutableListOf<JSONObject>()       // 새 기기 (장치가 3초마다 보냄)
    private val incoming = mutableListOf<JSONObject>()
    private var expectRows = -1
    private val pendingAllow = mutableMapOf<String, Pair<JSONObject, Runnable>>()  // 되돌리기 기다리는 허용

    private var alertRow: JSONObject? = null   // 경고 화면에 띄운 기기
    private var findRow: JSONObject? = null    // 찾는 기기
    private var findRssi: Int? = null
    private var tab = 0
    private var devSeg = 0

    private data class Ev(val t: Long, val type: Int, val head: String, val sub: String)
    private val log = mutableListOf<Ev>()
    private val logFile by lazy { File(filesDir, "log.jsonl") }

    // ---------------------------------------------------------------- 글꼴·작은 도구
    private lateinit var fReg: Typeface
    private lateinit var fMed: Typeface
    private lateinit var fBold: Typeface
    private lateinit var fNum: Typeface
    private var bottomInset = 0

    private fun dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).roundToInt()

    private fun tv(size: Float, font: Typeface = fReg, color: Int = C.INK, text: CharSequence = "") = TextView(this).apply {
        textSize = size
        typeface = font
        setTextColor(color)
        this.text = text
        includeFontPadding = false  // Plex 글꼴은 위아래 여백이 커서 끔. 여러 줄은 lineHeight로 맞춤
    }

    private fun box(color: Int, radius: Number, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(1.5), stroke)
    }

    private fun press(v: View, bg: Drawable, ripple: Int = 0x22000000) {
        v.background = RippleDrawable(ColorStateList.valueOf(ripple), bg, null)
        v.isClickable = true
    }

    private fun vbox(gravity: Int = Gravity.NO_GRAVITY) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; this.gravity = gravity }
    private fun hbox() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    private fun lp(w: Int = -1, h: Int = -2, weight: Float = 0f, top: Int = 0, start: Int = 0, end: Int = 0) =
        LinearLayout.LayoutParams(w, h, weight).apply { topMargin = dp(top); marginStart = dp(start); marginEnd = dp(end) }

    private fun icon(res: Int, size: Int, color: Int) = ImageView(this).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(color)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    private fun spacer() = View(this).apply { layoutParams = lp(h = 0, weight = 1f) }

    private enum class Btn { NAVY, WHITE, RED, LINE }

    private fun button(label: String, style: Btn, height: Int = 56, onClick: () -> Unit) = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 16f
        typeface = fBold
        setTextColor(if (style == Btn.NAVY || style == Btn.RED) Color.WHITE else C.INK)
        val bg = when (style) {
            Btn.NAVY -> box(C.INK, 16)
            Btn.WHITE -> box(Color.WHITE, 16)
            Btn.RED -> box(C.ALERT, 16)
            Btn.LINE -> box(Color.WHITE, 16, C.INK)
        }
        press(this, bg, if (style == Btn.NAVY || style == Btn.RED) 0x33FFFFFF else 0x1A13203A)
        setOnClickListener { onClick() }
        layoutParams = lp(0, dp(height), 1f)
    }

    private fun buttons(vararg b: TextView) = hbox().apply {
        b.forEachIndexed { i, v -> addView(v, (v.layoutParams as LinearLayout.LayoutParams).apply { if (i > 0) marginStart = dp(8) }) }
    }

    private fun card() = vbox().apply {
        background = box(Color.WHITE, 18)
        setPadding(dp(16), dp(4), dp(16), dp(4))
    }

    /** 아이콘 칩: 둥근 네모 안의 기기 아이콘 */
    private fun chip(res: Int, tint: Int, color: Int, size: Int = 44) = FrameLayout(this).apply {
        background = box(tint, size / 3.2f)
        addView(icon(res, (size * .55f).roundToInt(), color), FrameLayout.LayoutParams(dp(size * .55f), dp(size * .55f), Gravity.CENTER))
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    /** 거리 막대 3칸 (바로 옆 / 교실 안 / 복도) */
    private fun dist3(zone: Int, small: Boolean = false) = hbox().apply {
        for (i in 0..2) addView(View(this@MainActivity).apply { background = box(if (i == zone) C.ALERT else C.HAIR, 3) },
            if (small) lp(dp(10), dp(5), start = if (i > 0) 3 else 0) else lp(0, dp(6), 1f, start = if (i > 0) 3 else 0))
    }

    /** 선택 칸 (세그먼트) */
    private fun fillSeg(seg: LinearLayout, labels: List<String>, selected: Int, small: Boolean, onPick: (Int) -> Unit) {
        seg.removeAllViews()
        seg.background = box(C.SEG, 12)
        seg.setPadding(dp(3), dp(3), dp(3), dp(3))
        labels.forEachIndexed { i, t ->
            seg.addView(tv(if (small) 13f else 13.5f, if (i == selected) fBold else fMed, if (i == selected) C.INK else C.INK2, t).apply {
                gravity = Gravity.CENTER
                if (i == selected) background = box(Color.WHITE, 9)
                setOnClickListener { onPick(i) }
            }, lp(0, dp(if (small) 30 else 36), 1f))
        }
    }

    private fun kindOf(r: JSONObject) = r.optString("kind").ifEmpty { "알 수 없는 기기" }
    private fun shortKind(r: JSONObject) = kindOf(r).substringBefore(" (")
    private fun nameOf(r: JSONObject) = r.optString("name").ifEmpty { null }?.let { "'$it'" }
    private fun iconOf(r: JSONObject) = ICON_OF.getOrElse(r.optInt("ki", 0)) { R.drawable.ic_bt }
    private fun keyOf(r: JSONObject) = r.optString("src") + " " + r.optString("mac")
    private fun ago(sec: Int) = when {
        sec < 10 -> "방금"
        sec < 60 -> "${sec}초 전"
        else -> "${sec / 60}분 전"
    }

    /** 받침에 따라 을/를 */
    private fun objJosa(word: String): String {
        val c = word.lastOrNull() ?: return word
        return if (c in '가'..'힣') word + if ((c - '가') % 28 != 0) "을" else "를" else "$word(을)를"
    }

    // ---------------------------------------------------------------- 뷰 참조
    private lateinit var column: LinearLayout
    private lateinit var headerName: TextView
    private lateinit var headerIcon: ImageView
    private lateinit var pill: LinearLayout
    private lateinit var pillDot: View
    private lateinit var pillText: TextView
    private lateinit var banner: TextView
    private lateinit var body: FrameLayout
    private lateinit var navDivider: View
    private lateinit var nav: LinearLayout
    private val pages = mutableListOf<View>()
    private val navItems = mutableListOf<Triple<FrameLayout, ImageView, TextView>>()
    private lateinit var navBadge: TextView
    private lateinit var snack: LinearLayout
    private lateinit var snackText: TextView

    // 감시 탭
    private lateinit var readyBox: LinearLayout
    private lateinit var watchBox: LinearLayout
    private lateinit var scopeReady: ScopeView
    private lateinit var readyText: TextView
    private lateinit var readyNear: TextView
    private lateinit var statusCircle: FrameLayout
    private lateinit var statusCheck: ImageView
    private lateinit var statusCount: TextView
    private lateinit var watchHead: TextView
    private lateinit var watchSub: TextView
    private lateinit var scopeWatch: ScopeView
    private val tileCounts = mutableListOf<TextView>()

    // 기기 탭
    private lateinit var devSegView: LinearLayout
    private lateinit var devList: LinearLayout
    private lateinit var devHint: TextView

    // 기록 탭
    private lateinit var logDate: TextView
    private lateinit var stats: List<TextView>
    private lateinit var timeline: LinearLayout

    // 설정 탭
    private lateinit var nearSeg: LinearLayout
    private lateinit var rangeView: RangeView
    private lateinit var nearDesc: TextView
    private lateinit var detState: TextView

    // 전체 화면
    private lateinit var connectView: LinearLayout
    private lateinit var steps: List<Pair<FrameLayout, TextView>>
    private lateinit var learnView: LinearLayout
    private lateinit var scopeLearn: ScopeView
    private lateinit var learnSec: TextView
    private lateinit var learnCount: TextView
    private lateinit var alertView: LinearLayout
    private lateinit var alertTitle: TextView
    private lateinit var alertVib: LinearLayout
    private lateinit var scopeAlert: ScopeView
    private lateinit var alertChip: FrameLayout
    private lateinit var alertKind: TextView
    private lateinit var alertSub: TextView
    private lateinit var alertDist: LinearLayout
    private lateinit var alertZones: List<TextView>
    private lateinit var findView: LinearLayout
    private lateinit var findChip: FrameLayout
    private lateinit var findKind: TextView
    private lateinit var findName: TextView
    private lateinit var gauge: GaugeView
    private lateinit var findWord: TextView
    private lateinit var findSub: TextView
    private lateinit var findIcon: ImageView
    private lateinit var findHow: TextView
    private lateinit var eq: EqView
    private lateinit var findSeg: LinearLayout

    // ================================================================ 시작·종료

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // 시험 중 화면 꺼짐 방지
        fReg = resources.getFont(R.font.plex_kr_regular)
        fMed = resources.getFont(R.font.plex_kr_medium)
        fBold = resources.getFont(R.font.plex_kr_bold)
        fNum = resources.getFont(R.font.plex_cond_bold)
        near = prefs.getInt("near", -55)
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 90) } catch (e: RuntimeException) { null }
        loadLog()
        ble = DetectorBle(this, this)
        setContentView(buildUi())
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { onBack() }
        hideNavBar()
        render()
        if (hasPermissions()) ble.start() else requestPermissions(neededPermissions(), REQ_PERMS)
    }

    override fun onDestroy() {
        ble.stop()
        ui.removeCallbacksAndMessages(null)
        tone?.release()
        super.onDestroy()
    }

    // 시스템 버튼 줄은 숨김. 화면 아래에서 위로 쓸면 잠깐 나타남. 앱 탭 줄과 겹쳐 두꺼워 보이던 것 해결
    private fun hideNavBar() {
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.run {
            hide(WindowInsets.Type.navigationBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else @Suppress("DEPRECATION") {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideNavBar()
    }

    // 뒤로 가기: 찾기·경고 화면이면 닫고, 아니면 앱을 뒤로 보냄(감시는 계속)
    private fun onBack() {
        when {
            findRow != null -> stopFind(false)
            alertRow != null -> { alertRow = null; render() }
            else -> moveTaskToBack(true)
        }
    }

    @Deprecated("API 33 미만용")
    override fun onBackPressed() = onBack()

    private fun lineHeight(t: TextView, px: Int) { if (Build.VERSION.SDK_INT >= 28) t.lineHeight = dp(px) }

    // ================================================================ 화면 만들기

    private fun buildUi(): View {
        val root = FrameLayout(this)
        column = vbox()
        root.addView(column, FrameLayout.LayoutParams(-1, -1))

        // 머리줄: 앱 이름 + 상태 알약
        val header = hbox().apply { setPadding(dp(18), 0, dp(18), 0) }
        headerIcon = icon(R.drawable.ic_detector, 18, C.INK)
        header.addView(headerIcon)
        headerName = tv(14f, fBold, C.INK, "전파 탐지기")
        header.addView(headerName, lp(0, -2, 1f, start = 6))
        pill = hbox().apply { setPadding(dp(11), dp(5), dp(11), dp(5)) }
        pillDot = View(this)
        pill.addView(pillDot, lp(dp(7), dp(7), end = 6))
        pillText = tv(12.5f, fMed)
        pill.addView(pillText)
        header.addView(pill)
        column.addView(header, lp(-1, dp(48)))

        banner = tv(13.5f, fMed, C.ALERT, "탐지기 연결이 끊겼습니다. 다시 연결하는 중…").apply {
            setBackgroundColor(C.ALERT_TINT)
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        column.addView(banner)

        body = FrameLayout(this)
        column.addView(body, lp(-1, 0, 1f))
        pages += buildWatchPage()
        pages += buildDevicesPage()
        pages += buildLogPage()
        pages += buildSettingsPage()
        pages.forEach { body.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        connectView = buildConnect()
        learnView = buildLearn()
        alertView = buildAlert()
        findView = buildFind()
        listOf(connectView, learnView, alertView, findView).forEach { body.addView(it, FrameLayout.LayoutParams(-1, -1)) }

        snack = hbox().apply {
            background = box(C.INK, 14)
            setPadding(dp(16), 0, dp(16), 0)
            visibility = View.GONE
        }
        snackText = tv(14f, fReg, Color.WHITE)
        snack.addView(snackText, lp(0, -2, 1f))
        body.addView(snack, FrameLayout.LayoutParams(-1, dp(50), Gravity.BOTTOM).apply { setMargins(dp(14), 0, dp(14), dp(12)) })

        navDivider = View(this).apply { setBackgroundColor(C.HAIR) }
        column.addView(navDivider, lp(-1, 1))
        nav = hbox().apply { setBackgroundColor(Color.WHITE); gravity = Gravity.TOP }
        val navDef = listOf(R.drawable.ic_scope to "감시", R.drawable.ic_grid to "기기", R.drawable.ic_clock to "기록", R.drawable.ic_sliders to "설정")
        navDef.forEachIndexed { i, (res, label) ->
            val item = vbox(Gravity.CENTER_HORIZONTAL).apply { setOnClickListener { tab = i; render() } }
            val pillBg = FrameLayout(this)
            val ic = icon(res, 22, C.MUTED)
            pillBg.addView(ic, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            if (i == 1) {
                navBadge = tv(10.5f, fBold, Color.WHITE).apply {
                    gravity = Gravity.CENTER
                    background = box(C.ALERT, 9, Color.WHITE)
                    setPadding(dp(4), 0, dp(4), 0)
                    minWidth = dp(18)
                }
                pillBg.addView(navBadge, FrameLayout.LayoutParams(-2, dp(18), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(-3), dp(4), 0) })
            }
            item.addView(pillBg, lp(dp(56), dp(28)))
            val t = tv(11.5f, fMed, C.MUTED, label)
            item.addView(t, lp(-2, -2, top = 3))
            nav.addView(item, lp(0, -2, 1f))
            navItems += Triple(pillBg, ic, t)
        }
        column.addView(nav)

        root.setOnApplyWindowInsetsListener { _, ins ->
            val top: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val b = ins.getInsets(WindowInsets.Type.systemBars())
                top = b.top; bottomInset = b.bottom
            } else {
                @Suppress("DEPRECATION")
                top = ins.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottomInset = ins.systemWindowInsetBottom
            }
            column.setPadding(0, top, 0, 0)
            nav.setPadding(dp(8), dp(6), dp(8), dp(8) + bottomInset)
            render()
            ins
        }
        return root
    }

    private fun page(content: LinearLayout) = ScrollView(this).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        content.setPadding(dp(18), 0, dp(18), dp(18))
        addView(content, FrameLayout.LayoutParams(-1, -2))
    }

    private fun title(text: String) = tv(24f, fBold, C.INK, text).apply { letterSpacing = -0.015f }

    private fun centered(v: View, size: Int, top: Int) = FrameLayout(this).apply {
        addView(v, FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER_HORIZONTAL))
        layoutParams = lp(-1, dp(size), top = top)
    }

    // ---------------------------------------------------------------- 감시 탭
    private fun buildWatchPage(): View {
        val c = vbox()
        readyBox = vbox()
        readyBox.addView(title("시험 전에\n빈 교실을 기억시켜 주세요").also { lineHeight(it, 32) }, lp(top = 14))
        scopeReady = ScopeView(this, fMed).apply { mode = ScopeView.Mode.IDLE }
        readyBox.addView(centered(scopeReady, 248, 18))
        readyText = tv(13.5f, fReg, C.INK2).apply { gravity = Gravity.CENTER; lineHeight(this, 21) }
        readyBox.addView(readyText, lp(top = 16))
        readyBox.addView(spacer())
        readyBox.addView(buttons(button("빈 교실 기억하기", Btn.NAVY) { startBaseline() }), lp(top = 16))
        readyNear = tv(12f, fReg, C.INK2).apply { gravity = Gravity.CENTER }
        readyBox.addView(readyNear, lp(top = 8))
        c.addView(readyBox, lp(-1, 0, 1f))

        watchBox = vbox()
        val status = hbox().apply { setOnClickListener { if (unacked() > 0) { tab = 1; devSeg = 0; render() } } }
        statusCircle = FrameLayout(this)
        statusCheck = icon(R.drawable.ic_check, 18, Color.WHITE)
        statusCircle.addView(statusCheck, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        statusCount = tv(15f, fNum, Color.WHITE).apply { gravity = Gravity.CENTER }
        statusCircle.addView(statusCount, FrameLayout.LayoutParams(-1, -1))
        status.addView(statusCircle, lp(dp(30), dp(30)))
        watchHead = tv(28f, fBold).apply { letterSpacing = -0.02f }
        status.addView(watchHead, lp(-2, -2, start = 10))
        watchBox.addView(status, lp(top = 16))
        watchSub = tv(13.5f, fReg, C.INK2)
        watchBox.addView(watchSub, lp(start = 40, top = 4))
        scopeWatch = ScopeView(this, fMed).apply { mode = ScopeView.Mode.WATCH }
        watchBox.addView(centered(scopeWatch, 276, 18))
        val grid = vbox()
        for (r in 0..1) {
            val line = hbox()
            for (k in 0..3) {
                val g = r * 4 + k
                val tile = vbox(Gravity.CENTER_HORIZONTAL).apply {
                    setPadding(0, dp(10), 0, dp(9))
                    press(this, box(Color.WHITE, 14))
                    setOnClickListener { tab = 1; devSeg = 1; render() }
                }
                tile.addView(icon(GROUPS[g].first, 20, C.INK2))
                val n = tv(21f, fNum, C.INK, "0").apply { includeFontPadding = false }
                tile.addView(n, lp(-2, -2, top = 5))
                tileCounts += n
                tile.addView(tv(10.5f, fReg, C.INK2, GROUPS[g].second), lp(-2, -2, top = 3))
                line.addView(tile, lp(0, -2, 1f, start = if (k > 0) 8 else 0))
            }
            grid.addView(line, lp(top = if (r > 0) 8 else 0))
        }
        watchBox.addView(grid, lp(top = 18))
        c.addView(watchBox, lp(-1, 0, 1f))
        return page(c)
    }

    // ---------------------------------------------------------------- 기기 탭
    private fun buildDevicesPage(): View {
        val c = vbox()
        c.addView(title("기기"), lp(top = 14))
        devSegView = hbox()
        c.addView(devSegView, lp(top = 14))
        devList = card()
        c.addView(devList, lp(top = 12))
        devHint = tv(12.5f, fReg, C.INK2, "모르는 기기는 찾기로 위치를 확인하세요. 감독관 기기는 허용하면 다시 알리지 않습니다.").apply { lineHeight(this, 19) }
        c.addView(devHint, lp(top = 12, start = 4, end = 4))
        c.addView(View(this), lp(h = dp(70)))  // 되돌리기 안내가 목록을 가리지 않게
        return page(c)
    }

    private fun renderDevices() {
        val live = rows.filter { keyOf(it) !in pendingAllow }
        fillSeg(devSegView, listOf("새 기기 ${live.size}", "주변 기기 ${kinds.sum()}"), devSeg, false) { devSeg = it; render() }
        devList.removeAllViews()
        devHint.visibility = if (devSeg == 0) View.VISIBLE else View.GONE
        if (devSeg == 1) {
            val counts = IntArray(GROUPS.size)
            kinds.forEachIndexed { k, n -> counts[GROUP_OF.getOrElse(k) { 7 }] += n }
            GROUPS.forEachIndexed { g, (res, label) ->
                val line = hbox().apply { minimumHeight = dp(52) }
                line.addView(chip(res, C.BG, C.INK2, 36))
                line.addView(tv(15f, fMed, C.INK, label), lp(0, -2, 1f, start = 12))
                line.addView(tv(17f, fNum, C.INK, "${counts[g]}"))
                if (g > 0) devList.addView(View(this).apply { setBackgroundColor(C.HAIR) }, lp(-1, 1))
                devList.addView(line)
            }
            return
        }
        if (live.isEmpty()) {
            devList.addView(tv(14.5f, fReg, C.INK2, if (base == 1) "새 기기가 없습니다." else "빈 교실을 기억한 뒤부터 새 기기를 알려 드립니다.").apply {
                setPadding(0, dp(18), 0, dp(18))
            })
            return
        }
        live.forEachIndexed { i, r ->
            val isNew = r.optInt("acked") == 0
            val zone = zoneOf(r.optInt("rssi"))
            val item = vbox().apply { setPadding(0, dp(14), 0, dp(14)) }
            val top = hbox()
            top.addView(chip(iconOf(r), if (isNew) C.ALERT_TINT else C.BG, if (isNew) C.ALERT else C.INK2))
            val txt = vbox()
            txt.addView(tv(15.5f, fBold, C.INK, kindOf(r)))
            txt.addView(tv(12.5f, fReg, C.INK2, listOfNotNull(nameOf(r), ago(r.optInt("age")) + " 신호").joinToString(", ")), lp(top = 2))
            top.addView(txt, lp(0, -2, 1f, start = 12))
            val right = vbox(Gravity.END)
            right.addView(dist3(zone, true))
            right.addView(tv(12f, fBold, if (isNew && zone == 0) C.ALERT else C.INK, ZONE_WORD[zone]), lp(-2, -2, top = 5))
            top.addView(right)
            item.addView(top)
            if (isNew) {
                val acts = hbox()
                acts.addView(smallButton("찾기", true) { openFind(r) })
                acts.addView(smallButton("허용", false) { allow(r) }, lp(-2, dp(34), start = 6))
                item.addView(acts, lp(top = 12, start = 56))
            } else {
                item.addView(tv(12.5f, fBold, C.OK, "확인함"), lp(top = 8, start = 56))
            }
            if (i > 0) devList.addView(View(this).apply { setBackgroundColor(C.HAIR) }, lp(-1, 1))
            devList.addView(item)
        }
    }

    private fun smallButton(label: String, solid: Boolean, onClick: () -> Unit) = tv(13.5f, fBold, if (solid) Color.WHITE else C.INK, label).apply {
        gravity = Gravity.CENTER
        setPadding(dp(18), 0, dp(18), 0)
        press(this, if (solid) box(C.INK, 11) else box(Color.WHITE, 11, C.INK), if (solid) 0x33FFFFFF else 0x1A13203A)
        setOnClickListener { onClick() }
        layoutParams = lp(-2, dp(34))
    }

    // ---------------------------------------------------------------- 기록 탭
    private fun buildLogPage(): View {
        val c = vbox()
        val head = hbox()
        head.addView(title("기록"), lp(0, -2, 1f))
        logDate = tv(13f, fReg, C.INK2)
        head.addView(logDate)
        c.addView(head, lp(top = 14))
        val statCard = card().apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, dp(12)) }
        stats = listOf("감시", "새 기기", "찾아서 확인").map { label ->
            val col = vbox(Gravity.CENTER_HORIZONTAL)
            val n = tv(24f, fNum, C.INK).apply { includeFontPadding = false }
            col.addView(n)
            col.addView(tv(11.5f, fReg, C.INK2, label), lp(-2, -2, top = 5))
            statCard.addView(col, lp(0, -2, 1f))
            n
        }
        c.addView(statCard, lp(top = 14))
        timeline = card().apply { setPadding(dp(16), dp(16), dp(16), dp(16)) }
        c.addView(timeline, lp(top = 10))
        c.addView(spacer())
        val share = hbox().apply {
            gravity = Gravity.CENTER
            press(this, box(Color.WHITE, 16))
            setOnClickListener { shareLog() }
        }
        share.addView(icon(R.drawable.ic_share, 19, C.INK))
        share.addView(tv(15.5f, fBold, C.INK, "기록 공유하기"), lp(-2, -2, start = 8))
        c.addView(share, lp(-1, dp(52), top = 16))
        return page(c)
    }

    private fun today() = log.filter { SimpleDateFormat("yyyyMMdd", Locale.KOREA).let { f -> f.format(Date(it.t)) == f.format(Date()) } }

    private fun renderLog() {
        logDate.text = SimpleDateFormat("M월 d일 (E)", Locale.KOREAN).format(Date())
        val evs = today()
        val mins = if (monitorSince > 0) ((System.currentTimeMillis() - monitorSince) / 60000).toInt() else 0
        stats[0].text = unitText("$mins", "분")
        stats[1].text = unitText("${evs.count { it.type == E_ALERT }}", "대")
        stats[2].text = unitText("${evs.count { it.type == E_FOUND }}", "대")
        timeline.removeAllViews()
        if (evs.isEmpty()) {
            timeline.addView(tv(14.5f, fReg, C.INK2, "오늘 기록이 아직 없습니다."))
            return
        }
        val fmt = SimpleDateFormat("h:mm", Locale.KOREAN)
        val shown = evs.reversed().take(30)
        shown.forEachIndexed { i, e ->
            val last = i == shown.lastIndex
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            line.addView(tv(14f, fNum, C.INK2, fmt.format(Date(e.t))), lp(dp(54), -2))
            val rail = vbox(Gravity.CENTER_HORIZONTAL)
            rail.addView(View(this).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(evColor(e.type)) }
            }, lp(dp(10), dp(10), top = 5))
            if (!last) rail.addView(View(this).apply { setBackgroundColor(C.HAIR) }, lp(dp(2), 0, 1f, top = 4))
            line.addView(rail, lp(dp(14), -1))
            val txt = vbox().apply { setPadding(0, 0, 0, if (last) 0 else dp(16)) }
            txt.addView(tv(14f, fBold, C.INK, e.head))
            if (e.sub.isNotEmpty()) txt.addView(tv(12.5f, fReg, C.INK2, e.sub), lp(top = 2))
            line.addView(txt, lp(0, -2, 1f, start = 10))
            timeline.addView(line)
        }
    }

    private fun unitText(n: String, unit: String) = SpannableString(n + unit).apply {
        setSpan(AbsoluteSizeSpan(13, true), n.length, n.length + unit.length, 0)
    }

    private fun evColor(type: Int) = when (type) {
        E_ALERT -> C.ALERT
        E_BASE, E_FOUND -> C.OK
        else -> C.INK
    }

    // ---------------------------------------------------------------- 설정 탭
    private fun buildSettingsPage(): View {
        val c = vbox()
        c.addView(title("설정"), lp(top = 14))
        fun label(t: String) = tv(12.5f, fMed, C.INK2, t).also { c.addView(it, lp(top = 18, start = 4)) }
        fun row(left: View, right: View?, first: Boolean, parent: LinearLayout): LinearLayout {
            if (!first) parent.addView(View(this).apply { setBackgroundColor(C.HAIR) }, lp(-1, 1))
            val r = hbox().apply { minimumHeight = dp(48) }
            r.addView(left, lp(0, -2, 1f))
            right?.let { r.addView(it) }
            parent.addView(r)
            return r
        }

        label("감지 범위")
        val rangeCard = card().apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }
        nearSeg = hbox()
        rangeCard.addView(nearSeg)
        val desc = hbox()
        rangeView = RangeView(this)
        desc.addView(rangeView, lp(dp(56), dp(56)))
        nearDesc = tv(12.5f, fReg, C.INK2).apply { lineHeight(this, 18) }
        desc.addView(nearDesc, lp(0, -2, 1f, start = 12))
        rangeCard.addView(desc, lp(top = 12))
        c.addView(rangeCard, lp(top = 8))

        label("알림 방식")
        val alertCard = card()
        fun toggle(key: String, def: Boolean) = Switch(this).apply {
            isChecked = prefs.getBoolean(key, def)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(Color.WHITE, Color.WHITE))
            trackTintList = ColorStateList(states, intArrayOf(C.OK, 0xFFC9D0DA.toInt()))
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(key, on).apply() }
        }
        row(tv(14.5f, fReg, C.INK, "화면 깜빡임"), toggle("flash", true), true, alertCard)
        row(tv(14.5f, fReg, C.INK, "진동"), toggle("vibrate", true), false, alertCard)
        val sound = vbox()
        sound.addView(tv(14.5f, fReg, C.INK, "소리"))
        sound.addView(tv(11.5f, fReg, C.INK2, "시험 중에는 끄는 것을 권장합니다"), lp(top = 1))
        row(sound, toggle("sound", false), false, alertCard).setPadding(0, dp(6), 0, dp(6))
        c.addView(alertCard, lp(top = 8))

        label("탐지기")
        val detCard = card()
        detState = tv(14.5f, fBold, C.OK)
        row(tv(14.5f, fReg, C.INK, DetectorBle.DEVICE_NAME), detState, true, detCard)
        row(tv(14.5f, fReg, C.INK, "빈 교실 다시 기억"), icon(R.drawable.ic_chev, 16, C.INK2), false, detCard).setOnClickListener {
            confirm("빈 교실을 다시 기억할까요?", "지금 주변에 있는 기기를 30초 동안 다시 기억합니다. 지금까지의 새 기기 목록은 지워집니다.", "다시 기억") { startBaseline() }
        }
        row(tv(14.5f, fReg, C.ALERT, "오늘 기록 지우기"), null, false, detCard).setOnClickListener {
            confirm("오늘 기록을 지울까요?", "기록 탭의 오늘 기록이 모두 지워지고 되돌릴 수 없습니다.", "지우기") { clearToday() }
        }
        c.addView(detCard, lp(top = 8))
        return page(c)
    }

    private fun confirm(title: String, msg: String, ok: String, action: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton(ok) { _, _ -> action() }
            .setNegativeButton("취소", null).show()
    }

    // ---------------------------------------------------------------- 전체 화면: 연결
    private fun buildConnect() = vbox().apply {
        setPadding(dp(18), 0, dp(18), dp(22))
        addView(title("탐지기를 찾고 있습니다"), lp(top = 16))
        addView(tv(13.5f, fReg, C.INK2, "탐지기 전원을 켜고 이 폰 가까이 두세요"), lp(top = 8))
        addView(centered(ScopeView(this@MainActivity, fMed).apply { mode = ScopeView.Mode.SEARCH }, 250, 26))
        val list = card()
        steps = List(3) {
            val r = hbox().apply { minimumHeight = dp(46) }
            val mark = FrameLayout(this@MainActivity)
            r.addView(mark, lp(dp(22), dp(22)))
            val t = tv(14.5f)
            r.addView(t, lp(0, -2, 1f, start = 12))
            list.addView(r)
            mark to t
        }
        addView(list, lp(top = 26))
        addView(spacer())
        addView(buttons(button("다시 찾기", Btn.WHITE) { ble.stop(); ble.start() }), lp(top = 16))
    }

    private fun setStep(i: Int, state: Int, text: String) {  // state 0 완료, 1 진행 중, 2 아직
        val (mark, t) = steps[i]
        mark.removeAllViews()
        mark.background = when (state) {
            0 -> GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(C.OK) }
            else -> GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(2), if (state == 1) C.OK else 0xFFC9D0DA.toInt()) }
        }
        if (state == 0) mark.addView(icon(R.drawable.ic_check, 14, Color.WHITE), FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        t.text = text
        t.typeface = if (state == 1) fBold else fReg
        t.setTextColor(if (state == 2) C.MUTED else C.INK)
    }

    // ---------------------------------------------------------------- 전체 화면: 빈 교실 기억
    private fun buildLearn() = vbox().apply {
        setPadding(dp(18), 0, dp(18), dp(22))
        scopeLearn = ScopeView(this@MainActivity, fMed).apply { mode = ScopeView.Mode.LEARN }
        addView(centered(scopeLearn, 300, 32))
        learnSec = tv(64f, fNum).apply { gravity = Gravity.CENTER; includeFontPadding = false }
        addView(learnSec, lp(top = 24))
        addView(tv(18f, fBold, C.INK, "빈 교실을 기억하는 중").apply { gravity = Gravity.CENTER }, lp(top = 12))
        learnCount = tv(13.5f, fReg, C.INK2).apply { gravity = Gravity.CENTER }
        addView(learnCount, lp(top = 8))
        addView(spacer())
        addView(buttons(button("취소", Btn.WHITE) {
            confirm("기억을 취소할까요?", "탐지기가 처음 상태로 돌아갑니다. 허용한 기기 목록도 지워집니다.", "취소하기") {
                ble.send("RESET")
                base = 0
                rows.clear()
                render()
            }
        }), lp(top = 16))
    }

    // ---------------------------------------------------------------- 전체 화면: 경고
    private fun buildAlert() = vbox().apply {
        val top = hbox().apply { setPadding(dp(18), 0, dp(18), 0) }
        alertTitle = tv(38f, fBold, Color.WHITE).apply { letterSpacing = -0.025f }
        top.addView(alertTitle, lp(0, -2, 1f))
        alertVib = hbox()
        alertVib.addView(icon(R.drawable.ic_vib, 16, Color.WHITE))
        alertVib.addView(tv(12.5f, fMed, Color.WHITE, "진동 중"), lp(-2, -2, start = 5))
        top.addView(alertVib)
        addView(top, lp(top = 12))
        scopeAlert = ScopeView(this@MainActivity, fMed).apply { mode = ScopeView.Mode.ALERT; dim = true; newLabel = true }
        addView(centered(scopeAlert, 250, 16))
        addView(spacer())
        val sheet = vbox().apply {
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                val r = dp(26).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            tag = "sheet"
        }
        val head = hbox()
        alertChip = FrameLayout(this@MainActivity)
        head.addView(alertChip, lp(dp(52), dp(52)))
        val txt = vbox()
        alertKind = tv(21f, fBold)
        txt.addView(alertKind)
        alertSub = tv(13.5f, fReg, C.INK2)
        txt.addView(alertSub, lp(top = 3))
        head.addView(txt, lp(0, -2, 1f, start = 14))
        sheet.addView(head)
        sheet.addView(tv(12.5f, fReg, C.INK2, "탐지기와의 거리"), lp(top = 20))
        alertDist = hbox()
        sheet.addView(alertDist, lp(top = 8))
        val zones = hbox()
        alertZones = ZONE_WORD.mapIndexed { i, w ->
            tv(12f, fReg, C.INK2, w).apply { gravity = if (i == 0) Gravity.START else if (i == 1) Gravity.CENTER else Gravity.END }.also { zones.addView(it, lp(0, -2, 1f)) }
        }
        sheet.addView(zones, lp(top = 6))
        sheet.addView(buttons(
            button("찾기", Btn.RED) { alertRow?.let { openFind(it) } },
            button("나중에", Btn.LINE) { alertRow = null; render() },
        ), lp(top = 20))
        addView(sheet)
    }

    // ---------------------------------------------------------------- 전체 화면: 찾기
    private fun buildFind() = vbox().apply {
        setPadding(dp(18), 0, dp(18), dp(22))
        val target = hbox().apply { background = box(Color.WHITE, 18); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        findChip = FrameLayout(this@MainActivity)
        target.addView(findChip, lp(dp(44), dp(44)))
        val txt = vbox()
        findKind = tv(15.5f, fBold)
        txt.addView(findKind)
        findName = tv(12.5f, fReg, C.INK2)
        txt.addView(findName, lp(top = 2))
        target.addView(txt, lp(0, -2, 1f, start = 12))
        addView(target, lp(top = 12))

        val g = FrameLayout(this@MainActivity)
        gauge = GaugeView(this@MainActivity)
        g.addView(gauge, FrameLayout.LayoutParams(dp(290), dp(290), Gravity.CENTER_HORIZONTAL))
        val mid = vbox(Gravity.CENTER)
        findWord = tv(30f, fBold, C.ALERT).apply { gravity = Gravity.CENTER; letterSpacing = -0.015f }
        mid.addView(findWord)
        findSub = tv(14f, fReg, C.INK2).apply { gravity = Gravity.CENTER }
        mid.addView(findSub, lp(-2, -2, top = 6))
        g.addView(mid, FrameLayout.LayoutParams(-1, dp(280), Gravity.CENTER_HORIZONTAL))
        g.addView(tv(12f, fReg, C.INK2, "멀다"), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { marginEnd = dp(100) })
        g.addView(tv(12f, fReg, C.INK2, "가깝다"), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { marginStart = dp(100) })
        addView(g, lp(-1, dp(282), top = 14))

        val fb = vbox().apply { background = box(Color.WHITE, 16); setPadding(dp(14), dp(12), dp(14), dp(12)) }
        val how = hbox()
        findIcon = icon(R.drawable.ic_vib, 20, C.INK)
        how.addView(findIcon)
        findHow = tv(14f, fMed)
        how.addView(findHow, lp(0, -2, 1f, start = 10))
        eq = EqView(this@MainActivity)
        how.addView(eq, lp(dp(32), dp(18)))
        fb.addView(how)
        findSeg = hbox()
        fb.addView(findSeg, lp(top = 10))
        addView(fb, lp(top = 14))
        addView(tv(13f, fReg, C.INK2, "탐지기를 들고 천천히 움직이세요").apply { gravity = Gravity.CENTER }, lp(top = 10))
        addView(spacer())
        addView(buttons(button("찾았음", Btn.NAVY) { stopFind(true) }, button("그만 찾기", Btn.WHITE) { stopFind(false) }), lp(top = 16))
    }

    // ================================================================ 화면 갱신

    private fun unacked() = rows.count { it.optInt("acked") == 0 && keyOf(it) !in pendingAllow }

    private fun render() {
        if (!::column.isInitialized) return
        val ready = bleState == DetectorBle.State.READY
        val overlay = when {
            !ready && !everConnected -> connectView
            findRow != null -> findView
            alertRow != null -> alertView
            base == 2 -> learnView
            else -> null
        }
        listOf(connectView, learnView, alertView, findView).forEach { it.visibility = if (it === overlay) View.VISIBLE else View.GONE }
        pages.forEachIndexed { i, p -> p.visibility = if (overlay == null && i == tab) View.VISIBLE else View.GONE }
        nav.visibility = if (overlay == null) View.VISIBLE else View.GONE
        navDivider.visibility = nav.visibility
        banner.visibility = if (!ready && everConnected) View.VISIBLE else View.GONE
        // 전체 화면은 아래 시스템 막대 높이만큼 띄운다 (탭 화면은 하단 탭이 그 역할)
        listOf(connectView, learnView, findView).forEach { it.setPadding(dp(18), 0, dp(18), dp(22) + bottomInset) }
        alertView.findViewWithTag<View>("sheet").setPadding(dp(18), dp(22), dp(18), dp(22) + bottomInset)

        val onRed = overlay === alertView
        column.setBackgroundColor(if (onRed) C.ALERT else C.BG)
        headerName.setTextColor(if (onRed) Color.WHITE else C.INK)
        headerIcon.imageTintList = ColorStateList.valueOf(if (onRed) Color.WHITE else C.INK)
        if (Build.VERSION.SDK_INT >= 30) {
            val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (onRed) 0 else light, light)
        }

        // 상태 알약
        val minutes = if (monitorSince > 0) ((System.currentTimeMillis() - monitorSince) / 60000).toInt() else 0
        val (pText, pColor) = when {
            !ready -> (if (everConnected) "연결 끊김" else "연결 안 됨") to 0xFF9AA3B0.toInt()
            overlay === findView -> "찾는 중" to C.ALERT
            onRed -> "새 기기 감지" to Color.WHITE
            base == 2 -> "기억하는 중" to C.OK
            base == 1 && unacked() > 0 -> "새 기기 ${unacked()}대" to C.ALERT
            base == 1 -> "감시 ${minutes}분째" to C.OK
            else -> "연결됨" to C.OK
        }
        pillText.text = pText
        pillText.setTextColor(if (onRed) Color.WHITE else C.INK)
        pillDot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(pColor) }
        pill.background = box(if (onRed) 0x33FFFFFF else Color.WHITE, 15)

        // 하단 탭
        navItems.forEachIndexed { i, (bg, ic, t) ->
            val on = i == tab
            bg.background = if (on) box(C.SEG, 15) else null
            ic.imageTintList = ColorStateList.valueOf(if (on) C.INK else C.MUTED)
            t.setTextColor(if (on) C.INK else C.MUTED)
            t.typeface = if (on) fBold else fMed
        }
        navBadge.text = "${unacked()}"
        navBadge.visibility = if (unacked() > 0) View.VISIBLE else View.GONE

        // 감시 탭
        val total = kinds.sum()
        readyBox.visibility = if (base == 1) View.GONE else View.VISIBLE
        watchBox.visibility = if (base == 1) View.VISIBLE else View.GONE
        scopeReady.update { dots = this@MainActivity.dots }
        readyText.text = if (ready) "주변 기기 ${total}대가 들립니다.\n30초 동안 듣고 원래 있던 기기로 기억합니다."
        else "탐지기와 연결되면 주변 기기가 점으로 보입니다."
        readyNear.text = "감지 범위 ${NEAR_WORD[nearIndex()]} (설정에서 변경)"
        val n = unacked()
        statusCircle.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (n > 0) C.ALERT else C.OK) }
        statusCheck.visibility = if (n > 0) View.GONE else View.VISIBLE
        statusCount.visibility = if (n > 0) View.VISIBLE else View.GONE
        statusCount.text = "$n"
        watchHead.text = if (n > 0) "새 기기 ${n}대" else "새 기기 없음"
        watchHead.setTextColor(if (n > 0) C.ALERT else C.INK)
        watchSub.text = if (n > 0) "눌러서 기기 탭에서 찾거나 허용하세요" else "지금 들리는 기기 ${total}대, 새 기기는 없습니다"
        val newDots = rows.filter { keyOf(it) !in pendingAllow }.map { it.optInt("rssi") to angleOf(it.optString("mac")) }
        scopeWatch.update { dots = this@MainActivity.dots; news = newDots }
        val counts = IntArray(GROUPS.size)
        kinds.forEachIndexed { k, c -> counts[GROUP_OF.getOrElse(k) { 7 }] += c }
        tileCounts.forEachIndexed { i, t -> t.text = "${counts[i]}" }

        renderDevices()
        renderLog()

        // 설정 탭
        fillSeg(nearSeg, NEAR_WORD.toList(), nearIndex(), true) { setNear(NEAR_STEPS[it]) }
        rangeView.step = nearIndex()
        nearDesc.text = NEAR_DESC[nearIndex()]
        detState.text = if (ready) "연결됨" else if (bleState == DetectorBle.State.IDLE) "연결 안 됨" else "연결 중"
        detState.setTextColor(if (ready) C.OK else C.MUTED)

        // 전체 화면 내용
        if (overlay === connectView) {
            val btOn = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
            when {
                !hasPermissions() -> setStep(0, 1, "블루투스 권한을 허용해 주세요")
                !btOn -> setStep(0, 1, "블루투스를 켜 주세요")
                else -> setStep(0, 0, "블루투스 켜짐")
            }
            setStep(1, if (btOn && hasPermissions()) 1 else 2, "탐지기 '${DetectorBle.DEVICE_NAME}' 찾는 중")
            setStep(2, 2, "연결되면 자동으로 넘어갑니다")
        }
        if (overlay === learnView) {
            scopeLearn.update { dots = this@MainActivity.dots; progress = (30 - this@MainActivity.left) / 30f }
            learnSec.text = SpannableString("${left}초").apply { setSpan(AbsoluteSizeSpan(20, true), length - 1, length, 0) }
            learnCount.text = "기억한 기기 ${total}대, 탐지기를 움직이지 마세요"
        }
        alertRow?.let { r ->
            alertTitle.text = "새 기기 ${n.coerceAtLeast(1)}대"
            alertVib.visibility = if (prefs.getBoolean("vibrate", true)) View.VISIBLE else View.GONE
            scopeAlert.update { dots = this@MainActivity.dots; news = listOf(r.optInt("rssi") to angleOf(r.optString("mac"))) }
            alertChip.removeAllViews()
            alertChip.addView(chip(iconOf(r), C.ALERT_TINT, C.ALERT, 52))
            alertKind.text = kindOf(r)
            alertSub.text = listOfNotNull(nameOf(r), "방금 나타남").joinToString(", ")
            val z = zoneOf(r.optInt("rssi"))
            alertDist.removeAllViews()
            alertDist.addView(dist3(z), lp())
            alertZones.forEachIndexed { i, t -> t.setTextColor(if (i == z) C.ALERT else C.INK2); t.typeface = if (i == z) fBold else fReg }
        }
        findRow?.let { r ->
            findChip.removeAllViews()
            findChip.addView(chip(iconOf(r), C.ALERT_TINT, C.ALERT))
            findKind.text = kindOf(r)
            findName.text = nameOf(r) ?: "이름 없는 기기"
            val sound = prefs.getBoolean("find_sound", false)
            findIcon.setImageResource(if (sound) R.drawable.ic_speaker else R.drawable.ic_vib)
            findHow.text = if (sound) "가까울수록 삐 소리가 빨라집니다" else "가까울수록 진동이 빨라집니다"
            fillSeg(findSeg, listOf("진동", "소리"), if (sound) 1 else 0, true) { prefs.edit().putBoolean("find_sound", it == 1).apply(); render() }
            val rssi = findRssi
            eq.running = rssi != null
            if (rssi == null) {
                gauge.level = 0f
                findWord.text = "신호 찾는 중"
                findWord.setTextColor(C.INK2)
                findSub.text = "기기 신호를 기다리고 있습니다"
            } else {
                gauge.level = ((rssi + 95) / 55f).coerceIn(0f, 1f)
                findWord.setTextColor(C.ALERT)
                findWord.text = when {
                    rssi >= -50 -> "아주 가까움"
                    rssi >= -60 -> "가까움"
                    rssi >= -72 -> "조금 떨어짐"
                    else -> "멀리 있음"
                }
                findSub.text = when {
                    rssi >= -50 -> "약 1m 안에 있습니다"
                    rssi >= -60 -> "약 2~3m 안에 있습니다"
                    rssi >= -72 -> "교실 안에 있습니다"
                    else -> "교실 밖일 수도 있습니다"
                }
            }
        }
    }

    private fun nearIndex() = NEAR_STEPS.indexOf(near).let { if (it < 0) 0 else it }

    /** 주소 → 스코프 위 각도 (같은 기기는 늘 같은 자리) */
    private fun angleOf(mac: String) = ((mac.hashCode() and 0xFFFF) / 65536f) * 360f

    // ================================================================ 장치 → 앱

    override fun onState(state: DetectorBle.State, text: String) {
        val was = bleState
        bleState = state
        if (state == DetectorBle.State.READY && was != state) {
            addLog(E_INFO, if (everConnected) "탐지기 다시 연결" else "탐지기 연결", "")
            everConnected = true
            ble.send("NEAR $near")
        }
        if (state != DetectorBle.State.READY && was == DetectorBle.State.READY) {
            addLog(E_INFO, "탐지기 연결 끊김", "휴대폰 쪽: " + dropWord(ble.lastDrop))
            findRow = null
            findRssi = null
            ui.removeCallbacks(beeper)
        }
        render()
    }

    override fun onMessage(msg: JSONObject) {
        when (msg.optString("ev")) {
            "status" -> {
                val b = msg.optInt("base")
                if (b == 1 && monitorSince == 0L) monitorSince = System.currentTimeMillis()
                if (b != 1) monitorSince = 0L
                base = b
                left = msg.optInt("left")
                if (msg.has("near")) near = msg.optInt("near")
                render()
            }
            "hello" -> {  // 연결될 때마다 옴. 탐지기가 그사이 재시작됐는지, 지난번 왜 끊겼는지 기록
                val bootAt = System.currentTimeMillis() - msg.optLong("up") * 1000
                val first = devBootAt == 0L  // 앱 켜고 첫 연결이면 지난 기록은 앱 종료 때문일 수 있어 건너뜀
                if (!first && bootAt - devBootAt > 5000) addLog(E_INFO, "탐지기가 다시 켜짐", resetWord(msg.optInt("rst")))
                devBootAt = bootAt
                if (!first && msg.optInt("bye") != 0) addLog(E_INFO, "지난 연결 끊김", "탐지기 쪽: " + dropWord(msg.optInt("bye")))
            }
            "baseline_done" -> {
                monitorSince = System.currentTimeMillis()
                addLog(E_BASE, "빈 교실 기억", "원래 있던 기기 ${kinds.sum()}대")
            }
            "sum" -> {
                val k = msg.optJSONArray("k")
                if (k != null) kinds = IntArray(k.length()) { k.optInt(it) }
                val d = msg.optString("d")
                dots = (0 until d.length / 4).map { i ->
                    val rssi = d.substring(i * 4, i * 4 + 2).toInt(16) - 128
                    val h = d.substring(i * 4 + 2, i * 4 + 4).toInt(16)
                    rssi to h / 256f * 360f
                }
                render()
            }
            "rows" -> {
                expectRows = msg.optInt("n", 0)
                incoming.clear()
                if (expectRows == 0) replaceRows(emptyList())
            }
            "row" -> if (expectRows > 0) {
                incoming.add(msg)
                if (incoming.size == expectRows) {
                    replaceRows(incoming.toList())
                    expectRows = -1
                }
            }
            "alert" -> onAlert(msg)
            "find" -> if (findRow?.let { keyOf(it) == keyOf(msg) } == true) {
                val first = findRssi == null
                findRssi = if (msg.optInt("seen") == 1) msg.optInt("rssi") else null
                if (first && findRssi != null) { ui.removeCallbacks(beeper); ui.post(beeper) }
                render()
            }
            "reset" -> { base = 0; rows.clear(); render() }
        }
    }

    private fun replaceRows(list: List<JSONObject>) {
        rows.clear()
        rows.addAll(list)
        render()
    }

    private fun onAlert(msg: JSONObject) {
        val isNew = rows.none { keyOf(it) == keyOf(msg) }
        rows.removeAll { keyOf(it) == keyOf(msg) }
        rows.add(0, msg)
        if (isNew) addLog(E_ALERT, "${shortKind(msg)} 감지", listOfNotNull(nameOf(msg), ZONE_WORD[zoneOf(msg.optInt("rssi"))]).joinToString(", "))
        if (prefs.getBoolean("vibrate", true)) vibrate(longArrayOf(0, 300, 150, 300))
        if (prefs.getBoolean("sound", false)) tone?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 700)
        if (prefs.getBoolean("flash", true) && findRow == null) {
            alertRow = msg
            render()
            // 빨강 ↔ 흰색 세 번 깜빡인 뒤 빨강으로 멈춤 (애니메이션 끄기 설정이면 건너뜀)
            ValueAnimator.ofArgb(C.ALERT, Color.WHITE).apply {
                duration = 160
                repeatCount = 5
                repeatMode = ValueAnimator.REVERSE
                addUpdateListener { if (alertRow != null) column.setBackgroundColor(it.animatedValue as Int) }
                start()
            }
        } else {
            render()
        }
    }

    // ================================================================ 감독관 동작

    private fun startBaseline() {
        ble.send("BASELINE")
        base = 2
        left = 30
        rows.clear()
        render()
    }

    private fun setNear(v: Int) {
        near = v
        prefs.edit().putInt("near", v).apply()
        ble.send("NEAR $v")
        render()
    }

    private fun openFind(r: JSONObject) {
        findRow = r
        findRssi = null
        alertRow = null
        ble.send("FIND ${r.optString("src")} ${r.optString("mac")}")
        render()
    }

    private fun stopFind(found: Boolean) {
        val r = findRow ?: return
        ble.send("FIND OFF")
        if (found) {
            ble.send("ACK ${r.optString("src")} ${r.optString("mac")}")
            rows.find { keyOf(it) == keyOf(r) }?.put("acked", 1)
            addLog(E_FOUND, "${shortKind(r)} 찾아서 확인", nameOf(r) ?: "")
        }
        findRow = null
        findRssi = null
        ui.removeCallbacks(beeper)
        render()
    }

    /** 허용: 4초 동안 되돌리기를 기다린 뒤 장치에 보낸다 */
    private fun allow(r: JSONObject) {
        val key = keyOf(r)
        val commit = Runnable {
            pendingAllow.remove(key)
            ble.send("ALLOW $key")
            rows.removeAll { keyOf(it) == key }
            addLog(E_ALLOW, "${shortKind(r)} 허용", nameOf(r) ?: "")
            render()
        }
        pendingAllow[key] = r to commit
        ui.postDelayed(commit, UNDO_MS)
        showSnack("${objJosa(shortKind(r))} 허용했습니다") {
            ui.removeCallbacks(commit)
            pendingAllow.remove(key)
            render()
        }
        render()
    }

    private val hideSnack = Runnable { snack.visibility = View.GONE }

    private fun showSnack(text: String, onUndo: () -> Unit) {
        snackText.text = text
        if (snack.childCount > 1) snack.removeViewAt(1)
        snack.addView(tv(14f, fBold, C.OK_GLOW, "되돌리기").apply {
            setPadding(dp(12), dp(12), 0, dp(12))
            setOnClickListener { onUndo(); snack.visibility = View.GONE }
        })
        snack.visibility = View.VISIBLE
        ui.removeCallbacks(hideSnack)
        ui.postDelayed(hideSnack, UNDO_MS)
    }

    // ---------------------------------------------------------------- 찾기: 진동·소리 간격
    private val beeper = object : Runnable {
        override fun run() {
            val r = findRssi ?: return
            if (prefs.getBoolean("find_sound", false)) tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 40)
            else vibrate(longArrayOf(0, 35))
            // -40dBm이면 0.08초, -90dBm이면 약 1초 간격
            ui.postDelayed(this, ((-40 - r).coerceIn(0, 50) * 18 + 80).toLong())
        }
    }

    private fun vibrate(pattern: LongArray) {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        v.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    // ================================================================ 기록 (폰에 저장, 한 줄에 JSON 하나)

    private fun addLog(type: Int, head: String, sub: String) {
        val e = Ev(System.currentTimeMillis(), type, head, sub)
        log.add(e)
        try {
            logFile.appendText(JSONObject().put("t", e.t).put("type", type).put("head", head).put("sub", sub).toString() + "\n")
        } catch (ex: Exception) {
            // 저장 실패해도 화면 기록은 남긴다
        }
        render()
    }

    private fun loadLog() {
        if (!logFile.exists()) return
        logFile.readLines().forEach { line ->
            try {
                val j = JSONObject(line)
                log.add(Ev(j.getLong("t"), j.getInt("type"), j.getString("head"), j.optString("sub")))
            } catch (e: Exception) {
            }
        }
    }

    private fun clearToday() {
        val keep = log - today().toSet()
        log.clear()
        log.addAll(keep)
        logFile.writeText(keep.joinToString("") { JSONObject().put("t", it.t).put("type", it.type).put("head", it.head).put("sub", it.sub).toString() + "\n" })
        render()
    }

    private fun shareLog() {
        val fmt = SimpleDateFormat("a h:mm", Locale.KOREAN)
        val text = "전파 탐지기 기록, " + SimpleDateFormat("yyyy년 M월 d일", Locale.KOREAN).format(Date()) + "\n\n" +
            today().joinToString("\n") { e -> "${fmt.format(Date(e.t))}  ${e.head}" + if (e.sub.isNotEmpty()) ", ${e.sub}" else "" }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }, "기록 공유하기"))
    }

    // ================================================================ 권한

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() =
        neededPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && hasPermissions()) ble.start()
        render()
    }
}

/** 블루투스 연결 끊김 코드 → 사람 말 */
private fun dropWord(c: Int) = when (c) {
    8 -> "신호 응답 없음 (거리가 멀거나 전파 간섭)"
    19 -> "상대 쪽에서 연결을 끊음"
    22 -> "이쪽에서 연결을 끊음"
    133 -> "휴대폰 블루투스 오류"
    else -> "오류 코드 $c"
}

/** ESP32 재시작 이유(esp_reset_reason) → 사람 말 */
private fun resetWord(c: Int) = when (c) {
    1 -> "전원이 끊겼다 다시 들어옴"
    3 -> "프로그램 새로 올림·재시작"
    4, 5, 6, 7 -> "프로그램 오류로 재시작"
    9 -> "전원 부족 (USB 케이블·보조배터리 확인)"
    else -> "재시작 코드 $c"
}
