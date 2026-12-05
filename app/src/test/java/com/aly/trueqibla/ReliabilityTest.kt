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
}
