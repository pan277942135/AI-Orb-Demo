package com.example.waterworld.transition

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransitionReadyAttemptIdentityTest {
    @Test
    fun readyIdentityRejectsAttemptSpeciesSeedAndGlyphMaskDrift() {
        val glyphIdentity = "a".repeat(64)
        val identity = TransitionReadyAttemptIdentity(
            transitionId = "attempt-42",
            attemptGeneration = 7L,
            speciesKey = "crucian_carp",
            seed = 991L,
            glyphMaskIdentitySha256 = glyphIdentity,
        )

        assertTrue(identity.matches("attempt-42", 7L, "crucian_carp", 991L, glyphIdentity))
        assertFalse(identity.matches("attempt-43", 7L, "crucian_carp", 991L, glyphIdentity))
        assertFalse(identity.matches("attempt-42", 8L, "crucian_carp", 991L, glyphIdentity))
        assertFalse(identity.matches("attempt-42", 7L, "goldfish", 991L, glyphIdentity))
        assertFalse(identity.matches("attempt-42", 7L, "crucian_carp", 992L, glyphIdentity))
        assertFalse(identity.matches("attempt-42", 7L, "crucian_carp", 991L, "b".repeat(64)))
        assertFalse(identity.matches("attempt-42", 7L, "crucian_carp", 991L, "invalid"))
    }

    @Test
    fun glyphReceiptRequiresAContentFingerprint() {
        val receipt = TransitionGlyphReadyReceipt(
            width = 2,
            height = 2,
            coverageStatus = "FULL",
            fontSha256ByName = mapOf("font.ttf" to "c".repeat(64)),
            glyphMaskIdentitySha256 = "d".repeat(64),
        )

        assertTrue(receipt.isValid)
        assertFalse(receipt.copy(glyphMaskIdentitySha256 = "missing").isValid)
    }

    @Test
    fun glyphMaskIdentityIsStableAndTracksTextureContent() {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.TRANSPARENT)
        }
        val mask = OrbGlyphTextMaskFactory.GlyphMask(
            bitmap = bitmap,
            width = 2,
            height = 2,
            glyphAlphaMask = byteArrayOf(0, 0, 0, 0),
            glyphSdf = byteArrayOf(1, 2, 3, 4),
            glyphStrokeProgress = null,
            glyphSkeletonSamples = floatArrayOf(0.25f, 0.5f),
            glyphFillSamples = floatArrayOf(0.5f, 0.5f),
            glyphBounds = Rect(0, 0, 2, 2),
            aspectRatio = 1f,
            glyphStrokeWidth = 1f,
            glyphFontMapping = mapOf("鲫" to "font.ttf"),
            glyphFontSha256 = mapOf("font.ttf" to "c".repeat(64)),
            glyphCodepoints = mapOf("鲫" to "U+9CAB"),
            glyphCoverageStatus = "FULL",
        )

        try {
            val original = mask.identitySha256()
            assertEquals(original, mask.identitySha256())
            bitmap.setPixel(0, 0, Color.WHITE)
            assertNotEquals(original, mask.identitySha256())
        } finally {
            mask.recycle()
        }
    }
}
