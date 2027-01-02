package com.aly.trueqibla

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.aly.trueqibla.CompassLockEngine.FieldQuality as Q
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * True Qibla — compass that checks itself, plus magnet-free Sun/Moon Shadow Mode.
 *
 *  1. GAME_ROTATION_VECTOR (gyroscope + accelerometer, no magnet) gives smooth, interference-free turning.
 *  2. ROTATION_VECTOR (uses the magnet) gives an absolute heading; Android's built-in World Magnetic Model
 *     (GeomagneticField) converts it to TRUE north.
 *  3. Raw MAGNETIC_FIELD is compared with the field Earth SHOULD have at this exact place
 *     (strength and dip angle, also from GeomagneticField). If they don't match, something nearby
 *     may be bending the field: the compass is ignored and the gyroscope holds a recent reference
 *     for at most 30 seconds.
 */
class MainActivity : Activity(), SensorEventListener, LocationListener {

    private lateinit var sm: SensorManager
    private lateinit var lm: LocationManager
    private var gameSensor: Sensor? = null
    private var rotSensor: Sensor? = null
    private var magSensor: Sensor? = null
    private var accelSensor: Sensor? = null
    private val gravity = FloatArray(3)
    private var accelAt = 0L
    private var fieldAt = 0L
    private var gameAt = 0L
    private var anchorAt = 0L
    private var locAt = 0L
    private var permissionAsked = false
    private var rotAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
    private var lastDisplayRotation = -1
    private var linSensor: Sensor? = null           // fallback walking-cadence step gate when no hardware step sensor
    private var stepDetectorSensor: Sensor? = null  // hardware TYPE_STEP_DETECTOR
    private var stepCounterSensor: Sensor? = null   // hardware TYPE_STEP_COUNTER
    private var hasHardwareStepSensor = false
    private var lastStepCounterTotal = Float.NaN
    private lateinit var guidance: GuidanceController

    // render caches (eliminate per-frame allocations & repeated solar ephemeris loops)
    private var lastStatusKey = ""
    private var lastLocBadgeKey = ""
    private var lastRadarStrokeColor = 0
    private var lastSunCardAt = 0L
    private var lastSunCardLat = Double.NaN
    private var lastSunCardLon = Double.NaN
    private var cachedSunCardEv: Long? = null
    private var lastInfoKey = ""
    private var lastTurnIconKey = ""
    private var lastMatIconKey = ""
    private var lastNearestCityLat = Double.NaN
    private var lastNearestCityLon = Double.NaN
    private var cachedNearestCityLabel = ""
    private var mapOffline = false

    // location
    private var lat = Double.NaN
    private var lon = Double.NaN
    private var locAcc = -1f
    private var locLabel = ""
    private var locSource = QiblaStore.SOURCE_LAST_KNOWN
    private var restoredGpsSnapshot = false
    private var locSearchStartedAt = 0L
    private var locationCancelSignal: CancellationSignal? = null
    private var geo: GeomagneticField? = null
    private var lastStoreLat = Double.NaN
    private var lastStoreLon = Double.NaN
    private var lastStoreAcc = Float.NaN
    private var lastStoreSource = ""
    private var lastStoreAt = 0L

    // sensors
    private val rmGame = FloatArray(9)
    private val rmRot = FloatArray(9)
    private val up = FloatArray(3)          // world "up" expressed in phone coordinates
    private var haveUp = false
    private var gameHeading: Double? = null
    private var skyGameHeading: Double? = null // 3D tilt-compensated heading when aiming upward at Sun/Moon
    private var magHeading: Double? = null  // magnetic north based (declination not yet added)
    private var skyMagHeading: Double? = null
    private var magAt = 0L
    private var magAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
    private var bStrength = Double.NaN      // µT, median-filtered
    private var bDip = Double.NaN           // degrees (+ = downward), median-filtered

    // fusion
    private val lockEngine = CompassLockEngine()
    private val cleanlinessRadar = MagneticCleanlinessRadar()
    private val greenGyroHold = VerifiedGreenGyroHold()
    private val indoorLock = IndoorGyroLock()
    private val rawCleanLock = InstantCleanRawLock()
    private var rawCleanLockAt = 0L
    private var rawCleanLockMode = InstantCleanRawLock.Mode.NONE
    private var carryHorizontalSlabVerified = false
    private var offset: Double? = null      // true heading − gyro heading
    private enum class Src { NONE, FAIR, AVG, GOOD, SKY, CARRY, WALL }   // where the current direction came from
    private var src = Src.NONE
    private var noFixSince = 0L
    private var stuckIndoorsSince = 0L
    private var hadIndoorInterference = false
    private var lastSonarPulseAt = 0L
    private var skyAnchorAt = 0L
    private var skyBodyIsMoon = false

    // opt-in indoor room averaging
    private val tuner = CompassTuner()
    private val stepGate = StepEnergyGate()
    private var prevGameHeading = Double.NaN
    private var prevGameAt = 0L
    private var turnRateDegPerSec = 0.0
    private var gpsFastMode = false
    private var lastLocProvider = ""
    private var fairSince = 0L
    private var lastGoodAt = 0L
    private var lastFuse = 0L
    private var lastSpikeAt = 0L
    private var quality = Q.UNKNOWN
    private var aligned = false
    private var smX = Double.NaN
    private var smY = Double.NaN

    // guidance (haptics, chime, optional TTS)
    private var vibOn = true
    private var chimeOn = true
    private var ttsOn = false

    // shadow mode (magnet-free Sun/Moon) & satellite map mode
    private var shadowMode = false
    private var mapMode = false
    private var shadowUseMoon = false
    private var kaabaTestMode = false

    // calibration helper
    private var calibExpanded = false

    // views
    private lateinit var qView: QiblaView
    private lateinit var turnTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var radarCard: LinearLayout
    private lateinit var radarUtTv: TextView
    private lateinit var radarCoachTv: TextView
    private lateinit var meter: MeterView
    private lateinit var meterTv: TextView
    private lateinit var mapContainer: FrameLayout
    private lateinit var qiblaMapView: QiblaMapView
    private lateinit var mapBearingBadge: TextView
    private lateinit var mapLayerToggleBtn: TextView
    private lateinit var mapNorthBtn: NorthCompassButton
    private lateinit var mapRecenterBtn: ImageView
    private lateinit var mapOfflineBtn: TextView
    private lateinit var mapSavePinBtn: TextView
    private lateinit var mapOfflineBanner: TextView
    private lateinit var mapHintTv: TextView
    private lateinit var carryLockBtn: TextView
    private lateinit var indoorRescueCard: LinearLayout
    private lateinit var indoorRescueBodyTv: TextView
    private lateinit var indoorRescueSkyBtn: TextView
    private lateinit var infoTv: TextView
    private lateinit var avgTv: TextView
    private lateinit var avgMeter: MeterView
    private lateinit var mainView: LinearLayout
    private lateinit var settingsView: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var sunCard: TextView
    private lateinit var globe: GlobeView
    private lateinit var matBtn: TextView
    private lateinit var frameRoot: FrameLayout
    private lateinit var matOverlay: FrameLayout
    private lateinit var matDial: QiblaView
    private lateinit var matTv: TextView
    private var matMode = false
    private lateinit var tools: QiblaToolsHub
    private var backCallback: OnBackInvokedCallback? = null
    private var backRegistered = false
    private var kaabaTestPending = false
    private var kaabaTestRestore = false
    private lateinit var updates: AppUpdates
    private var updateButton: TextView? = null

    private lateinit var voiceBtn: TextView
    private lateinit var modeCompassBtn: TextView
    private lateinit var modeMapBtn: TextView
    private lateinit var modeShadowBtn: TextView
    private lateinit var shadowBodyBar: LinearLayout
    private lateinit var shadowSunBtn: TextView
    private lateinit var shadowMoonBtn: TextView
    private lateinit var skyTuneBtn: TextView
    private lateinit var kaabaTestBtn: TextView
    private lateinit var locBadge: TextView
    private lateinit var nextPrayerPill: TextView
    private lateinit var sunQiblaStrip: TextView
    private lateinit var interferenceBadgeTv: TextView
    private var lastPrayerPillQueryAt = 0L
    private var lastSunQiblaStripKey = ""
    private var lastAnomalyBadgeKey = ""
    private var cachedSunCanVerify = false
    private lateinit var calibCard: LinearLayout
    private lateinit var calibToggleTv: TextView
    private lateinit var calibView: CalibrationView

    // settings
    private val prefs by lazy { getSharedPreferences("qibla", MODE_PRIVATE) }
    private var method = "direct"        // direct | strict
    private var roomAverageEnabled = QiblaStore.DEFAULT_ROOM_AVERAGE_ENABLED
    private var detailed = false        // simple | detailed view
    private var resumed = false
    private var deviceTrimDeg = 0.0
    private var deviceTrimSource = ""
    private var deviceTrimAt = 0L
    private val rmRaw = FloatArray(9)
    private var rawMagHeading: Double? = null
    private var rawMagAt = 0L

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            render()
            refreshNextPrayerPill(force = false)
            handler.postDelayed(this, 80)
        }
    }

    private fun runIo(task: () -> Unit) {
        try {
            ioExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun refreshNextPrayerPill(force: Boolean) {
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastPrayerPillQueryAt < 60_000L) return
        lastPrayerPillQueryAt = nowMs
        val isArabic = ar
        runIo {
            val next = SahlPrayerPillClient.query(applicationContext, isArabic, nowMs)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (next == null) {
                    nextPrayerPill.visibility = View.GONE
                } else {
                    nextPrayerPill.text = next.label
                    nextPrayerPill.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun updateSunQiblaStrip(nowMs: Long) {
        if (lat.isNaN() || lon.isNaN()) {
            cachedSunCanVerify = false
            sunQiblaStrip.visibility = View.GONE
            return
        }
        val v = SunQiblaCalculator.verify(nowMs, lat, lon)
        cachedSunCanVerify = v.canVerifyNow
        if (!v.canVerifyNow) {
            sunQiblaStrip.visibility = View.GONE
            return
        }
        val sunDeg = v.solar.azimuthDeg.roundToInt() % 360
        val deltaRounded = v.sunToKaabaDeltaDeg.roundToInt()
        val absDelta = abs(deltaRounded)
        val distText = if (v.kaaba.distanceKm.isFinite()) {
            String.format(Locale.US, "%,.1f", v.kaaba.distanceKm)
        } else "—"
        val key = "$sunDeg|$deltaRounded|$distText|$ar"
        if (key != lastSunQiblaStripKey) {
            lastSunQiblaStripKey = key
            val anglePart = when {
                absDelta == 0 -> t(
                    "☀ Sun $sunDeg° · Aligned with Kaaba",
                    "☀ الشمس $sunDeg° · متطابقة مع الكعبة"
                )
                deltaRounded < 0 -> t(
                    "☀ Sun $sunDeg° · Kaaba is $absDelta° left of Sun",
                    "☀ الشمس $sunDeg° · الكعبة $absDelta° يسار الشمس"
                )
                else -> t(
                    "☀ Sun $sunDeg° · Kaaba is $absDelta° right of Sun",
                    "☀ الشمس $sunDeg° · الكعبة $absDelta° يمين الشمس"
                )
            }
            sunQiblaStrip.text = "$anglePart · $distText ${t("km", "كم")}"
        }
        sunQiblaStrip.visibility = View.VISIBLE
    }

    private fun updateInterferenceBadge() {
        val anomaly = SunQiblaCalculator.evaluateFieldStrength(bStrength)
        if (!anomaly.isAnomalous) {
            interferenceBadgeTv.visibility = View.GONE
            return
        }
        val fieldTxt = f1(anomaly.fieldUt)
        val key = "${anomaly.status}|$fieldTxt|$cachedSunCanVerify|$ar"
        if (key != lastAnomalyBadgeKey) {
            lastAnomalyBadgeKey = key
            interferenceBadgeTv.text = if (cachedSunCanVerify) {
                t(
                    "⚠ |B| = $fieldTxt µT · Calibrate (figure-8) or tap to verify with Sun",
                    "⚠ |B| = $fieldTxt µT · عايِر بشكل 8 أو اضغط للتحقق بالشمس"
                )
            } else {
                t(
                    "⚠ |B| = $fieldTxt µT · Magnetic anomaly — calibrate (figure-8)",
                    "⚠ |B| = $fieldTxt µT · شذوذ مغناطيسي — عايِر الهاتف بشكل 8"
                )
            }
        }
        interferenceBadgeTv.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- language + theme

    private val ar: Boolean by lazy {
        val saved = getSharedPreferences("qibla", MODE_PRIVATE).getString("lang", null)
        if (saved != null) saved == "ar" else resources.configuration.locales[0].language == "ar"
    }
    private fun t(en: String, arabic: String) = if (ar) arabic else en
    private fun f1(x: Double) = String.format(Locale.US, "%.1f", x)
    private fun f5(x: Double) = String.format(Locale.US, "%.5f", x)

    private val dark: Boolean by lazy {
        when (prefs.getString("theme", "system")) {
            "dark" -> true
            "light" -> false
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }
    private val SAHL_BG_DARK = Color.parseColor("#091E18")
    private val SAHL_CARD_DARK = Color.parseColor("#0E2A22")
    private val SAHL_EMERALD = Color.parseColor("#1FD199")
    private val SAHL_GOLD = Color.parseColor("#E5BC54")
    private val SAHL_RED = Color.parseColor("#E5534B")
    private val BG by lazy { if (dark) SAHL_BG_DARK else Color.parseColor("#F4F1EA") }
    private val CARD_BG by lazy { if (dark) SAHL_CARD_DARK else Color.parseColor("#FFFFFF") }
    private val INK by lazy { Color.parseColor(if (dark) "#E9EEEB" else "#1D2421") }
    private val MUTED by lazy { Color.parseColor(if (dark) "#9AA7A1" else "#68716C") }
    private val GREEN by lazy { if (dark) SAHL_EMERALD else Color.parseColor("#127A52") }
    private val GREEN_SOFT by lazy { Color.parseColor(if (dark) "#12352A" else "#E2F2EA") }
    private val GOLD by lazy { SAHL_GOLD }
    private val GOLD_SOFT by lazy { Color.parseColor(if (dark) "#2E2612" else "#FFF4D6") }
    private val ORANGE by lazy { if (dark) SAHL_GOLD else Color.parseColor("#B5621A") }
    private val ORANGE_SOFT by lazy { Color.parseColor(if (dark) "#2E2612" else "#FBEEDD") }
    private val RED by lazy { if (dark) SAHL_RED else Color.parseColor("#B23A3A") }
    private val RED_SOFT by lazy { Color.parseColor(if (dark) "#381B1B" else "#F8E3E3") }
    private val RING by lazy { Color.parseColor(if (dark) "#1D3D33" else "#D9D4C8") }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        SahlCore.catchCrashes(this)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.setBackgroundColor(BG)

        sm = getSystemService(SENSOR_SERVICE) as SensorManager
        updates = AppUpdates(this, ar).apply { onChanged = { updateButton?.text = this.label } }
        tools = QiblaToolsHub(this) {
            Reminders.scheduleNext(this)
            QiblaStore.notifyUpdated(this)
            recreate()
        }
        lm = getSystemService(LOCATION_SERVICE) as LocationManager
        gameSensor = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        rotSensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
        if (rotSensor == null) {
            accelSensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        }
        magSensor = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        linSensor = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)

        vibOn = prefs.getBoolean("vib", true)
        chimeOn = prefs.getBoolean("chime", true)
        ttsOn = prefs.getBoolean("tts", false)
        method = if (prefs.getString("method", "direct") == "strict") "strict" else "direct"
        roomAverageEnabled = QiblaStore.isRoomAverageEnabled(this)
        detailed = prefs.getString("view", "simple") == "detailed"
        loadDeviceTrim()
        guidance = GuidanceController(this, ar).apply {
            this.vibOn = this@MainActivity.vibOn
            this.chimeOn = this@MainActivity.chimeOn
            this.ttsOn = this@MainActivity.ttsOn
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(16))
            setBackgroundColor(BG)
            layoutDirection = if (ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }

        // Header: Title + Voice Toggle + Settings
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = t("Sahl Qibla", "سهل للقبلة"); textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(INK)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        voiceBtn = TextView(this).apply {
            textSize = 15f
            setPadding(dp(10), dp(7), dp(10), dp(7))
            isClickable = true
            setOnClickListener {
                ttsOn = !ttsOn
                prefs.edit().putBoolean("tts", ttsOn).apply()
                guidance.ttsOn = ttsOn
                updateVoiceButton()
                buildSettings()
                Toast.makeText(
                    this@MainActivity,
                    if (ttsOn) t("Voice guidance enabled", "تم تفعيل التوجيه الصوتي")
                    else t("Voice guidance muted", "تم كتم التوجيه الصوتي"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        updateVoiceButton()
        header.addView(voiceBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })

        matBtn = TextView(this).apply {
            text = ""
            contentDescription = t("Prayer-mat mode", "وضع سجادة الصلاة")
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setTextIcon(this, startRes = R.drawable.ic_mosque, tint = GREEN, sizeDp = 20)
            compoundDrawablePadding = 0
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); setStroke(dp(1), RING); cornerRadius = dp(18).toFloat()
            }
            isClickable = true
            setOnClickListener { setMatMode(true) }
        }
        header.addView(matBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })

        header.addView(TextView(this).apply {
            text = t("Settings", "الإعدادات")
            textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(GREEN)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply { setColor(Color.TRANSPARENT); setStroke(dp(1), GREEN); cornerRadius = dp(18).toFloat() }
            isClickable = true
            setOnClickListener { showSettings(true) }
        })
        root.addView(header)

        // Location badge pill (Live GPS vs Saved City vs Sahl Adhan)
        locBadge = TextView(this).apply {
            textSize = 13.5f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isClickable = true
            setOnClickListener { openLocationPicker() }
        }
        root.addView(locBadge, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // Next Prayer Mini-Pill (read-only from SahlAdhan when installed; GONE otherwise)
        nextPrayerPill = TextView(this).apply {
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setTextColor(if (dark) SAHL_EMERALD else GREEN)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
            isClickable = true
            background = GradientDrawable().apply {
                setColor(if (dark) Color.parseColor("#0D2F26") else Color.parseColor("#E6F4EF"))
                setStroke(dp(1), SAHL_GOLD)
                cornerRadius = dp(999).toFloat()
            }
            setOnClickListener {
                runCatching {
                    val launch = packageManager.getLaunchIntentForPackage(SahlPrayerPillClient.ADHAN_PACKAGE)
                    if (launch != null) startActivity(launch)
                }
            }
        }
        root.addView(nextPrayerPill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(6)
        })

        // Mode toggle bar: Compass | Satellite Map | Magnet-Free Sun & Moon
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun styleModeTab(tv: TextView) {
            tv.textSize = 12f
            tv.setTypeface(tv.typeface, Typeface.BOLD)
            tv.gravity = Gravity.CENTER
            tv.maxLines = 1
            tv.isSingleLine = true
            tv.ellipsize = null
            tv.setPadding(dp(6), dp(9), dp(6), dp(9))
            tv.setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, TypedValue.COMPLEX_UNIT_SP)
            tv.isClickable = true
        }
        modeCompassBtn = TextView(this).apply {
            text = t("Compass", "البوصلة")
            styleModeTab(this)
            setOnClickListener { setActiveMode(map = false, shadow = false) }
        }
        modeMapBtn = TextView(this).apply {
            text = t("Map", "الخريطة")
            styleModeTab(this)
            setOnClickListener { setActiveMode(map = true, shadow = false) }
        }
        modeShadowBtn = TextView(this).apply {
            text = t("Sun & Moon", "الشمس والقمر")
            styleModeTab(this)
            setOnClickListener { setActiveMode(map = false, shadow = true) }
        }
        modeRow.addView(modeCompassBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.0f).apply { marginEnd = dp(5) })
        modeRow.addView(modeMapBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.95f).apply { marginEnd = dp(5) })
        modeRow.addView(modeShadowBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1.35f))
        root.addView(modeRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // Shadow Mode sub-bar: Sun vs Moon
        shadowBodyBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        shadowSunBtn = TextView(this).apply {
            text = t("Align with Sun / Shadow", "محاذاة الشمس / الظل")
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(dp(8), dp(7), dp(8), dp(7))
            isClickable = true
            setOnClickListener { shadowUseMoon = false; updateModeButtons(); render() }
        }
        shadowMoonBtn = TextView(this).apply {
            text = t("Align with Moon", "محاذاة القمر")
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(dp(8), dp(7), dp(8), dp(7))
            isClickable = true
            setOnClickListener { shadowUseMoon = true; updateModeButtons(); render() }
        }
        shadowBodyBar.addView(shadowSunBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        shadowBodyBar.addView(shadowMoonBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(shadowBodyBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        updateModeButtons()

        // "sun over the Kaaba" card: only shown around those two days a year
        sunCard = TextView(this).apply {
            textSize = 14.5f; setTextColor(INK); setLineSpacing(0f, 1.15f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(GOLD_SOFT); setStroke(dp(1), GOLD); cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
            setTextIcon(this, startRes = R.drawable.ic_sun, tint = GOLD, sizeDp = 22)
        }
        root.addView(sunCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })

        // Building-level Satellite / Hybrid Qibla Map (zero-magnet fallback, auto-rotation OFF by default)
        val mapHeightPx = max(dp(420), (resources.displayMetrics.heightPixels * 0.62f).toInt())
        qiblaMapView = QiblaMapView(this).apply {
            onPinMovedHaptic = { if (vibOn) guidance.pulse(25) }
            onMapStateChanged = { bearingDeg, qBearing, customPin, rotWithPhone ->
                mapNorthBtn.mapBearingDeg = bearingDeg
                updateMapBadges(qBearing, customPin, rotWithPhone)
            }
            onOfflineChanged = { offline ->
                mapOffline = offline
                mapOfflineBanner.visibility = if (offline) View.VISIBLE else View.GONE
            }
            onCachePrefetchResult = { saved, total ->
                Toast.makeText(
                    this@MainActivity,
                    if (total > 0 && saved > 0) {
                        t("Saved $saved/$total roof tiles for offline use", "تم حفظ $saved من $total بلاطات للاستخدام بدون إنترنت")
                    } else {
                        t("Could not download roof tiles (check connection)", "تعذّر تنزيل البلاطات (تحقق من الاتصال)")
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        mapContainer = FrameLayout(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(SAHL_BG_DARK)
                setStroke(dp(1), SAHL_GOLD)
                cornerRadius = dp(16).toFloat()
            }
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat())
                }
            }
            addView(qiblaMapView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }

        mapBearingBadge = TextView(this).apply {
            textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(SAHL_GOLD)
            maxLines = 1; isSingleLine = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6091E18"))
                setStroke(dp(1), Color.parseColor("#88E5BC54"))
                cornerRadius = dp(18).toFloat()
            }
            setTextIcon(this, startRes = R.drawable.ic_kaaba, tint = SAHL_GOLD, sizeDp = 16)
        }
        mapContainer.addView(mapBearingBadge, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = dp(10); marginStart = dp(10)
        })

        mapLayerToggleBtn = TextView(this).apply {
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.WHITE)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E60E2A22"))
                setStroke(dp(1), SAHL_GOLD)
                cornerRadius = dp(18).toFloat()
            }
            isClickable = true
            setOnClickListener {
                qiblaMapView.toggleLayer()
                updateMapLayerButton()
            }
        }
        updateMapLayerButton()
        mapContainer.addView(mapLayerToggleBtn, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(10); marginEnd = dp(10)
        })

        val mapControlsCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        mapNorthBtn = NorthCompassButton(this).apply {
            contentDescription = t("Reset North", "إعادة الشمال لأعلى")
            setOnClickListener { qiblaMapView.resetNorth() }
        }
        mapControlsCol.addView(mapNorthBtn, LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(8) })

        mapRecenterBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_location)
            setColorFilter(SAHL_EMERALD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = t("Recenter on GPS", "توسيط على موقع GPS")
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6091E18"))
                setStroke(dp(1), Color.parseColor("#991FD199"))
                shape = GradientDrawable.OVAL
            }
            isClickable = true
            setOnClickListener { qiblaMapView.recenterOnGps() }
        }
        mapControlsCol.addView(mapRecenterBtn, LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(8) })

        mapOfflineBtn = TextView(this).apply {
            text = t("Save offline", "حفظ بدون نت")
            textSize = 11.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.parseColor("#D8E2DD"))
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6091E18"))
                setStroke(dp(1), Color.parseColor("#669AA7A1"))
                cornerRadius = dp(16).toFloat()
            }
            setTextIcon(this, startRes = R.drawable.ic_download, tint = SAHL_GOLD, sizeDp = 14)
            isClickable = true
            setOnClickListener {
                Toast.makeText(this@MainActivity, t("Caching map tiles offline…", "جارٍ حفظ الخريطة بدون إنترنت…"), Toast.LENGTH_SHORT).show()
                qiblaMapView.prefetchRoofTiles()
            }
        }
        mapControlsCol.addView(mapOfflineBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })

        mapSavePinBtn = TextView(this).apply {
            text = t("Save pin", "حفظ الدبوس")
            textSize = 11.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(SAHL_GOLD)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E62E2612"))
                setStroke(dp(1), SAHL_GOLD)
                cornerRadius = dp(16).toFloat()
            }
            setTextIcon(this, startRes = R.drawable.ic_star, tint = SAHL_GOLD, sizeDp = 14)
            isClickable = true
            setOnClickListener {
                val pin = qiblaMapView.currentPinLatLon() ?: return@setOnClickListener
                val name = locLabel.ifBlank { "${f5(pin.first)}, ${f5(pin.second)}" } + t(" (Pin)", " (دبوس)")
                Cities.addSaved(this@MainActivity, SavedPlace(name, pin.first, pin.second))
                Toast.makeText(this@MainActivity, t("Saved custom location pin", "تم حفظ الدبوس المخصص"), Toast.LENGTH_SHORT).show()
            }
        }
        mapControlsCol.addView(mapSavePinBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        mapOfflineBanner = TextView(this).apply {
            text = t("Offline — showing cached tiles", "غير متصل — عرض البلاطات المحفوظة")
            textSize = 11.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(SAHL_GOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E62E2612"))
                setStroke(dp(1), SAHL_GOLD)
                cornerRadius = dp(12).toFloat()
            }
        }
        mapContainer.addView(mapOfflineBanner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(48)
        })

        mapContainer.addView(mapControlsCol, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            bottomMargin = dp(10); marginEnd = dp(10)
        })

        mapHintTv = TextView(this).apply {
            textSize = 11.5f; setTextColor(Color.parseColor("#D8E2DD"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC091E18"))
                cornerRadius = dp(12).toFloat()
            }
            text = t("Long-press your exact building to place pin", "اضغط مطولًا على مبناك لتحديد موقعك بدقة")
        }
        mapContainer.addView(mapHintTv, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            bottomMargin = dp(10); marginStart = dp(10); marginEnd = dp(136)
        })
        root.addView(mapContainer, LinearLayout.LayoutParams(MATCH_PARENT, mapHeightPx).apply { topMargin = dp(10) })

        qView = QiblaView(this).apply {
            faceColor = if (dark) SAHL_CARD_DARK else Color.parseColor("#FBFAF7")
            tickColor = Color.parseColor(if (dark) "#3A544B" else "#B8B2A5")
            markerColor = INK
            arrowColor = GREEN
            ringColor = RING
            cardinalColor = MUTED
            northColor = RED
            arabicLabels = ar
            showBubbleLevel = true
            maxSizePx = (resources.displayMetrics.heightPixels * 0.41f).toInt().coerceIn(dp(230), dp(340))
        }
        root.addView(qView, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(8)
        })

        turnTv = TextView(this).apply {
            textSize = 23f; setTypeface(typeface, Typeface.BOLD); setTextColor(INK); gravity = Gravity.CENTER
        }
        root.addView(turnTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        statusTv = TextView(this).apply {
            textSize = 14.5f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }
        root.addView(statusTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // Compact Sun-Qibla Verification Strip (shown when the sun is up for magnet-free sanity check)
        sunQiblaStrip = TextView(this).apply {
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setTextColor(if (dark) SAHL_GOLD else Color.parseColor("#7A5908"))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            visibility = View.GONE
            isClickable = true
            background = GradientDrawable().apply {
                setColor(GOLD_SOFT)
                setStroke(dp(1), GOLD)
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener { setShadowMode(true) }
        }
        root.addView(sunQiblaStrip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

        // Live Hot / Cold Magnetic Cleanliness Meter (strict read-only diagnostic alongside calibration pill)
        radarCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                setColor(CARD_BG)
                setStroke(dp(1), RING)
                cornerRadius = dp(14).toFloat()
            }
        }
        val radarTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        meterTv = TextView(this).apply {
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(MUTED)
            text = t("Magnetic Field Cleanliness", "نقاء المجال المغناطيسي")
        }
        radarUtTv = TextView(this).apply {
            textSize = 12f; setTypeface(typeface, Typeface.BOLD); setTextColor(SAHL_GOLD)
            gravity = Gravity.END
        }
        radarTopRow.addView(meterTv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        radarTopRow.addView(radarUtTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        radarCard.addView(radarTopRow)
        meter = MeterView(this).apply { trackColor = RING }
        radarCard.addView(meter, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        radarCoachTv = TextView(this).apply {
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(MUTED)
        }
        radarCard.addView(radarCoachTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(5) })
        interferenceBadgeTv = TextView(this).apply {
            textSize = 11.8f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setTextColor(if (dark) Color.parseColor("#FFD275") else Color.parseColor("#8A4A08"))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
            isClickable = true
            background = GradientDrawable().apply {
                setColor(if (dark) Color.parseColor("#3B290E") else Color.parseColor("#FFF0D1"))
                setStroke(dp(1), Color.parseColor("#D99429"))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                if (cachedSunCanVerify) {
                    setShadowMode(true)
                } else {
                    calibExpanded = true
                    calibCard.visibility = View.VISIBLE
                    calibView.visibility = View.VISIBLE
                    calibToggleTv.text = t("Hide calibration helper", "إخفاء مساعد المعايرة")
                }
            }
        }
        radarCard.addView(interferenceBadgeTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(7) })
        root.addView(radarCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // One-tap Verified Carry-In Lock / Release Magnet-Free Lock button
        carryLockBtn = TextView(this).apply {
            textSize = 14f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
            isClickable = true
            setOnClickListener {
                if (src == Src.CARRY || src == Src.WALL) {
                    resetFix()
                    Toast.makeText(
                        this@MainActivity,
                        t("Returned to live compass", "تمت العودة للبوصلة المباشرة"),
                        Toast.LENGTH_SHORT
                    ).show()
                    render()
                } else {
                    activateCarryInLock()
                }
            }
        }
        root.addView(carryLockBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // Smart Indoor Clean-Spot Guide (shown ONLY when stuck indoors with interference — zero guesswork)
        indoorRescueCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(11), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(CARD_BG)
                setStroke(dp(1), SAHL_EMERALD)
                cornerRadius = dp(14).toFloat()
            }
        }
        indoorRescueCard.addView(TextView(this).apply {
            text = t("Indoor Auto-Lock Ready", "التثبيت التلقائي للداخل جاهز")
            textSize = 13.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(GREEN)
            setTextIcon(this, startRes = R.drawable.ic_target, tint = GREEN, sizeDp = 16)
        })
        indoorRescueBodyTv = TextView(this).apply {
            textSize = 12.5f; setTextColor(MUTED); setLineSpacing(0f, 1.15f)
        }
        indoorRescueCard.addView(indoorRescueBodyTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        indoorRescueSkyBtn = TextView(this).apply {
            textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(GOLD); gravity = Gravity.CENTER
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = GradientDrawable().apply {
                setColor(GOLD_SOFT); setStroke(dp(1), GOLD); cornerRadius = dp(10).toFloat()
            }
            visibility = View.GONE
            isClickable = true
            setOnClickListener {
                val nowMs = System.currentTimeMillis()
                val (_, sunAlt) = Astro.sun(nowMs, lat, lon)
                val (_, moonAlt) = Astro.moon(nowMs, lat, lon)
                shadowUseMoon = sunAlt <= 3.0 && moonAlt > 3.0
                setActiveMode(map = false, shadow = true)
            }
        }
        indoorRescueCard.addView(indoorRescueSkyBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(indoorRescueCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // One-tap Sky Auto-Tune button (shown in Sun/Moon mode when body is visible & gyro available)
        skyTuneBtn = TextView(this).apply {
            textSize = 14.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(GREEN); gravity = Gravity.CENTER
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = GradientDrawable().apply {
                setColor(GREEN_SOFT); setStroke(dp(1), GREEN); cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
            isClickable = true
            setTextIcon(this, startRes = R.drawable.ic_target, tint = GREEN, sizeDp = 18)
            setOnClickListener { lockFromSkyBody() }
        }
        root.addView(skyTuneBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // Kaaba-only test toggle (shown only when physically at/near the Kaaba and directionDefined() suppresses the arrow)
        kaabaTestBtn = TextView(this).apply {
            textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(GOLD); gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(GOLD_SOFT); setStroke(dp(1), GOLD); cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
            isClickable = true
            setOnClickListener {
                kaabaTestMode = !kaabaTestMode
                smX = Double.NaN
                render()
            }
        }
        root.addView(kaabaTestBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        // Expandable Calibration & Interference Helper
        calibCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(ORANGE_SOFT); setStroke(dp(1), GOLD); cornerRadius = dp(12).toFloat()
            }
            visibility = View.GONE
        }
        calibToggleTv = TextView(this).apply {
            textSize = 13.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(ORANGE); gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                calibExpanded = !calibExpanded
                calibView.visibility = if (calibExpanded) View.VISIBLE else View.GONE
                updateCalibHeader()
            }
        }
        calibView = CalibrationView(this).apply { visibility = View.GONE }
        calibCard.addView(calibToggleTv)
        calibCard.addView(calibView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(calibCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        updateCalibHeader()

        // Magnetic Cleanliness Meter is mounted above in radarCard

        // Room-averaging progress indicator (separate from live magnetic-field quality)
        avgTv = TextView(this).apply { textSize = 13f; setTextColor(MUTED) }
        root.addView(avgTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        avgMeter = MeterView(this).apply { trackColor = RING }
        root.addView(avgMeter, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })

        infoTv = TextView(this).apply { textSize = 13f; setTextColor(MUTED); setLineSpacing(0f, 1.15f) }
        root.addView(infoTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        globe = GlobeView(this).apply {
            if (dark) { oceanColor = Color.parseColor("#14262A"); gridColor = Color.parseColor("#22393D"); edgeColor = Color.parseColor("#2F4B50") }
            pathColor = GREEN; textColor = MUTED
        }
        root.addView(globe, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })

        mainView = root
        settingsView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
            setBackgroundColor(BG)
            layoutDirection = if (ar) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            visibility = View.GONE
        }
        buildSettings()
        val both = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(mainView); addView(settingsView) }
        scroll = ScrollView(this).apply {
            addView(both)
            setBackgroundColor(BG)
            clipToPadding = false
        }

        // prayer-mat mode: dark full screen, dim straightedge arrow, single gentle tick on lock; tap anywhere to exit
        matDial = QiblaView(this).apply {
            faceColor = Color.BLACK; tickColor = Color.parseColor("#1E2A26"); markerColor = Color.parseColor("#3A4743")
            arrowColor = Color.parseColor("#2E8F66"); ringColor = Color.parseColor("#1A2420")
            cardinalColor = Color.parseColor("#3A4743"); northColor = Color.parseColor("#7A3633")
            arabicLabels = ar
            straightedgeMode = true
        }
        matTv = TextView(this).apply {
            textSize = 15f; setTextColor(Color.parseColor("#55625C")); gravity = Gravity.CENTER
        }
        val matCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(matDial, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(matTv, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(18) })
            addView(TextView(this@MainActivity).apply {
                text = t("Tap anywhere to exit", "اضغط في أي مكان للخروج"); textSize = 13f
                setTextColor(Color.parseColor("#3A4743")); gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
        matOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { setMatMode(false) }
            addView(matCol, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        frameRoot = FrameLayout(this).apply {
            setBackgroundColor(BG)
            addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(matOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        setContentView(frameRoot)
        applyScrollableWindowInsets(frameRoot, scroll, matOverlay)
        applySystemBarAppearance()

        if (savedInstanceState != null) {
            mapMode = savedInstanceState.getBoolean("mapMode", false)
            shadowMode = !mapMode && savedInstanceState.getBoolean("shadowMode", false)
            shadowUseMoon = savedInstanceState.getBoolean("shadowUseMoon", false)
            calibExpanded = savedInstanceState.getBoolean("calibExpanded", false)
            kaabaTestRestore = savedInstanceState.getBoolean("kaabaTestMode", false)
            shadowBodyBar.visibility = if (shadowMode) View.VISIBLE else View.GONE
            updateModeButtons()
            calibView.visibility = if (calibExpanded) View.VISIBLE else View.GONE
            updateCalibHeader()
            if (savedInstanceState.getBoolean("matMode", false)) setMatMode(true)
        }
        if (savedInstanceState?.getBoolean("settingsOpen", false) == true) showSettings(true)
        updateBackCallback()

        // Restore saved city/last known position immediately, or fall back to SahlAdhan Union location off the UI thread
        val snap = QiblaStore.load(this)
        if (snap != null) {
            val lbl = snap.locationLabel.ifBlank { t("last known position", "آخر موقع معروف") }
            restoredGpsSnapshot = snap.locationSource == QiblaStore.SOURCE_GPS
            lastStoreLat = snap.lat
            lastStoreLon = snap.lon
            lastStoreSource = snap.locationSource
            lastStoreAt = SystemClock.elapsedRealtime()
            setLocation(snap.lat, snap.lon, 0.0, -1f, lbl, snap.locationSource, persist = false)
        } else {
            querySahlAdhanLocationAsync()
        }
        updateLocationBadge()
    }

    private fun querySahlAdhanLocationAsync() {
        val appCtx = applicationContext
        runIo {
            val adhanLoc = Cities.querySahlAdhanLocation(appCtx) ?: return@runIo
            handler.post {
                if (isFinishing || isDestroyed || !lat.isNaN()) return@post
                val lbl = adhanLoc.third.ifBlank { t("Sahl Adhan", "سهل للأذان") }
                restoredGpsSnapshot = false
                setLocation(adhanLoc.first, adhanLoc.second, 0.0, -1f, lbl, QiblaStore.SOURCE_SAHL_ADHAN)
            }
        }
    }

    private fun applyScrollableWindowInsets(container: View, scrollable: ScrollView, overlay: View) {
        val baseBottom = dp(16)
        container.setOnApplyWindowInsetsListener { v, insets ->
            val (il, it, ir, ib) = if (Build.VERSION.SDK_INT >= 30) {
                val topMask = android.view.WindowInsets.Type.statusBars() or
                    android.view.WindowInsets.Type.displayCutout()
                val topIns = insets.getInsets(topMask)
                val navIns = insets.getInsets(android.view.WindowInsets.Type.navigationBars())
                val imeIns = insets.getInsets(android.view.WindowInsets.Type.ime())
                intArrayOf(
                    max(topIns.left, navIns.left),
                    topIns.top,
                    max(topIns.right, navIns.right),
                    max(navIns.bottom, imeIns.bottom)
                )
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            v.setPadding(il, it, ir, ib)
            scrollable.setPadding(0, 0, 0, baseBottom)
            overlay.setPadding(0, 0, 0, 0)
            insets
        }
        container.requestApplyInsets()
    }

    private fun setTextIcon(tv: TextView, startRes: Int? = null, endRes: Int? = null, tint: Int, sizeDp: Int = 20, padDp: Int = 6) {
        val px = dp(sizeDp)
        val s = startRes?.let { getDrawable(it)?.mutate()?.apply { setBounds(0, 0, px, px); setTint(tint) } }
        val e = endRes?.let { getDrawable(it)?.mutate()?.apply { setBounds(0, 0, px, px); setTint(tint) } }
        tv.compoundDrawablePadding = dp(padDp)
        tv.setCompoundDrawablesRelative(s, null, e, null)
    }

    private fun formatUncertaintyDeg(errDeg: Double): String =
        if (errDeg < 10.0) "±${f1(errDeg)}°" else "±${errDeg.roundToInt()}°"

    private fun applySystemBarAppearance() {
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        }
    }

    private fun updateVoiceButton() {
        voiceBtn.text = ""
        voiceBtn.contentDescription = t("Voice guidance", "التوجيه الصوتي")
        setTextIcon(voiceBtn, startRes = if (ttsOn) R.drawable.ic_volume_on else R.drawable.ic_volume_off,
            tint = if (ttsOn) GREEN else MUTED, sizeDp = 20)
        voiceBtn.compoundDrawablePadding = 0
        voiceBtn.setTextColor(if (ttsOn) GREEN else MUTED)
        voiceBtn.background = GradientDrawable().apply {
            setColor(if (ttsOn) GREEN_SOFT else Color.TRANSPARENT)
            setStroke(dp(1), if (ttsOn) GREEN else RING)
            cornerRadius = dp(18).toFloat()
        }
    }

    private fun setActiveMode(map: Boolean, shadow: Boolean) {
        mapMode = map
        shadowMode = !map && shadow
        shadowBodyBar.visibility = if (shadowMode) View.VISIBLE else View.GONE
        updateModeButtons()
        render()
    }

    private fun setShadowMode(on: Boolean) = setActiveMode(map = false, shadow = on)

    private fun updateMapLayerButton() {
        val isSat = qiblaMapView.layer == QiblaMapView.Layer.SATELLITE
        mapLayerToggleBtn.text = if (isSat) t("Satellite", "قمر صناعي") else t("Streets", "شوارع")
        setTextIcon(mapLayerToggleBtn, startRes = R.drawable.ic_map, tint = SAHL_GOLD, sizeDp = 15)
    }

    private fun updateMapBadges(qBearing: Double, customPin: Boolean, @Suppress("UNUSED_PARAMETER") rotWithPhone: Boolean) {
        val badge = QiblaMapMath.formatBearingBadge(qBearing, ar)
        val kmVal = if (!lat.isNaN()) SunQiblaCalculator.wgs84GeodesicToKaaba(lat, lon).distanceKm else Double.NaN
        val km = if (kmVal.isFinite()) String.format(Locale.US, "%,.1f", kmVal) else "—"
        mapBearingBadge.text = "$badge · $km ${t("km", "كم")}"
        mapSavePinBtn.visibility = if (customPin) View.VISIBLE else View.GONE
        mapHintTv.text = when {
            customPin -> t("Custom pin · Tap GPS to reset", "دبوس مخصص · اضغط GPS لإعادة الضبط")
            locSource == QiblaStore.SOURCE_GPS && locAcc > 25f ->
                t("Indoor GPS ±${locAcc.toInt()} m · Long-press your exact building",
                  "دقة GPS ±${locAcc.toInt()} م · اضغط مطولًا على مبناك")
            else -> t("Long-press your exact building to place pin", "اضغط مطولًا على مبناك لتحديد موقعك بدقة")
        }
    }

    private fun updateModeButtons() {
        val cSel = !shadowMode && !mapMode
        val mSel = mapMode
        val shSel = shadowMode && !mapMode
        modeCompassBtn.setTextColor(if (cSel) GREEN else MUTED)
        setTextIcon(modeCompassBtn, startRes = R.drawable.ic_compass, tint = if (cSel) GREEN else MUTED, sizeDp = 15, padDp = 4)
        modeCompassBtn.background = GradientDrawable().apply {
            setColor(if (cSel) GREEN_SOFT else Color.TRANSPARENT)
            setStroke(dp(1), if (cSel) GREEN else RING)
            cornerRadius = dp(12).toFloat()
        }
        modeMapBtn.setTextColor(if (mSel) SAHL_GOLD else MUTED)
        setTextIcon(modeMapBtn, startRes = R.drawable.ic_map, tint = if (mSel) SAHL_GOLD else MUTED, sizeDp = 15, padDp = 4)
        modeMapBtn.background = GradientDrawable().apply {
            setColor(if (mSel) GOLD_SOFT else Color.TRANSPARENT)
            setStroke(dp(1), if (mSel) SAHL_GOLD else RING)
            cornerRadius = dp(12).toFloat()
        }
        modeShadowBtn.setTextColor(if (shSel) GOLD else MUTED)
        setTextIcon(modeShadowBtn, startRes = R.drawable.ic_sun, tint = if (shSel) GOLD else MUTED, sizeDp = 15, padDp = 4)
        modeShadowBtn.background = GradientDrawable().apply {
            setColor(if (shSel) GOLD_SOFT else Color.TRANSPARENT)
            setStroke(dp(1), if (shSel) GOLD else RING)
            cornerRadius = dp(12).toFloat()
        }
        val sSel = !shadowUseMoon
        shadowSunBtn.setTextColor(if (sSel) GOLD else MUTED)
        setTextIcon(shadowSunBtn, startRes = R.drawable.ic_sun, tint = if (sSel) GOLD else MUTED, sizeDp = 16)
        setTextIcon(shadowMoonBtn, startRes = R.drawable.ic_moon, tint = if (!sSel) GOLD else MUTED, sizeDp = 16)
        shadowSunBtn.background = GradientDrawable().apply {
            setColor(if (sSel) GOLD_SOFT else Color.TRANSPARENT)
            setStroke(dp(1), if (sSel) GOLD else RING)
            cornerRadius = dp(10).toFloat()
        }
        shadowMoonBtn.setTextColor(if (!sSel) GOLD else MUTED)
        shadowMoonBtn.background = GradientDrawable().apply {
            setColor(if (!sSel) GOLD_SOFT else Color.TRANSPARENT)
            setStroke(dp(1), if (!sSel) GOLD else RING)
            cornerRadius = dp(10).toFloat()
        }
    }

    private fun updateCalibHeader() {
        calibToggleTv.text = if (calibExpanded) {
            t("Hide calibration & field guide", "إخفاء دليل المعايرة والمجال")
        } else {
            t("Magnetic interference / calibration guide", "دليل المعايرة والتشويش المغناطيسي")
        }
        setTextIcon(
            calibToggleTv,
            startRes = if (calibExpanded) R.drawable.ic_expand_more else R.drawable.ic_chevron_right,
            tint = ORANGE,
            sizeDp = 18
        )
    }

    private fun isSystemLocationEnabled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 28) {
                lm.isLocationEnabled
            } else {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun updateLocationBadge(now: Long = SystemClock.elapsedRealtime()) {
        val nearKaaba = !lat.isNaN() && Reliability.isNearKaaba(lat, lon)
        val distM = if (!lat.isNaN()) Astro.distanceKm(lat, lon) * 1000.0 else Double.POSITIVE_INFINITY
        val bearingErr = if (nearKaaba && locSource == QiblaStore.SOURCE_GPS && locAcc > 0f)
            Reliability.bearingUncertaintyDeg(lat, lon, locAcc) else 0.0
        val showErr = locSource == QiblaStore.SOURCE_GPS && locAcc > 0f &&
            (distM < Reliability.KAABA_CLOSE_RADIUS_M || bearingErr >= 2.0)
        val errSuffix = if (showErr) " · \u2066${formatUncertaintyDeg(bearingErr)}\u2069" else ""
        val isSahlAdhan = !lat.isNaN() && locSource == QiblaStore.SOURCE_SAHL_ADHAN && !nearKaaba
        val isUpdatingGps = locSource == QiblaStore.SOURCE_GPS && locAt == 0L && restoredGpsSnapshot
        val locEnabled = isSystemLocationEnabled()
        val waitingForGps = lat.isNaN() || isUpdatingGps
        val elapsedMs = if (waitingForGps && locSearchStartedAt > 0L) (now - locSearchStartedAt).coerceAtLeast(0L) else 0L
        val waitPhase = Reliability.locationWaitPhase(locEnabled, waitingForGps, elapsedMs)
        val waitSecs = Reliability.locationWaitSeconds(elapsedMs)
        val waitSuffix = if (elapsedMs >= Reliability.LOCATION_SHOW_ELAPSED_MS) " (${waitSecs}${t("s", " ث")})" else ""
        val text = when {
            lat.isNaN() && waitPhase == Reliability.LocationWaitPhase.LOCATION_OFF ->
                t("Location is off — pick a city or enable GPS", "الموقع مغلق — اختر مدينة أو فعّل GPS")
            lat.isNaN() && waitPhase == Reliability.LocationWaitPhase.SEARCHING_SLOW ->
                t("GPS slow indoors$waitSuffix — tap to pick a city", "GPS بطيء في الداخل$waitSuffix — اضغط لاختيار مدينة")
            lat.isNaN() -> t("Choose City / Enable GPS$waitSuffix", "اختر مدينة / فعّل GPS$waitSuffix")
            isUpdatingGps && waitPhase == Reliability.LocationWaitPhase.LOCATION_OFF ->
                t("Location is off", "الموقع مغلق") + (if (locLabel.isNotBlank()) " · $locLabel" else "")
            isUpdatingGps && waitPhase == Reliability.LocationWaitPhase.SEARCHING_SLOW ->
                t("Using saved location · GPS slow$waitSuffix", "استخدام الموقع المحفوظ · GPS بطيء$waitSuffix")
            isUpdatingGps -> t("Updating location…$waitSuffix", "جاري تحديث الموقع…$waitSuffix") +
                (if (locLabel.isNotBlank()) " · $locLabel" else "")
            locSource == QiblaStore.SOURCE_GPS -> t("Live GPS", "GPS مباشر") +
                (if (locLabel.isNotBlank()) " · $locLabel" else "") + errSuffix
            nearKaaba && (locSource == QiblaStore.SOURCE_CITY || locSource == QiblaStore.SOURCE_SAHL_ADHAN) ->
                t("Tap for Live GPS (near Kaaba: ", "اضغط لتفعيل GPS المباشر (قريب من الكعبة: ") + locLabel + ")"
            locSource == QiblaStore.SOURCE_CITY -> t("Saved City: ", "مدينة محفوظة: ") + locLabel
            locSource == QiblaStore.SOURCE_SAHL_ADHAN -> t("Sahl Adhan: ", "سهل للأذان: ") + locLabel
            locSource == QiblaStore.SOURCE_MANUAL -> t("Manual: ", "يدوي: ") + locLabel
            else -> t("Saved: ", "محفوظ: ") + locLabel
        }
        val badgeIcon = when {
            waitPhase == Reliability.LocationWaitPhase.LOCATION_OFF -> R.drawable.ic_warning
            lat.isNaN() || isUpdatingGps || locSource == QiblaStore.SOURCE_GPS -> R.drawable.ic_location
            nearKaaba && (locSource == QiblaStore.SOURCE_CITY || locSource == QiblaStore.SOURCE_SAHL_ADHAN) -> R.drawable.ic_warning
            locSource == QiblaStore.SOURCE_CITY -> R.drawable.ic_city
            isSahlAdhan -> R.drawable.ic_mosque
            locSource == QiblaStore.SOURCE_MANUAL -> R.drawable.ic_edit
            else -> R.drawable.ic_location
        }
        val isLive = locSource == QiblaStore.SOURCE_GPS && !lat.isNaN() && !isUpdatingGps
        val warnNear = waitPhase == Reliability.LocationWaitPhase.LOCATION_OFF || (nearKaaba && (!isLive || bearingErr >= 5.0))
        val badgeColor = when { warnNear -> ORANGE; isLive -> GREEN; else -> GOLD }
        val badgeKey = "$badgeColor|$badgeIcon|$text"
        if (badgeKey == lastLocBadgeKey) return
        lastLocBadgeKey = badgeKey
        locBadge.text = text
        locBadge.setTextColor(badgeColor)
        setTextIcon(locBadge, startRes = badgeIcon, tint = badgeColor, sizeDp = 18)
        locBadge.background = GradientDrawable().apply {
            setColor(when { warnNear -> ORANGE_SOFT; isLive -> GREEN_SOFT; else -> GOLD_SOFT })
            setStroke(dp(1), badgeColor)
            cornerRadius = dp(14).toFloat()
        }
    }

    private fun trimSourceLabel(source: String): String = when (source) {
        "Sun" -> t("Sun", "الشمس")
        "Moon" -> t("Moon", "القمر")
        else -> source
    }

    private fun loadDeviceTrim() {
        val raw = if (prefs.contains("device_trim_bits")) {
            Double.fromBits(prefs.getLong("device_trim_bits", 0L))
        } else 0.0
        deviceTrimDeg = Reliability.normalizeDeviceTrim(raw)
        deviceTrimSource = if (deviceTrimDeg == 0.0) "" else (prefs.getString("device_trim_source", "") ?: "")
        deviceTrimAt = if (deviceTrimDeg == 0.0) 0L else prefs.getLong("device_trim_at", 0L)
    }

    private fun saveDeviceTrim(trimDeg: Double, source: String) {
        val clean = Reliability.normalizeDeviceTrim(trimDeg)
        val nowMs = if (clean == 0.0) 0L else System.currentTimeMillis()
        deviceTrimDeg = clean
        deviceTrimSource = if (clean == 0.0) "" else source
        deviceTrimAt = nowMs
        prefs.edit()
            .putLong("device_trim_bits", clean.toBits())
            .putString("device_trim_source", deviceTrimSource)
            .putLong("device_trim_at", nowMs)
            .apply()
        resetFix()
        buildSettings()
    }

    /**
     * One-tap Sky Auto-Tune & Device Compass Calibration:
     * Pointing the top of the phone toward the real Sun or Moon in Shadow Mode anchors the gyro
     * directly against the true celestial azimuth (using 3D tilt-compensated azimuth, zero magnetic
     * declination, and disabling/zeroing roomBias) for 2 minutes, AND measures any clean-field
     * magnetometer bias so it can optionally be saved as a persistent Device Compass Trim.
     */
    private fun lockFromSkyBody() {
        val now = SystemClock.elapsedRealtime()
        val gh = skyGameHeading ?: gameHeading
        if (lat.isNaN() || gameSensor == null || gh == null || !Reliability.fresh(now, gameAt, Reliability.SENSOR_MAX_AGE_MS)) {
            Toast.makeText(
                this,
                t("Aim the top of the phone toward the sky to lock", "وجّه أعلى الهاتف نحو السماء للمعايرة"),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val nowMs = System.currentTimeMillis()
        val (az, alt) = if (shadowUseMoon) Astro.moon(nowMs, lat, lon) else Astro.sun(nowMs, lat, lon)
        if (alt <= 0.0) {
            Toast.makeText(
                this,
                t("Selected body is below the horizon", "الجرم المختار تحت الأفق حاليًا"),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val skyOffset = Reliability.skyCalibrationOffset(az, gh) ?: return

        val bodyName = if (shadowUseMoon) t("Moon", "القمر") else t("Sun", "الشمس")
        val mh = skyMagHeading ?: magHeading
        val g = geo
        val qNow = evalQuality()
        val feNow = fieldError()
        val matchOk = feNow != null && CompassTuner.earthFieldMatch(feNow.first, feNow.second) >= CompassTuner.MIN_EARTH_FIELD_MATCH
        val rawTrue = if (mh != null && g != null && Reliability.fresh(now, magAt, Reliability.SENSOR_MAX_AGE_MS)) {
            Reliability.trueHeading(mh, g.declination.toDouble())
        } else null
        val fusedHeadingNow = currentHeading()
        val comparisonHeading = rawTrue ?: fusedHeadingNow
        val measuredTrim = if (rawTrue != null) Reliability.computeDeviceTrim(az, rawTrue) else null
        val canSaveTrim = measuredTrim != null && highAccuracyCalibrated() && matchOk && (qNow == Q.GOOD || qNow == Q.FAIR)

        fun applySessionLock() {
            tuner.setSunCalibrationActive(true)
            stepGate.reset()
            greenGyroHold.reset()
            indoorLock.reset()
            offset = skyOffset
            src = Src.SKY
            anchorAt = now
            skyAnchorAt = now
            skyBodyIsMoon = shadowUseMoon
            smX = Double.NaN
            if (vibOn) guidance.pulse(60)
            buildSettings()
            setShadowMode(false)
        }

        if (comparisonHeading == null) {
            applySessionLock()
            Toast.makeText(
                this,
                t("Compass fine-tuned from $bodyName (gyro locked for 2 min)", "تمت معايرة البوصلة من $bodyName (تثبيت الجيروسكوب لدقيقتين)"),
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val rawDelta = Astro.norm180(az - comparisonHeading)
        val dirWord = if (rawDelta >= 0) t("left", "يسارًا") else t("right", "يمينًا")
        val signTxt = (if (rawDelta >= 0) "+" else "") + f1(rawDelta) + "°"
        val fieldDesc = when {
            rawTrue == null -> t("Anchored directly to gyro — session lock only", "مثبّت مباشرة على الجيروسكوب — تثبيت مؤقت فقط")
            qNow == Q.GOOD && matchOk -> t("Clean magnetic field (safe to save)", "مجال مغناطيسي نظيف (آمن للحفظ)")
            qNow == Q.FAIR && matchOk -> t("Fair magnetic field (safe to save)", "مجال مغناطيسي مقبول (آمن للحفظ)")
            else -> t("Indoor magnetic interference — session lock only (step outside to save permanently)",
                      "تشويش مغناطيسي داخلي — تثبيت مؤقت فقط (اخرج لمكان مفتوح للحفظ الدائم)")
        }
        val msg = if (abs(rawDelta) > Reliability.MAX_DEVICE_TRIM_DEG) {
            t("Measured offset: $signTxt (too large > ±20° to save; check for nearby metal/magnets).\n\nField: $fieldDesc",
              "الانحراف المقاس: $signTxt (كبير جدًا > ±20° للحفظ؛ تحقق من المعادن/المغناطيس القريب).\n\nالمجال: $fieldDesc")
        } else {
            t("Your compass pointed ${f1(abs(rawDelta))}° $dirWord of the $bodyName (trim: $signTxt).\n\nField: $fieldDesc",
              "أشارت بوصلتك ${f1(abs(rawDelta))}° $dirWord عن $bodyName (التصحيح: $signTxt).\n\nالمجال: $fieldDesc")
        }

        val lockAction = SahlUi.Action(t("Lock 2 min (this session)", "تثبيت دقيقتين (هذه الجلسة)"), primary = true) {
            applySessionLock()
            Toast.makeText(
                this,
                t("Compass fine-tuned from $bodyName (gyro locked for 2 min)", "تمت معايرة البوصلة من $bodyName (تثبيت الجيروسكوب لدقيقتين)"),
                Toast.LENGTH_SHORT
            ).show()
        }
        val cancelAction = SahlUi.Action(t("Cancel", "إلغاء"))
        val trimVal = measuredTrim
        val actions = if (canSaveTrim && trimVal != null) {
            val trimSign = (if (trimVal >= 0) "+" else "") + f1(trimVal) + "°"
            listOf(lockAction, SahlUi.Action(t("Save Device Trim ($trimSign)", "حفظ تصحيح الجهاز ($trimSign)")) {
                saveDeviceTrim(trimVal, if (shadowUseMoon) "Moon" else "Sun")
                applySessionLock()
                Toast.makeText(
                    this,
                    t("Saved Device Trim $trimSign for all locations", "تم حفظ تصحيح الجهاز $trimSign لجميع المواقع"),
                    Toast.LENGTH_SHORT
                ).show()
            }, cancelAction)
        } else listOf(cancelAction, lockAction)
        SahlUi.sahlDialog(this, t("Sky Calibration ($bodyName)", "المعايرة من $bodyName"), msg, actions = actions)
    }

    /**
     * Captures the currently verified strict Green lock into a 90-second magnet-free Carry-In Gyro Lock
     * so the user can step from a clean spot (window, doorway, balcony) back to their indoor prayer spot
     * without steel rebar or doorframes breaking their verified Qibla lock.
     */
    private fun activateCarryInLock(automatic: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        val gh = gameHeading
        val o = offset
        val rawCleanLive = src == Src.GOOD &&
            Reliability.fresh(now, rawCleanLockAt, 600L) &&
            magAccuracy == SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        val strictGreenLive = src == Src.GOOD && (
            rawCleanLive || CompassLockEngine.isStrictGreenLock(
                quality = evalQuality(now),
                magAccuracy = magAccuracy,
                rotAccuracy = rotAccuracy,
                headingStable = isHeadingStable(now)
            )
        )
        if (!strictGreenLive || gameSensor == null || gh == null || o == null ||
            !Reliability.fresh(now, gameAt, Reliability.SENSOR_MAX_AGE_MS)) {
            if (!automatic) {
                Toast.makeText(
                    this,
                    t("Wait for a verified green lock first", "انتظر قفلًا أخضر موثوقًا أولًا"),
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        engageCarryInFromVerified(Astro.norm360(gh + o), gh, now, automatic = automatic)
    }

    /**
     * Hands off a genuinely verified, settled strict Green heading onto the 90-second magnet-free
     * gyroscope carry lock. Called ONLY from a verified strict Green lock (either auto-captured
     * after finding a clean spot indoors, or seamlessly when walking from a clean spot into room metal).
     */
    private fun engageCarryInFromVerified(
        verifiedTrueHeadingDeg: Double,
        gyroHeadingDeg: Double,
        now: Long,
        automatic: Boolean,
        horizontalSlabVerified: Boolean = false
    ) {
        val st = indoorLock.anchorFromVerifiedGreen(
            verifiedTrueHeadingDeg = verifiedTrueHeadingDeg,
            gyroHeadingDeg = gyroHeadingDeg,
            nowMs = now,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            strictGreenVerified = true,
            settled = true
        )
        if (!st.isActive) return
        tuner.setSunCalibrationActive(true)
        stepGate.reset()
        greenGyroHold.reset()
        rawCleanLock.reset()
        rawCleanLockAt = 0L
        rawCleanLockMode = InstantCleanRawLock.Mode.NONE
        carryHorizontalSlabVerified = horizontalSlabVerified
        src = Src.CARRY
        anchorAt = now
        stuckIndoorsSince = 0L
        hadIndoorInterference = false
        if (vibOn) {
            guidance.pulse(50)
            if (automatic) handler.postDelayed({ guidance.pulse(50) }, 130)
        }
        if (automatic && chimeOn) guidance.playChime()
        Toast.makeText(
            this,
            when {
                horizontalSlabVerified -> t(
                    "Horizontal Earth field verified — locked for 90s magnet-free",
                    "تم التحقق من المجال الأفقي للأرض — مثبّت لـ 90 ثانية بدون مغناطيس"
                )
                automatic -> t(
                    "Clean spot locked! Walk calmly to your prayer mat (90s magnet-free)",
                    "تم التقاط مكان نظيف! امشِ بهدوء لسجادتك (90 ث بدون مغناطيس)"
                )
                else -> t(
                    "Locked for 90s — walk calmly to your prayer spot",
                    "تم التثبيت لـ 90 ثانية — امشِ بهدوء إلى مكان الصلاة"
                )
            },
            Toast.LENGTH_SHORT
        ).show()
    }

    // ---------------------------------------------------------------- Offline City Picker & Saved Places

    private fun pickerRow(text: String, iconRes: Int?, fg: Int, fill: Int, stroke: Int, bold: Boolean, onClick: () -> Unit) =
        TextView(this).apply {
            this.text = text
            textSize = 14.5f; setTextColor(fg)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            minHeight = dp(44)
            gravity = Gravity.CENTER_VERTICAL
            if (iconRes != null) setTextIcon(this, startRes = iconRes, tint = fg, sizeDp = 18)
            background = SahlUi.ripple(SahlUi.shape(fill, dp(12), dp(1), stroke), fg, dp(12))
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun styledField(hint: String) = EditText(this).apply {
        this.hint = hint
        textSize = 14.5f
        setTextColor(INK); setHintTextColor(MUTED)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = SahlUi.shape(BG, dp(12), dp(1), RING)
    }

    private fun openLocationPicker() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var dialog: android.app.Dialog
        val rowLp = { LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) } }

        // Live GPS option (keep existing coords visible indoors while waiting for a fresh GPS/Wi-Fi fix)
        box.addView(pickerRow(t("Use Live GPS", "استخدام GPS المباشر"), R.drawable.ic_location, GREEN, GREEN_SOFT, GREEN, true) {
            restoredGpsSnapshot = !lat.isNaN()
            locSource = QiblaStore.SOURCE_GPS
            locAt = 0L
            permissionAsked = false
            startLocation()
            updateLocationBadge()
            dialog.dismiss()
        }, rowLp())

        // Optional SahlAdhan Union location (queried off the UI thread)
        val adhanSlot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        box.addView(adhanSlot, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Manual coordinates button
        box.addView(pickerRow(t("Enter Lat / Lon Manually", "إدخال خط العرض والطول يدويًا"), R.drawable.ic_edit, INK, Color.TRANSPARENT, RING, false) {
            dialog.dismiss()
            openManualCoordsDialog()
        }, rowLp())

        // Saved places section
        val savedContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun refreshSaved() {
            savedContainer.removeAllViews()
            val saved = Cities.loadSaved(this)
            if (lat.isFinite() && lon.isFinite()) {
                savedContainer.addView(pickerRow(t("Save current location", "حفظ الموقع الحالي"), R.drawable.ic_star, GREEN, Color.TRANSPARENT, RING, true) {
                    val name = locLabel.ifBlank { "${f5(lat)}, ${f5(lon)}" }
                    Cities.addSaved(this@MainActivity, SavedPlace(name, lat, lon))
                    refreshSaved()
                }, rowLp())
            }
            if (saved.isNotEmpty()) {
                savedContainer.addView(TextView(this).apply {
                    text = t("SAVED PLACES", "الأماكن المحفوظة")
                    textSize = 11.5f; setTypeface(typeface, Typeface.BOLD); setTextColor(MUTED)
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                })
                saved.forEachIndexed { idx, p ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(10), dp(4), dp(4), dp(4))
                        background = SahlUi.shape(Color.TRANSPARENT, dp(12), dp(1), RING)
                    }
                    row.addView(TextView(this).apply {
                        text = "${p.name} (${f1(p.lat)}, ${f1(p.lon)})"
                        textSize = 14f; setTextColor(INK)
                        setPadding(0, dp(8), 0, dp(8))
                        isClickable = true
                        setOnClickListener {
                            restoredGpsSnapshot = false
                            resetFix()
                            setLocation(p.lat, p.lon, 0.0, -1f, p.name, QiblaStore.SOURCE_CITY)
                            dialog.dismiss()
                        }
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    row.addView(ImageView(this).apply {
                        setImageResource(R.drawable.ic_close)
                        setColorFilter(RED)
                        contentDescription = t("Remove", "إزالة")
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        background = SahlUi.ripple(null, RED, dp(20))
                        isClickable = true
                        setOnClickListener {
                            Cities.removeSaved(this@MainActivity, idx)
                            refreshSaved()
                        }
                    }, LinearLayout.LayoutParams(dp(40), dp(40)))
                    savedContainer.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
                }
            }
        }
        refreshSaved()
        box.addView(savedContainer)

        // Offline city search
        val searchInput = styledField(t("Search 500+ cities (English / العربية)…", "ابحث في أكثر من 500 مدينة…")).apply { setSingleLine(true) }
        box.addView(searchInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8); bottomMargin = dp(6) })

        val resultsCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(resultsCol, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        var searchGen = 0
        fun populateCities(q: String) {
            val gen = ++searchGen
            val appCtx = applicationContext
            runIo {
                val matches = Cities.search(appCtx, q, 40)
                handler.post {
                    if (isFinishing || isDestroyed || gen != searchGen) return@post
                    resultsCol.removeAllViews()
                    for (c in matches) {
                        val label = if (ar) "${c.ar} — ${c.countryAr}" else "${c.en}, ${c.countryEn}"
                        val shortName = if (ar) c.ar else c.en
                        resultsCol.addView(TextView(this@MainActivity).apply {
                            text = label
                            textSize = 14f; setTextColor(INK)
                            setPadding(dp(10), dp(11), dp(10), dp(11))
                            minHeight = dp(44)
                            gravity = Gravity.CENTER_VERTICAL
                            background = SahlUi.ripple(null, GREEN, dp(10))
                            isClickable = true
                            setOnClickListener {
                                restoredGpsSnapshot = false
                                resetFix()
                                setLocation(c.lat, c.lon, 0.0, -1f, shortName, QiblaStore.SOURCE_CITY)
                                dialog.dismiss()
                            }
                        })
                    }
                    SahlUi.watch(resultsCol)
                }
            }
        }
        populateCities("")
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                populateCities(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        dialog = SahlUi.sahlBottomSheet(
            this, t("Location & Cities", "الموقع والمدن"), box,
            actions = listOf(SahlUi.Action(t("Close", "إغلاق")))
        )

        val appCtx = applicationContext
        runIo {
            val adhanLoc = Cities.querySahlAdhanLocation(appCtx) ?: return@runIo
            handler.post {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@post
                val adhanName = adhanLoc.third.ifBlank { "${f5(adhanLoc.first)}, ${f5(adhanLoc.second)}" }
                adhanSlot.removeAllViews()
                adhanSlot.addView(pickerRow(t("Use Sahl Adhan ($adhanName)", "استخدام موقع سهل للأذان ($adhanName)"),
                    R.drawable.ic_mosque, GOLD, GOLD_SOFT, GOLD, true) {
                    restoredGpsSnapshot = false
                    resetFix()
                    setLocation(adhanLoc.first, adhanLoc.second, 0.0, -1f, adhanName, QiblaStore.SOURCE_SAHL_ADHAN)
                    dialog.dismiss()
                }, rowLp())
                adhanSlot.visibility = View.VISIBLE
                SahlUi.watch(adhanSlot)
            }
        }
    }

    private fun openManualCoordsDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val nameEt = styledField(t("Place name (optional)", "اسم المكان (اختياري)")).apply { setSingleLine(true) }
        val latEt = styledField(t("Latitude (-90 to 90)", "خط العرض (-90 إلى 90)")).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            if (lat.isFinite()) setText(f5(lat))
        }
        val lonEt = styledField(t("Longitude (-180 to 180)", "خط الطول (-180 إلى 180)")).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            if (lon.isFinite()) setText(f5(lon))
        }
        val lp = { LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) } }
        box.addView(nameEt, lp()); box.addView(latEt, lp()); box.addView(lonEt, lp())

        SahlUi.sahlDialog(
            this, t("Manual Coordinates", "إحداثيات يدوية"), content = box,
            actions = listOf(
                SahlUi.Action(t("Cancel", "إلغاء")),
                SahlUi.Action(t("Set", "تعيين"), primary = true) {
                    val la = latEt.text.toString().trim().toDoubleOrNull()
                    val lo = lonEt.text.toString().trim().toDoubleOrNull()
                    if (la != null && lo != null && Reliability.coordinates(la, lo)) {
                        val nm = nameEt.text.toString().trim().ifBlank { "${f5(la)}, ${f5(lo)}" }
                        restoredGpsSnapshot = false
                        resetFix()
                        setLocation(la, lo, 0.0, -1f, nm, QiblaStore.SOURCE_MANUAL)
                    } else {
                        Toast.makeText(this, t("Invalid coordinates", "إحداثيات غير صالحة"), Toast.LENGTH_SHORT).show()
                    }
                }
            )
        )
    }

    // ---------------------------------------------------------------- settings screen

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("settingsOpen", settingsView.visibility == View.VISIBLE)
        outState.putBoolean("mapMode", mapMode)
        outState.putBoolean("shadowMode", shadowMode)
        outState.putBoolean("shadowUseMoon", shadowUseMoon)
        outState.putBoolean("matMode", matMode)
        outState.putBoolean("calibExpanded", calibExpanded)
        outState.putBoolean("kaabaTestMode", kaabaTestMode || kaabaTestPending)
    }

    /** Dismisses the mat overlay or Settings; returns false when there was nothing to dismiss. */
    private fun dismissOverlays(): Boolean = when {
        matMode -> { setMatMode(false); true }
        settingsView.visibility == View.VISIBLE -> { showSettings(false); true }
        else -> false
    }

    /**
     * Android 13+ predictive back: the callback is registered only while there is something to dismiss, so the
     * system back-to-home animation still plays on the live compass screen.
     */
    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return
        val need = matMode || (::settingsView.isInitialized && settingsView.visibility == View.VISIBLE)
        val cb = backCallback ?: OnBackInvokedCallback { dismissOverlays() }.also { backCallback = it }
        if (need && !backRegistered) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backRegistered = true
        } else if (!need && backRegistered) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            backRegistered = false
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!dismissOverlays()) super.onBackPressed()
    }

    private fun setMatMode(on: Boolean) {
        matMode = on
        matOverlay.visibility = if (on) View.VISIBLE else View.GONE
        frameRoot.setBackgroundColor(if (on) Color.BLACK else BG)
        updateBackCallback()
        val lp = window.attributes
        lp.screenBrightness = if (on) 0.03f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun fmtEvent(ms: Long): String {
        val loc = if (ar) Locale.forLanguageTag("ar") else Locale.US
        return DateTimeFormatter.ofPattern("EEEE d MMMM yyyy · HH:mm", loc).format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
    }

    private fun showSettings(show: Boolean) {
        settingsView.visibility = if (show) View.VISIBLE else View.GONE
        mainView.visibility = if (show) View.GONE else View.VISIBLE
        scroll.scrollTo(0, 0)
        // Let the screen sleep while reading Settings; keep it on for the live compass.
        if (show) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateBackCallback()
        if (show) {
            handler.removeCallbacks(ticker)
        } else if (resumed) {
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        }
    }

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text; textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(MUTED)
        setPadding(dp(4), dp(18), dp(4), dp(6))
    }

    private fun choiceGroup(title: String, options: List<Triple<String, String, String?>>, current: String, onPick: (String) -> Unit) {
        settingsView.addView(sectionTitle(title))
        for ((key, label, desc) in options) {
            val selected = key == current
            val row = TextView(this).apply {
                text = label + (if (desc != null) "\n" + desc else "")
                textSize = 15f
                setTextIcon(this, startRes = if (selected) R.drawable.ic_radio_on else R.drawable.ic_radio_off,
                    tint = if (selected) GREEN else MUTED, sizeDp = 20)
                setTextColor(if (selected) GREEN else INK)
                if (selected) setTypeface(typeface, Typeface.BOLD)
                setLineSpacing(0f, 1.1f)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(if (selected) GREEN_SOFT else Color.TRANSPARENT)
                    setStroke(dp(1), if (selected) GREEN else RING); cornerRadius = dp(12).toFloat()
                }
                isClickable = true
                setOnClickListener { if (!selected) onPick(key) }
            }
            settingsView.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
    }

    private fun addToggle(title: String, desc: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
        settingsView.addView(SahlUi.toggleRow(this, SahlUi.Palette(dark), title, desc, checked, onChange),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
    }

    private fun buildSettings() {
        settingsView.removeAllViews()
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(this).apply {
            text = t("Settings", "الإعدادات"); textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(INK)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(TextView(this).apply {
            text = t("Done", "تم"); textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(GREEN)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setTextIcon(this, startRes = R.drawable.ic_check, tint = GREEN, sizeDp = 18)
            background = GradientDrawable().apply { setColor(Color.TRANSPARENT); setStroke(dp(1), GREEN); cornerRadius = dp(18).toFloat() }
            isClickable = true
            setOnClickListener { showSettings(false) }
        })
        settingsView.addView(top)

        settingsView.addView(sectionTitle(t("APP UPDATES", "تحديثات التطبيق")))
        updateButton = TextView(this).apply {
            text = updates.label; textSize = 16f; setTextColor(GREEN)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            isClickable = true
            setOnClickListener { updates.click() }
        }
        settingsView.addView(updateButton)

        settingsView.addView(sectionTitle(t("TOOLS & BACKUP", "الأدوات والنسخ الاحتياطي")))
        for (row in tools.settingsRows()) {
            settingsView.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }

        choiceGroup(t("METHOD", "طريقة التحديد"), listOf(
            Triple("direct", t("Direct clean-field lock (recommended)", "قفل مباشر للمجال النظيف (موصى به)"),
                t("Locks directly to clean Earth-field readings. Shows a quick approximate arrow in fair fields while finding a clean spot.",
                  "يقفل مباشرة على القراءات النظيفة لمجال الأرض. يعرض سهمًا تقريبيًا سريعًا في المجالات المقبولة أثناء البحث عن مكان نظيف.")),
            Triple("strict", t("Strict", "صارم"),
                t("Requires passing clean-field checks before showing the arrow. Every phone compass still has uncertainty.",
                  "يتطلب اجتياز فحوص المجال النظيف قبل إظهار السهم. تبقى بوصلة الهاتف عرضة للخطأ."))
        ), method) { k ->
            method = k; prefs.edit().putString("method", k).apply(); resetFix(); buildSettings()
        }

        settingsView.addView(sectionTitle(t("ROOM AVERAGING (EXPERIMENTAL)", "متوسط الغرفة (تجريبي)")))
        addToggle(
            t("Room averaging", "متوسط الغرفة"),
            t("Walk across 3+ spots indoors to average readings. Off is recommended: a direct clean-field lock or Sun/Moon calibration is more accurate and saves battery. Automatically bypassed whenever the magnetic field is clean (75%+ match).",
              "امشِ عبر 3 أماكن أو أكثر في الداخل لحساب المتوسط. الإيقاف موصى به: القفل المباشر في مجال نظيف أو المعايرة بالشمس والقمر أدق ويوفر البطارية. يُتجاوز تلقائيًا عندما يكون المجال المغناطيسي نظيفًا (تطابق 75% أو أكثر).")
        , roomAverageEnabled) { enable ->
            roomAverageEnabled = enable
            QiblaStore.setRoomAverageEnabled(this, enable)
            if (!enable) {
                tuner.reset()
                stepGate.reset()
                lastStepCounterTotal = Float.NaN
                unregisterStepSensors()
                if (src == Src.AVG) resetFix()
                renderAverageBar()
            } else {
                if (resumed) registerStepSensors()
                resetFix()
            }
            buildSettings()
        }

        settingsView.addView(sectionTitle(t("DEVICE COMPASS TRIM", "تصحيح بوصلة الجهاز")))
        val trimActive = deviceTrimDeg != 0.0
        val hasAnyCalib = trimActive || src == Src.SKY || src == Src.CARRY || src == Src.WALL || !tuner.isEmpty()
        val trimCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(if (trimActive) GOLD_SOFT else Color.TRANSPARENT)
                setStroke(dp(1), if (trimActive) GOLD else RING)
                cornerRadius = dp(12).toFloat()
            }
        }
        val trimInfoTv = TextView(this).apply {
            textSize = 14f
            setTextColor(INK)
            setLineSpacing(0f, 1.15f)
            text = if (trimActive) {
                val signTxt = (if (deviceTrimDeg > 0) "+" else "") + f1(deviceTrimDeg) + "°"
                val srcLabel = trimSourceLabel(deviceTrimSource).ifBlank { t("Manual", "يدوي") }
                val dateLine = if (deviceTrimAt > 0L) "\n" + t("Saved: ", "تاريخ الحفظ: ") + fmtEvent(deviceTrimAt) else ""
                t("Active: $signTxt ($srcLabel)$dateLine\nApplied to all locations and compass modes. Keep only if calibrated outdoors away from metal and magnetic cases.",
                  "مُفعّل: $signTxt ($srcLabel)$dateLine\nيُطبّق على جميع المواقع وأوضاع البوصلة. احتفظ به فقط إذا تمت المعايرة في الخارج بعيدًا عن المعادن والأغطية المغناطيسية.")
            } else {
                t("Off (0.0°)\nNo permanent hardware offset saved. You can calibrate outdoors using Sun & Moon mode if your phone compass has a consistent bias.",
                  "متوقف (0.0°)\nلا يوجد تصحيح دائم محفوظ للجهاز. يمكنك المعايرة في الخارج عبر وضع الشمس والقمر إذا كانت بوصلة هاتفك بها انحياز ثابت.")
            }
        }
        trimCard.addView(trimInfoTv)

        val trimActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        if (hasAnyCalib) {
            trimActions.addView(TextView(this).apply {
                text = t("Reset to 0°", "إعادة التعيين إلى 0°")
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(RED)
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(9), dp(12), dp(9))
                background = GradientDrawable().apply {
                    setColor(RED_SOFT)
                    setStroke(dp(1), RED)
                    cornerRadius = dp(10).toFloat()
                }
                isClickable = true
                setOnClickListener {
                    saveDeviceTrim(0.0, "")
                    Toast.makeText(
                        this@MainActivity,
                        t("Calibration reset (Sun, Trim & room average cleared)", "تمت إعادة تعيين المعايرة (مسح الشمس والتصحيح ومتوسط الغرفة)"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        }
        trimActions.addView(TextView(this).apply {
            text = if (trimActive) t("Recalibrate (Sun/Moon)", "إعادة المعايرة (الشمس/القمر)")
                   else t("Calibrate from Sun/Moon", "المعايرة من الشمس/القمر")
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(GREEN)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(GREEN_SOFT)
                setStroke(dp(1), GREEN)
                cornerRadius = dp(10).toFloat()
            }
            isClickable = true
            setOnClickListener {
                showSettings(false)
                setShadowMode(true)
            }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        trimCard.addView(trimActions)
        settingsView.addView(trimCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) })

        choiceGroup(t("LANGUAGE", "اللغة"), listOf(
            Triple("en", "English", null), Triple("ar", "العربية", null)
        ), if (ar) "ar" else "en") { k -> prefs.edit().putString("lang", k).apply(); recreate() }

        choiceGroup(t("THEME", "المظهر"), listOf(
            Triple("system", t("Same as phone", "مثل الهاتف"), null),
            Triple("light", t("Light", "فاتح"), null),
            Triple("dark", t("Dark", "داكن"), null)
        ), prefs.getString("theme", "system") ?: "system") { k -> prefs.edit().putString("theme", k).apply(); recreate() }

        choiceGroup(t("VIEW", "طريقة العرض"), listOf(
            Triple("simple", t("Simple", "بسيط"), t("Arrow and status only.", "السهم والحالة فقط.")),
            Triple("detailed", t("Detailed", "مفصّل"), t("Also shows the magnetic field check, coordinates and the true-north correction.",
                                                         "يعرض أيضًا فحص المجال المغناطيسي والإحداثيات وتصحيح الشمال الحقيقي."))
        ), if (detailed) "detailed" else "simple") { k ->
            detailed = k == "detailed"; prefs.edit().putString("view", k).apply(); buildSettings()
        }

        settingsView.addView(sectionTitle(t("VIBRATION GUIDANCE", "التوجيه بالاهتزاز")))
        addToggle(t("Vibration", "الاهتزاز"),
            t("Ticks get faster as you turn toward the Qibla, then a double buzz when locked.",
              "نبضات تتسارع كلما اقتربت من القبلة، ثم اهتزازة مزدوجة عند القفل."), vibOn) { on ->
            vibOn = on; guidance.vibOn = on; prefs.edit().putBoolean("vib", vibOn).apply()
            if (vibOn) guidance.pulse(40); buildSettings()
        }

        settingsView.addView(sectionTitle(t("ALIGNMENT CHIME", "نغمة المحاذاة")))
        addToggle(t("Chime on lock", "نغمة عند القفل"),
            t("Plays a gentle chime when you lock onto the Qibla (independent of voice guidance).",
              "يُصدر نغمة هادئة عند محاذاة القبلة (بشكل مستقل عن التوجيه الصوتي)."), chimeOn) { on ->
            chimeOn = on; guidance.chimeOn = on; prefs.edit().putBoolean("chime", chimeOn).apply()
            if (chimeOn) guidance.playChime(); buildSettings()
        }

        settingsView.addView(sectionTitle(t("VOICE GUIDANCE", "التوجيه الصوتي")))
        addToggle(t("Voice", "الصوت"),
            t("Speaks turning cues and announces when aligned with the Qibla.",
              "ينطق اتجاه الاستدارة ويعلن عند محاذاة القبلة."), ttsOn) { on ->
            ttsOn = on; guidance.ttsOn = on; prefs.edit().putBoolean("tts", ttsOn).apply()
            updateVoiceButton(); buildSettings()
        }

        // Sun over the Kaaba
        val events = Astro.nextSunOverKaaba(System.currentTimeMillis())
        settingsView.addView(sectionTitle(t("SUN OVER THE KAABA", "الشمس فوق الكعبة")))
        settingsView.addView(TextView(this).apply {
            text = t("Twice a year the sun is directly over the Kaaba. At that minute every vertical shadow, wherever the sun is up, points approximately away from the Qibla — a natural check that needs no phone.\n\nNext:\n",
                     "مرتين في السنة تكون الشمس فوق الكعبة مباشرة. في تلك الدقيقة يشير ظل أي شيء عمودي، حيثما كانت الشمس ظاهرة، بعكس اتجاه القبلة تقريبًا — طريقة طبيعية للتحقق لا تحتاج إلى هاتف.\n\nالموعد القادم:\n") +
                events.joinToString("\n") { "• " + fmtEvent(it) }
            textSize = 14f; setTextColor(INK); setLineSpacing(0f, 1.15f); setPadding(dp(4), 0, dp(4), dp(8))
        })
        settingsView.addView(sectionTitle(t("REMINDER", "التذكير")))
        addToggle(t("Remind me", "ذكّرني"), t("The evening before, and 15 minutes before.", "في المساء السابق، وقبل الموعد بـ 15 دقيقة."),
            Reminders.enabled(this)) { on ->
            prefs.edit().putBoolean("remind", on).apply()
            if (on && Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 2)
            }
            Reminders.scheduleNext(this)
            buildSettings()
        }

        // About
        settingsView.addView(sectionTitle(t("ABOUT", "حول التطبيق")))
        val ver = try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
            "${pi.versionName} (build $code)"
        } catch (_: Exception) { "" }
        settingsView.addView(TextView(this).apply {
            text = t("Sahl Qibla $ver\n\nPoints to the Kaaba using the great-circle direction from your position, corrected to true north. " +
                       "The gyroscope keeps the arrow steady, and the magnetic field is checked against Earth's expected field at your location, " +
                       "plus a magnet-free Sun & Moon Shadow Mode.\n\nChecks GitHub for app updates once a day when opened. Downloads start only when you choose Update.\n\nFree and open source (MIT License). No ads, no tracking.",
                     "سهل للقبلة $ver\n\nيشير إلى الكعبة باتجاه الدائرة العظمى من موقعك، مع التصحيح إلى الشمال الحقيقي. " +
                       "يحافظ الجيروسكوب على ثبات السهم، ويُقارَن المجال المغناطيسي بمجال الأرض المتوقع، " +
                       "مع وضع الشمس والقمر بدون مغناطيس.\n\nيتحقق من تحديثات التطبيق عبر GitHub مرة يوميًا عند فتحه. يبدأ التنزيل فقط عند اختيار تحديث.\n\nمجاني ومفتوح المصدر (رخصة MIT). بلا إعلانات ولا تتبّع.")
            textSize = 14f; setTextColor(INK); setLineSpacing(0f, 1.15f); setPadding(dp(4), 0, dp(4), 0)
        })
        settingsView.addView(TextView(this).apply {
            text = t("Contact: alysherif1309@gmail.com", "للتواصل: alysherif1309@gmail.com")
            textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(GREEN); setPadding(dp(4), dp(14), dp(4), dp(4))
            setTextIcon(this, startRes = R.drawable.ic_mail, tint = GREEN, sizeDp = 20)
            isClickable = true
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:alysherif1309@gmail.com?subject=" + Uri.encode("Sahl Qibla feedback"))))
                } catch (_: Exception) {}
            }
        })
        settingsView.addView(TextView(this).apply {
            text = t("Source code on GitHub", "الشيفرة المصدرية على GitHub")
            textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(GREEN); setPadding(dp(4), dp(14), dp(4), dp(8))
            setTextIcon(this, endRes = R.drawable.ic_open_in_new, tint = GREEN, sizeDp = 18)
            isClickable = true
            setOnClickListener {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/AliSherif1309/SahlQibla"))) } catch (_: Exception) {}
            }
        })
        settingsView.addView(sectionTitle(getString(R.string.union_title)))
        settingsView.addView(SahlUnionApps.strip(this, MUTED))
    }

    /** Forget the current direction, Sun/Wall/Carry locks, and cached roomBias / spot history cleanly. */
    private fun resetFix() {
        offset = null; src = Src.NONE; fairSince = 0L; noFixSince = 0L; stuckIndoorsSince = 0L; hadIndoorInterference = false; smX = Double.NaN
        anchorAt = 0L; skyAnchorAt = 0L; lastGoodAt = 0L; lastFuse = 0L; lastSpikeAt = 0L
        prevGameHeading = Double.NaN; prevGameAt = 0L; turnRateDegPerSec = 0.0
        rawMagHeading = null; rawMagAt = 0L
        lastStepCounterTotal = Float.NaN
        kaabaTestMode = false
        if (::guidance.isInitialized) guidance.resetAlignment()
        lockEngine.resetLockState()
        cleanlinessRadar.reset()
        greenGyroHold.reset()
        indoorLock.reset()
        rawCleanLock.reset()
        rawCleanLockAt = 0L
        rawCleanLockMode = InstantCleanRawLock.Mode.NONE
        carryHorizontalSlabVerified = false
        stepGate.reset()
        tuner.reset()
    }

    /** Expire an aged gyro hold without discarding room-average spots being collected. */
    private fun expireHold() {
        val wasMagnetFree = src == Src.SKY || src == Src.CARRY || src == Src.WALL
        offset = null; src = Src.NONE; anchorAt = 0L; skyAnchorAt = 0L
        fairSince = 0L; smX = Double.NaN
        if (::guidance.isInitialized) guidance.resetAlignment()
        lockEngine.resetLockState()
        greenGyroHold.reset()
        indoorLock.reset()
        rawCleanLock.reset()
        rawCleanLockAt = 0L
        rawCleanLockMode = InstantCleanRawLock.Mode.NONE
        carryHorizontalSlabVerified = false
        if (wasMagnetFree) tuner.setSunCalibrationActive(false)
    }

    private fun register(type: Int): Sensor? = sm.getDefaultSensor(type)?.takeIf {
        sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun canUseHardwareStepSensors(): Boolean =
        Build.VERSION.SDK_INT < 29 ||
            checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    private fun registerStepSensors() {
        unregisterStepSensors()
        if (!roomAverageEnabled) return
        if (canUseHardwareStepSensors()) {
            stepDetectorSensor = register(Sensor.TYPE_STEP_DETECTOR)
            stepCounterSensor = if (stepDetectorSensor == null) register(Sensor.TYPE_STEP_COUNTER) else null
        } else {
            stepDetectorSensor = null
            stepCounterSensor = null
        }
        hasHardwareStepSensor = stepDetectorSensor != null || stepCounterSensor != null
        linSensor = if (!hasHardwareStepSensor) register(Sensor.TYPE_LINEAR_ACCELERATION) else null
    }

    private fun unregisterStepSensors() {
        stepDetectorSensor?.let { sm.unregisterListener(this, it) }
        stepCounterSensor?.let { sm.unregisterListener(this, it) }
        linSensor?.let { sm.unregisterListener(this, it) }
        stepDetectorSensor = null
        stepCounterSensor = null
        linSensor = null
        hasHardwareStepSensor = false
        lastStepCounterTotal = Float.NaN
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        resetFix()
        lockEngine.resetAll()
        gameHeading = null; skyGameHeading = null; magHeading = null; skyMagHeading = null; haveUp = false
        rawMagHeading = null; rawMagAt = 0L
        gameAt = 0L; magAt = 0L; fieldAt = 0L; accelAt = 0L
        bStrength = Double.NaN; bDip = Double.NaN; quality = Q.UNKNOWN
        magAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
        rotAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
        gameSensor = register(Sensor.TYPE_GAME_ROTATION_VECTOR)
        rotSensor = register(Sensor.TYPE_ROTATION_VECTOR) ?: register(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
        accelSensor = if (rotSensor == null) {
            register(Sensor.TYPE_GRAVITY) ?: register(Sensor.TYPE_ACCELEROMETER)
        } else null
        magSensor = register(Sensor.TYPE_MAGNETIC_FIELD)
        if (roomAverageEnabled) registerStepSensors() else unregisterStepSensors()
        if (locSource == QiblaStore.SOURCE_GPS || lat.isNaN()) {
            startLocation()
        }
        Reminders.scheduleNext(this)
        if (settingsView.visibility != View.VISIBLE) {
            handler.removeCallbacks(ticker)
            handler.post(ticker)
        }
        updates.onResume()
        refreshNextPrayerPill(force = true)
        if (kaabaTestRestore) { kaabaTestMode = true; kaabaTestRestore = false }
        tools.onResume()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        kaabaTestPending = kaabaTestMode && isChangingConfigurations
        kaabaTestMode = false
        updates.onPause()
        sm.unregisterListener(this)
        locationCancelSignal?.cancel()
        locationCancelSignal = null
        locSearchStartedAt = 0L
        try { lm.removeUpdates(this) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        guidance.stopActive()
    }

    override fun onDestroy() {
        qiblaMapView.shutdown()
        ioExecutor.shutdownNow()
        guidance.release()
        updates.close()
        tools.close()
        if (Build.VERSION.SDK_INT >= 33 && backRegistered) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backRegistered = false
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- location

    private fun startLocation() {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            locAt = 0L
            if (!permissionAsked) {
                permissionAsked = true
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
            }
            if (lat.isNaN()) {
                querySahlAdhanLocationAsync()
            }
            return
        }
        locationCancelSignal?.cancel()
        locationCancelSignal = null
        locSearchStartedAt = SystemClock.elapsedRealtime()
        try { lm.removeUpdates(this) } catch (_: SecurityException) {}
        val nearKaaba = !lat.isNaN() && Reliability.isNearKaaba(lat, lon)
        gpsFastMode = nearKaaba
        val gpsInterval = if (nearKaaba) 1000L else 2000L

        val providers = ArrayList<String>(3)
        var hasFused = false
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                if (lm.hasProvider(LocationManager.FUSED_PROVIDER)) {
                    providers.add(LocationManager.FUSED_PROVIDER)
                    hasFused = true
                }
            } catch (_: Exception) {
            }
        }
        if (fine) providers.add(LocationManager.GPS_PROVIDER)
        providers.add(LocationManager.NETWORK_PROVIDER)

        for (prov in providers) {
            try {
                lm.getLastKnownLocation(prov)?.let { onLocationChanged(it) }
                val interval = if (prov == LocationManager.GPS_PROVIDER) gpsInterval else 2000L
                lm.requestLocationUpdates(prov, interval, 0f, this)
            } catch (_: SecurityException) {
            } catch (_: IllegalArgumentException) {
            }
        }

        if (Build.VERSION.SDK_INT >= 30) {
            val sig = CancellationSignal()
            locationCancelSignal = sig
            val oneShotProv = when {
                Build.VERSION.SDK_INT >= 31 && hasFused -> LocationManager.FUSED_PROVIDER
                fine -> LocationManager.GPS_PROVIDER
                else -> LocationManager.NETWORK_PROVIDER
            }
            try {
                lm.getCurrentLocation(oneShotProv, sig, mainExecutor) { loc ->
                    if (loc != null && resumed && !isFinishing && !isDestroyed) {
                        onLocationChanged(loc)
                    }
                }
            } catch (_: SecurityException) {
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode in QiblaToolsHub.REQ_SETUP_LOCATION..QiblaToolsHub.REQ_SETUP_NOTIFICATIONS) {
            if (requestCode == QiblaToolsHub.REQ_SETUP_LOCATION && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) startLocation()
            tools.onPermissionResult(requestCode)
            return
        }
        if (requestCode == 2) {
            if (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
                prefs.edit().putBoolean("remind", false).apply()
                Reminders.scheduleNext(this)
                buildSettings()
            }
            return
        }
        if (requestCode == 1 && grantResults.any { it == PackageManager.PERMISSION_GRANTED }) startLocation()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        tools.onActivityResult(requestCode, resultCode, data)
    }

    override fun onLocationChanged(l: Location) {
        // If user explicitly picked a city or manual location, keep it unless they switch back to Live GPS
        if (locSource == QiblaStore.SOURCE_CITY || locSource == QiblaStore.SOURCE_MANUAL) return

        val now = SystemClock.elapsedRealtime()
        val at = l.elapsedRealtimeNanos / 1_000_000L
        val prevAge = if (locAt == 0L) Long.MAX_VALUE else now - locAt
        if (!Reliability.coordinates(l.latitude, l.longitude) || !l.hasAccuracy() ||
            !Reliability.acceptLocation(now - at, l.accuracy, prevAge, locAcc)) return

        // Near Masjid al-Haram, prefer fresh GPS fixes over coarser Network fixes.
        val nearKaaba = Reliability.isNearKaaba(l.latitude, l.longitude)
        if (nearKaaba && l.provider != LocationManager.GPS_PROVIDER &&
            lastLocProvider == LocationManager.GPS_PROVIDER && prevAge < 30_000L && locAcc > 0f && l.accuracy > locAcc) {
            return
        }

        val source = when {
            l.provider == LocationManager.GPS_PROVIDER -> "GPS"
            Build.VERSION.SDK_INT >= 31 && l.provider == LocationManager.FUSED_PROVIDER -> "GPS"
            else -> t("Network", "الشبكة")
        }
        val cityPrefix = if (lastNearestCityLat.isFinite() && abs(lastNearestCityLat - l.latitude) < 0.05 && abs(lastNearestCityLon - l.longitude) < 0.05) {
            cachedNearestCityLabel
        } else {
            val found = Cities.nearestCity(this, l.latitude, l.longitude, 50.0)
            lastNearestCityLat = l.latitude
            lastNearestCityLon = l.longitude
            cachedNearestCityLabel = if (found != null) (if (ar) found.ar else found.en) else ""
            cachedNearestCityLabel
        }
        val locText = if (cityPrefix.isNotEmpty()) "$cityPrefix (±${l.accuracy.toInt()} ${t("m", "م")})"
        else "$source ±${l.accuracy.toInt()} ${t("m", "م")}"
        if (lat.isFinite() && (abs(lat - l.latitude) > 0.01 || abs(lon - l.longitude) > 0.01)) resetFix()
        restoredGpsSnapshot = false
        locSearchStartedAt = 0L
        locAt = at
        lastLocProvider = l.provider ?: ""
        setLocation(l.latitude, l.longitude, if (l.hasAltitude()) l.altitude else 0.0,
            l.accuracy, locText, QiblaStore.SOURCE_GPS)
        if (nearKaaba && !gpsFastMode && resumed) startLocation()
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun setLocation(la: Double, lo: Double, altM: Double, acc: Float, label: String, source: String, persist: Boolean = true) {
        if (!Reliability.coordinates(la, lo)) return
        lat = la; lon = lo; locAcc = acc; locLabel = label; locSource = source
        val altitude = if (altM.isFinite()) altM.coerceIn(-12_000.0, 100_000.0) else 0.0
        geo = GeomagneticField(la.toFloat(), lo.toFloat(), altitude.toFloat(), System.currentTimeMillis())

        val nowEl = SystemClock.elapsedRealtime()
        val moved = lastStoreLat.isNaN() || abs(lastStoreLat - la) > 0.002 || abs(lastStoreLon - lo) > 0.002 || lastStoreSource != source
        if (source != QiblaStore.SOURCE_GPS) locSearchStartedAt = 0L
        if (persist && QiblaStore.shouldPersistLocation(la, lo, acc, source, nowEl, lastStoreLat, lastStoreLon, lastStoreAcc, lastStoreSource, lastStoreAt)) {
            QiblaStore.save(this, la, lo, label, source, System.currentTimeMillis())
            lastStoreLat = la; lastStoreLon = lo; lastStoreAcc = acc; lastStoreSource = source; lastStoreAt = nowEl
            if (moved) QiblaStore.notifyUpdated(this)
        }
        updateLocationBadge()
    }

    // ---------------------------------------------------------------- sensors

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
        if (sensor.type == Sensor.TYPE_MAGNETIC_FIELD) magAccuracy = accuracy
        if (sensor.type == rotSensor?.type) rotAccuracy = accuracy
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= 30) (display?.rotation ?: Surface.ROTATION_0)
        else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation

    private fun headingOf(r: FloatArray): Double? =
        Reliability.heading(r, displayRotation())

    @Suppress("DEPRECATION")
    private fun tiltedHeadingOf(r: FloatArray): Double? =
        Reliability.tiltedHeading(r, displayRotation())

    private fun fallbackHeading(now: Long, magnetic: FloatArray) {
        if (!Reliability.fresh(now, accelAt, 500L)) { magHeading = null; skyMagHeading = null; return }
        if (!SensorManager.getRotationMatrix(rmRot, null, gravity, magnetic)) {
            magHeading = null
            skyMagHeading = null
            return
        }
        if (gameSensor == null) {
            up[0] = rmRot[6]; up[1] = rmRot[7]; up[2] = rmRot[8]; haveUp = true
        }
        magHeading = headingOf(rmRot)
        skyMagHeading = tiltedHeadingOf(rmRot)
        magAt = now
        rotAccuracy = magAccuracy
    }

    override fun onSensorChanged(ev: SensorEvent) {
        val now = SystemClock.elapsedRealtime()
        val isStepEvent = ev.sensor.type == Sensor.TYPE_STEP_DETECTOR || ev.sensor.type == Sensor.TYPE_STEP_COUNTER
        if (!isStepEvent && !Reliability.fresh(now, ev.timestamp / 1_000_000L, 500L)) return
        if (ev.values.any { !it.isFinite() }) return
        @Suppress("DEPRECATION")
        val rotation = displayRotation()
        if (lastDisplayRotation != rotation) { resetFix(); lastDisplayRotation = rotation }
        when (ev.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rmGame, ev.values)
                up[0] = rmGame[6]; up[1] = rmGame[7]; up[2] = rmGame[8]; haveUp = true
                if (gameAt != 0L && now - gameAt > Reliability.SENSOR_MAX_AGE_MS) resetFix()
                val gh = headingOf(rmGame)
                skyGameHeading = tiltedHeadingOf(rmGame)
                if (gh != null && prevGameHeading.isFinite() && prevGameAt > 0L && now > prevGameAt) {
                    val dtSec = (now - prevGameAt) / 1000.0
                    if (dtSec in 0.005..0.5) {
                        val instRate = abs(Astro.norm180(gh - prevGameHeading)) / dtSec
                        turnRateDegPerSec = turnRateDegPerSec + 0.3 * (instRate - turnRateDegPerSec)
                    }
                }
                if (gh != null) { prevGameHeading = gh; prevGameAt = now }
                gameHeading = gh; gameAt = now
                if (src == Src.CARRY || src == Src.WALL) {
                    val lockSt = indoorLock.onGyroFrame(gh, up[2], turnRateDegPerSec, now)
                    if (!lockSt.isActive) {
                        val reasonMsg = when (lockSt.state) {
                            IndoorGyroLock.State.INVALIDATED_MOTION ->
                                t("Carry lock cleared after fast shake — please re-lock",
                                  "تم إلغاء التثبيت بعد حركة سريعة — يرجى إعادة التثبيت")
                            IndoorGyroLock.State.INVALIDATED_FLIP ->
                                t("Carry lock cleared after phone flip — please re-lock",
                                  "تم إلغاء التثبيت بعد قلب الهاتف — يرجى إعادة التثبيت")
                            IndoorGyroLock.State.EXPIRED ->
                                t("Magnet-free lock expired — refresh direction",
                                  "انتهت مدة التثبيت بدون مغناطيس — حدّث الاتجاه")
                            else -> null
                        }
                        expireHold()
                        if (reasonMsg != null) {
                            Toast.makeText(this, reasonMsg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                fuse(now)
            }
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rmRot, ev.values)
                if (gameSensor == null) { up[0] = rmRot[6]; up[1] = rmRot[7]; up[2] = rmRot[8]; haveUp = true }
                magHeading = headingOf(rmRot)
                skyMagHeading = tiltedHeadingOf(rmRot)
                magAt = now
                val headAccRad = if (ev.values.size >= 5) ev.values[4] else null
                val fusedVsRaw = liveFusedVsRawDeg(now)
                val fieldPassesGood = evalQuality(now) == Q.GOOD
                rotAccuracy = CompassLockEngine.effectiveRotationAccuracy(
                    reportedRotAccuracy = ev.accuracy,
                    headingAccuracyRad = headAccRad,
                    magAccuracy = magAccuracy,
                    fieldPassesGood = fieldPassesGood,
                    fusedVsRawDeg = fusedVsRaw
                )
                if (gameSensor == null) fuse(now)
            }
            Sensor.TYPE_GRAVITY -> {
                val norm = sqrt(ev.values.take(3).sumOf { (it * it).toDouble() })
                if (norm !in 7.0..12.0) { accelAt = 0L; return }
                gravity[0] = ev.values[0]; gravity[1] = ev.values[1]; gravity[2] = ev.values[2]
                accelAt = now
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val norm = sqrt(ev.values.take(3).sumOf { (it * it).toDouble() })
                if (norm !in 7.0..12.0) { accelAt = 0L; return }
                for (i in 0..2) gravity[i] = if (accelAt == 0L) ev.values[i] else gravity[i] + 0.2f * (ev.values[i] - gravity[i])
                accelAt = now
            }
            Sensor.TYPE_STEP_DETECTOR -> {
                if (roomAverageEnabled) tuner.onRealSteps(1, now)
            }
            Sensor.TYPE_STEP_COUNTER -> {
                if (roomAverageEnabled) {
                    val total = ev.values[0]
                    if (lastStepCounterTotal.isFinite()) {
                        val delta = (total - lastStepCounterTotal).toInt()
                        if (delta > 0) tuner.onRealSteps(delta, now)
                    }
                    lastStepCounterTotal = total
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (roomAverageEnabled && !hasHardwareStepSensor) {
                    val ax = ev.values[0]; val ay = ev.values[1]; val az = ev.values[2]
                    val m = sqrt((ax * ax + ay * ay + az * az).toDouble())
                    val confirmedSteps = stepGate.onLinearAccel(m, now)
                    if (confirmedSteps > 0) tuner.onRealSteps(confirmedSteps, now)
                }
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                magAccuracy = ev.accuracy
                if (rotSensor == null) fallbackHeading(now, ev.values)
                if (!haveUp) return
                val bx = ev.values[0].toDouble(); val by = ev.values[1].toDouble(); val bz = ev.values[2].toDouble()
                val b = sqrt(bx * bx + by * by + bz * bz)
                if (b < 1.0) { fieldAt = 0L; return }
                fieldAt = now
                if (SensorManager.getRotationMatrix(rmRaw, null, up, ev.values)) {
                    rawMagHeading = headingOf(rmRaw)
                    rawMagAt = now
                }
                val vUp = bx * up[0] + by * up[1] + bz * up[2]
                val dip = Math.toDegrees(asin((-vUp / b).coerceIn(-1.0, 1.0)))
                lockEngine.pushFieldSample(b, dip)
                bStrength = lockEngine.filteredStrength
                bDip = lockEngine.filteredDip
                val expectedUt = MagneticCleanlinessRadar.expectedFieldUt(geo?.fieldStrength)
                if (expectedUt > 1f && abs(b - expectedUt) / expectedUt >= CompassLockEngine.SPIKE_SE_THRESHOLD) {
                    lastSpikeAt = now
                }
                // Instant raw magnetometer + GAME_ROTATION_VECTOR clean lock (bypasses slow TYPE_ROTATION_VECTOR lag)
                val gNow = geo
                val ghNow = gameHeading
                val rmNow = rawMagHeading
                val feNowForRadar = fieldError(now)
                var rawFieldCleanNow = false
                var movingTooFastNow = false
                var lockProgressNow = lockEngine.goodLockProgress(now)
                if (gameSensor != null && ghNow != null && rmNow != null && gNow != null &&
                    Reliability.fresh(now, gameAt, CompassLockEngine.DUAL_SENSOR_FRESHNESS_MS) &&
                    src != Src.SKY && src != Src.WALL && src != Src.CARRY) {
                    val rawTrueH = Reliability.applyDeviceTrim(
                        Reliability.trueHeading(rmNow, gNow.declination.toDouble()),
                        deviceTrimDeg
                    )
                    if (feNowForRadar != null) {
                        val heNow = InstantCleanRawLock.horizontalError(
                            bStrength,
                            bDip,
                            gNow.horizontalStrength / 1000.0
                        )
                        val recentSpike = Reliability.fresh(now, lastSpikeAt, InstantCleanRawLock.SPIKE_WINDOW_MS)
                        val rawRes = rawCleanLock.onSample(
                            gameHeadingDeg = ghNow,
                            rawTrueHeadingDeg = rawTrueH,
                            se = feNowForRadar.first,
                            de = feNowForRadar.second,
                            he = heNow,
                            horizontalStrengthNt = gNow.horizontalStrength,
                            magAccuracy = magAccuracy,
                            turnRateDegPerSec = turnRateDegPerSec,
                            activeSpike = recentSpike,
                            nowMs = now
                        )
                        rawFieldCleanNow = rawRes.blocker == InstantCleanRawLock.Blocker.SETTLING ||
                            rawRes.blocker == InstantCleanRawLock.Blocker.MOVING_TOO_FAST ||
                            rawRes.blocker == InstantCleanRawLock.Blocker.SPREAD_UNSTABLE ||
                            rawRes.locked
                        movingTooFastNow = rawRes.blocker == InstantCleanRawLock.Blocker.MOVING_TOO_FAST
                        lockProgressNow = max(lockProgressNow, rawRes.progressFraction)
                        if (rawRes.locked) {
                            rawCleanLockAt = now
                            rawCleanLockMode = rawRes.mode
                            lastGoodAt = now
                            anchorAt = now
                            offset = rawRes.meanOffsetDeg
                            src = Src.GOOD
                            greenGyroHold.onVerifiedGreen(
                                offsetDeg = rawRes.meanOffsetDeg,
                                gyroHeadingDeg = ghNow,
                                nowMs = now,
                                magAccuracy = magAccuracy,
                                strictGreenVerified = true
                            )
                            if (hadIndoorInterference || rawRes.mode == InstantCleanRawLock.Mode.HORIZONTAL_CLEAN) {
                                engageCarryInFromVerified(
                                    verifiedTrueHeadingDeg = Astro.norm360(ghNow + rawRes.meanOffsetDeg),
                                    gyroHeadingDeg = ghNow,
                                    now = now,
                                    automatic = true,
                                    horizontalSlabVerified = (rawRes.mode == InstantCleanRawLock.Mode.HORIZONTAL_CLEAN)
                                )
                            }
                        }
                    }
                }
                val strictGreenNow = src == Src.GOOD && CompassLockEngine.isStrictGreenLock(
                    quality = evalQuality(now),
                    magAccuracy = magAccuracy,
                    rotAccuracy = rotAccuracy,
                    headingStable = isHeadingStable(now)
                )
                val liveDipErr = feNowForRadar?.second ?: Double.NaN
                val snap = cleanlinessRadar.update(
                    measuredUt = b.toFloat(),
                    expectedUt = expectedUt,
                    strictGreenVerified = strictGreenNow,
                    nowMs = now,
                    dipErrorDeg = liveDipErr,
                    magAccuracy = magAccuracy,
                    rawFieldClean = rawFieldCleanNow,
                    movingTooFast = movingTooFastNow,
                    lockProgress = lockProgressNow
                )
                // Gentle sonar haptic tick while sweeping indoors toward a cleaner magnetic spot
                if (snap != null && snap.coaching == MagneticCleanlinessRadar.Coaching.DROPPING &&
                    vibOn && !mapMode && !shadowMode && !matMode && settingsView.visibility != View.VISIBLE &&
                    src != Src.GOOD && src != Src.CARRY && src != Src.SKY && src != Src.WALL &&
                    now - lastSonarPulseAt >= 480L) {
                    lastSonarPulseAt = now
                    guidance.pulse(12)
                }
                if (rotSensor == null && gameSensor == null) fuse(now)
            }
        }
    }

    private fun liveFusedVsRawDeg(now: Long): Double {
        val mh = magHeading
        val rm = rawMagHeading
        return if (mh != null && rm != null &&
            Reliability.fresh(now, magAt, Reliability.SENSOR_MAX_AGE_MS) &&
            Reliability.fresh(now, rawMagAt, Reliability.SENSOR_MAX_AGE_MS)
        ) abs(Astro.norm180(mh - rm)) else Double.NaN
    }

    private fun fieldError(now: Long = SystemClock.elapsedRealtime()): Pair<Double, Double>? {
        val g = geo ?: return null
        if (!Reliability.fresh(now, fieldAt, Reliability.SENSOR_MAX_AGE_MS)) return null
        val expected = g.fieldStrength / 1000.0
        return lockEngine.fieldError(expected, g.inclination.toDouble())
    }

    private fun evalQuality(now: Long = SystemClock.elapsedRealtime()): Q {
        val (se, de) = fieldError(now) ?: return Q.UNKNOWN
        return CompassLockEngine.evaluateQuality(
            se = se,
            de = de,
            horizontalStrengthNt = geo?.horizontalStrength ?: 0f,
            magAccuracy = magAccuracy,
            fusedVsRawDeg = liveFusedVsRawDeg(now),
            turnRateDegPerSec = turnRateDegPerSec
        )
    }

    /** Strict calibration gate for Green Qibla lock: requires Android SENSOR_STATUS_ACCURACY_HIGH. */
    private fun highAccuracyCalibrated() = magAccuracy == SensorManager.SENSOR_STATUS_ACCURACY_HIGH &&
        rotAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM

    /** Relaxed calibration gate for non-green estimates only (NEVER grants Green lock). */
    private fun mediumOrHigherCalibrated() = magAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM &&
        rotAccuracy >= SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM

    private fun isHeadingStable(now: Long): Boolean {
        val activeSpike = Reliability.fresh(now, lastSpikeAt, 400L)
        return CompassLockEngine.isHeadingStable(activeSpike, liveFusedVsRawDeg(now))
    }

    private fun sensorAccuracyLabel(): String = when (magAccuracy) {
        SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> t("High", "عالية")
        SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> t("Medium", "متوسطة")
        SensorManager.SENSOR_STATUS_ACCURACY_LOW -> t("Low", "منخفضة")
        else -> t("Unreliable", "غير موثوقة")
    }

    private fun fuse(now: Long) {
        if (src == Src.SKY) {
            if (Reliability.fresh(now, skyAnchorAt, Reliability.SKY_HOLD_MAX_AGE_MS)) {
                anchorAt = now
                return
            } else {
                expireHold()
            }
        }
        if (src == Src.WALL) {
            val st = indoorLock.peek(gameHeading, now)
            if (st.isActive) {
                anchorAt = now
                return
            } else {
                expireHold()
            }
        }
        if (src == Src.CARRY) {
            val st = indoorLock.peek(gameHeading, now)
            if (!st.isActive) {
                expireHold()
            } else {
                anchorAt = now
                // Cross-check Carry-In Lock whenever user steps back into a settled strict Green spot
                val g = geo
                val gh = gameHeading
                val mh = magHeading
                if (g != null && gh != null && mh != null &&
                    Reliability.fresh(now, magAt, CompassLockEngine.DUAL_SENSOR_FRESHNESS_MS)) {
                    val qNow = evalQuality(now)
                    val goodNow = CompassLockEngine.isStrictGreenLock(qNow, magAccuracy, rotAccuracy, isHeadingStable(now))
                    val settledNow = lockEngine.updateGoodLock(goodNow, now)
                    if (goodNow && settledNow) {
                        val trueH = Reliability.applyDeviceTrim(Reliability.trueHeading(mh, g.declination.toDouble()), deviceTrimDeg)
                        when (indoorLock.checkSettledCleanGreen(trueH, gh, isSettledStrictGreen = true)) {
                            IndoorGyroLock.CleanFieldCheck.INVALIDATED_DIVERGENCE -> {
                                expireHold()
                                offset = CompassLockEngine.resolveCleanGoodOffset(Astro.norm180(trueH - gh))
                                src = Src.GOOD
                                lastGoodAt = now
                                Toast.makeText(
                                    this,
                                    t("Clean field detected — resynced live compass", "تم رصد مجال نظيف — إعادة مزامنة البوصلة"),
                                    Toast.LENGTH_SHORT
                                ).show()
                                return
                            }
                            IndoorGyroLock.CleanFieldCheck.REFRESHED_LIVE -> {
                                // Smoothly upgrade back to live strict Green with zero accumulated drift
                                indoorLock.reset()
                                tuner.setSunCalibrationActive(false)
                                offset = CompassLockEngine.resolveCleanGoodOffset(Astro.norm180(trueH - gh))
                                src = Src.GOOD
                                lastGoodAt = now
                                return
                            }
                            IndoorGyroLock.CleanFieldCheck.NO_ACTION -> Unit
                        }
                    }
                }
                return
            }
        }
        val g = geo ?: return
        if (offset != null && !Reliability.fresh(now, anchorAt, Reliability.HOLD_MAX_AGE_MS)) expireHold()
        val gh = gameHeading
        val mh = magHeading
        quality = evalQuality(now)
        if (gh == null || mh == null ||
            !Reliability.fresh(now, magAt, CompassLockEngine.DUAL_SENSOR_FRESHNESS_MS) ||
            !Reliability.fresh(now, gameAt, CompassLockEngine.DUAL_SENSOR_FRESHNESS_MS)) return
        val trueH = Reliability.applyDeviceTrim(Reliability.trueHeading(mh, g.declination.toDouble()), deviceTrimDeg)
        val d = Astro.norm180(trueH - gh)
        val dt = if (lastFuse == 0L) 0.02 else min(0.5, (now - lastFuse) / 1000.0)
        lastFuse = now
        val stillness = CompassTuner.stillnessWeight(turnRateDegPerSec)
        val follow = (1.0 - exp(-dt / 1.5)) * stillness

        val rawCleanHolding = src == Src.GOOD &&
            Reliability.fresh(now, rawCleanLockAt, 600L) &&
            magAccuracy == SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        if (rawCleanHolding) {
            // Raw calibrated magnetometer + gyro lock is verified live; do not let lagging
            // TYPE_ROTATION_VECTOR Kalman memory kick us out of Src.GOOD or overwrite offset.
            anchorAt = now
            lastGoodAt = now
            return
        }
        val stableNow = isHeadingStable(now)
        val goodAndHighCal = CompassLockEngine.isStrictGreenLock(quality, magAccuracy, rotAccuracy, stableNow)
        val goodSettled = lockEngine.updateGoodLock(goodAndHighCal, now)
        val estCal = mediumOrHigherCalibrated()
        val usableEst = quality == Q.FAIR || (quality == Q.GOOD && !goodAndHighCal)
        if (goodAndHighCal) {
            fairSince = 0L
            val o = offset
            if (o == null || src != Src.GOOD) {
                if (goodSettled) {
                    offset = CompassLockEngine.resolveCleanGoodOffset(d)
                    src = Src.GOOD
                }
            } else {
                val diverged = greenGyroHold.checkDivergence(trueH, gh, isCleanHighAcc = true) ||
                    abs(Astro.norm180(d - o)) > VerifiedGreenGyroHold.MAX_DIVERGENCE_DEG
                offset = if (diverged) {
                    // Immediately resync to clean ACCURACY_HIGH magnetometer reading rather than holding a stale offset
                    CompassLockEngine.resolveCleanGoodOffset(d)
                } else {
                    Astro.norm180(o + follow * Astro.norm180(d - o))
                }
            }
            if (src == Src.GOOD && offset != null) {
                greenGyroHold.onVerifiedGreen(
                    offsetDeg = offset!!,
                    gyroHeadingDeg = gh,
                    nowMs = now,
                    magAccuracy = magAccuracy,
                    strictGreenVerified = true
                )
                // If user was hunting for a clean spot indoors, auto-capture 90s magnet-free Carry-In Lock!
                if (hadIndoorInterference && gameSensor != null && goodSettled) {
                    engageCarryInFromVerified(Astro.norm360(gh + offset!!), gh, now, automatic = true)
                    return
                }
            }
            lastGoodAt = now
        } else {
            if (quality == Q.BAD || quality == Q.FAIR) {
                hadIndoorInterference = true
            }
            if (src == Src.GOOD) {
                val holdDeltaUt = cleanlinessRadar.lastSnapshot?.deltaUt ?: 0f
                val holdSt = greenGyroHold.onNonGreenFrame(gh, holdDeltaUt, now, magAccuracy = magAccuracy)
                // Seamlessly hand off a genuinely verified strict Green lock to 90s Carry-In Gyro Lock
                // when walking from a clean spot (window/doorway) into indoor rebar/steel interference!
                val recentlyVerifiedGreen = offset != null && gameSensor != null &&
                    Reliability.fresh(now, lastGoodAt, 2_500L)
                if (recentlyVerifiedGreen && (
                        holdSt.state == VerifiedGreenGyroHold.State.INVALIDATED_DISTORTION ||
                        holdSt.state == VerifiedGreenGyroHold.State.INVALIDATED_CALIBRATION ||
                        quality == Q.BAD
                    )) {
                    engageCarryInFromVerified(Astro.norm360(gh + offset!!), gh, now, automatic = true)
                    return
                }
                if (holdSt.state == VerifiedGreenGyroHold.State.EXPIRED ||
                    holdSt.state == VerifiedGreenGyroHold.State.INVALIDATED_DISTORTION) {
                    expireHold()
                } else if (holdSt.state == VerifiedGreenGyroHold.State.INVALIDATED_CALIBRATION) {
                    greenGyroHold.reset()
                    if (method == "strict" || !estCal) {
                        expireHold()
                    } else {
                        src = Src.FAIR
                    }
                }
            }
            if (method == "strict") {
                fairSince = 0L
            } else if (usableEst && estCal && src == Src.NONE) {
                if (fairSince == 0L) fairSince = now
                if (now - fairSince > 700) { offset = d; src = Src.FAIR }
            } else if (usableEst && estCal && src == Src.FAIR) {
                val o = offset ?: d
                offset = if (abs(Astro.norm180(d - o)) > VerifiedGreenGyroHold.MAX_DIVERGENCE_DEG) {
                    d
                } else {
                    Astro.norm180(o + follow * Astro.norm180(d - o))
                }
            } else if (!usableEst) fairSince = 0L
        }
        if (goodAndHighCal || src == Src.FAIR && usableEst && estCal) anchorAt = now
        collectForAverage(d, gh, now)
    }

    private fun collectForAverage(d: Double, gh: Double, now: Long) {
        if (!roomAverageEnabled || src == Src.SKY || src == Src.CARRY || src == Src.WALL || tuner.sunCalibrationActive) return
        val fe = fieldError(now) ?: return
        val activeInterference = quality == Q.BAD ||
            CompassTuner.earthFieldMatch(fe.first, fe.second) < CompassTuner.MIN_EARTH_FIELD_MATCH
        if (activeInterference) return
        val committed = tuner.addSample(
            dDeg = d,
            gameHeadingDeg = gh,
            se = fe.first,
            de = fe.second,
            bStrength = bStrength,
            bDip = bDip,
            turnRateDegPerSec = turnRateDegPerSec,
            calibrated = highAccuracyCalibrated(),
            allowSoftDisturbed = false,
            nowMs = now,
            activeInterference = false
        )
        if (!committed) return
        if (method == "strict" || src == Src.GOOD || src == Src.SKY || tuner.isEmpty()) return
        val res = tuner.lastResult
        val tunedOffset = tuner.effectiveRoomBiasDeg(fe.first, fe.second, roomAverageEnabled) ?: return
        if (res.ready) {
            anchorAt = now
            offset = tunedOffset
            src = Src.AVG
        } else if (res.progressiveAvailable) {
            anchorAt = now
            offset = tunedOffset
            if (src == Src.NONE) src = Src.FAIR
        }
    }

    private fun spotsSeen(): Int = tuner.spotsSeen()

    private fun hasValidLocation(now: Long): Boolean =
        CompassLockEngine.isLocationUsable(lat, lon, locSource, now, locAt, restoredGpsSnapshot)

    private fun currentHeading(): Double? {
        val now = SystemClock.elapsedRealtime()
        quality = evalQuality(now)
        if (!hasValidLocation(now)) return null
        val canTest = Reliability.canTestAtKaaba(lat, lon, locAcc)
        if (!canTest) kaabaTestMode = false
        if (!Reliability.directionDefined(lat, lon, locAcc) && !(kaabaTestMode && canTest)) return null
        val o = offset
        val gh = gameHeading
        if (src == Src.SKY && gameSensor != null) {
            return if (gh != null && o != null &&
                Reliability.fresh(now, gameAt, Reliability.SENSOR_MAX_AGE_MS) &&
                Reliability.fresh(now, skyAnchorAt, Reliability.SKY_HOLD_MAX_AGE_MS)
            ) Reliability.resolveSkyHeading(gh, o) else null
        }
        if ((src == Src.CARRY || src == Src.WALL) && gameSensor != null) {
            val st = indoorLock.peek(gh, now)
            if (st.isActive) {
                return if (Reliability.fresh(now, gameAt, Reliability.SENSOR_MAX_AGE_MS)) st.headingDeg else null
            } else {
                expireHold()
                return null
            }
        }
        if ((geo?.horizontalStrength ?: 0f) < 5000f) return null
        if (src == Src.GOOD && gameSensor != null && gh != null &&
            highAccuracyCalibrated() &&
            Reliability.fresh(now, gameAt, Reliability.SENSOR_MAX_AGE_MS) &&
            greenGyroHold.state == VerifiedGreenGyroHold.State.GYRO_HOLDING) {
            val holdSt = greenGyroHold.onNonGreenFrame(gh, cleanlinessRadar.lastSnapshot?.deltaUt ?: 0f, now, magAccuracy = magAccuracy)
            if (holdSt.isGreenTrustworthy && holdSt.headingDeg != null) return holdSt.headingDeg
            if (holdSt.state == VerifiedGreenGyroHold.State.INVALIDATED_CALIBRATION) {
                greenGyroHold.reset()
            } else {
                expireHold()
                return null
            }
        }
        if (!Reliability.fresh(now, magAt, Reliability.SENSOR_MAX_AGE_MS)) return null
        if (gameSensor != null) return if (gh != null && magHeading != null && o != null &&
            Reliability.fresh(now, gameAt, Reliability.SENSOR_MAX_AGE_MS) &&
            Reliability.fresh(now, anchorAt, Reliability.HOLD_MAX_AGE_MS)) Astro.norm360(gh + o) else null
        val mh = magHeading ?: return null
        val g = geo ?: return null
        val canDirect = (highAccuracyCalibrated() && quality == Q.GOOD) ||
            (mediumOrHigherCalibrated() && (quality == Q.GOOD || quality == Q.FAIR) && method != "strict")
        return if (canDirect) {
            Reliability.applyDeviceTrim(Reliability.trueHeading(mh, g.declination.toDouble()), deviceTrimDeg)
        } else null
    }

    // ---------------------------------------------------------------- render

    private fun setStatus(text: String, fg: Int, bg: Int, icon: Int = 0) {
        val res = if (icon != 0) icon else when (fg) {
            RED, ORANGE -> R.drawable.ic_warning
            GREEN -> R.drawable.ic_check
            else -> 0
        }
        val key = "$fg|$bg|$res|$text"
        if (key == lastStatusKey) return
        lastStatusKey = key
        statusTv.text = text
        statusTv.setTextColor(fg)
        setTextIcon(statusTv, startRes = if (res != 0) res else null, tint = fg, sizeDp = 18)
        statusTv.background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(12).toFloat() }
    }

    /** Progressive vibration + chime + optional TTS voice guidance with boundary hysteresis. */
    private fun guide(diff: Double, trustworthy: Boolean, now: Long): Boolean {
        return guidance.guide(
            diffDeg = diff,
            trustworthy = trustworthy,
            suppressed = matMode || settingsView.visibility == View.VISIBLE,
            nowMs = now
        )
    }

    private fun renderAverageBar() {
        val relevant = roomAverageEnabled && !shadowMode && !mapMode && method != "strict" && magSensor != null && gameSensor != null &&
            src != Src.SKY && src != Src.GOOD && src != Src.CARRY && src != Src.WALL
        avgMeter.visibility = if (relevant) View.VISIBLE else View.GONE
        avgTv.visibility = avgMeter.visibility
        if (!relevant) return
        val res = tuner.lastResult
        val n = spotsSeen()
        val p = res.progressFraction
        val done = (src == Src.AVG || res.ready) && n >= CompassTuner.TARGET_SPOTS
        val fieldCleanNow = quality == Q.GOOD || quality == Q.FAIR
        avgMeter.fraction = if (done) 1f else p.toFloat()
        val barClr = when {
            done && fieldCleanNow -> GREEN
            done -> ORANGE
            n > 0 -> ORANGE
            else -> MUTED
        }
        avgMeter.barColor = barClr
        avgMeter.invalidate()
        val pct = ((if (done) 1.0 else p) * 100).toInt()
        val txtClr = if (done && fieldCleanNow) GREEN else MUTED
        avgTv.setTextColor(txtClr)
        setTextIcon(avgTv, startRes = if (done) R.drawable.ic_check else null, tint = txtClr, sizeDp = 16)
        val spreadTxt = if (res.spreadDeg.isFinite()) " · ±${f1(res.spreadDeg)}°" else ""
        avgTv.text = when {
            done -> t("Auto-tuned room average ($n spots$spreadTxt); shared building bias may remain",
                      "تم ضبط متوسط الغرفة تلقائيًا ($n أماكن$spreadTxt)؛ قد يبقى انحياز مشترك بالمبنى")
            tuner.isEmpty() && quality == Q.BAD -> t("Room average: paused — magnetic interference here. Walk to a clean spot.",
                                                     "متوسط الغرفة: متوقف مؤقتًا — يوجد تشويش مغناطيسي هنا. انتقل إلى مكان نظيف.")
            n < CompassTuner.TARGET_SPOTS -> t("Room average $pct% — walk 4+ steps to another clean spot ($n of ${CompassTuner.TARGET_SPOTS} spots)",
                       "متوسط الغرفة $pct٪ — امشِ ٤ خطوات لمكان نظيف آخر ($n من ${CompassTuner.TARGET_SPOTS} أماكن)")
            else -> t("Room average $pct% — refining ($n spots$spreadTxt), walk to 1 more clean spot",
                      "متوسط الغرفة $pct٪ — جارٍ التحسين ($n أماكن$spreadTxt)، انتقل إلى مكان نظيف آخر")
        }
    }

    private fun renderSunCard(now: Long) {
        val elapsed = SystemClock.elapsedRealtime()
        val locChanged = lastSunCardLat != lat || lastSunCardLon != lon
        if (locChanged || lastSunCardAt == 0L || elapsed - lastSunCardAt >= 30_000L) {
            cachedSunCardEv = Astro.nextSunOverKaaba(now, 15 * 60_000L).firstOrNull()
            lastSunCardAt = elapsed
            lastSunCardLat = lat
            lastSunCardLon = lon
        }
        val ev = cachedSunCardEv
        val show = ev != null && ev - now < 36 * 3600_000L && (lat.isNaN() || Astro.sun(ev, lat, lon).second > 5)
        sunCard.visibility = if (show && !matMode) View.VISIBLE else View.GONE
        if (!show || ev == null) return
        val time = DateTimeFormatter.ofPattern("HH:mm", Locale.US).format(Instant.ofEpochMilli(ev).atZone(ZoneId.systemDefault()))
        val mins = (ev - now) / 60_000L
        val today = Instant.ofEpochMilli(ev).atZone(ZoneId.systemDefault()).toLocalDate() == Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate()
        sunCard.text = when {
            abs(ev - now) <= 10 * 60_000L -> t("NOW: the sun is over the Kaaba. Every vertical shadow points approximately AWAY from the Qibla — compare it with the arrow!",
                                               "الآن: الشمس فوق الكعبة. ظل أي شيء عمودي يشير بعكس اتجاه القبلة تقريبًا — قارنه بالسهم!")
            mins in 1..90 -> t("In $mins min ($time) the sun will be over the Kaaba: shadows will point approximately away from the Qibla.",
                               "بعد $mins دقيقة ($time) تكون الشمس فوق الكعبة: ستشير الظلال بعكس اتجاه القبلة تقريبًا.")
            today -> t("Today at $time the sun is over the Kaaba. At that minute every shadow points approximately away from the Qibla — a natural check.",
                       "اليوم الساعة $time تكون الشمس فوق الكعبة. في تلك الدقيقة يشير كل ظل بعكس اتجاه القبلة تقريبًا — للتحقق الطبيعي.")
            else -> t("Tomorrow at $time the sun is over the Kaaba — every shadow will point approximately away from the Qibla.",
                      "غدًا الساعة $time تكون الشمس فوق الكعبة — سيشير كل ظل بعكس اتجاه القبلة تقريبًا.")
        }
    }

    private fun renderShadowMode(q: Double, nowMs: Long) {
        val (sunAz, sunAlt) = Astro.sun(nowMs, lat, lon)
        val (moonAz, moonAlt) = Astro.moon(nowMs, lat, lon)
        val bodyAz = if (shadowUseMoon) moonAz else sunAz
        val bodyAlt = if (shadowUseMoon) moonAlt else sunAlt
        val rel = Astro.norm180(q - bodyAz)

        qView.shadowMode = true
        qView.shadowBodyIsMoon = shadowUseMoon
        qView.sunRel = null
        qView.moonRel = null
        qView.qiblaRel = rel.toFloat()
        qView.headingDeg = null
        qView.isLocked = false
        qView.uncertaintyDeg = 0f
        qView.arrowColor = if (bodyAlt > 0) GREEN else MUTED
        qView.ringColor = if (bodyAlt > 0) GOLD else ORANGE
        qView.targetAltDeg = bodyAlt.toFloat()
        qView.phonePitchDeg = if (haveUp) Reliability.topEdgeElevationDeg(up, displayRotation()).toFloat() else Float.NaN
        qView.invalidate()

        val deg = abs(rel).toInt()
        val side = if (rel >= 0) t("right", "يمين") else t("left", "يسار")
        val bodyName = if (shadowUseMoon) t("Moon", "القمر") else t("Sun", "الشمس")
        turnTv.setTextColor(INK)
        setTextIcon(turnTv, tint = INK)
        turnTv.text = t("Qibla is $deg° $side of the $bodyName", "القبلة $deg° $side $bodyName")

        if (bodyAlt > 0) {
            val shadowAz = Astro.shadowAzimuth(bodyAz)
            setStatus(
                if (shadowUseMoon) {
                    t("Magnet-free Moon Mode: point the top of your phone toward the Moon (alt ${f1(bodyAlt)}°). The green arrow points to the Qibla.",
                      "وضع القمر بدون مغناطيس: وجّه أعلى الهاتف نحو القمر (الارتفاع ${f1(bodyAlt)}°). السهم الأخضر يشير إلى القبلة.")
                } else {
                    t("Magnet-free Shadow Mode: point the top of your phone toward the Sun, OR align the dashed bottom line with a vertical object's shadow (az ${f1(shadowAz)}°).",
                      "وضع الظل بدون مغناطيس: وجّه أعلى الهاتف نحو الشمس، أو طابِق الخط المتقطع السفلي مع ظل أي جسم عمودي (سمت ${f1(shadowAz)}°).")
                },
                GOLD, GOLD_SOFT, if (shadowUseMoon) R.drawable.ic_moon else R.drawable.ic_sun
            )
            val canLock = gameSensor != null && (skyGameHeading ?: gameHeading) != null &&
                Reliability.fresh(SystemClock.elapsedRealtime(), gameAt, Reliability.SENSOR_MAX_AGE_MS)
            skyTuneBtn.visibility = if (canLock) View.VISIBLE else View.GONE
            if (canLock) {
                skyTuneBtn.text = if (shadowUseMoon) {
                    t("Lock & fine-tune compass from Moon", "معايرة البوصلة من القمر")
                } else {
                    t("Lock & fine-tune compass from Sun", "معايرة البوصلة من الشمس")
                }
            }
        } else {
            val altBody = if (shadowUseMoon) t("Sun", "الشمس") else t("Moon", "القمر")
            setStatus(
                t("The $bodyName is below the horizon (alt ${f1(bodyAlt)}°). Try switching to $altBody or Compass mode.",
                  "$bodyName تحت الأفق حاليًا (الارتفاع ${f1(bodyAlt)}°). جرّب التبديل إلى $altBody أو وضع البوصلة."),
                ORANGE, ORANGE_SOFT
            )
            skyTuneBtn.visibility = View.GONE
        }

        calibCard.visibility = View.GONE
        radarCard.visibility = View.GONE
        sunQiblaStrip.visibility = View.GONE
        carryLockBtn.visibility = View.GONE
        indoorRescueCard.visibility = View.GONE
        renderAverageBar()
    }

    private fun render() {
        val now = SystemClock.elapsedRealtime()
        val nowMs = System.currentTimeMillis()
        renderSunCard(nowMs)
        val isUpdatingGpsNow = locSource == QiblaStore.SOURCE_GPS && locAt == 0L && restoredGpsSnapshot
        if (lat.isNaN() || isUpdatingGpsNow) {
            updateLocationBadge(now)
        }
        if (lat.isNaN()) {
            mapContainer.visibility = View.GONE
            qView.visibility = View.VISIBLE
            turnTv.visibility = View.VISIBLE
            statusTv.visibility = View.VISIBLE
            radarCard.visibility = View.GONE
            sunQiblaStrip.visibility = View.GONE
            carryLockBtn.visibility = View.GONE
            indoorRescueCard.visibility = View.GONE
            qView.shadowMode = false
            qView.qiblaRel = null; qView.sunRel = null; qView.moonRel = null; qView.headingDeg = null; qView.isLocked = false; qView.ringColor = RING; qView.invalidate()
            setTextIcon(turnTv, tint = INK)
            val elapsedMs = if (locSearchStartedAt > 0L) (now - locSearchStartedAt).coerceAtLeast(0L) else 0L
            val waitPhase = Reliability.locationWaitPhase(isSystemLocationEnabled(), waiting = true, elapsedMs = elapsedMs)
            val waitSecs = Reliability.locationWaitSeconds(elapsedMs)
            val waitSuffix = if (elapsedMs >= Reliability.LOCATION_SHOW_ELAPSED_MS) " (${waitSecs}${t("s", " ث")})" else ""
            when (waitPhase) {
                Reliability.LocationWaitPhase.LOCATION_OFF -> {
                    turnTv.text = t("Location is off", "الموقع مغلق")
                    setStatus(t("Enable Location (GPS) in device settings, or tap the location bar above to pick a city offline.",
                                "فعّل الموقع (GPS) من إعدادات الجهاز، أو اضغط شريط الموقع أعلاه لاختيار مدينة بدون إنترنت."), ORANGE, ORANGE_SOFT)
                }
                Reliability.LocationWaitPhase.SEARCHING_SLOW -> {
                    turnTv.text = t("GPS slow indoors$waitSuffix", "GPS بطيء في الداخل$waitSuffix")
                    setStatus(t("Move near a window for a faster GPS fix, or tap the location bar above to pick a city offline.",
                                "اقترب من نافذة لإشارة GPS أسرع، أو اضغط شريط الموقع أعلاه لاختيار مدينة بدون إنترنت."), ORANGE, ORANGE_SOFT)
                }
                else -> {
                    turnTv.text = t("Finding your location…$waitSuffix", "جارٍ تحديد موقعك…$waitSuffix")
                    setStatus(t("Turn on Location (GPS) or tap the location bar above to pick a city offline.",
                                "شغّل الموقع (GPS) أو اضغط شريط الموقع أعلاه لاختيار مدينة بدون إنترنت."), ORANGE, ORANGE_SOFT)
                }
            }
            infoTv.text = ""; calibCard.visibility = View.GONE; skyTuneBtn.visibility = View.GONE; kaabaTestBtn.visibility = View.GONE
            return
        }
        val q = Astro.qibla(lat, lon)
        val g = geo

        if (mapMode) {
            mapContainer.visibility = View.VISIBLE
            qView.visibility = View.GONE
            turnTv.visibility = View.GONE
            statusTv.visibility = View.GONE
            radarCard.visibility = View.GONE
            sunQiblaStrip.visibility = View.GONE
            carryLockBtn.visibility = View.GONE
            indoorRescueCard.visibility = View.GONE
            calibCard.visibility = View.GONE
            skyTuneBtn.visibility = View.GONE
            kaabaTestBtn.visibility = View.GONE
            avgTv.visibility = View.GONE
            avgMeter.visibility = View.GONE
            infoTv.visibility = View.GONE
            globe.visibility = View.GONE
            qiblaMapView.setGpsLocation(lat, lon, locAcc)
            updateMapBadges(qiblaMapView.currentQiblaBearing(), qiblaMapView.isCustomPin(), false)
            return
        }
        mapContainer.visibility = View.GONE
        qView.visibility = View.VISIBLE
        turnTv.visibility = View.VISIBLE
        statusTv.visibility = View.VISIBLE

        infoTv.visibility = if (detailed) View.VISIBLE else View.GONE
        globe.visibility = if (detailed && q.isFinite()) View.VISIBLE else View.GONE
        if (detailed && (globe.userLat != lat || globe.userLon != lon)) {
            globe.userLat = lat; globe.userLon = lon
            val wgsKm = SunQiblaCalculator.wgs84GeodesicToKaaba(lat, lon).distanceKm
            val kmFmt = if (wgsKm.isFinite()) String.format(Locale.US, "%,.1f", wgsKm) else "—"
            globe.label = t("Shortest path over the Earth to Makkah · ", "أقصر طريق على سطح الأرض إلى مكة · ") +
                kmFmt + t(" km (WGS-84)", " كم (WGS-84)")
            globe.invalidate()
        }

        if (detailed) {
            val dec = (g?.declination ?: 0f).toDouble()
            val wgsGeo = SunQiblaCalculator.wgs84GeodesicToKaaba(lat, lon)
            val km = if (wgsGeo.distanceKm.isFinite()) String.format(Locale.US, "%,.1f", wgsGeo.distanceKm) else "—"
            val decTxt = (if (dec >= 0) "+" else "") + f1(dec) + "°"
            val qTxt = if (q.isFinite()) f1(q) + "°" else "—"
            val trimLineEn = if (deviceTrimDeg != 0.0) {
                val s = (if (deviceTrimDeg > 0) "+" else "") + f1(deviceTrimDeg) + "°"
                "\nDevice trim: $s (${trimSourceLabel(deviceTrimSource)})"
            } else ""
            val trimLineAr = if (deviceTrimDeg != 0.0) {
                val s = (if (deviceTrimDeg > 0) "+" else "") + f1(deviceTrimDeg) + "°"
                "\nتصحيح الجهاز: $s (${trimSourceLabel(deviceTrimSource)})"
            } else ""
            val mhNow = magHeading
            val rmNow = rawMagHeading
            val fusedVsRaw = if (mhNow != null && rmNow != null &&
                Reliability.fresh(now, magAt, Reliability.SENSOR_MAX_AGE_MS) &&
                Reliability.fresh(now, rawMagAt, Reliability.SENSOR_MAX_AGE_MS)) {
                abs(Astro.norm180(mhNow - rmNow))
            } else Double.NaN
            val rawLineEn = if (fusedVsRaw.isFinite()) "\nFused vs raw mag diff: ${f1(fusedVsRaw)}°" else ""
            val rawLineAr = if (fusedVsRaw.isFinite()) "\nفرق المدمج عن المغناطيسي الخام: ${f1(fusedVsRaw)}°" else ""
            val infoKey = "$qTxt|$km|$locLabel|$decTxt|$trimLineEn|$rawLineEn"
            if (infoKey != lastInfoKey) {
                lastInfoKey = infoKey
                infoTv.text = t(
                    "Qibla: $qTxt from true north · $km km to the Kaaba\n" +
                    "Location: $locLabel (${f5(lat)}, ${f5(lon)})\n" +
                    "True-north correction (Android model): $decTxt — model age depends on OS" + trimLineEn + rawLineEn + "\n" +
                    "The small sun and moon on the ring show their real sky positions — a quick check.",
                    "القبلة: $qTxt من الشمال الحقيقي · $km كم إلى الكعبة\n" +
                    "الموقع: $locLabel (${f5(lat)}, ${f5(lon)})\n" +
                    "تصحيح الشمال الحقيقي: $decTxt — عمر النموذج يعتمد على النظام" + trimLineAr + rawLineAr + "\n" +
                    "الشمس والقمر الصغيران على الحلقة يُظهران مواقعهما الحقيقية في السماء — للتحقق السريع."
                )
            }
        }

        if (shadowMode && q.isFinite()) {
            kaabaTestBtn.visibility = View.GONE
            sunQiblaStrip.visibility = View.GONE
            renderShadowMode(q, nowMs)
            return
        }

        updateSunQiblaStrip(nowMs)

        qView.shadowMode = false
        skyTuneBtn.visibility = View.GONE

        val showKaabaTest = hasValidLocation(now) && Reliability.canTestAtKaaba(lat, lon, locAcc)
        if (!showKaabaTest) kaabaTestMode = false
        kaabaTestBtn.visibility = if (showKaabaTest) View.VISIBLE else View.GONE
        if (showKaabaTest) {
            kaabaTestBtn.text = if (kaabaTestMode) {
                t("Exit Kaaba test mode", "إيقاف وضع اختبار الكعبة")
            } else {
                t("Test arrow here (at Kaaba)", "اختبار السهم هنا (عند الكعبة)")
            }
            setTextIcon(kaabaTestBtn, startRes = if (kaabaTestMode) R.drawable.ic_close else R.drawable.ic_flask, tint = GOLD, sizeDp = 18)
        }

        // Live Hot / Cold Magnetic Field Cleanliness Card (strictly read-only diagnostic vs Earth baseline)
        val radarSnap = cleanlinessRadar.lastSnapshot
        val feRender = fieldError(now)
        val heRender = if (g != null && bStrength.isFinite() && bDip.isFinite() && g.horizontalStrength > 0f) {
            InstantCleanRawLock.horizontalError(bStrength, bDip, g.horizontalStrength / 1000.0)
        } else Double.NaN
        val isFloorRebar = radarSnap?.coaching == MagneticCleanlinessRadar.Coaching.DIP_DISTORTION ||
            (feRender != null && InstantCleanRawLock.isVerticalRebarSignature(heRender, feRender.second))
        val isMagnetFreeMode = src == Src.SKY || src == Src.CARRY || src == Src.WALL
        val showRadar = !isMagnetFreeMode
        radarCard.visibility = if (showRadar) View.VISIBLE else View.GONE
        if (showRadar) {
            if (radarSnap != null) {
                val radarColor = when {
                    radarSnap.level == MagneticCleanlinessRadar.Level.CLEAN -> SAHL_EMERALD
                    radarSnap.coaching == MagneticCleanlinessRadar.Coaching.HOLD_STILL_TO_LOCK -> SAHL_EMERALD
                    radarSnap.level == MagneticCleanlinessRadar.Level.MODERATE -> SAHL_GOLD
                    else -> SAHL_RED
                }
                meter.fraction = radarSnap.cleanlinessFraction
                meter.barColor = radarColor
                meterTv.text = t("Magnetic Field Cleanliness", "نقاء المجال المغناطيسي")
                meterTv.setTextColor(radarColor)
                val measTxt = String.format(Locale.US, "%.1f", radarSnap.measuredUt)
                val expTxt = String.format(Locale.US, "%.1f", radarSnap.expectedUt)
                val deltaTxt = String.format(Locale.US, "%.1f", radarSnap.deltaUt)
                val dipSuffix = if (radarSnap.dipErrorDeg.isFinite() && radarSnap.dipErrorDeg >= CompassLockEngine.STRICT_DE_MAX) {
                    t(" · Δdip ${f1(radarSnap.dipErrorDeg)}°", " · ميل ${f1(radarSnap.dipErrorDeg)}°")
                } else ""
                radarUtTv.text = t("$measTxt / $expTxt µT · Δ $deltaTxt$dipSuffix", "$measTxt / $expTxt µT · فرق $deltaTxt$dipSuffix")
                radarUtTv.setTextColor(radarColor)
                radarCoachTv.setTextColor(radarColor)
                val lockPct = (radarSnap.lockProgress * 100f).roundToInt().coerceIn(0, 99)
                radarCoachTv.text = when {
                    radarSnap.coaching == MagneticCleanlinessRadar.Coaching.VERIFIED ->
                        t("Field matches Earth's baseline", "المجال مطابق للمعدل الطبيعي للأرض")
                    radarSnap.coaching == MagneticCleanlinessRadar.Coaching.HOLD_STILL_TO_LOCK ->
                        if (lockPct > 0) t("Clean spot — hold still to lock ($lockPct%)", "مكان نظيف — اثبت للقفل ($lockPct٪)")
                        else t("Clean spot — hold still briefly to lock", "مكان نظيف — اثبت للحظة للقفل")
                    radarSnap.coaching == MagneticCleanlinessRadar.Coaching.MOVING_TOO_FAST ->
                        t("Clean spot — hold phone steady to lock", "مكان نظيف — ثبّت الهاتف بهدوء للقفل")
                    isFloorRebar ->
                        t("Floor rebar detected — hold still for 1s, or lift phone smoothly to chest/eye height for an instant 90s lock.",
                          "حديد الأرضية يؤثر عموديًا — اثبت للحظة، أو ارفع الهاتف لمستوى الصدر لقفل فوري لـ 90 ثانية.")
                    radarSnap.coaching == MagneticCleanlinessRadar.Coaching.CALIBRATE_NEEDED ->
                        t("Field near baseline — calibrate sensor (figure-8) to lock", "المجال قريب من الطبيعي — عايِر الحساس بشكل 8 للقفل")
                    radarSnap.coaching == MagneticCleanlinessRadar.Coaching.DROPPING ->
                        t("Interference dropping — keep moving this way", "التشويش ينخفض — واصل التحرك في هذا الاتجاه")
                    radarSnap.coaching == MagneticCleanlinessRadar.Coaching.CLOSER ->
                        t("Interference rising — step back from metal", "التشويش يرتفع — تراجع خطوة عن المعادن")
                    else ->
                        t("Magnetic disturbance detected — move away from metal", "يوجد تشويش مغناطيسي — ابتعد عن المعادن أو المغناطيس")
                }
                val strokeClr = if (radarSnap.level == MagneticCleanlinessRadar.Level.CLEAN) SAHL_EMERALD else radarColor
                if (strokeClr != lastRadarStrokeColor) {
                    lastRadarStrokeColor = strokeClr
                    radarCard.background = GradientDrawable().apply {
                        setColor(CARD_BG)
                        setStroke(dp(1), strokeClr)
                        cornerRadius = dp(14).toFloat()
                    }
                }
            } else {
                meter.fraction = 0f; meter.barColor = MUTED
                meterTv.setTextColor(MUTED)
                radarUtTv.text = ""
                radarCoachTv.setTextColor(MUTED)
                radarCoachTv.text = if (magSensor == null) t("This phone has no magnetometer.", "هذا الهاتف لا يحتوي على حسّاس مغناطيسي.")
                                    else t("Measuring magnetic field…", "جارٍ قياس المجال المغناطيسي…")
            }
            meter.invalidate()
            updateInterferenceBadge()
        }
        renderAverageBar()

        // Calibration helper card (shown whenever magnetometer is not HIGH accuracy, or interference/wobble detected)
        val tunedRes = tuner.lastResult
        val highCal = highAccuracyCalibrated()
        val needCalib = !isMagnetFreeMode && magSensor != null && (quality == Q.BAD || !highCal || tunedRes.yawBiasDetected)
        calibCard.visibility = if (needCalib) View.VISIBLE else View.GONE
        if (needCalib && calibExpanded) {
            val expectedUt = (g?.fieldStrength ?: 0f) / 1000.0
            val expectedDip = (g?.inclination ?: 0f).toDouble()
            calibView.update(bStrength, expectedUt, bDip, expectedDip, magAccuracy, rotAccuracy, ar, dark)
        }

        // Contextual Carry-In Lock / Release button + Smart Indoor Rescue Card
        val rawCleanLiveNow = !isMagnetFreeMode && src == Src.GOOD &&
            Reliability.fresh(now, rawCleanLockAt, 600L) &&
            magAccuracy == SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        val strictGreenRightNow = !isMagnetFreeMode && src == Src.GOOD && (
            rawCleanLiveNow || CompassLockEngine.isStrictGreenLock(
                quality = quality,
                magAccuracy = magAccuracy,
                rotAccuracy = rotAccuracy,
                headingStable = isHeadingStable(now)
            )
        )
        val indoorLockStatus = if (src == Src.CARRY || src == Src.WALL) indoorLock.peek(gameHeading, now) else null
        if (src == Src.CARRY || src == Src.WALL) {
            carryLockBtn.visibility = View.VISIBLE
            carryLockBtn.text = t("Re-scan compass now", "إعادة فحص البوصلة الآن")
            carryLockBtn.setTextColor(MUTED)
            setTextIcon(carryLockBtn, startRes = R.drawable.ic_close, tint = MUTED, sizeDp = 16)
            carryLockBtn.background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); setStroke(dp(1), RING); cornerRadius = dp(12).toFloat()
            }
            stuckIndoorsSince = 0L
        } else if (strictGreenRightNow && gameSensor != null) {
            carryLockBtn.visibility = View.VISIBLE
            carryLockBtn.text = t("Carry lock indoors (90s magnet-free)", "احمل القفل للداخل (90 ث بدون مغناطيس)")
            carryLockBtn.setTextColor(GREEN)
            setTextIcon(carryLockBtn, startRes = R.drawable.ic_target, tint = GREEN, sizeDp = 18)
            carryLockBtn.background = GradientDrawable().apply {
                setColor(GREEN_SOFT); setStroke(dp(1), GREEN); cornerRadius = dp(12).toFloat()
            }
            stuckIndoorsSince = 0L
        } else {
            carryLockBtn.visibility = View.GONE
            val stuckNow = !isMagnetFreeMode && hasValidLocation(now) &&
                (quality == Q.BAD || (quality == Q.FAIR && src != Src.GOOD) || isFloorRebar)
            if (stuckNow) {
                if (stuckIndoorsSince == 0L) stuckIndoorsSince = now
            } else {
                stuckIndoorsSince = 0L
            }
        }

        val rescueDelayMs = if (isFloorRebar) 2_500L else 3_500L
        val showIndoorRescue = !isMagnetFreeMode && stuckIndoorsSince > 0L && now - stuckIndoorsSince >= rescueDelayMs
        indoorRescueCard.visibility = if (showIndoorRescue) View.VISIBLE else View.GONE
        if (showIndoorRescue) {
            val (_, sunAlt) = Astro.sun(nowMs, lat, lon)
            val (_, moonAlt) = Astro.moon(nowMs, lat, lon)
            indoorRescueBodyTv.text = if (isFloorRebar) {
                t("Floor rebar detected — hold still for 1s, or lift phone smoothly to chest/eye height for an instant 90s lock.",
                  "حديد الأرضية يؤثر عموديًا — اثبت للحظة، أو ارفع الهاتف لمستوى الصدر لقفل فوري لـ 90 ثانية.")
            } else {
                t("Lift phone to chest height or take 1–2 steps toward a window (gentle ticks guide you). Auto-locks instantly for 90s as soon as a clean spot is touched.",
                  "ارفع الهاتف لمستوى الصدر أو تحرّك خطوة نحو نافذة (نبضات خفيفة ترشدك). يُقفل تلقائيًا فورًا لـ 90 ثانية بمجرد لمس نقطة نظيفة.")
            }
            when {
                sunAlt > 3.0 -> {
                    indoorRescueSkyBtn.visibility = View.VISIBLE
                    indoorRescueSkyBtn.text = t("Or align with Sun (${sunAlt.roundToInt()}°)", "أو استخدم الشمس (${sunAlt.roundToInt()}°)")
                    setTextIcon(indoorRescueSkyBtn, startRes = R.drawable.ic_sun, tint = GOLD, sizeDp = 16)
                }
                moonAlt > 3.0 -> {
                    indoorRescueSkyBtn.visibility = View.VISIBLE
                    indoorRescueSkyBtn.text = t("Or align with Moon (${moonAlt.roundToInt()}°)", "أو استخدم القمر (${moonAlt.roundToInt()}°)")
                    setTextIcon(indoorRescueSkyBtn, startRes = R.drawable.ic_moon, tint = GOLD, sizeDp = 16)
                }
                else -> indoorRescueSkyBtn.visibility = View.GONE
            }
        }

        val raw = currentHeading()
        if (raw != null) noFixSince = 0L else if (noFixSince == 0L) noFixSince = now
        if (raw == null) {
            qView.qiblaRel = null; qView.sunRel = null; qView.moonRel = null; qView.headingDeg = null; qView.isLocked = false; qView.uncertaintyDeg = 0f; qView.ringColor = RING
            qView.tiltX = if (haveUp) (-up[0] * 1.4f).coerceIn(-1f, 1f) else 0f
            qView.tiltY = if (haveUp) (up[1] * 1.4f).coerceIn(-1f, 1f) else 0f
            qView.invalidate()
            matDial.qiblaRel = null; matDial.headingDeg = null; matDial.isLocked = false; matDial.invalidate()
            setTextIcon(matTv, tint = Color.parseColor("#55625C"))
            lastMatIconKey = "wait"
            matTv.text = t("Finding the direction…", "جارٍ تحديد الاتجاه…")
            smX = Double.NaN
            turnTv.setTextColor(INK)
            if (lastTurnIconKey != "none") {
                lastTurnIconKey = "none"
                setTextIcon(turnTv, tint = INK)
            }
            aligned = false
            guidance.resetAlignment()
            when {
                !hasValidLocation(now) -> {
                    turnTv.text = t("Location needs updating", "يجب تحديث الموقع")
                    setStatus(t("Enable Location or tap the location bar above to choose a city.",
                        "فعّل الموقع أو اضغط شريط الموقع أعلاه لاختيار مدينة."), ORANGE, ORANGE_SOFT)
                }
                !Reliability.directionDefined(lat, lon, locAcc) -> {
                    turnTv.text = t("Direction is uncertain here", "الاتجاه غير مؤكد هنا")
                    setStatus(t("Too close to the Kaaba, its opposite point, or a geographic pole for this location accuracy. Use a local reference.",
                        "الموقع قريب من الكعبة أو النقطة المقابلة أو القطب. استخدم مرجعًا محليًا."), ORANGE, ORANGE_SOFT)
                }
                (geo?.horizontalStrength ?: 0f) < 5000f -> {
                    turnTv.text = t("Magnetic north is unreliable here", "الشمال المغناطيسي غير موثوق هنا")
                    setStatus(t("The horizontal magnetic field is too weak for reliable compass guidance. Use Sun & Moon mode above.",
                        "المجال المغناطيسي الأفقي ضعيف جدًا لتوجيه موثوق. استخدم وضع الشمس والقمر أعلاه."), ORANGE, ORANGE_SOFT)
                }
                magSensor == null || rotSensor == null && accelSensor == null -> {
                    turnTv.text = t("No compass in this phone", "لا توجد بوصلة في هذا الهاتف")
                    setStatus(t("Switch to Sun & Moon mode above for magnet-free Qibla guidance.", "بدّل إلى وضع الشمس والقمر أعلاه لتحديد القبلة بدون بوصلة."), RED, RED_SOFT)
                }
                (src == Src.CARRY || src == Src.WALL) && gameHeading == null -> {
                    turnTv.text = t("Hold the phone flat", "أمسك الهاتف بشكل مستوٍ")
                    setStatus(t("Magnet-free lock active — hold screen flat to read the Qibla arrow.",
                        "التثبيت بدون مغناطيس نشط — اجعل الشاشة مستوية لقراءة سهم القبلة."), GREEN, GREEN_SOFT, R.drawable.ic_target)
                }
                magHeading == null -> {
                    turnTv.text = t("Hold the phone flat", "أمسك الهاتف بشكل مستوٍ")
                    setStatus(t("Keep the screen facing up, away from metal and magnets.", "اجعل الشاشة لأعلى بعيدًا عن المعادن والمغناطيس."), ORANGE, ORANGE_SOFT)
                }
                !highCal -> {
                    turnTv.text = t("Calibrate the compass", "عايِر البوصلة")
                    val isLow = magAccuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW
                    val msg = if (magAccuracy != SensorManager.SENSOR_STATUS_ACCURACY_HIGH) {
                        val accLbl = sensorAccuracyLabel()
                        t("Sensor calibration: $accLbl — wave the phone in a figure-8 for High accuracy.",
                          "معايرة الحساس: $accLbl — حرّك الهاتف على شكل 8 للوصول لدقة عالية.")
                    } else {
                        t("Compass heading uncertain — wave the phone in a figure-8 to calibrate.",
                          "دقة اتجاه البوصلة غير مؤكدة — حرّك الهاتف على شكل 8 للمعايرة.")
                    }
                    setStatus(msg, if (isLow) RED else ORANGE, if (isLow) RED_SOFT else ORANGE_SOFT)
                }
                radarSnap?.coaching == MagneticCleanlinessRadar.Coaching.MOVING_TOO_FAST -> {
                    turnTv.text = t("Hold still to lock…", "اثبت للقفل…")
                    setStatus(t("Clean magnetic spot detected — hold the phone steady for a moment to lock.",
                                "تم رصد مكان نظيف — ثبّت الهاتف للحظة للقفل."), GREEN, GREEN_SOFT, R.drawable.ic_target)
                }
                radarSnap?.coaching == MagneticCleanlinessRadar.Coaching.HOLD_STILL_TO_LOCK -> {
                    val lockPct = (radarSnap.lockProgress * 100f).roundToInt().coerceIn(0, 99)
                    turnTv.text = if (lockPct > 0) t("Locking compass… $lockPct%", "جارٍ قفل البوصلة… $lockPct٪")
                                  else t("Hold still to lock…", "اثبت للقفل…")
                    setStatus(t("Clean magnetic spot — keep the phone flat and steady.",
                                "مكان مغناطيسي نظيف — أبقِ الهاتف مستويًا وثابتًا."), GREEN, GREEN_SOFT, R.drawable.ic_target)
                }
                quality == Q.BAD && now - noFixSince > 8000 -> {
                    turnTv.text = t("Interference here", "يوجد تشويش هنا")
                    setStatus(t("Strong interference in this area. Try the middle of the room, near a window, or switch to Sun & Moon mode above.",
                                "تشويش قوي في هذا المكان. جرّب وسط الغرفة، أو قرب نافذة، أو بدّل إلى وضع الشمس والقمر أعلاه."), RED, RED_SOFT)
                }
                quality == Q.BAD -> {
                    turnTv.text = t("Interference here", "يوجد تشويش هنا")
                    setStatus(t("Something nearby is bending the magnetic field. Walk 1–2 m away from metal (cars, desks, steel doors, laptops).",
                                "شيء قريب يُشوّه المجال المغناطيسي. ابتعد مترًا أو مترين عن المعادن (السيارات، المكاتب، الأبواب الحديدية، الحواسيب)."), RED, RED_SOFT)
                }
                gameSensor != null && offset != null && !Reliability.fresh(now, anchorAt, Reliability.HOLD_MAX_AGE_MS) -> {
                    turnTv.text = t("Direction reference expired", "انتهت صلاحية مرجع الاتجاه")
                    setStatus(t("Gyroscope-only direction can drift. Move away from metal to acquire a new compass reference.",
                        "قد ينحرف اتجاه الجيروسكوب. ابتعد عن المعادن للحصول على مرجع جديد للبوصلة."), ORANGE, ORANGE_SOFT)
                }
                method == "strict" && quality == Q.FAIR -> {
                    turnTv.text = t("Waiting for a clean spot…", "بانتظار مكان نظيف…")
                    setStatus(t("Strict mode: the arrow appears only where the field is clean (green bar). Move slowly away from metal, or toward a window.",
                                "الوضع الصارم: يظهر السهم فقط حيث يكون المجال نظيفًا (شريط أخضر). تحرّك ببطء بعيدًا عن المعادن أو نحو نافذة."), ORANGE, ORANGE_SOFT)
                }
                else -> {
                    turnTv.text = t("Checking the magnetic field…", "جارٍ فحص المجال المغناطيسي…")
                    setStatus(t("Hold the phone flat for a moment.", "أمسك الهاتف بشكل مستوٍ للحظة."), ORANGE, ORANGE_SOFT)
                }
            }
        } else {
            val c = cos(Math.toRadians(raw)); val s = sin(Math.toRadians(raw))
            if (smX.isNaN()) { smX = c; smY = s } else { smX += 0.35 * (c - smX); smY += 0.35 * (s - smY) }
            val h = Astro.norm360(Math.toDegrees(atan2(smY, smX)))
            val diff = Astro.norm180(q - h)
            val isSky = src == Src.SKY
            val isWall = src == Src.WALL
            val isCarry = src == Src.CARRY
            val rawCleanLive = !isSky && !isWall && !isCarry && src == Src.GOOD &&
                Reliability.fresh(now, rawCleanLockAt, 600L) &&
                magAccuracy == SensorManager.SENSOR_STATUS_ACCURACY_HIGH
            val strictGreenLive = !isSky && !isWall && !isCarry && src == Src.GOOD && (
                rawCleanLive || CompassLockEngine.isStrictGreenLock(
                    quality = quality,
                    magAccuracy = magAccuracy,
                    rotAccuracy = rotAccuracy,
                    headingStable = isHeadingStable(now)
                )
            )
            val greenHoldActive = !isSky && !isWall && !isCarry && src == Src.GOOD && highCal && greenGyroHold.state == VerifiedGreenGyroHold.State.GYRO_HOLDING
            val trustworthy = !kaabaTestMode && (isSky || isWall || isCarry || greenHoldActive || strictGreenLive)
            val ok = guide(diff, trustworthy, now)
            aligned = ok
            qView.qiblaRel = diff.toFloat()
            qView.headingDeg = h.toFloat()
            qView.arrowColor = when {
                !trustworthy -> ORANGE
                else -> GREEN
            }
            qView.isLocked = ok
            qView.tiltX = if (haveUp) (-up[0] * 1.4f).coerceIn(-1f, 1f) else 0f
            qView.tiltY = if (haveUp) (up[1] * 1.4f).coerceIn(-1f, 1f) else 0f
            matDial.qiblaRel = diff.toFloat()
            matDial.headingDeg = h.toFloat()
            matDial.isLocked = ok
            matDial.arrowColor = if (trustworthy) Color.parseColor("#2E8F66") else Color.parseColor("#9A752A")
            matDial.ringColor = Color.parseColor(if (ok) "#1F5C43" else "#1A2420")
            matDial.invalidate()
            val matInk = Color.parseColor("#55625C")
            val matKey = if (ok) "ok" else "turn"
            if (matKey != lastMatIconKey) {
                lastMatIconKey = matKey
                setTextIcon(matTv, startRes = if (ok) R.drawable.ic_check else null, tint = matInk, sizeDp = 18)
            }
            matTv.text = if (ok) t("Facing the Qibla", "متجه إلى القبلة")
                         else t("Turn ${abs(diff).toInt()}° ${if (diff > 0) "right" else "left"}", "استدر ${abs(diff).toInt()}° ${if (diff > 0) "يمينًا" else "يسارًا"}")
            val (sunAz, sunAlt) = Astro.sun(nowMs, lat, lon)
            val (moonAz, moonAlt) = Astro.moon(nowMs, lat, lon)
            qView.sunRel = if (sunAlt > 0 && sunAlt < 80) Astro.norm180(sunAz - h).toFloat() else null
            qView.moonRel = if (moonAlt > 0 && moonAlt < 85) Astro.norm180(moonAz - h).toFloat() else null

            qView.ringColor = when { !trustworthy -> ORANGE; ok -> GREEN; else -> RING }
            val turnColor = if (ok) GREEN else INK
            turnTv.setTextColor(turnColor)
            val deg = abs(diff).toInt()
            val nearUncert = if (locSource == QiblaStore.SOURCE_GPS && locAcc > 0f && Reliability.isNearKaaba(lat, lon))
                Reliability.bearingUncertaintyDeg(lat, lon, locAcc).toFloat() else 0f
            val carryDriftDeg = if ((isWall || isCarry) && indoorLockStatus != null && indoorLockStatus.isActive)
                indoorLockStatus.estimatedDriftDeg.toFloat() else 0f
            qView.uncertaintyDeg = when {
                nearUncert >= 2f -> max(nearUncert, carryDriftDeg)
                carryDriftDeg >= 2f -> carryDriftDeg
                !trustworthy -> 8f
                else -> 0f
            }
            qView.invalidate()
            when {
                ok -> {
                    turnTv.text = t("You are facing the Qibla", "أنت متجه إلى القبلة")
                    if (lastTurnIconKey != "ok") {
                        lastTurnIconKey = "ok"
                        setTextIcon(turnTv, startRes = R.drawable.ic_check, tint = GREEN, sizeDp = 24)
                    }
                }
                abs(diff) <= 3.0 -> {
                    turnTv.text = t("Near the estimated Qibla — verify", "قريب من اتجاه القبلة التقديري — تحقق")
                    if (lastTurnIconKey != "near") {
                        lastTurnIconKey = "near"
                        setTextIcon(turnTv, tint = turnColor)
                    }
                }
                diff > 0 -> {
                    turnTv.text = t("Turn $deg° right", "استدر $deg° يمينًا")
                    if (lastTurnIconKey != "right") {
                        lastTurnIconKey = "right"
                        setTextIcon(turnTv, endRes = R.drawable.ic_turn_right, tint = turnColor, sizeDp = 24)
                    }
                }
                else -> {
                    turnTv.text = t("Turn $deg° left", "استدر $deg° يسارًا")
                    if (lastTurnIconKey != "left") {
                        lastTurnIconKey = "left"
                        setTextIcon(turnTv, endRes = R.drawable.ic_turn_left, tint = turnColor, sizeDp = 24)
                    }
                }
            }

            val approx = src == Src.FAIR && gameSensor != null
            val spots = spotsSeen()
            val nearKaaba = Reliability.isNearKaaba(lat, lon)
            val distM = Astro.distanceKm(lat, lon) * 1000.0
            val gpsErrDeg = if (nearKaaba && locSource == QiblaStore.SOURCE_GPS && locAcc > 0f)
                Reliability.bearingUncertaintyDeg(lat, lon, locAcc) else 0.0
            val showGpsErr = locSource == QiblaStore.SOURCE_GPS && locAcc > 0f &&
                (distM < Reliability.KAABA_CLOSE_RADIUS_M || gpsErrDeg >= 2.0)
            val errTxt = formatUncertaintyDeg(gpsErrDeg)
            val gpsNote = if (showGpsErr) t(" (GPS uncertainty $errTxt near Kaaba)",
                " (دقة GPS $errTxt قرب الكعبة)") else ""
            val updatingLocNote = if (locSource == QiblaStore.SOURCE_GPS && locAt == 0L && restoredGpsSnapshot) {
                val waitElapsed = if (locSearchStartedAt > 0L) (now - locSearchStartedAt).coerceAtLeast(0L) else 0L
                val waitPhase = Reliability.locationWaitPhase(isSystemLocationEnabled(), waiting = true, elapsedMs = waitElapsed)
                val waitSecs = Reliability.locationWaitSeconds(waitElapsed)
                val waitSuffix = if (waitElapsed >= Reliability.LOCATION_SHOW_ELAPSED_MS) " (${waitSecs}${t("s", " ث")})" else ""
                when (waitPhase) {
                    Reliability.LocationWaitPhase.LOCATION_OFF -> t(" · Location is off", " · الموقع مغلق")
                    Reliability.LocationWaitPhase.SEARCHING_SLOW -> t(" · GPS slow indoors$waitSuffix", " · GPS بطيء$waitSuffix")
                    else -> t(" · Updating location…$waitSuffix", " · جاري تحديث الموقع…$waitSuffix")
                }
            } else ""
            val yawNote = if (!isSky && !isWall && !isCarry && tunedRes.yawBiasDetected) t(" · Turning wobble detected (check magnetic case)",
                " · تم رصد تشوّه أثناء الدوران (تحقق من الغطاء المغناطيسي)") else ""
            val trimNote = if (!isSky && !isWall && !isCarry && deviceTrimDeg != 0.0) {
                val s = (if (deviceTrimDeg > 0) "+" else "") + f1(deviceTrimDeg) + "°"
                t(" · Trim $s", " · تصحيح $s")
            } else ""
            when {
                kaabaTestMode -> {
                    val distInt = distM.roundToInt()
                    setStatus(
                        t("Kaaba test mode — ~${distInt} m from Kaaba · bearing may vary by $errTxt$yawNote$trimNote$updatingLocNote",
                          "وضع اختبار الكعبة — على بُعد ~${distInt} م من الكعبة · قد يختلف الاتجاه $errTxt$yawNote$trimNote$updatingLocNote"),
                        ORANGE, ORANGE_SOFT, R.drawable.ic_flask
                    )
                }
                isWall -> {
                    val remSec = max(1L, ((indoorLockStatus?.remainingMs ?: 0L) + 999L) / 1000L)
                    val driftTxt = formatUncertaintyDeg(indoorLockStatus?.estimatedDriftDeg ?: IndoorGyroLock.BASE_DRIFT_DEG)
                    setStatus(
                        t("Wall-locked from Map — magnet-free (${remSec}s left · $driftTxt)$gpsNote$updatingLocNote",
                          "مثبّت من جدار الخريطة — بدون مغناطيس (متبقي ${remSec} ث · $driftTxt)$gpsNote$updatingLocNote"),
                        GREEN, GREEN_SOFT, R.drawable.ic_target
                    )
                }
                isCarry -> {
                    val remSec = max(1L, ((indoorLockStatus?.remainingMs ?: 0L) + 999L) / 1000L)
                    val driftTxt = formatUncertaintyDeg(indoorLockStatus?.estimatedDriftDeg ?: IndoorGyroLock.BASE_DRIFT_DEG)
                    val msg = if (carryHorizontalSlabVerified) {
                        t("Horizontal Earth field verified — magnet-free (${remSec}s · $driftTxt)$gpsNote$updatingLocNote",
                          "تم التحقق من المجال الأفقي للأرض — بدون مغناطيس (متبقي ${remSec} ث · $driftTxt)$gpsNote$updatingLocNote")
                    } else {
                        t("Carry-in lock from clean spot — magnet-free (${remSec}s left · $driftTxt)$gpsNote$updatingLocNote",
                          "قفل محمول من مكان نظيف — بدون مغناطيس (متبقي ${remSec} ث · $driftTxt)$gpsNote$updatingLocNote")
                    }
                    setStatus(msg, GREEN, GREEN_SOFT, R.drawable.ic_target)
                }
                isSky -> {
                    val remSec = max(0L, (Reliability.SKY_HOLD_MAX_AGE_MS - (now - skyAnchorAt)) / 1000L)
                    val bodyName = if (skyBodyIsMoon) t("Moon", "القمر") else t("Sun", "الشمس")
                    setStatus(
                        t("Fine-tuned from $bodyName — gyro-locked (${remSec}s left, magnet ignored)$gpsNote$updatingLocNote",
                          "تمت المعايرة من $bodyName — مثبّت بالجيروسكوب (متبقي ${remSec} ث، تجاهل المغناطيس)$gpsNote$updatingLocNote"),
                        GREEN, GREEN_SOFT, R.drawable.ic_target
                    )
                }
                greenHoldActive -> {
                    val holdRemSec = max(1L, (VerifiedGreenGyroHold.HOLD_DURATION_MS - (now - lastGoodAt)) / 1000L)
                    setStatus(
                        t("Sensor calibration: High — gyro steady (${holdRemSec}s)$gpsNote$trimNote$updatingLocNote",
                          "معايرة الحساس: عالية — تثبيت الجيروسكوب (${holdRemSec} ث)$gpsNote$trimNote$updatingLocNote"),
                        GREEN, GREEN_SOFT, R.drawable.ic_check
                    )
                }
                !highCal -> {
                    val isLow = magAccuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW
                    val msg = if (magAccuracy != SensorManager.SENSOR_STATUS_ACCURACY_HIGH) {
                        val accLbl = sensorAccuracyLabel()
                        t("Sensor calibration: $accLbl — wave phone in a figure-8 to reach High accuracy.$gpsNote$trimNote$updatingLocNote",
                          "معايرة الحساس: $accLbl — حرّك الهاتف على شكل 8 للوصول لدقة عالية.$gpsNote$trimNote$updatingLocNote")
                    } else {
                        t("Compass heading uncertain — wave phone in a figure-8 to calibrate.$gpsNote$trimNote$updatingLocNote",
                          "دقة اتجاه البوصلة غير مؤكدة — حرّك الهاتف على شكل 8 للمعايرة.$gpsNote$trimNote$updatingLocNote")
                    }
                    setStatus(msg, if (isLow) RED else ORANGE, if (isLow) RED_SOFT else ORANGE_SOFT)
                }
                quality == Q.UNKNOWN -> setStatus(t("Sensor calibration: High — magnetic checks unavailable; direction may drift.",
                    "معايرة الحساس: عالية — فحص المجال غير متاح وقد ينحرف الاتجاه.") + gpsNote + trimNote + updatingLocNote, ORANGE, ORANGE_SOFT)
                quality == Q.BAD -> {
                    val mins = (now - lastGoodAt) / 60000
                    setStatus(t("Sensor calibration: High — magnetic interference here; step away from metal.",
                                "معايرة الحساس: عالية — يوجد تشويش مغناطيسي هنا، ابتعد عن المعادن.") +
                        (if (lastGoodAt == 0L || mins >= 2) t(" Move to a clean spot to refresh.", " انتقل إلى مكان نظيف للتحديث.") else "") +
                        gpsNote + yawNote + trimNote + updatingLocNote,
                        ORANGE, ORANGE_SOFT)
                }
                approx && roomAverageEnabled -> setStatus(t("Sensor calibration: High — approximate. Walk slowly across spots (${min(spots, CompassTuner.TARGET_SPOTS)} of ${CompassTuner.TARGET_SPOTS}).",
                                      "معايرة الحساس: عالية — تقريبي. امشِ ببطء عبر الأماكن (${min(spots, CompassTuner.TARGET_SPOTS)} من ${CompassTuner.TARGET_SPOTS}).") + gpsNote + yawNote + trimNote + updatingLocNote, ORANGE, ORANGE_SOFT)
                approx -> setStatus(t("Sensor calibration: High — slight disturbance here (estimate only).",
                                      "معايرة الحساس: عالية — يوجد تشويش بسيط هنا (تقدير فقط).") + gpsNote + trimNote + updatingLocNote, ORANGE, ORANGE_SOFT)
                src == Src.AVG -> {
                    val spreadTxt = if (tunedRes.spreadDeg.isFinite()) " (±${f1(tunedRes.spreadDeg)}°)" else ""
                    setStatus(t("Auto-tuned room average from ${tunedRes.spots} spots$spreadTxt$gpsNote$yawNote$trimNote$updatingLocNote",
                                "متوسط الغرفة المضبوط تلقائيًا من ${tunedRes.spots} أماكن$spreadTxt$gpsNote$yawNote$trimNote$updatingLocNote"), ORANGE, ORANGE_SOFT)
                }
                quality == Q.FAIR -> setStatus(t("Sensor calibration: High — estimate only (small disturbance here).",
                                                 "معايرة الحساس: عالية — تقدير فقط (يوجد تشويش بسيط هنا).") + gpsNote + yawNote + trimNote + updatingLocNote, ORANGE, ORANGE_SOFT)
                !strictGreenLive && radarSnap?.coaching == MagneticCleanlinessRadar.Coaching.MOVING_TOO_FAST ->
                    setStatus(t("Clean spot — hold phone steady to lock$gpsNote$yawNote$trimNote$updatingLocNote",
                                "مكان نظيف — ثبّت الهاتف للقفل$gpsNote$yawNote$trimNote$updatingLocNote"), GREEN, GREEN_SOFT, R.drawable.ic_target)
                !strictGreenLive && radarSnap?.coaching == MagneticCleanlinessRadar.Coaching.HOLD_STILL_TO_LOCK -> {
                    val lockPct = (radarSnap.lockProgress * 100f).roundToInt().coerceIn(0, 99)
                    setStatus(
                        if (lockPct > 0) t("Clean spot — locking ($lockPct%)…$gpsNote$yawNote$trimNote$updatingLocNote",
                                           "مكان نظيف — جارٍ القفل ($lockPct٪)…$gpsNote$yawNote$trimNote$updatingLocNote")
                        else t("Clean spot — hold still to lock…$gpsNote$yawNote$trimNote$updatingLocNote",
                               "مكان نظيف — اثبت للقفل…$gpsNote$yawNote$trimNote$updatingLocNote"),
                        GREEN, GREEN_SOFT, R.drawable.ic_target
                    )
                }
                !strictGreenLive -> setStatus(t("Sensor calibration: High — stabilizing heading…",
                                                "معايرة الحساس: عالية — جارٍ تثبيت الاتجاه…") + gpsNote + yawNote + trimNote + updatingLocNote, ORANGE, ORANGE_SOFT)
                else -> setStatus(t("Sensor calibration: High — compass locked", "معايرة الحساس: عالية — البوصلة دقيقة") + gpsNote + yawNote + trimNote + updatingLocNote, GREEN, GREEN_SOFT)
            }
        }
    }
}
