package com.example.waterworld.transition

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Real CPU cost probe for the click-path glyph work.
 *
 * This is a measurement harness, not a gate: it asserts only structural invariants and writes the
 * measured numbers to `build/reports/glyph-prewarm-cost/` so the prewarm budget decision is based on
 * data instead of assumptions. Timings are CPU-only (Robolectric native graphics, no GL).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlyphPrewarmCostProbeTest {

    @Test
    fun probe_glyphMaskCpuCostForFullCatalog() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val assets = context.assets
        val resources = OrbGlyphVisualExecutionResources.load(assets)
        val strokes = resources.requireForCrucian()

        val rows = JSONArray()
        var totalBytes = 0L
        var totalMs = 0.0

        for (species in DemoSpeciesCatalog.SPECIES) {
            val authored = if (species.speciesKey == "crucian_carp") strokes else null
            // Warm-up run absorbs class loading / typeface cache effects.
            OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets, authored).recycle()

            val samples = LongArray(RUNS)
            var bytes = 0L
            for (run in 0 until RUNS) {
                val started = System.nanoTime()
                val mask = OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets, authored)
                samples[run] = System.nanoTime() - started
                if (run == 0) bytes = estimateBytes(mask)
                mask.recycle()
            }
            val sorted = samples.sorted()
            val medianMs = sorted[sorted.size / 2] / 1_000_000.0
            totalBytes += bytes
            totalMs += medianMs
            rows.put(
                JSONObject()
                    .put("classIndex", species.classIndex)
                    .put("speciesKey", species.speciesKey)
                    .put("text", species.displayNameZh)
                    .put("medianMs", medianMs)
                    .put("minMs", sorted.first() / 1_000_000.0)
                    .put("maxMs", sorted.last() / 1_000_000.0)
                    .put("estimatedBytes", bytes),
            )
        }

        val report = JSONObject()
            .put("schema", "glyph-prewarm-cost-probe/1.0")
            .put("environment", "ROBOLECTRIC_NATIVE_GRAPHICS_CPU_ONLY")
            .put("deviceGlFree", true)
            .put("runs", RUNS)
            .put("speciesCount", DemoSpeciesCatalog.SPECIES.size)
            .put("totalMedianMs", totalMs)
            .put("totalEstimatedBytes", totalBytes)
            .put("species", rows)

        val out = File("build/reports/glyph-prewarm-cost/glyph_mask_cost_probe.json")
        out.parentFile?.mkdirs()
        out.writeText(report.toString(2), Charsets.UTF_8)
        println("GLYPH_COST_PROBE species=${DemoSpeciesCatalog.SPECIES.size} " +
            "totalMedianMs=${"%.1f".format(totalMs)} totalBytes=$totalBytes")
        println(report.toString(2))

        // Structural invariants only — never a timing threshold (timings are machine dependent).
        assert(rows.length() == DemoSpeciesCatalog.SPECIES.size)
        assert(totalBytes > 0L)
    }

    private fun estimateBytes(mask: OrbGlyphTextMaskFactory.GlyphMask): Long {
        var bytes = mask.bitmap.byteCount.toLong()
        bytes += mask.glyphAlphaMask.size
        bytes += mask.glyphSdf.size
        bytes += mask.glyphStrokeProgress?.size ?: 0
        bytes += mask.glyphSkeletonSamples.size * 4L
        bytes += mask.glyphFillSamples.size * 4L
        return bytes
    }

    private companion object {
        const val RUNS = 5
    }
}
