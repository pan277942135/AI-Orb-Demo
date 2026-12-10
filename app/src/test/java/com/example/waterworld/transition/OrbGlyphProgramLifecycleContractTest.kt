package com.example.waterworld.transition

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level contract tests for P0-A: Shader/GPU resource lifecycle separation.
 *
 * These tests run on the JVM without a GL context. They assert the structural invariants that keep
 * A18-admitted context-level programs alive across attempt completion/failure/cancel/rollback —
 * the root cause of the real-device ORB_GLYPH_PARTICLE_SHADER_NOT_ADMITTED and of the reverted
 * 81bb622 fix. Runtime liveness on a real GL context is verified by device Evidence, not here.
 */
class OrbGlyphProgramLifecycleContractTest {

    private fun resolveWorkspaceRoot(): File {
        val candidates = listOf(File("."), File(".."), File("/app/applet"))
        return candidates.firstOrNull {
            File(it, "app/src/main/java/com/example/waterworld/WaterWorldProgram.kt").isFile
        } ?: error("Unable to locate workspace root with WaterWorldProgram.kt")
    }

    private fun src(relativePath: String): String =
        File(resolveWorkspaceRoot(), relativePath).readText()

    /**
     * Extracts a method's source text regardless of block body (`{ ... }`) or expression body
     * (`= ...`). Stops at the next member declaration or at class closing brace.
     */
    private fun methodBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("Missing method signature: $signature", start >= 0)
        val declaration = Regex("^    (private |internal |public |protected |override |open |fun |val |var |@|companion|init\\b)").toPattern()
        val out = StringBuilder()
        var first = true
        for (line in source.substring(start).lines()) {
            if (!first && (line.startsWith("}") || declaration.matcher(line).find())) break
            out.append(line).append('\n')
            first = false
        }
        return out.toString()
    }

    private val animationRenderers = listOf(
        "app/src/main/java/com/example/waterworld/transition/OrbGlyphParticleRenderer.kt",
        "app/src/main/java/com/example/waterworld/transition/OrbGlyphEnergyStreamRenderer.kt",
        "app/src/main/java/com/example/waterworld/transition/OrbGlyphStrokeMeshRenderer.kt",
        "app/src/main/java/com/example/waterworld/transition/OrbGlyphFinalRenderer.kt",
    )

    @Test
    fun t01_eachAnimationRendererExposesAttemptReleaseThatDoesNotReleaseProgram() {
        animationRenderers.forEach { path ->
            val source = src(path)
            assertTrue("$path must expose releaseAttemptResources()", source.contains("fun releaseAttemptResources()"))
            val attemptBody = methodBody(source, "fun releaseAttemptResources()")
            assertFalse(
                "$path releaseAttemptResources() must NOT release the context-level program",
                attemptBody.contains("program?.release()") || attemptBody.contains("program = null"),
            )
        }
    }

    @Test
    fun t02_contextReleaseDelegatesToAttemptReleaseThenReleasesProgram() {
        animationRenderers.forEach { path ->
            val source = src(path)
            val releaseBody = methodBody(source, "fun release()")
            assertTrue(
                "$path release() must delegate to releaseAttemptResources()",
                releaseBody.contains("releaseAttemptResources()"),
            )
            assertTrue(
                "$path release() must release the program at context level",
                releaseBody.contains("program?.release()") && releaseBody.contains("program = null"),
            )
        }
    }

    @Test
    fun t03_eachAnimationRendererExposesProgramLivenessCheck() {
        animationRenderers.forEach { path ->
            val source = src(path)
            assertTrue(
                "$path must expose isProgramLive(expectedContextGeneration)",
                source.contains("fun isProgramLive(expectedContextGeneration: Long): Boolean"),
            )
            assertTrue(
                "$path liveness check must delegate to WaterWorldProgram.isLive",
                source.contains("program?.isLive(expectedContextGeneration)"),
            )
        }
    }

    @Test
    fun t04_prebuiltStrokeGeometrySurvivesAttemptRelease() {
        val source = src(animationRenderers[2]) // StrokeMeshRenderer
        val attemptBody = methodBody(source, "fun releaseAttemptResources()")
        assertFalse(
            "pre-built 43-stroke CPU geometry (preparedSet) is scene-prewarm level and must survive attempt release",
            attemptBody.contains("preparedSet = null") || attemptBody.contains("preparedKey = null"),
        )
        val releaseBody = methodBody(source, "fun release()")
        assertTrue(
            "preparedSet must only be cleared at context-level release",
            releaseBody.contains("preparedSet = null"),
        )
    }

    @Test
    fun t05_transitionRendererAttemptCleanupNeverCallsContextRelease() {
        val source = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt")
        val body = methodBody(source, "private fun releaseAttemptGpuResources()")
        assertTrue("releaseAttemptGpuResources must call each renderer's releaseAttemptResources()", body.contains("releaseAttemptResources()"))
        assertFalse("releaseAttemptGpuResources must NOT call context-level release()", body.contains("Renderer.release()"))
    }

    @Test
    fun t06_readyChecksActualProgramLivenessNotJustHistoricalReceipt() {
        val source = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt")
        assertTrue("allAnimationProgramsLive() helper must exist", source.contains("private fun allAnimationProgramsLive"))
        val helper = methodBody(source, "private fun allAnimationProgramsLive")
        assertTrue("READY must check all five A18 programs", helper.contains("isProgramLive(glContextGeneration)"))
        // isPrewarmReadyForClick now delegates to the 16-condition contract; the liveness
        // requirement lives in transitionReadySnapshot(), which must still require live programs.
        assertTrue("isPrewarmReadyForClick must delegate to the contract",
            methodBody(source, "internal fun isPrewarmReadyForClick").contains("transitionReadySnapshot"))
        assertTrue("contract snapshot must require live programs",
            methodBody(source, "internal fun transitionReadySnapshot").contains("allAnimationProgramsLive(glContextGeneration)"))
        val g21Start = source.indexOf("\"G21_REQUIRED_SHADER_PROGRAMS_ADMITTED\"")
        assertTrue("G21 gate must exist", g21Start >= 0)
        val g21 = source.substring(g21Start, (g21Start + 900).coerceAtMost(source.length))
        assertTrue("G21 must combine historical receipts with actual program liveness", g21.contains("allAnimationProgramsLive(scene.glContextGeneration)"))
    }

    @Test
    fun t07_programLivenessUsesGenerationAndReleasedFlag() {
        val source = src("app/src/main/java/com/example/waterworld/WaterWorldProgram.kt")
        assertTrue("WaterWorldProgram must expose isLive(expectedContextGeneration)", source.contains("fun isLive(expectedContextGeneration: Long): Boolean"))
        val body = methodBody(source, "fun isLive(expectedContextGeneration: Long): Boolean")
        assertTrue("isLive must reject released programs", body.contains("!released"))
        assertTrue("isLive must require a valid program id", body.contains("id > 0"))
        assertTrue("isLive must require matching GL context generation", body.contains("glContextGeneration == expectedContextGeneration"))
    }

    @Test
    fun t08_gateNamesUnchangedAndA18AdmissionPreserved() {
        val gateSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphReadyBundle.kt")
        assertTrue("G22 must remain in the authoritative gate set", gateSrc.contains("\"G22_GLYPH_STROKE_MESH_READY\""))
        assertTrue("gate count must remain 22", Regex("\"G\\d\\d_[A-Z0-9_]+\"").findAll(gateSrc).count() == 22)

        val staticSrc = src("app/src/main/java/com/example/waterworld/WaterWorldStaticRenderer.kt")
        assertTrue("A18 shader admission stage must be preserved", staticSrc.contains("A18_ORB_GLYPH_SHADER_ADMISSION"))

        // 81bb622 anti-pattern must not regress: no re-admission inserted into the post-capture GPU prep path.
        val rendererSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt")
        val prepBody = methodBody(rendererSrc, "private fun finishParticlePreparationOnGlThread")
        assertFalse(
            "must NOT re-admit programs after source capture (reverted 81bb622 root cause)",
            prepBody.contains("prepareRequiredPrograms(") || prepBody.contains("prepareRequiredProgram("),
        )
    }
}
