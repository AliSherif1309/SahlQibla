package com.aly.trueqibla

import android.content.Context

data class QiblaSnapshot(
    val lat: Double,
    val lon: Double,
    val bearing: Double,
    val distanceKm: Double,
    val locationLabel: String,
    val locationSource: String,
    val verifiedAt: Long
)

/**
 * Persists the latest Qibla bearing & location snapshot so the 2x2 home widget
 * and the signature-protected `com.sahl.qibla.union` provider stay in sync.
 */
object QiblaStore {
    const val SOURCE_GPS = "gps"
    const val SOURCE_CITY = "city"
    const val SOURCE_SAHL_ADHAN = "sahl_adhan"
    const val SOURCE_MANUAL = "manual"
    const val SOURCE_LAST_KNOWN = "last_known"
    const val PREF_ROOM_AVERAGE_ENABLED = "room_average_enabled"
    const val DEFAULT_ROOM_AVERAGE_ENABLED = false
    const val SAVE_MIN_INTERVAL_MS = 30_000L

    fun isRoomAverageEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE)
            .getBoolean(PREF_ROOM_AVERAGE_ENABLED, DEFAULT_ROOM_AVERAGE_ENABLED)

    fun setRoomAverageEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_ROOM_AVERAGE_ENABLED, enabled)
            .apply()
    }

    /**
     * Returns true when a location update warrants persisting to SharedPreferences:
     * - first save or moved > 0.002° (~220 m),
     * - location source changed,
     * - horizontal accuracy improved significantly (at least 25% tighter and >= 5 m better),
     * - or at least [SAVE_MIN_INTERVAL_MS] (30 s) elapsed since the last save.
     */
    fun shouldPersistLocation(
        lat: Double,
        lon: Double,
        acc: Float,
        source: String,
        nowMs: Long,
        lastLat: Double,
        lastLon: Double,
        lastAcc: Float,
        lastSource: String,
        lastSavedAtMs: Long
    ): Boolean {
        if (!Reliability.coordinates(lat, lon)) return false
        if (lastSavedAtMs <= 0L || lastLat.isNaN() || lastLon.isNaN()) return true
        val moved = kotlin.math.abs(lastLat - lat) > 0.002 || kotlin.math.abs(lastLon - lon) > 0.002
        if (moved) return true
        if (lastSource != source) return true
        val accImproved = acc.isFinite() && acc > 0f &&
            (!lastAcc.isFinite() || lastAcc <= 0f || (lastAcc - acc >= 5f && acc <= lastAcc * 0.75f))
        if (accImproved) return true
        return nowMs - lastSavedAtMs >= SAVE_MIN_INTERVAL_MS
    }

    fun save(ctx: Context, lat: Double, lon: Double, label: String, source: String, verifiedAt: Long) {
        if (!Reliability.coordinates(lat, lon)) return
        val bearing = Astro.qibla(lat, lon)
        val dist = Astro.distanceKm(lat, lon)
        ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE).edit()
            .putLong("latBits", lat.toBits())
            .putLong("lonBits", lon.toBits())
            .putFloat("lat", lat.toFloat())
            .putFloat("lon", lon.toFloat())
            .putString("loc_label", label)
            .putString("loc_source", source)
            .putLong("bearingBits", bearing.toBits())
            .putLong("distBits", dist.toBits())
            .putLong("verified_at", verifiedAt)
            .apply()
    }

    fun load(ctx: Context): QiblaSnapshot? {
        val prefs = ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE)
        if (!prefs.contains("lat") && !prefs.contains("latBits")) return null
        val lat = if (prefs.contains("latBits")) Double.fromBits(prefs.getLong("latBits", 0L))
        else prefs.getFloat("lat", 0f).toDouble()
        val lon = if (prefs.contains("lonBits")) Double.fromBits(prefs.getLong("lonBits", 0L))
        else prefs.getFloat("lon", 0f).toDouble()
        if (!Reliability.coordinates(lat, lon)) return null
        val bearing = if (prefs.contains("bearingBits")) Double.fromBits(prefs.getLong("bearingBits", 0L))
        else Astro.qibla(lat, lon)
        val dist = if (prefs.contains("distBits")) Double.fromBits(prefs.getLong("distBits", 0L))
        else Astro.distanceKm(lat, lon)
        val label = prefs.getString("loc_label", "") ?: ""
        val source = prefs.getString("loc_source", SOURCE_LAST_KNOWN) ?: SOURCE_LAST_KNOWN
        val verifiedAt = prefs.getLong("verified_at", 0L)
        return QiblaSnapshot(lat, lon, bearing, dist, label, source, verifiedAt)
    }

    fun notifyUpdated(ctx: Context) {
        QiblaWidgetProvider.updateAll(ctx)
        try {
            ctx.contentResolver.notifyChange(QiblaUnionProvider.CONTENT_URI, null)
        } catch (_: Exception) {
        }
    }
}
