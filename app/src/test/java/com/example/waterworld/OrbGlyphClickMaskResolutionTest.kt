package com.example.waterworld

import com.example.waterworld.transition.DemoSpeciesCatalog
import com.example.waterworld.transition.OrbGlyphVisualExecutionResources
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Proves the click path actually consumes the prewarmed glyph mask instead of rasterising inline.
 *
 * This is the regression guard for the "no resource preparation after the tap" requirement: if a
 * future change re-introduces `createMask` on the click path, `hitCount` stays 0 and this fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OrbGlyphClickMaskResolutionTest {

    private lateinit var executor: ExecutorService

    @Before
    fun setUp() {
        executor = Executors.newFixedThreadPool(3)
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
        executor.awaitTermination(5, TimeUnit.SECONDS)
    }

    @Test
    fun clickPath_consumesPrewarmedMaskAndReportsZeroRasterisation() {
        val activity = Robolectric.buildActivity(WaterWorldPreviewActivity::class.java).create().get()
        val cache = activity.glyphMaskPrewarmCacheForTest()
        val strokes = OrbGlyphVisualExecutionResources.load(activity.assets).requireForCrucian()
        val species = DemoSpeciesCatalog.SPECIES.first { it.speciesKey == "crucian_carp" }

        cache.prewarmAll(activity.assets, strokes, executor)
        org.junit.Assert.assertTrue(cache.awaitIdle(120_000))

        val mask = activity.resolveClickGlyphMask(species, "test_transition", strokes)

        assertNotNull(mask)
        assertEquals("FULL", mask.glyphCoverageStatus)
        val stats = cache.toJson()
        assertEquals("the click must be served from the prewarmed cache", 1, stats.getInt("hitCount"))
        assertEquals("no inline rasterisation may happen on a warm click", 0, stats.getInt("missCount"))
        mask.recycle()
    }

    @Test
    fun clickPath_reportsHonestMissAndStillProducesMask() {
        val activity = Robolectric.buildActivity(WaterWorldPreviewActivity::class.java).create().get()
        val cache = activity.glyphMaskPrewarmCacheForTest()
        val species = DemoSpeciesCatalog.SPECIES.first { it.speciesKey == "crucian_carp" }

        val mask = activity.resolveClickGlyphMask(species, "test_transition_cold", null)

        assertNotNull("a cold cache must still yield a usable mask", mask)
        assertEquals("FULL", mask.glyphCoverageStatus)
        val stats = cache.toJson()
        assertEquals(0, stats.getInt("hitCount"))
        assertEquals(1, stats.getInt("missCount"))
        assertEquals("GLYPH_CACHE_NOT_PREWARMED", cache.missReason(species.speciesKey))
        mask.recycle()
    }
}
