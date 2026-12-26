package com.aly.trueqibla

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CitiesTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Test fun arabicNormalizationHandlesHamzaAndTaMarbuta() {
        assertEquals("مكه", Cities.normalizeArabic("مَكَّة"))
        assertEquals("الاسكندريه", Cities.normalizeArabic("الإسكندرية"))
        assertEquals("ابو ظبي", Cities.normalizeArabic("أبو ظبى"))
    }

    @Test fun offlineCityDatabaseLoadsAndSearchesBilingually() {
        val all = Cities.all(ctx)
        assertTrue("Expected ~500 cities, got ${all.size}", all.size >= 400)

        val riyadh = Cities.search(ctx, "Riyadh")
        assertTrue(riyadh.any { it.en == "Riyadh" && it.ar == "الرياض" })

        val makkah = Cities.search(ctx, "مكه")
        assertTrue(makkah.any { it.en == "Makkah" })

        val cairo = Cities.search(ctx, "Cairo")
        assertTrue(cairo.any { it.en == "Cairo" && it.ar == "القاهرة" })

        val london = Cities.search(ctx, "London")
        assertTrue(london.any { it.en == "London" })
    }

    @Test fun savedPlacesPersistAndRemove() {
        Cities.addSaved(ctx, SavedPlace("Home", 24.7136, 46.6753))
        val loaded = Cities.loadSaved(ctx)
        assertEquals(1, loaded.size)
        assertEquals("Home", loaded[0].name)
        Cities.removeSaved(ctx, 0)
        assertTrue(Cities.loadSaved(ctx).isEmpty())
    }

    @Test fun nearestCityMatchesWithin50Km() {
        val cairo = Cities.nearestCity(ctx, 30.05, 31.24, 50.0)
        assertNotNull(cairo)
        assertEquals("Cairo", cairo!!.en)
        // Open ocean far from any city returns null
        assertNull(Cities.nearestCity(ctx, 0.0, -30.0, 50.0))
    }
}
