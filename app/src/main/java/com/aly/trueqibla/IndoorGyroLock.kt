package com.aly.trueqibla

import kotlin.math.abs

/**
 * Magnet-free indoor gyroscope lock supporting two zero-compromise true-north anchors:
 *
 *  1. [Source.CARRY_GREEN]: Anchored STRICTLY from a genuine verified Green compass lock
 *     (`isStrictGreenLock == true` and settled) at a clean spot (window, doorway, balcony),
 *     then carried indoors up to 90 s on `TYPE_GAME_ROTATION_VECTOR` completely immune to
 *     steel rebar, doorframes, or magnetometer accuracy drops.
 *  2. [Source.MAP_WALL]: Anchored directly to the true geographic azimuth of a building wall
 *     aligned on the Satellite/Street map (`mapBearingDeg`), holding up to 120 s with ZERO
 *     magnetometer involvement and ZERO magnetic declination — works 24/7 day or night even
 *     in magnetically shielded basements or high-rise concrete towers.
 *
 * Integrity safeguards (zero accuracy compromise):
 *  - Rejects sensor gaps (> 600 ms), violent shakes/spins (> 240°/s), and upside-down flips
 *    (`upZ < -0.5`), while tolerating normal walking tilt while carrying the phone.
 *  - Tracks a conservative live gyroscope drift bound (`estimatedDriftDeg`) from elapsed time
 *    and cumulative yaw rotation so the user always sees their true accuracy margin.
 *  - For [Source.CARRY_GREEN], cross-checks against any subsequent settled strict Green spot
 *    and invalidates immediately if divergence exceeds [CLEAN_DIVERGENCE_INVALIDATE_DEG] (8°).
 */
class IndoorGyroLock {

    enum class Source {
        NONE,
        CARRY_GREEN,
        MAP_WALL
    }

    enum class State {
        INACTIVE,
        ACTIVE,
        EXPIRED,
        INVALIDATED_SENSOR_GAP,
        INVALIDATED_MOTION,
        INVALIDATED_FLIP,
        INVALIDATED_DIVERGENCE
    }

    data class Status(
        val state: State,
        val source: Source,
        val headingDeg: Double?,
        val remainingMs: Long,
        val estimatedDriftDeg: Double
    ) {
        val isActive: Boolean
            get() = state == State.ACTIVE && source != Source.NONE
    }

    companion object {
        const val CARRY_DURATION_MS = 90_000L
        const val WALL_DURATION_MS = 120_000L
        const val MAX_SENSOR_GAP_MS = 600L
        const val MAX_SPIN_RATE_DPS = 240.0
        const val MIN_UP_Z_FOR_CARRY = -0.5f
        const val CLEAN_DIVERGENCE_INVALIDATE_DEG = 8.0
        const val BASE_DRIFT_DEG = 0.5
        const val DRIFT_DEG_PER_SEC = 0.035
        const val DRIFT_DEG_PER_TURN_DEG = 0.006
        const val MAX_REPORTED_DRIFT_DEG = 8.0

        /**
         * Computes the signed gyro offset (`wallTrueAzimuth - gyroHeading`) for a building wall
         * aligned on the map. Zero magnetic declination is applied because map North is True North.
         */
        fun wallAnchorOffset(wallTrueAzimuthDeg: Double, gyroHeadingDeg: Double): Double? =
            Reliability.skyCalibrationOffset(wallTrueAzimuthDeg, gyroHeadingDeg)

        /**
         * Signed angle from the wall-facing direction (`wallTrueAzimuthDeg`) to the Qibla bearing.
         * Positive = Qibla is to the right of the wall; negative = to the left.
         */
        fun wallRelativeQiblaDeg(qiblaBearingDeg: Double, wallTrueAzimuthDeg: Double): Double {
            if (!qiblaBearingDeg.isFinite() || !wallTrueAzimuthDeg.isFinite()) return Double.NaN
            return Astro.norm180(qiblaBearingDeg - wallTrueAzimuthDeg)
        }
    }

    var source: Source = Source.NONE
        private set
    var state: State = State.INACTIVE
        private set

    private var lockedOffsetDeg: Double? = null
    private var anchorAtMs: Long = 0L
    private var maxDurationMs: Long = 0L
    private var lastGyroAtMs: Long = 0L
    private var lastGyroHeadingDeg: Double = Double.NaN
    private var cumulativeTurnDeg: Double = 0.0

    fun reset() {
        source = Source.NONE
        state = State.INACTIVE
        lockedOffsetDeg = null
        anchorAtMs = 0L
        maxDurationMs = 0L
        lastGyroAtMs = 0L
        lastGyroHeadingDeg = Double.NaN
        cumulativeTurnDeg = 0.0
    }

    /**
     * Activates a Carry-In Gyro Lock from a genuinely verified, settled strict Green lock.
     * Strictly refuses to activate unless [strictGreenVerified] is true, [settled] is true,
     * and [magAccuracy] == [CompassLockEngine.ACCURACY_HIGH].
     */
    fun anchorFromVerifiedGreen(
        verifiedTrueHeadingDeg: Double,
        gyroHeadingDeg: Double,
        nowMs: Long,
        magAccuracy: Int,
        strictGreenVerified: Boolean,
        settled: Boolean
    ): Status {
        if (!strictGreenVerified || !settled || magAccuracy != CompassLockEngine.ACCURACY_HIGH) {
            return currentInactiveStatus()
        }
        if (!verifiedTrueHeadingDeg.isFinite() || !gyroHeadingDeg.isFinite()) {
            return currentInactiveStatus()
        }
        val off = Astro.norm180(verifiedTrueHeadingDeg - gyroHeadingDeg)
        return activate(Source.CARRY_GREEN, off, gyroHeadingDeg, nowMs, CARRY_DURATION_MS)
    }

    /**
     * Activates a Map Wall Gyro Lock directly against the true geographic azimuth of a wall
     * aligned on the Satellite/Street map. Requires zero magnetometer involvement.
     */
    fun anchorFromMapWall(
        wallTrueAzimuthDeg: Double,
        gyroHeadingDeg: Double,
        nowMs: Long
    ): Status {
        val off = wallAnchorOffset(wallTrueAzimuthDeg, gyroHeadingDeg) ?: return currentInactiveStatus()
        return activate(Source.MAP_WALL, off, gyroHeadingDeg, nowMs, WALL_DURATION_MS)
    }

    private fun activate(
        src: Source,
        offsetDeg: Double,
        gyroHeadingDeg: Double,
        nowMs: Long,
        durationMs: Long
    ): Status {
        source = src
        state = State.ACTIVE
        lockedOffsetDeg = Astro.norm180(offsetDeg)
        anchorAtMs = nowMs
        maxDurationMs = durationMs
        lastGyroAtMs = nowMs
        lastGyroHeadingDeg = gyroHeadingDeg
        cumulativeTurnDeg = 0.0
        return Status(
            state = State.ACTIVE,
            source = src,
            headingDeg = Astro.norm360(gyroHeadingDeg + lockedOffsetDeg!!),
            remainingMs = durationMs,
            estimatedDriftDeg = BASE_DRIFT_DEG
        )
    }

    /**
     * Updates gyro integrity on every `TYPE_GAME_ROTATION_VECTOR` frame.
     * Tolerates normal walking tilt (`gyroHeadingDeg == null` temporarily) as long as
     * the sensor stream stays fresh, motion is not violent, and the phone is not flipped upside-down.
     */
    fun onGyroFrame(
        gyroHeadingDeg: Double?,
        upZ: Float,
        turnRateDegPerSec: Double,
        nowMs: Long
    ): Status {
        val off = lockedOffsetDeg
        if (state != State.ACTIVE || off == null || source == Source.NONE) {
            return currentInactiveStatus()
        }

        val elapsed = nowMs - anchorAtMs
        if (elapsed < 0L || elapsed > maxDurationMs) {
            return invalidate(State.EXPIRED)
        }

        if (lastGyroAtMs > 0L && nowMs - lastGyroAtMs > MAX_SENSOR_GAP_MS) {
            return invalidate(State.INVALIDATED_SENSOR_GAP)
        }

        if (upZ.isFinite() && upZ < MIN_UP_Z_FOR_CARRY) {
            return invalidate(State.INVALIDATED_FLIP)
        }

        if (turnRateDegPerSec.isFinite() && abs(turnRateDegPerSec) > MAX_SPIN_RATE_DPS) {
            return invalidate(State.INVALIDATED_MOTION)
        }

        lastGyroAtMs = nowMs
        if (gyroHeadingDeg != null && gyroHeadingDeg.isFinite()) {
            if (lastGyroHeadingDeg.isFinite()) {
                cumulativeTurnDeg += abs(Astro.norm180(gyroHeadingDeg - lastGyroHeadingDeg))
            }
            lastGyroHeadingDeg = gyroHeadingDeg
        }

        val heading = if (gyroHeadingDeg != null && gyroHeadingDeg.isFinite()) {
            Astro.norm360(gyroHeadingDeg + off)
        } else null

        return Status(
            state = State.ACTIVE,
            source = source,
            headingDeg = heading,
            remainingMs = (maxDurationMs - elapsed).coerceAtLeast(0L),
            estimatedDriftDeg = computeDriftDeg(elapsed)
        )
    }

    /**
     * Evaluates the current lock status at render time [nowMs] without advancing sensor state.
     */
    fun peek(gyroHeadingDeg: Double?, nowMs: Long): Status {
        val off = lockedOffsetDeg
        if (state != State.ACTIVE || off == null || source == Source.NONE) {
            return currentInactiveStatus()
        }
        val elapsed = nowMs - anchorAtMs
        if (elapsed < 0L || elapsed > maxDurationMs) {
            return invalidate(State.EXPIRED)
        }
        if (lastGyroAtMs > 0L && nowMs - lastGyroAtMs > MAX_SENSOR_GAP_MS) {
            return invalidate(State.INVALIDATED_SENSOR_GAP)
        }
        val heading = if (gyroHeadingDeg != null && gyroHeadingDeg.isFinite()) {
            Astro.norm360(gyroHeadingDeg + off)
        } else null
        return Status(
            state = State.ACTIVE,
            source = source,
            headingDeg = heading,
            remainingMs = (maxDurationMs - elapsed).coerceAtLeast(0L),
            estimatedDriftDeg = computeDriftDeg(elapsed)
        )
    }

    enum class CleanFieldCheck {
        NO_ACTION,
        REFRESHED_LIVE,
        INVALIDATED_DIVERGENCE
    }

    /**
     * Cross-checks an active [Source.CARRY_GREEN] lock whenever the user enters a settled,
     * genuinely clean strict Green field:
     *  - Divergence `> 8°`: invalidates immediately ([CleanFieldCheck.INVALIDATED_DIVERGENCE]).
     *  - Agreement `<= 8°`: signals caller to return smoothly to live strict Green ([CleanFieldCheck.REFRESHED_LIVE]).
     *  - Never runs for [Source.MAP_WALL] because Map Wall lock is strictly magnet-free.
     */
    fun checkSettledCleanGreen(
        cleanTrueHeadingDeg: Double?,
        gyroHeadingDeg: Double?,
        isSettledStrictGreen: Boolean
    ): CleanFieldCheck {
        val off = lockedOffsetDeg ?: return CleanFieldCheck.NO_ACTION
        if (state != State.ACTIVE || source != Source.CARRY_GREEN) return CleanFieldCheck.NO_ACTION
        if (!isSettledStrictGreen || cleanTrueHeadingDeg == null || gyroHeadingDeg == null ||
            !cleanTrueHeadingDeg.isFinite() || !gyroHeadingDeg.isFinite()) {
            return CleanFieldCheck.NO_ACTION
        }
        val held = Astro.norm360(gyroHeadingDeg + off)
        val div = abs(Astro.norm180(cleanTrueHeadingDeg - held))
        if (div > CLEAN_DIVERGENCE_INVALIDATE_DEG) {
            invalidate(State.INVALIDATED_DIVERGENCE)
            return CleanFieldCheck.INVALIDATED_DIVERGENCE
        }
        return CleanFieldCheck.REFRESHED_LIVE
    }

    fun crossCheckWithSettledCleanGreen(
        cleanTrueHeadingDeg: Double?,
        gyroHeadingDeg: Double?,
        isSettledStrictGreen: Boolean
    ): Boolean = checkSettledCleanGreen(cleanTrueHeadingDeg, gyroHeadingDeg, isSettledStrictGreen) ==
        CleanFieldCheck.INVALIDATED_DIVERGENCE

    private fun computeDriftDeg(elapsedMs: Long): Double {
        val sec = (elapsedMs.coerceAtLeast(0L)) / 1000.0
        val drift = BASE_DRIFT_DEG + sec * DRIFT_DEG_PER_SEC + cumulativeTurnDeg * DRIFT_DEG_PER_TURN_DEG
        return drift.coerceIn(BASE_DRIFT_DEG, MAX_REPORTED_DRIFT_DEG)
    }

    private fun invalidate(reason: State): Status {
        val prevSource = source
        source = Source.NONE
        state = reason
        lockedOffsetDeg = null
        anchorAtMs = 0L
        maxDurationMs = 0L
        lastGyroAtMs = 0L
        lastGyroHeadingDeg = Double.NaN
        cumulativeTurnDeg = 0.0
        return Status(
            state = reason,
            source = prevSource,
            headingDeg = null,
            remainingMs = 0L,
            estimatedDriftDeg = 0.0
        )
    }

    private fun currentInactiveStatus() = Status(
        state = state,
        source = Source.NONE,
        headingDeg = null,
        remainingMs = 0L,
        estimatedDriftDeg = 0.0
    )
}
