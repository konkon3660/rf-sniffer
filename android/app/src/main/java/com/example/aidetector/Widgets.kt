package com.example.aidetector

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** 디자인 색 (캔버스 '앱 UX' 페이지와 같은 값) */
object C {
    val BG = 0xFFEEF0F3.toInt()
    val INK = 0xFF13203A.toInt()        // 글자·스코프 바탕
    val INK2 = 0xFF5C6779.toInt()       // 보조 글자
    val MUTED = 0xFF8A94A3.toInt()      // 꺼진 탭
    val HAIR = 0xFFD5DAE1.toInt()       // 구분선
    val SEG = 0xFFE2E7EF.toInt()        // 선택 칸 바탕
    val OK = 0xFF00A38C.toInt()         // 정상
    val OK_GLOW = 0xFF4FE3C9.toInt()    // 스코프 위 청록
    val ALERT = 0xFFFF4D2E.toInt()      // 새 기기
    val ALERT_TINT = 0xFFFFE7E1.toInt()
    val DOT = 0xFFB9C6DA.toInt()        // 원래 있던 기기 점
    val SCOPE_CENTER = 0xFF22314F.toInt()
}

/** 신호 세기 → 거리 구간: 0 바로 옆, 1 교실 안, 2 복도. 스코프 고리와 같은 기준. */
fun zoneOf(rssi: Int) = when {
    rssi >= -55 -> 0
    rssi >= -75 -> 1
    else -> 2
}
val ZONE_WORD = arrayOf("바로 옆", "교실 안", "복도")

/** 신호 세기 → 스코프 반지름 (300 기준 좌표). 고리: 48 바로 옆, 96 교실 안, 132 복도 */
fun scopeRadius(rssi: Int): Float {
    fun lerp(v: Int, a: Int, b: Int, ra: Float, rb: Float) = ra + (rb - ra) * (v - a).toFloat() / (b - a)
    return when {
        rssi >= -55 -> lerp(rssi.coerceAtMost(-30), -30, -55, 10f, 44f)
        rssi >= -75 -> lerp(rssi, -55, -75, 54f, 92f)
        else -> lerp(rssi.coerceAtLeast(-100), -75, -100, 100f, 128f)
    }
}

private fun animating(v: View) = ValueAnimator.areAnimatorsEnabled() && v.isShown

/**
 * 남색 원형 스코프: 가운데 탐지기, 거리 고리 셋, 테두리 눈금, 기기 점.
 * IDLE·WATCH·SEARCH는 파동이 퍼지고, LEARN은 훑는 빛이 돌며 눈금이 진행률만큼 켜진다. 새 기기 점은 맥동한다.
 */
class ScopeView(ctx: Context, private val font: Typeface) : View(ctx) {
    enum class Mode { IDLE, SEARCH, LEARN, WATCH, ALERT }

    var mode = Mode.IDLE
    var progress = 0f                                   // LEARN: 0..1
    var dots: List<Pair<Int, Float>> = emptyList()      // (rssi, 각도°)
    var news: List<Pair<Int, Float>> = emptyList()      // 새 기기 (빨강)
    var showLabels = true
    var showTicks = true
    var dim = false
    var newLabel = false

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = font }
    private val icon = ctx.getDrawable(R.drawable.ic_detector)!!.mutate().apply { setTint(Color.WHITE) }
    private val sweepBox = RectF(18f, 18f, 282f, 282f)

    fun update(block: ScopeView.() -> Unit) { block(); invalidate() }

    override fun onDraw(c: Canvas) {
        val t = SystemClock.uptimeMillis()
        val anim = animating(this)
        c.save()
        c.scale(width / 300f, height / 300f)

        p.style = Paint.Style.FILL
        p.color = C.INK
        c.drawCircle(150f, 150f, 149f, p)

        if (showTicks) for (i in 0 until 72) {
            val long = i % 6 == 0
            val lit = mode == Mode.LEARN && i < 72 * progress
            val a = (i * 5 - 90) * PI / 180
            val r1 = if (long) 135f else 139f
            p.color = if (lit) C.OK_GLOW else Color.WHITE
            p.alpha = if (lit) 255 else if (long) 115 else 46
            p.strokeWidth = if (long || lit) 1.6f else 1f
            c.drawLine(150 + r1 * cos(a).toFloat(), 150 + r1 * sin(a).toFloat(), 150 + 145 * cos(a).toFloat(), 150 + 145 * sin(a).toFloat(), p)
        }

        p.style = Paint.Style.STROKE
        p.strokeWidth = 1f
        p.color = Color.WHITE
        p.alpha = 36
        for (r in floatArrayOf(48f, 96f, 132f)) c.drawCircle(150f, 150f, r, p)
        if (showLabels) {
            txt.textSize = 9.5f
            txt.color = Color.WHITE
            txt.alpha = 128
            for ((i, r) in floatArrayOf(48f, 96f, 132f).withIndex()) c.drawText(ZONE_WORD[i], 150f, 150f - r + 14f, txt)
        }

        if (mode == Mode.LEARN) {
            c.save()
            c.rotate(if (anim) (t % 3500) / 3500f * 360f else 0f, 150f, 150f)
            p.style = Paint.Style.FILL
            p.color = C.OK_GLOW
            p.alpha = 41
            c.drawArc(sweepBox, -90f, 45f, true, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1.6f
            p.alpha = 255
            c.drawLine(150f, 150f, 150f + 132 * cos(-PI / 4).toFloat(), 150f + 132 * sin(-PI / 4).toFloat(), p)
            c.restore()
        }
        if (anim && (mode == Mode.IDLE || mode == Mode.WATCH || mode == Mode.SEARCH)) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1.5f
            p.color = C.OK_GLOW
            for (k in 0 until if (mode == Mode.IDLE) 1 else 2) {
                val ph = ((t + k * 1600) % 3200) / 3200f
                p.alpha = (204 * (1 - ph)).roundToInt()
                c.drawCircle(150f, 150f, 132f * (0.1f + 0.9f * ph), p)
            }
        }

        p.style = Paint.Style.FILL
        val learned = (dots.size * 0.8f).toInt()  // 기억하는 중: 훑고 지나간 점은 청록
        for ((i, d) in dots.withIndex()) {
            val r = scopeRadius(d.first)
            val a = d.second * PI / 180
            p.color = if (mode == Mode.LEARN && i < learned) C.OK_GLOW else C.DOT
            p.alpha = if (dim) 90 else if (mode == Mode.IDLE) 140 else 217
            c.drawCircle(150 + r * cos(a).toFloat(), 150 + r * sin(a).toFloat(), 2.6f, p)
        }

        for ((i, d) in news.withIndex()) {
            val r = scopeRadius(d.first)
            val a = d.second * PI / 180
            val x = 150 + r * cos(a).toFloat()
            val y = 150 + r * sin(a).toFloat()
            if (anim) {
                val ph = (t % 1300) / 1300f
                p.style = Paint.Style.FILL
                p.color = C.ALERT
                p.alpha = (230 * (1 - ph)).roundToInt()
                c.drawCircle(x, y, 6f * (1 + 2.4f * ph), p)
            }
            p.alpha = 255
            p.color = C.ALERT
            c.drawCircle(x, y, 6.5f, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = 2f
            p.color = Color.WHITE
            c.drawCircle(x, y, 6.5f, p)
            if (newLabel && i == 0) {
                txt.textSize = 11f
                txt.alpha = 255
                val w = txt.measureText("새 기기") + 20
                p.style = Paint.Style.FILL
                c.drawRoundRect(x + 12, y - 11, x + 12 + w, y + 11, 11f, 11f, p)
                txt.color = C.ALERT
                c.drawText("새 기기", x + 12 + w / 2, y + 4, txt)
            }
        }

        p.style = Paint.Style.FILL
        p.color = C.SCOPE_CENTER
        p.alpha = 255
        c.drawCircle(150f, 150f, 17f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1f
        p.color = Color.WHITE
        p.alpha = 89
        c.drawCircle(150f, 150f, 17f, p)
        icon.setBounds(139, 139, 161, 161)
        icon.draw(c)
        c.restore()

        if (anim && mode != Mode.ALERT || anim && news.isNotEmpty()) postInvalidateOnAnimation()
    }
}

/** 찾기 화면의 원형 계기: 270° 눈금 40개, level(0..1)만큼 빨갛게 켜짐 */
class GaugeView(ctx: Context) : View(ctx) {
    var level = 0f
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 5f; strokeCap = Paint.Cap.ROUND }

    override fun onDraw(c: Canvas) {
        c.save()
        c.scale(width / 300f, height / 300f)
        val lit = (level * 40).roundToInt()
        for (i in 0 until 40) {
            val a = (135 + i * 270.0 / 39) * PI / 180
            if (i < lit) {
                p.color = C.ALERT
                p.alpha = ((0.35f + 0.65f * i / 39) * 255).roundToInt()
            } else {
                p.color = C.HAIR
                p.alpha = 255
            }
            c.drawLine(150 + 112 * cos(a).toFloat(), 150 + 112 * sin(a).toFloat(), 150 + 134 * cos(a).toFloat(), 150 + 134 * sin(a).toFloat(), p)
        }
        c.restore()
    }
}

/** 소리·진동이 나는 중임을 보여주는 작은 막대 5개 */
class EqView(ctx: Context) : View(ctx) {
    var running = false
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = C.ALERT }
    private val delays = floatArrayOf(0f, .15f, .3f, .1f, .25f)

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val t = SystemClock.uptimeMillis() / 1000f
        for (k in 0 until 5) {
            val amp = if (running && ValueAnimator.areAnimatorsEnabled()) abs(sin((t / 0.5f + delays[k]) * PI.toFloat())) else 0.3f
            val h = height * (0.3f + 0.7f * amp)
            val x = k * 7 * d
            c.drawRoundRect(x, height - h, x + 4 * d, height.toFloat(), 2 * d, 2 * d, p)
        }
        if (running && animating(this)) postInvalidateOnAnimation()
    }
}

/** 설정의 감지 범위 그림: 남색 원 안에 고른 범위만큼 빨간 원 */
class RangeView(ctx: Context) : View(ctx) {
    var step = 3  // 0 넓게 … 3 바로 옆
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        c.save()
        c.scale(width / 56f, height / 56f)
        p.style = Paint.Style.FILL
        p.color = C.INK
        c.drawCircle(28f, 28f, 27f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1f
        p.color = Color.WHITE
        p.alpha = 51
        c.drawCircle(28f, 28f, 17f, p)
        c.drawCircle(28f, 28f, 24f, p)
        val r = floatArrayOf(24f, 17f, 13f, 9f)[step]
        p.style = Paint.Style.FILL
        p.color = C.ALERT
        p.alpha = 90
        c.drawCircle(28f, 28f, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.5f
        p.alpha = 255
        c.drawCircle(28f, 28f, r, p)
        p.style = Paint.Style.FILL
        p.color = Color.WHITE
        c.drawCircle(28f, 28f, 3f, p)
        c.restore()
    }
}
