package com.aly.trueqibla

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant
import java.time.Month
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class QiblaToolsHubTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE)

    @Before
    fun clearPrefs() {
        prefs.edit().clear().commit()
    }

    // ------------------------------------------------------------------ QiblaBackup

    @Test
    fun backupRoundTripPreservesAllPreferenceTypes() {
        val original = mapOf(
            "lang" to "ar",
            "theme" to "dark",
            "method" to "strict",
            "view" to "detailed",
            "vib" to false,
            "tts" to true,
            "remind" to true,
            QiblaStore.PREF_ROOM_AVERAGE_ENABLED to true,
            "device_trim_bits" to (-3.25).toBits(),
            "device_trim_source" to "Sun",
            "device_trim_at" to 1_700_000_000_000L,
            "sample_int" to 42,
            "sample_float" to 12.5f,
            "sample_set" to setOf("Makkah", "Madinah", "Cairo")
        )
        val json = QiblaBackup.export(original, exportedAt = 1_700_000_123_456L)
        val res = QiblaBackup.restore(prefs, json)
        assertTrue(res is QiblaBackup.Result.Ok)
        assertEquals(original.size, (res as QiblaBackup.Result.Ok).count)

        assertEquals("ar", prefs.getString("lang", null))
        assertEquals("dark", prefs.getString("theme", null))
        assertEquals("strict", prefs.getString("method", null))
        assertEquals("detailed", prefs.getString("view", null))
        assertFalse(prefs.getBoolean("vib", true))
        assertTrue(prefs.getBoolean("tts", false))
        assertTrue(prefs.getBoolean("remind", false))
        assertTrue(prefs.getBoolean(QiblaStore.PREF_ROOM_AVERAGE_ENABLED, false))
        assertEquals((-3.25).toBits(), prefs.getLong("device_trim_bits", 0L))
        assertEquals("Sun", prefs.getString("device_trim_source", null))
        assertEquals(1_700_000_000_000L, prefs.getLong("device_trim_at", 0L))
        assertEquals(42, prefs.getInt("sample_int", 0))
        assertEquals(12.5f, prefs.getFloat("sample_float", 0f), 1e-4f)
        assertEquals(setOf("Makkah", "Madinah", "Cairo"), prefs.getStringSet("sample_set", emptySet()))
    }

    @Test
    fun backupExcludesVolatileKeysOnExportAndImport() {
        val mixed = mapOf(
            "lang" to "en",
            "verified_at" to 999_999L,
            "lastUpdateCheck" to 888_888L,
            "notifiedCode" to 123,
            "sky_lock_until" to 777_777L,
            "sky_anchor_at" to 666_666L,
            "room_bias" to 1.5f,
            "room_avg_spots" to "abc",
            "live_gps_ts" to 555_555L,
            "tmp_buf" to "x",
            "cache_val" to "y"
        )
        val json = QiblaBackup.export(mixed)
        val parsed = QiblaBackup.parse(json) as QiblaBackup.Result.Ok
        assertEquals(setOf("lang"), parsed.entries.keys)

        // Even if a hand-edited JSON contains volatile keys, import strips them.
        val crafted = """
            {
              "appId": "${QiblaBackup.APP_ID}",
              "schemaVersion": ${QiblaBackup.SCHEMA_VERSION},
              "prefs": {
                "lang": {"type": "string", "value": "ar"},
                "verified_at": {"type": "long", "value": 12345},
                "lastUpdateCheck": {"type": "long", "value": 12345},
                "room_avg_spots": {"type": "string", "value": "ignored"},
                "sky_lock_expiry": {"type": "long", "value": 999}
              }
            }
        """.trimIndent()
        val restored = QiblaBackup.restore(prefs, crafted)
        assertTrue(restored is QiblaBackup.Result.Ok)
        assertEquals(1, (restored as QiblaBackup.Result.Ok).count)
        assertEquals("ar", prefs.getString("lang", null))
        assertFalse(prefs.contains("verified_at"))
        assertFalse(prefs.contains("lastUpdateCheck"))
        assertFalse(prefs.contains("room_avg_spots"))
        assertFalse(prefs.contains("sky_lock_expiry"))
    }

    @Test
    fun backupRejectsInvalidPayloadsWithoutMutatingExistingPrefs() {
        prefs.edit().putString("lang", "ar").putBoolean("tts", true).commit()

        val cases = listOf(
            null to QiblaBackup.Reason.MALFORMED,
            "" to QiblaBackup.Reason.MALFORMED,
            "{not json" to QiblaBackup.Reason.MALFORMED,
            """{"appId":"com.other.app","schemaVersion":1,"prefs":{"lang":{"type":"string","value":"en"}}}""" to QiblaBackup.Reason.WRONG_APP,
            """{"appId":"${QiblaBackup.APP_ID}","schemaVersion":2,"prefs":{"lang":{"type":"string","value":"en"}}}""" to QiblaBackup.Reason.UNSUPPORTED_VERSION,
            """{"appId":"${QiblaBackup.APP_ID}","schemaVersion":1,"prefs":{}}""" to QiblaBackup.Reason.EMPTY,
            """{"appId":"${QiblaBackup.APP_ID}","schemaVersion":1,"prefs":{"verified_at":{"type":"long","value":1}}}""" to QiblaBackup.Reason.EMPTY,
            """{"appId":"${QiblaBackup.APP_ID}","schemaVersion":1,"prefs":{"lang":{"type":"string","value":123}}}""" to QiblaBackup.Reason.MALFORMED,
            """{"appId":"${QiblaBackup.APP_ID}","schemaVersion":1,"prefs":{"bad":{"type":"unknown","value":"x"}}}""" to QiblaBackup.Reason.MALFORMED
        )

        for ((payload, expectedReason) in cases) {
            val res = QiblaBackup.restore(prefs, payload)
            assertTrue("Expected error for $payload", res is QiblaBackup.Result.Error)
            assertEquals("Wrong reason for $payload", expectedReason, (res as QiblaBackup.Result.Error).reason)
            assertEquals("Existing prefs mutated by $payload", "ar", prefs.getString("lang", null))
            assertTrue("Existing prefs mutated by $payload", prefs.getBoolean("tts", false))
        }
    }

    // ------------------------------------------------------------------ SetupCheck

    private fun baseInput(sdk: Int = 34) = SetupCheck.Input(
        sdk = sdk,
        fineGranted = true,
        coarseGranted = true,
        locationEnabled = true,
        hasMagnetometer = true,
        hasGyroRotation = true,
        hasRotationVector = true,
        activityGranted = true,
        activityDeclared = true,
        notificationsGranted = true,
        notificationsEnabled = true,
        notificationsDeclared = true
    )

    @Test
    fun setupCheckAllReadyOnApi34() {
        val items = SetupCheck.evaluate(baseInput(34)).associateBy { it.id }
        assertEquals(SetupCheck.Status.READY, items[SetupCheck.Id.LOCATION]?.status)
        assertEquals(SetupCheck.Fix.NONE, items[SetupCheck.Id.LOCATION]?.fix)
        assertEquals(SetupCheck.Status.READY, items[SetupCheck.Id.SENSORS]?.status)
        assertEquals(SetupCheck.Status.READY, items[SetupCheck.Id.ACTIVITY]?.status)
        assertEquals(SetupCheck.Status.READY, items[SetupCheck.Id.NOTIFICATIONS]?.status)
    }

    @Test
    fun setupCheckLocationStates() {
        // Denied -> SETUP + REQUEST_LOCATION
        val denied = SetupCheck.evaluate(baseInput().copy(fineGranted = false, coarseGranted = false))
            .first { it.id == SetupCheck.Id.LOCATION }
        assertEquals(SetupCheck.Status.SETUP, denied.status)
        assertEquals(SetupCheck.Fix.REQUEST_LOCATION, denied.fix)

        // Permanently denied -> OPEN_APP_SETTINGS
        val blocked = SetupCheck.evaluate(baseInput().copy(fineGranted = false, coarseGranted = false, locationBlocked = true))
            .first { it.id == SetupCheck.Id.LOCATION }
        assertEquals(SetupCheck.Status.SETUP, blocked.status)
        assertEquals(SetupCheck.Fix.OPEN_APP_SETTINGS, blocked.fix)

        // Granted but system location off -> OPEN_LOCATION_SETTINGS
        val off = SetupCheck.evaluate(baseInput().copy(locationEnabled = false))
            .first { it.id == SetupCheck.Id.LOCATION }
        assertEquals(SetupCheck.Status.SETUP, off.status)
        assertEquals(SetupCheck.Fix.OPEN_LOCATION_SETTINGS, off.fix)

        // Coarse only -> APPROXIMATE + REQUEST_LOCATION
        val approx = SetupCheck.evaluate(baseInput().copy(fineGranted = false, coarseGranted = true))
            .first { it.id == SetupCheck.Id.LOCATION }
        assertEquals(SetupCheck.Status.APPROXIMATE, approx.status)
        assertEquals(SetupCheck.Fix.REQUEST_LOCATION, approx.fix)
    }

    @Test
    fun setupCheckSensorHardwareStates() {
        val noGyro = SetupCheck.evaluate(baseInput().copy(hasGyroRotation = false))
            .first { it.id == SetupCheck.Id.SENSORS }
        assertEquals(SetupCheck.Status.LIMITED, noGyro.status)
        assertEquals(SetupCheck.Fix.NONE, noGyro.fix)

        val noMag = SetupCheck.evaluate(baseInput().copy(hasMagnetometer = false))
            .first { it.id == SetupCheck.Id.SENSORS }
        assertEquals(SetupCheck.Status.LIMITED, noMag.status)

        val missingAll = SetupCheck.evaluate(
            baseInput().copy(hasMagnetometer = false, hasGyroRotation = false, hasRotationVector = false)
        ).first { it.id == SetupCheck.Id.SENSORS }
        assertEquals(SetupCheck.Status.MISSING, missingAll.status)
        assertEquals(SetupCheck.Fix.NONE, missingAll.fix)
    }

    @Test
    fun setupCheckActivityAndNotificationsAcrossApiLevels() {
        // API 26: ACTIVITY_RECOGNITION not required -> READY even if activityGranted = false
        val api26 = SetupCheck.evaluate(
            baseInput(26).copy(activityGranted = false, notificationsGranted = false, notificationsEnabled = true)
        ).associateBy { it.id }
        assertEquals(SetupCheck.Status.READY, api26[SetupCheck.Id.ACTIVITY]?.status)
        assertEquals(SetupCheck.Status.READY, api26[SetupCheck.Id.NOTIFICATIONS]?.status)

        // API 29: ACTIVITY_RECOGNITION optional + REQUEST_ACTIVITY
        val api29 = SetupCheck.evaluate(baseInput(29).copy(activityGranted = false))
            .first { it.id == SetupCheck.Id.ACTIVITY }
        assertEquals(SetupCheck.Status.OPTIONAL, api29.status)
        assertEquals(SetupCheck.Fix.REQUEST_ACTIVITY, api29.fix)

        // API 35: POST_NOTIFICATIONS optional + REQUEST_NOTIFICATIONS when not granted
        val api35 = SetupCheck.evaluate(baseInput(35).copy(notificationsGranted = false))
            .first { it.id == SetupCheck.Id.NOTIFICATIONS }
        assertEquals(SetupCheck.Status.OPTIONAL, api35.status)
        assertEquals(SetupCheck.Fix.REQUEST_NOTIFICATIONS, api35.fix)

        // Notifications omitted completely if not declared in manifest
        val noNotif = SetupCheck.evaluate(baseInput(35).copy(notificationsDeclared = false))
        assertTrue(noNotif.none { it.id == SetupCheck.Id.NOTIFICATIONS })
    }

    // ------------------------------------------------------------------ QiblaStore

    @Test
    fun qiblaStoreSnapshotRoundTripAndInvalidRejection() {
        assertNull(QiblaStore.load(ctx))

        // Invalid coordinates must be ignored
        QiblaStore.save(ctx, Double.NaN, 31.23, "Bad", QiblaStore.SOURCE_MANUAL, 100L)
        assertNull(QiblaStore.load(ctx))

        QiblaStore.save(ctx, 30.0444, 31.2357, "Cairo", QiblaStore.SOURCE_CITY, 1_700_000_000_000L)
        val snap = QiblaStore.load(ctx)
        assertNotNull(snap)
        assertEquals(30.0444, snap!!.lat, 1e-6)
        assertEquals(31.2357, snap.lon, 1e-6)
        assertEquals("Cairo", snap.locationLabel)
        assertEquals(QiblaStore.SOURCE_CITY, snap.locationSource)
        assertEquals(1_700_000_000_000L, snap.verifiedAt)
        assertEquals(Astro.qibla(30.0444, 31.2357), snap.bearing, 1e-6)
        assertEquals(Astro.distanceKm(30.0444, 31.2357), snap.distanceKm, 1e-6)

        assertFalse(QiblaStore.isRoomAverageEnabled(ctx))
        QiblaStore.setRoomAverageEnabled(ctx, true)
        assertTrue(QiblaStore.isRoomAverageEnabled(ctx))
    }

    // ------------------------------------------------------------------ Astro

    @Test
    fun astroSunOverKaabaProducesTwoAnnualEventsOverhead() {
        val events = Astro.sunOverKaaba(2026)
        assertEquals(2, events.size)
        val first = Instant.ofEpochMilli(events[0]).atZone(ZoneOffset.UTC)
        val second = Instant.ofEpochMilli(events[1]).atZone(ZoneOffset.UTC)
        assertEquals(Month.MAY, first.month)
        assertTrue(first.dayOfMonth in 27..29)
        assertEquals(Month.JULY, second.month)
        assertTrue(second.dayOfMonth in 14..17)

        for (ev in events) {
            val (_, alt) = Astro.sun(ev, Astro.KAABA_LAT, Astro.KAABA_LON)
            assertTrue("Expected sun near zenith at Kaaba, got alt=$alt", alt > 89.0)
        }

        // Grace window includes an event that just occurred 5 minutes ago
        val justAfter = events[0] + 5 * 60_000L
        assertEquals(events[0], Astro.nextSunOverKaaba(justAfter, graceMs = 15 * 60_000L).first())
        assertEquals(events[1], Astro.nextSunOverKaaba(justAfter, graceMs = 0L).first())
    }

    @Test
    fun astroGreatCirclePointEdgeCases() {
        // Coincident points return the same coordinates without NaN
        val same = Astro.greatCirclePoint(21.4225, 39.8262, 21.4225, 39.8262, 0.5)
        assertEquals(21.4225, same.first, 1e-6)
        assertEquals(39.8262, same.second, 1e-6)

        // Endpoints f = 0 and f = 1
        val start = Astro.greatCirclePoint(30.0, 31.0, Astro.KAABA_LAT, Astro.KAABA_LON, 0.0)
        val end = Astro.greatCirclePoint(30.0, 31.0, Astro.KAABA_LAT, Astro.KAABA_LON, 1.0)
        assertEquals(30.0, start.first, 1e-5)
        assertEquals(31.0, start.second, 1e-5)
        assertEquals(Astro.KAABA_LAT, end.first, 1e-5)
        assertEquals(Astro.KAABA_LON, end.second, 1e-5)

        // Equatorial midpoint across the antimeridian (170°E to 170°W -> 180°)
        val mid = Astro.greatCirclePoint(0.0, 170.0, 0.0, -170.0, 0.5)
        assertEquals(0.0, mid.first, 1e-5)
        assertEquals(180.0, kotlin.math.abs(mid.second), 1e-4)
    }
}
