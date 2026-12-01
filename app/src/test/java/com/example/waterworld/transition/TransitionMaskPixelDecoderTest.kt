package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskPixelDecoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class TransitionMaskPixelDecoderTest {
    @Test
    fun r8KeepsAllCoverageBitsAndFlipsBottomUpRowsExactlyOnce() {
        val bottomUp = byteArrayOf(1, 127, 255.toByte(), 64)

        val topLeft = TransitionMaskPixelDecoder.r8ToTopLeftGray(bottomUp, width = 2, height = 2)

        assertArrayEquals(byteArrayOf(255.toByte(), 64, 1, 127), topLeft)
    }

    @Test
    fun rgbaUsesLinearLuminancePreservesRowOrderAndValidatesClearOrOpaqueAlpha() {
        val bottomUp = byteArrayOf(
            0, 0, 0, 0,  255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
            64, 64, 64, 255.toByte(),  128.toByte(), 128.toByte(), 128.toByte(), 0,
        )

        val topLeft = TransitionMaskPixelDecoder.rgba8ToTopLeftGray(bottomUp, width = 2, height = 2)

        assertArrayEquals(byteArrayOf(64, 128.toByte(), 0, 255.toByte()), topLeft)
        assertEquals(0, TransitionMaskPixelDecoder.linearLuminanceByte(0, 0, 0))
        assertEquals(255, TransitionMaskPixelDecoder.linearLuminanceByte(255, 255, 255))
    }
}
