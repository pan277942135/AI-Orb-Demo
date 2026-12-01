package com.example.waterworld.transition

import kotlin.math.floor

/** Pixel colors are premultiplied linear RGBA, matching the scene's explicit blend convention. */
internal data class TransitionCompositeColor(
    val red: Float,
    val green: Float,
    val blue: Float,
    val alpha: Float,
)

internal enum class TransitionCompositeBlend { OPAQUE_COVERAGE, PREMULTIPLIED_ALPHA, ADDITIVE }

internal data class TransitionCompositeLayer(
    val sourceObjectId: String,
    val renderOrder: Int,
    val depth: Float,
    val depthTest: Boolean,
    val depthWrite: Boolean,
    val blendMode: TransitionCompositeBlend,
    val premultipliedColor: TransitionCompositeColor,
    val sourceCoverage: Int,
    val dissolveProgress: Float,
    val deterministicSeed: Long,
)

/** CPU reference for the order-preserving object redraw path used by the GL stencil dissolve. */
internal object TransitionObjectCompositor {
    fun isDissolved(progress: Float, canvasX: Int, canvasY: Int, seed: Long, coverage: Int): Boolean {
        if (coverage <= 0) return false
        val p = progress.coerceIn(0f, 1f)
        if (p <= 0f) return false
        if (p >= 1f) return true
        return stableNoise(canvasX, canvasY, seed) < p
    }

    fun compositePixel(
        environment: TransitionCompositeColor,
        layers: List<TransitionCompositeLayer>,
        canvasX: Int,
        canvasY: Int,
    ): TransitionCompositeColor {
        var output = environment
        var depthBuffer = Float.POSITIVE_INFINITY
        layers.sortedBy { it.renderOrder }.forEach { layer ->
            if (isDissolved(layer.dissolveProgress, canvasX, canvasY, layer.deterministicSeed, layer.sourceCoverage)) return@forEach
            if (layer.depthTest && layer.depth > depthBuffer) return@forEach
            val coverage = (layer.sourceCoverage.coerceIn(0, 255) / 255f)
            val sourceAlpha = (layer.premultipliedColor.alpha * coverage).coerceIn(0f, 1f)
            output = when (layer.blendMode) {
                TransitionCompositeBlend.OPAQUE_COVERAGE -> TransitionCompositeColor(
                    layer.premultipliedColor.red * coverage + output.red * (1f - coverage),
                    layer.premultipliedColor.green * coverage + output.green * (1f - coverage),
                    layer.premultipliedColor.blue * coverage + output.blue * (1f - coverage),
                    sourceAlpha + output.alpha * (1f - coverage),
                )
                TransitionCompositeBlend.PREMULTIPLIED_ALPHA -> TransitionCompositeColor(
                    layer.premultipliedColor.red * coverage + output.red * (1f - sourceAlpha),
                    layer.premultipliedColor.green * coverage + output.green * (1f - sourceAlpha),
                    layer.premultipliedColor.blue * coverage + output.blue * (1f - sourceAlpha),
                    sourceAlpha + output.alpha * (1f - sourceAlpha),
                )
                TransitionCompositeBlend.ADDITIVE -> TransitionCompositeColor(
                    output.red + layer.premultipliedColor.red * coverage,
                    output.green + layer.premultipliedColor.green * coverage,
                    output.blue + layer.premultipliedColor.blue * coverage,
                    maxOf(output.alpha, sourceAlpha),
                )
            }
            if (layer.depthWrite && sourceAlpha > 0f) depthBuffer = layer.depth
        }
        return output
    }

    /** Full source mask is sampled per object; overlapping masks never arbitrate for a shared pixel. */
    fun validateIndependentCoverage(masks: Map<String, ByteArray>): TransitionIndependentCoverageResult {
        require(masks.isNotEmpty())
        val sizes = masks.values.map { it.size }.distinct()
        require(sizes.size == 1) { "Mask canvas dimensions differ" }
        val objectIds = masks.keys
        val perObjectNonzero = masks.mapValues { (_, mask) -> mask.count { it.toInt() != 0 } }
        val emptyCount = perObjectNonzero.values.count { it == 0 }
        val sharedCoordinates = LongArray(sizes.single())
        for (mask in masks.values) {
            for (i in mask.indices) if (mask[i].toInt() != 0) sharedCoordinates[i]++
        }
        val overlapPixelCount = sharedCoordinates.count { it > 1 }
        val maxOverlap = sharedCoordinates.maxOrNull()?.toInt() ?: 0
        return TransitionIndependentCoverageResult(
            objectCount = objectIds.size,
            uniqueObjectIdCount = objectIds.size,
            emptyObjectMaskCount = emptyCount,
            overlapPixelCount = overlapPixelCount,
            maxOverlapLayersPerPixel = maxOverlap,
            originalCoveragePixels = perObjectNonzero.values.sum(),
            retainedCoveragePixels = perObjectNonzero.values.sum(),
        )
    }

    fun selfCheck(): Boolean {
        val env = TransitionCompositeColor(0.02f, 0.04f, 0.08f, 1f)
        val back = TransitionCompositeLayer(
            "back", 1, 0.7f, true, true, TransitionCompositeBlend.OPAQUE_COVERAGE,
            TransitionCompositeColor(0.1f, 0.7f, 0.2f, 1f), 255, 0f, 11L,
        )
        val front = TransitionCompositeLayer(
            "front", 2, 0.2f, true, true, TransitionCompositeBlend.OPAQUE_COVERAGE,
            TransitionCompositeColor(0.8f, 0.1f, 0.1f, 1f), 255, 0f, 22L,
        )
        val frontVisible = compositePixel(env, listOf(back, front), 3, 5)
        val frontGone = compositePixel(env, listOf(back, front.copy(dissolveProgress = 1f)), 3, 5)
        return frontVisible.red > frontVisible.green && frontGone.green > frontGone.red
    }

    private fun stableNoise(x: Int, y: Int, seed: Long): Float {
        var value = x * -1640531527 + y * -2048144789 + seed.toInt()
        value = value xor (value ushr 16)
        value *= -2048144789
        value = value xor (value ushr 13)
        value *= -1028477387
        value = value xor (value ushr 16)
        return (value ushr 8).toFloat() / 16_777_216f
    }
}

internal data class TransitionIndependentCoverageResult(
    val objectCount: Int,
    val uniqueObjectIdCount: Int,
    val emptyObjectMaskCount: Int,
    val overlapPixelCount: Int,
    val maxOverlapLayersPerPixel: Int,
    val originalCoveragePixels: Int,
    val retainedCoveragePixels: Int,
) {
    val lostCoveragePixelCount: Int get() = originalCoveragePixels - retainedCoveragePixels
}
