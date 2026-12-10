package com.example.waterworld

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionMaskDiagnosticContractTest {
    @Test
    fun linearRec709KeepsEveryRgbContribution() {
        assertEquals(54, TransitionMaskPixelDecoder.linearLuminanceByte(255, 0, 0))
        assertEquals(182, TransitionMaskPixelDecoder.linearLuminanceByte(0, 255, 0))
        assertEquals(18, TransitionMaskPixelDecoder.linearLuminanceByte(0, 0, 255))
        assertEquals(0, TransitionMaskPixelDecoder.linearLuminanceByte(0, 0, 0))
    }

    @Test
    fun rgbaReadbackUsesAllChannelsAndFlipsRowsToTopLeft() {
        // OpenGL bottom row: red, green. Top row: blue, black. Alpha is one for fragments.
        val bottomUp = byteArrayOf(
            255.toByte(), 0, 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
            0, 0, 255.toByte(), 255.toByte(),
            0, 0, 0, 0,
        )
        val decoded = TransitionMaskPixelDecoder.rgba8ToTopLeftGray(bottomUp, 2, 2)
        assertEquals(listOf(18, 0, 54, 182), decoded.map { it.toInt() and 0xFF })
    }

    @Test
    fun glassRgbMustBeReplicatedWithinOneLsb() {
        val accepted = byteArrayOf(100, 101, 100, 255.toByte())
        assertEquals(101, TransitionMaskPixelDecoder.rgba8ToTopLeftGray(accepted, 1, 1, true)[0].toInt() and 0xFF)
        val rejected = byteArrayOf(100, 102, 100, 255.toByte())
        val failed = runCatching { TransitionMaskPixelDecoder.rgba8ToTopLeftGray(rejected, 1, 1, true) }
        assertTrue("RGB values outside the 1-LSB Glass tolerance must fail", failed.isFailure)
    }

    @Test
    fun rgbaAlphaMustBeClearOrOpaqueAndR8RowsAreFlipped() {
        val invalidAlpha = byteArrayOf(5, 5, 5, 128.toByte())
        assertTrue(runCatching { TransitionMaskPixelDecoder.rgba8ToTopLeftGray(invalidAlpha, 1, 1) }.isFailure)
        val decoded = TransitionMaskPixelDecoder.r8ToTopLeftGray(byteArrayOf(1, 2, 3, 4), 2, 2)
        assertEquals(listOf(3, 4, 1, 2), decoded.map { it.toInt() and 0xFF })
    }

    @Test
    fun rendererClassificationNeverPromotesUnknownOrSoftware() {
        assertEquals("SOFTWARE_GLES", WaterWorldGpuRendererClassifier.classify("Google Inc.", "Google SwiftShader", "OpenGL ES 3.2"))
        assertEquals("HARDWARE_GPU_VERIFIED", WaterWorldGpuRendererClassifier.classify("Qualcomm", "Adreno (TM) 740", "OpenGL ES 3.2"))
        assertEquals("GPU_UNVERIFIED", WaterWorldGpuRendererClassifier.classify("Vendor", "Renderer X", "OpenGL ES 3.2"))
        assertEquals("GPU_UNVERIFIED", WaterWorldGpuRendererClassifier.classify("Qualcomm", "Adreno (TM) 740", ""))
        assertFalse(WaterWorldGpuRendererClassifier.classify("Google", "SwiftShader", "OpenGL ES 3.2") == "HARDWARE_GPU_VERIFIED")
    }
}
