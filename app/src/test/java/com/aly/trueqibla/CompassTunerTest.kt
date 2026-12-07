package com.aly.trueqibla

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class CompassTunerTest {

    private fun pushBucket(
        tuner: CompassTuner,
        dDeg: Double,
        gameHeadingDeg: Double,
        se: Double,
        de: Double,
        startMs: Long,
        turnRateDegPerSec: Double = 0.0,
        spotOverride: Int? = null,
        activeInterference: Boolean = false
    ): Long {
        var t = startMs
        repeat(4) {
            tuner.addSample(
                dDeg = dDeg,
                gameHeadingDeg = gameHeadingDeg,
                se = se,
                de = de,
                bStrength = 42.0,
                bDip = 30.0,
                turnRateDegPerSec = turnRateDegPerSec,
                calibrated = true,
                allowSoftDisturbed = false,
                spot = spotOverride ?: tuner.currentSpot,
                nowMs = t,
                activeInterference = activeInterference
            )
            t += 200L
        }
        return t
    }

    @Test
    fun standingStillOver30SecondsNeverAdvancesPastOneSpotOrLocksRoomBias() {
        val tuner = CompassTuner()
        val gate = StepEnergyGate()
        var t = 1_000L
        // 20 readings over 30 seconds with heading/accel jitter and 0 real steps
        for (i in 0 until 20) {
            val jitterHeading = 140.0 + ((i % 3) - 1) * 1.5
            val jitterOffset = 18.0 + ((i % 5) - 2) * 0.4
            // Feed stationary hand tremor (< 1.65 m/s²) into fallback StepEnergyGate
            val emitted = gate.onLinearAccel(0.35 + (i % 4) * 0.25, t)
            assertEquals("Stationary tremor must emit 0 steps", 0, emitted)
            t = pushBucket(tuner, jitterOffset, jitterHeading, se = 0.04, de = 1.8, startMs = t)
            t += 700L // ~1.5s per cycle -> 30s total
        }

        assertTrue("Standing still must never exceed 1 spot; got ${tuner.spotsSeen()}", tuner.spotsSeen() <= 1)
        assertEquals(1, tuner.spotsSeen())
        assertFalse("Standing still must NEVER lock a multi-spot room average", tuner.lastResult.ready)
        assertNull("Standing still must NEVER produce a locked room bias", tuner.effectiveRoomBiasDeg())
    }

    @Test
    fun lowEarthFieldMatchReadingsAreStrictlyRejectedFromRoomAveraging() {
        val tuner = CompassTuner()
        var t = 1_000L

        // 0% match (se = 0.30, de = 18°)
        assertEquals(0.0, CompassTuner.earthFieldMatch(0.30, 18.0), 1e-9)
        assertEquals(0.0, CompassTuner.fieldWeight(0.30, 18.0, allowSoftDisturbed = true), 1e-12)
        t = pushBucket(tuner, 45.0, 10.0, se = 0.30, de = 18.0, startMs = t)

        // ~20% match (se = 0.20, de = 12°)
        assertEquals(0.20, CompassTuner.earthFieldMatch(0.20, 12.0), 1e-6)
        assertEquals(0.0, CompassTuner.fieldWeight(0.20, 12.0, allowSoftDisturbed = true), 1e-12)
        t = pushBucket(tuner, 45.0, 20.0, se = 0.20, de = 12.0, startMs = t)

        // 40% match (se = 0.15, de = 9°)
        assertEquals(0.40, CompassTuner.earthFieldMatch(0.15, 9.0), 1e-6)
        assertEquals(0.0, CompassTuner.fieldWeight(0.15, 9.0, allowSoftDisturbed = true), 1e-12)
        t = pushBucket(tuner, 45.0, 30.0, se = 0.15, de = 9.0, startMs = t)

        // 60% match (still below 65% gate)
        assertEquals(0.60, CompassTuner.earthFieldMatch(0.10, 6.0), 1e-6)
        assertEquals(0.0, CompassTuner.fieldWeight(0.10, 6.0, allowSoftDisturbed = true), 1e-12)
        pushBucket(tuner, 45.0, 40.0, se = 0.10, de = 6.0, startMs = t)

        assertTrue("Distorted 0%-60% match readings must leave tuner empty", tuner.isEmpty())
        assertEquals(0, tuner.spotsSeen())
        assertFalse(tuner.lastResult.ready)
        assertNull(tuner.effectiveRoomBiasDeg())
    }

    @Test
    fun realStepsAndCooldownGateSpotAdvancement() {
        val tuner = CompassTuner()
        var t = 1_000L

        // Spot 0 clean bucket
        t = pushBucket(tuner, 30.0, 0.0, se = 0.04, de = 1.5, startMs = t)
        assertEquals(1, tuner.spotsSeen())

        // Only 2 steps -> must NOT advance spot
        assertFalse(tuner.onRealSteps(2, t + 4_000L))
        assertEquals(0, tuner.currentSpot)

        // 2 more steps (total 4) but too soon (< 3s cooldown from spot 0) -> must NOT advance
        assertFalse(tuner.onRealSteps(2, t + 1_000L))
        assertEquals(0, tuner.currentSpot)

        // After >= 3s cooldown with >= 4 steps -> advances to spot 1
        assertTrue(tuner.onRealSteps(1, t + 4_000L))
        assertEquals(1, tuner.currentSpot)
        t = pushBucket(tuner, 31.0, 15.0, se = 0.05, de = 2.0, startMs = t + 4_200L)
        assertEquals(2, tuner.spotsSeen())

        // Advance to spot 2 after 4 real steps + cooldown -> converges
        assertTrue(tuner.onRealSteps(4, t + 4_000L))
        assertEquals(2, tuner.currentSpot)
        pushBucket(tuner, 29.5, 30.0, se = 0.04, de = 1.8, startMs = t + 4_200L)
        assertEquals(3, tuner.spotsSeen())
        assertTrue(tuner.lastResult.ready)
        assertNotNull(tuner.effectiveRoomBiasDeg())
    }

    @Test
    fun sunCalibrationPrecedenceDisablesAndZeroesRoomBiasAndResetClearsBoth() {
        val tuner = CompassTuner()
        var t = 1_000L
        // Build a converged 3-spot room bias
        t = pushBucket(tuner, 22.0, 0.0, se = 0.04, de = 1.5, startMs = t, spotOverride = 0)
        t = pushBucket(tuner, 23.0, 10.0, se = 0.05, de = 2.0, startMs = t, spotOverride = 1)
        t = pushBucket(tuner, 21.5, 20.0, se = 0.04, de = 1.8, startMs = t, spotOverride = 2)
        assertTrue(tuner.lastResult.ready)
        assertNotNull(tuner.effectiveRoomBiasDeg())

        // Activate Sun Calibration -> roomBias must be immediately zeroed/disabled
        tuner.setSunCalibrationActive(true)
        assertTrue(tuner.sunCalibrationActive)
        assertNull(tuner.effectiveRoomBiasDeg())
        assertTrue(tuner.isEmpty())
        assertEquals(0, tuner.spotsSeen())
        assertFalse(tuner.lastResult.ready)

        // New samples while Sun Calibration is active must be ignored
        pushBucket(tuner, 50.0, 30.0, se = 0.03, de = 1.0, startMs = t + 1_000L, spotOverride = 0)
        assertTrue(tuner.isEmpty())
        assertNull(tuner.effectiveRoomBiasDeg())

        // Resetting calibration clears both Sun Calibration and roomBias / spot history
        tuner.reset()
        assertFalse(tuner.sunCalibrationActive)
        assertTrue(tuner.isEmpty())
        assertEquals(0, tuner.spotsSeen())
        assertEquals(0, tuner.currentSpot)
        assertNull(tuner.effectiveRoomBiasDeg())
    }

    @Test
    fun stepEnergyGateRejectsSingleBumpAndDetectsRhythmicWalking() {
        val gate = StepEnergyGate()
        // Isolated single bump must emit 0 steps
        assertEquals(0, gate.onLinearAccel(2.4, 1_000L))
        assertEquals(0, gate.onLinearAccel(0.2, 1_200L))
        // Long gap (> 1200ms) -> new isolated bump, still 0 steps
        assertEquals(0, gate.onLinearAccel(2.3, 4_000L))
        assertEquals(0, gate.onLinearAccel(0.2, 4_200L))

        // Rhythmic walking steps every 550ms -> emits 2 on 2nd peak, then 1 per step
        assertEquals(2, gate.onLinearAccel(2.2, 4_550L))
        assertEquals(0, gate.onLinearAccel(0.3, 4_750L))
        assertEquals(1, gate.onLinearAccel(2.1, 5_100L))
        assertEquals(0, gate.onLinearAccel(0.3, 5_300L))
        assertEquals(1, gate.onLinearAccel(2.2, 5_650L))
    }

    @Test
    fun outlierSpotNearMetalIsRejectedByHuberConsensus() {
        val tuner = CompassTuner()
        var t = 1_000L
        // 3 consistent spots near true offset 40° and 1 outlier at 78° that still passes quality gate
        t = pushBucket(tuner, 39.0, 0.0, se = 0.05, de = 2.0, startMs = t, spotOverride = 0)
        t = pushBucket(tuner, 41.0, 10.0, se = 0.06, de = 2.5, startMs = t, spotOverride = 1)
        t = pushBucket(tuner, 40.5, 20.0, se = 0.05, de = 2.0, startMs = t, spotOverride = 2)
        pushBucket(tuner, 78.0, 30.0, se = 0.08, de = 4.5, startMs = t, spotOverride = 3)

        val res = tuner.lastResult
        assertTrue("Expected room average to be ready", res.ready)
        assertEquals(4, res.spots)
        assertNotNull(res.offsetDeg)
        assertTrue(
            "Outlier should be heavily downweighted; got ${res.offsetDeg}",
            abs(Astro.norm180(res.offsetDeg!! - 40.2)) < 2.5
        )
    }

    @Test
    fun yawDiversityCancelsHardIronBiasAndFlagsWobble() {
        val tuner = CompassTuner()
        var t = 1_000L
        val trueOffset = -25.0
        // Simulate sinusoidal ±12° hard-iron wobble as user turns across 8 yaw sectors in one spot
        for (i in 0 until 8) {
            val yaw = i * 45.0 + 10.0
            val bias = 12.0 * sin(Math.toRadians(yaw))
            t = pushBucket(tuner, trueOffset + bias, yaw, se = 0.08, de = 4.0, startMs = t, spotOverride = 0)
        }
        val res = tuner.lastResult
        assertTrue("Yaw-diverse progressive offset should be available", res.progressiveAvailable)
        assertTrue("Expected > 8° sinusoidal wobble to be detected", res.yawBiasDetected)
        assertTrue("Expected yaw swing >= 18°, got ${res.yawSwingDeg}", res.yawSwingDeg >= 18.0)
        assertNotNull(res.offsetDeg)
        assertTrue(
            "Opposing yaw sectors should cancel sinusoidal bias; got ${res.offsetDeg}",
            abs(Astro.norm180(res.offsetDeg!! - trueOffset)) < 1.5
        )
    }

    @Test
    fun stillnessWeightDownweightsFastTurns() {
        val still = CompassTuner.stillnessWeight(0.0)
        val fast = CompassTuner.stillnessWeight(75.0)
        assertEquals(1.0, still, 1e-9)
        assertTrue("Fast turn weight ($fast) should be < 0.15", fast < 0.15)
    }

    @Test
    fun oldBucketsExpireIndividuallyByAge() {
        val tuner = CompassTuner()
        pushBucket(tuner, 10.0, 0.0, se = 0.05, de = 2.0, startMs = 1_000L, spotOverride = 0)
        assertEquals(1, tuner.spotsSeen())
        // 100 seconds later (> 90s BUCKET_MAX_AGE_MS), old bucket should be pruned when new bucket arrives
        pushBucket(tuner, 15.0, 0.0, se = 0.05, de = 2.0, startMs = 101_000L, spotOverride = 1)
        assertEquals(1, tuner.spotsSeen())
    }
}
