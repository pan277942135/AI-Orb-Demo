package com.example.waterworld.transition

import com.example.orb.gl.ShaderProgramReadinessReceipt
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Named, immutable READY gates shared by the production renderer and its negative tests. */
internal object OrbGlyphReadyBundleGate {
    val gateNames: List<String> = listOf(
        "G01_ATTEMPT_IDENTITY", "G02_PREWARM_IDENTITY", "G03_SCENE_GENERATION",
        "G04_GL_CONTEXT_GENERATION", "G05_SNAPSHOT_FINGERPRINT", "G06_DRAW_BINDINGS_56",
        "G07_GPU_CAPTURES_82", "G08_DISSOLVE_OBJECTS_46", "G09_LOSSLESS_ATLAS_46",
        "G10_RESIDENT_SEGMENTS_13", "G11_VOLUME_SLICES_32", "G12_GLYPH_CPU_READY",
        "G13_PARTICLE_CPU_32768", "G14_SOURCE_LINEAGE_VALID", "G15_ENERGY_STREAMS_38",
        "G16_ATLAS_GPU_READY", "G17_PARTICLE_GPU_READY", "G18_STREAM_GPU_READY",
        "G19_GLYPH_GPU_READY", "G20_ENVIRONMENT_PROGRAMS_DEADLINE_AND_LIVE_ATTEMPT",
        "G21_REQUIRED_SHADER_PROGRAMS_ADMITTED", "G22_GLYPH_STROKE_MESH_READY",
    )

    data class Result(val passed: Boolean, val failedGates: List<String>)

    fun evaluate(gates: Map<String, Boolean>): Result {
        require(gates.keys == gateNames.toSet()) { "READY_GATE_SET_MISMATCH" }
        val failed = gateNames.filterNot { gates.getValue(it) }
        return Result(failed.isEmpty(), failed)
    }
}

internal data class TransitionGpuResourceReceipt(
    val atlasTextureIds: List<Int>,
    val dissolveProgramId: Int,
    val particleVaoId: Int,
    val particleBufferId: Int,
    val particleProgramId: Int,
    val streamVaoId: Int,
    val streamBufferId: Int,
    val streamProgramId: Int,
    val glyphTextureId: Int,
    val glyphProgramId: Int,
    val renderGraphProgramIds: List<Int>,
    val environmentFramebufferId: Int,
    val environmentTextureId: Int,
) {
    val isValid: Boolean get() = atlasTextureIds.isNotEmpty() && atlasTextureIds.all { it > 0 } &&
        listOf(dissolveProgramId, particleVaoId, particleBufferId, particleProgramId,
            streamVaoId, streamBufferId, streamProgramId, glyphTextureId, glyphProgramId,
            environmentFramebufferId, environmentTextureId).all { it > 0 } &&
        renderGraphProgramIds.size == 12 && renderGraphProgramIds.all { it > 0 }
}

internal data class TransitionGlyphReadyReceipt(
    val width: Int,
    val height: Int,
    val coverageStatus: String,
    val fontSha256ByName: Map<String, String>,
    val glyphMaskIdentitySha256: String,
) {
    val isValid: Boolean get() = width > 0 && height > 0 && coverageStatus == "FULL" &&
        fontSha256ByName.isNotEmpty() && fontSha256ByName.values.all { it.matches(Regex("[0-9a-f]{64}")) } &&
        glyphMaskIdentitySha256.matches(Regex("[0-9a-f]{64}"))
}

/** Explicit identity of the selected, fully prepared attempt inputs held by ATTEMPT_READY. */
internal data class TransitionReadyAttemptIdentity(
    val transitionId: String,
    val attemptGeneration: Long,
    val speciesKey: String,
    val seed: Long,
    val glyphMaskIdentitySha256: String,
) {
    fun matches(request: OrbGlyphTransitionRenderer.TransitionRequest): Boolean = matches(
        transitionId = request.transitionId,
        attemptGeneration = request.attemptGeneration,
        speciesKey = request.species.speciesKey,
        seed = request.seed,
        glyphMaskIdentitySha256 = request.glyphMaskIdentitySha256,
    )

    fun matches(
        transitionId: String,
        attemptGeneration: Long,
        speciesKey: String,
        seed: Long,
        glyphMaskIdentitySha256: String,
    ): Boolean = this.transitionId.isNotBlank() &&
        this.transitionId == transitionId &&
        this.attemptGeneration > 0L && this.attemptGeneration == attemptGeneration &&
        this.speciesKey.isNotBlank() && this.speciesKey == speciesKey &&
        this.seed == seed &&
        this.glyphMaskIdentitySha256.matches(Regex("[0-9a-f]{64}")) &&
        this.glyphMaskIdentitySha256 == glyphMaskIdentitySha256
}

/** CPU-only ReadyBundle payload contract. GPU receipts remain outside this check and need a real GL context. */
internal object TransitionReadyBundleCpuContract {
    fun isValid(
        sources: TransitionSourceCaptureBundle,
        glyph: TransitionGlyphReadyReceipt,
        particleData: TransitionParticleBufferData,
        lineageReceipt: TransitionParticleLineageValidator.Receipt,
        visualResources: OrbGlyphVisualExecutionResources?,
    ): Boolean {
        val resources = visualResources ?: return false
        val objectIds = resources.objectBehaviorById.keys
        val expectedMaterialFields = setOf(
            "crucian_glyph_fill_mask", "crucian_glyph_sdf", "crucian_glyph_height_field",
            "crucian_glyph_normal_map", "crucian_glyph_bevel_field", "crucian_directional_highlight_mask",
            "crucian_gold_edge_profile", "crucian_volume_glow_profile",
        )
        return resources.resourceVersion == OrbGlyphVisualExecutionResources.EXPECTED_VERSION &&
            resources.bindingsByGroupId.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT &&
            resources.pathsById.size == OrbGlyphVisualExecutionResources.EXPECTED_PATH_COUNT &&
            resources.requireForCrucian().size == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT &&
            resources.materialFields.keys == expectedMaterialFields && resources.materialPreset.parametersAreBounded() &&
            resources.manifestSha256.matches(Regex("[0-9a-f]{64}")) &&
            objectIds.size == 46 &&
            sources.drawBindingCount == 56 && sources.sourceMaskCount == 82 &&
            sources.groups.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT &&
            sources.groups.map { it.spec.particleGroupId }.toSet() == resources.bindingsByGroupId.keys &&
            sources.dissolveObjectIds.size == 46 && sources.dissolveObjectIds.distinct().size == 46 &&
            sources.dissolveObjectIds.toSet() == objectIds &&
            sources.objectMaskAtlas.layersByObjectId.keys == objectIds &&
            sources.objectMaskAtlas.roundTripDifferencePixelCount == 0L &&
            sources.residentUnions.size == 5 && sources.residentUnions.sumOf { it.segmentIds.size } == 13 &&
            sources.coreVolumeSliceCount == 32 && glyph.isValid &&
            particleData.particleCount == TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET &&
            particleData.particleLineage.size == particleData.particleCount &&
            particleData.particleCountByGroup.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT &&
            particleData.objectDissolves.size == 46 && particleData.streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT &&
            lineageReceipt.contractVersion == resources.resourceVersion &&
            !lineageReceipt.attemptId.isNullOrBlank() &&
            lineageReceipt.sourceResourceId == "object_dissolve_behavior" &&
            lineageReceipt.sourceResourceSha256 == resources.productionHashesById["object_dissolve_behavior"] &&
            lineageReceipt.resourceManifestSha256 == resources.manifestSha256 &&
            lineageReceipt.particleCount == particleData.particleCount &&
            lineageReceipt.sourceObjectCount == 46 && lineageReceipt.sourceGroupCount == TransitionSourceRegistry.PARTICLE_GROUP_COUNT &&
            lineageReceipt.sourceMaskCount == particleData.particleLineage.map { it.sourceMaskId }.distinct().size &&
            lineageReceipt.residentSegmentCount == 13 && lineageReceipt.volumeSliceCount == 32 &&
            lineageReceipt.energyStreamCount == TransitionSourceRegistry.PARTICLE_GROUP_COUNT &&
            lineageReceipt.validationSha256.matches(Regex("[0-9a-f]{64}"))
    }
}

/** Immutable, attempt-scoped receipt for every resource required before T0 may be frozen. */
internal data class TransitionReadyBundle(
    val attemptIdentity: TransitionReadyAttemptIdentity,
    val prewarmIdentity: TransitionPrewarmIdentity,
    val sceneSnapshot: TransitionSceneSnapshot,
    val sources: TransitionSourceCaptureBundle,
    val glyph: TransitionGlyphReadyReceipt,
    val particleData: TransitionParticleBufferData,
    val lineageReceipt: TransitionParticleLineageValidator.Receipt,
    val gpuResources: TransitionGpuResourceReceipt,
    val shaderReadinessReceipts: List<ShaderProgramReadinessReceipt>,
    val passedGateNames: List<String>,
    val createdAtNs: Long,
) {
    val identitySha256: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(
            listOf(
                attemptIdentity.transitionId, attemptIdentity.attemptGeneration,
                attemptIdentity.speciesKey, attemptIdentity.seed, attemptIdentity.glyphMaskIdentitySha256,
                glyph.glyphMaskIdentitySha256, prewarmIdentity.prewarmId,
                sceneSnapshot.sceneGeneration, sceneSnapshot.glContextGeneration,
                sceneSnapshot.snapshotFingerprint, sources.assetFingerprintSha256,
                lineageReceipt.validationSha256, gpuResources.hashCode(), passedGateNames.joinToString(","), createdAtNs,
                shaderReadinessReceipts.sortedBy { it.programLabel }.joinToString("|") {
                    "${it.programLabel}:${it.vertexSourceSha256}:${it.fragmentSourceSha256}:${it.glContextGeneration}"
                },
            ).joinToString("|").toByteArray(Charsets.UTF_8),
        ).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun isValidFor(
        request: OrbGlyphTransitionRenderer.TransitionRequest,
        currentSceneGeneration: Long,
        currentGlContextGeneration: Long,
    ): Boolean = attemptIdentity.matches(request) &&
        glyph.glyphMaskIdentitySha256 == request.glyphMaskIdentitySha256 &&
        prewarmIdentity.prewarmId == request.prewarmId &&
        sceneSnapshot.sceneGeneration == currentSceneGeneration &&
        sceneSnapshot.glContextGeneration == currentGlContextGeneration &&
        sceneSnapshot.snapshotFingerprint == request.preparationSceneSnapshot?.snapshotFingerprint &&
        sources.assetFingerprintSha256 == request.assetFingerprintSha256 &&
        passedGateNames == OrbGlyphReadyBundleGate.gateNames &&
        lineageReceipt.attemptId == attemptIdentity.transitionId &&
        TransitionReadyBundleCpuContract.isValid(sources, glyph, particleData, lineageReceipt, request.visualExecutionResources) &&
        shaderReadinessReceipts.size == OrbGlyphShaderIdentity.COUNT &&
        shaderReadinessReceipts.map { it.programLabel }.toSet() == OrbGlyphShaderIdentity.ALL_LABELS.toSet() &&
        shaderReadinessReceipts.all { it.isReady && it.glContextGeneration == currentGlContextGeneration } &&
        gpuResources.isValid

    /** Compact resource evidence suitable for a single cold-start log event. */
    fun p01ResourceSummary(): JSONObject {
        val shaderLabels = JSONArray().also { rows ->
            shaderReadinessReceipts.sortedBy { it.programLabel }.forEach { receipt ->
                rows.put(
                    JSONObject()
                        .put("programLabel", receipt.programLabel)
                        .put("ready", receipt.isReady)
                        .put("glContextGeneration", receipt.glContextGeneration),
                )
            }
        }
        return JSONObject()
            .put("schema", "orb-glyph-p01-ready-resource-summary/1.0")
            .put("attempt", JSONObject()
                .put("transitionId", attemptIdentity.transitionId)
                .put("attemptGeneration", attemptIdentity.attemptGeneration)
                .put("speciesKey", attemptIdentity.speciesKey)
                .put("seed", attemptIdentity.seed)
                .put("glyphMaskIdentitySha256", attemptIdentity.glyphMaskIdentitySha256))
            .put("source", JSONObject()
                .put("maskCaptureCount", sources.sourceMaskCount)
                .put("drawBindingCount", sources.drawBindingCount)
                .put("particleGroupCount", sources.groups.size)
                .put("dissolveObjectCount", sources.dissolveObjectIds.size)
                .put("residentSegmentCount", sources.residentUnions.sumOf { it.segmentIds.size })
                .put("coreVolumeSliceCount", sources.coreVolumeSliceCount)
                .put("objectAtlasPageCount", sources.objectMaskAtlas.pages.size)
                .put("objectAtlasRoundTripDifferencePixels", sources.objectMaskAtlas.roundTripDifferencePixelCount))
            .put("glyph", JSONObject()
                .put("width", glyph.width)
                .put("height", glyph.height)
                .put("coverageStatus", glyph.coverageStatus)
                .put("fontCount", glyph.fontSha256ByName.size)
                .put("fontSha256ByName", JSONObject(glyph.fontSha256ByName)))
            .put("particles", JSONObject()
                .put("particleCount", particleData.particleCount)
                .put("particleGroupCount", particleData.particleCountByGroup.size)
                .put("energyStreamCount", particleData.streams.size)
                .put("objectDissolveCount", particleData.objectDissolves.size))
            .put("lineage", JSONObject()
                .put("contractVersion", lineageReceipt.contractVersion)
                .put("sourceResourceId", lineageReceipt.sourceResourceId)
                .put("sourceResourceSha256", lineageReceipt.sourceResourceSha256)
                .put("resourceManifestSha256", lineageReceipt.resourceManifestSha256)
                .put("validationSha256", lineageReceipt.validationSha256))
            .put("gpu", JSONObject()
                .put("receiptValid", gpuResources.isValid)
                .put("atlasTextureCount", gpuResources.atlasTextureIds.size)
                .put("dissolveProgramLive", gpuResources.dissolveProgramId > 0)
                .put("particleVaoAndBufferLive", gpuResources.particleVaoId > 0 && gpuResources.particleBufferId > 0)
                .put("particleProgramLive", gpuResources.particleProgramId > 0)
                .put("streamVaoAndBufferLive", gpuResources.streamVaoId > 0 && gpuResources.streamBufferId > 0)
                .put("streamProgramLive", gpuResources.streamProgramId > 0)
                .put("glyphTextureAndProgramLive", gpuResources.glyphTextureId > 0 && gpuResources.glyphProgramId > 0)
                .put("renderGraphProgramCount", gpuResources.renderGraphProgramIds.count { it > 0 })
                .put("environmentFramebufferAndTextureLive", gpuResources.environmentFramebufferId > 0 && gpuResources.environmentTextureId > 0))
            .put("shaders", JSONObject()
                .put("requiredCount", shaderReadinessReceipts.size)
                .put("readyCount", shaderReadinessReceipts.count { it.isReady })
                .put("programs", shaderLabels))
    }
}

/** Attempt lease rejects late CPU/readback results after retrigger, cancellation, or context loss. */
internal class TransitionAttemptOwner {
    data class Lease(val transitionId: String, val generation: Long, val sceneGeneration: Long, val glContextGeneration: Long)

    private var generation = 0L
    private var active: Lease? = null

    @Synchronized
    fun begin(transitionId: String, sceneGeneration: Long, glContextGeneration: Long): Lease {
        require(transitionId.isNotBlank() && sceneGeneration >= 0L && glContextGeneration >= 0L)
        generation += 1L
        return Lease(transitionId, generation, sceneGeneration, glContextGeneration).also { active = it }
    }

    @Synchronized
    fun isCurrent(lease: Lease, sceneGeneration: Long, glContextGeneration: Long): Boolean =
        active == lease && lease.sceneGeneration == sceneGeneration && lease.glContextGeneration == glContextGeneration

    @Synchronized
    fun cancel(transitionId: String) {
        if (active?.transitionId == transitionId) {
            generation += 1L
            active = null
        }
    }

    @Synchronized
    fun loseContext() {
        generation += 1L
        active = null
    }
}
