package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskBindingKey
import com.example.waterworld.WaterWorldRenderGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import org.json.JSONObject

class TransitionParticleLineageClosureTest {
    private fun workspaceRoot(): File {
        val candidates = listOf(File("."), File(".."), File("/workspace/AI-Orb-Demo"))
        return candidates.firstOrNull { File(it, "app/src/main/assets/transition_contracts/particle_source_contract.json").isFile }
            ?: error("Frozen particle source contract not found")
    }

    @Test
    fun frozenSourceContractBuilds46IndependentTracks13Segments32SlicesAnd38Streams() {
        val root = workspaceRoot()
        val drawBindingsFile = File(
            root,
            "releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1/03_SCENE_GRAPH/draw_bindings.json",
        )
        val drawIds = Regex("\\\"draw_id\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"")
            .findAll(drawBindingsFile.readText()).map { it.groupValues[1] }.toList()
        val identity = List(16) { if (it % 5 == 0) 1f else 0f }
        val bindings = drawIds.map { id ->
            TransitionMaskBindingKey(
                objectId = id,
                passId = WaterWorldRenderGraph.PassId.BACKGROUND,
                materialName = "plant",
                shaderProgram = WaterWorldRenderGraph.ShaderProgramId.OPAQUE,
                meshPath = "frozen/$id",
                texturePath = null,
                textureSha256 = null,
                modelMatrix = identity,
                alphaCutoff = 0f,
                sphereClip = false,
                hypothesisStatus = "FROZEN_CONTRACT_IDENTITY",
                sourceColor = listOf(0.2f, 0.5f, 0.8f, 1f),
            )
        }
        val contractText = File(root, "app/src/main/assets/transition_contracts/particle_source_contract.json").readText()
        val specs = Regex(
            """\{\s*"particleGroupId"\s*:\s*"([^"]+)"\s*,\s*"sourceObjectId"\s*:\s*"([^"]+)"[\s\S]*?"deterministicSeed"\s*:\s*(\d+)""",
        ).findAll(contractText).map { match ->
            val groupId = match.groupValues[1]
            val objectId = match.groupValues[2]
            val category = when {
                groupId.startsWith("orb_core:") -> TransitionSourceCategory.ORB_CORE
                groupId.startsWith("four_fish:") -> TransitionSourceCategory.FISH
                groupId.startsWith("resident:") -> TransitionSourceCategory.RESIDENT
                else -> error("Unexpected frozen group $groupId")
            }
            val objectIds = if (category == TransitionSourceCategory.RESIDENT) {
                drawIds.filter { it.startsWith("${objectId}_") }.sorted()
            } else listOf(objectId)
            TransitionSourceGroupSpec(groupId, objectId, match.groupValues[3].toLong(), category, objectIds)
        }.toList()
        TransitionRuntimeContract.audit(specs, bindings)
        assertEquals(38, specs.size)

        val groups = specs.mapIndexed { groupIndex, spec ->
            val sources = spec.sourceObjectIds.mapIndexed { objectIndex, objectId ->
                val seed = spec.deterministicSeed xor objectIndex.toLong()
                val point = floatArrayOf(100f + groupIndex + objectIndex, 200f + objectIndex, 0.5f, 1f)
                TransitionSourceObject(
                    sourceObjectId = objectId,
                    sourceCategory = spec.category,
                    sourceGroupId = spec.particleGroupId,
                    sourceSegmentId = objectId.takeIf { spec.category == TransitionSourceCategory.RESIDENT },
                    sourceMaskIds = when (spec.category) {
                        TransitionSourceCategory.FISH -> listOf("$objectId-coverage", "$objectId-alpha")
                        TransitionSourceCategory.RESIDENT -> listOf("segment-$objectId")
                        else -> listOf("mask-$objectId")
                    },
                    maskType = when (spec.category) {
                        TransitionSourceCategory.FISH -> "SOURCE_ALPHA_MASK+PROJECTED_COVERAGE_MASK"
                        TransitionSourceCategory.RESIDENT -> "RESIDENT_SEGMENT_MASK"
                        else -> "PROJECTED_COVERAGE_MASK"
                    },
                    sourcePoints = point,
                    coveragePixelCount = if (spec.particleGroupId == "orb_core:water") 1_000_000L else 100L,
                    bounds = TransitionMaskBounds(point[0].toInt(), point[1].toInt(), point[0].toInt(), point[1].toInt()),
                    sourceTransform = identity,
                    sourceTextureSha256 = null,
                    deterministicSeed = seed,
                    renderOrder = groupIndex * 100 + objectIndex,
                )
            }.toMutableList()
            if (spec.particleGroupId == "orb_core:water") {
                repeat(32) { slice ->
                    val point = floatArrayOf(500f + slice, 600f + slice, (slice + 0.5f) / 32f, 0.75f)
                    sources += TransitionSourceObject(
                        sourceObjectId = TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID,
                        sourceCategory = TransitionSourceCategory.CORE_VOLUME,
                        sourceGroupId = spec.particleGroupId,
                        sourceSegmentId = null,
                        sourceMaskIds = listOf("core_volume_z${slice.toString().padStart(2, '0')}"),
                        maskType = "CORE_VOLUME_DENSITY_SLICE",
                        sourcePoints = point,
                        coveragePixelCount = 1L,
                        bounds = TransitionMaskBounds(point[0].toInt(), point[1].toInt(), point[0].toInt(), point[1].toInt()),
                        sourceTransform = identity,
                        sourceTextureSha256 = null,
                        deterministicSeed = spec.deterministicSeed xor slice.toLong(),
                        sliceIndex = slice,
                    )
                }
            }
            val groupPoint = sources.first().sourcePoints
            TransitionSourceGroup(
                spec = spec,
                sourcePoints = groupPoint,
                coveragePixelCount = if (spec.particleGroupId == "orb_core:water") 1_000_000L else 100L,
                bounds = TransitionMaskBounds(groupPoint[0].toInt(), groupPoint[1].toInt(), groupPoint[0].toInt(), groupPoint[1].toInt()),
                sourceTransform = identity,
                sourceTextureSha256 = null,
                sourceColor = floatArrayOf(0.2f, 0.5f, 0.8f),
                maskType = "CONTRACT_SOURCE",
                segmentIds = spec.sourceObjectIds.takeIf { spec.category == TransitionSourceCategory.RESIDENT }.orEmpty(),
                objectSources = sources,
            )
        }
        val samples = FloatArray(400) { index -> (index % 20) / 19f }
        val target = OrbGlyphParticleData.computeTargetRect(626f, 627f, 400f, 1254f, 0.5f)
        val data = TransitionSourceRegistry.buildParticleBuffer(groups, samples, samples, 781L, targetRect = target)
        val dissolveIds = data.objectDissolves.map { it.sourceObjectId }.toSet()
        val lineageSlices = data.particleLineage.mapNotNull { it.sourceSliceIndex }.toSet()

        assertEquals(46, data.objectDissolves.size)
        assertEquals(46, dissolveIds.size)
        assertEquals(13, data.objectDissolves.count { it.sourceSegmentId != null })
        assertEquals(32, lineageSlices.size)
        assertEquals((0..31).toSet(), lineageSlices)
        assertEquals(38, data.streams.size)
        assertEquals(32768, data.particleCount)
        assertEquals(32768, data.particleLineage.size)
        assertTrue(data.particleLineage.all { it.sourceMaskId.isNotBlank() && it.sourceSampleCount > 0 })
        assertTrue(data.objectDissolves.all { it.sourceMaskId.isNotBlank() && it.renderOrder >= 0 })

        val atlasBuilder = TransitionObjectMaskAtlas.Builder(1254, 1254, 4096)
        val sourceObjects = groups.flatMap { it.objectSources }
        val onePixelMask = ByteArray(1254 * 1254).also { it[0] = 0xff.toByte() }
        data.objectDissolves.forEachIndexed { index, dissolve ->
            val source = sourceObjects.first { it.sourceObjectId == dissolve.sourceObjectId }
            atlasBuilder.add(
                sourceObjectId = dissolve.sourceObjectId,
                sourceCategory = source.sourceCategory,
                sourceGroupId = source.sourceGroupId,
                sourceSegmentId = source.sourceSegmentId,
                maskId = dissolve.sourceMaskId,
                maskType = source.maskType,
                pixelsTopLeft = onePixelMask,
                sampleCount = source.sampleCount,
                sourceTransform = source.sourceTransform,
                renderOrder = dissolve.renderOrder,
                deterministicSeed = source.deterministicSeed,
                depthTest = dissolve.depthTest,
                depthWrite = dissolve.depthWrite,
                blendMode = dissolve.blendMode,
            )
        }
        val residentIds = data.objectDissolves.filter { it.sourceSegmentId != null }.mapNotNull { it.sourceSegmentId }
        val captureBundle = TransitionSourceCaptureBundle(
            groups = groups,
            masks = List(82) { JSONObject() },
            coreVolumeSlices = List(32) { JSONObject() },
            residentUnions = List(5) { index ->
                val segments = residentIds.drop(index * 3).take(if (index == 4) 1 else 3)
                TransitionResidentUnion(
                    residentId = "resident_$index", segmentIds = segments, outputPath = "",
                    sha256 = "0".repeat(64), pixelDifferenceCount = 0L, nonzeroPixelCount = 1L,
                    bounds = TransitionMaskBounds(0, 0, 0, 0),
                )
            },
            drawBindingCount = 56,
            environmentKeepIds = List(10) { "environment_$it" },
            captureStartNs = 1L,
            captureEndNs = 2L,
            dissolveObjectIds = dissolveIds.toList(),
            objectMaskAtlas = atlasBuilder.build(),
        )
        val receipt = TransitionParticleLineageValidator.validate(captureBundle, data)
        assertEquals(32768, receipt.particleCount)
        assertEquals(46, receipt.sourceObjectCount)
        assertEquals(38, receipt.sourceGroupCount)
        assertEquals(32, receipt.volumeSliceCount)
        fun assertRejected(lineage: List<TransitionParticleLineage>) {
            assertTrue(runCatching {
                TransitionParticleLineageValidator.validate(captureBundle, data.copy(particleLineage = lineage))
            }.isFailure)
        }
        val corruptCoordinate = data.particleLineage.toMutableList().also { rows -> rows[0] = rows[0].copy(sourceX = Float.NaN) }
        assertRejected(corruptCoordinate)
        val invalidObject = data.particleLineage.toMutableList().also { rows -> rows[0] = rows[0].copy(sourceObjectId = "missing-object") }
        assertRejected(invalidObject)
        val invalidMask = data.particleLineage.toMutableList().also { rows -> rows[0] = rows[0].copy(sourceMaskId = "missing-mask") }
        assertRejected(invalidMask)
        val invalidSample = data.particleLineage.toMutableList().also { rows ->
            rows[0] = rows[0].copy(sourceSampleIndex = rows[0].sourceSampleCount)
        }
        assertRejected(invalidSample)
        val sliceParticle = data.particleLineage.indexOfFirst { it.sourceSliceIndex != null }
        val invalidSlice = data.particleLineage.toMutableList().also { rows ->
            rows[sliceParticle] = rows[sliceParticle].copy(sourceSliceIndex = null)
        }
        assertRejected(invalidSlice)
        val wrongSliceDepth = data.particleLineage.toMutableList().also { rows ->
            rows[sliceParticle] = rows[sliceParticle].copy(sourceZ = 0.25f)
        }
        assertRejected(wrongSliceDepth)
        val invalidTarget = data.particleLineage.toMutableList().also { rows ->
            rows[0] = rows[0].copy(targetGlyphX = Float.POSITIVE_INFINITY)
        }
        assertRejected(invalidTarget)
        val invalidStreamGroup = data.streams.toMutableList().also { rows ->
            rows[0] = rows[0].copy(sourceGroupId = rows[1].sourceGroupId)
        }
        assertTrue(runCatching {
            TransitionParticleLineageValidator.validate(captureBundle, data.copy(streams = invalidStreamGroup))
        }.isFailure)
    }
}
