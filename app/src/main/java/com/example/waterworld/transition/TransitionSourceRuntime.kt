package com.example.waterworld.transition

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.example.waterworld.TransitionMaskBindingKey
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import com.example.waterworld.TransitionMaskCapture
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import com.example.waterworld.WaterWorldRenderGraph
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

internal data class TransitionResidentUnion(
    val residentId: String,
    val segmentIds: List<String>,
    val outputPath: String,
    val sha256: String,
    val pixelDifferenceCount: Long,
    val nonzeroPixelCount: Long,
    val bounds: TransitionMaskBounds,
)

internal data class TransitionSourceCaptureBundle(
    val groups: List<TransitionSourceGroup>,
    val masks: List<JSONObject>,
    val coreVolumeSlices: List<JSONObject>,
    val residentUnions: List<TransitionResidentUnion>,
    val drawBindingCount: Int,
    val environmentKeepIds: List<String>,
    val captureStartNs: Long,
    val captureEndNs: Long,
    val dissolveObjectIds: List<String> = emptyList(),
    val objectMaskAtlas: TransitionObjectMaskAtlas,
    val sourceContractSha256: String = "",
    val assetFingerprintSha256: String = "",
    val gpuReadbackMetrics: JSONObject? = null,
    val maxCapturePipelineOutstanding: Int = 0,
    val maskEvidenceWriter: TransitionMaskEvidenceWriter? = null,
    val sourceArtifactCopyDone: CountDownLatch? = null,
    val sourceArtifactCopyError: AtomicReference<Throwable?>? = null,
    val cacheHit: Boolean = false,
    val atlasBuildDurationNs: Long = 0L,
    val atlasBuildCompletedAtNs: Long = 0L,
) {
    /** The mask records already include the 32 spatial CoreVolume slices. */
    val sourceMaskCount: Int get() = masks.size
    val validSourceCount: Int get() = groups.count { it.sampleCount > 0 }
    val coreVolumeSliceCount: Int get() = coreVolumeSlices.size
}

/** Loads frozen per-group seeds but validates identities against the live WaterWorld bindings. */
internal object TransitionRuntimeContract {
    private val environmentIds = buildSet {
        add("background")
        (1..9).forEach { add("B%02d".format(it)) }
    }

    fun loadParticleGroups(json: String, bindings: List<TransitionMaskBindingKey>): List<TransitionSourceGroupSpec> {
        val groupsJson = JSONObject(json).getJSONArray("groups")
        val bindingIds = bindings.map { it.objectId }.toSet()
        require(bindings.size == 56 && bindingIds.size == 56) {
            "Expected 56 unique live DrawBindings, got count=${bindings.size} unique=${bindingIds.size}"
        }
        val specs = ArrayList<TransitionSourceGroupSpec>(groupsJson.length())
        for (index in 0 until groupsJson.length()) {
            val group = groupsJson.getJSONObject(index)
            val id = group.getString("particleGroupId")
            val sourceObjectId = group.getString("sourceObjectId")
            val category = when {
                id.startsWith("orb_core:") -> TransitionSourceCategory.ORB_CORE
                id.startsWith("four_fish:") -> TransitionSourceCategory.FISH
                id.startsWith("resident:") -> TransitionSourceCategory.RESIDENT
                else -> error("Unknown frozen particle group category: $id")
            }
            val objectIds = if (category == TransitionSourceCategory.RESIDENT) {
                bindingIds.filter { it.startsWith("${sourceObjectId}_") }.sorted()
            } else {
                listOf(sourceObjectId)
            }
            require(objectIds.isNotEmpty()) { "No live DrawBinding source for $id/$sourceObjectId" }
            require(objectIds.all(bindingIds::contains)) { "Frozen group $id references a missing live DrawBinding" }
            specs += TransitionSourceGroupSpec(
                particleGroupId = id,
                sourceObjectId = sourceObjectId,
                deterministicSeed = group.getLong("deterministicSeed"),
                category = category,
                sourceObjectIds = objectIds,
            )
        }
        audit(specs, bindings)
        return specs
    }

    fun audit(specs: List<TransitionSourceGroupSpec>, bindings: List<TransitionMaskBindingKey>) {
        require(specs.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT)
        require(specs.map { it.particleGroupId }.distinct().size == specs.size)
        val orb = specs.filter { it.category == TransitionSourceCategory.ORB_CORE }.flatMap { it.sourceObjectIds }
        val fish = specs.filter { it.category == TransitionSourceCategory.FISH }.flatMap { it.sourceObjectIds }
        val residents = specs.filter { it.category == TransitionSourceCategory.RESIDENT }.flatMap { it.sourceObjectIds }
        val environment = bindings.map { it.objectId }.filter(environmentIds::contains)
        require(orb.size == 29 && orb.distinct().size == 29) { "OrbCore registry count=${orb.size}" }
        require(fish.size == 4 && fish.distinct().size == 4) { "Fish registry count=${fish.size}" }
        require(residents.size == 13 && residents.distinct().size == 13) { "Resident segment registry count=${residents.size}" }
        require(environment.size == 10 && environment.toSet() == environmentIds) {
            "EnvironmentKeep must remain exactly $environmentIds, actual=$environment"
        }
        val allSourceIds = (orb + fish + residents + environment).toSet()
        require(allSourceIds.size == 56 && allSourceIds == bindings.map { it.objectId }.toSet()) {
            "Live binding partition is incomplete: source=${allSourceIds.size} live=${bindings.size}"
        }
        require(environment.none { id -> specs.any { id in it.sourceObjectIds } }) {
            "EnvironmentKeep object entered a particle group"
        }
    }

    fun environmentKeepIds(bindings: List<TransitionMaskBindingKey>): List<String> =
        bindings.map { it.objectId }.filter(environmentIds::contains).sorted()
}

/** One-time T=0 GPU mask capture. Each full-resolution pixel array is consumed and discarded immediately. */
internal object TransitionSourceCaptureCoordinator {
    const val CORE_VOLUME_OBJECT_ID = "CoreVolume3D"
    private val contributionIds = setOf("sphere_back", "water", "underwater_caustics_lighting", "sphere_front")
    private const val WIDTH = TransitionSourceRegistry.CANVAS_SIZE
    private const val PIXELS = WIDTH * WIDTH

    fun planCaptureRequests(
        bindings: List<TransitionMaskBindingKey>,
        specs: List<TransitionSourceGroupSpec>,
        snapshot: WaterWorldDynamicFrameSnapshot,
        snapshotFingerprint: String,
        outputDirectory: File,
        transitionId: String,
        sceneGeneration: Long = 0L,
        glContextGeneration: Long = 0L,
    ): List<TransitionMaskCaptureRequest> {
        val byId = bindings.associateBy { it.objectId }
        val maskDirectory = File(outputDirectory, "source_masks")
        val requests = ArrayList<TransitionMaskCaptureRequest>(82)
        fun add(
            binding: TransitionMaskBindingKey?,
            objectId: String,
            passId: WaterWorldRenderGraph.PassId,
            type: TransitionMaskCaptureRequest.MaskType,
            captureId: String,
            outputName: String,
            width: Int = WIDTH,
            height: Int = WIDTH,
            slice: Int? = null,
        ) {
            requests += TransitionMaskCaptureRequest(
                objectId = objectId,
                passId = passId,
                snapshot = snapshot,
                maskType = type,
                threshold = 0f,
                outputPath = File(maskDirectory, outputName),
                captureId = captureId,
                expectedWidth = width,
                expectedHeight = height,
                sliceIndex = slice,
                snapshotFingerprint = snapshotFingerprint,
                transitionId = transitionId,
                sceneGeneration = sceneGeneration,
                glContextGeneration = glContextGeneration,
                captureSequence = requests.size.toLong() + 1L,
            )
            if (binding == null && type != TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE) {
                error("Missing live DrawBinding for $objectId")
            }
        }
        specs.forEach { spec ->
            when (spec.category) {
                TransitionSourceCategory.ORB_CORE -> {
                    val binding = checkNotNull(byId[spec.sourceObjectId])
                    val type = if (spec.sourceObjectId in contributionIds) {
                        TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK
                    } else TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK
                    add(binding, binding.objectId, binding.passId, type, "source-${binding.objectId}-$type",
                        "${binding.objectId}__${type.name.lowercase()}.png")
                }
                TransitionSourceCategory.FISH -> {
                    val binding = checkNotNull(byId[spec.sourceObjectId])
                    add(binding, binding.objectId, binding.passId, TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK,
                        "source-${binding.objectId}-alpha", "${binding.objectId}__source_alpha.png")
                    add(binding, binding.objectId, binding.passId, TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
                        "source-${binding.objectId}-coverage", "${binding.objectId}__render_coverage.png")
                }
                TransitionSourceCategory.RESIDENT -> spec.sourceObjectIds.forEach { segmentId ->
                    val binding = checkNotNull(byId[segmentId])
                    add(binding, segmentId, binding.passId, TransitionMaskCaptureRequest.MaskType.RESIDENT_SEGMENT_MASK,
                        "segment-$segmentId", "${segmentId}__resident_segment.png")
                }
                TransitionSourceCategory.ENVIRONMENT, TransitionSourceCategory.CORE_VOLUME ->
                    error("Environment/CoreVolume cannot be a particle-group source")
            }
        }
        repeat(32) { sliceIndex ->
            val captureId = "core-volume-z${sliceIndex.toString().padStart(2, '0')}"
            add(null, CORE_VOLUME_OBJECT_ID, WaterWorldRenderGraph.PassId.WATER_INTERIOR,
                TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE,
                captureId, "core_volume_z${sliceIndex.toString().padStart(2, '0')}.png", 256, 256, sliceIndex)
        }
        check(requests.size == 82) { "CAPTURE_PLAN_COUNT_MISMATCH:${requests.size}" }
        return requests
    }

    fun capture(
        bindings: List<TransitionMaskBindingKey>,
        specs: List<TransitionSourceGroupSpec>,
        sourceContractSha256: String = "",
        snapshot: WaterWorldDynamicFrameSnapshot,
        snapshotFingerprint: String? = null,
        outputDirectory: File,
        sphereCenterPx: FloatArray,
        sphereInnerRadiusPx: Float,
        capture: (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
        transitionId: String? = null,
        sceneGeneration: Long = 0L,
        glContextGeneration: Long = 0L,
        remainingDeadlineMs: () -> Long = { 0L },
        ensureActive: () -> Unit = {},
    ): TransitionSourceCaptureBundle {
        ensureActive()
        require(snapshot.staticReferenceMode && snapshot.globalTimeSeconds == 0.0)
        require(sphereCenterPx.size == 2 && sphereInnerRadiusPx > 0f)
        TransitionRuntimeContract.audit(specs, bindings)
        val started = System.nanoTime()
        val maskDirectory = File(outputDirectory, "source_masks")
        check(maskDirectory.mkdirs() || maskDirectory.isDirectory)
        val maskEvidenceWriter = TransitionMaskEvidenceWriter(outputDirectory)
        try {
        val byId = bindings.associateBy { it.objectId }
        val records = ArrayList<JSONObject>(82)
        val sourceGroups = ArrayList<TransitionSourceGroup>(38)
        val dissolveObjectIds = specs.flatMap { spec ->
            if (spec.category == TransitionSourceCategory.RESIDENT) spec.sourceObjectIds else listOf(spec.sourceObjectId)
        }.distinct()
        check(dissolveObjectIds.size == 46) { "Expected 46 independent dissolve objects, got ${dissolveObjectIds.size}" }
        val passOrder = WaterWorldRenderGraph().stages.mapIndexed { index, stage -> stage.passId to index }.toMap()
        val bindingOrder = bindings.withIndex().associate { it.value.objectId to it.index }
        val maskAtlasBuilder = TransitionObjectMaskAtlas.Builder(
            canvasWidth = WIDTH,
            canvasHeight = WIDTH,
            maxTextureSize = TransitionObjectMaskAtlas.DEFAULT_MAX_TEXTURE_SIZE,
            gutter = 2,
        )
        val residentUnions = ArrayList<TransitionResidentUnion>(5)
        val coreSlices = ArrayList<JSONObject>(32)
        val waterVolumePoints = ArrayList<FloatArray>(32)
        val volumeSliceCoverage = IntArray(32)
        val volumeSources = ArrayList<TransitionSourceObject>(32)

        fun renderOrder(binding: TransitionMaskBindingKey, objectId: String): Int {
            val graphOrder = checkNotNull(passOrder[binding.passId]) { "Unknown render stage for ${binding.passId}" }
            val objectOrder = checkNotNull(bindingOrder[objectId]) { "No render binding order for $objectId" }
            return graphOrder * 1000 + objectOrder
        }

        fun addObjectMask(
            binding: TransitionMaskBindingKey,
            objectId: String,
            category: TransitionSourceCategory,
            groupId: String,
            segmentId: String?,
            maskId: String,
            maskType: String,
            pixels: ByteArray,
            analysis: TransitionSourceRegistry.MaskAnalysis,
            deterministicSeed: Long,
        ) {
            maskAtlasBuilder.add(
                sourceObjectId = objectId,
                sourceCategory = category,
                sourceGroupId = groupId,
                sourceSegmentId = segmentId,
                maskId = maskId,
                maskType = maskType,
                pixelsTopLeft = pixels,
                sampleCount = analysis.sampleCount,
                sourceTransform = binding.modelMatrix,
                renderOrder = renderOrder(binding, objectId),
                deterministicSeed = deterministicSeed,
                depthTest = binding.depthTest,
                depthWrite = binding.depthWrite,
                blendMode = binding.blendMode,
            )
        }

        fun captureOne(
            binding: TransitionMaskBindingKey?,
            objectId: String,
            passId: WaterWorldRenderGraph.PassId,
            type: TransitionMaskCaptureRequest.MaskType,
            captureId: String,
            outputName: String,
            width: Int = WIDTH,
            height: Int = WIDTH,
            slice: Int? = null,
        ): Pair<TransitionMaskCaptureResult, ByteArray> {
            val file = File(maskDirectory, outputName)
            val captureIndex = records.size + 1
            val startedAtEpochMs = System.currentTimeMillis()
            val startedAtNs = System.nanoTime()
            var maskProcessingStartedNs = 0L
            var maskProcessingEndedNs = 0L
            val lifecycle = JSONArray()
            lifecycle.put(JSONObject().put("status", "PENDING").put("atEpochMs", startedAtEpochMs))
            val request = TransitionMaskCaptureRequest(
                objectId = objectId,
                passId = passId,
                snapshot = snapshot,
                maskType = type,
                threshold = 0f,
                outputPath = file,
                captureId = captureId,
                expectedWidth = width,
                expectedHeight = height,
                sliceIndex = slice,
                snapshotFingerprint = snapshotFingerprint,
                transitionId = transitionId,
                sceneGeneration = sceneGeneration,
                glContextGeneration = glContextGeneration,
                captureSequence = captureIndex.toLong(),
            )
            val current = JSONObject()
                .put("captureId", captureId)
                .put("transitionId", transitionId ?: JSONObject.NULL)
                .put("sourceObjectId", objectId)
                .put("maskType", type.name)
                .put("sliceIndex", slice ?: JSONObject.NULL)
                .put("snapshotFingerprint", snapshotFingerprint ?: "NOT_CAPTURED")
                .put("captureIndex", captureIndex)
                .put("captureTotal", 82)
                .put("status", "CAPTURING")
                .put("errorCode", JSONObject.NULL)
                .put("statusTransitions", lifecycle)
            lifecycle.put(JSONObject().put("status", "CAPTURING").put("atEpochMs", System.currentTimeMillis()))
            writeCaptureProgress(maskEvidenceWriter, records, current, null, remainingDeadlineMs())
            try {
                ensureActive()
                val readback = capture(request)
                val readbackCompletedAtNs = System.nanoTime()
                lifecycle.put(JSONObject().put("status", "READBACK_COMPLETE").put("atEpochMs", System.currentTimeMillis()))
                current.put("status", "READBACK_COMPLETE")
                writeCaptureProgress(maskEvidenceWriter, records, current, null, remainingDeadlineMs())
                lifecycle.put(JSONObject().put("status", "PROCESSING").put("atEpochMs", System.currentTimeMillis()))
                current.put("status", "PROCESSING")
                writeCaptureProgress(maskEvidenceWriter, records, current, null, remainingDeadlineMs())
                ensureActive()
                maskProcessingStartedNs = System.nanoTime()
                val result = if (readback.status == "READBACK_COMPLETE") {
                    TransitionMaskCapture().processReadbackToMemory(request, readback, ensureActive)
                } else readback
                maskProcessingEndedNs = System.nanoTime()
                val maskProcessingDurationNs = (maskProcessingEndedNs - maskProcessingStartedNs).coerceAtLeast(0L)
                ensureActive()
                check(result.status == "CAPTURED" && result.fboComplete == true && result.glError == "GL_NO_ERROR") {
                    "SOURCE_MASK_CAPTURE_FAILED:$captureId:${result.detail ?: result.status}:${result.glError}"
                }
                val bytes = checkNotNull(result.maskPixelsTopLeft) { "SOURCE_MASK_PIXELS_MISSING:$captureId" }
                check(bytes.size == width * height) { "SOURCE_MASK_PIXELS_INVALID:$captureId" }
                val evidencePngStatus = if (result.status == "CAPTURED") {
                    maskEvidenceWriter.enqueue(request, result)
                } else {
                    "NOT_APPLICABLE"
                }
                val finishedAtEpochMs = System.currentTimeMillis()
                val captureEndedAtNs = System.nanoTime()
                lifecycle.put(JSONObject().put("status", "COMPLETE").put("atEpochMs", finishedAtEpochMs))
                val record = result.toJson()
                    .put("sourceObjectId", objectId)
                    .put("maskType", type.name)
                    .put("sliceIndex", slice ?: JSONObject.NULL)
                    .put("snapshotFingerprint", snapshotFingerprint ?: "NOT_CAPTURED")
                    .put("captureIndex", captureIndex)
                    .put("captureTotal", 82)
                    .put("status", "COMPLETE")
                    .put("errorCode", JSONObject.NULL)
                    .put("startedAtEpochMs", startedAtEpochMs)
                    .put("finishedAtEpochMs", finishedAtEpochMs)
                    .put("durationMs", finishedAtEpochMs - startedAtEpochMs)
                    .put("startNs", startedAtNs)
                    .put("endNs", captureEndedAtNs)
                    .put("captureCallDurationNs", (readbackCompletedAtNs - startedAtNs).coerceAtLeast(0L))
                    .put("maskRenderStartNs", request.maskRenderStartNs.takeIf { it > 0L } ?: JSONObject.NULL)
                    .put("maskRenderEndNs", request.maskRenderEndNs.takeIf { it > 0L } ?: JSONObject.NULL)
                    .put("maskRenderDurationNs", if (request.maskRenderStartNs > 0L && request.maskRenderEndNs >= request.maskRenderStartNs) request.maskRenderEndNs - request.maskRenderStartNs else JSONObject.NULL)
                    .put("maskProcessingStartNs", maskProcessingStartedNs.takeIf { it > 0L } ?: JSONObject.NULL)
                    .put("maskProcessingEndNs", maskProcessingEndedNs.takeIf { it > 0L } ?: JSONObject.NULL)
                    .put("readbackWaitDurationNs", (readbackCompletedAtNs - startedAtNs).coerceAtLeast(0L))
                    .put("cpuMaskProcessingDurationNs", maskProcessingDurationNs)
                    .put("totalCaptureDurationNs", (captureEndedAtNs - startedAtNs).coerceAtLeast(0L))
                    .put("resultSha256", result.rawMaskSha256 ?: JSONObject.NULL)
                    .put("rawMaskSha256", result.rawMaskSha256 ?: JSONObject.NULL)
                    .put("readbackMode", result.readbackMode ?: JSONObject.NULL)
                    .put("gpuCaptureMetadata", request.gpuCaptureMetadata?.toJson(
                        captureId = captureId,
                        readbackStatus = result.status,
                        readbackMode = result.readbackMode,
                        rawMaskSha256 = result.rawMaskSha256,
                        glError = result.glError,
                        fboComplete = result.fboComplete,
                        durationNs = (System.nanoTime() - startedAtNs).coerceAtLeast(0L),
                    ) ?: JSONObject.NULL)
                    .put("pngSha256", JSONObject.NULL)
                    .put("evidencePngStatus", evidencePngStatus)
                    .put("sourceTransform", binding?.modelMatrix?.let(::floatJson) ?: JSONObject.NULL)
                    .put("meshPath", binding?.meshPath ?: "CORE_VOLUME_3D")
                    .put("sourceTexturePath", binding?.texturePath ?: JSONObject.NULL)
                    .put("sourceTextureSha256", binding?.textureSha256 ?: JSONObject.NULL)
                    .put("outputPath", "source_masks/${file.name}")
                    .put("statusTransitions", lifecycle)
                records += record
                writeCaptureProgress(maskEvidenceWriter, records, null, null, remainingDeadlineMs())
                return result to bytes
            } catch (error: Throwable) {
                val finishedAtEpochMs = System.currentTimeMillis()
                val failureText = error.message.orEmpty()
                val status = when {
                    failureText.contains("CANCEL", true) -> "CANCELLED"
                    failureText.contains("TIMEOUT", true) -> "TIMEOUT"
                    else -> "FAILED"
                }
                val errorCode = when (status) {
                    "CANCELLED" -> "CAPTURE_CANCELLED"
                    "TIMEOUT" -> "SOURCE_CAPTURE_TIMEOUT"
                    else -> when {
                        failureText.contains("GPU_READBACK", true) -> "GPU_READBACK_FAILED"
                        failureText.contains("SOURCE_PROCESSING", true) -> "SOURCE_PROCESSING_FAILED"
                        else -> "SOURCE_CAPTURE_FAILED"
                    }
                }
                file.delete()
                lifecycle.put(JSONObject().put("status", status)
                    .put("atEpochMs", finishedAtEpochMs))
                current.put("status", status)
                    .put("errorCode", errorCode)
                    .put("finishedAtEpochMs", finishedAtEpochMs)
                    .put("durationMs", finishedAtEpochMs - startedAtEpochMs)
                    .put("errorMessage", error.message ?: error.javaClass.simpleName)
                    .put("gpuCaptureMetadata", request.gpuCaptureMetadata?.toJson(
                        captureId = captureId,
                        readbackStatus = status,
                        readbackMode = null,
                        rawMaskSha256 = null,
                        glError = null,
                        fboComplete = null,
                        durationNs = (System.nanoTime() - startedAtNs).coerceAtLeast(0L),
                        errorMessage = error.message ?: error.javaClass.simpleName,
                    ) ?: JSONObject.NULL)
                writeCaptureProgress(maskEvidenceWriter, records, current, error.message, remainingDeadlineMs())
                throw error
            }
        }

        for (spec in specs) {
            when (spec.category) {
                TransitionSourceCategory.ORB_CORE -> {
                    val binding = checkNotNull(byId[spec.sourceObjectId])
                    val type = if (spec.sourceObjectId in contributionIds) {
                        TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK
                    } else {
                        TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK
                    }
                    val (result, pixels) = captureOne(
                        binding,
                        binding.objectId,
                        binding.passId,
                        type,
                        "source-${binding.objectId}-$type",
                        "${binding.objectId}__${type.name.lowercase()}.png",
                    )
                    val analysis = TransitionSourceRegistry.analyzeMask(pixels, WIDTH, WIDTH, spec.deterministicSeed)
                    addObjectMask(
                        binding, binding.objectId, spec.category, spec.particleGroupId, null,
                        "source-${binding.objectId}-$type", type.name, pixels, analysis,
                        spec.deterministicSeed,
                    )
                    sourceGroups += TransitionSourceGroup(
                        spec, analysis.samplePoints, analysis.coveragePixelCount,
                        analysis.bounds, binding.modelMatrix, binding.textureSha256,
                        colorFor(binding), type.name,
                        objectSources = listOf(TransitionSourceObject(
                            sourceObjectId = binding.objectId,
                            sourceCategory = spec.category,
                            sourceGroupId = spec.particleGroupId,
                            sourceSegmentId = null,
                            sourceMaskIds = listOf("source-${binding.objectId}-$type"),
                            maskType = type.name,
                            sourcePoints = analysis.samplePoints,
                            coveragePixelCount = analysis.coveragePixelCount,
                            bounds = analysis.bounds,
                            sourceTransform = binding.modelMatrix,
                            sourceTextureSha256 = binding.textureSha256,
                            deterministicSeed = spec.deterministicSeed,
                            renderOrder = renderOrder(binding, binding.objectId),
                            depthTest = binding.depthTest,
                            depthWrite = binding.depthWrite,
                            blendMode = binding.blendMode,
                        )),
                    )
                    records.last().put("sourceBounds", boundsJson(analysis.bounds))
                        .put("samplePointCount", analysis.samplePoints.size / TransitionSourceGroup.POINT_FLOATS)
                    check(result.nonzeroPixelCount > 0) { "EMPTY_SOURCE_MASK:${spec.sourceObjectId}" }
                    pixels.fill(0)
                }
                TransitionSourceCategory.FISH -> {
                    val binding = checkNotNull(byId[spec.sourceObjectId])
                    val alphaType = TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK
                    val (alphaResult, alphaPixels) = captureOne(
                        binding, binding.objectId, binding.passId, alphaType,
                        "source-${binding.objectId}-alpha", "${binding.objectId}__source_alpha.png",
                    )
                    val alphaAnalysis = TransitionSourceRegistry.analyzeMask(alphaPixels, WIDTH, WIDTH, spec.deterministicSeed)
                    check(alphaResult.nonzeroPixelCount > 0) { "EMPTY_FISH_SOURCE_ALPHA:${binding.objectId}" }
                    alphaPixels.fill(0)
                    val coverageType = TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK
                    val (coverageResult, coveragePixels) = captureOne(
                        binding, binding.objectId, binding.passId, coverageType,
                        "source-${binding.objectId}-coverage", "${binding.objectId}__render_coverage.png",
                    )
                    check(coverageResult.nonzeroPixelCount > 0) { "EMPTY_FISH_RENDER_COVERAGE:${binding.objectId}" }
                    val coverageSamplingSeed = spec.deterministicSeed xor -7046029254386353131L
                    val coverageAnalysis = TransitionSourceRegistry.analyzeMask(
                        coveragePixels, WIDTH, WIDTH, coverageSamplingSeed,
                    )
                    addObjectMask(
                        binding, binding.objectId, spec.category, spec.particleGroupId, null,
                        "source-${binding.objectId}-coverage", coverageType.name, coveragePixels, coverageAnalysis,
                        coverageSamplingSeed,
                    )
                    sourceGroups += TransitionSourceGroup(
                        spec, coverageAnalysis.samplePoints, coverageAnalysis.coveragePixelCount,
                        coverageAnalysis.bounds, binding.modelMatrix, binding.textureSha256,
                        colorFor(binding), coverageType.name,
                        objectSources = listOf(TransitionSourceObject(
                            sourceObjectId = binding.objectId,
                            sourceCategory = spec.category,
                            sourceGroupId = spec.particleGroupId,
                            sourceSegmentId = null,
                            sourceMaskIds = listOf(
                                "source-${binding.objectId}-coverage",
                                "source-${binding.objectId}-alpha",
                            ),
                            // sourcePoints are decoded from coveragePixels; alpha remains separately captured in sourceMaskIds.
                            maskType = coverageType.name,
                            sourcePoints = coverageAnalysis.samplePoints,
                            coveragePixelCount = coverageAnalysis.coveragePixelCount,
                            bounds = coverageAnalysis.bounds,
                            sourceTransform = binding.modelMatrix,
                            sourceTextureSha256 = binding.textureSha256,
                            deterministicSeed = coverageSamplingSeed,
                            renderOrder = renderOrder(binding, binding.objectId),
                            depthTest = binding.depthTest,
                            depthWrite = binding.depthWrite,
                            blendMode = binding.blendMode,
                        )),
                    )
                    records[records.lastIndex - 1].put("sourceBounds", boundsJson(alphaAnalysis.bounds))
                        .put("samplePointCount", alphaAnalysis.samplePoints.size / TransitionSourceGroup.POINT_FLOATS)
                    records.last().put("sourceBounds", boundsJson(coverageAnalysis.bounds))
                    coveragePixels.fill(0)
                }
                TransitionSourceCategory.RESIDENT -> {
                    val union = ByteArray(PIXELS)
                    val groupBounds = ArrayList<TransitionMaskBounds>(spec.sourceObjectIds.size)
                    val segmentSources = ArrayList<TransitionSourceObject>(spec.sourceObjectIds.size)
                    spec.sourceObjectIds.forEachIndexed { index, segmentId ->
                        val binding = checkNotNull(byId[segmentId])
                        val type = TransitionMaskCaptureRequest.MaskType.RESIDENT_SEGMENT_MASK
                        val (result, pixels) = captureOne(
                            binding, segmentId, binding.passId, type,
                            "segment-$segmentId", "${segmentId}__resident_segment.png",
                        )
                        check(result.nonzeroPixelCount > 0) { "EMPTY_RESIDENT_SEGMENT:$segmentId" }
                        val analysis = TransitionSourceRegistry.analyzeMask(
                            pixels, WIDTH, WIDTH, spec.deterministicSeed xor index.toLong(),
                        )
                        groupBounds += analysis.bounds
                        addObjectMask(
                            binding, segmentId, spec.category, spec.particleGroupId, segmentId,
                            "segment-$segmentId", type.name, pixels, analysis,
                            spec.deterministicSeed xor index.toLong(),
                        )
                        segmentSources += TransitionSourceObject(
                            sourceObjectId = segmentId,
                            sourceCategory = spec.category,
                            sourceGroupId = spec.particleGroupId,
                            sourceSegmentId = segmentId,
                            sourceMaskIds = listOf("segment-$segmentId"),
                            maskType = type.name,
                            sourcePoints = analysis.samplePoints,
                            coveragePixelCount = analysis.coveragePixelCount,
                            bounds = analysis.bounds,
                            sourceTransform = binding.modelMatrix,
                            sourceTextureSha256 = binding.textureSha256,
                            deterministicSeed = spec.deterministicSeed xor index.toLong(),
                            renderOrder = renderOrder(binding, segmentId),
                            depthTest = binding.depthTest,
                            depthWrite = binding.depthWrite,
                            blendMode = binding.blendMode,
                        )
                        records.last().put("parentResidentId", spec.sourceObjectId)
                            .put("sourceBounds", boundsJson(analysis.bounds))
                            .put("samplePointCount", analysis.samplePoints.size / TransitionSourceGroup.POINT_FLOATS)
                        TransitionSourceRegistry.maxUnion(union, pixels)
                        pixels.fill(0)
                    }
                    val unionFile = File(maskDirectory, "${spec.sourceObjectId}__group_union.png")
                    writeGrayPng(unionFile, WIDTH, WIDTH, union)
                    val unionSha = sha256(unionFile)
                    val unionBitmap = BitmapFactory.decodeFile(unionFile.path)
                        ?: error("RESIDENT_UNION_PNG_DECODE_FAILED:${unionFile.name}")
                    val unionPixels = IntArray(PIXELS)
                    try {
                        unionBitmap.getPixels(unionPixels, 0, WIDTH, 0, 0, WIDTH, WIDTH)
                    } finally {
                        unionBitmap.recycle()
                    }
                    var unionDifference = 0L
                    for (pixelIndex in union.indices) {
                        if (Color.red(unionPixels[pixelIndex]) != (union[pixelIndex].toInt() and 0xff)) unionDifference++
                    }
                    check(unionDifference == 0L) {
                        "RESIDENT_UNION_PIXEL_PARITY_FAILED:${spec.sourceObjectId}:$unionDifference"
                    }
                    unionPixels.fill(0)
                    val analysis = TransitionSourceRegistry.analyzeMask(union, WIDTH, WIDTH, spec.deterministicSeed)
                    val unionJson = JSONObject()
                        .put("residentId", spec.sourceObjectId)
                        .put("inputSegmentIds", JSONArray(spec.sourceObjectIds))
                        .put("operation", "PIXEL_MAX")
                        .put("outputPath", "source_masks/${unionFile.name}")
                        .put("sha256", unionSha)
                        .put("nonzeroPixelCount", analysis.nonzeroPixelCount)
                        .put("bounds", boundsJson(analysis.bounds))
                        .put("differencePixelCount", unionDifference)
                        .put("pixelParityVerified", true)
                    File(outputDirectory, "resident_unions").mkdirs()
                    File(outputDirectory, "resident_unions/${unionFile.name}").writeBytes(unionFile.readBytes())
                    residentUnions += TransitionResidentUnion(
                        residentId = spec.sourceObjectId,
                        segmentIds = spec.sourceObjectIds,
                        outputPath = "source_masks/${unionFile.name}",
                        sha256 = unionSha,
                        pixelDifferenceCount = unionDifference,
                        nonzeroPixelCount = analysis.nonzeroPixelCount,
                        bounds = analysis.bounds,
                    )
                    val colors = spec.sourceObjectIds.mapNotNull(byId::get).map { colorFor(it) }
                    val color = averageColor(colors)
                    val representative = checkNotNull(byId[spec.sourceObjectIds.first()])
                    val combinedBounds = unionBounds(groupBounds)
                    sourceGroups += TransitionSourceGroup(
                        spec = spec,
                        sourcePoints = analysis.samplePoints,
                        coveragePixelCount = analysis.coveragePixelCount,
                        bounds = analysis.bounds,
                        sourceTransform = representative.modelMatrix,
                        sourceTextureSha256 = null,
                        sourceColor = color,
                        maskType = TransitionMaskCaptureRequest.MaskType.RESIDENT_SEGMENT_MASK.name,
                        segmentIds = spec.sourceObjectIds,
                        objectSources = segmentSources,
                    )
                    val finalRecord = JSONObject(unionJson.toString())
                        .put("combinedInputBounds", boundsJson(combinedBounds))
                        .put("particleGroupId", spec.particleGroupId)
                    File(outputDirectory, "resident_union_${spec.sourceObjectId}.json").writeText(finalRecord.toString(2))
                    union.fill(0)
                }
                TransitionSourceCategory.ENVIRONMENT, TransitionSourceCategory.CORE_VOLUME ->
                    error("Environment/CoreVolume cannot be a frozen particle-group source")
            }
        }

        val waterSpec = specs.single { it.particleGroupId == "orb_core:water" }
        val waterIndex = sourceGroups.indexOfFirst { it.spec.particleGroupId == waterSpec.particleGroupId }
        check(waterIndex >= 0)
        val opticalCenter = sphereCenterPx
        for (sliceIndex in 0 until 32) {
            val captureId = "core-volume-z${sliceIndex.toString().padStart(2, '0')}"
            val (result, pixels) = captureOne(
                null,
                CORE_VOLUME_OBJECT_ID,
                WaterWorldRenderGraph.PassId.WATER_INTERIOR,
                TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE,
                captureId,
                "core_volume_z${sliceIndex.toString().padStart(2, '0')}.png",
                width = 256,
                height = 256,
                slice = sliceIndex,
            )
            val analysis = TransitionSourceRegistry.analyzeMask(
                pixels, 256, 256, waterSpec.deterministicSeed xor sliceIndex.toLong(),
                maxSamples = 256, zIndex = sliceIndex,
            )
            volumeSliceCoverage[sliceIndex] = analysis.nonzeroPixelCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val mapped = FloatArray(analysis.sampleCount * TransitionSourceGroup.POINT_FLOATS)
            for (sample in 0 until analysis.sampleCount) {
                val input = sample * TransitionSourceGroup.POINT_FLOATS
                mapped[input] = opticalCenter[0] + (analysis.samplePoints[input] / 256f - 0.5f) * sphereInnerRadiusPx * 2f
                mapped[input + 1] = opticalCenter[1] + (analysis.samplePoints[input + 1] / 256f - 0.5f) * sphereInnerRadiusPx * 2f
                mapped[input + 2] = analysis.samplePoints[input + 2]
                mapped[input + 3] = analysis.samplePoints[input + 3]
            }
            if (mapped.isNotEmpty()) waterVolumePoints += mapped
            volumeSources += TransitionSourceObject(
                sourceObjectId = CORE_VOLUME_OBJECT_ID,
                sourceCategory = TransitionSourceCategory.CORE_VOLUME,
                sourceGroupId = waterSpec.particleGroupId,
                sourceSegmentId = null,
                sourceMaskIds = listOf(captureId),
                maskType = TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE.name,
                sourcePoints = mapped,
                coveragePixelCount = analysis.coveragePixelCount,
                // The slice PNG is 256x256 local data, but its decoded samples were mapped to scene pixels above.
                // Keep source bounds in the same projected scene coordinate space as sourcePoints.
                bounds = pointsBounds(mapped),
                sourceTransform = checkNotNull(byId[waterSpec.sourceObjectId]).modelMatrix,
                sourceTextureSha256 = null,
                deterministicSeed = waterSpec.deterministicSeed xor sliceIndex.toLong(),
                sliceIndex = sliceIndex,
                coordinateSpace = TransitionSourceRegistry.MAPPED_VOLUME_COORDINATE_SPACE,
            )
            coreSlices += result.toJson()
                .put("sourceObjectId", CORE_VOLUME_OBJECT_ID)
                .put("sliceIndex", sliceIndex)
                .put("sliceSemantics", "SPATIAL_Z_SLICE_NOT_TIME_FRAME")
                .put("effectiveDensityPixelCount", analysis.nonzeroPixelCount)
                .put("samplePointCount", analysis.sampleCount)
                .put("localBounds", boundsJson(analysis.bounds))
                .put("zNormalized", (sliceIndex + 0.5) / 32.0)
                .put("outputPath", "source_masks/core_volume_z${sliceIndex.toString().padStart(2, '0')}.png")
            pixels.fill(0)
        }
        val water = sourceGroups[waterIndex]
        val volumePoints = concat(waterVolumePoints)
        val waterWithVolume = if (volumePoints.isNotEmpty()) concat(listOf(water.sourcePoints, volumePoints)) else water.sourcePoints
        val combinedWaterBounds = pointsBounds(waterWithVolume)
        sourceGroups[waterIndex] = water.copy(
            sourcePoints = waterWithVolume,
            coveragePixelCount = water.coveragePixelCount + volumeSliceCoverage.sumOf { it.toLong() },
            bounds = combinedWaterBounds,
            volumeSliceCounts = volumeSliceCoverage,
            objectSources = water.objectSources + volumeSources,
        )

        // Overlap is data, not ownership: every object keeps all samples from its own captured mask.

        val unions = residentUnions.sortedBy { it.residentId }

        check(sourceGroups.size == 38 && sourceGroups.sumOf { it.objectSources.size } == 78) {
            "SOURCE_REGISTRY_INVALID:object-source lineage entries=${sourceGroups.sumOf { it.objectSources.size }}"
        }
        val atlasBuildStartedNs = System.nanoTime()
        val maskAtlas = maskAtlasBuilder.build()
        val atlasBuildDurationNs = (System.nanoTime() - atlasBuildStartedNs).coerceAtLeast(0L)
        val atlasBuildCompletedAtNs = System.nanoTime()
        check(maskAtlas.layers.size == 46 && maskAtlas.layersByObjectId.keys == dissolveObjectIds.toSet()) {
            "INDEPENDENT_OBJECT_MASK_COUNT_MISMATCH:${maskAtlas.layers.size}/${dissolveObjectIds.size}"
        }
        check(maskAtlas.layers.all { it.nonzeroPixelCount > 0L && it.sampleCount > 0 }) {
            "INDEPENDENT_OBJECT_MASK_EMPTY"
        }
        check(maskAtlas.roundTripDifferencePixelCount == 0L) { "MASK_ATLAS_ROUND_TRIP_LOSS:${maskAtlas.roundTripDifferencePixelCount}" }
        val atlasPageDirectory = File(maskDirectory, "object_mask_atlas_pages")
        check(atlasPageDirectory.mkdirs() || atlasPageDirectory.isDirectory)
        maskAtlas.pages.forEach { page ->
            File(atlasPageDirectory, "page_${page.index.toString().padStart(2, '0')}.r8").writeBytes(page.pixelsR8)
        }
        File(outputDirectory, "object_mask_layer_manifest.json").writeText(maskAtlas.layerManifestJson().toString(2) + "\n")
        File(outputDirectory, "object_mask_atlas_manifest.json").writeText(
            maskAtlas.atlasManifestJson().put("cpuBuildDurationNs", atlasBuildDurationNs).toString(2) + "\n",
        )
        val overlapStats = maskAtlas.overlapStats()
        val softwareCompositePass = TransitionObjectCompositor.selfCheck()
        File(outputDirectory, "object_composite_validation.json").writeText(JSONObject()
            .put("schemaVersion", 1)
            .put("compositeMode", "FROZEN_T0_RENDER_GRAPH_PER_OBJECT_STENCIL_DISSOLVE")
            .put("objectCount", maskAtlas.layers.size)
            .put("overlapPairCount", overlapStats.overlapPairCount)
            .put("overlapPixelCount", overlapStats.overlapPixelCount)
            .put("maxOverlapLayersPerPixel", overlapStats.maxOverlapLayersPerPixel)
            .put("lostCoveragePixelCount", maskAtlas.roundTripDifferencePixelCount)
            .put("frontBackCompositeStatus", if (softwareCompositePass) "PASS" else "FAIL")
            .put("environmentKeepStatus", "BOTTOM_LAYER_IN_FROZEN_RENDER_GRAPH")
            .put("depthOrderStatus", if (maskAtlas.layers.map { it.renderOrder }.distinct().size == 46) "PASS" else "FAIL")
            .put("blendStateStatus", if (maskAtlas.layers.all { it.blendMode.isNotBlank() }) "PASS" else "FAIL")
            .put("softwareCompositeContract", if (softwareCompositePass) "PASS" else "FAIL")
            .put("gpuRuntimeVisualEvidence", "PENDING_USER_DEVICE_QA")
            .toString(2) + "\n")
        ensureActive()
        writeManifest(outputDirectory, bindings, specs, sourceGroups, records, coreSlices, unions, volumeSliceCoverage)
        val sourceObjectRows = JSONArray()
        sourceGroups.flatMap { it.objectSources }.forEach { source ->
            sourceObjectRows.put(JSONObject()
                .put("sourceObjectId", source.sourceObjectId)
                .put("sourceCategory", source.sourceCategory.name)
                .put("sourceGroupId", source.sourceGroupId)
                .put("sourceSegmentId", source.sourceSegmentId ?: JSONObject.NULL)
                .put("sourceMaskIds", JSONArray(source.sourceMaskIds))
                .put("maskType", source.maskType)
                .put("coordinateSpace", source.coordinateSpace)
                .put("coveragePixelCount", source.coveragePixelCount)
                .put("sourceSampleCount", source.sampleCount)
                .put("sourceBounds", boundsJson(source.bounds))
                .put("sourceTransform", floatJson(source.sourceTransform))
                .put("sourceTextureSha256", source.sourceTextureSha256 ?: JSONObject.NULL)
                .put("deterministicSeed", source.deterministicSeed)
                .put("sliceIndex", source.sliceIndex ?: JSONObject.NULL)
                .put("renderOrder", source.renderOrder)
                .put("depthTest", source.depthTest)
                .put("depthWrite", source.depthWrite)
                .put("blendMode", source.blendMode))
        }
        ensureActive()
        File(outputDirectory, "transition_source_object_manifest.json").writeText(JSONObject()
            .put("schemaVersion", 1)
            .put("independentDissolveObjectCount", dissolveObjectIds.size)
            .put("particleSourceLineageEntryCount", sourceObjectRows.length())
            .put("objectIdOrder", JSONArray(dissolveObjectIds))
            .put("dissolveMaskStorage", "INDEPENDENT_CROPPED_R8_ATLAS_LAYERS_NO_PIXEL_OWNERSHIP")
            .put("objects", sourceObjectRows).toString(2) + "\n")
        val ended = System.nanoTime()
        return TransitionSourceCaptureBundle(
            groups = sourceGroups,
            masks = records,
            coreVolumeSlices = coreSlices,
            residentUnions = unions,
            drawBindingCount = bindings.size,
            environmentKeepIds = TransitionRuntimeContract.environmentKeepIds(bindings),
            captureStartNs = started,
            captureEndNs = ended,
            atlasBuildDurationNs = atlasBuildDurationNs,
            atlasBuildCompletedAtNs = atlasBuildCompletedAtNs,
            dissolveObjectIds = dissolveObjectIds,
            objectMaskAtlas = maskAtlas,
            sourceContractSha256 = sourceContractSha256,
            maskEvidenceWriter = maskEvidenceWriter,
        )
        } catch (failure: Throwable) {
            runCatching { maskEvidenceWriter.abort() }
            throw failure
        }
    }

    private fun writeCaptureProgress(
        writer: TransitionMaskEvidenceWriter,
        records: List<JSONObject>,
        current: JSONObject?,
        error: String?,
        remainingDeadlineMs: Long,
    ) {
        val completed = records.size
        val currentStatus = current?.optString("status").orEmpty()
        val failed = if (currentStatus in setOf("FAILED", "CANCELLED", "TIMEOUT")) 1 else 0
        val total = 82
        val elapsedStarted = records.firstOrNull()?.optLong("startedAtEpochMs") ?: System.currentTimeMillis()
        val rowArray = JSONArray().also { array -> records.forEach(array::put) }
        writer.enqueueProgress(JSONObject()
            .put("schemaVersion", 1)
            .put("totalCaptureCount", total)
            .put("completedCaptureCount", completed)
            .put("failedCaptureCount", failed)
            .put("currentCaptureIndex", current?.optInt("captureIndex") ?: 0)
            .put("currentCaptureId", current?.optString("captureId") ?: JSONObject.NULL)
            .put("currentSourceObjectId", current?.optString("sourceObjectId") ?: JSONObject.NULL)
            .put("currentCaptureType", current?.optString("maskType") ?: JSONObject.NULL)
            .put("currentStatus", currentStatus.ifBlank { "IDLE" })
            .put("errorCode", current?.optString("errorCode") ?: JSONObject.NULL)
            .put("captureProgress", completed.toDouble() / total)
            .put("elapsedMs", (System.currentTimeMillis() - elapsedStarted).coerceAtLeast(0L))
            .put("remainingDeadlineMs", remainingDeadlineMs.coerceAtLeast(0L))
            .put("pendingProcessingCount", if (currentStatus == "PROCESSING") 1 else 0)
            .put("error", error ?: JSONObject.NULL)
            .put("captures", rowArray))
    }

    private fun writeManifest(
        directory: File,
        bindings: List<TransitionMaskBindingKey>,
        specs: List<TransitionSourceGroupSpec>,
        groups: List<TransitionSourceGroup>,
        records: List<JSONObject>,
        slices: List<JSONObject>,
        unions: List<TransitionResidentUnion>,
        sliceCounts: IntArray,
    ) {
        val groupJson = JSONArray()
        groups.forEach { group ->
            groupJson.put(JSONObject()
                .put("particleGroupId", group.spec.particleGroupId)
                .put("sourceObjectId", group.spec.sourceObjectId)
                .put("sourceObjectIds", JSONArray(group.spec.sourceObjectIds))
                .put("sourceCategory", group.spec.category.name)
                .put("maskType", group.maskType)
                .put("sourceTransform", floatJson(group.sourceTransform))
                .put("sourceTextureSha256", group.sourceTextureSha256 ?: JSONObject.NULL)
                .put("deterministicSeed", group.spec.deterministicSeed)
                .put("coveragePixelCount", group.coveragePixelCount)
                .put("samplePointCount", group.sampleCount)
                .put("sourceBounds", boundsJson(group.bounds))
                .put("residentSegmentIds", JSONArray(group.segmentIds))
                .put("coreVolumeSliceCounts", JSONArray(group.volumeSliceCounts.toList()))
                .put("sourceObjectIds", JSONArray(group.objectSources.filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }
                    .map { it.sourceObjectId }.distinct()))
                .put("sourceLineageEntryCount", group.objectSources.size))
        }
        val root = JSONObject()
            .put("schemaVersion", 2)
            .put("runtimeValidation", "LIVE_RENDER_BINDINGS_MATCH_FROZEN_CONTRACT")
            .put("drawBindingCount", bindings.size)
            .put("orbCoreCount", specs.count { it.category == TransitionSourceCategory.ORB_CORE })
            .put("fishCount", specs.count { it.category == TransitionSourceCategory.FISH })
            .put("residentGroupCount", specs.count { it.category == TransitionSourceCategory.RESIDENT })
            .put("residentSegmentCount", unions.sumOf { it.segmentIds.size })
            .put("environmentKeepIds", JSONArray(TransitionRuntimeContract.environmentKeepIds(bindings)))
            .put("coreVolumeObjectId", CORE_VOLUME_OBJECT_ID)
            .put("coreVolumeSpatialSliceCount", slices.size)
            .put("sourceGroups", groupJson)
        File(directory, "transition_source_registry.json").writeText(root.toString(2) + "\n")
        val captureRoot = JSONObject()
            .put("schemaVersion", 2)
            .put("captureMode", "ONE_TIME_T0_GPU_MASKS_PER_GL_CONTEXT")
            .put("drawBindingCount", bindings.size)
            .put("captureCount", records.size)
            .put("masks", JSONArray(records))
        File(directory, "transition_mask_capture_manifest.json").writeText(captureRoot.toString(2) + "\n")
        val coreRoot = JSONObject()
            .put("sourceObjectId", CORE_VOLUME_OBJECT_ID)
            .put("texture", "GL_TEXTURE_3D")
            .put("width", 256).put("height", 256).put("depth", 32)
            .put("sliceSemantics", "SPATIAL_Z_SLICE_NOT_TIME_FRAME")
            .put("effectiveDensityPixelCountByZ", JSONArray(sliceCounts.toList()))
            .put("slices", JSONArray(slices))
        File(directory, "core_volume_mapping.json").writeText(coreRoot.toString(2) + "\n")
        val unionRoot = JSONObject()
            .put("composition", "PIXEL_MAX")
            .put("residentGroupCount", unions.size)
            .put("segmentInputCount", unions.sumOf { it.segmentIds.size })
            .put("unions", JSONArray().also { array -> unions.forEach { union ->
                array.put(JSONObject().put("residentId", union.residentId)
                    .put("inputSegmentIds", JSONArray(union.segmentIds))
                    .put("outputPath", union.outputPath)
                    .put("sha256", union.sha256)
                    .put("nonzeroPixelCount", union.nonzeroPixelCount)
                    .put("bounds", boundsJson(union.bounds))
                    .put("differencePixelCount", union.pixelDifferenceCount))
            } })
        File(directory, "resident_union_manifest.json").writeText(unionRoot.toString(2) + "\n")
    }

    private fun writeGrayPng(file: File, width: Int, height: Int, gray: ByteArray) {
        val argb = IntArray(width * height)
        for (i in argb.indices) {
            val value = gray[i].toInt() and 0xff
            argb[i] = Color.argb(255, value, value, value)
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.setPixels(argb, 0, width, 0, 0, width, height)
            check(file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) })
        } finally {
            bitmap.recycle()
        }
    }

    private fun sha256(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun colorFor(binding: TransitionMaskBindingKey): FloatArray =
        binding.sourceColor.take(3).map { it.coerceIn(0f, 1f) }.toFloatArray()

    private fun averageColor(colors: List<FloatArray>): FloatArray {
        require(colors.isNotEmpty())
        return FloatArray(3) { component -> colors.sumOf { it[component].toDouble() }.toFloat() / colors.size }
    }

    private fun unionBounds(bounds: List<TransitionMaskBounds>): TransitionMaskBounds = TransitionMaskBounds(
        bounds.minOf { it.left }, bounds.minOf { it.top }, bounds.maxOf { it.right }, bounds.maxOf { it.bottom },
    )

    private fun pointsBounds(points: FloatArray): TransitionMaskBounds {
        val count = points.size / TransitionSourceGroup.POINT_FLOATS
        require(count > 0)
        var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var maxX = Int.MIN_VALUE; var maxY = Int.MIN_VALUE
        for (i in 0 until count) {
            val base = i * TransitionSourceGroup.POINT_FLOATS
            minX = minOf(minX, points[base].toInt()); minY = minOf(minY, points[base + 1].toInt())
            maxX = maxOf(maxX, points[base].toInt()); maxY = maxOf(maxY, points[base + 1].toInt())
        }
        return TransitionMaskBounds(minX, minY, maxX, maxY)
    }

    private fun concat(parts: List<FloatArray>): FloatArray {
        val total = parts.sumOf { it.size }
        val output = FloatArray(total)
        var offset = 0
        parts.forEach { part -> part.copyInto(output, offset); offset += part.size }
        return output
    }

    private fun boundsJson(bounds: TransitionMaskBounds): JSONObject = JSONObject()
        .put("left", bounds.left).put("top", bounds.top).put("right", bounds.right).put("bottom", bounds.bottom)
        .put("width", bounds.width).put("height", bounds.height)

    private fun floatJson(values: List<Float>): JSONArray = JSONArray(values)

}
