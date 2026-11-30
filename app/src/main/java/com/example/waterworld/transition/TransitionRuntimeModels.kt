package com.example.waterworld.transition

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
) {
    val sampleCount: Int get() = sourcePoints.size / POINT_FLOATS
    val centerX: Float get() = bounds.centerX
    val centerY: Float get() = bounds.centerY

    companion object {
        const val POINT_FLOATS = 4 // x, y, normalized z, density
    }
}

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
)

internal data class TransitionParticleBufferData(
    val vertexFloats: FloatArray,
    val particleCount: Int,
    val particleCountByGroup: Map<String, Int>,
    val streams: List<TransitionEnergyStream>,
    val seed: Long,
    val targetRect: OrbGlyphParticleData.TargetRect,
) {
    init {
        require(particleCount > 0)
        require(vertexFloats.size == particleCount * FLOATS_PER_PARTICLE)
        require(particleCountByGroup.values.sum() == particleCount)
        require(particleCountByGroup.values.all { it >= TransitionSourceRegistry.MIN_PARTICLES_PER_GROUP })
        require(streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT)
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
    ): TransitionParticleBufferData {
        require(strokeSamples.isNotEmpty() && strokeSamples.size % 2 == 0)
        require(fillSamples.isNotEmpty() && fillSamples.size % 2 == 0)
        require(groups.size == PARTICLE_GROUP_COUNT)
        val counts = allocateParticleCounts(groups, budget)
        val floats = FloatArray(budget * TransitionParticleBufferData.FLOATS_PER_PARTICLE)
        val streams = ArrayList<TransitionEnergyStream>(groups.size)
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
            val sourceCenterX = group.centerX
            val sourceCenterY = group.centerY
            val dx = targetCenterX - sourceCenterX
            val dy = targetCenterY - sourceCenterY
            val distance = hypot(dx, dy).coerceAtLeast(1f)
            val normalX = -dy / distance
            val normalY = dx / distance
            val side = if (rng.nextBoolean()) 1f else -1f
            val arc = side * (36f + rng.nextFloat() * 168f + groupIndex * 1.7f)
            val cax = sourceCenterX + dx * 0.29f + normalX * arc
            val cay = sourceCenterY + dy * 0.29f + normalY * arc
            val cbx = targetCenterX - dx * 0.22f + normalX * arc * 0.46f
            val cby = targetCenterY - dy * 0.22f + normalY * arc * 0.46f
            val releaseMs = OrbGlyphTransitionController.KeyframeId.KF02.timeMs + rng.nextInt(0, 401)
            val travelMs = 500f + rng.nextFloat() * 600f
            val width = 1.2f + rng.nextFloat() * 2.6f
            val opacity = 0.52f + rng.nextFloat() * 0.42f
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
                releaseStartMs = releaseMs.toFloat(),
                travelDurationMs = travelMs,
                flowWidth = width,
                flowOpacity = opacity,
                sourceColor = group.sourceColor.copyOf(3),
            )
            streams += stream
            val pointCount = group.sampleCount
            repeat(count) { localIndex ->
                val srcIndex = rng.nextInt(pointCount) * TransitionSourceGroup.POINT_FLOATS
                val sourceX = group.sourcePoints[srcIndex]
                val sourceY = group.sourcePoints[srcIndex + 1]
                val sourceZ = group.sourcePoints[srcIndex + 2]
                val density = group.sourcePoints[srcIndex + 3]
                val strokeSample = strokeIndices[rng.nextInt(strokeIndices.size)] * 2
                val fillSample = fillIndices[rng.nextInt(fillIndices.size)] * 2
                val seedValue = rng.nextFloat()
                val controlJitter = (rng.nextFloat() - 0.5f) * width * 15f
                val offset = (particleBase + localIndex) * TransitionParticleBufferData.FLOATS_PER_PARTICLE
                floats[offset] = sourceX
                floats[offset + 1] = sourceY
                floats[offset + 2] = strokeSamples[strokeSample]
                floats[offset + 3] = strokeSamples[strokeSample + 1]
                floats[offset + 4] = fillSamples[fillSample]
                floats[offset + 5] = fillSamples[fillSample + 1]
                floats[offset + 6] = cax + normalX * controlJitter
                floats[offset + 7] = cay + normalY * controlJitter
                floats[offset + 8] = cbx + normalX * controlJitter * 0.5f
                floats[offset + 9] = cby + normalY * controlJitter * 0.5f
                floats[offset + 10] = seedValue
                floats[offset + 11] = releaseMs.toFloat()
                floats[offset + 12] = travelMs
                floats[offset + 13] = width
                floats[offset + 14] = opacity
                floats[offset + 15] = group.sourceColor[0]
                floats[offset + 16] = group.sourceColor[1]
                floats[offset + 17] = group.sourceColor[2]
                floats[offset + 18] = sourceZ
                floats[offset + 19] = density
            }
            particleBase += count
        }
        return TransitionParticleBufferData(
            vertexFloats = floats,
            particleCount = budget,
            particleCountByGroup = counts,
            streams = streams,
            seed = seed,
            targetRect = targetRect,
        )
    }

    private fun sortSampleIndices(samples: FloatArray): IntArray {
        val n = samples.size / 2
        return (0 until n).sortedWith(compareBy<Int> { samples[it * 2] }.thenBy { samples[it * 2 + 1] }.thenBy { it }).toIntArray()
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
