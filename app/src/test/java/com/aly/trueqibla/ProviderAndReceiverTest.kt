package com.aly.trueqibla

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class ProviderAndReceiverTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Test fun unionProviderReturnsSnapshotColumnsAndValues() {
        QiblaStore.save(ctx, 24.7136, 46.6753, "Riyadh", QiblaStore.SOURCE_CITY, 123456789L)
        val provider = Robolectric.setupContentProvider(QiblaUnionProvider::class.java, QiblaUnionProvider.AUTHORITY)
        provider.query(QiblaUnionProvider.CONTENT_URI, null, null, null, null).use { c ->
            assertNotNull(c)
            assertTrue(c!!.moveToFirst())
            assertEquals(24.7136, c.getDouble(c.getColumnIndexOrThrow("lat")), 1e-4)
            assertEquals(46.6753, c.getDouble(c.getColumnIndexOrThrow("lon")), 1e-4)
            assertEquals("Riyadh", c.getString(c.getColumnIndexOrThrow("location_label")))
            assertEquals(QiblaStore.SOURCE_CITY, c.getString(c.getColumnIndexOrThrow("location_source")))
            assertTrue(c.getDouble(c.getColumnIndexOrThrow("bearing")).isFinite())
            assertTrue(c.getDouble(c.getColumnIndexOrThrow("distance_km")) > 0.0)
        }
    }

    @Test fun reminderReceiverIgnoresSpoofedActionsWithoutNotifying() {
        ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE).edit().putBoolean("remind", true).apply()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val shadowNm = Shadows.shadowOf(nm)

        val spoofed = Intent("com.evil.SPOOF").putExtra("ev", System.currentTimeMillis() + 60_000L)
        ReminderReceiver().onReceive(ctx, spoofed)
        assertEquals(0, shadowNm.size())

        ReminderAlarmReceiver().onReceive(ctx, spoofed)
        assertEquals(0, shadowNm.size())

        val valid = Intent(Reminders.ACTION_REMINDER)
            .putExtra("ev", System.currentTimeMillis() + 60_000L)
            .putExtra("kind", "soon")
        ReminderAlarmReceiver().onReceive(ctx, valid)
        assertEquals(1, shadowNm.size())
    }

    @Test fun reminderNotificationUsesDecoratedCustomViewsAndPreservesMetadata() {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val shadowNm = Shadows.shadowOf(nm)
        val ev = System.currentTimeMillis() + 15 * 60_000L

        Reminders.notify(ctx, ev, "eve")
        val eveNotif = shadowNm.getNotification(1)
        assertNotNull(eveNotif)
        assertEquals("sun_over_kaaba_chime", eveNotif.channelId)
        assertEquals(
            Notification.DecoratedCustomViewStyle::class.java.name,
            eveNotif.extras.getString(Notification.EXTRA_TEMPLATE)
        )
        assertNotNull(eveNotif.contentView)
        assertNotNull(eveNotif.bigContentView)
        assertEquals(R.layout.sahl_notif_reminder_collapsed, eveNotif.contentView.layoutId)
        assertEquals(R.layout.sahl_notif_reminder_expanded, eveNotif.bigContentView.layoutId)
        assertTrue(eveNotif.extras.getCharSequence(Notification.EXTRA_TITLE)?.isNotBlank() == true)
        assertTrue(eveNotif.extras.getCharSequence(Notification.EXTRA_TEXT)?.isNotBlank() == true)
        assertNotNull(eveNotif.contentIntent)

        Reminders.notify(ctx, ev, "soon")
        val soonNotif = shadowNm.getNotification(2)
        assertNotNull(soonNotif)
        assertEquals(R.layout.sahl_notif_reminder_collapsed, soonNotif.contentView.layoutId)
        assertEquals(R.layout.sahl_notif_reminder_expanded, soonNotif.bigContentView.layoutId)
    }
}
