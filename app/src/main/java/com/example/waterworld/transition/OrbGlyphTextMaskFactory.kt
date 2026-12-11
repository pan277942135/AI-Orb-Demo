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
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
        /** 8-bit nearest authored stroke-front value per glyph pixel; null for non-Crucian species. */
        val glyphStrokeProgress: ByteArray?,
        val glyphSkeletonSamples: FloatArray,
        val glyphFillSamples: FloatArray,
        val glyphBounds: Rect,
        val aspectRatio: Float,
        val glyphStrokeWidth: Float,
        val glyphFontMapping: Map<String, String>,
        val glyphFontSha256: Map<String, String>,
        val glyphCodepoints: Map<String, String>,
        val glyphCoverageStatus: String,
    ) {
        /** Backward-compatible target name; particles use the actual glyph fill samples. */
        val targetSamples: FloatArray get() = glyphFillSamples
        val sampleCount: Int get() = glyphFillSamples.size / 2

        /** Stable content identity for the exact mask and derived geometry staged for one attempt. */
        fun identitySha256(): String {
            check(!bitmap.isRecycled) { "GLYPH_MASK_IDENTITY_BITMAP_RECYCLED" }
            require(width > 0 && height > 0 && bitmap.width == width && bitmap.height == height) {
                "GLYPH_MASK_IDENTITY_DIMENSIONS_INVALID"
            }
            require(glyphAlphaMask.size == width * height && glyphSdf.size == width * height) {
                "GLYPH_MASK_IDENTITY_PIXEL_ARRAY_INVALID"
            }
            val digest = MessageDigest.getInstance("SHA-256")

            fun updateInt(value: Int) {
                digest.update(ByteBuffer.allocate(4).putInt(value).array())
            }

            fun updateBytes(value: ByteArray) {
                updateInt(value.size)
                digest.update(value)
            }

            fun updateText(value: String) = updateBytes(value.toByteArray(Charsets.UTF_8))
            fun updateFloat(value: Float) = updateInt(value.toRawBits())

            fun updateFloats(values: FloatArray) {
                val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                values.forEach { buffer.putFloat(it) }
                updateBytes(buffer.array())
            }

            fun updateStringMap(values: Map<String, String>) {
                updateInt(values.size)
                values.toSortedMap().forEach { (key, value) ->
                    updateText(key)
                    updateText(value)
                }
            }

            updateText("orb-glyph-mask-identity/1")
            updateInt(width)
            updateInt(height)
            updateInt(bitmap.rowBytes)
            updateText(bitmap.config?.name ?: "UNKNOWN")
            updateInt(glyphBounds.left)
            updateInt(glyphBounds.top)
            updateInt(glyphBounds.right)
            updateInt(glyphBounds.bottom)
            updateFloat(aspectRatio)
            updateFloat(glyphStrokeWidth)
            updateText(glyphCoverageStatus)

            val bitmapPixels = ByteBuffer.allocate(bitmap.rowBytes * bitmap.height)
            bitmap.copyPixelsToBuffer(bitmapPixels)
            updateBytes(bitmapPixels.array())
            updateBytes(glyphAlphaMask)
            updateBytes(glyphSdf)
            updateInt(if (glyphStrokeProgress == null) 0 else 1)
            glyphStrokeProgress?.let(::updateBytes)
            updateFloats(glyphSkeletonSamples)
            updateFloats(glyphFillSamples)
            updateStringMap(glyphFontMapping)
            updateStringMap(glyphFontSha256)
            updateStringMap(glyphCodepoints)

            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        fun recycle() {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    fun createMask(
        text: String,
        assets: AssetManager,
        authoredStrokes: List<VisualGlyphStroke>? = null,
    ): GlyphMask {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            throw glyphError("blank species name")
        }
        val fontForCharacter = loadGlyphFontMapping(assets)
        val fontCache = HashMap<String, Typeface>()
        val fontBytes = HashMap<String, ByteArray>()
        val expectedFontHashes = loadExpectedFontHashes(assets)
        fun typefaceFor(character: String): Typeface {
            val fontName = fontForCharacter[character]
                ?: throw glyphError("No frozen glyph font mapping for '$character'")
            return fontCache.getOrPut(fontName) {
                Typeface.createFromAsset(assets, "fonts/$fontName")
            }
        }
        fun bytesFor(fontName: String): ByteArray = fontBytes.getOrPut(fontName) {
            assets.open("fonts/$fontName").use { it.readBytes() }.also { bytes ->
                val actual = sha256(bytes)
                val expected = expectedFontHashes[fontName]
                    ?: throw glyphError("FONT_SHA_MISSING:$fontName")
                if (actual != expected) throw glyphError("FONT_SHA_MISMATCH:$fontName:$actual!=$expected")
            }
        }

        val canvasBitmap = Bitmap.createBitmap(CANVAS_WIDTH, CANVAS_HEIGHT, Bitmap.Config.ARGB_8888)
        var croppedBitmap: Bitmap? = null
        try {
            canvasBitmap.eraseColor(Color.TRANSPARENT)
            val glyphPaints = cleanText.map { character ->
                val charText = character.toString()
                val fontName = fontForCharacter[charText]
                    ?: throw glyphError("No frozen glyph font mapping for '$charText'")
                val codepoint = character.code
                if (!fontContainsCodepoint(bytesFor(fontName), codepoint)) {
                    throw glyphError("GLYPH_NOT_IN_FROZEN_FONT:$charText:U+${codepoint.toString(16).uppercase()}:$fontName")
                }
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    isAntiAlias = true
                    style = Paint.Style.FILL
                    typeface = typefaceFor(charText)
                    textSize = MAX_TEXT_SIZE_PX
                    if (!hasGlyph(charText)) {
                        throw glyphError("ANDROID_GLYPH_COVERAGE_FAILED:$charText:U+${codepoint.toString(16).uppercase()}:$fontName")
                    }
                }
            }
            if (glyphPaints.indices.any { glyphPaints[it].measureText(cleanText[it].toString()) <= 0f }) {
                throw glyphError("FONT_MEASURED_EMPTY_GLYPH:$cleanText")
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
            val skeletonSamples = sampleSkeleton(alpha, outWidth, outHeight)
            val strokeProgress = authoredStrokes?.let {
                buildAuthoredStrokeProgress(alpha, outWidth, outHeight, it)
            }
            if (fillSamples.isEmpty() || skeletonSamples.isEmpty()) {
                throw glyphError("SDF or contour sampling was empty for '$cleanText'")
            }
            val avgRadius = skeletonSamples.indices.step(2).map { index ->
                val xPx = (skeletonSamples[index] * outWidth).toInt().coerceIn(0, outWidth - 1)
                val yPx = (skeletonSamples[index + 1] * outHeight).toInt().coerceIn(0, outHeight - 1)
                sdfData.distances[yPx * outWidth + xPx].coerceAtLeast(0f)
            }.average().toFloat()
            val mapping = cleanText.associate { char -> char.toString() to fontForCharacter.getValue(char.toString()) }
            val fontHashes = mapping.values.distinct().associateWith { fontName -> sha256(bytesFor(fontName)) }
            val codepoints = cleanText.associate { char -> char.toString() to "U+${char.code.toString(16).uppercase()}" }
            val coverageStatus = validateGlyphOutput(
                cleanText = cleanText,
                alpha = alpha,
                sdf = sdfData.encoded,
                skeleton = skeletonSamples,
                fill = fillSamples,
                bounds = Rect(cropLeft, cropTop, cropRight + 1, cropBottom + 1),
                width = outWidth,
                height = outHeight,
                mapping = mapping,
                fontHashes = fontHashes,
                expectedHashes = expectedFontHashes,
            )
            val result = GlyphMask(
                bitmap = croppedBitmap,
                width = outWidth,
                height = outHeight,
                glyphAlphaMask = alpha,
                glyphSdf = sdfData.encoded,
                glyphStrokeProgress = strokeProgress,
                glyphSkeletonSamples = skeletonSamples,
                glyphFillSamples = fillSamples,
                glyphBounds = Rect(cropLeft, cropTop, cropRight + 1, cropBottom + 1),
                aspectRatio = outHeight.toFloat() / outWidth,
                glyphStrokeWidth = (avgRadius * 2f).coerceAtLeast(1f),
                glyphFontMapping = mapping,
                glyphFontSha256 = fontHashes,
                glyphCodepoints = codepoints,
                glyphCoverageStatus = coverageStatus,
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

    /** Maps the 43 authored chains onto the actual frozen-font glyph and assigns every ink pixel to its nearest chain. */
    internal fun buildAuthoredStrokeProgress(
        alpha: ByteArray,
        width: Int,
        height: Int,
        strokes: List<VisualGlyphStroke>,
    ): ByteArray {
        require(width > 0 && height > 0 && alpha.size == width * height) { "GLYPH_STROKE_MASK_DIMENSIONS_INVALID" }
        require(strokes.size == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT) {
            "GLYPH_STROKE_RESOURCE_COUNT:${strokes.size}"
        }
        require(strokes.map { it.formationOrder }.toSet() == (1..strokes.size).toSet()) {
            "GLYPH_STROKE_FORMATION_ORDER_INVALID"
        }
        data class Segment(
            val x1: Float, val y1: Float, val dx: Float, val dy: Float,
            val invLength2: Float, val normalizedWidth: Float,
            val progressStart: Float, val progressSpan: Float,
        )

        var sceneMinX = Float.POSITIVE_INFINITY
        var sceneMinY = Float.POSITIVE_INFINITY
        var sceneMaxX = Float.NEGATIVE_INFINITY
        var sceneMaxY = Float.NEGATIVE_INFINITY
        var inkMinX = width
        var inkMinY = height
        var inkMaxX = -1
        var inkMaxY = -1
        for (i in alpha.indices) {
            if ((alpha[i].toInt() and 0xff) < 16) continue
            val x = i % width
            val y = i / width
            inkMinX = minOf(inkMinX, x); inkMaxX = maxOf(inkMaxX, x)
            inkMinY = minOf(inkMinY, y); inkMaxY = maxOf(inkMaxY, y)
        }
        require(inkMaxX >= inkMinX && inkMaxY >= inkMinY) { "GLYPH_STROKE_MASK_HAS_NO_INK" }
        strokes.forEach { stroke ->
            require(stroke.centerlineScenePx.size >= 4 && stroke.centerlineScenePx.size % 2 == 0) {
                "GLYPH_STROKE_CENTERLINE_INVALID:${stroke.id}"
            }
            require(stroke.widthProfilePx.size == stroke.centerlineScenePx.size / 2) {
                "GLYPH_STROKE_WIDTH_PROFILE_INVALID:${stroke.id}"
            }
            for (index in stroke.centerlineScenePx.indices step 2) {
                val x = stroke.centerlineScenePx[index]
                val y = stroke.centerlineScenePx[index + 1]
                require(x.isFinite() && y.isFinite()) { "GLYPH_STROKE_POINT_NONFINITE:${stroke.id}" }
                sceneMinX = minOf(sceneMinX, x); sceneMaxX = maxOf(sceneMaxX, x)
                sceneMinY = minOf(sceneMinY, y); sceneMaxY = maxOf(sceneMaxY, y)
            }
        }
        require(sceneMaxX > sceneMinX && sceneMaxY > sceneMinY) { "GLYPH_STROKE_DESIGN_BOUNDS_INVALID" }
        val scaleX = (inkMaxX - inkMinX).toFloat() / (sceneMaxX - sceneMinX)
        val scaleY = (inkMaxY - inkMinY).toFloat() / (sceneMaxY - sceneMinY)
        val segments = ArrayList<Segment>()
        strokes.forEach { stroke ->
            val pointCount = stroke.centerlineScenePx.size / 2
            val points = Array(pointCount) { point ->
                val x = stroke.centerlineScenePx[point * 2]
                val y = stroke.centerlineScenePx[point * 2 + 1]
                floatArrayOf(inkMinX + (x - sceneMinX) * scaleX, inkMinY + (y - sceneMinY) * scaleY)
            }
            for (index in 0 until pointCount - 1) {
                val dx = points[index + 1][0] - points[index][0]
                val dy = points[index + 1][1] - points[index][1]
                val length2 = dx * dx + dy * dy
                if (length2 <= 1e-5f) continue
                val widthScene = (stroke.widthProfilePx[index] + stroke.widthProfilePx[index + 1]) * 0.5f
                val widthPx = (widthScene * (scaleX + scaleY) * 0.5f).coerceAtLeast(1f)
                val localProgress = index.toFloat() / (pointCount - 1)
                val nextProgress = (index + 1f) / (pointCount - 1)
                segments += Segment(
                    x1 = points[index][0], y1 = points[index][1], dx = dx, dy = dy,
                    invLength2 = 1f / length2, normalizedWidth = widthPx.coerceAtLeast(1f),
                    progressStart = (stroke.formationOrder - 1 + localProgress) / strokes.size,
                    progressSpan = (nextProgress - localProgress) / strokes.size,
                )
            }
        }
        require(segments.isNotEmpty()) { "GLYPH_STROKE_SEGMENTS_EMPTY" }
        val result = ByteArray(alpha.size) { 0xff.toByte() }
        for (y in inkMinY..inkMaxY) for (x in inkMinX..inkMaxX) {
            val pixelIndex = y * width + x
            if ((alpha[pixelIndex].toInt() and 0xff) < 16) continue
            var bestScore = Float.POSITIVE_INFINITY
            var bestProgress = 1f
            for (segment in segments) {
                val vx = x + 0.5f - segment.x1
                val vy = y + 0.5f - segment.y1
                val t = ((vx * segment.dx + vy * segment.dy) * segment.invLength2).coerceIn(0f, 1f)
                val ox = vx - segment.dx * t
                val oy = vy - segment.dy * t
                val distance2 = ox * ox + oy * oy
                val score = distance2 / (segment.normalizedWidth * segment.normalizedWidth)
                if (score < bestScore) {
                    bestScore = score
                    bestProgress = segment.progressStart + segment.progressSpan * t
                }
            }
            result[pixelIndex] = (bestProgress.coerceIn(0f, 1f) * 254f).roundToInt().toByte()
        }
        return result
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

    fun loadExpectedFontHashes(assets: AssetManager): Map<String, String> {
        val json = assets.open("transition_contracts/orb_glyph_runtime_contract_v2.json").bufferedReader().use { it.readText() }
        val hashes = JSONObject(json).getJSONObject("glyph").getJSONObject("fontAssetSha256")
        return buildMap {
            hashes.keys().forEach { key -> put(key, hashes.getString(key)) }
        }
    }

    /** Zhang-Suen two-subiteration thinning preserves 8-connected strokes, endpoints and junction topology. */
    internal fun topologySkeletonForTest(alpha: ByteArray, width: Int, height: Int, threshold: Int = ALPHA_SAMPLE_THRESHOLD): BooleanArray =
        thinBinaryMask(alpha, width, height, threshold)

    private fun thinBinaryMask(alpha: ByteArray, width: Int, height: Int, threshold: Int): BooleanArray {
        require(width >= 3 && height >= 3 && alpha.size == width * height)
        val foreground = BooleanArray(alpha.size) { (alpha[it].toInt() and 0xff) >= threshold }
        val remove = IntArray(alpha.size)
        var changed: Boolean
        var iterations = 0
        do {
            changed = false
            for (subIteration in 0..1) {
                var removeCount = 0
                for (y in 1 until height - 1) for (x in 1 until width - 1) {
                    val index = y * width + x
                    if (!foreground[index]) continue
                    val p2 = foreground[index - width]
                    val p3 = foreground[index - width + 1]
                    val p4 = foreground[index + 1]
                    val p5 = foreground[index + width + 1]
                    val p6 = foreground[index + width]
                    val p7 = foreground[index + width - 1]
                    val p8 = foreground[index - 1]
                    val p9 = foreground[index - width - 1]
                    val neighborCount =
                        (if (p2) 1 else 0) + (if (p3) 1 else 0) + (if (p4) 1 else 0) + (if (p5) 1 else 0) +
                            (if (p6) 1 else 0) + (if (p7) 1 else 0) + (if (p8) 1 else 0) + (if (p9) 1 else 0)
                    if (neighborCount !in 2..6) continue
                    val transitions = (if (!p2 && p3) 1 else 0) + (if (!p3 && p4) 1 else 0) +
                        (if (!p4 && p5) 1 else 0) + (if (!p5 && p6) 1 else 0) +
                        (if (!p6 && p7) 1 else 0) + (if (!p7 && p8) 1 else 0) +
                        (if (!p8 && p9) 1 else 0) + (if (!p9 && p2) 1 else 0)
                    if (transitions != 1) continue
                    val condition = if (subIteration == 0) {
                        !(p2 && p4 && p6) && !(p4 && p6 && p8)
                    } else {
                        !(p2 && p4 && p8) && !(p2 && p6 && p8)
                    }
                    if (condition) remove[removeCount++] = index
                }
                if (removeCount > 0) {
                    changed = true
                    for (i in 0 until removeCount) foreground[remove[i]] = false
                }
            }
            iterations++
        } while (changed && iterations <= maxOf(width, height))
        check(iterations <= maxOf(width, height) + 1) { "SKELETON_THINNING_DID_NOT_CONVERGE" }
        return foreground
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

    private fun sampleSkeleton(alpha: ByteArray, width: Int, height: Int): FloatArray {
        val skeleton = thinBinaryMask(alpha, width, height, ALPHA_SAMPLE_THRESHOLD)
        val candidates = skeleton.indices.filter { skeleton[it] }
        check(candidates.isNotEmpty()) { "Topology-preserving skeleton is empty" }
        val limit = 6000
        val selected = if (candidates.size <= limit) candidates else {
            List(limit) { index -> candidates[index * (candidates.size - 1) / (limit - 1)] }
        }
        val result = FloatArray(selected.size * 2)
        selected.forEachIndexed { i, pixelIndex ->
            val x = pixelIndex % width
            val y = pixelIndex / width
            result[i * 2] = (x + 0.5f) / width
            result[i * 2 + 1] = (y + 0.5f) / height
        }
        return result
    }

    private fun validateGlyphOutput(
        cleanText: String,
        alpha: ByteArray,
        sdf: ByteArray,
        skeleton: FloatArray,
        fill: FloatArray,
        bounds: Rect,
        width: Int,
        height: Int,
        mapping: Map<String, String>,
        fontHashes: Map<String, String>,
        expectedHashes: Map<String, String>,
    ): String {
        check(width > 0 && height > 0 && bounds.width() > 0 && bounds.height() > 0) { "GLYPH_BOUNDS_INVALID:$cleanText" }
        check(alpha.size == width * height && alpha.any { (it.toInt() and 0xff) >= ALPHA_SAMPLE_THRESHOLD }) {
            "GLYPH_ALPHA_MASK_EMPTY:$cleanText"
        }
        check(sdf.size == alpha.size && sdf.any { it.toInt() != 0 }) { "GLYPH_SDF_INVALID:$cleanText" }
        check(skeleton.isNotEmpty() && skeleton.size % 2 == 0 && fill.isNotEmpty() && fill.size % 2 == 0) {
            "GLYPH_SAMPLE_SET_EMPTY:$cleanText"
        }
        check(mapping.keys == cleanText.map(Char::toString).toSet()) { "GLYPH_FONT_MAPPING_INCOMPLETE:$cleanText" }
        check(fontHashes.all { (font, hash) -> expectedHashes[font] == hash }) { "GLYPH_FONT_SHA_MISMATCH:$cleanText" }
        fun checkSamples(samples: FloatArray, mustBeInk: Boolean, label: String) {
            for (i in samples.indices step 2) {
                val u = samples[i]
                val v = samples[i + 1]
                check(u.isFinite() && v.isFinite() && u in 0f..1f && v in 0f..1f) { "GLYPH_SAMPLE_BOUNDS:$label:$i" }
                if (mustBeInk) {
                    val x = (u * width).toInt().coerceIn(0, width - 1)
                    val y = (v * height).toInt().coerceIn(0, height - 1)
                    check((alpha[y * width + x].toInt() and 0xff) >= ALPHA_SAMPLE_THRESHOLD) {
                        "GLYPH_SKELETON_OFF_STROKE:$label:$i"
                    }
                }
            }
        }
        checkSamples(skeleton, mustBeInk = true, label = cleanText)
        checkSamples(fill, mustBeInk = true, label = cleanText)
        return if (mapping.size == cleanText.toSet().size && fontHashes.isNotEmpty()) "FULL" else "PARTIAL"
    }

    private fun fontContainsCodepoint(bytes: ByteArray, codepoint: Int): Boolean {
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        if (bytes.size < 12) return false
        val tableCount = data.getShort(4).toInt() and 0xffff
        var cmapOffset = -1
        for (i in 0 until tableCount) {
            val record = 12 + i * 16
            if (record + 16 > bytes.size) return false
            val tag = String(bytes, record, 4, Charsets.US_ASCII)
            if (tag == "cmap") {
                cmapOffset = data.getInt(record + 8)
                break
            }
        }
        if (cmapOffset < 0 || cmapOffset + 4 > bytes.size) return false
        val subtableCount = data.getShort(cmapOffset + 2).toInt() and 0xffff
        val subtables = ArrayList<Int>()
        for (i in 0 until subtableCount) {
            val record = cmapOffset + 4 + i * 8
            if (record + 8 > bytes.size) return false
            val relative = data.getInt(record + 4)
            val offset = cmapOffset + relative
            if (offset + 2 <= bytes.size) subtables += offset
        }
        for (offset in subtables) {
            when (data.getShort(offset).toInt() and 0xffff) {
                12 -> if (fontContainsFormat12(data, offset, codepoint)) return true
                4 -> if (codepoint <= 0xffff && fontContainsFormat4(data, offset, codepoint)) return true
            }
        }
        return false
    }

    private fun fontContainsFormat12(data: ByteBuffer, offset: Int, codepoint: Int): Boolean {
        if (offset + 16 > data.limit()) return false
        val length = data.getInt(offset + 4).toLong() and 0xffffffffL
        val groupCount = data.getInt(offset + 12).toLong() and 0xffffffffL
        if (offset.toLong() + length > data.limit() || groupCount > 1_000_000) return false
        var low = 0L
        var high = groupCount - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val row = offset + 16 + mid.toInt() * 12
            val start = data.getInt(row).toLong() and 0xffffffffL
            val end = data.getInt(row + 4).toLong() and 0xffffffffL
            when {
                codepoint.toLong() < start -> high = mid - 1
                codepoint.toLong() > end -> low = mid + 1
                else -> return data.getInt(row + 8) != 0
            }
        }
        return false
    }

    private fun fontContainsFormat4(data: ByteBuffer, offset: Int, codepoint: Int): Boolean {
        if (offset + 14 > data.limit()) return false
        val length = data.getShort(offset + 2).toInt() and 0xffff
        val segCount = (data.getShort(offset + 6).toInt() and 0xffff) / 2
        if (segCount <= 0 || offset + length > data.limit()) return false
        val endStart = offset + 14
        val startStart = endStart + segCount * 2 + 2
        val deltaStart = startStart + segCount * 2
        val rangeStart = deltaStart + segCount * 2
        for (segment in 0 until segCount) {
            val endCode = data.getShort(endStart + segment * 2).toInt() and 0xffff
            if (codepoint > endCode) continue
            val startCode = data.getShort(startStart + segment * 2).toInt() and 0xffff
            if (codepoint < startCode) return false
            val delta = data.getShort(deltaStart + segment * 2).toInt()
            val rangeOffsetAddress = rangeStart + segment * 2
            val rangeOffset = data.getShort(rangeOffsetAddress).toInt() and 0xffff
            val glyph = if (rangeOffset == 0) {
                (codepoint + delta) and 0xffff
            } else {
                val glyphAddress = rangeOffsetAddress + rangeOffset + (codepoint - startCode) * 2
                if (glyphAddress + 2 > offset + length) return false
                val raw = data.getShort(glyphAddress).toInt() and 0xffff
                if (raw == 0) 0 else (raw + delta) and 0xffff
            }
            return glyph != 0
        }
        return false
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun glyphError(message: String) = OrbGlyphTransitionException(
        OrbGlyphTransitionController.TransitionErrorCode.GLYPH_MASK_EMPTY,
        "GLYPH_MASK_EMPTY: $message",
    )
}
