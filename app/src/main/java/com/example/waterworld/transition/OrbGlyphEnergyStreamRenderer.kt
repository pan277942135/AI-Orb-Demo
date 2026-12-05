package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Draws the authored, live-anchor-warped V1.1 polyline ribbons while preserving all 38 source bindings. */
internal class OrbGlyphEnergyStreamRenderer {
    private data class UploadedPath(val stream: TransitionEnergyStream, val firstVertex: Int, val vertexCount: Int)

    private var program: WaterWorldProgram? = null
    private var vaoId = 0
    private var vboId = 0
    private var streams: List<TransitionEnergyStream> = emptyList()
    private var paths: List<UploadedPath> = emptyList()
    private var uploadedVertices = 0

    val hasUploadedStreams: Boolean
        get() = streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT && paths.size == uploadedPathCount && uploadedPathCount > 0 && vaoId != 0 && vboId != 0
    val uploadedStreamCount: Int get() = streams.size
    val uploadedPathCount: Int get() = paths.size
    val uploadedVaoId: Int get() = vaoId
    val uploadedBufferId: Int get() = vboId
    val uploadedProgramId: Int get() = program?.id ?: 0

    fun prepareProgram(glContextGeneration: Long): ShaderProgramReadinessReceipt =
        beginProgramAdmission(glContextGeneration).completeSynchronously()

    fun beginProgramAdmission(glContextGeneration: Long): ShaderProgramReadinessAdmission {
        val required = listOf("uCanvas", "uElapsedMs", "uFrontStartMs", "uFrontEndMs", "uPhaseOpacity", "uFlowOpacity")
        val prepared = program ?: OrbGlyphShaders.compileProgram(
            vertexSource = OrbGlyphShaders.ENERGY_STREAM_VERTEX,
            fragmentSource = OrbGlyphShaders.ENERGY_STREAM_FRAGMENT,
            programLabel = "OrbGlyph.EnergyStream",
            glContextGeneration = glContextGeneration,
            requiredUniforms = required,
            validateReadiness = false,
        ).also { program = it }
        return prepared.beginReadinessAdmission(glContextGeneration, requiredUniforms = required)
    }

    fun upload(streams: List<TransitionEnergyStream>) {
        require(streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT)
        require(streams.all { it.authoredPathId != null && it.authoredCenterlinePx.size >= 16 }) {
            "AUTHORED_ENERGY_PATH_REQUIRED_FOR_PRODUCTION_UPLOAD"
        }
        val unique = LinkedHashMap<String, TransitionEnergyStream>()
        streams.sortedWith(compareBy<TransitionEnergyStream> { it.authoredDepthOrder }.thenBy { it.sourceGroupId })
            .forEach { stream -> unique.putIfAbsent(checkNotNull(stream.authoredPathId), stream) }
        val boundPathCount = streams.mapNotNull { it.authoredPathId }.distinct().size
        require(unique.size == boundPathCount && boundPathCount > 0) {
            "AUTHORED_ENERGY_PATH_COUNT:${unique.size}/$boundPathCount"
        }
        unique.values.forEach { stream ->
            val pointCount = stream.authoredCenterlinePx.size / 2
            require(stream.authoredWidthProfilePx.size == pointCount &&
                stream.authoredOpacityProfile.size == pointCount && stream.authoredColorProfile.size == pointCount * 3 &&
                stream.authoredPhaseVisibility.size == 6
            ) { "AUTHORED_ENERGY_PROFILE_LENGTH_MISMATCH:${stream.authoredPathId}" }
        }
        ensureInitialized()
        val pathUploads = ArrayList<UploadedPath>(unique.size)
        var vertexCount = 0
        val totalVertices = unique.values.sumOf { (it.authoredCenterlinePx.size / 2) * 2 }
        val vertices = FloatArray(totalVertices * FLOATS_PER_VERTEX)
        unique.values.forEach { stream ->
            val points = stream.authoredCenterlinePx
            val pointCount = points.size / 2
            val firstVertex = vertexCount
            for (pointIndex in 0 until pointCount) {
                val previous = (pointIndex - 1).coerceAtLeast(0)
                val next = (pointIndex + 1).coerceAtMost(pointCount - 1)
                var tangentX = points[next * 2] - points[previous * 2]
                var tangentY = points[next * 2 + 1] - points[previous * 2 + 1]
                val tangentLength = kotlin.math.hypot(tangentX, tangentY).coerceAtLeast(1f)
                tangentX /= tangentLength
                tangentY /= tangentLength
                val normalX = -tangentY
                val normalY = tangentX
                val width = (stream.authoredWidthProfilePx[pointIndex] * 0.5f).coerceAtLeast(0.75f)
                for (sideIndex in 0..1) {
                    val side = if (sideIndex == 0) -1f else 1f
                    val vertexOffset = vertexCount * FLOATS_PER_VERTEX
                    vertices[vertexOffset] = points[pointIndex * 2] + normalX * width * side
                    vertices[vertexOffset + 1] = points[pointIndex * 2 + 1] + normalY * width * side
                    vertices[vertexOffset + 2] = side
                    vertices[vertexOffset + 3] = pointIndex.toFloat() / (pointCount - 1).coerceAtLeast(1)
                    vertices[vertexOffset + 4] = stream.authoredOpacityProfile[pointIndex]
                    vertices[vertexOffset + 5] = stream.authoredColorProfile[pointIndex * 3]
                    vertices[vertexOffset + 6] = stream.authoredColorProfile[pointIndex * 3 + 1]
                    vertices[vertexOffset + 7] = stream.authoredColorProfile[pointIndex * 3 + 2]
                    vertexCount++
                }
            }
            pathUploads += UploadedPath(stream, firstVertex, vertexCount - firstVertex)
        }
        check(vertexCount == totalVertices)
        val buffer = ByteBuffer.allocateDirect(vertices.size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(vertices).position(0) }
        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * Float.SIZE_BYTES, buffer, GLES30.GL_STATIC_DRAW)
        val stride = FLOATS_PER_VERTEX * Float.SIZE_BYTES
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, stride, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 1, GLES30.GL_FLOAT, false, stride, 2 * Float.SIZE_BYTES)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 1, GLES30.GL_FLOAT, false, stride, 3 * Float.SIZE_BYTES)
        GLES30.glEnableVertexAttribArray(3)
        GLES30.glVertexAttribPointer(3, 1, GLES30.GL_FLOAT, false, stride, 4 * Float.SIZE_BYTES)
        GLES30.glEnableVertexAttribArray(4)
        GLES30.glVertexAttribPointer(4, 3, GLES30.GL_FLOAT, false, stride, 5 * Float.SIZE_BYTES)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(0)
        this.streams = streams.toList()
        paths = pathUploads
        uploadedVertices = totalVertices
        OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphEnergyStreamRenderer.upload")
    }

    private fun ensureInitialized() {
        check(program != null) { "ORB_GLYPH_ENERGY_STREAM_SHADER_NOT_ADMITTED" }
        if (vaoId == 0) vaoId = IntArray(1).also { GLES30.glGenVertexArrays(1, it, 0) }[0]
        if (vboId == 0) vboId = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
        check(vaoId != 0 && vboId != 0) { "ENERGY_STREAM_BUFFER_FAILED" }
    }

    fun draw(canvasSize: Float, targetRect: OrbGlyphParticleData.TargetRect, elapsedMs: Float) {
        if (paths.isEmpty() || uploadedVertices == 0) return
        val shader = checkNotNull(program)
        shader.use()
        GLES30.glUniform2f(shader.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform1f(shader.uniform("uElapsedMs"), elapsedMs)
        GLES30.glBindVertexArray(vaoId)
        paths.forEach { path ->
            val stream = path.stream
            GLES30.glUniform1f(shader.uniform("uFrontStartMs"), stream.frontStartMs)
            GLES30.glUniform1f(shader.uniform("uFrontEndMs"), stream.frontEndMs)
            GLES30.glUniform1f(shader.uniform("uPhaseOpacity"), phaseVisibility(stream.authoredPhaseVisibility, elapsedMs))
            GLES30.glUniform1f(shader.uniform("uFlowOpacity"), stream.flowOpacity.coerceIn(0f, 1f))
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, path.firstVertex, path.vertexCount)
        }
        GLES30.glBindVertexArray(0)
    }

    private fun phaseVisibility(values: FloatArray, elapsedMs: Float): Float {
        val keys = floatArrayOf(0f, 320f, 960f, 1760f, 2560f, 3200f)
        if (elapsedMs <= keys.first()) return values.first()
        if (elapsedMs >= keys.last()) return values.last()
        for (index in 0 until keys.lastIndex) if (elapsedMs <= keys[index + 1]) {
            val t = (elapsedMs - keys[index]) / (keys[index + 1] - keys[index])
            return values[index] + (values[index + 1] - values[index]) * t
        }
        return values.last()
    }

    fun release() {
        program?.release(); program = null
        if (vboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
        if (vaoId != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
        vboId = 0; vaoId = 0
        streams = emptyList(); paths = emptyList(); uploadedVertices = 0
    }

    fun abandonContext() {
        program = null; vboId = 0; vaoId = 0
        streams = emptyList(); paths = emptyList(); uploadedVertices = 0
    }

    companion object { private const val FLOATS_PER_VERTEX = 8 }
}
