package com.example.orb.v3

import android.content.res.AssetManager
import org.json.JSONObject

/**
 * Typed representation of `app/src/main/assets/orb_v3/manifest/ORB_V3_ASSET_MANIFEST.json`.
 * Serves as the runtime contract connecting pre-generated Lossless RGBA WebP assets to
 * OpenGL ES 3.0 3D Volume and 2D Optical textures.
 */
data class OrbV3AssetManifest(
  val schemaVersion: String,
  val architecture: String,
  val generatorSeed: Long,
  val masterPath: String,
  val masterSha256: String,
  val masterWidth: Int,
  val masterHeight: Int,
  val volume: VolumeDescriptor,
  val maps: List<MapDescriptor>,
  val totalWebpFiles: Int,
  val totalDiskBytes: Long,
  val totalGpuMemoryBytes: Long,
) {
  data class VolumeSliceEntry(
    val zIndex: Int,
    val path: String,
    val bytes: Long,
    val sha256: String,
  )

  data class VolumeDescriptor(
    val id: String,
    val uniformName: String,
    val textureUnit: Int,
    val width: Int,
    val height: Int,
    val depth: Int,
    val format: String,
    val colorSpace: String,
    val premultipliedAlpha: Boolean,
    val yAxisConvention: String,
    val gpuTarget: String,
    val gpuInternalFormat: String,
    val gpuMemoryBytes: Long,
    val sliceCount: Int,
    val slices: List<VolumeSliceEntry>,
  )

  data class MapDescriptor(
    val id: String,
    val path: String,
    val width: Int,
    val height: Int,
    val colorSpace: String,
    val gpuInternalFormat: String,
    val channels: String,
    val uniformName: String,
    val textureUnit: Int,
    val bytes: Long,
    val sha256: String,
  ) {
    val isSrgb: Boolean get() = colorSpace.equals("SRGB", ignoreCase = true)
  }

  fun findMap(id: String): MapDescriptor =
    maps.firstOrNull { it.id == id }
      ?: error("Required V3 WebP map '$id' missing from ORB_V3_ASSET_MANIFEST.json")

  companion object {
    const val ASSET_ROOT = "orb_v3"
    const val MANIFEST_ASSET_PATH = "$ASSET_ROOT/manifest/ORB_V3_ASSET_MANIFEST.json"
    const val EXPECTED_MASTER_SHA256 =
      "910d15313b39ee2afa277356c46290e2cb7739b80a60e9ab4efaa14a29d74122"
    const val EXPECTED_SCHEMA = "AI_ORB_V3_WEBP_VOLUME_MANIFEST_1_0"

    fun loadFromAssets(assetManager: AssetManager): OrbV3AssetManifest {
      val jsonText = try {
        assetManager.open(MANIFEST_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
      } catch (failure: Throwable) {
        throw OrbV3AssetFailure(
          stage = "MANIFEST_READ",
          errorCode = "MANIFEST_SCHEMA_INVALID",
          assetPath = MANIFEST_ASSET_PATH,
          retryable = failure is java.io.IOException,
          cause = failure,
        )
      }
      return parseJson(jsonText)
    }

    fun parseJson(jsonText: String): OrbV3AssetManifest = try {
      parseJsonUnchecked(jsonText)
    } catch (failure: OrbV3AssetFailure) {
      throw failure
    } catch (failure: Throwable) {
      throw OrbV3AssetFailure(
        stage = "MANIFEST_PARSE",
        errorCode = "MANIFEST_SCHEMA_INVALID",
        assetPath = MANIFEST_ASSET_PATH,
        cause = failure,
      )
    }

    private fun parseJsonUnchecked(jsonText: String): OrbV3AssetManifest {
      val root = try {
        JSONObject(jsonText)
      } catch (failure: Throwable) {
        throw OrbV3AssetFailure(
          stage = "MANIFEST_PARSE",
          errorCode = "MANIFEST_SCHEMA_INVALID",
          assetPath = MANIFEST_ASSET_PATH,
          cause = failure,
        )
      }
      val master = root.getJSONObject("referenceMaster")
      val vol = root.getJSONObject("volume")
      val slicesArr = vol.getJSONArray("slices")
      val slices = ArrayList<VolumeSliceEntry>(slicesArr.length())
      for (i in 0 until slicesArr.length()) {
        val s = slicesArr.getJSONObject(i)
        slices.add(
          VolumeSliceEntry(
            zIndex = s.getInt("zIndex"),
            path = s.getString("path"),
            bytes = s.getLong("bytes"),
            sha256 = s.getString("sha256"),
          )
        )
      }
      val mapsArr = root.getJSONArray("maps")
      val maps = ArrayList<MapDescriptor>(mapsArr.length())
      for (i in 0 until mapsArr.length()) {
        val m = mapsArr.getJSONObject(i)
        maps.add(
          MapDescriptor(
            id = m.getString("id"),
            path = m.getString("path"),
            width = m.getInt("width"),
            height = m.getInt("height"),
            colorSpace = m.getString("colorSpace"),
            gpuInternalFormat = m.getString("gpuInternalFormat"),
            channels = m.getString("channels"),
            uniformName = m.getString("uniformName"),
            textureUnit = m.getInt("textureUnit"),
            bytes = m.getLong("bytes"),
            sha256 = m.getString("sha256"),
          )
        )
      }

      val summary = root.getJSONObject("summary")
      return OrbV3AssetManifest(
        schemaVersion = root.getString("schemaVersion"),
        architecture = root.getString("architecture"),
        generatorSeed = root.getLong("generatorSeed"),
        masterPath = master.getString("path"),
        masterSha256 = master.getString("sha256"),
        masterWidth = master.getInt("width"),
        masterHeight = master.getInt("height"),
        volume = VolumeDescriptor(
          id = vol.getString("id"),
          uniformName = vol.getString("uniformName"),
          textureUnit = vol.getInt("textureUnit"),
          width = vol.getInt("width"),
          height = vol.getInt("height"),
          depth = vol.getInt("depth"),
          format = vol.getString("format"),
          colorSpace = vol.getString("colorSpace"),
          premultipliedAlpha = vol.getBoolean("premultipliedAlpha"),
          yAxisConvention = vol.getString("yAxisConvention"),
          gpuTarget = vol.getString("gpuTarget"),
          gpuInternalFormat = vol.getString("gpuInternalFormat"),
          gpuMemoryBytes = vol.getLong("gpuMemoryBytes"),
          sliceCount = vol.getInt("sliceCount"),
          slices = slices,
        ),
        maps = maps,
        totalWebpFiles = summary.getInt("totalWebpFiles"),
        totalDiskBytes = summary.getLong("totalDiskBytes"),
        totalGpuMemoryBytes = summary.getLong("totalGpuMemoryBytes"),
      )
        .also(::validateContract)
    }

    private fun validateContract(manifest: OrbV3AssetManifest) {
      fun invalid(code: String, expected: Any?, actual: Any?, path: String? = MANIFEST_ASSET_PATH): Nothing =
        throw OrbV3AssetFailure(
          stage = "MANIFEST_CONTRACT",
          errorCode = code,
          assetPath = path,
          expectedValue = expected?.toString(),
          actualValue = actual?.toString(),
        )

      if (manifest.schemaVersion != EXPECTED_SCHEMA) {
        invalid("MANIFEST_SCHEMA_INVALID", EXPECTED_SCHEMA, manifest.schemaVersion)
      }
      if (manifest.masterSha256 != EXPECTED_MASTER_SHA256 ||
        manifest.masterWidth != 1254 || manifest.masterHeight != 1254
      ) {
        invalid(
          "MANIFEST_SCHEMA_INVALID",
          "$EXPECTED_MASTER_SHA256/1254x1254",
          "${manifest.masterSha256}/${manifest.masterWidth}x${manifest.masterHeight}",
        )
      }
      val volume = manifest.volume
      if (volume.width != 256 || volume.height != 256 || volume.depth != 32 ||
        volume.sliceCount != 32 || volume.slices.size != 32
      ) {
        invalid("MANIFEST_SLICE_COUNT_MISMATCH", "256x256x32/32 slices", "${volume.width}x${volume.height}x${volume.depth}/${volume.slices.size}")
      }
      if (volume.format != "LOSSLESS_RGBA_WEBP" ||
        volume.gpuTarget != "GL_TEXTURE_3D" ||
        volume.gpuInternalFormat != "GL_SRGB8_ALPHA8" ||
        volume.colorSpace != "SRGB_RGB_LINEAR_ALPHA" ||
        volume.premultipliedAlpha ||
        volume.gpuMemoryBytes != 8L * 1024L * 1024L
      ) {
        invalid(
          "MANIFEST_SCHEMA_INVALID",
          "LOSSLESS_RGBA_WEBP/GL_TEXTURE_3D/GL_SRGB8_ALPHA8/SRGB_RGB_LINEAR_ALPHA/unpremultiplied/8388608",
          "${volume.format}/${volume.gpuTarget}/${volume.gpuInternalFormat}/${volume.colorSpace}/${volume.premultipliedAlpha}/${volume.gpuMemoryBytes}",
        )
      }

      val allPaths = HashSet<String>()
      val allIdentities = HashSet<Pair<Long, String>>()
      volume.slices.forEachIndexed { index, slice ->
        if (slice.zIndex != index) {
          invalid("MANIFEST_SLICE_INDEX_INVALID", index, slice.zIndex, slice.path)
        }
        val resolved = OrbV3AssetPathResolver.validateVolumeSlice(index, slice.path)
        if (!allPaths.add(resolved)) invalid("ASSET_PATH_INVALID", "unique path", resolved, resolved)
        validateDescriptor(slice.bytes, slice.sha256, resolved, ::invalid)
        if (!allIdentities.add(slice.bytes to slice.sha256)) {
          invalid("MANIFEST_SCHEMA_INVALID", "unique descriptor identity", "${slice.bytes}:${slice.sha256}", resolved)
        }
      }

      val expectedMapIds = listOf("emerald_distribution", "caustics", "glass_environment")
      if (manifest.maps.size != 3 || manifest.maps.map { it.id }.toSet().size != 3 ||
        manifest.maps.map { it.id }.toSet() != expectedMapIds.toSet()
      ) {
        invalid("MANIFEST_SCHEMA_INVALID", expectedMapIds.joinToString(","), manifest.maps.map { it.id }.joinToString(","))
      }
      val mapContracts = mapOf(
        "emerald_distribution" to Triple("maps/emerald_distribution.webp", 256 to 256, "LINEAR_DATA|GL_RGBA8|R=emerald_curtain, G=silk_grain, B=meniscus_ripple, A=absorption_mod"),
        "caustics" to Triple("optics/caustics.webp", 256 to 256, "LINEAR_DATA|GL_RGBA8|R=primary_curved_caustics, G=secondary_curved_caustics, B=fine_filaments, A=convergence_nodes"),
        "glass_environment" to Triple("optics/glass_environment.webp", 512 to 256, "SRGB|GL_SRGB8_ALPHA8|RGB=equirectangular_crystal_studio_env, A=specular_weight"),
      )
      manifest.maps.forEach { map ->
        val expected = mapContracts.getValue(map.id)
        val resolved = OrbV3AssetPathResolver.validateMap(map.id, map.path)
        val expectedShape = expected.second
        val actualSemantic = "${map.colorSpace}|${map.gpuInternalFormat}|${map.channels}"
        if (map.width != expectedShape.first || map.height != expectedShape.second ||
          actualSemantic != expected.third
        ) {
          invalid("MANIFEST_SCHEMA_INVALID", "${expectedShape.first}x${expectedShape.second}/${expected.third}", "${map.width}x${map.height}/$actualSemantic", resolved)
        }
        if (!allPaths.add(resolved)) invalid("ASSET_PATH_INVALID", "unique path", resolved, resolved)
        validateDescriptor(map.bytes, map.sha256, resolved, ::invalid)
        if (!allIdentities.add(map.bytes to map.sha256)) {
          invalid("MANIFEST_SCHEMA_INVALID", "unique descriptor identity", "${map.bytes}:${map.sha256}", resolved)
        }
      }
      if (manifest.totalWebpFiles != 35) invalid("MANIFEST_SCHEMA_INVALID", 35, manifest.totalWebpFiles)
      val totalBytes = volume.slices.sumOf { it.bytes } + manifest.maps.sumOf { it.bytes }
      if (manifest.totalDiskBytes != totalBytes) invalid("MANIFEST_SCHEMA_INVALID", totalBytes, manifest.totalDiskBytes)
      val totalGpuBytes = volume.gpuMemoryBytes + manifest.maps.sumOf { it.width.toLong() * it.height * 4L }
      if (manifest.totalGpuMemoryBytes != 9L * 1024L * 1024L || manifest.totalGpuMemoryBytes != totalGpuBytes) {
        invalid("MANIFEST_SCHEMA_INVALID", totalGpuBytes, manifest.totalGpuMemoryBytes)
      }
    }

    private inline fun validateDescriptor(
      bytes: Long,
      sha256: String,
      path: String,
      invalid: (String, Any?, Any?, String?) -> Nothing,
    ) {
      if (bytes < 16L) invalid("MANIFEST_SCHEMA_INVALID", ">=16 encoded bytes", bytes, path)
      if (!sha256.matches(Regex("[0-9a-f]{64}"))) invalid("MANIFEST_SCHEMA_INVALID", "lowercase SHA256", sha256, path)
    }
  }
}
