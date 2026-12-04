package com.aly.trueqibla

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        spot: Int,
        startMs: Long,
        turnRateDegPerSec: Double = 0.0,
        allowSoftDisturbed: Boolean = true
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
                allowSoftDisturbed = allowSoftDisturbed,
                spot = spot,
                nowMs = t
            )
            t += 200L
        }
        return t
    }

    @Test
    fun outlierSpotNearMetalIsRejectedByHuberConsensus() {
        val tuner = CompassTuner()
        var t = 1000L
        // 3 consistent spots near true offset 40° and 1 distorted outlier at 78°
        t = pushBucket(tuner, 39.0, 0.0, se = 0.05, de = 2.0, spot = 0, startMs = t)
        t = pushBucket(tuner, 41.0, 10.0, se = 0.06, de = 2.5, spot = 1, startMs = t)
        t = pushBucket(tuner, 40.5, 20.0, se = 0.05, de = 2.0, spot = 2, startMs = t)
        pushBucket(tuner, 78.0, 30.0, se = 0.12, de = 6.0, spot = 3, startMs = t)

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
        var t = 1000L
        val trueOffset = -25.0
        // Simulate sinusoidal ±12° hard-iron wobble as user turns across 8 yaw sectors in one spot
        for (i in 0 until 8) {
            val yaw = i * 45.0 + 10.0
            val bias = 12.0 * sin(Math.toRadians(yaw))
            t = pushBucket(tuner, trueOffset + bias, yaw, se = 0.08, de = 4.0, spot = 0, startMs = t)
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
    fun softDisturbedHotelRoomStillProgressesWhileCleanSpotDominates() {
        val tuner = CompassTuner()
        var t = 1000L
        // Soft-disturbed hotel room (18% strength error, 10° dip error — previously rejected as Q.BAD)
        t = pushBucket(tuner, 120.0, 0.0, se = 0.18, de = 10.0, spot = 0, startMs = t)
        t = pushBucket(tuner, 122.0, 15.0, se = 0.19, de = 11.0, spot = 1, startMs = t)
        t = pushBucket(tuner, 118.0, 30.0, se = 0.17, de = 9.5, spot = 2, startMs = t)

        val softRes = tuner.lastResult
        assertTrue("Soft-disturbed room should reach ready instead of stalling at 0%", softRes.ready)
        assertTrue(softRes.softOnly)
        assertEquals(3, softRes.spots)

        // Strict mode (allowSoftDisturbed = false) still rejects the soft-disturbed band
        assertEquals(0.0, CompassTuner.fieldWeight(0.18, 10.0, allowSoftDisturbed = false), 1e-12)
        // Clean spot weight vastly dominates soft-disturbed weight
        val cleanW = CompassTuner.fieldWeight(0.03, 1.5, allowSoftDisturbed = true)
        val softW = CompassTuner.fieldWeight(0.18, 10.0, allowSoftDisturbed = true)
        assertTrue("Clean weight ($cleanW) should dominate soft weight ($softW)", cleanW > softW * 20.0)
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
        pushBucket(tuner, 10.0, 0.0, se = 0.05, de = 2.0, spot = 0, startMs = 1000L)
        assertEquals(1, tuner.spotsSeen())
        // 100 seconds later (> 90s BUCKET_MAX_AGE_MS), old bucket should be pruned when new bucket arrives
        pushBucket(tuner, 15.0, 0.0, se = 0.05, de = 2.0, spot = 1, startMs = 101_000L)
        assertEquals(1, tuner.spotsSeen())
    }
}
