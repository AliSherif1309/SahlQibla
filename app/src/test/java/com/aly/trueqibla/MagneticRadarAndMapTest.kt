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

    // --------------------------------------------------------- VerifiedGreenGyroHold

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
}
