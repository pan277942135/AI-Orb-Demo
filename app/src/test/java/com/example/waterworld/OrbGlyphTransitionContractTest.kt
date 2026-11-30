package com.example.waterworld

import com.example.waterworld.transition.DemoSpeciesCatalog
import com.example.waterworld.transition.OrbGlyphParticleData
import com.example.waterworld.transition.OrbGlyphShaders
import com.example.waterworld.transition.OrbGlyphTextMaskFactory
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.OrbGlyphTransitionException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.hypot
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OrbGlyphTransitionContractTest {

    private fun resolveWorkspaceRoot(): File {
        val candidates = listOf(File("."), File(".."), File("/app/applet"))
        return candidates.firstOrNull {
            File(it, "app/src/main/java/com/example/waterworld/WaterWorldStaticRenderer.kt").isFile
        } ?: error("Unable to locate workspace root")
    }

    private fun stripGlslComments(glsl: String): String {
        val noBlock = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL).replace(glsl, "")
        return Regex("//[^\\n]*").replace(noBlock, "")
    }

    private fun parseDeclaredAndReadUniforms(glsl: String): Map<String, Int> {
        val clean = stripGlslComments(glsl)
        val declRegex = Regex("\\buniform\\s+\\w+\\s+(\\w+)(?:\\[\\d+])?\\s*;")
        val declared = declRegex.findAll(clean).map { it.groupValues[1] }.toSet()
        val executableBody = declRegex.replace(clean, "")
        return declared.associateWith { name ->
            Regex("\\b${Regex.escape(name)}\\b").findAll(executableBody).count()
        }
    }

    @Test
    fun t01_speciesCatalogContainsExact15ChineseFishEntries() {
        val expected = listOf(
            Triple(0, "bighead_carp", "鳙鱼"),
            Triple(1, "black_carp", "青鱼"),
            Triple(2, "catfish", "鲶鱼"),
            Triple(3, "channel_catfish", "叉尾鮰"),
            Triple(4, "chinese_perch", "鳜鱼"),
            Triple(5, "crucian_carp", "鲫鱼"),
            Triple(6, "culter", "翘嘴鱼"),
            Triple(7, "grass_carp", "草鱼"),
            Triple(8, "redfin_culter", "红梢"),
            Triple(9, "silver_carp", "白鲢"),
            Triple(10, "snakehead", "黑鱼"),
            Triple(11, "striped_bass", "鲈鱼"),
            Triple(12, "tilapia", "罗非鱼"),
            Triple(13, "white_amur_bream", "鳊鱼"),
            Triple(14, "yellow_catfish", "黄骨鱼"),
        )
        assertEquals(15, DemoSpeciesCatalog.SPECIES.size)
        for ((idx, key, zh) in expected) {
            val sp = DemoSpeciesCatalog.byIndex(idx)
            assertEquals(idx, sp.classIndex)
            assertEquals(key, sp.speciesKey)
            assertEquals(zh, sp.displayNameZh)
            assertTrue(sp.displayNameZh.isNotBlank())
        }
    }

    @Test
    fun t02_speciesSelectionIsSeedDeterministicAndNeverRepeatsPrevious() {
        val a = DemoSpeciesCatalog.selectNextSpecies(previousClassIndex = 4, seed = 12345L)
        val b = DemoSpeciesCatalog.selectNextSpecies(previousClassIndex = 4, seed = 12345L)
        assertEquals(a, b)

        var prev: Int? = null
        val rng = Random(99L)
        repeat(60) {
            val next = DemoSpeciesCatalog.selectNextSpecies(previousClassIndex = prev, random = rng)
            if (prev != null) {
                assertNotEquals("Consecutive selection must not repeat classIndex=$prev", prev, next.classIndex)
            }
            prev = next.classIndex
        }
    }

    @Test
    fun t03_glyphTextMaskFactoryRejectsBlankAndProducesValidMaskAndSamples() {
        try {
            OrbGlyphTextMaskFactory.createMask("   ")
            fail("Expected GLYPH_MASK_EMPTY for blank string")
        } catch (expected: OrbGlyphTransitionException) {
            assertEquals(OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY, expected.errorCode)
        }

        val mask = OrbGlyphTextMaskFactory.createMask("黑鱼")
        try {
            assertTrue(mask.width in 25..OrbGlyphTextMaskFactory.CANVAS_WIDTH)
            assertTrue(mask.height in 25..OrbGlyphTextMaskFactory.CANVAS_HEIGHT)
            assertTrue(mask.aspectRatio > 0f)
            assertTrue("Expected positive glyph stroke samples", mask.sampleCount > 100)
            assertEquals(0, mask.targetSamples.size % 2)
            for (i in mask.targetSamples.indices) {
                val coord = mask.targetSamples[i]
                assertTrue("Normalized UV must be in [0,1], got $coord", coord in 0f..1f)
            }
        } finally {
            mask.recycle()
        }
    }

    @Test
    fun t04_particleBufferBuilds4096VogelDiskAndStratifiedSeedTargets() {
        val samples = FloatArray(512 * 2) { idx ->
            if (idx % 2 == 0) ((idx / 2) % 32) / 31f else ((idx / 2) / 32) / 15f
        }
        val dataA = OrbGlyphParticleData.build(
            targetSamples = samples,
            glyphAspectRatio = 0.42f,
            sphereCenterX = 626.47575f,
            sphereCenterY = 596.34413f,
            sphereRadiusPx = 422.29866f,
            canvasSize = 1254f,
            seed = 777L,
        )
        val dataB = OrbGlyphParticleData.build(
            targetSamples = samples,
            glyphAspectRatio = 0.42f,
            sphereCenterX = 626.47575f,
            sphereCenterY = 596.34413f,
            sphereRadiusPx = 422.29866f,
            canvasSize = 1254f,
            seed = 777L,
        )
        val dataC = OrbGlyphParticleData.build(
            targetSamples = samples,
            glyphAspectRatio = 0.42f,
            sphereCenterX = 626.47575f,
            sphereCenterY = 596.34413f,
            sphereRadiusPx = 422.29866f,
            canvasSize = 1254f,
            seed = 888L,
        )

        assertEquals(4096, dataA.particleCount)
        assertEquals(4096 * 5, dataA.vertexFloats.size)
        assertEquals(20, OrbGlyphParticleData.STRIDE_BYTES)
        assertArrayEquals(dataA.vertexFloats, dataB.vertexFloats, 0f)
        assertFalse(
            "Different seeds must change target assignment",
            dataA.vertexFloats.contentEquals(dataC.vertexFloats),
        )

        val maxAllowedR = 422.29866f * 0.88f + 0.01f
        for (i in 0 until 4096) {
            val base = i * 5
            val sx = dataA.vertexFloats[base]
            val sy = dataA.vertexFloats[base + 1]
            val tu = dataA.vertexFloats[base + 2]
            val tv = dataA.vertexFloats[base + 3]
            val sd = dataA.vertexFloats[base + 4]
            val dist = hypot(sx - 626.47575f, sy - 596.34413f)
            assertTrue("Vogel disk point must lie inside sphereRadius * 0.88 ($dist)", dist <= maxAllowedR)
            assertTrue(tu in 0f..1f)
            assertTrue(tv in 0f..1f)
            assertTrue(sd in 0f..1f)
        }
    }

    @Test
    fun t05_targetRectFitsInsideSphereAndIsCenteredAtSphereCenter() {
        val wideRect = OrbGlyphParticleData.computeTargetRect(
            sphereCenterX = 626.5f,
            sphereCenterY = 596.3f,
            sphereRadiusPx = 422.3f,
            canvasSize = 1254f,
            glyphAspectRatio = 0.28f,
        )
        assertEquals(626.5f, wideRect.centerX, 1e-3f)
        assertEquals(596.3f, wideRect.centerY, 1e-3f)
        assertTrue(wideRect.width <= 422.3f * 2f * 0.86f + 0.01f)
        assertTrue(wideRect.height <= 422.3f * 2f * 0.52f + 0.01f)

        val tallRect = OrbGlyphParticleData.computeTargetRect(
            sphereCenterX = 626.5f,
            sphereCenterY = 596.3f,
            sphereRadiusPx = 422.3f,
            canvasSize = 1254f,
            glyphAspectRatio = 0.90f,
        )
        assertEquals(422.3f * 2f * 0.52f, tallRect.height, 0.05f)
        assertEquals(0.90f, tallRect.height / tallRect.width, 1e-3f)
    }

    @Test
    fun t06_controllerTimingCurvesAndStateMachineLifecycle() {
        val kf01 = OrbGlyphTransitionController.evaluateAtElapsedMs(0f)
        val kf02 = OrbGlyphTransitionController.evaluateAtElapsedMs(250f)
        val kf03 = OrbGlyphTransitionController.evaluateAtElapsedMs(800f)
        val kf04 = OrbGlyphTransitionController.evaluateAtElapsedMs(1300f)
        val kf05 = OrbGlyphTransitionController.evaluateAtElapsedMs(1850f)
        val kf06 = OrbGlyphTransitionController.evaluateAtElapsedMs(2300f)

        assertEquals(0f, kf01.orbErase, 1e-4f)
        assertEquals(0f, kf01.particleIn, 1e-4f)
        assertEquals(0f, kf01.glyphOpacity, 1e-4f)
        assertEquals(0f, kf01.particleMorph, 1e-4f)

        assertTrue(kf02.particleIn > 0f && kf02.particleMorph > 0f)
        assertEquals(0f, kf02.glyphOpacity, 1e-4f)

        assertTrue(kf03.orbErase > 0.9f)
        assertEquals(1f, kf03.particleIn, 1e-4f)

        assertEquals(1f, kf04.orbErase, 1e-4f)
        assertTrue(kf04.particleMorph > 0.5f && kf04.particleMorph < 0.9f)

        assertTrue(kf05.glyphOpacity > 0.5f)
        assertTrue(kf05.particleOut < 1f)

        assertEquals(1f, kf06.orbErase, 1e-4f)
        assertEquals(0f, kf06.particleOut, 1e-4f)
        assertEquals(1f, kf06.glyphOpacity, 1e-4f)
        assertEquals(1f, kf06.particleMorph, 1e-4f)

        // State machine flow: IDLE -> CAPTURE_PENDING -> RUNNING -> COMPLETE -> repeat
        val ctrl = OrbGlyphTransitionController()
        assertEquals(OrbGlyphTransitionController.TransitionState.IDLE, ctrl.state)
        val sp1 = DemoSpeciesCatalog.byIndex(10)
        ctrl.beginCapturePending(sp1, nowNs = 1_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.CAPTURE_PENDING, ctrl.state)
        assertTrue(ctrl.isAnimating)

        ctrl.startRunning(nowNs = 1_010_000_000L)
        val mid = ctrl.update(nowNs = 1_010_000_000L + 1_150_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.RUNNING, mid.state)
        assertTrue(ctrl.isAnimating)

        val done = ctrl.update(nowNs = 1_010_000_000L + 2_350_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.COMPLETE, done.state)
        assertFalse(ctrl.isAnimating)
        assertTrue(ctrl.isOverlayActive)
    }

    @Test
    fun t07_controllerErrorCodesAndTimeoutRecovery() {
        assertEquals(8, OrbGlyphTransitionController.TransitionErrorCode.entries.size)
        val ctrl = OrbGlyphTransitionController()
        ctrl.beginCapturePending(DemoSpeciesCatalog.byIndex(0), nowNs = 1_000_000_000L)
        ctrl.startRunning(nowNs = 1_000_000_000L)
        val timedOut = ctrl.update(nowNs = 1_000_000_000L + 15_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.FAILED, timedOut.state)
        assertEquals(OrbGlyphTransitionController.TransitionErrorCode.TRANSITION_TIMEOUT, ctrl.lastErrorCode)
        assertFalse(ctrl.isAnimating)
        assertFalse(ctrl.isOverlayActive)

        // Can recover cleanly on next trigger
        ctrl.beginCapturePending(DemoSpeciesCatalog.byIndex(1), nowNs = 20_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.CAPTURE_PENDING, ctrl.state)
        assertEquals(null, ctrl.lastErrorCode)
    }

    @Test
    fun t08_transitionShadersHaveZeroUnusedUniformsAndNoForbiddenCalls() {
        val programs = listOf(
            "backgroundRestore" to (WaterWorldShaders.FULLSCREEN_VERTEX to OrbGlyphShaders.BACKGROUND_RESTORE_FRAGMENT),
            "particle" to (OrbGlyphShaders.PARTICLE_VERTEX to OrbGlyphShaders.PARTICLE_FRAGMENT),
            "finalGlyph" to (WaterWorldShaders.FULLSCREEN_VERTEX to OrbGlyphShaders.FINAL_GLYPH_FRAGMENT),
        )
        for ((name, pair) in programs) {
            assertTrue(pair.first.startsWith("#version 300 es"))
            assertTrue(pair.second.startsWith("#version 300 es"))
            val combined = HashMap<String, Int>()
            parseDeclaredAndReadUniforms(pair.first).forEach { (u, c) -> combined[u] = (combined[u] ?: 0) + c }
            parseDeclaredAndReadUniforms(pair.second).forEach { (u, c) -> combined[u] = (combined[u] ?: 0) + c }
            val unused = combined.filterValues { it == 0 }.keys
            assertTrue("Transition shader '$name' has dead uniform(s): $unused", unused.isEmpty())
        }

        val root = resolveWorkspaceRoot()
        val transitionDir = File(root, "app/src/main/java/com/example/waterworld/transition")
        val allSources = transitionDir.listFiles()?.joinToString("\n") { it.readText() }.orEmpty()
        assertFalse("Transition code must never call glReadPixels at runtime", allSources.contains("glReadPixels"))
        assertFalse("Transition code must never use PixelCopy at runtime", allSources.contains("PixelCopy"))
        assertFalse("Transition code must never touch WaterWorldMotionTimeline", allSources.contains("WaterWorldMotionTimeline"))
    }
}
