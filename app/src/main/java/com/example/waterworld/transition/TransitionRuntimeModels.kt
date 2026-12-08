package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskCaptureRequest
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

internal enum class TransitionSourceCategory { ORB_CORE, FISH, RESIDENT, ENVIRONMENT, CORE_VOLUME }

internal data class TransitionSourceGroupSpec(
    val particleGroupId: String,
    val sourceObjectId: String,
    val deterministicSeed: Long,
    val category: TransitionSourceCategory,
    val sourceObjectIds: List<String> = listOf(sourceObjectId),
)

internal data class TransitionMaskBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left + 1
    val height: Int get() = bottom - top + 1
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

/** A compact sample decoded from one transient GPU mask. `x/y` use the 1254px top-left canvas. */
internal data class TransitionSourcePoint(
    val x: Float,
    val y: Float,
    val z: Float = 0.5f,
    val density: Float = 1f,
)

internal data class TransitionMaskSummary(
    val width: Int,
    val height: Int,
    val nonzeroPixelCount: Long,
    val coveragePixelCount: Long,
    val bounds: TransitionMaskBounds,
    val samplePoints: FloatArray,
    val sha256: String,
    val outputPath: String,
    val maskType: String,
    val sourceObjectId: String,
    val passId: String,
    val sourceSha256: String?,
    val textureSha256: String?,
) {
    val sampleCount: Int get() = samplePoints.size / 4
}

internal data class TransitionSourceGroup(
    val spec: TransitionSourceGroupSpec,
    val sourcePoints: FloatArray,
    val coveragePixelCount: Long,
    val bounds: TransitionMaskBounds,
    val sourceTransform: List<Float>,
    val sourceTextureSha256: String?,
    val sourceColor: FloatArray,
    val maskType: String,
    val segmentIds: List<String> = emptyList(),
    val volumeSliceCounts: IntArray = IntArray(0),
    val objectSources: List<TransitionSourceObject> = emptyList(),
) {
    val sampleCount: Int get() = sourcePoints.size / POINT_FLOATS
    val centerX: Float get() = bounds.centerX
    val centerY: Float get() = bounds.centerY

    companion object {
        const val POINT_FLOATS = 4 // x, y, normalized z, density
    }
}

/** Source sample set retained below the 38 frozen groups so particles keep 46-object/volume lineage. */
internal data class TransitionSourceObject(
    val sourceObjectId: String,
    val sourceCategory: TransitionSourceCategory,
    val sourceGroupId: String,
    val sourceSegmentId: String?,
    val sourceMaskIds: List<String>,
    val maskType: String,
    val sourcePoints: FloatArray,
    val coveragePixelCount: Long,
    val bounds: TransitionMaskBounds,
    val sourceTransform: List<Float>,
    val sourceTextureSha256: String?,
    val deterministicSeed: Long,
    val sliceIndex: Int? = null,
    val renderOrder: Int = 0,
    val depthTest: Boolean = true,
    val depthWrite: Boolean = false,
    val blendMode: String = "ALPHA",
    val coordinateSpace: String = TransitionSourceRegistry.SCENE_CANVAS_COORDINATE_SPACE,
) {
    val sampleCount: Int get() = sourcePoints.size / TransitionSourceGroup.POINT_FLOATS
}

/** Coordinates in sourcePoints are already projected into the scene canvas; transforms are provenance only. */
internal class TransitionSourceAnchorException(
    val diagnostics: Map<String, Any?>,
    rejectionReason: String,
) : IllegalStateException("VISUAL_SOURCE_MASK_HAS_NO_VALID_INTERIOR_ANCHOR:$rejectionReason")

internal data class TransitionObjectDissolve(
    val sourceObjectId: String,
    val sourceGroupId: String,
    val sourceMaskId: String,
    val sourceSegmentId: String?,
    val objectIndex: Int,
    val renderOrder: Int,
    val depthTest: Boolean,
    val depthWrite: Boolean,
    val blendMode: String,
    val releaseStartMs: Float,
    val dissolveDurationMs: Float,
    val residualVisibility: Float = 0f,
    val frontDirectionX: Float = 1f,
    val frontDirectionY: Float = 0f,
    /** Authored silhouette retention curve (consumed on GPU through the object curve LUT). */
    val shapeRetentionCurve: AuthoredCurve? = null,
    /** Authored liquid release curve (consumed on CPU for particle release times and on GPU for the front). */
    val particleReleaseCurve: AuthoredCurve? = null,
    /** Row of this object inside the RG8 object curve LUT. */
    val curveRow: Int = -1,
) {
    /** True when both authored curves are attached and can drive production dissolve. */
    val hasAuthoredCurves: Boolean get() = shapeRetentionCurve != null && particleReleaseCurve != null && curveRow >= 0

    fun shapeRetentionAt(localT: Float): Float = shapeRetentionCurve?.sample(localT) ?: 1f

    fun particleReleaseAt(localT: Float): Float = particleReleaseCurve?.sample(localT) ?: localT.coerceIn(0f, 1f)
}

internal data class TransitionParticleLineage(
    val sourceObjectId: String,
    val sourceGroupId: String,
    val sourceSegmentId: String?,
    val sourceMaskId: String,
    val sourceSampleIndex: Int,
    val sourceSampleCount: Int,
    val sourceX: Float,
    val sourceY: Float,
    val sourceZ: Float,
    val targetGlyphX: Float,
    val targetGlyphY: Float,
    val deterministicSeed: Long,
    val sourceSliceIndex: Int? = null,
    val releaseTimeMs: Float = 0f,
    val authoredPathId: String? = null,
    val targetStrokeId: String? = null,
)

internal data class TransitionEnergyStream(
    val streamId: String,
    val sourceGroupId: String,
    val sourceObjectId: String,
    val sourceSegmentIds: List<String>,
    val deterministicSeed: Long,
    val sourceBounds: TransitionMaskBounds,
    val sourcePositionX: Float,
    val sourcePositionY: Float,
    val controlPointAX: Float,
    val controlPointAY: Float,
    val controlPointBX: Float,
    val controlPointBY: Float,
    val targetGlyphRange: FloatArray,
    val releaseStartMs: Float,
    val travelDurationMs: Float,
    val flowWidth: Float,
    val flowOpacity: Float,
    val sourceColor: FloatArray,
    val authoredPathId: String? = null,
    /** Dynamic scene-pixel polyline warped to this attempt's captured source and glyph target. */
    val authoredCenterlinePx: FloatArray = FloatArray(0),
    val authoredWidthProfilePx: FloatArray = FloatArray(0),
    val authoredOpacityProfile: FloatArray = FloatArray(0),
    val authoredColorProfile: FloatArray = FloatArray(0),
    val authoredPhaseVisibility: FloatArray = FloatArray(0),
    val authoredDepthOrder: Int = 0,
    val frontStartMs: Float = releaseStartMs,
    val frontEndMs: Float = releaseStartMs + travelDurationMs,
)

internal data class TransitionParticleBufferData(
    val vertexFloats: FloatArray,
    val particleCount: Int,
    val particleCountByGroup: Map<String, Int>,
    val streams: List<TransitionEnergyStream>,
    val seed: Long,
    val targetRect: OrbGlyphParticleData.TargetRect,
    val particleLineage: List<TransitionParticleLineage> = emptyList(),
    val objectDissolves: List<TransitionObjectDissolve> = emptyList(),
) {
    init {
        require(particleCount > 0)
        require(vertexFloats.size == particleCount * FLOATS_PER_PARTICLE)
        require(particleCountByGroup.values.sum() == particleCount)
        require(particleCountByGroup.values.all { it >= TransitionSourceRegistry.MIN_PARTICLES_PER_GROUP })
        require(streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT)
        require(particleLineage.isEmpty() || particleLineage.size == particleCount)
        require(objectDissolves.isEmpty() || objectDissolves.size == 46)
    }

    companion object {
        const val FLOATS_PER_PARTICLE = 20
        const val STRIDE_BYTES = FLOATS_PER_PARTICLE * 4
    }
}

/** Pure helpers used by the GL-thread capture path and Robolectric tests. */
internal object TransitionSourceRegistry {
    const val CANVAS_SIZE = 1254
    const val INITIAL_PARTICLE_BUDGET = 32768
    const val MIN_PARTICLES_PER_GROUP = 32
    const val PARTICLE_GROUP_COUNT = 38
    const val MAX_SAMPLES_PER_MASK = 4096
    const val SCENE_CANVAS_COORDINATE_SPACE = "SCENE_CANVAS_TOP_LEFT_PIXELS"
    const val MAPPED_VOLUME_COORDINATE_SPACE = "SCENE_CANVAS_TOP_LEFT_PIXELS_AFTER_VOLUME_MAPPING"

    data class MaskAnalysis(
        val nonzeroPixelCount: Long,
        val coveragePixelCount: Long,
        val bounds: TransitionMaskBounds,
        /** Packed `x,y,z,density` floats. */
        val samplePoints: FloatArray,
    ) {
        val sampleCount: Int get() = samplePoints.size / TransitionSourceGroup.POINT_FLOATS
    }

    fun analyzeMask(
        pixelsTopLeft: ByteArray,
        width: Int,
        height: Int,
        seed: Long,
        maxSamples: Int = MAX_SAMPLES_PER_MASK,
        zIndex: Int? = null,
    ): MaskAnalysis {
        require(width > 0 && height > 0 && pixelsTopLeft.size == width * height)
        require(maxSamples > 0)
        val samples = FloatArray(maxSamples * TransitionSourceGroup.POINT_FLOATS)
        var sampleCount = 0
        var seen = 0L
        var nonzero = 0L
        var covered = 0L
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        val random = Random(seed)
        for (index in pixelsTopLeft.indices) {
            val intensity = pixelsTopLeft[index].toInt() and 0xff
            if (intensity == 0) continue
            val x = index % width
            val y = index / width
            nonzero++
            if (intensity >= 128) covered++
            minX = min(minX, x)
            minY = min(minY, y)
            maxX = max(maxX, x)
            maxY = max(maxY, y)
            val slot = if (sampleCount < maxSamples) {
                sampleCount++
                sampleCount - 1
            } else {
                val candidate = random.nextLong(seen + 1L)
                if (candidate >= maxSamples) {
                    seen++
                    continue
                }
                candidate.toInt()
            }
            val base = slot * TransitionSourceGroup.POINT_FLOATS
            samples[base] = x + 0.5f
            samples[base + 1] = y + 0.5f
            samples[base + 2] = zIndex?.let { (it + 0.5f) / 32f } ?: 0.5f
            samples[base + 3] = intensity / 255f
            seen++
        }
        require(nonzero > 0L && maxX >= minX && maxY >= minY) { "GPU source mask is empty" }
        return MaskAnalysis(
            nonzeroPixelCount = nonzero,
            coveragePixelCount = covered,
            bounds = TransitionMaskBounds(minX, minY, maxX, maxY),
            samplePoints = if (sampleCount * TransitionSourceGroup.POINT_FLOATS == samples.size) {
                samples
            } else {
                samples.copyOf(sampleCount * TransitionSourceGroup.POINT_FLOATS)
            },
        )
    }

    fun maxUnion(target: ByteArray, incoming: ByteArray) {
        require(target.size == incoming.size)
        for (i in target.indices) {
            if ((incoming[i].toInt() and 0xff) > (target[i].toInt() and 0xff)) target[i] = incoming[i]
        }
    }

    fun allocateParticleCounts(
        groups: List<TransitionSourceGroup>,
        totalBudget: Int = INITIAL_PARTICLE_BUDGET,
        minimumPerGroup: Int = MIN_PARTICLES_PER_GROUP,
    ): Map<String, Int> {
        require(groups.size == PARTICLE_GROUP_COUNT) { "Expected 38 particle groups, got ${groups.size}" }
        require(totalBudget >= groups.size * minimumPerGroup)
        require(groups.map { it.spec.particleGroupId }.distinct().size == groups.size)
        val remaining = totalBudget - groups.size * minimumPerGroup
        val weights = groups.map { max(1L, it.coveragePixelCount) }
        val sumWeight = weights.sum().toDouble()
        val exact = weights.map { remaining * it / sumWeight }
        val counts = IntArray(groups.size) { minimumPerGroup + floor(exact[it]).toInt() }
        var left = totalBudget - counts.sum()
        exact.indices.sortedByDescending { exact[it] - floor(exact[it]) }.forEach { index ->
            if (left > 0) {
                counts[index]++
                left--
            }
        }
        return groups.indices.associate { groups[it].spec.particleGroupId to counts[it] }
    }

    fun buildParticleBuffer(
        groups: List<TransitionSourceGroup>,
        strokeSamples: FloatArray,
        fillSamples: FloatArray,
        seed: Long,
        canvasSize: Float = CANVAS_SIZE.toFloat(),
        budget: Int = INITIAL_PARTICLE_BUDGET,
        targetRect: OrbGlyphParticleData.TargetRect,
        visualResources: OrbGlyphVisualExecutionResources? = null,
        glyphStrokeProgressMap: ByteArray? = null,
        glyphMaskWidth: Int = 0,
        glyphMaskHeight: Int = 0,
    ): TransitionParticleBufferData {
        require(strokeSamples.isNotEmpty() && strokeSamples.size % 2 == 0)
        require(fillSamples.isNotEmpty() && fillSamples.size % 2 == 0)
        require(groups.size == PARTICLE_GROUP_COUNT)
        val counts = allocateParticleCounts(groups, budget)
        val floats = FloatArray(budget * TransitionParticleBufferData.FLOATS_PER_PARTICLE)
        val streams = ArrayList<TransitionEnergyStream>(groups.size)
        val lineage = ArrayList<TransitionParticleLineage>(budget)
        val objectDissolves = ArrayList<TransitionObjectDissolve>(46)
        val hasSourceObjectLineage = groups.all { it.objectSources.isNotEmpty() }
        val dissolveIndexById = LinkedHashMap<String, Int>()
        val sortedStroke = sortSampleIndices(strokeSamples)
        val sortedFill = sortSampleIndices(fillSamples)
        val totalGroups = groups.size
        var particleBase = 0
        groups.forEachIndexed { groupIndex, group ->
            require(group.sampleCount > 0) { "No sampled source pixels for ${group.spec.particleGroupId}" }
            val rng = Random(group.spec.deterministicSeed xor seed)
            val count = counts.getValue(group.spec.particleGroupId)
            val strokeIndices = partitionIndices(sortedStroke, groupIndex, totalGroups)
            val fillIndices = partitionIndices(sortedFill, groupIndex, totalGroups)
            val targetRange = targetRange(fillSamples, fillIndices)
            val targetCenterX = (targetRange[0] + targetRange[2]) * 0.5f * canvasSize
            val targetCenterY = (targetRange[1] + targetRange[3]) * 0.5f * canvasSize
            val visualBinding = visualResources?.bindingsByGroupId?.get(group.spec.particleGroupId)
            require(visualResources == null || visualBinding != null) {
                "VISUAL_SOURCE_GROUP_BINDING_MISSING:${group.spec.particleGroupId}"
            }
            val authoredPath = visualBinding?.let { visualResources?.pathsById?.get(it.pathId) }
            require(visualBinding == null || authoredPath != null) { "VISUAL_AUTHORED_PATH_MISSING:${visualBinding?.pathId}" }
            val boundSources = if (visualBinding == null) group.objectSources else {
                val byId = group.objectSources.associateBy { it.sourceObjectId }
                visualBinding.sourceObjectIds.map { sourceId ->
                    byId[sourceId] ?: error("VISUAL_BOUND_SOURCE_OBJECT_MISSING:${group.spec.particleGroupId}:$sourceId")
                }
            }
            require(boundSources.all { it.sourceGroupId == group.spec.particleGroupId }) {
                "SOURCE_OBJECT_GROUP_ID_MISMATCH:${group.spec.particleGroupId}:${boundSources.map { it.sourceGroupId }.distinct()}"
            }
            val liveAnchor = if (authoredPath != null && visualBinding != null) {
                findLiveMaskAnchor(boundSources, authoredPath.entryAnchor, canvasSize)
            } else null
            val sourceCenterX = liveAnchor?.x ?: group.centerX
            val sourceCenterY = liveAnchor?.y ?: group.centerY
            val dx = targetCenterX - sourceCenterX
            val dy = targetCenterY - sourceCenterY
            val distance = hypot(dx, dy).coerceAtLeast(1f)
            val normalX = -dy / distance
            val normalY = dx / distance
            val canvasScale = canvasSize / (visualResources?.let { OrbGlyphVisualExecutionResources.CANVAS_SIZE } ?: CANVAS_SIZE.toFloat())
            val dynamicPath = if (authoredPath != null && visualBinding != null && liveAnchor != null) {
                val startX = authoredPath.entryAnchor[0] * canvasScale
                val startY = authoredPath.entryAnchor[1] * canvasScale
                val endX = authoredPath.targetAnchor[0] * canvasScale
                val endY = authoredPath.targetAnchor[1] * canvasScale
                val sourceShiftX = liveAnchor.x - startX
                val sourceShiftY = liveAnchor.y - startY
                val targetShiftX = targetCenterX - endX
                val targetShiftY = targetCenterY - endY
                FloatArray(authoredPath.centerlinePx.size) { index ->
                    val pointIndex = index / 2
                    val t = pointIndex.toFloat() / (authoredPath.sampleCount - 1).coerceAtLeast(1)
                    val axisShift = if (index % 2 == 0) {
                        sourceShiftX * (1f - t) + targetShiftX * t
                    } else sourceShiftY * (1f - t) + targetShiftY * t
                    authoredPath.centerlinePx[index] * canvasScale + axisShift
                }
            } else null
            val routePointA = dynamicPath?.let { samplePolyline(it, 0.34f) }
            val routePointB = dynamicPath?.let { samplePolyline(it, 0.68f) }
            val cax = routePointA?.get(0) ?: (sourceCenterX + dx * 0.33f + normalX * 72f)
            val cay = routePointA?.get(1) ?: (sourceCenterY + dy * 0.33f + normalY * 72f)
            val cbx = routePointB?.get(0) ?: (sourceCenterX + dx * 0.67f + normalX * 34f)
            val cby = routePointB?.get(1) ?: (sourceCenterY + dy * 0.67f + normalY * 34f)
            val releaseMs: Float = visualBinding?.releaseStartMs
                ?: (OrbGlyphTransitionController.KeyframeId.KF02.timeMs + rng.nextInt(0, 401)).toFloat()
            val travelMs = visualBinding?.let { (it.travelStartMs + it.travelEndMs) * 0.5f }
                ?: (500f + rng.nextFloat() * 600f)
            val width = authoredPath?.sampleWidth(0.5f)?.times(canvasScale)?.coerceAtLeast(1f)
                ?: (1.2f + rng.nextFloat() * 2.6f)
            val opacity = authoredPath?.sampleOpacity(0.5f) ?: (0.52f + rng.nextFloat() * 0.42f)
            val stream = TransitionEnergyStream(
                streamId = "energy:${group.spec.particleGroupId}",
                sourceGroupId = group.spec.particleGroupId,
                sourceObjectId = group.spec.sourceObjectId,
                sourceSegmentIds = group.segmentIds,
                deterministicSeed = group.spec.deterministicSeed,
                sourceBounds = group.bounds,
                sourcePositionX = sourceCenterX,
                sourcePositionY = sourceCenterY,
                controlPointAX = cax,
                controlPointAY = cay,
                controlPointBX = cbx,
                controlPointBY = cby,
                targetGlyphRange = targetRange,
                releaseStartMs = releaseMs,
                travelDurationMs = travelMs,
                flowWidth = width,
                flowOpacity = opacity,
                sourceColor = group.sourceColor.copyOf(3),
                authoredPathId = authoredPath?.streamId,
                authoredCenterlinePx = dynamicPath ?: FloatArray(0),
                authoredWidthProfilePx = authoredPath?.widthProfilePx?.map { it * canvasScale }?.toFloatArray() ?: FloatArray(0),
                authoredOpacityProfile = authoredPath?.opacityProfile?.copyOf() ?: FloatArray(0),
                authoredColorProfile = authoredPath?.colorProfile?.copyOf() ?: FloatArray(0),
                authoredPhaseVisibility = authoredPath?.phaseVisibility?.copyOf() ?: FloatArray(0),
                authoredDepthOrder = authoredPath?.depthOrder ?: 0,
                frontStartMs = authoredPath?.releaseStartMs ?: releaseMs,
                frontEndMs = authoredPath?.releaseEndMs ?: (releaseMs + travelMs),
            )
            streams += stream
            val objectSources = if (group.objectSources.isNotEmpty()) group.objectSources else listOf(
                TransitionSourceObject(
                    sourceObjectId = group.spec.sourceObjectId,
                    sourceCategory = group.spec.category,
                    sourceGroupId = group.spec.particleGroupId,
                    sourceSegmentId = null,
                    sourceMaskIds = listOf(group.spec.particleGroupId),
                    maskType = group.maskType,
                    sourcePoints = group.sourcePoints,
                    coveragePixelCount = group.coveragePixelCount,
                    bounds = group.bounds,
                    sourceTransform = group.sourceTransform,
                    sourceTextureSha256 = group.sourceTextureSha256,
                    deterministicSeed = group.spec.deterministicSeed,
                )
            )
            if (visualResources != null) {
                val capturedObjectIds = objectSources.asSequence()
                    .filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }
                    .map { it.sourceObjectId }.toSet()
                require(capturedObjectIds == group.spec.sourceObjectIds.toSet()) {
                    "SOURCE_OBJECT_SET_MISMATCH:${group.spec.particleGroupId}:expected=${group.spec.sourceObjectIds.sorted()}:actual=${capturedObjectIds.sorted()}"
                }
                objectSources.forEach { source ->
                    require(source.sourceGroupId == group.spec.particleGroupId) {
                        "SOURCE_OBJECT_GROUP_ID_MISMATCH:${group.spec.particleGroupId}:${source.sourceObjectId}:${source.sourceGroupId}"
                    }
                    val entry = floatArrayOf(
                        source.bounds.centerX.coerceIn(0f, canvasSize - 0.001f),
                        source.bounds.centerY.coerceIn(0f, canvasSize - 0.001f),
                    )
                    findLiveMaskAnchor(listOf(source), entry, canvasSize)
                }
            }
            val subCounts = allocateObjectParticleCounts(objectSources, count)
            var groupParticleOffset = 0
            objectSources.forEachIndexed { sourceIndex, source ->
                require(source.sampleCount > 0) { "No sample lineage for ${source.sourceObjectId}/${source.sourceMaskIds}" }
                require(source.sourceMaskIds.isNotEmpty() && source.sourceMaskIds.all(String::isNotBlank)) {
                    "Missing source mask identity for ${source.sourceObjectId}"
                }
                val behavior = if (source.sourceCategory == TransitionSourceCategory.CORE_VOLUME) null
                else visualResources?.objectBehaviorById?.get(source.sourceObjectId)
                require(visualResources == null || source.sourceCategory == TransitionSourceCategory.CORE_VOLUME || behavior != null) {
                    "VISUAL_OBJECT_BEHAVIOR_MISSING:${source.sourceObjectId}"
                }
                val behaviorGroup = behavior?.sourceGroupId?.let { visualResources?.bindingsByGroupId?.get(it) }
                require(behavior == null || behaviorGroup?.sourceObjectIds?.contains(source.sourceObjectId) == true) {
                    "VISUAL_OBJECT_SOURCE_BINDING_MISMATCH:${source.sourceObjectId}:${behavior?.sourceGroupId}"
                }
                val frontDirection = behavior?.let { resolveFrontDirection(it.dissolveFrontDirection, dynamicPath) }
                if (hasSourceObjectLineage && source.sourceCategory != TransitionSourceCategory.CORE_VOLUME) {
                    val objectIndex = dissolveIndexById.getOrPut(source.sourceObjectId) { dissolveIndexById.size }
                    objectDissolves += TransitionObjectDissolve(
                        sourceObjectId = source.sourceObjectId,
                        sourceGroupId = source.sourceGroupId,
                        sourceMaskId = source.sourceMaskIds.first(),
                        sourceSegmentId = source.sourceSegmentId,
                        objectIndex = objectIndex,
                        renderOrder = source.renderOrder,
                        depthTest = source.depthTest,
                        depthWrite = source.depthWrite,
                        blendMode = source.blendMode,
                        releaseStartMs = behavior?.releaseStartMs ?: releaseMs.toFloat(),
                        dissolveDurationMs = behavior?.let { it.releaseEndMs - it.releaseStartMs } ?: 420f,
                        residualVisibility = behavior?.residualVisibility ?: 0f,
                        frontDirectionX = frontDirection?.get(0) ?: 1f,
                        frontDirectionY = frontDirection?.get(1) ?: 0f,
                        shapeRetentionCurve = behavior?.shapeRetentionCurve,
                        particleReleaseCurve = behavior?.particleReleaseCurve,
                        curveRow = behavior?.let { visualResources?.objectCurveRow(it.objectId) } ?: -1,
                    )
                }
                val objectRng = Random(group.spec.deterministicSeed xor seed xor (sourceIndex.toLong() * -7046029254386353131L))
                repeat(subCounts[sourceIndex]) {
                    val sourceSampleIndex = objectRng.nextInt(source.sampleCount)
                    val srcIndex = sourceSampleIndex * TransitionSourceGroup.POINT_FLOATS
                    val sourceX = source.sourcePoints[srcIndex]
                    val sourceY = source.sourcePoints[srcIndex + 1]
                    val sourceZ = source.sourcePoints[srcIndex + 2]
                    val density = source.sourcePoints[srcIndex + 3]
                    val particleReleaseMs = behavior?.let {
                        timeAtDissolveFront(sourceX, sourceY, source.bounds, frontDirection ?: floatArrayOf(1f, 0f), it, releaseMs)
                    } ?: releaseMs
                    val strokeSample = strokeIndices[objectRng.nextInt(strokeIndices.size)] * 2
                    val fillSample = fillIndices[objectRng.nextInt(fillIndices.size)] * 2
                    val seedValue = objectRng.nextFloat()
                    val particleOffset = (particleBase + groupParticleOffset++) * TransitionParticleBufferData.FLOATS_PER_PARTICLE
                    floats[particleOffset] = sourceX
                    floats[particleOffset + 1] = sourceY
                    floats[particleOffset + 2] = strokeSamples[strokeSample]
                    floats[particleOffset + 3] = strokeSamples[strokeSample + 1]
                    floats[particleOffset + 4] = fillSamples[fillSample]
                    floats[particleOffset + 5] = fillSamples[fillSample + 1]
                    floats[particleOffset + 6] = cax
                    floats[particleOffset + 7] = cay
                    floats[particleOffset + 8] = cbx
                    floats[particleOffset + 9] = cby
                    floats[particleOffset + 10] = seedValue
                    floats[particleOffset + 11] = particleReleaseMs
                    floats[particleOffset + 12] = travelMs
                    floats[particleOffset + 13] = width
                    floats[particleOffset + 14] = opacity
                    floats[particleOffset + 15] = group.sourceColor[0]
                    floats[particleOffset + 16] = group.sourceColor[1]
                    floats[particleOffset + 17] = group.sourceColor[2]
                    floats[particleOffset + 18] = sourceZ
                    floats[particleOffset + 19] = density
                    val fillX = fillSamples[fillSample]
                    val fillY = fillSamples[fillSample + 1]
                    lineage += TransitionParticleLineage(
                        sourceObjectId = source.sourceObjectId,
                        sourceGroupId = source.sourceGroupId,
                        sourceSegmentId = source.sourceSegmentId,
                        sourceMaskId = source.sourceMaskIds.first(),
                        sourceSampleIndex = sourceSampleIndex,
                        sourceSampleCount = source.sampleCount,
                        sourceX = sourceX,
                        sourceY = sourceY,
                        sourceZ = sourceZ,
                        targetGlyphX = targetRect.left + fillX * targetRect.width,
                        targetGlyphY = targetRect.top + fillY * targetRect.height,
                        deterministicSeed = source.deterministicSeed,
                        sourceSliceIndex = source.sliceIndex,
                        releaseTimeMs = particleReleaseMs,
                        authoredPathId = visualBinding?.pathId,
                        targetStrokeId = authoredStrokeForSample(
                            fillX, fillY, glyphStrokeProgressMap, glyphMaskWidth, glyphMaskHeight, visualResources,
                        ),
                    )
                }
            }
            check(groupParticleOffset == count) { "SOURCE_GROUP_PARTICLE_COUNT_MISMATCH:${group.spec.particleGroupId}" }
            particleBase += count
        }
        check(lineage.size == budget) { "SOURCE_LINEAGE_COUNT_MISMATCH:${lineage.size}/$budget" }
        if (hasSourceObjectLineage) {
            check(objectDissolves.size == 46 && dissolveIndexById.size == 46) {
                "DISSOLVE_OBJECT_COUNT_MISMATCH:${objectDissolves.size}/${dissolveIndexById.size}"
            }
        }
        return TransitionParticleBufferData(
            vertexFloats = floats,
            particleCount = budget,
            particleCountByGroup = counts,
            streams = streams,
            seed = seed,
            targetRect = targetRect,
            particleLineage = lineage,
            objectDissolves = if (hasSourceObjectLineage) objectDissolves else emptyList(),
        )
    }

    internal data class LiveMaskAnchor(val x: Float, val y: Float)

    /** Selects an actual captured, nontransparent scene-canvas point inside the bound object mask. */
    internal fun findLiveMaskAnchor(
        sources: List<TransitionSourceObject>,
        authoredEntry: FloatArray,
        canvasSize: Float,
    ): LiveMaskAnchor {
        fun fail(reason: String): Nothing = throw TransitionSourceAnchorException(
            anchorDiagnostics(sources, reason), reason,
        )

        if (sources.isEmpty()) fail("SOURCE_OBJECT_SET_EMPTY")
        if (authoredEntry.size != 2 || !canvasSize.isFinite() || canvasSize <= 0f ||
            authoredEntry.any { !it.isFinite() || it < 0f || it > OrbGlyphVisualExecutionResources.CANVAS_SIZE }
        ) fail("AUTHORED_ENTRY_OR_CANVAS_INVALID")

        val groupIds = sources.map { it.sourceGroupId }.distinct()
        if (groupIds.size != 1 || groupIds.single().isBlank()) fail("SOURCE_GROUP_ID_MISMATCH")
        if (sources.any { it.sourceObjectId.isBlank() } || sources.map { it.sourceObjectId }.distinct().size != sources.size) {
            fail("SOURCE_OBJECT_IDENTITY_MISMATCH")
        }

        val scale = canvasSize / OrbGlyphVisualExecutionResources.CANVAS_SIZE
        val expectedX = authoredEntry[0] * scale
        val expectedY = authoredEntry[1] * scale
        val highIntensityCandidates = ArrayList<AnchorCandidate>()
        val contributionCandidates = ArrayList<AnchorCandidate>()
        sources.forEach { source ->
            val rejection = sourceMaskRejection(source, canvasSize)
            if (rejection != null) fail(rejection)
            for (sampleIndex in 0 until source.sampleCount) {
                val offset = sampleIndex * TransitionSourceGroup.POINT_FLOATS
                val x = source.sourcePoints[offset]
                val y = source.sourcePoints[offset + 1]
                val z = source.sourcePoints[offset + 2]
                val density = source.sourcePoints[offset + 3]
                if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !density.isFinite()) {
                    fail("NON_FINITE_CAPTURE_SAMPLE:${source.sourceObjectId}:$sampleIndex")
                }
                if (density !in 0f..1f) fail("SAMPLE_INTENSITY_OUT_OF_RANGE:${source.sourceObjectId}:$sampleIndex")
                if (x < 0f || y < 0f || x >= canvasSize || y >= canvasSize || z !in 0f..1f) {
                    fail("SAMPLE_COORDINATE_OUT_OF_SCENE_BOUNDS:${source.sourceObjectId}:$sampleIndex")
                }
                val pixelX = floor(x).toInt()
                val pixelY = floor(y).toInt()
                if (pixelX !in source.bounds.left..source.bounds.right || pixelY !in source.bounds.top..source.bounds.bottom) {
                    fail("SAMPLE_COORDINATE_OUTSIDE_SOURCE_BOUNDS:${source.sourceObjectId}:$sampleIndex")
                }
                if (source.sourceCategory == TransitionSourceCategory.CORE_VOLUME) {
                    val expectedZ = ((source.sliceIndex ?: -1) + 0.5f) / CORE_VOLUME_SLICE_COUNT
                    if (source.sliceIndex !in 0 until CORE_VOLUME_SLICE_COUNT || abs(z - expectedZ) > VOLUME_Z_TOLERANCE) {
                        fail("CORE_VOLUME_SLICE_COORDINATE_MISMATCH:${source.sourceObjectId}:${source.sliceIndex}:$z")
                    }
                }
                if (density <= 0f) continue
                val distance = (x - expectedX) * (x - expectedX) + (y - expectedY) * (y - expectedY)
                val candidate = AnchorCandidate(source.sourceObjectId, sampleIndex, x, y, distance)
                contributionCandidates += candidate
                if (density >= HIGH_INTENSITY_ANCHOR_THRESHOLD) highIntensityCandidates += candidate
            }
        }
        val selected = (highIntensityCandidates.ifEmpty { contributionCandidates })
            .minWithOrNull(compareBy<AnchorCandidate> { it.distanceSquared }.thenBy { it.sourceObjectId }.thenBy { it.sampleIndex })
        return selected?.let { LiveMaskAnchor(it.x, it.y) } ?: fail("NO_NONZERO_CAPTURED_SAMPLE")
    }

    /** Checks mask identity/type against the owner and the exact coordinate space of its samples. */
    internal fun sourceMaskRejection(source: TransitionSourceObject, canvasSize: Float): String? {
        val captureType = runCatching { TransitionMaskCaptureRequest.MaskType.valueOf(source.maskType) }.getOrNull()
            ?: return "MASK_TYPE_UNKNOWN:${source.maskType}"
        if (source.sourceGroupId.isBlank() || source.sourceObjectId.isBlank()) return "SOURCE_IDENTITY_MISSING"
        if (source.sourceMaskIds.isEmpty() || source.sourceMaskIds.any(String::isBlank) || source.sourceMaskIds.distinct().size != source.sourceMaskIds.size) {
            return "VISUAL_SOURCE_MASK_IDENTITY_MISSING"
        }
        if (source.sourcePoints.size % TransitionSourceGroup.POINT_FLOATS != 0 || source.sampleCount == 0) {
            return "SOURCE_CAPTURE_SAMPLES_MISSING"
        }
        val identityValid = when (captureType) {
            TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK ->
                source.sourceCategory == TransitionSourceCategory.ORB_CORE &&
                    source.sourceMaskIds.contains("source-${source.sourceObjectId}-${captureType.name}")
            TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK -> when (source.sourceCategory) {
                TransitionSourceCategory.ORB_CORE -> source.sourceMaskIds.contains("source-${source.sourceObjectId}-${captureType.name}")
                TransitionSourceCategory.FISH -> source.sourceMaskIds.contains("source-${source.sourceObjectId}-coverage")
                else -> false
            }
            TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK ->
                source.sourceCategory == TransitionSourceCategory.FISH &&
                    source.sourceMaskIds.contains("source-${source.sourceObjectId}-alpha")
            TransitionMaskCaptureRequest.MaskType.RESIDENT_SEGMENT_MASK ->
                source.sourceCategory == TransitionSourceCategory.RESIDENT &&
                    source.sourceSegmentId == source.sourceObjectId &&
                    source.sourceMaskIds.contains("segment-${source.sourceObjectId}")
            TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE -> {
                val slice = source.sliceIndex
                source.sourceCategory == TransitionSourceCategory.CORE_VOLUME &&
                    source.sourceObjectId == "CoreVolume3D" && slice != null && slice in 0 until CORE_VOLUME_SLICE_COUNT &&
                    source.sourceMaskIds.contains("core-volume-z${slice.toString().padStart(2, '0')}")
            }
            TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK -> false
        }
        if (!identityValid) return "SOURCE_OBJECT_MASK_TYPE_IDENTITY_MISMATCH"
        val expectedCoordinateSpace = if (captureType == TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE) {
            MAPPED_VOLUME_COORDINATE_SPACE
        } else SCENE_CANVAS_COORDINATE_SPACE
        if (source.coordinateSpace != expectedCoordinateSpace) {
            return "SOURCE_COORDINATE_SPACE_MISMATCH:${source.coordinateSpace}:$expectedCoordinateSpace"
        }
        val maxPixel = kotlin.math.ceil(canvasSize).toInt() - 1
        if (source.bounds.left < 0 || source.bounds.top < 0 || source.bounds.right > maxPixel || source.bounds.bottom > maxPixel ||
            source.bounds.right < source.bounds.left || source.bounds.bottom < source.bounds.top
        ) return "SOURCE_BOUNDS_OUTSIDE_SCENE_COORDINATE_SPACE"
        return null
    }

    private data class AnchorCandidate(
        val sourceObjectId: String,
        val sampleIndex: Int,
        val x: Float,
        val y: Float,
        val distanceSquared: Float,
    )

    private fun anchorDiagnostics(sources: List<TransitionSourceObject>, rejectionReason: String): Map<String, Any?> {
        val densities = sources.flatMap { source ->
            (0 until source.sampleCount).mapNotNull { index ->
                val density = source.sourcePoints.getOrNull(index * TransitionSourceGroup.POINT_FLOATS + 3)
                density?.takeIf { it.isFinite() }
            }
        }
        val coordinateSpaces = sources.map { it.coordinateSpace }.distinct()
        return mapOf(
            "sourceGroupId" to sources.map { it.sourceGroupId }.distinct().joinToString(","),
            "sourceObjectId" to sources.map { it.sourceObjectId }.joinToString(","),
            "sourceMaskIds" to sources.flatMap { it.sourceMaskIds },
            "maskType" to sources.map { it.maskType }.distinct().joinToString(","),
            "sourceSampleCount" to sources.sumOf { it.sampleCount },
            "nonzeroSampleCount" to densities.count { it > 0f },
            "highIntensitySampleCount" to densities.count { it >= HIGH_INTENSITY_ANCHOR_THRESHOLD },
            "minSampleIntensity" to (densities.minOrNull()?.times(255f) ?: 0f),
            "maxSampleIntensity" to (densities.maxOrNull()?.times(255f) ?: 0f),
            "coordinateSpace" to coordinateSpaces.joinToString(","),
            "sourceBounds" to sources.map { source ->
                mapOf(
                    "sourceObjectId" to source.sourceObjectId,
                    "left" to source.bounds.left, "top" to source.bounds.top,
                    "right" to source.bounds.right, "bottom" to source.bounds.bottom,
                    "sliceIndex" to (source.sliceIndex ?: -1),
                )
            },
            "rejectionReason" to rejectionReason,
        )
    }

    internal fun timeAtDissolveFront(
        x: Float,
        y: Float,
        bounds: TransitionMaskBounds,
        direction: FloatArray,
        behavior: VisualObjectBehavior,
        bindingStartMs: Float,
    ): Float {
        val localDx = direction[0] * bounds.width
        val localDy = direction[1] * bounds.height
        val length = hypot(localDx, localDy).coerceAtLeast(1f)
        val dirX = localDx / length
        val dirY = localDy / length
        val u = ((x - bounds.left) / bounds.width).coerceIn(0f, 1f)
        val v = ((y - bounds.top) / bounds.height).coerceIn(0f, 1f)
        val range = (0.5f * (kotlin.math.abs(dirX) + kotlin.math.abs(dirY))).coerceAtLeast(0.001f)
        val projected = ((dirX * (u - 0.5f) + dirY * (v - 0.5f)) / (2f * range) + 0.5f).coerceIn(0f, 1f)
        val releasableFront = (1f - behavior.residualVisibility).coerceAtLeast(0.001f)
        val easedProgress = (projected / releasableFront).coerceIn(0f, 1f)
        // The authored particle release curve replaces the previous fixed inverse-smoothstep mapping:
        // a particle at normalized front position `easedProgress` is released when the curve first
        // reaches that value, so every object keeps its own authored release cadence.
        val t = behavior.particleReleaseCurve.inverse(easedProgress)
        val objectRelease = behavior.releaseStartMs + (behavior.releaseEndMs - behavior.releaseStartMs) * t
        return max(bindingStartMs, objectRelease)
    }

    private fun inverseSmoothstep(value: Float): Float {
        val target = value.coerceIn(0f, 1f)
        var low = 0f
        var high = 1f
        repeat(20) {
            val mid = (low + high) * 0.5f
            val smooth = mid * mid * (3f - 2f * mid)
            if (smooth < target) low = mid else high = mid
        }
        return (low + high) * 0.5f
    }

    private const val HIGH_INTENSITY_ANCHOR_THRESHOLD = 128f / 255f
    private const val CORE_VOLUME_SLICE_COUNT = 32
    private const val VOLUME_Z_TOLERANCE = 0.0001f

    private fun authoredStrokeForSample(
        x: Float,
        y: Float,
        progressMap: ByteArray?,
        width: Int,
        height: Int,
        visualResources: OrbGlyphVisualExecutionResources?,
    ): String? {
        if (progressMap == null || visualResources == null || width <= 0 || height <= 0 ||
            progressMap.size != width * height || x !in 0f..1f || y !in 0f..1f
        ) return null
        val index = (y * height).toInt().coerceIn(0, height - 1) * width + (x * width).toInt().coerceIn(0, width - 1)
        val progress = (progressMap[index].toInt() and 0xff) / 254f
        val order = (progress * OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT).toInt().coerceIn(0, OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT - 1) + 1
        return visualResources.crucianGlyphStrokes.firstOrNull { it.formationOrder == order }?.id
    }

    private fun samplePolyline(points: FloatArray, normalizedT: Float): FloatArray {
        require(points.size >= 4 && points.size % 2 == 0)
        val pointCount = points.size / 2
        val indexF = normalizedT.coerceIn(0f, 1f) * (pointCount - 1)
        val first = indexF.toInt().coerceIn(0, pointCount - 1)
        val second = (first + 1).coerceAtMost(pointCount - 1)
        val fraction = indexF - first
        return floatArrayOf(
            points[first * 2] + (points[second * 2] - points[first * 2]) * fraction,
            points[first * 2 + 1] + (points[second * 2 + 1] - points[first * 2 + 1]) * fraction,
        )
    }

    internal fun resolveFrontDirection(direction: String, path: FloatArray?): FloatArray {
        val tangent = if (path != null && path.size >= 4) {
            val dx = path[2] - path[0]
            val dy = path[3] - path[1]
            val length = hypot(dx, dy).coerceAtLeast(1f)
            floatArrayOf(dx / length, dy / length)
        } else floatArrayOf(1f, 0f)
        val vector = when (direction) {
            "TOP_LEFT_TO_LOWER_RIGHT_CURVED_TEARDOWN" -> floatArrayOf(1f, 1f)
            "TAIL_TO_HEAD_WAVE_KEEP_SILHOUETTE_THROUGH_KF03",
            "ALONG_TANGENT_AND_REFORM_AS_STREAM",
            "FOLLOW_LEAF_TANGENT_TOWARD_NEAREST_STREAM",
            "SURFACE_TO_STREAM_RADIAL_RELEASE",
            "WIDE_OUTWARD_AND_DOWNSTREAM",
            "DOWNSTREAM_DIMMING" -> tangent
            "UPWARD_DRIFT_THEN_GLYPH_SIDE_ORBIT" -> floatArrayOf(0f, -1f)
            else -> error("VISUAL_DISSOLVE_DIRECTION_UNKNOWN:$direction")
        }
        val length = hypot(vector[0], vector[1]).coerceAtLeast(1f)
        return floatArrayOf(vector[0] / length, vector[1] / length)
    }

    private fun sortSampleIndices(samples: FloatArray): IntArray {
        val n = samples.size / 2
        return (0 until n).sortedWith(compareBy<Int> { samples[it * 2] }.thenBy { samples[it * 2 + 1] }.thenBy { it }).toIntArray()
    }

    private fun allocateObjectParticleCounts(sources: List<TransitionSourceObject>, total: Int): IntArray {
        require(sources.isNotEmpty() && total >= sources.size)
        val remaining = total - sources.size
        val weights = sources.map { max(1L, it.coveragePixelCount) }
        val weightSum = weights.sum().toDouble()
        val exact = weights.map { remaining * it / weightSum }
        val counts = IntArray(sources.size) { 1 + floor(exact[it]).toInt() }
        var left = total - counts.sum()
        exact.indices.sortedByDescending { exact[it] - floor(exact[it]) }.forEach { index ->
            if (left > 0) {
                counts[index]++
                left--
            }
        }
        check(counts.sum() == total && counts.all { it > 0 })
        return counts
    }

    private fun partitionIndices(sorted: IntArray, groupIndex: Int, groupCount: Int): IntArray {
        val start = groupIndex * sorted.size / groupCount
        val end = ((groupIndex + 1) * sorted.size / groupCount).coerceAtLeast(start + 1).coerceAtMost(sorted.size)
        if (start >= end) return sorted
        return sorted.copyOfRange(start, end)
    }

    private fun targetRange(samples: FloatArray, indices: IntArray): FloatArray {
        var minU = 1f
        var minV = 1f
        var maxU = 0f
        var maxV = 0f
        indices.forEach { index ->
            val u = samples[index * 2]
            val v = samples[index * 2 + 1]
            minU = min(minU, u); maxU = max(maxU, u)
            minV = min(minV, v); maxV = max(maxV, v)
        }
        return floatArrayOf(minU, minV, maxU, maxV)
    }
}
