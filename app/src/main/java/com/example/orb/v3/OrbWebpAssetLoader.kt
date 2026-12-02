package com.example.orb.v3

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.pow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Decoded raw RGBA8 2D texture ready for OpenGL ES 3.0 `glTexImage2D`.
 */
data class DecodedTexture2D(
  val id: String,
  val width: Int,
  val height: Int,
  val isSrgb: Boolean,
  val rgbaBuffer: ByteBuffer,
) {
  val byteCount: Int get() = width * height * 4
}

/**
 * Complete decoded V3 WebP bundle (256x256x32 3D Fluid Volume + 3 2D Optical/Detail Maps),
 * decoded natively on Android with `inScaled = false`, `inPremultiplied = false`, `ARGB_8888`.
 */
data class DecodedOrbV3Assets(
  val manifest: OrbV3AssetManifest,
  val volumeWidth: Int,
  val volumeHeight: Int,
  val volumeDepth: Int,
  val volumeRgba: ByteBuffer,
  val emeraldDetailMap: DecodedTexture2D,
  val causticsMap: DecodedTexture2D,
  val glassEnvMap: DecodedTexture2D,
  val decodeTimeMs: Float,
) {
  val totalGpuBytes: Long
    get() = (volumeWidth.toLong() * volumeHeight * volumeDepth * 4L) +
      emeraldDetailMap.byteCount.toLong() +
      causticsMap.byteCount.toLong() +
      glassEnvMap.byteCount.toLong()
}

data class OrbV3AssetValidationEntry(
  val assetPath: String,
  val assetId: String,
  val sliceIndex: Int?,
  val bytes: Long,
  val sha256: String,
  val width: Int,
  val height: Int,
)

data class OrbV3AssetValidationReport(
  val manifest: OrbV3AssetManifest,
  val entries: List<OrbV3AssetValidationEntry>,
  val coreVolumeAggregateSha256: String,
  val elapsedMs: Double,
) {
  fun toJson(buildRevision: String): JSONObject {
    val files = JSONArray()
    entries.forEach { entry ->
      files.put(JSONObject()
        .put("assetPath", entry.assetPath)
        .put("assetId", entry.assetId)
        .put("sliceIndex", entry.sliceIndex ?: JSONObject.NULL)
        .put("bytes", entry.bytes)
        .put("sha256", entry.sha256)
        .put("width", entry.width)
        .put("height", entry.height)
        .put("status", "PASS"))
    }
    return JSONObject()
      .put("schemaVersion", 1)
      .put("buildRevision", buildRevision)
      .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
      .put("apiLevel", Build.VERSION.SDK_INT)
      .put("glVendor", "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
      .put("glRenderer", "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
      .put("expectedCount", 35)
      .put("validatedCount", entries.size)
      .put("failedCount", 0)
      .put("volumeSliceCount", entries.count { it.sliceIndex != null })
      .put("mapCount", entries.count { it.sliceIndex == null })
      .put("totalDiskBytes", entries.sumOf { it.bytes })
      .put("coreVolumeAggregateSha256", coreVolumeAggregateSha256)
      .put("elapsedMs", elapsedMs)
      .put("status", if (entries.size == 35) "PASS" else "FAIL")
      .put("files", files)
  }
}

/**
 * Native Android Lossless RGBA WebP decoder for AI-Orb-Demo V3.
 *
 * Strictly enforces:
 * - `Bitmap.Config.ARGB_8888` (byte-order RGBA in native little-endian memory)
 * - `inScaled = false` (zero DPI scaling corruption)
 * - `inPremultiplied = false` (preserves un-premultiplied fluid color RGB and linear density A)
 * - Immediate `Bitmap.recycle()` after copying each slice into a reusable direct ByteBuffer
 */
object OrbWebpAssetLoader {

  fun loadAll(assetManager: AssetManager): DecodedOrbV3Assets {
    val startNanos = System.nanoTime()
    val manifest = OrbV3AssetManifest.loadFromAssets(assetManager)
    val vol = manifest.volume

    check(vol.slices.size == vol.depth) {
      "MANIFEST_SLICE_COUNT_MISMATCH: manifest has ${vol.slices.size}, expected depth=${vol.depth}"
    }

    val sliceBytes = vol.width * vol.height * 4
    val totalVolumeBytes = sliceBytes * vol.depth
    val volumeBuffer = ByteBuffer.allocateDirect(totalVolumeBytes).order(ByteOrder.nativeOrder())
    val scratchSlice = ByteBuffer.allocateDirect(sliceBytes).order(ByteOrder.nativeOrder())

    for (slice in vol.slices) {
      val assetPath = OrbV3AssetPathResolver.validateVolumeSlice(slice.zIndex, slice.path)
      val bitmap = readVerifyAndDecode(
        assetManager, assetPath, slice.bytes, slice.sha256, vol.width, vol.height,
        "CORE_VOLUME_SLICE_SHA_MISMATCH", slice.zIndex,
      )
      try {
        bitmap.copyPixelsToBuffer(scratchSlice.clear())
        scratchSlice.rewind()
        volumeBuffer.put(scratchSlice)
      } finally {
        bitmap.recycle()
      }
    }
    volumeBuffer.rewind()

    val emeraldDesc = manifest.findMap("emerald_distribution")
    val causticsDesc = manifest.findMap("caustics")
    val envDesc = manifest.findMap("glass_environment")

    val emeraldMap = decodeMap2D(assetManager, emeraldDesc)
    val causticsMap = decodeMap2D(assetManager, causticsDesc)
    val envMap = decodeMap2D(assetManager, envDesc)

    val decodeMs = (System.nanoTime() - startNanos) * 1e-6f
    return DecodedOrbV3Assets(
      manifest = manifest,
      volumeWidth = vol.width,
      volumeHeight = vol.height,
      volumeDepth = vol.depth,
      volumeRgba = volumeBuffer,
      emeraldDetailMap = emeraldMap,
      causticsMap = causticsMap,
      glassEnvMap = envMap,
      decodeTimeMs = decodeMs,
    )
  }

  /** Reads and decodes all 35 packaged assets one at a time before a PreparedScene may be published. */
  fun validateAll(assetManager: AssetManager): OrbV3AssetValidationReport {
    val started = System.nanoTime()
    val manifest = OrbV3AssetManifest.loadFromAssets(assetManager)
    val entries = ArrayList<OrbV3AssetValidationEntry>(35)
    val coreAggregate = MessageDigest.getInstance("SHA-256")
    manifest.volume.slices.forEach { slice ->
      val path = OrbV3AssetPathResolver.validateVolumeSlice(slice.zIndex, slice.path)
      val bitmap = readVerifyAndDecode(
        assetManager, path, slice.bytes, slice.sha256,
        manifest.volume.width, manifest.volume.height,
        "CORE_VOLUME_SLICE_SHA_MISMATCH", slice.zIndex,
      ) { verifiedBytes ->
        coreAggregate.update(path.toByteArray(Charsets.UTF_8))
        coreAggregate.update(verifiedBytes)
      }
      bitmap.recycle()
      entries += OrbV3AssetValidationEntry(path, "core_volume_slice_z${slice.zIndex.toString().padStart(2, '0')}", slice.zIndex,
        slice.bytes, slice.sha256, manifest.volume.width, manifest.volume.height)
    }
    manifest.maps.forEach { map ->
      val path = OrbV3AssetPathResolver.validateMap(map.id, map.path)
      val bitmap = readVerifyAndDecode(
        assetManager, path, map.bytes, map.sha256, map.width, map.height,
        "CORE_VOLUME_MAP_SHA_MISMATCH", null,
      )
      bitmap.recycle()
      entries += OrbV3AssetValidationEntry(path, map.id, null, map.bytes, map.sha256, map.width, map.height)
    }
    return OrbV3AssetValidationReport(
      manifest = manifest,
      entries = entries,
      coreVolumeAggregateSha256 = coreAggregate.digest().toHex(),
      elapsedMs = (System.nanoTime() - started) / 1_000_000.0,
    )
  }

  private fun decodeMap2D(
    assetManager: AssetManager,
    desc: OrbV3AssetManifest.MapDescriptor,
  ): DecodedTexture2D {
    val assetPath = OrbV3AssetPathResolver.validateMap(desc.id, desc.path)
    val buf = ByteBuffer.allocateDirect(desc.width * desc.height * 4).order(ByteOrder.nativeOrder())
    val bitmap = readVerifyAndDecode(
      assetManager, assetPath, desc.bytes, desc.sha256, desc.width, desc.height,
      "CORE_VOLUME_MAP_SHA_MISMATCH", null,
    )
    try {
      bitmap.copyPixelsToBuffer(buf)
    } finally {
      bitmap.recycle()
    }
    buf.rewind()
    return DecodedTexture2D(
      id = desc.id,
      width = desc.width,
      height = desc.height,
      isSrgb = desc.isSrgb,
      rgbaBuffer = buf,
    )
  }

  internal fun decodeWebpIntoBuffer(
    assetManager: AssetManager,
    assetPath: String,
    expectedWidth: Int,
    expectedHeight: Int,
    target: ByteBuffer,
  ) {
    val opts = BitmapFactory.Options().apply {
      inPreferredConfig = Bitmap.Config.ARGB_8888
      inScaled = false
      inPremultiplied = false
      inMutable = false
    }
    val bitmap = assetManager.open(assetPath).use { stream ->
      BitmapFactory.decodeStream(stream, null, opts)
    } ?: error("Failed to decode Lossless WebP asset: $assetPath")

    try {
      require(bitmap.width == expectedWidth && bitmap.height == expectedHeight) {
        "WebP dimensions mismatch for $assetPath: got ${bitmap.width}x${bitmap.height}, expected ${expectedWidth}x${expectedHeight}"
      }
      val rgbaBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888) {
        bitmap
      } else {
        bitmap.copy(Bitmap.Config.ARGB_8888, false)
      }
      try {
        target.clear()
        rgbaBitmap.copyPixelsToBuffer(target)
        target.rewind()
      } finally {
        if (rgbaBitmap !== bitmap) {
          rgbaBitmap.recycle()
        }
      }
    } finally {
      bitmap.recycle()
    }
  }

  private fun readVerifyAndDecode(
    assetManager: AssetManager,
    assetPath: String,
    expectedBytes: Long,
    expectedSha256: String,
    expectedWidth: Int,
    expectedHeight: Int,
    shaErrorCode: String,
    sliceIndex: Int?,
    onVerifiedBytes: ((ByteArray) -> Unit)? = null,
  ): Bitmap {
    val bytes = try {
      assetManager.open(assetPath).use { it.readBytes() }
    } catch (failure: Throwable) {
      throw OrbV3AssetFailure(
        stage = "ASSET_READ",
        errorCode = if (sliceIndex != null) "CORE_VOLUME_SLICE_MISSING" else "CORE_VOLUME_MAP_MISSING",
        assetPath = assetPath,
        sliceIndex = sliceIndex,
        expectedValue = "present/$expectedBytes bytes",
        actualValue = "missing",
        retryable = failure is java.io.IOException,
        cause = failure,
      )
    }
    if (bytes.size.toLong() != expectedBytes) {
      throw OrbV3AssetFailure(
        stage = "ASSET_IDENTITY",
        errorCode = if (sliceIndex != null) "CORE_VOLUME_SLICE_SIZE_MISMATCH" else "CORE_VOLUME_MAP_SIZE_MISMATCH",
        assetPath = assetPath,
        sliceIndex = sliceIndex,
        expectedValue = expectedBytes.toString(),
        actualValue = bytes.size.toString(),
      )
    }
    verifyAssetIdentity(bytes, assetPath, expectedBytes, expectedSha256, shaErrorCode, sliceIndex)
    onVerifiedBytes?.invoke(bytes)
    validateLosslessWebpEnvelope(bytes, assetPath, sliceIndex)
    val options = BitmapFactory.Options().apply {
      inPreferredConfig = Bitmap.Config.ARGB_8888
      inScaled = false
      inPremultiplied = false
      inMutable = false
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
      ?: throw OrbV3AssetFailure(
        stage = "WEBP_DECODE",
        errorCode = "WEBP_DECODE_FAILED",
        assetPath = assetPath,
        sliceIndex = sliceIndex,
      )
    if (bitmap.width != expectedWidth || bitmap.height != expectedHeight) {
      val actual = "${bitmap.width}x${bitmap.height}"
      bitmap.recycle()
      throw OrbV3AssetFailure(
        stage = "WEBP_DECODE",
        errorCode = "WEBP_DECODE_FAILED",
        assetPath = assetPath,
        sliceIndex = sliceIndex,
        expectedValue = "${expectedWidth}x${expectedHeight}",
        actualValue = actual,
      )
    }
    if (bitmap.config != Bitmap.Config.ARGB_8888) {
      val rgba = bitmap.copy(Bitmap.Config.ARGB_8888, false)
      bitmap.recycle()
      return rgba ?: throw OrbV3AssetFailure(
        stage = "WEBP_DECODE",
        errorCode = "WEBP_DECODE_FAILED",
        assetPath = assetPath,
        sliceIndex = sliceIndex,
        expectedValue = "ARGB_8888",
        actualValue = "${bitmap.config}",
      )
    }
    return bitmap
  }

  internal fun verifyAssetIdentity(
    bytes: ByteArray,
    assetPath: String,
    expectedBytes: Long,
    expectedSha256: String,
    shaErrorCode: String,
    sliceIndex: Int?,
  ) {
    if (bytes.size.toLong() != expectedBytes) {
      throw OrbV3AssetFailure(
        stage = "ASSET_IDENTITY",
        errorCode = if (sliceIndex != null) "CORE_VOLUME_SLICE_SIZE_MISMATCH" else "CORE_VOLUME_MAP_SIZE_MISMATCH",
        assetPath = assetPath,
        sliceIndex = sliceIndex,
        expectedValue = expectedBytes.toString(),
        actualValue = bytes.size.toString(),
      )
    }
    val actualSha = MessageDigest.getInstance("SHA-256").digest(bytes)
      .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    if (actualSha != expectedSha256) {
      throw OrbV3AssetFailure(
        stage = "ASSET_IDENTITY",
        errorCode = shaErrorCode,
        assetPath = assetPath,
        sliceIndex = sliceIndex,
        expectedValue = expectedSha256,
        actualValue = actualSha,
      )
    }
  }

  private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

  private fun validateLosslessWebpEnvelope(bytes: ByteArray, path: String, sliceIndex: Int?) {
    fun fail(actual: String): Nothing = throw OrbV3AssetFailure(
      stage = "WEBP_ENVELOPE",
      errorCode = "WEBP_DECODE_FAILED",
      assetPath = path,
      sliceIndex = sliceIndex,
      expectedValue = "RIFF/WEBP with a bounded VP8L chunk",
      actualValue = actual,
    )
    if (bytes.size < 20 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
      String(bytes, 8, 4, Charsets.US_ASCII) != "WEBP"
    ) fail("invalid RIFF/WEBP header")
    val declaredRiffBytes = (bytes[4].toLong() and 0xff) or
      ((bytes[5].toLong() and 0xff) shl 8) or
      ((bytes[6].toLong() and 0xff) shl 16) or
      ((bytes[7].toLong() and 0xff) shl 24)
    if (declaredRiffBytes != bytes.size.toLong() - 8L) fail("RIFF length mismatch")
    var offset = 12
    var foundLossless = false
    while (offset + 8 <= bytes.size) {
      val chunk = String(bytes, offset, 4, Charsets.US_ASCII)
      val chunkBytes = (bytes[offset + 4].toLong() and 0xff) or
        ((bytes[offset + 5].toLong() and 0xff) shl 8) or
        ((bytes[offset + 6].toLong() and 0xff) shl 16) or
        ((bytes[offset + 7].toLong() and 0xff) shl 24)
      if (chunkBytes < 0 || offset.toLong() + 8L + chunkBytes + (chunkBytes and 1L) > bytes.size.toLong()) {
        fail("out of bounds $chunk chunk")
      }
      if (chunk == "VP8L") foundLossless = true
      offset += 8 + chunkBytes.toInt() + (chunkBytes.toInt() and 1)
    }
    if (offset != bytes.size || !foundLossless) fail("VP8L chunk missing or trailing bytes present")
  }

  /** Exact IEC 61966-2-1 sRGB byte -> Linear float helper for validation & CPU/GPU parity checks. */
  fun srgbByteToLinear(u8: Int): Float {
    val s = (u8.coerceIn(0, 255)) / 255.0f
    return if (s <= 0.04045f) s / 12.92f else ((s + 0.055f) / 1.055f).pow(2.4f)
  }
}
