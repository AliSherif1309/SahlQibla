package com.aly.trueqibla

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-Kotlin instant raw-magnetometer + gyro lock engine.
 *
 * When a user leaves indoor metal distortion and enters a clean spot, raw calibrated
 * `TYPE_MAGNETIC_FIELD` snaps to Earth's true field in ~20 ms, while Android's fused
 * `TYPE_ROTATION_VECTOR` can stay poisoned for 5–15 seconds by its slow Kalman filter.
 *
 * This engine tracks `offset = norm180(rawTrueHeadingDeg - gameHeadingDeg)` directly
 * against `GAME_ROTATION_VECTOR` (zero magnetometer contamination) with two strict,
 * zero-compromise lock modes — BOTH strictly require `ACCURACY_HIGH` magnetometer calibration:
 *  - [Mode.STRICT_CLEAN]: instant 250 ms lock (>= 6 samples) in any clean pocket.
 *  - [Mode.HORIZONTAL_CLEAN]: 600 ms in-place lock (>= 12 samples) when floor/ceiling rebar
 *    adds bounded vertical dip error (< 8°) while horizontal Earth field remains tight (< 5%).
 */
class InstantCleanRawLock {

    enum class Mode { NONE, STRICT_CLEAN, HORIZONTAL_CLEAN }

    data class Result(
        val locked: Boolean,
        val mode: Mode,
        val meanOffsetDeg: Double,
        val spreadDeg: Double,
        val sampleCount: Int
    )

    companion object {
        const val SPIKE_WINDOW_MS = 200L

        const val STRICT_WINDOW_MS = 700L
        const val STRICT_MIN_SPAN_MS = 250L
        const val STRICT_MIN_SAMPLES = 6
        const val STRICT_MAX_SPREAD_DEG = 2.0
        const val STRICT_MAX_TURN_RATE_DPS = 25.0

        const val HORIZ_WINDOW_MS = 1200L
        const val HORIZ_MIN_SPAN_MS = 600L
        const val HORIZ_MIN_SAMPLES = 12
        const val HORIZ_MAX_SPREAD_DEG = 1.5
        const val HORIZ_MAX_HE = 0.05
        const val HORIZ_MAX_DE_DEG = 8.0
        const val HORIZ_MAX_SE = 0.14
        const val HORIZ_MAX_TURN_RATE_DPS = 15.0

        const val REBAR_HORIZ_ERR_MAX = 0.08
        const val MAX_CONSECUTIVE_BAD = 2

        val EMPTY = Result(
            locked = false,
            mode = Mode.NONE,
            meanOffsetDeg = Double.NaN,
            spreadDeg = Double.NaN,
            sampleCount = 0
        )

        /** Relative horizontal field error `|B*cos(dip) - H0| / H0`, or `NaN` on invalid inputs. */
        fun horizontalError(bStrengthUt: Double, dipDeg: Double, expectedHorizUt: Double): Double {
            if (!bStrengthUt.isFinite() || !dipDeg.isFinite() || !expectedHorizUt.isFinite() || expectedHorizUt <= 0.0) {
                return Double.NaN
            }
            return abs(bStrengthUt * cos(Math.toRadians(dipDeg)) - expectedHorizUt) / expectedHorizUt
        }

        /** True when horizontal Earth field is intact (< 8% error) while vertical dip is tilted (>= 4°). */
        fun isVerticalRebarSignature(horizErr: Double, dipErrDeg: Double): Boolean {
            return horizErr.isFinite() &&
                horizErr < REBAR_HORIZ_ERR_MAX &&
                dipErrDeg.isFinite() &&
                dipErrDeg >= CompassLockEngine.STRICT_DE_MAX
        }

        /** Maximum circular pairwise angular distance (degrees) in [offsets]. */
        fun circularSpreadDeg(offsets: List<Double>): Double {
            if (offsets.size < 2) return 0.0
            var maxDiff = 0.0
            for (i in 0 until offsets.size) {
                for (j in i + 1 until offsets.size) {
                    val d = abs(Astro.norm180(offsets[i] - offsets[j]))
                    if (d > maxDiff) maxDiff = d
                }
            }
            return maxDiff
        }

        /** Circular mean of angles in degrees, normalized to (-180, 180]. */
        fun circularMeanDeg(offsets: List<Double>): Double {
            if (offsets.isEmpty()) return Double.NaN
            var sx = 0.0
            var sy = 0.0
            for (a in offsets) {
                val r = Math.toRadians(a)
                sx += cos(r)
                sy += sin(r)
            }
            return Astro.norm180(Math.toDegrees(atan2(sy, sx)))
        }
    }

    private data class Sample(val offsetDeg: Double, val timeMs: Long)

    private class WindowBuffer(
        private val windowMs: Long,
        private val minSpanMs: Long,
        private val minSamples: Int,
        private val maxSpreadDeg: Double
    ) {
        private val samples = ArrayDeque<Sample>()
        private var consecutiveBad = 0
        private var lastTimeMs = Long.MIN_VALUE

        fun reset() {
            samples.clear()
            consecutiveBad = 0
            lastTimeMs = Long.MIN_VALUE
        }

        fun push(offsetDeg: Double, nowMs: Long, eligible: Boolean): Result {
            if (lastTimeMs != Long.MIN_VALUE && nowMs < lastTimeMs) {
                reset()
            }
            lastTimeMs = nowMs

            while (samples.isNotEmpty() && nowMs - samples.first().timeMs > windowMs) {
                samples.removeFirst()
            }

            if (!eligible) {
                consecutiveBad++
                if (consecutiveBad >= MAX_CONSECUTIVE_BAD) {
                    samples.clear()
                    return Result(false, Mode.NONE, Double.NaN, Double.NaN, 0)
                }
                val spread = if (samples.size >= 2) circularSpreadDeg(samples.map { it.offsetDeg }) else 0.0
                return Result(false, Mode.NONE, Double.NaN, spread, samples.size)
            }

            consecutiveBad = 0
            samples.addLast(Sample(offsetDeg, nowMs))

            val spread = circularSpreadDeg(samples.map { it.offsetDeg })
            if (spread > maxSpreadDeg) {
                samples.clear()
                return Result(false, Mode.NONE, Double.NaN, spread, 0)
            }

            val span = nowMs - samples.first().timeMs
            if (samples.size >= minSamples && span >= minSpanMs) {
                val mean = circularMeanDeg(samples.map { it.offsetDeg })
                return Result(true, Mode.NONE, mean, spread, samples.size)
            }

            return Result(false, Mode.NONE, Double.NaN, spread, samples.size)
        }
    }

    private val strictBuf = WindowBuffer(
        windowMs = STRICT_WINDOW_MS,
        minSpanMs = STRICT_MIN_SPAN_MS,
        minSamples = STRICT_MIN_SAMPLES,
        maxSpreadDeg = STRICT_MAX_SPREAD_DEG
    )

    private val horizBuf = WindowBuffer(
        windowMs = HORIZ_WINDOW_MS,
        minSpanMs = HORIZ_MIN_SPAN_MS,
        minSamples = HORIZ_MIN_SAMPLES,
        maxSpreadDeg = HORIZ_MAX_SPREAD_DEG
    )

    var isLiveStrictClean: Boolean = false
        private set

    var lastResult: Result = EMPTY
        private set

    fun reset() {
        strictBuf.reset()
        horizBuf.reset()
        isLiveStrictClean = false
        lastResult = EMPTY
    }

    fun onSample(
        gameHeadingDeg: Double,
        rawTrueHeadingDeg: Double,
        se: Double,
        de: Double,
        he: Double,
        horizontalStrengthNt: Float,
        magAccuracy: Int,
        turnRateDegPerSec: Double,
        activeSpike: Boolean,
        nowMs: Long
    ): Result {
        val anglesFinite = gameHeadingDeg.isFinite() && rawTrueHeadingDeg.isFinite()
        val offsetDeg = if (anglesFinite) Astro.norm180(rawTrueHeadingDeg - gameHeadingDeg) else Double.NaN

        val baseOk = anglesFinite &&
            magAccuracy == CompassLockEngine.ACCURACY_HIGH &&
            horizontalStrengthNt.isFinite() &&
            horizontalStrengthNt >= CompassLockEngine.MIN_HORIZONTAL_STRENGTH_NT &&
            !activeSpike &&
            se.isFinite() && se >= 0.0 &&
            de.isFinite() && de >= 0.0 &&
            turnRateDegPerSec.isFinite()

        val strictEligible = baseOk &&
            se < CompassLockEngine.STRICT_SE_MAX &&
            de < CompassLockEngine.STRICT_DE_MAX &&
            abs(turnRateDegPerSec) < STRICT_MAX_TURN_RATE_DPS

        val horizEligible = baseOk &&
            he.isFinite() && he >= 0.0 && he < HORIZ_MAX_HE &&
            de < HORIZ_MAX_DE_DEG &&
            se < HORIZ_MAX_SE &&
            abs(turnRateDegPerSec) < HORIZ_MAX_TURN_RATE_DPS

        val strictRes = strictBuf.push(offsetDeg, nowMs, strictEligible)
        val horizRes = horizBuf.push(offsetDeg, nowMs, horizEligible)

        return when {
            strictRes.locked -> {
                val res = strictRes.copy(mode = Mode.STRICT_CLEAN)
                isLiveStrictClean = true
                lastResult = res
                res
            }
            horizRes.locked -> {
                val res = horizRes.copy(mode = Mode.HORIZONTAL_CLEAN)
                isLiveStrictClean = false
                lastResult = res
                res
            }
            else -> {
                val res = if (strictRes.sampleCount >= horizRes.sampleCount) strictRes else horizRes
                isLiveStrictClean = false
                lastResult = res
                res
            }
        }
    }
}
