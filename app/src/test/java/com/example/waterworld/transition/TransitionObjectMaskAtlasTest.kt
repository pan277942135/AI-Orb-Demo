package com.example.waterworld.transition

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionObjectMaskAtlasTest {
    private fun add(
        builder: TransitionObjectMaskAtlas.Builder,
        id: String,
        pixels: ByteArray,
        seed: Long = id.hashCode().toLong(),
    ) {
        val analysis = TransitionSourceRegistry.analyzeMask(pixels, 12, 12, seed)
        builder.add(
            sourceObjectId = id,
            sourceCategory = TransitionSourceCategory.ORB_CORE,
            sourceGroupId = "orb_core:$id",
            sourceSegmentId = null,
            maskId = "mask:$id",
            maskType = "PROJECTED_COVERAGE_MASK",
            pixelsTopLeft = pixels,
            sampleCount = analysis.sampleCount,
            sourceTransform = List(16) { if (it % 5 == 0) 1f else 0f },
            renderOrder = id.hashCode(),
            deterministicSeed = seed,
            depthTest = true,
            depthWrite = false,
            blendMode = "ALPHA",
        )
    }

    @Test
    fun partialAndCompleteOverlapKeepBothIndependentCoverageLayers() {
        val a = ByteArray(12 * 12)
        val b = ByteArray(12 * 12)
        for (y in 2..5) for (x in 1..4) a[y * 12 + x] = 255.toByte()
        for (y in 2..5) for (x in 3..6) b[y * 12 + x] = 128.toByte()
        val builder = TransitionObjectMaskAtlas.Builder(12, 12, maxTextureSize = 10, gutter = 1)
        add(builder, "A", a)
        add(builder, "B", b)
        val atlas = builder.build()
        assertArrayEquals(a, atlas.decodeMask("A"))
        assertArrayEquals(b, atlas.decodeMask("B"))
        val overlap = atlas.overlapStats()
        assertEquals(1, overlap.overlapPairCount)
        assertEquals(8, overlap.overlapPixelCount)
        assertEquals(2, overlap.maxOverlapLayersPerPixel)
        assertEquals(0L, atlas.roundTripDifferencePixelCount)

        val full = ByteArray(12 * 12)
        val values = intArrayOf(1, 32, 64, 127, 128, 192, 254, 255)
        values.forEachIndexed { index, value -> full[4 * 12 + 2 + index] = value.toByte() }
        val tieBuilder = TransitionObjectMaskAtlas.Builder(12, 12, maxTextureSize = 16, gutter = 2)
        add(tieBuilder, "front", full, 44L)
        add(tieBuilder, "back", full, 55L)
        val tiedAtlas = tieBuilder.build()
        assertArrayEquals(full, tiedAtlas.decodeMask("front"))
        assertArrayEquals(full, tiedAtlas.decodeMask("back"))
        assertEquals(1, tiedAtlas.overlapStats().overlapPairCount)
        assertEquals(8, tiedAtlas.layersByObjectId.getValue("front").nonzeroPixelCount)
        assertEquals(0L, tiedAtlas.roundTripDifferencePixelCount)
    }

    @Test
    fun eightBitCoverageAndTransparentGutterRoundTripWithoutThresholding() {
        val source = ByteArray(12 * 12)
        val coverage = intArrayOf(0, 1, 32, 64, 127, 128, 192, 254, 255)
        coverage.forEachIndexed { index, value -> source[3 * 12 + 1 + index] = value.toByte() }
        val builder = TransitionObjectMaskAtlas.Builder(12, 12, maxTextureSize = 16, gutter = 2)
        add(builder, "aa-edge", source)
        val atlas = builder.build()
        assertArrayEquals(source, atlas.decodeMask("aa-edge"))
        val layer = atlas.layers.single()
        assertEquals(8L, layer.nonzeroPixelCount)
        assertEquals(4L, layer.coveragePixelCount)
        assertEquals(0L, layer.roundTripDifferencePixelCount)
        val page = atlas.pages[layer.atlasPage]
        val rect = layer.atlasRect
        assertTrue((page.pixelsR8[(rect.paddedY) * page.width + rect.paddedX].toInt() and 0xff) == 0)
        assertTrue(page.width <= 16 && page.height <= 16)
        assertEquals(atlas.pages.sumOf { it.pixelsR8.size.toLong() }, atlas.cpuBytes)
    }
}
