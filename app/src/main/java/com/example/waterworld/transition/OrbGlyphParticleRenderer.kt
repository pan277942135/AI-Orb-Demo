package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Static-VAO/VBO GLES 3.0 particle renderer (`GL_POINTS`, N=4096, 20-byte stride).
 *
 * Allocates and uploads vertex data ONCE per transition via [uploadParticles]; never calls
 * `glBufferData` per frame.
 */
internal class OrbGlyphParticleRenderer {

    private var program: WaterWorldProgram? = null
    private var vaoId: Int = 0
    private var vboId: Int = 0
    private var particleCount: Int = 0
    private var bufferCapacityBytes: Int = 0
    private var uploadCount: Int = 0

    val currentUploadCount: Int get() = uploadCount
    val hasUploadedBuffer: Boolean get() = vaoId != 0 && vboId != 0 && particleCount > 0

    fun ensureInitialized() {
        if (program == null) {
            program = OrbGlyphShaders.compileProgram(
                vertexSource = OrbGlyphShaders.PARTICLE_VERTEX,
                fragmentSource = OrbGlyphShaders.PARTICLE_FRAGMENT,
            )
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
                "PARTICLE_BUFFER_FAILED: failed to allocate VAO/VBO",
            )
        }
    }

    fun uploadParticles(data: OrbGlyphParticleData.ParticleBufferData) {
        ensureInitialized()
        try {
            val floats = data.vertexFloats
            val byteSize = floats.size * 4
            val nativeBuffer = ByteBuffer.allocateDirect(byteSize)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            nativeBuffer.put(floats)
            nativeBuffer.position(0)

            GLES30.glBindVertexArray(vaoId)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
            if (bufferCapacityBytes != byteSize) {
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, byteSize, nativeBuffer, GLES30.GL_STATIC_DRAW)
                bufferCapacityBytes = byteSize
            } else {
                GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, byteSize, nativeBuffer)
            }

            val stride = OrbGlyphParticleData.STRIDE_BYTES
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, stride, 0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride, 2 * 4)
            GLES30.glEnableVertexAttribArray(2)
            GLES30.glVertexAttribPointer(2, 1, GLES30.GL_FLOAT, false, stride, 4 * 4)

            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            GLES30.glBindVertexArray(0)

            particleCount = data.particleCount
            uploadCount++
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphParticleRenderer.uploadParticles")
        } catch (err: OrbGlyphTransitionException) {
            throw err
        } catch (err: Throwable) {
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.PARTICLE_BUFFER_FAILED,
                "PARTICLE_BUFFER_FAILED: ${err.message ?: err.javaClass.simpleName}",
                err,
            )
        }
    }

    fun draw(
        sourceTextureId: Int,
        canvasSize: Float,
        targetRect: OrbGlyphParticleData.TargetRect,
        morph: Float,
        pointAlpha: Float,
    ) {
        if (pointAlpha <= 0.001f || !hasUploadedBuffer) return
        val prog = checkNotNull(program) { "Particle program not initialized" }
        prog.use()
        GLES30.glUniform2f(prog.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform4f(
            prog.uniform("uTargetRect"),
            targetRect.left,
            targetRect.top,
            targetRect.right,
            targetRect.bottom,
        )
        GLES30.glUniform1f(prog.uniform("uMorph"), morph.coerceIn(0f, 1f))
        GLES30.glUniform1f(prog.uniform("uPointAlpha"), pointAlpha.coerceIn(0f, 1f))

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTextureId)
        GLES30.glUniform1i(prog.uniform("uSourceTex"), 0)

        GLES30.glBindVertexArray(vaoId)
        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, particleCount)
        GLES30.glBindVertexArray(0)
    }

    fun release() {
        program?.release()
        program = null
        if (vboId != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
            vboId = 0
        }
        if (vaoId != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
            vaoId = 0
        }
        particleCount = 0
        bufferCapacityBytes = 0
    }
}
