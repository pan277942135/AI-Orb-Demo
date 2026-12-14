package com.example.waterworld

import android.opengl.GLES30
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlin.math.roundToInt
import com.example.waterworld.transition.TransitionPboReadbackQueue
import com.example.waterworld.transition.TransitionCaptureIdentity
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt

internal data class TransitionMaskBindingKey(
    val objectId: String,
    val passId: WaterWorldRenderGraph.PassId,
    val materialName: String,
    val shaderProgram: WaterWorldRenderGraph.ShaderProgramId,
    val meshPath: String,
    val texturePath: String?,
    val textureSha256: String?,
    val modelMatrix: List<Float>,
    val alphaCutoff: Float,
    val sphereClip: Boolean,
    val hypothesisStatus: String,
    val sourceColor: List<Float>,
    val depthTest: Boolean = true,
    val depthWrite: Boolean = false,
    val blendMode: String = "ALPHA",
)

internal data class TransitionMaskCaptureRequest(
    val objectId: String,
    val passId: WaterWorldRenderGraph.PassId,
    val snapshot: WaterWorldDynamicFrameSnapshot,
    val maskType: MaskType,
    val threshold: Float,
    val outputPath: File,
    val captureId: String,
    val expectedWidth: Int = 1254,
    val expectedHeight: Int = 1254,
    val sliceIndex: Int? = null,
    val snapshotFingerprint: String? = null,
    val transitionId: String? = null,
    val sceneGeneration: Long = 0L,
    val glContextGeneration: Long = 0L,
    val captureSequence: Long = 0L,
) {
    @Volatile var gpuCaptureMetadata: TransitionMaskGpuCaptureMetadata? = null
    @Volatile var maskRenderStartNs: Long = 0L
    @Volatile var maskRenderEndNs: Long = 0L

    enum class MaskType {
        SOURCE_ALPHA_MASK,
        PROJECTED_COVERAGE_MASK,
        RESIDENT_SEGMENT_MASK,
        CORE_VOLUME_DENSITY_SLICE,
        SCENE_VISIBLE_MASK,
        CONTRIBUTION_MASK,
    }

    init {
        require(objectId.isNotBlank() && captureId.isNotBlank())
        require(transitionId == null || transitionId.isNotBlank())
        require(sceneGeneration >= 0L && glContextGeneration >= 0L && captureSequence >= 0L)
        require(threshold.isFinite() && threshold in 0f..1f)
        require(expectedWidth > 0 && expectedHeight > 0)
        if (maskType == MaskType.CORE_VOLUME_DENSITY_SLICE) {
            require(objectId == TransitionMaskCapture.CORE_VOLUME_OBJECT_ID)
            require(passId == WaterWorldRenderGraph.PassId.WATER_INTERIOR)
            require(expectedWidth == 256 && expectedHeight == 256)
            require(sliceIndex in 0..31)
        } else {
            require(expectedWidth == TransitionMaskCapture.CANVAS_SIZE && expectedHeight == TransitionMaskCapture.CANVAS_SIZE)
            require(sliceIndex == null)
        }
        require(snapshot.staticReferenceMode && snapshot.globalTimeSeconds == 0.0) {
            "Transition mask capture requires the exact T=0 static snapshot"
        }
    }

    val captureIdentity: TransitionCaptureIdentity
        get() = TransitionCaptureIdentity(
            captureId = captureId,
            sessionId = transitionId ?: "standalone",
            sceneGeneration = sceneGeneration,
            glContextGeneration = glContextGeneration,
            snapshotFingerprint = snapshotFingerprint.orEmpty(),
            sequence = captureSequence,
        )
}

internal data class TransitionMaskGpuCaptureMetadata(
    val sliceIndex: Int,
    val zCoordinate: Float,
    val sourceTextureId: Int,
    val shaderProgramId: Int,
) {
    fun toJson(
        captureId: String,
        readbackStatus: String,
        readbackMode: String?,
        rawMaskSha256: String?,
        glError: String?,
        fboComplete: Boolean?,
        durationNs: Long,
        errorMessage: String? = null,
    ): JSONObject = JSONObject()
        .put("captureId", captureId)
        .put("sliceIndex", sliceIndex)
        .put("zCoordinate", zCoordinate.toDouble())
        .put("sourceTextureId", sourceTextureId)
        .put("shaderProgramId", shaderProgramId)
        .put("readbackStatus", readbackStatus)
        .put("readbackMode", readbackMode ?: JSONObject.NULL)
        .put("rawMaskSha256", rawMaskSha256 ?: JSONObject.NULL)
        .put("glError", glError ?: JSONObject.NULL)
        .put("fboComplete", fboComplete ?: JSONObject.NULL)
        .put("durationNs", durationNs)
        .put("errorMessage", errorMessage ?: JSONObject.NULL)
}

internal data class TransitionMaskCaptureResult(
    val captureId: String,
    val objectId: String,
    val passId: String,
    val maskType: String,
    val status: String,
    val visibilityStatus: String,
    val outputPath: String?,
    val width: Int,
    val height: Int,
    val threshold: Float,
    val confidence: String,
    val sourceSha256: String?,
    val sourceTextureSha256: String?,
    val renderSha256: String?,
    val alphaHistogram: LongArray?,
    val nonzeroPixelCount: Long,
    val coveragePixelCount: Long,
    val coordinateOrigin: String,
    val readbackOrigin: String,
    val colorFormat: String?,
    val channelCount: Int?,
    val channelSemantic: String?,
    val alphaSemantic: String?,
    val maskEncoding: String?,
    val fboComplete: Boolean?,
    val glError: String?,
    val detail: String?,
    /** Kept only while building the one-time source cache, then released by the caller. */
    val maskPixelsTopLeft: ByteArray? = null,
    /** Raw GL-thread readback; converted, analyzed and written off-thread for R1 capture jobs. */
    val rawReadbackBottomUp: ByteArray? = null,
    val readbackChannels: Int? = null,
    val transitionId: String? = null,
    val readbackMode: String? = null,
    val rawMaskSha256: String? = null,
    val pngSha256: String? = null,
    val captureIdentity: TransitionCaptureIdentity? = null,
) {
    fun toJson(): JSONObject {
        val histogram = alphaHistogram?.let { values ->
            JSONArray().also { array -> values.forEach(array::put) }
        } ?: JSONObject.NULL
        return JSONObject()
            .put("captureId", captureId)
            .put("transitionId", transitionId ?: JSONObject.NULL)
            .put("captureIdentity", captureIdentity?.toJson() ?: JSONObject.NULL)
            .put("readbackMode", readbackMode ?: JSONObject.NULL)
            .put("rawMaskSha256", rawMaskSha256 ?: JSONObject.NULL)
            .put("pngSha256", pngSha256 ?: JSONObject.NULL)
            .put("objectId", objectId)
            .put("passId", passId)
            .put("maskType", maskType)
            .put("status", status)
            .put("visibilityStatus", visibilityStatus)
            .put("outputPath", outputPath ?: JSONObject.NULL)
            .put("width", width)
            .put("height", height)
            .put("threshold", threshold.toDouble())
            .put("confidence", confidence)
            .put("sourceSha256", sourceSha256 ?: JSONObject.NULL)
            .put("sourceTextureSha256", sourceTextureSha256 ?: JSONObject.NULL)
            .put("renderSha256", renderSha256 ?: JSONObject.NULL)
            .put("alphaHistogram", histogram)
            .put("nonzeroPixelCount", nonzeroPixelCount)
            .put("coveragePixelCount", coveragePixelCount)
            .put("coverageRatio", if (width > 0 && height > 0) {
                coveragePixelCount.toDouble() / (width.toLong() * height.toLong()).toDouble()
            } else {
                JSONObject.NULL
            })
            .put("coordinateOrigin", coordinateOrigin)
            .put("readbackOrigin", readbackOrigin)
            .put("colorFormat", colorFormat ?: JSONObject.NULL)
            .put("channelCount", channelCount ?: JSONObject.NULL)
            .put("channelSemantic", channelSemantic ?: JSONObject.NULL)
            .put("alphaSemantic", alphaSemantic ?: JSONObject.NULL)
            .put("maskEncoding", maskEncoding ?: JSONObject.NULL)
            .put("fboComplete", fboComplete ?: JSONObject.NULL)
            .put("glError", glError ?: JSONObject.NULL)
            .put("detail", detail ?: JSONObject.NULL)
    }
}

internal object TransitionMaskPixelDecoder {
    fun linearLuminanceByte(red: Int, green: Int, blue: Int): Int {
        require(red in 0..255 && green in 0..255 && blue in 0..255)
        return (0.2126 * red + 0.7152 * green + 0.0722 * blue).roundToInt().coerceIn(0, 255)
    }

    fun rgba8ToTopLeftGray(
        bottomUpRgba: ByteArray,
        width: Int,
        height: Int,
        requireReplicatedRgb: Boolean = false,
    ): ByteArray {
        require(width > 0 && height > 0)
        require(bottomUpRgba.size == width * height * 4)
        val output = ByteArray(width * height)
        for (topY in 0 until height) {
            val sourceY = height - 1 - topY
            for (x in 0 until width) {
                val src = (sourceY * width + x) * 4
                val red = bottomUpRgba[src].toInt() and 0xFF
                val green = bottomUpRgba[src + 1].toInt() and 0xFF
                val blue = bottomUpRgba[src + 2].toInt() and 0xFF
                val alpha = bottomUpRgba[src + 3].toInt() and 0xFF
                check(alpha == 0 || alpha == 255) {
                    "Unexpected RGBA8 alpha value at ($x,$topY): $alpha; expected clear 0 or fragment 255"
                }
                if (requireReplicatedRgb) {
                    check(maxOf(red, green, blue) - minOf(red, green, blue) <= 1) {
                        "GLASS diagnostic RGB channels differ by more than 1 LSB at ($x,$topY): $red,$green,$blue"
                    }
                }
                output[topY * width + x] = linearLuminanceByte(red, green, blue).toByte()
            }
        }
        return output
    }

    fun r8ToTopLeftGray(bottomUpR8: ByteArray, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0)
        require(bottomUpR8.size == width * height)
        val output = ByteArray(width * height)
        for (topY in 0 until height) {
            System.arraycopy(bottomUpR8, (height - 1 - topY) * width, output, topY * width, width)
        }
        return output
    }
}

/** GLES 3 state touched by diagnostic FBO rendering and its draw callbacks. */
internal data class TransitionGlStateSnapshot(
    val drawFramebuffer: Int,
    val readFramebuffer: Int,
    val viewport: List<Int>,
    val blendEnabled: Boolean,
    val blendFactors: List<Int>,
    val blendEquations: List<Int>,
    val cullEnabled: Boolean,
    val cullFace: Int,
    val frontFace: Int,
    val depthEnabled: Boolean,
    val depthFunction: Int,
    val depthWrite: Int,
    val colorWrite: List<Int>,
    val scissorEnabled: Boolean,
    val scissorBox: List<Int>,
    val stencilEnabled: Boolean,
    val stencilFront: List<Int>,
    val stencilBack: List<Int>,
    val currentProgram: Int,
    val activeTexture: Int,
    val textureBindingsByUnit: Map<Int, List<Int>>,
    val renderbuffer: Int,
    val packAlignment: Int,
    val unpackAlignment: Int,
    val pixelPackBuffer: Int,
    val pixelUnpackBuffer: Int,
    val stencilClearValue: Int,
    val clearColor: List<Float>,
    val vertexArray: Int,
    val arrayBuffer: Int,
    val elementArrayBuffer: Int,
) {
    fun restore() {
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, drawFramebuffer)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, readFramebuffer)
        GLES30.glViewport(viewport[0], viewport[1], viewport[2], viewport[3])
        setEnabled(GLES30.GL_BLEND, blendEnabled)
        GLES30.glBlendFuncSeparate(blendFactors[0], blendFactors[1], blendFactors[2], blendFactors[3])
        GLES30.glBlendEquationSeparate(blendEquations[0], blendEquations[1])
        setEnabled(GLES30.GL_CULL_FACE, cullEnabled)
        GLES30.glCullFace(cullFace)
        GLES30.glFrontFace(frontFace)
        setEnabled(GLES30.GL_DEPTH_TEST, depthEnabled)
        GLES30.glDepthFunc(depthFunction)
        GLES30.glDepthMask(depthWrite != 0)
        GLES30.glColorMask(colorWrite[0] != 0, colorWrite[1] != 0, colorWrite[2] != 0, colorWrite[3] != 0)
        setEnabled(GLES30.GL_SCISSOR_TEST, scissorEnabled)
        GLES30.glScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3])
        setEnabled(GLES30.GL_STENCIL_TEST, stencilEnabled)
        restoreStencil(GLES30.GL_FRONT, stencilFront)
        restoreStencil(GLES30.GL_BACK, stencilBack)
        GLES30.glClearColor(clearColor[0], clearColor[1], clearColor[2], clearColor[3])
        GLES30.glClearStencil(stencilClearValue)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, packAlignment)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, unpackAlignment)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pixelPackBuffer)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, pixelUnpackBuffer)
        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, renderbuffer)

        for ((unit, bindings) in textureBindingsByUnit.toSortedMap()) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, bindings[0])
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, bindings[1])
        }
        GLES30.glActiveTexture(activeTexture)
        GLES30.glUseProgram(currentProgram)
        GLES30.glBindVertexArray(vertexArray)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, arrayBuffer)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, elementArrayBuffer)
        check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "GL error while restoring mask capture state" }
    }

    private fun restoreStencil(face: Int, state: List<Int>) {
        GLES30.glStencilFuncSeparate(face, state[0], state[1], state[2])
        GLES30.glStencilMaskSeparate(face, state[3])
        GLES30.glStencilOpSeparate(face, state[4], state[5], state[6])
    }

    companion object {
        fun capture(additionalTextureUnits: Set<Int> = emptySet()): TransitionGlStateSnapshot {
            check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "Pre-existing GL error before mask-state snapshot" }
            fun ints(name: Int, count: Int): List<Int> = IntArray(count).also { GLES30.glGetIntegerv(name, it, 0) }.toList()
            fun int(name: Int): Int = ints(name, 1).single()
            fun enabled(name: Int): Boolean = GLES30.glIsEnabled(name)
            val activeTexture = int(GLES30.GL_ACTIVE_TEXTURE)
            val activeTextureIndex = activeTexture - GLES30.GL_TEXTURE0
            val maxTextureUnits = int(GLES30.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS)
            check(maxTextureUnits >= 5) { "GLES context exposes fewer than five combined texture units" }
            require(additionalTextureUnits.all { it >= 0 }) { "Negative texture unit requested for GL state snapshot" }
            val touchedTextureUnits = (0..4).toSet() + activeTextureIndex + additionalTextureUnits
            check(touchedTextureUnits.all { it < maxTextureUnits }) {
                "GL state snapshot requested a texture unit outside the GLES context: $touchedTextureUnits/$maxTextureUnits"
            }
            val textureBindingsByUnit = touchedTextureUnits.associateWith { unit ->
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                listOf(int(GLES30.GL_TEXTURE_BINDING_2D), int(GLES30.GL_TEXTURE_BINDING_3D))
            }
            GLES30.glActiveTexture(activeTexture)
            val clearColor = FloatArray(4).also { GLES30.glGetFloatv(GLES30.GL_COLOR_CLEAR_VALUE, it, 0) }.toList()
            val state = TransitionGlStateSnapshot(
                drawFramebuffer = int(GLES30.GL_DRAW_FRAMEBUFFER_BINDING),
                readFramebuffer = int(GLES30.GL_READ_FRAMEBUFFER_BINDING),
                viewport = ints(GLES30.GL_VIEWPORT, 4),
                blendEnabled = enabled(GLES30.GL_BLEND),
                blendFactors = listOf(int(GLES30.GL_BLEND_SRC_RGB), int(GLES30.GL_BLEND_DST_RGB), int(GLES30.GL_BLEND_SRC_ALPHA), int(GLES30.GL_BLEND_DST_ALPHA)),
                blendEquations = listOf(int(GLES30.GL_BLEND_EQUATION_RGB), int(GLES30.GL_BLEND_EQUATION_ALPHA)),
                cullEnabled = enabled(GLES30.GL_CULL_FACE),
                cullFace = int(GLES30.GL_CULL_FACE_MODE),
                frontFace = int(GLES30.GL_FRONT_FACE),
                depthEnabled = enabled(GLES30.GL_DEPTH_TEST),
                depthFunction = int(GLES30.GL_DEPTH_FUNC),
                depthWrite = int(GLES30.GL_DEPTH_WRITEMASK),
                colorWrite = ints(GLES30.GL_COLOR_WRITEMASK, 4),
                scissorEnabled = enabled(GLES30.GL_SCISSOR_TEST),
                scissorBox = ints(GLES30.GL_SCISSOR_BOX, 4),
                stencilEnabled = enabled(GLES30.GL_STENCIL_TEST),
                stencilFront = listOf(GLES30.GL_STENCIL_FUNC, GLES30.GL_STENCIL_REF, GLES30.GL_STENCIL_VALUE_MASK, GLES30.GL_STENCIL_WRITEMASK, GLES30.GL_STENCIL_FAIL, GLES30.GL_STENCIL_PASS_DEPTH_FAIL, GLES30.GL_STENCIL_PASS_DEPTH_PASS).map(::int),
                stencilBack = listOf(GLES30.GL_STENCIL_BACK_FUNC, GLES30.GL_STENCIL_BACK_REF, GLES30.GL_STENCIL_BACK_VALUE_MASK, GLES30.GL_STENCIL_BACK_WRITEMASK, GLES30.GL_STENCIL_BACK_FAIL, GLES30.GL_STENCIL_BACK_PASS_DEPTH_FAIL, GLES30.GL_STENCIL_BACK_PASS_DEPTH_PASS).map(::int),
                currentProgram = int(GLES30.GL_CURRENT_PROGRAM),
                activeTexture = activeTexture,
                textureBindingsByUnit = textureBindingsByUnit,
                renderbuffer = int(GLES30.GL_RENDERBUFFER_BINDING),
                packAlignment = int(GLES30.GL_PACK_ALIGNMENT),
                unpackAlignment = int(GLES30.GL_UNPACK_ALIGNMENT),
                pixelPackBuffer = int(GLES30.GL_PIXEL_PACK_BUFFER_BINDING),
                pixelUnpackBuffer = int(GLES30.GL_PIXEL_UNPACK_BUFFER_BINDING),
                stencilClearValue = int(GLES30.GL_STENCIL_CLEAR_VALUE),
                clearColor = clearColor,
                vertexArray = int(GLES30.GL_VERTEX_ARRAY_BINDING),
                arrayBuffer = int(GLES30.GL_ARRAY_BUFFER_BINDING),
                elementArrayBuffer = int(GLES30.GL_ELEMENT_ARRAY_BUFFER_BINDING),
            )
            check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "GL error while capturing mask-state snapshot" }
            return state
        }

        private fun setEnabled(capability: Int, enabled: Boolean) {
            if (enabled) GLES30.glEnable(capability) else GLES30.glDisable(capability)
        }
    }
}

internal object WaterWorldGpuRendererClassifier {
    private val softwareMarkers = listOf("swiftshader", "llvmpipe", "softpipe", "software rasterizer", "software renderer")
    private val hardwareMarkers = listOf("adreno", "mali", "maleoon", "powervr", "nvidia", "geforce", "amd", "radeon", "intel", "iris", "arc graphics")

    fun classify(glVendor: String, glRenderer: String, glVersion: String): String {
        val identity = "$glVendor $glRenderer".lowercase()
        if (softwareMarkers.any(identity::contains)) return "SOFTWARE_GLES_DETECTED"
        if (glVendor.isBlank() || glRenderer.isBlank() || glVersion.isBlank()) return "BACKEND_UNKNOWN"
        return if (hardwareMarkers.any(identity::contains)) "HARDWARE_GLES_DETECTED" else "BACKEND_UNKNOWN"
    }
}

/** Diagnostic-only shaders and readback encoder for the existing Water World render target pool. */
internal class TransitionMaskCapture {
    private var meshMaskProgram: WaterWorldProgram? = null
    private var residentMaskProgram: WaterWorldProgram? = null
    private var fullscreenMaskProgram: WaterWorldProgram? = null

    fun meshProgram(contextGeneration: Long? = null): WaterWorldProgram =
        meshMaskProgram?.also { contextGeneration?.let { generation -> check(it.glContextGeneration == generation) } }
            ?: WaterWorldProgram(WaterWorldShaders.MESH_VERTEX, MESH_MASK_FRAGMENT, "TransitionMask.Mesh", contextGeneration ?: 0L)
                .also { meshMaskProgram = it }

    fun residentProgram(contextGeneration: Long? = null): WaterWorldProgram =
        residentMaskProgram?.also { contextGeneration?.let { generation -> check(it.glContextGeneration == generation) } }
            ?: WaterWorldProgram(WaterWorldShaders.RESIDENT_RIBBON_VERTEX, RESIDENT_MASK_FRAGMENT, "TransitionMask.Resident", contextGeneration ?: 0L)
                .also { residentMaskProgram = it }

    fun fullscreenProgram(contextGeneration: Long? = null): WaterWorldProgram =
        fullscreenMaskProgram?.also { contextGeneration?.let { generation -> check(it.glContextGeneration == generation) } }
            ?: WaterWorldProgram(WaterWorldShaders.FULLSCREEN_VERTEX, FULLSCREEN_MASK_FRAGMENT, "TransitionMask.Fullscreen", contextGeneration ?: 0L)
                .also { fullscreenMaskProgram = it }

    fun prepareProgram(programIndex: Int, glContextGeneration: Long): ShaderProgramReadinessReceipt =
        beginProgramAdmission(programIndex, glContextGeneration).completeSynchronously()

    internal fun beginProgramAdmission(
        programIndex: Int,
        glContextGeneration: Long,
    ): ShaderProgramReadinessAdmission =
        when (programIndex) {
            0 -> meshProgram(glContextGeneration).beginReadinessAdmission(
                glContextGeneration,
                samplerUnitBindings = mapOf("uTexture" to 0),
            )
            1 -> residentProgram(glContextGeneration).beginReadinessAdmission(glContextGeneration)
            2 -> fullscreenProgram(glContextGeneration).beginReadinessAdmission(glContextGeneration)
            else -> throw IndexOutOfBoundsException("TRANSITION_MASK_PROGRAM_INDEX:$programIndex")
        }

    fun prepareRequiredPrograms(glContextGeneration: Long): List<ShaderProgramReadinessReceipt> =
        (0..2).map { prepareProgram(it, glContextGeneration) }

    fun capture(
        request: TransitionMaskCaptureRequest,
        target: WaterWorldRenderTarget,
        sourceSha256: String?,
        sourceTextureSha256: String?,
        deferEvidenceProcessing: Boolean = false,
        pboReadbackQueue: TransitionPboReadbackQueue? = null,
        glStateSnapshot: TransitionGlStateSnapshot? = null,
        drawMask: () -> Unit,
    ): TransitionMaskCaptureResult {
        require(request.maskType != TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK)
        require(target.size == request.expectedWidth && target.height == request.expectedHeight) {
            "Mask target must be ${request.expectedWidth}x${request.expectedHeight}"
        }
        // The static renderer can capture this before lazily acquiring the target FBO so the
        // operation boundary includes both allocation and drawing. Direct callers still get
        // the local fallback snapshot.
        val state = glStateSnapshot ?: TransitionGlStateSnapshot.capture()
        try {
        target.bind()
        val fboStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        check(fboStatus == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "Mask FBO incomplete: 0x${fboStatus.toString(16)}"
        }
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisable(GLES30.GL_STENCIL_TEST)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        request.maskRenderStartNs = System.nanoTime()
        try {
            drawMask()
        } finally {
            request.maskRenderEndNs = System.nanoTime()
        }
        val drawError = GLES30.glGetError()
        check(drawError == GLES30.GL_NO_ERROR) {
            "Mask capture GL error: 0x${drawError.toString(16)}"
        }

        val channels = if (target.colorFormat == WaterWorldRenderTarget.ColorFormat.R8) 1 else 4
        val format = if (channels == 1) GLES30.GL_RED else GLES30.GL_RGBA
        val oldPackAlignment = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_PACK_ALIGNMENT, oldPackAlignment, 0)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        if (deferEvidenceProcessing && pboReadbackQueue != null) {
            val submitted = pboReadbackQueue.submit(
                request = request,
                width = target.size,
                height = target.height,
                channels = channels,
                format = format,
                sourceSha256 = sourceSha256,
                sourceTextureSha256 = sourceTextureSha256,
            )
            check(submitted) { "GPU_READBACK_QUEUE_FULL:${request.captureId}" }
            check(oldPackAlignment[0] > 0) { "Invalid GL_PACK_ALIGNMENT=${oldPackAlignment[0]}" }
            return TransitionMaskCaptureResult(
                captureId = request.captureId,
                objectId = request.objectId,
                passId = request.passId.wireId,
                maskType = request.maskType.name,
                status = "READBACK_PENDING",
                visibilityStatus = "READBACK_PENDING",
                outputPath = request.outputPath.absolutePath,
                width = target.size,
                height = target.height,
                threshold = request.threshold,
                confidence = "GPU_FENCE_PENDING",
                sourceSha256 = sourceSha256,
                sourceTextureSha256 = sourceTextureSha256,
                renderSha256 = null,
                alphaHistogram = null,
                nonzeroPixelCount = 0L,
                coveragePixelCount = 0L,
                coordinateOrigin = "PNG_TOP_LEFT",
                readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
                colorFormat = target.colorFormat.name,
                channelCount = channels,
                channelSemantic = if (channels == 1) "R8_LINEAR_INTENSITY" else "RGBA8_LINEAR_LUMINANCE_REC709",
                alphaSemantic = if (channels == 1) "NO_ALPHA_CHANNEL" else "GLSL_ALPHA_ONE_CLEAR_ZERO_NOT_ENCODED",
                maskEncoding = "PNG_GRAY8_LINEAR_INTENSITY_0_255",
                fboComplete = true,
                glError = "GL_NO_ERROR",
                detail = null,
                readbackChannels = channels,
                transitionId = request.transitionId,
                readbackMode = "PBO_FENCE",
            )
        }
        val readBuffer = ByteBuffer.allocateDirect(target.size * target.height * channels)
            .order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, target.size, target.height, format, GLES30.GL_UNSIGNED_BYTE, readBuffer)
        check(oldPackAlignment[0] > 0) { "Invalid GL_PACK_ALIGNMENT=$oldPackAlignment[0]" }
        val readError = GLES30.glGetError()
        check(readError == GLES30.GL_NO_ERROR) {
            "Mask readback GL error: 0x${readError.toString(16)}"
        }

        val bottomUp = ByteArray(readBuffer.capacity())
        readBuffer.position(0)
        readBuffer.get(bottomUp)
        val readback = TransitionMaskCaptureResult(
            captureId = request.captureId,
            objectId = request.objectId,
            passId = request.passId.wireId,
            maskType = request.maskType.name,
            status = "READBACK_COMPLETE",
            visibilityStatus = "READBACK_COMPLETE",
            outputPath = request.outputPath.absolutePath,
            width = target.size,
            height = target.height,
            threshold = request.threshold,
            confidence = "PENDING_CPU_PROCESSING",
            sourceSha256 = sourceSha256,
            sourceTextureSha256 = sourceTextureSha256,
            renderSha256 = null,
            alphaHistogram = null,
            nonzeroPixelCount = 0L,
            coveragePixelCount = 0L,
            coordinateOrigin = "PNG_TOP_LEFT",
            readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
            colorFormat = target.colorFormat.name,
            channelCount = channels,
            channelSemantic = if (channels == 1) "R8_LINEAR_INTENSITY" else "RGBA8_LINEAR_LUMINANCE_REC709",
            alphaSemantic = if (channels == 1) "NO_ALPHA_CHANNEL" else "GLSL_ALPHA_ONE_CLEAR_ZERO_NOT_ENCODED",
            maskEncoding = "PNG_GRAY8_LINEAR_INTENSITY_0_255",
            fboComplete = true,
            glError = "GL_NO_ERROR",
            detail = null,
            rawReadbackBottomUp = bottomUp,
            readbackChannels = channels,
            transitionId = request.transitionId,
            readbackMode = "DIRECT",
        )
        return if (deferEvidenceProcessing) readback else processReadback(request, readback)
        } finally {
            if (glStateSnapshot == null) state.restore()
        }
    }

    /** CPU-only half of a capture job. Call from a worker after GL readback has returned. */
    fun processReadback(
        request: TransitionMaskCaptureRequest,
        readback: TransitionMaskCaptureResult,
        ensureActive: () -> Unit = {},
    ): TransitionMaskCaptureResult = writeMaskEvidencePng(
        request,
        processReadbackToMemory(request, readback, ensureActive),
        ensureActive,
    )

    /** CPU-only processing; the returned original 0..255 mask is ready for runtime use. */
    fun processReadbackToMemory(
        request: TransitionMaskCaptureRequest,
        readback: TransitionMaskCaptureResult,
        ensureActive: () -> Unit = {},
    ): TransitionMaskCaptureResult {
        ensureActive()
        require(readback.captureId == request.captureId)
        require(readback.transitionId == request.transitionId) { "CAPTURE_CANCELLED:transition-id-mismatch:${request.captureId}" }
        require(readback.status == "READBACK_COMPLETE")
        val bottomUp = checkNotNull(readback.rawReadbackBottomUp) { "GPU_READBACK_BUFFER_MISSING:${request.captureId}" }
        val channels = checkNotNull(readback.readbackChannels)
        val isGlassContribution = request.maskType == TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK &&
            request.objectId in GLASS_OBJECT_IDS
        val pixels = if (channels == 1) {
            TransitionMaskPixelDecoder.r8ToTopLeftGray(bottomUp, readback.width, readback.height)
        } else {
            TransitionMaskPixelDecoder.rgba8ToTopLeftGray(
                bottomUpRgba = bottomUp,
                width = readback.width,
                height = readback.height,
                requireReplicatedRgb = isGlassContribution,
            )
        }
        val histogram = LongArray(256)
        var nonzero = 0L
        var covered = 0L
        val thresholdByte = (request.threshold * 255f).toInt().coerceIn(0, 255)
        pixels.forEachIndexed { index, byte ->
            if ((index and 0x3fff) == 0) ensureActive()
            val value = byte.toInt() and 0xFF
            histogram[value]++
            if (value > 0) nonzero++
            if (value > 0 && value >= thresholdByte) covered++
        }

        return readback.copy(
            status = "CAPTURED",
            visibilityStatus = when (request.maskType) {
                TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK -> "SOURCE_ALPHA_PROJECTED_TO_SCREEN"
                TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK -> "PROJECTED_COVERAGE_ONLY"
                TransitionMaskCaptureRequest.MaskType.RESIDENT_SEGMENT_MASK -> "RESIDENT_SEGMENT_INDEPENDENT_PROJECTED_COVERAGE"
                TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE -> "GPU_3D_TEXTURE_ALPHA_SLICE"
                TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK -> "SHADER_CONTRIBUTION_INTENSITY"
                TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK -> "UNKNOWN"
            },
            outputPath = request.outputPath.absolutePath,
            confidence = when (request.maskType) {
                TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK,
                TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
                TransitionMaskCaptureRequest.MaskType.RESIDENT_SEGMENT_MASK -> "HIGH"
                TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE -> "HIGH"
                TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK -> "MEDIUM"
                TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK -> "UNKNOWN"
            },
            renderSha256 = null,
            alphaHistogram = histogram,
            nonzeroPixelCount = nonzero,
            coveragePixelCount = covered,
            maskPixelsTopLeft = pixels,
            rawReadbackBottomUp = null,
            readbackChannels = channels,
            transitionId = request.transitionId,
            rawMaskSha256 = sha256(pixels),
            pngSha256 = null,
        )
    }

    /** Evidence-only PNG encoding and file hashing; runtime masks already exist in memory. */
    fun writeMaskEvidencePng(
        request: TransitionMaskCaptureRequest,
        memoryResult: TransitionMaskCaptureResult,
        ensureActive: () -> Unit = {},
    ): TransitionMaskCaptureResult {
        ensureActive()
        require(memoryResult.captureId == request.captureId)
        require(memoryResult.status == "CAPTURED")
        val pixels = checkNotNull(memoryResult.maskPixelsTopLeft) { "MASK_MEMORY_BUFFER_MISSING:${request.captureId}" }
        check(pixels.size == memoryResult.width * memoryResult.height)
        request.outputPath.parentFile?.mkdirs()
        try {
            writeGrayscalePng(request.outputPath, memoryResult.width, memoryResult.height, pixels)
            ensureActive()
        } catch (error: Throwable) {
            request.outputPath.delete()
            throw error
        }
        val pngSha = sha256(request.outputPath)
        ensureActive()
        return memoryResult.copy(
            outputPath = request.outputPath.absolutePath,
            renderSha256 = pngSha,
            pngSha256 = pngSha,
        )
    }

    fun unknownVisibility(
        request: TransitionMaskCaptureRequest,
        sourceSha256: String?,
        sourceTextureSha256: String?,
    ): TransitionMaskCaptureResult =
        TransitionMaskCaptureResult(
            request.captureId,
            request.objectId,
            request.passId.wireId,
            request.maskType.name,
            "UNKNOWN",
            "UNKNOWN",
            null,
            CANVAS_SIZE,
            CANVAS_SIZE,
            request.threshold,
            "UNKNOWN",
            sourceSha256,
            sourceTextureSha256,
            null,
            null,
            0L,
            0L,
            "PNG_TOP_LEFT",
            "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            "Depth-correct occlusion isolation was not captured; no visibility mask was fabricated.",
        ).copy(transitionId = request.transitionId)

    fun release() {
        meshMaskProgram?.release()
        residentMaskProgram?.release()
        fullscreenMaskProgram?.release()
        meshMaskProgram = null
        residentMaskProgram = null
        fullscreenMaskProgram = null
    }

    private fun writeGrayscalePng(file: File, width: Int, height: Int, pixels: ByteArray) {
        require(pixels.size == width * height)
        val scanlines = ByteArray((width + 1) * height)
        for (y in 0 until height) {
            val rowStart = y * (width + 1)
            scanlines[rowStart] = 0
            System.arraycopy(pixels, y * width, scanlines, rowStart + 1, width)
        }
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { it.write(scanlines) }
        FileOutputStream(file).use { raw ->
            val output = DataOutputStream(raw)
            output.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            val header = ByteArrayOutputStream()
            DataOutputStream(header).use {
                it.writeInt(width)
                it.writeInt(height)
                it.writeByte(8)
                it.writeByte(0)
                it.writeByte(0)
                it.writeByte(0)
                it.writeByte(0)
            }
            writePngChunk(output, "IHDR", header.toByteArray())
            writePngChunk(output, "IDAT", compressed.toByteArray())
            writePngChunk(output, "IEND", ByteArray(0))
            output.flush()
        }
    }

    private fun writePngChunk(output: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        output.writeInt(data.size)
        output.write(typeBytes)
        output.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        output.writeInt(crc.value.toInt())
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    companion object {
        const val CANVAS_SIZE = 1254
        const val CORE_VOLUME_OBJECT_ID = "CoreVolume3D"
        const val CORE_VOLUME_SLICE_OBJECT_PREFIX = "CoreVolume3D_slice_"
        private val GLASS_OBJECT_IDS = setOf("sphere_back", "sphere_front")

        const val MESH_MASK_FRAGMENT = """#version 300 es
            precision highp float;
            in vec2 vUv;
            in vec2 vScreenUv;
            in vec3 vNormal;
            uniform sampler2D uTexture;
            uniform vec4 uTint;
            uniform float uAlphaCutoff;
            uniform float uSphereClip;
            uniform vec2 uSphereCenter;
            uniform float uSphereInnerRadius;
            uniform vec2 uCanvas;
            uniform int uMaskMode;
            uniform int uIsOuterDroplet;
            uniform float uAlphaScale;
            out vec4 fragColor;

            void main() {
                float clipAlpha = 1.0;
                if (uSphereClip > 0.5) {
                    float sr = length(vScreenUv * uCanvas - uSphereCenter) / (uSphereInnerRadius + 6.0);
                    if (sr >= 1.0) discard;
                    clipAlpha = 1.0 - smoothstep(0.93, 1.0, sr);
                }
                vec4 tex = texture(uTexture, vUv);
                float alpha;
                if (uMaskMode == 0) {
                    alpha = tex.a;
                } else if (uMaskMode == 2) {
                    vec2 b = vUv * 2.0 - 1.0;
                    float br = length(b);
                    if (br > 1.0) discard;
                    if (uIsOuterDroplet == 1) {
                        float rim = smoothstep(0.62, 0.94, br) * (1.0 - smoothstep(0.94, 1.0, br));
                        float s1 = exp(-dot(b + vec2(0.35), b + vec2(0.35)) * 18.0);
                        float s2 = exp(-dot(b - vec2(0.32, 0.35), b - vec2(0.32, 0.35)) * 14.0) * 0.45;
                        alpha = clamp((tex.a * 0.45 + rim * 0.72 + s1 * 0.92 + s2 * 0.45) * uTint.a * uAlphaScale, 0.0, 1.0);
                    } else {
                        float rim = smoothstep(0.55, 0.92, br) * (1.0 - smoothstep(0.92, 1.0, br));
                        float spec = exp(-dot(b + vec2(0.34), b + vec2(0.34)) * 16.0);
                        alpha = clamp((tex.a * 0.65 + spec * 0.85 + rim * 0.50) * uTint.a * clipAlpha * uAlphaScale, 0.0, 1.0);
                    }
                    if (alpha < 0.002) discard;
                } else {
                    alpha = tex.a * uTint.a * clipAlpha;
                    if (alpha <= 0.005 || (uAlphaCutoff > 0.0 && alpha < uAlphaCutoff)) discard;
                }
                fragColor = vec4(alpha, alpha, alpha, 1.0);
            }
        """

        const val RESIDENT_MASK_FRAGMENT = """#version 300 es
            precision highp float;
            in vec2 vUv;
            in float vCanonicalS;
            uniform vec4 uTint;
            uniform float uRibbonStyle;
            out vec4 fragColor;
            void main() {
                float across = abs(vUv.y * 2.0 - 1.0);
                float endFade = smoothstep(0.0, 0.11, vUv.x) * smoothstep(0.0, 0.13, 1.0 - vUv.x);
                float twist = 0.82 + 0.18 * sin(vUv.x * 10.5 + uRibbonStyle * 2.1);
                float wave = 0.5 + 0.5 * cos((vUv.y * 2.0 - 1.0) * 10.5 + vUv.x * 6.8);
                float streak = 0.56 + 0.44 * pow(wave, 1.4);
                float body;
                float rim;
                float core;
                if (uRibbonStyle < 0.5) {
                    body = (1.0 - smoothstep(0.16, 1.0, across)) * 0.52 * streak;
                    rim = exp(-28.0 * pow(across - 0.64, 2.0)) * 0.62;
                    core = exp(-24.0 * across * across) * 0.60;
                } else if (uRibbonStyle < 1.5) {
                    body = exp(-2.9 * across * across) * 0.54 * streak;
                    rim = exp(-26.0 * pow(across - 0.52, 2.0)) * 0.40;
                    core = exp(-34.0 * across * across) * 1.06;
                } else {
                    body = (1.0 - smoothstep(0.15, 1.0, across)) * 0.50 * streak;
                    rim = exp(-26.0 * pow(across - 0.58, 2.0)) * 0.50;
                    core = exp(-30.0 * across * across) * 0.94;
                }
                float alpha = clamp((body + rim * 0.60 + core * 0.68) * uTint.a * endFade * twist, 0.0, 1.0);
                if (alpha < 0.002) discard;
                fragColor = vec4(alpha, alpha, alpha, 1.0);
            }
        """

        const val FULLSCREEN_MASK_FRAGMENT = """#version 300 es
            precision highp float;
            in vec2 vUv;
            uniform vec2 uCanvas;
            uniform vec2 uSphereCenter;
            uniform float uSphereOuterRadius;
            uniform float uSphereInnerRadius;
            uniform int uScreenMaskKind;
            out vec4 fragColor;
            void main() {
                vec2 px = vUv * uCanvas;
                float coverage;
                if (uScreenMaskKind == 0) {
                    float r = length((px - uSphereCenter) / uSphereOuterRadius);
                    if (r > 1.0) discard;
                    coverage = 1.0 - smoothstep(0.995, 1.0, r);
                } else if (uScreenMaskKind == 1) {
                    float r = length((px - uSphereCenter) / (uSphereInnerRadius + 8.0));
                    if (r > 1.0) discard;
                    coverage = 1.0 - smoothstep(0.960, 1.0, r);
                } else if (uScreenMaskKind == 2) {
                    float r = length((px - uSphereCenter) / (uSphereInnerRadius + 4.0));
                    if (r > 1.0) discard;
                    coverage = 1.0 - smoothstep(0.90, 1.0, r);
                } else {
                    float r = length((px - uSphereCenter) / uSphereOuterRadius);
                    if (r > 1.005) discard;
                    coverage = 1.0 - smoothstep(0.993, 1.005, r);
                }
                fragColor = vec4(coverage, coverage, coverage, 1.0);
            }
        """
    }
}
