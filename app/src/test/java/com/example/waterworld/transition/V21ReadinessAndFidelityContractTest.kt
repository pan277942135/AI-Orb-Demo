package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/**
 * V2.1 section 5.4 (TRANSITION_READY 16-condition contract) and sections 3–4 (frozen six-frame
 * visual fidelity contract), evaluated on the real frozen assets.
 *
 * Runtime GLES frames and the 5s SLO remain DEVICE_RUNTIME_PENDING; these tests lock the
 * data/preclick contracts only.
 */
@RunWith(RobolectricTestRunner::class)
class V21ReadinessAndFidelityContractTest {

    // ---------- section 5.4: TRANSITION_READY ----------

    @Test
    fun readyContract_hasExactly16NamedConditions() {
        assertEquals(16, TransitionReadyContract.CONDITION_NAMES.size)
        assertEquals(16, TransitionReadyContract.CONDITION_NAMES.toSet().size)
        assertTrue(TransitionReadyContract.CONDITION_NAMES.contains("APP_PREWARM_READY"))
        assertTrue(TransitionReadyContract.CONDITION_NAMES.contains("NO_PENDING_HEAVY_UPLOAD"))
    }

    private fun allTrueFacts() = TransitionReadyFacts(
        prewarmStateReady = true,
        prewarmIdentityMatch = true,
        glContextGenerationMatch = true,
        sceneGenerationMatch = true,
        resourceFingerprintMatch = true,
        sceneAssetsMatch = true,
        requiredProgramsLive = true,
        liveWaterMaskComplete = true,
        gpuResourcesReady = true,
        noPendingHeavyUpload = true,
    )

    @Test
    fun readyContract_allSatisfiedWhenEveryFactTrue() {
        val result = TransitionReadyContract.evaluate(allTrueFacts())
        assertTrue(result.preclickReady)
        assertEquals(0, result.violatedPreclickConditions.size)
        // 6 conditions are attempt-bound and must be explicitly deferred, never auto-passed.
        assertEquals(6, result.deferredCount)
        assertTrue(result.conditions.all {
            it.scope == ReadyScope.PRECLICK || it.status == ReadyStatus.DEFERRED_TO_ATTEMPT
        })
        // Attempt-bound conditions must carry the real gate that enforces them.
        assertTrue(result.conditions.filter { it.scope == ReadyScope.ATTEMPT_BOUND }
            .all { it.enforcedBy != null && it.status == ReadyStatus.DEFERRED_TO_ATTEMPT })
    }

    @Test
    fun readyContract_anyViolatedPreclickFactBlocksButton() {
        val base = allTrueFacts()
        val violated = listOf(
            base.copy(prewarmStateReady = false),
            base.copy(requiredProgramsLive = false),
            base.copy(liveWaterMaskComplete = false),
            base.copy(gpuResourcesReady = false),
            base.copy(resourceFingerprintMatch = false),
            base.copy(noPendingHeavyUpload = false),
        )
        violated.forEach { facts ->
            val result = TransitionReadyContract.evaluate(facts)
            assertFalse("a violated preclick fact must block READY", result.preclickReady)
            assertTrue(result.violatedPreclickConditions.isNotEmpty())
        }
    }

    @Test
    fun readyContract_staleProgramAfterContextChangeBlocksButton() {
        // GL context generation changed but the 5 programs were not re-admitted -> must not be READY.
        val facts = allTrueFacts().copy(requiredProgramsLive = false, glContextGenerationMatch = false)
        val result = TransitionReadyContract.evaluate(facts)
        assertFalse(result.preclickReady)
        assertTrue(result.violatedPreclickConditions.contains("REQUIRED_PROGRAMS_READY"))
        assertTrue(result.violatedPreclickConditions.contains("GL_CONTEXT_GENERATION_MATCH"))
    }

    @Test
    fun production_buttonUsesContractNotHistoricalReceipt() {
        val src = File(resolveRoot(), "app/src/main/java/com/example/waterworld/transition/OrbGlyphTransitionRenderer.kt").readText()
        assertTrue("isPrewarmReadyForClick must delegate to the contract",
            src.contains(")?.preclickReady == true"))
        assertTrue("contract must be exported into prewarm evidence",
            src.contains("\"transitionReadyContract\""))
    }

    // ---------- sections 3–4: frozen six-frame fidelity ----------

    private fun loadResources() = OrbGlyphVisualExecutionResources.load(RuntimeEnvironment.getApplication().assets)

    @Test
    fun fidelityContract_passesOnRealFrozenAssets() {
        val result = V21VisualFidelityContract.evaluate(loadResources())
        assertTrue("fidelity failed: ${result.failed}", result.passed)
        assertEquals(result.checks.size, 8)
        assertTrue(result.toJson().getBoolean("passed"))
    }

    @Test
    fun fidelityContract_fourFishKeepSilhouetteThroughKf03() {
        val r = loadResources()
        listOf("WW_FISH_01", "WW_FISH_02", "WW_FISH_03", "WW_FISH_04").forEach { id ->
            val b = r.objectBehaviorById.getValue(id)
            assertEquals(id, V21VisualFidelityContract.FOUR_FISH_SILHOUETTE_DIRECTION, b.dissolveFrontDirection)
            // KF02: fully intact; KF03: silhouette still readable (>0.80).
            assertEquals(id, 1.0f, b.shapeRetentionCurve.sample(b.localTimeAt(320f)), 0.001f)
            assertTrue(id, b.shapeRetentionCurve.sample(b.localTimeAt(960f)) > 0.80f)
        }
    }

    @Test
    fun fidelityContract_frozenTimelineIs3200ms() {
        val r = loadResources()
        assertTrue(r.keyframeMs.contentEquals(V21VisualFidelityContract.FROZEN_KEYFRAME_MS))
        assertEquals(3200L, r.keyframeMs.last())
    }

    @Test
    fun fidelityContract_goldFlow03IsStandaloneAccent() {
        val r = loadResources()
        assertEquals(1, r.unboundAccentPaths.size)
        assertEquals("GOLD_FLOW_03", r.unboundAccentPaths.first().streamId)
    }

    @Test
    fun production_loadEnforcesFidelityGate() {
        val src = File(resolveRoot(), "app/src/main/java/com/example/waterworld/transition/OrbGlyphVisualExecutionResources.kt").readText()
        assertTrue("load() must enforce the fidelity contract",
            src.contains("V21VisualFidelityContract.evaluate(resources)"))
        assertTrue("load() must fail closed on fidelity breach",
            src.contains("V21_VISUAL_FIDELITY_CONTRACT_FAILED"))
    }

    private fun resolveRoot(): File {
        val candidates = listOf(File("."), File(".."), File("/app/applet"))
        return candidates.firstOrNull {
            File(it, "app/src/main/java/com/example/waterworld/transition/TransitionReadyContract.kt").isFile
        } ?: error("Unable to locate workspace root")
    }
}
