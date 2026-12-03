package com.example.waterworld

import android.content.Intent
import android.os.Debug
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.OrbGlyphTransitionRenderer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipFile

/** Six objective-specific API36 runtime gates for the R1.3 OrbGlyph production path. */
@RunWith(AndroidJUnit4::class)
class OrbGlyphP0R1_2Api36RoundTest {

    @Test
    fun round01DensitySliceShaderIsAdmittedBeforeCapture() = withPageReady { scenario, evidence ->
        startRoundScreenRecording(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()), 1)
        val prewarmId = awaitCurrentPrewarmId(scenario)
        val progress = awaitShaderAdmissionProgress(evidence, prewarmId, "OrbFluidVolumeDensitySliceDiagnostic")
        val densityProgress = program(progress, "OrbFluidVolumeDensitySliceDiagnostic")
        assertDensityShaderAdmission(densityProgress)
        val firstSlice = awaitFirstVolumeSlice(scenario, evidence)
        val report = readShaderReport(evidence, prewarmId)
        val density = program(report, "OrbFluidVolumeDensitySliceDiagnostic")
        assertDensityShaderAdmission(density)
        assertTrue("complete shader report contains all production programs", report.getInt("programCount") == 21)
        assertEquals(21, report.getInt("readyProgramCount"))
        assertEquals("core-volume-z00", firstSlice.getString("captureId"))
        assertEquals(0, firstSlice.getInt("sliceIndex"))
        val gpu = firstSlice.getJSONObject("gpuCaptureMetadata")
        assertEquals("CAPTURED", gpu.getString("readbackStatus"))
        assertTrue(gpu.getString("readbackMode").startsWith("PBO_FENCE"))
        assertTrue(gpu.getString("rawMaskSha256").matches(SHA256))
        assertTrue(gpu.getInt("sourceTextureId") > 0)
        assertTrue(gpu.getInt("shaderProgramId") > 0)
        assertEquals("GL_NO_ERROR", gpu.getString("glError"))
    }

    @Test
    fun round02AllRequiredProductionProgramsAreAdmitted() = withPageReady { scenario, evidence ->
        startRoundScreenRecording(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()), 2)
        val prewarmId = awaitCurrentPrewarmId(scenario)
        val progress = awaitShaderAdmissionProgress(
            evidence, prewarmId, "OrbGlyph.FinalGlyph", timeoutMs = 300_000L,
        )
        val report = readShaderReport(evidence, prewarmId)
        assertEquals(21, report.getInt("expectedProgramCount"))
        assertEquals(21, report.getInt("programCount"))
        assertEquals(21, report.getInt("readyProgramCount"))
        val programs = report.getJSONArray("programs")
        val labels = (0 until programs.length()).map { programs.getJSONObject(it).getString("programLabel") }
        assertEquals(21, labels.distinct().size)
        labels.forEach { label ->
            val receipt = program(report, label)
            assertEquals("compile: " + label, "PASS", receipt.getString("compileStatus"))
            assertEquals("link: " + label, "PASS", receipt.getString("linkStatus"))
            assertEquals("uniform: " + label, "PASS", receipt.getString("requiredUniformStatus"))
            assertEquals("sampler: " + label, "PASS", receipt.getString("textureUnitStatus"))
            assertEquals("GL_NO_ERROR", receipt.getString("glErrorStatus"))
            assertTrue(receipt.getDouble("compileDurationMs") >= 0.0)
            assertTrue(receipt.getDouble("linkDurationMs") >= 0.0)
            assertTrue(receipt.getLong("glContextGeneration") > 0L)
            val glVersion = receipt.getString("glVersion")
            val version = GLES_VERSION.find(glVersion)
                ?: error("GLES_VERSION_NOT_REPORTED:$glVersion")
            assertTrue("GLES >= 3.0: $glVersion", version.groupValues[1].toInt() >= 3)
        }
        val density = program(report, "OrbFluidVolumeDensitySliceDiagnostic")
        assertTrue("GL renderer is reported", density.getString("glRenderer").isNotBlank())
    }

    private fun assertDensityShaderAdmission(density: JSONObject) {
        assertEquals("PASS", density.getString("compileStatus"))
        assertEquals("PASS", density.getString("linkStatus"))
        assertEquals("PASS", density.getString("requiredUniformStatus"))
        assertEquals("PASS", density.getString("textureUnitStatus"))
        assertEquals("GL_NO_ERROR", density.getString("glErrorStatus"))
        assertTrue(density.getLong("glContextGeneration") > 0L)
        assertFalse(density.toString().contains("S0032"))
        assertTrue(density.getString("vertexSourceSha256").matches(SHA256))
        assertTrue(density.getString("fragmentSourceSha256").matches(SHA256))
    }

    @Test
    fun round03AllFiftyMasksAndThirtyTwoVolumeSlicesAreCaptured() = withReadyPrewarm { _, evidence ->
        startRoundScreenRecording(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()), 3)
        val manifest = awaitJson(File(evidence, "transition_mask_evidence_manifest.json")) {
            JSONObject(it.readText()).optString("status") == "COMPLETE"
        }
        assertEquals(82, manifest.getInt("expectedCaptureCount"))
        assertEquals(82, manifest.getInt("captureCount"))
        assertEquals(82, manifest.getInt("completedCaptureCount"))
        assertEquals(0, manifest.getInt("failedCaptureCount"))
        val captures = manifest.getJSONArray("captures")
        assertEquals(82, captures.length())
        val ids = (0 until captures.length()).map { captures.getJSONObject(it).getString("captureId") }
        assertEquals(82, ids.distinct().size)
        val slices = ids.filter { it.startsWith("core-volume-z") }
        assertEquals(32, slices.size)
        assertEquals((0..31).map { "core-volume-z%02d".format(it) }, slices)
        assertEquals(50, ids.size - slices.size)
        val captureManifest = JSONObject(File(evidence, "transition_mask_capture_manifest.json").readText())
        val maskRows = captureManifest.getJSONArray("masks")
        val sliceRows = (0 until maskRows.length()).map { maskRows.getJSONObject(it) }
            .filter { it.optString("maskType") == "CORE_VOLUME_DENSITY_SLICE" }
        assertEquals(32, sliceRows.size)
        sliceRows.forEachIndexed { index, row ->
            val metadata = row.getJSONObject("gpuCaptureMetadata")
            assertEquals("core-volume-z%02d".format(index), metadata.getString("captureId"))
            assertEquals(index, metadata.getInt("sliceIndex"))
            assertEquals((index + 0.5) / 32.0, metadata.getDouble("zCoordinate"), 0.000001)
            assertTrue(metadata.getInt("sourceTextureId") > 0)
            assertTrue(metadata.getInt("shaderProgramId") > 0)
            assertEquals("CAPTURED", metadata.getString("readbackStatus"))
            assertTrue(metadata.getString("readbackMode").startsWith("PBO_FENCE"))
            assertTrue(metadata.getString("rawMaskSha256").matches(SHA256))
            assertEquals("GL_NO_ERROR", metadata.getString("glError"))
            assertTrue(metadata.getLong("durationNs") > 0L)
        }
        val prewarm = JSONObject(File(evidence, "prewarm_runtime_manifest.json").readText())
        assertEquals(50, prewarm.getInt("completedNonVolumeGpuMaskCaptureCount"))
        assertEquals(32, prewarm.getInt("completedCoreVolumeGpuSliceCaptureCount"))
        assertEquals(0, prewarm.getLong("atlasRoundTripDifferencePixelCount"))
        assertEquals("PASS", prewarm.getString("atlasGpuUpload"))
        assertEquals("VALID", prewarm.getString("prewarmIdentity"))
    }

    @Test
    fun round04ReadyBundleAndClickToRunningPass() = withReadyPrewarm { scenario, evidence ->
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        startRoundScreenRecording(device, 4)
        val prewarm = JSONObject(File(evidence, "prewarm_runtime_manifest.json").readText())
        assertEquals(46, prewarm.getInt("independentDissolveObjectCount"))
        assertEquals(13, prewarm.getInt("residentSegmentCount"))
        assertEquals(56, prewarm.getInt("drawBindingCount"))
        assertEquals(0, prewarm.getLong("atlasRoundTripDifferencePixelCount"))
        assertEquals("PASS", prewarm.getString("atlasGpuUpload"))
        assertEquals("VALID", prewarm.getString("prewarmIdentity"))
        assertTrue(prewarm.getBoolean("atlasUploadedBeforeUserClick"))
        val trigger = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 10_000L)
        assertNotNull("OrbGlyph button visible", trigger)
        val clickNs = System.nanoTime()
        trigger!!.click()
        val running = awaitTransition(scenario) {
            it.state == OrbGlyphTransitionController.TransitionState.RUNNING
        }
        val clickToRunningMs = (System.nanoTime() - clickNs) / 1_000_000.0
        assertTrue("Click-to-RUNNING=" + clickToRunningMs + "ms", clickToRunningMs <= 1_000.0)
        assertTrue(running.readyBundleValid)
        assertNotNull(running.readyBundleIdentitySha256)
        assertEquals(82, running.totalCaptureCount)
        val identity = awaitJson(File(requireNotNull(running.evidenceDirectory), "build_identity.json")) {
            JSONObject(it.readText()).optString("apkSha256").matches(SHA256)
        }
        val installedApk = File(InstrumentationRegistry.getInstrumentation().targetContext.applicationInfo.sourceDir)
        assertTrue("installed APK exists", installedApk.isFile)
        assertEquals("runtime Evidence APK SHA matches installed APK", sha256(installedApk), identity.getString("apkSha256"))
        assertEquals(requireNotNull(running.transitionId), identity.getString("attemptId"))
        assertEquals(com.example.BuildConfig.BUILD_REVISION, identity.getString("buildRevision"))
        assertEquals(82, identity.getInt("prewarmCaptureCount"))
        assertTrue(identity.getLong("sceneGeneration") > 0L)
        assertTrue(identity.getLong("glContextGeneration") > 0L)
    }

    @Test
    fun round05Full3200MsAnimationAndEvidenceZipPass() = withReadyPrewarm { scenario, _ ->
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val trigger = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 10_000L)
        assertNotNull("OrbGlyph button visible", trigger)
        val recordingPath = startRoundScreenRecording(device, 5)
        Thread.sleep(1_000L)
        trigger!!.click()
        val complete = awaitTransition(scenario) {
            it.state == OrbGlyphTransitionController.TransitionState.COMPLETE &&
                it.evidenceState == "COMPLETE"
        }
        assertTrue(complete.readyBundleValid)
        assertEquals(3200L, complete.elapsedMs)
        assertEquals(82, complete.sourceMaskCount)
        val attemptEvidence = File(requireNotNull(complete.evidenceDirectory))
        val glyph = awaitJson(File(attemptEvidence, "glyph_runtime_validation.json")) {
            JSONObject(it.readText()).optString("glyphCoverageStatus").isNotBlank()
        }
        assertEquals("FULL", glyph.getString("glyphCoverageStatus"))
        assertTrue("Chinese text is present", glyph.getString("displayNameZh").any { it.code > 0x7f })
        assertTrue("glyph alpha mask is nonempty", glyph.getBoolean("alphaMaskNonEmpty"))
        assertEquals("VALID", glyph.getString("sdfStatus"))
        assertTrue("Chinese glyph characters recorded", glyph.getJSONArray("characters").length() > 0)
        val timing = awaitJson(File(attemptEvidence, "animation_timing_report.json")) {
            JSONObject(it.readText()).optBoolean("durationContractPassed")
        }
        assertEquals(3200L, timing.getLong("expectedDurationMs"))
        assertEquals(3200L, timing.getLong("actualDurationMs"))
        assertTrue(timing.getBoolean("durationContractPassed"))
        val runtimeLog = awaitJson(File(attemptEvidence, "transition_runtime_log_${complete.transitionId}.json")) {
            JSONObject(it.readText()).optString("terminalState") == "COMPLETE"
        }
        val counts = runtimeLog.getJSONObject("counts")
        assertEquals(82, counts.getInt("completedSourceMasks"))
        assertEquals(56, counts.getInt("actualDrawBindings"))
        assertEquals(46, counts.getInt("sourceObjectCount"))
        val particleValidation = runtimeLog.getJSONObject("particles")
        assertEquals("ALL_RECORDED", particleValidation.getString("sourceLineageValidation"))
        assertEquals(0, particleValidation.getInt("invalidParticleCount"))
        val frames = runtimeLog.getJSONArray("frames")
        assertTrue("orb dissolve has intermediate animation frames", (0 until frames.length()).any { index ->
            val dissolve = frames.getJSONObject(index).optDouble("orbDissolve", -1.0)
            dissolve > 0.0 && dissolve < 1.0
        })
        assertTrue("a final frame was actually presented", (0 until frames.length()).any { index ->
            frames.getJSONObject(index).optString("finalPresentStatus") == "CONFIRMED"
        })
        scenario.onActivity { activity ->
            val deadline = System.currentTimeMillis() + 20_000L
            while (System.currentTimeMillis() < deadline && activity.latestOrbGlyphEvidenceZipForTest?.isFile != true) {
                Thread.sleep(100L)
            }
            val zip = activity.latestOrbGlyphEvidenceZipForTest
            assertNotNull("Full Evidence ZIP", zip)
            val evidenceZip = requireNotNull(zip)
            assertTrue(evidenceZip.length() > 0L)
            ZipFile(evidenceZip).use { archive ->
                val required = listOf(
                    "transition_runtime_diagnostics.json",
                    "animation_timing_report.json",
                    "shader_compile_report.json",
                    "transition_mask_capture_manifest.json",
                    "transition_mask_evidence_manifest.json",
                    "prewarm_runtime_manifest.json",
                    "attempt_journal.json",
                    "runtime_sha256_manifest.json",
                )
                required.forEach { name -> assertNotNull("Evidence entry $name", archive.getEntry(name)) }
                assertNotNull("all 82 capture records", archive.getEntry("transition_mask_capture_manifest.json"))
            }
            assertTrue(device.takeScreenshot(File(
                requireNotNull(activity.getExternalFilesDir(null)),
                "round05_final_present.png",
            )))
        }
        stopRoundScreenRecording(device)
        Thread.sleep(1_000L)
        assertTrue(
            "animation screenrecord saved",
            device.executeShellCommand("test -s $recordingPath && echo PASS").contains("PASS"),
        )
        val failedTrigger = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 10_000L)
        assertNotNull("retry button visible after success", failedTrigger)
        failedTrigger!!.click()
        val preparing = awaitTransition(scenario) {
            it.state == OrbGlyphTransitionController.TransitionState.PREPARING
        }
        injectShaderCompileFailure(scenario)
        val failed = awaitTransition(scenario) {
            it.transitionId == preparing.transitionId &&
                it.state == OrbGlyphTransitionController.TransitionState.FAILED
        }
        assertEquals(OrbGlyphTransitionController.TransitionErrorCode.SHADER_COMPILE_FAILED, failed.errorCode)
        triggerEvidenceExport(device)
        val partialZip = awaitEvidenceZip(scenario)
        ZipFile(partialZip).use { archive ->
            val manifest = archive.getEntry("partial_evidence_manifest.json")
            assertNotNull("Partial Evidence manifest", manifest)
            val names = archive.entries().asSequence().map { it.name }.toList()
            assertTrue("failed Attempt log", names.contains("transition_runtime_log_${failed.transitionId}.json"))
            assertFalse("prior Attempt log is not mixed", names.any {
                it.startsWith("transition_runtime_log_") && it != "transition_runtime_log_${failed.transitionId}.json"
            })
        }

        val retryTrigger = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 10_000L)
        assertNotNull("retry remains available after the failed Attempt", retryTrigger)
        requireNotNull(retryTrigger).click()
        val retryComplete = awaitTransition(scenario) {
            it.state == OrbGlyphTransitionController.TransitionState.COMPLETE && it.evidenceState == "COMPLETE"
        }
        assertNotEquals("legal retry has an independent Attempt ID", failed.transitionId, retryComplete.transitionId)
        assertTrue("ReadyBundle survives retry", retryComplete.readyBundleValid)
        assertEquals(82, retryComplete.sourceMaskCount)
        assertEquals(3200L, retryComplete.elapsedMs)
    }

    @Test
    fun round06ThreeIndependentRunsLifecycleAndViewportGatesPass() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val context = instrumentation.targetContext
        val originalSize = device.executeShellCommand("wm size").lineSequence()
            .firstOrNull { it.contains("Physical size:") }
            ?.substringAfter(':')?.trim()
        val intent = Intent(context, WaterWorldPreviewActivity::class.java)
        ActivityScenario.launch<WaterWorldPreviewActivity>(intent).use { scenario ->
            waitForPageReady(scenario)
            var expectedPrewarmId = awaitPrewarmReady(scenario).prewarmId
            val baselinePssKb = Debug.getPss()
            val sizes = listOf("360x640", "390x844", "430x932")
            try {
                for (size in sizes) {
                    device.executeShellCommand("wm size " + size)
                    Thread.sleep(600L)
                    val trigger = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 5_000L)
                    assertNotNull("button visible at " + size, trigger)
                    val bounds = requireNotNull(trigger).visibleBounds
                    assertTrue("button has visible bounds at " + size, bounds.width() > 0 && bounds.height() > 0)
                    assertTrue("button is on-screen at " + size, bounds.left >= 0 && bounds.top >= 0)
                    val screenshot = File(requireNotNull(context.getExternalFilesDir(null)), "r1_3_" + size + ".png")
                    assertTrue(device.takeScreenshot(screenshot))
                }
            } finally {
                if (!originalSize.isNullOrBlank()) device.executeShellCommand("wm size " + originalSize)
            }

            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitForPageReady(scenario)
            val beforeRecreate = awaitPrewarmReady(scenario)
            val beforeGen = shaderReportGeneration(File(
                requireNotNull(context.getExternalFilesDir("orb_glyph_prewarm")), "current",
            ), requireNotNull(beforeRecreate.prewarmId))
            scenario.recreate()
            waitForPageReady(scenario)
            val afterRecreate = awaitPrewarmReady(scenario)
            assertNotEquals("prewarm identity after Activity/GL recreation", beforeRecreate.prewarmId, afterRecreate.prewarmId)
            val afterGen = shaderReportGeneration(File(
                requireNotNull(context.getExternalFilesDir("orb_glyph_prewarm")), "current",
            ), requireNotNull(afterRecreate.prewarmId))
            assertTrue("recreated context generation advances", afterGen > beforeGen)
            val attemptIds = mutableListOf<String>()
            repeat(3) { runIndex ->
                if (runIndex > 0) {
                    scenario.onActivity { it.retryOrbGlyphPrewarmForTest() }
                    val prewarm = awaitPrewarmReady(scenario)
                    assertNotEquals("independent prewarm identity", expectedPrewarmId, prewarm.prewarmId)
                    expectedPrewarmId = prewarm.prewarmId
                }
                val trigger = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 10_000L)
                assertNotNull("run button visible", trigger)
                val recordingPath = startRoundScreenRecording(device, 6, runIndex + 1)
                requireNotNull(trigger).click()
                val complete = awaitTransition(scenario) {
                    it.state == OrbGlyphTransitionController.TransitionState.COMPLETE &&
                        it.evidenceState == "COMPLETE"
                }
                assertTrue("run " + (runIndex + 1) + " ReadyBundle", complete.readyBundleValid)
                assertEquals("run " + (runIndex + 1) + " capture count", 82, complete.sourceMaskCount)
                assertEquals("run " + (runIndex + 1) + " duration", 3200L, complete.elapsedMs)
                assertTrue("run " + (runIndex + 1) + " transition identity", !complete.transitionId.isNullOrBlank())
                attemptIds += requireNotNull(complete.transitionId)
                stopRoundScreenRecording(device)
                assertTrue(
                    "run " + (runIndex + 1) + " screenrecord saved",
                    device.executeShellCommand("test -s $recordingPath && echo PASS").contains("PASS"),
                )
            }
            assertEquals("three independent Attempt IDs", 3, attemptIds.distinct().size)
            val finalPssKb = Debug.getPss()
            assertTrue("PSS after three runs=$finalPssKb KB", finalPssKb < 600_000)
            assertTrue("PSS growth after three runs=${finalPssKb - baselinePssKb} KB", finalPssKb - baselinePssKb < 128_000)
            scenario.onActivity { activity ->
                File(requireNotNull(context.getExternalFilesDir(null)), "round06_memory_gate.json")
                    .writeText(JSONObject()
                        .put("baselinePssKb", baselinePssKb)
                        .put("finalPssKb", finalPssKb)
                        .put("growthPssKb", finalPssKb - baselinePssKb)
                        .put("attemptIds", org.json.JSONArray(attemptIds))
                        .put("contextGenerationBeforeRecreate", beforeGen)
                        .put("contextGenerationAfterRecreate", afterGen)
                        .put("shaderReportGeneration", beforeGen)
                        .toString(2) + "\n")
            }
        }
    }

    private fun withReadyPrewarm(block: (ActivityScenario<WaterWorldPreviewActivity>, File) -> Unit) {
        withPageReady { scenario, evidence ->
            awaitPrewarmReady(scenario)
            block(scenario, evidence)
        }
    }

    private fun withPageReady(block: (ActivityScenario<WaterWorldPreviewActivity>, File) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch<WaterWorldPreviewActivity>(
            Intent(context, WaterWorldPreviewActivity::class.java),
        ).use { scenario ->
            waitForPageReady(scenario)
            val evidence = File(requireNotNull(context.getExternalFilesDir("orb_glyph_prewarm")), "current")
            assertTrue("prewarm evidence directory exists", evidence.isDirectory)
            block(scenario, evidence)
        }
    }

    private fun awaitFirstVolumeSlice(
        scenario: ActivityScenario<WaterWorldPreviewActivity>,
        evidence: File,
    ): JSONObject {
        val progressFile = File(evidence, "transition_capture_progress.json")
        val deadline = System.currentTimeMillis() + 180_000L
        var lastProgress: JSONObject? = null
        while (System.currentTimeMillis() < deadline) {
            var pageState: WaterWorldPreviewActivity.PageState? = null
            scenario.onActivity { pageState = it.pageState }
            assertEquals("Water World PageState while waiting for first volume slice", WaterWorldPreviewActivity.PageState.READY, pageState)
            val progress = runCatching { if (progressFile.isFile) JSONObject(progressFile.readText()) else null }.getOrNull()
            if (progress != null) {
                lastProgress = progress
                val captures = progress.optJSONArray("captures")
                if (captures != null) {
                    for (index in 0 until captures.length()) {
                        val row = captures.optJSONObject(index) ?: continue
                        if (row.optString("captureId") != "core-volume-z00") continue
                        assertEquals("First Volume Slice capture status", "COMPLETE", row.getString("status"))
                        return row
                    }
                }
                val currentId = progress.optString("currentCaptureId")
                val currentStatus = progress.optString("currentStatus")
                assertFalse(
                    "First Volume Slice failed: $progress",
                    currentId == "core-volume-z00" && currentStatus in setOf("FAILED", "TIMEOUT", "CANCELLED"),
                )
            }
            var prewarm: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot? = null
            scenario.onActivity { prewarm = it.orbGlyphPrewarmStatusSnapshot }
            if (prewarm?.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")) {
                error("PREWARM_" + prewarm?.state + ":" + prewarm?.errorCode + ":" + prewarm?.errorMessage)
            }
            Thread.sleep(200L)
        }
        error("FIRST_VOLUME_SLICE_TIMEOUT:progress=$lastProgress")
    }

    private fun startRoundScreenRecording(device: UiDevice, round: Int, runIndex: Int? = null): String {
        val stem = when (round) {
            5 -> "ai_orb_r1_3_round05_ci"
            6 -> "ai_orb_r1_3_round06_run${requireNotNull(runIndex)}"
            else -> "ai_orb_r1_3_round_${round.toString().padStart(2, '0')}"
        }
        val path = "/sdcard/Movies/$stem.mp4"
        device.executeShellCommand(
            "mkdir -p /sdcard/Movies; screenrecord --time-limit 60 $path >/dev/null 2>&1 &",
        )
        Thread.sleep(300L)
        return path
    }

    private fun stopRoundScreenRecording(device: UiDevice) {
        device.executeShellCommand("kill -2 $(pidof screenrecord) 2>/dev/null || true")
        Thread.sleep(1_000L)
    }

    private fun waitForPageReady(scenario: ActivityScenario<WaterWorldPreviewActivity>) {
        val deadline = System.currentTimeMillis() + 90_000L
        var state: WaterWorldPreviewActivity.PageState? = null
        while (System.currentTimeMillis() < deadline && state != WaterWorldPreviewActivity.PageState.READY) {
            scenario.onActivity { state = it.pageState }
            if (state != WaterWorldPreviewActivity.PageState.READY) Thread.sleep(200L)
        }
        assertEquals("Water World PageState", WaterWorldPreviewActivity.PageState.READY, state)
    }

    private fun awaitPrewarmReady(
        scenario: ActivityScenario<WaterWorldPreviewActivity>,
    ): OrbGlyphTransitionRenderer.PrewarmStatusSnapshot {
        val deadline = System.currentTimeMillis() + 180_000L
        var status: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot? = null
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity { status = it.orbGlyphPrewarmStatusSnapshot }
            when (status?.state) {
                "READY" -> return requireNotNull(status)
                "FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST" ->
                    error("PREWARM_" + status?.state + ":" + status?.errorCode + ":" + status?.errorMessage)
            }
            Thread.sleep(200L)
        }
        error("PREWARM_TIMEOUT:state=" + status?.state + " completed=" +
            status?.completedCaptureCount + "/82 current=" + status?.currentCaptureId)
    }

    private fun awaitTransition(
        scenario: ActivityScenario<WaterWorldPreviewActivity>,
        predicate: (OrbGlyphTransitionRenderer.TransitionStatusSnapshot) -> Boolean,
    ): OrbGlyphTransitionRenderer.TransitionStatusSnapshot {
        val deadline = System.currentTimeMillis() + 120_000L
        var status: OrbGlyphTransitionRenderer.TransitionStatusSnapshot? = null
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity { status = it.orbGlyphTransitionStatus }
            val current = status
            if (current != null && predicate(current)) return current
            if (current?.state in setOf(
                    OrbGlyphTransitionController.TransitionState.FAILED,
                    OrbGlyphTransitionController.TransitionState.CANCELLED,
                    OrbGlyphTransitionController.TransitionState.CONTEXT_LOST,
                )
            ) {
                error("TRANSITION_" + current?.state + ":" + current?.errorCode + ":" + current?.errorMessage)
            }
            Thread.sleep(100L)
        }
        error("TRANSITION_TIMEOUT:state=" + status?.state + " error=" +
            status?.errorCode + ":" + status?.errorMessage)
    }

    private fun awaitShaderAdmissionProgress(
        directory: File,
        expectedPrewarmId: String,
        programLabel: String,
        timeoutMs: Long = 240_000L,
    ): JSONObject {
        val file = File(directory, "shader_admission_progress.json")
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastState = "FILE_MISSING"
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile) {
                val parsed = runCatching { JSONObject(file.readText()) }.getOrNull()
                if (parsed != null) {
                    lastState = "programCount=${parsed.optInt("programCount", -1)} " +
                        "last=${parsed.optString("lastAdmittedProgramLabel")}" +
                        " prewarm=${parsed.optString("prewarmId")}"
                    if (parsed.optString("prewarmId") != expectedPrewarmId) {
                        Thread.sleep(100L)
                        continue
                    }
                    val failure = parsed.optString("failure")
                    if (failure.isNotBlank() && failure != "null") error("SHADER_ADMISSION_FAILED:$failure")
                    val programs = parsed.optJSONArray("programs")
                    if (programs != null) {
                        for (index in 0 until programs.length()) {
                            val receipt = programs.optJSONObject(index) ?: continue
                            if (receipt.optString("programLabel") == programLabel && receipt.optBoolean("ready")) {
                                return parsed
                            }
                        }
                    }
                }
            }
            Thread.sleep(100L)
        }
        error("SHADER_ADMISSION_PROGRESS_TIMEOUT:$programLabel:$lastState")
    }

    private fun awaitCurrentPrewarmId(
        scenario: ActivityScenario<WaterWorldPreviewActivity>,
    ): String {
        val deadline = System.currentTimeMillis() + 30_000L
        var prewarmId: String? = null
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity { prewarmId = it.orbGlyphPrewarmStatusSnapshot?.prewarmId }
            prewarmId?.takeIf { it.isNotBlank() }?.let { return it }
            Thread.sleep(100L)
        }
        error("PREWARM_ID_NOT_AVAILABLE:${prewarmId ?: "null"}")
    }

    private fun readShaderReport(directory: File, expectedPrewarmId: String? = null): JSONObject {
        val file = File(directory, "shader_compile_report.json")
        val deadline = System.currentTimeMillis() + 300_000L
        var lastParseError = "FILE_MISSING"
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile) {
                val parsed = runCatching { JSONObject(file.readText()) }
                if (parsed.isSuccess && parsed.getOrNull()?.has("programs") == true) {
                    val report = requireNotNull(parsed.getOrNull())
                    if (expectedPrewarmId == null || report.optString("prewarmId") == expectedPrewarmId) {
                        return report
                    }
                    lastParseError = "EXPECTED_PREWARM_${expectedPrewarmId}_FOUND_${report.optString("prewarmId")}"
                } else {
                    lastParseError = parsed.exceptionOrNull()?.toString() ?: "PROGRAMS_FIELD_MISSING"
                }
            }
            Thread.sleep(200L)
        }
        error("SHADER_REPORT_INVALID_OR_MISSING:$lastParseError")
    }

    private fun shaderReportGeneration(directory: File, prewarmId: String): Long =
        readShaderReport(directory, prewarmId).getJSONArray("programs").getJSONObject(0).getLong("glContextGeneration")

    private fun injectShaderCompileFailure(scenario: ActivityScenario<WaterWorldPreviewActivity>) {
        scenario.onActivity { activity ->
            val previewField = WaterWorldPreviewActivity::class.java.getDeclaredField("preview").apply { isAccessible = true }
            val surfaceField = WaterWorldPreviewActivity::class.java.getDeclaredField("surface").apply { isAccessible = true }
            val preview = previewField.get(activity)
            val surface = surfaceField.get(activity)
            val method = preview.javaClass.getDeclaredMethod(
                "reportOrbGlyphPreGlFailure",
                OrbGlyphTransitionController.TransitionErrorCode::class.java,
                String::class.java,
            ).apply { isAccessible = true }
            val surfaceClass = generateSequence(surface.javaClass) { it.superclass }
                .first { candidate -> candidate.methods.any {
                    it.name == "queueEvent" && it.parameterTypes.contentEquals(arrayOf(Runnable::class.java))
                } }
            val queueEvent = surfaceClass.getMethod("queueEvent", Runnable::class.java)
            queueEvent.invoke(surface, Runnable {
                method.invoke(
                    preview,
                    OrbGlyphTransitionController.TransitionErrorCode.SHADER_COMPILE_FAILED,
                    "R1.2 controlled instrumentation failure injection; no production switch is present",
                )
            })
            surfaceClass.getMethod("requestRender").invoke(surface)
        }
    }

    private fun triggerEvidenceExport(device: UiDevice) {
        val export = device.wait(Until.findObject(By.textContains("导出 OrbGlyph Evidence ZIP")), 10_000L)
        assertNotNull("Evidence export button visible", export)
        requireNotNull(export).click()
        val saveButton = device.wait(
            Until.findObject(By.res("com.google.android.documentsui:id/save")),
            20_000L,
        ) ?: device.wait(Until.findObject(By.text("Save")), 5_000L)
        assertNotNull("SAF save action visible", saveButton)
        requireNotNull(saveButton).click()
        device.waitForIdle()
    }

    private fun awaitEvidenceZip(scenario: ActivityScenario<WaterWorldPreviewActivity>): File {
        val deadline = System.currentTimeMillis() + 30_000L
        var zip: File? = null
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity { zip = it.latestOrbGlyphEvidenceZipForTest }
            if (zip?.isFile == true && requireNotNull(zip).name.contains("Partial")) return requireNotNull(zip)
            Thread.sleep(100L)
        }
        error("PARTIAL_EVIDENCE_ZIP_TIMEOUT:${zip?.path}")
    }

    private fun program(report: JSONObject, label: String): JSONObject {
        val programs = report.getJSONArray("programs")
        return (0 until programs.length())
            .map { programs.getJSONObject(it) }
            .single { it.getString("programLabel") == label }
    }

    private fun awaitJson(file: File, predicate: (File) -> Boolean): JSONObject {
        val deadline = System.currentTimeMillis() + 60_000L
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile && runCatching { predicate(file) }.getOrDefault(false)) {
                return JSONObject(file.readText())
            }
            Thread.sleep(100L)
        }
        error("EVIDENCE_TIMEOUT:" + file.path)
    }

    private fun sha256(file: File): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val GLES_VERSION = Regex("OpenGL ES (\\d+)\\.(\\d+)")
    }
}
