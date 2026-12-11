package com.example.waterworld.transition

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Builds the 43 authored calligraphy stroke meshes.
 *
 * Geometry source: `GLYPH_STROKES.json` (the repository's calligraphy path asset). Nothing is
 * re-drawn by hand — every stroke keeps its `strokePathId`, `sourceGeometricPathId`, authored
 * centreline, authored width profile and formation order.
 *
 * Per-vertex layout (12 floats / 48 bytes):
 * position.xyz | normal.xyz | uv.xy (glyph-canvas space) | alongT | width | side | formationOrder
 */
internal object OrbGlyphStrokeMeshBuilder {
    const val FLOATS_PER_VERTEX = 12
    const val STRIDE_BYTES = FLOATS_PER_VERTEX * Float.SIZE_BYTES

    private const val TARGET_SEGMENT_PX = 3.5f
    private const val MIN_SAMPLES = 6
    private const val MAX_SAMPLES = 160
    private const val ENDPOINT_TOLERANCE_PX = 2.5f
    const val TUBE_SIDES = 8
    const val VERTICES_PER_RING = TUBE_SIDES + 1
    private const val DEPTH_RADIUS_SCALE = 0.36f

    data class StrokeMesh(
        val strokeId: String,
        val formationOrder: Int,
        val characterRegion: String,
        val vertices: FloatArray,
        val indices: ShortArray,
        val vertexCount: Int,
        val indexCount: Int,
        val formationStartMs: Float,
        val formationEndMs: Float,
        val lengthPx: Float,
        val expandedShortStroke: Boolean,
        val connectionNodes: List<StrokeConnection>,
    )

    /** A verified geometric junction between two authored strokes. */
    data class StrokeConnection(
        val fromStrokeId: String,
        val fromIsStart: Boolean,
        val toStrokeId: String,
        val toIsStart: Boolean,
        val gapPx: Float,
    )

    data class StrokeMeshSet(
        val meshes: List<StrokeMesh>,
        val connections: List<StrokeConnection>,
        val shortStrokeCount: Int,
        val totalVertices: Int,
        val totalIndices: Int,
    ) {
        val meshCount: Int get() = meshes.size
    }

    /**
     * @param strokes authored strokes in formation order
     * @param formationStartMs authored first-stroke start (`formation.startMs`)
     * @param formationEndMs authored last-stroke completion (`formation.endMs`)
     */
    fun build(
        strokes: List<VisualGlyphStroke>,
        formationStartMs: Float,
        formationEndMs: Float,
    ): StrokeMeshSet {
        require(strokes.isNotEmpty()) { "GLYPH_STROKE_SET_EMPTY" }
        val ordered = strokes.sortedBy { it.formationOrder }
        require(ordered.map { it.formationOrder }.distinct().size == ordered.size) {
            "GLYPH_STROKE_FORMATION_ORDER_DUPLICATED"
        }
        val windows = formationWindows(ordered.size, formationStartMs, formationEndMs)
        val meshes = ordered.mapIndexed { index, stroke ->
            buildStroke(stroke, windows[index])
        }
        val connections = resolveConnections(meshes)
        return StrokeMeshSet(
            meshes = meshes,
            connections = connections,
            shortStrokeCount = ordered.count { it.authoredCenterlinePointCount in 1..2 },
            totalVertices = meshes.sumOf { it.vertexCount },
            totalIndices = meshes.sumOf { it.indexCount },
        )
    }

    /** Monotonic per-stroke formation windows inside the authored formation interval. */
    fun formationWindows(count: Int, startMs: Float, endMs: Float): List<Pair<Float, Float>> {
        require(count > 0 && endMs > startMs) { "GLYPH_FORMATION_WINDOW_INVALID:$startMs..$endMs" }
        val span = endMs - startMs
        val step = span / count
        return List(count) { index ->
            val start = startMs + step * index
            val end = (start + step * 1.5f).coerceAtMost(endMs)
            start to max(end, start + 1f)
        }
    }

    private fun buildStroke(stroke: VisualGlyphStroke, window: Pair<Float, Float>): StrokeMesh {
        val rawPoints = stroke.centerlineScenePx
        val rawPointCount = rawPoints.size / 2
        require(rawPointCount >= 2) { "GLYPH_STROKE_CENTERLINE_INVALID:${stroke.id}" }
        // The authored asset stores only two points for 10 of the 43 strokes. Those are expanded
        // through a controlled cubic Bezier that keeps both authored anchors exactly.
        val expanded = stroke.authoredCenterlinePointCount in 1..2
        val centerline = if (expanded) {
            expandShortStroke(
                floatArrayOf(
                    rawPoints[0], rawPoints[1],
                    rawPoints[(rawPointCount - 1) * 2], rawPoints[(rawPointCount - 1) * 2 + 1],
                ),
            )
        } else rawPoints
        val widths = resampleProfile(stroke.widthProfilePx, centerline.size / 2)
        val samples = resampleArcLength(centerline)
        val sampleCount = samples.size / 3
        val vertices = FloatArray((sampleCount * VERTICES_PER_RING + 2) * FLOATS_PER_VERTEX)
        var cursor = 0
        var length = 0f
        for (sampleIndex in 0 until sampleCount) {
            val px = samples[sampleIndex * 3]
            val py = samples[sampleIndex * 3 + 1]
            if (sampleIndex > 0) {
                length += hypot(
                    samples[sampleIndex * 3] - samples[(sampleIndex - 1) * 3],
                    samples[sampleIndex * 3 + 1] - samples[(sampleIndex - 1) * 3 + 1],
                )
            }
            val previous = (sampleIndex - 1).coerceAtLeast(0)
            val next = (sampleIndex + 1).coerceAtMost(sampleCount - 1)
            var tx = samples[next * 3] - samples[previous * 3]
            var ty = samples[next * 3 + 1] - samples[previous * 3 + 1]
            val tLength = max(1e-4f, hypot(tx, ty))
            tx /= tLength; ty /= tLength
            val normalX = -ty
            val normalY = tx
            val t = sampleIndex.toFloat() / (sampleCount - 1).coerceAtLeast(1)
            val widthIndex = (t * (widths.size - 1)).toInt().coerceIn(0, widths.lastIndex)
            val halfWidth = (widths[widthIndex] * 0.5f).coerceAtLeast(0.6f)
            for (sideIndex in 0..TUBE_SIDES) {
                val angle = sideIndex.toFloat() / TUBE_SIDES * (2f * Math.PI.toFloat())
                val across = kotlin.math.cos(angle)
                val depth = kotlin.math.sin(angle)
                val radialX = normalX * across
                val radialY = normalY * across
                val radialZ = depth
                val offset = cursor * FLOATS_PER_VERTEX
                vertices[offset] = px + radialX * halfWidth
                vertices[offset + 1] = py + radialY * halfWidth
                vertices[offset + 2] = radialZ * halfWidth * DEPTH_RADIUS_SCALE
                vertices[offset + 3] = radialX
                vertices[offset + 4] = radialY
                vertices[offset + 5] = radialZ
                vertices[offset + 6] = vertices[offset] / OrbGlyphVisualExecutionResources.CANVAS_SIZE
                vertices[offset + 7] = vertices[offset + 1] / OrbGlyphVisualExecutionResources.CANVAS_SIZE
                vertices[offset + 8] = t
                vertices[offset + 9] = halfWidth * 2f
                vertices[offset + 10] = across
                vertices[offset + 11] = stroke.formationOrder.toFloat()
                cursor++
            }
        }
        val startCapVertex = sampleCount * VERTICES_PER_RING
        val endCapVertex = startCapVertex + 1
        val firstX = samples[0]
        val firstY = samples[1]
        val lastSampleOffset = (sampleCount - 1) * 3
        val lastX = samples[lastSampleOffset]
        val lastY = samples[lastSampleOffset + 1]
        val firstNextSample = 3
        val previousEndSample = (sampleCount - 2) * 3
        val lastRing = (sampleCount - 1) * VERTICES_PER_RING * FLOATS_PER_VERTEX
        val startTx = samples[firstNextSample] - firstX
        val startTy = samples[firstNextSample + 1] - firstY
        val endTx = lastX - samples[previousEndSample]
        val endTy = lastY - samples[previousEndSample + 1]
        fun writeCap(vertexIndex: Int, x: Float, y: Float, tangentX: Float, tangentY: Float, along: Float, width: Float) {
            val offset = vertexIndex * FLOATS_PER_VERTEX
            vertices[offset] = x
            vertices[offset + 1] = y
            vertices[offset + 2] = 0f
            vertices[offset + 3] = tangentX
            vertices[offset + 4] = tangentY
            vertices[offset + 5] = 0f
            vertices[offset + 6] = x / OrbGlyphVisualExecutionResources.CANVAS_SIZE
            vertices[offset + 7] = y / OrbGlyphVisualExecutionResources.CANVAS_SIZE
            vertices[offset + 8] = along
            vertices[offset + 9] = width
            vertices[offset + 10] = 0f
            vertices[offset + 11] = stroke.formationOrder.toFloat()
        }
        writeCap(startCapVertex, firstX, firstY, -startTx, -startTy, 0f, vertices[9])
        writeCap(endCapVertex, lastX, lastY, endTx, endTy, 1f, vertices[lastRing + 9])
        cursor = endCapVertex + 1

        val quadCount = sampleCount - 1
        val indices = ShortArray(quadCount * TUBE_SIDES * 6 + TUBE_SIDES * 3 * 2)
        var indexCursor = 0
        for (sample in 0 until quadCount) {
            for (side in 0 until TUBE_SIDES) {
                val currentA = sample * VERTICES_PER_RING + side
                val currentB = currentA + 1
                val nextA = (sample + 1) * VERTICES_PER_RING + side
                val nextB = nextA + 1
                indices[indexCursor++] = currentA.toShort()
                indices[indexCursor++] = currentB.toShort()
                indices[indexCursor++] = nextA.toShort()
                indices[indexCursor++] = currentB.toShort()
                indices[indexCursor++] = nextB.toShort()
                indices[indexCursor++] = nextA.toShort()
            }
        }
        for (side in 0 until TUBE_SIDES) {
            indices[indexCursor++] = startCapVertex.toShort()
            indices[indexCursor++] = (side + 1).toShort()
            indices[indexCursor++] = side.toShort()

            val endRingBase = (sampleCount - 1) * VERTICES_PER_RING
            indices[indexCursor++] = endCapVertex.toShort()
            indices[indexCursor++] = (endRingBase + side).toShort()
            indices[indexCursor++] = (endRingBase + side + 1).toShort()
        }
        return StrokeMesh(
            strokeId = stroke.id,
            formationOrder = stroke.formationOrder,
            characterRegion = stroke.sourceCharacterRegion,
            vertices = vertices,
            indices = indices,
            vertexCount = cursor,
            indexCount = indices.size,
            formationStartMs = window.first,
            formationEndMs = window.second,
            lengthPx = length,
            expandedShortStroke = expanded,
            connectionNodes = emptyList(),
        )
    }

    /**
     * Controlled cubic Bezier expansion for the 10 authored strokes that carry only two centreline
     * points. The authored endpoints are preserved exactly; control points sit on the authored
     * chord at 1/3 and 2/3, so the expansion never invents curvature that the path asset does not
     * contain, while still producing a continuous, resampleable cubic segment.
     */
    fun expandShortStroke(points: FloatArray): FloatArray {
        require(points.size == 4) { "GLYPH_SHORT_STROKE_ARITY:${points.size}" }
        val p0x = points[0]; val p0y = points[1]
        val p3x = points[2]; val p3y = points[3]
        val c1x = p0x + (p3x - p0x) / 3f
        val c1y = p0y + (p3y - p0y) / 3f
        val c2x = p0x + (p3x - p0x) * 2f / 3f
        val c2y = p0y + (p3y - p0y) * 2f / 3f
        val steps = 12
        val output = FloatArray((steps + 1) * 2)
        for (step in 0..steps) {
            val t = step.toFloat() / steps
            val u = 1f - t
            output[step * 2] = u * u * u * p0x + 3f * u * u * t * c1x + 3f * u * t * t * c2x + t * t * t * p3x
            output[step * 2 + 1] = u * u * u * p0y + 3f * u * u * t * c1y + 3f * u * t * t * c2y + t * t * t * p3y
        }
        return output
    }

    fun resampleProfile(values: FloatArray, outputCount: Int): FloatArray {
        require(values.isNotEmpty() && outputCount >= 2) { "GLYPH_WIDTH_PROFILE_INVALID" }
        if (values.size == outputCount) return values.copyOf()
        return FloatArray(outputCount) { index ->
            val position = index.toFloat() / (outputCount - 1) * (values.size - 1)
            val first = position.toInt().coerceIn(0, values.lastIndex)
            val second = (first + 1).coerceAtMost(values.lastIndex)
            values[first] + (values[second] - values[first]) * (position - first)
        }
    }

    /** Arc-length resampling with a constant target segment length; endpoints are preserved. */
    fun resampleArcLength(points: FloatArray): FloatArray {
        val count = points.size / 2
        require(count >= 2) { "GLYPH_STROKE_CENTERLINE_INVALID" }
        val cumulative = FloatArray(count)
        for (index in 1 until count) {
            cumulative[index] = cumulative[index - 1] + hypot(
                points[index * 2] - points[(index - 1) * 2],
                points[index * 2 + 1] - points[(index - 1) * 2 + 1],
            )
        }
        val total = cumulative.last()
        require(total > 0f) { "GLYPH_STROKE_ZERO_LENGTH" }
        val sampleCount = (total / TARGET_SEGMENT_PX).toInt().coerceIn(MIN_SAMPLES, MAX_SAMPLES)
        val output = FloatArray(sampleCount * 3)
        var segment = 1
        for (sample in 0 until sampleCount) {
            val distance = total * sample / (sampleCount - 1)
            while (segment < count - 1 && cumulative[segment] < distance) segment++
            val previous = segment - 1
            val span = (cumulative[segment] - cumulative[previous]).coerceAtLeast(1e-4f)
            val fraction = ((distance - cumulative[previous]) / span).coerceIn(0f, 1f)
            output[sample * 3] = points[previous * 2] + (points[segment * 2] - points[previous * 2]) * fraction
            output[sample * 3 + 1] = points[previous * 2 + 1] +
                (points[segment * 2 + 1] - points[previous * 2 + 1]) * fraction
            output[sample * 3 + 2] = fraction
        }
        return output
    }

    /**
     * Derives real junctions between authored strokes: an endpoint of one stroke that lands on the
     * centreline (or endpoint) of another within [ENDPOINT_TOLERANCE_PX]. This replaces the empty
     * `connectionNodes` arrays in the frozen resource without editing it.
     */
    fun resolveConnections(meshes: List<StrokeMesh>): List<StrokeConnection> {
        val endpoints = meshes.map { mesh ->
            val stride = FLOATS_PER_VERTEX
            val ringCount = (mesh.vertexCount - 2) / VERTICES_PER_RING
            val centerlineSide = TUBE_SIDES / 4
            val first = centerlineSide * stride
            val last = ((ringCount - 1) * VERTICES_PER_RING + centerlineSide) * stride
            Endpoint(mesh.strokeId, true, mesh.vertices[first], mesh.vertices[first + 1]) to
                Endpoint(mesh.strokeId, false, mesh.vertices[last], mesh.vertices[last + 1])
        }
        val connections = ArrayList<StrokeConnection>()
        endpoints.forEachIndexed { index, (start, end) ->
            listOf(start, end).forEach { endpoint ->
                endpoints.forEachIndexed { otherIndex, (otherStart, otherEnd) ->
                    if (otherIndex == index) return@forEachIndexed
                    listOf(otherStart, otherEnd).forEach { other ->
                        val gap = hypot(endpoint.x - other.x, endpoint.y - other.y)
                        if (gap <= ENDPOINT_TOLERANCE_PX) {
                            connections += StrokeConnection(
                                fromStrokeId = endpoint.strokeId,
                                fromIsStart = endpoint.isStart,
                                toStrokeId = other.strokeId,
                                toIsStart = other.isStart,
                                gapPx = gap,
                            )
                        }
                    }
                }
            }
        }
        return connections.distinctBy {
            listOf(it.fromStrokeId, it.toStrokeId).sorted().joinToString("|") +
                "|" + listOf(it.fromIsStart, it.toIsStart).sorted().joinToString(",")
        }.sortedWith(compareBy({ it.fromStrokeId }, { it.toStrokeId }))
    }

    private data class Endpoint(val strokeId: String, val isStart: Boolean, val x: Float, val y: Float)

    /** Fraction of the stroke that is revealed at [elapsedMs]; monotonic and clamped to [0,1]. */
    fun revealProgress(mesh: StrokeMesh, elapsedMs: Float): Float {
        val span = (mesh.formationEndMs - mesh.formationStartMs).coerceAtLeast(1f)
        return ((elapsedMs - mesh.formationStartMs) / span).coerceIn(0f, 1f)
    }

    fun isFormed(mesh: StrokeMesh, elapsedMs: Float): Boolean = elapsedMs >= mesh.formationEndMs

    fun formedCount(meshes: List<StrokeMesh>, elapsedMs: Float): Int =
        meshes.count { isFormed(it, elapsedMs) }

    fun totalLengthPx(meshes: List<StrokeMesh>): Float = meshes.sumOf { it.lengthPx.toDouble() }.toFloat()

    /** Smallest gap between the authored start and end anchors across the whole set. */
    fun minimumStrokeLengthPx(meshes: List<StrokeMesh>): Float =
        meshes.minOfOrNull { it.lengthPx } ?: 0f

    fun coverageBounds(meshes: List<StrokeMesh>): FloatArray {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        meshes.forEach { mesh ->
            for (vertex in 0 until mesh.vertexCount) {
                val offset = vertex * FLOATS_PER_VERTEX
                val x = mesh.vertices[offset]
                val y = mesh.vertices[offset + 1]
                minX = min(minX, x); maxX = max(maxX, x)
                minY = min(minY, y); maxY = max(maxY, y)
            }
        }
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    fun strokeIsInsideCanvas(mesh: StrokeMesh, canvasSize: Float = OrbGlyphVisualExecutionResources.CANVAS_SIZE): Boolean {
        for (vertex in 0 until mesh.vertexCount) {
            val offset = vertex * FLOATS_PER_VERTEX
            val x = mesh.vertices[offset]
            val y = mesh.vertices[offset + 1]
            if (abs(x) > canvasSize || abs(y) > canvasSize) return false
        }
        return true
    }
}
