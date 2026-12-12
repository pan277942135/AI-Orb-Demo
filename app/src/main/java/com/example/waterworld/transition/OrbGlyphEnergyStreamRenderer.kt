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
    private var shellFirstIndex = 0
    private var shellIndexCount = 0
    // offset.xy + matching deformed shell surface point.xy; reused on the GL thread per draw.
    private val shellBridgeGeometryScratch = FloatArray(4)
    var lastShellBridgeSourceCount: Int = 0
        private set
    var lastShellBridgeMaxOffsetPx: Float = 0f
        private set

    /**
     * True when the complete production draw set is uploaded: 38 source-bound instances + 1 accent
     * instance = 39 draw instances, with valid GL objects. Must not be conflated with the 38
     * source groups (G15).
     */
    val hasUploadedStreams: Boolean
        get() = instances.size == OrbGlyphEnergyIdentity.TOTAL_DRAW_INSTANCES &&
            instances.count { it.isAccent } == OrbGlyphEnergyIdentity.ACCENT_INSTANCES &&
            vaoId != 0 && vboId != 0 && iboId != 0 && shellIndexCount > 0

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
            "uDepthRange", "uDepthLayer", "uRenderMode", "uShellCenter", "uShellRadius",
            "uShellProgress", "uShellOpacity", "uShellBridgeOffset", "uEnvironmentTex",
        )
        val samplerBindings = mapOf("uEnvironmentTex" to ENVIRONMENT_TEXTURE_UNIT)
        val prepared = program ?: OrbGlyphShaders.compileProgram(
            vertexSource = OrbGlyphShaders.ENERGY_STREAM_VERTEX,
            fragmentSource = OrbGlyphShaders.ENERGY_STREAM_FRAGMENT,
            programLabel = "OrbGlyph.EnergyStream",
            glContextGeneration = glContextGeneration,
            requiredUniforms = required,
            samplerUnitBindings = samplerBindings,
            validateReadiness = false,
        ).also { program = it }
        return prepared.beginReadinessAdmission(
            glContextGeneration,
            requiredUniforms = required,
            samplerUnitBindings = samplerBindings,
        )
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
        val shellMesh = buildShellSurface(ordered.first())
        val totalVertices = meshes.sumOf { it.vertexCount } + shellMesh.vertexCount
        val totalIndices = meshes.sumOf { it.indexCount } + shellMesh.indexCount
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
        val nextShellFirstIndex = indexCursor
        System.arraycopy(shellMesh.vertices, 0, vertices, vertexCursor * FLOATS_PER_VERTEX, shellMesh.vertices.size)
        shellMesh.indices.forEachIndexed { index, value ->
            indices[indexCursor + index] = (value + vertexCursor).toShort()
        }
        vertexCursor += shellMesh.vertexCount
        indexCursor += shellMesh.indexCount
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
            shellFirstIndex = 0
            shellIndexCount = 0
            throw error
        }
        this.streams = ordered
        this.accentStreams = accentStreams
        instances = instanceUploads
        uploadedVertices = totalVertices
        uploadedIndices = totalIndices
        shellFirstIndex = nextShellFirstIndex
        shellIndexCount = shellMesh.indexCount
        uniquePathCount = ordered.mapNotNull { it.authoredPathId }.distinct().size
        uploadedDepthRange = max(1f, ordered.maxOf { it.authoredDepthOrder.toFloat() } + 1f)
    }

    fun draw(canvasSize: Float, targetRect: OrbGlyphParticleData.TargetRect, elapsedMs: Float) {
        drawStreams(canvasSize, elapsedMs, 0f, 0f, 0f)
    }

    /** One frame-clock entry for the deforming Orb shell and its spatial water-flow surfaces. */
    fun drawFormation(
        canvasSize: Float,
        targetRect: OrbGlyphParticleData.TargetRect,
        elapsedMs: Float,
        sphereCenterX: Float,
        sphereCenterY: Float,
        sphereRadiusPx: Float,
        environmentTextureId: Int,
    ) {
        if (instances.isEmpty() || shellIndexCount == 0) return
        val shader = checkNotNull(program)
        shader.use()
        GLES30.glUniform2f(shader.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform1f(shader.uniform("uElapsedMs"), elapsedMs)
        GLES30.glUniform1i(shader.uniform("uEnvironmentTex"), ENVIRONMENT_TEXTURE_UNIT)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + ENVIRONMENT_TEXTURE_UNIT)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, environmentTextureId)
        GLES30.glUniform1i(shader.uniform("uRenderMode"), 1)
        GLES30.glUniform2f(shader.uniform("uShellCenter"), sphereCenterX, sphereCenterY)
        GLES30.glUniform1f(shader.uniform("uShellRadius"), sphereRadiusPx)
        GLES30.glUniform1f(shader.uniform("uShellProgress"), shellDeformationProgress(elapsedMs))
        GLES30.glUniform1f(shader.uniform("uShellOpacity"), shellOpacity(elapsedMs))
        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, iboId)
        GLES30.glDrawElements(
            GLES30.GL_TRIANGLES, shellIndexCount, GLES30.GL_UNSIGNED_SHORT,
            shellFirstIndex * Short.SIZE_BYTES,
        )
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        drawStreams(canvasSize, elapsedMs, sphereCenterX, sphereCenterY, sphereRadiusPx)
    }

    private fun drawStreams(
        canvasSize: Float,
        elapsedMs: Float,
        sphereCenterX: Float,
        sphereCenterY: Float,
        sphereRadiusPx: Float,
    ) {
        if (instances.isEmpty() || uploadedIndices == 0) return
        val shader = checkNotNull(program)
        shader.use()
        GLES30.glUniform2f(shader.uniform("uCanvas"), canvasSize, canvasSize)
        GLES30.glUniform1f(shader.uniform("uElapsedMs"), elapsedMs)
        GLES30.glUniform1f(shader.uniform("uDepthRange"), uploadedDepthRange)
        GLES30.glUniform1i(shader.uniform("uRenderMode"), 0)
        GLES30.glBindVertexArray(vaoId)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, iboId)
        lastShellBridgeSourceCount = 0
        lastShellBridgeMaxOffsetPx = 0f
        instances.sortedBy { if (it.isAccent) 1 else 0 }.forEach { instance ->
            val stream = instance.stream
            val fishStream = OrbGlyphLiquidTimeline.isFishSource(stream.sourceObjectId, stream.sourceGroupId)
            val shellFeedStream = OrbGlyphLiquidTimeline.isShellFeedSource(stream.sourceObjectId, stream.sourceGroupId)
            val flowWindow = OrbGlyphLiquidTimeline.flowWindow(fishStream, stream.frontStartMs, stream.frontEndMs)
            if (shellFeedStream) {
                OrbGlyphLiquidTimeline.fillDeformedShellBridge(
                    // The GPU moves aPosition, so the bridge must start at the first uploaded path
                    // vertex rather than the independently sampled source-mask centroid.
                    flowStartX = stream.authoredCenterlinePx[0],
                    flowStartY = stream.authoredCenterlinePx[1],
                    shellCenterX = sphereCenterX,
                    shellCenterY = sphereCenterY,
                    shellRadius = sphereRadiusPx,
                    progress = OrbGlyphLiquidTimeline.shellConnectionProgress(elapsedMs),
                    elapsedMs = elapsedMs,
                    output = shellBridgeGeometryScratch,
                )
            } else {
                shellBridgeGeometryScratch[0] = 0f
                shellBridgeGeometryScratch[1] = 0f
            }
            val bridgeLength = kotlin.math.hypot(
                shellBridgeGeometryScratch[0].toDouble(), shellBridgeGeometryScratch[1].toDouble(),
            ).toFloat()
            if (shellFeedStream && bridgeLength > 0.01f) {
                lastShellBridgeSourceCount++
                lastShellBridgeMaxOffsetPx = max(lastShellBridgeMaxOffsetPx, bridgeLength)
            }
            val frontStartMs = flowWindow.first
            val frontEndMs = flowWindow.second
            GLES30.glUniform2f(
                shader.uniform("uShellBridgeOffset"), shellBridgeGeometryScratch[0], shellBridgeGeometryScratch[1],
            )
            GLES30.glUniform1f(shader.uniform("uFrontStartMs"), frontStartMs)
            GLES30.glUniform1f(shader.uniform("uFrontEndMs"), frontEndMs)
            GLES30.glUniform1f(
                shader.uniform("uPhaseOpacity"),
                OrbGlyphLiquidTimeline.energyPhaseVisibility(stream, elapsedMs),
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

    /** Keyframe-only geometry receipts; this method performs no per-frame file I/O. */
    internal fun shellBridgeGeometrySnapshot(
        elapsedMs: Float,
        sphereCenterX: Float,
        sphereCenterY: Float,
        sphereRadiusPx: Float,
    ): List<Map<String, Any?>> {
        val connectionProgress = OrbGlyphLiquidTimeline.shellConnectionProgress(elapsedMs)
        return streams.asSequence()
            .filter { OrbGlyphLiquidTimeline.isShellFeedSource(it.sourceObjectId, it.sourceGroupId) }
            .map { stream ->
                val pathStartX = stream.authoredCenterlinePx[0]
                val pathStartY = stream.authoredCenterlinePx[1]
                OrbGlyphLiquidTimeline.fillDeformedShellBridge(
                    flowStartX = pathStartX,
                    flowStartY = pathStartY,
                    shellCenterX = sphereCenterX,
                    shellCenterY = sphereCenterY,
                    shellRadius = sphereRadiusPx,
                    progress = connectionProgress,
                    elapsedMs = elapsedMs,
                    output = shellBridgeGeometryScratch,
                )
                val bridgedX = pathStartX + shellBridgeGeometryScratch[0]
                val bridgedY = pathStartY + shellBridgeGeometryScratch[1]
                mapOf(
                    "streamId" to stream.streamId,
                    "sourceGroupId" to stream.sourceGroupId,
                    "sourceObjectId" to stream.sourceObjectId,
                    "sourceRole" to if (OrbGlyphLiquidTimeline.isFishSource(stream.sourceObjectId, stream.sourceGroupId)) "FISH" else "ORB_SHELL_FEED",
                    "sourceMaskCentroidPx" to listOf(stream.sourcePositionX, stream.sourcePositionY),
                    "uploadedPathStartPx" to listOf(pathStartX, pathStartY),
                    "deformedShellBoundaryPx" to listOf(shellBridgeGeometryScratch[2], shellBridgeGeometryScratch[3]),
                    "pathStartAfterBridgePx" to listOf(bridgedX, bridgedY),
                    "centroidToPathStartPx" to kotlin.math.hypot(
                        (pathStartX - stream.sourcePositionX).toDouble(),
                        (pathStartY - stream.sourcePositionY).toDouble(),
                    ),
                    "shellBoundaryGapAfterBridgePx" to kotlin.math.hypot(
                        (bridgedX - shellBridgeGeometryScratch[2]).toDouble(),
                        (bridgedY - shellBridgeGeometryScratch[3]).toDouble(),
                    ),
                    "connectionProgress" to connectionProgress,
                )
            }
            .toList()
    }

    internal fun buildShellSurface(referenceStream: TransitionEnergyStream): OrbGlyphEnergyMeshBuilder.MeshData {
        val vertices = FloatArray(SHELL_VERTEX_COUNT * FLOATS_PER_VERTEX)
        var cursor = 0
        fun writeVertex(x: Float, y: Float) {
            val offset = cursor * FLOATS_PER_VERTEX
            vertices[offset] = x
            vertices[offset + 1] = y
            // The ring topology projects a true unit hemisphere; the vertex shader consumes its
            // analytic spherical height/normal instead of reconstructing a dome over a flat disk.
            vertices[offset + 2] = kotlin.math.sqrt(max(0f, 1f - x * x - y * y))
            vertices[offset + 3] = 1f
            vertices[offset + 4] = 0f
            vertices[offset + 5] = 0f
            vertices[offset + 6] = 0f
            vertices[offset + 7] = 0f
            vertices[offset + 8] = 1f
            vertices[offset + 9] = (x + 1f) * 0.5f
            vertices[offset + 10] = (y + 1f) * 0.5f
            vertices[offset + 11] = 1f
            vertices[offset + 12] = 1f
            vertices[offset + 13] = 0.02f
            vertices[offset + 14] = 0.54f
            vertices[offset + 15] = 0.64f
            vertices[offset + 16] = 0f
            vertices[offset + 17] = 0f
            cursor++
        }
        writeVertex(0f, 0f)
        for (ring in 1..SHELL_RING_COUNT) {
            val radius = ring.toFloat() / SHELL_RING_COUNT
            for (segment in 0 until SHELL_SEGMENT_COUNT) {
                val angle = segment.toFloat() / SHELL_SEGMENT_COUNT * (2f * Math.PI.toFloat())
                writeVertex(kotlin.math.cos(angle) * radius, kotlin.math.sin(angle) * radius)
            }
        }
        val indices = ShortArray(
            SHELL_SEGMENT_COUNT * 3 + (SHELL_RING_COUNT - 1) * SHELL_SEGMENT_COUNT * 6,
        )
        var index = 0
        for (segment in 0 until SHELL_SEGMENT_COUNT) {
            val current = 1 + segment
            val next = 1 + (segment + 1) % SHELL_SEGMENT_COUNT
            indices[index++] = 0
            indices[index++] = current.toShort()
            indices[index++] = next.toShort()
        }
        for (ring in 1 until SHELL_RING_COUNT) {
            val innerBase = 1 + (ring - 1) * SHELL_SEGMENT_COUNT
            val outerBase = 1 + ring * SHELL_SEGMENT_COUNT
            for (segment in 0 until SHELL_SEGMENT_COUNT) {
                val next = (segment + 1) % SHELL_SEGMENT_COUNT
                val innerA = innerBase + segment
                val innerB = innerBase + next
                val outerA = outerBase + segment
                val outerB = outerBase + next
                indices[index++] = innerA.toShort()
                indices[index++] = outerA.toShort()
                indices[index++] = innerB.toShort()
                indices[index++] = innerB.toShort()
                indices[index++] = outerA.toShort()
                indices[index++] = outerB.toShort()
            }
        }
        check(index == indices.size)
        return OrbGlyphEnergyMeshBuilder.MeshData(
            stream = referenceStream,
            vertices = vertices,
            indices = indices,
            vertexCount = cursor,
            indexCount = indices.size,
        )
    }

    private fun ensureInitialized() {
        check(program != null) { "ORB_GLYPH_ENERGY_STREAM_SHADER_NOT_ADMITTED" }
        if (vaoId == 0) vaoId = IntArray(1).also { GLES30.glGenVertexArrays(1, it, 0) }[0]
        if (vboId == 0) vboId = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
        if (iboId == 0) iboId = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
        check(vaoId != 0 && vboId != 0 && iboId != 0) { "ENERGY_STREAM_BUFFER_FAILED" }
    }

    internal fun shellDeformationProgress(elapsedMs: Float): Float =
        OrbGlyphLiquidTimeline.shellDeformationProgress(elapsedMs)

    internal fun shellOpacity(elapsedMs: Float): Float = OrbGlyphLiquidTimeline.shellOpacity(elapsedMs)

    /** Releases attempt-scoped GPU buffers and per-attempt stream data; keeps the context program. */
    fun releaseAttemptResources() {
        releaseBuffers()
        streams = emptyList(); instances = emptyList(); accentStreams = emptyList()
        uploadedVertices = 0; uploadedIndices = 0; uniquePathCount = 0
        shellFirstIndex = 0; shellIndexCount = 0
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
        shellFirstIndex = 0; shellIndexCount = 0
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
        const val ENVIRONMENT_TEXTURE_UNIT = 9
        private const val SHELL_RING_COUNT = 32
        private const val SHELL_SEGMENT_COUNT = 96
        private const val SHELL_VERTEX_COUNT = 1 + SHELL_RING_COUNT * SHELL_SEGMENT_COUNT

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
