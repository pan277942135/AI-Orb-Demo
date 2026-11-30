package com.example.waterworld

import com.example.waterworld.transition.OrbGlyphTextMaskFactory
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.OrbGlyphTransitionException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OrbGlyphTextMaskRobolectricTest {

    @Test
    fun frozenFontsProduceAlphaSdfSkeletonAndFillForFishCharacters() {
        val assets = RuntimeEnvironment.getApplication().assets
        val mapping = OrbGlyphTextMaskFactory.loadGlyphFontMapping(assets)
        assertEquals("NotoSansSC-variable.ttf", mapping["鮰"])
        assertTrue(mapping.values.contains("MaShanZheng-Regular.ttf"))
        assets.open("fonts/MaShanZheng-OFL.txt").close()
        assets.open("fonts/NotoSansSC-OFL.txt").close()

        try {
            OrbGlyphTextMaskFactory.createMask("  ", assets)
            fail("Expected GLYPH_MASK_EMPTY for blank species text")
        } catch (expected: OrbGlyphTransitionException) {
            assertEquals(OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY, expected.errorCode)
        }

        val mask = OrbGlyphTextMaskFactory.createMask("叉尾鮰", assets)
        try {
            assertTrue(mask.width > 0 && mask.height > 0)
            assertEquals(mask.width * mask.height, mask.glyphAlphaMask.size)
            assertEquals(mask.width * mask.height, mask.glyphSdf.size)
            assertTrue(mask.glyphSkeletonSamples.size > 200)
            assertTrue(mask.glyphFillSamples.size > 400)
            assertEquals("NotoSansSC-variable.ttf", mask.glyphFontMapping["鮰"])
        } finally {
            mask.recycle()
        }
    }
}
