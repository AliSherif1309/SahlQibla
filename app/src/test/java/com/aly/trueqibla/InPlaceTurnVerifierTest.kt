package com.aly.trueqibla

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class InPlaceTurnVerifierTest {

    @Test
    fun horizontalErrorCleanDespiteVerticalSlabDipDistortion() {
        // Earth baseline: H = 30.0 µT, dip = 45° => Z = 30.0 µT, B = 42.43 µT.
        // Floor rebar adds vertical Z only, tilting dip to 52° (+7° dip error) while H stays 30.0 µT.
        val expectedHorizUt = 30.0
        val measuredDipDeg = 52.0
        val measuredZUt = expectedHorizUt * kotlin.math.tan(Math.toRadians(measuredDipDeg))
        val bStrengthUt = hypot(expectedHorizUt, measuredZUt)

        val he = InPlaceTurnVerifier.horizontalError(bStrengthUt, measuredDipDeg, expectedHorizUt)
        val dipErr = kotlin.math.abs(measuredDipDeg - 45.0)
        val expectedTotalUt = hypot(expectedHorizUt, expectedHorizUt)
        val se = kotlin.math.abs(bStrengthUt - expectedTotalUt) / expectedTotalUt

        assertEquals(0.0, he, 1e-6)
        assertTrue("dip error should be in vertical-slab range (6..8°)", dipErr in 6.0..8.0)
        assertTrue("total error should remain < 16%", se < InPlaceTurnVerifier.MAX_TOTAL_ERR)
        assertTrue(
            InPlaceTurnVerifier.isEligible(
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                rotAccuracy = CompassLockEngine.ACCURACY_MEDIUM,
                headingStable = true,
                fusedVsRawDeg = 1.1,
                horizErr = he,
                dipErrDeg = dipErr,
                totalErr = se
            )
        )
    }

    @Test
    fun eligibilityRejectsEachStrictGateFailure() {
        // Base clean eligible reading
        assertTrue(
            InPlaceTurnVerifier.isEligible(
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                rotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingStable = true,
                fusedVsRawDeg = 1.5,
                horizErr = 0.03,
                dipErrDeg = 6.5,
                totalErr = 0.09
            )
        )
        // Horizontal distortion >= 6%
        assertFalse(
            InPlaceTurnVerifier.isEligible(
                CompassLockEngine.ACCURACY_HIGH, CompassLockEngine.ACCURACY_HIGH, true, 1.0,
                horizErr = 0.06, dipErrDeg = 6.5, totalErr = 0.09
            )
        )
        // Severe dip error >= 9.5°
        assertFalse(
            InPlaceTurnVerifier.isEligible(
                CompassLockEngine.ACCURACY_HIGH, CompassLockEngine.ACCURACY_HIGH, true, 1.0,
                horizErr = 0.02, dipErrDeg = 9.5, totalErr = 0.09
            )
        )
        // Total error >= 16%
        assertFalse(
            InPlaceTurnVerifier.isEligible(
                CompassLockEngine.ACCURACY_HIGH, CompassLockEngine.ACCURACY_HIGH, true, 1.0,
                horizErr = 0.02, dipErrDeg = 6.5, totalErr = 0.16
            )
        )
        // Magnetometer accuracy < HIGH
        assertFalse(
            InPlaceTurnVerifier.isEligible(
                CompassLockEngine.ACCURACY_MEDIUM, CompassLockEngine.ACCURACY_HIGH, true, 1.0,
                horizErr = 0.02, dipErrDeg = 6.5, totalErr = 0.09
            )
        )
        // Rotation-vector accuracy < MEDIUM
        assertFalse(
            InPlaceTurnVerifier.isEligible(
                CompassLockEngine.ACCURACY_HIGH, CompassLockEngine.ACCURACY_LOW, true, 1.0,
                horizErr = 0.02, dipErrDeg = 6.5, totalErr = 0.09
            )
        )
        // Unstable heading
        assertFalse(
            InPlaceTurnVerifier.isEligible(
                CompassLockEngine.ACCURACY_HIGH, CompassLockEngine.ACCURACY_HIGH, false, 1.0,
                horizErr = 0.02, dipErrDeg = 6.5, totalErr = 0.09
            )
        )
        // Fused vs raw >= 2.0°
        assertFalse(
            InPlaceTurnVerifier.isEligible(
                CompassLockEngine.ACCURACY_HIGH, CompassLockEngine.ACCURACY_HIGH, true, 2.0,
                horizErr = 0.02, dipErrDeg = 6.5, totalErr = 0.09
            )
        )
    }

    @Test
    fun horizontalErrorInvalidInputsReturnNaN() {
        assertTrue(InPlaceTurnVerifier.horizontalError(Double.NaN, 45.0, 30.0).isNaN())
        assertTrue(InPlaceTurnVerifier.horizontalError(0.0, 45.0, 30.0).isNaN())
        assertTrue(InPlaceTurnVerifier.horizontalError(42.0, 45.0, 0.0).isNaN())
        assertTrue(InPlaceTurnVerifier.horizontalError(42.0, Double.POSITIVE_INFINITY, 30.0).isNaN())
    }

    @Test
    fun verticalRebarSignatureDetection() {
        assertTrue(InPlaceTurnVerifier.isVerticalRebarSignature(horizErr = 0.05, dipErrDeg = 4.0))
        assertTrue(InPlaceTurnVerifier.isVerticalRebarSignature(horizErr = 0.079, dipErrDeg = 8.5))
        assertFalse(InPlaceTurnVerifier.isVerticalRebarSignature(horizErr = 0.08, dipErrDeg = 6.0))
        assertFalse(InPlaceTurnVerifier.isVerticalRebarSignature(horizErr = 0.02, dipErrDeg = 3.9))
    }

    @Test
    fun stationaryDoesNotVerify() {
        val v = InPlaceTurnVerifier()
        var st = v.onSample(gameHeadingDeg = 100.0, trueHeadingDeg = 125.0, turnRateDegPerSec = 0.0, eligible = true, nowMs = 1_000L)
        for (i in 1..10) {
            st = v.onSample(gameHeadingDeg = 100.5, trueHeadingDeg = 125.5, turnRateDegPerSec = 0.5, eligible = true, nowMs = 1_000L + i * 500L)
        }
        assertFalse(st.verified)
        assertTrue(st.spanDeg < 5.0)
        assertEquals(1, st.sectorCount)
    }

    @Test
    fun linearTurnOverSixtyDegreesVerifiesWithAccurateMeanOffset() {
        val v = InPlaceTurnVerifier()
        val trueOffset = -37.5
        val headings = listOf(10.0, 25.0, 42.0, 58.0, 72.0)
        val jitter = listOf(-0.6, 0.4, -0.2, 0.7, -0.3) // spread = 1.3° <= 2.5°

        var st = v.lastStatus
        for (i in headings.indices) {
            val gh = headings[i]
            val th = Astro.norm360(gh + trueOffset + jitter[i])
            st = v.onSample(gh, th, turnRateDegPerSec = 15.0, eligible = true, nowMs = 1_000L + i * 1_000L)
            if (i < headings.lastIndex) {
                assertFalse("Should not verify before 60° span at idx $i", st.verified)
            }
        }
        assertTrue(st.verified)
        assertEquals(InPlaceTurnVerifier.State.VERIFIED, st.state)
        assertTrue(st.spanDeg >= 60.0)
        assertTrue(st.sectorCount >= 3)
        assertEquals(1.3, st.spreadDeg, 1e-3)
        assertEquals(trueOffset, st.meanOffsetDeg, 1e-3)
        assertEquals(1.0f, st.progressFraction, 1e-4f)
    }

    @Test
    fun wrapAroundNorthAndOffsetNear180VerifiesCleanly() {
        val v = InPlaceTurnVerifier()
        val trueOffset = 179.5
        val headings = listOf(345.0, 5.0, 25.0, 48.0) // span = 63° across 0°/360°
        val jitter = listOf(-0.4, 0.6, 0.2, -0.4) // crosses ±180° seam

        var st = v.lastStatus
        for (i in headings.indices) {
            val gh = headings[i]
            val th = Astro.norm360(gh + trueOffset + jitter[i])
            st = v.onSample(gh, th, turnRateDegPerSec = 20.0, eligible = true, nowMs = 2_000L + i * 1_000L)
        }
        assertTrue(st.verified)
        assertEquals(63.0, st.spanDeg, 1e-3)
        assertTrue(kotlin.math.abs(Astro.norm180(st.meanOffsetDeg - trueOffset)) < 0.2)
    }

    @Test
    fun sinusoidalWarpedTurnIsRejectedAndClearsBuffer() {
        val v = InPlaceTurnVerifier()
        val baseOffset = 20.0
        var st = v.onSample(0.0, baseOffset, 10.0, eligible = true, nowMs = 1_000L)
        st = v.onSample(25.0, 25.0 + baseOffset + 1.0, 10.0, eligible = true, nowMs = 2_000L)
        assertFalse(st.verified)
        // Wobble pushes spread to 3.2° > 2.5°
        st = v.onSample(50.0, 50.0 + baseOffset - 2.2, 10.0, eligible = true, nowMs = 3_000L)
        assertFalse(st.verified)
        assertEquals(InPlaceTurnVerifier.State.REJECTED_WOBBLE, st.state)
        assertEquals(0.0, st.spanDeg, 1e-6)
        assertEquals(0, st.sectorCount)
    }

    @Test
    fun fastTurnFramesAreIgnoredWithoutResettingProgress() {
        val v = InPlaceTurnVerifier()
        val off = 45.0
        v.onSample(0.0, off, 12.0, eligible = true, nowMs = 1_000L)
        v.onSample(25.0, 25.0 + off, 12.0, eligible = true, nowMs = 2_000L)
        // Fast frame (>= 45°/s) with huge lagged error is ignored!
        val fastSt = v.onSample(40.0, 40.0 + off + 18.0, 50.0, eligible = true, nowMs = 2_500L)
        assertFalse(fastSt.verified)
        assertEquals(InPlaceTurnVerifier.State.COLLECTING, fastSt.state)
        assertEquals(25.0, fastSt.spanDeg, 1e-3)

        // Continue gently past 60° and verify
        v.onSample(45.0, 45.0 + off, 12.0, eligible = true, nowMs = 3_500L)
        val endSt = v.onSample(65.0, 65.0 + off, 12.0, eligible = true, nowMs = 4_500L)
        assertTrue(endSt.verified)
        assertEquals(off, endSt.meanOffsetDeg, 1e-3)
    }

    @Test
    fun samplesOlderThanWindowArePruned() {
        val v = InPlaceTurnVerifier()
        val off = 10.0
        v.onSample(0.0, off, 10.0, eligible = true, nowMs = 1_000L)
        v.onSample(30.0, 30.0 + off, 10.0, eligible = true, nowMs = 2_000L)
        // Jump > 15s later: both earlier samples expire so 65° alone cannot verify.
        val st = v.onSample(65.0, 65.0 + off, 10.0, eligible = true, nowMs = 18_000L)
        assertFalse(st.verified)
        assertEquals(0.0, st.spanDeg, 1e-6)
        assertEquals(1, st.sectorCount)
    }

    @Test
    fun ineligibleSampleResetsVerification() {
        val v = InPlaceTurnVerifier()
        v.onSample(0.0, 15.0, 10.0, eligible = true, nowMs = 1_000L)
        v.onSample(30.0, 45.0, 10.0, eligible = true, nowMs = 2_000L)
        val bad = v.onSample(55.0, 70.0, 10.0, eligible = false, nowMs = 3_000L)
        assertFalse(bad.verified)
        assertEquals(InPlaceTurnVerifier.State.REJECTED_GATE, bad.state)
        assertEquals(0.0, bad.spanDeg, 1e-6)
        assertEquals(0, bad.sectorCount)
    }
}
