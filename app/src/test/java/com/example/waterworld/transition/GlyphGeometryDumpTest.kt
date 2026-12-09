package com.example.waterworld.transition

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Dumps the real production glyph geometry so the six-frame gap analysis is based on measured
 * numbers instead of a reading of the code.
 *
 * Writes `build/reports/gap-analysis/`:
 *  - `glyph_mask_1024x256.png`  the exact bitmap the renderer uploads
 *  - `glyph_geometry.json`      bounds, aspect ratio, per-character boxes, coverage
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlyphGeometryDumpTest {

    @Test
    fun dumpCrucianGlyphGeometry() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resources = OrbGlyphVisualExecutionResources.load(context.assets)
        val strokes = resources.requireForCrucian()
        val mask = OrbGlyphTextMaskFactory.createMask("鲫鱼", context.assets, strokes)

        val outDir = File("build/reports/gap-analysis").apply { mkdirs() }
        FileOutputStream(File(outDir, "glyph_mask_1024x256.png")).use { stream ->
            mask.bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
        }

        val alpha = mask.glyphAlphaMask
        val w = mask.width
        val h = mask.height
        var active = 0
        var left = w
        var right = -1
        var top = h
        var bottom = -1
        for (y in 0 until h) {
            for (x in 0 until w) {
                if ((alpha[y * w + x].toInt() and 0xff) >= OrbGlyphTextMaskFactory.ALPHA_SAMPLE_THRESHOLD) {
                    active++
                    if (x < left) left = x
                    if (x > right) right = x
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                }
            }
        }

        val bounds = mask.glyphBounds
        val json = JSONObject()
            .put("canvasWidth", w)
            .put("canvasHeight", h)
            .put("glyphBounds", org.json.JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            .put("glyphBoundsWidth", bounds.width())
            .put("glyphBoundsHeight", bounds.height())
            .put("glyphBoundsAspect", bounds.width().toDouble() / bounds.height().toDouble())
            .put("aspectRatioField", mask.aspectRatio.toDouble())
            .put("activePixelCount", active)
            .put("canvasCoverage", active.toDouble() / (w * h).toDouble())
            .put("inkBBox", org.json.JSONArray(listOf(left, top, right, bottom)))
            .put("inkWidth", right - left + 1)
            .put("inkHeight", bottom - top + 1)
            .put("inkAspect", (right - left + 1).toDouble() / (bottom - top + 1).toDouble())
            .put("skeletonSampleCount", mask.glyphSkeletonSamples.size / 2)
            .put("fillSampleCount", mask.glyphFillSamples.size / 2)
            .put("strokeProgressPresent", mask.glyphStrokeProgress != null)
            .put("strokeWidth", mask.glyphStrokeWidth.toDouble())
            .put("coverageStatus", mask.glyphCoverageStatus)
        File(outDir, "glyph_geometry.json").writeText(json.toString(2), Charsets.UTF_8)
        println("GLYPH_GEOMETRY " + json.toString())

        mask.recycle()
    }
}
