package com.example.waterworld.transition

import java.security.MessageDigest
import kotlin.math.max

internal data class TransitionAtlasRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val gutter: Int,
) {
    val paddedX: Int get() = x - gutter
    val paddedY: Int get() = y - gutter
    val paddedWidth: Int get() = width + gutter * 2
    val paddedHeight: Int get() = height + gutter * 2
}

internal data class TransitionObjectMaskLayer(
    val sourceObjectId: String,
    val sourceCategory: TransitionSourceCategory,
    val sourceGroupId: String,
    val sourceSegmentId: String?,
    val maskId: String,
    val maskType: String,
    val sourceBounds: TransitionMaskBounds,
    val nonzeroPixelCount: Long,
    val coveragePixelCount: Long,
    val sampleCount: Int,
    val maskSha256: String,
    val decodedMaskSha256: String,
    val atlasPage: Int,
    val atlasRect: TransitionAtlasRect,
    val sourceTransform: List<Float>,
    val renderOrder: Int,
    val deterministicSeed: Long,
    val depthTest: Boolean,
    val depthWrite: Boolean,
    val blendMode: String,
    val roundTripDifferencePixelCount: Long,
)

internal data class TransitionObjectMaskAtlasPage(
    val index: Int,
    val width: Int,
    val height: Int,
    val pixelsR8: ByteArray,
) {
    init {
        require(width > 0 && height > 0 && pixelsR8.size == width * height)
    }
}

internal data class TransitionObjectMaskOverlapStats(
    val overlapPairCount: Int,
    val overlapPixelCount: Int,
    val maxOverlapLayersPerPixel: Int,
)

/** Cropped, lossless R8 storage for each independent object mask. Full-canvas masks are never retained. */
internal class TransitionObjectMaskAtlas private constructor(
    val canvasWidth: Int,
    val canvasHeight: Int,
    val maxTextureSize: Int,
    val gutter: Int,
    val pages: List<TransitionObjectMaskAtlasPage>,
    val layers: List<TransitionObjectMaskLayer>,
) {
    val layersByObjectId: Map<String, TransitionObjectMaskLayer> = layers.associateBy { it.sourceObjectId }
    val cpuBytes: Long get() = pages.sumOf { it.pixelsR8.size.toLong() }
    val gpuBytesEstimate: Long get() = cpuBytes
    val roundTripDifferencePixelCount: Long get() = layers.sumOf { it.roundTripDifferencePixelCount }

    /** Computes actual nonzero-mask intersections without constructing or retaining full mask copies. */
    fun overlapStats(): TransitionObjectMaskOverlapStats {
        val occupancy = ByteArray(canvasWidth * canvasHeight)
        val objectBits = LongArray(canvasWidth * canvasHeight)
        val overlappingPairs = BooleanArray(layers.size * layers.size)
        var overlapPixels = 0
        var maxLayers = 0
        layers.forEachIndexed { objectIndex, layer ->
            val page = pages[layer.atlasPage]
            val rect = layer.atlasRect
            val objectBit = 1L shl objectIndex
            for (y in 0 until rect.height) {
                val tileRow = (rect.y + y) * page.width + rect.x
                val canvasRow = (layer.sourceBounds.top + y) * canvasWidth + layer.sourceBounds.left
                for (x in 0 until rect.width) {
                    if ((page.pixelsR8[tileRow + x].toInt() and 0xff) == 0) continue
                    val position = canvasRow + x
                    val previous = objectBits[position]
                    val count = occupancy[position].toInt() and 0xff
                    if (count == 1) overlapPixels++
                    if (count > 0) {
                        var remaining = previous
                        while (remaining != 0L) {
                            val other = java.lang.Long.numberOfTrailingZeros(remaining)
                            overlappingPairs[other * layers.size + objectIndex] = true
                            remaining = remaining and (remaining - 1L)
                        }
                    }
                    occupancy[position] = (count + 1).toByte()
                    objectBits[position] = previous or objectBit
                    maxLayers = max(maxLayers, count + 1)
                }
            }
        }
        return TransitionObjectMaskOverlapStats(
            overlapPairCount = overlappingPairs.count { it },
            overlapPixelCount = overlapPixels,
            maxOverlapLayersPerPixel = maxLayers,
        )
    }

    init {
        require(layersByObjectId.size == layers.size) { "Duplicate source object mask layer" }
        require(layers.all { it.atlasPage in pages.indices })
        require(pages.all { it.width <= maxTextureSize && it.height <= maxTextureSize })
        require(layers.all { it.roundTripDifferencePixelCount == 0L && it.maskSha256 == it.decodedMaskSha256 })
    }

    /** Expands one atlas tile to the original canvas for byte-for-byte tests and diagnostics. */
    fun decodeMask(sourceObjectId: String): ByteArray {
        val layer = checkNotNull(layersByObjectId[sourceObjectId]) { "Unknown source object $sourceObjectId" }
        val page = pages[layer.atlasPage]
        val output = ByteArray(canvasWidth * canvasHeight)
        val rect = layer.atlasRect
        for (y in 0 until rect.height) {
            val src = (rect.y + y) * page.width + rect.x
            val dst = (layer.sourceBounds.top + y) * canvasWidth + layer.sourceBounds.left
            page.pixelsR8.copyInto(output, dst, src, src + rect.width)
        }
        return output
    }

    fun layerManifestJson(): org.json.JSONObject = org.json.JSONObject()
        .put("schemaVersion", 1)
        .put("canvasWidth", canvasWidth)
        .put("canvasHeight", canvasHeight)
        .put("expectedDissolveObjectCount", 46)
        .put("actualDissolveObjectCount", layers.size)
        .put("uniqueObjectIdCount", layersByObjectId.size)
        .put("missingObjectMaskCount", 46 - layers.size)
        .put("emptyObjectMaskCount", layers.count { it.nonzeroPixelCount == 0L })
        .put("lostCoveragePixelCount", roundTripDifferencePixelCount)
        .put("atlasRoundTripDifferencePixelCount", roundTripDifferencePixelCount)
        .put("objects", org.json.JSONArray().also { rows -> layers.forEach { layer ->
            rows.put(org.json.JSONObject()
                .put("sourceObjectId", layer.sourceObjectId)
                .put("sourceCategory", layer.sourceCategory.name)
                .put("sourceGroupId", layer.sourceGroupId)
                .put("sourceSegmentId", layer.sourceSegmentId ?: org.json.JSONObject.NULL)
                .put("maskId", layer.maskId)
                .put("maskType", layer.maskType)
                .put("sourceBounds", boundsJson(layer.sourceBounds))
                .put("nonzeroPixelCount", layer.nonzeroPixelCount)
                .put("coveragePixelCount", layer.coveragePixelCount)
                .put("sampleCount", layer.sampleCount)
                .put("maskSha256", layer.maskSha256)
                .put("decodedMaskSha256", layer.decodedMaskSha256)
                .put("atlasPage", layer.atlasPage)
                .put("atlasRect", org.json.JSONObject()
                    .put("x", layer.atlasRect.x).put("y", layer.atlasRect.y)
                    .put("width", layer.atlasRect.width).put("height", layer.atlasRect.height)
                    .put("gutter", layer.atlasRect.gutter)
                    .put("paddedX", layer.atlasRect.paddedX).put("paddedY", layer.atlasRect.paddedY)
                    .put("paddedWidth", layer.atlasRect.paddedWidth).put("paddedHeight", layer.atlasRect.paddedHeight))
                .put("sourceTransform", org.json.JSONArray(layer.sourceTransform))
                .put("renderOrder", layer.renderOrder)
                .put("deterministicSeed", layer.deterministicSeed)
                .put("depthSemantics", org.json.JSONObject()
                    .put("depthTest", layer.depthTest).put("depthWrite", layer.depthWrite)
                    .put("blendMode", layer.blendMode))
                .put("roundTripDifferencePixelCount", layer.roundTripDifferencePixelCount))
        } })

    fun atlasManifestJson(actualGlMaxTextureSize: Int? = null): org.json.JSONObject = org.json.JSONObject()
        .put("schemaVersion", 1)
        .put("format", "GL_R8/GL_RED/GL_UNSIGNED_BYTE")
        .put("canvasWidth", canvasWidth)
        .put("canvasHeight", canvasHeight)
        .put("gutterPixels", gutter)
        .put("maxTextureSizeUsedForPacking", maxTextureSize)
        .put("actualGlMaxTextureSize", actualGlMaxTextureSize ?: org.json.JSONObject.NULL)
        .put("pageCount", pages.size)
        .put("cpuMemoryBytes", cpuBytes)
        .put("gpuMemoryEstimateBytes", gpuBytesEstimate)
        .put("roundTripDifferencePixelCount", roundTripDifferencePixelCount)
        .put("pages", org.json.JSONArray().also { rows -> pages.forEach { page ->
            rows.put(org.json.JSONObject().put("page", page.index).put("width", page.width)
                .put("height", page.height).put("format", "R8")
                .put("memoryBytes", page.pixelsR8.size))
        } })
        .put("layers", org.json.JSONArray().also { rows -> layers.forEach { layer ->
            rows.put(org.json.JSONObject()
                .put("sourceObjectId", layer.sourceObjectId)
                .put("page", layer.atlasPage)
                .put("rect", org.json.JSONArray(listOf(
                    layer.atlasRect.x, layer.atlasRect.y, layer.atlasRect.width, layer.atlasRect.height,
                ))))
        } })

    internal class Builder(
        private val canvasWidth: Int,
        private val canvasHeight: Int,
        private val maxTextureSize: Int,
        private val gutter: Int = 2,
    ) {
        private data class Tile(
            val objectId: String,
            val category: TransitionSourceCategory,
            val groupId: String,
            val segmentId: String?,
            val maskId: String,
            val maskType: String,
            val bounds: TransitionMaskBounds,
            val nonzero: Long,
            val covered: Long,
            val sampleCount: Int,
            val originalSha: String,
            val crop: ByteArray,
            val page: Int,
            val rect: TransitionAtlasRect,
            val transform: List<Float>,
            val renderOrder: Int,
            val deterministicSeed: Long,
            val depthTest: Boolean,
            val depthWrite: Boolean,
            val blendMode: String,
            val roundTripDiff: Long,
        )

        private data class PageCursor(
            var x: Int = 0,
            var y: Int = 0,
            var rowHeight: Int = 0,
            var usedWidth: Int = 0,
            var usedHeight: Int = 0,
        )

        private val tiles = mutableListOf<Tile>()
        private val pageCursors = mutableListOf<PageCursor>()
        private val ids = hashSetOf<String>()

        init {
            require(canvasWidth > 0 && canvasHeight > 0)
            require(maxTextureSize > 0 && gutter >= 1)
        }

        fun add(
            sourceObjectId: String,
            sourceCategory: TransitionSourceCategory,
            sourceGroupId: String,
            sourceSegmentId: String?,
            maskId: String,
            maskType: String,
            pixelsTopLeft: ByteArray,
            sampleCount: Int,
            sourceTransform: List<Float>,
            renderOrder: Int,
            deterministicSeed: Long,
            depthTest: Boolean,
            depthWrite: Boolean,
            blendMode: String,
        ) {
            require(sourceObjectId.isNotBlank() && sourceGroupId.isNotBlank() && maskId.isNotBlank())
            require(ids.add(sourceObjectId)) { "Duplicate independent mask layer $sourceObjectId" }
            require(pixelsTopLeft.size == canvasWidth * canvasHeight)
            require(sampleCount > 0)
            var minX = canvasWidth
            var minY = canvasHeight
            var maxX = -1
            var maxY = -1
            var nonzero = 0L
            var covered = 0L
            for (i in pixelsTopLeft.indices) {
                val alpha = pixelsTopLeft[i].toInt() and 0xff
                if (alpha == 0) continue
                val x = i % canvasWidth
                val y = i / canvasWidth
                minX = minOf(minX, x); minY = minOf(minY, y)
                maxX = maxOf(maxX, x); maxY = maxOf(maxY, y)
                nonzero++
                if (alpha >= 128) covered++
            }
            require(nonzero > 0L) { "EMPTY_OBJECT_MASK:$sourceObjectId" }
            val bounds = TransitionMaskBounds(minX, minY, maxX, maxY)
            val crop = ByteArray(bounds.width * bounds.height)
            for (y in 0 until bounds.height) {
                pixelsTopLeft.copyInto(
                    destination = crop,
                    destinationOffset = y * bounds.width,
                    startIndex = (bounds.top + y) * canvasWidth + bounds.left,
                    endIndex = (bounds.top + y) * canvasWidth + bounds.right + 1,
                )
            }
            // Prove the crop preserves every 8-bit pixel, including transparent/AA values, before releasing the full input.
            var cropDiff = 0L
            for (i in pixelsTopLeft.indices) {
                val x = i % canvasWidth
                val y = i / canvasWidth
                val expected = if (x in bounds.left..bounds.right && y in bounds.top..bounds.bottom) {
                    crop[(y - bounds.top) * bounds.width + x - bounds.left]
                } else 0
                if (pixelsTopLeft[i].toInt() != expected.toInt()) cropDiff++
            }
            check(cropDiff == 0L) { "MASK_CROP_LOST_COVERAGE:$sourceObjectId:$cropDiff" }
            val paddedWidth = bounds.width + gutter * 2
            val paddedHeight = bounds.height + gutter * 2
            require(paddedWidth <= maxTextureSize && paddedHeight <= maxTextureSize) {
                "MASK_TILE_EXCEEDS_GL_MAX_TEXTURE_SIZE:$sourceObjectId:${paddedWidth}x$paddedHeight>$maxTextureSize"
            }
            val page = findPage(paddedWidth, paddedHeight)
            val cursor = pageCursors[page]
            val rect = TransitionAtlasRect(cursor.x + gutter, cursor.y + gutter, bounds.width, bounds.height, gutter)
            cursor.x += paddedWidth
            cursor.rowHeight = max(cursor.rowHeight, paddedHeight)
            cursor.usedWidth = max(cursor.usedWidth, cursor.x)
            cursor.usedHeight = max(cursor.usedHeight, cursor.y + paddedHeight)
            tiles += Tile(
                objectId = sourceObjectId,
                category = sourceCategory,
                groupId = sourceGroupId,
                segmentId = sourceSegmentId,
                maskId = maskId,
                maskType = maskType,
                bounds = bounds,
                nonzero = nonzero,
                covered = covered,
                sampleCount = sampleCount,
                originalSha = sha256(pixelsTopLeft),
                crop = crop,
                page = page,
                rect = rect,
                transform = sourceTransform.toList(),
                renderOrder = renderOrder,
                deterministicSeed = deterministicSeed,
                depthTest = depthTest,
                depthWrite = depthWrite,
                blendMode = blendMode,
                roundTripDiff = cropDiff,
            )
        }

        fun build(): TransitionObjectMaskAtlas {
            require(tiles.isNotEmpty()) { "No independent object masks were added to the atlas" }
            val pages = pageCursors.mapIndexed { index, cursor ->
                val width = cursor.usedWidth
                val height = cursor.usedHeight
                val pixels = ByteArray(width * height)
                tiles.filter { it.page == index }.forEach { tile ->
                    for (y in 0 until tile.bounds.height) {
                        val source = y * tile.bounds.width
                        val destination = (tile.rect.y + y) * width + tile.rect.x
                        tile.crop.copyInto(pixels, destination, source, source + tile.bounds.width)
                    }
                }
                TransitionObjectMaskAtlasPage(index, width, height, pixels)
            }
            val layers = tiles.map { tile ->
                val page = pages[tile.page]
                val decoded = ByteArray(canvasWidth * canvasHeight)
                for (y in 0 until tile.rect.height) {
                    val src = (tile.rect.y + y) * page.width + tile.rect.x
                    val dst = (tile.bounds.top + y) * canvasWidth + tile.bounds.left
                    page.pixelsR8.copyInto(decoded, dst, src, src + tile.rect.width)
                }
                var pageDiff = 0L
                for (y in 0 until tile.bounds.height) {
                    for (x in 0 until tile.bounds.width) {
                        val expected = tile.crop[y * tile.bounds.width + x]
                        val actual = page.pixelsR8[(tile.rect.y + y) * page.width + tile.rect.x + x]
                        if (expected != actual) pageDiff++
                    }
                }
                val decodedSha = sha256(decoded)
                check(decodedSha == tile.originalSha && pageDiff == 0L) {
                    "MASK_ATLAS_ROUND_TRIP_FAILED:${tile.objectId}:sha=$decodedSha/${tile.originalSha}:diff=$pageDiff"
                }
                TransitionObjectMaskLayer(
                    sourceObjectId = tile.objectId,
                    sourceCategory = tile.category,
                    sourceGroupId = tile.groupId,
                    sourceSegmentId = tile.segmentId,
                    maskId = tile.maskId,
                    maskType = tile.maskType,
                    sourceBounds = tile.bounds,
                    nonzeroPixelCount = tile.nonzero,
                    coveragePixelCount = tile.covered,
                    sampleCount = tile.sampleCount,
                    maskSha256 = tile.originalSha,
                    decodedMaskSha256 = decodedSha,
                    atlasPage = tile.page,
                    atlasRect = tile.rect,
                    sourceTransform = tile.transform,
                    renderOrder = tile.renderOrder,
                    deterministicSeed = tile.deterministicSeed,
                    depthTest = tile.depthTest,
                    depthWrite = tile.depthWrite,
                    blendMode = tile.blendMode,
                    roundTripDifferencePixelCount = tile.roundTripDiff + pageDiff,
                ).also { decoded.fill(0) }
            }
            return TransitionObjectMaskAtlas(canvasWidth, canvasHeight, maxTextureSize, gutter, pages, layers)
        }

        private fun findPage(width: Int, height: Int): Int {
            pageCursors.forEachIndexed { index, cursor ->
                val original = cursor.copy()
                var x = cursor.x
                var y = cursor.y
                var rowHeight = cursor.rowHeight
                if (x + width > maxTextureSize) {
                    x = 0
                    y += rowHeight
                    rowHeight = 0
                }
                if (y + height <= maxTextureSize) {
                    cursor.x = x
                    cursor.y = y
                    cursor.rowHeight = rowHeight
                    return index
                }
                cursor.x = original.x
                cursor.y = original.y
                cursor.rowHeight = original.rowHeight
            }
            pageCursors += PageCursor()
            return pageCursors.lastIndex
        }
    }

    companion object {
        /** GLES 3.0 guarantees at least 2048; upload also checks the actual implementation limit. */
        const val DEFAULT_MAX_TEXTURE_SIZE = 2048

        private fun boundsJson(bounds: TransitionMaskBounds) = org.json.JSONObject()
            .put("left", bounds.left).put("top", bounds.top).put("right", bounds.right).put("bottom", bounds.bottom)
            .put("width", bounds.width).put("height", bounds.height)

        internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
