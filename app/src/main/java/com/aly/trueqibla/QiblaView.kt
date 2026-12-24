package com.aly.trueqibla

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The big dial: ring, "you face" marker, Qibla arrow with Kaaba, and the real sun/moon on the ring.
 * In [shadowMode], the top of the dial represents the celestial body (Sun or Moon) and the bottom
 * represents its cast shadow, so aligning the phone with the real sky/shadow gives an exact
 * magnet-free Qibla bearing.
 */
class QiblaView(context: Context) : View(context) {
    /** Qibla direction relative to the top of the phone (or celestial body in shadowMode), degrees clockwise. null = unknown. */
    var qiblaRel: Float? = null
    /** Sun direction relative to the top of the phone (shown only when the sun is up). */
    var sunRel: Float? = null
    /** Moon direction relative to the top of the phone (shown only when the moon is up). */
    var moonRel: Float? = null
    /** Magnet-free Sun/Moon Shadow Mode. */
    var shadowMode: Boolean = false
    /** When [shadowMode] is true, draws the Moon crescent at top instead of the Sun. */
    var shadowBodyIsMoon: Boolean = false

    var ringColor: Int = Color.parseColor("#D9D4C8")
    var arrowColor: Int = Color.parseColor("#127A52")
    var faceColor: Int = Color.parseColor("#FBFAF7")
    var tickColor: Int = Color.parseColor("#B8B2A5")
    var markerColor: Int = Color.parseColor("#1D2421")
    /** Optional upper bound in pixels so the dial fits comfortably on shorter screens without clipping bottom controls. */
    var maxSizePx: Int = 0

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#D4A63A")
    }
    private val arrow = Path()
    private var lastDashS = -1f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        var s = if (h > 0) min(w, h) else w
        if (maxSizePx > 0) s = min(s, maxSizePx)
        setMeasuredDimension(s, s)
    }

    override fun onDraw(c: Canvas) {
        val s = width / 300f          // drawing is designed on a 300 x 300 grid
        val cx = width / 2f
        val cy = height / 2f

        // face + ring
        fill.color = faceColor
        c.drawCircle(cx, cy, 136 * s, fill)
        stroke.color = ringColor
        stroke.strokeWidth = 7 * s
        c.drawCircle(cx, cy, 136 * s, stroke)

        // small ticks every 30°
        stroke.color = tickColor
        stroke.strokeWidth = 2 * s
        for (a in 0 until 360 step 30) {
            val r = Math.toRadians(a.toDouble())
            c.drawLine(
                cx + (128 * s * sin(r)).toFloat(), cy - (128 * s * cos(r)).toFloat(),
                cx + (118 * s * sin(r)).toFloat(), cy - (118 * s * cos(r)).toFloat(), stroke
            )
        }

        if (shadowMode) {
            // Dashed shadow axis from center down to 180° (opposite the celestial body)
            if (lastDashS != s) {
                dashPaint.strokeWidth = 3 * s
                dashPaint.pathEffect = DashPathEffect(floatArrayOf(8 * s, 6 * s), 0f)
                lastDashS = s
            }
            c.drawLine(cx, cy, cx, cy + 124 * s, dashPaint)
            fill.color = Color.parseColor("#D4A63A")
            c.drawCircle(cx, cy + 124 * s, 5 * s, fill)

            // Celestial body at top (0°)
            if (shadowBodyIsMoon) {
                drawMoon(c, cx, 28 * s, 12 * s)
            } else {
                drawSun(c, cx, 28 * s, 11 * s)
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

            // the real sun, as a sanity check
            sunRel?.let { a ->
                c.save()
                c.rotate(a, cx, cy)
                fill.color = Color.parseColor("#F2B01E")
                c.drawCircle(cx, 30 * s, 10 * s, fill)
                c.restore()
            }
        }

        // Qibla arrow + Kaaba
        qiblaRel?.let { a ->
            c.save()
            c.rotate(a, cx, cy)
            fill.color = arrowColor
            arrow.reset()
            arrow.moveTo(150 * s, 62 * s)
            arrow.lineTo(176 * s, 106 * s); arrow.lineTo(160 * s, 106 * s); arrow.lineTo(160 * s, 200 * s)
            arrow.lineTo(140 * s, 200 * s); arrow.lineTo(140 * s, 106 * s); arrow.lineTo(124 * s, 106 * s)
            arrow.close()
            c.drawPath(arrow, fill)
            fill.color = Color.parseColor("#111111")
            c.drawRoundRect(133 * s, 23 * s, 167 * s, 57 * s, 3 * s, 3 * s, fill)
            fill.color = Color.parseColor("#D4A63A")
            c.drawRect(133 * s, 32 * s, 167 * s, 38 * s, fill)
            c.restore()
        }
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
        setMeasuredDimension(w, (14 * resources.displayMetrics.density).toInt())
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
