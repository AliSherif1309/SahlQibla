package com.aly.trueqibla

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

data class City(
    val en: String,
    val ar: String,
    val countryEn: String,
    val countryAr: String,
    val lat: Double,
    val lon: Double
)

data class SavedPlace(
    val name: String,
    val lat: Double,
    val lon: Double
)

/**
 * Offline ~500-city database (Arabic & English), user-saved places,
 * and optional read-only fallback to SahlAdhan's Union location provider.
 */
object Cities {
    private const val PREF_SAVED = "saved_places"
    @Volatile
    private var cached: List<City>? = null

    fun all(ctx: Context): List<City> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val list = ArrayList<City>(512)
            try {
                ctx.assets.open("cities.tsv").bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (raw in lines) {
                        val line = raw.trim()
                        if (line.isEmpty() || line.startsWith("#")) continue
                        val parts = line.split('|')
                        if (parts.size < 6) continue
                        val lat = parts[4].toDoubleOrNull() ?: continue
                        val lon = parts[5].toDoubleOrNull() ?: continue
                        if (!Reliability.coordinates(lat, lon)) continue
                        list.add(City(parts[0], parts[1], parts[2], parts[3], lat, lon))
                    }
                }
            } catch (_: Exception) {
            }
            cached = list
            return list
        }
    }

    /** Normalizes Arabic letters & strips diacritics for forgiving offline search. */
    fun normalizeArabic(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s.lowercase()) {
            when (ch) {
                'أ', 'إ', 'آ', 'ٱ' -> sb.append('ا')
                'ة' -> sb.append('ه')
                'ى' -> sb.append('ي')
                in '\u064B'..'\u065F', '\u0670', '\u0640' -> { /* strip tashkeel & tatweel */ }
                else -> sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    fun search(ctx: Context, query: String, limit: Int = 50): List<City> {
        val allCities = all(ctx)
        val q = normalizeArabic(query)
        if (q.isEmpty()) return allCities.take(limit)
        val starts = ArrayList<City>()
        val contains = ArrayList<City>()
        for (c in allCities) {
            val en = c.en.lowercase()
            val ar = normalizeArabic(c.ar)
            val ce = c.countryEn.lowercase()
            val ca = normalizeArabic(c.countryAr)
            when {
                en.startsWith(q) || ar.startsWith(q) -> starts.add(c)
                en.contains(q) || ar.contains(q) || ce.contains(q) || ca.contains(q) -> contains.add(c)
            }
            if (starts.size >= limit) break
        }
        return (starts + contains).take(limit)
    }

    /** Returns the closest offline city within [maxKm] of `(lat, lon)`, or null if none is nearby. */
    fun nearestCity(ctx: Context, lat: Double, lon: Double, maxKm: Double = 50.0): City? {
        if (!Reliability.coordinates(lat, lon)) return null
        val list = all(ctx)
        var best: City? = null
        var bestKm = maxKm
        for (c in list) {
            // Fast bounding-box pre-filter (~0.5° ≈ 55 km latitude)
            if (kotlin.math.abs(c.lat - lat) > 0.6 && maxKm <= 60.0) continue
            val d = Astro.distanceBetweenKm(lat, lon, c.lat, c.lon)
            if (d.isFinite() && d < bestKm) {
                bestKm = d
                best = c
            }
        }
        return best
    }

    fun loadSaved(ctx: Context): List<SavedPlace> {
        val raw = ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE).getString(PREF_SAVED, null) ?: return emptyList()
        val out = ArrayList<SavedPlace>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                val lat = obj.optDouble("lat", Double.NaN)
                val lon = obj.optDouble("lon", Double.NaN)
                if (name.isNotEmpty() && Reliability.coordinates(lat, lon)) {
                    out.add(SavedPlace(name, lat, lon))
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun addSaved(ctx: Context, place: SavedPlace) {
        if (!Reliability.coordinates(place.lat, place.lon) || place.name.isBlank()) return
        val existing = loadSaved(ctx).filterNot {
            it.name.equals(place.name, ignoreCase = true) ||
                (kotlin.math.abs(it.lat - place.lat) < 0.001 && kotlin.math.abs(it.lon - place.lon) < 0.001)
        }
        savePlaces(ctx, (listOf(place) + existing).take(20))
    }

    fun removeSaved(ctx: Context, index: Int) {
        val current = loadSaved(ctx)
        if (index !in current.indices) return
        savePlaces(ctx, current.filterIndexed { i, _ -> i != index })
    }

    private fun savePlaces(ctx: Context, list: List<SavedPlace>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(JSONObject().apply {
                put("name", p.name)
                put("lat", p.lat)
                put("lon", p.lon)
            })
        }
        ctx.getSharedPreferences("qibla", Context.MODE_PRIVATE).edit()
            .putString(PREF_SAVED, arr.toString()).apply()
    }

    /**
     * Queries SahlAdhan's signature-protected Union ContentProvider (if installed and signed with the Sahl key)
     * for the user's configured prayer location.
     */
    fun querySahlAdhanLocation(ctx: Context): Triple<Double, Double, String>? {
        val uris = listOf(
            Uri.parse("content://com.sahl.adhan.union/location"),
            Uri.parse("content://com.sahl.adhan.union/status")
        )
        for (uri in uris) {
            try {
                ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val latIdx = c.getColumnIndex("lat").takeIf { it >= 0 } ?: c.getColumnIndex("latitude")
                        val lonIdx = c.getColumnIndex("lon").takeIf { it >= 0 } ?: c.getColumnIndex("longitude")
                        if (latIdx >= 0 && lonIdx >= 0) {
                            val la = c.getDouble(latIdx)
                            val lo = c.getDouble(lonIdx)
                            if (Reliability.coordinates(la, lo)) {
                                val cityIdx = c.getColumnIndex("city").takeIf { it >= 0 }
                                    ?: c.getColumnIndex("location_label").takeIf { it >= 0 }
                                    ?: c.getColumnIndex("name")
                                val label = if (cityIdx >= 0) c.getString(cityIdx)?.trim().orEmpty() else ""
                                return Triple(la, lo, label)
                            }
                        }
                    }
                }
            } catch (_: SecurityException) {
                return null
            } catch (_: Exception) {
            }
        }
        return null
    }
}
