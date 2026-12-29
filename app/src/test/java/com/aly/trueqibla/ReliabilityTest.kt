package com.aly.trueqibla

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class ReliabilityTest {
    @Test fun declinationIsAddedExactlyOnceWithEastPositive() {
        assertEquals(5.0, Reliability.trueHeading(355.0, 10.0), 1e-9)
        assertEquals(345.0, Reliability.trueHeading(355.0, -10.0), 1e-9)
        assertEquals(0.0, Reliability.trueHeading(0.0, 0.0), 1e-9)
    }
    @Test fun anglesWrapAcrossNorth() {
        assertEquals(1.0, Astro.norm360(721.0), 1e-10)
        assertEquals(359.0, Astro.norm360(-1.0), 1e-10)
        assertEquals(2.0, Astro.norm180(1.0 - 359.0), 1e-10)
        assertEquals(-2.0, Astro.norm180(359.0 - 1.0), 1e-10)
    }

    @Test fun globalBearingsMatchIndependentTangentPlaneProjection() {
        // Project the destination's 3D unit vector onto local east and north.
        // Covers hemispheres, date line, high latitudes and a grid of 629 nonsingular positions.
        val kLat = Math.toRadians(Astro.KAABA_LAT)
        val kLon = Math.toRadians(Astro.KAABA_LON)
        val k = doubleArrayOf(cos(kLat) * cos(kLon), cos(kLat) * sin(kLon), sin(kLat))
        for (lat in -90..90 step 10) for (lon in -180..180 step 10) {
            if (abs(lat) == 90) continue
            val p = Math.toRadians(lat.toDouble()); val l = Math.toRadians(lon.toDouble())
            val east = -sin(l) * k[0] + cos(l) * k[1]
            val north = -sin(p) * cos(l) * k[0] - sin(p) * sin(l) * k[1] + cos(p) * k[2]
            val expected = Astro.norm360(Math.toDegrees(atan2(east, north)))
            assertEquals("$lat,$lon", expected, Astro.qibla(lat.toDouble(), lon.toDouble()), 1e-9)
        }
        assertEquals(Astro.qibla(0.0, -180.0), Astro.qibla(0.0, 180.0), 1e-9)
    }

    @Test fun cardinalBearingsAndDistance() {
        assertEquals(0.0, Astro.qibla(0.0, Astro.KAABA_LON), 1e-9)
        assertEquals(180.0, Astro.qibla(40.0, Astro.KAABA_LON), 1e-9)
        assertEquals(0.0, Astro.distanceKm(Astro.KAABA_LAT, Astro.KAABA_LON), 1e-9)
        assertEquals(PI * 6371.0088, Astro.distanceKm(-Astro.KAABA_LAT, Astro.KAABA_LON - 180), 0.001)
        // Independent common spherical reference, New York -> Kaaba.
        assertEquals(58.48, Astro.qibla(40.7128, -74.0060), 0.02)
    }

    @Test fun invalidOrNonUniqueBearingsAreNotNorth() {
        for ((lat, lon) in listOf(Double.NaN to 0.0, 0.0 to Double.POSITIVE_INFINITY,
            91.0 to 0.0, 0.0 to 181.0, 90.0 to 0.0, -90.0 to 0.0,
            Astro.KAABA_LAT to Astro.KAABA_LON, -Astro.KAABA_LAT to Astro.KAABA_LON - 180)) {
            assertTrue("$lat,$lon", Astro.qibla(lat, lon).isNaN())
        }
    }

    @Test fun locationErrorSuppressesUnstableDirections() {
        assertFalse(Reliability.directionDefined(Astro.KAABA_LAT, Astro.KAABA_LON, 3f))
        assertFalse(Reliability.directionDefined(-Astro.KAABA_LAT, Astro.KAABA_LON - 180, 3f))
        assertFalse(Reliability.directionDefined(89.95, 0.0, 3f))
        assertFalse(Reliability.directionDefined(21.43, 39.83, 200f))
        assertTrue(Reliability.directionDefined(25.2854, 51.5310, 3000f))
    }

    @Test fun freshFixEventuallyReplacesOldMoreAccurateFix() {
        assertFalse(Reliability.acceptLocation(0, 100f, 5000, 5f))
        assertTrue(Reliability.acceptLocation(0, 100f, 31_000, 5f))
        assertTrue(Reliability.acceptLocation(0, 5f, 5000, 100f))
        assertTrue(Reliability.acceptLocation(1000, 3000f, Long.MAX_VALUE, -1f))
        assertFalse(Reliability.acceptLocation(40_000, 5f, 31_000, 100f))
    }

    @Test fun invalidLocationsNeverEnterTheFilter() {
        for (acc in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -1f))
            assertFalse(Reliability.acceptLocation(0, acc, Long.MAX_VALUE, -1f))
        assertFalse(Reliability.acceptLocation(-1, 5f, Long.MAX_VALUE, -1f))
        assertFalse(Reliability.acceptLocation(600_001, 5f, Long.MAX_VALUE, -1f))
    }

    @Test fun timestampsRejectMissingFutureAndExpiredSamples() {
        assertFalse(Reliability.fresh(100, 0, 1500))
        assertFalse(Reliability.fresh(100, 101, 1500))
        assertTrue(Reliability.fresh(1600, 100, 1500))
        assertFalse(Reliability.fresh(1601, 100, 1500))
        assertTrue(Reliability.fresh(30_100, 100, Reliability.HOLD_MAX_AGE_MS))
        assertFalse(Reliability.fresh(30_101, 100, Reliability.HOLD_MAX_AGE_MS))
    }

    private val identity = floatArrayOf(1f,0f,0f, 0f,1f,0f, 0f,0f,1f)

    @Test fun displayRotationUsesScreenTopIncludingNaturalLandscapeDevices() {
        assertEquals(0.0, Reliability.heading(identity, 0)!!, 1e-9)
        assertEquals(270.0, Reliability.heading(identity, 1)!!, 1e-9)
        assertEquals(180.0, Reliability.heading(identity, 2)!!, 1e-9)
        assertEquals(90.0, Reliability.heading(identity, 3)!!, 1e-9)
        val east = floatArrayOf(0f,1f,0f, -1f,0f,0f, 0f,0f,1f)
        assertEquals(90.0, Reliability.heading(east, 0)!!, 1e-9)
    }

    @Test fun uprightFaceDownAndInvalidMatricesHaveNoHeading() {
        assertNull(Reliability.heading(identity.copyOf().also { it[8] = 0f }, 0))
        assertNull(Reliability.heading(identity.copyOf().also { it[8] = -1f }, 0))
        assertNull(Reliability.heading(identity.copyOf().also { it[1] = Float.NaN }, 0))
        assertNull(Reliability.heading(floatArrayOf(), 0))
    }

    @Test fun moonEphemerisAndShadowAzimuthAreValid() {
        val ms = 1704067200000L // 2024-01-01T00:00:00Z
        val (az, alt) = Astro.moon(ms, 21.4225, 39.8262)
        assertTrue(az.isFinite() && az in 0.0..360.0)
        assertTrue(alt.isFinite() && alt in -90.0..90.0)
        assertEquals(180.0, Astro.shadowAzimuth(0.0), 1e-9)
        assertEquals(90.0, Astro.shadowAzimuth(270.0), 1e-9)
    }

    @Test fun nearKaabaBearingUncertaintyReflectsGpsAccuracy() {
        // ~400m north of Kaaba
        val nearLat = Astro.KAABA_LAT + 0.0036
        val nearLon = Astro.KAABA_LON
        assertTrue(Reliability.isNearKaaba(nearLat, nearLon))
        val err10m = Reliability.bearingUncertaintyDeg(nearLat, nearLon, 10f)
        val err40m = Reliability.bearingUncertaintyDeg(nearLat, nearLon, 40f)
        assertTrue("10m at ~400m should be ~1.4°, got $err10m", err10m in 1.0..2.0)
        assertTrue("40m at ~400m should be ~5.7°, got $err40m", err40m in 5.0..6.5)

        // Far from Kaaba (Riyadh ~800 km): 50m GPS error is negligible (< 0.01°)
        assertFalse(Reliability.isNearKaaba(24.7136, 46.6753))
        assertTrue(Reliability.bearingUncertaintyDeg(24.7136, 46.6753, 50f) < 0.01)
    }

    @Test fun kaabaTestModeAllowedOnlyNearKaabaWhenSuppressed() {
        // ~320m north of Kaaba with 100m network accuracy -> suppressed normally, test mode allowed
        val nearLat = Astro.KAABA_LAT + 0.0029
        val nearLon = Astro.KAABA_LON
        assertFalse(Reliability.directionDefined(nearLat, nearLon, 100f))
        assertTrue(Reliability.canTestAtKaaba(nearLat, nearLon, 100f))

        // Same spot with tight 10m GPS -> direction already defined, no test override needed
        assertTrue(Reliability.directionDefined(nearLat, nearLon, 10f))
        assertFalse(Reliability.canTestAtKaaba(nearLat, nearLon, 10f))

        // Exact Kaaba point (qibla is NaN) -> never allowed
        assertFalse(Reliability.canTestAtKaaba(Astro.KAABA_LAT, Astro.KAABA_LON, 100f))

        // Antipode, pole, or outside 1.5 km -> never allowed
        assertFalse(Reliability.canTestAtKaaba(-Astro.KAABA_LAT, Astro.KAABA_LON - 180, 100f))
        assertFalse(Reliability.canTestAtKaaba(89.95, 0.0, 100f))
        assertFalse(Reliability.canTestAtKaaba(24.7136, 46.6753, 3000f))
    }

    @Test fun deviceTrimClampsWrapsAndRejectsLargeOffsets() {
        assertEquals(4.0, Reliability.applyDeviceTrim(358.0, 6.0), 1e-9)
        assertEquals(354.0, Reliability.applyDeviceTrim(2.0, -8.0), 1e-9)
        assertEquals(20.0, Reliability.applyDeviceTrim(0.0, 35.0), 1e-9)
        assertEquals(340.0, Reliability.applyDeviceTrim(0.0, -45.0), 1e-9)
        assertEquals(15.0, Reliability.applyDeviceTrim(15.0, Double.NaN), 1e-9)

        assertEquals(5.5, Reliability.computeDeviceTrim(2.0, 356.5)!!, 1e-9)
        assertEquals(-7.0, Reliability.computeDeviceTrim(355.0, 2.0)!!, 1e-9)
        assertNull(Reliability.computeDeviceTrim(100.0, 75.0))
        assertNull(Reliability.computeDeviceTrim(Double.NaN, 10.0))

        assertEquals(-7.8, Reliability.normalizeDeviceTrim(-7.8), 1e-9)
        assertEquals(5.2, Reliability.normalizeDeviceTrim(5.2), 1e-9)
        assertEquals(20.0, Reliability.normalizeDeviceTrim(35.0), 1e-9)
        assertEquals(-20.0, Reliability.normalizeDeviceTrim(-25.0), 1e-9)
        assertEquals(0.0, Reliability.normalizeDeviceTrim(0.04), 1e-9)
        assertEquals(0.0, Reliability.normalizeDeviceTrim(-0.04), 1e-9)
        assertEquals(0.0, Reliability.normalizeDeviceTrim(0.0), 1e-9)
        assertEquals(0.0, Reliability.normalizeDeviceTrim(Double.NaN), 1e-9)
        assertEquals(0.0, Reliability.normalizeDeviceTrim(Double.POSITIVE_INFINITY), 1e-9)
    }

    @Test fun makkahSolarAzimuthVectorsAndZeroDeclinationSkyCalibration() {
        // Makkah (Kaaba): lat = 21.422487, lon = 39.826206 (UTC+3; solar noon ~09:20 UTC in Dec)
        val dec21MorningUtc = java.time.Instant.parse("2025-12-21T06:00:00Z").toEpochMilli()
        val dec21NoonUtc = java.time.Instant.parse("2025-12-21T09:19:00Z").toEpochMilli()
        val dec21AfternoonUtc = java.time.Instant.parse("2025-12-21T12:30:00Z").toEpochMilli()

        val (amAz, amAlt) = Astro.sun(dec21MorningUtc, Astro.KAABA_LAT, Astro.KAABA_LON)
        assertTrue("Makkah Dec morning sun should be ESE (115°..140°), got $amAz", amAz in 115.0..140.0)
        assertTrue("Makkah Dec morning sun altitude should be > 20°, got $amAlt", amAlt > 20.0)

        val (noonAz, noonAlt) = Astro.sun(dec21NoonUtc, Astro.KAABA_LAT, Astro.KAABA_LON)
        assertTrue("Makkah Dec solar noon should be due South (~180°), got $noonAz", abs(Astro.norm180(noonAz - 180.0)) < 2.0)
        assertTrue("Makkah Dec solstice noon altitude should be ~45.1°, got $noonAlt", abs(noonAlt - 45.14) < 0.6)

        val (pmAz, pmAlt) = Astro.sun(dec21AfternoonUtc, Astro.KAABA_LAT, Astro.KAABA_LON)
        assertTrue("Makkah Dec afternoon sun should be WSW (220°..245°), got $pmAz", pmAz in 220.0..245.0)
        assertTrue("Makkah Dec afternoon sun altitude should be > 20°, got $pmAlt", pmAlt > 20.0)

        // Declination applied ONCE for magnetometer (Makkah East declination ~ +4.3°):
        val magReading = 175.7
        val makkahDeclinationEast = 4.3
        assertEquals(180.0, Reliability.trueHeading(magReading, makkahDeclinationEast), 1e-9)

        // Sky calibration anchors directly against True Sun Azimuth with ZERO declination applied:
        val gyroHeading = 112.0
        val skyOffset = Reliability.skyCalibrationOffset(noonAz, gyroHeading)!!
        val resolved = Reliability.resolveSkyHeading(gyroHeading, skyOffset)
        assertEquals(noonAz, resolved, 1e-9)
        // Turning 30° clockwise on gyro must advance resolved heading by exactly 30° (no declination shift)
        assertEquals(Astro.norm360(noonAz + 30.0), Reliability.resolveSkyHeading(gyroHeading + 30.0, skyOffset), 1e-9)
    }

    @Test fun tiltedHeadingSupports3dAimingTowardSun() {
        // Construct a 3D rotation matrix for azimuth = 135° (SE) pitched upward by 60° toward the Sun
        val az = Math.toRadians(135.0)
        val pitch = Math.toRadians(60.0)
        val sA = sin(az); val cA = cos(az)
        val sP = sin(pitch); val cP = cos(pitch)
        // Device +X (right) = (cos(az), -sin(az), 0)
        // Device +Y (top edge aimed up at sun) = (sin(az)*cos(pitch), cos(az)*cos(pitch), sin(pitch))
        // Device +Z (screen normal) = (-sin(az)*sin(pitch), -cos(az)*sin(pitch), cos(pitch))
        val r = floatArrayOf(
            cA.toFloat(), (sA * cP).toFloat(), (-sA * sP).toFloat(),
            (-sA).toFloat(), (cA * cP).toFloat(), (-cA * sP).toFloat(),
            0f, sP.toFloat(), cP.toFloat()
        )
        // Flat heading rejects 60° pitch (r[8] = 0.5 < 0.7071), while tiltedHeading recovers exact 135°
        assertNull(Reliability.heading(r, 0))
        val tilted = Reliability.tiltedHeading(r, 0)
        assertNotNull(tilted)
        assertEquals(135.0, tilted!!, 1e-4)
    }

    @Test fun dynamicGpsProximityUncertaintyAt50m100mAnd1000m() {
        // Exact atan2(accuracyMeters, distanceMeters) verification
        assertEquals(Math.toDegrees(atan2(10.0, 50.0)), Reliability.bearingUncertaintyDeg(10.0, 50.0), 1e-9)
        assertEquals(Math.toDegrees(atan2(10.0, 100.0)), Reliability.bearingUncertaintyDeg(10.0, 100.0), 1e-9)
        assertEquals(Math.toDegrees(atan2(10.0, 1000.0)), Reliability.bearingUncertaintyDeg(10.0, 1000.0), 1e-9)
        assertEquals(45.0, Reliability.bearingUncertaintyDeg(50.0, 50.0), 1e-9)
        assertEquals(180.0, Reliability.bearingUncertaintyDeg(10.0, 0.0), 1e-9)

        // Great-circle coordinate checks at ~50m, ~100m, ~1000m north of Kaaba with 10m GPS accuracy
        val degPerMeter = 1.0 / 111_195.0
        val err50m = Reliability.bearingUncertaintyDeg(Astro.KAABA_LAT + 50.0 * degPerMeter, Astro.KAABA_LON, 10f)
        val err100m = Reliability.bearingUncertaintyDeg(Astro.KAABA_LAT + 100.0 * degPerMeter, Astro.KAABA_LON, 10f)
        val err1000m = Reliability.bearingUncertaintyDeg(Astro.KAABA_LAT + 1000.0 * degPerMeter, Astro.KAABA_LON, 10f)

        assertTrue("10m accuracy at 50m should be ~11.3°, got $err50m", abs(err50m - 11.31) < 0.3)
        assertTrue("10m accuracy at 100m should be ~5.7°, got $err100m", abs(err100m - 5.71) < 0.2)
        assertTrue("10m accuracy at 1000m should be ~0.57°, got $err1000m", abs(err1000m - 0.573) < 0.05)
    }

    @Test fun alignmentHysteresisPreventsBoundaryChatter() {
        val h = AlignmentHysteresis(lockDeg = 2.5, unlockDeg = 4.5)
        assertFalse(h.update(3.0, trustworthy = true))
        assertFalse(h.aligned)
        // Entering lock zone triggers once
        assertTrue(h.update(2.4, trustworthy = true))
        assertTrue(h.aligned)
        // Hovering around 3.0°–4.4° stays locked without re-triggering
        assertFalse(h.update(3.1, trustworthy = true))
        assertTrue(h.aligned)
        assertFalse(h.update(4.4, trustworthy = true))
        assertTrue(h.aligned)
        // Crossing unlock threshold exits lock
        assertFalse(h.update(4.6, trustworthy = true))
        assertFalse(h.aligned)
        // Untrustworthy reading always clears lock
        assertTrue(h.update(1.0, trustworthy = true))
        assertFalse(h.update(1.0, trustworthy = false))
        assertFalse(h.aligned)
    }

    @Test fun topEdgeElevationMatchesExpectedAngles() {
        assertEquals(0.0, Reliability.topEdgeElevationDeg(floatArrayOf(0f, 0f, 1f), 0), 1e-6)
        assertEquals(30.0, Reliability.topEdgeElevationDeg(floatArrayOf(0f, 0.5f, 0.866f), 0), 1e-4)
        assertEquals(90.0, Reliability.topEdgeElevationDeg(floatArrayOf(0f, 1f, 0f), 0), 1e-6)
    }

    @Test fun sunOverKaabaResultIsCachedAndConsistent() {
        val first = Astro.sunOverKaaba(2026)
        val second = Astro.sunOverKaaba(2026)
        assertSame(first, second)
        assertEquals(2, first.size)
    }

    @Test fun locationWaitPhaseDetectsOffSearchingAndSlowIndoorFix() {
        assertEquals(
            Reliability.LocationWaitPhase.IDLE,
            Reliability.locationWaitPhase(locationEnabled = true, waiting = false, elapsedMs = 20_000L)
        )
        assertEquals(
            Reliability.LocationWaitPhase.LOCATION_OFF,
            Reliability.locationWaitPhase(locationEnabled = false, waiting = true, elapsedMs = 0L)
        )
        assertEquals(
            Reliability.LocationWaitPhase.SEARCHING,
            Reliability.locationWaitPhase(locationEnabled = true, waiting = true, elapsedMs = 3_500L)
        )
        assertEquals(
            Reliability.LocationWaitPhase.SEARCHING_SLOW,
            Reliability.locationWaitPhase(locationEnabled = true, waiting = true, elapsedMs = Reliability.LOCATION_SLOW_HINT_MS)
        )
        assertEquals(0L, Reliability.locationWaitSeconds(-500L))
        assertEquals(12L, Reliability.locationWaitSeconds(12_400L))
    }
}
