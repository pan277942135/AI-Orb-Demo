package com.example.waterworld

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Captures real renderer-owned object masks at T=0 and compares FINAL_SCENE to original Main. */
@RunWith(AndroidJUnit4::class)
class TransitionMaskCaptureGpuTest {

    @Test
    fun captureObjectMasksAndVerifyMainRenderParity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val evidenceRoot = File(requireNotNull(context.getExternalFilesDir(null)), "tab3_transition_p0_01_v1_3")
        val runRoot = File(evidenceRoot, "run_${System.currentTimeMillis()}")
        assertTrue(runRoot.mkdirs())
        val baseline = File(evidenceRoot, "baseline/final_scene.png")
        assertTrue("BASELINE_FINAL_SCENE_MISSING: run Tab3BaselineRenderCaptureTest first", baseline.isFile)

        ActivityScenario.launch<WaterWorldPreviewActivity>(Intent(context, WaterWorldPreviewActivity::class.java)).use { scenario ->
            val deadline = System.currentTimeMillis() + 45_000L
            var ready = false
            while (System.currentTimeMillis() < deadline && !ready) {
                scenario.onActivity { activity ->
                    ready = activity.pageState == WaterWorldPreviewActivity.PageState.READY
                }
                if (!ready) Thread.sleep(200L)
            }
            assertTrue("TAB3_ACTIVITY_NOT_READY", ready)

            var bindings: List<TransitionMaskBindingKey>? = null
            var snapshot: WaterWorldDynamicFrameSnapshot? = null
            scenario.onActivity { activity ->
                activity.setStaticReferenceMode(true)
                bindings = activity.transitionMaskBindingsForTest()
                snapshot = activity.transitionMaskSnapshotForTest()
            }
            val allBindings = requireNotNull(bindings)
            val t0 = requireNotNull(snapshot)
            assertTrue(t0.staticReferenceMode)
            assertEquals(0.0, t0.globalTimeSeconds, 0.0)
            assertEquals(56, allBindings.size)
            assertEquals(11, allBindings.map { it.passId }.distinct().size)

            val fish = allBindings.filter { it.objectId.startsWith("WW_FISH_") }
            val residents = allBindings.filter { it.materialName == "resident" }
            val environment = allBindings.filter { it.objectId == "background" || it.objectId.startsWith("B") }
            val opticalContributions = allBindings.filter {
                it.shaderProgram == WaterWorldRenderGraph.ShaderProgramId.GLASS ||
                    it.shaderProgram == WaterWorldRenderGraph.ShaderProgramId.WATER ||
                    it.shaderProgram == WaterWorldRenderGraph.ShaderProgramId.CAUSTICS
            }
            val core = allBindings - fish.toSet() - residents.toSet() - environment.toSet()
            assertEquals(4, fish.size)
            assertEquals(13, residents.size)
            assertEquals(10, environment.size)
            assertEquals(29, core.size)
            assertEquals(4, opticalContributions.size)

            val parityDir = File(runRoot, "07_TEST_EVIDENCE/render_parity/current")
            val parityTelemetry = awaitResult { callback ->
                scenario.onActivity { activity -> activity.captureStaticParityFrameForTest(parityDir, callback) }
            }
            File(runRoot, "07_TEST_EVIDENCE/gpu_telemetry.json").apply {
                parentFile?.mkdirs()
                writeText(parityTelemetry.toString(2))
            }

            val maskEntries = JSONArray()
            val categoryCounts = JSONObject()
            var verifyGlStateRestore = true
            var glStateRestoreProbeCount = 0
            for (binding in allBindings) {
                val category = when {
                    binding.objectId.startsWith("WW_FISH_") -> "four_fish"
                    binding.materialName == "resident" -> "resident_segments"
                    binding.objectId == "background" || binding.objectId.startsWith("B") -> "environment_keep"
                    else -> "orb_core"
                }
                categoryCounts.put(category, categoryCounts.optInt(category) + 1)
                val output = File(runRoot, "04_GPU_MASKS/$category/${binding.objectId}.png")
                val result = awaitMask(
                    scenario,
                    binding,
                    t0,
                    TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
                    output,
                    "${binding.objectId}.projected",
                    verifyGlStateRestore = verifyGlStateRestore,
                )
                if (verifyGlStateRestore) glStateRestoreProbeCount++
                verifyGlStateRestore = false
                validateMaskFile(output, result, binding.objectId)
                maskEntries.put(maskEntry(binding, result, t0))

                if (binding.materialName == "resident") {
                    val segmentOutput = File(runRoot, "04_GPU_MASKS/resident_segments/independent/${binding.objectId}.png")
                    val segmentResult = awaitMask(
                        scenario,
                        binding,
                        t0,
                        TransitionMaskCaptureRequest.MaskType.RESIDENT_SEGMENT_MASK,
                        segmentOutput,
                        "${binding.objectId}.resident_segment",
                    )
                    validateMaskFile(segmentOutput, segmentResult, binding.objectId + "_resident_segment")
                    maskEntries.put(maskEntry(binding, segmentResult, t0))
                }

                if (binding.objectId.startsWith("WW_FISH_")) {
                    val sourceOutput = File(runRoot, "04_GPU_MASKS/four_fish/source_alpha/${binding.objectId}.png")
                    val sourceResult = awaitMask(scenario, binding, t0, TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK, sourceOutput, "${binding.objectId}.source_alpha")
                    validateMaskFile(sourceOutput, sourceResult, binding.objectId + "_source")
                    maskEntries.put(maskEntry(binding, sourceResult, t0))
                }
                if (binding in opticalContributions) {
                    val contributionOutput = File(runRoot, "04_GPU_MASKS/orb_core/contributions/${binding.objectId}.png")
                    val contributionResult = awaitMask(
                        scenario,
                        binding,
                        t0,
                        TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK,
                        contributionOutput,
                        "${binding.objectId}.contribution",
                        verifyGlStateRestore = binding.objectId == "sphere_back",
                    )
                    if (binding.objectId == "sphere_back") glStateRestoreProbeCount++
                    validateMaskFile(contributionOutput, contributionResult, binding.objectId + "_contribution")
                    maskEntries.put(maskEntry(binding, contributionResult, t0))
                }
            }
            val volumeOutput = File(runRoot, "04_GPU_MASKS/orb_core/CoreVolume3D_density.png")
            val volumeResult = awaitResult { callback ->
                val request = TransitionMaskCaptureRequest(
                    objectId = TransitionMaskCapture.CORE_VOLUME_OBJECT_ID,
                    passId = WaterWorldRenderGraph.PassId.WATER_INTERIOR,
                    snapshot = t0,
                    maskType = TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK,
                    threshold = 0.5f,
                    outputPath = volumeOutput,
                    captureId = "CoreVolume3D.CORE_DENSITY",
                )
                scenario.onActivity { activity -> activity.captureTransitionMaskForTest(request, callback, verifyGlStateRestore = true) }
            }
            glStateRestoreProbeCount++
            validateMaskFile(volumeOutput, volumeResult, "CoreVolume3D")
            maskEntries.put(volumeResult.toJson().put("semantic", "CORE_DENSITY_LINEAR_DIAGNOSTIC"))

            val densitySlices = JSONArray()
            for (sliceIndex in 0 until 32) {
                val output = File(runRoot, "04_GPU_MASKS/core_volume_slices/z%02d.png".format(sliceIndex))
                val sliceResult = awaitResult { callback ->
                    val request = TransitionMaskCaptureRequest(
                        objectId = TransitionMaskCapture.CORE_VOLUME_OBJECT_ID,
                        passId = WaterWorldRenderGraph.PassId.WATER_INTERIOR,
                        snapshot = t0,
                        maskType = TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE,
                        threshold = 0.5f,
                        outputPath = output,
                        captureId = "CoreVolume3D.slice_%02d".format(sliceIndex),
                        expectedWidth = 256,
                        expectedHeight = 256,
                        sliceIndex = sliceIndex,
                    )
                    scenario.onActivity { activity ->
                        activity.captureTransitionMaskForTest(request, callback, verifyGlStateRestore = sliceIndex == 0)
                    }
                }
                if (sliceIndex == 0) glStateRestoreProbeCount++
                validateMaskFile(output, sliceResult, "CoreVolume3D_slice_$sliceIndex", expectedWidth = 256, expectedHeight = 256)
                val histogram = BitmapFactory.decodeFile(output.absolutePath)?.let { bitmap ->
                    try {
                        val bins = IntArray(256)
                        val pixels = IntArray(bitmap.width * bitmap.height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        pixels.forEach { bins[Color.red(it)]++ }
                        bins
                    } finally {
                        bitmap.recycle()
                    }
                } ?: error("Could not decode Core Volume slice $sliceIndex")
                densitySlices.put(
                    sliceResult.toJson()
                        .put("sliceIndex", sliceIndex)
                        .put("path", "04_GPU_MASKS/core_volume_slices/z%02d.png".format(sliceIndex))
                        .put("histogram", JSONArray(histogram.toList()))
                )
            }
            assertEquals("GL_STATE_RESTORE_PROBE_COUNT", 4, glStateRestoreProbeCount)

            val unknownPath = File(runRoot, "04_GPU_MASKS/scene_visible_must_remain_unknown.png")
            val unknownResult = awaitMask(
                scenario,
                fish.first(),
                t0,
                TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK,
                unknownPath,
                "scene_visible_unknown",
            )
            assertEquals("UNKNOWN", unknownResult.status)
            assertEquals("UNKNOWN", unknownResult.visibilityStatus)
            assertFalse("A visibility mask must not be written without depth-isolation evidence", unknownPath.exists())
            maskEntries.put(unknownResult.toJson())

            val manifest = JSONObject()
                .put("schema", "tab3-transition-gpu-mask-manifest/1.3")
                .put("canvas", JSONArray(listOf(1254, 1254)))
                .put("snapshot", t0.toTimelineJson())
                .put("drawBindingCount", allBindings.size)
                .put("passCount", allBindings.map { it.passId }.distinct().size)
                .put("categoryCounts", categoryCounts)
                .put("captureCount", allBindings.size + fish.size + opticalContributions.size + residents.size + 1)
                .put("rawGpuCaptureCount", 78)
                .put("coreVolumeDensitySlices", densitySlices)
                .put("entries", maskEntries)
            val evidence = File(runRoot, "05_MASK_EVIDENCE").apply { mkdirs() }
            File(evidence, "mask_manifest.json").writeText(manifest.toString(2))

            val parity = comparePngs(
                baseline,
                File(parityDir, "final_scene.png"),
                File(parityDir, "difference_overlay.png"),
            )
            File(parityDir, "parity_metrics.json").writeText(parity.toString(2))
            File(evidence, "coverage_statistics.json").writeText(
                JSONObject()
                    .put("maskCount", allBindings.size)
                    .put("fishSourceAlphaMaskCount", fish.size)
                    .put("residentSegmentMaskCount", residents.size)
                    .put("opticalContributionMaskCount", opticalContributions.size)
                    .put("coreVolumeDensityMaskCount", 1)
                    .put("coreVolumeDensitySliceCount", densitySlices.length())
                    .put("rawGpuCaptureCount", 78)
                    .put("glStateRestoreProbeCount", glStateRestoreProbeCount)
                    .put("fboFormat", parityTelemetry.optString("maskCaptureFboFormat"))
                    .put("parity", parity)
                    .toString(2),
            )
            File(runRoot, "07_TEST_EVIDENCE/test_report.json").apply {
                parentFile?.mkdirs()
                writeText(
                    JSONObject()
                        .put("status", if (parity.optLong("differencePixelCount") == 0L) "PASS" else "FAIL")
                        .put("apiLevel", android.os.Build.VERSION.SDK_INT)
                        .put("drawCount", allBindings.size)
                        .put("projectedCoverageMaskCount", allBindings.size)
                        .put("fishSourceAlphaMaskCount", fish.size)
                        .put("residentSegmentMaskCount", residents.size)
                        .put("opticalContributionMaskCount", opticalContributions.size)
                        .put("coreVolumeDensityMaskCount", 1)
                        .put("coreVolumeDensitySliceCount", densitySlices.length())
                        .put("rawGpuCaptureCount", 78)
                        .put("glStateRestoreProbeCount", glStateRestoreProbeCount)
                        .put("sceneVisibleStatus", "UNKNOWN")
                        .put("parity", parity)
                        .toString(2),
                )
            }
            assertEquals("T0_FINAL_SCENE_PIXEL_REGRESSION", 0L, parity.optLong("differencePixelCount"))
        }
    }

    private fun awaitMask(
        scenario: ActivityScenario<WaterWorldPreviewActivity>,
        binding: TransitionMaskBindingKey,
        snapshot: WaterWorldDynamicFrameSnapshot,
        maskType: TransitionMaskCaptureRequest.MaskType,
        output: File,
        captureId: String,
        verifyGlStateRestore: Boolean = false,
    ): TransitionMaskCaptureResult = awaitResult { callback ->
        val request = TransitionMaskCaptureRequest(
            objectId = binding.objectId,
            passId = binding.passId,
            snapshot = snapshot,
            maskType = maskType,
            threshold = 0.5f,
            outputPath = output,
            captureId = captureId,
        )
        scenario.onActivity { activity -> activity.captureTransitionMaskForTest(request, callback, verifyGlStateRestore) }
    }

    private fun <T> awaitResult(register: ((Result<T>) -> Unit) -> Unit): T {
        val latch = CountDownLatch(1)
        val result = AtomicReference<Result<T>?>()
        register { value -> result.set(value); latch.countDown() }
        assertTrue("GPU_CAPTURE_TIMEOUT", latch.await(45, TimeUnit.SECONDS))
        return requireNotNull(result.get()).getOrThrow()
    }

    private fun validateMaskFile(
        file: File,
        result: TransitionMaskCaptureResult,
        objectId: String,
        expectedWidth: Int = 1254,
        expectedHeight: Int = 1254,
    ) {
        assertEquals("CAPTURED:$objectId", "CAPTURED", result.status)
        assertEquals("${expectedWidth}x${expectedHeight}:$objectId", expectedWidth, result.width)
        assertEquals("${expectedWidth}x${expectedHeight}:$objectId", expectedHeight, result.height)
        assertTrue("FBO incomplete for $objectId", result.fboComplete == true)
        assertEquals("GL error for $objectId", "GL_NO_ERROR", result.glError)
        assertEquals("TOP_LEFT origin $objectId", "PNG_TOP_LEFT", result.coordinateOrigin)
        assertEquals("OpenGL row flip $objectId", "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED", result.readbackOrigin)
        assertNotNull("Missing source mesh hash for $objectId", result.sourceSha256)
        assertTrue("Mask file missing for $objectId", file.isFile && file.length() > 64)
        val header = file.readBytes().take(29).toByteArray()
        assertTrue("PNG signature invalid for $objectId", header.copyOfRange(0, 8).contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)))
        val pngWidth = ByteBuffer.wrap(header, 16, 4).int
        val pngHeight = ByteBuffer.wrap(header, 20, 4).int
        assertEquals("PNG width for $objectId", expectedWidth, pngWidth)
        assertEquals("PNG height for $objectId", expectedHeight, pngHeight)
        assertEquals("Expected 8-bit grayscale PNG for $objectId", 8, header[24].toInt() and 0xFF)
        assertEquals("Expected grayscale PNG color type 0 for $objectId", 0, header[25].toInt() and 0xFF)
        assertEquals("Render SHA mismatch for $objectId", result.renderSha256, sha256(file))
    }

    private fun maskEntry(
        binding: TransitionMaskBindingKey,
        result: TransitionMaskCaptureResult,
        snapshot: WaterWorldDynamicFrameSnapshot,
    ): JSONObject {
        val fish = snapshot.fishStates[binding.objectId]
        val fishMotion = fish?.let {
            JSONObject()
                .put("id", it.id)
                .put("drawId", it.drawId)
                .put("offset", JSONArray(listOf(it.offsetX, it.offsetY, it.offsetZ)))
                .put("pitchRad", it.pitchRad.toDouble())
                .put("tailPhaseRad", it.tailPhaseRad.toDouble())
                .put("tailAmpPx", it.tailAmpPx.toDouble())
                .put("finPhaseRad", it.finPhaseRad.toDouble())
                .put("finAmpPx", it.finAmpPx.toDouble())
                .put("pathProgress", it.pathProgress.toDouble())
        } ?: JSONObject.NULL
        return result.toJson()
            .put("shaderProgram", binding.shaderProgram.name)
            .put("material", binding.materialName)
            .put("meshPath", binding.meshPath)
            .put("texturePath", binding.texturePath ?: JSONObject.NULL)
            .put("textureSha256", binding.textureSha256 ?: JSONObject.NULL)
            .put("modelMatrix", JSONArray(binding.modelMatrix))
            .put("alphaCutoff", binding.alphaCutoff.toDouble())
            .put("sphereClip", binding.sphereClip)
            .put("hypothesisStatus", binding.hypothesisStatus)
            .put("motionSnapshot", snapshot.toTimelineJson())
            .put("fishMotion", fishMotion)
    }

    private fun comparePngs(reference: File, candidate: File, overlayFile: File): JSONObject {
        val ref = requireNotNull(BitmapFactory.decodeFile(reference.absolutePath))
        val current = requireNotNull(BitmapFactory.decodeFile(candidate.absolutePath))
        try {
            assertEquals(1254, ref.width)
            assertEquals(1254, ref.height)
            assertEquals(ref.width, current.width)
            assertEquals(ref.height, current.height)
            val a = IntArray(ref.width * ref.height)
            val b = IntArray(a.size)
            ref.getPixels(a, 0, ref.width, 0, 0, ref.width, ref.height)
            current.getPixels(b, 0, current.width, 0, 0, current.width, current.height)
            val overlay = IntArray(a.size)
            var errorSum = 0L
            var maximum = 0
            var changed = 0L
            for (i in a.indices) {
                val ar = Color.red(a[i]); val ag = Color.green(a[i]); val ab = Color.blue(a[i])
                val br = Color.red(b[i]); val bg = Color.green(b[i]); val bb = Color.blue(b[i])
                val aa = Color.alpha(a[i]); val ba = Color.alpha(b[i])
                val e = maxOf(kotlin.math.abs(ar - br), kotlin.math.abs(ag - bg), kotlin.math.abs(ab - bb), kotlin.math.abs(aa - ba))
                errorSum += kotlin.math.abs(ar - br) + kotlin.math.abs(ag - bg) + kotlin.math.abs(ab - bb) + kotlin.math.abs(aa - ba)
                maximum = maxOf(maximum, e)
                if (e != 0) changed++
                overlay[i] = Color.rgb((e * 8).coerceAtMost(255), 0, 0)
            }
            overlayFile.parentFile?.mkdirs()
            val bitmap = Bitmap.createBitmap(overlay, ref.width, ref.height, Bitmap.Config.ARGB_8888)
            try { overlayFile.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } } finally { bitmap.recycle() }
            val pixelCount = a.size.toLong()
            return JSONObject()
                .put("reference", reference.name)
                .put("candidate", candidate.name)
                .put("sameDevice", true)
                .put("snapshotTimeSeconds", 0.0)
                .put("meanAbsoluteErrorRgba", errorSum.toDouble() / (pixelCount * 4.0))
                .put("maximumChannelError", maximum)
                .put("differencePixelCount", changed)
                .put("pixelCount", pixelCount)
                .put("differenceOverlay", overlayFile.absolutePath)
        } finally {
            ref.recycle()
            current.recycle()
        }
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(8192)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
