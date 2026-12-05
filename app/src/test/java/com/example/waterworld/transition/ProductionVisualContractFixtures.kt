package com.example.waterworld.transition

import android.content.res.AssetManager
import com.example.waterworld.TransitionMaskBindingKey
import com.example.waterworld.WaterWorldRenderGraph
import org.json.JSONObject

/** JVM-only capture fixtures that use the packaged R1.1 producer resources and production consumers. */
internal object ProductionVisualContractFixtures {
    fun buildSourceGroups(assets: AssetManager, resources: OrbGlyphVisualExecutionResources): List<TransitionSourceGroup> {
        val bindingIds = resources.bindingsByGroupId.values.flatMap { it.sourceObjectIds }.toSet() +
            setOf("background", *(1..9).map { "B%02d".format(it) }.toTypedArray())
        val identity = identityTransform()
        val productionBindings = bindingIds.sorted().map { id ->
            TransitionMaskBindingKey(
                objectId = id,
                passId = WaterWorldRenderGraph.PassId.BACKGROUND,
                materialName = "fixture",
                shaderProgram = WaterWorldRenderGraph.ShaderProgramId.OPAQUE,
                meshPath = "fixture/$id",
                texturePath = null,
                textureSha256 = null,
                modelMatrix = identity,
                alphaCutoff = 0f,
                sphereClip = false,
                hypothesisStatus = "JVM_PRODUCTION_CONTRACT_FIXTURE",
                sourceColor = listOf(0.22f, 0.48f, 0.69f, 1f),
            )
        }
        val sourceContract = assets.open("transition_contracts/particle_source_contract.json")
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val specs = TransitionRuntimeContract.loadParticleGroups(sourceContract, productionBindings)
        check(specs.size == OrbGlyphVisualExecutionResources.EXPECTED_SOURCE_GROUP_COUNT)

        return specs.mapIndexed { index, spec ->
            val groupId = spec.particleGroupId
            val binding = checkNotNull(resources.bindingsByGroupId[groupId])
            check(spec.sourceObjectIds.toSet() == binding.sourceObjectIds.toSet())
            val category = spec.category
            val path = checkNotNull(resources.pathsById[binding.pathId])
            val objectSources = spec.sourceObjectIds.mapIndexed { objectIndex, objectId ->
                val behavior = checkNotNull(resources.objectBehaviorById[objectId])
                val sample = floatArrayOf(
                    path.entryAnchor[0] + objectIndex * 0.25f,
                    path.entryAnchor[1] + objectIndex * 0.25f,
                    0.5f,
                    if (objectId == "sphere_back") 123f / 255f else 1f,
                )
                val maskIds = when (category) {
                    TransitionSourceCategory.FISH -> listOf("source-$objectId-coverage", "source-$objectId-alpha")
                    TransitionSourceCategory.RESIDENT -> listOf("segment-$objectId")
                    else -> listOf("source-$objectId-${behavior.maskType}")
                }
                TransitionSourceObject(
                    sourceObjectId = objectId,
                    sourceCategory = category,
                    sourceGroupId = groupId,
                    sourceSegmentId = objectId.takeIf { category == TransitionSourceCategory.RESIDENT },
                    sourceMaskIds = maskIds,
                    maskType = behavior.maskType,
                    sourcePoints = sample,
                    coveragePixelCount = 100L,
                    bounds = TransitionMaskBounds(sample[0].toInt(), sample[1].toInt(), sample[0].toInt(), sample[1].toInt()),
                    sourceTransform = identityTransform(),
                    sourceTextureSha256 = null,
                    deterministicSeed = spec.deterministicSeed + objectIndex,
                    renderOrder = index * 100 + objectIndex,
                    depthTest = true,
                    depthWrite = false,
                    blendMode = "ALPHA",
                )
            }.toMutableList()

            if (groupId == "orb_core:water") repeat(32) { slice ->
                val point = floatArrayOf(
                    620.5f + slice,
                    620.5f + slice,
                    (slice + 0.5f) / 32f,
                    if (slice % 2 == 0) 0.25f else 0.75f,
                )
                objectSources += TransitionSourceObject(
                    sourceObjectId = TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID,
                    sourceCategory = TransitionSourceCategory.CORE_VOLUME,
                    sourceGroupId = groupId,
                    sourceSegmentId = null,
                    sourceMaskIds = listOf("core-volume-z${slice.toString().padStart(2, '0')}"),
                    maskType = "CORE_VOLUME_DENSITY_SLICE",
                    sourcePoints = point,
                    coveragePixelCount = 100L,
                    bounds = TransitionMaskBounds(point[0].toInt(), point[1].toInt(), point[0].toInt(), point[1].toInt()),
                    sourceTransform = identityTransform(),
                    sourceTextureSha256 = null,
                    deterministicSeed = spec.deterministicSeed xor slice.toLong(),
                    sliceIndex = slice,
                    coordinateSpace = TransitionSourceRegistry.MAPPED_VOLUME_COORDINATE_SPACE,
                )
            }

            val first = objectSources.first()
            TransitionSourceGroup(
                spec = TransitionSourceGroupSpec(
                    particleGroupId = groupId,
                    sourceObjectId = spec.sourceObjectId,
                    deterministicSeed = spec.deterministicSeed,
                    category = category,
                    sourceObjectIds = binding.sourceObjectIds,
                ),
                sourcePoints = first.sourcePoints,
                coveragePixelCount = 100L,
                bounds = first.bounds,
                sourceTransform = first.sourceTransform,
                sourceTextureSha256 = null,
                sourceColor = floatArrayOf(0.22f, 0.48f, 0.69f),
                maskType = first.maskType,
                segmentIds = spec.sourceObjectIds.filter { category == TransitionSourceCategory.RESIDENT },
                volumeSliceCounts = if (groupId == "orb_core:water") IntArray(32) { 1 } else IntArray(0),
                objectSources = objectSources,
            )
        }
    }

    fun buildCaptureBundle(groups: List<TransitionSourceGroup>): TransitionSourceCaptureBundle {
        val allSources = groups.flatMap { it.objectSources }
        val masks = allSources.flatMap { source ->
            source.sourceMaskIds.map { maskId ->
                val type = when {
                    maskId.endsWith("-alpha") -> "SOURCE_ALPHA_MASK"
                    else -> source.maskType
                }
                JSONObject()
                    .put("captureId", maskId)
                    .put("sourceObjectId", source.sourceObjectId)
                    .put("maskType", type)
                    .put("sliceIndex", source.sliceIndex ?: JSONObject.NULL)
                    .put("status", "COMPLETE")
                    .put("rawMaskSha256", "a".repeat(64))
            }
        }
        check(masks.size == 82)

        val atlasBuilder = TransitionObjectMaskAtlas.Builder(1254, 1254, 4096)
        val pixels = ByteArray(1254 * 1254)
        val drawableSources = allSources.filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }
        drawableSources.forEach { source ->
            val x = source.sourcePoints[0].toInt().coerceIn(0, 1253)
            val y = source.sourcePoints[1].toInt().coerceIn(0, 1253)
            pixels[y * 1254 + x] = 0xff.toByte()
            atlasBuilder.add(
                sourceObjectId = source.sourceObjectId,
                sourceCategory = source.sourceCategory,
                sourceGroupId = source.sourceGroupId,
                sourceSegmentId = source.sourceSegmentId,
                maskId = source.sourceMaskIds.first(),
                maskType = source.maskType,
                pixelsTopLeft = pixels,
                sampleCount = source.sampleCount,
                sourceTransform = source.sourceTransform,
                renderOrder = source.renderOrder,
                deterministicSeed = source.deterministicSeed,
                depthTest = source.depthTest,
                depthWrite = source.depthWrite,
                blendMode = source.blendMode,
            )
            pixels[y * 1254 + x] = 0
        }
        val residentGroups = groups.filter { it.spec.category == TransitionSourceCategory.RESIDENT }
        val residents = residentGroups.map { group ->
            TransitionResidentUnion(
                residentId = group.spec.sourceObjectId,
                segmentIds = group.segmentIds,
                outputPath = "fixture/${group.spec.particleGroupId}.png",
                sha256 = "b".repeat(64),
                pixelDifferenceCount = 0L,
                nonzeroPixelCount = group.segmentIds.size.toLong(),
                bounds = group.bounds,
            )
        }
        val volumeRecords = allSources.filter { it.sourceCategory == TransitionSourceCategory.CORE_VOLUME }
            .sortedBy { it.sliceIndex }
            .map { source ->
                JSONObject()
                    .put("captureId", source.sourceMaskIds.first())
                    .put("sourceObjectId", source.sourceObjectId)
                    .put("maskType", source.maskType)
                    .put("sliceIndex", source.sliceIndex)
                    .put("status", "COMPLETE")
            }

        return TransitionSourceCaptureBundle(
            groups = groups,
            masks = masks,
            coreVolumeSlices = volumeRecords,
            residentUnions = residents,
            drawBindingCount = 56,
            environmentKeepIds = List(10) { "environment_$it" },
            captureStartNs = 1L,
            captureEndNs = 2L,
            dissolveObjectIds = drawableSources.map { it.sourceObjectId },
            objectMaskAtlas = atlasBuilder.build(),
            sourceContractSha256 = "c".repeat(64),
            assetFingerprintSha256 = "d".repeat(64),
        )
    }

    fun buildParticleData(
        resources: OrbGlyphVisualExecutionResources,
        groups: List<TransitionSourceGroup>,
        glyph: OrbGlyphTextMaskFactory.GlyphMask,
        seed: Long,
    ): TransitionParticleBufferData {
        val target = OrbGlyphParticleData.computeTargetRect(627f, 627f, 400f, 1254f, glyph.aspectRatio)
        return TransitionSourceRegistry.buildParticleBuffer(
            groups = groups,
            strokeSamples = glyph.glyphSkeletonSamples,
            fillSamples = glyph.glyphFillSamples,
            seed = seed,
            targetRect = target,
            visualResources = resources,
            glyphStrokeProgressMap = glyph.glyphStrokeProgress,
            glyphMaskWidth = glyph.width,
            glyphMaskHeight = glyph.height,
        )
    }

    private fun identityTransform(): List<Float> = List(16) { if (it % 5 == 0) 1f else 0f }
}
