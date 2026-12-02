package com.example.waterworld

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.orb.v3.OrbV3AssetFailure
import com.example.orb.v3.OrbV3AssetManifest
import com.example.orb.v3.OrbV3AssetPathResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.security.MessageDigest
import java.io.File
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WaterWorldAssetStagingIntegrationTest {
  @Test
  fun productionStagingStagesSceneAndAllThirtyFiveV3AssetsFromAssetManager() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val stagedScene = WaterWorldAssetStaging.stageAndLoad(context, forceReextract = true)
    val staged = WaterWorldAssetLoader.stageTransitionAssets(
      stagedScene.rootDir,
      context.assets,
      stagedScene.scene,
    )
    val manifest = OrbV3AssetManifest.loadFromAssets(context.assets)

    assertEquals(56, stagedScene.scene.bindings.size)
    val registeredDrawBindings = stagedScene.scene.bindings.count { binding ->
      staged.fingerprintRegistry.sourceSha256(binding.objectId).matches(Regex("[0-9a-f]{64}"))
    }
    assertEquals(56, registeredDrawBindings)
    assertEquals(32, staged.fingerprintRegistry.coreVolumeSliceSha256.size)
    assertEquals(35, staged.orbV3Validation.entries.size)
    assertEquals(32, staged.orbV3Validation.entries.count { it.sliceIndex != null })
    assertEquals(3, staged.orbV3Validation.entries.count { it.sliceIndex == null })
    assertEquals(3, staged.fingerprintRegistry.textureSha256ByPath.keys.count { it.startsWith("orb_v3/") })
    assertTrue(staged.fingerprintRegistry.registrySha256.matches(Regex("[0-9a-f]{64}")))

    val coreAggregate = MessageDigest.getInstance("SHA-256")
    staged.orbV3Validation.entries.forEach { entry ->
      val bytes = context.assets.open(entry.assetPath).use { it.readBytes() }
      val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
      assertEquals(entry.bytes, bytes.size.toLong())
      assertEquals(entry.sha256, sha)
      if (entry.sliceIndex != null) {
        coreAggregate.update(entry.assetPath.toByteArray(Charsets.UTF_8))
        coreAggregate.update(bytes)
      }
    }
    assertEquals(
      coreAggregate.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) },
      staged.fingerprintRegistry.coreVolumeSourceSha256,
    )
    assertEquals(staged.fingerprintRegistry.coreVolumeSourceSha256, staged.orbV3Validation.coreVolumeAggregateSha256)
    assertEquals(
      (0..31).map(OrbV3AssetPathResolver::resolveVolumeSlicePath),
      manifest.volume.slices.map { OrbV3AssetPathResolver.validateVolumeSlice(it.zIndex, it.path) },
    )
    assertTrue(staged.fingerprintRegistry.textureSha256ByPath.containsKey("orb_v3/maps/emerald_distribution.webp"))
    assertTrue(staged.fingerprintRegistry.textureSha256ByPath.containsKey("orb_v3/optics/caustics.webp"))
    assertTrue(staged.fingerprintRegistry.textureSha256ByPath.containsKey("orb_v3/optics/glass_environment.webp"))
    assertTrue(java.io.File(stagedScene.rootDir, "asset_stage_report.json").isFile)
    assertTrue(java.io.File(stagedScene.rootDir, "orb_v3_asset_validation.json").isFile)
    assertFalse(staged.fingerprintRegistry.coreVolumeSourceSha256.isBlank())
  }

  @Test
  fun stagingFailureReportPreservesStructuredCauseAndActiveGeneration() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val root = File(context.cacheDir, "r1_1_failure_${System.nanoTime()}")
    val failure = OrbV3AssetFailure(
      stage = "ASSET_IDENTITY",
      errorCode = "CORE_VOLUME_SLICE_SHA_MISMATCH",
      assetPath = "orb_v3/volume/fluid_color_z00.webp",
      sliceIndex = 0,
      expectedValue = "a".repeat(64),
      actualValue = "b".repeat(64),
      cause = java.io.IOException("read identity failure"),
    )

    WaterWorldAssetLoader.writeAssetStageFailureReport(root, failure, generation = 17L)
    val stage = JSONObject(File(root, "asset_stage_report.json").readText())
    val validation = JSONObject(File(root, "orb_v3_asset_validation.json").readText())
    val structured = validation.getJSONObject("error")

    assertEquals("FAILED", stage.getString("status"))
    assertEquals("CORE_VOLUME_SLICE_SHA_MISMATCH", stage.getString("errorCode"))
    assertEquals(17L, stage.getLong("generation"))
    assertEquals("orb_v3/volume/fluid_color_z00.webp", stage.getString("assetPath"))
    assertEquals("java.io.IOException: read identity failure", stage.getString("cause"))
    assertEquals(17L, structured.getLong("generation"))
    assertEquals(35, validation.getInt("expectedCount"))
    assertEquals(1, validation.getInt("failedCount"))
  }
}
