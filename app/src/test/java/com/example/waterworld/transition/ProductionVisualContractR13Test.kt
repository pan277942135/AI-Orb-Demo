package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProductionVisualContractR13Test {
    @Test
    fun packagedResourcesReproduceTheLegacyValidatorSphereBackConflict() {
        val assets = RuntimeEnvironment.getApplication().assets
        val resources = OrbGlyphVisualExecutionResources.load(assets)
        val groups = ProductionVisualContractFixtures.buildSourceGroups(assets, resources)
        val capture = ProductionVisualContractFixtures.buildCaptureBundle(groups)
        val species = DemoSpeciesCatalog.SPECIES.first { it.speciesKey == "redfin_culter" }
        val glyph = OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets)
        try {
            val data = ProductionVisualContractFixtures.buildParticleData(resources, groups, glyph, 8103L)
            val failure = runCatching {
                TransitionParticleLineageValidator.validate(capture, data)
            }.exceptionOrNull()

            assertNotNull(failure)
            assertEquals(
                "SOURCE_LINEAGE_VALIDATION_FAILED:dissolveTrack:sphere_back",
                failure?.message,
            )
            assertEquals(224f, resources.objectBehaviorById.getValue("sphere_back").releaseStartMs, 0f)
            assertEquals(696f,
                resources.objectBehaviorById.getValue("sphere_back").let { it.releaseEndMs - it.releaseStartMs },
                0f,
            )
        } finally {
            glyph.recycle()
        }
    }

    @Test
    fun productionContractValidatesParticleLineageAndReadyCpuPayloadForAllFifteenSpecies() {
        val assets = RuntimeEnvironment.getApplication().assets
        val resources = OrbGlyphVisualExecutionResources.load(assets)
        val groups = ProductionVisualContractFixtures.buildSourceGroups(assets, resources)
        val capture = ProductionVisualContractFixtures.buildCaptureBundle(groups)
        val receipts = ArrayList<TransitionParticleLineageValidator.Receipt>(DemoSpeciesCatalog.SPECIES.size)
        var redfinData: TransitionParticleBufferData? = null
        var redfinGlyphReceipt: TransitionGlyphReadyReceipt? = null

        DemoSpeciesCatalog.SPECIES.forEach { species ->
            val authoredStrokes = if (species.speciesKey == "crucian_carp") resources.requireForCrucian() else null
            val glyph = OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets, authoredStrokes)
            try {
                val data = ProductionVisualContractFixtures.buildParticleData(
                    resources, groups, glyph, 8103L + species.speciesKey.hashCode(),
                )
                val receipt = TransitionParticleLineageValidator.validate(
                    sources = capture,
                    data = data,
                    visualResources = resources,
                    attemptId = "r1.3-${species.speciesKey}",
                )
                assertEquals("${species.speciesKey}: particles", 32768, receipt.particleCount)
                assertEquals("${species.speciesKey}: objects", 46, receipt.sourceObjectCount)
                assertEquals("${species.speciesKey}: groups", 38, receipt.sourceGroupCount)
                assertEquals("${species.speciesKey}: slices", 32, receipt.volumeSliceCount)
                assertEquals("${species.speciesKey}: streams", 38, receipt.energyStreamCount)
                assertEquals(resources.resourceVersion, receipt.contractVersion)
                assertEquals(resources.manifestSha256, receipt.resourceManifestSha256)

                val glyphReceipt = TransitionGlyphReadyReceipt(
                    width = glyph.width,
                    height = glyph.height,
                    coverageStatus = glyph.glyphCoverageStatus,
                    fontSha256ByName = glyph.glyphFontSha256,
                    glyphMaskIdentitySha256 = glyph.identitySha256(),
                )
                assertTrue(
                    "${species.speciesKey}: ReadyBundle CPU payload",
                    TransitionReadyBundleCpuContract.isValid(capture, glyphReceipt, data, receipt, resources),
                )
                assertFalse(
                    "${species.speciesKey}: current visual resources are mandatory",
                    TransitionReadyBundleCpuContract.isValid(capture, glyphReceipt, data, receipt, null),
                )
                receipts += receipt
                if (species.speciesKey == "redfin_culter") {
                    redfinData = data
                    redfinGlyphReceipt = glyphReceipt
                }
            } finally {
                glyph.recycle()
            }
        }
        assertEquals(15, receipts.size)

        val canonicalData = checkNotNull(redfinData)
        val canonicalGlyphReceipt = checkNotNull(redfinGlyphReceipt)
        fun expectContractFailure(code: String, data: TransitionParticleBufferData = canonicalData) {
            val failure = runCatching {
                TransitionParticleLineageValidator.validate(
                    sources = capture, data = data, visualResources = resources, attemptId = "negative-r1.3",
                )
            }.exceptionOrNull()
            assertTrue("expected $code but got ${failure?.message}", failure is TransitionParticleLineageValidationException)
            val diagnostic = (failure as TransitionParticleLineageValidationException).diagnostics
            assertEquals("TransitionParticleLineageValidator", diagnostic["validatorName"])
            assertEquals(code, diagnostic["failureCode"])
            assertEquals(resources.resourceVersion, diagnostic["contractVersion"])
            assertEquals("negative-r1.3", diagnostic["attemptId"])
            assertTrue((diagnostic["sourceResourceSha256"] as? String).orEmpty().matches(Regex("[0-9a-f]{64}")))
            assertTrue(diagnostic.containsKey("failedField"))
            assertTrue(diagnostic.containsKey("expectedValue"))
            assertTrue(diagnostic.containsKey("actualValue"))
        }

        val dissolveIndex = canonicalData.objectDissolves.indexOfFirst { it.sourceObjectId == "sphere_back" }
        assertTrue(dissolveIndex >= 0)
        val validDissolve = canonicalData.objectDissolves[dissolveIndex]
        expectContractFailure(
            "DISSOLVE_TRACK_CONTRACT_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(releaseStartMs = validDissolve.releaseStartMs + 1f)
            }),
        )
        expectContractFailure(
            "DISSOLVE_TRACK_CONTRACT_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(dissolveDurationMs = -1f)
            }),
        )
        expectContractFailure(
            "DISSOLVE_TRACK_CONTRACT_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(releaseStartMs = 3201f, dissolveDurationMs = 1f)
            }),
        )
        expectContractFailure(
            "DISSOLVE_TRACK_CONTRACT_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(releaseStartMs = Float.NaN)
            }),
        )
        expectContractFailure(
            "DISSOLVE_TRACK_CONTRACT_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(dissolveDurationMs = Float.POSITIVE_INFINITY)
            }),
        )
        expectContractFailure(
            "DISSOLVE_TRACK_OBJECT_SET_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(sourceObjectId = "unknown-object")
            }),
        )
        expectContractFailure(
            "DISSOLVE_TRACK_IDENTITY_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(sourceMaskId = "wrong-mask")
            }),
        )
        expectContractFailure(
            "DISSOLVE_TRACK_IDENTITY_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(renderOrder = validDissolve.renderOrder + 1)
            }),
        )
        expectContractFailure(
            "DISSOLVE_TRACK_CONTRACT_MISMATCH",
            canonicalData.copy(objectDissolves = canonicalData.objectDissolves.toMutableList().also {
                it[dissolveIndex] = validDissolve.copy(frontDirectionY = validDissolve.frontDirectionY + 0.25f)
            }),
        )
        val streamIndex = canonicalData.streams.indexOfFirst { it.sourceGroupId == "orb_core:sphere_back" }
        assertTrue(streamIndex >= 0)
        expectContractFailure(
            "ENERGY_STREAM_CONTRACT_MISMATCH",
            canonicalData.copy(streams = canonicalData.streams.toMutableList().also {
                it[streamIndex] = it[streamIndex].copy(releaseStartMs = it[streamIndex].releaseStartMs + 1f)
            }),
        )
        expectContractFailure(
            "ENERGY_STREAM_CONTRACT_MISMATCH",
            canonicalData.copy(streams = canonicalData.streams.toMutableList().also {
                it[streamIndex] = it[streamIndex].copy(authoredPathId = "unknown-path")
            }),
        )
        val duplicateObjectTracks = canonicalData.objectDissolves.toMutableList().also {
            it[it.lastIndex] = it.first()
        }
        assertTrue(runCatching {
            TransitionParticleLineageValidator.validate(capture, canonicalData.copy(objectDissolves = duplicateObjectTracks), visualResources = resources)
        }.isFailure)
        val missingCaptureObject = capture.copy(dissolveObjectIds = capture.dissolveObjectIds.dropLast(1))
        val missingObjectError = runCatching {
            TransitionParticleLineageValidator.validate(missingCaptureObject, canonicalData, visualResources = resources)
        }.exceptionOrNull()
        assertTrue(missingObjectError is TransitionParticleLineageValidationException)
        assertEquals("DISSOLVE_TRACK_OBJECT_SET_MISMATCH", (missingObjectError as TransitionParticleLineageValidationException).diagnostics["failureCode"])

        val badGroup = capture.groups.toMutableList().also { rows ->
            val index = rows.indexOfFirst { it.spec.particleGroupId == "orb_core:sphere_back" }
            rows[index] = rows[index].copy(spec = rows[index].spec.copy(particleGroupId = "orb_core:wrong"))
        }
        val badGroupError = runCatching {
            TransitionParticleLineageValidator.validate(capture.copy(groups = badGroup), canonicalData, visualResources = resources)
        }.exceptionOrNull()
        assertTrue(badGroupError is TransitionParticleLineageValidationException)

        val wrongMaskRows = capture.masks.map { row ->
            if (row.optString("captureId") == validDissolve.sourceMaskId) {
                JSONObject(row.toString()).put("sourceObjectId", "wrong-object")
            } else row
        }
        val wrongMaskError = runCatching {
            TransitionParticleLineageValidator.validate(capture.copy(masks = wrongMaskRows), canonicalData, visualResources = resources)
        }.exceptionOrNull()
        assertTrue(wrongMaskError is TransitionParticleLineageValidationException)
        assertEquals("SOURCE_MASK_CONTRACT_MISMATCH", (wrongMaskError as TransitionParticleLineageValidationException).diagnostics["failureCode"])

        assertFalse(
            TransitionReadyBundleCpuContract.isValid(
                capture, canonicalGlyphReceipt, canonicalData, receipts.first(), null,
            ),
        )
    }
}
