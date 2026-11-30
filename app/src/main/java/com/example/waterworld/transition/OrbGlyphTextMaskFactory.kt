package com.example.waterworld.transition

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface

/**
 * Generates an anti-aliased white-on-transparent glyph mask bitmap and normalized `[u, v]`
 * stroke sample coordinates for Chinese fish species names.
 */
internal object OrbGlyphTextMaskFactory {

    const val CANVAS_WIDTH = 1024
    const val CANVAS_HEIGHT = 256
    const val MAX_TEXT_SIZE_PX = 180f
    const val MAX_TEXT_WIDTH_PX = 900f
    const val BBOX_PADDING_PX = 12
    const val ALPHA_SAMPLE_THRESHOLD = 128

    data class GlyphMask(
        val bitmap: Bitmap,
        val width: Int,
        val height: Int,
        val targetSamples: FloatArray,
        val aspectRatio: Float,
    ) {
        val sampleCount: Int get() = targetSamples.size / 2

        fun recycle() {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    fun createMask(text: String): GlyphMask {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY,
                "GLYPH_MASK_EMPTY: blank species name",
            )
        }

        val canvasBitmap = Bitmap.createBitmap(CANVAS_WIDTH, CANVAS_HEIGHT, Bitmap.Config.ARGB_8888)
        var croppedBitmap: Bitmap? = null
        try {
            canvasBitmap.eraseColor(Color.TRANSPARENT)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                isAntiAlias = true
                style = Paint.Style.FILL
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                textSize = MAX_TEXT_SIZE_PX
            }

            val initialWidth = paint.measureText(cleanText)
            if (initialWidth > MAX_TEXT_WIDTH_PX && initialWidth > 0f) {
                paint.textSize = MAX_TEXT_SIZE_PX * (MAX_TEXT_WIDTH_PX / initialWidth)
            }

            val measuredWidth = paint.measureText(cleanText)
            val fm = paint.fontMetrics
            val x = (CANVAS_WIDTH - measuredWidth) * 0.5f
            val y = CANVAS_HEIGHT * 0.5f - (fm.ascent + fm.descent) * 0.5f

            val canvas = Canvas(canvasBitmap)
            canvas.drawText(cleanText, x, y, paint)

            val fullPixels = IntArray(CANVAS_WIDTH * CANVAS_HEIGHT)
            canvasBitmap.getPixels(fullPixels, 0, CANVAS_WIDTH, 0, 0, CANVAS_WIDTH, CANVAS_HEIGHT)

            var minX = CANVAS_WIDTH
            var minY = CANVAS_HEIGHT
            var maxX = -1
            var maxY = -1
            var solidCount = 0

            for (py in 0 until CANVAS_HEIGHT) {
                val rowOffset = py * CANVAS_WIDTH
                for (px in 0 until CANVAS_WIDTH) {
                    val alpha = (fullPixels[rowOffset + px] ushr 24) and 0xFF
                    if (alpha > 0) {
                        if (px < minX) minX = px
                        if (px > maxX) maxX = px
                        if (py < minY) minY = py
                        if (py > maxY) maxY = py
                        if (alpha > ALPHA_SAMPLE_THRESHOLD) {
                            solidCount++
                        }
                    }
                }
            }

            if (maxX < minX || maxY < minY || solidCount == 0) {
                throw OrbGlyphTransitionException(
                    OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY,
                    "GLYPH_MASK_EMPTY: rendered mask produced 0 opaque pixels for '$cleanText'",
                )
            }

            val cropLeft = (minX - BBOX_PADDING_PX).coerceAtLeast(0)
            val cropTop = (minY - BBOX_PADDING_PX).coerceAtLeast(0)
            val cropRight = (maxX + BBOX_PADDING_PX).coerceAtMost(CANVAS_WIDTH - 1)
            val cropBottom = (maxY + BBOX_PADDING_PX).coerceAtMost(CANVAS_HEIGHT - 1)
            val boxWidth = (cropRight - cropLeft + 1).coerceAtLeast(1)
            val boxHeight = (cropBottom - cropTop + 1).coerceAtLeast(1)

            croppedBitmap = Bitmap.createBitmap(canvasBitmap, cropLeft, cropTop, boxWidth, boxHeight)
            val croppedPixels = IntArray(boxWidth * boxHeight)
            croppedBitmap.getPixels(croppedPixels, 0, boxWidth, 0, 0, boxWidth, boxHeight)

            val targetSamples = FloatArray(solidCount * 2)
            var outIdx = 0
            for (py in 0 until boxHeight) {
                val rowOffset = py * boxWidth
                val v = (py + 0.5f) / boxHeight.toFloat()
                for (px in 0 until boxWidth) {
                    val alpha = (croppedPixels[rowOffset + px] ushr 24) and 0xFF
                    if (alpha > ALPHA_SAMPLE_THRESHOLD) {
                        targetSamples[outIdx++] = (px + 0.5f) / boxWidth.toFloat()
                        targetSamples[outIdx++] = v
                    }
                }
            }
            if (outIdx == 0) {
                throw OrbGlyphTransitionException(
                    OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY,
                    "GLYPH_MASK_EMPTY: no target samples after crop for '$cleanText'",
                )
            }
            val finalSamples = if (outIdx == targetSamples.size) targetSamples else targetSamples.copyOf(outIdx)
            val result = GlyphMask(
                bitmap = croppedBitmap,
                width = boxWidth,
                height = boxHeight,
                targetSamples = finalSamples,
                aspectRatio = boxHeight.toFloat() / boxWidth.toFloat(),
            )
            croppedBitmap = null
            return result
        } catch (err: OrbGlyphTransitionException) {
            croppedBitmap?.recycle()
            throw err
        } catch (err: Throwable) {
            croppedBitmap?.recycle()
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY,
                "GLYPH_MASK_EMPTY: ${err.message ?: err.javaClass.simpleName}",
                err,
            )
        } finally {
            canvasBitmap.recycle()
        }
    }
}
