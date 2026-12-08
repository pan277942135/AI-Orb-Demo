package com.example.waterworld.transition

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Contract tests for the pre-click glyph mask cache.
 *
 * These assert behaviour that the click path depends on, not timings:
 * ownership transfer, deterministic pixels versus an inline build, bounded memory, honest
 * miss reporting and refill after consumption.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OrbGlyphGlyphMaskPrewarmCacheTest {

    private lateinit var context: Context
    private lateinit var executor: java.util.concurrent.ExecutorService

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        executor = Executors.newFixedThreadPool(3)
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
        executor.awaitTermination(5, TimeUnit.SECONDS)
    }

    private fun resources() = OrbGlyphVisualExecutionResources.load(context.assets)

    @Test
    fun prewarm_buildsEveryCatalogMaskBeforeAnyClick() {
        val cache = OrbGlyphGlyphMaskPrewarmCache()
        val strokes = resources().requireForCrucian()

        assertTrue(cache.prewarmAll(context.assets, strokes, executor))
        assertTrue("prewarm must finish inside the test budget", cache.awaitIdle(PREWARM_BUDGET_MS))

        val json = cache.toJson()
        assertEquals(DemoSpeciesCatalog.SPECIES.size, json.getInt("speciesCount"))
        assertEquals(DemoSpeciesCatalog.SPECIES.size, json.getInt("readyCount"))
        assertEquals(0, json.getInt("failedCount"))
        assertEquals(DemoSpeciesCatalog.SPECIES.size, cache.cachedCount())
        assertTrue("cache memory must be reported", cache.estimatedBytes > 0L)
        assertTrue(
            "bounded cache must stay under the declared byte budget",
            cache.estimatedBytes < MAX_EXPECTED_BYTES,
        )
        cache.recycleAll()
    }

    @Test
    fun take_transfersOwnershipAndSecondTakeMisses() {
        val cache = OrbGlyphGlyphMaskPrewarmCache()
        cache.prewarmAll(context.assets, resources().requireForCrucian(), executor)
        assertTrue(cache.awaitIdle(PREWARM_BUDGET_MS))

        val key = DemoSpeciesCatalog.SPECIES.first().speciesKey
        val first = cache.take(key)
        assertNotNull("a prewarmed species must be served from cache", first)
        assertEquals("FULL", first!!.glyphCoverageStatus)
        assertNull("ownership transfer must consume the entry", cache.take(key))
        assertEquals("GLYPH_CACHE_ALREADY_CONSUMED", cache.missReason(key))
        first.recycle()
        cache.recycleAll()
    }

    @Test
    fun cachedMask_isPixelIdenticalToInlineBuild() {
        val cache = OrbGlyphGlyphMaskPrewarmCache()
        val strokes = resources().requireForCrucian()
        cache.prewarmAll(context.assets, strokes, executor)
        assertTrue(cache.awaitIdle(PREWARM_BUDGET_MS))

        val crucian = DemoSpeciesCatalog.SPECIES.first { it.speciesKey == "crucian_carp" }
        val cached = assertNotNull(cache.take(crucian.speciesKey))
        val inline = OrbGlyphTextMaskFactory.createMask(crucian.displayNameZh, context.assets, strokes)

        assertArrayEquals(cached.glyphAlphaMask, inline.glyphAlphaMask)
        assertArrayEquals(cached.glyphSdf, inline.glyphSdf)
        assertArrayEquals(cached.glyphSkeletonSamples, inline.glyphSkeletonSamples, 0f)
        assertArrayEquals(cached.glyphFillSamples, inline.glyphFillSamples, 0f)
        assertEquals(inline.width, cached.width)
        assertEquals(inline.height, cached.height)
        assertEquals(inline.glyphBounds, cached.glyphBounds)
        assertEquals(inline.aspectRatio, cached.aspectRatio, 1e-6f)
        assertNotNull("authored stroke progress must survive the cache", cached.glyphStrokeProgress)

        cached.recycle()
        inline.recycle()
        cache.recycleAll()
    }

    @Test
    fun requestRefill_restoresEntryAfterConsumption() {
        val cache = OrbGlyphGlyphMaskPrewarmCache()
        val strokes = resources().requireForCrucian()
        cache.prewarmAll(context.assets, strokes, executor)
        assertTrue(cache.awaitIdle(PREWARM_BUDGET_MS))

        val key = "crucian_carp"
        assertNotNull(cache.take(key))
        assertNull(cache.take(key))

        assertTrue(cache.requestRefill(key, context.assets, strokes, executor))
        assertTrue(cache.awaitIdle(PREWARM_BUDGET_MS))
        val refilled = cache.take(key)
        assertNotNull("refill must make the species clickable without paying inline build", refilled)
        refilled!!.recycle()
        cache.recycleAll()
    }

    @Test
    fun prewarm_isIdempotentAndNeverDuplicatesBuilds() {
        val cache = OrbGlyphGlyphMaskPrewarmCache()
        val strokes = resources().requireForCrucian()
        assertTrue(cache.prewarmAll(context.assets, strokes, executor))
        assertFalse("a second prewarm must be a no-op", cache.prewarmAll(context.assets, strokes, executor))
        assertTrue(cache.awaitIdle(PREWARM_BUDGET_MS))
        assertEquals(0, cache.toJson().getInt("duplicateBuildCount"))
        cache.recycleAll()
    }

    @Test
    fun missBeforePrewarm_isReportedHonestly() {
        val cache = OrbGlyphGlyphMaskPrewarmCache()
        val key = DemoSpeciesCatalog.SPECIES.first().speciesKey
        assertNull(cache.take(key))
        assertEquals("GLYPH_CACHE_NOT_PREWARMED", cache.missReason(key))
        assertEquals(1, cache.toJson().getInt("missCount"))
        assertEquals(0, cache.toJson().getInt("hitCount"))
    }

    @Test
    fun eviction_keepsCacheBoundedAndCountsEvictions() {
        val cache = OrbGlyphGlyphMaskPrewarmCache(maxCachedMasks = 2)
        cache.prewarmAll(context.assets, resources().requireForCrucian(), executor)
        assertTrue(cache.awaitIdle(PREWARM_BUDGET_MS))

        assertEquals(2, cache.cachedCount())
        assertTrue("overflow must be evicted, not silently kept", cache.toJson().getInt("evictionCount") > 0)
        cache.recycleAll()
    }

    @Test
    fun recycleAll_releasesEveryBitmap() {
        val cache = OrbGlyphGlyphMaskPrewarmCache()
        cache.prewarmAll(context.assets, resources().requireForCrucian(), executor)
        assertTrue(cache.awaitIdle(PREWARM_BUDGET_MS))
        cache.recycleAll()
        assertEquals(0, cache.cachedCount())
        assertEquals(0L, cache.estimatedBytes)
    }

    private fun <T> assertNotNull(value: T?): T {
        org.junit.Assert.assertNotNull(value)
        return value!!
    }

    private companion object {
        const val PREWARM_BUDGET_MS = 120_000L

        /** 15 masks measured at ~9.2 MB; allow headroom for a different font rasteriser build. */
        const val MAX_EXPECTED_BYTES = 24L * 1024 * 1024
    }
}
