package com.aly.trueqibla

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

/**
 * Signature-protected ContentProvider (`com.sahl.permission.UNION`) exposing the latest
 * verified Qibla bearing, distance to Makkah, location, and next Sun-over-Kaaba timestamp
 * for SahlHome and other Sahl Union apps.
 */
class QiblaUnionProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "com.sahl.qibla.union"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY/status")

        val COLUMNS = arrayOf(
            "bearing",
            "distance_km",
            "lat",
            "lon",
            "location_label",
            "location_source",
            "verified_at",
            "next_sun_over_kaaba"
        )
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cursor = MatrixCursor(COLUMNS, 1)
        val ctx = context ?: return cursor
        val snap = QiblaStore.load(ctx)
        val nextSun = Astro.nextSunOverKaaba(System.currentTimeMillis()).firstOrNull() ?: 0L
        if (snap != null) {
            cursor.addRow(
                arrayOf<Any?>(
                    if (snap.bearing.isFinite()) snap.bearing else Double.NaN,
                    if (snap.distanceKm.isFinite()) snap.distanceKm else Double.NaN,
                    snap.lat,
                    snap.lon,
                    snap.locationLabel,
                    snap.locationSource,
                    snap.verifiedAt,
                    nextSun
                )
            )
        } else {
            cursor.addRow(
                arrayOf<Any?>(
                    Double.NaN,
                    Double.NaN,
                    Double.NaN,
                    Double.NaN,
                    "",
                    "",
                    0L,
                    nextSun
                )
            )
        }
        return cursor
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.com.sahl.qibla.status"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
