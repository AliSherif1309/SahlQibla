package com.aly.trueqibla

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class InstantCleanRawLockTest {

    @Test
    fun strictCleanLocksIn250msWithCircularMeanAcrossNorth() {
        val lock = InstantCleanRawLock()
        // Raw true headings oscillating tightly around 0° (359.5° to 0.5°) with gameHeading = 0°
        val rawHeadings = listOf(359.4, 0.2, 359.8, 0.4, 359.6, 0.1)
        var last = InstantCleanRawLock.EMPTY
        for (i in rawHeadings.indices) {
            last = lock.onSample(
                gameHeadingDeg = 0.0,
                rawTrueHeadingDeg = rawHeadings[i],
                se = 0.03,
                de = 1.5,
                he = 0.02,
                horizontalStrengthNt = 28_000f,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                turnRateDegPerSec = 5.0,
                activeSpike = false,
                nowMs = 1000L + i * 50L // 6 samples over 250ms
            )
            if (i < 5) {
                assertFalse("Should not lock before 250ms / 6 samples", last.locked)
            }
        }
        assertTrue(last.locked)
        assertEquals(InstantCleanRawLock.Mode.STRICT_CLEAN, last.mode)
        assertTrue(lock.isLiveStrictClean)
        assertTrue("Expected mean near 0°, got ${last.meanOffsetDeg}", abs(last.meanOffsetDeg) < 0.2)
        assertTrue(last.spreadDeg <= InstantCleanRawLock.STRICT_MAX_SPREAD_DEG)
        assertEquals(6, last.sampleCount)
    }

    @Test
    fun refusesMediumAndLowAccuracyInBothModes() {
        for (acc in listOf(CompassLockEngine.ACCURACY_MEDIUM, CompassLockEngine.ACCURACY_LOW, CompassLockEngine.ACCURACY_UNRELIABLE)) {
            val lock = InstantCleanRawLock()
            var last = InstantCleanRawLock.EMPTY
            for (i in 0 until 20) {
                last = lock.onSample(
                    gameHeadingDeg = 10.0,
                    rawTrueHeadingDeg = 15.0,
                    se = 0.02,
                    de = 1.0,
                    he = 0.01,
                    horizontalStrengthNt = 28_000f,
                    magAccuracy = acc,
                    turnRateDegPerSec = 0.0,
                    activeSpike = false,
                    nowMs = 1000L + i * 60L
                )
                assertFalse("Must never lock with accuracy=$acc", last.locked)
            }
            assertFalse(lock.isLiveStrictClean)
        }
    }

    @Test
    fun refusesSpikeFastTurningAndExcessiveSpread() {
        // Active spike
        val spikeLock = InstantCleanRawLock()
        for (i in 0 until 10) {
            val r = spikeLock.onSample(0.0, 20.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 0.0, activeSpike = true, 1000L + i * 50L)
            assertFalse(r.locked)
        }

        // Fast turning in strict mode (>= 25 deg/s)
        val turnLock = InstantCleanRawLock()
        for (i in 0 until 10) {
            val r = turnLock.onSample(0.0, 20.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 26.0, activeSpike = false, 1000L + i * 50L)
            assertFalse(r.locked)
        }

        // Strict spread > 2.0° clears buffer immediately
        val spreadLock = InstantCleanRawLock()
        val noisy = listOf(10.0, 10.5, 11.0, 12.2) // 12.2 - 10.0 = 2.2° > 2.0°
        for (i in noisy.indices) {
            val r = spreadLock.onSample(0.0, noisy[i], 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 0.0, false, 1000L + i * 50L)
            assertFalse(r.locked)
        }
        assertEquals(0, spreadLock.lastResult.sampleCount)
    }

    @Test
    fun horizontalCleanLocksIn600msWithFloorRebarDipError() {
        val lock = InstantCleanRawLock()
        var last = InstantCleanRawLock.EMPTY
        for (i in 0 until 13) {
            val offset = if (i % 2 == 0) 42.0 else 42.8 // spread = 0.8° <= 1.5°
            last = lock.onSample(
                gameHeadingDeg = 100.0,
                rawTrueHeadingDeg = 100.0 + offset,
                se = 0.10, // < 0.14
                de = 6.5,  // >= 4.0 (fails strict), < 8.0 (passes horizontal clean)
                he = 0.03, // < 0.05
                horizontalStrengthNt = 28_000f,
                magAccuracy = CompassLockEngine.ACCURACY_HIGH,
                turnRateDegPerSec = 5.0, // < 15.0
                activeSpike = false,
                nowMs = 2000L + i * 50L // 12 samples at i=11 (550ms -> not yet), 13 samples at i=12 (600ms -> lock!)
            )
            if (i < 12) {
                assertFalse("Should wait for 600ms span at i=$i", last.locked)
            }
        }
        assertTrue(last.locked)
        assertEquals(InstantCleanRawLock.Mode.HORIZONTAL_CLEAN, last.mode)
        assertFalse(lock.isLiveStrictClean)
        assertEquals(42.4, last.meanOffsetDeg, 0.15)
        assertTrue(last.spreadDeg <= InstantCleanRawLock.HORIZ_MAX_SPREAD_DEG)
    }

    @Test
    fun horizontalCleanRejectsBoundViolations() {
        data class Case(val name: String, val he: Double, val de: Double, val se: Double, val turnRate: Double)
        val badCases = listOf(
            Case("he >= 5%", 0.05, 6.0, 0.10, 5.0),
            Case("de >= 8°", 0.03, 8.0, 0.10, 5.0),
            Case("se >= 0.14", 0.03, 6.0, 0.14, 5.0),
            Case("turnRate >= 15°/s", 0.03, 6.0, 0.10, 15.0)
        )
        for (c in badCases) {
            val lock = InstantCleanRawLock()
            for (i in 0 until 20) {
                val r = lock.onSample(0.0, 50.0, c.se, c.de, c.he, 28_000f, CompassLockEngine.ACCURACY_HIGH, c.turnRate, false, 1000L + i * 60L)
                assertFalse("Expected rejection for ${c.name}", r.locked)
            }
        }

        // Also spread > 1.5° in horizontal-clean
        val spreadLock = InstantCleanRawLock()
        for (i in 0 until 15) {
            val off = if (i == 5) 51.7 else 50.0 // spread 1.7° > 1.5°
            val r = spreadLock.onSample(0.0, off, 0.10, 6.5, 0.03, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, false, 1000L + i * 50L)
            assertFalse(r.locked)
        }
    }

    @Test
    fun singleTransientGlitchDoesNotWipeButTwoConsecutiveReset() {
        val lock = InstantCleanRawLock()
        // Feed 4 good samples (t = 1000, 1050, 1100, 1150)
        for (i in 0 until 4) {
            val r = lock.onSample(0.0, 30.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, false, 1000L + i * 50L)
            assertFalse(r.locked)
        }
        // Single transient glitch at t=1200 -> does NOT wipe
        val glitch = lock.onSample(0.0, 30.0, 0.25, 10.0, 0.20, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, true, 1200L)
        assertFalse(glitch.locked)
        assertEquals(4, glitch.sampleCount)

        // Two more good samples (t=1250, 1300) -> 6 samples, span = 300ms >= 250ms -> LOCKS!
        val g5 = lock.onSample(0.0, 30.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, false, 1250L)
        assertFalse(g5.locked)
        val g6 = lock.onSample(0.0, 30.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, false, 1300L)
        assertTrue(g6.locked)
        assertEquals(InstantCleanRawLock.Mode.STRICT_CLEAN, g6.mode)

        // Now test 2 consecutive bad frames reset buffer completely
        val lock2 = InstantCleanRawLock()
        for (i in 0 until 4) {
            lock2.onSample(0.0, 30.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, false, 1000L + i * 50L)
        }
        lock2.onSample(0.0, 30.0, 0.25, 10.0, 0.20, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, true, 1200L)
        val bad2 = lock2.onSample(0.0, 30.0, 0.25, 10.0, 0.20, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, true, 1250L)
        assertFalse(bad2.locked)
        assertEquals(0, bad2.sampleCount)
    }

    @Test
    fun horizontalErrorAndVerticalRebarSignatureHelpers() {
        val he = InstantCleanRawLock.horizontalError(bStrengthUt = 40.0, dipDeg = 60.0, expectedHorizUt = 20.0)
        assertEquals(0.0, he, 1e-6)
        assertTrue(InstantCleanRawLock.horizontalError(Double.NaN, 45.0, 20.0).isNaN())
        assertTrue(InstantCleanRawLock.horizontalError(40.0, 45.0, 0.0).isNaN())

        assertTrue(InstantCleanRawLock.isVerticalRebarSignature(0.03, 5.5))
        assertFalse(InstantCleanRawLock.isVerticalRebarSignature(0.09, 5.5))
        assertFalse(InstantCleanRawLock.isVerticalRebarSignature(0.03, 3.0))
    }

    @Test
    fun reportsExactBlockerAndMonotonicProgressWhenCleanPocketSettles() {
        val lock = InstantCleanRawLock()

        // Clean pocket while walking/turning too fast (>= 25°/s)
        val fast = lock.onSample(0.0, 20.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 30.0, false, 1000L)
        assertFalse(fast.locked)
        assertEquals(InstantCleanRawLock.Blocker.MOVING_TOO_FAST, fast.blocker)

        // Clean field at 18°/s (< strict 25°/s, >= horiz 15°/s) is eligible for STRICT_CLEAN -> SETTLING, not MOVING_TOO_FAST
        val strictSlowTurn = lock.onSample(0.0, 20.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 18.0, false, 1050L)
        assertFalse(strictSlowTurn.locked)
        assertEquals(InstantCleanRawLock.Blocker.SETTLING, strictSlowTurn.blocker)

        // Standing still in clean pocket fills progress monotonically until locked
        var prevProg = 0f
        var locked = false
        for (i in 0 until 6) {
            val r = lock.onSample(0.0, 20.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_HIGH, 2.0, false, 2000L + i * 50L)
            assertTrue("Progress must not go backwards", r.progressFraction >= prevProg)
            prevProg = r.progressFraction
            if (r.locked) {
                assertEquals(InstantCleanRawLock.Blocker.NONE, r.blocker)
                assertEquals(1f, r.progressFraction, 1e-6f)
                locked = true
            } else {
                assertEquals(InstantCleanRawLock.Blocker.SETTLING, r.blocker)
            }
        }
        assertTrue(locked)

        // Medium accuracy in clean field reports CALIBRATE_NEEDED (not INTERFERENCE)
        val cal = lock.onSample(0.0, 20.0, 0.02, 1.0, 0.01, 28_000f, CompassLockEngine.ACCURACY_MEDIUM, 0.0, false, 3000L)
        assertEquals(InstantCleanRawLock.Blocker.CALIBRATE_NEEDED, cal.blocker)

        // Dirty field reports INTERFERENCE
        val dirty = lock.onSample(0.0, 20.0, 0.25, 12.0, 0.20, 28_000f, CompassLockEngine.ACCURACY_HIGH, 0.0, false, 3050L)
        assertEquals(InstantCleanRawLock.Blocker.INTERFERENCE, dirty.blocker)
    }
}
