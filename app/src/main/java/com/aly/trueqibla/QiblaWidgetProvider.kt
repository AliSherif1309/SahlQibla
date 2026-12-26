package com.aly.trueqibla

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.widget.RemoteViews
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 2x2 Sahl Emerald & Gold home widget showing a rotated Qibla compass arrow,
 * bearing + cardinal direction, distance to Makkah, location label, and next Sun-over-Kaaba date.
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

        private fun renderCompassBitmap(bearingDeg: Double, sizePx: Int): Bitmap {
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val cx = sizePx / 2f
            val cy = sizePx / 2f
            val r = sizePx * 0.44f

            val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = sizePx * 0.06f
                color = Color.parseColor("#33E5BC54")
            }
            c.drawCircle(cx, cy, r, ring)

            val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#E5BC54")
            }
            c.save()
            c.rotate(bearingDeg.toFloat(), cx, cy)
            val p = Path().apply {
                moveTo(cx, cy - r * 0.85f)
                lineTo(cx + r * 0.42f, cy + r * 0.45f)
                lineTo(cx, cy + r * 0.15f)
                lineTo(cx - r * 0.42f, cy + r * 0.45f)
                close()
            }
            c.drawPath(p, arrow)
            c.restore()
            return bmp
        }

        private fun updateWidget(ctx: Context, mgr: AppWidgetManager, widgetId: Int) {
            val ar = isArabic(ctx)
            val snap = QiblaStore.load(ctx)
            val views = RemoteViews(ctx.packageName, R.layout.widget_qibla)

            views.setTextViewText(R.id.widget_title, if (ar) "سهل للقبلة" else "Sahl Qibla")
            if (snap != null && snap.bearing.isFinite()) {
                val badge = QiblaMapMath.formatBearingBadge(snap.bearing, ar)
                views.setTextViewText(R.id.widget_bearing, badge)
                val sizePx = (34 * ctx.resources.displayMetrics.density).toInt().coerceIn(48, 128)
                views.setImageViewBitmap(R.id.widget_kaaba_icon, renderCompassBitmap(snap.bearing, sizePx))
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
                views.setImageViewResource(R.id.widget_kaaba_icon, R.drawable.ic_kaaba)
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
