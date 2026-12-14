package com.example.waterworld

import android.opengl.GLES30
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Indexed position/normal/UV geometry shared by sphere, fish grids, ribbons, plants, rocks & bubbles.
 *
 * Work 3 enhancement: supports deterministic load-time grid subdivision (`subdividePlantGrid = true`)
 * for 4-vertex plant quads so GPU vertex-shader root-pinned sway bends organically without modifying
 * frozen assets or altering T=0 static rasterization.
 */
internal class WaterWorldMesh(
    json: JSONObject,
    subdividePlantGrid: Boolean = false,
    computeRibbonHalfWidths: Boolean = false,
    residentLiquidGeometryV2: Boolean = false,
) {
    private val handles = IntArray(3)
    private val count: Int
    val vertexCount: Int
    val floatsPerVertex: Int
    val derivedGeometrySha256: String
    val centerX: Float
    val centerY: Float
    val widthPx: Float
    val heightPx: Float

    init {
        val rawVertices = json.getJSONArray("vertices")
        val rawIndices = json.getJSONArray("indices")
        require(rawIndices.length() > 0 && rawIndices.length() % 3 == 0)

        val built = when {
            residentLiquidGeometryV2 -> buildResidentLiquidSweep(rawVertices, radialSegments = 10)
            computeRibbonHalfWidths -> buildRibbonBuffersWithHalfWidths(rawVertices, rawIndices)
            subdividePlantGrid && rawVertices.length() == 4 && rawIndices.length() == 6 ->
                buildSubdividedQuadGrid(rawVertices, cols = 6, rows = 12)
            else -> buildDirectBuffers(rawVertices, rawIndices)
        }

        vertexCount = built.vertexCount
        count = built.indexCount
        floatsPerVertex = built.floatsPerVertex
        derivedGeometrySha256 = hashGeometry(built.vertexFloats, built.indices)
        centerX = built.centerX
        centerY = built.centerY
        widthPx = built.widthPx
        heightPx = built.heightPx

        val vertexData = ByteBuffer.allocateDirect(built.vertexFloats.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        vertexData.put(built.vertexFloats)
        vertexData.position(0)

        val indexData = ByteBuffer.allocateDirect(built.indices.size * 4)
            .order(ByteOrder.nativeOrder()).asIntBuffer()
        indexData.put(built.indices)
        indexData.position(0)

        GLES30.glGenVertexArrays(1, handles, 0)
        GLES30.glGenBuffers(2, handles, 1)
        GLES30.glBindVertexArray(handles[0])
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, handles[1])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertexData.capacity() * 4, vertexData, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, handles[2])
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, count * 4, indexData, GLES30.GL_STATIC_DRAW)
        val strideBytes = built.floatsPerVertex * 4
        for ((location, size, offset) in listOf(Triple(0, 3, 0), Triple(1, 3, 12), Triple(2, 2, 24))) {
            GLES30.glEnableVertexAttribArray(location)
            GLES30.glVertexAttribPointer(location, size, GLES30.GL_FLOAT, false, strideBytes, offset)
        }
        if (built.floatsPerVertex >= 9) {
            GLES30.glEnableVertexAttribArray(3)
            GLES30.glVertexAttribPointer(3, 1, GLES30.GL_FLOAT, false, strideBytes, 32)
        }
        if (built.floatsPerVertex >= 15) {
            GLES30.glEnableVertexAttribArray(4)
            GLES30.glVertexAttribPointer(4, 3, GLES30.GL_FLOAT, false, strideBytes, 36)
            GLES30.glEnableVertexAttribArray(5)
            GLES30.glVertexAttribPointer(5, 3, GLES30.GL_FLOAT, false, strideBytes, 48)
        }
        GLES30.glBindVertexArray(0)
        check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "WaterWorld geometry upload failed" }
    }

    fun draw() {
        GLES30.glBindVertexArray(handles[0])
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, count, GLES30.GL_UNSIGNED_INT, 0)
        GLES30.glBindVertexArray(0)
    }

    /** Call only while the owning EGL context is current. Recreate on context loss. */
    fun release() {
        GLES30.glDeleteBuffers(2, handles, 1)
        GLES30.glDeleteVertexArrays(1, handles, 0)
        handles.fill(0)
    }

    internal data class BuiltMeshData(
        val vertexFloats: FloatArray,
        val indices: IntArray,
        val vertexCount: Int,
        val indexCount: Int,
        val centerX: Float,
        val centerY: Float,
        val widthPx: Float,
        val heightPx: Float,
        val floatsPerVertex: Int = 8,
    )

    internal val indexCount: Int get() = count

    companion object {
        private fun hashGeometry(vertices: FloatArray, indices: IntArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(4)
            fun updateInt(value: Int) {
                bytes[0] = (value ushr 24).toByte()
                bytes[1] = (value ushr 16).toByte()
                bytes[2] = (value ushr 8).toByte()
                bytes[3] = value.toByte()
                digest.update(bytes)
            }
            updateInt(vertices.size)
            vertices.forEach { updateInt(it.toRawBits()) }
            updateInt(indices.size)
            indices.forEach(::updateInt)
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        internal fun buildDirectBuffers(
            rawVertices: org.json.JSONArray,
            rawIndices: org.json.JSONArray,
        ): BuiltMeshData {
            val vCount = rawVertices.length()
            val iCount = rawIndices.length()
            val floats = FloatArray(vCount * 8)
            var minX = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (i in 0 until vCount) {
                val row = rawVertices.getJSONArray(i)
                require(row.length() == 8)
                for (j in 0 until 8) {
                    val value = row.getDouble(j).toFloat()
                    require(value.isFinite())
                    floats[i * 8 + j] = value
                }
                val x = floats[i * 8]
                val y = floats[i * 8 + 1]
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            val idxs = IntArray(iCount)
            for (i in 0 until iCount) {
                val idx = rawIndices.getInt(i)
                require(idx in 0 until vCount)
                idxs[i] = idx
            }
            return BuiltMeshData(
                vertexFloats = floats,
                indices = idxs,
                vertexCount = vCount,
                indexCount = iCount,
                centerX = (minX + maxX) * 0.5f,
                centerY = (minY + maxY) * 0.5f,
                widthPx = (maxX - minX).coerceAtLeast(0f),
                heightPx = (maxY - minY).coerceAtLeast(0f),
                floatsPerVertex = 8,
            )
        }

        /**
         * Five Resident Filaments V1 load-time vertex builder: reads the exact frozen paired ribbon
         * strip vertices without modifying any frozen asset files, computes each cross-section's exact
         * local half-width `0.5 * hypot(v0.x - v1.x, v0.y - v1.y)`, and appends it as vertex attribute
         * `location = 3` (`aLocalHalfWidthPx`) so GPU width breathing scales strictly relative to
         * local ribbon thickness rather than a hardcoded pixel offset.
         */
        internal fun buildRibbonBuffersWithHalfWidths(
            rawVertices: org.json.JSONArray,
            rawIndices: org.json.JSONArray,
        ): BuiltMeshData {
            val base = buildDirectBuffers(rawVertices, rawIndices)
            val vCount = base.vertexCount
            val outFloats = FloatArray(vCount * 9)
            var i = 0
            while (i < vCount) {
                val hasPair = (i + 1) < vCount
                val halfWidthPx = if (hasPair) {
                    val x0 = base.vertexFloats[i * 8]
                    val y0 = base.vertexFloats[i * 8 + 1]
                    val x1 = base.vertexFloats[(i + 1) * 8]
                    val y1 = base.vertexFloats[(i + 1) * 8 + 1]
                    0.5f * kotlin.math.hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
                } else {
                    0f
                }
                for (j in 0 until 8) {
                    outFloats[i * 9 + j] = base.vertexFloats[i * 8 + j]
                }
                outFloats[i * 9 + 8] = halfWidthPx
                if (hasPair) {
                    for (j in 0 until 8) {
                        outFloats[(i + 1) * 9 + j] = base.vertexFloats[(i + 1) * 8 + j]
                    }
                    outFloats[(i + 1) * 9 + 8] = halfWidthPx
                    i += 2
                } else {
                    i += 1
                }
            }
            return BuiltMeshData(
                vertexFloats = outFloats,
                indices = base.indices,
                vertexCount = base.vertexCount,
                indexCount = base.indexCount,
                centerX = base.centerX,
                centerY = base.centerY,
                widthPx = base.widthPx,
                heightPx = base.heightPx,
                floatsPerVertex = 9,
            )
        }

        /**
         * Builds a real elliptical swept tube from the frozen paired ribbon edges. Input assets are
         * left untouched. Each consecutive edge pair supplies one centerline station and a measured
         * half-width; parallel-transport-like frames use the authored edge direction and a tangent
         * derived from adjacent centers. The cross-section has non-zero depth and is triangulated at
         * load time so no vertex/index buffers are rebuilt during animation.
         *
         * Per vertex layout: position3, radial normal3, canonical uv2, halfWidth1, center3, tangent3.
         */
        internal fun buildResidentLiquidSweep(
            rawVertices: org.json.JSONArray,
            radialSegments: Int = 10,
            depthRatio: Float = 0.24f,
        ): BuiltMeshData = buildResidentLiquidSweep(
            stationEdges = List(rawVertices.length()) { index ->
                val row = rawVertices.getJSONArray(index)
                require(row.length() == 8)
                FloatArray(8) { row.getDouble(it).toFloat().also { value -> require(value.isFinite()) } }
            },
            radialSegments = radialSegments,
            depthRatio = depthRatio,
        )

        internal fun buildResidentLiquidSweep(
            stationEdges: List<FloatArray>,
            radialSegments: Int = 10,
            depthRatio: Float = 0.24f,
        ): BuiltMeshData {
            require(stationEdges.size >= 4 && stationEdges.size % 2 == 0)
            require(radialSegments >= 6)
            require(depthRatio in 0.05f..0.6f)
            require(stationEdges.all { it.size == 8 && it.all(Float::isFinite) })
            val stations = stationEdges.size / 2
            val centers = Array(stations) { FloatArray(3) }
            val edges = Array(stations) { FloatArray(3) }
            val widths = FloatArray(stations)
            val along = FloatArray(stations)
            for (station in 0 until stations) {
                val a = stationEdges[station * 2]
                val b = stationEdges[station * 2 + 1]
                for (axis in 0..2) {
                    centers[station][axis] = (a[axis] + b[axis]) * 0.5f
                    edges[station][axis] = a[axis] - b[axis]
                }
                widths[station] = (length3(edges[station]) * 0.5f).coerceAtLeast(0.01f)
                along[station] = (a[6] + b[6]) * 0.5f
            }
            val tangents = Array(stations) { station ->
                val before = centers[(station - 1).coerceAtLeast(0)]
                val after = centers[(station + 1).coerceAtMost(stations - 1)]
                normalize3(floatArrayOf(after[0] - before[0], after[1] - before[1], after[2] - before[2]))
            }
            val vertexCount = stations * radialSegments
            val floats = FloatArray(vertexCount * 15)
            var minX = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            var transportedSide = floatArrayOf(0f, 1f, 0f)
            var previousTangent = tangents.first()
            for (station in 0 until stations) {
                val tangent = tangents[station]
                if (station > 0) transportedSide = parallelTransport(transportedSide, previousTangent, tangent)
                previousTangent = tangent
                var authoredSide = projectPerpendicular(normalize3(edges[station]), tangent)
                if (length3(authoredSide) < 0.5f) authoredSide = transportedSide
                if (dot3(authoredSide, transportedSide) < 0f) {
                    authoredSide = floatArrayOf(-authoredSide[0], -authoredSide[1], -authoredSide[2])
                }
                // Blend the authored cross-section orientation with a transported frame to avoid
                // normal flips when a frozen strip bends or its paired vertices are slightly noisy.
                val side = normalize3(FloatArray(3) { transportedSide[it] * 0.65f + authoredSide[it] * 0.35f })
                var rawBinormal = cross3(tangent, side)
                if (length3(rawBinormal) < 1e-4f) {
                    val axis = if (kotlin.math.abs(tangent[2]) < 0.85f) floatArrayOf(0f, 0f, 1f) else floatArrayOf(0f, 1f, 0f)
                    rawBinormal = cross3(tangent, axis)
                }
                val binormal = normalize3(rawBinormal)
                val orthogonalSide = normalize3(cross3(binormal, tangent))
                val depthRadius = widths[station] * depthRatio
                val taper = minOf(1f, (station + 1f) / 2f, (stations - station).toFloat() / 2f).coerceAtLeast(0.28f)
                for (radial in 0 until radialSegments) {
                    val theta = (radial.toDouble() / radialSegments.toDouble() * Math.PI * 2.0).toFloat()
                    val c = kotlin.math.cos(theta)
                    val s = kotlin.math.sin(theta)
                    val normal = normalize3(FloatArray(3) { orthogonalSide[it] * c + binormal[it] * s })
                    val offsetAcross = widths[station] * taper * c
                    val offsetDepth = depthRadius * taper * s
                    val base = (station * radialSegments + radial) * 15
                    for (axis in 0..2) {
                        val position = centers[station][axis] + orthogonalSide[axis] * offsetAcross + binormal[axis] * offsetDepth
                        floats[base + axis] = position
                        floats[base + 3 + axis] = normal[axis]
                        floats[base + 9 + axis] = centers[station][axis]
                        floats[base + 12 + axis] = tangent[axis]
                    }
                    floats[base + 6] = along[station]
                    floats[base + 7] = radial.toFloat() / radialSegments.toFloat()
                    floats[base + 8] = widths[station]
                    val x = floats[base]
                    val y = floats[base + 1]
                    minX = minOf(minX, x); maxX = maxOf(maxX, x)
                    minY = minOf(minY, y); maxY = maxOf(maxY, y)
                }
            }
            val indices = IntArray((stations - 1) * radialSegments * 6)
            var out = 0
            for (station in 0 until stations - 1) for (radial in 0 until radialSegments) {
                val nextRadial = (radial + 1) % radialSegments
                val a = station * radialSegments + radial
                val b = station * radialSegments + nextRadial
                val c = (station + 1) * radialSegments + nextRadial
                val d = (station + 1) * radialSegments + radial
                indices[out++] = a; indices[out++] = b; indices[out++] = d
                indices[out++] = b; indices[out++] = c; indices[out++] = d
            }
            require(indices.all { it in 0 until vertexCount }) { "Resident V2 index out of range" }
            return BuiltMeshData(
                vertexFloats = floats,
                indices = indices,
                vertexCount = vertexCount,
                indexCount = indices.size,
                centerX = (minX + maxX) * 0.5f,
                centerY = (minY + maxY) * 0.5f,
                widthPx = maxX - minX,
                heightPx = maxY - minY,
                floatsPerVertex = 15,
            )
        }

        private fun length3(v: FloatArray): Float = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        private fun normalize3(v: FloatArray): FloatArray {
            val len = length3(v)
            return if (len > 1e-6f) floatArrayOf(v[0] / len, v[1] / len, v[2] / len) else floatArrayOf(0f, 1f, 0f)
        }
        private fun cross3(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0],
        )

        private fun dot3(a: FloatArray, b: FloatArray): Float = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

        private fun projectPerpendicular(vector: FloatArray, axis: FloatArray): FloatArray {
            val projected = FloatArray(3) { vector[it] - axis[it] * dot3(vector, axis) }
            if (length3(projected) > 1e-4f) return normalize3(projected)
            val reference = if (kotlin.math.abs(axis[1]) < 0.8f) floatArrayOf(0f, 1f, 0f) else floatArrayOf(0f, 0f, 1f)
            return normalize3(cross3(axis, reference))
        }

        /** Minimal-rotation parallel transport between adjacent tangent frames. */
        private fun parallelTransport(side: FloatArray, fromTangent: FloatArray, toTangent: FloatArray): FloatArray {
            val axisRaw = cross3(fromTangent, toTangent)
            val sine = length3(axisRaw)
            val cosine = dot3(fromTangent, toTangent).coerceIn(-1f, 1f)
            if (sine < 1e-5f) {
                return if (cosine < 0f) projectPerpendicular(floatArrayOf(-side[0], -side[1], -side[2]), toTangent)
                else projectPerpendicular(side, toTangent)
            }
            val axis = FloatArray(3) { axisRaw[it] / sine }
            val angleSin = sine
            val angleCos = cosine
            val cross = cross3(axis, side)
            val along = dot3(axis, side)
            val rotated = FloatArray(3) {
                side[it] * angleCos + cross[it] * angleSin + axis[it] * along * (1f - angleCos)
            }
            return projectPerpendicular(rotated, toTangent)
        }

        /**
         * Deterministically subdivides a 4-vertex quad mesh into a `(cols+1) x (rows+1)` bilinear grid,
         * preserving exact boundary coordinates and UVs so T=0 rasterization is pixel-identical while
         * enabling smooth GPU vertex-shader plant sway at T>0.
         */
        internal fun buildSubdividedQuadGrid(
            rawVertices: org.json.JSONArray,
            cols: Int,
            rows: Int,
        ): BuiltMeshData {
            require(rawVertices.length() == 4)
            val corners = Array(4) { i ->
                val row = rawVertices.getJSONArray(i)
                require(row.length() == 8)
                FloatArray(8) { j -> row.getDouble(j).toFloat().also { require(it.isFinite()) } }
            }
            // Identify corners by UV (u, v) so bilinear interpolation always maps cleanly
            val c00 = corners.minBy { it[6] + it[7] }
            val c10 = corners.maxBy { it[6] - it[7] }
            val c01 = corners.maxBy { it[7] - it[6] }
            val c11 = corners.maxBy { it[6] + it[7] }

            val vxCount = (cols + 1) * (rows + 1)
            val floats = FloatArray(vxCount * 8)
            var minX = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            var p = 0
            for (r in 0..rows) {
                val tv = r.toFloat() / rows.toFloat()
                for (c in 0..cols) {
                    val tu = c.toFloat() / cols.toFloat()
                    for (j in 0 until 8) {
                        val top = c00[j] + (c10[j] - c00[j]) * tu
                        val bot = c01[j] + (c11[j] - c01[j]) * tu
                        floats[p + j] = top + (bot - top) * tv
                    }
                    val x = floats[p]
                    val y = floats[p + 1]
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    p += 8
                }
            }
            val idxs = IntArray(cols * rows * 6)
            var k = 0
            val stride = cols + 1
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val i00 = r * stride + c
                    val i10 = i00 + 1
                    val i01 = i00 + stride
                    val i11 = i01 + 1
                    idxs[k++] = i00
                    idxs[k++] = i10
                    idxs[k++] = i11
                    idxs[k++] = i00
                    idxs[k++] = i11
                    idxs[k++] = i01
                }
            }
            return BuiltMeshData(
                vertexFloats = floats,
                indices = idxs,
                vertexCount = vxCount,
                indexCount = idxs.size,
                centerX = (minX + maxX) * 0.5f,
                centerY = (minY + maxY) * 0.5f,
                widthPx = (maxX - minX).coerceAtLeast(0f),
                heightPx = (maxY - minY).coerceAtLeast(0f),
            )
        }
    }
}
