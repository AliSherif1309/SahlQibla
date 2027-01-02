package com.aly.trueqibla

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Pure-JVM high-precision solar position (NOAA / Jean Meeus), exact WGS-84 ellipsoidal geodesic
 * (Vincenty inverse formula), Sun-to-Qibla verification, and magnetic field anomaly evaluation.
 */
object SunQiblaCalculator {
    const val KAABA_LAT = 21.422487
    const val KAABA_LON = 39.826206

    // WGS-84 reference ellipsoid parameters (meters and flattening)
    const val WGS84_A = 6378137.0
    const val WGS84_F = 1.0 / 298.257223563
    const val WGS84_B = WGS84_A * (1.0 - WGS84_F)

    // Magnetic field anomaly thresholds (µT). Normal Earth field ranges ~25–65 µT.
    const val LOW_ANOMALY_UT = 20.0
    const val HIGH_ANOMALY_UT = 75.0

    private const val D2R = PI / 180.0
    private const val R2D = 180.0 / PI

    data class SolarPosition(
        val azimuthDeg: Double,
        val altitudeDeg: Double,
        val isSunAboveHorizon: Boolean
    )

    data class KaabaGeodesic(
        val bearingDeg: Double,
        val distanceKm: Double
    )

    data class SunQiblaVerification(
        val solar: SolarPosition,
        val kaaba: KaabaGeodesic,
        /** Signed shortest angle from Sun to Kaaba: + = Kaaba clockwise/right of Sun, - = left. */
        val sunToKaabaDeltaDeg: Double,
        val canVerifyNow: Boolean
    )

    enum class MagneticFieldStatus {
        UNKNOWN,
        NORMAL,
        WEAK_ANOMALY,
        STRONG_ANOMALY
    }

    data class MagneticFieldAnomaly(
        val fieldUt: Double,
        val status: MagneticFieldStatus
    ) {
        val isAnomalous: Boolean
            get() = status == MagneticFieldStatus.WEAK_ANOMALY || status == MagneticFieldStatus.STRONG_ANOMALY
    }

    /**
     * NOAA / Jean Meeus apparent solar position with atmospheric refraction correction.
     * Azimuth is degrees clockwise from True North in `[0, 360)`.
     */
    fun solarPosition(utcMillis: Long, lat: Double, lon: Double): SolarPosition {
        if (!Reliability.coordinates(lat, lon)) {
            return SolarPosition(Double.NaN, Double.NaN, false)
        }
        val jd = utcMillis / 86400000.0 + 2440587.5
        val t = (jd - 2451545.0) / 36525.0

        // Geometric mean longitude & anomaly of the Sun (degrees)
        val l0 = Astro.norm360(280.46646 + t * (36000.76983 + 0.0003032 * t))
        val mDeg = 357.52911 + t * (35999.05029 - 0.0001537 * t)
        val m = mDeg * D2R

        // Equation of center & apparent ecliptic longitude
        val c = sin(m) * (1.914602 - t * (0.004817 + 0.000014 * t)) +
            sin(2.0 * m) * (0.019993 - 0.000101 * t) +
            sin(3.0 * m) * 0.000289
        val omega = (125.04 - 1934.136 * t) * D2R
        val appLon = (l0 + c - 0.00569 - 0.00478 * sin(omega)) * D2R

        // Mean & corrected obliquity of the ecliptic
        val meanObliq = 23.0 + (26.0 + (21.448 - t * (46.815 + t * (0.00059 - t * 0.001813))) / 60.0) / 60.0
        val obliq = (meanObliq + 0.00256 * cos(omega)) * D2R

        // Solar declination & right ascension
        val dec = asin((sin(obliq) * sin(appLon)).coerceIn(-1.0, 1.0))
        val raDeg = Astro.norm360(atan2(cos(obliq) * sin(appLon), cos(appLon)) * R2D)

        // Greenwich Mean Sidereal Time & local hour angle
        val gmstDeg = Astro.norm360(
            280.46061837 +
                360.98564736629 * (jd - 2451545.0) +
                0.000387933 * t * t -
                t * t * t / 38710000.0
        )
        val h = Astro.norm180(gmstDeg + lon - raDeg) * D2R
        val latRad = lat * D2R

        // True solar altitude
        val sinAlt = (sin(latRad) * sin(dec) + cos(latRad) * cos(dec) * cos(h)).coerceIn(-1.0, 1.0)
        val trueAltDeg = asin(sinAlt) * R2D

        // NOAA atmospheric refraction correction (applied when altitude > -1°)
        val refractionDeg = when {
            trueAltDeg > 85.0 -> 0.0
            trueAltDeg > 5.0 -> {
                val te = tan(trueAltDeg * D2R)
                (58.1 / te - 0.07 / te.pow(3) + 0.000086 / te.pow(5)) / 3600.0
            }
            trueAltDeg > -0.575 -> {
                val e = trueAltDeg
                (1735.0 + e * (-518.2 + e * (103.4 + e * (-12.79 + e * 0.711)))) / 3600.0
            }
            trueAltDeg > -1.0 -> {
                (-20.772 / tan(trueAltDeg * D2R)) / 3600.0
            }
            else -> 0.0
        }
        val apparentAltDeg = trueAltDeg + refractionDeg

        // True solar azimuth clockwise from True North [0, 360)
        val azDeg = Astro.norm360(
            atan2(
                -cos(dec) * sin(h),
                sin(dec) * cos(latRad) - cos(dec) * cos(h) * sin(latRad)
            ) * R2D
        )

        return SolarPosition(
            azimuthDeg = azDeg,
            altitudeDeg = apparentAltDeg,
            isSunAboveHorizon = apparentAltDeg > 0.0
        )
    }

    /** Exact WGS-84 ellipsoidal geodesic bearing & surface distance from `(lat, lon)` to the Kaaba. */
    fun wgs84GeodesicToKaaba(lat: Double, lon: Double): KaabaGeodesic =
        wgs84Geodesic(lat, lon, KAABA_LAT, KAABA_LON)

    /**
     * Vincenty inverse formula on the WGS-84 ellipsoid.
     * Returns initial forward azimuth `[0, 360)` and surface distance in kilometers.
     * Handles coincident points (`0.0 km`, `NaN` bearing) and falls back to spherical great-circle
     * if antipodal non-convergence occurs.
     */
    fun wgs84Geodesic(lat1: Double, lon1: Double, lat2: Double, lon2: Double): KaabaGeodesic {
        if (!Reliability.coordinates(lat1, lon1) || !Reliability.coordinates(lat2, lon2)) {
            return KaabaGeodesic(Double.NaN, Double.NaN)
        }
        if (abs(lat1 - lat2) < 1e-12 && abs(Astro.norm180(lon2 - lon1)) < 1e-12) {
            return KaabaGeodesic(Double.NaN, 0.0)
        }

        val phi1 = lat1 * D2R
        val phi2 = lat2 * D2R
        val L = Astro.norm180(lon2 - lon1) * D2R

        val u1 = atan2((1.0 - WGS84_F) * sin(phi1), cos(phi1))
        val u2 = atan2((1.0 - WGS84_F) * sin(phi2), cos(phi2))
        val sinU1 = sin(u1)
        val cosU1 = cos(u1)
        val sinU2 = sin(u2)
        val cosU2 = cos(u2)

        var lambda = L
        var sinSigma = 0.0
        var cosSigma = 0.0
        var sigma = 0.0
        var cosSqAlpha = 0.0
        var cos2SigmaM = 0.0
        var converged = false

        for (i in 0 until 200) {
            val sinLambda = sin(lambda)
            val cosLambda = cos(lambda)
            val t1 = cosU2 * sinLambda
            val t2 = cosU1 * sinU2 - sinU1 * cosU2 * cosLambda
            sinSigma = hypot(t1, t2)
            if (sinSigma == 0.0) {
                return KaabaGeodesic(Double.NaN, 0.0)
            }
            cosSigma = sinU1 * sinU2 + cosU1 * cosU2 * cosLambda
            sigma = atan2(sinSigma, cosSigma)
            val sinAlpha = cosU1 * cosU2 * sinLambda / sinSigma
            cosSqAlpha = (1.0 - sinAlpha * sinAlpha).coerceAtLeast(0.0)
            cos2SigmaM = if (cosSqAlpha > 0.0) {
                cosSigma - 2.0 * sinU1 * sinU2 / cosSqAlpha
            } else {
                0.0
            }
            val cVal = WGS84_F / 16.0 * cosSqAlpha * (4.0 + WGS84_F * (4.0 - 3.0 * cosSqAlpha))
            val lambdaPrev = lambda
            lambda = L + (1.0 - cVal) * WGS84_F * sinAlpha * (
                sigma + cVal * sinSigma * (
                    cos2SigmaM + cVal * cosSigma * (-1.0 + 2.0 * cos2SigmaM * cos2SigmaM)
                    )
                )
            if (abs(lambda - lambdaPrev) < 1e-12) {
                converged = true
                break
            }
        }

        if (!converged) {
            // Graceful spherical great-circle fallback for near-antipodal points
            val dLon = (lon2 - lon1) * D2R
            val y = sin(dLon) * cos(phi2)
            val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
            val bearing = if (hypot(x, y) < 1e-12) Double.NaN else Astro.norm360(atan2(y, x) * R2D)
            val distKm = Astro.distanceBetweenKm(lat1, lon1, lat2, lon2)
            return KaabaGeodesic(bearing, distKm)
        }

        val uSq = cosSqAlpha * (WGS84_A * WGS84_A - WGS84_B * WGS84_B) / (WGS84_B * WGS84_B)
        val aCoeff = 1.0 + uSq / 16384.0 * (4096.0 + uSq * (-768.0 + uSq * (320.0 - 175.0 * uSq)))
        val bCoeff = uSq / 1024.0 * (256.0 + uSq * (-128.0 + uSq * (74.0 - 47.0 * uSq)))
        val deltaSigma = bCoeff * sinSigma * (
            cos2SigmaM + bCoeff / 4.0 * (
                cosSigma * (-1.0 + 2.0 * cos2SigmaM * cos2SigmaM) -
                    bCoeff / 6.0 * cos2SigmaM * (-3.0 + 4.0 * sinSigma * sinSigma) * (-3.0 + 4.0 * cos2SigmaM * cos2SigmaM)
                )
            )
        val distanceKm = WGS84_B * aCoeff * (sigma - deltaSigma) / 1000.0

        val sinLambda = sin(lambda)
        val cosLambda = cos(lambda)
        val alpha1 = atan2(cosU2 * sinLambda, cosU1 * sinU2 - sinU1 * cosU2 * cosLambda)
        val bearingDeg = if (abs(lat1) == 90.0) Double.NaN else Astro.norm360(alpha1 * R2D)

        return KaabaGeodesic(bearingDeg = bearingDeg, distanceKm = distanceKm)
    }

    /** Computes combined solar position, WGS-84 Kaaba geodesic, and signed Sun-to-Kaaba angle. */
    fun verify(utcMillis: Long, lat: Double, lon: Double): SunQiblaVerification {
        val solar = solarPosition(utcMillis, lat, lon)
        val kaaba = wgs84GeodesicToKaaba(lat, lon)
        val delta = if (solar.azimuthDeg.isFinite() && kaaba.bearingDeg.isFinite()) {
            Astro.norm180(kaaba.bearingDeg - solar.azimuthDeg)
        } else {
            Double.NaN
        }
        val canVerify = solar.altitudeDeg.isFinite() &&
            solar.altitudeDeg > 0.5 &&
            solar.altitudeDeg < 85.0 &&
            delta.isFinite()
        return SunQiblaVerification(
            solar = solar,
            kaaba = kaaba,
            sunToKaabaDeltaDeg = delta,
            canVerifyNow = canVerify
        )
    }

    /** Evaluates raw magnetic field magnitude (µT) against Earth's normal baseline range (20–75 µT). */
    fun evaluateFieldStrength(fieldUt: Double): MagneticFieldAnomaly {
        val status = when {
            !fieldUt.isFinite() || fieldUt <= 0.0 -> MagneticFieldStatus.UNKNOWN
            fieldUt < LOW_ANOMALY_UT -> MagneticFieldStatus.WEAK_ANOMALY
            fieldUt > HIGH_ANOMALY_UT -> MagneticFieldStatus.STRONG_ANOMALY
            else -> MagneticFieldStatus.NORMAL
        }
        return MagneticFieldAnomaly(fieldUt = fieldUt, status = status)
    }
}
