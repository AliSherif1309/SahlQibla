package com.aly.trueqibla

import kotlin.math.abs

/**
 * Live "Hot / Cold" Magnetic Cleanliness Radar & Short-Term Verified-Green Gyro Hold.
 *
 * CRITICAL ACCURACY RULE:
 *  - Never loosens or bypasses [CompassLockEngine] strict Green-lock thresholds.
 *  - Only reports [Level.CLEAN] / [Coaching.VERIFIED] when strict Green criteria are genuinely met.
 *  - Computes EMA-smoothed interference delta `|measuredUt - expectedUt|` and compares against ~0.5 s ago
 *    so the user gets immediate hot/cold coaching while stepping away from metal or magnets.
 */
class MagneticCleanlinessRadar {

    enum class Level { CLEAN, MODERATE, STRONG }

    enum class Trend { DROPPING, CLOSER, NEUTRAL }

    enum class Coaching {
        VERIFIED,
        CALIBRATE_NEEDED,
        DIP_DISTORTION,
        HOLD_STILL_TO_LOCK,
        MOVING_TOO_FAST,
        DROPPING,
        CLOSER,
        MOVE_AWAY
    }

    data class Snapshot(
        val measuredUt: Float,
        val expectedUt: Float,
        val deltaUt: Float,
        val trendUt: Float,
        val level: Level,
        val trend: Trend,
        val coaching: Coaching,
        val cleanlinessFraction: Float,
        val dipErrorDeg: Double = Double.NaN,
        val lockProgress: Float = 0f
    )

    companion object {
        const val DEFAULT_EXPECTED_UT = 44f
        const val EMA_ALPHA = 0.28f
        const val TREND_WINDOW_MS = 500L
        const val TREND_MIN_SPAN_MS = 300L
        const val TREND_MAX_HISTORY_MS = 1_500L
        const val TREND_THRESHOLD_UT = 1.2f
        const val CLEAN_BASELINE_DELTA_UT = 4.0f
        const val MODERATE_DELTA_MAX_UT = 10.0f
        const val MAX_METER_DELTA_UT = 25.0f

        /**
         * Resolves expected Earth geomagnetic field strength in microteslas (µT) from Android's
         * `GeomagneticField.fieldStrength` (which is reported in nanoteslas), falling back to
         * [DEFAULT_EXPECTED_UT] (44 µT) whenever location or model data is unavailable.
         */
        fun expectedFieldUt(geomagneticFieldStrengthNt: Float?): Float {
            if (geomagneticFieldStrengthNt == null || !geomagneticFieldStrengthNt.isFinite() || geomagneticFieldStrengthNt <= 1000f) {
                return DEFAULT_EXPECTED_UT
            }
            return geomagneticFieldStrengthNt / 1000f
        }

        fun classifyTrend(deltaNowUt: Float, deltaPrevUt: Float): Trend {
            if (!deltaNowUt.isFinite() || !deltaPrevUt.isFinite()) return Trend.NEUTRAL
            val diff = deltaNowUt - deltaPrevUt
            return when {
                diff < -TREND_THRESHOLD_UT -> Trend.DROPPING
                diff > TREND_THRESHOLD_UT -> Trend.CLOSER
                else -> Trend.NEUTRAL
            }
        }
    }

    private data class DeltaPoint(val atMs: Long, val deltaUt: Float)

    private val history = ArrayDeque<DeltaPoint>()
    private var smoothedDeltaUt: Float = Float.NaN
    var lastSnapshot: Snapshot? = null
        private set

    fun reset() {
        history.clear()
        smoothedDeltaUt = Float.NaN
        lastSnapshot = null
    }

    /**
     * Feeds a raw magnetic field magnitude [measuredUt] (µT) against [expectedUt] (µT),
     * along with the strict Green-lock verdict [strictGreenVerified] from [CompassLockEngine].
     *
     * Note: [strictGreenVerified] is the sole authority for [Level.CLEAN] / [Coaching.VERIFIED].
     * Interfered readings can NEVER produce a false Green/Verified state.
     */
    fun update(
        measuredUt: Float,
        expectedUt: Float,
        strictGreenVerified: Boolean,
        nowMs: Long
    ): Snapshot? = update(
        measuredUt = measuredUt,
        expectedUt = expectedUt,
        strictGreenVerified = strictGreenVerified,
        nowMs = nowMs,
        dipErrorDeg = Double.NaN,
        magAccuracy = CompassLockEngine.ACCURACY_UNRELIABLE
    )

    /**
     * Dip-aware overload: distinguishes vertical floor/ceiling rebar dip distortion
     * ([Coaching.DIP_DISTORTION]) from sensor calibration need ([Coaching.CALIBRATE_NEEDED])
     * when field magnitude is near baseline (`deltaUt < 4 µT`) yet [strictGreenVerified] is false.
     */
    fun update(
        measuredUt: Float,
        expectedUt: Float,
        strictGreenVerified: Boolean,
        nowMs: Long,
        dipErrorDeg: Double,
        magAccuracy: Int,
        rawFieldClean: Boolean = false,
        movingTooFast: Boolean = false,
        lockProgress: Float = 0f
    ): Snapshot? {
        if (!measuredUt.isFinite() || measuredUt < 1f) return lastSnapshot
        val safeExpected = if (expectedUt.isFinite() && expectedUt > 1f) expectedUt else DEFAULT_EXPECTED_UT
        val rawDelta = abs(measuredUt - safeExpected)
        smoothedDeltaUt = if (smoothedDeltaUt.isNaN()) {
            rawDelta
        } else {
            smoothedDeltaUt + EMA_ALPHA * (rawDelta - smoothedDeltaUt)
        }

        history.addLast(DeltaPoint(nowMs, smoothedDeltaUt))
        while (history.isNotEmpty() && nowMs - history.first().atMs > TREND_MAX_HISTORY_MS) {
            history.removeFirst()
        }

        val targetPrevMs = nowMs - TREND_WINDOW_MS
        var refPoint: DeltaPoint? = null
        var bestDist = Long.MAX_VALUE
        for (pt in history) {
            val age = nowMs - pt.atMs
            if (age < TREND_MIN_SPAN_MS) continue
            val dist = abs(pt.atMs - targetPrevMs)
            if (dist < bestDist) {
                bestDist = dist
                refPoint = pt
            }
        }

        val trendUt = if (refPoint != null) smoothedDeltaUt - refPoint.deltaUt else 0f
        val trend = if (refPoint != null) classifyTrend(smoothedDeltaUt, refPoint.deltaUt) else Trend.NEUTRAL

        val strongDip = dipErrorDeg.isFinite() && dipErrorDeg >= CompassLockEngine.FAIR_DE_MAX
        val dipBlocker = !strictGreenVerified &&
            smoothedDeltaUt < CLEAN_BASELINE_DELTA_UT &&
            magAccuracy == CompassLockEngine.ACCURACY_HIGH &&
            dipErrorDeg.isFinite() && dipErrorDeg >= CompassLockEngine.STRICT_DE_MAX
        val cleanPocketNow = rawFieldClean || (smoothedDeltaUt < CLEAN_BASELINE_DELTA_UT && !strongDip && !dipBlocker)
        val clampedProgress = lockProgress.coerceIn(0f, 1f)

        val coaching = when {
            strictGreenVerified -> Coaching.VERIFIED
            magAccuracy != CompassLockEngine.ACCURACY_HIGH && cleanPocketNow -> Coaching.CALIBRATE_NEEDED
            movingTooFast && cleanPocketNow -> Coaching.MOVING_TOO_FAST
            rawFieldClean && !dipBlocker -> Coaching.HOLD_STILL_TO_LOCK
            dipBlocker -> Coaching.DIP_DISTORTION
            smoothedDeltaUt < CLEAN_BASELINE_DELTA_UT && trend == Trend.NEUTRAL -> Coaching.CALIBRATE_NEEDED
            trend == Trend.DROPPING -> Coaching.DROPPING
            trend == Trend.CLOSER -> Coaching.CLOSER
            else -> Coaching.MOVE_AWAY
        }

        val level = when {
            strictGreenVerified -> Level.CLEAN
            coaching == Coaching.HOLD_STILL_TO_LOCK || coaching == Coaching.MOVING_TOO_FAST -> Level.MODERATE
            smoothedDeltaUt < MODERATE_DELTA_MAX_UT && !strongDip -> Level.MODERATE
            else -> Level.STRONG
        }

        // Cleanliness bar fraction: 1.0 when verified clean; otherwise mapped strictly below 0.85
        // so an unverified reading never visually looks 100% clean.
        val magClean = (1f - (smoothedDeltaUt / MAX_METER_DELTA_UT)).coerceIn(0.05f, 0.78f)
        val dipClean = if (dipErrorDeg.isFinite()) {
            (1f - (dipErrorDeg.toFloat() / 16f)).coerceIn(0.05f, 0.78f)
        } else 1f
        val cleanlinessFraction = when {
            strictGreenVerified -> (1f - (smoothedDeltaUt / MAX_METER_DELTA_UT) * 0.25f).coerceIn(0.85f, 1f)
            coaching == Coaching.HOLD_STILL_TO_LOCK || coaching == Coaching.MOVING_TOO_FAST ->
                (0.55f + 0.28f * clampedProgress).coerceIn(0.55f, 0.83f)
            else -> kotlin.math.min(magClean, dipClean)
        }

        val snap = Snapshot(
            measuredUt = measuredUt,
            expectedUt = safeExpected,
            deltaUt = smoothedDeltaUt,
            trendUt = trendUt,
            level = level,
            trend = trend,
            coaching = coaching,
            cleanlinessFraction = cleanlinessFraction,
            dipErrorDeg = dipErrorDeg,
            lockProgress = if (strictGreenVerified) 1f else clampedProgress
        )
        lastSnapshot = snap
        return snap
    }
}

/**
 * Short-term gyroscope hold that activates ONLY after a genuine, strict Green compass lock
 * (`SENSOR_STATUS_ACCURACY_HIGH` + clean Earth field + stable heading).
 *
 * Safeguards:
 *  1. NEVER anchors before [CompassLockEngine.ACCURACY_HIGH] and [strictGreenVerified] are confirmed.
 *  2. Immediately invalidates ([State.INVALIDATED_CALIBRATION]) if magnetometer accuracy drops below
 *     [CompassLockEngine.ACCURACY_HIGH] — never masks calibration loss as Green.
 *  3. Immediately resyncs/disables ([State.RESYNCED_DIVERGENCE]) if the held gyro heading diverges
 *     by more than [MAX_DIVERGENCE_DEG] (3°) from a clean [CompassLockEngine.ACCURACY_HIGH] magnetometer
 *     reading, preventing stale offsets across heading changes.
 *  4. Expires after [HOLD_DURATION_MS] (~12 s) or immediately invalidates when strong distortion
 *     (`deltaUt >= SEVERE_DISTORTION_DELTA_UT`) persists for [SEVERE_DISTORTION_PERSIST_MS].
 */
class VerifiedGreenGyroHold {

    enum class State {
        INACTIVE,
        LIVE_GREEN,
        GYRO_HOLDING,
        EXPIRED,
        INVALIDATED_DISTORTION,
        INVALIDATED_CALIBRATION,
        RESYNCED_DIVERGENCE
    }

    data class Status(
        val state: State,
        val headingDeg: Double?,
        val remainingMs: Long
    ) {
        val isGreenTrustworthy: Boolean
            get() = state == State.LIVE_GREEN || state == State.GYRO_HOLDING
    }

    companion object {
        const val HOLD_DURATION_MS = 12_000L
        const val SEVERE_DISTORTION_DELTA_UT = 18.0f
        const val SEVERE_DISTORTION_PERSIST_MS = 2_500L
        const val MAX_DIVERGENCE_DEG = 3.0

        /**
         * Resolves true heading from clockwise-positive [gyroHeadingDeg] and [lockedOffsetDeg]
         * (`trueHeading - gyroHeading`). A clockwise rotation `+Δθ` increases heading by `+Δθ`.
         */
        fun computeHeldHeading(gyroHeadingDeg: Double, lockedOffsetDeg: Double): Double =
            Astro.norm360(gyroHeadingDeg + lockedOffsetDeg)
    }

    private var lockedOffsetDeg: Double? = null
    private var lastGreenAtMs: Long = 0L
    private var severeDistortionSinceMs: Long = 0L
    var state: State = State.INACTIVE
        private set

    fun reset() {
        lockedOffsetDeg = null
        lastGreenAtMs = 0L
        severeDistortionSinceMs = 0L
        state = State.INACTIVE
    }

    /**
     * Records a genuinely verified strict Green lock (`trueHeading - gyroHeading`).
     * Strictly refuses to anchor unless [strictGreenVerified] is true AND
     * [magAccuracy] == [CompassLockEngine.ACCURACY_HIGH].
     */
    fun onVerifiedGreen(
        offsetDeg: Double,
        gyroHeadingDeg: Double,
        nowMs: Long,
        magAccuracy: Int = CompassLockEngine.ACCURACY_HIGH,
        strictGreenVerified: Boolean = true
    ): Status {
        if (!strictGreenVerified || magAccuracy != CompassLockEngine.ACCURACY_HIGH) {
            lockedOffsetDeg = null
            lastGreenAtMs = 0L
            severeDistortionSinceMs = 0L
            state = State.INACTIVE
            return Status(State.INACTIVE, null, 0L)
        }
        if (!offsetDeg.isFinite() || !gyroHeadingDeg.isFinite()) {
            return Status(state, null, 0L)
        }
        lockedOffsetDeg = Astro.norm180(offsetDeg)
        lastGreenAtMs = nowMs
        severeDistortionSinceMs = 0L
        state = State.LIVE_GREEN
        return Status(
            state = State.LIVE_GREEN,
            headingDeg = computeHeldHeading(gyroHeadingDeg, lockedOffsetDeg!!),
            remainingMs = HOLD_DURATION_MS
        )
    }

    /**
     * Checks whether the held gyro heading has diverged by more than [MAX_DIVERGENCE_DEG] (3°)
     * from a clean [CompassLockEngine.ACCURACY_HIGH] magnetometer true heading.
     * If so, immediately clears the stale hold and returns `true` so the caller resyncs immediately.
     */
    fun checkDivergence(
        cleanHighAccTrueHeadingDeg: Double?,
        gyroHeadingDeg: Double?,
        isCleanHighAcc: Boolean
    ): Boolean {
        val off = lockedOffsetDeg ?: return false
        if (!isCleanHighAcc || cleanHighAccTrueHeadingDeg == null || gyroHeadingDeg == null ||
            !cleanHighAccTrueHeadingDeg.isFinite() || !gyroHeadingDeg.isFinite()) {
            return false
        }
        val heldHeading = computeHeldHeading(gyroHeadingDeg, off)
        val divergence = abs(Astro.norm180(cleanHighAccTrueHeadingDeg - heldHeading))
        if (divergence > MAX_DIVERGENCE_DEG) {
            lockedOffsetDeg = null
            lastGreenAtMs = 0L
            severeDistortionSinceMs = 0L
            state = State.RESYNCED_DIVERGENCE
            return true
        }
        return false
    }

    /**
     * Evaluates whether a previously verified strict Green lock can be held smoothly on the
     * gyroscope during a brief interruption, or must expire / invalidate for re-verification.
     */
    fun onNonGreenFrame(
        gyroHeadingDeg: Double?,
        deltaUt: Float,
        nowMs: Long,
        magAccuracy: Int = CompassLockEngine.ACCURACY_HIGH
    ): Status {
        val off = lockedOffsetDeg
        if (off == null || lastGreenAtMs == 0L) {
            state = State.INACTIVE
            return Status(State.INACTIVE, null, 0L)
        }

        if (magAccuracy != CompassLockEngine.ACCURACY_HIGH) {
            lockedOffsetDeg = null
            lastGreenAtMs = 0L
            severeDistortionSinceMs = 0L
            state = State.INVALIDATED_CALIBRATION
            return Status(State.INVALIDATED_CALIBRATION, null, 0L)
        }

        val elapsed = nowMs - lastGreenAtMs
        if (elapsed < 0L || elapsed > HOLD_DURATION_MS) {
            lockedOffsetDeg = null
            lastGreenAtMs = 0L
            severeDistortionSinceMs = 0L
            state = State.EXPIRED
            return Status(State.EXPIRED, null, 0L)
        }

        if (deltaUt.isFinite() && deltaUt >= SEVERE_DISTORTION_DELTA_UT) {
            if (severeDistortionSinceMs == 0L) {
                severeDistortionSinceMs = nowMs
            } else if (nowMs - severeDistortionSinceMs >= SEVERE_DISTORTION_PERSIST_MS) {
                lockedOffsetDeg = null
                lastGreenAtMs = 0L
                severeDistortionSinceMs = 0L
                state = State.INVALIDATED_DISTORTION
                return Status(State.INVALIDATED_DISTORTION, null, 0L)
            }
        } else {
            severeDistortionSinceMs = 0L
        }

        if (gyroHeadingDeg == null || !gyroHeadingDeg.isFinite()) {
            return Status(State.INACTIVE, null, 0L)
        }

        state = State.GYRO_HOLDING
        return Status(
            state = State.GYRO_HOLDING,
            headingDeg = computeHeldHeading(gyroHeadingDeg, off),
            remainingMs = (HOLD_DURATION_MS - elapsed).coerceAtLeast(0L)
        )
    }
}
