package com.example.aidetector

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/**
 * 감독관용 화면 하나짜리 앱.
 * - 장치(AI-Detector)와 자동 연결
 * - 상태 줄(주변 기기 수, 기준선 상태)
 * - 경고 목록: 누르면 "찾기" 또는 "허용"
 * - 새 경고가 오면 휴대폰 진동
 *
 * 화면은 코드로 만든다(레이아웃 XML 없이 이 파일 하나만 넣으면 되도록).
 */
class MainActivity : Activity(), DetectorBle.Listener {

    private lateinit var ble: DetectorBle

    private lateinit var connText: TextView
    private lateinit var statusText: TextView
    private lateinit var baseText: TextView
    private lateinit var listBox: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var findBox: LinearLayout
    private lateinit var findTitle: TextView
    private lateinit var findValue: TextView
    private lateinit var findBar: ProgressBar
    private lateinit var connectBtn: Button

    // 장치가 보내는 목록: {"ev":"rows","n":k} 뒤에 {"ev":"row"} k줄
    private val shown = mutableListOf<JSONObject>()
    private val incoming = mutableListOf<JSONObject>()
    private var expectRows = -1

    private var findMac: String? = null
    private var findSrc: String? = null

    companion object {
        private const val REQ_PERMS = 1

        val WHY_KO = mapOf(
            "BLE_NEW" to "블루투스", "WIFI_DEV" to "와이파이", "PERSONAL" to "휴대기기",
            "HOTSPOT" to "핫스팟", "TX" to "전송중", "P2P" to "직접연결", "GLASSES" to "AI안경?",
        )

        fun distanceWord(rssi: Int) = when {
            rssi >= -55 -> "아주 가까움"
            rssi >= -67 -> "가까움"
            rssi >= -80 -> "보통"
            else -> "멀다"
        }
    }

    // ================================================================ 화면

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // 시험 중 화면 꺼짐 방지
        ble = DetectorBle(this, this)
        setContentView(buildUi())
        if (hasPermissions()) ble.start() else requestPermissions(neededPermissions(), REQ_PERMS)
    }

    override fun onDestroy() {
        ble.stop()
        super.onDestroy()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(size: Float, bold: Boolean = false): TextView = TextView(this).apply {
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        // Android 15+에서 targetSdk 35 이상이면 화면이 상태바·내비게이션바 뒤까지 그려진다.
        // 시스템 바만큼 여백을 더해 목록 아래쪽이 가려지지 않게 한다.
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(dp(16) + bars.left, dp(16) + bars.top, dp(16) + bars.right, dp(16) + bars.bottom)
            }
            insets
        }
        connText = text(16f, bold = true).also { root.addView(it) }
        statusText = text(15f).also { root.addView(it) }
        baseText = text(14f).also { root.addView(it) }

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        connectBtn = button("연결") {
            if (ble.state == DetectorBle.State.IDLE) {
                if (hasPermissions()) ble.start() else requestPermissions(neededPermissions(), REQ_PERMS)
            } else ble.stop()
        }
        row1.addView(connectBtn)
        row1.addView(button("기준선 30초") {
            AlertDialog.Builder(this)
                .setMessage("빈 교실(학생 입장 전)에서 30초 동안 주변 신호를 기록합니다. 시작할까요?")
                .setPositiveButton("시작") { _, _ -> ble.send("BASELINE") }
                .setNegativeButton("취소", null).show()
        })
        root.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(button("경고 확인") { ble.send("ACK") })
        row2.addView(button("초기화") {
            AlertDialog.Builder(this)
                .setMessage("기준선, 허용 목록, 기록을 모두 지웁니다.")
                .setPositiveButton("지우기") { _, _ -> ble.send("RESET") }
                .setNegativeButton("취소", null).show()
        })
        root.addView(row2)

        // 찾기 패널 (평소엔 숨김)
        findBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(0xFFE3F2FD.toInt())
            visibility = View.GONE
        }
        findTitle = text(15f, bold = true).also { findBox.addView(it) }
        findValue = text(28f, bold = true).apply { gravity = Gravity.CENTER }.also { findBox.addView(it) }
        findBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 60 }
        findBox.addView(findBar)
        findBox.addView(Button(this).apply {
            text = "찾기 끝"
            setOnClickListener { ble.send("FIND OFF"); hideFind() }
        })
        root.addView(findBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        root.addView(text(14f, bold = true).apply { text = "경고 목록 (누르면 찾기/허용)"; setPadding(0, dp(12), 0, dp(4)) })
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        emptyText = text(14f).apply { text = "경고 없음" }
        listBox.addView(emptyText)
        root.addView(ScrollView(this).apply { addView(listBox) }, LinearLayout.LayoutParams(-1, 0, 1f))

        connText.text = "연결 안 됨"
        return root
    }

    // ================================================================ 장치 → 앱

    override fun onState(state: DetectorBle.State, text: String) {
        connText.text = text
        connText.setTextColor(if (state == DetectorBle.State.READY) 0xFF2E7D32.toInt() else Color.DKGRAY)
        connectBtn.text = if (state == DetectorBle.State.IDLE) "연결" else "끊기"
        if (state != DetectorBle.State.READY) hideFind()
    }

    override fun onMessage(msg: JSONObject) {
        when (msg.optString("ev")) {
            "status" -> showStatus(msg)
            "rows" -> {
                expectRows = msg.optInt("n", 0)
                incoming.clear()
                if (expectRows == 0) replaceList(emptyList())
            }
            "row" -> if (expectRows > 0) {
                incoming.add(msg)
                if (incoming.size == expectRows) {
                    replaceList(incoming.toList())
                    expectRows = -1
                }
            }
            "alert" -> {
                vibrate(msg.optInt("sev"))
                shown.removeAll { it.optString("mac") == msg.optString("mac") && it.optString("src") == msg.optString("src") }
                shown.add(0, msg)
                drawList()
            }
            "find" -> showFind(msg)
            "baseline_start" -> baseText.text = "기준선 기록 중…"
            "baseline_done" -> baseText.text = "기준선 기록 완료"
            "err" -> AlertDialog.Builder(this).setMessage("장치 응답: ${msg.optString("cmd")}").setPositiveButton("확인", null).show()
        }
    }

    private fun showStatus(m: JSONObject) {
        statusText.text = "블루투스 ${m.optInt("ble")}  ·  와이파이 ${m.optInt("wifi")}  ·  경고 ${m.optInt("alerts")}"
        baseText.text = when (m.optInt("base")) {
            2 -> "기준선 기록 중 — 남은 ${m.optInt("left")}초 (학생 입장 전)"
            1 -> "기준선 있음"
            else -> "기준선 없음 — 빈 교실에서 [기준선 30초]를 누르세요"
        }
    }

    private fun replaceList(rows: List<JSONObject>) {
        shown.clear()
        shown.addAll(rows)
        drawList()
    }

    private fun drawList() {
        listBox.removeAllViews()
        if (shown.isEmpty()) {
            listBox.addView(emptyText)
            return
        }
        for (r in shown) {
            val sev = r.optInt("sev")
            val src = r.optString("src")
            val why = WHY_KO[r.optString("why")] ?: r.optString("why")
            val label = r.optString("label")
            val line1 = "[$why] ${if (src == "ble") "블루투스" else "와이파이 ${r.optInt("ch")}ch"} · ${r.optInt("rssi")} dBm" +
                (if (label.isNotEmpty()) " · $label" else "") + (if (r.optInt("acked") == 1) " · 확인함" else "")
            val line2 = "${r.optString("mac")} · ${r.optInt("age")}초 전" +
                (if (r.optInt("rate") > 0) " · ${r.optInt("rate")}프레임/초" else "")
            val tv = text(15f).apply {
                text = "$line1\n$line2"
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setBackgroundColor(
                    when (sev) { 3 -> 0xFFFFEBEE.toInt(); 2 -> 0xFFFFF3E0.toInt(); else -> 0xFFF5F5F5.toInt() }
                )
                alpha = if (r.optInt("live", 1) == 1) 1f else 0.5f
                setOnClickListener { askAction(r) }
            }
            listBox.addView(tv, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
    }

    private fun askAction(r: JSONObject) {
        val src = r.optString("src")
        val mac = r.optString("mac")
        AlertDialog.Builder(this)
            .setTitle("${WHY_KO[r.optString("why")] ?: ""} · $mac")
            .setItems(arrayOf("이 기기 찾기 (신호 세기 보기)", "허용 (이 기기는 경고 안 함)")) { _, which ->
                if (which == 0) {
                    ble.send("FIND $src $mac")
                    findSrc = src
                    findMac = mac
                    findTitle.text = "찾는 중: ${WHY_KO[r.optString("why")] ?: ""} · ${if (src == "ble") "블루투스" else "와이파이"}\n$mac"
                    findValue.text = "…"
                    findBar.progress = 0
                    findBox.visibility = View.VISIBLE
                } else {
                    ble.send("ALLOW $src $mac")
                    shown.removeAll { it.optString("mac") == mac && it.optString("src") == src }
                    drawList()
                }
            }
            .setNegativeButton("닫기", null).show()
    }

    private fun showFind(m: JSONObject) {
        if (m.optString("mac") != findMac) return
        if (m.optInt("seen") == 0) {
            findValue.text = "신호 없음"
            findBar.progress = 0
            return
        }
        val rssi = m.optInt("rssi")
        findValue.text = "${distanceWord(rssi)}  ($rssi dBm)"
        findBar.progress = (rssi + 100).coerceIn(0, 60) // -100 → 0, -40 → 60
    }

    private fun hideFind() {
        findMac = null
        findSrc = null
        findBox.visibility = View.GONE
    }

    // ================================================================ 진동

    private fun vibrate(sev: Int) {
        if (sev < 2) return
        val ms = if (sev >= 3) 600L else 250L
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    // ================================================================ 권한

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() =
        neededPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (hasPermissions()) ble.start()
        else connText.text = "블루투스 권한이 필요해요 (설정 > 앱 > 권한)"
    }
}
