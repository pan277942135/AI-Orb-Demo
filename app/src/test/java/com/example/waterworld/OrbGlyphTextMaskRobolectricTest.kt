package com.example.waterworld

import com.example.waterworld.transition.OrbGlyphTextMaskFactory
import com.example.waterworld.transition.OrbGlyphShaders
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.OrbGlyphTransitionException
import com.example.waterworld.transition.DemoSpeciesCatalog
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OrbGlyphTextMaskRobolectricTest {

    @Test
    fun allFifteenFrozenSpeciesProduceVerifiedGlyphMasksAndSamples() {
        val assets = RuntimeEnvironment.getApplication().assets
        val mapping = OrbGlyphTextMaskFactory.loadGlyphFontMapping(assets)
        assertEquals("NotoSansSC-variable.ttf", mapping["鮰"])
        assertTrue(mapping.values.contains("MaShanZheng-Regular.ttf"))
        assets.open("fonts/MaShanZheng-OFL.txt").close()
        assets.open("fonts/NotoSansSC-OFL.txt").close()
        val expectedHashes = OrbGlyphTextMaskFactory.loadExpectedFontHashes(assets)
        val matrix = assets.open("transition_contracts/glyph_coverage_matrix.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONArray("species") }

        assertEquals(15, DemoSpeciesCatalog.SPECIES.size)
        for (species in DemoSpeciesCatalog.SPECIES) {
            val row = matrix.getJSONObject(species.classIndex)
            assertEquals(species.speciesKey, row.getString("speciesKey"))
            assertEquals(species.displayNameZh, row.getString("displayNameZh"))
            val characters = row.getJSONArray("characters")
            val expectedMapping = buildMap {
                for (index in 0 until characters.length()) {
                    val character = characters.getJSONObject(index)
                    put(character.getString("character"), character.getString("selectedFont"))
                }
            }
            val mask = OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets)
            try {
                assertEquals("${species.speciesKey} coverage", "FULL", mask.glyphCoverageStatus)
                assertEquals(expectedMapping, mask.glyphFontMapping)
                assertEquals(expectedMapping.keys, mask.glyphCodepoints.keys)
                expectedMapping.forEach { (character, font) ->
                    assertEquals("${species.speciesKey} codepoint $character", "U+${character.first().code.toString(16).uppercase()}", mask.glyphCodepoints[character])
                    assertEquals(expectedHashes[font], mask.glyphFontSha256[font])
                }
                assertTrue(mask.width > 0 && mask.height > 0)
                assertEquals(mask.width * mask.height, mask.glyphAlphaMask.size)
                assertEquals(mask.width * mask.height, mask.glyphSdf.size)
                assertTrue(mask.glyphAlphaMask.any { (it.toInt() and 0xff) >= OrbGlyphTextMaskFactory.ALPHA_SAMPLE_THRESHOLD })
                assertTrue(mask.glyphSdf.any { it.toInt() != 0 })
                assertTrue(mask.glyphSkeletonSamples.size >= species.displayNameZh.length * 2)
                assertTrue(mask.glyphFillSamples.isNotEmpty())
                for (samples in listOf(mask.glyphSkeletonSamples, mask.glyphFillSamples)) {
                    assertEquals(0, samples.size % 2)
                    for (index in samples.indices step 2) {
                        val u = samples[index]
                        val v = samples[index + 1]
                        assertTrue(u.isFinite() && v.isFinite() && u in 0f..1f && v in 0f..1f)
                        val x = (u * mask.width).toInt().coerceIn(0, mask.width - 1)
                        val y = (v * mask.height).toInt().coerceIn(0, mask.height - 1)
                        assertTrue("${species.speciesKey} sample outside ink at $index", (mask.glyphAlphaMask[y * mask.width + x].toInt() and 0xff) >= OrbGlyphTextMaskFactory.ALPHA_SAMPLE_THRESHOLD)
                    }
                }
            } finally {
                mask.recycle()
                assertTrue(mask.bitmap.isRecycled)
            }
        }

        try {
            OrbGlyphTextMaskFactory.createMask("  ", assets)
            fail("Expected GLYPH_MASK_EMPTY for blank species text")
        } catch (expected: OrbGlyphTransitionException) {
            assertEquals(OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY, expected.errorCode)
        }

        val first = OrbGlyphTextMaskFactory.createMask("叉尾鮰", assets)
        val second = OrbGlyphTextMaskFactory.createMask("叉尾鮰", assets)
        try {
            assertEquals("NotoSansSC-variable.ttf", first.glyphFontMapping["鮰"])
            assertArrayEquals(first.glyphAlphaMask, second.glyphAlphaMask)
            assertArrayEquals(first.glyphSdf, second.glyphSdf)
            assertArrayEquals(first.glyphSkeletonSamples, second.glyphSkeletonSamples, 0f)
            assertArrayEquals(first.glyphFillSamples, second.glyphFillSamples, 0f)
        } finally {
            first.recycle()
            second.recycle()
        }
    }

    @Test
    fun targetSpeciesActualGlyphPixelsKeepMonotonicVisibleSupportThroughHandoff() {
        val assets = RuntimeEnvironment.getApplication().assets
        val expectedTargets = mapOf(
            "black_carp" to "青鱼",
            "culter" to "翘嘴鱼",
            "redfin_culter" to "红梢",
        )
        val elapsedSteps = listOf(0f, 1760f, 1776f, 1840f, 2000f, 2160f, 2320f, 2480f, 2560f, 3200f)
        for ((speciesKey, expectedName) in expectedTargets) {
            val species = DemoSpeciesCatalog.SPECIES.single { it.speciesKey == speciesKey }
            assertEquals("$speciesKey catalog name", expectedName, species.displayNameZh)
            val mask = OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets)
            try {
                val previousVisibleSupport = FloatArray(mask.glyphAlphaMask.size)
                for (elapsed in elapsedSteps) {
                    val frame = OrbGlyphTransitionController.evaluateAtElapsedMs(elapsed)
                    assertEquals(frame.glyphCompletionProgress, frame.glyphFillProgress, 0f)
                    assertEquals(frame.glyphCompletionProgress, frame.glyphOpacity, 0f)
                    for (pixel in mask.glyphAlphaMask.indices) {
                        val actualGlyphPixelAlpha = (mask.glyphAlphaMask[pixel].toInt() and 0xff) / 255f
                        val visibleSupport = actualGlyphPixelAlpha * frame.glyphCompletionProgress
                        assertTrue(
                            "$speciesKey support retreated at $elapsed ms, pixel=$pixel",
                            visibleSupport + 1e-6f >= previousVisibleSupport[pixel],
                        )
                        previousVisibleSupport[pixel] = visibleSupport
                    }
                }
                val completeFrame = OrbGlyphTransitionController.evaluateAtElapsedMs(2560f)
                assertTrue(completeFrame.glyphCompletionProgress == 1f)
                assertTrue(previousVisibleSupport.any { it > 0f })
            } finally {
                mask.recycle()
            }
        }

        assertTrue(OrbGlyphShaders.FINAL_GLYPH_FRAGMENT.contains("fill * uGlyphOpacity"))
        assertTrue(OrbGlyphShaders.FINAL_GLYPH_FRAGMENT.contains("uStrokeRevealProgress"))
    }

    @Test
    fun zhangSuenSkeletonPreservesConnectedStrokeEndpointsAndBranch() {
        val width = 15
        val height = 15
        val mask = ByteArray(width * height)
        for (y in 4..6) for (x in 2..12) mask[y * width + x] = 0xff.toByte()
        for (y in 5..13) for (x in 6..8) mask[y * width + x] = 0xff.toByte()
        val skeleton = OrbGlyphTextMaskFactory.topologySkeletonForTest(mask, width, height)
        assertArrayEquals(skeleton, OrbGlyphTextMaskFactory.topologySkeletonForTest(mask, width, height))
        val points = skeleton.indices.filter { skeleton[it] }
        assertTrue(points.isNotEmpty())
        val endpoints = points.count { index -> neighbors(skeleton, width, height, index) == 1 }
        val branches = points.count { index -> neighbors(skeleton, width, height, index) >= 3 }
        val ascii = (0 until height).joinToString("\n") { y ->
            (0 until width).joinToString("") { x -> if (skeleton[y * width + x]) "#" else "." }
        }
        assertTrue("Expected distinct left/right/lower stroke tips; endpoints=$endpoints", endpoints >= 2)
        assertTrue(points.any { it % width <= 4 && it / width in 4..6 })
        assertTrue("right stroke tip missing:\n$ascii", points.any { it % width >= 10 && it / width in 4..6 })
        assertTrue(points.any { it % width in 6..8 && it / width >= 11 })
        assertTrue(branches >= 1)
        assertEquals(1, countComponents(skeleton, width, height))
    }

    private fun neighbors(mask: BooleanArray, width: Int, height: Int, index: Int): Int {
        val x = index % width
        val y = index / width
        var count = 0
        for (dy in -1..1) for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val xx = x + dx
            val yy = y + dy
            if (xx in 0 until width && yy in 0 until height && mask[yy * width + xx]) count++
        }
        return count
    }

    private fun countComponents(mask: BooleanArray, width: Int, height: Int): Int {
        val visited = BooleanArray(mask.size)
        var components = 0
        for (start in mask.indices) {
            if (!mask[start] || visited[start]) continue
            components++
            val queue = ArrayDeque<Int>()
            queue.add(start)
            visited[start] = true
            while (queue.isNotEmpty()) {
                val index = queue.removeFirst()
                val x = index % width
                val y = index / width
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx in 0 until width && yy in 0 until height) {
                        val neighbor = yy * width + xx
                        if (mask[neighbor] && !visited[neighbor]) {
                            visited[neighbor] = true
                            queue.add(neighbor)
                        }
                    }
                }
            }
        }
        return components
    }
}
