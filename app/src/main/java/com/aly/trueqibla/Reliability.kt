package com.aly.trueqibla

import kotlin.math.*

/** Conservative validity policies; all ages use elapsed realtime, never the wall clock. */
object Reliability {
    const val LOCATION_MAX_AGE_MS = 10 * 60_000L
    const val LOCATION_SHOW_ELAPSED_MS = 2_000L
    const val LOCATION_SLOW_HINT_MS = 10_000L
    const val SENSOR_MAX_AGE_MS = 1500L
    const val HOLD_MAX_AGE_MS = 30_000L
    const val SKY_HOLD_MAX_AGE_MS = 120_000L
    const val MAX_DEVICE_TRIM_DEG = 20.0
    const val KAABA_CLOSE_RADIUS_M = 250.0

    enum class LocationWaitPhase {
        IDLE,
        SEARCHING,
        SEARCHING_SLOW,
        LOCATION_OFF
    }

    fun locationWaitPhase(locationEnabled: Boolean, waiting: Boolean, elapsedMs: Long): LocationWaitPhase = when {
        !waiting -> LocationWaitPhase.IDLE
        !locationEnabled -> LocationWaitPhase.LOCATION_OFF
        elapsedMs >= LOCATION_SLOW_HINT_MS -> LocationWaitPhase.SEARCHING_SLOW
        else -> LocationWaitPhase.SEARCHING
    }

    fun locationWaitSeconds(elapsedMs: Long): Long = (elapsedMs / 1000L).coerceAtLeast(0L)

    /** East declination is positive: true azimuth = magnetic azimuth + declination. */
    fun trueHeading(magnetic: Double, declination: Double) = Astro.norm360(magnetic + declination)

    /**
     * Anchors Sun/Moon calibration directly against True celestial azimuth and fused/gyro heading.
     * Applies ZERO magnetic declination because [bodyTrueAzimuthDeg] is already referenced to True North.
     */
    fun skyCalibrationOffset(bodyTrueAzimuthDeg: Double, gyroHeadingDeg: Double): Double? {
        if (!bodyTrueAzimuthDeg.isFinite() || !gyroHeadingDeg.isFinite()) return null
        return Astro.norm180(bodyTrueAzimuthDeg - gyroHeadingDeg)
    }

    /**
     * Resolves the active true heading during Sun/Moon calibration directly from the gyro heading
     * and the locked sky offset (strictly bypassing magnetometer declination and roomBias).
     */
    fun resolveSkyHeading(gyroHeadingDeg: Double, skyOffsetDeg: Double): Double {
        if (!gyroHeadingDeg.isFinite() || !skyOffsetDeg.isFinite()) return Double.NaN
        return Astro.norm360(gyroHeadingDeg + skyOffsetDeg)
    }

    /** Applies a clamped device azimuth trim (±MAX_DEVICE_TRIM_DEG) to a true-north heading. */
    fun applyDeviceTrim(trueHeadingDeg: Double, trimDeg: Double): Double {
        if (!trueHeadingDeg.isFinite()) return trueHeadingDeg
        val safeTrim = if (trimDeg.isFinite()) trimDeg.coerceIn(-MAX_DEVICE_TRIM_DEG, MAX_DEVICE_TRIM_DEG) else 0.0
        return Astro.norm360(trueHeadingDeg + safeTrim)
    }

    /**
     * Normalizes a persisted or measured device trim by clamping to ±MAX_DEVICE_TRIM_DEG
     * and snapping non-finite or near-zero (< 0.05°) values to 0.0.
     */
    fun normalizeDeviceTrim(trimDeg: Double): Double {
        if (!trimDeg.isFinite()) return 0.0
        val clamped = trimDeg.coerceIn(-MAX_DEVICE_TRIM_DEG, MAX_DEVICE_TRIM_DEG)
        return if (abs(clamped) < 0.05) 0.0 else clamped
    }

    /**
     * Computes signed device trim (= referenceAzimuth - rawTrueHeading) when within ±MAX_DEVICE_TRIM_DEG.
     * Returns null if inputs are non-finite or the discrepancy exceeds ±MAX_DEVICE_TRIM_DEG.
     */
    fun computeDeviceTrim(referenceAzimuthDeg: Double, rawTrueHeadingDeg: Double): Double? {
        if (!referenceAzimuthDeg.isFinite() || !rawTrueHeadingDeg.isFinite()) return null
        val delta = Astro.norm180(referenceAzimuthDeg - rawTrueHeadingDeg)
        return if (abs(delta) <= MAX_DEVICE_TRIM_DEG) delta else null
    }

    fun coordinates(lat: Double, lon: Double) =
        lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

    fun fresh(now: Long, at: Long, maxAge: Long) = at > 0 && now - at in 0..maxAge

    fun acceptLocation(age: Long, accuracy: Float, previousAge: Long, previousAccuracy: Float): Boolean {
        if (age !in 0..LOCATION_MAX_AGE_MS || !accuracy.isFinite() || accuracy <= 0) return false
        // Prefer accuracy only within a short time window; never pin the user to an old GPS fix.
        return previousAccuracy <= 0 || age <= previousAge && (previousAge > 30_000 ||
            accuracy <= max(30f, previousAccuracy * 1.5f))
    }

    /** Screen top edge projected onto the horizontal plane. Require face up, within 45 degrees. */
    fun heading(r: FloatArray, displayRotation: Int): Double? {
        if (r.size < 9 || r.any { !it.isFinite() } || r[8] < 0.7071f) return null
        val (east, north) = when (displayRotation) {
            1 -> -r[0].toDouble() to -r[3].toDouble()
            2 -> -r[1].toDouble() to -r[4].toDouble()
            3 -> r[0].toDouble() to r[3].toDouble()
            else -> r[1].toDouble() to r[4].toDouble()
        }
        if (hypot(east, north) < 0.5) return null
        return Astro.norm360(Math.toDegrees(atan2(east, north)))
    }

    /**
     * 3D tilt-compensated azimuth of the screen top edge projected onto the horizontal East-North plane.
     * Used when aiming the phone upward toward the Sun or Moon (supports tilt up to ~75° while
     * rejecting face-down orientations and near-zenith gimbal lock).
     */
    fun tiltedHeading(r: FloatArray, displayRotation: Int): Double? {
        if (r.size < 9 || r.any { !it.isFinite() } || r[8] < -0.1f) return null
        val (east, north) = when (displayRotation) {
            1 -> -r[0].toDouble() to -r[3].toDouble()
            2 -> -r[1].toDouble() to -r[4].toDouble()
            3 -> r[0].toDouble() to r[3].toDouble()
            else -> r[1].toDouble() to r[4].toDouble()
        }
        if (hypot(east, north) < 0.25) return null
        return Astro.norm360(Math.toDegrees(atan2(east, north)))
    }

    /**
     * Elevation angle (degrees) of the phone's top edge above the horizon, computed from the
     * rotation matrix's "up" vector (`up = [r[6], r[7], r[8]]`).
     * 0° = flat on table, +90° = top edge pointed straight at zenith.
     */
    fun topEdgeElevationDeg(up: FloatArray, displayRotation: Int): Double {
        if (up.size < 3 || up.any { !it.isFinite() }) return Double.NaN
        val upAlongTop = when (displayRotation) {
            1 -> -up[0].toDouble()
            2 -> -up[1].toDouble()
            3 -> up[0].toDouble()
            else -> up[1].toDouble()
        }
        return Math.toDegrees(asin(upAlongTop.coerceIn(-1.0, 1.0)))
    }

    /** Location error can dominate direction near the destination or its antipode. */
    fun directionDefined(lat: Double, lon: Double, accuracyM: Float): Boolean {
        if (!coordinates(lat, lon) || abs(lat) >= 89.9) return false
        val distance = Astro.distanceKm(lat, lon) * 1000
        val singularDistance = min(distance, PI * 6_371_008.8 - distance)
        return singularDistance > max(20.0, accuracyM.coerceAtLeast(0f) * 10.0)
    }

    /** Angular bearing uncertainty (degrees) caused by horizontal location error at this distance. */
    fun bearingUncertaintyDeg(lat: Double, lon: Double, accuracyM: Float): Double {
        if (!coordinates(lat, lon) || !accuracyM.isFinite() || accuracyM <= 0f) return 0.0
        val distanceM = Astro.distanceKm(lat, lon) * 1000.0
        if (!distanceM.isFinite() || distanceM <= 0.0) return 180.0
        return bearingUncertaintyDeg(accuracyM.toDouble(), distanceM)
    }

    /** Dynamic GPS angular uncertainty: atan2(accuracyMeters, distanceMeters) in degrees, clamped to [0°, 180°]. */
    fun bearingUncertaintyDeg(accuracyMeters: Double, distanceMeters: Double): Double {
        if (!accuracyMeters.isFinite() || accuracyMeters <= 0.0) return 0.0
        if (!distanceMeters.isFinite() || distanceMeters <= 0.0) return 180.0
        return Math.toDegrees(atan2(accuracyMeters, distanceMeters)).coerceIn(0.0, 180.0)
    }

    /** True when close enough to the Kaaba that coarse/city location causes large bearing errors. */
    fun isNearKaaba(lat: Double, lon: Double, radiusKm: Double = 5.0): Boolean {
        if (!coordinates(lat, lon)) return false
        val d = Astro.distanceKm(lat, lon)
        return d.isFinite() && d < radiusKm
    }

    /**
     * True only when the user is physically near the Kaaba (within [radiusKm]),
     * normal [directionDefined] is suppressing the arrow due to location accuracy,
     * and a finite great-circle bearing still exists — allowing an explicit test override.
     */
    fun canTestAtKaaba(lat: Double, lon: Double, accuracyM: Float, radiusKm: Double = 1.5): Boolean {
        if (!coordinates(lat, lon)) return false
        if (directionDefined(lat, lon, accuracyM)) return false
        return isNearKaaba(lat, lon, radiusKm) && Astro.qibla(lat, lon).isFinite()
    }
}
