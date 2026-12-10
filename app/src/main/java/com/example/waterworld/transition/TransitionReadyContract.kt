package com.example.waterworld.transition

import org.json.JSONArray
import org.json.JSONObject

/**
 * V2.1 task section 5.4: TRANSITION_READY must be a real 16-condition contract, not a historical
 * receipt. This evaluator is deliberately pure-JVM so every condition is auditable and testable
 * without a GL context.
 *
 * The 16 conditions are partitioned by *when they can actually be known* — this is the concrete
 * expression of task section 5.3's three resource identities:
 *
 *  - [ReadyScope.PRECLICK]        : public prewarm resources (PublicPrewarmBundle). These must be
 *                                   SATISFIED before the trigger button enables.
 *  - [ReadyScope.ATTEMPT_BOUND]   : species/attempt resources (SpeciesPreparedBundle + AttemptLease).
 *                                   They cannot be known before a click selects a species, so they
 *                                   are DEFERRED_TO_ATTEMPT here and are enforced by the real
 *                                   G01–G22 ReadyBundle gate before T0 is frozen. They are NEVER
 *                                   reported as satisfied at preclick time.
 *
 * A condition that is DEFERRED_TO_ATTEMPT is not a pass and does not block button enable; the
 * attempt gate is the single authority for it. This avoids both failure modes the task forbids:
 * claiming a preclick PASS on resources that do not exist yet, and blocking the button on facts
 * that can only be determined after the click.
 */
internal enum class ReadyScope { PRECLICK, ATTEMPT_BOUND }
internal enum class ReadyStatus { SATISFIED, VIOLATED, DEFERRED_TO_ATTEMPT }

/** Typed facts gathered from the production renderer's current state. All are measured, never estimated. */
internal data class TransitionReadyFacts(
    val prewarmStateReady: Boolean,
    /** request/identity/uploaded prewarmId all equal the expected id AND identity == uploaded. */
    val prewarmIdentityMatch: Boolean,
    val glContextGenerationMatch: Boolean,
    val sceneGenerationMatch: Boolean,
    /** snapshotFingerprint + assetFingerprintSha256 match across identity and request scene. */
    val resourceFingerprintMatch: Boolean,
    /** identity.matches(request.sceneSnapshot, assetFingerprintSha256). */
    val sceneAssetsMatch: Boolean,
    /** All 5 A18 animation programs are live in the current GL context. */
    val requiredProgramsLive: Boolean,
    /** 82/82 real source masks captured. */
    val liveWaterMaskComplete: Boolean,
    /** Atlas + curve LUT uploaded and valid. */
    val gpuResourcesReady: Boolean,
    /** Prewarm committed its GPU upload (prewarmReadyNs >= prewarmAtlasGpuReadyNs > 0). */
    val noPendingHeavyUpload: Boolean,
)

internal object TransitionReadyContract {

    data class Condition(
        val name: String,
        val scope: ReadyScope,
        val status: ReadyStatus,
        /** For ATTEMPT_BOUND conditions, the real gate that enforces it before T0. */
        val enforcedBy: String? = null,
    )

    data class Result(
        val conditions: List<Condition>,
        /** True only when every PRECLICK condition is SATISFIED. ATTEMPT_BOUND never counts. */
        val preclickReady: Boolean,
    ) {
        val violatedPreclickConditions: List<String> =
            conditions.filter { it.scope == ReadyScope.PRECLICK && it.status == ReadyStatus.VIOLATED }
                .map { it.name }
        val deferredCount: Int = conditions.count { it.status == ReadyStatus.DEFERRED_TO_ATTEMPT }

        fun toJson(): JSONObject = JSONObject()
            .put("schema", "orb-glyph-transition-ready-contract/1.0")
            .put("preclickReady", preclickReady)
            .put("conditionCount", conditions.size)
            .put("deferredToAttemptCount", deferredCount)
            .put("violatedPreclickConditions", JSONArray(violatedPreclickConditions))
            .put(
                "conditions",
                JSONArray().also { arr ->
                    conditions.forEach { c ->
                        arr.put(
                            JSONObject()
                                .put("name", c.name)
                                .put("scope", c.scope.name)
                                .put("status", c.status.name)
                                .put("enforcedBy", c.enforcedBy ?: JSONObject.NULL),
                        )
                    }
                },
            )
    }

    /** The 16 authoritative condition names from task section 5.4, in contract order. */
    val CONDITION_NAMES: List<String> = listOf(
        "APP_PREWARM_READY",
        "GL_CONTEXT_VALID",
        "REQUIRED_PROGRAMS_READY",
        "SCENE_ASSETS_READY",
        "LIVE_WATER_MASK_READY",
        "SPECIES_RESULT_VALID",
        "FISH_CONTOUR_MASK_READY",
        "GLYPH_GEOMETRY_READY",
        "PARTICLE_SOURCE_TARGET_READY",
        "ENERGY_PATHS_READY",
        "GPU_RESOURCES_READY",
        "PREPARED_BUNDLE_VALID",
        "SCENE_GENERATION_MATCH",
        "GL_CONTEXT_GENERATION_MATCH",
        "RESOURCE_FINGERPRINT_MATCH",
        "NO_PENDING_HEAVY_UPLOAD",
    )

    fun evaluate(f: TransitionReadyFacts): Result {
        val attempt = { name: String, gate: String ->
            Condition(name, ReadyScope.ATTEMPT_BOUND, ReadyStatus.DEFERRED_TO_ATTEMPT, gate)
        }
        val pre = { name: String, ok: Boolean ->
            Condition(name, ReadyScope.PRECLICK, if (ok) ReadyStatus.SATISFIED else ReadyStatus.VIOLATED)
        }
        val conditions = listOf(
            pre("APP_PREWARM_READY", f.prewarmStateReady && f.prewarmIdentityMatch),
            pre("GL_CONTEXT_VALID", f.glContextGenerationMatch),
            pre("REQUIRED_PROGRAMS_READY", f.requiredProgramsLive),
            pre("SCENE_ASSETS_READY", f.sceneAssetsMatch),
            pre("LIVE_WATER_MASK_READY", f.liveWaterMaskComplete),
            attempt("SPECIES_RESULT_VALID", "G01_ATTEMPT_IDENTITY"),
            attempt("FISH_CONTOUR_MASK_READY", "G07_GPU_CAPTURES_82/G08_DISSOLVE_OBJECTS_46"),
            attempt("GLYPH_GEOMETRY_READY", "G12_GLYPH_CPU_READY/G19_GLYPH_GPU_READY/G22_GLYPH_STROKE_MESH_READY"),
            attempt("PARTICLE_SOURCE_TARGET_READY", "G13_PARTICLE_CPU_32768/G14_SOURCE_LINEAGE_VALID"),
            attempt("ENERGY_PATHS_READY", "G15_ENERGY_STREAMS_38/G18_STREAM_GPU_READY"),
            pre("GPU_RESOURCES_READY", f.gpuResourcesReady),
            attempt("PREPARED_BUNDLE_VALID", "READY_BUNDLE.isValidFor (G01–G22)"),
            pre("SCENE_GENERATION_MATCH", f.sceneGenerationMatch),
            pre("GL_CONTEXT_GENERATION_MATCH", f.glContextGenerationMatch),
            pre("RESOURCE_FINGERPRINT_MATCH", f.resourceFingerprintMatch),
            pre("NO_PENDING_HEAVY_UPLOAD", f.noPendingHeavyUpload),
        )
        check(conditions.map { it.name } == CONDITION_NAMES) { "TRANSITION_READY_CONDITION_SET_MISMATCH" }
        val preclickReady = conditions.all { it.scope == ReadyScope.ATTEMPT_BOUND || it.status == ReadyStatus.SATISFIED }
        return Result(conditions, preclickReady)
    }
}
