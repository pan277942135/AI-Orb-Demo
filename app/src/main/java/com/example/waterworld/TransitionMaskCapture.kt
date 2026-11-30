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
)

internal data class TransitionMaskCaptureRequest(
    val objectId: String,
    val passId: WaterWorldRenderGraph.PassId,
    val snapshot: WaterWorldDynamicFrameSnapshot,
    val maskType: MaskType,
    val threshold: Float,
    val outputPath: File,
    val captureId: String,
) {
    enum class MaskType {
        SOURCE_ALPHA_MASK,
        PROJECTED_COVERAGE_MASK,
        SCENE_VISIBLE_MASK,
        CONTRIBUTION_MASK,
    }

    init {
        require(objectId.isNotBlank() && captureId.isNotBlank())
        require(threshold.isFinite() && threshold in 0f..1f)
        require(snapshot.staticReferenceMode && snapshot.globalTimeSeconds == 0.0) {
            "Transition mask capture requires the exact T=0 static snapshot"
        }
    }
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
    val fboComplete: Boolean?,
    val glError: String?,
    val detail: String?,
) {
    fun toJson(): JSONObject {
        val histogram = alphaHistogram?.let { values ->
            JSONArray().also { array -> values.forEach(array::put) }
        } ?: JSONObject.NULL
        return JSONObject()
            .put("captureId", captureId)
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
            .put("fboComplete", fboComplete ?: JSONObject.NULL)
            .put("glError", glError ?: JSONObject.NULL)
            .put("detail", detail ?: JSONObject.NULL)
    }
}

/** Diagnostic-only shaders and readback encoder for the existing Water World render target pool. */
internal class TransitionMaskCapture {
    private var meshMaskProgram: WaterWorldProgram? = null
    private var residentMaskProgram: WaterWorldProgram? = null
    private var fullscreenMaskProgram: WaterWorldProgram? = null

    fun meshProgram(): WaterWorldProgram =
        meshMaskProgram ?: WaterWorldProgram(WaterWorldShaders.MESH_VERTEX, MESH_MASK_FRAGMENT)
            .also { meshMaskProgram = it }

    fun residentProgram(): WaterWorldProgram =
        residentMaskProgram ?: WaterWorldProgram(WaterWorldShaders.RESIDENT_RIBBON_VERTEX, RESIDENT_MASK_FRAGMENT)
            .also { residentMaskProgram = it }

    fun fullscreenProgram(): WaterWorldProgram =
        fullscreenMaskProgram ?: WaterWorldProgram(WaterWorldShaders.FULLSCREEN_VERTEX, FULLSCREEN_MASK_FRAGMENT)
            .also { fullscreenMaskProgram = it }

    fun capture(
        request: TransitionMaskCaptureRequest,
        target: WaterWorldRenderTarget,
        sourceSha256: String?,
        sourceTextureSha256: String?,
        drawMask: () -> Unit,
    ): TransitionMaskCaptureResult {
        require(request.maskType != TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK)
        require(target.size == CANVAS_SIZE && target.height == CANVAS_SIZE) {
            "Mask target must be ${CANVAS_SIZE}x${CANVAS_SIZE}"
        }
        target.bind()
        try {
        val fboStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        check(fboStatus == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "Mask FBO incomplete: 0x${fboStatus.toString(16)}"
        }
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glColorMask(true, true, true, true)
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        drawMask()
        val drawError = GLES30.glGetError()
        check(drawError == GLES30.GL_NO_ERROR) {
            "Mask capture GL error: 0x${drawError.toString(16)}"
        }

        val channels = if (target.colorFormat == WaterWorldRenderTarget.ColorFormat.R8) 1 else 4
        val format = if (channels == 1) GLES30.GL_RED else GLES30.GL_RGBA
        val oldPackAlignment = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_PACK_ALIGNMENT, oldPackAlignment, 0)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        val readBuffer = ByteBuffer.allocateDirect(target.size * target.height * channels)
            .order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, target.size, target.height, format, GLES30.GL_UNSIGNED_BYTE, readBuffer)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, oldPackAlignment[0])
        val readError = GLES30.glGetError()
        check(readError == GLES30.GL_NO_ERROR) {
            "Mask readback GL error: 0x${readError.toString(16)}"
        }

        val bottomUp = ByteArray(readBuffer.capacity())
        readBuffer.position(0)
        readBuffer.get(bottomUp)
        val pixels = ByteArray(target.size * target.height)
        for (y in 0 until target.height) {
            val sourceY = target.height - 1 - y
            for (x in 0 until target.size) {
                pixels[y * target.size + x] = bottomUp[(sourceY * target.size + x) * channels]
            }
        }
        val histogram = LongArray(256)
        var nonzero = 0L
        var covered = 0L
        val thresholdByte = (request.threshold * 255f).toInt().coerceIn(0, 255)
        pixels.forEach { byte ->
            val value = byte.toInt() and 0xFF
            histogram[value]++
            if (value > 0) nonzero++
            if (value > 0 && value >= thresholdByte) covered++
        }

        request.outputPath.parentFile?.mkdirs()
        writeGrayscalePng(request.outputPath, target.size, target.height, pixels)
        val renderSha = sha256(request.outputPath)
        return TransitionMaskCaptureResult(
            request.captureId,
            request.objectId,
            request.passId.wireId,
            request.maskType.name,
            "CAPTURED",
            when (request.maskType) {
                TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK -> "SOURCE_ALPHA_PROJECTED_TO_SCREEN"
                TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK -> "PROJECTED_COVERAGE_ONLY"
                TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK -> "SHADER_CONTRIBUTION_INTENSITY"
                TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK -> "UNKNOWN"
            },
            request.outputPath.absolutePath,
            target.size,
            target.height,
            request.threshold,
            when (request.maskType) {
                TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK,
                TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK -> "HIGH"
                TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK -> "MEDIUM"
                TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK -> "UNKNOWN"
            },
            sourceSha256,
            sourceTextureSha256,
            renderSha,
            histogram,
            nonzero,
            covered,
            "PNG_TOP_LEFT",
            "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
            target.colorFormat.name,
            true,
            "GL_NO_ERROR",
            null,
        )
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDepthMask(true)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        }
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
            "Depth-correct occlusion isolation was not captured; no visibility mask was fabricated.",
        )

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

    companion object {
        const val CANVAS_SIZE = 1254
        const val CORE_VOLUME_OBJECT_ID = "CoreVolume3D"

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
