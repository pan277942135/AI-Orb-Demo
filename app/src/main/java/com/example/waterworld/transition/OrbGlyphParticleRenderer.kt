package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Static VAO/VBO for the mask-sampled, per-source 32768 particle population. */
internal class OrbGlyphParticleRenderer {
    private companion object { const val PARTICLE_RELEASE_OFFSET = 11 }

    private var program: WaterWorldProgram? = null
    private var vaoId = 0
    private var vboId = 0
    private var particleCount = 0
    private var bufferCapacityBytes = 0
    private var uploadCount = 0
    private var delayedFishParticleCount = 0

    val currentUploadCount: Int get() = uploadCount
    val currentDelayedFishParticleCount: Int get() = delayedFishParticleCount
    val hasUploadedBuffer: Boolean get() = vaoId != 0 && vboId != 0 && particleCount > 0
    val uploadedVaoId: Int get() = vaoId
    val uploadedBufferId: Int get() = vboId
    val uploadedProgramId: Int get() = program?.id ?: 0

    fun prepareProgram(glContextGeneration: Long): ShaderProgramReadinessReceipt {
        return beginProgramAdmission(glContextGeneration).completeSynchronously()
    }

    fun beginProgramAdmission(glContextGeneration: Long): ShaderProgramReadinessAdmission {
        val prepared = program ?: OrbGlyphShaders.compileProgram(
            vertexSource = OrbGlyphShaders.PARTICLE_VERTEX,
            fragmentSource = OrbGlyphShaders.PARTICLE_FRAGMENT,
            programLabel = "OrbGlyph.Particle",
            glContextGeneration = glContextGeneration,
            requiredUniforms = listOf("uCanvas", "uTargetRect", "uElapsedMs", "uGlyphFillProgress", "uPointAlpha"),
            validateReadiness = false,
        ).also { program = it }
        return prepared.beginReadinessAdmission(
            glContextGeneration,
            requiredUniforms = listOf("uCanvas", "uTargetRect", "uElapsedMs", "uGlyphFillProgress", "uPointAlpha"),
        )
    }

    fun ensureInitialized() {
        if (program == null) {
            error("ORB_GLYPH_PARTICLE_SHADER_NOT_ADMITTED")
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
        if (vaoId == 0 || vboId == 0) {
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.PARTICLE_BUFFER_FAILED,
                "PARTICLE_BUFFER_FAILED: VAO/VBO allocation failed",
            )
        }
    }

    fun uploadParticles(data: TransitionParticleBufferData) {
        ensureInitialized()
        try {
            val byteSize = data.vertexFloats.size * 4
            val buffer = ByteBuffer.allocateDirect(byteSize).order(ByteOrder.nativeOrder()).asFloatBuffer()
            buffer.put(data.vertexFloats).position(0)
            delayedFishParticleCount = 0
            if (data.particleLineage.size == data.particleCount) {
                data.particleLineage.forEachIndexed { particleIndex, lineage ->
                    if (OrbGlyphLiquidTimeline.isFishSource(lineage.sourceObjectId)) {
                        val releaseOffset = particleIndex * TransitionParticleBufferData.FLOATS_PER_PARTICLE + PARTICLE_RELEASE_OFFSET
                        val delayed = OrbGlyphLiquidTimeline.particleReleaseMs(
                            lineage.sourceObjectId,
                            data.vertexFloats[releaseOffset],
                        )
                        if (delayed > data.vertexFloats[releaseOffset]) {
                            buffer.put(releaseOffset, delayed)
                            delayedFishParticleCount++
                        }
                    }
                }
            }
            buffer.position(0)
            GLES30.glBindVertexArray(vaoId)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
            if (bufferCapacityBytes != byteSize) {
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, byteSize, buffer, GLES30.GL_STATIC_DRAW)
                bufferCapacityBytes = byteSize
            } else {
                GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, byteSize, buffer)
            }
            val stride = TransitionParticleBufferData.STRIDE_BYTES
            attribute(0, 2, stride, 0)
            attribute(1, 2, stride, 2 * 4)
            attribute(2, 2, stride, 4 * 4)
            attribute(3, 2, stride, 6 * 4)
            attribute(4, 2, stride, 8 * 4)
            attribute(5, 4, stride, 10 * 4)
            attribute(6, 4, stride, 14 * 4)
            attribute(7, 2, stride, 18 * 4)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            GLES30.glBindVertexArray(0)
            particleCount = data.particleCount
            uploadCount++
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphParticleRenderer.uploadParticles")
        } catch (error: OrbGlyphTransitionException) {
            throw error
        } catch (error: Throwable) {
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.PARTICLE_BUFFER_FAILED,
                "PARTICLE_BUFFER_FAILED: ${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
    }

    private fun attribute(location: Int, components: Int, stride: Int, byteOffset: Int) {
        GLES30.glEnableVertexAttribArray(location)
        GLES30.glVertexAttribPointer(location, components, GLES30.GL_FLOAT, false, stride, byteOffset)
    }

    fun draw(
        canvasSize: Float,
        targetRect: OrbGlyphParticleData.TargetRect,
        elapsedMs: Float,
        glyphFillProgress: Float,
        pointAlpha: Float,
    ) {
        if (pointAlpha <= 0.001f || !hasUploadedBuffer) return
        val shader = checkNotNull(program)
        shader.use()
        GLES30.glUniform2f(shader.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform4f(shader.uniform("uTargetRect"), targetRect.left, targetRect.top, targetRect.right, targetRect.bottom)
        GLES30.glUniform1f(shader.uniform("uElapsedMs"), elapsedMs)
        GLES30.glUniform1f(shader.uniform("uGlyphFillProgress"), glyphFillProgress.coerceIn(0f, 1f))
        GLES30.glUniform1f(shader.uniform("uPointAlpha"), pointAlpha.coerceIn(0f, 1f))
        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, particleCount)
        GLES30.glBindVertexArray(0)
    }

    /**
     * Releases only attempt-scoped resources (VAO/VBO/upload counts). The program belongs to the GL
     * context generation and is intentionally retained so the next attempt can reuse the program
     * admitted during A18 without recompiling or re-admitting it after source capture.
     */
    fun releaseAttemptResources() {
        if (vboId != 0) { GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0); vboId = 0 }
        if (vaoId != 0) { GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0); vaoId = 0 }
        particleCount = 0
        bufferCapacityBytes = 0
        delayedFishParticleCount = 0
    }

    /** True when the A18-admitted program is still valid for the given GL context generation. */
    fun isProgramLive(expectedContextGeneration: Long): Boolean =
        program?.isLive(expectedContextGeneration) == true

    /** Context-level release. Only called when the renderer is truly destroyed. */
    fun release() {
        releaseAttemptResources()
        program?.release(); program = null
    }

    fun abandonContext() {
        program = null
        vaoId = 0
        vboId = 0
        particleCount = 0
        bufferCapacityBytes = 0
        delayedFishParticleCount = 0
    }
}
