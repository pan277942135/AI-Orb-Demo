package com.example.waterworld.transition

import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Deterministic 4096-particle VBO payload (20-byte stride: sourceX, sourceY, targetU, targetV, seed)
 * plus target glyph bounding rectangle computation inside the canvas.
 */
internal object OrbGlyphParticleData {

    const val PARTICLE_COUNT = 4096
    const val FLOATS_PER_PARTICLE = 5
    const val STRIDE_BYTES = FLOATS_PER_PARTICLE * 4
    const val GOLDEN_ANGLE_RAD = 2.399963229728653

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

    data class ParticleBufferData(
        val vertexFloats: FloatArray,
        val particleCount: Int,
        val targetRect: TargetRect,
        val sphereCenterX: Float,
        val sphereCenterY: Float,
        val sphereRadiusPx: Float,
        val seed: Long,
    ) {
        init {
            require(particleCount == PARTICLE_COUNT) { "Expected $PARTICLE_COUNT particles, got $particleCount" }
            require(vertexFloats.size == PARTICLE_COUNT * FLOATS_PER_PARTICLE) {
                "Expected ${PARTICLE_COUNT * FLOATS_PER_PARTICLE} floats, got ${vertexFloats.size}"
            }
        }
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
        val halfW = targetWidth * 0.5f
        val halfH = targetHeight * 0.5f
        return TargetRect(
            left = sphereCenterX - halfW,
            top = sphereCenterY - halfH,
            right = sphereCenterX + halfW,
            bottom = sphereCenterY + halfH,
        )
    }

    fun build(
        targetSamples: FloatArray,
        glyphAspectRatio: Float,
        sphereCenterX: Float,
        sphereCenterY: Float,
        sphereRadiusPx: Float,
        canvasSize: Float,
        seed: Long,
    ): ParticleBufferData {
        val sampleCount = targetSamples.size / 2
        if (sampleCount <= 0) {
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY,
                "GLYPH_MASK_EMPTY: targetSamples cannot be empty",
            )
        }
        val targetRect = computeTargetRect(
            sphereCenterX = sphereCenterX,
            sphereCenterY = sphereCenterY,
            sphereRadiusPx = sphereRadiusPx,
            canvasSize = canvasSize,
            glyphAspectRatio = glyphAspectRatio,
        )

        val rng = Random(seed)
        // Build stratified sample indices over all valid glyph pixels, then shuffle deterministically by seed
        // so every seed covers the whole glyph evenly while producing distinct particle-to-target assignments.
        val assignedSampleIndices = IntArray(PARTICLE_COUNT) { i ->
            val stratumStart = (i.toLong() * sampleCount) / PARTICLE_COUNT
            val stratumEnd = (((i + 1).toLong() * sampleCount) / PARTICLE_COUNT).coerceAtLeast(stratumStart + 1)
            val span = (stratumEnd - stratumStart).toInt().coerceAtLeast(1)
            (stratumStart.toInt() + rng.nextInt(span)).coerceIn(0, sampleCount - 1)
        }
        for (i in PARTICLE_COUNT - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = assignedSampleIndices[i]
            assignedSampleIndices[i] = assignedSampleIndices[j]
            assignedSampleIndices[j] = tmp
        }

        val floats = FloatArray(PARTICLE_COUNT * FLOATS_PER_PARTICLE)
        val maxDiskRadius = sphereRadiusPx * 0.88f
        for (i in 0 until PARTICLE_COUNT) {
            // Vogel disk sampling inside the Orb sphere
            val r = sqrt((i + 0.5f) / PARTICLE_COUNT.toFloat()) * maxDiskRadius
            val theta = i.toDouble() * GOLDEN_ANGLE_RAD
            val srcX = sphereCenterX + r * cos(theta).toFloat()
            val srcY = sphereCenterY + r * sin(theta).toFloat()

            val sampleIdx = assignedSampleIndices[i]
            val targetU = targetSamples[sampleIdx * 2]
            val targetV = targetSamples[sampleIdx * 2 + 1]
            val particleSeed = rng.nextFloat()

            val base = i * FLOATS_PER_PARTICLE
            floats[base] = srcX
            floats[base + 1] = srcY
            floats[base + 2] = targetU
            floats[base + 3] = targetV
            floats[base + 4] = particleSeed
        }

        return ParticleBufferData(
            vertexFloats = floats,
            particleCount = PARTICLE_COUNT,
            targetRect = targetRect,
            sphereCenterX = sphereCenterX,
            sphereCenterY = sphereCenterY,
            sphereRadiusPx = sphereRadiusPx,
            seed = seed,
        )
    }
}
