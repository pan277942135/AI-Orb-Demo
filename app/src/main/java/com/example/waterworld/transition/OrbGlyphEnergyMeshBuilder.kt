package com.example.waterworld.transition

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure geometry builder for the authored 3D water-light meshes.
 *
 * Kept free of GL calls so the exact vertex/index data that reaches the GPU can be verified on the
 * JVM. [OrbGlyphEnergyStreamRenderer] uploads whatever this builder produces.
 *
 * Layout per vertex (18 floats / 72 bytes):
 * position.xyz | tangent.xyz | normal.xyz | uv.xy | width | alpha | color.rgb | depthLayer | phase
 */
internal object OrbGlyphEnergyMeshBuilder {
    const val FLOATS_PER_VERTEX = 18
    const val STRIDE_BYTES = FLOATS_PER_VERTEX * Float.SIZE_BYTES

    private const val TARGET_SEGMENT_PX = 7f
    private const val MIN_SAMPLES = 8
    private const val MAX_SAMPLES = 240
    private const val DEPTH_ARC_PX = 3.2f

    data class MeshData(
        val stream: TransitionEnergyStream,
        val vertices: FloatArray,
        val indices: ShortArray,
        val vertexCount: Int,
        val indexCount: Int,
    )

    fun build(stream: TransitionEnergyStream): MeshData {
        val centerline = stream.authoredCenterlinePx
        val sourcePointCount = centerline.size / 2
        require(sourcePointCount >= 2) { "AUTHORED_ENERGY_PATH_TOO_SHORT:${stream.sourceGroupId}" }
        require(stream.authoredWidthProfilePx.isNotEmpty()) {
            "AUTHORED_ENERGY_WIDTH_PROFILE_MISSING:${stream.sourceGroupId}"
        }
        require(stream.authoredOpacityProfile.isNotEmpty()) {
            "AUTHORED_ENERGY_OPACITY_PROFILE_MISSING:${stream.sourceGroupId}"
        }
        val depthLayer = stream.authoredDepthOrder.toFloat()
        val phase = phaseOf(stream)
        val samples = adaptiveSamples(centerline, sourcePointCount)
        val sampleCount = samples.size / 3
        val vertices = FloatArray(sampleCount * 2 * FLOATS_PER_VERTEX)
        var cursor = 0
        val colorProfile = stream.authoredColorProfile
        for (sampleIndex in 0 until sampleCount) {
            val px = samples[sampleIndex * 3]
            val py = samples[sampleIndex * 3 + 1]
            val pz = samples[sampleIndex * 3 + 2]
            val previous = (sampleIndex - 1).coerceAtLeast(0)
            val next = (sampleIndex + 1).coerceAtMost(sampleCount - 1)
            var tx = samples[next * 3] - samples[previous * 3]
            var ty = samples[next * 3 + 1] - samples[previous * 3 + 1]
            var tz = samples[next * 3 + 2] - samples[previous * 3 + 2]
            val tLength = max(1e-4f, kotlin.math.sqrt(tx * tx + ty * ty + tz * tz))
            tx /= tLength; ty /= tLength; tz /= tLength
            val planarLength = max(1e-4f, hypot(tx, ty))
            val bx = -ty / planarLength
            val by = tx / planarLength
            // Surface normal = cross(binormal, tangent), a genuine out-of-plane normal.
            var nx = by * tz
            var ny = -bx * tz
            var nz = bx * ty - by * tx
            val nLength = max(1e-4f, kotlin.math.sqrt(nx * nx + ny * ny + nz * nz))
            nx /= nLength; ny /= nLength; nz /= nLength
            val t = sampleIndex.toFloat() / (sampleCount - 1).coerceAtLeast(1)
            val profileIndex = (t * (stream.authoredWidthProfilePx.size - 1)).toInt()
                .coerceIn(0, stream.authoredWidthProfilePx.lastIndex)
            val halfWidth = (stream.authoredWidthProfilePx[profileIndex] * 0.5f).coerceAtLeast(0.75f)
            val alpha = stream.authoredOpacityProfile[profileIndex].coerceIn(0f, 1f)
            val colorIndex = (profileIndex * 3).coerceIn(0, max(0, colorProfile.size - 3))
            for (sideIndex in 0..1) {
                val side = if (sideIndex == 0) -1f else 1f
                val offset = cursor * FLOATS_PER_VERTEX
                vertices[offset] = px + bx * halfWidth * side
                vertices[offset + 1] = py + by * halfWidth * side
                vertices[offset + 2] = pz
                vertices[offset + 3] = tx
                vertices[offset + 4] = ty
                vertices[offset + 5] = tz
                vertices[offset + 6] = nx
                vertices[offset + 7] = ny
                vertices[offset + 8] = nz
                vertices[offset + 9] = if (sideIndex == 0) 0f else 1f
                vertices[offset + 10] = t
                vertices[offset + 11] = halfWidth * 2f
                vertices[offset + 12] = alpha
                vertices[offset + 13] = if (colorProfile.size >= 3) colorProfile[colorIndex] else 0.5f
                vertices[offset + 14] = if (colorProfile.size >= 3) colorProfile[colorIndex + 1] else 0.8f
                vertices[offset + 15] = if (colorProfile.size >= 3) colorProfile[colorIndex + 2] else 0.9f
                vertices[offset + 16] = depthLayer
                vertices[offset + 17] = phase
                cursor++
            }
        }
        val quadCount = sampleCount - 1
        val indices = ShortArray(quadCount * 6)
        var indexCursor = 0
        for (quad in 0 until quadCount) {
            val left = (quad * 2).toShort()
            val right = (quad * 2 + 1).toShort()
            val nextLeft = ((quad + 1) * 2).toShort()
            val nextRight = ((quad + 1) * 2 + 1).toShort()
            indices[indexCursor++] = left
            indices[indexCursor++] = right
            indices[indexCursor++] = nextLeft
            indices[indexCursor++] = right
            indices[indexCursor++] = nextRight
            indices[indexCursor++] = nextLeft
        }
        return MeshData(stream, vertices, indices, cursor, indices.size)
    }

    /**
     * Arc-length adaptive resampling of the authored centreline. Short segments keep the authored
     * curvature, long straight runs are decimated, and Z follows a deterministic arc so the surface
     * is genuinely three dimensional instead of a flat `z = 0` ribbon.
     */
    fun adaptiveSamples(centerline: FloatArray, pointCount: Int): FloatArray {
        require(centerline.size >= pointCount * 2 && pointCount >= 2)
        val cumulative = FloatArray(pointCount)
        for (index in 1 until pointCount) {
            cumulative[index] = cumulative[index - 1] + hypot(
                centerline[index * 2] - centerline[(index - 1) * 2],
                centerline[index * 2 + 1] - centerline[(index - 1) * 2 + 1],
            )
        }
        val totalLength = cumulative.last()
        require(totalLength > 0f) { "AUTHORED_ENERGY_PATH_ZERO_LENGTH" }
        // Resampling is arc-length driven and independent of the authored point count, so short
        // polylines still produce a smooth, evenly spaced ribbon.
        val sampleCount = (totalLength / TARGET_SEGMENT_PX).toInt().coerceIn(MIN_SAMPLES, MAX_SAMPLES)
        val result = FloatArray(sampleCount * 3)
        var segment = 1
        for (sample in 0 until sampleCount) {
            val distance = totalLength * sample / (sampleCount - 1)
            while (segment < pointCount - 1 && cumulative[segment] < distance) segment++
            val previous = segment - 1
            val span = (cumulative[segment] - cumulative[previous]).coerceAtLeast(1e-4f)
            val fraction = ((distance - cumulative[previous]) / span).coerceIn(0f, 1f)
            result[sample * 3] = centerline[previous * 2] +
                (centerline[segment * 2] - centerline[previous * 2]) * fraction
            result[sample * 3 + 1] = centerline[previous * 2 + 1] +
                (centerline[segment * 2 + 1] - centerline[previous * 2 + 1]) * fraction
            val normalized = sample.toFloat() / (sampleCount - 1).coerceAtLeast(1)
            result[sample * 3 + 2] = DEPTH_ARC_PX * kotlin.math.sin(normalized * Math.PI.toFloat())
        }
        return result
    }

    /**
     * Wraps an authored accent path (currently `GOLD_FLOW_03`, which no source group binds) into a
     * drawable instance. Nothing is invented: geometry, width, colour, opacity, depth order and the
     * release window all come from `ENERGY_PATHS.json`.
     */
    fun accentStream(path: VisualEnergyPath): TransitionEnergyStream {
        val pointCount = path.sampleCount
        require(pointCount >= 2) { "AUTHORED_ACCENT_PATH_TOO_SHORT:${path.streamId}" }
        return TransitionEnergyStream(
            streamId = "accent:${path.streamId}",
            sourceGroupId = "accent:${path.streamId}",
            sourceObjectId = "accent:${path.streamId}",
            sourceSegmentIds = emptyList(),
            deterministicSeed = path.streamId.hashCode().toLong(),
            sourceBounds = TransitionMaskBounds(
                0, 0,
                OrbGlyphVisualExecutionResources.CANVAS_SIZE.toInt(),
                OrbGlyphVisualExecutionResources.CANVAS_SIZE.toInt(),
            ),
            sourcePositionX = path.entryAnchor[0],
            sourcePositionY = path.entryAnchor[1],
            controlPointAX = path.centerlinePx[(pointCount / 3) * 2],
            controlPointAY = path.centerlinePx[(pointCount / 3) * 2 + 1],
            controlPointBX = path.centerlinePx[((pointCount * 2) / 3) * 2],
            controlPointBY = path.centerlinePx[((pointCount * 2) / 3) * 2 + 1],
            targetGlyphRange = floatArrayOf(0f, 0f, 1f, 1f),
            releaseStartMs = path.releaseStartMs,
            travelDurationMs = (path.releaseEndMs - path.releaseStartMs).coerceAtLeast(1f),
            flowWidth = path.sampleWidth(0.5f),
            flowOpacity = path.sampleOpacity(0.5f),
            sourceColor = floatArrayOf(
                path.colorProfile[0], path.colorProfile[1], path.colorProfile[2],
            ),
            authoredPathId = path.streamId,
            authoredCenterlinePx = path.centerlinePx.copyOf(),
            authoredWidthProfilePx = path.widthProfilePx.copyOf(),
            authoredOpacityProfile = path.opacityProfile.copyOf(),
            authoredColorProfile = path.colorProfile.copyOf(),
            authoredPhaseVisibility = path.phaseVisibility.copyOf(),
            authoredDepthOrder = path.depthOrder,
            frontStartMs = path.releaseStartMs,
            frontEndMs = path.releaseEndMs,
        )
    }

    /** Deterministic per-instance phase from the source group id (stable across runs). */
    fun phaseOf(stream: TransitionEnergyStream): Float {
        var hash = 2166136261L
        stream.sourceGroupId.forEach { char ->
            hash = (hash xor char.code.toLong()) * 16777619L
        }
        return abs(hash % 10000L).toFloat() / 10000f
    }
}
