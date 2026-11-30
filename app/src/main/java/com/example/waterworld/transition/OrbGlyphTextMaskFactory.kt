package com.example.waterworld.transition

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Builds the frozen custom-font alpha mask, signed distance field and real glyph sample sets. */
internal object OrbGlyphTextMaskFactory {
    const val CANVAS_WIDTH = 1024
    const val CANVAS_HEIGHT = 256
    const val MAX_TEXT_SIZE_PX = 180f
    const val MAX_TEXT_WIDTH_PX = 900f
    const val BBOX_PADDING_PX = 12
    const val ALPHA_SAMPLE_THRESHOLD = 128
    const val SDF_SPREAD_PX = 16f

    data class GlyphMask(
        val bitmap: Bitmap,
        val width: Int,
        val height: Int,
        val glyphAlphaMask: ByteArray,
        val glyphSdf: ByteArray,
        val glyphSkeletonSamples: FloatArray,
        val glyphFillSamples: FloatArray,
        val glyphBounds: Rect,
        val aspectRatio: Float,
        val glyphStrokeWidth: Float,
        val glyphFontMapping: Map<String, String>,
        val glyphFontSha256: Map<String, String>,
        val glyphCoverageStatus: String,
    ) {
        /** Backward-compatible target name; particles use the actual glyph fill samples. */
        val targetSamples: FloatArray get() = glyphFillSamples
        val sampleCount: Int get() = glyphFillSamples.size / 2

        fun recycle() {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    fun createMask(text: String, assets: AssetManager): GlyphMask {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            throw glyphError("blank species name")
        }
        val fontForCharacter = loadGlyphFontMapping(assets)
        val fontCache = HashMap<String, Typeface>()
        fun typefaceFor(character: String): Typeface {
            val fontName = fontForCharacter[character]
                ?: throw glyphError("No frozen glyph font mapping for '$character'")
            return fontCache.getOrPut(fontName) {
                Typeface.createFromAsset(assets, "fonts/$fontName")
            }
        }

        val canvasBitmap = Bitmap.createBitmap(CANVAS_WIDTH, CANVAS_HEIGHT, Bitmap.Config.ARGB_8888)
        var croppedBitmap: Bitmap? = null
        try {
            canvasBitmap.eraseColor(Color.TRANSPARENT)
            val glyphPaints = cleanText.map { character ->
                val charText = character.toString()
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    isAntiAlias = true
                    style = Paint.Style.FILL
                    typeface = typefaceFor(charText)
                    textSize = MAX_TEXT_SIZE_PX
                }
            }
            val textWidth = glyphPaints.indices.sumOf { index ->
                glyphPaints[index].measureText(cleanText[index].toString()).toDouble()
            }.toFloat()
            if (textWidth <= 0f) throw glyphError("custom fonts measured '$cleanText' as zero width")
            val scale = (MAX_TEXT_WIDTH_PX / textWidth).coerceAtMost(1f)
            glyphPaints.forEach { it.textSize *= scale }
            val scaledWidth = textWidth * scale
            val firstMetrics = glyphPaints.first().fontMetrics
            val lastMetrics = glyphPaints.last().fontMetrics
            val ascent = minOf(firstMetrics.ascent, lastMetrics.ascent)
            val descent = maxOf(firstMetrics.descent, lastMetrics.descent)
            val baseline = CANVAS_HEIGHT * 0.5f - (ascent + descent) * 0.5f
            var x = (CANVAS_WIDTH - scaledWidth) * 0.5f
            val canvas = Canvas(canvasBitmap)
            cleanText.forEachIndexed { index, character ->
                val textChar = character.toString()
                val paint = glyphPaints[index]
                canvas.drawText(textChar, x, baseline, paint)
                x += paint.measureText(textChar)
            }

            val pixels = IntArray(CANVAS_WIDTH * CANVAS_HEIGHT)
            canvasBitmap.getPixels(pixels, 0, CANVAS_WIDTH, 0, 0, CANVAS_WIDTH, CANVAS_HEIGHT)
            var minX = CANVAS_WIDTH
            var minY = CANVAS_HEIGHT
            var maxX = -1
            var maxY = -1
            for (py in 0 until CANVAS_HEIGHT) {
                val row = py * CANVAS_WIDTH
                for (px in 0 until CANVAS_WIDTH) {
                    if ((pixels[row + px] ushr 24) != 0) {
                        minX = minOf(minX, px); minY = minOf(minY, py)
                        maxX = maxOf(maxX, px); maxY = maxOf(maxY, py)
                    }
                }
            }
            if (maxX < minX || maxY < minY) throw glyphError("custom fonts produced no pixels for '$cleanText'")
            val cropLeft = (minX - BBOX_PADDING_PX).coerceAtLeast(0)
            val cropTop = (minY - BBOX_PADDING_PX).coerceAtLeast(0)
            val cropRight = (maxX + BBOX_PADDING_PX).coerceAtMost(CANVAS_WIDTH - 1)
            val cropBottom = (maxY + BBOX_PADDING_PX).coerceAtMost(CANVAS_HEIGHT - 1)
            val outWidth = cropRight - cropLeft + 1
            val outHeight = cropBottom - cropTop + 1
            croppedBitmap = Bitmap.createBitmap(canvasBitmap, cropLeft, cropTop, outWidth, outHeight)
            val croppedPixels = IntArray(outWidth * outHeight)
            croppedBitmap.getPixels(croppedPixels, 0, outWidth, 0, 0, outWidth, outHeight)
            val alpha = ByteArray(outWidth * outHeight)
            for (index in croppedPixels.indices) alpha[index] = ((croppedPixels[index] ushr 24) and 0xff).toByte()
            val sdfData = buildSignedDistanceField(alpha, outWidth, outHeight)
            val fillSamples = sampleAlpha(alpha, outWidth, outHeight, ALPHA_SAMPLE_THRESHOLD)
            val skeletonSamples = sampleSkeleton(sdfData.distances, alpha, outWidth, outHeight)
            if (fillSamples.isEmpty() || skeletonSamples.isEmpty()) {
                throw glyphError("SDF or contour sampling was empty for '$cleanText'")
            }
            val avgRadius = skeletonSamples.indices.step(2).map { index ->
                val xPx = (skeletonSamples[index] * outWidth).toInt().coerceIn(0, outWidth - 1)
                val yPx = (skeletonSamples[index + 1] * outHeight).toInt().coerceIn(0, outHeight - 1)
                sdfData.distances[yPx * outWidth + xPx].coerceAtLeast(0f)
            }.average().toFloat()
            val mapping = cleanText.associate { char -> char.toString() to fontForCharacter.getValue(char.toString()) }
            val fontHashes = mapping.values.distinct().associateWith { fontName ->
                val bytes = assets.open("fonts/$fontName").use { it.readBytes() }
                MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            }
            val result = GlyphMask(
                bitmap = croppedBitmap,
                width = outWidth,
                height = outHeight,
                glyphAlphaMask = alpha,
                glyphSdf = sdfData.encoded,
                glyphSkeletonSamples = skeletonSamples,
                glyphFillSamples = fillSamples,
                glyphBounds = Rect(cropLeft, cropTop, cropRight + 1, cropBottom + 1),
                aspectRatio = outHeight.toFloat() / outWidth,
                glyphStrokeWidth = (avgRadius * 2f).coerceAtLeast(1f),
                glyphFontMapping = mapping,
                glyphFontSha256 = fontHashes,
                glyphCoverageStatus = "FULL",
            )
            croppedBitmap = null
            return result
        } catch (error: OrbGlyphTransitionException) {
            croppedBitmap?.recycle()
            throw error
        } catch (error: Throwable) {
            croppedBitmap?.recycle()
            throw OrbGlyphTransitionException(
                OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY,
                "GLYPH_MASK_EMPTY: ${error.message ?: error.javaClass.simpleName}",
                error,
            )
        } finally {
            canvasBitmap.recycle()
        }
    }

    fun loadGlyphFontMapping(assets: AssetManager): Map<String, String> {
        val json = assets.open("transition_contracts/glyph_coverage_matrix.json").bufferedReader().use { it.readText() }
        val species = JSONObject(json).getJSONArray("species")
        val result = LinkedHashMap<String, String>()
        for (i in 0 until species.length()) {
            val row = species.getJSONObject(i)
            val characters = row.getJSONArray("characters")
            for (j in 0 until characters.length()) {
                val item = characters.getJSONObject(j)
                val character = item.getString("character")
                val font = item.getString("selectedFont")
                val existing = result.putIfAbsent(character, font)
                require(existing == null || existing == font) { "Conflicting frozen font mapping for '$character'" }
            }
        }
        require(result["鮰"] == "NotoSansSC-variable.ttf") { "Frozen font coverage must route 鮰 to Noto Sans SC" }
        return result
    }

    private data class SignedDistanceField(val distances: FloatArray, val encoded: ByteArray)

    /** Two 8-neighbor chamfer transforms provide a stable signed distance field without external dependencies. */
    private fun buildSignedDistanceField(alpha: ByteArray, width: Int, height: Int): SignedDistanceField {
        val inside = FloatArray(alpha.size) { index -> if ((alpha[index].toInt() and 0xff) >= ALPHA_SAMPLE_THRESHOLD) 0f else SDF_SPREAD_PX * 4f }
        val outside = FloatArray(alpha.size) { index -> if ((alpha[index].toInt() and 0xff) < ALPHA_SAMPLE_THRESHOLD) 0f else SDF_SPREAD_PX * 4f }
        chamfer(inside, width, height)
        chamfer(outside, width, height)
        val signed = FloatArray(alpha.size)
        val encoded = ByteArray(alpha.size)
        for (i in alpha.indices) {
            val isInside = (alpha[i].toInt() and 0xff) >= ALPHA_SAMPLE_THRESHOLD
            val distance = if (isInside) outside[i] else -inside[i]
            signed[i] = distance
            encoded[i] = (128f + distance / SDF_SPREAD_PX * 127f).roundToInt().coerceIn(0, 255).toByte()
        }
        return SignedDistanceField(signed, encoded)
    }

    private fun chamfer(distance: FloatArray, width: Int, height: Int) {
        val diagonal = 1.41421356f
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                var d = distance[i]
                if (x > 0) d = minOf(d, distance[i - 1] + 1f)
                if (y > 0) d = minOf(d, distance[i - width] + 1f)
                if (x > 0 && y > 0) d = minOf(d, distance[i - width - 1] + diagonal)
                if (x + 1 < width && y > 0) d = minOf(d, distance[i - width + 1] + diagonal)
                distance[i] = d
            }
        }
        for (y in height - 1 downTo 0) {
            for (x in width - 1 downTo 0) {
                val i = y * width + x
                var d = distance[i]
                if (x + 1 < width) d = minOf(d, distance[i + 1] + 1f)
                if (y + 1 < height) d = minOf(d, distance[i + width] + 1f)
                if (x + 1 < width && y + 1 < height) d = minOf(d, distance[i + width + 1] + diagonal)
                if (x > 0 && y + 1 < height) d = minOf(d, distance[i + width - 1] + diagonal)
                distance[i] = d
            }
        }
    }

    private fun sampleAlpha(alpha: ByteArray, width: Int, height: Int, threshold: Int): FloatArray {
        val samples = ArrayList<Float>()
        val stride = maxOf(1, hypot(width.toDouble(), height.toDouble()).toInt() / 1200)
        for (y in 0 until height step stride) for (x in 0 until width step stride) {
            if ((alpha[y * width + x].toInt() and 0xff) >= threshold) {
                samples += (x + 0.5f) / width
                samples += (y + 0.5f) / height
            }
        }
        return samples.toFloatArray()
    }

    private fun sampleSkeleton(distances: FloatArray, alpha: ByteArray, width: Int, height: Int): FloatArray {
        val candidates = ArrayList<Pair<Int, Float>>()
        for (y in 1 until height - 1) for (x in 1 until width - 1) {
            val index = y * width + x
            if ((alpha[index].toInt() and 0xff) < ALPHA_SAMPLE_THRESHOLD) continue
            val d = distances[index]
            if (d <= 0f) continue
            val ridge = d >= distances[index - 1] && d >= distances[index + 1] &&
                d >= distances[index - width] && d >= distances[index + width]
            if (ridge) candidates += index to d
        }
        if (candidates.isEmpty()) {
            for (index in distances.indices) if (distances[index] > 0f) candidates += index to distances[index]
        }
        val limit = 6000
        val selected = if (candidates.size <= limit) candidates else {
            candidates.sortedByDescending { it.second }.take(limit).sortedBy { it.first }
        }
        val result = FloatArray(selected.size * 2)
        selected.forEachIndexed { i, pair ->
            val x = pair.first % width
            val y = pair.first / width
            result[i * 2] = (x + 0.5f) / width
            result[i * 2 + 1] = (y + 0.5f) / height
        }
        return result
    }

    private fun glyphError(message: String) = OrbGlyphTransitionException(
        OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY,
        "GLYPH_MASK_EMPTY: $message",
    )
}
