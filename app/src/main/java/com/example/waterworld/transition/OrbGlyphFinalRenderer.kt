package com.example.waterworld.transition

import android.opengl.GLES30
import android.opengl.GLUtils
import com.example.waterworld.WaterWorldProgram
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt

/**
 * Renders the final Chinese species glyph mask texture with a soft cyan-white glow inside [uTargetRect].
 * Uploads the glyph bitmap ONCE per transition and recycles the CPU bitmap immediately after upload.
 */
internal class OrbGlyphFinalRenderer {

    private var program: WaterWorldProgram? = null
    private var glyphTextureId: Int = 0
    private var sdfTextureId: Int = 0
    private var texWidth: Int = 0
    private var texHeight: Int = 0

    val hasTexture: Boolean get() = glyphTextureId != 0 && texWidth > 0 && texHeight > 0
    val uploadedTextureId: Int get() = glyphTextureId
    val uploadedProgramId: Int get() = program?.id ?: 0

    fun prepareProgram(glContextGeneration: Long): ShaderProgramReadinessReceipt {
        return beginProgramAdmission(glContextGeneration).completeSynchronously()
    }

    fun beginProgramAdmission(glContextGeneration: Long): ShaderProgramReadinessAdmission {
        val prepared = program ?: OrbGlyphShaders.compileProgram(
            fragmentSource = OrbGlyphShaders.FINAL_GLYPH_FRAGMENT,
            programLabel = "OrbGlyph.FinalGlyph",
            glContextGeneration = glContextGeneration,
            requiredUniforms = listOf("uGlyphTex", "uSdfTex", "uCanvas", "uTargetRect", "uGlyphOpacity"),
            samplerUnitBindings = mapOf("uGlyphTex" to 0, "uSdfTex" to 1),
            validateReadiness = false,
        ).also { program = it }
        return prepared.beginReadinessAdmission(
            glContextGeneration,
            requiredUniforms = listOf("uGlyphTex", "uSdfTex", "uCanvas", "uTargetRect", "uGlyphOpacity"),
            samplerUnitBindings = mapOf("uGlyphTex" to 0, "uSdfTex" to 1),
        )
    }

    fun ensureInitialized() {
        if (program == null) {
            error("ORB_GLYPH_FINAL_GLYPH_SHADER_NOT_ADMITTED")
        }
    }

    fun uploadGlyphMask(mask: OrbGlyphTextMaskFactory.GlyphMask) {
        ensureInitialized()
        try {
            if (glyphTextureId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(glyphTextureId), 0)
                glyphTextureId = 0
            }
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            glyphTextureId = ids[0]
            texWidth = mask.width
            texHeight = mask.height

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glyphTextureId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, mask.bitmap, 0)
            if (sdfTextureId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(sdfTextureId), 0)
                sdfTextureId = 0
            }
            val sdfIds = IntArray(1)
            GLES30.glGenTextures(1, sdfIds, 0)
            sdfTextureId = sdfIds[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sdfTextureId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            val oldPack = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_UNPACK_ALIGNMENT, oldPack, 0)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, mask.width, mask.height, 0,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE,
                java.nio.ByteBuffer.allocateDirect(mask.glyphSdf.size).put(mask.glyphSdf).apply { position(0) },
            )
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, oldPack[0])
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphFinalRenderer.uploadGlyphMask")
        } finally {
            mask.recycle()
        }
    }

    fun draw(
        fullscreenVao: Int,
        canvasSize: Float,
        targetRect: OrbGlyphParticleData.TargetRect,
        glyphOpacity: Float,
    ) {
        if (glyphOpacity <= 0.001f || !hasTexture) return
        val prog = checkNotNull(program) { "Final glyph program not initialized" }
        prog.use()
        GLES30.glUniform2f(prog.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform4f(
            prog.uniform("uTargetRect"),
            targetRect.left,
            targetRect.top,
            targetRect.right,
            targetRect.bottom,
        )
        GLES30.glUniform1f(prog.uniform("uGlyphOpacity"), glyphOpacity.coerceIn(0f, 1f))

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glyphTextureId)
        GLES30.glUniform1i(prog.uniform("uGlyphTex"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sdfTextureId)
        GLES30.glUniform1i(prog.uniform("uSdfTex"), 1)

        GLES30.glBindVertexArray(fullscreenVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindVertexArray(0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    fun release() {
        program?.release()
        program = null
        if (glyphTextureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(glyphTextureId), 0)
            glyphTextureId = 0
        }
        if (sdfTextureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(sdfTextureId), 0)
            sdfTextureId = 0
        }
        texWidth = 0
        texHeight = 0
    }

    fun abandonContext() {
        program = null
        glyphTextureId = 0
        sdfTextureId = 0
        texWidth = 0
        texHeight = 0
    }
}
