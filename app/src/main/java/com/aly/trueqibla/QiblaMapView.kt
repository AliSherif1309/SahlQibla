package com.aly.trueqibla

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

/**
 * Effortless building-level Satellite / Hybrid Qibla Map (pure Android Canvas + Slippy Map tiles,
 * zero third-party runtime dependencies).
 *
 * Features:
 *  - Defaults to high-zoom building-level Satellite / Hybrid imagery (zoom 19.2) with 1-tap toggle to Street Map.
 *  - Bold Sahl Gold (#E5BC54) Qibla beam with dark #091E18 casing and periodic directional arrowheads
 *    anchored cleanly to the user's standing pin.
 *  - Optional daytime Sun direction cue (calculated astronomically, zero magnet).
 *  - Effortless 1-finger pan, 2-finger pinch-to-zoom, and 2-finger manual rotation.
 *  - Auto-compass map rotation is OFF by default so indoor magnetic interference never fights the user.
 *  - Long-press anywhere on the building roof to fine-tune the indoor standing pin; 1-tap Recenter restores GPS.
 */
class QiblaMapView(context: Context) : View(context) {

    enum class Layer { SATELLITE, STREET }

    companion object {
        private const val MIN_ZOOM = 3.0
        private const val MAX_ZOOM = 20.0
        private const val MAX_TILE_ZOOM_SAT = 19
        private const val MAX_TILE_ZOOM_OSM = 19
        private const val LONG_PRESS_MS = 460L
        private const val DOUBLE_TAP_MS = 280L
        private const val MAX_DISK_CACHE_BYTES = 40L * 1024L * 1024L
        private const val USER_AGENT = "SahlQibla/${BuildConfig.VERSION_NAME} (Android)"

        private const val SAT_TEMPLATE =
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
        private const val LBL_TEMPLATE =
            "https://server.arcgisonline.com/arcgis/rest/services/Reference/World_Boundaries_and_Places/MapServer/tile/{z}/{y}/{x}"
        private const val OSM_TEMPLATE =
            "https://tile.openstreetmap.org/{z}/{x}/{y}.png"

        private const val SAHL_BG_DARK = 0xFF091E18.toInt()
        private const val SAHL_CARD_DARK = 0xFF0E2A22.toInt()
        private const val SAHL_GOLD = 0xFFE5BC54.toInt()
        private const val SAHL_EMERALD = 0xFF1FD199.toInt()
    }

    var layer: Layer = Layer.SATELLITE
        private set

    var rotateWithPhone: Boolean = false
        private set

    var showMatGuide: Boolean = false
        private set

    var wallAlignMode: Boolean = false
        private set

    var mapBearingDeg: Float = 0f
        private set

    var zoom: Double = QiblaMapMath.DEFAULT_BUILDING_ZOOM
        private set

    private var gpsLat: Double = Double.NaN
    private var gpsLon: Double = Double.NaN
    private var pinLat: Double = Double.NaN
    private var pinLon: Double = Double.NaN
    private var centerLat: Double = Double.NaN
    private var centerLon: Double = Double.NaN
    private var customPin: Boolean = false
    private var hasInitializedCamera: Boolean = false

    var onMapStateChanged: ((bearingDeg: Float, qiblaBearingDeg: Double, customPin: Boolean, rotateWithPhone: Boolean) -> Unit)? = null
    var onPinMovedHaptic: (() -> Unit)? = null
    var onOfflineChanged: ((offline: Boolean) -> Unit)? = null
    var onCachePrefetchResult: ((savedCount: Int, totalCount: Int) -> Unit)? = null

    private val dens = resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val tileDiskDir = File(context.cacheDir, "qibla_map_tiles").apply { mkdirs() }
    private val tileExecutor = Executors.newFixedThreadPool(4)
    private val inFlight = Collections.synchronizedSet(HashSet<String>())
    private val consecutiveTileFailures = AtomicInteger(0)
    @Volatile private var offlineReported = false
    @Volatile private var lastPruneAt = 0L
    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null
    private var lastFlingX = 0
    private var lastFlingY = 0
    private var lastTapUpAt = 0L
    private var lastTapUpX = 0f
    private var lastTapUpY = 0f
    private var zoomAnimator: ValueAnimator? = null
    private val memCache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26E5BC54
        strokeWidth = 1f * dens
    }
    private val casingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = SAHL_BG_DARK
        strokeWidth = 8f * dens
    }
    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = SAHL_GOLD
        strokeWidth = 4.2f * dens
    }
    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = SAHL_GOLD
    }
    private val arrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        color = SAHL_BG_DARK
        strokeWidth = 2.2f * dens
    }
    private val sunRayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xB8E5BC54.toInt()
        strokeWidth = 2.2f * dens
        pathEffect = DashPathEffect(floatArrayOf(8f * dens, 6f * dens), 0f)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE9EEEB.toInt()
        textSize = 10f * dens
        setShadowLayer(2f * dens, 0f, 1f * dens, 0xCC000000.toInt())
    }
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE9EEEB.toInt()
        strokeWidth = 2f * dens
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val matFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x331FD199
        style = Paint.Style.FILL
    }
    private val matStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC1FD199.toInt()
        strokeWidth = 1.6f * dens
        style = Paint.Style.STROKE
    }
    private val wallCasingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC091E18.toInt()
        strokeWidth = 6.5f * dens
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val wallLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SAHL_EMERALD
        strokeWidth = 2.6f * dens
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val wallSubGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x661FD199
        strokeWidth = 1.2f * dens
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f * dens, 6f * dens), 0f)
    }
    private val wallArrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SAHL_EMERALD
        style = Paint.Style.FILL
    }
    private val arrowPath = Path()
    private val srcRect = Rect()
    private val dstRect = RectF()

    private var touching = false
    private var prevFocalX = 0f
    private var prevFocalY = 0f
    private var prevSpan = 0f
    private var prevAngle = 0f
    private var prevPointerCount = 0
    private var downX = 0f
    private var downY = 0f
    private var movedBeyondSlop = false
    private var northAnimator: ValueAnimator? = null

    private val longPressRunnable = Runnable {
        if (touching && prevPointerCount == 1 && !movedBeyondSlop && centerLat.isFinite() && width > 0 && height > 0) {
            val pt = screenToLatLon(downX, downY)
            pinLat = pt.lat
            pinLon = pt.lon
            customPin = true
            onPinMovedHaptic?.invoke()
            notifyState()
            invalidate()
        }
    }

    fun setGpsLocation(lat: Double, lon: Double) {
        if (!Reliability.coordinates(lat, lon)) return
        gpsLat = lat
        gpsLon = lon
        if (!customPin || !pinLat.isFinite()) {
            pinLat = lat
            pinLon = lon
        }
        if (!hasInitializedCamera || !centerLat.isFinite()) {
            centerLat = pinLat
            centerLon = pinLon
            zoom = QiblaMapMath.DEFAULT_BUILDING_ZOOM
            hasInitializedCamera = true
        }
        notifyState()
        invalidate()
    }

    fun setLayer(newLayer: Layer) {
        if (layer == newLayer) return
        layer = newLayer
        invalidate()
    }

    fun toggleLayer(): Layer {
        layer = if (layer == Layer.SATELLITE) Layer.STREET else Layer.SATELLITE
        invalidate()
        return layer
    }

    fun setRotateWithPhone(enabled: Boolean) {
        if (rotateWithPhone == enabled) return
        rotateWithPhone = enabled
        notifyState()
        invalidate()
    }

    fun toggleMatGuide(): Boolean {
        showMatGuide = !showMatGuide
        notifyState()
        invalidate()
        return showMatGuide
    }

    fun setWallAlignMode(enabled: Boolean) {
        if (wallAlignMode == enabled) return
        wallAlignMode = enabled
        if (enabled && rotateWithPhone) rotateWithPhone = false
        notifyState()
        invalidate()
    }

    fun toggleWallAlignMode(): Boolean {
        setWallAlignMode(!wallAlignMode)
        return wallAlignMode
    }

    /** Nudges map camera bearing by [deltaDeg] clockwise for precise <1° wall alignment. */
    fun nudgeBearing(deltaDeg: Float) {
        if (!deltaDeg.isFinite()) return
        northAnimator?.cancel()
        if (rotateWithPhone) rotateWithPhone = false
        mapBearingDeg = Astro.norm360((mapBearingDeg + deltaDeg).toDouble()).toFloat()
        notifyState()
        invalidate()
    }

    /** True geographic azimuth (0..360°) pointing straight UP on the map (facing the aligned horizontal wall). */
    fun currentWallFacingAzimuthDeg(): Double = Astro.norm360(mapBearingDeg.toDouble())

    /** Relative angle in degrees from the screen's horizontal wall reference to the Qibla direction. */
    fun wallAngleDeg(): Double {
        val q = currentQiblaBearing()
        if (!q.isFinite()) return Double.NaN
        return IndoorGyroLock.wallRelativeQiblaDeg(q, currentWallFacingAzimuthDeg())
    }

    fun currentPinLatLon(): Pair<Double, Double>? =
        if (Reliability.coordinates(pinLat, pinLon)) Pair(pinLat, pinLon) else null

    /** Downloads and caches the 3×3 neighborhood of building tiles around the current pin for offline use. */
    fun prefetchRoofTiles() {
        if (!Reliability.coordinates(pinLat, pinLon)) {
            onCachePrefetchResult?.invoke(0, 0)
            return
        }
        val targetLat = pinLat
        val targetLon = pinLon
        val targetZ = 19
        val prefix = if (layer == Layer.SATELLITE) "sat" else "osm"
        val (wx, wy) = QiblaMapMath.latLonToWorldPx(targetLat, targetLon, targetZ.toDouble())
        val cx = floor(wx / QiblaMapMath.TILE_SIZE_PX).toInt()
        val cy = floor(wy / QiblaMapMath.TILE_SIZE_PX).toInt()
        val numTiles = 1 shl targetZ
        val coords = ArrayList<Pair<Int, Int>>(9)
        for (dx in -1..1) {
            for (dy in -1..1) {
                val tx = (((cx + dx) % numTiles) + numTiles) % numTiles
                val ty = cy + dy
                if (ty in 0 until numTiles) coords.add(tx to ty)
            }
        }
        try {
            tileExecutor.execute {
                var saved = 0
                for ((tx, ty) in coords) {
                    val key = tileKey(prefix, targetZ, tx, ty)
                    val file = File(tileDiskDir, "$key.tile")
                    if (file.isFile && file.length() > 64L) {
                        saved++
                        continue
                    }
                    val bytes = downloadTile(tileUrl(prefix, targetZ, tx, ty))
                    if (bytes != null && bytes.size > 64) {
                        try {
                            FileOutputStream(file).use { it.write(bytes) }
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) memCache.put(key, bmp)
                            saved++
                        } catch (_: Exception) {
                        }
                    }
                }
                pruneDiskCacheIfNeeded()
                mainHandler.post {
                    onCachePrefetchResult?.invoke(saved, coords.size)
                    invalidate()
                }
            }
        } catch (_: Exception) {
            onCachePrefetchResult?.invoke(0, coords.size)
        }
    }

    fun updatePhoneHeading(headingDeg: Double?) {
        if (!rotateWithPhone || touching || headingDeg == null || !headingDeg.isFinite()) return
        val target = Astro.norm360(headingDeg).toFloat()
        val diff = Astro.norm180((target - mapBearingDeg).toDouble()).toFloat()
        if (abs(diff) < 0.35f) return
        mapBearingDeg = Astro.norm360((mapBearingDeg + diff * 0.25f).toDouble()).toFloat()
        notifyState()
        invalidate()
    }

    fun resetNorth() {
        rotateWithPhone = false
        northAnimator?.cancel()
        val start = mapBearingDeg
        val delta = Astro.norm180(0.0 - start).toFloat()
        if (abs(delta) < 0.5f) {
            mapBearingDeg = 0f
            notifyState()
            invalidate()
            return
        }
        northAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                mapBearingDeg = Astro.norm360((start + delta * f).toDouble()).toFloat()
                notifyState()
                invalidate()
            }
            start()
        }
    }

    fun recenterOnGps() {
        if (!Reliability.coordinates(gpsLat, gpsLon)) return
        customPin = false
        pinLat = gpsLat
        pinLon = gpsLon
        centerLat = gpsLat
        centerLon = gpsLon
        zoom = QiblaMapMath.DEFAULT_BUILDING_ZOOM
        notifyState()
        invalidate()
    }

    fun currentQiblaBearing(): Double =
        if (Reliability.coordinates(pinLat, pinLon)) QiblaMapMath.qiblaBearing(pinLat, pinLon) else Double.NaN

    fun isCustomPin(): Boolean = customPin

    fun shutdown() {
        mainHandler.removeCallbacks(longPressRunnable)
        northAnimator?.cancel()
        zoomAnimator?.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        tileExecutor.shutdownNow()
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(longPressRunnable)
        northAnimator?.cancel()
        zoomAnimator?.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val dx = scroller.currX - lastFlingX
            val dy = scroller.currY - lastFlingY
            lastFlingX = scroller.currX
            lastFlingY = scroller.currY
            if (dx != 0 || dy != 0) {
                panByScreenDelta(dx.toFloat(), dy.toFloat())
                postInvalidateOnAnimation()
            }
        }
    }

    private fun animateZoomAround(fx: Float, fy: Float, targetZoom: Double) {
        val clamped = targetZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val anchor = screenToLatLon(fx, fy)
        val startZoom = zoom
        zoomAnimator?.cancel()
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                zoom = startZoom + (clamped - startZoom) * f
                val (newSx, newSy) = latLonToScreen(anchor.lat, anchor.lon)
                panByScreenDelta(fx - newSx, fy - newSy)
                invalidate()
            }
            start()
        }
    }

    private fun notifyState() {
        onMapStateChanged?.invoke(mapBearingDeg, currentQiblaBearing(), customPin, rotateWithPhone)
    }

    private fun latLonToScreen(lat: Double, lon: Double): Pair<Float, Float> {
        val (cxW, cyW) = QiblaMapMath.latLonToWorldPx(centerLat, centerLon, zoom)
        val (pxW, pyW) = QiblaMapMath.latLonToWorldPx(lat, lon, zoom)
        val dx = (pxW - cxW).toFloat()
        val dy = (pyW - cyW).toFloat()
        val rad = Math.toRadians(-mapBearingDeg.toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        val sx = width / 2f + dx * cosA - dy * sinA
        val sy = height / 2f + dx * sinA + dy * cosA
        return Pair(sx, sy)
    }

    private fun screenToLatLon(sx: Float, sy: Float): QiblaMapMath.GeoPoint {
        val (cxW, cyW) = QiblaMapMath.latLonToWorldPx(centerLat, centerLon, zoom)
        val dx = sx - width / 2f
        val dy = sy - height / 2f
        val rad = Math.toRadians(mapBearingDeg.toDouble())
        val cosA = cos(rad)
        val sinA = sin(rad)
        val wx = cxW + dx * cosA - dy * sinA
        val wy = cyW + dx * sinA + dy * cosA
        return QiblaMapMath.worldPxToLatLon(wx, wy, zoom)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!centerLat.isFinite()) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                northAnimator?.cancel()
                zoomAnimator?.cancel()
                scroller.forceFinished(true)
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()?.also { it.addMovement(ev) }
                touching = true
                downX = ev.x
                downY = ev.y
                movedBeyondSlop = false
                prevFocalX = ev.x
                prevFocalY = ev.y
                prevPointerCount = 1
                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                mainHandler.removeCallbacks(longPressRunnable)
                movedBeyondSlop = true
                if (ev.pointerCount >= 2) {
                    prevFocalX = (ev.getX(0) + ev.getX(1)) * 0.5f
                    prevFocalY = (ev.getY(0) + ev.getY(1)) * 0.5f
                    prevSpan = hypot(ev.getX(1) - ev.getX(0), ev.getY(1) - ev.getY(0))
                    prevAngle = atan2(ev.getY(1) - ev.getY(0), ev.getX(1) - ev.getX(0))
                }
                prevPointerCount = ev.pointerCount
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                velocityTracker?.addMovement(ev)
                val count = ev.pointerCount
                if (count == 1) {
                    if (prevPointerCount != 1) {
                        prevFocalX = ev.x
                        prevFocalY = ev.y
                        prevPointerCount = 1
                        return true
                    }
                    val dx = ev.x - prevFocalX
                    val dy = ev.y - prevFocalY
                    if (!movedBeyondSlop && hypot(ev.x - downX, ev.y - downY) > 10f * dens) {
                        movedBeyondSlop = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (movedBeyondSlop) {
                        panByScreenDelta(dx, dy)
                        invalidate()
                    }
                    prevFocalX = ev.x
                    prevFocalY = ev.y
                } else if (count >= 2) {
                    mainHandler.removeCallbacks(longPressRunnable)
                    movedBeyondSlop = true
                    val fx = (ev.getX(0) + ev.getX(1)) * 0.5f
                    val fy = (ev.getY(0) + ev.getY(1)) * 0.5f
                    val span = hypot(ev.getX(1) - ev.getX(0), ev.getY(1) - ev.getY(0))
                    val angle = atan2(ev.getY(1) - ev.getY(0), ev.getX(1) - ev.getX(0))

                    if (prevPointerCount >= 2 && prevSpan > 12f * dens && span > 12f * dens) {
                        val dfx = fx - prevFocalX
                        val dfy = fy - prevFocalY
                        panByScreenDelta(dfx, dfy)

                        val scaleRatio = (span / prevSpan).toDouble()
                        if (scaleRatio.isFinite() && scaleRatio > 0.2 && scaleRatio < 5.0) {
                            val anchor = screenToLatLon(fx, fy)
                            zoom = (zoom + ln(scaleRatio) / ln(2.0)).coerceIn(MIN_ZOOM, MAX_ZOOM)
                            val (newSx, newSy) = latLonToScreen(anchor.lat, anchor.lon)
                            panByScreenDelta(fx - newSx, fy - newSy)
                        }

                        var dAngleDeg = Math.toDegrees((angle - prevAngle).toDouble()).toFloat()
                        if (dAngleDeg > 180f) dAngleDeg -= 360f
                        if (dAngleDeg < -180f) dAngleDeg += 360f
                        if (abs(dAngleDeg) > 0.1f) {
                            if (rotateWithPhone) rotateWithPhone = false
                            val anchor = screenToLatLon(fx, fy)
                            mapBearingDeg = Astro.norm360((mapBearingDeg - dAngleDeg).toDouble()).toFloat()
                            val (newSx, newSy) = latLonToScreen(anchor.lat, anchor.lon)
                            panByScreenDelta(fx - newSx, fy - newSy)
                            notifyState()
                        }
                        invalidate()
                    }
                    prevFocalX = fx
                    prevFocalY = fy
                    prevSpan = span
                    prevAngle = angle
                    prevPointerCount = count
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                prevPointerCount = ev.pointerCount - 1
                if (ev.pointerCount == 2) {
                    val remaining = if (ev.actionIndex == 0) 1 else 0
                    prevFocalX = ev.getX(remaining)
                    prevFocalY = ev.getY(remaining)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                val wasSingleTap = ev.actionMasked == MotionEvent.ACTION_UP && prevPointerCount == 1 && !movedBeyondSlop
                if (wasSingleTap) {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastTapUpAt <= DOUBLE_TAP_MS && hypot(ev.x - lastTapUpX, ev.y - lastTapUpY) < 40f * dens) {
                        animateZoomAround(ev.x, ev.y, (zoom + 1.2).coerceAtMost(MAX_ZOOM))
                        lastTapUpAt = 0L
                    } else {
                        lastTapUpAt = now
                        lastTapUpX = ev.x
                        lastTapUpY = ev.y
                    }
                } else if (ev.actionMasked == MotionEvent.ACTION_UP && movedBeyondSlop && prevPointerCount == 1) {
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity?.toInt() ?: 0
                    val vy = velocityTracker?.yVelocity?.toInt() ?: 0
                    if (hypot(vx.toDouble(), vy.toDouble()) > 180.0) {
                        lastFlingX = 0
                        lastFlingY = 0
                        scroller.fling(0, 0, vx, vy, -4000, 4000, -4000, 4000)
                        postInvalidateOnAnimation()
                    }
                }
                velocityTracker?.recycle()
                velocityTracker = null
                touching = false
                prevPointerCount = 0
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun panByScreenDelta(dxScreen: Float, dyScreen: Float) {
        val (cxW, cyW) = QiblaMapMath.latLonToWorldPx(centerLat, centerLon, zoom)
        val rad = Math.toRadians(mapBearingDeg.toDouble())
        val cosA = cos(rad)
        val sinA = sin(rad)
        val dxWorld = dxScreen * cosA - dyScreen * sinA
        val dyWorld = dxScreen * sinA + dyScreen * cosA
        val next = QiblaMapMath.worldPxToLatLon(cxW - dxWorld, cyW - dyWorld, zoom)
        centerLat = next.lat
        centerLon = next.lon
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.drawColor(SAHL_BG_DARK)
        if (!centerLat.isFinite() || width <= 0 || height <= 0) return

        drawTiles(c)
        if (showMatGuide) drawMatGuide(c)
        drawSunCueIfDaytime(c)
        drawQiblaBeam(c)
        drawStandingPin(c)
        if (wallAlignMode) drawWallAlignSight(c)
        drawScaleBarAndAttribution(c)
    }

    /**
     * Draws a precision T-square wall-alignment reticle across the map center:
     *  - Bold horizontal emerald line to match any wall or building facade directly in front of the user.
     *  - Subtle parallel dashed guide lines above/below + perpendicular side-wall guide for easy roof alignment.
     *  - Clear upward arrow showing the exact "you face this way" direction whose True North azimuth is `mapBearingDeg`.
     */
    private fun drawWallAlignSight(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val margin = 16f * dens
        val left = margin
        val right = width - margin

        // Subtle parallel & perpendicular T-square helper lines so any visible roof edge can be squared up
        val gridOffset = 46f * dens
        c.drawLine(left, cy - gridOffset, right, cy - gridOffset, wallSubGridPaint)
        c.drawLine(left, cy + gridOffset, right, cy + gridOffset, wallSubGridPaint)
        c.drawLine(cx, cy, cx, (cy + gridOffset * 1.4f).coerceAtMost(height - 54f * dens), wallSubGridPaint)

        // Primary horizontal wall alignment line with dark casing for contrast over bright roofs
        c.drawLine(left, cy, right, cy, wallCasingPaint)
        c.drawLine(left, cy, right, cy, wallLinePaint)

        // Short tick marks along the wall line
        val tickStep = 36f * dens
        val tickHalf = 5f * dens
        var tx = cx + tickStep
        while (tx < right - 8f * dens) {
            c.drawLine(tx, cy - tickHalf, tx, cy + tickHalf, wallLinePaint)
            c.drawLine(cx - (tx - cx), cy - tickHalf, cx - (tx - cx), cy + tickHalf, wallLinePaint)
            tx += tickStep
        }

        // Upward "facing wall" arrow from center
        val arrowLen = 44f * dens
        val tipY = (cy - arrowLen).coerceAtLeast(56f * dens)
        c.drawLine(cx, cy, cx, tipY + 6f * dens, wallCasingPaint)
        c.drawLine(cx, cy, cx, tipY + 6f * dens, wallLinePaint)

        val headSize = 10f * dens
        arrowPath.reset()
        arrowPath.moveTo(cx, tipY - 2f * dens)
        arrowPath.lineTo(cx + headSize * 0.78f, tipY + headSize * 1.05f)
        arrowPath.lineTo(cx, tipY + headSize * 0.65f)
        arrowPath.lineTo(cx - headSize * 0.78f, tipY + headSize * 1.05f)
        arrowPath.close()
        c.drawPath(arrowPath, arrowStrokePaint)
        c.drawPath(arrowPath, wallArrowFillPaint)
    }

    private fun drawMatGuide(c: Canvas) {
        if (!Reliability.coordinates(pinLat, pinLon)) return
        val bearing = QiblaMapMath.qiblaBearing(pinLat, pinLon)
        if (!bearing.isFinite()) return
        val (px, py) = latLonToScreen(pinLat, pinLon)
        val screenAngleDeg = (bearing - mapBearingDeg).toFloat()
        val w = 34f * dens
        val h = 58f * dens
        c.save()
        c.translate(px, py)
        c.rotate(screenAngleDeg)
        // Draw a 3-column prayer row centered on the standing pin
        for (col in -1..1) {
            val ox = col * (w + 6f * dens)
            val rect = RectF(ox - w / 2f, -h * 0.65f, ox + w / 2f, h * 0.35f)
            c.drawRoundRect(rect, 4f * dens, 4f * dens, matFillPaint)
            c.drawRoundRect(rect, 4f * dens, 4f * dens, matStrokePaint)
            // Mihrab notch toward Qibla (top edge)
            c.drawLine(ox - w * 0.25f, -h * 0.55f, ox, -h * 0.65f, matStrokePaint)
            c.drawLine(ox + w * 0.25f, -h * 0.55f, ox, -h * 0.65f, matStrokePaint)
        }
        c.restore()
    }

    private fun drawScaleBarAndAttribution(c: Canvas) {
        val mpp = QiblaMapMath.metersPerPixel(centerLat, zoom)
        if (mpp.isFinite() && mpp > 0.0) {
            val targetPx = 76.0 * dens
            val rawMeters = mpp * targetPx
            val niceSteps = doubleArrayOf(5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 50000.0, 100000.0, 500000.0)
            val chosen = niceSteps.firstOrNull { it >= rawMeters * 0.6 } ?: niceSteps.last()
            val barPx = (chosen / mpp).toFloat().coerceIn(28f * dens, 120f * dens)
            val sx = 12f * dens
            val sy = height - 50f * dens
            c.drawLine(sx, sy - 4f * dens, sx, sy, scalePaint)
            c.drawLine(sx, sy, sx + barPx, sy, scalePaint)
            c.drawLine(sx + barPx, sy - 4f * dens, sx + barPx, sy, scalePaint)
            val label = if (chosen >= 1000.0) "${(chosen / 1000.0).toInt()} km" else "${chosen.toInt()} m"
            c.drawText(label, sx, sy - 6f * dens, labelPaint)
        }
        val attr = if (layer == Layer.SATELLITE) "© Esri" else "© OpenStreetMap"
        c.drawText(attr, 12f * dens, 56f * dens, labelPaint)
    }

    private fun drawTiles(c: Canvas) {
        val maxLayerZ = if (layer == Layer.SATELLITE) MAX_TILE_ZOOM_SAT else MAX_TILE_ZOOM_OSM
        val tileZ = floor(zoom).toInt().coerceIn(2, maxLayerZ)
        val scaleFactor = 2.0.pow(zoom - tileZ)
        val tilePx = (QiblaMapMath.TILE_SIZE_PX * scaleFactor).toFloat()

        val (cxW, cyW) = QiblaMapMath.latLonToWorldPx(centerLat, centerLon, zoom)
        val halfDiag = hypot(width.toDouble(), height.toDouble()) * 0.55

        val minTileX = floor((cxW - halfDiag) / tilePx).toInt()
        val maxTileX = floor((cxW + halfDiag) / tilePx).toInt()
        val minTileY = floor((cyW - halfDiag) / tilePx).toInt()
        val maxTileY = floor((cyW + halfDiag) / tilePx).toInt()
        val numTiles = 1 shl tileZ

        c.save()
        c.translate(width / 2f, height / 2f)
        c.rotate(-mapBearingDeg)

        val basePrefix = if (layer == Layer.SATELLITE) "sat" else "osm"
        for (tx in minTileX..maxTileX) {
            val wrappedX = ((tx % numTiles) + numTiles) % numTiles
            for (ty in minTileY..maxTileY) {
                if (ty < 0 || ty >= numTiles) continue
                val left = (tx * tilePx - cxW).toFloat()
                val top = (ty * tilePx - cyW).toFloat()
                dstRect.set(left, top, left + tilePx + 0.6f, top + tilePx + 0.6f)

                val bmp = getOrFetchTile(basePrefix, tileZ, wrappedX, ty)
                if (bmp != null) {
                    c.drawBitmap(bmp, null, dstRect, tilePaint)
                } else if (!drawParentFallback(c, basePrefix, tileZ, wrappedX, ty, dstRect)) {
                    fillPaint.color = SAHL_CARD_DARK
                    c.drawRect(dstRect, fillPaint)
                    c.drawRect(dstRect, gridPaint)
                }

                if (layer == Layer.SATELLITE && tileZ >= 12) {
                    val labelZ = tileZ.coerceAtMost(18)
                    if (labelZ == tileZ) {
                        val lbl = getOrFetchTile("lbl", tileZ, wrappedX, ty)
                        if (lbl != null) {
                            c.drawBitmap(lbl, null, dstRect, tilePaint)
                        }
                    } else {
                        drawParentFallback(c, "lbl", tileZ, wrappedX, ty, dstRect)
                    }
                }
            }
        }
        c.restore()
    }

    private fun drawParentFallback(
        c: Canvas,
        prefix: String,
        z: Int,
        x: Int,
        y: Int,
        dst: RectF
    ): Boolean {
        for (dz in 1..3) {
            val pz = z - dz
            if (pz < 2) break
            val px = x shr dz
            val py = y shr dz
            val parentBmp = memCache.get(tileKey(prefix, pz, px, py)) ?: continue
            val step = 1 shl dz
            val subX = x and (step - 1)
            val subY = y and (step - 1)
            val cellW = parentBmp.width / step
            val cellH = parentBmp.height / step
            srcRect.set(subX * cellW, subY * cellH, (subX + 1) * cellW, (subY + 1) * cellH)
            c.drawBitmap(parentBmp, srcRect, dst, tilePaint)
            return true
        }
        return false
    }

    private fun drawQiblaBeam(c: Canvas) {
        if (!Reliability.coordinates(pinLat, pinLon)) return
        val bearing = QiblaMapMath.qiblaBearing(pinLat, pinLon)
        if (!bearing.isFinite()) return

        val (px, py) = latLonToScreen(pinLat, pinLon)
        if (zoom < 10.0) {
            // At regional/continental zoom, draw the true geodesic great-circle path to the Kaaba
            val steps = 48
            val geoPath = Path()
            geoPath.moveTo(px, py)
            var prevX = px
            var prevY = py
            val arrowSamples = ArrayList<Triple<Float, Float, Float>>()
            var accumDist = 0f
            val spacing = 68f * dens
            for (i in 1..steps) {
                val f = i.toDouble() / steps
                val (gLat, gLon) = Astro.greatCirclePoint(pinLat, pinLon, Astro.KAABA_LAT, Astro.KAABA_LON, f)
                val (sx, sy) = latLonToScreen(gLat, gLon)
                geoPath.lineTo(sx, sy)
                val segLen = hypot(sx - prevX, sy - prevY)
                accumDist += segLen
                if (accumDist >= spacing && i < steps) {
                    val segAngle = Math.toDegrees(atan2((sx - prevX).toDouble(), -(sy - prevY).toDouble())).toFloat()
                    arrowSamples.add(Triple(sx, sy, segAngle))
                    accumDist = 0f
                }
                prevX = sx
                prevY = sy
            }
            c.drawPath(geoPath, casingPaint)
            c.drawPath(geoPath, beamPaint)
            val arrowSize = 8.5f * dens
            for ((ax, ay, deg) in arrowSamples) {
                if (ax in -40f..(width + 40f) && ay in -40f..(height + 40f)) {
                    drawArrowHead(c, ax, ay, deg, arrowSize)
                }
            }
            return
        }

        val screenAngleDeg = bearing - mapBearingDeg
        val rad = Math.toRadians(screenAngleDeg)
        val dirX = sin(rad).toFloat()
        val dirY = -cos(rad).toFloat()
        val length = hypot(width.toFloat(), height.toFloat()) * 1.15f
        val endX = px + dirX * length
        val endY = py + dirY * length

        c.drawLine(px, py, endX, endY, casingPaint)
        c.drawLine(px, py, endX, endY, beamPaint)

        val spacing = 68f * dens
        val arrowSize = 8.5f * dens
        var dist = 42f * dens
        while (dist < length) {
            val ax = px + dirX * dist
            val ay = py + dirY * dist
            if (ax in -40f..(width + 40f) && ay in -40f..(height + 40f)) {
                drawArrowHead(c, ax, ay, screenAngleDeg.toFloat(), arrowSize)
            }
            dist += spacing
        }
    }

    private fun drawArrowHead(c: Canvas, ax: Float, ay: Float, angleDeg: Float, arrowSize: Float) {
        c.save()
        c.translate(ax, ay)
        c.rotate(angleDeg)
        arrowPath.reset()
        arrowPath.moveTo(0f, -arrowSize)
        arrowPath.lineTo(arrowSize * 0.78f, arrowSize * 0.65f)
        arrowPath.lineTo(0f, arrowSize * 0.25f)
        arrowPath.lineTo(-arrowSize * 0.78f, arrowSize * 0.65f)
        arrowPath.close()
        c.drawPath(arrowPath, arrowStrokePaint)
        c.drawPath(arrowPath, arrowFillPaint)
        c.restore()
    }

    private fun drawSunCueIfDaytime(c: Canvas) {
        if (!Reliability.coordinates(pinLat, pinLon)) return
        val cue = QiblaMapMath.daytimeSolarCue(System.currentTimeMillis(), pinLat, pinLon) ?: return
        val (px, py) = latLonToScreen(pinLat, pinLon)
        val screenAngleDeg = cue.azimuthDeg - mapBearingDeg
        val rad = Math.toRadians(screenAngleDeg)
        val dirX = sin(rad).toFloat()
        val dirY = -cos(rad).toFloat()
        val rayLen = min(width, height) * 0.36f
        val sx = px + dirX * rayLen
        val sy = py + dirY * rayLen

        c.drawLine(px, py, sx, sy, sunRayPaint)

        val badgeR = 13f * dens
        fillPaint.color = 0xE6091E18.toInt()
        c.drawCircle(sx, sy, badgeR, fillPaint)
        strokePaint.color = SAHL_GOLD
        strokePaint.strokeWidth = 1.5f * dens
        c.drawCircle(sx, sy, badgeR, strokePaint)

        val coreR = 4.5f * dens
        fillPaint.color = SAHL_GOLD
        c.drawCircle(sx, sy, coreR, fillPaint)
        strokePaint.color = SAHL_GOLD
        strokePaint.strokeWidth = 1.4f * dens
        for (i in 0 until 8) {
            val a = Math.toRadians(i * 45.0)
            c.drawLine(
                sx + (coreR * 1.35f * sin(a)).toFloat(),
                sy - (coreR * 1.35f * cos(a)).toFloat(),
                sx + (coreR * 1.95f * sin(a)).toFloat(),
                sy - (coreR * 1.95f * cos(a)).toFloat(),
                strokePaint
            )
        }
    }

    private fun drawStandingPin(c: Canvas) {
        if (!Reliability.coordinates(pinLat, pinLon)) return
        val (px, py) = latLonToScreen(pinLat, pinLon)

        fillPaint.color = 0x441FD199
        c.drawCircle(px, py, 19f * dens, fillPaint)

        fillPaint.color = SAHL_BG_DARK
        c.drawCircle(px, py, 10.5f * dens, fillPaint)
        strokePaint.color = SAHL_EMERALD
        strokePaint.strokeWidth = 2.6f * dens
        c.drawCircle(px, py, 10.5f * dens, strokePaint)
        fillPaint.color = SAHL_GOLD
        c.drawCircle(px, py, 4.2f * dens, fillPaint)
    }

    private fun tileKey(prefix: String, z: Int, x: Int, y: Int) = "${prefix}_${z}_${x}_${y}"

    private fun tileUrl(prefix: String, z: Int, x: Int, y: Int): String {
        val tmpl = when (prefix) {
            "sat" -> SAT_TEMPLATE
            "lbl" -> LBL_TEMPLATE
            else -> OSM_TEMPLATE
        }
        return tmpl
            .replace("{z}", z.toString())
            .replace("{y}", y.toString())
            .replace("{x}", x.toString())
    }

    private fun getOrFetchTile(prefix: String, z: Int, x: Int, y: Int): Bitmap? {
        val key = tileKey(prefix, z, x, y)
        memCache.get(key)?.let { return it }
        if (!inFlight.add(key)) return null
        val requestedZoom = floor(zoom).toInt()
        try {
            tileExecutor.execute {
                try {
                    val file = File(tileDiskDir, "$key.tile")
                    var bmp: Bitmap? = null
                    if (file.isFile && file.length() > 64L) {
                        bmp = BitmapFactory.decodeFile(file.absolutePath)
                        if (bmp != null) {
                            try { file.setLastModified(System.currentTimeMillis()) } catch (_: Exception) {}
                        }
                    }
                    if (bmp == null) {
                        // Skip downloading tiles from a zoom level the user already zoomed away from
                        if (abs(floor(zoom).toInt() - requestedZoom) > 1) return@execute
                        val bytes = downloadTile(tileUrl(prefix, z, x, y))
                        if (bytes != null && bytes.size > 64) {
                            bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                consecutiveTileFailures.set(0)
                                if (offlineReported) {
                                    offlineReported = false
                                    mainHandler.post { onOfflineChanged?.invoke(false) }
                                }
                                try {
                                    FileOutputStream(file).use { it.write(bytes) }
                                    pruneDiskCacheIfNeeded()
                                } catch (_: Exception) {
                                }
                            }
                        } else if (consecutiveTileFailures.incrementAndGet() >= 4 && !offlineReported) {
                            offlineReported = true
                            mainHandler.post { onOfflineChanged?.invoke(true) }
                        }
                    }
                    if (bmp != null) {
                        memCache.put(key, bmp)
                        postInvalidate()
                    }
                } finally {
                    inFlight.remove(key)
                }
            }
        } catch (_: Exception) {
            inFlight.remove(key)
        }
        return null
    }

    private fun pruneDiskCacheIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastPruneAt < 60_000L) return
        lastPruneAt = now
        val files = tileDiskDir.listFiles() ?: return
        var total = 0L
        for (f in files) total += f.length()
        if (total <= MAX_DISK_CACHE_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        val target = (MAX_DISK_CACHE_BYTES * 0.75).toLong()
        for (f in sorted) {
            if (total <= target) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun downloadTile(urlStr: String): ByteArray? {
        var con: HttpURLConnection? = null
        return try {
            con = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "image/png,image/jpeg,image/*")
            }
            if (con.responseCode in 200..299) {
                con.inputStream.use { it.readBytes() }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            con?.disconnect()
        }
    }
}

/**
 * Compact circular floating Reset-North compass button with a live rotating needle
 * matching the current [QiblaMapView.mapBearingDeg].
 */
class NorthCompassButton(context: Context) : View(context) {
    companion object {
        /**
         * Canvas rotation (degrees clockwise) for the North needle so the red tip points
         * directly toward Geographic North when the map camera is rotated by [mapBearingDeg].
         * Example: when camera faces East (+90°), North is to the left (-90°).
         */
        fun needleRotationDeg(mapBearingDeg: Float): Float = -mapBearingDeg
    }

    var mapBearingDeg: Float = 0f
        set(value) {
            if (abs(field - value) > 0.25f) {
                field = value
                invalidate()
            }
        }

    private val dens = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xE6091E18.toInt()
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * dens
        color = 0x99E5BC54.toInt()
    }
    private val northPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFE5534B.toInt()
    }
    private val southPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF9AA7A1.toInt()
    }
    private val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFE5BC54.toInt()
    }
    private val path = Path()

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - 1.5f * dens
        c.drawCircle(cx, cy, r, bgPaint)
        c.drawCircle(cx, cy, r, borderPaint)

        c.save()
        c.translate(cx, cy)
        c.rotate(needleRotationDeg(mapBearingDeg))

        val tip = r * 0.58f
        val halfW = r * 0.20f

        path.reset()
        path.moveTo(0f, -tip)
        path.lineTo(halfW, 0f)
        path.lineTo(-halfW, 0f)
        path.close()
        c.drawPath(path, northPaint)

        path.reset()
        path.moveTo(0f, tip)
        path.lineTo(halfW, 0f)
        path.lineTo(-halfW, 0f)
        path.close()
        c.drawPath(path, southPaint)

        c.drawCircle(0f, 0f, 2.2f * dens, pinPaint)
        c.restore()
    }
}
