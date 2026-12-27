package com.aly.trueqibla

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor

/**
 * Pure-Kotlin Horizontal-Field (H₀) & In-Place Gentle Turn Verifier.
 *
 * In reinforced-concrete buildings, floor and ceiling rebar predominantly disturb the
 * vertical magnetic component (Z), inflating total magnitude error and dip error even when
 * the horizontal magnetic component (H — the only component that determines compass heading)
 * matches Earth's horizontal field cleanly.
 *
 * Zero-compromise guarantees:
 *  - Never weakens [CompassLockEngine] strict thresholds or `isStrictGreenLock()`.
 *  - Requires HIGH magnetometer calibration, MEDIUM+ rotation-vector accuracy, stable heading,
 *    fused-vs-raw agreement `< 2.0°`, horizontal strength within `±6%`, dip error `< 9.5°`,
 *    and total magnitude error `< 16%`.
 *  - Additionally requires the user to stand in one spot and gently turn by at least `60°`
 *    across `>= 3` yaw sectors within `15 s` at `< 45°/s`, while keeping the offset
 *    `norm180(trueHeading - gameHeading)` linear within `<= 2.5°` (proving zero phone
 *    hard-iron wobble and zero nearby point-metal horizontal warping).
 */
class InPlaceTurnVerifier {

    enum class State {
        IDLE,
        ELIGIBLE,
        COLLECTING,
        VERIFIED,
        REJECTED_WOBBLE,
        REJECTED_GATE
    }

    data class Status(
        val state: State,
        val spanDeg: Double,
        val sectorCount: Int,
        val spreadDeg: Double,
        val meanOffsetDeg: Double,
        val verified: Boolean,
        val progressFraction: Float
    )

    private data class Sample(
        val atMs: Long,
        val gameHeadingDeg: Double,
        val offsetDeg: Double
    )

    companion object {
        const val MAX_HORIZ_ERR = 0.06
        const val COACH_HORIZ_ERR = 0.08
        const val MAX_DIP_ERR_DEG = 9.5
        const val MAX_TOTAL_ERR = 0.16
        const val MAX_FUSED_VS_RAW_DEG = 2.0

        const val REQUIRED_SPAN_DEG = 60.0
        const val MIN_SECTORS = 3
        const val SECTOR_WIDTH_DEG = 20.0
        const val WINDOW_MS = 15_000L
        const val MAX_TURN_RATE_DPS = 45.0
        const val MAX_OFFSET_SPREAD_DEG = 2.5

        private const val MAX_SAMPLES = 240

        private val IDLE_STATUS = Status(
            state = State.IDLE,
            spanDeg = 0.0,
            sectorCount = 0,
            spreadDeg = Double.NaN,
            meanOffsetDeg = Double.NaN,
            verified = false,
            progressFraction = 0f
        )

        /**
         * Computes fractional horizontal magnetic field error:
         * `he = |bStrengthUt * cos(dipRad) - expectedHorizUt| / expectedHorizUt`.
         */
        fun horizontalError(
            bStrengthUt: Double,
            dipDeg: Double,
            expectedHorizUt: Double
        ): Double {
            if (!bStrengthUt.isFinite() || !dipDeg.isFinite() || !expectedHorizUt.isFinite()) return Double.NaN
            if (bStrengthUt <= 0.0 || expectedHorizUt <= 0.0) return Double.NaN
            val measuredHorizUt = bStrengthUt * cos(Math.toRadians(dipDeg))
            return abs(measuredHorizUt - expectedHorizUt) / expectedHorizUt
        }

        /**
         * True ONLY when all 5 vertical-slab rebar eligibility gates hold simultaneously.
         */
        fun isEligible(
            magAccuracy: Int,
            rotAccuracy: Int,
            headingStable: Boolean,
            fusedVsRawDeg: Double,
            horizErr: Double,
            dipErrDeg: Double,
            totalErr: Double
        ): Boolean {
            if (magAccuracy != CompassLockEngine.ACCURACY_HIGH) return false
            if (rotAccuracy < CompassLockEngine.ACCURACY_MEDIUM) return false
            if (!headingStable) return false
            if (!fusedVsRawDeg.isFinite() || fusedVsRawDeg >= MAX_FUSED_VS_RAW_DEG) return false
            if (!horizErr.isFinite() || horizErr < 0.0 || horizErr >= MAX_HORIZ_ERR) return false
            if (!dipErrDeg.isFinite() || dipErrDeg < 0.0 || dipErrDeg >= MAX_DIP_ERR_DEG) return false
            if (!totalErr.isFinite() || totalErr < 0.0 || totalErr >= MAX_TOTAL_ERR) return false
            return true
        }

        /**
         * True when the reading shows the classic floor/ceiling rebar signature
         * (vertical dip error elevated `>= 4.0°` while horizontal field remains within `±8%`).
         */
        fun isVerticalRebarSignature(
            horizErr: Double,
            dipErrDeg: Double
        ): Boolean {
            return horizErr.isFinite() && horizErr < COACH_HORIZ_ERR &&
                dipErrDeg.isFinite() && dipErrDeg >= CompassLockEngine.STRICT_DE_MAX
        }

        /**
         * Minimal covering arc (degrees, `0..360`) on the circle for a list of headings in `[0, 360)`.
         */
        internal fun circularSpanDeg(headings: List<Double>): Double {
            if (headings.size < 2) return 0.0
            val sorted = headings.map { Astro.norm360(it) }.sorted()
            var maxGap = 0.0
            for (i in 0 until sorted.size - 1) {
                val gap = sorted[i + 1] - sorted[i]
                if (gap > maxGap) maxGap = gap
            }
            val wrapGap = (360.0 - sorted.last()) + sorted.first()
            if (wrapGap > maxGap) maxGap = wrapGap
            return (360.0 - maxGap).coerceIn(0.0, 360.0)
        }
    }

    private val samples = ArrayDeque<Sample>()
    var lastStatus: Status = IDLE_STATUS
        private set

    fun reset() {
        samples.clear()
        lastStatus = IDLE_STATUS
    }

    /**
     * Feeds a heading observation while the user stands in one spot.
     *
     * - Any ineligible sample immediately resets the buffer and returns [State.REJECTED_GATE].
     * - Samples older than [WINDOW_MS] (15 s) are pruned automatically.
     * - Fast frames (`|turnRateDegPerSec| >= 45°/s`) are ignored without discarding good samples.
     * - Any pairwise offset spread `> 2.5°` immediately resets the buffer and returns
     *   [State.REJECTED_WOBBLE].
     * - Returns `verified == true` once `spanDeg >= 60°` across `>= 3` yaw sectors with
     *   pairwise offset spread `<= 2.5°`.
     */
    fun onSample(
        gameHeadingDeg: Double,
        trueHeadingDeg: Double,
        turnRateDegPerSec: Double,
        eligible: Boolean,
        nowMs: Long
    ): Status {
        if (!eligible) {
            samples.clear()
            val st = Status(
                state = State.REJECTED_GATE,
                spanDeg = 0.0,
                sectorCount = 0,
                spreadDeg = Double.NaN,
                meanOffsetDeg = Double.NaN,
                verified = false,
                progressFraction = 0f
            )
            lastStatus = st
            return st
        }

        // Prune expired samples (> 15 s or backwards clock)
        while (samples.isNotEmpty() && (nowMs < samples.first().atMs || nowMs - samples.first().atMs > WINDOW_MS)) {
            samples.removeFirst()
        }

        if (!gameHeadingDeg.isFinite() || !trueHeadingDeg.isFinite()) {
            return evaluateCurrent()
        }

        // Ignore fast turns so ROTATION_VECTOR lag never pollutes or kills a valid sweep
        if (!turnRateDegPerSec.isFinite() || abs(turnRateDegPerSec) >= MAX_TURN_RATE_DPS) {
            return evaluateCurrent()
        }

        val gh = Astro.norm360(gameHeadingDeg)
        val off = Astro.norm180(trueHeadingDeg - gh)
        if (samples.size >= MAX_SAMPLES) {
            samples.removeFirst()
        }
        samples.addLast(Sample(atMs = nowMs, gameHeadingDeg = gh, offsetDeg = off))

        return evaluateCurrent()
    }

    private fun evaluateCurrent(): Status {
        if (samples.isEmpty()) {
            val st = Status(
                state = State.ELIGIBLE,
                spanDeg = 0.0,
                sectorCount = 0,
                spreadDeg = Double.NaN,
                meanOffsetDeg = Double.NaN,
                verified = false,
                progressFraction = 0f
            )
            lastStatus = st
            return st
        }

        val ref = samples.first().offsetDeg
        var minU = 0.0
        var maxU = 0.0
        var sumU = 0.0
        val headings = ArrayList<Double>(samples.size)
        val sectors = HashSet<Int>(samples.size)

        for (s in samples) {
            val u = Astro.norm180(s.offsetDeg - ref)
            if (u < minU) minU = u
            if (u > maxU) maxU = u
            sumU += u
            headings.add(s.gameHeadingDeg)
            val sectorIdx = floor(s.gameHeadingDeg / SECTOR_WIDTH_DEG).toInt().coerceIn(0, 17)
            sectors.add(sectorIdx)
        }

        val spreadDeg = if (samples.size >= 2) maxU - minU else 0.0
        if (samples.size >= 2 && spreadDeg > MAX_OFFSET_SPREAD_DEG) {
            samples.clear()
            val st = Status(
                state = State.REJECTED_WOBBLE,
                spanDeg = 0.0,
                sectorCount = 0,
                spreadDeg = spreadDeg,
                meanOffsetDeg = Double.NaN,
                verified = false,
                progressFraction = 0f
            )
            lastStatus = st
            return st
        }

        val meanOffsetDeg = Astro.norm180(ref + (sumU / samples.size))
        val spanDeg = circularSpanDeg(headings)
        val sectorCount = sectors.size
        val progress = (spanDeg / REQUIRED_SPAN_DEG).coerceIn(0.0, 1.0).toFloat()

        val verified = spanDeg >= REQUIRED_SPAN_DEG &&
            sectorCount >= MIN_SECTORS &&
            spreadDeg <= MAX_OFFSET_SPREAD_DEG

        val state = when {
            verified -> State.VERIFIED
            spanDeg >= 5.0 || samples.size >= 2 -> State.COLLECTING
            else -> State.ELIGIBLE
        }

        val st = Status(
            state = state,
            spanDeg = spanDeg,
            sectorCount = sectorCount,
            spreadDeg = spreadDeg,
            meanOffsetDeg = meanOffsetDeg,
            verified = verified,
            progressFraction = progress
        )
        lastStatus = st
        return st
    }
}
