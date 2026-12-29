package com.aly.trueqibla

import kotlin.math.abs

/**
 * Pure-Kotlin compass clean-field locking engine:
 *  - 5-sample median magnetic field filter (immune to single-frame spikes, snaps immediately to clean fields).
 *  - Strict primary `GOOD` (`se < 0.07 && de < 4.0°`) plus corroborated `GOOD` (`se < 0.10 && de < 5.5°`
 *    ONLY when `magAccuracy == HIGH`, `fusedVsRaw < 2.0°`, AND `|turnRate| < 15°/s`).
 *  - Brief 2-sample / 120 ms glitch grace on `goodSince` so a transient frame never restarts the 300 ms lock timer,
 *    while sustained interference immediately clears `goodSince`.
 *  - `TYPE_ROTATION_VECTOR` `values[4]` heading accuracy corroboration between 15° and 25° (hard block > 25°).
 *  - Pure Earth-field clean-lock offset (ZERO indoor room-average blending into clean `GOOD` locks).
 */
class CompassLockEngine {

    enum class FieldQuality { UNKNOWN, GOOD, FAIR, BAD }

    companion object {
        const val ACCURACY_UNRELIABLE = 0
        const val ACCURACY_LOW = 1
        const val ACCURACY_MEDIUM = 2
        const val ACCURACY_HIGH = 3

        const val MEDIAN_WINDOW = 5
        const val GOOD_SETTLE_MS = 300L
        const val GLITCH_GRACE_SAMPLES = 2
        const val GLITCH_GRACE_MS = 120L
        const val DUAL_SENSOR_FRESHNESS_MS = 250L

        const val STRICT_SE_MAX = 0.07
        const val STRICT_DE_MAX = 4.0
        const val CORROB_SE_MAX = 0.10
        const val CORROB_DE_MAX = 5.5
        const val CORROB_FUSED_VS_RAW_MAX_DEG = 2.0
        const val CORROB_TURN_RATE_MAX_DPS = 15.0
        const val FAIR_SE_MAX = 0.15
        const val FAIR_DE_MAX = 8.0
        const val MIN_HORIZONTAL_STRENGTH_NT = 5000f

        const val ROT_ACC_STRICT_DEG = 15.0
        const val ROT_ACC_HARD_BLOCK_DEG = 25.0
        const val ROT_ACC_CORROB_FUSED_VS_RAW_MAX_DEG = 2.5

        const val MAX_FUSED_VS_RAW_STABLE_DEG = 10.0
        const val SPIKE_SE_THRESHOLD = 0.15

        /**
         * Strict zero-compromise dual-gate for a verified Green Qibla lock.
         *
         * NEVER lets magnetic magnitude cleanliness weaken Android's magnetometer calibration
         * requirement: ALL three conditions must hold simultaneously:
         *  1. Magnetometer accuracy == [ACCURACY_HIGH] (LOW or MEDIUM is NEVER Green)
         *  2. Magnetic field quality == [FieldQuality.GOOD] (magnitude & dip within Earth baseline)
         *  3. Heading stability == true (no active interference spike or fused-vs-raw divergence)
         */
        fun isStrictGreenLock(
            quality: FieldQuality,
            magAccuracy: Int,
            rotAccuracy: Int = ACCURACY_HIGH,
            headingStable: Boolean = true
        ): Boolean {
            return quality == FieldQuality.GOOD &&
                magAccuracy == ACCURACY_HIGH &&
                rotAccuracy >= ACCURACY_MEDIUM &&
                headingStable
        }

        /** True when no recent raw magnitude spike occurred and fused/raw magnetometer headings agree. */
        fun isHeadingStable(
            activeInterferenceSpike: Boolean,
            fusedVsRawDeg: Double
        ): Boolean {
            if (activeInterferenceSpike) return false
            return !fusedVsRawDeg.isFinite() || fusedVsRawDeg <= MAX_FUSED_VS_RAW_STABLE_DEG
        }

        fun evaluateQuality(
            se: Double,
            de: Double,
            horizontalStrengthNt: Float,
            magAccuracy: Int = ACCURACY_UNRELIABLE,
            fusedVsRawDeg: Double = Double.NaN,
            turnRateDegPerSec: Double = Double.POSITIVE_INFINITY
        ): FieldQuality {
            if (!se.isFinite() || !de.isFinite() || se < 0.0 || de < 0.0) return FieldQuality.UNKNOWN
            if (horizontalStrengthNt < MIN_HORIZONTAL_STRENGTH_NT) return FieldQuality.BAD
            if (se < STRICT_SE_MAX && de < STRICT_DE_MAX) return FieldQuality.GOOD
            val corroboratedGood = se < CORROB_SE_MAX && de < CORROB_DE_MAX &&
                magAccuracy == ACCURACY_HIGH &&
                fusedVsRawDeg.isFinite() && fusedVsRawDeg < CORROB_FUSED_VS_RAW_MAX_DEG &&
                turnRateDegPerSec.isFinite() && abs(turnRateDegPerSec) < CORROB_TURN_RATE_MAX_DPS
            if (corroboratedGood) return FieldQuality.GOOD
            if (se < FAIR_SE_MAX && de < FAIR_DE_MAX) return FieldQuality.FAIR
            return FieldQuality.BAD
        }

        /**
         * Resolves effective rotation-vector accuracy from `ev.accuracy` and optional `ev.values[4]`
         * (estimated heading accuracy in radians).
         *  - `<= 15°` (or unavailable `< 0`): keep [reportedRotAccuracy].
         *  - `> 25°`: always [ACCURACY_UNRELIABLE].
         *  - `(15°, 25°]`: allow [reportedRotAccuracy] ONLY when `magAccuracy >= MEDIUM`,
         *    field passes `GOOD`, and `fusedVsRaw <= 2.5°`; otherwise [ACCURACY_UNRELIABLE].
         */
        fun effectiveRotationAccuracy(
            reportedRotAccuracy: Int,
            headingAccuracyRad: Float?,
            magAccuracy: Int,
            fieldPassesGood: Boolean,
            fusedVsRawDeg: Double
        ): Int {
            if (headingAccuracyRad == null || !headingAccuracyRad.isFinite() || headingAccuracyRad < 0f) {
                return reportedRotAccuracy
            }
            val accDeg = Math.toDegrees(headingAccuracyRad.toDouble())
            if (accDeg <= ROT_ACC_STRICT_DEG) return reportedRotAccuracy
            if (accDeg > ROT_ACC_HARD_BLOCK_DEG) return ACCURACY_UNRELIABLE
            val corroborated = magAccuracy >= ACCURACY_MEDIUM &&
                fieldPassesGood &&
                fusedVsRawDeg.isFinite() && fusedVsRawDeg <= ROT_ACC_CORROB_FUSED_VS_RAW_MAX_DEG
            return if (corroborated) reportedRotAccuracy else ACCURACY_UNRELIABLE
        }

        /**
         * Clean `GOOD` locks always use the pure Earth-field / fused true heading offset with
         * ZERO blending from any indoor room-average estimate.
         */
        fun resolveCleanGoodOffset(measuredOffsetDeg: Double): Double = Astro.norm180(measuredOffsetDeg)

        /**
         * Allows a restored `SOURCE_GPS` snapshot (`locAtMs == 0L`) to remain usable immediately
         * on launch while a fresh live GPS fix is acquired in the background.
         */
        fun isLocationUsable(
            lat: Double,
            lon: Double,
            source: String,
            nowMs: Long,
            locAtMs: Long,
            restoredGpsSnapshot: Boolean,
            maxAgeMs: Long = Reliability.LOCATION_MAX_AGE_MS
        ): Boolean {
            if (!Reliability.coordinates(lat, lon)) return false
            if (source != QiblaStore.SOURCE_GPS) return true
            if (Reliability.fresh(nowMs, locAtMs, maxAgeMs)) return true
            return restoredGpsSnapshot && locAtMs == 0L
        }

        private fun median(buf: DoubleArray, count: Int): Double {
            if (count <= 0) return Double.NaN
            if (count == 1) return buf[0]
            val tmp = DoubleArray(count) { buf[it] }
            tmp.sort()
            return if (count % 2 == 1) {
                tmp[count / 2]
            } else {
                0.5 * (tmp[count / 2 - 1] + tmp[count / 2])
            }
        }
    }

    private val strengthBuf = DoubleArray(MEDIAN_WINDOW)
    private val dipBuf = DoubleArray(MEDIAN_WINDOW)
    private var sampleCount = 0
    private var sampleCursor = 0

    var filteredStrength: Double = Double.NaN
        private set
    var filteredDip: Double = Double.NaN
        private set

    var goodSince: Long = 0L
        private set
    private var glitchCount: Int = 0
    private var glitchSince: Long = 0L

    fun resetFieldSamples() {
        sampleCount = 0
        sampleCursor = 0
        filteredStrength = Double.NaN
        filteredDip = Double.NaN
    }

    fun resetLockState() {
        goodSince = 0L
        glitchCount = 0
        glitchSince = 0L
    }

    fun resetAll() {
        resetFieldSamples()
        resetLockState()
    }

    /** Adds a raw magnetometer magnitude (µT) and dip angle (°) to the 5-sample median filter. */
    fun pushFieldSample(strengthUt: Double, dipDeg: Double) {
        if (!strengthUt.isFinite() || !dipDeg.isFinite() || strengthUt < 1.0) return
        strengthBuf[sampleCursor] = strengthUt
        dipBuf[sampleCursor] = dipDeg
        sampleCursor = (sampleCursor + 1) % MEDIAN_WINDOW
        if (sampleCount < MEDIAN_WINDOW) sampleCount++
        filteredStrength = median(strengthBuf, sampleCount)
        filteredDip = median(dipBuf, sampleCount)
    }

    /** Returns `(fractionalStrengthError, dipErrorDeg)` from the median-filtered magnetic field. */
    fun fieldError(expectedStrengthUt: Double, expectedDipDeg: Double): Pair<Double, Double>? {
        if (sampleCount == 0 || !filteredStrength.isFinite() || !filteredDip.isFinite()) return null
        if (!expectedStrengthUt.isFinite() || expectedStrengthUt <= 0.0 || !expectedDipDeg.isFinite()) return null
        val se = abs(filteredStrength - expectedStrengthUt) / expectedStrengthUt
        val de = abs(filteredDip - expectedDipDeg)
        return Pair(se, de)
    }

    /** Progress fraction in [0f, 1f] for the clean-field settle timer (`GOOD_SETTLE_MS`). */
    fun goodLockProgress(nowMs: Long): Float {
        if (goodSince == 0L || nowMs < goodSince) return 0f
        return ((nowMs - goodSince).toFloat() / GOOD_SETTLE_MS.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Advances the clean-field `GOOD` lock settling timer with a brief 2-sample / 120 ms glitch grace.
     * Returns `true` only when the current frame IS `GOOD && calibrated` AND `nowMs - goodSince > 300 ms`.
     */
    fun updateGoodLock(isGoodAndCalibrated: Boolean, nowMs: Long): Boolean {
        if (isGoodAndCalibrated) {
            if (goodSince == 0L) goodSince = nowMs
            glitchCount = 0
            glitchSince = 0L
            return nowMs - goodSince > GOOD_SETTLE_MS
        }
        if (goodSince != 0L) {
            if (glitchCount == 0) glitchSince = nowMs
            glitchCount++
            if (glitchCount > GLITCH_GRACE_SAMPLES || nowMs - glitchSince > GLITCH_GRACE_MS) {
                resetLockState()
            }
        }
        return false
    }
}
