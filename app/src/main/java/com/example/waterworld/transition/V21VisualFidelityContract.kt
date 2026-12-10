package com.example.waterworld.transition

import org.json.JSONArray
import org.json.JSONObject

/**
 * V2.1 task sections 3–4: an executable, pure-JVM contract for the frozen six-frame visual
 * semantics. It evaluates [OrbGlyphVisualExecutionResources] — the exact object the production
 * renderers consume — so it locks the data-level preconditions for high fidelity without touching
 * the frozen master image, visual constants, or acceptance thresholds.
 *
 * IMPORTANT scope honesty: this contract verifies that production consumes the *correct frozen
 * data* (timeline, four-fish silhouette-through-KF03, authored non-uniform energy paths, 43 stroke
 * order, 8 crystal material fields). It does NOT claim pixel-level fidelity — that requires a real
 * GLES frame and remains DEVICE_RUNTIME_PENDING / RT01–RT08.
 */
internal object V21VisualFidelityContract {

    data class Check(val name: String, val passed: Boolean, val detail: String = "")
    data class Result(val checks: List<Check>) {
        val passed: Boolean get() = checks.all { it.passed }
        val failed: List<String> get() = checks.filterNot { it.passed }.map { it.name }

        fun toJson(): JSONObject = JSONObject()
            .put("schema", "orb-glyph-v21-visual-fidelity-contract/1.0")
            .put("passed", passed)
            .put("checkCount", checks.size)
            .put("failedChecks", JSONArray(failed))
            .put("checks", JSONArray().also { arr ->
                checks.forEach { c ->
                    arr.put(JSONObject().put("name", c.name).put("passed", c.passed).put("detail", c.detail))
                }
            })
    }

    /** Frozen six-frame timestamps from the master storyboard (task section 3). */
    val FROZEN_KEYFRAME_MS: LongArray = longArrayOf(0L, 320L, 960L, 1760L, 2560L, 3200L)
    const val FROZEN_DURATION_MS = 3200L
    const val FOUR_FISH_SILHOUETTE_DIRECTION = "TAIL_TO_HEAD_WAVE_KEEP_SILHOUETTE_THROUGH_KF03"

    /** KF02 (320ms) must keep the fish fully intact; KF03 (960ms) must keep the silhouette readable. */
    private const val KF03_SILHOUETTE_FLOOR = 0.80f

    fun evaluate(r: OrbGlyphVisualExecutionResources): Result {
        val checks = ArrayList<Check>(16)

        // 1. Six-frame timeline and total duration (task 3.1 / 7.5).
        val kfOk = r.keyframeMs.contentEquals(FROZEN_KEYFRAME_MS) &&
            r.keyframeMs.last() == FROZEN_DURATION_MS
        checks += Check(
            "SIX_FRAME_TIMELINE_3200MS", kfOk,
            "keyframeMs=${r.keyframeMs.toList()}",
        )

        // 2. Production contract counts (task 8.4).
        checks += Check(
            "PRODUCTION_COUNTS_46_38_15_43",
            r.objectBehaviorById.size == OrbGlyphVisualExecutionResources.EXPECTED_OBJECT_COUNT &&
                r.bindingsByGroupId.size == OrbGlyphVisualExecutionResources.EXPECTED_SOURCE_GROUP_COUNT &&
                r.pathsById.size == OrbGlyphVisualExecutionResources.EXPECTED_PATH_COUNT &&
                r.crucianGlyphStrokes.size == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT,
            "objects=${r.objectBehaviorById.size} groups=${r.bindingsByGroupId.size} " +
                "paths=${r.pathsById.size} strokes=${r.crucianGlyphStrokes.size}",
        )

        // 3. Four fish keep a complete silhouette through KF02/KF03 (task 3.3 / 3.4 / 4.2).
        //    This is the data-level anti-"fish dissolve into four dots" guard.
        val fish = listOf("WW_FISH_01", "WW_FISH_02", "WW_FISH_03", "WW_FISH_04")
        val fishChecks = fish.map { id ->
            val b = r.objectBehaviorById[id]
            val ok = b != null &&
                b.dissolveFrontDirection == FOUR_FISH_SILHOUETTE_DIRECTION &&
                b.shapeRetentionCurve.sample(b.localTimeAt(320f)) >= 0.999f &&
                b.shapeRetentionCurve.sample(b.localTimeAt(960f)) >= KF03_SILHOUETTE_FLOOR
            Check(
                "FISH_SILHOUETTE_THROUGH_KF03_$id", ok,
                b?.let {
                    "dir=${it.dissolveFrontDirection} kf02=${it.shapeRetentionCurve.sample(it.localTimeAt(320f))}" +
                        " kf03=${"%.3f".format(it.shapeRetentionCurve.sample(it.localTimeAt(960f)))}"
                } ?: "MISSING",
            )
        }
        checks += Check(
            "FOUR_FISH_KEEP_SILHOUETTE_KF02_KF03",
            fishChecks.all { it.passed },
            fishChecks.joinToString("; ") { "${it.name}=${it.passed}" },
        )

        // 4. Energy paths are authored curves with non-uniform width and depth layers (task 4.3).
        //    Non-uniform width is the data signal that distinguishes organic flow from a uniform ring.
        val paths = r.pathsById.values
        val pathsAuthored = paths.isNotEmpty() && paths.all { p ->
            p.sampleCount >= 2 && p.widthProfilePx.size == p.sampleCount &&
                p.opacityProfile.size == p.sampleCount && p.depthOrder >= 0 &&
                p.phaseVisibility.size == FROZEN_KEYFRAME_MS.size
        }
        val nonUniformWidth = paths.all { p ->
            val w = p.widthProfilePx
            if (w.size < 2) false else (w.maxOrNull()!! - w.minOrNull()!!) > 0f
        }
        checks += Check("ENERGY_PATHS_AUTHORED_CURVES", pathsAuthored, "paths=${paths.size}")
        checks += Check(
            "ENERGY_PATHS_NON_UNIFORM_WIDTH", nonUniformWidth,
            "rejects uniform-width mechanical ring at data level",
        )

        // 5. G18 semantics: 38 source-bound + 1 standalone accent (GOLD_FLOW_03) = 39 instances.
        val accent = r.unboundAccentPaths
        checks += Check(
            "ENERGY_38_BOUND_PLUS_GOLD_FLOW_03_ACCENT",
            accent.size == OrbGlyphEnergyIdentity.ACCENT_PATHS &&
                accent.any { it.streamId == OrbGlyphEnergyIdentity.ACCENT_PATH_ID },
            "accent=${accent.map { it.streamId }}",
        )

        // 6. 43 crucian strokes have a unique, monotonic authored formation order (task 3.5 / 4.5).
        val orders = r.crucianGlyphStrokes.map { it.formationOrder }
        val strokesOrdered = orders.size == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT &&
            orders.toSet().size == orders.size &&
            orders.sorted() == (1..OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT).toList() &&
            r.crucianStrokeFormationEndMs > r.crucianStrokeFormationStartMs
        checks += Check(
            "CRUCIAN_43_STROKE_AUTHORED_ORDER", strokesOrdered,
            "orders=${orders.minOrNull()}..${orders.maxOrNull()} unique=${orders.toSet().size}",
        )

        // 7. Eight crystal material fields for layered refraction/gold edge (task 3.6 / 4.6).
        val materialOk = r.materialFields.size == 8 &&
            r.materialFields.values.all { it.width > 0 && it.height > 0 && it.pixels.isNotEmpty() } &&
            r.materialPreset.parametersAreBounded()
        checks += Check(
            "CRYSTAL_8_MATERIAL_FIELDS_BOUNDED", materialOk,
            "materialFields=${r.materialFields.keys}",
        )

        return Result(checks)
    }
}
