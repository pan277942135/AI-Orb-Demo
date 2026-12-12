package com.example.waterworld

import com.example.waterworld.transition.DemoSpeciesCatalog
import com.example.waterworld.transition.OrbGlyphParticleData
import com.example.waterworld.transition.OrbGlyphShaders
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.TransitionMaskBounds
import com.example.waterworld.transition.TransitionSourceCategory
import com.example.waterworld.transition.TransitionSourceGroup
import com.example.waterworld.transition.TransitionSourceGroupSpec
import com.example.waterworld.transition.TransitionParticleBufferData
import com.example.waterworld.transition.TransitionSourceRegistry
import com.example.waterworld.transition.TransitionRuntimeContract
import com.example.waterworld.transition.TransitionSourceObject
import com.example.waterworld.transition.TransitionSceneSnapshot
import com.example.waterworld.transition.TransitionGlCaptureBridge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OrbGlyphTransitionContractTest {

    private fun resolveWorkspaceRoot(): File {
        val candidates = listOf(File("."), File(".."), File("/app/applet"))
        return candidates.firstOrNull {
            File(it, "app/src/main/java/com/example/waterworld/WaterWorldStaticRenderer.kt").isFile
        } ?: error("Unable to locate workspace root")
    }

    private fun stripGlslComments(glsl: String): String {
        val noBlock = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL).replace(glsl, "")
        return Regex("//[^\\n]*").replace(noBlock, "")
    }

    private fun parseDeclaredAndReadUniforms(glsl: String): Map<String, Int> {
        val clean = stripGlslComments(glsl)
        val declRegex = Regex("\\buniform\\s+\\w+\\s+(\\w+)(?:\\[\\d+])?\\s*;")
        val declared = declRegex.findAll(clean).map { it.groupValues[1] }.toSet()
        val executableBody = declRegex.replace(clean, "")
        return declared.associateWith { name ->
            Regex("\\b${Regex.escape(name)}\\b").findAll(executableBody).count()
        }
    }

    private fun makeGroup(index: Int, coverage: Long = index.toLong() + 1L): TransitionSourceGroup {
        val id = "orb_core:test_$index"
        return TransitionSourceGroup(
            spec = TransitionSourceGroupSpec(
                particleGroupId = id,
                sourceObjectId = "test_$index",
                deterministicSeed = 1000L + index,
                category = TransitionSourceCategory.ORB_CORE,
            ),
            sourcePoints = floatArrayOf(
                100f + index, 120f, 0.2f, 0.8f,
                110f + index, 130f, 0.4f, 0.6f,
            ),
            coveragePixelCount = coverage,
            bounds = TransitionMaskBounds(99 + index, 119, 111 + index, 131),
            sourceTransform = List(16) { position -> if (position % 5 == 0) 1f else 0f },
            sourceTextureSha256 = null,
            sourceColor = floatArrayOf(0.2f, 0.5f, 0.8f),
            maskType = "PROJECTED_COVERAGE_MASK",
        )
    }

    private fun makeLineageGroups(): List<TransitionSourceGroup> {
        val segmentCounts = listOf(3, 2, 3, 2, 3)
        var segmentIndex = 0
        return List(TransitionSourceRegistry.PARTICLE_GROUP_COUNT) { index ->
            val base = makeGroup(index, if (index == 0) 100_000L else index.toLong() + 10L)
            val category = when {
                index < 29 -> TransitionSourceCategory.ORB_CORE
                index < 33 -> TransitionSourceCategory.FISH
                else -> TransitionSourceCategory.RESIDENT
            }
            val groupId = when (category) {
                TransitionSourceCategory.ORB_CORE -> if (index == 0) "orb_core:water" else "orb_core:$index"
                TransitionSourceCategory.FISH -> "four_fish:${index - 29}"
                TransitionSourceCategory.RESIDENT -> "resident:${index - 33}"
                else -> error("Unexpected test source category")
            }
            val objectId = when (category) {
                TransitionSourceCategory.ORB_CORE -> if (index == 0) "water" else "orb_$index"
                TransitionSourceCategory.FISH -> "fish_${index - 29}"
                TransitionSourceCategory.RESIDENT -> "resident_${index - 33}"
                else -> error("Unexpected test source category")
            }
            val ids = if (category == TransitionSourceCategory.RESIDENT) {
                List(segmentCounts[index - 33]) { "${objectId}_segment_${it + 1}" }.also { segmentIndex += it.size }
            } else listOf(objectId)
            val spec = base.spec.copy(
                particleGroupId = groupId,
                sourceObjectId = objectId,
                category = category,
                sourceObjectIds = ids,
            )
            val sources = ids.mapIndexed { sourceIndex, sourceId ->
                val point = floatArrayOf(150f + index + sourceIndex, 250f + sourceIndex, 0.5f, 1f)
                TransitionSourceObject(
                    sourceObjectId = sourceId,
                    sourceCategory = category,
                    sourceGroupId = groupId,
                    sourceSegmentId = sourceId.takeIf { category == TransitionSourceCategory.RESIDENT },
                    sourceMaskIds = if (category == TransitionSourceCategory.FISH) listOf("$sourceId-alpha", "$sourceId-coverage") else listOf("$sourceId-mask"),
                    maskType = if (category == TransitionSourceCategory.FISH) "SOURCE_ALPHA_MASK+PROJECTED_COVERAGE_MASK" else "R8_MASK",
                    sourcePoints = point,
                    coveragePixelCount = 100L + sourceIndex,
                    bounds = TransitionMaskBounds(point[0].toInt(), point[1].toInt(), point[0].toInt(), point[1].toInt()),
                    sourceTransform = base.sourceTransform,
                    sourceTextureSha256 = null,
                    deterministicSeed = base.spec.deterministicSeed + sourceIndex,
                )
            }.toMutableList()
            if (index == 0) repeat(32) { slice ->
                val z = (slice + 0.5f) / 32f
                val point = floatArrayOf(400f + slice, 420f + slice, z, 0.8f)
                sources += TransitionSourceObject(
                    sourceObjectId = "CoreVolume3D",
                    sourceCategory = TransitionSourceCategory.CORE_VOLUME,
                    sourceGroupId = groupId,
                    sourceSegmentId = null,
                    sourceMaskIds = listOf("core_volume_z${slice.toString().padStart(2, '0')}"),
                    maskType = "CORE_VOLUME_DENSITY_SLICE",
                    sourcePoints = point,
                    coveragePixelCount = 100L,
                    bounds = TransitionMaskBounds(point[0].toInt(), point[1].toInt(), point[0].toInt(), point[1].toInt()),
                    sourceTransform = base.sourceTransform,
                    sourceTextureSha256 = null,
                    deterministicSeed = base.spec.deterministicSeed + slice,
                    sliceIndex = slice,
                )
            }
            base.copy(spec = spec, objectSources = sources)
        }.also { require(segmentIndex == 13) }
    }

    private fun awaitPending(bridge: TransitionGlCaptureBridge, count: Int) {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (bridge.pendingCount < count && System.nanoTime() < deadline) Thread.yield()
        assertEquals(count, bridge.pendingCount)
    }

    @Test
    fun t01_speciesCatalogContainsExact15ChineseFishEntries() {
        val expected = listOf(
            Triple(0, "bighead_carp", "鳙鱼"), Triple(1, "black_carp", "青鱼"),
            Triple(2, "catfish", "鲶鱼"), Triple(3, "channel_catfish", "叉尾鮰"),
            Triple(4, "chinese_perch", "鳜鱼"), Triple(5, "crucian_carp", "鲫鱼"),
            Triple(6, "culter", "翘嘴鱼"), Triple(7, "grass_carp", "草鱼"),
            Triple(8, "redfin_culter", "红梢"), Triple(9, "silver_carp", "白鲢"),
            Triple(10, "snakehead", "黑鱼"), Triple(11, "striped_bass", "鲈鱼"),
            Triple(12, "tilapia", "罗非鱼"), Triple(13, "white_amur_bream", "鳊鱼"),
            Triple(14, "yellow_catfish", "黄骨鱼"),
        )
        assertEquals(15, DemoSpeciesCatalog.SPECIES.size)
        expected.forEachIndexed { index, (classIndex, speciesKey, displayName) ->
            val species = DemoSpeciesCatalog.byIndex(index)
            assertEquals(classIndex, species.classIndex)
            assertEquals(speciesKey, species.speciesKey)
            assertEquals(displayName, species.displayNameZh)
        }
    }

    @Test
    fun t02_speciesSelectionIsSeedDeterministicAndNeverRepeatsPrevious() {
        assertEquals(
            DemoSpeciesCatalog.selectNextSpecies(previousClassIndex = 4, seed = 12345L),
            DemoSpeciesCatalog.selectNextSpecies(previousClassIndex = 4, seed = 12345L),
        )
        var previous: Int? = null
        val random = Random(99L)
        repeat(60) {
            val next = DemoSpeciesCatalog.selectNextSpecies(previousClassIndex = previous, random = random)
            if (previous != null) assertNotEquals(previous, next.classIndex)
            previous = next.classIndex
        }
    }

    @Test
    fun t04_sourceMaskAnalyzerAndMaxUnionAreDeterministic() {
        val mask = byteArrayOf(0, 16, 0, 0, 64, 128.toByte(), 255.toByte(), 0, 0, 0, 32, 0, 0, 0, 0, 0)
        val first = TransitionSourceRegistry.analyzeMask(mask, 4, 4, seed = 73L, maxSamples = 2)
        val second = TransitionSourceRegistry.analyzeMask(mask, 4, 4, seed = 73L, maxSamples = 2)
        assertEquals(5L, first.nonzeroPixelCount)
        assertEquals(2L, first.coveragePixelCount)
        assertArrayEquals(first.samplePoints, second.samplePoints, 0f)
        assertEquals(2, first.sampleCount)
        assertEquals(0, first.bounds.left)
        assertEquals(2, first.bounds.right)

        val union = byteArrayOf(10, 200.toByte(), 0, 255.toByte())
        TransitionSourceRegistry.maxUnion(union, byteArrayOf(11, 10, 4, 254.toByte()))
        assertArrayEquals(byteArrayOf(11, 200.toByte(), 4, 255.toByte()), union)
    }

    @Test
    fun t05_liveDrawBindingAuditCloses56BindingsAnd38SourceGroups() {
        val root = resolveWorkspaceRoot()
        val sceneFile = File(root, "releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1/03_SCENE_GRAPH/draw_bindings.json")
        val drawIds = Regex("\\\"draw_id\\\"\\s*:\\s*\\\"([^\\\"]+)\\\"")
            .findAll(sceneFile.readText()).map { it.groupValues[1] }.toList()
        val bindings = drawIds.map { objectId ->
            TransitionMaskBindingKey(
                objectId = objectId,
                passId = WaterWorldRenderGraph.PassId.BACKGROUND,
                materialName = "plant",
                shaderProgram = WaterWorldRenderGraph.ShaderProgramId.OPAQUE,
                meshPath = "test_mesh.json",
                texturePath = null,
                textureSha256 = null,
                modelMatrix = List(16) { index -> if (index % 5 == 0) 1f else 0f },
                alphaCutoff = 0f,
                sphereClip = false,
                hypothesisStatus = "TEST_BINDING_IDENTITY_ONLY",
                sourceColor = listOf(0.2f, 0.5f, 0.8f, 1f),
            )
        }
        val contractPath = File(root, "app/src/main/assets/transition_contracts/particle_source_contract.json")
        val groupRows = Regex(
            """\{\s*"particleGroupId"\s*:\s*"([^"]+)"\s*,\s*"sourceObjectId"\s*:\s*"([^"]+)"[\s\S]*?"deterministicSeed"\s*:\s*(\d+)""",
        ).findAll(contractPath.readText()).map { match ->
            val groupId = match.groupValues[1]
            val sourceId = match.groupValues[2]
            val category = when {
                groupId.startsWith("orb_core:") -> TransitionSourceCategory.ORB_CORE
                groupId.startsWith("four_fish:") -> TransitionSourceCategory.FISH
                groupId.startsWith("resident:") -> TransitionSourceCategory.RESIDENT
                else -> error("Unexpected source group $groupId")
            }
            val ids = if (category == TransitionSourceCategory.RESIDENT) {
                drawIds.filter { it.startsWith("${sourceId}_") }.sorted()
            } else listOf(sourceId)
            TransitionSourceGroupSpec(
                particleGroupId = groupId,
                sourceObjectId = sourceId,
                deterministicSeed = match.groupValues[3].toLong(),
                category = category,
                sourceObjectIds = ids,
            )
        }.toList()
        TransitionRuntimeContract.audit(groupRows, bindings)
        assertEquals(56, bindings.size)
        assertEquals(38, groupRows.size)
        assertEquals(29, groupRows.count { it.category == TransitionSourceCategory.ORB_CORE })
        assertEquals(4, groupRows.count { it.category == TransitionSourceCategory.FISH })
        assertEquals(5, groupRows.count { it.category == TransitionSourceCategory.RESIDENT })
        assertEquals(13, groupRows.filter { it.category == TransitionSourceCategory.RESIDENT }.sumOf { it.sourceObjectIds.size })
        assertEquals(10, TransitionRuntimeContract.environmentKeepIds(bindings).size)
    }

    @Test
    fun t06_particleBudgetAllocationAnd38BezierStreamsAreSeedStable() {
        val groups = List(TransitionSourceRegistry.PARTICLE_GROUP_COUNT) { makeGroup(it) }
        val stroke = FloatArray(240 * 2) { index -> if (index % 2 == 0) (index / 2 % 40) / 39f else (index / 2 / 40) / 5f }
        val fill = FloatArray(640 * 2) { index -> if (index % 2 == 0) (index / 2 % 40) / 39f else (index / 2 / 40) / 15f }
        val rect = OrbGlyphParticleData.computeTargetRect(626.5f, 596.3f, 422.3f, 1254f, 0.42f)
        val dataA = TransitionSourceRegistry.buildParticleBuffer(groups, stroke, fill, 777L, targetRect = rect)
        val dataB = TransitionSourceRegistry.buildParticleBuffer(groups, stroke, fill, 777L, targetRect = rect)
        val dataC = TransitionSourceRegistry.buildParticleBuffer(groups, stroke, fill, 888L, targetRect = rect)

        assertEquals(32768, dataA.particleCount)
        assertEquals(32768, dataA.vertexFloats.size / TransitionParticleBufferData.FLOATS_PER_PARTICLE)
        assertEquals(38, dataA.particleCountByGroup.size)
        assertEquals(38, dataA.streams.size)
        assertTrue(dataA.particleCountByGroup.values.all { it >= 32 })
        assertEquals(32768, dataA.particleCountByGroup.values.sum())
        assertEquals(38, dataA.streams.map { it.sourceGroupId }.distinct().size)
        assertEquals(38, dataA.streams.map { it.deterministicSeed }.distinct().size)
        assertArrayEquals(dataA.vertexFloats, dataB.vertexFloats, 0f)
        assertFalse(dataA.vertexFloats.contentEquals(dataC.vertexFloats))
        assertFalse(dataA.streams.map { it.controlPointAX to it.controlPointAY } == dataA.streams.map { 0f to 0f })
        assertTrue(dataA.vertexFloats.take(TransitionParticleBufferData.FLOATS_PER_PARTICLE * 4).all { it.isFinite() })
    }

    @Test
    fun r1_particleLineageRetains46Sources13SegmentsAnd32CoreVolumeZSlices() {
        val groups = makeLineageGroups()
        val samples = FloatArray(400 * 2) { index ->
            if (index % 2 == 0) (index / 2 % 20) / 19f else (index / 2 / 20) / 19f
        }
        val rect = OrbGlyphParticleData.computeTargetRect(626f, 627f, 400f, 1254f, 0.5f)
        val first = TransitionSourceRegistry.buildParticleBuffer(groups, samples, samples, 91L, targetRect = rect)
        val second = TransitionSourceRegistry.buildParticleBuffer(groups, samples, samples, 91L, targetRect = rect)
        assertEquals(32768, first.particleCount)
        assertEquals(38, first.particleCountByGroup.size)
        assertTrue(first.particleCountByGroup.values.all { it >= 32 })
        assertEquals(38, first.streams.size)
        assertEquals(46, first.objectDissolves.size)
        assertEquals(46, first.objectDissolves.map { it.sourceObjectId }.distinct().size)
        assertEquals(32768, first.particleLineage.size)
        assertTrue(first.particleLineage.all { it.sourceGroupId in first.particleCountByGroup.keys })
        assertTrue(first.particleLineage.all { it.sourceSampleIndex >= 0 && it.sourceMaskId.isNotBlank() })
        assertArrayEquals(first.vertexFloats, second.vertexFloats, 0f)
        assertEquals(first.particleLineage, second.particleLineage)
        val coreVolumeParticles = first.particleLineage.filter { it.sourceObjectId == "CoreVolume3D" }
        assertTrue(coreVolumeParticles.isNotEmpty())
        assertTrue(coreVolumeParticles.all { it.sourceGroupId == "orb_core:water" && it.sourceZ in 0f..1f })
        assertEquals(32, coreVolumeParticles.map { it.sourceMaskId }.distinct().size)
        assertEquals(13, first.particleLineage.mapNotNull { it.sourceSegmentId }.distinct().size)
    }

    @Test
    fun r1_sceneSnapshotFingerprintIncludesSceneContextAndBindingIdentity() {
        val profile = WaterWorldMotionProfile.defaultProfile()
        val frame = WaterWorldDynamicFrameSnapshot.staticZero(profile)
        val bindings = (0 until 56).map { index ->
            TransitionMaskBindingKey(
                objectId = "binding_$index",
                passId = WaterWorldRenderGraph.PassId.BACKGROUND,
                materialName = "test",
                shaderProgram = WaterWorldRenderGraph.ShaderProgramId.OPAQUE,
                meshPath = "mesh_$index.json",
                texturePath = null,
                textureSha256 = null,
                modelMatrix = List(16) { position -> if (position % 5 == 0) 1f else 0f },
                alphaCutoff = 0f,
                sphereClip = false,
                hypothesisStatus = "TEST_IDENTITY",
                sourceColor = listOf(1f, 1f, 1f, 1f),
            )
        }
        val snapshot = TransitionSceneSnapshot.create("t1", 1L, 4L, 10L, frame, bindings, floatArrayOf(627f, 627f), 422f, 1254)
        val same = TransitionSceneSnapshot.create("t2", 1L, 4L, 10L, frame, bindings, floatArrayOf(627f, 627f), 422f, 1254)
        val laterPresentation = TransitionSceneSnapshot.create("t2", 1L, 4L, 20L, frame.copy(frameId = 99L), bindings, floatArrayOf(627f, 627f), 422f, 1254)
        val otherScene = TransitionSceneSnapshot.create("t3", 2L, 4L, 12L, frame, bindings, floatArrayOf(627f, 627f), 422f, 1254)
        val otherContext = TransitionSceneSnapshot.create("t4", 1L, 5L, 13L, frame, bindings, floatArrayOf(627f, 627f), 422f, 1254)
        val otherBindings = bindings.toMutableList().also { list -> list[0] = list[0].copy(materialName = "changed") }
        val otherBindingSet = TransitionSceneSnapshot.create("t5", 1L, 4L, 14L, frame, otherBindings, floatArrayOf(627f, 627f), 422f, 1254)
        assertEquals(snapshot.snapshotFingerprint, same.snapshotFingerprint)
        assertEquals(snapshot.snapshotFingerprint, laterPresentation.snapshotFingerprint)
        assertEquals(snapshot.bindingFingerprint, same.bindingFingerprint)
        assertEquals(snapshot.snapshotFingerprint, otherScene.snapshotFingerprint)
        assertEquals(snapshot.snapshotFingerprint, otherContext.snapshotFingerprint)
        assertNotEquals(snapshot.sceneGeneration, otherScene.sceneGeneration)
        assertNotEquals(snapshot.glContextGeneration, otherContext.glContextGeneration)
        assertNotEquals(snapshot.bindingFingerprint, otherBindingSet.bindingFingerprint)
        assertEquals(56, snapshot.bindingTransforms.size)
        val fishStates = snapshot.toJson().getJSONArray("fishMotionStates")
        assertEquals(frame.fishStates.size, snapshot.toJson().getInt("fishMotionStateCount"))
        assertEquals(4, fishStates.length())
        assertEquals(
            listOf("WW_FISH_01", "WW_FISH_02", "WW_FISH_03", "WW_FISH_04"),
            (0 until fishStates.length()).map { fishStates.getJSONObject(it).getString("fishId") },
        )
        for (index in 0 until fishStates.length()) {
            val fish = fishStates.getJSONObject(index)
            assertEquals(2, fish.getJSONArray("pivotPx").length())
            assertEquals(3, fish.getJSONArray("offsetPx").length())
            assertTrue(fish.has("pitchRad"))
            assertTrue(fish.has("tailAmpPx"))
            assertTrue(fish.has("finAmpPx"))
            assertTrue(fish.has("drawBindings"))
        }
    }

    @Test
    fun r1_captureBridgeServicesAtMostOneGpuReadbackPerFrame() {
        val fingerprint = "frozen-snapshot"
        val bridge = TransitionGlCaptureBridge("t", System.nanoTime() + 5_000_000_000L, fingerprint)
        fun request(id: String) = TransitionMaskCaptureRequest(
            objectId = id,
            passId = WaterWorldRenderGraph.PassId.BACKGROUND,
            snapshot = WaterWorldDynamicFrameSnapshot.staticZero(),
            maskType = TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
            threshold = 0f,
            outputPath = File("/tmp/$id.png"),
            captureId = id,
            snapshotFingerprint = fingerprint,
            transitionId = "t",
        )
        assertTrue(bridge.remainingDeadlineMs > 0L)
        val first = FutureTask { bridge.capture(request("capture-1")) }
        val second = FutureTask { bridge.capture(request("capture-2")) }
        Thread(first).start()
        Thread(second).start()
        awaitPending(bridge, 2)
        val capturedIds = mutableListOf<String>()
        fun serviceOne(): Boolean = bridge.serviceOne(captureOnGlThread = { captureRequest ->
            capturedIds += captureRequest.captureId
            TransitionMaskCaptureResult(
                captureId = captureRequest.captureId,
                objectId = captureRequest.objectId,
                passId = captureRequest.passId.wireId,
                maskType = captureRequest.maskType.name,
                status = "READBACK_COMPLETE",
                visibilityStatus = "READBACK_COMPLETE",
                outputPath = captureRequest.outputPath.absolutePath,
                width = captureRequest.expectedWidth,
                height = captureRequest.expectedHeight,
                threshold = 0f,
                confidence = "PENDING_CPU_PROCESSING",
                sourceSha256 = null,
                sourceTextureSha256 = null,
                renderSha256 = null,
                alphaHistogram = null,
                nonzeroPixelCount = 0,
                coveragePixelCount = 0,
                coordinateOrigin = "PNG_TOP_LEFT",
                readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
                colorFormat = "R8",
                channelCount = 1,
                channelSemantic = "R8",
                alphaSemantic = "NONE",
                maskEncoding = "GRAY8",
                fboComplete = true,
                glError = "GL_NO_ERROR",
                detail = null,
                rawReadbackBottomUp = byteArrayOf(0),
                readbackChannels = 1,
                transitionId = captureRequest.transitionId,
            )
        })
        assertTrue(serviceOne())
        assertEquals(1, capturedIds.size)
        assertEquals(1, bridge.pendingCount)
        assertTrue(serviceOne())
        assertEquals(2, capturedIds.size)
        assertEquals("capture-1", first.get().captureId)
        assertEquals("capture-2", second.get().captureId)
        assertFalse(serviceOne())
        bridge.cancel("CAPTURE_CANCELLED:test")
        var cancelledReadbacksPolled = false
        assertFalse(bridge.serviceOne(
            captureOnGlThread = { error("Cancelled capture must not submit new GPU work") },
            pollReadbacks = { cancelledReadbacksPolled = true; emptyList() },
        ))
        assertTrue(cancelledReadbacksPolled)
    }

    @Test
    fun r1_cancelledCpuProcessingStopsBeforeWritingCaptureArtifact() {
        val directory = File(System.getProperty("java.io.tmpdir"), "orb-glyph-cancel-${System.nanoTime()}")
        assertTrue(directory.mkdirs())
        val output = File(directory, "cancelled.png")
        val snapshotFingerprint = "frozen-snapshot"
        val request = TransitionMaskCaptureRequest(
            objectId = "orb_01",
            passId = WaterWorldRenderGraph.PassId.BACKGROUND,
            snapshot = WaterWorldDynamicFrameSnapshot.staticZero(),
            maskType = TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
            threshold = 0f,
            outputPath = output,
            captureId = "cancelled-capture",
            snapshotFingerprint = snapshotFingerprint,
            transitionId = "transition-test",
        )
        val readback = TransitionMaskCaptureResult(
            captureId = request.captureId,
            objectId = request.objectId,
            passId = request.passId.wireId,
            maskType = request.maskType.name,
            status = "READBACK_COMPLETE",
            visibilityStatus = "READBACK_COMPLETE",
            outputPath = output.absolutePath,
            width = request.expectedWidth,
            height = request.expectedHeight,
            threshold = 0f,
            confidence = "PENDING_CPU_PROCESSING",
            sourceSha256 = null,
            sourceTextureSha256 = null,
            renderSha256 = null,
            alphaHistogram = null,
            nonzeroPixelCount = 0L,
            coveragePixelCount = 0L,
            coordinateOrigin = "PNG_TOP_LEFT",
            readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
            colorFormat = "R8",
            channelCount = 1,
            channelSemantic = "R8_LINEAR_INTENSITY",
            alphaSemantic = "NONE",
            maskEncoding = "PNG_GRAY8_LINEAR_INTENSITY_0_255",
            fboComplete = true,
            glError = "GL_NO_ERROR",
            detail = null,
            rawReadbackBottomUp = byteArrayOf(0),
            readbackChannels = 1,
            transitionId = request.transitionId,
        )
        try {
            TransitionMaskCapture().processReadback(request, readback) { error("CAPTURE_CANCELLED:test") }
            throw AssertionError("Expected cancelled capture processing")
        } catch (expected: IllegalStateException) {
            assertEquals("CAPTURE_CANCELLED:test", expected.message)
        } finally {
            directory.deleteRecursively()
        }
        assertFalse(output.exists())
    }

    @Test
    fun t07_targetRectFitsInsideSphereAndIsCenteredAtSphereCenter() {
        val wide = OrbGlyphParticleData.computeTargetRect(626.5f, 596.3f, 422.3f, 1254f, 0.28f)
        assertEquals(626.5f, wide.centerX, 1e-3f)
        assertEquals(596.3f, wide.centerY, 1e-3f)
        assertTrue(wide.width <= 422.3f * 2f * 0.86f + 0.01f)
        assertTrue(wide.height <= 422.3f * 2f * 0.52f + 0.01f)
        val tall = OrbGlyphParticleData.computeTargetRect(626.5f, 596.3f, 422.3f, 1254f, 0.90f)
        assertEquals(422.3f * 2f * 0.52f, tall.height, 0.05f)
        assertEquals(0.90f, tall.height / tall.width, 1e-3f)
    }

    @Test
    fun t08_sixKeyframeTimelineAndPreparationLifecycleMatchV2Contract() {
        assertEquals(listOf(0L, 320L, 960L, 1760L, 2560L, 3200L), OrbGlyphTransitionController.KeyframeId.entries.map { it.timeMs })
        assertEquals(30_000L, OrbGlyphTransitionController.DEFAULT_PREPARE_TIMEOUT_MS)
        assertEquals(8_000L, OrbGlyphTransitionController.DEFAULT_WATCHDOG_MS)
        val kf01 = OrbGlyphTransitionController.evaluateAtElapsedMs(0f)
        val kf02 = OrbGlyphTransitionController.evaluateAtElapsedMs(400f)
        val kf03 = OrbGlyphTransitionController.evaluateAtElapsedMs(960f)
        val kf04 = OrbGlyphTransitionController.evaluateAtElapsedMs(1760f)
        val kf05 = OrbGlyphTransitionController.evaluateAtElapsedMs(2990f)
        val kf06 = OrbGlyphTransitionController.evaluateAtElapsedMs(3200f)
        assertEquals(0f, kf01.orbErase, 1e-4f)
        assertEquals(0f, kf01.glyphOpacity, 1e-4f)
        assertTrue(kf02.particleIn > 0f)
        assertTrue(kf03.orbErase > 0.99f)
        assertEquals(1f, kf04.glyphSkeletonProgress, 1e-4f)
        assertTrue(kf04.glyphFillProgress < 0.01f)
        assertTrue(kf05.glyphOpacity > 0.9f)
        assertEquals(1f, kf06.glyphOpacity, 1e-4f)
        assertEquals(1f, kf06.glyphFillProgress, 1e-4f)

        val controller = OrbGlyphTransitionController()
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(10), nowNs = 1_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.PREPARING, controller.state)
        controller.beginCapturingSources(nowNs = 2_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES, controller.state)
        controller.markReadyToCommit(nowNs = 2_500_000_000L)
        controller.beginT0Presentation(nowNs = 2_700_000_000L)
        controller.startRunning(nowNs = 3_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.RUNNING, controller.update(nowNs = 3_500_000_000L).state)
        assertEquals(OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING, controller.update(nowNs = 6_200_000_000L).state)
        assertEquals(OrbGlyphTransitionController.TransitionState.COMPLETE, controller.confirmFinalPresentation(nowNs = 6_201_000_000L).state)
        assertTrue(controller.isOverlayActive)
    }

    @Test
    fun r2_glyphCompletionParticleMorphAndFinalTakeoverShareMonotonicProgress() {
        val normalSteps = (1760..2560 step 16).map(Int::toFloat) + listOf(2860f, 3200f)
        val skippedFrames = listOf(0f, 1760f, 2160f, 2560f, 3200f)
        for (timeline in listOf(normalSteps, skippedFrames)) {
            var previous = 0f
            for (elapsed in timeline) {
                val frame = OrbGlyphTransitionController.evaluateAtElapsedMs(elapsed)
                assertEquals("glyph opacity at $elapsed ms", frame.glyphCompletionProgress, frame.glyphOpacity, 0f)
                assertEquals("particle target morph at $elapsed ms", frame.glyphCompletionProgress, frame.glyphFillProgress, 0f)
                assertTrue("glyph completion retreated at $elapsed ms", frame.glyphCompletionProgress >= previous)
                assertEquals(
                    "particle handoff at $elapsed ms",
                    frame.particleIn * frame.particleOut * (1f - frame.glyphCompletionProgress),
                    frame.particleAlpha,
                    1e-6f,
                )
                previous = frame.glyphCompletionProgress
            }
        }
        assertEquals(
            OrbGlyphTransitionController.evaluateAtElapsedMs(2160f),
            OrbGlyphTransitionController.evaluateAtElapsedMs(2160f),
        )
        assertEquals(0f, OrbGlyphTransitionController.evaluateAtElapsedMs(1760f).glyphCompletionProgress, 0f)
        assertEquals(0.5f, OrbGlyphTransitionController.evaluateAtElapsedMs(2160f).glyphCompletionProgress, 1e-6f)
        assertEquals(1f, OrbGlyphTransitionController.evaluateAtElapsedMs(2560f).glyphCompletionProgress, 0f)
        assertEquals(0f, OrbGlyphTransitionController.evaluateAtElapsedMs(2560f).particleAlpha, 0f)

        val controller = OrbGlyphTransitionController()
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(1), nowNs = 1_000_000_000L)
        controller.beginCapturingSources(nowNs = 1_100_000_000L)
        controller.markReadyToCommit(nowNs = 1_200_000_000L)
        controller.beginT0Presentation(nowNs = 1_300_000_000L)
        controller.startRunning(nowNs = 1_400_000_000L)
        val partial = controller.update(nowNs = 3_560_000_000L)
        assertEquals(0.5f, partial.glyphCompletionProgress, 1e-5f)
        assertEquals(partial, controller.update(nowNs = 3_560_000_000L))
        controller.update(nowNs = 4_700_000_000L)
        val finished = controller.confirmFinalPresentation(nowNs = 4_710_000_000L)
        assertEquals(1f, finished.glyphCompletionProgress, 0f)
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(6), nowNs = 5_000_000_000L)
        assertEquals(0f, controller.update(nowNs = 5_100_000_000L).glyphCompletionProgress, 0f)
    }

    @Test
    fun t09_timeoutAndRecoveryStatesAreExplicitAndRetriggerable() {
        val controller = OrbGlyphTransitionController()
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(0), nowNs = 1_000_000_000L)
        val preparationTimeout = controller.update(nowNs = 31_001_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.RECOVERING, controller.state)
        assertEquals(OrbGlyphTransitionController.TransitionState.RECOVERING, preparationTimeout.state)
        assertEquals(OrbGlyphTransitionController.TransitionErrorCode.TRANSITION_TIMEOUT, controller.lastErrorCode)
        controller.finishRecovery()
        assertEquals(OrbGlyphTransitionController.TransitionState.FAILED, controller.state)

        controller.beginPreparing(DemoSpeciesCatalog.byIndex(1), nowNs = 40_000_000_000L)
        controller.markReadyToCommit(nowNs = 40_500_000_000L)
        controller.beginT0Presentation(nowNs = 40_700_000_000L)
        controller.startRunning(nowNs = 41_000_000_000L)
        controller.update(nowNs = 49_001_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.RECOVERING, controller.state)
        controller.finishRecovery()
        assertEquals(OrbGlyphTransitionController.TransitionState.FAILED, controller.state)
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(2), nowNs = 50_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.PREPARING, controller.state)
        assertEquals(null, controller.lastErrorCode)

        controller.fail(OrbGlyphTransitionController.TransitionErrorCode.CONTEXT_LOST, "GL_CONTEXT_RECREATED_DURING_TRANSITION")
        assertEquals(OrbGlyphTransitionController.TransitionState.RECOVERING, controller.state)
        controller.finishRecovery()
        assertEquals(OrbGlyphTransitionController.TransitionState.FAILED, controller.state)
        assertEquals(OrbGlyphTransitionController.TransitionErrorCode.CONTEXT_LOST, controller.lastErrorCode)

        controller.beginPreparing(DemoSpeciesCatalog.byIndex(3), nowNs = 60_000_000_000L)
        controller.markReadyToCommit(nowNs = 60_500_000_000L)
        controller.beginT0Presentation(nowNs = 60_700_000_000L)
        controller.startRunning(nowNs = 61_000_000_000L)
        controller.cancel("CANCELLED_BY_RETRIGGER")
        assertEquals(OrbGlyphTransitionController.TransitionState.CANCELLED, controller.state)
        assertEquals(OrbGlyphTransitionController.TransitionErrorCode.CANCELLED_BY_RETRIGGER, controller.lastErrorCode)
    }

    @Test
    fun r1_pauseResumeExcludesActivityPauseFromPreparationAndAnimationDeadlines() {
        val controller = OrbGlyphTransitionController()
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(0), nowNs = 1_000_000_000L)
        controller.pauseClock(nowNs = 2_000_000_000L)
        assertEquals(1_000L, controller.preparationElapsedMs(nowNs = 2_000_000_000L))
        assertEquals(38_000_000_000L, controller.resumeClock(nowNs = 40_000_000_000L))
        assertFalse(controller.preparationExpired(nowNs = 40_001_000_000L))
        controller.markReadyToCommit(nowNs = 40_500_000_000L)
        controller.beginT0Presentation(nowNs = 40_700_000_000L)
        controller.startRunning(nowNs = 41_000_000_000L)
        controller.pauseClock(nowNs = 42_000_000_000L)
        assertEquals(58_000_000_000L, controller.resumeClock(nowNs = 100_000_000_000L))
        val resumed = controller.update(nowNs = 101_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.RUNNING, resumed.state)
        assertEquals(2000f, resumed.elapsedMs, 0.01f)
    }

    @Test
    fun t10_transitionShadersHaveNoDeadUniformsOrForbiddenTransitionReads() {
        val programs = listOf(
            "objectDissolveStencil" to (WaterWorldShaders.FULLSCREEN_VERTEX to OrbGlyphShaders.OBJECT_DISSOLVE_STENCIL_FRAGMENT),
            "particle" to (OrbGlyphShaders.PARTICLE_VERTEX to OrbGlyphShaders.PARTICLE_FRAGMENT),
            "energyStream" to (OrbGlyphShaders.ENERGY_STREAM_VERTEX to OrbGlyphShaders.ENERGY_STREAM_FRAGMENT),
            "finalGlyph" to (WaterWorldShaders.FULLSCREEN_VERTEX to OrbGlyphShaders.FINAL_GLYPH_FRAGMENT),
        )
        for ((name, pair) in programs) {
            assertTrue(pair.first.startsWith("#version 300 es"))
            assertTrue(pair.second.startsWith("#version 300 es"))
            val combined = HashMap<String, Int>()
            parseDeclaredAndReadUniforms(pair.first).forEach { (uniform, count) -> combined[uniform] = (combined[uniform] ?: 0) + count }
            parseDeclaredAndReadUniforms(pair.second).forEach { (uniform, count) -> combined[uniform] = (combined[uniform] ?: 0) + count }
            val unused = combined.filterValues { it == 0 }.keys
            assertTrue("Transition shader '$name' has dead uniforms: $unused", unused.isEmpty())
        }
        val root = resolveWorkspaceRoot()
        val sourceDir = File(root, "app/src/main/java/com/example/waterworld/transition")
        val allSources = sourceDir.listFiles()?.joinToString("\n") { it.readText() }.orEmpty()
        val pboSource = File(sourceDir, "TransitionPboReadbackQueue.kt").readText()
        assertTrue("The bounded PBO reader owns GPU readPixels calls", pboSource.contains("GLES30.glReadPixels"))
        assertEquals(1, Regex("GLES30\\.glReadPixels").findAll(allSources).count())
        assertFalse(allSources.contains("PixelCopy"))
        assertFalse(allSources.contains("WaterWorldMotionTimeline"))
        assertFalse(allSources.contains("Vogel"))
        assertFalse(File(sourceDir, "OrbGlyphParticleData.kt").readText().contains("4096"))
        // P0-2: energy streams are indexed 3D triangle meshes (2 triangles per quad, explicit indices),
        // not triangle-strip ribbons with a hard-coded z = 0.
        assertTrue(allSources.contains("GL_TRIANGLES"))
        assertTrue(allSources.contains("GL_UNSIGNED_SHORT"))
        assertFalse(allSources.contains("GL_TRIANGLE_STRIP"))
    }
}
