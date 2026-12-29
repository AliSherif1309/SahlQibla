package com.aly.trueqibla

import com.aly.trueqibla.CompassLockEngine.FieldQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompassLockEngineTest {

    @Test
    fun singleFrameMagnetometerSpikeDoesNotResetGoodLockWhileSustainedInterferenceDropsToBad() {
        val engine = CompassLockEngine()
        val expectedB = 45.0
        val expectedDip = 35.0
        val horizNt = 36_000f

        // 4 clean frames at 50 Hz (20 ms apart) establish a clean field and start goodSince
        var t = 1_000L
        repeat(4) {
            engine.pushFieldSample(45.2, 35.3)
            val (se, de) = engine.fieldError(expectedB, expectedDip)!!
            val q = CompassLockEngine.evaluateQuality(se, de, horizNt)
            assertEquals(FieldQuality.GOOD, q)
            assertFalse(engine.updateGoodLock(true, t))
            t += 20L
        }
        assertEquals(1_000L, engine.goodSince)

        // Single huge magnetometer spike (e.g., 95 µT, 72° dip) must be rejected by 5-sample median
        engine.pushFieldSample(95.0, 72.0)
        val (seSpike, deSpike) = engine.fieldError(expectedB, expectedDip)!!
        assertEquals(FieldQuality.GOOD, CompassLockEngine.evaluateQuality(seSpike, deSpike, horizNt))
        assertFalse(engine.updateGoodLock(true, t))
        assertEquals("Single spike must not reset goodSince", 1_000L, engine.goodSince)

        // Clean frames resume and settle past 300 ms without restart
        t = 1_320L
        engine.pushFieldSample(45.1, 35.2)
        val (seClean, deClean) = engine.fieldError(expectedB, expectedDip)!!
        assertEquals(FieldQuality.GOOD, CompassLockEngine.evaluateQuality(seClean, deClean, horizNt))
        assertTrue("Clean lock should settle at 320 ms without spike restart", engine.updateGoodLock(true, t))

        // Sustained interference (3 consecutive bad frames) immediately flips median to BAD and clears goodSince
        for (i in 0 until 3) {
            t += 20L
            engine.pushFieldSample(88.0, 68.0)
        }
        val (seBad, deBad) = engine.fieldError(expectedB, expectedDip)!!
        assertEquals(FieldQuality.BAD, CompassLockEngine.evaluateQuality(seBad, deBad, horizNt))

        // 2 brief glitch frames stay within grace, 3rd bad frame immediately clears goodSince
        assertFalse(engine.updateGoodLock(false, t))
        assertEquals(1_000L, engine.goodSince)
        assertFalse(engine.updateGoodLock(false, t + 20L))
        assertEquals(1_000L, engine.goodSince)
        assertFalse(engine.updateGoodLock(false, t + 40L))
        assertEquals("Sustained interference must clear goodSince", 0L, engine.goodSince)
    }

    @Test
    fun glitchGraceExpiresAfter120MsEvenOnTwoSamples() {
        val engine = CompassLockEngine()
        assertFalse(engine.updateGoodLock(true, 1_000L))
        assertEquals(1_000L, engine.goodSince)
        // First bad frame starts grace window at 1_100
        assertFalse(engine.updateGoodLock(false, 1_100L))
        assertEquals(1_000L, engine.goodSince)
        // Second bad frame after 130 ms (> 120 ms) clears goodSince
        assertFalse(engine.updateGoodLock(false, 1_230L))
        assertEquals(0L, engine.goodSince)
    }

    @Test
    fun corroboratedGoodBandRequiresHighAccuracyFusedRawAgreementAndSteadiness() {
        val horizNt = 36_000f
        // se = 0.085, de = 4.5° is outside strict (0.07, 4.0°) but inside corroborated (0.10, 5.5°)
        assertEquals(
            FieldQuality.GOOD,
            CompassLockEngine.evaluateQuality(
                se = 0.085,
                de = 4.5,
                horizontalStrengthNt = horizNt,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                fusedVsRawDeg = 1.4,
                turnRateDegPerSec = 5.0
            )
        )

        // Strictly reject when fusedVsRaw >= 2.0°
        assertEquals(
            FieldQuality.FAIR,
            CompassLockEngine.evaluateQuality(
                se = 0.085,
                de = 4.5,
                horizontalStrengthNt = horizNt,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                fusedVsRawDeg = 2.0,
                turnRateDegPerSec = 5.0
            )
        )

        // Strictly reject when fusedVsRaw is NaN
        assertEquals(
            FieldQuality.FAIR,
            CompassLockEngine.evaluateQuality(
                se = 0.085,
                de = 4.5,
                horizontalStrengthNt = horizNt,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                fusedVsRawDeg = Double.NaN,
                turnRateDegPerSec = 5.0
            )
        )

        // Strictly reject when magAccuracy is not HIGH (MEDIUM or LOW)
        assertEquals(
            FieldQuality.FAIR,
            CompassLockEngine.evaluateQuality(
                se = 0.085,
                de = 4.5,
                horizontalStrengthNt = horizNt,
                magAccuracy = CompassLockEngine.ACCURACY_MEDIUM,
                fusedVsRawDeg = 0.8,
                turnRateDegPerSec = 3.0
            )
        )
        assertEquals(
            FieldQuality.FAIR,
            CompassLockEngine.evaluateQuality(
                se = 0.085,
                de = 4.5,
                horizontalStrengthNt = horizNt,
                magAccuracy = CompassLockEngine.ACCURACY_LOW,
                fusedVsRawDeg = 0.8,
                turnRateDegPerSec = 3.0
            )
        )

        // Strictly reject when device is turning (>= 15°/s)
        assertEquals(
            FieldQuality.FAIR,
            CompassLockEngine.evaluateQuality(
                se = 0.085,
                de = 4.5,
                horizontalStrengthNt = horizNt,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                fusedVsRawDeg = 0.8,
                turnRateDegPerSec = 15.0
            )
        )
    }

    @Test
    fun rotationVectorHeadingAccuracy15To25CorroboratedWhileOver25HardBlocked() {
        val deg20 = Math.toRadians(20.0).toFloat()
        val deg26 = Math.toRadians(26.0).toFloat()

        // 20° heading accuracy is allowed when corroborated
        assertEquals(
            CompassLockEngine.ACCURACY_HIGH,
            CompassLockEngine.effectiveRotationAccuracy(
                reportedRotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingAccuracyRad = deg20,
                magAccuracy = CompassLockEngine.ACCURACY_MEDIUM,
                fieldPassesGood = true,
                fusedVsRawDeg = 2.1
            )
        )

        // 20° heading accuracy is blocked when fusedVsRaw > 2.5°
        assertEquals(
            CompassLockEngine.ACCURACY_UNRELIABLE,
            CompassLockEngine.effectiveRotationAccuracy(
                reportedRotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingAccuracyRad = deg20,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                fieldPassesGood = true,
                fusedVsRawDeg = 2.6
            )
        )

        // 20° heading accuracy is blocked when field does not pass GOOD
        assertEquals(
            CompassLockEngine.ACCURACY_UNRELIABLE,
            CompassLockEngine.effectiveRotationAccuracy(
                reportedRotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingAccuracyRad = deg20,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                fieldPassesGood = false,
                fusedVsRawDeg = 1.0
            )
        )

        // > 25° is ALWAYS hard-blocked even when everything else looks clean
        assertEquals(
            CompassLockEngine.ACCURACY_UNRELIABLE,
            CompassLockEngine.effectiveRotationAccuracy(
                reportedRotAccuracy = CompassLockEngine.ACCURACY_HIGH,
                headingAccuracyRad = deg26,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                fieldPassesGood = true,
                fusedVsRawDeg = 0.5
            )
        )
    }

    @Test
    fun roomAveragingOffByDefaultCleanGoodNeverBlendsAndHighEarthMatchBypassesRoomBias() {
        assertFalse("Room averaging must be OFF by default", QiblaStore.DEFAULT_ROOM_AVERAGE_ENABLED)

        // Build a converged 3-spot tuner offset around +25°
        val tuner = CompassTuner()
        var t = 1_000L
        for (spot in 0 until 3) {
            repeat(4) {
                tuner.addSample(
                    dDeg = 25.0 + spot * 0.5,
                    gameHeadingDeg = spot * 20.0,
                    se = 0.08,
                    de = 4.2,
                    bStrength = 44.0,
                    bDip = 33.0,
                    turnRateDegPerSec = 0.0,
                    calibrated = true,
                    spot = spot,
                    nowMs = t
                )
                t += 200L
            }
        }
        assertTrue(tuner.lastResult.ready)
        assertNotNull(tuner.effectiveRoomBiasDeg())

        // With room-averaging OFF (default), effective room bias is null (0.0 applied)
        assertNull(tuner.effectiveRoomBiasDeg(se = 0.08, de = 4.2, roomAverageEnabled = false))

        // Clean GOOD lock ALWAYS uses pure Earth-field offset with ZERO blend from older tuner offset
        val pureMeasured = -10.0
        assertEquals(pureMeasured, CompassLockEngine.resolveCleanGoodOffset(pureMeasured), 1e-9)

        // Even when opted IN, earthFieldMatch >= 0.75 (e.g., se = 0.05, de = 3.0 -> match = 0.80) bypasses roomBias
        assertTrue(CompassTuner.earthFieldMatch(0.05, 3.0) >= CompassTuner.CLEAN_FIELD_BYPASS_MATCH)
        assertNull(tuner.effectiveRoomBiasDeg(se = 0.05, de = 3.0, roomAverageEnabled = true))

        // In a fair indoor field below 0.75 match (e.g., se = 0.08, de = 4.5 -> match = 0.68), opted-in roomBias applies
        assertTrue(CompassTuner.earthFieldMatch(0.08, 4.5) < CompassTuner.CLEAN_FIELD_BYPASS_MATCH)
        assertNotNull(tuner.effectiveRoomBiasDeg(se = 0.08, de = 4.5, roomAverageEnabled = true))
    }

    @Test
    fun restoredGpsSnapshotIsUsableImmediatelyWhileRefreshing() {
        val lat = 24.7136
        val lon = 46.6753

        // Restored SOURCE_GPS snapshot on launch (locAt == 0L) must be usable immediately
        assertTrue(
            CompassLockEngine.isLocationUsable(
                lat = lat,
                lon = lon,
                source = QiblaStore.SOURCE_GPS,
                nowMs = 50_000L,
                locAtMs = 0L,
                restoredGpsSnapshot = true
            )
        )

        // Without a restored snapshot, locAt == 0L is not usable
        assertFalse(
            CompassLockEngine.isLocationUsable(
                lat = lat,
                lon = lon,
                source = QiblaStore.SOURCE_GPS,
                nowMs = 50_000L,
                locAtMs = 0L,
                restoredGpsSnapshot = false
            )
        )

        // Live GPS fix that expired (> 10 min) is rejected even if flag were set
        assertFalse(
            CompassLockEngine.isLocationUsable(
                lat = lat,
                lon = lon,
                source = QiblaStore.SOURCE_GPS,
                nowMs = 700_000L,
                locAtMs = 1_000L,
                restoredGpsSnapshot = false
            )
        )
    }

    @Test
    fun qiblaStoreSaveThrottlingSkipsRedundantStationaryWrites() {
        val lat = 24.7136
        val lon = 46.6753

        // First save always persists
        assertTrue(
            QiblaStore.shouldPersistLocation(
                lat = lat, lon = lon, acc = 20f, source = QiblaStore.SOURCE_GPS,
                nowMs = 10_000L, lastLat = Double.NaN, lastLon = Double.NaN,
                lastAcc = Float.NaN, lastSource = "", lastSavedAtMs = 0L
            )
        )

        // 2 seconds later while stationary with minor accuracy jitter (20m -> 18m): skip write!
        assertFalse(
            QiblaStore.shouldPersistLocation(
                lat = lat + 0.0001, lon = lon + 0.0001, acc = 18f, source = QiblaStore.SOURCE_GPS,
                nowMs = 12_000L, lastLat = lat, lastLon = lon,
                lastAcc = 20f, lastSource = QiblaStore.SOURCE_GPS, lastSavedAtMs = 10_000L
            )
        )

        // Significant accuracy improvement (80m -> 12m): persist immediately
        assertTrue(
            QiblaStore.shouldPersistLocation(
                lat = lat, lon = lon, acc = 12f, source = QiblaStore.SOURCE_GPS,
                nowMs = 12_000L, lastLat = lat, lastLon = lon,
                lastAcc = 80f, lastSource = QiblaStore.SOURCE_GPS, lastSavedAtMs = 10_000L
            )
        )

        // Location source changed: persist immediately
        assertTrue(
            QiblaStore.shouldPersistLocation(
                lat = lat, lon = lon, acc = -1f, source = QiblaStore.SOURCE_CITY,
                nowMs = 12_000L, lastLat = lat, lastLon = lon,
                lastAcc = 12f, lastSource = QiblaStore.SOURCE_GPS, lastSavedAtMs = 10_000L
            )
        )

        // Moved > 0.002°: persist immediately
        assertTrue(
            QiblaStore.shouldPersistLocation(
                lat = lat + 0.005, lon = lon, acc = 20f, source = QiblaStore.SOURCE_GPS,
                nowMs = 12_000L, lastLat = lat, lastLon = lon,
                lastAcc = 20f, lastSource = QiblaStore.SOURCE_GPS, lastSavedAtMs = 10_000L
            )
        )

        // >= 30 s elapsed while stationary: persist
        assertTrue(
            QiblaStore.shouldPersistLocation(
                lat = lat, lon = lon, acc = 20f, source = QiblaStore.SOURCE_GPS,
                nowMs = 40_000L, lastLat = lat, lastLon = lon,
                lastAcc = 20f, lastSource = QiblaStore.SOURCE_GPS, lastSavedAtMs = 10_000L
            )
        )
    }

    @Test
    fun goodLockProgressTracksSettleWindowFromZeroToOne() {
        val engine = CompassLockEngine()
        assertEquals(0f, engine.goodLockProgress(1_000L), 1e-6f)
        assertFalse(engine.updateGoodLock(true, 1_000L))
        assertEquals(0f, engine.goodLockProgress(1_000L), 1e-6f)
        assertEquals(0.5f, engine.goodLockProgress(1_150L), 1e-4f)
        assertEquals(1f, engine.goodLockProgress(1_350L), 1e-6f)
        engine.resetLockState()
        assertEquals(0f, engine.goodLockProgress(1_400L), 1e-6f)
    }
}
