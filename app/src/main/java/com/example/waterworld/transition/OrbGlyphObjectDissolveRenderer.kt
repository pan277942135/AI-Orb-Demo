package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.TransitionGlStateSnapshot
import com.example.waterworld.WaterWorldProgram
import com.example.waterworld.WaterWorldRenderTarget
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Applies the independent T=0 object mask to each original RenderGraph draw before it reaches the scene FBO. */
internal class OrbGlyphObjectDissolveRenderer {
    private var stencilProgram: WaterWorldProgram? = null
    private var atlasTextures = IntArray(0)
    private var atlas: TransitionObjectMaskAtlas? = null
    private var curveLutTextureId = 0
    private var curveLut: ObjectCurveLut? = null

    val hasUploadedAtlas: Boolean get() = atlas != null && atlasTextures.isNotEmpty()
    val hasUploadedCurveLut: Boolean get() = curveLut != null && curveLutTextureId != 0
    val uploadedAtlasTextureIds: List<Int> get() = atlasTextures.toList()
    val uploadedCurveLutTextureId: Int get() = curveLutTextureId
    val stencilProgramId: Int get() = stencilProgram?.id ?: 0

    /** True when the A18-admitted stencil program is still valid for the given GL context generation. */
    fun isProgramLive(expectedContextGeneration: Long): Boolean =
        stencilProgram?.isLive(expectedContextGeneration) == true

    fun prepareProgram(glContextGeneration: Long): ShaderProgramReadinessReceipt {
        return beginProgramAdmission(glContextGeneration).completeSynchronously()
    }

    fun beginProgramAdmission(glContextGeneration: Long): ShaderProgramReadinessAdmission {
        val program = stencilProgram ?: OrbGlyphShaders.compileProgram(
            fragmentSource = OrbGlyphShaders.OBJECT_DISSOLVE_STENCIL_FRAGMENT,
            programLabel = "OrbGlyph.ObjectDissolveStencil",
            glContextGeneration = glContextGeneration,
            requiredUniforms = listOf(
                "uMaskAtlas", "uCurveLut", "uCanvasSize", "uAtlasSize", "uSourceBounds", "uAtlasRect",
                "uProgress", "uCurveRow", "uSeed", "uFrontDirection", "uResidualVisibility",
            ),
            samplerUnitBindings = mapOf("uMaskAtlas" to 0, "uCurveLut" to 1),
            validateReadiness = false,
        ).also { stencilProgram = it }
        return program.beginReadinessAdmission(
            glContextGeneration,
            requiredUniforms = listOf(
                "uMaskAtlas", "uCurveLut", "uCanvasSize", "uAtlasSize", "uSourceBounds", "uAtlasRect",
                "uProgress", "uCurveRow", "uSeed", "uFrontDirection", "uResidualVisibility",
            ),
            samplerUnitBindings = mapOf("uMaskAtlas" to 0, "uCurveLut" to 1),
        )
    }

    fun uploadAtlas(maskAtlas: TransitionObjectMaskAtlas): Int {
        val maxTextureSize = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTextureSize, 0)
        val actualMax = maxTextureSize[0]
        require(actualMax >= TransitionSourceRegistry.CANVAS_SIZE) {
            "GL_MAX_TEXTURE_SIZE_TOO_SMALL:$actualMax"
        }
        require(maskAtlas.pages.all { it.width <= actualMax && it.height <= actualMax }) {
            "MASK_ATLAS_EXCEEDS_GL_MAX_TEXTURE_SIZE:$actualMax"
        }
        val state = TransitionGlStateSnapshot.capture()
        try {
            releaseTextures()
            checkNotNull(stencilProgram) { "ORB_GLYPH_DISSOLVE_SHADER_NOT_ADMITTED" }
            atlasTextures = IntArray(maskAtlas.pages.size)
            GLES30.glGenTextures(atlasTextures.size, atlasTextures, 0)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            maskAtlas.pages.forEach { page ->
                val textureId = atlasTextures[page.index]
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                val pixels = ByteBuffer.allocateDirect(page.pixelsR8.size).order(ByteOrder.nativeOrder())
                pixels.put(page.pixelsR8).position(0)
                GLES30.glTexImage2D(
                    GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8,
                    page.width, page.height, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, pixels,
                )
            }
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphObjectDissolveRenderer.uploadAtlas")
            atlas = maskAtlas
            return actualMax
        } catch (error: Throwable) {
            releaseTextures()
            throw error
        } finally {
            state.restore()
        }
    }

    /**
     * Uploads the authored 46-object curve atlas (RG8: R = shape retention, G = particle release).
     * The dissolve stencil shader samples this texture per object row, so the authored curves drive
     * the GPU pass instead of a fixed CPU smoothstep.
     */
    fun uploadCurveLut(lut: ObjectCurveLut): Int {
        checkNotNull(stencilProgram) { "ORB_GLYPH_DISSOLVE_SHADER_NOT_ADMITTED" }
        val state = TransitionGlStateSnapshot.capture()
        try {
            if (curveLutTextureId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(curveLutTextureId), 0)
                curveLutTextureId = 0
            }
            val textureId = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            val pixels = ByteBuffer.allocateDirect(lut.rg8.size).order(ByteOrder.nativeOrder())
                .apply { put(lut.rg8).position(0) }
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, lut.width, lut.height, 0,
                GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, pixels,
            )
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphObjectDissolveRenderer.uploadCurveLut")
            curveLutTextureId = textureId
            curveLut = lut
            return textureId
        } catch (error: Throwable) {
            curveLutTextureId = 0
            curveLut = null
            throw error
        } finally {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            state.restore()
        }
    }

    /** Draws the same object through the existing graph/material/depth path, rejecting only its own dissolved pixels. */
    fun drawObject(
        target: WaterWorldRenderTarget,
        sourceObjectId: String,
        elapsedMs: Float,
        dissolves: List<TransitionObjectDissolve>,
        fullscreenVao: Int,
        block: () -> Unit,
    ) {
        val currentAtlas = atlas
        val textureIds = atlasTextures
        if (currentAtlas == null || textureIds.isEmpty()) {
            block()
            return
        }
        check(curveLutTextureId != 0 && curveLut != null) { "OBJECT_CURVE_LUT_NOT_UPLOADED" }
        val track = dissolves.singleOrNull { it.sourceObjectId == sourceObjectId }
        if (track == null) {
            block()
            return
        }
        val layer = checkNotNull(currentAtlas.layersByObjectId[sourceObjectId]) {
            "DISSOLVE_MASK_LAYER_MISSING:$sourceObjectId"
        }
        // Object-local normalized time; the authored retention/release curves are evaluated on the GPU.
        val progress = ((elapsedMs - track.releaseStartMs) / track.dissolveDurationMs.coerceAtLeast(1f)).coerceIn(0f, 1f)
        if (progress <= 0.001f) {
            block()
            return
        }
        check(layer.sampleCount > 0 && layer.nonzeroPixelCount > 0L) { "EMPTY_OBJECT_DISSOLVE_MASK:$sourceObjectId" }
        val state = TransitionGlStateSnapshot.capture()
        try {
            val bounds = layer.sourceBounds
            target.bind()
            // Every object draw can cover pixels outside its source bounds through the live mesh.
            // Clear the complete stencil plane before writing this object's retained pixels.
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            GLES30.glDisable(GLES30.GL_STENCIL_TEST)
            GLES30.glStencilMask(0xff)
            GLES30.glClearStencil(0)
            GLES30.glClear(GLES30.GL_STENCIL_BUFFER_BIT)
            GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
            GLES30.glScissor(
                bounds.left,
                target.height - bounds.top - bounds.height,
                bounds.width,
                bounds.height,
            )
            GLES30.glEnable(GLES30.GL_STENCIL_TEST)
            GLES30.glStencilMask(0xff)
            GLES30.glStencilFunc(GLES30.GL_ALWAYS, 1, 0xff)
            GLES30.glStencilOp(GLES30.GL_KEEP, GLES30.GL_KEEP, GLES30.GL_REPLACE)
            GLES30.glColorMask(false, false, false, false)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(false)
            GLES30.glDisable(GLES30.GL_BLEND)

            val page = currentAtlas.pages[layer.atlasPage]
            val shader = checkNotNull(stencilProgram)
            shader.use()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureIds[layer.atlasPage])
            GLES30.glUniform1i(shader.uniform("uMaskAtlas"), 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveLutTextureId)
            GLES30.glUniform1i(shader.uniform("uCurveLut"), 1)
            GLES30.glUniform1f(
                shader.uniform("uCurveRow"),
                ((track.curveRow.coerceAtLeast(0) + 0.5f) / checkNotNull(curveLut) { "OBJECT_CURVE_LUT_MISSING" }.height.toFloat()),
            )
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glUniform2f(shader.uniform("uCanvasSize"), target.size.toFloat(), target.height.toFloat())
            GLES30.glUniform2f(shader.uniform("uAtlasSize"), page.width.toFloat(), page.height.toFloat())
            GLES30.glUniform4f(
                shader.uniform("uSourceBounds"),
                bounds.left.toFloat(), bounds.top.toFloat(),
                (bounds.right + 1).toFloat(), (bounds.bottom + 1).toFloat(),
            )
            GLES30.glUniform4f(
                shader.uniform("uAtlasRect"),
                layer.atlasRect.x.toFloat(), layer.atlasRect.y.toFloat(),
                layer.atlasRect.width.toFloat(), layer.atlasRect.height.toFloat(),
            )
            GLES30.glUniform1f(shader.uniform("uProgress"), progress)
            val localDirectionX = track.frontDirectionX * bounds.width.toFloat()
            val localDirectionY = track.frontDirectionY * bounds.height.toFloat()
            val directionLength = kotlin.math.hypot(localDirectionX, localDirectionY).coerceAtLeast(1f)
            GLES30.glUniform2f(
                shader.uniform("uFrontDirection"),
                localDirectionX / directionLength,
                localDirectionY / directionLength,
            )
            GLES30.glUniform1f(shader.uniform("uResidualVisibility"), track.residualVisibility.coerceIn(0f, 1f))
            GLES30.glUniform1ui(shader.uniform("uSeed"), layer.deterministicSeed.toInt())
            GLES30.glBindVertexArray(fullscreenVao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            GLES30.glBindVertexArray(0)

            // Restore material, framebuffer, depth, and blend state; retain the per-object stencil contents.
            state.restore()
            GLES30.glEnable(GLES30.GL_STENCIL_TEST)
            GLES30.glStencilMask(0x00)
            // The prepass writes 1 for pixels that survive dissolve, so the original draw must keep only 1s.
            GLES30.glStencilFunc(GLES30.GL_EQUAL, RETAINED_STENCIL_VALUE, 0xff)
            GLES30.glStencilOp(GLES30.GL_KEEP, GLES30.GL_KEEP, GLES30.GL_KEEP)
            block()
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphObjectDissolveRenderer.drawObject:$sourceObjectId")
        } finally {
            state.restore()
        }
    }

    fun release() {
        stencilProgram?.release()
        stencilProgram = null
        releaseTextures()
        atlas = null
        releaseCurveLut()
    }

    fun abandonContext() {
        stencilProgram = null
        atlasTextures = IntArray(0)
        atlas = null
        curveLutTextureId = 0
        curveLut = null
    }

    private fun releaseTextures() {
        if (atlasTextures.isNotEmpty()) GLES30.glDeleteTextures(atlasTextures.size, atlasTextures, 0)
        atlasTextures = IntArray(0)
    }

    private fun releaseCurveLut() {
        if (curveLutTextureId != 0) GLES30.glDeleteTextures(1, intArrayOf(curveLutTextureId), 0)
        curveLutTextureId = 0
        curveLut = null
    }

    internal companion object {
        const val RETAINED_STENCIL_VALUE = 1

        fun retainsStencilValue(value: Int): Boolean = value == RETAINED_STENCIL_VALUE
    }
}
