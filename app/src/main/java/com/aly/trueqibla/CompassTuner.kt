package com.aly.trueqibla

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Fallback rhythmic walking-cadence step detector used ONLY when hardware
 * `TYPE_STEP_DETECTOR` / `TYPE_STEP_COUNTER` is unavailable.
 *
 * Rejects stationary jitter, hand tremor, and isolated single bumps by requiring
 * alternating peak (>= 1.65 m/s²) and valley (<= 0.65 m/s²) cycles at human walking
 * cadence (320–1200 ms) with at least 2 consecutive cadence-valid peaks before emitting steps.
 */
class StepEnergyGate {
    companion object {
        const val PEAK_THRESHOLD_MS2 = 1.65
        const val VALLEY_THRESHOLD_MS2 = 0.65
        const val MIN_STEP_INTERVAL_MS = 320L
        const val MAX_STEP_INTERVAL_MS = 1_200L
    }

    private var inPeak = false
    private var lastPeakAt = 0L
    private var boutPeaks = 0

    fun reset() {
        inPeak = false
        lastPeakAt = 0L
        boutPeaks = 0
    }

    /** Feeds linear acceleration magnitude [accelMagMs2] at [nowMs]. Returns confirmed real steps (0, 1, or 2). */
    fun onLinearAccel(accelMagMs2: Double, nowMs: Long): Int {
        if (!accelMagMs2.isFinite() || accelMagMs2 < 0.0) return 0
        if (!inPeak && accelMagMs2 >= PEAK_THRESHOLD_MS2) {
            inPeak = true
            val dt = if (lastPeakAt == 0L) Long.MAX_VALUE else nowMs - lastPeakAt
            if (dt < MIN_STEP_INTERVAL_MS) return 0
            lastPeakAt = nowMs
            return if (dt in MIN_STEP_INTERVAL_MS..MAX_STEP_INTERVAL_MS) {
                boutPeaks++
                when (boutPeaks) {
                    2 -> 2 // First confirmed walking bout: emit both steps
                    else -> if (boutPeaks > 2) 1 else 0
                }
            } else {
                // Start of a new potential walking bout; wait for a second rhythmic step before emitting
                boutPeaks = 1
                0
            }
        } else if (inPeak && accelMagMs2 <= VALLEY_THRESHOLD_MS2) {
            inPeak = false
        }
        return 0
    }
}

/**
 * Pure-Kotlin automatic indoor compass fine-tuning engine.
 *
 * Combines:
 * 1. Stillness-weighted sampling (downweights readings during fast turns where ROTATION_VECTOR lags).
 * 2. Strict magnetic quality gate (>= 65% Earth-field match; distorted/interfered readings are strictly rejected).
 * 3. Strict physical movement gate (requires >= 4 real steps + minimum dwell/cooldown to advance spots;
 *    standing still never advances past 1 spot and never locks a multi-spot room average).
 * 4. Strict Sun Calibration precedence (completely disabled and zeroed while Sun/Sky calibration is active).
 * 5. Yaw-sector hard-iron bias cancellation & detection (when turning across >= 120°, opposing yaw
 *    sectors cancel first-order phone-body/case hard-iron bias and flag > 8° sinusoidal wobble).
 * 6. Robust Huber-IRLS circular consensus across spots (automatically rejects single outlier spots
 *    near steel furniture/rebar).
 */
class CompassTuner {

    companion object {
        const val BUCKET_WINDOW_MS = 600L
        const val BUCKET_MAX_AGE_MS = 90_000L
        const val MAX_BUCKETS = 48
        const val TARGET_SPOTS = 3
        const val MIN_STEPS_PER_SPOT = 4
        const val MIN_SPOT_COOLDOWN_MS = 3_000L
        const val MIN_EARTH_FIELD_MATCH = 0.65
        const val CLEAN_FIELD_BYPASS_MATCH = 0.75
        const val READY_STD_ERR_3_SPOTS = 4.5
        const val READY_STD_ERR_4_PLUS = 5.5
        const val HUBER_DELTA_DEG = 6.0
        const val YAW_SECTORS = 8
        const val YAW_BIAS_SWING_DEG = 8.0
        const val MIN_SAMPLES_PER_BUCKET = 3

        /** Earth magnetic field match fraction in [0.0, 1.0] from fractional strength error [se] and dip error [de] (deg). */
        fun earthFieldMatch(se: Double, de: Double): Double {
            if (!se.isFinite() || !de.isFinite() || se < 0.0 || de < 0.0) return 0.0
            return (1.0 - min(1.0, max(se / 0.25, de / 15.0))).coerceIn(0.0, 1.0)
        }

        fun fieldWeight(se: Double, de: Double, allowSoftDisturbed: Boolean = false): Double {
            if (!se.isFinite() || !de.isFinite() || se < 0.0 || de < 0.0) return 0.0
            if (earthFieldMatch(se, de) < MIN_EARTH_FIELD_MATCH) return 0.0
            val s2 = (se / 0.07) * (se / 0.07)
            val d2 = (de / 4.0) * (de / 4.0)
            return when {
                se < 0.07 && de < 4.0 -> 1.0 / (s2 + d2 + 0.15)
                se < 0.15 && de < 8.0 -> 0.6 / (s2 + d2 + 0.25)
                else -> 0.0
            }
        }

        fun stillnessWeight(turnRateDegPerSec: Double): Double {
            if (!turnRateDegPerSec.isFinite()) return 1.0
            val r = abs(turnRateDegPerSec) / 25.0
            return 1.0 / (1.0 + r * r)
        }

        fun yawSector(gameHeadingDeg: Double): Int =
            ((Astro.norm360(gameHeadingDeg) / (360.0 / YAW_SECTORS)).toInt()) % YAW_SECTORS
    }

    data class Bucket(
        val x: Double,
        val y: Double,
        val w: Double,
        val b: Double,
        val dip: Double,
        val good: Boolean,
        val softDisturbed: Boolean,
        val spot: Int,
        val yawSector: Int,
        val atMs: Long
    )

    data class Result(
        val offsetDeg: Double? = null,
        val spots: Int = 0,
        val stdErrDeg: Double = Double.NaN,
        val spreadDeg: Double = Double.NaN,
        val ready: Boolean = false,
        val progressiveAvailable: Boolean = false,
        val yawSectorsCovered: Int = 0,
        val yawBiasDetected: Boolean = false,
        val yawSwingDeg: Double = 0.0,
        val progressFraction: Double = 0.0,
        val bucketCount: Int = 0,
        val softOnly: Boolean = false
    )

    private val buckets = ArrayDeque<Bucket>()
    private var accX = 0.0
    private var accY = 0.0
    private var accW = 0.0
    private var accB = 0.0
    private var accDip = 0.0
    private var accN = 0
    private var accAllGood = true
    private var accAnySoft = false
    private var accYawCos = 0.0
    private var accYawSin = 0.0
    private var bucketStart = 0L

    var currentSpot: Int = 0
        private set
    var stepsSinceLastSpot: Int = 0
        private set
    private var lastSpotAdvanceMs: Long = 0L
    private var currentSpotHasBucket: Boolean = false
    var sunCalibrationActive: Boolean = false
        private set

    var lastResult: Result = Result()
        private set

    fun reset() {
        sunCalibrationActive = false
        clearRoomData()
    }

    private fun clearRoomData() {
        buckets.clear()
        clearAccumulator()
        bucketStart = 0L
        currentSpot = 0
        stepsSinceLastSpot = 0
        lastSpotAdvanceMs = 0L
        currentSpotHasBucket = false
        lastResult = Result()
    }

    /**
     * Enforces strict Sun Calibration precedence: activating Sun/Sky calibration immediately
     * disables room averaging and zeroes out any cached room bias and spot history.
     */
    fun setSunCalibrationActive(active: Boolean) {
        sunCalibrationActive = active
        if (active) clearRoomData()
    }

    /** Active room-average bias in degrees, or null whenever Sun Calibration is active or unavailable. */
    fun effectiveRoomBiasDeg(): Double? = if (sunCalibrationActive) null else lastResult.offsetDeg

    /**
     * Active room-average bias gated by opt-in [roomAverageEnabled] and clean-field bypass:
     * returns null when room-averaging is OFF, Sun Calibration is active, or
     * `earthFieldMatch(se, de) >= CLEAN_FIELD_BYPASS_MATCH` (0.75).
     */
    fun effectiveRoomBiasDeg(se: Double, de: Double, roomAverageEnabled: Boolean = true): Double? {
        if (!roomAverageEnabled || sunCalibrationActive) return null
        if (earthFieldMatch(se, de) >= CLEAN_FIELD_BYPASS_MATCH) return null
        return lastResult.offsetDeg
    }

    /**
     * Records real physical steps from `TYPE_STEP_DETECTOR`, `TYPE_STEP_COUNTER`, or `StepEnergyGate`.
     * Advances [currentSpot] ONLY when at least [MIN_STEPS_PER_SPOT] real steps have occurred since the
     * previous spot, at least one valid bucket was recorded at the current spot, AND at least
     * [MIN_SPOT_COOLDOWN_MS] has elapsed since the previous spot was established.
     */
    fun onRealSteps(stepDelta: Int, nowMs: Long): Boolean {
        if (sunCalibrationActive || stepDelta <= 0) return false
        stepsSinceLastSpot += stepDelta
        val cooldownMet = lastSpotAdvanceMs == 0L || nowMs - lastSpotAdvanceMs >= MIN_SPOT_COOLDOWN_MS
        if (currentSpotHasBucket && stepsSinceLastSpot >= MIN_STEPS_PER_SPOT && cooldownMet) {
            currentSpot++
            stepsSinceLastSpot = 0
            lastSpotAdvanceMs = nowMs
            currentSpotHasBucket = false
            return true
        }
        return false
    }

    private fun clearAccumulator() {
        accX = 0.0
        accY = 0.0
        accW = 0.0
        accB = 0.0
        accDip = 0.0
        accN = 0
        accAllGood = true
        accAnySoft = false
        accYawCos = 0.0
        accYawSin = 0.0
    }

    fun isEmpty(): Boolean = buckets.isEmpty()

    fun spotsSeen(): Int = buckets.map { it.spot }.distinct().size

    /**
     * Feeds a single fused heading-offset sample [dDeg] (= trueHeading(mag) - gameHeading).
     * Returns true when a new 600 ms bucket was committed and [lastResult] was refreshed.
     */
    fun addSample(
        dDeg: Double,
        gameHeadingDeg: Double,
        se: Double,
        de: Double,
        bStrength: Double,
        bDip: Double,
        turnRateDegPerSec: Double,
        calibrated: Boolean,
        allowSoftDisturbed: Boolean = false,
        spot: Int = currentSpot,
        nowMs: Long,
        activeInterference: Boolean = false
    ): Boolean {
        if (sunCalibrationActive) return false

        if (calibrated && !activeInterference && dDeg.isFinite() && gameHeadingDeg.isFinite()) {
            val fw = fieldWeight(se, de, allowSoftDisturbed)
            if (fw > 0.0) {
                val w = fw * stillnessWeight(turnRateDegPerSec)
                val rad = Math.toRadians(dDeg)
                accX += w * cos(rad)
                accY += w * sin(rad)
                accW += w
                accB += bStrength
                accDip += bDip
                accN++
                val isGood = se < 0.07 && de < 4.0
                val isSoft = se >= 0.15 || de >= 8.0
                if (!isGood) accAllGood = false
                if (isSoft) accAnySoft = true
                val yRad = Math.toRadians(gameHeadingDeg)
                accYawCos += cos(yRad)
                accYawSin += sin(yRad)
            }
        }

        if (bucketStart == 0L) bucketStart = nowMs
        if (nowMs - bucketStart < BUCKET_WINDOW_MS) return false
        bucketStart = nowMs

        val committed = accN >= MIN_SAMPLES_PER_BUCKET && accW > 0.0
        if (committed) {
            val r = sqrt(accX * accX + accY * accY)
            if (r > 0.0) {
                val meanYaw = Astro.norm360(Math.toDegrees(atan2(accYawSin, accYawCos)))
                buckets.addLast(
                    Bucket(
                        x = accX / r,
                        y = accY / r,
                        w = accW / accN,
                        b = accB / accN,
                        dip = accDip / accN,
                        good = accAllGood,
                        softDisturbed = accAnySoft,
                        spot = spot,
                        yawSector = yawSector(meanYaw),
                        atMs = nowMs
                    )
                )
                currentSpotHasBucket = true
                if (lastSpotAdvanceMs == 0L) lastSpotAdvanceMs = nowMs
            }
        }
        clearAccumulator()

        // Prune expired buckets by age rather than nuking progress at 30s.
        while (buckets.isNotEmpty() && (nowMs - buckets.first().atMs > BUCKET_MAX_AGE_MS || buckets.size > MAX_BUCKETS)) {
            buckets.removeFirst()
        }

        if (!committed) return false
        lastResult = computeResult()
        return true
    }

    private data class SpotEst(val angleDeg: Double, val x: Double, val y: Double, val w: Double)

    private fun computeResult(): Result {
        if (buckets.isEmpty()) return Result()

        // 1. Aggregate per spot, balancing across yaw sectors within each spot so turning
        //    through opposing directions cancels first-order hard-iron bias.
        val perSpot = ArrayList<SpotEst>()
        var maxYawSwing = 0.0
        var yawBiasDetected = false
        val allSectors = HashSet<Int>()

        for (spotBuckets in buckets.groupBy { it.spot }.values) {
            val bySector = spotBuckets.groupBy { it.yawSector }
            val sectorAngles = ArrayList<Double>()
            var sx = 0.0
            var sy = 0.0
            var sw = 0.0

            for ((sec, sList) in bySector) {
                allSectors.add(sec)
                var gx = 0.0
                var gy = 0.0
                var gw = 0.0
                for (b in sList) {
                    gx += b.w * b.x
                    gy += b.w * b.y
                    gw += b.w
                }
                val r = sqrt(gx * gx + gy * gy).coerceAtLeast(1e-9)
                val ux = gx / r
                val uy = gy / r
                val secW = gw / sList.size
                sx += secW * ux
                sy += secW * uy
                sw += secW
                sectorAngles.add(Astro.norm180(Math.toDegrees(atan2(uy, ux))))
            }

            if (bySector.size >= 3 && sectorSpanDeg(bySector.keys) >= 120.0) {
                val swing = maxPairwiseAngleDeg(sectorAngles)
                if (swing > maxYawSwing) maxYawSwing = swing
                if (swing > YAW_BIAS_SWING_DEG) yawBiasDetected = true
            }

            val r = sqrt(sx * sx + sy * sy).coerceAtLeast(1e-9)
            val ux = sx / r
            val uy = sy / r
            perSpot.add(SpotEst(Astro.norm180(Math.toDegrees(atan2(uy, ux))), ux, uy, sw / bySector.size))
        }

        val n = perSpot.size
        val yawSpanAll = sectorSpanDeg(allSectors)
        val softOnly = buckets.all { it.softDisturbed }

        // 2. Robust Huber-IRLS circular consensus across spots (rejects single metal-outlier spots).
        val robustWeights = DoubleArray(n) { perSpot[it].w }
        var mu = weightedCircularMean(perSpot, robustWeights)
        if (n >= 3) {
            repeat(2) {
                for (i in 0 until n) {
                    val resid = abs(Astro.norm180(perSpot[i].angleDeg - mu))
                    val huber = if (resid <= HUBER_DELTA_DEG) 1.0 else (HUBER_DELTA_DEG / resid).pow(2)
                    robustWeights[i] = perSpot[i].w * huber
                }
                mu = weightedCircularMean(perSpot, robustWeights)
            }
        }

        var sx = 0.0
        var sy = 0.0
        var sw = 0.0
        for (i in 0 until n) {
            val w = robustWeights[i]
            sx += w * perSpot[i].x
            sy += w * perSpot[i].y
            sw += w
        }
        val rbar = if (sw > 0.0) (sqrt(sx * sx + sy * sy) / sw).coerceIn(1e-9, 1.0) else 1e-9
        val spread = Math.toDegrees(sqrt(-2.0 * ln(rbar)))
        val stdErr = if (n >= 2) spread / sqrt(n.toDouble()) else Double.NaN

        val ready = (n >= TARGET_SPOTS && stdErr.isFinite() && stdErr < READY_STD_ERR_3_SPOTS) ||
            (n >= TARGET_SPOTS + 1 && stdErr.isFinite() && stdErr < READY_STD_ERR_4_PLUS)
        val progressiveAvailable = n >= 2 || (allSectors.size >= 3 && yawSpanAll >= 120.0)
        val offsetDeg = if (ready || progressiveAvailable) Astro.norm180(mu) else null

        val errP = when {
            stdErr.isNaN() -> 0.0
            stdErr <= READY_STD_ERR_3_SPOTS -> 1.0
            else -> READY_STD_ERR_3_SPOTS / stdErr
        }
        val progress = when {
            ready -> 1.0
            n < TARGET_SPOTS -> min(1.0, n.toDouble() / TARGET_SPOTS) * 0.8
            else -> min(1.0, 0.8 + 0.2 * errP)
        }

        return Result(
            offsetDeg = offsetDeg,
            spots = n,
            stdErrDeg = stdErr,
            spreadDeg = spread,
            ready = ready,
            progressiveAvailable = progressiveAvailable,
            yawSectorsCovered = allSectors.size,
            yawBiasDetected = yawBiasDetected,
            yawSwingDeg = maxYawSwing,
            progressFraction = progress,
            bucketCount = buckets.size,
            softOnly = softOnly
        )
    }

    private fun weightedCircularMean(spots: List<SpotEst>, weights: DoubleArray): Double {
        var sx = 0.0
        var sy = 0.0
        for (i in spots.indices) {
            val w = weights[i]
            sx += w * spots[i].x
            sy += w * spots[i].y
        }
        return Astro.norm180(Math.toDegrees(atan2(sy, sx)))
    }

    private fun sectorSpanDeg(sectors: Set<Int>): Double {
        if (sectors.size <= 1) return 0.0
        val sorted = sectors.sorted()
        var maxGap = 0
        for (i in sorted.indices) {
            val cur = sorted[i]
            val next = if (i + 1 < sorted.size) sorted[i + 1] else sorted[0] + YAW_SECTORS
            val gap = next - cur
            if (gap > maxGap) maxGap = gap
        }
        return (YAW_SECTORS - maxGap) * (360.0 / YAW_SECTORS)
    }

    private fun maxPairwiseAngleDeg(angles: List<Double>): Double {
        var best = 0.0
        for (i in angles.indices) {
            for (j in i + 1 until angles.size) {
                val diff = abs(Astro.norm180(angles[i] - angles[j]))
                if (diff > best) best = diff
            }
        }
        return best
    }
}
