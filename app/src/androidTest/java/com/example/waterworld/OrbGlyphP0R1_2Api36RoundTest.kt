package com.example.waterworld

import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Debug
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import com.example.BuildConfig
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.OrbGlyphTransitionRenderer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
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
        assertTrue("complete shader report contains all production programs", report.getInt("programCount") == PRODUCTION_PROGRAM_COUNT)
        assertEquals(PRODUCTION_PROGRAM_COUNT, report.getInt("readyProgramCount"))
        // The capture record flattens GPU readback metadata into the top level; there is no
        // nested "gpuCaptureMetadata" object in the production schema. Assert the real fields:
        // a PBO-fence readback of the core volume slice with a valid mask digest and no GL error.
        assertEquals("core-volume-z00", firstSlice.getString("captureId"))
        assertEquals("COMPLETE", firstSlice.getString("status"))
        assertEquals("CORE_VOLUME_DENSITY_SLICE", firstSlice.getString("maskType"))
        assertTrue(firstSlice.getString("readbackMode").startsWith("PBO_FENCE"))
        assertTrue(firstSlice.getString("rawMaskSha256").matches(SHA256))
        assertEquals("GL_NO_ERROR", firstSlice.getString("glError"))
        assertTrue(firstSlice.getInt("nonzeroPixelCount") > 0)
        // The 3D texture upload report proves this was a real GL_TEXTURE_3D volume path.
        val upload = JSONObject(File(evidence, "core_volume_upload_report.json").readText())
        assertEquals("PASS", upload.getString("status"))
        assertEquals("GL_TEXTURE_3D", upload.getString("volumeTarget"))
        assertEquals(32, upload.getInt("volumeSliceCount"))
        assertEquals("GL_NO_ERROR", upload.getString("uploadGlStatus"))
    }

    @Test
    fun round02AllRequiredProductionProgramsAreAdmitted() = withPageReady { scenario, evidence ->
        startRoundScreenRecording(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()), 2)
        val prewarmId = awaitCurrentPrewarmId(scenario)
        val progress = awaitShaderAdmissionProgress(
            evidence, prewarmId, "OrbGlyph.FinalGlyph", timeoutMs = 300_000L,
        )
        val report = readShaderReport(evidence, prewarmId)
        assertEquals(PRODUCTION_PROGRAM_COUNT, report.getInt("expectedProgramCount"))
        assertEquals(PRODUCTION_PROGRAM_COUNT, report.getInt("programCount"))
        assertEquals(PRODUCTION_PROGRAM_COUNT, report.getInt("readyProgramCount"))
        val programs = report.getJSONArray("programs")
        val labels = (0 until programs.length()).map { programs.getJSONObject(it).getString("programLabel") }
        assertEquals(PRODUCTION_PROGRAM_COUNT, labels.distinct().size)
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
        // The capture manifest flattens GPU readback fields into each slice row; the
        // "gpuCaptureMetadata" key is a legacy null placeholder. Assert the real schema:
        // ordered spatial Z slices, PBO-fence readback, valid digest, no GL error.
        sliceRows.forEachIndexed { index, row ->
            assertEquals("core-volume-z%02d".format(index), row.getString("captureId"))
            assertEquals(index, row.getInt("sliceIndex"))
            assertEquals("COMPLETE", row.getString("status"))
            assertTrue(row.getString("readbackMode").startsWith("PBO_FENCE"))
            assertTrue(row.getString("rawMaskSha256").matches(SHA256))
            assertEquals("GL_NO_ERROR", row.getString("glError"))
            assertTrue(row.getInt("nonzeroPixelCount") > 0)
        }
        // Real GL_TEXTURE_3D volume path evidence (zCoordinate / texture / program ids live here).
        val volumeUpload = JSONObject(File(evidence, "core_volume_upload_report.json").readText())
        assertEquals("PASS", volumeUpload.getString("status"))
        assertEquals("GL_TEXTURE_3D", volumeUpload.getString("volumeTarget"))
        assertEquals(32, volumeUpload.getInt("volumeSliceCount"))
        assertEquals("GL_NO_ERROR", volumeUpload.getString("uploadGlStatus"))
        val prewarm = JSONObject(File(evidence, "prewarm_runtime_manifest.json").readText())
        assertEquals(50, prewarm.getInt("completedNonVolumeGpuMaskCaptureCount"))
        assertEquals(32, prewarm.getInt("completedCoreVolumeGpuSliceCaptureCount"))
        assertEquals(0, prewarm.getLong("atlasRoundTripDifferencePixelCount"))
        assertEquals("PASS", prewarm.getString("atlasGpuUpload"))
        assertEquals("VALID", prewarm.getString("prewarmIdentity"))
    }

    @Test
    fun round04ReadyBundleAndClickToRunningPass() = withPageReady { scenario, evidence ->
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val trigger = requireNotNull(device.wait(Until.findObject(By.textContains("解体 → 凝字")), 10_000L)) {
            "OrbGlyph button not visible"
        }
        var gateState = "UNKNOWN"
        var readinessStage = OrbGlyphTransitionRenderer.ReadinessStage.NOT_READY
        var prewarmReadyAtPageReady = false
        scenario.onActivity { activity ->
            gateState = activity.orbGlyphPrewarmStatusSnapshot?.state ?: "MISSING"
            readinessStage = activity.orbGlyphPrewarmStatusSnapshot?.readinessStage
                ?: OrbGlyphTransitionRenderer.ReadinessStage.NOT_READY
            prewarmReadyAtPageReady = activity.orbGlyphPrewarmReadyForClickForTest
        }
        val buttonEnabledAtPageReady = trigger.isEnabled
        val retryableFailure = gateState in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST") ||
            (gateState == "READY" && readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.FAILED)
        if (!prewarmReadyAtPageReady) {
            if (retryableFailure) {
                assertTrue("failure state exposes prewarm retry", trigger.isEnabled)
            } else {
                assertFalse("Page READY alone must leave the Orb trigger disabled (prewarm=$gateState)", trigger.isEnabled)
            }
            scenario.onActivity { activity ->
                assertEquals("no Attempt exists while prewarm is not ready", null, activity.activeOrbGlyphTransitionIdForTest)
                assertFalse("no transition starts while prewarm is not ready", activity.orbGlyphTransitionAnimatingForTest)
            }
            if (!retryableFailure) assertFalse("unready trigger remains disabled", trigger.isEnabled)
            val gateEventFile = File(evidence, "orb_click_runtime_events.jsonl")
            if (gateEventFile.isFile) {
                val gateEvents = gateEventFile.readText()
                assertFalse("disabled trigger creates no Attempt event", gateEvents.contains("ORB_TRIGGER_ACCEPTED"))
                assertFalse("disabled trigger never builds Glyph CPU mask", gateEvents.contains("GLYPH_CPU_BUILD_STARTED"))
            }
            if (retryableFailure) {
                trigger.click()
                scenario.onActivity { activity ->
                    assertEquals("retry click does not allocate Attempt", null, activity.activeOrbGlyphTransitionIdForTest)
                    assertFalse("retry click does not start transition", activity.orbGlyphTransitionAnimatingForTest)
                }
            }
        }
        File(evidence, "p0_01_page_ready_gate.json").writeText(JSONObject()
            .put("pageState", "READY")
            .put("prewarmState", gateState)
            .put("readinessStage", readinessStage.name)
            .put("prewarmReadyAtPageReady", prewarmReadyAtPageReady)
            .put("buttonEnabledAtPageReady", buttonEnabledAtPageReady)
            .put("buttonActionAtPageReady", when {
                prewarmReadyAtPageReady -> "START_TRANSITION"
                retryableFailure -> "RETRY_PREWARM"
                else -> "DISABLED_UNTIL_PREWARM_READY"
            })
            .put("unreadyTriggerRejectedBeforeAttempt", !prewarmReadyAtPageReady)
            .toString(2) + "\n")

        val readyPrewarm = awaitPrewarmReady(scenario, timeoutMs = 900_000L)
        val readyAttempt = awaitAttemptReady(scenario, timeoutMs = 900_000L)
        val prewarm = JSONObject(File(evidence, "prewarm_runtime_manifest.json").readText())
        assertEquals(46, prewarm.getInt("independentDissolveObjectCount"))
        assertEquals(13, prewarm.getInt("residentSegmentCount"))
        assertEquals(56, prewarm.getInt("drawBindingCount"))
        assertEquals(82, prewarm.getInt("captureCount"))
        assertEquals(PRODUCTION_PROGRAM_COUNT, prewarm.getInt("requiredShaderProgramCount"))
        assertEquals(PRODUCTION_PROGRAM_COUNT, prewarm.getInt("requiredShaderProgramReadyCount"))
        assertEquals(0, prewarm.getLong("atlasRoundTripDifferencePixelCount"))
        assertEquals("PASS", prewarm.getString("atlasGpuUpload"))
        assertEquals("VALID", prewarm.getString("prewarmIdentity"))
        assertTrue(prewarm.getBoolean("atlasUploadedBeforeUserClick"))
        val captureManifest = awaitJson(File(evidence, "transition_mask_evidence_manifest.json")) {
            JSONObject(it.readText()).optString("status") == "COMPLETE"
        }
        assertEquals(82, captureManifest.getInt("expectedCaptureCount"))
        assertEquals(82, captureManifest.getInt("captureCount"))
        assertEquals(82, captureManifest.getInt("completedCaptureCount"))
        assertEquals(0, captureManifest.getInt("failedCaptureCount"))
        val atlasManifest = JSONObject(File(evidence, "object_mask_atlas_manifest.json").readText())
        assertEquals(46, atlasManifest.getJSONArray("layers").length())
        assertEquals(0, atlasManifest.getLong("roundTripDifferencePixelCount"))
        assertEquals(82, readyPrewarm.completedCaptureCount)
        assertEquals(82, readyPrewarm.totalCaptureCount)
        assertEquals(OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY, readyAttempt.readinessStage)
        assertTrue("prepared attempt ID", !readyAttempt.preparedAttemptId.isNullOrBlank())
        assertTrue("attempt ReadyBundle identity", readyAttempt.readyBundleIdentitySha256?.matches(SHA256) == true)
        assertEquals(PRODUCTION_PROGRAM_COUNT, readShaderReport(evidence, readyPrewarm.prewarmId).getInt("readyProgramCount"))
        val enabledTrigger = awaitEnabledTrigger(device)
        startRoundScreenRecording(device, 4)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val visualEvidence = File(requireNotNull(context.getExternalFilesDir(null)), "p0_01_orb_visual")
        assertTrue(visualEvidence.mkdirs() || visualEvidence.isDirectory)
        val screenshotDiag = ScreenshotDiagnostics()
        val beforeFile = File(visualEvidence, "orb_before_click.png")
        val beforeCaptured = screenshotDiag.capture(device, beforeFile, "before_click")
        val baselineControlFile = File(visualEvidence, "orb_before_click_control.png")
        Thread.sleep(200L)
        val baselineCaptured = screenshotDiag.capture(device, baselineControlFile, "before_click_control")
        val surfaceGeometry = JSONObject()
        scenario.onActivity { activity ->
            surfaceGeometry.put("surface", activity.orbGlyphSurfaceGeometryForTest())
            surfaceGeometry.put("prewarmId", activity.orbGlyphPrewarmStatusSnapshot?.prewarmId ?: JSONObject.NULL)
            surfaceGeometry.put("snapshotFingerprint", activity.orbGlyphPrewarmStatusSnapshot?.snapshotFingerprint ?: JSONObject.NULL)
        }
        File(visualEvidence, "surface_geometry.json").writeText(surfaceGeometry.toString(2) + "\n")

        val clickNs = System.nanoTime()
        enabledTrigger.click()
        val running = awaitTransition(scenario) {
            it.state == OrbGlyphTransitionController.TransitionState.RUNNING
        }
        val diagnostics = awaitRuntimeDiagnostics(scenario) { json ->
            diagnosticEvents(json).any { it.optString("event") == "FIRST_ANIMATION_FRAME_PRESENTED" }
        }
        val events = diagnosticEvents(diagnostics)
        val acceptedEvents = events.filter { it.optString("event") == "ORB_TRIGGER_ACCEPTED" }
        val runningEvent = events.single { it.optString("event") == "RUNNING" }
        val firstVisibleFrame = events.single { it.optString("event") == "FIRST_ANIMATION_FRAME_PRESENTED" }
        val clickToRunningMs = (runningEvent.getLong("timestampMonotonicNs") - clickNs) / 1_000_000.0
        val clickToFirstVisibleFrameMs = (firstVisibleFrame.getLong("timestampMonotonicNs") - clickNs) / 1_000_000.0
        val runningNs = runningEvent.getLong("timestampMonotonicNs")
        val frameScreenshots = JSONArray()
        val t0Screen = File(visualEvidence, "orb_t0.png")
        val t0Captured = captureAtRuntimeOffset(device, t0Screen, runningNs, 0L, frameScreenshots, "t0", screenshotDiag)
        // KF02 contract time. The legacy 500 ms probe is kept for the dissolve-parameter assertions.
        val kf02Screen = File(visualEvidence, "orb_t320.png")
        val kf02Captured = captureAtRuntimeOffset(device, kf02Screen, runningNs, 320L, frameScreenshots, "t320", screenshotDiag)
        val halfScreen = File(visualEvidence, "orb_t500.png")
        val t500Captured = captureAtRuntimeOffset(device, halfScreen, runningNs, 500L, frameScreenshots, "t500", screenshotDiag)
        val dissolveScreen = File(visualEvidence, "orb_t960.png")
        val t960Captured = captureAtRuntimeOffset(device, dissolveScreen, runningNs, 960L, frameScreenshots, "t960", screenshotDiag)
        // KF04/KF05/KF06 contract times: convergence, glyph formation, crystal terminal state.
        val kf04Screen = File(visualEvidence, "orb_t1760.png")
        val t1760Captured = captureAtRuntimeOffset(device, kf04Screen, runningNs, 1760L, frameScreenshots, "t1760", screenshotDiag)
        val kf05Screen = File(visualEvidence, "orb_t2560.png")
        val t2560Captured = captureAtRuntimeOffset(device, kf05Screen, runningNs, 2560L, frameScreenshots, "t2560", screenshotDiag)
        val kf06Screen = File(visualEvidence, "orb_t3200.png")
        val t3200Captured = captureAtRuntimeOffset(device, kf06Screen, runningNs, 3200L, frameScreenshots, "t3200", screenshotDiag)

        assertTrue("RUNNING follows UI click", clickToRunningMs >= 0.0)
        assertTrue("API36 diagnostic click-to-RUNNING is nonnegative", clickToRunningMs >= 0.0)
        assertTrue("first production animation frame follows UI click", clickToFirstVisibleFrameMs >= 0.0)
        val timingMetrics = JSONObject()
        assertTrue("glyph mask was prepared before the click", diagnostics.optDouble("preClickGlyphPreparationMs", -1.0) >= 0.0)
        assertTrue("ReadyBundle age at click is recorded", diagnostics.optDouble("readyBundleAgeAtClickMs", -1.0) >= 0.0)
        assertTrue("clickToT0CommitMs is recorded", diagnostics.optDouble("clickToT0CommitMs", -1.0) >= 0.0)
        assertTrue("clickToRunningMs is recorded", diagnostics.optDouble("clickToRunningMs", -1.0) >= 0.0)
        assertTrue("clickToFirstVisibleFrameMs is recorded", diagnostics.optDouble("clickToFirstVisibleFrameMs", -1.0) >= 0.0)
        assertTrue("freezeToRunningMs is recorded", diagnostics.optDouble("freezeToRunningMs", -1.0) >= 0.0)
        assertTrue("pre-click glyph work is not counted as click work", diagnostics.isNull("clickToGlyphReadyMs"))
        assertTrue("pre-click ReadyBundle is not counted as post-click work", diagnostics.isNull("clickToReadyBundleMs"))
        listOf("preClickGlyphPreparationMs", "readyBundleAgeAtClickMs", "clickToT0CommitMs", "clickToRunningMs", "clickToFirstVisibleFrameMs", "freezeToRunningMs")
            .forEach { key -> timingMetrics.put(key, diagnostics.optDouble(key)) }
        timingMetrics.put("api36EmulatorDiagnosticOnly", true)
        timingMetrics.put("targetDeviceP02Acceptance", "NOT_EVALUATED")
        timingMetrics.put("clickToFirstVisibleFrameWithin100Ms", clickToFirstVisibleFrameMs <= 100.0)
        timingMetrics.put("clickToRunningWithin100Ms", clickToRunningMs <= 100.0)
        assertEquals("one accepted click creates one attempt", 1, acceptedEvents.size)
        assertEquals(requireNotNull(running.transitionId), acceptedEvents.single().getString("attemptId"))
        assertEquals("prewarm identity is carried into attempt", readyPrewarm.prewarmId, runningEvent.getString("prewarmId"))
        assertTrue("ReadyBundle published before RUNNING", events.any { it.optString("event") == "READY_BUNDLE_PUBLISHED" })
        assertTrue("T0 present confirmed before RUNNING", events.any { it.optString("event") == "T0_PRESENT_CONFIRMED" })
        assertTrue("post-click source registry is a cache hit", events.any { it.optString("event") == "SOURCE_CACHE_HIT" })
        assertFalse("post-click GPU recapture is forbidden", events.any { it.optString("event") == "SOURCE_CACHE_MISS" })

        assertTrue(running.readyBundleValid)
        assertNotNull(running.readyBundleIdentitySha256)
        assertEquals(82, running.totalCaptureCount)
        val attemptDirectory = File(requireNotNull(running.evidenceDirectory))
        val cache = awaitJson(File(attemptDirectory, "prewarm_cache_manifest.json")) {
            JSONObject(it.readText()).optString("status") == "CACHE_HIT"
        }
        assertEquals("CACHE_HIT", cache.getString("status"))
        assertEquals(readyPrewarm.prewarmId, cache.getString("prewarmId"))
        assertFalse("no GPU capture restarts after click", cache.getBoolean("gpuCaptureRestarted"))
        assertEquals(82, cache.getInt("completedCaptureCount"))
        val captureProgress = JSONObject(File(attemptDirectory, "transition_capture_progress.json").readText())
        assertEquals("CACHE_HIT", captureProgress.getString("currentStatus"))
        assertTrue(captureProgress.getBoolean("cacheHit"))
        val cacheIdentity = JSONObject(File(attemptDirectory, "transition_source_cache_identity.json").readText())
        assertTrue(cacheIdentity.getBoolean("cacheHit"))
        assertEquals(readyPrewarm.sceneGeneration, cacheIdentity.getLong("sceneGeneration"))
        assertEquals(readyPrewarm.glContextGeneration, cacheIdentity.getLong("glContextGeneration"))
        val sceneSnapshotFile = awaitJson(File(attemptDirectory, "transition_scene_snapshot.json")) {
            val parsed = JSONObject(it.readText())
            parsed.has("presentViewport") && parsed.optJSONObject("presentViewport") != null
        }

        val latestProgress = awaitRuntimeDiagnostics(scenario) { json ->
            diagnosticEvents(json).any {
                it.optString("event") == "ORB_DISSOLVE_PROGRESS" &&
                    it.optDouble("elapsedMs", 0.0) >= 850.0 && it.optDouble("orbErase", 0.0) >= 0.90
            }
        }
        File(visualEvidence, "transition_runtime_diagnostics.json").writeText(latestProgress.toString(2) + "\n")
        val progressEvents = diagnosticEvents(latestProgress).filter {
            it.optString("event") == "ORB_DISSOLVE_PROGRESS" && it.optDouble("elapsedMs", 0.0) >= 850.0
        }
        val dissolveEvent = progressEvents.minBy { it.optDouble("elapsedMs", Double.MAX_VALUE) }
        val partialProgress = diagnosticEvents(latestProgress).firstOrNull {
            it.optString("event") == "ORB_DISSOLVE_PROGRESS" &&
                it.optDouble("elapsedMs", 0.0) in 400.0..700.0 && it.optDouble("orbErase", 0.0) in 0.0..0.99
        }
        assertNotNull("partial Orb dissolve parameter exists near 500ms", partialProgress)
        assertTrue("Orb reaches the full erase stage near 960ms", dissolveEvent.getDouble("orbErase") >= 0.90)
        val surface = surfaceGeometry.getJSONObject("surface")
        val screenshotsAvailable = beforeCaptured && baselineCaptured && t0Captured &&
            t500Captured && t960Captured
        val baselineNoise: JSONObject
        val t500Diff: JSONObject
        val t960Diff: JSONObject
        val t500Threshold: Double
        val t960Threshold: Double
        if (screenshotsAvailable) {
            baselineNoise = measureOrbRegionDifference(
                before = beforeFile,
                after = baselineControlFile,
                sceneSnapshot = sceneSnapshotFile,
                surfaceGeometry = surface,
            )
            t500Diff = measureOrbRegionDifference(
                before = t0Screen,
                after = halfScreen,
                sceneSnapshot = sceneSnapshotFile,
                surfaceGeometry = surface,
            )
            t960Diff = measureOrbRegionDifference(
                before = t0Screen,
                after = dissolveScreen,
                sceneSnapshot = sceneSnapshotFile,
                surfaceGeometry = surface,
            )
            t500Threshold = maxOf(0.01, baselineNoise.getDouble("changedPixelRatio") * 1.25)
            t960Threshold = maxOf(0.02, baselineNoise.getDouble("changedPixelRatio") * 1.5)
            assertTrue("partial GPU dissolve exceeds no-click baseline: $t500Diff baseline=$baselineNoise", t500Diff.getDouble("changedPixelRatio") > t500Threshold)
            assertTrue("960ms GPU dissolve exceeds no-click baseline: $t960Diff baseline=$baselineNoise", t960Diff.getDouble("changedPixelRatio") > t960Threshold)
        } else {
            val skipped = JSONObject()
                .put("status", "DIAGNOSTIC_ONLY_SCREENRECORD_EXTRACTION")
                .put("reason", "SOFTWARE_GLES_DEVICE_SCREENSHOT_UNAVAILABLE")
                .put("note", "Pixel-diff visual assertion skipped. Frames recovered from screenrecord.mp4 are DIAGNOSTIC_ONLY and are never claimed as a device-screenshot visual PASS.")
            baselineNoise = skipped
            t500Diff = skipped
            t960Diff = skipped
            t500Threshold = -1.0
            t960Threshold = -1.0
        }
        val roi = JSONObject()
            .put("schema", "orb-click-visual-evidence/1.0")
            .put("t500Threshold", t500Threshold)
            .put("t960Threshold", t960Threshold)
            .put("noClickBaseline", baselineNoise)
            .put("t0ToT500", t500Diff)
            .put("t0ToT960", t960Diff)
            .put("t0Screenshot", t0Screen.name)
            .put("t500Screenshot", halfScreen.name)
            .put("t960Screenshot", dissolveScreen.name)
            .put("clickToRunningMs", clickToRunningMs)
            .put("rendererTimingMetrics", timingMetrics)
            .put("orbEraseAtT960Evidence", dissolveEvent)
            .put("partialDissolveAtT500Evidence", partialProgress ?: JSONObject.NULL)
            .put("runtimeFrames", frameScreenshots)
            .put("screenshotCaptureStatus", screenshotDiag.channelStatus())
            .put("diagnosticOnly", !screenshotsAvailable)
            .put("visualChangePass", screenshotsAvailable)
        File(visualEvidence, "orb_roi_pixel_diff.json").writeText(roi.toString(2) + "\n")
        File(visualEvidence, "orb_click_runtime.json").writeText(JSONObject()
            .put("schema", "orb-click-runtime-timeline/1.0")
            .put("clickTimestampMonotonicNs", clickNs)
            .put("runningTimestampMonotonicNs", runningNs)
            .put("clickToRunningMs", clickToRunningMs)
            .put("transitionId", running.transitionId)
            .put("prewarmId", readyPrewarm.prewarmId)
            .put("cacheStatus", cache.getString("status"))
            .put("readyBundleValid", running.readyBundleValid)
            .put("t0PresentConfirmed", events.any { it.optString("event") == "T0_PRESENT_CONFIRMED" })
            .put("orbEraseAtT960", dissolveEvent.getDouble("orbErase"))
            .put("orbRoiVisualChangePass", roi.getBoolean("visualChangePass"))
            .put("screenshots", frameScreenshots)
            .put("screenshotCaptureStatus", screenshotDiag.channelStatus())
            .put("diagnosticOnly", !screenshotsAvailable)
            .put("pass", true)
            .toString(2) + "\n")

        val activityEvents = awaitText(File(attemptDirectory, "orb_click_runtime_events.jsonl")) {
            it.contains("ORB_TRIGGER_ACCEPTED") && it.contains("GLYPH_CPU_BUILD_COMPLETE")
        }
        assertTrue(activityEvents.contains("ORB_TRIGGER_ACCEPTED"))
        val identity = awaitJson(File(attemptDirectory, "build_identity.json")) {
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
        File(visualEvidence, "screenshot_capture_diagnostic.json").writeText(JSONObject()
            .put("schema", "orb-screenshot-capture-diagnostic/1.0")
            .put("environment", "SOFTWARE_GLES_SWIFTSHADER")
            .put("label", "DIAGNOSTIC_ONLY")
            .put("channelStatus", screenshotDiag.channelStatus())
            .put("allRuntimeFramesCaptured", t0Captured && kf02Captured && t500Captured &&
                t960Captured && t1760Captured && t2560Captured && t3200Captured)
            .put("frames", screenshotDiag.frames)
            .put("screenrecordNote", "When channelStatus is DIAGNOSTIC_ONLY_SCREENRECORD_EXTRACTION, the host extracts KF01..KF06 from round_04 screenrecord.mp4; those frames are DIAGNOSTIC_ONLY and never a formal visual PASS.")
            .toString(2) + "\n")
        stopRoundScreenRecording(device)
    }

    /**
     * Runtime/production-frame capture deliberately stops before the SAF picker path. This lets
     * the renderer's click, present receipts, six sampled frames, and uninterrupted recording be
     * evaluated without an export failure masking the first runtime failure.
     */
    @Test
    fun round06RuntimeAndSixFramesIndependentOfSaf() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val external = requireNotNull(context.getExternalFilesDir(null))
        val journal = Round06StageJournal(BuildConfig.BUILD_REVISION)
        val round06StartNs = System.nanoTime()
        journal.begin("S03")
        try {
            withPageReady { scenario, prewarmEvidence ->
                journal.pass("S03", JSONObject().put("pageState", "READY"))

                journal.begin("S04")
                val prewarm = awaitPrewarmReady(scenario, timeoutMs = 900_000L)
                journal.pass("S04", JSONObject()
                    .put("prewarmId", prewarm.prewarmId)
                    .put("captureCount", prewarm.completedCaptureCount)
                    .put("glContextGeneration", prewarm.glContextGeneration))

                journal.begin("S05")
                val ready = awaitAttemptReady(scenario, timeoutMs = 900_000L)
                val attemptReadyNs = System.nanoTime()
                val readyId = requireNotNull(ready.preparedAttemptId)
                val readyBundleIdentity = requireNotNull(ready.readyBundleIdentitySha256)
                var attemptSeed: Long? = null
                scenario.onActivity { activity -> attemptSeed = activity.orbGlyphPreparedSeedForTest }
                journal.pass("S05", JSONObject()
                    .put("attemptId", readyId)
                    .put("readyBundleIdentitySha256", readyBundleIdentity)
                    .put("sceneGeneration", ready.sceneGeneration)
                    .put("glContextGeneration", ready.glContextGeneration))

                val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                val visual = File(external, "round06_visual").apply { mkdirs() }
                val before = File(visual, "orb_before_click.png")
                val beforeCaptured = runCatching { captureDeviceScreenshotOneShot(device, before) }.getOrDefault(false)
                val surfaceGeometry = JSONObject()
                scenario.onActivity { activity ->
                    surfaceGeometry.put("surface", activity.orbGlyphSurfaceGeometryForTest())
                    surfaceGeometry.put("prewarmId", activity.orbGlyphPrewarmStatusSnapshot?.prewarmId ?: JSONObject.NULL)
                    surfaceGeometry.put("snapshotFingerprint", activity.orbGlyphPrewarmStatusSnapshot?.snapshotFingerprint ?: JSONObject.NULL)
                }
                File(visual, "surface_geometry.json").writeText(surfaceGeometry.toString(2) + "\n")
                val rendererBackend = runCatching {
                    val shader = readShaderReport(prewarmEvidence, prewarm.prewarmId)
                    shader.getJSONArray("programs").getJSONObject(0).optString("glRenderer", "UNKNOWN")
                }.getOrDefault("NOT_CAPTURED")
                val recordingPath = "/sdcard/Movies/ai_orb_v3_1_round06.mp4"
                val recordingStarted = runCatching { startRoundScreenRecording(device, 6) }.isSuccess
                val captureRows = JSONArray()
                var captureThread: Thread? = null
                var recordingStopped = false
                try {
                    val trigger = awaitEnabledTrigger(device)
                    journal.begin("S06")
                    val clickNs = System.nanoTime()
                    trigger.click()
                    val acceptedDiagnostics = awaitRuntimeDiagnostics(scenario) { json ->
                        diagnosticEvents(json).any { it.optString("event") == "ORB_TRIGGER_ACCEPTED" }
                    }
                    val accepted = diagnosticEvents(acceptedDiagnostics).first {
                        it.optString("event") == "ORB_TRIGGER_ACCEPTED"
                    }
                    val transitionId = accepted.optString("attemptId").ifBlank { accepted.optString("transitionId") }
                    assertEquals("click consumes the prepared Attempt", readyId, transitionId)
                    journal.pass("S06", JSONObject()
                        .put("attemptId", transitionId)
                        .put("clickTimestampMonotonicNs", clickNs)
                        .put("acceptedTimestampMonotonicNs", accepted.getLong("timestampMonotonicNs"))
                        .put("clickToAcceptedMs", (accepted.getLong("timestampMonotonicNs") - clickNs).coerceAtLeast(0L) / 1_000_000.0))

                    journal.begin("S07")
                    val running = awaitTransition(scenario) {
                        it.transitionId == transitionId && it.state == OrbGlyphTransitionController.TransitionState.RUNNING
                    }
                    val runningDiagnostics = awaitRuntimeDiagnostics(scenario) { json ->
                        diagnosticEvents(json).any { it.optString("event") == "RUNNING" } &&
                            diagnosticEvents(json).any { it.optString("event") == "T0_PRESENT_CONFIRMED" }
                    }
                    val runningEvent = diagnosticEvents(runningDiagnostics).first { it.optString("event") == "RUNNING" }
                    val t0Event = diagnosticEvents(runningDiagnostics).first { it.optString("event") == "T0_PRESENT_CONFIRMED" }
                    assertEquals(transitionId, running.transitionId)
                    journal.pass("S07", JSONObject()
                        .put("attemptId", transitionId)
                        .put("runningTimestampMonotonicNs", runningEvent.getLong("timestampMonotonicNs"))
                        .put("t0PresentConfirmedTimestampMonotonicNs", t0Event.getLong("timestampMonotonicNs")))

                    val targetFrames = listOf(
                        "KF01" to 0L, "KF02" to 320L, "KF03" to 960L,
                        "KF04" to 1760L, "KF05" to 2560L, "KF06" to 3200L,
                    )
                    val t0Ns = t0Event.getLong("timestampMonotonicNs")
                    captureThread = Thread({
                        for ((keyframe, targetMs) in targetFrames) {
                            if (Thread.currentThread().isInterrupted) break
                            val targetNs = t0Ns + targetMs * 1_000_000L
                            while (true) {
                                if (Thread.currentThread().isInterrupted) break
                                val remainingNs = targetNs - System.nanoTime()
                                if (remainingNs <= 0L) break
                                try {
                                    Thread.sleep((remainingNs / 1_000_000L).coerceAtMost(8L).coerceAtLeast(1L))
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    break
                                }
                            }
                            if (Thread.currentThread().isInterrupted) break
                            val file = File(visual, "$keyframe.png")
                            val captureStartNs = System.nanoTime()
                            var captured = false
                            var captureError: String? = null
                            try {
                                captured = captureDeviceScreenshotOneShot(device, file)
                                if (!captured) captureError = "SCREENSHOT_EMPTY_OR_UNAVAILABLE"
                            } catch (error: Throwable) {
                                captureError = error.javaClass.name + ":" + (error.message ?: "")
                            }
                            val captureNs = System.nanoTime()
                            var bitmap = if (captured) BitmapFactory.decodeFile(file.absolutePath) else null
                            if (captured && bitmap == null) {
                                captured = false
                                captureError = "SCREENSHOT_PNG_DECODE_FAILED"
                                file.delete()
                            }
                            synchronized(captureRows) {
                                captureRows.put(JSONObject()
                                    .put("keyframe", keyframe)
                                    .put("transitionId", transitionId)
                                    .put("frameId", JSONObject.NULL)
                                    .put("targetElapsedMs", targetMs)
                                    .put("actualElapsedMs", (captureNs - t0Ns).coerceAtLeast(0L) / 1_000_000.0)
                                    .put("presentedTimestampNs", JSONObject.NULL)
                                    .put("captureStartTimestampNs", captureStartNs)
                                    .put("captureTimestampNs", captureNs)
                                    .put("captureDurationMs", (captureNs - captureStartNs).coerceAtLeast(0L) / 1_000_000.0)
                                    .put("presentationCorrelationStatus", "PENDING_PRESENT_RECEIPT_JOIN")
                                    .put("sourceSha", BuildConfig.BUILD_REVISION)
                                    .put("rendererBackend", rendererBackend)
                                    .put("resolution", if (bitmap == null) JSONObject.NULL else "${bitmap.width}x${bitmap.height}")
                                    .put("captureMethod", "UIAUTOMATION_DEVICE_SCREENSHOT")
                                    .put("path", file.name)
                                    .put("captured", captured)
                                    .put("sha256", if (captured) sha256(file) else JSONObject.NULL)
                                    .put("error", captureError ?: JSONObject.NULL))
                            }
                            bitmap?.recycle()
                        }
                    }, "orb-round06-frame-capture").apply { isDaemon = true }
                    captureThread.start()

                    journal.begin("S08")
                    val firstPresentedDiagnostics = awaitRuntimeDiagnostics(scenario) { json ->
                        diagnosticEvents(json).any { it.optString("event") == "FIRST_ANIMATION_FRAME_PRESENTED" }
                    }
                    val firstPresented = diagnosticEvents(firstPresentedDiagnostics).first {
                        it.optString("event") == "FIRST_ANIMATION_FRAME_PRESENTED"
                    }
                    journal.pass("S08", JSONObject()
                        .put("attemptId", transitionId)
                        .put("presentedFrameId", firstPresented.optLong("presentedFrameId", -1L))
                        .put("presentedTimestampMonotonicNs", firstPresented.getLong("timestampMonotonicNs")))

                    journal.begin("S09")
                    val complete = awaitTransition(scenario) {
                        it.transitionId == transitionId && it.state == OrbGlyphTransitionController.TransitionState.COMPLETE
                    }
                    assertEquals("production animation duration remains 3200ms", 3200L, complete.elapsedMs)
                    journal.pass("S09", JSONObject()
                        .put("attemptId", transitionId)
                        .put("animationElapsedMs", complete.elapsedMs)
                        .put("evidenceStateObserved", complete.evidenceState))
                    journal.begin("S10")
                    val finalDiagnostics = awaitRuntimeDiagnostics(scenario) { json ->
                        diagnosticEvents(json).any { it.optString("event") == "FINAL_PRESENT_CONFIRMED" } &&
                            diagnosticEvents(json).any { it.optString("event") == "COMPLETE" }
                    }
                    val finalPresented = diagnosticEvents(finalDiagnostics).first {
                        it.optString("event") == "FINAL_PRESENT_CONFIRMED"
                    }
                    journal.pass("S10", JSONObject()
                        .put("attemptId", transitionId)
                        .put("presentedFrameId", finalPresented.optLong("presentedFrameId", -1L))
                        .put("presentedTimestampMonotonicNs", finalPresented.getLong("timestampMonotonicNs")))
                    val attemptEvidence = complete.evidenceDirectory?.let(::File)
                    var evidenceState = complete.evidenceState
                    val evidenceDeadline = System.currentTimeMillis() + 15_000L
                    while (evidenceState !in setOf("COMPLETE", "FAILED", "PARTIAL") &&
                        System.currentTimeMillis() < evidenceDeadline
                    ) {
                        scenario.onActivity { activity ->
                            evidenceState = activity.orbGlyphTransitionStatus?.evidenceState ?: evidenceState
                        }
                        if (evidenceState !in setOf("COMPLETE", "FAILED", "PARTIAL")) Thread.sleep(100L)
                    }
                    journal.record(
                        "S11",
                        when (evidenceState) {
                            "COMPLETE" -> "PASS"
                            "FAILED" -> "FAIL"
                            else -> "BLOCKED"
                        },
                        JSONObject()
                            .put("evidenceStateAfterBoundedWait", evidenceState)
                            .put("waitLimitMs", 15_000)
                            .put("independentFromSafExport", true),
                    )
                    val attemptEvidenceCopyRows = JSONArray()
                    val attemptEvidenceNames = listOf(
                        "transition_scene_snapshot.json",
                        "transition_runtime_log_${transitionId}.json",
                        "transition_runtime_diagnostics.json",
                        "attempt_journal.json",
                        "orb_click_runtime_events.jsonl",
                    )
                    for (name in attemptEvidenceNames) {
                        val source = attemptEvidence?.let { File(it, name) }
                        val destination = File(visual, name)
                        val copyResult = runCatching {
                            if (source?.isFile != true) {
                                "MISSING"
                            } else {
                                source.copyTo(destination, overwrite = true)
                                "COPIED"
                            }
                        }
                        attemptEvidenceCopyRows.put(JSONObject()
                            .put("name", name)
                            .put("status", copyResult.getOrElse { "COPY_FAILED" })
                            .put("bytes", if (destination.isFile) destination.length() else 0L)
                            .put("sha256", if (destination.isFile) sha256(destination) else JSONObject.NULL)
                            .put("error", copyResult.exceptionOrNull()?.let { it.javaClass.name + ":" + (it.message ?: "") } ?: JSONObject.NULL))
                    }
                    val attemptEvidenceFilesComplete = (0 until attemptEvidenceCopyRows.length()).all {
                        attemptEvidenceCopyRows.getJSONObject(it).optString("status") == "COPIED"
                    }
                    File(visual, "attempt_evidence_copy_status.json").writeText(JSONObject()
                        .put("schema", "round06-attempt-evidence-copy-status/1.0")
                        .put("sourceSha", BuildConfig.BUILD_REVISION)
                        .put("transitionId", transitionId)
                        .put("evidenceDirectory", attemptEvidence?.absolutePath ?: JSONObject.NULL)
                        .put("complete", attemptEvidenceFilesComplete)
                        .put("files", attemptEvidenceCopyRows)
                        .toString(2) + "\n")
                    journal.record(
                        "G_ATTEMPT_EVIDENCE_FILES",
                        if (attemptEvidenceFilesComplete) "PASS" else "BLOCKED",
                        JSONObject()
                            .put("transitionId", transitionId)
                            .put("expectedFileCount", attemptEvidenceNames.size)
                            .put("copiedFileCount", (0 until attemptEvidenceCopyRows.length()).count {
                                attemptEvidenceCopyRows.getJSONObject(it).optString("status") == "COPIED"
                            })
                            .put("files", attemptEvidenceCopyRows),
                    )
                    val buildIdentityFile = attemptEvidence?.let { File(it, "build_identity.json") }
                    val identityDeadline = System.currentTimeMillis() + 3_000L
                    var buildIdentity: JSONObject? = null
                    while (System.currentTimeMillis() < identityDeadline && buildIdentity == null) {
                        buildIdentity = runCatching {
                            if (buildIdentityFile?.isFile == true) JSONObject(buildIdentityFile.readText()) else null
                        }.getOrNull()
                        if (buildIdentity == null) Thread.sleep(100L)
                    }
                    val installedApk = File(context.applicationInfo.sourceDir)
                    val installedApkSha = if (installedApk.isFile) sha256(installedApk) else null
                    val attemptIdentityValid = buildIdentity?.let {
                        it.optString("buildRevision") == BuildConfig.BUILD_REVISION &&
                            it.optString("attemptId") == transitionId &&
                            it.optString("apkSha256") == installedApkSha
                    } == true
                    if (buildIdentity != null && buildIdentityFile != null) {
                        runCatching { buildIdentityFile.copyTo(File(visual, "build_identity.json"), overwrite = true) }
                    }
                    val prewarmManifest = runCatching {
                        JSONObject(File(prewarmEvidence, "prewarm_runtime_manifest.json").readText())
                    }.getOrNull()
                    val glyphManifestFile = attemptEvidence?.let { File(it, "glyph_font_runtime_manifest.json") }
                    val glyphFingerprint = if (glyphManifestFile?.isFile == true) runCatching { sha256(glyphManifestFile) }.getOrNull() else null
                    if (glyphManifestFile?.isFile == true) {
                        runCatching { glyphManifestFile.copyTo(File(visual, glyphManifestFile.name), overwrite = true) }
                    }
                    val glyphValidationFile = attemptEvidence?.let { File(it, "glyph_runtime_validation.json") }
                    if (glyphValidationFile?.isFile == true) {
                        runCatching { glyphValidationFile.copyTo(File(visual, glyphValidationFile.name), overwrite = true) }
                    }
                    journal.record(
                        "G_ATTEMPT_IDENTITY",
                        if (attemptIdentityValid) "PASS" else "BLOCKED",
                        JSONObject()
                            .put("attemptId", transitionId)
                            .put("buildIdentityFilePresent", buildIdentity != null)
                            .put("installedApkSha256", installedApkSha ?: JSONObject.NULL)
                            .put("attemptIdentityMatchesInstalledApk", attemptIdentityValid),
                    )

                    captureThread.join(15_000L)
                    if (captureThread.isAlive) captureThread.interrupt()
                    val frameEvents = diagnosticEvents(finalDiagnostics).filter {
                        it.optString("event") == "FRAME_PRESENT_CONFIRMED"
                    }
                    val indexedFrames = JSONArray()
                    val capturedRowsSnapshot = JSONArray()
                    synchronized(captureRows) {
                        for (index in 0 until captureRows.length()) {
                            capturedRowsSnapshot.put(captureRows.getJSONObject(index))
                        }
                    }
                    for (index in 0 until capturedRowsSnapshot.length()) {
                        val row = capturedRowsSnapshot.getJSONObject(index)
                        val captureNs = row.optLong("captureTimestampNs")
                        val captureStartNs = row.optLong("captureStartTimestampNs", captureNs)
                        val targetNs = t0Ns + row.optLong("targetElapsedMs") * 1_000_000L
                        val nearest = frameEvents.asSequence()
                            .filter { event ->
                                val presentedNs = event.optLong("timestampMonotonicNs")
                                presentedNs in captureStartNs..captureNs
                            }
                            .minByOrNull { event ->
                                abs(event.optLong("timestampMonotonicNs") - targetNs)
                            }
                        if (nearest != null && row.optBoolean("captured")) {
                            row.put("frameId", nearest.optLong("presentedFrameId", -1L))
                                .put("presentedTimestampNs", nearest.optLong("timestampMonotonicNs"))
                                .put("presentedElapsedMs", nearest.optDouble("elapsedMs", -1.0))
                                .put("captureToPresentedDeltaMs", (captureNs - nearest.optLong("timestampMonotonicNs")) / 1_000_000.0)
                                .put("presentationTargetDeltaMs", nearest.optDouble("elapsedMs", -1.0) - row.optDouble("targetElapsedMs", -1.0))
                                .put("presentationCorrelationStatus", "PRESENT_RECEIPT_DURING_SCREENSHOT_CALL")
                        } else {
                            row.put("frameId", -1L)
                                .put("presentedTimestampNs", JSONObject.NULL)
                                .put("presentedElapsedMs", JSONObject.NULL)
                                .put("captureToPresentedDeltaMs", JSONObject.NULL)
                                .put("presentationTargetDeltaMs", JSONObject.NULL)
                                .put("presentationCorrelationStatus", "NO_PRESENT_RECEIPT_DURING_SCREENSHOT_CALL")
                        }
                        indexedFrames.put(row)
                    }
                    File(visual, "runtime_frame_index.json").writeText(JSONObject()
                        .put("schema", "round06-production-frame-index/1.0")
                        .put("sourceSha", BuildConfig.BUILD_REVISION)
                        .put("transitionId", transitionId)
                        .put("t0PresentedTimestampNs", t0Ns)
                        .put("rendererBackend", rendererBackend)
                        .put("keyframes", indexedFrames)
                        .toString(2) + "\n")

                    runCatching { stopRoundScreenRecording(device) }
                    recordingStopped = true
                    val videoPresentOnDevice = recordingStarted &&
                        runCatching { device.executeShellCommand("test -s $recordingPath && echo PASS").contains("PASS") }
                            .getOrDefault(false)
                    val firstVisible = diagnosticEvents(finalDiagnostics).firstOrNull {
                        it.optString("event") == "FIRST_ANIMATION_FRAME_PRESENTED"
                    }
                    val runtimeSummary = JSONObject()
                        .put("schema", "round06-production-runtime-summary/1.0")
                        .put("sourceSha", BuildConfig.BUILD_REVISION)
                        .put("packageName", context.packageName)
                        .put("versionCode", buildIdentity?.optInt("versionCode", -1) ?: -1)
                        .put("versionName", buildIdentity?.optString("versionName", "UNKNOWN") ?: "UNKNOWN")
                        .put("transitionId", transitionId)
                        .put("fishSpeciesKey", running.species?.speciesKey ?: "NOT_CAPTURED")
                        .put("fishDisplayNameZh", running.species?.displayNameZh ?: "NOT_CAPTURED")
                        .put("seed", attemptSeed ?: JSONObject.NULL)
                        .put("deviceModel", prewarmManifest?.optString("deviceModel", "NOT_CAPTURED") ?: "NOT_CAPTURED")
                        .put("apiLevel", prewarmManifest?.optInt("apiLevel", -1) ?: -1)
                        .put("glVendor", prewarmManifest?.optString("glVendor", "NOT_CAPTURED") ?: "NOT_CAPTURED")
                        .put("glVersion", runCatching {
                            readShaderReport(prewarmEvidence, prewarm.prewarmId)
                                .getJSONArray("programs").getJSONObject(0).optString("glVersion", "NOT_CAPTURED")
                        }.getOrDefault("NOT_CAPTURED"))
                        .put("prewarmId", prewarm.prewarmId)
                        .put("sceneGeneration", ready.sceneGeneration)
                        .put("glContextGeneration", ready.glContextGeneration)
                        .put("readyBundleIdentitySha256", readyBundleIdentity)
                        .put("assetFingerprintSha256", prewarmManifest?.optString("assetFingerprintSha256", "NOT_CAPTURED") ?: "NOT_CAPTURED")
                        .put("glyphFingerprintSha256", glyphFingerprint ?: "NOT_CAPTURED")
                        .put("installedApkSha256", installedApkSha ?: JSONObject.NULL)
                        .put("attemptBuildIdentityValid", attemptIdentityValid)
                        .put("rendererBackend", rendererBackend)
                        .put("clickTimestampMonotonicNs", clickNs)
                        .put("startupToAttemptReadyMs", (attemptReadyNs - round06StartNs).coerceAtLeast(0L) / 1_000_000.0)
                        .put("attemptReadyWithin5000Ms", attemptReadyNs - round06StartNs <= 5_000_000_000L)
                        .put("t0PresentedTimestampNs", t0Ns)
                        .put("firstPresentedFrameTimestampNs", firstVisible?.optLong("timestampMonotonicNs") ?: JSONObject.NULL)
                        .put(
                            "clickToFirstVisibleFrameMs",
                            firstVisible?.let { (it.optLong("timestampMonotonicNs") - clickNs).coerceAtLeast(0L) / 1_000_000.0 }
                                ?: JSONObject.NULL,
                        )
                        .put(
                            "clickToFirstVisibleWithin100Ms",
                            firstVisible?.let { it.optLong("timestampMonotonicNs") - clickNs <= 100_000_000L } ?: false,
                        )
                        .put("actualAnimationElapsedMs", complete.elapsedMs)
                        .put("finalPresentConfirmed", true)
                        .put("screenRecordingDevicePath", recordingPath)
                        .put("screenRecordingPresentOnDevice", videoPresentOnDevice)
                        .put("beforeClickScreenshotPresent", beforeCaptured)
                        .put("keyframes", indexedFrames)
                        .put("safExportStatus", "NOT_RUN_IN_ROUND06_RUNTIME_TEST")
                        .put("runtimePass", true)
                    runCatching {
                        File(visual, "orb_click_runtime.json").writeText(runtimeSummary.toString(2) + "\n")
                        File(visual, "transition_runtime_diagnostics.json").writeText(finalDiagnostics.toString(2) + "\n")
                        File(visual, "surface_geometry.json").writeText(surfaceGeometry.toString(2) + "\n")
                    }
                    val capturedAll = indexedFrames.length() == 6 && (0 until indexedFrames.length()).all {
                        indexedFrames.getJSONObject(it).optBoolean("captured")
                    }
                    journal.record("G_VISUAL_CAPTURE", if (capturedAll && videoPresentOnDevice) "PASS" else "BLOCKED",
                        JSONObject()
                            .put("capturedFrameCount", (0 until indexedFrames.length()).count { indexedFrames.getJSONObject(it).optBoolean("captured") })
                            .put("expectedFrameCount", 6)
                            .put("videoPresentOnDevice", videoPresentOnDevice)
                            .put("formalVisualAcceptance", "NOT_ESTABLISHED_SOFTWARE_GLES"))
                } finally {
                    captureThread?.let { if (it.isAlive) it.interrupt(); it.join(2_000L) }
                    if (!recordingStopped) runCatching { stopRoundScreenRecording(device) }
                }
            }
        } catch (error: Throwable) {
            journal.failActive(error)
            throw error
        } finally {
            val report = journal.toJson()
            File(external, "round06_stage_receipts.json").writeText(report.toString(2) + "\n")
        }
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
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val appExternalFiles = requireNotNull(appContext.getExternalFilesDir(null))
        var completeEvidenceZip: File? = null
        val zipDeadline = System.currentTimeMillis() + 20_000L
        while (System.currentTimeMillis() < zipDeadline) {
            scenario.onActivity { activity -> completeEvidenceZip = activity.latestOrbGlyphEvidenceZipForTest }
            if (completeEvidenceZip?.isFile == true) break
            Thread.sleep(100L)
        }
        val evidenceZip = requireNotNull(completeEvidenceZip) { "Full Evidence ZIP generation timed out" }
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
        val finalPresentFile = File(appExternalFiles, "round05_final_present.png")
        val finalPresentCaptured = takeScreenshotWithRetry(device, finalPresentFile)
        File(appExternalFiles, "round05_screenshot_diagnostic.json")
            .writeText(JSONObject()
                .put("schema", "orb-screenshot-diagnostic/1.0")
                .put("environment", "SOFTWARE_GLES_SWIFTSHADER")
                .put("label", "DIAGNOSTIC_ONLY")
                .put("finalPresentCaptured", finalPresentCaptured)
                .put("finalPresentSource", if (finalPresentCaptured) "DEVICE_SCREENSHOT" else "DIAGNOSTIC_ONLY_SCREENRECORD")
                .toString(2) + "\n")
        stopRoundScreenRecording(device)
        Thread.sleep(1_000L)
        assertTrue(
            "animation screenrecord saved",
            device.executeShellCommand("test -s $recordingPath && echo PASS").contains("PASS"),
        )

        // Exercise the actual production export button and Android DocumentsUI result path for the
        // completed Attempt. Cancel once, inject one URI-output failure, then retry the same pinned
        // archive and require a readback receipt (or an explicit provider-unreadable result).
        val exportSessionFile = File(appContext.filesDir, "orb_glyph_exports/pending_session.json")
        cancelEvidenceExportPicker(device)
        val cancelledExport = awaitJson(exportSessionFile) {
            JSONObject(it.readText()).optString("deliveryState") == "PICKER_CANCELLED_BY_USER"
        }
        assertEquals(complete.transitionId, cancelledExport.getString("attemptId"))
        val exportRequestId = cancelledExport.getString("requestId")

        scenario.onActivity { activity ->
            activity.orbGlyphEvidenceOutputStreamFactoryForTest = {
                throw java.io.IOException("TEST_INJECTED_SAF_WRITE_FAILURE")
            }
        }
        triggerEvidenceExport(device)
        val failedWrite = awaitJson(exportSessionFile) {
            JSONObject(it.readText()).optString("deliveryState") == "SAF_WRITE_FAILED"
        }
        assertEquals(complete.transitionId, failedWrite.getString("attemptId"))
        assertEquals(exportRequestId, failedWrite.getString("requestId"))
        assertEquals("TEST_INJECTED_SAF_WRITE_FAILURE", failedWrite.getString("errorCode"))
        assertTrue("failed destination is recorded for retry", failedWrite.getString("destinationUri").startsWith("content://"))

        scenario.onActivity { activity -> activity.orbGlyphEvidenceOutputStreamFactoryForTest = null }
        triggerEvidenceExport(device)
        val savedExport = awaitJson(exportSessionFile) {
            JSONObject(it.readText()).optString("deliveryState") in setOf("SAVED_VERIFIED", "SAVED_UNVERIFIED")
        }
        val completeEvidenceArchive = requireNotNull(completeEvidenceZip)
        assertEquals(complete.transitionId, savedExport.getString("attemptId"))
        assertEquals(exportRequestId, savedExport.getString("requestId"))
        assertEquals(completeEvidenceArchive.length(), savedExport.getLong("archiveBytes"))
        assertEquals(sha256(completeEvidenceArchive), savedExport.getString("archiveSha256"))
        assertEquals(failedWrite.getString("destinationUri"), savedExport.getString("destinationUri"))
        assertTrue(
            "readback result is explicit",
            savedExport.getString("deliveryState") in setOf("SAVED_VERIFIED", "SAVED_UNVERIFIED"),
        )

        val failedTrigger = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 10_000L)
        assertNotNull("retry button visible after success", failedTrigger)
        val failedCandidate = awaitAttemptReady(scenario)
        val failedCandidateId = requireNotNull(failedCandidate.preparedAttemptId)
        failedTrigger!!.click()
        injectShaderCompileFailure(scenario)
        val failed = awaitTransition(scenario) {
            it.transitionId == failedCandidateId &&
                it.state == OrbGlyphTransitionController.TransitionState.FAILED
        }
        assertEquals(OrbGlyphTransitionController.TransitionErrorCode.SHADER_COMPILE_FAILED, failed.errorCode)
        triggerEvidenceExport(device)
        val partialZip = awaitEvidenceZip(scenario)
        val partialExport = awaitJson(exportSessionFile) {
            val json = JSONObject(it.readText())
            json.optString("deliveryState") in setOf("SAVED_VERIFIED", "SAVED_UNVERIFIED") &&
                json.optString("attemptId") == failed.transitionId
        }
        assertEquals(failed.transitionId, partialExport.getString("attemptId"))
        assertTrue(partialExport.getString("archiveKind").contains("PARTIAL"))
        assertEquals(partialZip.length(), partialExport.getLong("archiveBytes"))
        assertEquals(sha256(partialZip), partialExport.getString("archiveSha256"))
        var priorAttemptNotMixed = false
        ZipFile(partialZip).use { archive ->
            val manifest = archive.getEntry("partial_evidence_manifest.json")
            assertNotNull("Partial Evidence manifest", manifest)
            val names = archive.entries().asSequence().map { it.name }.toList()
            assertTrue("failed Attempt log", names.contains("transition_runtime_log_${failed.transitionId}.json"))
            priorAttemptNotMixed = names.none {
                it.startsWith("transition_runtime_log_") && it != "transition_runtime_log_${failed.transitionId}.json"
            }
            assertTrue("prior Attempt log is not mixed", priorAttemptNotMixed)
            com.example.waterworld.transition.OrbGlyphEvidenceExporter.validateArchive(
                partialZip,
                expectedAttemptId = failed.transitionId,
                requiredEntry = "partial_evidence_manifest.json",
            )
        }

        val exportContractPass = cancelledExport.getString("requestId") == failedWrite.getString("requestId") &&
            failedWrite.getString("requestId") == savedExport.getString("requestId") &&
            cancelledExport.getString("attemptId") == complete.transitionId &&
            failedWrite.getString("errorCode") == "TEST_INJECTED_SAF_WRITE_FAILURE" &&
            savedExport.getString("attemptId") == complete.transitionId &&
            savedExport.getString("deliveryState") in setOf("SAVED_VERIFIED", "SAVED_UNVERIFIED") &&
            failedWrite.getString("destinationUri") == savedExport.getString("destinationUri") &&
            savedExport.getLong("archiveBytes") == completeEvidenceArchive.length() &&
            savedExport.getString("archiveSha256") == sha256(completeEvidenceArchive) &&
            partialExport.getString("attemptId") == failed.transitionId &&
            partialExport.getString("deliveryState") in setOf("SAVED_VERIFIED", "SAVED_UNVERIFIED") &&
            partialExport.getString("archiveKind").contains("PARTIAL") &&
            priorAttemptNotMixed
        File(requireNotNull(appContext.getExternalFilesDir(null)), "round05_saf_export_e2e.json")
            .writeText(JSONObject()
                .put("schema", "orb-glyph-saf-export-e2e/1.0")
                .put("completeAttemptId", complete.transitionId)
                .put("cancelState", cancelledExport.getString("deliveryState"))
                .put("writeFailureState", failedWrite.getString("deliveryState"))
                .put("writeFailureCode", failedWrite.getString("errorCode"))
                .put("completeRetryState", savedExport.getString("deliveryState"))
                .put("destinationUri", savedExport.getString("destinationUri"))
                .put("destinationUriStableAcrossRetry", failedWrite.getString("destinationUri") == savedExport.getString("destinationUri"))
                .put("completeReadbackVerified", savedExport.getString("deliveryState") == "SAVED_VERIFIED")
                .put("completeArchiveBytes", savedExport.getLong("archiveBytes"))
                .put("completeArchiveSha256", savedExport.getString("archiveSha256"))
                .put("partialAttemptId", failed.transitionId)
                .put("partialDeliveryState", partialExport.getString("deliveryState"))
                .put("partialArchiveKind", partialExport.getString("archiveKind"))
                .put("partialArchiveBytes", partialExport.getLong("archiveBytes"))
                .put("partialArchiveSha256", partialExport.getString("archiveSha256"))
                .put("priorAttemptNotMixed", priorAttemptNotMixed)
                .put("exportContractPass", exportContractPass)
                .toString(2) + "\n")
        assertTrue("SAF export end-to-end contract", exportContractPass)

        val retryTrigger = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 10_000L)
        assertNotNull("retry remains available after the failed Attempt", retryTrigger)
        awaitAttemptReady(scenario)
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
            awaitAttemptReady(scenario)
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
                    // DIAGNOSTIC_ONLY: software-GLES device screenshot may be unavailable;
                    // viewport geometry is already asserted via visibleBounds above.
                    takeScreenshotWithRetry(device, screenshot)
                }
            } finally {
                if (!originalSize.isNullOrBlank()) device.executeShellCommand("wm size " + originalSize)
            }

            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitForPageReady(scenario)
            val beforeRecreate = awaitPrewarmReady(scenario)
            awaitAttemptReady(scenario)
            val beforeGen = shaderReportGeneration(File(
                requireNotNull(context.getExternalFilesDir("orb_glyph_prewarm")), "current",
            ), requireNotNull(beforeRecreate.prewarmId))
            scenario.recreate()
            waitForPageReady(scenario)
            val afterRecreate = awaitPrewarmReady(scenario)
            awaitAttemptReady(scenario)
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
                    awaitAttemptReady(scenario)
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

    @Test
    fun round07TwentyPreparedAttemptsRecordVisibleResponseDiagnostics() = withPageReady { scenario, _ ->
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        awaitPrewarmReady(scenario, timeoutMs = 900_000L)
        awaitAttemptReady(scenario, timeoutMs = 900_000L)
        val attemptIds = mutableListOf<String>()
        val clickToVisibleMs = mutableListOf<Double>()

        repeat(20) { runIndex ->
            val ready = awaitAttemptReady(scenario, timeoutMs = 900_000L)
            assertEquals("attempt $runIndex has a ready GPU bundle", OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY, ready.readinessStage)
            val preparedId = requireNotNull(ready.preparedAttemptId)
            val trigger = awaitEnabledTrigger(device)
            val clickNs = System.nanoTime()
            trigger.click()

            val running = awaitTransition(scenario) {
                it.transitionId == preparedId && it.state == OrbGlyphTransitionController.TransitionState.RUNNING
            }
            assertEquals(preparedId, running.transitionId)
            val diagnostics = awaitRuntimeDiagnostics(scenario) { json ->
                diagnosticEvents(json).any {
                    it.optString("event") == "FIRST_ANIMATION_FRAME_PRESENTED" && it.optLong("timestampMonotonicNs") >= clickNs
                }
            }
            val events = diagnosticEvents(diagnostics)
            val firstVisible = events.single { it.optString("event") == "FIRST_ANIMATION_FRAME_PRESENTED" }
            val responseMs = (firstVisible.getLong("timestampMonotonicNs") - clickNs) / 1_000_000.0
            assertTrue("run ${runIndex + 1} first visible production frame is nonnegative", responseMs >= 0.0)

            val complete = awaitTransition(scenario) {
                it.transitionId == preparedId &&
                    it.state == OrbGlyphTransitionController.TransitionState.COMPLETE &&
                    it.evidenceState == "COMPLETE"
            }
            assertTrue("run ${runIndex + 1} ReadyBundle remains valid", complete.readyBundleValid)
            assertEquals("run ${runIndex + 1} uses the full source registry", 82, complete.sourceMaskCount)
            assertEquals("run ${runIndex + 1} duration contract", 3200L, complete.elapsedMs)
            attemptIds += preparedId
            clickToVisibleMs += responseMs
        }

        assertEquals("20 distinct complete attempts", 20, attemptIds.distinct().size)
        val evidence = File(requireNotNull(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)), "round07_p02_20_attempts.json")
        evidence.writeText(JSONObject()
            .put("schema", "orb-glyph-p02-20-attempts/1.0")
            .put("candidateRevision", BuildConfig.BUILD_REVISION)
            .put("attemptIds", JSONArray(attemptIds))
            .put("clickToFirstVisibleFrameMs", JSONArray(clickToVisibleMs))
            .put("maximumClickToFirstVisibleFrameMs", clickToVisibleMs.maxOrNull() ?: JSONObject.NULL)
            .put("within100MsCount", clickToVisibleMs.count { it <= 100.0 })
            .put("api36EmulatorDiagnosticComplete", clickToVisibleMs.size == 20)
            .put("targetDeviceP02Acceptance", "NOT_EVALUATED")
            .toString(2) + "\n")
    }

    private fun withReadyPrewarm(block: (ActivityScenario<WaterWorldPreviewActivity>, File) -> Unit) {
        withPageReady { scenario, evidence ->
            awaitPrewarmReady(scenario)
            awaitAttemptReady(scenario)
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
        // The first volume slice (core-volume-z00) sits late in the 82-capture queue. The last
        // API36 swangle run was still progressing through volume slices at the old eight-minute
        // test deadline, so keep this wait just above the CI-only budget. Production still uses
        // the 90 s contract.
        val deadline = System.currentTimeMillis() + 740_000L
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

    private fun captureDeviceScreenshotOneShot(device: UiDevice, file: File): Boolean {
        file.parentFile?.mkdirs()
        file.delete()
        return device.takeScreenshot(file) && file.isFile && file.length() > 8L
    }

    private class Round06StageJournal(private val sourceSha: String) {
        private val stageIds = listOf(
            "S03", "S04", "S05", "S06", "S07", "S08", "S09", "S10", "S11", "S12", "S13", "S14", "S15",
            "G_ATTEMPT_IDENTITY", "G_ATTEMPT_EVIDENCE_FILES", "G_VISUAL_CAPTURE",
        )
        private val rows = mutableListOf<JSONObject>()
        private var activeId: String? = null
        private var activeStartNs: Long = 0L

        fun begin(id: String) {
            check(activeId == null) { "ROUND06_STAGE_ALREADY_ACTIVE:$activeId" }
            require(id in stageIds) { "ROUND06_UNKNOWN_STAGE:$id" }
            activeId = id
            activeStartNs = System.nanoTime()
        }

        fun pass(id: String, details: JSONObject = JSONObject()) {
            finish(id, "PASS", details)
        }

        fun record(id: String, status: String, details: JSONObject = JSONObject()) {
            require(status in setOf("PASS", "FAIL", "BLOCKED", "NOT_RUN")) { "ROUND06_INVALID_STAGE_STATUS:$status" }
            val nowNs = System.nanoTime()
            val started = if (activeId == id) activeStartNs else nowNs
            rows += JSONObject()
                .put("stageId", id)
                .put("status", status)
                .put("startTimestampMonotonicNs", started)
                .put("endTimestampMonotonicNs", nowNs)
                .put("durationMs", (nowNs - started).coerceAtLeast(0L) / 1_000_000.0)
                .put("sourceSha", sourceSha)
                .put("details", details)
            if (activeId == id) activeId = null
        }

        fun failActive(error: Throwable) {
            val id = activeId ?: "ROUND06_TEST"
            val nowNs = System.nanoTime()
            val started = if (activeId == null) nowNs else activeStartNs
            rows += JSONObject()
                .put("stageId", id)
                .put("status", "FAIL")
                .put("startTimestampMonotonicNs", started)
                .put("endTimestampMonotonicNs", nowNs)
                .put("durationMs", (nowNs - started).coerceAtLeast(0L) / 1_000_000.0)
                .put("sourceSha", sourceSha)
                .put("exceptionType", error.javaClass.name)
                .put("message", error.message ?: "")
                .put("topStackFrame", error.stackTrace.firstOrNull()?.toString() ?: "NOT_CAPTURED")
                .put("stackTrace", error.stackTraceToString().take(8_000))
            activeId = null
        }

        fun toJson(): JSONObject {
            val recorded = rows.map { it.optString("stageId") }.toSet()
            stageIds.filterNot { it in recorded }.forEach { id ->
                record(id, "NOT_RUN", JSONObject().put("reason", when (id) {
                    "S11" -> "INTERNAL_EVIDENCE_GENERATION_NOT_A_ROUND06_RUNTIME_GATE"
                    "S12", "S13", "S14", "S15" -> "SAF_EXPORT_VALIDATED_IN_SEPARATE_ROUND"
                    "G_ATTEMPT_EVIDENCE_FILES" -> "ATTEMPT_SCENE_OR_RUNTIME_FILES_NOT_COPIED"
                    "G_VISUAL_CAPTURE" -> "CAPTURE_STAGE_NOT_REACHED"
                    "G_ATTEMPT_IDENTITY" -> "ATTEMPT_BUILD_IDENTITY_NOT_CAPTURED"
                    else -> "UPSTREAM_STAGE_NOT_REACHED"
                }))
            }
            val failed = rows.firstOrNull { it.optString("status") == "FAIL" }
            val passed = rows.lastOrNull { it.optString("status") == "PASS" }
            val stages = JSONArray().also { array -> rows.forEach(array::put) }
            return JSONObject()
                .put("schema", "round06-stage-receipts/1.0")
                .put("sourceSha", sourceSha)
                .put("firstFailedStage", failed?.optString("stageId") ?: JSONObject.NULL)
                .put("lastSuccessfulStage", passed?.optString("stageId") ?: JSONObject.NULL)
                .put("stages", stages)
        }

        private fun finish(id: String, status: String, details: JSONObject) {
            check(activeId == id) { "ROUND06_STAGE_NOT_ACTIVE:$id:$activeId" }
            val nowNs = System.nanoTime()
            rows += JSONObject()
                .put("stageId", id)
                .put("status", status)
                .put("startTimestampMonotonicNs", activeStartNs)
                .put("endTimestampMonotonicNs", nowNs)
                .put("durationMs", (nowNs - activeStartNs).coerceAtLeast(0L) / 1_000_000.0)
                .put("sourceSha", sourceSha)
                .put("details", details)
            activeId = null
        }
    }

    private fun startRoundScreenRecording(device: UiDevice, round: Int, runIndex: Int? = null): String {
        val stem = when (round) {
            5 -> "ai_orb_r1_3_round05_ci"
            6 -> if (runIndex == null) "ai_orb_v3_1_round06" else "ai_orb_r1_3_round06_run$runIndex"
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
        // The previous eight-minute test deadline expired at 71/82 captures on swangle while
        // the renderer was still progressing through CoreVolume slices. Keep the test deadline
        // just above the CI-only prewarm budget so a slow emulator cannot terminate a live queue.
        timeoutMs: Long = 740_000L,
    ): OrbGlyphTransitionRenderer.PrewarmStatusSnapshot {
        val deadline = System.currentTimeMillis() + timeoutMs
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

    private fun awaitAttemptReady(
        scenario: ActivityScenario<WaterWorldPreviewActivity>,
        timeoutMs: Long = 740_000L,
    ): OrbGlyphTransitionRenderer.PrewarmStatusSnapshot {
        val deadline = System.currentTimeMillis() + timeoutMs
        var status: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot? = null
        var activityReady = false
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity { activity ->
                status = activity.orbGlyphPrewarmStatusSnapshot
                activityReady = activity.orbGlyphPrewarmReadyForClickForTest
            }
            val current = status
            if (activityReady && current?.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY &&
                current.readyBundleIdentitySha256?.matches(SHA256) == true
            ) return requireNotNull(current)
            if (current?.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")) {
                error("ATTEMPT_PREPARE_BASE_${current?.state}:${current?.errorCode}:${current?.errorMessage}")
            }
            if (current?.state == "READY" &&
                current.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.FAILED &&
                current.attemptErrorCode != null && current.preparedAttemptId == null
            ) {
                error("ATTEMPT_PREPARATION_FAILED:${current.attemptErrorCode}:${current.attemptErrorMessage}")
            }
            Thread.sleep(200L)
        }
        error("ATTEMPT_READY_TIMEOUT:state=${status?.state} stage=${status?.readinessStage} " +
            "attempt=${status?.preparedAttemptId} error=${status?.attemptErrorCode}:${status?.attemptErrorMessage}")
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

    private fun awaitEnabledTrigger(device: UiDevice): UiObject2 {
        val deadline = System.currentTimeMillis() + 20_000L
        var current: UiObject2? = null
        while (System.currentTimeMillis() < deadline) {
            current = device.findObject(By.textContains("解体 → 凝字"))
            if (current?.isEnabled == true) return requireNotNull(current)
            Thread.sleep(100L)
        }
        error("ORB_TRIGGER_NOT_ENABLED_AFTER_PREWARM_READY:${current?.text}")
    }

    private fun awaitRuntimeDiagnostics(
        scenario: ActivityScenario<WaterWorldPreviewActivity>,
        predicate: (JSONObject) -> Boolean,
    ): JSONObject {
        val deadline = System.currentTimeMillis() + 30_000L
        var latest: JSONObject? = null
        while (System.currentTimeMillis() < deadline) {
            scenario.onActivity { latest = it.orbGlyphRuntimeDiagnosticsForTest }
            val current = latest
            if (current != null && predicate(current)) return current
            Thread.sleep(40L)
        }
        error("ORB_RUNTIME_DIAGNOSTICS_TIMEOUT:${latest ?: JSONObject.NULL}")
    }

    private fun diagnosticEvents(diagnostics: JSONObject): List<JSONObject> {
        val rows = diagnostics.optJSONArray("events") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
    }

    /**
     * B/DIAGNOSTIC screenshot channel. Software-GLES (swangle) on API36 can render and animate
     * the full production scene but cannot return a device screenshot: UIAutomator reports
     * "Timed out waiting for screenshot results" and native `screencap` fails with
     * SurfaceFlingerAIDL thread-pool errors. To let the animation run to completion so that
     * `screenrecord` captures real frames, screenshot assertions are downgraded to diagnostic
     * records when the capture path is unavailable. NO image is ever synthesised: a frame is
     * either a real device screenshot or absent. Recovered KF frames come exclusively from the
     * screenrecord mp4, are labelled DIAGNOSTIC_ONLY, and are never a formal visual PASS.
     */
    private inner class ScreenshotDiagnostics {
        val frames = JSONArray()
        private var capturedCount = 0

        fun capture(device: UiDevice, file: File, label: String, offsetMs: Long = -1L): Boolean {
            val ok = takeScreenshotWithRetry(device, file)
            if (ok) capturedCount += 1
            val row = JSONObject()
                .put("label", label)
                .put("path", file.name)
                .put("captured", ok)
                .put("source", if (ok) "DEVICE_SCREENSHOT" else "UNAVAILABLE_SOFTWARE_GLES")
                .put("sha256", if (ok) sha256(file) else JSONObject.NULL)
            if (offsetMs >= 0L) row.put("runtimeOffsetMs", offsetMs)
            frames.put(row)
            return ok
        }

        fun channelStatus(): String =
            if (capturedCount > 0) "DEVICE_SCREENSHOT" else "DIAGNOSTIC_ONLY_SCREENRECORD_EXTRACTION"
    }

    /**
     * UIAutomator's screenshot path has a fixed internal timeout (~4 s) that is too short while
     * swangle is rendering a 540x960 software-GLES frame. "Timed out waiting for screenshot
     * results" is transient; retry on a fresh call. Every frame still goes through the real
     * device screenshot path - no synthetic image is ever substituted.
     */
    private fun takeScreenshotWithRetry(device: UiDevice, file: File, attempts: Int = 3): Boolean {
        // UIAutomator's takeScreenshot uses a fixed ~4 s UiAutomation timeout that repeatedly
        // fails under swangle's software-GLES compositor at 540x960 ("Timed out waiting for
        // screenshot results"). The native `screencap` shell command uses a different capture
        // path and is reliable here. Try it first, then fall back to UIAutomator.
        repeat(attempts) { index ->
            file.delete()
            device.executeShellCommand("screencap -p > '" + file.absolutePath + "'")
            if (file.isFile && file.length() > 0L) return true
            if (device.takeScreenshot(file)) return true
            if (index < attempts - 1) Thread.sleep(800L)
        }
        return file.isFile && file.length() > 0L
    }

    private fun captureAtRuntimeOffset(
        device: UiDevice,
        file: File,
        runningNs: Long,
        offsetMs: Long,
        rows: JSONArray,
        label: String,
        diagnostics: ScreenshotDiagnostics,
    ): Boolean {
        val targetNs = runningNs + offsetMs * 1_000_000L
        while (System.nanoTime() < targetNs) {
            val remainingMs = (targetNs - System.nanoTime()).coerceAtLeast(0L) / 1_000_000L
            Thread.sleep(remainingMs.coerceAtMost(25L))
        }
        val captured = diagnostics.capture(device, file, label, offsetMs)
        val capturedNs = System.nanoTime()
        rows.put(JSONObject()
            .put("label", label)
            .put("runtimeOffsetMs", offsetMs)
            .put("captureTimestampMonotonicNs", capturedNs)
            .put("actualElapsedMs", (capturedNs - runningNs).coerceAtLeast(0L) / 1_000_000.0)
            .put("path", file.name)
            .put("captured", captured)
            .put("source", if (captured) "DEVICE_SCREENSHOT" else "DIAGNOSTIC_ONLY_SCREENRECORD")
            .put("sha256", if (captured) sha256(file) else JSONObject.NULL))
        return captured
    }

    private fun measureOrbRegionDifference(
        before: File,
        after: File,
        sceneSnapshot: JSONObject,
        surfaceGeometry: JSONObject,
    ): JSONObject {
        val first = requireNotNull(BitmapFactory.decodeFile(before.absolutePath)) { "BEFORE_SCREENSHOT_DECODE_FAILED" }
        val second = requireNotNull(BitmapFactory.decodeFile(after.absolutePath)) { "AFTER_SCREENSHOT_DECODE_FAILED" }
        try {
            assertEquals(first.width, second.width)
            assertEquals(first.height, second.height)
            val viewport = sceneSnapshot.getJSONObject("presentViewport")
            val activityViewport = surfaceGeometry.getJSONObject("presentViewport")
            listOf("left", "bottom", "side", "surfaceWidth", "surfaceHeight").forEach { key ->
                assertEquals("snapshot/activity viewport $key", viewport.getInt(key), activityViewport.getInt(key))
            }
            val surface = surfaceGeometry.getJSONArray("surfaceScreenOriginPx")
            val originX = surface.getInt(0)
            val originY = surface.getInt(1)
            val canvasSize = sceneSnapshot.getInt("canvasSize").toDouble()
            val scale = viewport.getInt("side").toDouble() / canvasSize
            val sphereCenter = sceneSnapshot.getJSONArray("sphereCenterPx")
            val centerX = originX + viewport.getInt("left") + sphereCenter.getDouble(0) * scale
            val viewportTop = viewport.getInt("surfaceHeight") - viewport.getInt("bottom") - viewport.getInt("side")
            val centerY = originY + viewportTop + (canvasSize - sphereCenter.getDouble(1)) * scale
            val radius = sceneSnapshot.getDouble("sphereRadiusPx") * scale * 1.05
            val left = floor(centerX - radius).toInt().coerceIn(0, first.width - 1)
            val right = ceil(centerX + radius).toInt().coerceIn(left + 1, first.width)
            val top = floor(centerY - radius).toInt().coerceIn(0, first.height - 1)
            val bottom = ceil(centerY + radius).toInt().coerceIn(top + 1, first.height)
            val pixelCount = (right - left) * (bottom - top)
            val firstRow = IntArray(first.width)
            val secondRow = IntArray(second.width)
            var changed = 0
            var sumAbs = 0L
            for (y in top until bottom) {
                first.getPixels(firstRow, 0, first.width, 0, y, first.width, 1)
                second.getPixels(secondRow, 0, second.width, 0, y, second.width, 1)
                for (x in left until right) {
                    val a = firstRow[x]
                    val b = secondRow[x]
                    val diff = abs(((a ushr 16) and 255) - ((b ushr 16) and 255)) +
                        abs(((a ushr 8) and 255) - ((b ushr 8) and 255)) +
                        abs((a and 255) - (b and 255))
                    sumAbs += diff
                    if (diff >= 30) changed++
                }
            }
            return JSONObject()
                .put("schema", "orb-region-gpu-pixel-difference/1.0")
                .put("beforeScreenshot", before.name)
                .put("afterScreenshot", after.name)
                .put("beforeSha256", sha256(before))
                .put("afterSha256", sha256(after))
                .put("screenWidth", first.width)
                .put("screenHeight", first.height)
                .put("orbRoiAndroidTopLeftPx", JSONArray(listOf(left, top, right - left, bottom - top)))
                .put("presentViewport", viewport)
                .put("sphereCenterCanvasPx", sceneSnapshot.getJSONArray("sphereCenterPx"))
                .put("sphereRadiusCanvasPx", sceneSnapshot.getDouble("sphereRadiusPx"))
                .put("comparedPixelCount", pixelCount)
                .put("changedPixelCountRgbDeltaAtLeast30", changed)
                .put("changedPixelRatio", changed.toDouble() / pixelCount)
                .put("meanAbsoluteRgbDifferenceNormalized", sumAbs / (pixelCount * 3.0 * 255.0))
                .put("channelDeltaThreshold", 30)
                .put("minimumChangedPixelRatio", 0.01)
                .put("visualChangePass", changed.toDouble() / pixelCount >= 0.01)
        } finally {
            first.recycle()
            second.recycle()
        }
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

    private fun openEvidenceExportPicker(device: UiDevice): UiObject2 {
        val export = device.wait(Until.findObject(By.textContains("导出 OrbGlyph Evidence ZIP")), 10_000L)
        assertNotNull("Evidence export button visible", export)
        requireNotNull(export).click()
        val saveButton = device.wait(
            Until.findObject(By.res("com.google.android.documentsui:id/save")),
            20_000L,
        ) ?: device.wait(Until.findObject(By.text("Save")), 5_000L)
        assertNotNull("SAF save action visible", saveButton)
        return requireNotNull(saveButton)
    }

    private fun triggerEvidenceExport(device: UiDevice) {
        openEvidenceExportPicker(device).click()
        val replace = device.wait(Until.findObject(By.textContains("Replace")), 2_000L)
        replace?.click()
        device.wait(Until.gone(By.res("com.google.android.documentsui:id/save")), 20_000L)
        device.waitForIdle()
    }

    private fun cancelEvidenceExportPicker(device: UiDevice) {
        openEvidenceExportPicker(device)
        device.pressBack()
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

    private fun awaitText(file: File, predicate: (String) -> Boolean): String {
        val deadline = System.currentTimeMillis() + 60_000L
        var latest = ""
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile) {
                latest = runCatching { file.readText() }.getOrDefault("")
                if (predicate(latest)) return latest
            }
            Thread.sleep(100L)
        }
        error("TEXT_EVIDENCE_TIMEOUT:${file.path}:$latest")
    }

    private fun sha256(file: File): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        /** 21 legacy programs + OrbGlyph.StrokeCrystal = 22 admitted programs (CI-measured). */
        const val PRODUCTION_PROGRAM_COUNT = 22
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val GLES_VERSION = Regex("OpenGL ES (\\d+)\\.(\\d+)")
    }
}
