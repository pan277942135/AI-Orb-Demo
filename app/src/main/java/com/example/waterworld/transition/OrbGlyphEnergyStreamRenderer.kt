package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Draws each source's independent cubic flow as a tapered GPU ribbon, in addition to its particles. */
internal class OrbGlyphEnergyStreamRenderer {
    private var program: WaterWorldProgram? = null
    private var vaoId = 0
    private var vboId = 0
    private var streams: List<TransitionEnergyStream> = emptyList()
    private var uploadedVertices = 0

    val hasUploadedStreams: Boolean get() = streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT && vaoId != 0 && vboId != 0
    val uploadedStreamCount: Int get() = streams.size
    val uploadedVaoId: Int get() = vaoId
    val uploadedBufferId: Int get() = vboId
    val uploadedProgramId: Int get() = program?.id ?: 0

    fun prepareProgram(glContextGeneration: Long): ShaderProgramReadinessReceipt {
        return beginProgramAdmission(glContextGeneration).completeSynchronously()
    }

    fun beginProgramAdmission(glContextGeneration: Long): ShaderProgramReadinessAdmission {
        val prepared = program ?: OrbGlyphShaders.compileProgram(
            vertexSource = OrbGlyphShaders.ENERGY_STREAM_VERTEX,
            fragmentSource = OrbGlyphShaders.ENERGY_STREAM_FRAGMENT,
            programLabel = "OrbGlyph.EnergyStream",
            glContextGeneration = glContextGeneration,
            requiredUniforms = listOf(
                "uCanvas", "uSource", "uControlA", "uControlB", "uTargetRect", "uTargetGlyphRange",
                "uFlowWidth", "uElapsedMs", "uReleaseStartMs", "uTravelDurationMs", "uSourceColor", "uFlowOpacity",
            ),
            validateReadiness = false,
        ).also { program = it }
        return prepared.beginReadinessAdmission(
            glContextGeneration,
            requiredUniforms = listOf(
                "uCanvas", "uSource", "uControlA", "uControlB", "uTargetRect", "uTargetGlyphRange",
                "uFlowWidth", "uElapsedMs", "uReleaseStartMs", "uTravelDurationMs", "uSourceColor", "uFlowOpacity",
            ),
        )
    }

    fun upload(streams: List<TransitionEnergyStream>) {
        require(streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT)
        ensureInitialized()
        val verticesPerStream = (STRIP_SEGMENTS + 1) * 2
        val vertices = FloatArray(streams.size * verticesPerStream * 2)
        var offset = 0
        repeat(streams.size) {
            for (index in 0..STRIP_SEGMENTS) {
                val t = index.toFloat() / STRIP_SEGMENTS
                vertices[offset++] = t; vertices[offset++] = -1f
                vertices[offset++] = t; vertices[offset++] = 1f
            }
        }
        val buffer = ByteBuffer.allocateDirect(vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buffer.put(vertices).position(0)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, buffer, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 2 * 4, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindVertexArray(0)
        this.streams = streams.toList()
        uploadedVertices = verticesPerStream
        OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphEnergyStreamRenderer.upload")
    }

    private fun ensureInitialized() {
        if (program == null) {
            error("ORB_GLYPH_ENERGY_STREAM_SHADER_NOT_ADMITTED")
        }
        if (vaoId == 0) {
            val ids = IntArray(1)
            GLES30.glGenVertexArrays(1, ids, 0)
            vaoId = ids[0]
        }
        if (vboId == 0) {
            val ids = IntArray(1)
            GLES30.glGenBuffers(1, ids, 0)
            vboId = ids[0]
        }
        check(vaoId != 0 && vboId != 0) { "ENERGY_STREAM_BUFFER_FAILED" }
    }

    fun draw(
        canvasSize: Float,
        targetRect: OrbGlyphParticleData.TargetRect,
        elapsedMs: Float,
    ) {
        if (streams.isEmpty() || uploadedVertices == 0) return
        val shader = checkNotNull(program)
        shader.use()
        GLES30.glUniform2f(shader.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform4f(shader.uniform("uTargetRect"), targetRect.left, targetRect.top, targetRect.right, targetRect.bottom)
        GLES30.glUniform1f(shader.uniform("uElapsedMs"), elapsedMs)
        GLES30.glBindVertexArray(vaoId)
        streams.forEachIndexed { index, stream ->
            GLES30.glUniform2f(shader.uniform("uSource"), stream.sourcePositionX, stream.sourcePositionY)
            GLES30.glUniform2f(shader.uniform("uControlA"), stream.controlPointAX, stream.controlPointAY)
            GLES30.glUniform2f(shader.uniform("uControlB"), stream.controlPointBX, stream.controlPointBY)
            GLES30.glUniform4f(
                shader.uniform("uTargetGlyphRange"),
                stream.targetGlyphRange[0], stream.targetGlyphRange[1],
                stream.targetGlyphRange[2], stream.targetGlyphRange[3],
            )
            GLES30.glUniform1f(shader.uniform("uFlowWidth"), stream.flowWidth)
            GLES30.glUniform1f(shader.uniform("uReleaseStartMs"), stream.releaseStartMs)
            GLES30.glUniform1f(shader.uniform("uTravelDurationMs"), stream.travelDurationMs)
            GLES30.glUniform3fv(shader.uniform("uSourceColor"), 1, stream.sourceColor, 0)
            GLES30.glUniform1f(shader.uniform("uFlowOpacity"), stream.flowOpacity)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, index * uploadedVertices, uploadedVertices)
        }
        GLES30.glBindVertexArray(0)
    }

    fun release() {
        program?.release(); program = null
        if (vboId != 0) { GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0); vboId = 0 }
        if (vaoId != 0) { GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0); vaoId = 0 }
        streams = emptyList()
        uploadedVertices = 0
    }

    fun abandonContext() {
        program = null
        vboId = 0
        vaoId = 0
        streams = emptyList()
        uploadedVertices = 0
    }

    companion object { private const val STRIP_SEGMENTS = 32 }
}
