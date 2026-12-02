package com.example.orb.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class OrbV3AssetPathResolverTest {
  @Test
  fun manifestRelativePathsResolveToOneCanonicalAssetRoot() {
    assertEquals(
      "orb_v3/volume/fluid_color_z00.webp",
      OrbV3AssetPathResolver.resolveAssetPath("volume/fluid_color_z00.webp"),
    )
    assertEquals(
      "orb_v3/maps/emerald_distribution.webp",
      OrbV3AssetPathResolver.resolveAssetPath("maps/emerald_distribution.webp"),
    )
  }

  @Test
  fun volumePathsAreFixedToTheirZIndexAndStayUnderOneRoot() {
    val resolved = (0..31).map(OrbV3AssetPathResolver::resolveVolumeSlicePath)
    assertEquals(32, resolved.distinct().size)
    resolved.forEachIndexed { index, path ->
      assertEquals("orb_v3/volume/fluid_color_z%02d.webp".format(index), path)
      assertEquals(1, Regex("orb_v3/").findAll(path).count())
    }
    assertThrows(OrbV3AssetFailure::class.java) { OrbV3AssetPathResolver.resolveVolumeSlicePath(-1) }
    assertThrows(OrbV3AssetFailure::class.java) { OrbV3AssetPathResolver.resolveVolumeSlicePath(32) }
  }

  @Test
  fun allThreeMapIdsHaveFixedCanonicalPaths() {
    assertEquals("orb_v3/maps/emerald_distribution.webp", OrbV3AssetPathResolver.resolveMapPath("emerald_distribution"))
    assertEquals("orb_v3/optics/caustics.webp", OrbV3AssetPathResolver.resolveMapPath("caustics"))
    assertEquals("orb_v3/optics/glass_environment.webp", OrbV3AssetPathResolver.resolveMapPath("glass_environment"))
    assertThrows(OrbV3AssetFailure::class.java) { OrbV3AssetPathResolver.resolveMapPath("unknown") }
  }

  @Test
  fun absoluteTraversalAndRepeatedRootPathsAreRejected() {
    listOf(
      "orb_v3/volume/fluid_color_z00.webp",
      "../volume/fluid_color_z00.webp",
      "volume/../maps/emerald_distribution.webp",
      "/volume/fluid_color_z00.webp",
      "C:/orb_v3/volume/fluid_color_z00.webp",
      "volume\\fluid_color_z00.webp",
      "volume//fluid_color_z00.webp",
      "volume/./fluid_color_z00.webp",
      "volume/non_frozen_asset.webp",
      " volume/fluid_color_z00.webp",
    ).forEach { path ->
      assertThrows("must reject $path", OrbV3AssetFailure::class.java) {
        OrbV3AssetPathResolver.resolveAssetPath(path)
      }
    }
  }

  @Test
  fun manifestSlicePathMustMatchTheDeclaredZIndex() {
    val failure = assertThrows(OrbV3AssetFailure::class.java) {
      OrbV3AssetPathResolver.validateVolumeSlice(0, "volume/fluid_color_z01.webp")
    }
    assertEquals("CORE_VOLUME_SLICE_PATH_MISMATCH", failure.errorCode)
    assertEquals("orb_v3/volume/fluid_color_z00.webp", failure.expectedValue)
    assertEquals("orb_v3/volume/fluid_color_z01.webp", failure.actualValue)
  }

  @Test
  fun encodedAssetIdentityChecksSizeAndShaBeforeDecode() {
    val asset = File(projectRoot(), "app/src/main/assets/orb_v3/volume/fluid_color_z00.webp")
    val bytes = asset.readBytes()
    val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
      .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    OrbWebpAssetLoader.verifyAssetIdentity(
      bytes, "orb_v3/volume/fluid_color_z00.webp", bytes.size.toLong(), sha,
      "CORE_VOLUME_SLICE_SHA_MISMATCH", 0,
    )

    val sizeFailure = assertThrows(OrbV3AssetFailure::class.java) {
      OrbWebpAssetLoader.verifyAssetIdentity(
        bytes, "orb_v3/volume/fluid_color_z00.webp", bytes.size.toLong() + 1, sha,
        "CORE_VOLUME_SLICE_SHA_MISMATCH", 0,
      )
    }
    assertEquals("CORE_VOLUME_SLICE_SIZE_MISMATCH", sizeFailure.errorCode)

    val sliceFailure = assertThrows(OrbV3AssetFailure::class.java) {
      OrbWebpAssetLoader.verifyAssetIdentity(
        bytes, "orb_v3/volume/fluid_color_z00.webp", bytes.size.toLong(), "0".repeat(64),
        "CORE_VOLUME_SLICE_SHA_MISMATCH", 0,
      )
    }
    assertEquals("CORE_VOLUME_SLICE_SHA_MISMATCH", sliceFailure.errorCode)

    val mapFailure = assertThrows(OrbV3AssetFailure::class.java) {
      OrbWebpAssetLoader.verifyAssetIdentity(
        bytes, "orb_v3/optics/caustics.webp", bytes.size.toLong(), "0".repeat(64),
        "CORE_VOLUME_MAP_SHA_MISMATCH", null,
      )
    }
    assertEquals("CORE_VOLUME_MAP_SHA_MISMATCH", mapFailure.errorCode)
  }

  private fun projectRoot(): File {
    var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
    while (!File(dir, "settings.gradle.kts").exists()) {
      dir = dir.parentFile ?: break
    }
    check(File(dir, "settings.gradle.kts").exists()) { "Could not locate project root" }
    return dir
  }
}
