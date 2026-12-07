package com.aly.trueqibla

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 2x2 Sahl Emerald & Gold home widget showing Qibla bearing, distance to Makkah,
 * current location label, and next Sun-over-Kaaba date.
 */
class QiblaWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            updateWidget(context, appWidgetManager, id)
        }
    }

    companion object {
        fun updateAll(ctx: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(ctx) ?: return
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, QiblaWidgetProvider::class.java))
                for (id in ids) updateWidget(ctx, mgr, id)
            } catch (_: Exception) {
            }
        }

        private fun isArabic(ctx: Context): Boolean {
            val saved = ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE).getString("lang", null)
            return if (saved != null) saved == "ar" else ctx.resources.configuration.locales[0].language == "ar"
        }

        private fun updateWidget(ctx: Context, mgr: AppWidgetManager, widgetId: Int) {
            val ar = isArabic(ctx)
            val snap = QiblaStore.load(ctx)
            val views = RemoteViews(ctx.packageName, R.layout.widget_qibla)

            views.setTextViewText(R.id.widget_title, if (ar) "سهل للقبلة" else "Sahl Qibla")
            if (snap != null && snap.bearing.isFinite()) {
                views.setTextViewText(
                    R.id.widget_bearing,
                    String.format(Locale.US, "%.1f°", snap.bearing)
                )
                val km = String.format(Locale.US, "%,d", snap.distanceKm.toInt())
                views.setTextViewText(
                    R.id.widget_distance,
                    if (ar) "$km كم إلى مكة" else "$km km to Makkah"
                )
                val loc = snap.locationLabel.ifBlank {
                    if (ar) "موقع محفوظ" else "Saved location"
                }
                views.setTextViewText(R.id.widget_location, loc)
            } else {
                views.setTextViewText(R.id.widget_bearing, "—°")
                views.setTextViewText(
                    R.id.widget_distance,
                    if (ar) "افتح لتحديد الموقع" else "Tap to set location"
                )
                views.setTextViewText(R.id.widget_location, "")
            }

            val nextSun = Astro.nextSunOverKaaba(System.currentTimeMillis()).firstOrNull()
            if (nextSun != null) {
                val loc = if (ar) Locale.forLanguageTag("ar") else Locale.US
                val dateTxt = DateTimeFormatter.ofPattern("d MMM", loc)
                    .format(Instant.ofEpochMilli(nextSun).atZone(ZoneId.systemDefault()))
                views.setViewVisibility(R.id.widget_sun_row, android.view.View.VISIBLE)
                views.setTextViewText(
                    R.id.widget_sun,
                    if (ar) "التعامد: $dateTxt" else "Kaaba sun: $dateTxt"
                )
            } else {
                views.setViewVisibility(R.id.widget_sun_row, android.view.View.GONE)
                views.setTextViewText(R.id.widget_sun, "")
            }

            val openIntent = Intent(ctx, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                ctx, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pi)
            mgr.updateAppWidget(widgetId, views)
        }
    }
}
