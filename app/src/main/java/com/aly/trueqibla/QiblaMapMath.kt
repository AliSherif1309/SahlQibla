package com.aly.trueqibla

import kotlin.math.*

/**
 * Pure-Kotlin geospatial math for the Satellite Building-Level Qibla Map:
 *  - Great-circle Qibla bearing and ray coordinate generation toward the Kaaba.
 *  - Daytime solar azimuth helper (zero-magnet astronomical cue when Sun is above horizon).
 *  - Web Mercator (EPSG:3857) projection helpers for Slippy Map tiles (zoom 0..20).
 *  - 16-wind compass cardinal formatting in English and Arabic.
 */
object QiblaMapMath {
    private const val EARTH_RADIUS_M = 6_371_008.8
    private const val D2R = PI / 180.0
    private const val R2D = 180.0 / PI
    private const val MAX_MERCATOR_LAT = 85.05112878
    const val TILE_SIZE_PX = 256.0
    const val DEFAULT_BUILDING_ZOOM = 19.2

    data class GeoPoint(val lat: Double, val lon: Double)

    data class SolarCue(val azimuthDeg: Double, val altitudeDeg: Double)

    /** Great-circle bearing in degrees clockwise from True North [0, 360). */
    fun qiblaBearing(lat: Double, lon: Double): Double = Astro.qibla(lat, lon)

    /**
     * Generates [count] points starting at `(startLat, startLon)` spaced every [stepMeters]
     * along the exact initial great-circle Qibla path toward the Kaaba.
     */
    fun generateQiblaRay(
        startLat: Double,
        startLon: Double,
        stepMeters: Double = 25.0,
        count: Int = 20
    ): List<GeoPoint> {
        if (!Reliability.coordinates(startLat, startLon) || count <= 0 || !stepMeters.isFinite() || stepMeters <= 0.0) {
            return emptyList()
        }
        val bearing = qiblaBearing(startLat, startLon)
        if (!bearing.isFinite()) return emptyList()
        val totalDistanceM = Astro.distanceKm(startLat, startLon) * 1000.0
        val out = ArrayList<GeoPoint>(count)
        out.add(GeoPoint(startLat, startLon))
        for (i in 1 until count) {
            val d = min(i * stepMeters, totalDistanceM)
            out.add(destinationPoint(startLat, startLon, bearing, d))
        }
        return out
    }

    /** Spherical destination point from `(lat, lon)` along [bearingDeg] for [distanceMeters]. */
    fun destinationPoint(
        lat: Double,
        lon: Double,
        bearingDeg: Double,
        distanceMeters: Double
    ): GeoPoint {
        val phi1 = lat * D2R
        val lam1 = lon * D2R
        val brng = bearingDeg * D2R
        val angDist = distanceMeters / EARTH_RADIUS_M

        val sinPhi1 = sin(phi1)
        val cosPhi1 = cos(phi1)
        val sinAd = sin(angDist)
        val cosAd = cos(angDist)

        val sinPhi2 = (sinPhi1 * cosAd + cosPhi1 * sinAd * cos(brng)).coerceIn(-1.0, 1.0)
        val phi2 = asin(sinPhi2)
        val y = sin(brng) * sinAd * cosPhi1
        val x = cosAd - sinPhi1 * sinPhi2
        val lam2 = lam1 + atan2(y, x)
        val normLon = ((lam2 * R2D + 540.0) % 360.0) - 180.0
        return GeoPoint(phi2 * R2D, normLon)
    }

    /**
     * Returns the astronomical Sun azimuth & altitude during daytime (when Sun altitude > [minAltDeg]),
     * or `null` at night / when coordinates are invalid.
     */
    fun daytimeSolarCue(
        nowMs: Long,
        lat: Double,
        lon: Double,
        minAltDeg: Double = 0.0
    ): SolarCue? {
        if (!Reliability.coordinates(lat, lon)) return null
        val (az, alt) = Astro.sun(nowMs, lat, lon)
        if (!az.isFinite() || !alt.isFinite() || alt <= minAltDeg) return null
        return SolarCue(az, alt)
    }

    /** Formats a bearing as e.g. `252° WSW` (EN) or `252° غ ج غ` (AR). */
    fun formatBearingBadge(bearingDeg: Double, arabic: Boolean): String {
        if (!bearingDeg.isFinite()) return "—"
        val rounded = (Astro.norm360(bearingDeg).roundToInt()) % 360
        return "${rounded}° ${cardinal16(bearingDeg, arabic)}"
    }

    fun cardinal16(bearingDeg: Double, arabic: Boolean): String {
        val en = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")
        val ar = arrayOf("ش", "ش ش ق", "ش ق", "ق ش ق", "ق", "ق ج ق", "ج ق", "ج ج ق", "ج", "ج ج غ", "ج غ", "غ ج غ", "غ", "غ ش غ", "ش غ", "ش ش غ")
        val idx = (((Astro.norm360(bearingDeg) + 11.25) / 22.5).toInt()) % 16
        return if (arabic) ar[idx] else en[idx]
    }

    /** Converts `(lat, lon)` to global Web Mercator pixel coordinates at continuous [zoom]. */
    fun latLonToWorldPx(lat: Double, lon: Double, zoom: Double): Pair<Double, Double> {
        val clampedLat = lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val scale = TILE_SIZE_PX * 2.0.pow(zoom)
        val x = ((lon + 180.0) / 360.0) * scale
        val sinLat = sin(clampedLat * D2R)
        val y = (0.5 - ln((1.0 + sinLat) / (1.0 - sinLat)) / (4.0 * PI)) * scale
        return Pair(x, y)
    }

    /** Inverse Web Mercator: global pixel `(worldX, worldY)` at continuous [zoom] -> [GeoPoint]. */
    fun worldPxToLatLon(worldX: Double, worldY: Double, zoom: Double): GeoPoint {
        val scale = TILE_SIZE_PX * 2.0.pow(zoom)
        val lon = (worldX / scale) * 360.0 - 180.0
        val n = PI - 2.0 * PI * (worldY / scale)
        val lat = atan(sinh(n)) * R2D
        return GeoPoint(lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT), ((lon + 540.0) % 360.0) - 180.0)
    }

    /** Meters per pixel at [lat] and continuous [zoom] (Web Mercator). */
    fun metersPerPixel(lat: Double, zoom: Double): Double {
        return cos(lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT) * D2R) *
            (2.0 * PI * EARTH_RADIUS_M) / (TILE_SIZE_PX * 2.0.pow(zoom))
    }
}
