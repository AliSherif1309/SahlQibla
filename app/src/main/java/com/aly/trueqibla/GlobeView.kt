package com.aly.trueqibla

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * A small globe (orthographic view) centred halfway between the user and Makkah,
 * showing the great-circle path — the shortest route over the Earth, which is what the Qibla follows.
 *
 * The rendered globe is cached in an offscreen Bitmap and regenerated only when coordinates,
 * dimensions, label, or theme colors change.
 */
class GlobeView(context: Context) : View(context) {
    var userLat = Double.NaN
    var userLon = Double.NaN
    var label = ""
    var oceanColor: Int = Color.parseColor("#E4EEF0")
    var gridColor: Int = Color.parseColor("#C4D3D6")
    var edgeColor: Int = Color.parseColor("#9FB3B7")
    var pathColor: Int = Color.parseColor("#127A52")
    var textColor: Int = Color.parseColor("#1D2421")

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val pt = FloatArray(2)

    private var cacheBitmap: Bitmap? = null
    private var cacheW = 0
    private var cacheH = 0
    private var cacheLat = Double.NaN
    private var cacheLon = Double.NaN
    private var cacheLabel = ""
    private var cacheOcean = 0
    private var cacheGrid = 0
    private var cacheEdge = 0
    private var cachePath = 0
    private var cacheText = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (w * 0.8).toInt())
    }

    override fun onDetachedFromWindow() {
        cacheBitmap?.recycle()
        cacheBitmap = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        if (userLat.isNaN() || userLon.isNaN() || width <= 0 || height <= 0) return

        val needsRebuild = cacheBitmap == null ||
            cacheBitmap?.isRecycled == true ||
            cacheW != width ||
            cacheH != height ||
            cacheLat != userLat ||
            cacheLon != userLon ||
            cacheLabel != label ||
            cacheOcean != oceanColor ||
            cacheGrid != gridColor ||
            cacheEdge != edgeColor ||
            cachePath != pathColor ||
            cacheText != textColor

        if (needsRebuild) {
            if (cacheBitmap == null || cacheBitmap?.isRecycled == true || cacheW != width || cacheH != height) {
                cacheBitmap?.recycle()
                cacheBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            } else {
                cacheBitmap?.eraseColor(Color.TRANSPARENT)
            }
            val bmp = cacheBitmap ?: return
            renderGlobe(Canvas(bmp))
            cacheW = width
            cacheH = height
            cacheLat = userLat
            cacheLon = userLon
            cacheLabel = label
            cacheOcean = oceanColor
            cacheGrid = gridColor
            cacheEdge = edgeColor
            cachePath = pathColor
            cacheText = textColor
        }

        cacheBitmap?.let { if (!it.isRecycled) c.drawBitmap(it, 0f, 0f, null) }
    }

    private fun renderGlobe(c: Canvas) {
        val (lat0, lon0) = Astro.greatCirclePoint(userLat, userLon, Astro.KAABA_LAT, Astro.KAABA_LON, 0.5)
        val p0 = Math.toRadians(lat0)
        val l0 = Math.toRadians(lon0)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) * 0.44f
        val dens = resources.displayMetrics.density

        fun proj(lat: Double, lon: Double): Boolean {
            val p = Math.toRadians(lat)
            val dl = Math.toRadians(lon) - l0
            val cosc = sin(p0) * sin(p) + cos(p0) * cos(p) * cos(dl)
            if (cosc < 0) return false
            val x = cos(p) * sin(dl)
            val y = cos(p0) * sin(p) - sin(p0) * cos(p) * cos(dl)
            pt[0] = cx + (r * x).toFloat()
            pt[1] = cy - (r * y).toFloat()
            return true
        }

        // ocean + rim
        fill.color = oceanColor
        c.drawCircle(cx, cy, r, fill)

        // graticule every 15°
        line.color = gridColor
        line.strokeWidth = 1f * dens
        for (lat in -75..75 step 15) {
            path.reset()
            var pen = false
            for (lon in -180..180 step 3) {
                if (!proj(lat.toDouble(), lon.toDouble())) {
                    pen = false
                    continue
                }
                if (pen) path.lineTo(pt[0], pt[1]) else path.moveTo(pt[0], pt[1])
                pen = true
            }
            c.drawPath(path, line)
        }
        for (lon in -180 until 180 step 15) {
            path.reset()
            var pen = false
            for (lat in -90..90 step 3) {
                if (!proj(lat.toDouble(), lon.toDouble())) {
                    pen = false
                    continue
                }
                if (pen) path.lineTo(pt[0], pt[1]) else path.moveTo(pt[0], pt[1])
                pen = true
            }
            c.drawPath(path, line)
        }
        line.color = edgeColor
        line.strokeWidth = 1.5f * dens
        c.drawCircle(cx, cy, r, line)

        // great-circle path
        line.color = pathColor
        line.strokeWidth = 3.5f * dens
        path.reset()
        var pen = false
        for (i in 0..80) {
            val (gla, glo) = Astro.greatCirclePoint(userLat, userLon, Astro.KAABA_LAT, Astro.KAABA_LON, i / 80.0)
            if (!proj(gla, glo)) {
                pen = false
                continue
            }
            if (pen) path.lineTo(pt[0], pt[1]) else path.moveTo(pt[0], pt[1])
            pen = true
        }
        c.drawPath(path, line)

        // end points
        text.color = textColor
        text.textSize = 12f * dens
        if (proj(userLat, userLon)) {
            fill.color = pathColor
            c.drawCircle(pt[0], pt[1], 6f * dens, fill)
            fill.color = Color.WHITE
            c.drawCircle(pt[0], pt[1], 2.5f * dens, fill)
        }
        if (proj(Astro.KAABA_LAT, Astro.KAABA_LON)) {
            fill.color = Color.parseColor("#111111")
            c.drawRect(pt[0] - 6f * dens, pt[1] - 6f * dens, pt[0] + 6f * dens, pt[1] + 6f * dens, fill)
            fill.color = Color.parseColor("#D4A63A")
            c.drawRect(pt[0] - 6f * dens, pt[1] - 3f * dens, pt[0] + 6f * dens, pt[1] - 1f * dens, fill)
        }
        if (label.isNotEmpty()) {
            text.textAlign = Paint.Align.CENTER
            c.drawText(label, cx, height - 4f * dens, text)
        }
    }
}
