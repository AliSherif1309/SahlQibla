package com.aly.trueqibla

import android.content.Context
import android.net.Uri
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Lightweight read-only client for SahlAdhan's union prayer_state provider.
 * Returns null cleanly when SahlAdhan is absent, unauthorized, or returns empty data.
 */
object SahlPrayerPillClient {
    const val PROVIDER_URI = "content://com.sahl.adhan.union/prayer_state"
    const val COL_NEXT_PRAYER_NAME = "next_prayer_name"
    const val COL_NEXT_PRAYER_EPOCH_MS = "next_prayer_epoch_ms"
    const val ADHAN_PACKAGE = "com.sahl.adhan"

    private const val NEAR_WINDOW_MINUTES = 180L
    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    data class NextPrayer(
        val prayerKey: String,
        val epochMs: Long,
        val label: String
    )

    fun query(context: Context, isArabic: Boolean, nowMs: Long = System.currentTimeMillis()): NextPrayer? =
        runCatching {
            val uri = Uri.parse(PROVIDER_URI)
            context.contentResolver.query(
                uri,
                arrayOf(COL_NEXT_PRAYER_NAME, COL_NEXT_PRAYER_EPOCH_MS),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIdx = cursor.getColumnIndex(COL_NEXT_PRAYER_NAME)
                val timeIdx = cursor.getColumnIndex(COL_NEXT_PRAYER_EPOCH_MS)
                if (nameIdx < 0 || timeIdx < 0) return@use null
                val name = cursor.getString(nameIdx)?.trim().orEmpty()
                val epochMs = cursor.getLong(timeIdx)
                val label = formatNextPrayerLabel(name, epochMs, nowMs, isArabic, ZoneId.systemDefault())
                    ?: return@use null
                NextPrayer(prayerKey = name, epochMs = epochMs, label = label)
            }
        }.getOrNull()

    /**
     * Pure helper formatting a concise next-prayer pill string in EN/AR.
     * Example: `Asr · 15:24 (in 42m)` or `العصر · 15:24 (بعد 42 د)`.
     */
    fun formatNextPrayerLabel(
        prayerKey: String,
        epochMs: Long,
        nowMs: Long,
        isArabic: Boolean,
        zoneId: ZoneId
    ): String? {
        val cleanKey = prayerKey.trim()
        if (cleanKey.isEmpty() || epochMs <= 0L) return null
        val displayName = localizedPrayerName(cleanKey, isArabic)
        val timeText = TIME_FMT.format(Instant.ofEpochMilli(epochMs).atZone(zoneId))
        val diffMin = (epochMs - nowMs) / 60_000L
        return if (diffMin in 1L..NEAR_WINDOW_MINUTES) {
            if (isArabic) {
                "$displayName · $timeText (بعد $diffMin د)"
            } else {
                "$displayName · $timeText (in ${diffMin}m)"
            }
        } else if (diffMin == 0L && epochMs >= nowMs) {
            if (isArabic) "$displayName · $timeText (الآن)" else "$displayName · $timeText (now)"
        } else {
            "$displayName · $timeText"
        }
    }

    private fun localizedPrayerName(raw: String, isArabic: Boolean): String =
        when (raw.lowercase(Locale.US)) {
            "fajr" -> if (isArabic) "الفجر" else "Fajr"
            "sunrise", "shuruq" -> if (isArabic) "الشروق" else "Sunrise"
            "dhuhr", "zuhr" -> if (isArabic) "الظهر" else "Dhuhr"
            "asr" -> if (isArabic) "العصر" else "Asr"
            "maghrib" -> if (isArabic) "المغرب" else "Maghrib"
            "isha" -> if (isArabic) "العشاء" else "Isha"
            else -> raw
        }
}
