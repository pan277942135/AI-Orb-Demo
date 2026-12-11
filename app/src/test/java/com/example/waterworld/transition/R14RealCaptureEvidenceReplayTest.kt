package com.example.waterworld.transition

import android.content.res.AssetManager
import com.example.waterworld.TransitionMaskBindingKey
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import com.example.waterworld.WaterWorldRenderGraph
import com.example.waterworld.WaterWorldSceneBindings
import com.example.waterworld.WaterWorldStaticRenderer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import kotlin.math.floor

/** Replays the frozen device masks through the same CPU capture producer and production consumers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R14RealCaptureEvidenceReplayTest {
    private data class MaskEntry(
        val capture: JSONObject,
        val evidence: JSONObject,
    )

    private data class EvidenceZip(
        val file: File,
        val zip: ZipFile,
        val entriesByName: Map<String, java.util.zip.ZipEntry>,
        val capturesById: Map<String, MaskEntry>,
        val attemptJournal: JSONObject,
        val sourceRegistry: JSONObject,
        val sourceObjects: JSONObject,
        val layerManifest: JSONObject,
        val atlasManifest: JSONObject,
        val sceneSnapshot: JSONObject,
        val prewarmManifest: JSONObject,
        val buildIdentity: JSONObject,
    ) : AutoCloseable {
        fun bytes(path: String): ByteArray {
            val entry = checkNotNull(entriesByName[path]) { "EVIDENCE_MEMBER_MISSING:$path" }
            return zip.getInputStream(entry).use { input ->
                val content = input.readBytes()
                check(content.size.toLong() == entry.size) { "EVIDENCE_MEMBER_SIZE_MISMATCH:$path" }
                val crc = CRC32().apply { update(content) }.value
                check(crc == entry.crc) { "EVIDENCE_MEMBER_CRC_MISMATCH:$path" }
                content
            }
        }

        override fun close() = zip.close()
    }

    @Test
    fun frozenHuaweiCaptureReplaysThroughProductionCoordinatorAndAllSpeciesConsumers() {
        val evidencePath = System.getenv("R1_4_EVIDENCE_ZIP").orEmpty()
        assumeTrue("Set R1_4_EVIDENCE_ZIP to replay the user's original device Evidence", evidencePath.isNotBlank())
        val evidenceFile = File(evidencePath)
        assumeTrue("Evidence ZIP is not readable: $evidencePath", evidenceFile.isFile && evidenceFile.canRead())

        val zip = openAndVerifyEvidence(evidenceFile)
        try {
            val app = RuntimeEnvironment.getApplication()
            val assets = app.assets
            val visualResources = OrbGlyphVisualExecutionResources.load(assets)
            val bindings = productionBindingsFromSnapshot(zip)
            val frame = frameFromEvidence(zip.sceneSnapshot)
            val scene = TransitionSceneSnapshot.create(
                transitionId = zip.prewarmManifest.getString("prewarmId"),
                sceneGeneration = zip.sceneSnapshot.getLong("sceneGeneration"),
                glContextGeneration = zip.sceneSnapshot.getLong("glContextGeneration"),
                presentedFrameId = null,
                frame = frame,
                bindings = bindings,
                sphereCenterPx = floats(zip.sceneSnapshot.getJSONArray("sphereCenterPx")),
                sphereRadiusPx = zip.sceneSnapshot.getDouble("sphereRadiusPx").toFloat(),
                canvasSize = zip.sceneSnapshot.getInt("canvasSize"),
            )
            assertEquals(zip.sceneSnapshot.getString("bindingFingerprint"), scene.bindingFingerprint)
            assertEquals(zip.sceneSnapshot.getString("snapshotFingerprint"), scene.snapshotFingerprint)
            assertEquals(zip.prewarmManifest.getString("snapshotFingerprint"), scene.snapshotFingerprint)

            val contractText = assets.open("transition_contracts/particle_source_contract.json").use {
                it.readBytes().toString(Charsets.UTF_8)
            }
            assertEquals(
                zip.prewarmManifest.getString("sourceContractSha256"),
                sha256(contractText.toByteArray(Charsets.UTF_8)),
            )
            val specs = TransitionRuntimeContract.loadParticleGroups(contractText, bindings)
            assertProductionRegistryMatchesEvidence(specs, zip.sourceRegistry)
            val outputDirectory = Files.createTempDirectory("r1-4-real-capture-replay-").toFile()
            var sources: TransitionSourceCaptureBundle? = null
            try {
                sources = TransitionSourceCaptureCoordinator.capture(
                    bindings = bindings,
                    specs = specs,
                    sourceContractSha256 = zip.prewarmManifest.getString("sourceContractSha256"),
                    snapshot = frame,
                    snapshotFingerprint = scene.snapshotFingerprint,
                    outputDirectory = outputDirectory,
                    sphereCenterPx = floats(zip.sceneSnapshot.getJSONArray("sphereCenterPx")),
                    sphereInnerRadiusPx = WaterWorldSceneBindings.loadScene(sceneRoot()).opticalConfig.sphereInnerRadiusPx,
                    capture = { request -> replayMaskCallback(zip, request) },
                    transitionId = zip.prewarmManifest.getString("prewarmId"),
                    sceneGeneration = scene.sceneGeneration,
                    glContextGeneration = scene.glContextGeneration,
                )
                val captureBundle = checkNotNull(sources)
                assertEquals(82, captureBundle.sourceMaskCount)
                assertEquals(56, captureBundle.drawBindingCount)
                assertEquals(38, captureBundle.groups.size)
                assertEquals(78, captureBundle.groups.sumOf { it.objectSources.size })
                assertEquals(46, captureBundle.dissolveObjectIds.size)
                assertEquals(46, captureBundle.objectMaskAtlas.layers.size)
                assertEquals(5, captureBundle.residentUnions.size)
                assertEquals(13, captureBundle.residentUnions.sumOf { it.segmentIds.size })
                assertEquals(32, captureBundle.coreVolumeSliceCount)
                assertEquals(0L, captureBundle.objectMaskAtlas.roundTripDifferencePixelCount)
                assertVolumeSliceSemantics(
                    captureBundle,
                    zip,
                    center = floats(zip.sceneSnapshot.getJSONArray("sphereCenterPx")),
                    innerRadiusPx = WaterWorldSceneBindings.loadScene(sceneRoot()).opticalConfig.sphereInnerRadiusPx,
                    canvasSize = zip.sceneSnapshot.getInt("canvasSize").toFloat(),
                )
                assertAtlasMatchesOriginalEvidence(captureBundle, zip)
                assertResidentUnionsMatchOriginalEvidence(captureBundle, zip, outputDirectory)

                val fishSeeds = seedParityRows(captureBundle)
                val seedDiffs = fishSeeds.filter { it.getLong("groupSeed") != it.getLong("atlasSeed") }
                assertEquals(4, seedDiffs.size)
                fishSeeds.forEach { row ->
                    assertEquals(
                        "coverage sampler seed:${row.getString("sourceObjectId")}",
                        row.getLong("expectedCoverageSamplingSeed"),
                        row.getLong("sourceSamplingSeed"),
                    )
                    assertEquals(
                        "source/atlas seed:${row.getString("sourceObjectId")}",
                        row.getLong("sourceSamplingSeed"),
                        row.getLong("atlasSeed"),
                    )
                }

                val evidenceAttemptSeed = zip.attemptJournal.getLong("seed")
                val baselineMode = System.getenv("R1_4_EXPECT_BASELINE_REJECTION") == "1"
                if (baselineMode) {
                    val species = DemoSpeciesCatalog.SPECIES.single { it.speciesKey == "chinese_perch" }
                    val glyph = OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets)
                    var observedFailureMessage: String? = null
                    try {
                        val data = buildParticleData(
                            captureBundle, glyph, visualResources,
                            zip.sceneSnapshot.getJSONArray("sphereCenterPx"),
                            zip.sceneSnapshot.getDouble("sphereRadiusPx").toFloat(),
                            zip.sceneSnapshot.getInt("canvasSize"), evidenceAttemptSeed,
                        )
                        val failure = runCatching {
                            TransitionParticleLineageValidator.validate(
                                sources = captureBundle,
                                data = data,
                                visualResources = visualResources,
                                attemptId = zip.attemptJournal.getString("attemptId"),
                            )
                        }.exceptionOrNull()
                        assertNotNull(failure)
                        assertTrue(
                            failure?.message.orEmpty().startsWith(
                                "SOURCE_LINEAGE_VALIDATION_FAILED:OBJECT_MASK_ATLAS_CONTRACT_MISMATCH:WW_FISH_01:layerIdentityMaskOrDrawState",
                            ),
                        )
                        assertEquals(
                            zip.attemptJournal.getString("errorDetail"),
                            failure?.message,
                        )
                        observedFailureMessage = failure?.message
                    } finally {
                        glyph.recycle()
                    }
                    writeParityReportIfRequested(
                        zip, captureBundle, fishSeeds, outputDirectory,
                        replayStatus = "OLD_IMPLEMENTATION_REPRODUCED",
                        validatedCombinations = 0,
                        validatorErrorDetail = observedFailureMessage,
                    )
                    return
                }

                TransitionParticleLineageValidator.validatePrewarmCaptureSources(
                    sources = captureBundle,
                    visualResources = visualResources,
                    attemptId = zip.prewarmManifest.getString("prewarmId"),
                )

                val attemptSeeds = listOf(evidenceAttemptSeed, 0x51A7E5EEDL, 0x21C0FFEE1234L).distinct()
                assertEquals(3, attemptSeeds.size)
                var validatedCombinations = 0
                for (species in DemoSpeciesCatalog.SPECIES) {
                    val authoredStrokes = if (species.speciesKey == "crucian_carp") visualResources.requireForCrucian() else null
                    val glyph = OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets, authoredStrokes)
                    try {
                        for ((seedIndex, seed) in attemptSeeds.withIndex()) {
                            val attemptId = "r1.4-${species.speciesKey}-$seedIndex"
                            val data = buildParticleData(
                                captureBundle, glyph, visualResources,
                                zip.sceneSnapshot.getJSONArray("sphereCenterPx"),
                                zip.sceneSnapshot.getDouble("sphereRadiusPx").toFloat(),
                                zip.sceneSnapshot.getInt("canvasSize"), seed,
                            )
                            val receipt = TransitionParticleLineageValidator.validate(
                                sources = captureBundle,
                                data = data,
                                visualResources = visualResources,
                                attemptId = attemptId,
                            )
                            assertEquals(32768, receipt.particleCount)
                            assertEquals(46, receipt.sourceObjectCount)
                            assertEquals(38, receipt.sourceGroupCount)
                            assertEquals(38, receipt.energyStreamCount)
                            assertEquals(32, receipt.volumeSliceCount)
                            assertEquals(visualResources.resourceVersion, receipt.contractVersion)
                            assertEquals(attemptId, receipt.attemptId)
                            val glyphReceipt = TransitionGlyphReadyReceipt(
                                width = glyph.width,
                                height = glyph.height,
                                coverageStatus = glyph.glyphCoverageStatus,
                                fontSha256ByName = glyph.glyphFontSha256,
                                glyphMaskIdentitySha256 = glyph.identitySha256(),
                            )
                            assertTrue(
                                "${species.speciesKey}/$seedIndex ReadyBundle CPU contract",
                                TransitionReadyBundleCpuContract.isValid(
                                    captureBundle, glyphReceipt, data, receipt, visualResources,
                                ),
                            )
                            if (validatedCombinations == 0) assertProductionNegativeCases(
                                captureBundle, data, visualResources, glyphReceipt, receipt,
                            )
                            validatedCombinations++
                        }
                    } finally {
                        glyph.recycle()
                    }
                }
                assertEquals(45, validatedCombinations)
                writeParityReportIfRequested(
                    zip, captureBundle, fishSeeds, outputDirectory,
                    replayStatus = "FIXED_PRODUCTION_CONSUMERS_PASS",
                    validatedCombinations = validatedCombinations,
                )
            } finally {
                runCatching { sources?.maskEvidenceWriter?.finish(180L) }
                outputDirectory.deleteRecursively()
            }
        } finally {
            zip.close()
        }
    }

    private fun openAndVerifyEvidence(file: File): EvidenceZip {
        assertEquals(3_484_732L, file.length())
        assertEquals(
            "671c10d13dcfdfc22e88a41068f370da93b60241eb3f3d82982e34739b9662b8",
            sha256(file.readBytes()),
        )
        val zip = ZipFile(file)
        try {
            val entries = zip.entries().asSequence().filterNot { it.isDirectory }.associateBy { it.name }
            assertEquals(136, entries.size)
            val manifest = JSONObject(readText(zip, entries, "partial_evidence_manifest.json"))
            assertEquals(135, manifest.getInt("includedFileCount"))
            assertEquals(0, manifest.getInt("unavailableFileCount"))
            val files = manifest.getJSONArray("files")
            assertEquals(135, files.length())
            val manifestedPaths = LinkedHashSet<String>()
            for (index in 0 until files.length()) {
                val row = files.getJSONObject(index)
                val path = row.getString("path")
                assertTrue("duplicate manifest path $path", manifestedPaths.add(path))
                val content = readBytes(zip, entries, path)
                assertEquals("size:$path", row.getLong("bytes"), content.size.toLong())
                assertEquals("sha:$path", row.getString("sha256"), sha256(content))
            }
            assertEquals(entries.keys, manifestedPaths + "partial_evidence_manifest.json")

            val captureManifest = JSONObject(readText(zip, entries, "transition_mask_capture_manifest.json"))
            val pngManifest = JSONObject(readText(zip, entries, "transition_mask_evidence_manifest.json"))
            assertEquals(82, captureManifest.getInt("captureCount"))
            assertEquals(82, pngManifest.getInt("expectedCaptureCount"))
            assertEquals(82, pngManifest.getInt("completedCaptureCount"))
            assertEquals(0, pngManifest.getInt("failedCaptureCount"))
            assertEquals("COMPLETE", pngManifest.getString("status"))
            val pngById = JSONArray(pngManifest.getJSONArray("captures").toString())
            val pngRows = (0 until pngById.length()).associate { pngById.getJSONObject(it).getString("captureId") to pngById.getJSONObject(it) }
            val captureRows = captureManifest.getJSONArray("masks")
            assertEquals(82, captureRows.length())
            val decodedCaptureIds = HashSet<String>()
            for (index in 0 until captureRows.length()) {
                val row = captureRows.getJSONObject(index)
                val id = row.getString("captureId")
                assertTrue("duplicate capture $id", decodedCaptureIds.add(id))
                val pngRow = checkNotNull(pngRows[id]) { "PNG_MANIFEST_ROW_MISSING:$id" }
                assertEquals("COMPLETE", row.getString("status"))
                assertEquals("COMPLETE", pngRow.getString("status"))
                val png = readBytes(zip, entries, row.getString("outputPath"))
                assertEquals(pngRow.getString("pngSha256"), sha256(png))
                val r8 = decodePngR8(png, row.getInt("width"), row.getInt("height"))
                assertEquals(row.getString("rawMaskSha256"), sha256(r8))
                assertEquals(row.getLong("nonzeroPixelCount"), r8.count { it.toInt() != 0 }.toLong())
            }

            val layerManifest = JSONObject(readText(zip, entries, "object_mask_layer_manifest.json"))
            val atlasManifest = JSONObject(readText(zip, entries, "object_mask_atlas_manifest.json"))
            assertEquals(46, layerManifest.getInt("actualDissolveObjectCount"))
            assertEquals(0, layerManifest.getInt("missingObjectMaskCount"))
            assertEquals(0, layerManifest.getLong("atlasRoundTripDifferencePixelCount"))
            verifyAtlasCrops(zip, entries, layerManifest, atlasManifest)

            return EvidenceZip(
                file = file,
                zip = zip,
                entriesByName = entries,
                capturesById = (0 until captureRows.length()).associate { index ->
                    val row = captureRows.getJSONObject(index)
                    row.getString("captureId") to MaskEntry(row, checkNotNull(pngRows[row.getString("captureId")]))
                },
                attemptJournal = JSONObject(readText(zip, entries, "attempt_journal.json")),
                sourceRegistry = JSONObject(readText(zip, entries, "transition_source_registry.json")),
                sourceObjects = JSONObject(readText(zip, entries, "transition_source_object_manifest.json")),
                layerManifest = layerManifest,
                atlasManifest = atlasManifest,
                sceneSnapshot = JSONObject(readText(zip, entries, "transition_scene_snapshot.json")),
                prewarmManifest = JSONObject(readText(zip, entries, "prewarm_cache_manifest.json")),
                buildIdentity = JSONObject(readText(zip, entries, "build_identity.json")),
            )
        } catch (failure: Throwable) {
            zip.close()
            throw failure
        }
    }

    private fun verifyAtlasCrops(
        zip: ZipFile,
        entries: Map<String, java.util.zip.ZipEntry>,
        layers: JSONObject,
        atlas: JSONObject,
    ) {
        val pageSpecs = atlas.getJSONArray("pages")
        val pageBytes = HashMap<Int, ByteArray>()
        val pageWidths = HashMap<Int, Int>()
        for (pageIndex in 0 until pageSpecs.length()) {
            val spec = pageSpecs.getJSONObject(pageIndex)
            val index = spec.getInt("page")
            val bytes = readBytes(zip, entries, "source_masks/object_mask_atlas_pages/page_${index.toString().padStart(2, '0')}.r8")
            assertEquals(spec.getInt("memoryBytes"), bytes.size)
            assertEquals(spec.getInt("width") * spec.getInt("height"), bytes.size)
            pageBytes[index] = bytes
            pageWidths[index] = spec.getInt("width")
        }
        val capture = JSONObject(readText(zip, entries, "transition_mask_capture_manifest.json"))
        val captureById = (0 until capture.getJSONArray("masks").length()).associate { index ->
            val row = capture.getJSONArray("masks").getJSONObject(index)
            row.getString("captureId") to row
        }
        val rows = layers.getJSONArray("objects")
        assertEquals(46, rows.length())
        for (index in 0 until rows.length()) {
            val layer = rows.getJSONObject(index)
            val maskRow = checkNotNull(captureById[layer.getString("maskId")]) {
                "ATLAS_CAPTURE_ROW_MISSING:${layer.getString("maskId")}"
            }
            val original = decodePngR8(readBytes(zip, entries, maskRow.getString("outputPath")), maskRow.getInt("width"), maskRow.getInt("height"))
            val bounds = layer.getJSONObject("sourceBounds")
            val rect = layer.getJSONObject("atlasRect")
            assertEquals(bounds.getInt("width"), rect.getInt("width"))
            assertEquals(bounds.getInt("height"), rect.getInt("height"))
            val page = checkNotNull(pageBytes[layer.getInt("atlasPage")])
            val pageWidth = checkNotNull(pageWidths[layer.getInt("atlasPage")])
            val fullWidth = maskRow.getInt("width")
            for (dy in 0 until rect.getInt("height")) {
                val originalOffset = (bounds.getInt("top") + dy) * fullWidth + bounds.getInt("left")
                val atlasOffset = (rect.getInt("y") + dy) * pageWidth + rect.getInt("x")
                assertArrayEquals(
                    "atlas crop parity:${layer.getString("sourceObjectId")}:$dy",
                    original.copyOfRange(originalOffset, originalOffset + rect.getInt("width")),
                    page.copyOfRange(atlasOffset, atlasOffset + rect.getInt("width")),
                )
            }
            assertEquals(layer.getString("maskSha256"), sha256(original))
            assertEquals(layer.getString("decodedMaskSha256"), sha256(original))
        }
    }

    private fun productionBindingsFromSnapshot(zip: EvidenceZip): List<TransitionMaskBindingKey> {
        val snapshot = zip.sceneSnapshot
        val transforms = snapshot.getJSONArray("drawBindings")
        val transformById = (0 until transforms.length()).associate { index ->
            val row = transforms.getJSONObject(index)
            row.getString("objectId") to floats(row.getJSONArray("modelMatrix"))
        }
        val scene = WaterWorldSceneBindings.loadScene(sceneRoot())
        assertEquals(56, scene.bindings.size)
        val bindings = scene.bindings.map { binding ->
            TransitionMaskBindingKey(
                objectId = binding.objectId,
                passId = binding.passId,
                materialName = binding.materialName,
                shaderProgram = binding.shaderProgram,
                meshPath = binding.meshPath,
                texturePath = binding.texturePath,
                textureSha256 = binding.textureSha256,
                modelMatrix = checkNotNull(transformById[binding.objectId]) { "SNAPSHOT_BINDING_MISSING:${binding.objectId}" }.toList(),
                alphaCutoff = binding.alphaCutoff,
                sphereClip = binding.sphereClip,
                hypothesisStatus = binding.hypothesisStatus,
                sourceColor = binding.tint.toList(),
                depthTest = binding.depthTest,
                depthWrite = binding.depthWrite,
                blendMode = binding.blendMode.name,
            )
        }
        assertEquals(56, transformById.size)
        assertEquals(
            snapshot.getString("bindingFingerprint"),
            TransitionSceneSnapshot.bindingFingerprint(bindings),
        )
        val sourceRows = zip.sourceObjects.getJSONArray("objects")
        val objectRows = (0 until sourceRows.length()).map { sourceRows.getJSONObject(it) }
            .filter { it.getString("sourceCategory") != "CORE_VOLUME" }
            .associateBy { it.getString("sourceObjectId") }
        assertEquals(46, objectRows.size)
        objectRows.forEach { (objectId, row) ->
            assertEquals(row.getJSONArray("sourceTransform").toString(), JSONArray(transformById.getValue(objectId).toList()).toString())
        }
        return bindings
    }

    private fun frameFromEvidence(snapshot: JSONObject): WaterWorldDynamicFrameSnapshot {
        val frame = WaterWorldDynamicFrameSnapshot.staticZero()
        val motion = snapshot.getJSONObject("motion")
        assertEquals(snapshot.getLong("frameId"), frame.frameId)
        assertEquals(snapshot.getDouble("timeSeconds"), frame.globalTimeSeconds, 0.0)
        assertEquals(snapshot.getBoolean("staticReferenceMode"), frame.staticReferenceMode)
        assertEquals(motion.getLong("randomSeed"), frame.randomSeed)
        assertEquals(motion.getString("provenance"), frame.provenance)
        assertEquals(motion.getInt("elementCount"), frame.elementStates.size)
        assertEquals(motion.getInt("dependencyCount"), frame.dependencyStates.size)
        assertEquals(motion.getInt("coreVolumeSliceCount"), frame.coreState.sliceCount)
        assertEquals(motion.getString("coreVolumeSliceSemantics"), frame.coreState.sliceSemantics)
        assertEquals(motion.getDouble("coreRotationAngleDeg"), frame.coreState.rotationAngleDeg.toDouble(), 0.0)
        assertEquals(motion.getString("coreFilamentStatus"), frame.coreState.filamentStatus)
        val offsets = motion.getJSONArray("waterNormalOffset")
        assertEquals(offsets.getDouble(0), frame.waterOptics.waterNormalOffsetU.toDouble(), 0.0)
        assertEquals(offsets.getDouble(1), frame.waterOptics.waterNormalOffsetV.toDouble(), 0.0)
        assertEquals(motion.getDouble("causticsPhaseRad"), frame.waterOptics.causticsPhaseRad.toDouble(), 0.0)
        val scene = TransitionSceneSnapshot.create(
            transitionId = snapshot.getString("transitionId"),
            sceneGeneration = snapshot.getLong("sceneGeneration"),
            glContextGeneration = snapshot.getLong("glContextGeneration"),
            presentedFrameId = null,
            frame = frame,
            bindings = productionBindingsFromSnapshotOnly(snapshot),
            sphereCenterPx = floats(snapshot.getJSONArray("sphereCenterPx")),
            sphereRadiusPx = snapshot.getDouble("sphereRadiusPx").toFloat(),
            canvasSize = snapshot.getInt("canvasSize"),
        )
        assertEquals(snapshot.getString("snapshotFingerprint"), scene.snapshotFingerprint)
        return frame
    }

    private fun productionBindingsFromSnapshotOnly(snapshot: JSONObject): List<TransitionMaskBindingKey> {
        val transforms = snapshot.getJSONArray("drawBindings")
        val transformById = (0 until transforms.length()).associate { index ->
            val row = transforms.getJSONObject(index)
            row.getString("objectId") to floats(row.getJSONArray("modelMatrix"))
        }
        return WaterWorldSceneBindings.loadScene(sceneRoot()).bindings.map { binding ->
            TransitionMaskBindingKey(
                binding.objectId, binding.passId, binding.materialName, binding.shaderProgram,
                binding.meshPath, binding.texturePath, binding.textureSha256,
                checkNotNull(transformById[binding.objectId]).toList(), binding.alphaCutoff, binding.sphereClip,
                binding.hypothesisStatus, binding.tint.toList(), binding.depthTest, binding.depthWrite,
                binding.blendMode.name,
            )
        }
    }

    private fun assertProductionRegistryMatchesEvidence(
        specs: List<TransitionSourceGroupSpec>,
        sourceRegistry: JSONObject,
    ) {
        assertEquals(38, specs.size)
        val rows = sourceRegistry.getJSONArray("sourceGroups")
        assertEquals(38, rows.length())
        val byId = (0 until rows.length()).associate { index ->
            val row = rows.getJSONObject(index)
            row.getString("particleGroupId") to row
        }
        specs.forEach { spec ->
            val row = checkNotNull(byId[spec.particleGroupId])
            assertEquals(spec.sourceObjectId, row.getString("sourceObjectId"))
            assertEquals(spec.deterministicSeed, row.getLong("deterministicSeed"))
            assertEquals(spec.sourceObjectIds, strings(row.getJSONArray("sourceObjectIds")))
        }
    }

    private fun replayMaskCallback(zip: EvidenceZip, request: TransitionMaskCaptureRequest): TransitionMaskCaptureResult {
        val entry = checkNotNull(zip.capturesById[request.captureId]) { "EVIDENCE_CAPTURE_MISSING:${request.captureId}" }
        val row = entry.capture
        assertEquals(row.getString("objectId"), request.objectId)
        assertEquals(row.getString("passId"), request.passId.wireId)
        assertEquals(row.getString("maskType"), request.maskType.name)
        assertEquals(row.getInt("width"), request.expectedWidth)
        assertEquals(row.getInt("height"), request.expectedHeight)
        assertEquals(zip.prewarmManifest.getString("prewarmId"), row.getString("transitionId"))
        val png = zip.bytes(row.getString("outputPath"))
        assertEquals(entry.evidence.getString("pngSha256"), sha256(png))
        val pixels = decodePngR8(png, request.expectedWidth, request.expectedHeight)
        assertEquals(row.getString("rawMaskSha256"), sha256(pixels))
        val histogramJson = row.optJSONArray("alphaHistogram")
        val histogram = histogramJson?.let { values -> LongArray(values.length()) { values.getLong(it) } }
        val captureIdentityJson = row.optJSONObject("captureIdentity")
        val captureIdentity = captureIdentityJson?.let {
            TransitionCaptureIdentity(
                captureId = it.getString("captureId"),
                sessionId = it.getString("sessionId"),
                sceneGeneration = it.getLong("sceneGeneration"),
                glContextGeneration = it.getLong("glContextGeneration"),
                snapshotFingerprint = it.getString("snapshotFingerprint"),
                sequence = it.getLong("sequence"),
            )
        }
        return TransitionMaskCaptureResult(
            captureId = request.captureId,
            objectId = request.objectId,
            passId = request.passId.wireId,
            maskType = request.maskType.name,
            status = "CAPTURED",
            visibilityStatus = row.optString("visibilityStatus"),
            outputPath = request.outputPath.absolutePath,
            width = request.expectedWidth,
            height = request.expectedHeight,
            threshold = row.optDouble("threshold", 0.0).toFloat(),
            confidence = row.optString("confidence"),
            sourceSha256 = row.optString("sourceSha256").takeIf(String::isNotBlank),
            sourceTextureSha256 = row.optString("sourceTextureSha256").takeIf(String::isNotBlank),
            renderSha256 = row.optString("renderSha256").takeIf(String::isNotBlank),
            alphaHistogram = histogram,
            nonzeroPixelCount = row.getLong("nonzeroPixelCount"),
            coveragePixelCount = row.getLong("coveragePixelCount"),
            coordinateOrigin = row.optString("coordinateOrigin"),
            readbackOrigin = row.optString("readbackOrigin"),
            colorFormat = row.optString("colorFormat").takeIf(String::isNotBlank),
            channelCount = row.optInt("channelCount").takeIf { it > 0 },
            channelSemantic = row.optString("channelSemantic").takeIf(String::isNotBlank),
            alphaSemantic = row.optString("alphaSemantic").takeIf(String::isNotBlank),
            maskEncoding = row.optString("maskEncoding").takeIf(String::isNotBlank),
            fboComplete = row.optBoolean("fboComplete"),
            glError = row.optString("glError").takeIf(String::isNotBlank),
            detail = row.optString("detail").takeIf(String::isNotBlank),
            maskPixelsTopLeft = pixels,
            transitionId = row.getString("transitionId"),
            readbackMode = row.optString("readbackMode").takeIf(String::isNotBlank),
            rawMaskSha256 = row.getString("rawMaskSha256"),
            pngSha256 = entry.evidence.getString("pngSha256"),
            captureIdentity = captureIdentity,
        )
    }

    private fun assertAtlasMatchesOriginalEvidence(sources: TransitionSourceCaptureBundle, zip: EvidenceZip) {
        val expectedLayers = zip.layerManifest.getJSONArray("objects")
        assertEquals(46, sources.objectMaskAtlas.layers.size)
        assertEquals(46, expectedLayers.length())
        val expectedById = (0 until expectedLayers.length()).associate { index ->
            val row = expectedLayers.getJSONObject(index)
            row.getString("sourceObjectId") to row
        }
        sources.objectMaskAtlas.layers.forEach { actual ->
            val expected = checkNotNull(expectedById[actual.sourceObjectId])
            assertEquals(expected.getString("maskSha256"), actual.maskSha256)
            assertEquals(expected.getString("decodedMaskSha256"), actual.decodedMaskSha256)
            assertEquals(expected.getLong("nonzeroPixelCount"), actual.nonzeroPixelCount)
            assertEquals(expected.getInt("sampleCount"), actual.sampleCount)
            assertEquals(expected.getString("maskId"), actual.maskId)
            assertEquals(expected.getString("maskType"), actual.maskType)
            assertEquals(expected.getInt("atlasPage"), actual.atlasPage)
            assertEquals(expected.getInt("renderOrder"), actual.renderOrder)
            assertEquals(expected.getLong("deterministicSeed"), actual.deterministicSeed)
            val expectedBounds = expected.getJSONObject("sourceBounds")
            assertEquals(expectedBounds.getInt("left"), actual.sourceBounds.left)
            assertEquals(expectedBounds.getInt("top"), actual.sourceBounds.top)
            assertEquals(expectedBounds.getInt("right"), actual.sourceBounds.right)
            assertEquals(expectedBounds.getInt("bottom"), actual.sourceBounds.bottom)
            val expectedRect = expected.getJSONObject("atlasRect")
            assertEquals(expectedRect.getInt("x"), actual.atlasRect.x)
            assertEquals(expectedRect.getInt("y"), actual.atlasRect.y)
            assertEquals(expectedRect.getInt("width"), actual.atlasRect.width)
            assertEquals(expectedRect.getInt("height"), actual.atlasRect.height)
        }
        val expectedPages = zip.atlasManifest.getJSONArray("pages")
        assertEquals(expectedPages.length(), sources.objectMaskAtlas.pages.size)
        for (index in 0 until expectedPages.length()) {
            val expected = expectedPages.getJSONObject(index)
            val actual = sources.objectMaskAtlas.pages[index]
            assertEquals(expected.getInt("width"), actual.width)
            assertEquals(expected.getInt("height"), actual.height)
            assertArrayEquals(
                zip.bytes("source_masks/object_mask_atlas_pages/page_${index.toString().padStart(2, '0')}.r8"),
                actual.pixelsR8,
            )
        }
    }

    private fun assertResidentUnionsMatchOriginalEvidence(
        sources: TransitionSourceCaptureBundle,
        zip: EvidenceZip,
        outputDirectory: File,
    ) {
        sources.residentUnions.forEach { union ->
            val expectedPath = "source_masks/${union.residentId}__group_union.png"
            val expectedPng = zip.bytes(expectedPath)
            val expectedPixels = decodePngR8(expectedPng, 1254, 1254)
            val actualFile = File(outputDirectory, "source_masks/${union.residentId}__group_union.png")
            val actualPng = actualFile.readBytes()
            val actualPixels = decodePngR8(actualPng, 1254, 1254)
            assertArrayEquals("resident union:${union.residentId}", expectedPixels, actualPixels)
            assertEquals(0L, union.pixelDifferenceCount)
        }
    }

    private fun assertVolumeSliceSemantics(
        sources: TransitionSourceCaptureBundle,
        zip: EvidenceZip,
        center: FloatArray,
        innerRadiusPx: Float,
        canvasSize: Float,
    ) {
        assertEquals(2, center.size)
        assertTrue(innerRadiusPx.isFinite() && innerRadiusPx > 0f)
        val sliceSources = sources.groups.flatMap { it.objectSources }
            .filter { it.sourceCategory == TransitionSourceCategory.CORE_VOLUME }
            .sortedBy { it.sliceIndex }
        assertEquals(32, sliceSources.size)
        assertEquals((0..31).toList(), sliceSources.map { it.sliceIndex })
        val records = sources.coreVolumeSlices.associateBy { it.getInt("sliceIndex") }
        assertEquals((0..31).toSet(), records.keys)

        sliceSources.forEach { source ->
            val slice = checkNotNull(source.sliceIndex)
            val captureId = "core-volume-z${slice.toString().padStart(2, '0')}"
            assertEquals("CoreVolume3D", source.sourceObjectId)
            assertEquals(listOf(captureId), source.sourceMaskIds)
            assertEquals("CORE_VOLUME_DENSITY_SLICE", source.maskType)
            assertEquals(TransitionSourceRegistry.MAPPED_VOLUME_COORDINATE_SPACE, source.coordinateSpace)
            assertEquals(256 * 256, zip.capturesById.getValue(captureId).capture.getInt("width") *
                zip.capturesById.getValue(captureId).capture.getInt("height"))
            assertTrue(source.sampleCount > 0)
            assertEquals(0, source.sourcePoints.size % TransitionSourceGroup.POINT_FLOATS)

            val record = checkNotNull(records[slice])
            val capture = zip.capturesById.getValue(captureId)
            val captureRow = capture.capture
            val localBounds = record.getJSONObject("localBounds")
            assertTrue(localBounds.getInt("left") in 0..255)
            assertTrue(localBounds.getInt("top") in 0..255)
            assertTrue(localBounds.getInt("right") in localBounds.getInt("left")..255)
            assertTrue(localBounds.getInt("bottom") in localBounds.getInt("top")..255)
            assertEquals("SPATIAL_Z_SLICE_NOT_TIME_FRAME", record.getString("sliceSemantics"))
            assertEquals(slice, record.getInt("sliceIndex"))
            assertEquals((slice + 0.5) / 32.0, record.getDouble("zNormalized"), 0.0)
            assertEquals(captureRow.getLong("nonzeroPixelCount"), record.getLong("effectiveDensityPixelCount"))
            assertEquals(source.sampleCount, record.getInt("samplePointCount"))

            val rawPixels = decodePngR8(zip.bytes(captureRow.getString("outputPath")), 256, 256)
            assertEquals(
                "volume >=128 coverage semantics:$slice",
                rawPixels.count { (it.toInt() and 0xff) >= 128 }.toLong(),
                source.coveragePixelCount,
            )
            val sceneDiameter = innerRadiusPx * 2f
            val expectedZ = (slice + 0.5f) / 32f
            for (sample in 0 until source.sampleCount) {
                val offset = sample * TransitionSourceGroup.POINT_FLOATS
                val x = source.sourcePoints[offset]
                val y = source.sourcePoints[offset + 1]
                val z = source.sourcePoints[offset + 2]
                val density = source.sourcePoints[offset + 3]
                assertTrue("volume sample x out of scene bounds: slice=$slice", x.isFinite() && x in 0f..canvasSize)
                assertTrue("volume sample y out of scene bounds: slice=$slice", y.isFinite() && y in 0f..canvasSize)
                assertEquals("volume slice z coordinate:$slice", expectedZ, z, 0.000001f)
                assertTrue("volume density must preserve nonzero R8 intensity:$slice", density.isFinite() && density in (1f / 255f)..1f)

                val localX = ((x - center[0]) / sceneDiameter + 0.5f) * 256f
                val localY = ((y - center[1]) / sceneDiameter + 0.5f) * 256f
                val pixelX = floor(localX).toInt()
                val pixelY = floor(localY).toInt()
                assertTrue("volume x failed inverse map:$slice/$sample", pixelX in 0..255)
                assertTrue("volume y failed inverse map:$slice/$sample", pixelY in 0..255)
                val sourceIntensity = rawPixels[pixelY * 256 + pixelX].toInt() and 0xff
                assertTrue("volume sample points at empty density:$slice/$sample", sourceIntensity > 0)
                assertEquals("volume sample retains R8 intensity:$slice/$sample", sourceIntensity / 255f, density, 0f)
            }
        }
    }

    private fun seedParityRows(sources: TransitionSourceCaptureBundle): List<JSONObject> {
        val layers = sources.objectMaskAtlas.layersByObjectId
        return sources.groups.filter { it.spec.category == TransitionSourceCategory.FISH }.map { group ->
            val source = group.objectSources.single()
            val atlas = checkNotNull(layers[source.sourceObjectId])
            JSONObject()
                .put("sourceObjectId", source.sourceObjectId)
                .put("sourceGroupId", source.sourceGroupId)
                .put("groupSeed", group.spec.deterministicSeed)
                .put("sourceSamplingSeed", source.deterministicSeed)
                .put("atlasSeed", atlas.deterministicSeed)
                .put("expectedCoverageSamplingSeed", group.spec.deterministicSeed xor FISH_COVERAGE_SEED_SALT)
                .put("sampleCount", source.sampleCount)
                .put("sourceBounds", bounds(source.bounds))
                .put("sourceMaskIds", JSONArray(source.sourceMaskIds))
                .put("maskSha256", atlas.maskSha256)
        }.sortedBy { it.getString("sourceObjectId") }
    }

    private fun writeParityReportIfRequested(
        zip: EvidenceZip,
        sources: TransitionSourceCaptureBundle,
        fishSeeds: List<JSONObject>,
        outputDirectory: File,
        replayStatus: String,
        validatedCombinations: Int,
        validatorErrorDetail: String? = null,
    ) {
        val externalReport = System.getenv("R1_4_PARITY_REPORT").orEmpty().takeIf(String::isNotBlank)?.let(::File)
        val reportFile = externalReport ?: File(outputDirectory, "REAL_CAPTURE_PRODUCER_CONSUMER_PARITY.json")
        val layerById = sources.objectMaskAtlas.layersByObjectId
        val oldSourceRows = zip.sourceObjects.getJSONArray("objects")
        val oldSourceById = (0 until oldSourceRows.length()).associate { index ->
            val row = oldSourceRows.getJSONObject(index)
            row.getString("sourceObjectId") to row
        }
        val objects = JSONArray()
        sources.groups.flatMap { it.objectSources }
            .filter { it.sourceCategory != TransitionSourceCategory.CORE_VOLUME }
            .sortedBy { it.sourceObjectId }
            .forEach { source ->
                val atlas = checkNotNull(layerById[source.sourceObjectId])
                val capture = checkNotNull(zip.capturesById[source.sourceMaskIds.first()]).capture
                val previous = checkNotNull(oldSourceById[source.sourceObjectId])
                val legacyDiff = source.sourceCategory == TransitionSourceCategory.FISH &&
                    previous.getLong("deterministicSeed") != atlas.deterministicSeed
                objects.put(JSONObject()
                    .put("sourceObjectId", source.sourceObjectId)
                    .put("sourceCategory", source.sourceCategory.name)
                    .put("sourceGroupId", source.sourceGroupId)
                    .put("sourceSegmentId", source.sourceSegmentId ?: JSONObject.NULL)
                    .put("maskIds", JSONArray(source.sourceMaskIds))
                    .put("maskType", source.maskType)
                    .put("coordinateSpace", source.coordinateSpace)
                    .put("bounds", bounds(source.bounds))
                    .put("sampleCount", source.sampleCount)
                    .put("nonzeroPixelCount", atlas.nonzeroPixelCount)
                    .put("coveragePixelCount", source.coveragePixelCount)
                    .put("pngSha256", checkNotNull(zip.capturesById[source.sourceMaskIds.first()]).evidence.getString("pngSha256"))
                    .put("r8PixelSha256", atlas.maskSha256)
                    .put("sourceSamplingSeed", source.deterministicSeed)
                    .put("atlasSeed", atlas.deterministicSeed)
                    .put("legacySourceSeedFromR1_3", previous.getLong("deterministicSeed"))
                    .put("legacyAtlasSeedFromR1_3", checkNotNull(zip.layerManifest.getJSONArray("objects").let { arr ->
                        (0 until arr.length()).map { arr.getJSONObject(it) }.single { it.getString("sourceObjectId") == source.sourceObjectId }
                    }).getLong("deterministicSeed"))
                    .put("legacyR1_3SeedMismatch", legacyDiff)
                    .put("transform", JSONArray(source.sourceTransform))
                    .put("renderOrder", source.renderOrder)
                    .put("depthTest", source.depthTest)
                    .put("depthWrite", source.depthWrite)
                    .put("blendMode", source.blendMode)
                    .put("capturePassId", capture.getString("passId"))
                    .put("sourceTextureSha256", source.sourceTextureSha256 ?: JSONObject.NULL))
            }
        val report = JSONObject()
            .put("schemaVersion", 1)
            .put("taskId", "WATER_WORLD_V21_REAL_CAPTURE_PRODUCTION_CLOSURE_R1_4")
            .put("evidenceZip", zip.file.name)
            .put("evidenceBytes", zip.file.length())
            .put("evidenceSha256", sha256(zip.file.readBytes()))
            .put("buildRevision", zip.buildIdentity.getString("buildRevision"))
            .put("productionReplay", JSONObject()
                .put("captureCoordinator", "TransitionSourceCaptureCoordinator.capture")
                .put("validator", "TransitionParticleLineageValidator.validate")
                .put("prewarmSourceValidator", "TransitionParticleLineageValidator.validatePrewarmCaptureSources")
                .put("readyBundleContract", "TransitionReadyBundleCpuContract.isValid")
                .put("originalDevicePngsReplayed", true)
                .put("decodedR8HashesVerified", 82)
                .put("originalAtlasCropsVerified", 46)
                .put("syntheticMasksUsed", false)
                .put("status", replayStatus)
                .put("validatedSpeciesCount", if (replayStatus == "FIXED_PRODUCTION_CONSUMERS_PASS") DemoSpeciesCatalog.SPECIES.size else 0)
                .put("validatedCombinations", validatedCombinations)
                .put("validatorErrorDetail", validatorErrorDetail ?: JSONObject.NULL))
            .put("sourceCounts", JSONObject()
                .put("groups", sources.groups.size)
                .put("sourceRecords", sources.groups.sumOf { it.objectSources.size })
                .put("dissolveObjects", sources.dissolveObjectIds.size)
                .put("atlasLayers", sources.objectMaskAtlas.layers.size)
                .put("residentUnions", sources.residentUnions.size)
                .put("residentSegments", sources.residentUnions.sumOf { it.segmentIds.size })
                .put("volumeSlices", sources.coreVolumeSliceCount)
                .put("sourceMaskCaptures", sources.sourceMaskCount))
            .put("nonShortCircuitFishSeedDiffs", JSONArray(fishSeeds))
            .put("objects", objects)
        check(reportFile.parentFile?.let { it.mkdirs() || it.isDirectory } != false)
        reportFile.writeText(report.toString(2) + "\n")
    }

    private fun assertProductionNegativeCases(
        sources: TransitionSourceCaptureBundle,
        validData: TransitionParticleBufferData,
        resources: OrbGlyphVisualExecutionResources,
        glyphReceipt: TransitionGlyphReadyReceipt,
        validReceipt: TransitionParticleLineageValidator.Receipt,
    ) {
        fun fails(data: TransitionParticleBufferData, code: String? = null) {
            val error = runCatching {
                TransitionParticleLineageValidator.validate(sources, data, visualResources = resources, attemptId = "r1.4-negative")
            }.exceptionOrNull()
            assertNotNull(error)
            if (code != null) assertTrue(error?.message.orEmpty().contains(code))
        }
        val fishParticle = validData.particleLineage.indexOfFirst { it.sourceCategoryForTest(sources) == TransitionSourceCategory.FISH }
        assertTrue(fishParticle >= 0)
        fails(validData.copy(particleLineage = validData.particleLineage.toMutableList().also {
            it[fishParticle] = it[fishParticle].copy(deterministicSeed = it[fishParticle].deterministicSeed xor 1L)
        }))
        fails(validData.copy(objectDissolves = validData.objectDissolves.toMutableList().also {
            val index = it.indexOfFirst { track -> track.sourceObjectId == "WW_FISH_01" }
            it[index] = it[index].copy(dissolveDurationMs = it[index].dissolveDurationMs + 1f)
        }), "DISSOLVE_TRACK_CONTRACT_MISMATCH")
        val readyWithoutResources = TransitionReadyBundleCpuContract.isValid(sources, glyphReceipt, validData, validReceipt, null)
        assertFalse(readyWithoutResources)
    }

    private fun TransitionParticleLineage.sourceCategoryForTest(sources: TransitionSourceCaptureBundle): TransitionSourceCategory =
        sources.groups.asSequence().flatMap { it.objectSources.asSequence() }
            .first { it.sourceObjectId == sourceObjectId && it.sourceGroupId == sourceGroupId }.sourceCategory

    private fun buildParticleData(
        sources: TransitionSourceCaptureBundle,
        glyph: OrbGlyphTextMaskFactory.GlyphMask,
        resources: OrbGlyphVisualExecutionResources,
        center: JSONArray,
        radius: Float,
        canvasSize: Int,
        attemptSeed: Long,
    ): TransitionParticleBufferData {
        val targetRect = OrbGlyphParticleData.computeTargetRect(
            center.getDouble(0).toFloat(), center.getDouble(1).toFloat(), radius,
            canvasSize.toFloat(), glyph.aspectRatio,
        )
        return TransitionSourceRegistry.buildParticleBuffer(
            groups = sources.groups,
            strokeSamples = glyph.glyphSkeletonSamples,
            fillSamples = glyph.glyphFillSamples,
            seed = attemptSeed,
            canvasSize = canvasSize.toFloat(),
            budget = 32768,
            targetRect = targetRect,
            visualResources = resources,
            glyphStrokeProgressMap = glyph.glyphStrokeProgress,
            glyphMaskWidth = glyph.width,
            glyphMaskHeight = glyph.height,
        )
    }

    private fun sceneRoot(): File {
        val candidates = generateSequence(File(checkNotNull(System.getProperty("user.dir"))).canonicalFile) { it.parentFile }
        val repo = candidates.firstOrNull { File(it, "app/src/main/assets/transition_contracts/particle_source_contract.json").isFile }
            ?: error("Repository root not found")
        return File(repo, "releases/water-world-v2-v21/work1_5_scene_assembly/WATER_WORLD_V2_1")
    }

    private fun readText(zip: ZipFile, entries: Map<String, java.util.zip.ZipEntry>, path: String): String =
        readBytes(zip, entries, path).toString(Charsets.UTF_8)

    private fun readBytes(zip: ZipFile, entries: Map<String, java.util.zip.ZipEntry>, path: String): ByteArray {
        val entry = checkNotNull(entries[path]) { "EVIDENCE_MEMBER_MISSING:$path" }
        return zip.getInputStream(entry).use { it.readBytes() }
    }

    private fun decodePngR8(bytes: ByteArray, expectedWidth: Int, expectedHeight: Int): ByteArray {
        val image = checkNotNull(ImageIO.read(ByteArrayInputStream(bytes))) { "EVIDENCE_PNG_DECODE_FAILED" }
        assertEquals(expectedWidth, image.width)
        assertEquals(expectedHeight, image.height)
        val raster = image.raster
        assertTrue("evidence PNG must be grayscale R8 or grayscale RGBA", raster.numBands == 1 || raster.numBands >= 3)
        val samples = raster.getSamples(
            0, 0, image.width, image.height, 0, IntArray(image.width * image.height),
        )
        val r8 = ByteArray(samples.size)
        for (index in samples.indices) {
            assertTrue("R8 evidence sample outside byte range", samples[index] in 0..255)
            if (raster.numBands >= 3) {
                val x = index % image.width
                val y = index / image.width
                assertEquals("non-grayscale evidence pixel $index", samples[index], raster.getSample(x, y, 1))
                assertEquals("non-grayscale evidence pixel $index", samples[index], raster.getSample(x, y, 2))
            }
            r8[index] = samples[index].toByte()
        }
        return r8
    }

    private fun strings(array: JSONArray): List<String> = (0 until array.length()).map(array::getString)

    private fun floats(array: JSONArray): FloatArray = FloatArray(array.length()) { array.getDouble(it).toFloat() }

    private fun bounds(bounds: TransitionMaskBounds): JSONObject = JSONObject()
        .put("left", bounds.left).put("top", bounds.top).put("right", bounds.right).put("bottom", bounds.bottom)
        .put("width", bounds.width).put("height", bounds.height)

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        private const val FISH_COVERAGE_SEED_SALT = -7046029254386353131L
    }
}
