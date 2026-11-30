package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import java.nio.ByteBuffer

/** Uses the scene's actual EnvironmentKeep render, masked by the union of real captured Orb sources. */
internal class OrbGlyphBackgroundRestoreRenderer {
    private var program: WaterWorldProgram? = null
    private var dissolveMaskTextureId = 0
    private var width = 0
    private var height = 0

    fun uploadMask(maskTopLeft: ByteArray, width: Int, height: Int) {
        require(maskTopLeft.size == width * height && width > 0 && height > 0)
        if (program == null) program = OrbGlyphShaders.compileProgram(fragmentSource = OrbGlyphShaders.BACKGROUND_RESTORE_FRAGMENT)
        if (dissolveMaskTextureId == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            dissolveMaskTextureId = ids[0]
        }
        val previousActiveTexture = IntArray(1)
        val previousTextureBinding = IntArray(1)
        val previousUnpackAlignment = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_ACTIVE_TEXTURE, previousActiveTexture, 0)
        GLES30.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D, previousTextureBinding, 0)
        GLES30.glGetIntegerv(GLES30.GL_UNPACK_ALIGNMENT, previousUnpackAlignment, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dissolveMaskTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val pixels = ByteBuffer.allocateDirect(maskTopLeft.size)
        pixels.put(maskTopLeft).position(0)
        if (this.width == width && this.height == height) {
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, width, height, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, pixels)
        } else {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, width, height, 0,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, pixels,
            )
            this.width = width
            this.height = height
        }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, previousUnpackAlignment[0])
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, previousTextureBinding[0])
        GLES30.glActiveTexture(previousActiveTexture[0])
        OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphBackgroundRestoreRenderer.uploadMask")
    }

    fun draw(environmentTextureId: Int, fullscreenVao: Int, eraseProgress: Float) {
        if (eraseProgress <= 0.001f || dissolveMaskTextureId == 0) return
        val shader = checkNotNull(program)
        shader.use()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, environmentTextureId)
        GLES30.glUniform1i(shader.uniform("uEnvironmentTex"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, dissolveMaskTextureId)
        GLES30.glUniform1i(shader.uniform("uDissolveMask"), 1)
        GLES30.glUniform1f(shader.uniform("uEraseProgress"), eraseProgress.coerceIn(0f, 1f))
        GLES30.glBindVertexArray(fullscreenVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindVertexArray(0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    fun release() {
        program?.release(); program = null
        if (dissolveMaskTextureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(dissolveMaskTextureId), 0)
            dissolveMaskTextureId = 0
        }
        width = 0
        height = 0
    }
}
