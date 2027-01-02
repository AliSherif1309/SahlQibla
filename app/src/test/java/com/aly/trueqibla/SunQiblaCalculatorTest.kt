package com.aly.trueqibla

import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SunQiblaCalculatorTest {

    private fun utcMs(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun solarPositionEquinoxNoonNearEquator() {
        // March 20 equinox solar noon at (0°, 0°) is ~12:07 UTC due to equation of time (~-7.5 min)
        val pos = SunQiblaCalculator.solarPosition(utcMs(2026, 3, 20, 12, 7), 0.0, 0.0)
        assertTrue("Sun must be above horizon at equinox noon", pos.isSunAboveHorizon)
        assertTrue("Expected near-zenith altitude > 87°, got ${pos.altitudeDeg}", pos.altitudeDeg > 87.0)
    }

    @Test
    fun solarPositionMorningEastAfternoonWestMidnightBelow() {
        // Equinox at equator (0°, 0°): morning ~07:30 UTC in East (~90°), afternoon ~16:30 UTC in West (~270°), midnight below horizon
        val morning = SunQiblaCalculator.solarPosition(utcMs(2026, 3, 20, 7, 30), 0.0, 0.0)
        assertTrue(morning.isSunAboveHorizon)
        assertEquals(90.0, morning.azimuthDeg, 3.0)

        val afternoon = SunQiblaCalculator.solarPosition(utcMs(2026, 3, 20, 16, 30), 0.0, 0.0)
        assertTrue(afternoon.isSunAboveHorizon)
        assertEquals(270.0, afternoon.azimuthDeg, 3.0)

        val midnight = SunQiblaCalculator.solarPosition(utcMs(2026, 3, 20, 0, 7), 0.0, 0.0)
        assertFalse("Sun must be below horizon at midnight", midnight.isSunAboveHorizon)
        assertTrue("Expected negative altitude at midnight, got ${midnight.altitudeDeg}", midnight.altitudeDeg < -80.0)
    }

    @Test
    fun wgs84GeodesicToKaabaReferenceCities() {
        // Reference WGS-84 ellipsoidal bearing & surface distance to Kaaba (21.422487, 39.826206)
        data class RefCity(val name: String, val lat: Double, val lon: Double, val expBearing: Double, val expKm: Double)
        val cities = listOf(
            RefCity("Doha", 25.2854, 51.5310, 252.73, 1270.4),
            RefCity("Cairo", 30.0444, 31.2357, 135.98, 1285.6),
            RefCity("London", 51.5074, -0.1278, 118.87, 4794.8),
            RefCity("Jakarta", -6.2088, 106.8456, 295.02, 7922.2),
            RefCity("New York", 40.7128, -74.0060, 58.40, 10323.9)
        )
        for (city in cities) {
            val g = SunQiblaCalculator.wgs84GeodesicToKaaba(city.lat, city.lon)
            val bearErr = abs(Astro.norm180(g.bearingDeg - city.expBearing))
            assertTrue("${city.name} bearing error too large: got ${g.bearingDeg}, exp ${city.expBearing}", bearErr < 0.05)
            assertEquals("${city.name} distance mismatch", city.expKm, g.distanceKm, 0.5)
        }
    }

    @Test
    fun wgs84GeodesicCoincidentAndInvalidPoints() {
        val atKaaba = SunQiblaCalculator.wgs84GeodesicToKaaba(
            SunQiblaCalculator.KAABA_LAT,
            SunQiblaCalculator.KAABA_LON
        )
        assertEquals(0.0, atKaaba.distanceKm, 1e-6)
        assertTrue(atKaaba.bearingDeg.isNaN())

        val invalid = SunQiblaCalculator.wgs84GeodesicToKaaba(Double.NaN, 39.8)
        assertTrue(invalid.bearingDeg.isNaN())
        assertTrue(invalid.distanceKm.isNaN())
    }

    @Test
    fun verifySunToKaabaDeltaAndWraparound() {
        // Doha morning: Sun in East (~100°), Kaaba in WSW (~252.9°). Shortest angle = +152.9° or -152.9° (always in [-180, 180])
        val v = SunQiblaCalculator.verify(utcMs(2026, 3, 20, 5, 0), 25.2854, 51.5310)
        assertTrue("Sun should be up for Doha morning verification", v.canVerifyNow)
        assertTrue(v.sunToKaabaDeltaDeg in -180.0..180.0)
        val reconstructed = Astro.norm360(v.solar.azimuthDeg + v.sunToKaabaDeltaDeg)
        assertEquals(v.kaaba.bearingDeg, reconstructed, 1e-6)

        // Wraparound check: 350° sun vs 10° target -> +20°
        assertEquals(20.0, Astro.norm180(10.0 - 350.0), 1e-9)
        assertEquals(-20.0, Astro.norm180(350.0 - 10.0), 1e-9)
    }

    @Test
    fun verifyNightCannotVerifyNow() {
        val night = SunQiblaCalculator.verify(utcMs(2026, 3, 20, 22, 0), 25.2854, 51.5310)
        assertFalse(night.solar.isSunAboveHorizon)
        assertFalse(night.canVerifyNow)
    }

    @Test
    fun magneticFieldAnomalyThresholds() {
        val weak = SunQiblaCalculator.evaluateFieldStrength(19.9)
        assertEquals(SunQiblaCalculator.MagneticFieldStatus.WEAK_ANOMALY, weak.status)
        assertTrue(weak.isAnomalous)

        val lowBound = SunQiblaCalculator.evaluateFieldStrength(20.0)
        assertEquals(SunQiblaCalculator.MagneticFieldStatus.NORMAL, lowBound.status)
        assertFalse(lowBound.isAnomalous)

        val normal = SunQiblaCalculator.evaluateFieldStrength(44.0)
        assertEquals(SunQiblaCalculator.MagneticFieldStatus.NORMAL, normal.status)
        assertFalse(normal.isAnomalous)

        val highBound = SunQiblaCalculator.evaluateFieldStrength(75.0)
        assertEquals(SunQiblaCalculator.MagneticFieldStatus.NORMAL, highBound.status)
        assertFalse(highBound.isAnomalous)

        val strong = SunQiblaCalculator.evaluateFieldStrength(75.1)
        assertEquals(SunQiblaCalculator.MagneticFieldStatus.STRONG_ANOMALY, strong.status)
        assertTrue(strong.isAnomalous)

        val unknown = SunQiblaCalculator.evaluateFieldStrength(Double.NaN)
        assertEquals(SunQiblaCalculator.MagneticFieldStatus.UNKNOWN, unknown.status)
        assertFalse(unknown.isAnomalous)
    }

    @Test
    fun sahlPrayerPillFormattingEnAndAr() {
        val now = Instant.parse("2026-04-10T11:42:00Z").toEpochMilli()
        val asr = Instant.parse("2026-04-10T12:24:00Z").toEpochMilli() // +42m

        val en = SahlPrayerPillClient.formatNextPrayerLabel("asr", asr, now, isArabic = false, zoneId = ZoneOffset.UTC)
        assertEquals("Asr · 12:24 (in 42m)", en)

        val ar = SahlPrayerPillClient.formatNextPrayerLabel("asr", asr, now, isArabic = true, zoneId = ZoneOffset.UTC)
        assertEquals("العصر · 12:24 (بعد 42 د)", ar)

        // Far away (> 180m): omit countdown
        val farIsha = Instant.parse("2026-04-10T18:00:00Z").toEpochMilli()
        assertEquals(
            "Isha · 18:00",
            SahlPrayerPillClient.formatNextPrayerLabel("isha", farIsha, now, isArabic = false, zoneId = ZoneOffset.UTC)
        )
        assertNotNull(
            SahlPrayerPillClient.formatNextPrayerLabel("fajr", farIsha, now, isArabic = true, zoneId = ZoneOffset.UTC)
        )

        // Graceful null handling on blank or invalid epoch
        assertNull(SahlPrayerPillClient.formatNextPrayerLabel("", asr, now, false, ZoneOffset.UTC))
        assertNull(SahlPrayerPillClient.formatNextPrayerLabel("asr", 0L, now, false, ZoneOffset.UTC))
    }
}
