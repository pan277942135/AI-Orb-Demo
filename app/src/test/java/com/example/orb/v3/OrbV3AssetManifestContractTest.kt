package com.example.orb.v3

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OrbV3AssetManifestContractTest {
  private fun manifestJson(): JSONObject {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val text = context.assets.open(OrbV3AssetManifest.MANIFEST_ASSET_PATH).bufferedReader().use { it.readText() }
    return JSONObject(text)
  }

  private fun assertManifestFailure(expectedCode: String, root: JSONObject) {
    val failure = assertThrows(OrbV3AssetFailure::class.java) {
      OrbV3AssetManifest.parseJson(root.toString())
    }
    assertEquals(expectedCode, failure.errorCode)
  }

  @Test
  fun frozenManifestParsesOnlyWhenAllSchemaAndOrderingContractsMatch() {
    val manifest = OrbV3AssetManifest.parseJson(manifestJson().toString())
    assertEquals(32, manifest.volume.sliceCount)
    assertEquals((0..31).toList(), manifest.volume.slices.map { it.zIndex })
    assertEquals(3, manifest.maps.size)
    assertEquals(35, manifest.totalWebpFiles)
  }

  @Test
  fun missingFirstOrLastSliceIsRejectedWithCountFailure() {
    listOf(0, 31).forEach { missingIndex ->
      val root = manifestJson()
      root.getJSONObject("volume").getJSONArray("slices").remove(missingIndex)
      assertManifestFailure("MANIFEST_SLICE_COUNT_MISMATCH", root)
    }
  }

  @Test
  fun duplicateOrReorderedSliceIndexIsRejected() {
    val duplicate = manifestJson()
    duplicate.getJSONObject("volume").getJSONArray("slices")
      .getJSONObject(1).put("zIndex", 0)
    assertManifestFailure("MANIFEST_SLICE_INDEX_INVALID", duplicate)

    val reordered = manifestJson()
    val slices = reordered.getJSONObject("volume").getJSONArray("slices")
    val first = slices.getJSONObject(0)
    val second = slices.getJSONObject(1)
    slices.put(0, second)
    slices.put(1, first)
    assertManifestFailure("MANIFEST_SLICE_INDEX_INVALID", reordered)
  }

  @Test
  fun duplicatePrefixAndWrongRelativePathAreRejected() {
    val prefixed = manifestJson()
    prefixed.getJSONObject("volume").getJSONArray("slices")
      .getJSONObject(0).put("path", "orb_v3/volume/fluid_color_z00.webp")
    assertManifestFailure("CORE_VOLUME_SLICE_PATH_MISMATCH", prefixed)

    val wrong = manifestJson()
    wrong.getJSONObject("volume").getJSONArray("slices")
      .getJSONObject(0).put("path", "volume/fluid_color_z01.webp")
    assertManifestFailure("CORE_VOLUME_SLICE_PATH_MISMATCH", wrong)
  }

  @Test
  fun missingMapAndUnsupportedSchemaAreRejected() {
    val missingMap = manifestJson()
    missingMap.getJSONArray("maps").remove(2)
    assertManifestFailure("MANIFEST_SCHEMA_INVALID", missingMap)

    val unsupported = manifestJson().put("schemaVersion", "future")
    assertManifestFailure("MANIFEST_SCHEMA_INVALID", unsupported)
  }
}
