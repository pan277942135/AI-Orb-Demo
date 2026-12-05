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
                sources = listOf(sourceObject(points = floatArrayOf(22.5f, 22.5f, 0.5f, 0f))),
                authoredEntry = floatArrayOf(20f, 20f),
                canvasSize = 1254f,
            )
        }
        expectFailure("VISUAL_SOURCE_MASK_HAS_NO_VALID_INTERIOR_ANCHOR") {
            TransitionSourceRegistry.findLiveMaskAnchor(
                sources = listOf(sourceObject(points = FloatArray(0))),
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
                20.5f, 20.5f, 0.5f, 0.3f, // real nonzero sample, but below the preferred intensity
                24.5f, 25.5f, 0.5f, 1f, // valid captured point; high intensity is preferred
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
    fun allFiveProductionMaskSemanticsAcceptRealPositiveSub128Samples() {
        val density = 123f / 255f
        val base = floatArrayOf(25.5f, 26.5f, 0.5f, density)
        val validSources = listOf(
            sourceObject(points = base).copy(
                sourceCategory = TransitionSourceCategory.ORB_CORE,
                sourceGroupId = "orb_core:sphere_back", sourceObjectId = "sphere_back",
                sourceMaskIds = listOf("source-sphere_back-CONTRIBUTION_MASK"), maskType = "CONTRIBUTION_MASK",
            ),
            sourceObject(points = base).copy(
                sourceCategory = TransitionSourceCategory.ORB_CORE,
                sourceGroupId = "orb_core:light", sourceObjectId = "light",
                sourceMaskIds = listOf("source-light-PROJECTED_COVERAGE_MASK"), maskType = "PROJECTED_COVERAGE_MASK",
            ),
            sourceObject(points = base).copy(
                sourceCategory = TransitionSourceCategory.FISH,
                sourceMaskIds = listOf("source-object-7-alpha"), maskType = "SOURCE_ALPHA_MASK",
            ),
            sourceObject(points = base).copy(
                sourceCategory = TransitionSourceCategory.RESIDENT,
                sourceGroupId = "resident:leaf", sourceObjectId = "leaf_01", sourceSegmentId = "leaf_01",
                sourceMaskIds = listOf("segment-leaf_01"), maskType = "RESIDENT_SEGMENT_MASK",
            ),
            sourceObject(points = floatArrayOf(25.5f, 26.5f, 0.5f / 32f, density)).copy(
                sourceCategory = TransitionSourceCategory.CORE_VOLUME,
                sourceGroupId = "orb_core:water", sourceObjectId = "CoreVolume3D", sourceSegmentId = null,
                sourceMaskIds = listOf("core-volume-z00"), maskType = "CORE_VOLUME_DENSITY_SLICE",
                sliceIndex = 0, coordinateSpace = TransitionSourceRegistry.MAPPED_VOLUME_COORDINATE_SPACE,
            ),
        )
        validSources.forEach { source ->
            val anchor = TransitionSourceRegistry.findLiveMaskAnchor(
                listOf(source), floatArrayOf(25f, 26f), 1254f,
            )
            assertEquals(source.sourcePoints[0], anchor.x, 0f)
            assertEquals(source.sourcePoints[1], anchor.y, 0f)
        }
    }

    @Test
    fun capturedMaskFailuresIncludeIdentitySpaceAndSampleDiagnostics() {
        val lowSample = sourceObject(points = floatArrayOf(25.5f, 26.5f, 0.5f, 123f / 255f))
        val wrongIdentity = lowSample.copy(sourceMaskIds = listOf("source-other-PROJECTED_COVERAGE_MASK"))
        val identityFailure = expectAnchorFailure(wrongIdentity)
        assertEquals("SOURCE_OBJECT_MASK_TYPE_IDENTITY_MISMATCH", identityFailure.diagnostics["rejectionReason"])
        assertEquals("object-7", identityFailure.diagnostics["sourceObjectId"])
        assertEquals("PROJECTED_COVERAGE_MASK", identityFailure.diagnostics["maskType"])
        assertEquals(1, identityFailure.diagnostics["sourceSampleCount"])
        assertEquals(1, identityFailure.diagnostics["nonzeroSampleCount"])
        assertEquals(0, identityFailure.diagnostics["highIntensitySampleCount"])
        assertEquals(123f, identityFailure.diagnostics["maxSampleIntensity"] as Float, 0.001f)
        assertEquals("SCENE_CANVAS_TOP_LEFT_PIXELS", identityFailure.diagnostics["coordinateSpace"])
        assertTrue(identityFailure.diagnostics.containsKey("sourceBounds"))

        val outsideBounds = lowSample.copy(sourcePoints = floatArrayOf(35.5f, 26.5f, 0.5f, 1f))
        val coordinateFailure = expectAnchorFailure(outsideBounds)
        assertEquals("SAMPLE_COORDINATE_OUTSIDE_SOURCE_BOUNDS:object-7:0", coordinateFailure.diagnostics["rejectionReason"])

        val wrongType = lowSample.copy(maskType = "SOURCE_ALPHA_MASK")
        assertEquals(
            "SOURCE_OBJECT_MASK_TYPE_IDENTITY_MISMATCH",
            expectAnchorFailure(wrongType).diagnostics["rejectionReason"],
        )

        val nonFinite = lowSample.copy(sourcePoints = floatArrayOf(Float.NaN, 26.5f, 0.5f, 1f))
        assertEquals("NON_FINITE_CAPTURE_SAMPLE:object-7:0", expectAnchorFailure(nonFinite).diagnostics["rejectionReason"])

        val outsideScene = lowSample.copy(
            sourcePoints = floatArrayOf(1254.5f, 26.5f, 0.5f, 1f),
            bounds = TransitionMaskBounds(1253, 26, 1253, 26),
        )
        assertEquals(
            "SAMPLE_COORDINATE_OUT_OF_SCENE_BOUNDS:object-7:0",
            expectAnchorFailure(outsideScene).diagnostics["rejectionReason"],
        )
    }

    @Test
    fun thirtyTwoVolumeSlicesKeepSceneCoordinatesAndDistinctSpatialDensity() {
        val slices = (0 until 32).map { slice ->
            val x = 500.5f + slice
            val y = 600.5f + slice
            val z = (slice + 0.5f) / 32f
            val pixelX = x.toInt()
            val pixelY = y.toInt()
            val source = sourceObject(points = floatArrayOf(x, y, z, if (slice % 2 == 0) 0.25f else 0.75f)).copy(
                sourceObjectId = "CoreVolume3D",
                sourceGroupId = "orb_core:water",
                sourceCategory = TransitionSourceCategory.CORE_VOLUME,
                sourceSegmentId = null,
                sourceMaskIds = listOf("core-volume-z${slice.toString().padStart(2, '0')}"),
                maskType = "CORE_VOLUME_DENSITY_SLICE",
                bounds = TransitionMaskBounds(pixelX, pixelY, pixelX, pixelY),
                sliceIndex = slice,
                coordinateSpace = TransitionSourceRegistry.MAPPED_VOLUME_COORDINATE_SPACE,
            )
            val anchor = TransitionSourceRegistry.findLiveMaskAnchor(listOf(source), floatArrayOf(x, y), 1254f)
            assertEquals(x, anchor.x, 0f)
            assertEquals(y, anchor.y, 0f)
            source
        }
        assertEquals(32, slices.map { it.sliceIndex }.distinct().size)
        assertEquals(32, slices.map { it.sourceMaskIds.single() }.distinct().size)
        assertTrue(slices.map { it.sourcePoints[3] }.distinct().size == 2)

        val wrongZ = slices.first().copy(sourcePoints = slices.first().sourcePoints.copyOf().also { it[2] = 0.75f })
        assertEquals(
            "CORE_VOLUME_SLICE_COORDINATE_MISMATCH:CoreVolume3D:0:0.75",
            expectAnchorFailure(wrongZ).diagnostics["rejectionReason"],
        )
        val localSpace = slices.first().copy(coordinateSpace = TransitionSourceRegistry.SCENE_CANVAS_COORDINATE_SPACE)
        assertTrue(expectAnchorFailure(localSpace).diagnostics["rejectionReason"].toString().startsWith("SOURCE_COORDINATE_SPACE_MISMATCH"))
    }

    @Test
    fun analyzeMaskKeepsCoverageStatisticsIndependentFromContributionAnchors() {
        val analysis = TransitionSourceRegistry.analyzeMask(
            pixelsTopLeft = byteArrayOf(123.toByte(), 0, 255.toByte()), width = 3, height = 1, seed = 1422767682L,
        )
        assertEquals(2L, analysis.nonzeroPixelCount)
        assertEquals(1L, analysis.coveragePixelCount)
        assertEquals(2, analysis.sampleCount)
        assertEquals(123f / 255f, analysis.samplePoints[3], 0f)
        assertEquals(1f, analysis.samplePoints[7], 0f)
    }

    @Test
    fun reportedHuaweiContributionPeakBelow128RemainsAValidLiveAnchor() {
        // The reported CMS-AL20 evidence sample has a maximum sampled R8 intensity of 123.
        // This compact consumer-level reproducer uses that reported sample value; the raw
        // Partial-Evidence ZIP was not present in this workspace for byte-for-byte replay.
        val source = sourceObject(
            points = floatArrayOf(612.5f, 488.5f, 0.5f, 123f / 255f),
            maskIds = listOf("source-sphere_back-CONTRIBUTION_MASK"),
        ).copy(
            sourceObjectId = "sphere_back",
            sourceCategory = TransitionSourceCategory.ORB_CORE,
            sourceGroupId = "orb_core:sphere_back",
            maskType = "CONTRIBUTION_MASK",
            bounds = TransitionMaskBounds(600, 480, 620, 500),
            deterministicSeed = 1422767682L,
        )

        val anchor = TransitionSourceRegistry.findLiveMaskAnchor(
            sources = listOf(source),
            authoredEntry = floatArrayOf(612f, 488f),
            canvasSize = 1254f,
        )

        assertEquals(source.sourcePoints[0], anchor.x, 0f)
        assertEquals(source.sourcePoints[1], anchor.y, 0f)
        assertEquals(123f / 255f, source.sourcePoints[3], 0f)
        val repeated = TransitionSourceRegistry.findLiveMaskAnchor(
            listOf(source), floatArrayOf(612f, 488f), 1254f,
        )
        assertEquals(anchor, repeated)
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
                val sourceMaskType = when (category) {
                    TransitionSourceCategory.FISH -> "PROJECTED_COVERAGE_MASK"
                    TransitionSourceCategory.RESIDENT -> "RESIDENT_SEGMENT_MASK"
                    else -> if (objectId in setOf("sphere_back", "water", "underwater_caustics_lighting", "sphere_front")) {
                        "CONTRIBUTION_MASK"
                    } else "PROJECTED_COVERAGE_MASK"
                }
                val sourceMaskIds = when (category) {
                    TransitionSourceCategory.FISH -> listOf("source-$objectId-coverage", "source-$objectId-alpha")
                    TransitionSourceCategory.RESIDENT -> listOf("segment-$objectId")
                    else -> listOf("source-$objectId-$sourceMaskType")
                }
                TransitionSourceObject(
                    sourceObjectId = objectId,
                    sourceCategory = category,
                    sourceGroupId = groupId,
                    sourceSegmentId = objectId.takeIf { category == TransitionSourceCategory.RESIDENT },
                    sourceMaskIds = sourceMaskIds,
                    maskType = sourceMaskType,
                    sourcePoints = sample.copyOf().also { it[3] = if (objectId == "sphere_back") 123f / 255f else 1f },
                    coveragePixelCount = 100L,
                    bounds = TransitionMaskBounds(sample[0].toInt(), sample[1].toInt(), sample[0].toInt(), sample[1].toInt()),
                    sourceTransform = List(16) { if (it % 5 == 0) 1f else 0f },
                    sourceTextureSha256 = null,
                    deterministicSeed = 10_000L + index * 100L + objectIndex,
                    renderOrder = index * 100 + objectIndex,
                )
            }.toMutableList()
            if (groupId == "orb_core:water") repeat(32) { slice ->
                val point = floatArrayOf(620.5f + slice, 620.5f + slice, (slice + 0.5f) / 32f, if (slice % 2 == 0) 0.25f else 0.75f)
                maskObjects += TransitionSourceObject(
                    sourceObjectId = "CoreVolume3D", sourceCategory = TransitionSourceCategory.CORE_VOLUME,
                    sourceGroupId = groupId, sourceSegmentId = null,
                    sourceMaskIds = listOf("core-volume-z${slice.toString().padStart(2, '0')}"), maskType = "CORE_VOLUME_DENSITY_SLICE",
                    sourcePoints = point, coveragePixelCount = 100L,
                    bounds = TransitionMaskBounds(point[0].toInt(), point[1].toInt(), point[0].toInt(), point[1].toInt()),
                    sourceTransform = List(16) { if (it % 5 == 0) 1f else 0f }, sourceTextureSha256 = null,
                    deterministicSeed = 50_000L + slice, sliceIndex = slice,
                    coordinateSpace = TransitionSourceRegistry.MAPPED_VOLUME_COORDINATE_SPACE,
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

        DemoSpeciesCatalog.SPECIES.forEach { species ->
            val authoredStrokes = if (species.speciesKey == "crucian_carp") resources.requireForCrucian() else null
            val glyph = OrbGlyphTextMaskFactory.createMask(
                species.displayNameZh, RuntimeEnvironment.getApplication().assets, authoredStrokes,
            )
            try {
                val targetRect = OrbGlyphParticleData.computeTargetRect(627f, 627f, 400f, 1254f, glyph.aspectRatio)
                val readyData = TransitionSourceRegistry.buildParticleBuffer(
                    groups = groups,
                    strokeSamples = glyph.glyphSkeletonSamples,
                    fillSamples = glyph.glyphFillSamples,
                    seed = 4200L + species.speciesKey.hashCode(),
                    targetRect = targetRect,
                    visualResources = resources,
                    glyphStrokeProgressMap = glyph.glyphStrokeProgress,
                    glyphMaskWidth = glyph.width,
                    glyphMaskHeight = glyph.height,
                )
                assertEquals("${species.speciesKey}: particle budget", 32768, readyData.particleCount)
                assertEquals("${species.speciesKey}: source streams", 38, readyData.streams.size)
                assertEquals("${species.speciesKey}: object tracks", 46, readyData.objectDissolves.size)
                assertEquals("${species.speciesKey}: glyph lineage", 32768, readyData.particleLineage.size)
            } finally {
                glyph.recycle()
            }
        }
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
        maskIds: List<String> = listOf("source-object-7-coverage"),
    ) = TransitionSourceObject(
        sourceObjectId = "object-7",
        sourceCategory = TransitionSourceCategory.FISH,
        sourceGroupId = "fish:object-7",
        sourceSegmentId = null,
        sourceMaskIds = maskIds,
        maskType = "PROJECTED_COVERAGE_MASK",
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

    private fun expectAnchorFailure(source: TransitionSourceObject): TransitionSourceAnchorException {
        try {
            TransitionSourceRegistry.findLiveMaskAnchor(
                sources = listOf(source), authoredEntry = floatArrayOf(20f, 20f), canvasSize = 1254f,
            )
            throw AssertionError("Expected a source anchor failure")
        } catch (failure: TransitionSourceAnchorException) {
            return failure
        }
    }
}

private fun VisualCrystalMaterialPreset.parametersAreBounded(): Boolean =
    baseColor.size == 3 && crystalColor.size == 3 && highlightDirection.size == 3 &&
        interiorOpacity in 0f..1f && highlightStrength in 0f..1f && reflectionStrength in 0f..1f &&
        glowStrength in 0f..1f && edgeGoldWeight in 0f..1f && luminanceLimit in 0.1f..1f
