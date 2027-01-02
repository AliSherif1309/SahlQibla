package com.aly.trueqibla

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Hero Qibla instrument dial:
 *  - Display-synced angular spring smoothing (60/90/120 Hz via postInvalidateOnAnimation).
 *  - Rotating N/E/S/W cardinal bezel + 5°/15°/30° tick marks.
 *  - Live 2D bubble level at the dial center using the gravity/up vector.
 *  - Shaded angular uncertainty wedge (e.g. near Makkah or in FAIR mode).
 *  - Radial lock glow when aligned & verified.
 *  - Magnet-free Sun/Moon Shadow Mode with live 3D sky-sighting pitch gauge.
 *  - Prayer-mat straightedge alignment bar when [straightedgeMode] is true.
 */
class QiblaView(context: Context) : View(context) {
    /** Target Qibla direction relative to the top of the phone (or celestial body in shadowMode), degrees clockwise. null = unknown. */
    var qiblaRel: Float? = null
    /** Current true heading of the phone (degrees clockwise from True North) used to rotate the N/E/S/W bezel. */
    var headingDeg: Float? = null
    /** Sun direction relative to the top of the phone (shown only when the sun is up). */
    var sunRel: Float? = null
    /** Moon direction relative to the top of the phone (shown only when the moon is up). */
    var moonRel: Float? = null
    /** Magnet-free Sun/Moon Shadow Mode. */
    var shadowMode: Boolean = false
    /** When [shadowMode] is true, draws the Moon crescent at top instead of the Sun. */
    var shadowBodyIsMoon: Boolean = false
    /** Arabic labels for cardinal directions (ش / ق / ج / غ). */
    var arabicLabels: Boolean = false
    /** Verified alignment lock state — renders a soft emerald radial glow. */
    var isLocked: Boolean = false
    /** Angular uncertainty wedge half-width in degrees (0 = hidden). */
    var uncertaintyDeg: Float = 0f
    /** Live 2D bubble level tilt vector normalized to ~[-1, 1] in screen coords (right+, down+). */
    var tiltX: Float = 0f
    var tiltY: Float = 0f
    var showBubbleLevel: Boolean = false
    /** Sky-sighting elevation gauge values in degrees (used in shadowMode). */
    var phonePitchDeg: Float = Float.NaN
    var targetAltDeg: Float = Float.NaN
    /** Straightedge prayer-mat alignment mode: draws a crisp horizontal rug-edge bar. */
    var straightedgeMode: Boolean = false

    var ringColor: Int = Color.parseColor("#D9D4C8")
    var arrowColor: Int = Color.parseColor("#127A52")
    var faceColor: Int = Color.parseColor("#FBFAF7")
    var tickColor: Int = Color.parseColor("#B8B2A5")
    var markerColor: Int = Color.parseColor("#1D2421")
    var northColor: Int = Color.parseColor("#E5534B")
    var cardinalColor: Int = Color.parseColor("#9AA7A1")
    /** Optional upper bound in pixels so the dial fits comfortably on shorter screens without clipping bottom controls. */
    var maxSizePx: Int = 0

    // Display-synced smoothed angles
    private var displayQibla: Float = Float.NaN
    private var displayHeading: Float = Float.NaN
    private var lastAnimNanos: Long = 0L

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#D4A63A")
    }
    private val sunRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(120, 229, 188, 84)
    }
    private var lastSunDashS = -1f
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val wedgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val arrow = Path()
    private val wedgeRect = RectF()
    private var lastDashS = -1f
    private var cachedGlowRadius = -1f
    private var cachedGlowColor = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        var s = if (h > 0) min(w, h) else w
        if (maxSizePx > 0) s = min(s, maxSizePx)
        setMeasuredDimension(s, s)
    }

    private fun shortestDelta(from: Float, to: Float): Float {
        var d = (to - from) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    private fun stepAnimation(nowNanos: Long): Boolean {
        val dt = if (lastAnimNanos == 0L) 0.016f
        else ((nowNanos - lastAnimNanos) / 1_000_000_000.0).toFloat().coerceIn(0.001f, 0.05f)
        lastAnimNanos = nowNanos
        // Critically damped exponential smoothing (~65 ms time constant)
        val alpha = 1f - kotlin.math.exp(-dt * 15f)
        var moving = false

        val tq = qiblaRel
        if (tq == null || !tq.isFinite()) {
            displayQibla = Float.NaN
        } else if (displayQibla.isNaN()) {
            displayQibla = tq
        } else {
            val dq = shortestDelta(displayQibla, tq)
            if (abs(dq) > 0.08f) {
                displayQibla += dq * alpha
                moving = true
            } else {
                displayQibla = tq
            }
        }

        val th = headingDeg
        if (th == null || !th.isFinite()) {
            displayHeading = Float.NaN
        } else if (displayHeading.isNaN()) {
            displayHeading = th
        } else {
            val dh = shortestDelta(displayHeading, th)
            if (abs(dh) > 0.08f) {
                displayHeading += dh * alpha
                moving = true
            } else {
                displayHeading = th
            }
        }
        return moving
    }

    override fun onDraw(c: Canvas) {
        val moving = stepAnimation(SystemClock.elapsedRealtimeNanos())
        val s = width / 300f          // drawing is designed on a 300 x 300 grid
        val cx = width / 2f
        val cy = height / 2f
        val faceR = 136f * s

        // Face
        fill.color = faceColor
        c.drawCircle(cx, cy, faceR, fill)

        // Subtle radial glow when verified & aligned
        if (isLocked && !shadowMode) {
            val glowColor = Color.argb(68, Color.red(arrowColor), Color.green(arrowColor), Color.blue(arrowColor))
            if (cachedGlowRadius != faceR || cachedGlowColor != glowColor) {
                glowPaint.shader = RadialGradient(
                    cx, cy, faceR,
                    intArrayOf(glowColor, Color.TRANSPARENT),
                    floatArrayOf(0.25f, 1.0f),
                    Shader.TileMode.CLAMP
                )
                cachedGlowRadius = faceR
                cachedGlowColor = glowColor
            }
            c.drawCircle(cx, cy, faceR, glowPaint)
        }

        // Outer ring
        stroke.color = ringColor
        stroke.strokeWidth = (if (isLocked) 8.5f else 7f) * s
        c.drawCircle(cx, cy, faceR, stroke)

        // Fine degree ticks (5° minor, 15° medium, 30° major) rotating with heading when available
        val bezelRot = if (!shadowMode && !displayHeading.isNaN()) -displayHeading else 0f
        c.save()
        c.rotate(bezelRot, cx, cy)
        for (a in 0 until 360 step 5) {
            val isMajor = a % 30 == 0
            val isMed = !isMajor && a % 15 == 0
            val r = Math.toRadians(a.toDouble())
            val outer = 129f * s
            val inner = when {
                isMajor -> 117f * s
                isMed -> 121f * s
                else -> 125f * s
            }
            stroke.color = if (isMajor) tickColor else Color.argb(120, Color.red(tickColor), Color.green(tickColor), Color.blue(tickColor))
            stroke.strokeWidth = (if (isMajor) 2.2f else if (isMed) 1.5f else 1.0f) * s
            c.drawLine(
                cx + (outer * sin(r)).toFloat(), cy - (outer * cos(r)).toFloat(),
                cx + (inner * sin(r)).toFloat(), cy - (inner * cos(r)).toFloat(), stroke
            )
        }

        // Cardinal letters N / E / S / W (rotating with True North)
        if (!shadowMode && !displayHeading.isNaN()) {
            val labels = if (arabicLabels) arrayOf("ش", "ق", "ج", "غ") else arrayOf("N", "E", "S", "W")
            textPaint.textSize = 13.5f * s
            val cardR = 105f * s
            for (i in 0..3) {
                val ang = i * 90.0
                val rad = Math.toRadians(ang)
                val tx = cx + (cardR * sin(rad)).toFloat()
                val ty = cy - (cardR * cos(rad)).toFloat() + 4.5f * s
                textPaint.color = if (i == 0) northColor else cardinalColor
                c.save()
                c.rotate(-bezelRot, tx, ty - 4.5f * s)
                c.drawText(labels[i], tx, ty, textPaint)
                c.restore()
            }
        }
        c.restore()

        if (straightedgeMode) {
            // Horizontal prayer-mat edge alignment bar
            val barColor = if (isLocked) arrowColor else ringColor
            stroke.color = barColor
            stroke.strokeWidth = 3f * s
            c.drawLine(cx - 110f * s, cy, cx + 110f * s, cy, stroke)
            stroke.color = Color.argb(70, Color.red(barColor), Color.green(barColor), Color.blue(barColor))
            stroke.strokeWidth = 1.5f * s
            c.drawLine(cx - 90f * s, cy - 16f * s, cx + 90f * s, cy - 16f * s, stroke)
            c.drawLine(cx - 90f * s, cy + 16f * s, cx + 90f * s, cy + 16f * s, stroke)
        }

        if (shadowMode) {
            // Dashed shadow axis from center down to 180° (opposite the celestial body)
            if (lastDashS != s) {
                dashPaint.strokeWidth = 3 * s
                dashPaint.pathEffect = DashPathEffect(floatArrayOf(8 * s, 6 * s), 0f)
                lastDashS = s
            }
            c.drawLine(cx, cy, cx, cy + 122 * s, dashPaint)
            fill.color = Color.parseColor("#D4A63A")
            c.drawCircle(cx, cy + 122 * s, 5 * s, fill)

            // Celestial body at top (0°)
            if (shadowBodyIsMoon) {
                drawMoon(c, cx, 28 * s, 12 * s)
            } else {
                drawSun(c, cx, 28 * s, 11 * s)
            }

            // Live 3D Sky-Sighting pitch gauge on the right side
            if (phonePitchDeg.isFinite() && targetAltDeg.isFinite() && targetAltDeg > 0f) {
                drawSkyPitchGauge(c, cx + 112f * s, cy, 52f * s, s)
            }
        } else {
            // "you face this way" marker at the top
            fill.color = markerColor
            arrow.reset()
            arrow.moveTo(cx, 2 * s); arrow.lineTo(cx - 9 * s, 16 * s); arrow.lineTo(cx + 9 * s, 16 * s); arrow.close()
            c.drawPath(arrow, fill)

            // the real moon, as a sanity check
            moonRel?.let { a ->
                c.save()
                c.rotate(a, cx, cy)
                drawMoon(c, cx, 30 * s, 9 * s)
                c.restore()
            }

            // the real sun, as a sanity check (crisp golden disc + sunbeams + subtle dashed radial ray)
            sunRel?.let { a ->
                c.save()
                c.rotate(a, cx, cy)
                if (lastSunDashS != s) {
                    sunRayPaint.strokeWidth = 1.8f * s
                    sunRayPaint.pathEffect = DashPathEffect(floatArrayOf(5 * s, 5 * s), 0f)
                    lastSunDashS = s
                }
                c.drawLine(cx, cy - 22f * s, cx, 46f * s, sunRayPaint)
                drawSun(c, cx, 30 * s, 8.2f * s)
                c.restore()
            }
        }

        // Shaded angular uncertainty wedge + Qibla arrow + Kaaba
        if (!displayQibla.isNaN()) {
            val a = displayQibla
            if (uncertaintyDeg >= 2f) {
                val half = uncertaintyDeg.coerceAtMost(45f)
                wedgePaint.color = Color.argb(46, Color.red(arrowColor), Color.green(arrowColor), Color.blue(arrowColor))
                val wr = 114f * s
                wedgeRect.set(cx - wr, cy - wr, cx + wr, cy + wr)
                c.drawArc(wedgeRect, -90f + a - half, half * 2f, true, wedgePaint)
            }

            c.save()
            c.rotate(a, cx, cy)
            fill.color = arrowColor
            arrow.reset()
            arrow.moveTo(150 * s, 62 * s)
            arrow.lineTo(176 * s, 106 * s); arrow.lineTo(160 * s, 106 * s); arrow.lineTo(160 * s, 200 * s)
            arrow.lineTo(140 * s, 200 * s); arrow.lineTo(140 * s, 106 * s); arrow.lineTo(124 * s, 106 * s)
            arrow.close()
            c.drawPath(arrow, fill)
            // Kaaba cube icon at arrow tip
            fill.color = Color.parseColor("#111111")
            c.drawRoundRect(133 * s, 23 * s, 167 * s, 57 * s, 3 * s, 3 * s, fill)
            fill.color = Color.parseColor("#D4A63A")
            c.drawRect(133 * s, 32 * s, 167 * s, 38 * s, fill)
            c.restore()
        }

        // Live 2D bubble level at center (shows how to keep phone flat)
        if (showBubbleLevel && !shadowMode) {
            val ringR = 20f * s
            stroke.color = Color.argb(95, Color.red(cardinalColor), Color.green(cardinalColor), Color.blue(cardinalColor))
            stroke.strokeWidth = 1.4f * s
            c.drawCircle(cx, cy, ringR, stroke)

            val mag = hypot(tiltX, tiltY)
            val clampedX = if (mag > 1f) tiltX / mag else tiltX
            val clampedY = if (mag > 1f) tiltY / mag else tiltY
            val bx = cx + clampedX * (ringR - 4.5f * s)
            val by = cy + clampedY * (ringR - 4.5f * s)
            val flat = mag < 0.22f
            fill.color = if (flat) Color.parseColor("#1FD199") else Color.parseColor("#E5BC54")
            c.drawCircle(bx, by, (if (flat) 5.2f else 4.2f) * s, fill)
        }

        if (moving) postInvalidateOnAnimation()
    }

    private fun drawSkyPitchGauge(c: Canvas, x: Float, cy: Float, halfH: Float, s: Float) {
        val top = cy - halfH
        val bot = cy + halfH
        stroke.color = Color.argb(110, 154, 167, 161)
        stroke.strokeWidth = 4f * s
        stroke.strokeCap = Paint.Cap.ROUND
        c.drawLine(x, top, x, bot, stroke)

        val targetFrac = (targetAltDeg / 90f).coerceIn(0f, 1f)
        val targetY = bot - targetFrac * (halfH * 2f)
        val pitchFrac = (phonePitchDeg / 90f).coerceIn(0f, 1f)
        val pitchY = bot - pitchFrac * (halfH * 2f)
        val aligned = abs(phonePitchDeg - targetAltDeg) <= 5f

        // Target altitude tick
        stroke.color = Color.parseColor("#E5BC54")
        stroke.strokeWidth = 2.5f * s
        c.drawLine(x - 9f * s, targetY, x + 9f * s, targetY, stroke)

        // Current phone pitch dot
        fill.color = if (aligned) Color.parseColor("#1FD199") else Color.parseColor("#E5BC54")
        c.drawCircle(x, pitchY, (if (aligned) 6.5f else 5f) * s, fill)
    }

    private fun drawSun(c: Canvas, x: Float, y: Float, r: Float) {
        fill.color = Color.parseColor("#F2B01E")
        c.drawCircle(x, y, r, fill)
        stroke.color = Color.parseColor("#F2B01E")
        stroke.strokeWidth = r * 0.2f
        for (i in 0 until 8) {
            val a = Math.toRadians(i * 45.0)
            c.drawLine(
                x + (r * 1.25f * sin(a)).toFloat(), y - (r * 1.25f * cos(a)).toFloat(),
                x + (r * 1.65f * sin(a)).toFloat(), y - (r * 1.65f * cos(a)).toFloat(), stroke
            )
        }
    }

    private fun drawMoon(c: Canvas, x: Float, y: Float, r: Float) {
        fill.color = Color.parseColor("#D4AF37")
        c.drawCircle(x, y, r, fill)
        fill.color = faceColor
        c.drawCircle(x + r * 0.42f, y - r * 0.22f, r * 0.85f, fill)
    }
}

/** Horizontal "field quality" meter: how closely the measured magnetic field matches Earth's field here. */
class MeterView(context: Context) : View(context) {
    var fraction: Float = 0f
    var barColor: Int = Color.GRAY
    var trackColor: Int = Color.parseColor("#E3DED3")
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (12 * resources.displayMetrics.density).toInt())
    }

    override fun onDraw(c: Canvas) {
        val r = height / 2f
        p.color = trackColor
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, p)
        p.color = barColor
        val w = (width * fraction.coerceIn(0.03f, 1f))
        c.drawRoundRect(0f, 0f, w, height.toFloat(), r, r, p)
    }
}
