package com.example.waterworld.transition

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.example.waterworld.TransitionMaskBindingKey
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import com.example.waterworld.WaterWorldRenderGraph
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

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
    val orbDissolveMask: ByteArray,
    val drawBindingCount: Int,
    val environmentKeepIds: List<String>,
    val captureStartNs: Long,
    val captureEndNs: Long,
) {
    /** 50 regular masks plus the 32 spatial CoreVolume slices. */
    val sourceMaskCount: Int get() = masks.size + coreVolumeSliceCount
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

    fun capture(
        bindings: List<TransitionMaskBindingKey>,
        specs: List<TransitionSourceGroupSpec>,
        snapshot: WaterWorldDynamicFrameSnapshot,
        outputDirectory: File,
        sphereCenterPx: FloatArray,
        sphereInnerRadiusPx: Float,
        capture: (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
    ): TransitionSourceCaptureBundle {
        require(snapshot.staticReferenceMode && snapshot.globalTimeSeconds == 0.0)
        require(sphereCenterPx.size == 2 && sphereInnerRadiusPx > 0f)
        TransitionRuntimeContract.audit(specs, bindings)
        val started = System.nanoTime()
        val maskDirectory = File(outputDirectory, "source_masks")
        check(maskDirectory.mkdirs() || maskDirectory.isDirectory)
        val byId = bindings.associateBy { it.objectId }
        val records = ArrayList<JSONObject>(82)
        val sourceGroups = ArrayList<TransitionSourceGroup>(38)
        val dissolveMask = ByteArray(PIXELS)
        val residentMasks = linkedMapOf<String, ByteArray>()
        val residentSegmentIds = linkedMapOf<String, MutableList<String>>()
        val coreSlices = ArrayList<JSONObject>(32)
        val waterVolumePoints = ArrayList<FloatArray>(32)
        val volumeSliceCoverage = IntArray(32)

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
            )
            val result = capture(request)
            check(result.status == "CAPTURED" && result.fboComplete == true && result.glError == "GL_NO_ERROR") {
                "SOURCE_MASK_CAPTURE_FAILED:$captureId:${result.detail ?: result.status}:${result.glError}"
            }
            val bytes = checkNotNull(result.maskPixelsTopLeft) { "SOURCE_MASK_PIXELS_MISSING:$captureId" }
            check(bytes.size == width * height && file.isFile && file.length() > 0L) {
                "SOURCE_MASK_FILE_INVALID:$captureId"
            }
            val record = result.toJson()
                .put("sourceTransform", binding?.modelMatrix?.let(::floatJson) ?: JSONObject.NULL)
                .put("meshPath", binding?.meshPath ?: "CORE_VOLUME_3D")
                .put("sourceTexturePath", binding?.texturePath ?: JSONObject.NULL)
                .put("sourceTextureSha256", binding?.textureSha256 ?: JSONObject.NULL)
                .put("outputPath", "source_masks/${file.name}")
            records += record
            return result to bytes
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
                    TransitionSourceRegistry.maxUnion(dissolveMask, pixels)
                    sourceGroups += TransitionSourceGroup(
                        spec, analysis.samplePoints, analysis.coveragePixelCount,
                        analysis.bounds, binding.modelMatrix, binding.textureSha256,
                        colorFor(binding), type.name,
                    )
                    records.last().put("sourceBounds", boundsJson(analysis.bounds))
                        .put("samplePointCount", analysis.samplePoints.size / TransitionSourceGroup.POINT_FLOATS)
                    check(result.nonzeroPixelCount > 0) { "EMPTY_SOURCE_MASK:${spec.sourceObjectId}" }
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
                    val coverageType = TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK
                    val (coverageResult, coveragePixels) = captureOne(
                        binding, binding.objectId, binding.passId, coverageType,
                        "source-${binding.objectId}-coverage", "${binding.objectId}__render_coverage.png",
                    )
                    check(coverageResult.nonzeroPixelCount > 0) { "EMPTY_FISH_RENDER_COVERAGE:${binding.objectId}" }
                    TransitionSourceRegistry.maxUnion(dissolveMask, coveragePixels)
                    sourceGroups += TransitionSourceGroup(
                        spec, alphaAnalysis.samplePoints, alphaAnalysis.coveragePixelCount,
                        alphaAnalysis.bounds, binding.modelMatrix, binding.textureSha256,
                        colorFor(binding), alphaType.name,
                    )
                    records[records.lastIndex - 1].put("sourceBounds", boundsJson(alphaAnalysis.bounds))
                        .put("samplePointCount", alphaAnalysis.samplePoints.size / TransitionSourceGroup.POINT_FLOATS)
                    records.last().put("sourceBounds", boundsJson(TransitionSourceRegistry.analyzeMask(
                        coveragePixels, WIDTH, WIDTH, spec.deterministicSeed xor -7046029254386353131L,
                    ).bounds))
                }
                TransitionSourceCategory.RESIDENT -> {
                    val union = ByteArray(PIXELS)
                    val groupBounds = ArrayList<TransitionMaskBounds>(spec.sourceObjectIds.size)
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
                        records.last().put("parentResidentId", spec.sourceObjectId)
                            .put("sourceBounds", boundsJson(analysis.bounds))
                            .put("samplePointCount", analysis.samplePoints.size / TransitionSourceGroup.POINT_FLOATS)
                        TransitionSourceRegistry.maxUnion(union, pixels)
                        TransitionSourceRegistry.maxUnion(dissolveMask, pixels)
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
                    residentMasks[spec.sourceObjectId] = union
                    residentSegmentIds[spec.sourceObjectId] = spec.sourceObjectIds.toMutableList()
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
                    )
                    val finalRecord = JSONObject(unionJson.toString())
                        .put("combinedInputBounds", boundsJson(combinedBounds))
                        .put("particleGroupId", spec.particleGroupId)
                    File(outputDirectory, "resident_union_${spec.sourceObjectId}.json").writeText(finalRecord.toString(2))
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
                val x = mapped[input].toInt().coerceIn(0, WIDTH - 1)
                val y = mapped[input + 1].toInt().coerceIn(0, WIDTH - 1)
                val idx = y * WIDTH + x
                val value = (pixels[((analysis.samplePoints[input + 1] - 0.5f).toInt().coerceIn(0, 255)) * 256 +
                    (analysis.samplePoints[input].toInt().coerceIn(0, 255))].toInt() and 0xff).toByte()
                if ((value.toInt() and 0xff) > (dissolveMask[idx].toInt() and 0xff)) dissolveMask[idx] = value
            }
            if (mapped.isNotEmpty()) waterVolumePoints += mapped
            coreSlices += result.toJson()
                .put("sourceObjectId", CORE_VOLUME_OBJECT_ID)
                .put("sliceIndex", sliceIndex)
                .put("sliceSemantics", "SPATIAL_Z_SLICE_NOT_TIME_FRAME")
                .put("effectiveDensityPixelCount", analysis.nonzeroPixelCount)
                .put("samplePointCount", analysis.sampleCount)
                .put("localBounds", boundsJson(analysis.bounds))
                .put("zNormalized", (sliceIndex + 0.5) / 32.0)
                .put("outputPath", "source_masks/core_volume_z${sliceIndex.toString().padStart(2, '0')}.png")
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
        )

        val unions = residentMasks.map { (residentId, pixels) ->
            val file = File(maskDirectory, "${residentId}__group_union.png")
            val analysis = TransitionSourceRegistry.analyzeMask(pixels, WIDTH, WIDTH, residentId.hashCode().toLong())
            TransitionResidentUnion(
                residentId = residentId,
                segmentIds = residentSegmentIds.getValue(residentId),
                outputPath = "source_masks/${file.name}",
                sha256 = sha256(file),
                pixelDifferenceCount = 0,
                nonzeroPixelCount = analysis.nonzeroPixelCount,
                bounds = analysis.bounds,
            )
        }.sortedBy { it.residentId }

        writeManifest(outputDirectory, bindings, specs, sourceGroups, records, coreSlices, unions, volumeSliceCoverage)
        val ended = System.nanoTime()
        return TransitionSourceCaptureBundle(
            groups = sourceGroups,
            masks = records,
            coreVolumeSlices = coreSlices,
            residentUnions = unions,
            orbDissolveMask = dissolveMask,
            drawBindingCount = bindings.size,
            environmentKeepIds = TransitionRuntimeContract.environmentKeepIds(bindings),
            captureStartNs = started,
            captureEndNs = ended,
        )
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
                .put("coreVolumeSliceCounts", JSONArray(group.volumeSliceCounts.toList())))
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
            .put("orbDissolveMask", "MAX_UNION_OF_REAL_CAPTURED_SOURCE_PIXELS")
        File(directory, "transition_source_registry.json").writeText(root.toString(2) + "\n")
        val captureRoot = JSONObject()
            .put("schemaVersion", 2)
            .put("captureMode", "ONE_TIME_T0_GPU_MASKS_PER_GL_CONTEXT")
            .put("drawBindingCount", bindings.size)
            .put("captureCount", records.size + slices.size)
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
