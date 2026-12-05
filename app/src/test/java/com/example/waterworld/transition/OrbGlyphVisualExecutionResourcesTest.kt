package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OrbGlyphVisualExecutionResourcesTest {
    @Test
    fun apkResourceLoaderVerifiesHashesContractsAndAllProductionCounts() {
        val resources = OrbGlyphVisualExecutionResources.load(RuntimeEnvironment.getApplication().assets)
        assertEquals(OrbGlyphVisualExecutionResources.EXPECTED_VERSION, resources.resourceVersion)
        assertEquals(64, resources.manifestSha256.length)
        assertTrue(resources.keyframeMs.contentEquals(longArrayOf(0L, 320L, 960L, 1760L, 2560L, 3200L)))
        assertEquals(15, resources.pathsById.size)
        assertEquals(38, resources.bindingsByGroupId.size)
        assertEquals(46, resources.objectBehaviorById.size)
        assertEquals(43, resources.requireForCrucian().size)
        assertEquals(8, resources.materialFields.size)
        assertEquals("CRYSTAL_CYAN_GOLD_R1", resources.materialPreset.profileId)
        assertTrue(resources.materialPreset.parametersAreBounded())
        assertEquals(46, resources.bindingsByGroupId.values.flatMap { it.sourceObjectIds }.distinct().size)
        assertTrue(resources.bindingsByGroupId.values.all { resources.pathsById.containsKey(it.pathId) })
        assertTrue(resources.objectBehaviorById.values.all { behavior ->
            resources.bindingsByGroupId[behavior.sourceGroupId]?.sourceObjectIds?.contains(behavior.objectId) == true
        })
    }

    @Test
    fun malformedHashesVersionsMaskIdentityAndTimelineAreRejected() {
        val payload = "production-resource".toByteArray()
        expectFailure("VISUAL_RESOURCE_SHA_MISMATCH") {
            OrbGlyphVisualExecutionResources.verifySha256("test", payload, "0".repeat(64))
        }
        expectFailure("VISUAL_RESOURCE_VERSION_MISMATCH") {
            OrbGlyphVisualExecutionResources.requireVersion("WATER_WORLD_V21_P0_02_R0")
        }
        expectFailure("VISUAL_SOURCE_MASK_IDENTITY_MISSING") {
            TransitionSourceRegistry.findLiveMaskAnchor(
                sources = listOf(sourceObject(maskIds = emptyList())),
                authoredEntry = floatArrayOf(20f, 20f),
                canvasSize = 1254f,
            )
        }
        expectFailure("VISUAL_SOURCE_MASK_HAS_NO_VALID_INTERIOR_ANCHOR") {
            TransitionSourceRegistry.findLiveMaskAnchor(
                sources = listOf(sourceObject(points = floatArrayOf(22.5f, 22.5f, 0.5f, 0.2f))),
                authoredEntry = floatArrayOf(20f, 20f),
                canvasSize = 1254f,
            )
        }
        expectFailure("VISUAL_RESOURCE_TIMELINE_MISMATCH") {
            OrbGlyphVisualExecutionResources.requireTimeline(longArrayOf(0L, 320L, 961L, 1760L, 2560L, 3200L))
        }
    }

    @Test
    fun capturedMaskAnchorUsesOnlyValidInteriorSamplesFromTheRequestedObject() {
        val source = sourceObject(
            points = floatArrayOf(
                19.5f, 20.5f, 0.5f, 1f, // outside captured bounds; rejected
                20.5f, 20.5f, 0.5f, 0.3f, // alpha below coverage threshold; rejected
                24.5f, 25.5f, 0.5f, 1f, // valid captured point
                30.5f, 30.5f, 0.5f, 1f, // valid but farther from authored entry
            ),
        )
        val selected = TransitionSourceRegistry.findLiveMaskAnchor(
            sources = listOf(source), authoredEntry = floatArrayOf(25f, 26f), canvasSize = 1254f,
        )
        assertEquals(24.5f, selected.x, 0.001f)
        assertEquals(25.5f, selected.y, 0.001f)
        assertNotNull(source.sourceMaskIds.single())
        assertFalse(selected.x == 25f && selected.y == 26f)
    }

    @Test
    fun productionParticleConsumerPreserves38BindingsAndUsesEveryBoundAuthoredPath() {
        val resources = OrbGlyphVisualExecutionResources.load(RuntimeEnvironment.getApplication().assets)
        val groups = resources.bindingsByGroupId.entries.mapIndexed { index, (groupId, binding) ->
            val category = when {
                groupId.startsWith("four_fish:") -> TransitionSourceCategory.FISH
                groupId.startsWith("resident:") -> TransitionSourceCategory.RESIDENT
                else -> TransitionSourceCategory.ORB_CORE
            }
            val authoredPath = resources.pathsById.getValue(binding.pathId)
            val maskObjects = binding.sourceObjectIds.mapIndexed { objectIndex, objectId ->
                val sample = floatArrayOf(
                    authoredPath.entryAnchor[0] + objectIndex * 0.25f,
                    authoredPath.entryAnchor[1] + objectIndex * 0.25f,
                    0.5f,
                    1f,
                )
                TransitionSourceObject(
                    sourceObjectId = objectId,
                    sourceCategory = category,
                    sourceGroupId = groupId,
                    sourceSegmentId = objectId.takeIf { category == TransitionSourceCategory.RESIDENT },
                    sourceMaskIds = listOf("captured:$objectId"),
                    maskType = "LIVE_GPU_CAPTURE_MASK",
                    sourcePoints = sample,
                    coveragePixelCount = 100L,
                    bounds = TransitionMaskBounds(sample[0].toInt(), sample[1].toInt(), sample[0].toInt(), sample[1].toInt()),
                    sourceTransform = List(16) { if (it % 5 == 0) 1f else 0f },
                    sourceTextureSha256 = null,
                    deterministicSeed = 10_000L + index * 100L + objectIndex,
                    renderOrder = index * 100 + objectIndex,
                )
            }.toMutableList()
            if (groupId == "orb_core:water") repeat(32) { slice ->
                val point = floatArrayOf(620f + slice, 620f + slice, (slice + 0.5f) / 32f, 0.8f)
                maskObjects += TransitionSourceObject(
                    sourceObjectId = "CoreVolume3D", sourceCategory = TransitionSourceCategory.CORE_VOLUME,
                    sourceGroupId = groupId, sourceSegmentId = null,
                    sourceMaskIds = listOf("core-volume-slice-$slice"), maskType = "CORE_VOLUME_DENSITY_SLICE",
                    sourcePoints = point, coveragePixelCount = 100L,
                    bounds = TransitionMaskBounds(point[0].toInt(), point[1].toInt(), point[0].toInt(), point[1].toInt()),
                    sourceTransform = List(16) { if (it % 5 == 0) 1f else 0f }, sourceTextureSha256 = null,
                    deterministicSeed = 50_000L + slice, sliceIndex = slice,
                )
            }
            val first = maskObjects.first()
            TransitionSourceGroup(
                spec = TransitionSourceGroupSpec(
                    particleGroupId = groupId,
                    sourceObjectId = binding.sourceObjectIds.first(),
                    deterministicSeed = 10_000L + index,
                    category = category,
                    sourceObjectIds = binding.sourceObjectIds,
                ),
                sourcePoints = first.sourcePoints,
                coveragePixelCount = 100L,
                bounds = first.bounds,
                sourceTransform = first.sourceTransform,
                sourceTextureSha256 = null,
                sourceColor = floatArrayOf(0.22f, 0.48f, 0.69f),
                maskType = "LIVE_GPU_CAPTURE_MASK",
                segmentIds = binding.sourceObjectIds.filter { category == TransitionSourceCategory.RESIDENT },
                volumeSliceCounts = if (groupId == "orb_core:water") IntArray(32) { 1 } else IntArray(0),
                objectSources = maskObjects,
            )
        }
        val samples = FloatArray(400) { index -> (index % 20) / 19f }
        val target = OrbGlyphParticleData.computeTargetRect(627f, 627f, 400f, 1254f, 0.5f)
        val first = TransitionSourceRegistry.buildParticleBuffer(groups, samples, samples, 41L, targetRect = target, visualResources = resources)
        val second = TransitionSourceRegistry.buildParticleBuffer(groups, samples, samples, 99L, targetRect = target, visualResources = resources)

        assertEquals(38, first.streams.size)
        val boundPathIds = resources.bindingsByGroupId.values.map { it.pathId }.toSet()
        assertEquals(boundPathIds, first.streams.mapNotNull { it.authoredPathId }.toSet())
        assertEquals(14, boundPathIds.size) // GOLD_FLOW_03 has no frozen source-group binding.
        assertTrue(boundPathIds.all { pathId -> resources.pathsById.getValue(pathId).phaseVisibility.last() > 0f })
        assertTrue(first.streams.all { stream ->
            stream.authoredCenterlinePx.size == stream.authoredWidthProfilePx.size * 2 &&
                stream.authoredOpacityProfile.size == stream.authoredWidthProfilePx.size &&
                stream.authoredColorProfile.size == stream.authoredWidthProfilePx.size * 3 &&
                stream.authoredPhaseVisibility.size == 6 &&
                stream.sourcePositionX in 0f..1254f && stream.sourcePositionY in 0f..1254f
        })
        assertEquals(46, first.objectDissolves.size)
        assertTrue(first.objectDissolves.all { dissolve ->
            resources.objectBehaviorById.containsKey(dissolve.sourceObjectId) &&
                dissolve.dissolveDurationMs > 0f && dissolve.residualVisibility in 0f..1f
        })
        assertEquals(first.streams.map { it.authoredCenterlinePx.toList() }, second.streams.map { it.authoredCenterlinePx.toList() })
        assertEquals(32768, first.particleCount)
    }

    @Test
    fun crucianMaskMapsEveryInkPixelToContinuousAuthoredStrokeProgress() {
        val assets = RuntimeEnvironment.getApplication().assets
        val resources = OrbGlyphVisualExecutionResources.load(assets)
        val mask = OrbGlyphTextMaskFactory.createMask("鲫鱼", assets, resources.requireForCrucian())
        try {
            val progress = checkNotNull(mask.glyphStrokeProgress)
            assertEquals(mask.width * mask.height, progress.size)
            val values = mask.glyphAlphaMask.indices.filter {
                (mask.glyphAlphaMask[it].toInt() and 0xff) >= OrbGlyphTextMaskFactory.ALPHA_SAMPLE_THRESHOLD
            }.map { progress[it].toInt() and 0xff }
            assertTrue(values.isNotEmpty())
            assertTrue(values.all { it < 255 })
            assertTrue(values.min() <= 4)
            assertTrue(values.max() >= 240)
            assertTrue(values.distinct().size > 100)
        } finally {
            mask.recycle()
        }
    }

    @Test
    fun allFifteenCatalogSpeciesProduceCoverageVerifiedGlyphMasks() {
        val assets = RuntimeEnvironment.getApplication().assets
        assertEquals(15, DemoSpeciesCatalog.SPECIES.size)
        DemoSpeciesCatalog.SPECIES.forEach { species ->
            val mask = OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets)
            try {
                assertEquals("${species.speciesKey}: coverage", "FULL", mask.glyphCoverageStatus)
                assertEquals("${species.speciesKey}: codepoints", species.displayNameZh.toSet().size, mask.glyphCodepoints.size)
                assertTrue("${species.speciesKey}: empty glyph", mask.glyphAlphaMask.any {
                    (it.toInt() and 0xff) >= OrbGlyphTextMaskFactory.ALPHA_SAMPLE_THRESHOLD
                })
                assertTrue("${species.speciesKey}: invalid SDF", mask.glyphSdf.size == mask.width * mask.height)
                assertEquals("${species.speciesKey}: missing verified font hash", mask.glyphFontMapping.values.toSet(), mask.glyphFontSha256.keys)
                assertTrue("${species.speciesKey}: invalid bounds", mask.glyphBounds.width() > 0 && mask.glyphBounds.height() > 0)
            } finally {
                mask.recycle()
            }
        }
    }

    private fun sourceObject(
        points: FloatArray = floatArrayOf(25.5f, 26.5f, 0.5f, 1f),
        maskIds: List<String> = listOf("captured-mask:object-7"),
    ) = TransitionSourceObject(
        sourceObjectId = "object-7",
        sourceCategory = TransitionSourceCategory.FISH,
        sourceGroupId = "fish:object-7",
        sourceSegmentId = null,
        sourceMaskIds = maskIds,
        maskType = "GPU_CAPTURE",
        sourcePoints = points,
        coveragePixelCount = 1L,
        bounds = TransitionMaskBounds(20, 20, 29, 29),
        sourceTransform = emptyList(),
        sourceTextureSha256 = null,
        deterministicSeed = 1L,
    )

    private fun expectFailure(messagePart: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected failure containing $messagePart")
        } catch (error: IllegalArgumentException) {
            assertTrue("${error.message} should contain $messagePart", error.message.orEmpty().contains(messagePart))
        } catch (error: IllegalStateException) {
            assertTrue("${error.message} should contain $messagePart", error.message.orEmpty().contains(messagePart))
        }
    }
}

private fun VisualCrystalMaterialPreset.parametersAreBounded(): Boolean =
    baseColor.size == 3 && crystalColor.size == 3 && highlightDirection.size == 3 &&
        interiorOpacity in 0f..1f && highlightStrength in 0f..1f && reflectionStrength in 0f..1f &&
        glowStrength in 0f..1f && edgeGoldWeight in 0f..1f && luminanceLimit in 0.1f..1f
