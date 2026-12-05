package com.example.waterworld.transition

import android.opengl.GLES30
import android.opengl.GLUtils
import com.example.waterworld.WaterWorldProgram
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Uploads one font glyph and its verified V1.1 stroke/material fields for the existing final-text pass. */
internal class OrbGlyphFinalRenderer {
    private var program: WaterWorldProgram? = null
    private var glyphTextureId = 0
    private var sdfTextureId = 0
    private var strokeProgressTextureId = 0
    private var materialTextureIds = LinkedHashMap<String, Int>()
    private var texWidth = 0
    private var texHeight = 0
    private var strokeStartMs = 0f
    private var strokeEndMs = 0f
    private var materialPreset: VisualCrystalMaterialPreset? = null
    private var materialEnabled = false

    val hasTexture: Boolean get() = glyphTextureId != 0 && texWidth > 0 && texHeight > 0
    val uploadedTextureId: Int get() = glyphTextureId
    val uploadedProgramId: Int get() = program?.id ?: 0
    val uploadedStrokeTextureId: Int get() = strokeProgressTextureId
    val uploadedMaterialTextureIds: Map<String, Int> get() = materialTextureIds.toMap()
    val isCrucianMaterialActive: Boolean get() = materialEnabled && materialTextureIds.size == REQUIRED_MATERIAL_FIELDS.size

    private val requiredUniforms = listOf(
        "uGlyphTex", "uSdfTex", "uStrokeProgressTex", "uMaterialFillTex", "uMaterialSdfTex",
        "uMaterialHeightTex", "uMaterialNormalTex", "uMaterialBevelTex", "uDirectionalHighlightTex",
        "uGoldEdgeTex", "uVolumeGlowTex", "uEnvironmentTex", "uCanvas", "uTargetRect",
        "uGlyphOpacity", "uCrystalProgress", "uStrokeRevealProgress", "uStrokePhaseOpacity",
        "uStrokeEnabled", "uMaterialEnabled", "uMaterialBaseColor", "uCrystalColor", "uMaterialTuning",
        "uAccentTuning", "uHighlightDirection", "uGlowRadius",
    )

    fun prepareProgram(glContextGeneration: Long): ShaderProgramReadinessReceipt =
        beginProgramAdmission(glContextGeneration).completeSynchronously()

    fun beginProgramAdmission(glContextGeneration: Long): ShaderProgramReadinessAdmission {
        val bindings = linkedMapOf(
            "uGlyphTex" to 0, "uSdfTex" to 1, "uStrokeProgressTex" to 2, "uMaterialFillTex" to 3,
            "uMaterialSdfTex" to 4, "uMaterialHeightTex" to 5, "uMaterialNormalTex" to 6,
            "uMaterialBevelTex" to 7, "uDirectionalHighlightTex" to 8, "uGoldEdgeTex" to 9,
            "uVolumeGlowTex" to 10, "uEnvironmentTex" to 11,
        )
        val prepared = program ?: OrbGlyphShaders.compileProgram(
            fragmentSource = OrbGlyphShaders.FINAL_GLYPH_FRAGMENT,
            programLabel = "OrbGlyph.FinalGlyph",
            glContextGeneration = glContextGeneration,
            requiredUniforms = requiredUniforms,
            samplerUnitBindings = bindings,
            validateReadiness = false,
        ).also { program = it }
        return prepared.beginReadinessAdmission(
            glContextGeneration,
            requiredUniforms = requiredUniforms,
            samplerUnitBindings = bindings,
        )
    }

    fun ensureInitialized() {
        check(program != null) { "ORB_GLYPH_FINAL_GLYPH_SHADER_NOT_ADMITTED" }
    }

    fun uploadGlyphMask(
        mask: OrbGlyphTextMaskFactory.GlyphMask,
        resources: OrbGlyphVisualExecutionResources,
        useCrucianMaterial: Boolean,
    ) {
        ensureInitialized()
        try {
            deleteTextures()
            texWidth = mask.width
            texHeight = mask.height
            glyphTextureId = createTexture()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, glyphTextureId)
            setTextureSampling()
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, mask.bitmap, 0)
            sdfTextureId = uploadR8(mask.width, mask.height, mask.glyphSdf)

            if (useCrucianMaterial) {
                val strokeProgress = checkNotNull(mask.glyphStrokeProgress) { "CRUCIAN_STROKE_PROGRESS_MAP_MISSING" }
                require(strokeProgress.size == mask.width * mask.height) { "CRUCIAN_STROKE_PROGRESS_DIMENSIONS_INVALID" }
                strokeProgressTextureId = uploadR8(mask.width, mask.height, strokeProgress)
                resources.materialFields.toSortedMap().forEach { (id, field) ->
                    require(field.width > 0 && field.height > 0 && field.pixels.size == field.width * field.height * field.channels) {
                        "VISUAL_MATERIAL_FIELD_INVALID:$id"
                    }
                    materialTextureIds[id] = uploadMaterialField(field)
                }
                check(materialTextureIds.keys == REQUIRED_MATERIAL_FIELDS) { "VISUAL_MATERIAL_GPU_FIELD_SET_MISMATCH" }
                materialPreset = resources.materialPreset
                strokeStartMs = resources.crucianStrokeFormationStartMs
                strokeEndMs = resources.crucianStrokeFormationEndMs
                materialEnabled = true
            } else {
                materialPreset = null
                strokeStartMs = 0f
                strokeEndMs = 0f
                materialEnabled = false
            }
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphFinalRenderer.uploadGlyphMask")
        } finally {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            mask.recycle()
        }
    }

    private fun uploadMaterialField(field: VisualMaterialField): Int {
        val texture = createTexture()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        setTextureSampling()
        val oldAlignment = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_UNPACK_ALIGNMENT, oldAlignment, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        try {
            val format = if (field.channels == 1) GLES30.GL_RED else GLES30.GL_RGB
            val internalFormat = if (field.channels == 1) GLES30.GL_R8 else GLES30.GL_RGB8
            val pixels = ByteBuffer.allocateDirect(field.pixels.size).order(ByteOrder.nativeOrder())
                .apply { put(field.pixels).position(0) }
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, internalFormat, field.width, field.height, 0,
                format, GLES30.GL_UNSIGNED_BYTE, pixels,
            )
        } finally {
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, oldAlignment[0])
        }
        return texture
    }

    private fun uploadR8(width: Int, height: Int, pixels: ByteArray): Int {
        require(pixels.size == width * height)
        val texture = createTexture()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        setTextureSampling()
        val oldAlignment = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_UNPACK_ALIGNMENT, oldAlignment, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        try {
            val buffer = ByteBuffer.allocateDirect(pixels.size).order(ByteOrder.nativeOrder())
                .apply { put(pixels).position(0) }
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, width, height, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, buffer)
        } finally {
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, oldAlignment[0])
        }
        return texture
    }

    private fun createTexture(): Int = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]

    private fun setTextureSampling() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    fun draw(
        fullscreenVao: Int,
        canvasSize: Float,
        targetRect: OrbGlyphParticleData.TargetRect,
        elapsedMs: Float,
        crystalProgress: Float,
        environmentTextureId: Int,
        destinationTextureId: Int,
    ) {
        if (!hasTexture) return
        if (materialEnabled && environmentTextureId > 0) {
            check(environmentTextureId != destinationTextureId) { "FINAL_GLYPH_ENVIRONMENT_FBO_FEEDBACK" }
        }
        val strokePhase = if (strokeEndMs > strokeStartMs) {
            smoothstep(strokeStartMs, strokeStartMs + 120f, elapsedMs)
        } else 0f
        val strokeReveal = if (strokeEndMs > strokeStartMs) smoothstep(strokeStartMs, strokeEndMs, elapsedMs) else 1f
        val visibleOpacity = maxOf(crystalProgress.coerceIn(0f, 1f), strokePhase * 0.68f)
        if (visibleOpacity <= 0.001f) return

        val prog = checkNotNull(program) { "Final glyph program not initialized" }
        prog.use()
        GLES30.glUniform2f(prog.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform4f(prog.uniform("uTargetRect"), targetRect.left, targetRect.top, targetRect.right, targetRect.bottom)
        GLES30.glUniform1f(prog.uniform("uGlyphOpacity"), visibleOpacity)
        GLES30.glUniform1f(prog.uniform("uCrystalProgress"), crystalProgress.coerceIn(0f, 1f))
        GLES30.glUniform1f(prog.uniform("uStrokeRevealProgress"), strokeReveal)
        GLES30.glUniform1f(prog.uniform("uStrokePhaseOpacity"), strokePhase)
        GLES30.glUniform1i(prog.uniform("uStrokeEnabled"), if (strokeProgressTextureId > 0) 1 else 0)
        GLES30.glUniform1i(prog.uniform("uMaterialEnabled"), if (isCrucianMaterialActive && environmentTextureId > 0) 1 else 0)

        val preset = materialPreset
        val baseColor = preset?.baseColor ?: floatArrayOf(0.02f, 0.10f, 0.14f)
        val crystalColor = preset?.crystalColor ?: floatArrayOf(0.04f, 0.45f, 0.52f)
        GLES30.glUniform3fv(prog.uniform("uMaterialBaseColor"), 1, baseColor, 0)
        GLES30.glUniform3fv(prog.uniform("uCrystalColor"), 1, crystalColor, 0)
        GLES30.glUniform4f(
            prog.uniform("uMaterialTuning"), preset?.interiorOpacity ?: 0.9f, preset?.bevelWidth ?: 5f,
            preset?.highlightStrength ?: 0.55f, preset?.refractionOffset ?: 0f,
        )
        GLES30.glUniform4f(
            prog.uniform("uAccentTuning"), preset?.reflectionStrength ?: 0.5f, preset?.glowStrength ?: 0.25f,
            preset?.edgeGoldWeight ?: 0.2f, preset?.luminanceLimit ?: 0.96f,
        )
        val highlightDirection = preset?.highlightDirection ?: floatArrayOf(-0.42f, -0.72f, 0.55f)
        GLES30.glUniform3fv(prog.uniform("uHighlightDirection"), 1, highlightDirection, 0)
        GLES30.glUniform1f(prog.uniform("uGlowRadius"), preset?.glowRadius ?: 18f)

        val fallback = glyphTextureId
        bindTexture(prog, "uGlyphTex", 0, glyphTextureId)
        bindTexture(prog, "uSdfTex", 1, sdfTextureId)
        bindTexture(prog, "uStrokeProgressTex", 2, strokeProgressTextureId.takeIf { it > 0 } ?: fallback)
        bindTexture(prog, "uMaterialFillTex", 3, materialTexture("crucian_glyph_fill_mask", fallback))
        bindTexture(prog, "uMaterialSdfTex", 4, materialTexture("crucian_glyph_sdf", fallback))
        bindTexture(prog, "uMaterialHeightTex", 5, materialTexture("crucian_glyph_height_field", fallback))
        bindTexture(prog, "uMaterialNormalTex", 6, materialTexture("crucian_glyph_normal_map", fallback))
        bindTexture(prog, "uMaterialBevelTex", 7, materialTexture("crucian_glyph_bevel_field", fallback))
        bindTexture(prog, "uDirectionalHighlightTex", 8, materialTexture("crucian_directional_highlight_mask", fallback))
        bindTexture(prog, "uGoldEdgeTex", 9, materialTexture("crucian_gold_edge_profile", fallback))
        bindTexture(prog, "uVolumeGlowTex", 10, materialTexture("crucian_volume_glow_profile", fallback))
        bindTexture(prog, "uEnvironmentTex", 11, environmentTextureId.takeIf { it > 0 } ?: fallback)

        GLES30.glBindVertexArray(fullscreenVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindVertexArray(0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun materialTexture(id: String, fallback: Int): Int = materialTextureIds[id] ?: fallback

    private fun bindTexture(program: WaterWorldProgram, name: String, unit: Int, texture: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(program.uniform(name), unit)
    }

    private fun smoothstep(edge0: Float, edge1: Float, value: Float): Float {
        val t = ((value - edge0) / (edge1 - edge0).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun deleteTextures() {
        val ids = buildList {
            if (glyphTextureId > 0) add(glyphTextureId)
            if (sdfTextureId > 0) add(sdfTextureId)
            if (strokeProgressTextureId > 0) add(strokeProgressTextureId)
            addAll(materialTextureIds.values)
        }.distinct().toIntArray()
        if (ids.isNotEmpty()) GLES30.glDeleteTextures(ids.size, ids, 0)
        glyphTextureId = 0; sdfTextureId = 0; strokeProgressTextureId = 0
        materialTextureIds.clear(); materialEnabled = false
    }

    fun release() {
        program?.release(); program = null
        deleteTextures()
        texWidth = 0; texHeight = 0; materialPreset = null; strokeStartMs = 0f; strokeEndMs = 0f
    }

    fun abandonContext() {
        program = null; glyphTextureId = 0; sdfTextureId = 0; strokeProgressTextureId = 0
        materialTextureIds.clear(); texWidth = 0; texHeight = 0; materialPreset = null; materialEnabled = false
        strokeStartMs = 0f; strokeEndMs = 0f
    }

    companion object {
        private val REQUIRED_MATERIAL_FIELDS = setOf(
            "crucian_glyph_fill_mask", "crucian_glyph_sdf", "crucian_glyph_height_field",
            "crucian_glyph_normal_map", "crucian_glyph_bevel_field", "crucian_directional_highlight_mask",
            "crucian_gold_edge_profile", "crucian_volume_glow_profile",
        )
    }
}
