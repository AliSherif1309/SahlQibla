package com.aly.trueqibla

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.View
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Expandable calibration & magnetic interference helper:
 * 1. Animated Figure-8 (∞) path showing how to wave the phone to calibrate.
 * 2. Live µT vs expected Earth magnetic field bar with a ±7% green band.
 */
class CalibrationView(context: Context) : View(context) {
    private var measuredUt = Double.NaN
    private var expectedUt = Double.NaN
    private var measuredDip = Double.NaN
    private var expectedDip = Double.NaN
    private var magAcc = SensorManager.SENSOR_STATUS_UNRELIABLE
    private var rotAcc = SensorManager.SENSOR_STATUS_UNRELIABLE
    private var arabic = false
    private var dark = false

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val fig8Path = Path()
    private var builtW = 0f

    fun update(
        measuredUt: Double,
        expectedUt: Double,
        measuredDip: Double,
        expectedDip: Double,
        magAcc: Int,
        rotAcc: Int,
        arabic: Boolean,
        dark: Boolean
    ) {
        this.measuredUt = measuredUt
        this.expectedUt = expectedUt
        this.measuredDip = measuredDip
        this.expectedDip = expectedDip
        this.magAcc = magAcc
        this.rotAcc = rotAcc
        this.arabic = arabic
        this.dark = dark
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (164 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val d = resources.displayMetrics.density

        val green = Color.parseColor(if (dark) "#3CC88F" else "#127A52")
        val gold = Color.parseColor("#D4AF37")
        val red = Color.parseColor(if (dark) "#EF7B7B" else "#B23A3A")
        val track = Color.parseColor(if (dark) "#2A3531" else "#D9D4C8")
        val ink = Color.parseColor(if (dark) "#E9EEEB" else "#1D2421")
        val muted = Color.parseColor(if (dark) "#9AA7A1" else "#68716C")

        val cx = w / 2f
        val figY = 44f * d
        val rx = 68f * d
        val ry = 24f * d

        if (builtW != w) {
            fig8Path.reset()
            for (i in 0..72) {
                val t = (i / 72.0) * 2.0 * PI
                val x = cx + (rx * sin(t)).toFloat()
                val y = figY + (ry * sin(2.0 * t)).toFloat()
                if (i == 0) fig8Path.moveTo(x, y) else fig8Path.lineTo(x, y)
            }
            fig8Path.close()
            builtW = w
        }

        // Figure-8 track
        stroke.color = track
        stroke.strokeWidth = 4f * d
        c.drawPath(fig8Path, stroke)

        // Animated phone dot on the Figure-8
        val phase = ((SystemClock.uptimeMillis() % 2800L) / 2800.0) * 2.0 * PI
        val dotX = cx + (rx * sin(phase)).toFloat()
        val dotY = figY + (ry * sin(2.0 * phase)).toFloat()
        fill.color = gold
        c.drawCircle(dotX, dotY, 7.5f * d, fill)
        fill.color = green
        c.drawCircle(dotX, dotY, 4f * d, fill)

        // Instruction text
        text.color = ink
        text.textSize = 12.5f * d
        c.drawText(
            if (arabic) "حرّك الهاتف ببطء على شكل الرقم 8 بعيدًا عن المعادن"
            else "Wave phone slowly in a figure-8 away from metal",
            cx, 84f * d, text
        )

        // Live µT vs expected Earth field scale (0 .. 2 * expected)
        val barLeft = 18f * d
        val barRight = w - 18f * d
        val barW = (barRight - barLeft).coerceAtLeast(1f)
        val barTop = 102f * d
        val barBot = 114f * d
        val r = (barBot - barTop) / 2f

        fill.color = track
        c.drawRoundRect(barLeft, barTop, barRight, barBot, r, r, fill)

        val exp = if (expectedUt.isFinite() && expectedUt > 1.0) expectedUt else 45.0
        val maxScale = exp * 2.0
        val lowBand = barLeft + (((exp * 0.93) / maxScale).coerceIn(0.0, 1.0) * barW).toFloat()
        val highBand = barLeft + (((exp * 1.07) / maxScale).coerceIn(0.0, 1.0) * barW).toFloat()

        fill.color = green
        c.drawRect(lowBand, barTop, highBand, barBot, fill)

        if (measuredUt.isFinite()) {
            val mx = barLeft + ((measuredUt / maxScale).coerceIn(0.02, 0.98) * barW).toFloat()
            val inBand = measuredUt in (exp * 0.93)..(exp * 1.07)
            fill.color = if (inBand) green else red
            c.drawCircle(mx, (barTop + barBot) / 2f, 7f * d, fill)
            fill.color = Color.WHITE
            c.drawCircle(mx, (barTop + barBot) / 2f, 2.5f * d, fill)
        }

        text.color = muted
        text.textSize = 11.5f * d
        val measTxt = if (measuredUt.isFinite()) String.format(Locale.US, "%.1f µT", measuredUt) else "—"
        val expTxt = if (expectedUt.isFinite()) String.format(Locale.US, "%.1f µT", expectedUt) else "—"
        val dipLabel = if (arabic) "زاوية الميل" else "Dip"
        val dipTxt = if (measuredDip.isFinite() && expectedDip.isFinite())
            String.format(Locale.US, " · $dipLabel %.0f°/%.0f°", measuredDip, expectedDip) else ""
        c.drawText(
            if (arabic) "المقاس: $measTxt | المتوقع: $expTxt$dipTxt"
            else "Measured: $measTxt | Expected: $expTxt$dipTxt",
            cx, 136f * d, text
        )

        val accLabel = minOf(magAcc, rotAcc)
        val accStr = when (accLabel) {
            SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> if (arabic) "دقة الحساس: عالية" else "Sensor accuracy: High"
            SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> if (arabic) "دقة الحساس: متوسطة" else "Sensor accuracy: Medium"
            SensorManager.SENSOR_STATUS_ACCURACY_LOW -> if (arabic) "دقة الحساس: منخفضة" else "Sensor accuracy: Low"
            else -> if (arabic) "دقة الحساس: غير موثوقة" else "Sensor accuracy: Unreliable"
        }
        text.color = when (accLabel) {
            SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> green
            SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> gold
            else -> red
        }
        c.drawText(accStr, cx, 154f * d, text)
    }
}
