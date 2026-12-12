package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Draws the 43 authored calligraphy strokes as real crystal geometry.
 *
 * The previous implementation only revealed a Voronoi R8 coverage texture; there was no stroke
 * geometry at all. This renderer uploads one indexed mesh per authored stroke and draws each of them
 * with its own formation progress, so `KF04` shows emerging segments, `KF05` nearly complete text and
 * `KF06` the finished 「鲫鱼」 — with every already-formed stroke staying visible.
 *
 * The eight frozen crystal material fields are sampled in glyph-canvas space on top of that geometry,
 * which is what gives the finished characters their volume, bevel, ice highlights and gold edges.
 */
internal class OrbGlyphStrokeMeshRenderer {
    private data class UploadedStroke(
        val mesh: OrbGlyphStrokeMeshBuilder.StrokeMesh,
        val firstIndex: Int,
        val indexCount: Int,
    )

    private data class PreparedGeometryKey(
        val strokeCount: Int,
        val formationStartMs: Float,
        val formationEndMs: Float,
        val strokeSignature: List<String>,
        val liquidPathSignature: List<String>,
        val liquidFrontWindowSignature: List<String>,
    )

    private var program: WaterWorldProgram? = null
    private var vaoId = 0
    private var vboId = 0
    private var iboId = 0
    private var meshSet: OrbGlyphStrokeMeshBuilder.StrokeMeshSet? = null
    private var strokes: List<UploadedStroke> = emptyList()
    private var uploadedVertices = 0
    private var uploadedIndices = 0
    private var preparedSet: OrbGlyphStrokeMeshBuilder.StrokeMeshSet? = null
    private var preparedKey: PreparedGeometryKey? = null

    val hasUploadedMeshes: Boolean
        get() = strokes.size == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT &&
            vaoId != 0 && vboId != 0 && iboId != 0

    val uploadedStrokeCount: Int get() = strokes.size
    val uploadedVertexCount: Int get() = uploadedVertices
    val uploadedIndexCount: Int get() = uploadedIndices
    val uploadedVaoId: Int get() = vaoId
    val uploadedBufferId: Int get() = vboId
    val uploadedIndexBufferId: Int get() = iboId
    val uploadedProgramId: Int get() = program?.id ?: 0
    val strokeConnectionCount: Int get() = meshSet?.connections?.size ?: 0
    val liquidContactCount: Int get() = meshSet?.liquidContactCount ?: 0
    val flowConnectedStrokeCount: Int get() = meshSet?.flowConnectedStrokeCount ?: 0
    val shortStrokeCount: Int get() = meshSet?.shortStrokeCount ?: 0
    val strokeIds: List<String> get() = strokes.map { it.mesh.strokeId }

    private val requiredUniforms = listOf(
        "uMaterialFillTex", "uMaterialSdfTex", "uMaterialHeightTex", "uMaterialNormalTex",
        "uMaterialBevelTex", "uDirectionalHighlightTex", "uGoldEdgeTex", "uVolumeGlowTex",
        "uEnvironmentTex", "uCanvas", "uTargetRect", "uStrokeProgress", "uCrystalProgress",
        "uStrokeOpacity", "uMaterialBaseColor", "uCrystalColor", "uMaterialTuning", "uAccentTuning",
        "uHighlightDirection",
    )

    private val samplerBindings = linkedMapOf(
        "uMaterialFillTex" to 0, "uMaterialSdfTex" to 1, "uMaterialHeightTex" to 2,
        "uMaterialNormalTex" to 3, "uMaterialBevelTex" to 4, "uDirectionalHighlightTex" to 5,
        "uGoldEdgeTex" to 6, "uVolumeGlowTex" to 7, "uEnvironmentTex" to 8,
    )

    fun prepareProgram(glContextGeneration: Long): ShaderProgramReadinessReceipt =
        beginProgramAdmission(glContextGeneration).completeSynchronously()

    fun beginProgramAdmission(glContextGeneration: Long): ShaderProgramReadinessAdmission {
        val prepared = program ?: OrbGlyphShaders.compileProgram(
            vertexSource = OrbGlyphShaders.STROKE_CRYSTAL_VERTEX,
            fragmentSource = OrbGlyphShaders.STROKE_CRYSTAL_FRAGMENT,
            programLabel = "OrbGlyph.StrokeCrystal",
            glContextGeneration = glContextGeneration,
            requiredUniforms = requiredUniforms,
            samplerUnitBindings = samplerBindings,
            validateReadiness = false,
        ).also { program = it }
        return prepared.beginReadinessAdmission(
            glContextGeneration,
            requiredUniforms = requiredUniforms,
            samplerUnitBindings = samplerBindings,
        )
    }

    /** True when the 43 stroke meshes were already built (during prewarm) and need no rebuild. */
    val hasPreparedGeometry: Boolean
        get() = preparedSet != null && preparedSet?.meshCount == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT

    val preparedStrokeCount: Int get() = preparedSet?.meshCount ?: 0

    /**
     * Builds the 43 stroke meshes ahead of the click. This is pure CPU geometry work and needs no GL
     * context, so it belongs to the prewarm budget rather than to the post-click critical path.
     */
    fun prepareGeometry(
        strokes: List<VisualGlyphStroke>,
        formationStartMs: Float,
        formationEndMs: Float,
        liquidPaths: Collection<VisualEnergyPath> = emptyList(),
        liquidFrontWindowsByPath: Map<String, List<Pair<Float, Float>>> = emptyMap(),
    ): Int {
        val key = preparedGeometryKey(strokes, formationStartMs, formationEndMs, liquidPaths, liquidFrontWindowsByPath)
        if (hasPreparedGeometry && preparedKey == key) {
            return preparedStrokeCount
        }
        preparedSet = OrbGlyphStrokeMeshBuilder.build(
            strokes, formationStartMs, formationEndMs, liquidPaths, liquidFrontWindowsByPath,
        )
        preparedKey = key
        return preparedStrokeCount
    }

    fun upload(
        strokes: List<VisualGlyphStroke>,
        formationStartMs: Float,
        formationEndMs: Float,
        liquidPaths: Collection<VisualEnergyPath> = emptyList(),
        liquidFrontWindowsByPath: Map<String, List<Pair<Float, Float>>> = emptyMap(),
    ) {
        val key = preparedGeometryKey(strokes, formationStartMs, formationEndMs, liquidPaths, liquidFrontWindowsByPath)
        val set = preparedSet?.takeIf {
            preparedKey == key
        } ?: OrbGlyphStrokeMeshBuilder.build(
            strokes, formationStartMs, formationEndMs, liquidPaths, liquidFrontWindowsByPath,
        )
        require(set.meshCount == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT) {
            "GLYPH_STROKE_MESH_COUNT:${set.meshCount}/${OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT}"
        }
        require(set.totalVertices < 65536) { "GLYPH_STROKE_VERTEX_BUDGET_EXCEEDED:${set.totalVertices}" }
        ensureInitialized()
        val vertices = FloatArray(set.totalVertices * OrbGlyphStrokeMeshBuilder.FLOATS_PER_VERTEX)
        val indices = ShortArray(set.totalIndices)
        var vertexCursor = 0
        var indexCursor = 0
        val uploads = ArrayList<UploadedStroke>(set.meshCount)
        set.meshes.forEach { mesh ->
            System.arraycopy(
                mesh.vertices, 0, vertices,
                vertexCursor * OrbGlyphStrokeMeshBuilder.FLOATS_PER_VERTEX, mesh.vertices.size,
            )
            for (index in mesh.indices.indices) {
                indices[indexCursor + index] = (mesh.indices[index] + vertexCursor).toShort()
            }
            uploads += UploadedStroke(mesh, indexCursor, mesh.indices.size)
            vertexCursor += mesh.vertexCount
            indexCursor += mesh.indices.size
        }
        check(vertexCursor == set.totalVertices && indexCursor == set.totalIndices)

        try {
            GLES30.glBindVertexArray(vaoId)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboId)
            val vertexBuffer = ByteBuffer.allocateDirect(vertices.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(vertices).position(0) }
            GLES30.glBufferData(
                GLES30.GL_ARRAY_BUFFER, vertices.size * Float.SIZE_BYTES, vertexBuffer, GLES30.GL_STATIC_DRAW,
            )
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, iboId)
            val indexBuffer = ByteBuffer.allocateDirect(indices.size * Short.SIZE_BYTES)
                .order(ByteOrder.nativeOrder()).asShortBuffer().apply { put(indices).position(0) }
            GLES30.glBufferData(
                GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.size * Short.SIZE_BYTES, indexBuffer, GLES30.GL_STATIC_DRAW,
            )
            val stride = OrbGlyphStrokeMeshBuilder.STRIDE_BYTES
            ATTRIBUTES.forEach { attribute ->
                GLES30.glEnableVertexAttribArray(attribute.location)
                GLES30.glVertexAttribPointer(
                    attribute.location, attribute.size, GLES30.GL_FLOAT, false, stride,
                    attribute.offsetFloats * Float.SIZE_BYTES,
                )
            }
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            GLES30.glBindVertexArray(0)
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphStrokeMeshRenderer.upload")
        } catch (error: Throwable) {
            releaseBuffers()
            throw error
        }
        meshSet = set
        this.strokes = uploads
        uploadedVertices = set.totalVertices
        uploadedIndices = set.totalIndices
    }

    fun draw(
        canvasSize: Float,
        targetRect: OrbGlyphParticleData.TargetRect,
        elapsedMs: Float,
        crystalProgress: Float,
        opacity: Float,
        materialTextureIds: Map<String, Int>,
        environmentTextureId: Int,
        materialPreset: VisualCrystalMaterialPreset?,
    ) {
        if (strokes.isEmpty() || opacity <= 0.001f) return
        val shader = checkNotNull(program) { "STROKE_CRYSTAL_PROGRAM_NOT_ADMITTED" }
        val fill = materialTextureIds["crucian_glyph_fill_mask"] ?: 0
        if (fill == 0) return
        shader.use()
        GLES30.glUniform2f(shader.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform4f(
            shader.uniform("uTargetRect"),
            targetRect.left, targetRect.top, targetRect.right, targetRect.bottom,
        )
        GLES30.glUniform1f(shader.uniform("uCrystalProgress"), crystalProgress.coerceIn(0f, 1f))
        GLES30.glUniform1f(shader.uniform("uStrokeOpacity"), opacity.coerceIn(0f, 1f))
        val preset = materialPreset
        GLES30.glUniform3fv(
            shader.uniform("uMaterialBaseColor"), 1,
            preset?.baseColor ?: floatArrayOf(0.02f, 0.10f, 0.14f), 0,
        )
        GLES30.glUniform3fv(
            shader.uniform("uCrystalColor"), 1,
            preset?.crystalColor ?: floatArrayOf(0.04f, 0.45f, 0.52f), 0,
        )
        GLES30.glUniform4f(
            shader.uniform("uMaterialTuning"), preset?.interiorOpacity ?: 0.9f, preset?.bevelWidth ?: 5f,
            preset?.highlightStrength ?: 0.55f, preset?.refractionOffset ?: 0f,
        )
        GLES30.glUniform4f(
            shader.uniform("uAccentTuning"), preset?.reflectionStrength ?: 0.5f, preset?.glowStrength ?: 0.25f,
            preset?.edgeGoldWeight ?: 0.2f, preset?.luminanceLimit ?: 0.96f,
        )
        GLES30.glUniform3fv(
            shader.uniform("uHighlightDirection"), 1,
            preset?.highlightDirection ?: floatArrayOf(-0.42f, -0.72f, 0.55f), 0,
        )
        samplerBindings.forEach { (name, unit) ->
            val texture = when (name) {
                "uEnvironmentTex" -> environmentTextureId
                "uMaterialFillTex" -> materialTextureIds["crucian_glyph_fill_mask"]
                "uMaterialSdfTex" -> materialTextureIds["crucian_glyph_sdf"]
                "uMaterialHeightTex" -> materialTextureIds["crucian_glyph_height_field"]
                "uMaterialNormalTex" -> materialTextureIds["crucian_glyph_normal_map"]
                "uMaterialBevelTex" -> materialTextureIds["crucian_glyph_bevel_field"]
                "uDirectionalHighlightTex" -> materialTextureIds["crucian_directional_highlight_mask"]
                "uGoldEdgeTex" -> materialTextureIds["crucian_gold_edge_profile"]
                "uVolumeGlowTex" -> materialTextureIds["crucian_volume_glow_profile"]
                else -> null
            } ?: fill
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            GLES30.glUniform1i(shader.uniform(name), unit)
        }
        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, iboId)
        strokes.forEach { stroke ->
            val progress = OrbGlyphStrokeMeshBuilder.revealProgress(stroke.mesh, elapsedMs)
            if (progress <= 0f) return@forEach
            GLES30.glUniform1f(shader.uniform("uStrokeProgress"), progress)
            GLES30.glDrawElements(
                GLES30.GL_TRIANGLES, stroke.indexCount, GLES30.GL_UNSIGNED_SHORT,
                stroke.firstIndex * Short.SIZE_BYTES,
            )
        }
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    fun formedStrokeCount(elapsedMs: Float): Int {
        val set = meshSet ?: return 0
        return OrbGlyphStrokeMeshBuilder.formedCount(set.meshes, elapsedMs)
    }

    /** Per-stroke geometry-to-liquid join receipts for the current production attempt. */
    fun liquidFormationSnapshot(): List<Map<String, Any?>> = meshSet?.meshes
        ?.sortedBy { it.formationOrder }
        ?.map { mesh ->
            val contact = mesh.liquidContact
            mapOf(
                "strokeId" to mesh.strokeId,
                "formationOrder" to mesh.formationOrder,
                "formationStartMs" to mesh.formationStartMs,
                "formationEndMs" to mesh.formationEndMs,
                "formationTimingSource" to mesh.formationTimingSource,
                "revealOriginT" to mesh.revealOriginT,
                "flowConnectedToLiquid" to mesh.flowConnectedToLiquid,
                "connectionCount" to mesh.connectionNodes.size,
                "contactStreamId" to contact?.streamId,
                "contactPathT" to contact?.pathT,
                "contactStrokeT" to contact?.strokeT,
                "contactGapPx" to contact?.distancePx,
                "contactArrivalMs" to contact?.arrivalMs,
                "contactFrontWindowSource" to contact?.frontWindowSource,
            )
        }
        ?: emptyList()

    private fun preparedGeometryKey(
        strokes: List<VisualGlyphStroke>,
        formationStartMs: Float,
        formationEndMs: Float,
        liquidPaths: Collection<VisualEnergyPath>,
        liquidFrontWindowsByPath: Map<String, List<Pair<Float, Float>>>,
    ): PreparedGeometryKey = PreparedGeometryKey(
        strokeCount = strokes.size,
        formationStartMs = formationStartMs,
        formationEndMs = formationEndMs,
        strokeSignature = strokes.asSequence()
            .sortedBy { it.formationOrder }
            .map {
                listOf(
                    it.id,
                    it.sourceGeometricPathId,
                    it.sourceCharacterRegion,
                    it.formationOrder.toString(),
                    it.authoredCenterlinePointCount.toString(),
                    it.centerlineScenePx.contentHashCode().toString(),
                    it.widthProfilePx.contentHashCode().toString(),
                ).joinToString(":")
            }
            .toList(),
        liquidPathSignature = liquidPaths.asSequence()
            .filter { it.streamId.startsWith("WATER_MAIN_") || it.streamId.startsWith("CYAN_WISP_") }
            .sortedBy { it.streamId }
            .map {
                listOf(
                    it.streamId,
                    it.centerlinePx.contentHashCode().toString(),
                    it.widthProfilePx.contentHashCode().toString(),
                    it.releaseStartMs.toString(),
                    it.releaseEndMs.toString(),
                ).joinToString(":")
            }
            .toList(),
        liquidFrontWindowSignature = liquidFrontWindowsByPath.toSortedMap().flatMap { (pathId, windows) ->
            windows.map { (start, end) -> "$pathId:$start:$end" }
        },
    )

    /**
     * Releases attempt-scoped GPU buffers and uploaded meshes. The pre-built CPU stroke geometry
     * (`preparedSet`/`preparedKey`) is scene-prewarm level and is intentionally retained, as is the
     * context-level program. The next attempt can therefore re-upload without rebuilding geometry.
     */
    fun releaseAttemptResources() {
        releaseBuffers()
        meshSet = null; strokes = emptyList()
        uploadedVertices = 0; uploadedIndices = 0
    }

    /** True when the A18-admitted program is still valid for the given GL context generation. */
    fun isProgramLive(expectedContextGeneration: Long): Boolean =
        program?.isLive(expectedContextGeneration) == true

    /** Context-level release. Only called when the renderer is truly destroyed. */
    fun release() {
        releaseAttemptResources()
        program?.release(); program = null
        preparedSet = null; preparedKey = null
    }

    fun abandonContext() {
        program = null; vaoId = 0; vboId = 0; iboId = 0
        meshSet = null; strokes = emptyList()
        uploadedVertices = 0; uploadedIndices = 0
        preparedSet = null; preparedKey = null
    }

    private fun ensureInitialized() {
        check(program != null) { "ORB_GLYPH_STROKE_CRYSTAL_SHADER_NOT_ADMITTED" }
        if (vaoId == 0) vaoId = IntArray(1).also { GLES30.glGenVertexArrays(1, it, 0) }[0]
        if (vboId == 0) vboId = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
        if (iboId == 0) iboId = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
        check(vaoId != 0 && vboId != 0 && iboId != 0) { "GLYPH_STROKE_BUFFER_FAILED" }
    }

    private fun releaseBuffers() {
        if (vboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
        if (iboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(iboId), 0)
        if (vaoId != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
        vboId = 0; iboId = 0; vaoId = 0
    }

    internal data class Attribute(val location: Int, val size: Int, val offsetFloats: Int)

    companion object {
        val ATTRIBUTES: List<Attribute> = listOf(
            Attribute(0, 3, 0),
            Attribute(1, 3, 3),
            Attribute(2, 2, 6),
            Attribute(3, 1, 8),
            Attribute(4, 1, 9),
            Attribute(5, 1, 10),
            Attribute(6, 1, 11),
        )
    }
}
