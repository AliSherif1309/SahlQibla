package com.aly.trueqibla

import org.junit.Assert.*
import org.junit.Test

class IndoorGyroLockTest {

    // --------------------------------------------------------- Carry-In Lock (Verified Green)

    @Test
    fun carryInRefusesUnverifiedUnsettledOrBelowHighAccuracy() {
        val lock = IndoorGyroLock()

        // MEDIUM accuracy -> refused
        val med = lock.anchorFromVerifiedGreen(
            verifiedTrueHeadingDeg = 180.0,
            gyroHeadingDeg = 50.0,
            nowMs = 1_000L,
            magAccuracy = CompassLockEngine.ACCURACY_MEDIUM,
            strictGreenVerified = true,
            settled = true
        )
        assertFalse(med.isActive)
        assertEquals(IndoorGyroLock.Source.NONE, med.source)

        // Unsettled -> refused
        val unsettled = lock.anchorFromVerifiedGreen(
            verifiedTrueHeadingDeg = 180.0,
            gyroHeadingDeg = 50.0,
            nowMs = 1_000L,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            strictGreenVerified = true,
            settled = false
        )
        assertFalse(unsettled.isActive)

        // Not strictGreenVerified -> refused
        val notGreen = lock.anchorFromVerifiedGreen(
            verifiedTrueHeadingDeg = 180.0,
            gyroHeadingDeg = 50.0,
            nowMs = 1_000L,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            strictGreenVerified = false,
            settled = true
        )
        assertFalse(notGreen.isActive)
    }

    @Test
    fun carryInHolds90SecondsToleratesWalkingTiltAndTracksDrift() {
        val lock = IndoorGyroLock()

        // Anchor at clean window: trueHeading = 240°, gyroHeading = 100° => offset = +140°
        val anchored = lock.anchorFromVerifiedGreen(
            verifiedTrueHeadingDeg = 240.0,
            gyroHeadingDeg = 100.0,
            nowMs = 1_000L,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            strictGreenVerified = true,
            settled = true
        )
        assertTrue(anchored.isActive)
        assertEquals(IndoorGyroLock.Source.CARRY_GREEN, anchored.source)
        assertEquals(240.0, anchored.headingDeg!!, 1e-6)
        assertEquals(IndoorGyroLock.CARRY_DURATION_MS, anchored.remainingMs)

        // Walking back indoors: phone briefly tilted > 45° (gyroHeadingDeg = null, upZ = 0.4) -> MUST stay active!
        val tilted = lock.onGyroFrame(
            gyroHeadingDeg = null,
            upZ = 0.4f,
            turnRateDegPerSec = 20.0,
            nowMs = 1_300L
        )
        assertTrue("Normal walking tilt must not break Carry-In Lock", tilted.isActive)
        assertNull("Heading is temporarily null while tilted", tilted.headingDeg)

        // Arrive at prayer mat and hold phone flat again, rotated +12.5° clockwise (gyro = 112.5°) -> 252.5°
        var t = 1_600L
        var last = tilted
        // Advance smoothly in 300ms steps up to 46s elapsed
        while (t <= 46_000L) {
            val gyro = if (t < 20_000L) 100.0 else 112.5
            last = lock.onGyroFrame(gyro, upZ = 0.98f, turnRateDegPerSec = 5.0, nowMs = t)
            assertTrue(last.isActive)
            t += 300L
        }
        assertEquals(252.5, last.headingDeg!!, 1e-6)
        assertTrue("Drift bound should increase smoothly over 45s", last.estimatedDriftDeg > 1.5 && last.estimatedDriftDeg < 4.0)

        // Past 90s expiry -> EXPIRED
        val expired = lock.peek(112.5, nowMs = 92_000L)
        assertFalse(expired.isActive)
        assertEquals(IndoorGyroLock.State.EXPIRED, expired.state)
        assertNull(expired.headingDeg)
    }

    @Test
    fun carryInInvalidatesOnSensorGapViolentMotionUpsideDownFlipAndCleanDivergence() {
        // 1. Sensor gap > 600ms
        val gapLock = IndoorGyroLock()
        gapLock.anchorFromVerifiedGreen(100.0, 10.0, 1_000L, CompassLockEngine.ACCURACY_HIGH, true, true)
        val gap = gapLock.onGyroFrame(10.0, upZ = 1f, turnRateDegPerSec = 0.0, nowMs = 1_700L)
        assertEquals(IndoorGyroLock.State.INVALIDATED_SENSOR_GAP, gap.state)
        assertFalse(gap.isActive)

        // 2. Violent shake/spin > 240°/s
        val spinLock = IndoorGyroLock()
        spinLock.anchorFromVerifiedGreen(100.0, 10.0, 1_000L, CompassLockEngine.ACCURACY_HIGH, true, true)
        val spin = spinLock.onGyroFrame(45.0, upZ = 0.95f, turnRateDegPerSec = 280.0, nowMs = 1_100L)
        assertEquals(IndoorGyroLock.State.INVALIDATED_MOTION, spin.state)
        assertFalse(spin.isActive)

        // 3. Upside-down flip (upZ < -0.5)
        val flipLock = IndoorGyroLock()
        flipLock.anchorFromVerifiedGreen(100.0, 10.0, 1_000L, CompassLockEngine.ACCURACY_HIGH, true, true)
        val flip = flipLock.onGyroFrame(null, upZ = -0.8f, turnRateDegPerSec = 30.0, nowMs = 1_100L)
        assertEquals(IndoorGyroLock.State.INVALIDATED_FLIP, flip.state)
        assertFalse(flip.isActive)

        // 4. Clean settled strict Green cross-check (> 8° divergence invalidates, <= 8° returns REFRESHED_LIVE)
        val divLock = IndoorGyroLock()
        divLock.anchorFromVerifiedGreen(200.0, 50.0, 1_000L, CompassLockEngine.ACCURACY_HIGH, true, true)
        assertEquals(
            IndoorGyroLock.CleanFieldCheck.REFRESHED_LIVE,
            divLock.checkSettledCleanGreen(cleanTrueHeadingDeg = 205.0, gyroHeadingDeg = 50.0, isSettledStrictGreen = true)
        )
        assertEquals(IndoorGyroLock.State.ACTIVE, divLock.state)
        // Unsettled or non-green reading returns NO_ACTION even if far off
        assertEquals(
            IndoorGyroLock.CleanFieldCheck.NO_ACTION,
            divLock.checkSettledCleanGreen(cleanTrueHeadingDeg = 260.0, gyroHeadingDeg = 50.0, isSettledStrictGreen = false)
        )
        assertEquals(IndoorGyroLock.State.ACTIVE, divLock.state)
        // Settled strict Green reading 12° away immediately invalidates
        assertEquals(
            IndoorGyroLock.CleanFieldCheck.INVALIDATED_DIVERGENCE,
            divLock.checkSettledCleanGreen(cleanTrueHeadingDeg = 212.0, gyroHeadingDeg = 50.0, isSettledStrictGreen = true)
        )
        assertEquals(IndoorGyroLock.State.INVALIDATED_DIVERGENCE, divLock.state)
    }

    // --------------------------------------------------------- Map Wall Lock (Zero-Magnet 24/7)

    @Test
    fun mapWallLockComputesExactTrueNorthHeadingWithZeroDeclinationAndIgnoresMagnetometer() {
        val lock = IndoorGyroLock()
        val dohaQibla = 252.5
        val wallFacingAzimuth = 225.0 // Building SW facade aligned horizontally at top of Map

        // Geometric angle from wall to Qibla: +27.5° (to the right of the wall)
        assertEquals(27.5, IndoorGyroLock.wallRelativeQiblaDeg(dohaQibla, wallFacingAzimuth), 1e-6)

        // Phone held flat facing that wall with gyroHeading = 100° -> wallTrueAzimuth = 225°
        val anchored = lock.anchorFromMapWall(wallTrueAzimuthDeg = wallFacingAzimuth, gyroHeadingDeg = 100.0, nowMs = 5_000L)
        assertTrue(anchored.isActive)
        assertEquals(IndoorGyroLock.Source.MAP_WALL, anchored.source)
        assertEquals(225.0, anchored.headingDeg!!, 1e-6)
        assertEquals(IndoorGyroLock.WALL_DURATION_MS, anchored.remainingMs)

        // User turns 27.5° clockwise (right) to face Qibla: gyroHeading = 127.5° -> heading = 252.5°
        val turned = lock.onGyroFrame(gyroHeadingDeg = 127.5, upZ = 0.99f, turnRateDegPerSec = 15.0, nowMs = 5_400L)
        assertTrue(turned.isActive)
        assertEquals(252.5, turned.headingDeg!!, 1e-6)
        assertEquals(0.0, Astro.norm180(dohaQibla - turned.headingDeg!!), 1e-6)

        // Map Wall Lock is strictly magnet-free: magnetometer cross-check NEVER invalidates it
        assertFalse(lock.crossCheckWithSettledCleanGreen(cleanTrueHeadingDeg = 10.0, gyroHeadingDeg = 127.5, isSettledStrictGreen = true))
        assertEquals(IndoorGyroLock.State.ACTIVE, lock.state)

        // Remains active up to 120s and expires after 120s
        val expired = lock.peek(127.5, nowMs = 5_000L + IndoorGyroLock.WALL_DURATION_MS + 1L)
        assertFalse(expired.isActive)
        assertEquals(IndoorGyroLock.State.EXPIRED, expired.state)
    }

    // --------------------------------------------------------- Dip-Aware Cleanliness Radar

    @Test
    fun cleanlinessRadarDistinguishesVerticalDipDistortionFromCalibrationNeed() {
        val radar = MagneticCleanlinessRadar()
        val expected = 44.0f

        // Magnitude is clean (44.3 µT, delta 0.3 µT < 4 µT), accuracy is HIGH,
        // BUT floor/ceiling rebar tilts dip angle by 11° (>= 4°) -> MUST report DIP_DISTORTION, not CALIBRATE_NEEDED!
        val dipSnap = radar.update(
            measuredUt = 44.3f,
            expectedUt = expected,
            strictGreenVerified = false,
            nowMs = 1_000L,
            dipErrorDeg = 11.0,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH
        )!!
        assertEquals(MagneticCleanlinessRadar.Coaching.DIP_DISTORTION, dipSnap.coaching)
        assertEquals(MagneticCleanlinessRadar.Level.STRONG, dipSnap.level)
        assertTrue("Cleanliness bar must drop when dip is severely distorted", dipSnap.cleanlinessFraction < 0.4f)
        assertEquals(11.0, dipSnap.dipErrorDeg, 1e-6)

        // Same clean magnitude & clean dip (1.5°), but accuracy is MEDIUM -> CALIBRATE_NEEDED
        val calRadar = MagneticCleanlinessRadar()
        val calSnap = calRadar.update(
            measuredUt = 44.3f,
            expectedUt = expected,
            strictGreenVerified = false,
            nowMs = 1_000L,
            dipErrorDeg = 1.5,
            magAccuracy = CompassLockEngine.ACCURACY_MEDIUM
        )!!
        assertEquals(MagneticCleanlinessRadar.Coaching.CALIBRATE_NEEDED, calSnap.coaching)
        assertNotEquals(MagneticCleanlinessRadar.Level.CLEAN, calSnap.level)

        // Strict green verified overrides to CLEAN / VERIFIED
        val greenSnap = calRadar.update(
            measuredUt = 44.3f,
            expectedUt = expected,
            strictGreenVerified = true,
            nowMs = 1_200L,
            dipErrorDeg = 1.5,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH
        )!!
        assertEquals(MagneticCleanlinessRadar.Coaching.VERIFIED, greenSnap.coaching)
        assertEquals(MagneticCleanlinessRadar.Level.CLEAN, greenSnap.level)
    }
}
