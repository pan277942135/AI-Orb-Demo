package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import com.example.waterworld.WaterWorldRenderGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

class TransitionAssetFingerprintRegistryTest {
    @Test
    fun missingBoundarySlicesDuplicateIndexAndWrongOrderAreClassified() {
        fun sources(indices: List<Int> = (0..31).toList()) = indices.map { index ->
            val path = "orb_v3/volume/fluid_color_z%02d.webp".format(index)
            TransitionAssetFingerprintRegistry.CoreVolumeSliceSource(index, path, sha256("slice-$index".toByteArray()))
        }
        listOf((1..31).toList(), (0..30).toList()).forEach { missing ->
            try {
                TransitionAssetFingerprintRegistry.stageCoreVolume(sources(missing)) { error("no bytes expected") }
                fail("Missing z00/z31 must be rejected")
            } catch (failure: com.example.orb.v3.OrbV3AssetFailure) {
                assertEquals("MANIFEST_SLICE_COUNT_MISMATCH", failure.errorCode)
            }
        }
        try {
            TransitionAssetFingerprintRegistry.stageCoreVolume(sources((0..30).toList() + 30)) { error("no bytes expected") }
            fail("Duplicate z index must be rejected")
        } catch (failure: com.example.orb.v3.OrbV3AssetFailure) {
            assertEquals("MANIFEST_SLICE_INDEX_INVALID", failure.errorCode)
        }
        try {
            TransitionAssetFingerprintRegistry.stageCoreVolume(sources(listOf(1, 0) + (2..31).toList())) { error("no bytes expected") }
            fail("Out-of-order z index must be rejected")
        } catch (failure: com.example.orb.v3.OrbV3AssetFailure) {
            assertEquals("MANIFEST_SLICE_INDEX_INVALID", failure.errorCode)
        }
    }

    @Test
    fun registryPathFailureRecordsExpectedAndActualPaths() {
        val all = (0..31).map { index ->
            val expected = "orb_v3/volume/fluid_color_z%02d.webp".format(index)
            val path = if (index == 0) "orb_v3/orb_v3/volume/fluid_color_z00.webp" else expected
            TransitionAssetFingerprintRegistry.CoreVolumeSliceSource(index, path, "0".repeat(64))
        }
        try {
            TransitionAssetFingerprintRegistry.stageCoreVolume(all) { error("must reject before opening") }
            fail("Repeated root prefix must be rejected")
        } catch (failure: com.example.orb.v3.OrbV3AssetFailure) {
            assertEquals("CORE_VOLUME_SLICE_PATH_MISMATCH", failure.errorCode)
            assertEquals("orb_v3/volume/fluid_color_z00.webp", failure.expectedValue)
            assertEquals("orb_v3/orb_v3/volume/fluid_color_z00.webp", failure.actualValue)
        }
    }

    @Test
    fun sharedMeshPathUsesOneStageRead() {
        var readCount = 0
        val staged = TransitionAssetStageCache { path ->
            readCount++
            "bytes:$path"
        }
        assertEquals("bytes:shared_mesh.json", staged.get("shared_mesh.json"))
        assertEquals("bytes:shared_mesh.json", staged.get("shared_mesh.json"))
        assertEquals(1, readCount)
        assertEquals(1, staged.loadCount)
    }

    @Test
    fun coreVolumeFingerprintsRead32SourcesOnceAndPreserveLegacyAggregateDigest() {
        val payloads = (0..31).associate { index ->
            "orb_v3/volume/fluid_color_z%02d.webp".format(index) to "slice-$index".toByteArray()
        }
        val readCounts = mutableMapOf<String, Int>()
        val sources = payloads.map { (path, bytes) ->
            val index = path.substringAfterLast("z").substringBefore(".").toInt()
            TransitionAssetFingerprintRegistry.CoreVolumeSliceSource(index, path, sha256(bytes))
        }.sortedBy { it.index }
        val staged = TransitionAssetFingerprintRegistry.stageCoreVolume(sources) { path ->
            readCounts[path] = (readCounts[path] ?: 0) + 1
            ByteArrayInputStream(checkNotNull(payloads[path]))
        }
        val legacy = MessageDigest.getInstance("SHA-256")
        sources.forEach { source ->
            legacy.update(source.path.toByteArray(Charsets.UTF_8))
            legacy.update(checkNotNull(payloads[source.path]))
        }
        assertEquals(32, staged.sliceSha256.size)
        assertEquals(32, readCounts.size)
        assertTrue(readCounts.values.all { it == 1 })
        assertEquals(legacy.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }, staged.aggregateSha256)
    }

    @Test
    fun mismatchedVolumeSliceFingerprintFailsDuringStaging() {
        val payloads = (0..31).associate { index ->
            "orb_v3/volume/fluid_color_z%02d.webp".format(index) to "slice-$index".toByteArray()
        }
        val sources = payloads.map { (path, bytes) ->
            val index = path.substringAfterLast("z").substringBefore(".").toInt()
            val expected = if (index == 7) "0".repeat(64) else sha256(bytes)
            TransitionAssetFingerprintRegistry.CoreVolumeSliceSource(index, path, expected)
        }
        val readCounts = mutableMapOf<String, Int>()
        try {
            TransitionAssetFingerprintRegistry.stageCoreVolume(sources) { path ->
                readCounts[path] = (readCounts[path] ?: 0) + 1
                ByteArrayInputStream(checkNotNull(payloads[path]))
            }
            fail("A mismatched frozen slice fingerprint must fail staging")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected is com.example.orb.v3.OrbV3AssetFailure)
            val failure = expected as com.example.orb.v3.OrbV3AssetFailure
            assertEquals("CORE_VOLUME_SLICE_SHA_MISMATCH", failure.errorCode)
            assertEquals(7, failure.sliceIndex)
            assertEquals("orb_v3/volume/fluid_color_z07.webp", failure.assetPath)
        }
        assertEquals(8, readCounts.size)
        assertTrue(readCounts.values.all { it == 1 })
    }

    @Test
    fun all82CaptureFingerprintLookupsResolveFromTheFrozenRegistry() {
        val objectIds = (0 until 56).map { "binding_$it" }
        val meshHashes = objectIds.associateWith { "%064x".format(it.hashCode().toLong().and(0xffffffffL)) }
        val sliceHashes = List(32) { index -> "%064x".format(index.toLong() + 1L) }
        val aggregate = "a".repeat(64)
        val registry = TransitionAssetFingerprintRegistry.staged(meshHashes, sliceHashes, aggregate)
        var lookupCount = 0
        val requests = (0 until 50).map { index ->
            TransitionMaskCaptureRequest(
                objectId = objectIds[index], passId = WaterWorldRenderGraph.PassId.BACKGROUND,
                snapshot = WaterWorldDynamicFrameSnapshot.staticZero(),
                maskType = TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
                threshold = 0f, outputPath = File("/tmp/capture-$index.png"), captureId = "capture-$index",
            )
        } + (0 until 32).map { index ->
            TransitionMaskCaptureRequest(
                objectId = TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID,
                passId = WaterWorldRenderGraph.PassId.WATER_INTERIOR,
                snapshot = WaterWorldDynamicFrameSnapshot.staticZero(),
                maskType = TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE,
                threshold = 0f, outputPath = File("/tmp/slice-$index.png"), captureId = "slice-$index",
                expectedWidth = 256, expectedHeight = 256, sliceIndex = index,
            )
        }
        requests.forEach { request ->
            val sha = registry.sourceSha256ForCapture(request)
            assertTrue(sha.matches(Regex("[0-9a-f]{64}")))
            lookupCount++
            if (request.objectId == TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID) assertEquals(aggregate, sha)
        }
        assertEquals(82, requests.size)
        assertEquals(82, lookupCount)
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
