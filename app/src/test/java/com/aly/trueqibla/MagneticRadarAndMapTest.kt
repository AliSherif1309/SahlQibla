package com.aly.trueqibla

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class MagneticRadarAndMapTest {

    // --------------------------------------------------------- MagneticCleanlinessRadar

    @Test
    fun expectedFieldUtUsesModelOrFallback44() {
        assertEquals(44.0f, MagneticCleanlinessRadar.expectedFieldUt(null), 0.01f)
        assertEquals(44.0f, MagneticCleanlinessRadar.expectedFieldUt(0f), 0.01f)
        assertEquals(44.0f, MagneticCleanlinessRadar.expectedFieldUt(Float.NaN), 0.01f)
        // Doha GeomagneticField strength is ~43,800 nT -> 43.8 µT
        assertEquals(43.8f, MagneticCleanlinessRadar.expectedFieldUt(43800f), 0.01f)
    }

    @Test
    fun radarClassifiesDroppingCloserAndNeutralTrends() {
        val radar = MagneticCleanlinessRadar()
        val expected = 44.0f

        // Start in heavy interference (+20 µT)
        radar.update(64.0f, expected, strictGreenVerified = false, nowMs = 1_000L)
        radar.update(64.0f, expected, strictGreenVerified = false, nowMs = 1_250L)

        // Still steady after 0.5s -> NEUTRAL / MOVE_AWAY
        val neutralSnap = radar.update(64.0f, expected, strictGreenVerified = false, nowMs = 1_550L)!!
        assertEquals(MagneticCleanlinessRadar.Trend.NEUTRAL, neutralSnap.trend)
        assertEquals(MagneticCleanlinessRadar.Coaching.MOVE_AWAY, neutralSnap.coaching)
        assertEquals(MagneticCleanlinessRadar.Level.STRONG, neutralSnap.level)

        // User steps away from metal -> interference drops sharply over ~0.5s -> DROPPING
        radar.update(56.0f, expected, strictGreenVerified = false, nowMs = 1_750L)
        radar.update(50.0f, expected, strictGreenVerified = false, nowMs = 1_950L)
        val droppingSnap = radar.update(47.0f, expected, strictGreenVerified = false, nowMs = 2_100L)!!
        assertEquals(MagneticCleanlinessRadar.Trend.DROPPING, droppingSnap.trend)
        assertEquals(MagneticCleanlinessRadar.Coaching.DROPPING, droppingSnap.coaching)
        assertNotEquals(MagneticCleanlinessRadar.Level.CLEAN, droppingSnap.level)

        // User steps toward metal -> interference spikes over ~0.5s -> CLOSER
        radar.update(58.0f, expected, strictGreenVerified = false, nowMs = 2_350L)
        radar.update(68.0f, expected, strictGreenVerified = false, nowMs = 2_550L)
        val closerSnap = radar.update(74.0f, expected, strictGreenVerified = false, nowMs = 2_700L)!!
        assertEquals(MagneticCleanlinessRadar.Trend.CLOSER, closerSnap.trend)
        assertEquals(MagneticCleanlinessRadar.Coaching.CLOSER, closerSnap.coaching)
        assertEquals(MagneticCleanlinessRadar.Level.STRONG, closerSnap.level)
    }

    @Test
    fun strictGreenCriteriaPreservedAndRejectsInterferedReadings() {
        // Strict CompassLockEngine thresholds must remain unweakened
        assertEquals(0.07, CompassLockEngine.STRICT_SE_MAX, 1e-9)
        assertEquals(4.0, CompassLockEngine.STRICT_DE_MAX, 1e-9)

        // Interfered reading (se = 0.12, de = 6.0) is rejected as FAIR/BAD, never GOOD
        val quality = CompassLockEngine.evaluateQuality(
            se = 0.12,
            de = 6.0,
            horizontalStrengthNt = 32_000f,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            fusedVsRawDeg = 0.5,
            turnRateDegPerSec = 0.0
        )
        assertNotEquals(CompassLockEngine.FieldQuality.GOOD, quality)

        // Even if deltaUt is tiny, radar MUST NOT report CLEAN/VERIFIED unless strictGreenVerified == true
        val radar = MagneticCleanlinessRadar()
        val unverified = radar.update(44.2f, 44.0f, strictGreenVerified = false, nowMs = 1_000L)!!
        assertNotEquals(MagneticCleanlinessRadar.Level.CLEAN, unverified.level)
        assertNotEquals(MagneticCleanlinessRadar.Coaching.VERIFIED, unverified.coaching)

        val verified = radar.update(44.2f, 44.0f, strictGreenVerified = true, nowMs = 1_100L)!!
        assertEquals(MagneticCleanlinessRadar.Level.CLEAN, verified.level)
        assertEquals(MagneticCleanlinessRadar.Coaching.VERIFIED, verified.coaching)
    }

    @Test
    fun strictDualGateEnforcesAccuracyHighAndCleanFieldAndStability() {
        val horizNt = 35_000f
        val cleanQuality = CompassLockEngine.evaluateQuality(
            se = 0.02,
            de = 1.0,
            horizontalStrengthNt = horizNt,
            magAccuracy = CompassLockEngine.ACCURACY_MEDIUM,
            fusedVsRawDeg = 0.5,
            turnRateDegPerSec = 0.0
        )
        assertEquals(CompassLockEngine.FieldQuality.GOOD, cleanQuality)

        // 1. ACCURACY_MEDIUM + clean µT => NOT Green!
        assertFalse(
            CompassLockEngine.isStrictGreenLock(
                quality = cleanQuality,
                magAccuracy = CompassLockEngine.ACCURACY_MEDIUM,
                rotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingStable = true
            )
        )
        // ACCURACY_LOW + clean µT => NOT Green!
        assertFalse(
            CompassLockEngine.isStrictGreenLock(
                quality = cleanQuality,
                magAccuracy = CompassLockEngine.ACCURACY_LOW,
                rotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingStable = true
            )
        )
        // Clean µT without strictGreenVerified prompts figure-8 calibration, NEVER CLEAN/VERIFIED
        val radar = MagneticCleanlinessRadar()
        val medSnap = radar.update(43.2f, 43.8f, strictGreenVerified = false, nowMs = 1_000L)!!
        assertNotEquals(MagneticCleanlinessRadar.Level.CLEAN, medSnap.level)
        assertEquals(MagneticCleanlinessRadar.Coaching.CALIBRATE_NEEDED, medSnap.coaching)

        // 2. ACCURACY_HIGH + dirty µT => NOT Green!
        val dirtyQuality = CompassLockEngine.evaluateQuality(
            se = 0.22,
            de = 12.0,
            horizontalStrengthNt = horizNt,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            fusedVsRawDeg = 0.5,
            turnRateDegPerSec = 0.0
        )
        assertEquals(CompassLockEngine.FieldQuality.BAD, dirtyQuality)
        assertFalse(
            CompassLockEngine.isStrictGreenLock(
                quality = dirtyQuality,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                rotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingStable = true
            )
        )

        // 3. ACCURACY_HIGH + clean µT + active interference spike => NOT Green!
        assertFalse(CompassLockEngine.isHeadingStable(activeInterferenceSpike = true, fusedVsRawDeg = 1.0))
        assertFalse(
            CompassLockEngine.isStrictGreenLock(
                quality = cleanQuality,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                rotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingStable = false
            )
        )

        // 4. ACCURACY_HIGH + clean µT + stable heading => GREEN!
        assertTrue(CompassLockEngine.isHeadingStable(activeInterferenceSpike = false, fusedVsRawDeg = 1.5))
        assertTrue(
            CompassLockEngine.isStrictGreenLock(
                quality = cleanQuality,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                rotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingStable = true
            )
        )
    }

    // --------------------------------------------------------- VerifiedGreenGyroHold

    @Test
    fun gyroHoldRefusesAnchorBelowHighAccuracyAndInvalidatesOnCalibrationDrop() {
        val hold = VerifiedGreenGyroHold()

        // MEDIUM accuracy MUST NOT anchor gyro hold even with clean field
        val medAnchor = hold.onVerifiedGreen(
            offsetDeg = 20.0,
            gyroHeadingDeg = 100.0,
            nowMs = 1_000L,
            magAccuracy = CompassLockEngine.ACCURACY_MEDIUM,
            strictGreenVerified = true
        )
        assertEquals(VerifiedGreenGyroHold.State.INACTIVE, medAnchor.state)
        assertFalse(medAnchor.isGreenTrustworthy)

        // Anchoring with ACCURACY_HIGH succeeds
        val highAnchor = hold.onVerifiedGreen(
            offsetDeg = 20.0,
            gyroHeadingDeg = 100.0,
            nowMs = 2_000L,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            strictGreenVerified = true
        )
        assertEquals(VerifiedGreenGyroHold.State.LIVE_GREEN, highAnchor.state)
        assertEquals(120.0, highAnchor.headingDeg!!, 1e-6)

        // Calibration drop to MEDIUM immediately invalidates hold (never masks calibration loss as Green)
        val dropped = hold.onNonGreenFrame(
            gyroHeadingDeg = 110.0,
            deltaUt = 2.0f,
            nowMs = 3_000L,
            magAccuracy = CompassLockEngine.ACCURACY_MEDIUM
        )
        assertEquals(VerifiedGreenGyroHold.State.INVALIDATED_CALIBRATION, dropped.state)
        assertFalse(dropped.isGreenTrustworthy)
        assertNull(dropped.headingDeg)
    }

    @Test
    fun gyroHoldYawDeltaSignAndImmediateDivergenceResyncOver3Deg() {
        val hold = VerifiedGreenGyroHold()
        // Anchor: trueHeading = 250°, gyroHeading = 200° => offset = +50°
        val anchor = hold.onVerifiedGreen(offsetDeg = 50.0, gyroHeadingDeg = 200.0, nowMs = 1_000L)
        assertEquals(250.0, anchor.headingDeg!!, 1e-6)

        // Clockwise yaw rotation (+30°): gyroHeading 200° -> 230° => held heading MUST increase to 280° (+30°)
        val cw = hold.onNonGreenFrame(gyroHeadingDeg = 230.0, deltaUt = 5.0f, nowMs = 2_000L)
        assertEquals(VerifiedGreenGyroHold.State.GYRO_HOLDING, cw.state)
        assertEquals(280.0, cw.headingDeg!!, 1e-6)

        // Counter-clockwise yaw rotation (-45° from 230° -> 185°): held heading MUST decrease to 235°
        val ccw = hold.onNonGreenFrame(gyroHeadingDeg = 185.0, deltaUt = 5.0f, nowMs = 2_500L)
        assertEquals(235.0, ccw.headingDeg!!, 1e-6)

        // Clean ACCURACY_HIGH mag reading within <= 3° (237.5° vs 235.0° = 2.5°) does NOT trigger divergence resync
        assertFalse(hold.checkDivergence(cleanHighAccTrueHeadingDeg = 237.5, gyroHeadingDeg = 185.0, isCleanHighAcc = true))
        assertEquals(VerifiedGreenGyroHold.State.GYRO_HOLDING, hold.state)

        // Clean ACCURACY_HIGH mag reading diverging > 3° (258.0° vs 235.0° = 23°) IMMEDIATELY disables/resyncs hold!
        assertTrue(hold.checkDivergence(cleanHighAccTrueHeadingDeg = 258.0, gyroHeadingDeg = 185.0, isCleanHighAcc = true))
        assertEquals(VerifiedGreenGyroHold.State.RESYNCED_DIVERGENCE, hold.state)
    }

    @Test
    fun gyroHoldActivatesOnlyAfterVerifiedGreenAndExpiresAt12s() {
        val hold = VerifiedGreenGyroHold()

        // Without prior verified Green lock, non-green frames never activate hold
        val beforeGreen = hold.onNonGreenFrame(gyroHeadingDeg = 90.0, deltaUt = 5.0f, nowMs = 1_000L)
        assertEquals(VerifiedGreenGyroHold.State.INACTIVE, beforeGreen.state)
        assertFalse(beforeGreen.isGreenTrustworthy)
        assertNull(beforeGreen.headingDeg)

        // Genuine strict Green lock at t = 2_000 ms (offset = +15°)
        val locked = hold.onVerifiedGreen(offsetDeg = 15.0, gyroHeadingDeg = 100.0, nowMs = 2_000L)
        assertEquals(VerifiedGreenGyroHold.State.LIVE_GREEN, locked.state)
        assertTrue(locked.isGreenTrustworthy)
        assertEquals(115.0, locked.headingDeg!!, 1e-6)

        // Brief disturbance at t = 7_000 ms (5s elapsed, moderate delta 8 µT): gyro holds steady as user rotates
        val held = hold.onNonGreenFrame(gyroHeadingDeg = 237.0, deltaUt = 8.0f, nowMs = 7_000L)
        assertEquals(VerifiedGreenGyroHold.State.GYRO_HOLDING, held.state)
        assertTrue(held.isGreenTrustworthy)
        assertEquals(252.0, held.headingDeg!!, 1e-6)
        assertEquals(7_000L, held.remainingMs)

        // After 12s window expires (t = 14_500 ms -> 12.5s elapsed): immediately expires
        val expired = hold.onNonGreenFrame(gyroHeadingDeg = 237.0, deltaUt = 8.0f, nowMs = 14_500L)
        assertEquals(VerifiedGreenGyroHold.State.EXPIRED, expired.state)
        assertFalse(expired.isGreenTrustworthy)
        assertNull(expired.headingDeg)
    }

    @Test
    fun gyroHoldInvalidatesImmediatelyWhenStrongDistortionPersists() {
        val hold = VerifiedGreenGyroHold()
        hold.onVerifiedGreen(offsetDeg = 10.0, gyroHeadingDeg = 200.0, nowMs = 1_000L)

        // Strong distortion begins at t = 2_000 ms (delta >= 18 µT): still holding briefly
        val firstSpike = hold.onNonGreenFrame(gyroHeadingDeg = 205.0, deltaUt = 22.0f, nowMs = 2_000L)
        assertEquals(VerifiedGreenGyroHold.State.GYRO_HOLDING, firstSpike.state)

        // Still distorted at t = 3_500 ms (1.5s < 2.5s): still holding
        val midSpike = hold.onNonGreenFrame(gyroHeadingDeg = 210.0, deltaUt = 24.0f, nowMs = 3_500L)
        assertEquals(VerifiedGreenGyroHold.State.GYRO_HOLDING, midSpike.state)

        // Persists at t = 4_600 ms (2.6s >= 2.5s): immediately invalidated for re-verification!
        val invalidated = hold.onNonGreenFrame(gyroHeadingDeg = 215.0, deltaUt = 25.0f, nowMs = 4_600L)
        assertEquals(VerifiedGreenGyroHold.State.INVALIDATED_DISTORTION, invalidated.state)
        assertFalse(invalidated.isGreenTrustworthy)
        assertNull(invalidated.headingDeg)
    }

    // --------------------------------------------------------- QiblaMapMath

    @Test
    fun dohaToMakkahBearingAndRayCoordinates() {
        val dohaLat = 25.2854
        val dohaLon = 51.5310

        val bearing = QiblaMapMath.qiblaBearing(dohaLat, dohaLon)
        assertEquals(252.5, bearing, 1.0)
        assertTrue(QiblaMapMath.formatBearingBadge(bearing, arabic = false).endsWith("° WSW"))
        assertEquals("252° WSW", QiblaMapMath.formatBearingBadge(252.0, arabic = false))
        assertEquals("252° غ ج غ", QiblaMapMath.formatBearingBadge(252.0, arabic = true))

        val ray = QiblaMapMath.generateQiblaRay(dohaLat, dohaLon, stepMeters = 50.0, count = 10)
        assertEquals(10, ray.size)
        assertEquals(dohaLat, ray.first().lat, 1e-6)
        assertEquals(dohaLon, ray.first().lon, 1e-6)
        // Moving ~450m along ~252° WSW must decrease both latitude (slightly south) and longitude (west)
        assertTrue(ray.last().lat < dohaLat)
        assertTrue(ray.last().lon < dohaLon)

        // Web Mercator round-trip accuracy at building zoom 19.2
        val (wx, wy) = QiblaMapMath.latLonToWorldPx(dohaLat, dohaLon, QiblaMapMath.DEFAULT_BUILDING_ZOOM)
        val back = QiblaMapMath.worldPxToLatLon(wx, wy, QiblaMapMath.DEFAULT_BUILDING_ZOOM)
        assertEquals(dohaLat, back.lat, 1e-6)
        assertEquals(dohaLon, back.lon, 1e-6)
    }

    @Test
    fun daytimeSolarAzimuthHelperDetectsDayVsNightInDoha() {
        val dohaLat = 25.2854
        val dohaLon = 51.5310

        // 2026-06-21 09:00 UTC = 12:00 PM Doha (solar noon) -> Sun is high above horizon
        val noonMs = Instant.parse("2026-06-21T09:00:00Z").toEpochMilli()
        val dayCue = QiblaMapMath.daytimeSolarCue(noonMs, dohaLat, dohaLon)
        assertNotNull(dayCue)
        assertTrue(dayCue!!.altitudeDeg > 70.0)
        assertTrue(dayCue.azimuthDeg in 0.0..360.0)

        // 2026-06-21 21:00 UTC = 00:00 AM Doha (midnight) -> Sun is below horizon -> null
        val midnightMs = Instant.parse("2026-06-21T21:00:00Z").toEpochMilli()
        val nightCue = QiblaMapMath.daytimeSolarCue(midnightMs, dohaLat, dohaLon)
        assertNull(nightCue)
    }

    @Test
    fun qiblaBearingAndDistanceForDohaAndGlobalCitiesMatchCompassAndMap() {
        // Doha (25.25°N, 51.55°E): Qibla bearing ≈ 252.8°, distance ≈ 1,270 km
        val dohaBearing = Astro.qibla(25.25, 51.55)
        val dohaDistKm = Astro.distanceKm(25.25, 51.55)
        assertEquals(252.8, dohaBearing, 0.3)
        assertEquals(1270.0, dohaDistKm, 15.0)
        assertEquals(dohaBearing, QiblaMapMath.qiblaBearing(25.25, 51.55), 1e-9)

        // New York (40.7128°N, -74.0060°W): Qibla bearing ≈ 58.5° ENE, distance ≈ 10,300 km
        val nyBearing = Astro.qibla(40.7128, -74.0060)
        val nyDistKm = Astro.distanceKm(40.7128, -74.0060)
        assertEquals(58.5, nyBearing, 0.5)
        assertEquals(10_300.0, nyDistKm, 50.0)
        assertEquals(nyBearing, QiblaMapMath.qiblaBearing(40.7128, -74.0060), 1e-9)

        // Tokyo (35.6762°N, 139.6503°E): Qibla bearing ≈ 293.0° WNW, distance ≈ 9,480 km
        val tokyoBearing = Astro.qibla(35.6762, 139.6503)
        val tokyoDistKm = Astro.distanceKm(35.6762, 139.6503)
        assertEquals(293.0, tokyoBearing, 0.5)
        assertEquals(9_480.0, tokyoDistKm, 50.0)
        assertEquals(tokyoBearing, QiblaMapMath.qiblaBearing(35.6762, 139.6503), 1e-9)
    }

    @Test
    fun northCompassNeedleRotationMatchesCameraBearingSign() {
        // North-up (camera bearing 0°): needle points straight up (0°)
        assertEquals(0f, NorthCompassButton.needleRotationDeg(0f), 1e-6f)
        // Camera rotated clockwise to face East (+90°): geographic North is to the left (-90°)
        assertEquals(-90f, NorthCompassButton.needleRotationDeg(90f), 1e-6f)
        // Camera rotated to face South (+180°): geographic North is straight down (-180°)
        assertEquals(-180f, NorthCompassButton.needleRotationDeg(180f), 1e-6f)
        // Camera facing Doha Qibla (~252.8°): geographic North is rotated -252.8° (+107.2° clockwise)
        assertEquals(-252.8f, NorthCompassButton.needleRotationDeg(252.8f), 1e-4f)
    }

    @Test
    fun radarDistinguishesCleanPocketHoldStillAndMovingTooFastFromInterference() {
        val radar = MagneticCleanlinessRadar()
        val expected = 44.0f

        // Clean field while moving too fast -> MOVING_TOO_FAST, MODERATE (not STRONG/red), below 0.85
        val moving = radar.update(
            measuredUt = 44.5f,
            expectedUt = expected,
            strictGreenVerified = false,
            nowMs = 1_000L,
            dipErrorDeg = 1.5,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            rawFieldClean = true,
            movingTooFast = true,
            lockProgress = 0.0f
        )!!
        assertEquals(MagneticCleanlinessRadar.Coaching.MOVING_TOO_FAST, moving.coaching)
        assertEquals(MagneticCleanlinessRadar.Level.MODERATE, moving.level)
        assertTrue(moving.cleanlinessFraction < 0.85f)

        // Clean field while holding still and settling (50%) -> HOLD_STILL_TO_LOCK, bar progresses
        val settling = radar.update(
            measuredUt = 44.5f,
            expectedUt = expected,
            strictGreenVerified = false,
            nowMs = 1_150L,
            dipErrorDeg = 1.5,
            magAccuracy = CompassLockEngine.ACCURACY_HIGH,
            rawFieldClean = true,
            movingTooFast = false,
            lockProgress = 0.5f
        )!!
        assertEquals(MagneticCleanlinessRadar.Coaching.HOLD_STILL_TO_LOCK, settling.coaching)
        assertEquals(MagneticCleanlinessRadar.Level.MODERATE, settling.level)
        assertTrue(settling.cleanlinessFraction > moving.cleanlinessFraction)
        assertTrue(settling.cleanlinessFraction < 0.85f)

        // Clean field with MEDIUM accuracy -> CALIBRATE_NEEDED (never HOLD_STILL_TO_LOCK or VERIFIED)
        val med = radar.update(
            measuredUt = 44.5f,
            expectedUt = expected,
            strictGreenVerified = false,
            nowMs = 1_250L,
            dipErrorDeg = 1.5,
            magAccuracy = CompassLockEngine.ACCURACY_MEDIUM,
            rawFieldClean = true,
            movingTooFast = false,
            lockProgress = 0.0f
        )!!
        assertEquals(MagneticCleanlinessRadar.Coaching.CALIBRATE_NEEDED, med.coaching)
        assertNotEquals(MagneticCleanlinessRadar.Level.CLEAN, med.level)
    }
}
