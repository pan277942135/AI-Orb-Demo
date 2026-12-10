package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.WaterWorldProgram
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Draws the authored 3D water-light meshes.
 *
 * Production rules enforced here:
 *  - All 15 authored paths keep their own centreline geometry.
 *  - All 38 source-group bindings keep independent draw instances, even when several groups
 *    share one authored path template (the previous implementation de-duplicated by
 *    `authoredPathId`, which silently dropped 23 production instances).
 *  - Every vertex carries the full 3D frame (position/tangent/normal), a depth layer and the
 *    instance phase, so the stream is a real spatial surface rather than a flat `z = 0` ribbon.
 *
 * Vertex layout (authoritative, mirrored by `03_RENDER_IMPLEMENTATION_CONTRACT.json`):
 *
 * | location | attribute   | floats | offset |
 * |----------|-------------|--------|--------|
 * | 0 | aPosition   | 3 | 0  |
 * | 1 | aTangent    | 3 | 12 |
 * | 2 | aNormal     | 3 | 24 |
 * | 3 | aUv         | 2 | 36 |
 * | 4 | aWidth      | 1 | 44 |
 * | 5 | aAlpha      | 1 | 48 |
 * | 6 | aColor      | 3 | 52 |
 * | 7 | aDepthLayer | 1 | 64 |
 * | 8 | aPhase      | 1 | 68 |
 *
 * Stride = 18 floats = 72 bytes.
 */
internal class OrbGlyphEnergyStreamRenderer {
    private data class MeshInstance(
        val stream: TransitionEnergyStream,
        val firstIndex: Int,
        val indexCount: Int,
        val vertexCount: Int,
        val isAccent: Boolean = false,
    )

    private var program: WaterWorldProgram? = null
    private var vaoId = 0
    private var vboId = 0
    private var iboId = 0
    private var streams: List<TransitionEnergyStream> = emptyList()
    private var instances: List<MeshInstance> = emptyList()
    private var uploadedVertices = 0
    private var uploadedIndices = 0
    private var uniquePathCount = 0
    private var uploadedDepthRange = 1f
    private var accentStreams: List<TransitionEnergyStream> = emptyList()

    /**
     * True when the complete production draw set is uploaded: 38 source-bound instances + 1 accent
     * instance = 39 draw instances, with valid GL objects. Must not be conflated with the 38
     * source groups (G15).
     */
    val hasUploadedStreams: Boolean
        get() = instances.size == OrbGlyphEnergyIdentity.TOTAL_DRAW_INSTANCES &&
            instances.count { it.isAccent } == OrbGlyphEnergyIdentity.ACCENT_INSTANCES &&
            vaoId != 0 && vboId != 0 && iboId != 0

    /** Number of source groups (must be 38). */
    val uploadedStreamCount: Int get() = streams.size

    /** Number of source-bound draw instances (must be 38). */
    val uploadedBoundInstanceCount: Int get() = instances.count { !it.isAccent }

    /** Total draw instances submitted to GL: 38 source-bound + 1 accent = 39. */
    val uploadedInstanceCount: Int get() = instances.size

    /** Distinct authored paths bound by source groups (must be 14). */
    val uploadedBoundPathCount: Int get() = uniquePathCount

    /** Complete unique authored paths: 14 bound + 1 accent = 15. */
    val uploadedPathCount: Int get() = uniquePathCount + accentStreams.size

    val uploadedVaoId: Int get() = vaoId
    val uploadedBufferId: Int get() = vboId
    val uploadedIndexBufferId: Int get() = iboId
    val uploadedProgramId: Int get() = program?.id ?: 0
    val uploadedVertexCount: Int get() = uploadedVertices
    val uploadedIndexCount: Int get() = uploadedIndices

    /** Authored accent paths drawn independently because no source group binds them (GOLD_FLOW_03). */
    val uploadedAccentPathIds: List<String> get() = accentStreams.map { checkNotNull(it.authoredPathId) }

    fun prepareProgram(glContextGeneration: Long): ShaderProgramReadinessReceipt =
        beginProgramAdmission(glContextGeneration).completeSynchronously()

    fun beginProgramAdmission(glContextGeneration: Long): ShaderProgramReadinessAdmission {
        val required = listOf(
            "uCanvas", "uElapsedMs", "uFrontStartMs", "uFrontEndMs", "uPhaseOpacity", "uFlowOpacity",
            "uDepthRange", "uDepthLayer",
        )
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

    fun upload(streams: List<TransitionEnergyStream>, accentPaths: List<VisualEnergyPath> = emptyList()) {
        require(streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT) {
            "ENERGY_STREAM_INSTANCE_COUNT:${streams.size}/${TransitionSourceRegistry.PARTICLE_GROUP_COUNT}"
        }
        require(streams.all { it.authoredPathId != null && it.authoredCenterlinePx.size >= 16 }) {
            "AUTHORED_ENERGY_PATH_REQUIRED_FOR_PRODUCTION_UPLOAD"
        }
        require(streams.map { it.sourceGroupId }.distinct().size == streams.size) {
            "ENERGY_STREAM_SOURCE_GROUP_IDENTITY_COLLAPSED"
        }
        val ordered = streams.sortedWith(
            compareBy<TransitionEnergyStream> { it.authoredDepthOrder }
                .thenBy { it.sourceGroupId }
                .thenBy { it.streamId },
        )
        val accentStreams = accentPaths.map { OrbGlyphEnergyMeshBuilder.accentStream(it) }
        require(accentStreams.map { it.authoredPathId }.distinct().size == accentStreams.size) {
            "ENERGY_ACCENT_PATH_DUPLICATED"
        }
        val meshes = ordered.map { stream -> OrbGlyphEnergyMeshBuilder.build(stream) } +
            accentStreams.map { stream -> OrbGlyphEnergyMeshBuilder.build(stream) }
        val totalVertices = meshes.sumOf { it.vertexCount }
        val totalIndices = meshes.sumOf { it.indexCount }
        require(totalVertices < 65536 * 1) { "ENERGY_MESH_VERTEX_BUDGET_EXCEEDED:$totalVertices" }
        val vertices = FloatArray(totalVertices * FLOATS_PER_VERTEX)
        val indices = ShortArray(totalIndices)
        var vertexCursor = 0
        var indexCursor = 0
        val instanceUploads = ArrayList<MeshInstance>(meshes.size)
        val mainMeshCount = ordered.size
        meshes.forEachIndexed { meshIndex, mesh ->
            System.arraycopy(mesh.vertices, 0, vertices, vertexCursor * FLOATS_PER_VERTEX, mesh.vertices.size)
            for (index in mesh.indices.indices) {
                indices[indexCursor + index] = (mesh.indices[index] + vertexCursor).toShort()
            }
            instanceUploads += MeshInstance(
                mesh.stream, indexCursor, mesh.indices.size, mesh.vertexCount, isAccent = meshIndex >= mainMeshCount,
            )
            vertexCursor += mesh.vertexCount
            indexCursor += mesh.indices.size
        }
        check(vertexCursor == totalVertices && indexCursor == totalIndices)

        ensureInitialized()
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
            val stride = STRIDE_BYTES
            ATTRIBUTES.forEach { attribute ->
                GLES30.glEnableVertexAttribArray(attribute.location)
                GLES30.glVertexAttribPointer(
                    attribute.location, attribute.size, GLES30.GL_FLOAT, false, stride,
                    attribute.offsetFloats * Float.SIZE_BYTES,
                )
            }
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            GLES30.glBindVertexArray(0)
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphEnergyStreamRenderer.upload")
        } catch (error: Throwable) {
            releaseBuffers()
            throw error
        }
        this.streams = ordered
        this.accentStreams = accentStreams
        instances = instanceUploads
        uploadedVertices = totalVertices
        uploadedIndices = totalIndices
        uniquePathCount = ordered.mapNotNull { it.authoredPathId }.distinct().size
        uploadedDepthRange = max(1f, ordered.maxOf { it.authoredDepthOrder.toFloat() } + 1f)
    }

    fun draw(canvasSize: Float, targetRect: OrbGlyphParticleData.TargetRect, elapsedMs: Float) {
        if (instances.isEmpty() || uploadedIndices == 0) return
        val shader = checkNotNull(program)
        shader.use()
        GLES30.glUniform2f(shader.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform1f(shader.uniform("uElapsedMs"), elapsedMs)
        GLES30.glUniform1f(shader.uniform("uDepthRange"), uploadedDepthRange)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, iboId)
        instances.sortedBy { if (it.isAccent) 1 else 0 }.forEach { instance ->
            val stream = instance.stream
            GLES30.glUniform1f(shader.uniform("uFrontStartMs"), stream.frontStartMs)
            GLES30.glUniform1f(shader.uniform("uFrontEndMs"), stream.frontEndMs)
            GLES30.glUniform1f(
                shader.uniform("uPhaseOpacity"),
                phaseVisibility(stream.authoredPhaseVisibility, elapsedMs),
            )
            GLES30.glUniform1f(shader.uniform("uFlowOpacity"), stream.flowOpacity.coerceIn(0f, 1f))
            GLES30.glUniform1f(shader.uniform("uDepthLayer"), stream.authoredDepthOrder.toFloat())
            GLES30.glDrawElements(
                GLES30.GL_TRIANGLES, instance.indexCount, GLES30.GL_UNSIGNED_SHORT,
                instance.firstIndex * Short.SIZE_BYTES,
            )
        }
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    private fun ensureInitialized() {
        check(program != null) { "ORB_GLYPH_ENERGY_STREAM_SHADER_NOT_ADMITTED" }
        if (vaoId == 0) vaoId = IntArray(1).also { GLES30.glGenVertexArrays(1, it, 0) }[0]
        if (vboId == 0) vboId = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
        if (iboId == 0) iboId = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
        check(vaoId != 0 && vboId != 0 && iboId != 0) { "ENERGY_STREAM_BUFFER_FAILED" }
    }

    private fun phaseVisibility(values: FloatArray, elapsedMs: Float): Float {
        if (values.isEmpty()) return 0f
        val keys = floatArrayOf(0f, 320f, 960f, 1760f, 2560f, 3200f)
        if (elapsedMs <= keys.first()) return values.first()
        if (elapsedMs >= keys.last()) return values.last()
        for (index in 0 until keys.lastIndex) if (elapsedMs <= keys[index + 1]) {
            val t = (elapsedMs - keys[index]) / (keys[index + 1] - keys[index])
            return values[index] + (values[index + 1] - values[index]) * t
        }
        return values.last()
    }

    /** Releases attempt-scoped GPU buffers and per-attempt stream data; keeps the context program. */
    fun releaseAttemptResources() {
        releaseBuffers()
        streams = emptyList(); instances = emptyList(); accentStreams = emptyList()
        uploadedVertices = 0; uploadedIndices = 0; uniquePathCount = 0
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
        program = null; vaoId = 0; vboId = 0; iboId = 0
        streams = emptyList(); instances = emptyList(); accentStreams = emptyList()
        uploadedVertices = 0; uploadedIndices = 0; uniquePathCount = 0
    }

    private fun releaseBuffers() {
        if (vboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(vboId), 0)
        if (iboId != 0) GLES30.glDeleteBuffers(1, intArrayOf(iboId), 0)
        if (vaoId != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vaoId), 0)
        vboId = 0; iboId = 0; vaoId = 0
    }

    internal data class Attribute(val location: Int, val size: Int, val offsetFloats: Int)

    companion object {
        /** Authoritative vertex layout: 18 floats / 72 bytes per vertex (owned by the mesh builder). */
        const val FLOATS_PER_VERTEX = OrbGlyphEnergyMeshBuilder.FLOATS_PER_VERTEX
        const val STRIDE_BYTES = OrbGlyphEnergyMeshBuilder.STRIDE_BYTES

        val ATTRIBUTES: List<Attribute> = listOf(
            Attribute(0, 3, 0),
            Attribute(1, 3, 3),
            Attribute(2, 3, 6),
            Attribute(3, 2, 9),
            Attribute(4, 1, 11),
            Attribute(5, 1, 12),
            Attribute(6, 3, 13),
            Attribute(7, 1, 16),
            Attribute(8, 1, 17),
        )

        /** Deterministic per-instance phase from the source group id (stable across runs). */
        fun phaseOf(stream: TransitionEnergyStream): Float = OrbGlyphEnergyMeshBuilder.phaseOf(stream)
    }
}
