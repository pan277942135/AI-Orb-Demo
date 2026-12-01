package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskCapture
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransitionMaskEvidenceWriterTest {
    @Test
    fun asynchronousPngWriterProducesExplicitPartialManifestAndSeparateHashes() {
        val directory = File(System.getProperty("java.io.tmpdir"), "orb-glyph-mask-writer-${UUID.randomUUID()}")
        assertTrue(directory.mkdirs())
        try {
            val request = TransitionMaskCaptureRequest(
                objectId = TransitionMaskCapture.CORE_VOLUME_OBJECT_ID,
                passId = com.example.waterworld.WaterWorldRenderGraph.PassId.WATER_INTERIOR,
                snapshot = WaterWorldDynamicFrameSnapshot.staticZero(),
                maskType = TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE,
                threshold = 0f,
                outputPath = File(directory, "source_masks/core_volume_z00.png"),
                captureId = "core-volume-z00",
                expectedWidth = 256,
                expectedHeight = 256,
                sliceIndex = 0,
                snapshotFingerprint = "snapshot-test",
                transitionId = "transition-test",
            )
            val pixels = ByteArray(256 * 256) { index -> if (index % 2 == 0) 0.toByte() else 255.toByte() }
            val result = TransitionMaskCaptureResult(
                captureId = request.captureId,
                objectId = request.objectId,
                passId = request.passId.wireId,
                maskType = request.maskType.name,
                status = "CAPTURED",
                visibilityStatus = "GPU_3D_TEXTURE_ALPHA_SLICE",
                outputPath = request.outputPath.absolutePath,
                width = request.expectedWidth,
                height = request.expectedHeight,
                threshold = request.threshold,
                confidence = "HIGH",
                sourceSha256 = null,
                sourceTextureSha256 = null,
                renderSha256 = null,
                alphaHistogram = null,
                nonzeroPixelCount = pixels.count { it.toInt() != 0 }.toLong(),
                coveragePixelCount = pixels.count { it.toInt() != 0 }.toLong(),
                coordinateOrigin = "PNG_TOP_LEFT",
                readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
                colorFormat = "R8",
                channelCount = 1,
                channelSemantic = "R8_LINEAR_INTENSITY",
                alphaSemantic = "NO_ALPHA_CHANNEL",
                maskEncoding = "PNG_GRAY8_LINEAR_INTENSITY_0_255",
                fboComplete = true,
                glError = "GL_NO_ERROR",
                detail = null,
                maskPixelsTopLeft = pixels,
                transitionId = request.transitionId,
                readbackMode = "PBO_FENCE",
                rawMaskSha256 = sha256(pixels),
            )

            val writer = TransitionMaskEvidenceWriter(directory, queueCapacity = 1)
            assertEquals("QUEUED", writer.enqueue(request, result))
            val summary = writer.finish()
            assertEquals(1, summary.expectedCount)
            assertEquals(1, summary.completeCount)
            assertEquals(0, summary.failedCount)
            assertFalse(summary.isComplete) // One real result must never masquerade as 82/82 FULL evidence.

            val png = request.outputPath
            assertTrue(png.isFile && png.length() > 0L)
            val manifest = JSONObject(File(directory, TransitionMaskEvidenceWriter.MANIFEST_NAME).readText())
            assertEquals("PARTIAL", manifest.getString("status"))
            assertEquals(82, manifest.getInt("expectedCaptureCount"))
            val row = manifest.getJSONArray("captures").getJSONObject(0)
            assertEquals("COMPLETE", row.getString("status"))
            assertEquals(sha256(pixels), row.getString("rawMaskSha256"))
            assertEquals(sha256(png.readBytes()), row.getString("pngSha256"))
            assertTrue(row.getString("rawMaskSha256") != row.getString("pngSha256"))
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

}
