package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level contract tests for the V2.1 production contradictions closed this round:
 *  - G18 energy-stream count semantics (38 groups / 39 draw instances / 14 bound + 1 accent = 15 paths)
 *  - 21/22 shader receipt contradiction -> single authoritative 22-program identity list
 *  - species-specific stroke mesh isolation (crucian 43 strokes must not be used by other species)
 *
 * These run on the JVM; runtime GLES/visual verification remains DEVICE_RUNTIME_PENDING.
 */
class OrbGlyphProductionContractV21Test {

    private fun resolveWorkspaceRoot(): File {
        val candidates = listOf(File("."), File(".."), File("/app/applet"))
        return candidates.firstOrNull {
            File(it, "app/src/main/java/com/example/waterworld/transition/OrbGlyphShaderIdentity.kt").isFile
        } ?: error("Unable to locate workspace root")
    }

    private fun src(relativePath: String): String =
        File(resolveWorkspaceRoot(), relativePath).readText()

    @Test
    fun t01_shaderAuthorityIsExactly22AndSingleSourced() {
        assertEquals(22, OrbGlyphShaderIdentity.COUNT)
        assertEquals(22, OrbGlyphShaderIdentity.ALL_LABELS.size)
        assertEquals(22, OrbGlyphShaderIdentity.ALL_LABELS.toSet().size)
        assertEquals("OrbGlyph.StrokeCrystal", OrbGlyphShaderIdentity.GLYPH_LABELS.last())

        // No module may hard-code a 21-count receipt check any more.
        val readyBundleSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphReadyBundle.kt")
        assertFalse("no isolated == 21 receipt check", readyBundleSrc.contains("shaderReadinessReceipts.size == 21"))
        assertTrue("ReadyBundle must use authoritative count", readyBundleSrc.contains("shaderReadinessReceipts.size == OrbGlyphShaderIdentity.COUNT"))
        assertTrue("ReadyBundle must verify program identity", readyBundleSrc.contains("OrbGlyphShaderIdentity.ALL_LABELS.toSet()"))

        val rendererSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt")
        assertTrue("renderer count is single-sourced", rendererSrc.contains("REQUIRED_SHADER_PROGRAM_COUNT: Int get() = OrbGlyphShaderIdentity.COUNT"))
        assertTrue("G20 core program count is single-sourced", rendererSrc.contains("renderGraphProgramIds.size == OrbGlyphShaderIdentity.CORE_COUNT"))
        val staticSrc = src("app/src/main/java/com/example/waterworld/WaterWorldStaticRenderer.kt")
        assertTrue("prewarm count is single-sourced", staticSrc.contains("REQUIRED_TRANSITION_SHADER_PROGRAM_COUNT: Int get() = OrbGlyphShaderIdentity.COUNT"))
    }

    @Test
    fun t02_energyCountSemanticsMatchProductionContract() {
        assertEquals(38, OrbGlyphEnergyIdentity.SOURCE_GROUPS)
        assertEquals(38, OrbGlyphEnergyIdentity.SOURCE_BOUND_INSTANCES)
        assertEquals(1, OrbGlyphEnergyIdentity.ACCENT_INSTANCES)
        assertEquals(39, OrbGlyphEnergyIdentity.TOTAL_DRAW_INSTANCES)
        assertEquals(14, OrbGlyphEnergyIdentity.BOUND_PATHS)
        assertEquals(1, OrbGlyphEnergyIdentity.ACCENT_PATHS)
        assertEquals(15, OrbGlyphEnergyIdentity.UNIQUE_PATHS)
        assertEquals("GOLD_FLOW_03", OrbGlyphEnergyIdentity.ACCENT_PATH_ID)
    }

    @Test
    fun t03_g18UsesTotalDrawInstancesAndCompletePathCount() {
        val rendererSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt")
        assertTrue("G18 must check 39 total draw instances", rendererSrc.contains("uploadedInstanceCount == OrbGlyphEnergyIdentity.TOTAL_DRAW_INSTANCES"))
        assertTrue("G18 must check 15 complete paths", rendererSrc.contains("uploadedPathCount == OrbGlyphEnergyIdentity.UNIQUE_PATHS"))
        assertTrue("G18 must keep 38 source-bound instances", rendererSrc.contains("uploadedBoundInstanceCount == OrbGlyphEnergyIdentity.SOURCE_BOUND_INSTANCES"))
        assertTrue("G18 must keep 14 bound paths", rendererSrc.contains("uploadedBoundPathCount == OrbGlyphEnergyIdentity.BOUND_PATHS"))
    }

    @Test
    fun t04_hasUploadedStreamsAcceptsTheAccentInstance() {
        val rendererSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphEnergyStreamRenderer.kt")
        assertTrue(
            "hasUploadedStreams must require 39 total instances, not 38",
            rendererSrc.contains("instances.size == OrbGlyphEnergyIdentity.TOTAL_DRAW_INSTANCES"),
        )
        assertTrue("accent instance must be counted", rendererSrc.contains("instances.count { it.isAccent } == OrbGlyphEnergyIdentity.ACCENT_INSTANCES"))
    }

    @Test
    fun t05_crucianStrokeMeshesAreSpeciesIsolated() {
        val rendererSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt")
        assertTrue("a species key constant must exist", rendererSrc.contains("CRUCIAN_CARP_SPECIES_KEY = \"crucian_carp\""))
        // Stroke upload must be guarded by the species check.
        val uploadGuard = rendererSrc.contains("if (request.species.speciesKey == CRUCIAN_CARP_SPECIES_KEY) {") &&
            rendererSrc.contains("strokeMeshRenderer.upload(")
        assertTrue("stroke mesh upload must be gated by crucian species", uploadGuard)
        // G22 non-crucian branch must reject reused crucian meshes.
        assertTrue(
            "non-crucian G22 must reject crucian stroke mesh reuse",
            rendererSrc.contains("finalGlyphRenderer.hasTexture && !strokeMeshRenderer.hasUploadedMeshes"),
        )
        // Draw must be gated by species.
        assertTrue("stroke draw must be gated by crucian species", rendererSrc.contains("activeRequest?.species?.speciesKey == CRUCIAN_CARP_SPECIES_KEY"))
    }

    @Test
    fun t06_gateNamesRemain22AndNoSyntheticFullPassInProduction() {
        val gateSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphReadyBundle.kt")
        assertEquals(22, Regex("\"G\\d\\d_[A-Z0-9_]+\"").findAll(gateSrc).count())
        assertTrue("G22 must remain authoritative", gateSrc.contains("\"G22_GLYPH_STROKE_MESH_READY\""))
        // Production renderer must evaluate real gates, not gateNames.associateWith { true }.
        val rendererSrc = src("app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt")
        assertFalse("production must not synthesize all-true gates", rendererSrc.contains("gateNames.associateWith { true }"))
        assertTrue("production must call the gate evaluator", rendererSrc.contains("OrbGlyphReadyBundleGate.evaluate(gates)"))
    }
}
