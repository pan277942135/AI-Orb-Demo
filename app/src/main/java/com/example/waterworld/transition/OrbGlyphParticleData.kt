package com.example.waterworld.transition

import kotlin.math.min

/** Maps real sampled source masks to the target glyph; no synthetic disk or global source point is used. */
internal object OrbGlyphParticleData {
    data class TargetRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    fun computeTargetRect(
        sphereCenterX: Float,
        sphereCenterY: Float,
        sphereRadiusPx: Float,
        canvasSize: Float,
        glyphAspectRatio: Float,
    ): TargetRect {
        require(sphereRadiusPx > 0f && canvasSize > 0f && glyphAspectRatio > 0f)
        val sphereDiameter = sphereRadiusPx * 2f
        var targetWidth = min(sphereDiameter * 0.86f, canvasSize * 0.76f)
        var targetHeight = targetWidth * glyphAspectRatio
        val maxHeight = sphereDiameter * 0.52f
        if (targetHeight > maxHeight) {
            val scale = maxHeight / targetHeight
            targetWidth *= scale
            targetHeight *= scale
        }
        return TargetRect(
            left = sphereCenterX - targetWidth * 0.5f,
            top = sphereCenterY - targetHeight * 0.5f,
            right = sphereCenterX + targetWidth * 0.5f,
            bottom = sphereCenterY + targetHeight * 0.5f,
        )
    }

    fun build(
        sourceGroups: List<TransitionSourceGroup>,
        glyphMask: OrbGlyphTextMaskFactory.GlyphMask,
        sphereCenterX: Float,
        sphereCenterY: Float,
        sphereRadiusPx: Float,
        canvasSize: Float,
        seed: Long,
        particleBudget: Int = TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET,
        visualResources: OrbGlyphVisualExecutionResources? = null,
    ): TransitionParticleBufferData {
        val rect = computeTargetRect(
            sphereCenterX, sphereCenterY, sphereRadiusPx, canvasSize, glyphMask.aspectRatio,
        )
        return TransitionSourceRegistry.buildParticleBuffer(
            groups = sourceGroups,
            strokeSamples = glyphMask.glyphSkeletonSamples,
            fillSamples = glyphMask.glyphFillSamples,
            seed = seed,
            canvasSize = canvasSize,
            budget = particleBudget,
            targetRect = rect,
            visualResources = visualResources,
            glyphStrokeProgressMap = glyphMask.glyphStrokeProgress,
            glyphMaskWidth = glyphMask.width,
            glyphMaskHeight = glyphMask.height,
        )
    }
}
