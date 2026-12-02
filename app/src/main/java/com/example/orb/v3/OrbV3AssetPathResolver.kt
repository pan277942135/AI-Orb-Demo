package com.example.orb.v3

/** Canonical conversion from frozen manifest-relative paths to Android AssetManager paths. */
object OrbV3AssetPathResolver {
  private val mapPaths = mapOf(
    "emerald_distribution" to "maps/emerald_distribution.webp",
    "caustics" to "optics/caustics.webp",
    "glass_environment" to "optics/glass_environment.webp",
  )
  private val volumePaths = (0..31).map { "volume/fluid_color_z%02d.webp".format(it) }.toSet()
  private val manifestPaths = volumePaths + mapPaths.values

  fun resolveAssetPath(relativePath: String): String {
    val path = relativePath
    val segments = path.split('/')
    val validSegments = segments.isNotEmpty() && segments.none { it.isBlank() || it == "." || it == ".." }
    val allowedRoot = segments.firstOrNull() in setOf("volume", "maps", "optics")
    val safeCharacters = path.matches(Regex("[A-Za-z0-9_./-]+"))
    val repeatedRoot = path == OrbV3AssetManifest.ASSET_ROOT ||
      path.startsWith("${OrbV3AssetManifest.ASSET_ROOT}/")
    if (path.isBlank() || path.startsWith('/') || path.startsWith('\\') ||
      path.contains('\\') || path.contains(':') || path.contains("//") ||
      !validSegments || !allowedRoot || !safeCharacters || repeatedRoot ||
      path != path.trim() || path !in manifestPaths
    ) {
      throw OrbV3AssetFailure(
        stage = "PATH_RESOLUTION",
        errorCode = "ASSET_PATH_INVALID",
        assetPath = relativePath,
        expectedValue = "one of the 35 frozen Manifest-relative WebP paths",
        actualValue = relativePath,
      )
    }
    return "${OrbV3AssetManifest.ASSET_ROOT}/$path"
  }

  fun resolveVolumeSlicePath(index: Int): String {
    if (index !in 0..31) {
      throw OrbV3AssetFailure(
        stage = "PATH_RESOLUTION",
        errorCode = "MANIFEST_SLICE_INDEX_INVALID",
        sliceIndex = index,
        expectedValue = "0..31",
        actualValue = index.toString(),
      )
    }
    return resolveAssetPath("volume/fluid_color_z%02d.webp".format(index))
  }

  fun resolveMapPath(mapId: String): String {
    val relativePath = mapPaths[mapId] ?: throw OrbV3AssetFailure(
      stage = "PATH_RESOLUTION",
      errorCode = "MANIFEST_MAP_ID_INVALID",
      expectedValue = mapPaths.keys.joinToString(","),
      actualValue = mapId,
    )
    return resolveAssetPath(relativePath)
  }

  internal fun validateVolumeSlice(index: Int, relativePath: String): String {
    val expectedRelative = "volume/fluid_color_z%02d.webp".format(index)
    if (relativePath != expectedRelative) {
      throw OrbV3AssetFailure(
        stage = "MANIFEST_PATH_CONTRACT",
        errorCode = "CORE_VOLUME_SLICE_PATH_MISMATCH",
        assetPath = relativePath,
        sliceIndex = index,
        expectedValue = resolveAssetPath(expectedRelative),
        actualValue = runCatching { resolveAssetPath(relativePath) }.getOrElse { relativePath },
      )
    }
    return resolveAssetPath(relativePath)
  }

  internal fun validateMap(mapId: String, relativePath: String): String {
    val expected = resolveMapPath(mapId)
    val actual = runCatching { resolveAssetPath(relativePath) }.getOrElse { relativePath }
    if (actual != expected) {
      throw OrbV3AssetFailure(
        stage = "MANIFEST_PATH_CONTRACT",
        errorCode = "ASSET_PATH_INVALID",
        assetPath = relativePath,
        expectedValue = expected,
        actualValue = actual,
      )
    }
    return expected
  }
}
