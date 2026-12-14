package com.example.waterworld

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.orb.v3.MasterFidelityV32
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Tab3VisualDiagnosticsContractTest {
    private fun projectRoot(): File {
        var root = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (!File(root, "settings.gradle.kts").isFile && root.parentFile != null) root = checkNotNull(root.parentFile)
        check(File(root, "settings.gradle.kts").isFile) { "Unable to locate Android project root" }
        return root
    }

    @Test
    fun verifiedMasterLoadsFrozenQualityAndKeeps32SliceCore() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val master = MasterFidelityV32.loadVerifiedFromAssets(context.assets)
        master.requireProductionConfiguration()
        assertTrue(master.loadedFromAssets)
        assertEquals(36, master.quality.raymarchStepsFor(MasterFidelityV32.QualityFit.Tier.HIGH))
        assertEquals(28, master.quality.raymarchStepsFor(MasterFidelityV32.QualityFit.Tier.BALANCED))
        assertEquals(20, master.quality.raymarchStepsFor(MasterFidelityV32.QualityFit.Tier.ECO))
        assertEquals(32, master.fluidVolume.depth)
        val summary = JSONObject(master.toRuntimeSummaryJson())
        assertEquals(36, summary.getJSONObject("quality").getInt("raymarchStepsHigh"))
    }

    @Test
    fun productionShadersKeepResidentAlphaAndFishT0Contracts() {
        val root = projectRoot()
        val rendererSource = File(root, "app/src/main/java/com/example/waterworld/WaterWorldStaticRenderer.kt").readText()
        val coreRendererSource = File(root, "app/src/main/java/com/example/orb/scene/OrbFluidVolumeRenderer.kt").readText()
        val volumeOnlySignature = coreRendererSource.substringAfter("fun drawVolumeOnly(").substringBefore("): CoreGpuInspection")
        val drawerSource = File(root, "app/src/main/java/com/example/waterworld/WaterWorldDiagnosticsDrawer.kt").readText()
        val targetPoolSource = File(root, "app/src/main/java/com/example/waterworld/WaterWorldRenderTargetPool.kt").readText()
        assertTrue(rendererSource.contains("raymarchSteps = coreRaymarchSteps"))
        assertFalse(rendererSource.contains("coreFidelity ?: MasterFidelityV32.Default"))
        assertTrue(rendererSource.contains("CORE_FIDELITY_CONFIG_NOT_LOADED_FOR_PRODUCTION_DRAW"))
        assertTrue(rendererSource.contains("residentVisibilityOverrides[group] != false"))
        assertTrue(rendererSource.contains("residentPassGlState.restore()"))
        assertTrue(rendererSource.contains("residentPassStateRestoreCount"))
        assertTrue(coreRendererSource.contains("CORE_RAYMARCH_STEPS_UNIFORM_NOT_ACTIVE_IN_DRAW_PROGRAM"))
        assertTrue(coreRendererSource.contains("raymarchStepsUniformLocation"))
        assertTrue(coreRendererSource.contains("fidelityConfigSha256"))
        assertFalse(volumeOnlySignature.contains("fidelity: MasterFidelityV32 = MasterFidelityV32.Default"))
        assertTrue(drawerSource.contains("TAG_CORE_QUALITY_PREFIX"))
        assertTrue(drawerSource.contains("TAG_RESIDENT_TOGGLE_PREFIX"))
        assertTrue(drawerSource.contains("均衡 28 步"))
        assertTrue(drawerSource.contains("省电 20 步"))
        assertTrue(rendererSource.contains("GL_ONE,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ONE_MINUS_SRC_ALPHA"))
        assertTrue(targetPoolSource.contains("FBO_CREATED"))
        assertTrue(targetPoolSource.contains("FBO_RELEASED"))

        assertTrue(WaterWorldShaders.RESIDENT_RIBBON_FRAGMENT.contains("vec4(rgb * alpha, alpha)"))
        assertTrue(WaterWorldShaders.MESH_VERTEX.contains("tailAmp * 0.15 * bodyMask"))
        assertTrue(WaterWorldShaders.MESH_VERTEX.contains("float headAnchor = smoothstep(uFishRigWeights.x"))
        assertTrue(WaterWorldShaders.MESH_VERTEX.contains("float tailFinZone = smoothstep(1.0 - uFishRigWeights.w"))
        assertTrue(WaterWorldShaders.TRANSPARENT_FRAGMENT.contains("plantWaterNormal"))
        assertTrue(WaterWorldShaders.TRANSPARENT_FRAGMENT.contains("plantCaustics"))

        val mappings = WaterWorldResidentContractV1.CANONICAL_SEGMENT_MAPPINGS
        assertEquals(5, WaterWorldResidentContractV1.TOTAL_RESIDENTS)
        assertEquals(13, mappings.size)
        assertEquals(8, mappings.count { it.segmentPass == "02_RESIDENT_BACK" })
        assertEquals(5, mappings.count { it.segmentPass == "10_RESIDENT_FRONT" })
        val zero = WaterWorldMotionEvaluator.evaluate(WaterWorldMotionProfile.defaultProfile(), 0.0, 0L)
        assertEquals(4, zero.fishStates.size)
        assertTrue(zero.fishStates.values.all { it.tailAmpPx == 0f && it.finAmpPx == 0f })
        assertEquals(32, zero.coreState.sliceCount)
    }

    @Test
    fun diagnosticsExportContainsSessionEventsExceptionsMetricsAndVerifiedHashes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var monotonicNs = 1_000_000_000L
        val mainSha = "2c2f3edf95b4fe339f7943b5c4821c1f7bb01081"
        val session = WaterWorldTab3Diagnostics(context, mainSha) { monotonicNs }
        val snapshot = WaterWorldMotionEvaluator.evaluate(WaterWorldMotionProfile.defaultProfile(), 1.0, 7L)
        val telemetry = JSONObject()
            .put("glVendor", "Test Vendor")
            .put("glRenderer", "Test Renderer")
            .put("glVersion", "OpenGL ES 3.2 Test")
            .put("glslVersion", "OpenGL ES GLSL ES 3.20")
            .put("hardwareGpuVerificationStatus", "SOFTWARE_RENDERER")
            .put("hardwareGpuVerified", false)
            .put("rendererClass", "SOFTWARE_RENDERER")
            .put("gpuTimerStatus", "GPU_TIMER_UNAVAILABLE")
            .put("gpuFrameTimeMs", "GPU_TIMER_UNAVAILABLE")
            .put("coreFidelityConfigSha256", "a".repeat(64))
            .put("coreVolumeSliceCount", 32)
            .put("coreVolumeSliceSemantics", "Z_SLICE_32")
            .put("coreQualityTier", "BALANCED")
            .put("coreRaymarchSteps", 28)
            .put("residentAlphaMode", "PREMULTIPLIED")
            .put("residentBlendFunction", "GL_ONE,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ONE_MINUS_SRC_ALPHA")
            .put("passCount", 11)
            .put("shaderCompileLinkOk", true)
            .put("shaderPrograms", JSONArray().put("TRANSPARENT"))
            .put("shaderProgramCount", 1)
            .put("glErrorCount", 0)
            .put("passRecords", JSONArray().put(JSONObject().put("passId", "07_FISH").put("elapsedCpuMs", 1.2)))
        session.recordEvent("ASSET", "Core", "MASTER_LOADED", "PASS", JSONObject().put("loadedFromAssets", true))
        session.recordException("ERROR", "Renderer", "TEST_FRAME_FAILURE", "FAIL", JSONObject().put("code", "TEST"), IOException("synthetic test exception"))
        session.recordFrame(telemetry, snapshot, 16.0)
        monotonicNs += 1_000_000_000L
        session.recordFrame(telemetry, snapshot, 40.0)
        session.recordSafFailure("SAF_COPY_FAILED", IOException("permission denied by provider"))

        val result = session.exportZip()
        assertTrue(result.file.isFile)
        assertEquals(result.file.length(), result.byteCount)
        val digest = MessageDigest.getInstance("SHA-256").digest(result.file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(result.sha256, digest)
        ZipFile(result.file).use { zip ->
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() })
            val runtime = JSONObject(zip.getInputStream(zip.getEntry("runtime/session.json")).bufferedReader().use { it.readText() })
            assertEquals(session.sessionId, manifest.getString("session_id"))
            assertEquals(session.sessionId, runtime.getString("session_id"))
            assertEquals(mainSha, manifest.getString("main_git_sha"))
            assertTrue(manifest.getString("apk_sha256").isNotBlank())
            assertNotNull(zip.getEntry("renderer/frame_metrics.csv"))
            assertNotNull(zip.getEntry("renderer/render_pass_metrics.csv"))
            assertEquals(4, JSONObject(zip.getInputStream(zip.getEntry("objects/fish_metrics.json")).bufferedReader().use { it.readText() }).getInt("count"))
            assertTrue(JSONObject(zip.getInputStream(zip.getEntry("screenshots/status.json")).bufferedReader().use { it.readText() })
                .getJSONObject("initial").getString("status") == "NOT_AVAILABLE")
            val events = zip.getInputStream(zip.getEntry("runtime/runtime_events.jsonl")).bufferedReader().useLines { lines ->
                lines.filter { it.isNotBlank() }.map(::JSONObject).toList()
            }
            assertTrue(events.any { it.optString("event_name") == "PER_SECOND_SUMMARY" })
            assertTrue(events.any { it.optString("event_name") == "PER_SECOND_STATE" })
            assertTrue(events.all { it.optString("session_id") == session.sessionId })
            val exceptions = zip.getInputStream(zip.getEntry("runtime/exceptions.jsonl")).bufferedReader().useLines { lines ->
                lines.filter { it.isNotBlank() }.map(::JSONObject).toList()
            }
            assertTrue(exceptions.any { it.optString("event_name") == "SAF_COPY_FAILED" })
            assertTrue(zip.entries().asSequence().all { entry -> entry.size >= 0L })
        }
        session.close()
    }

    @Test
    fun safArchiveReopenChecksWholeFileHashSessionAndRequiredZipEntries() {
        val sessionId = "tab3-session-qa"
        val archiveBytes = ByteArrayOutputStream().use { output ->
            ZipOutputStream(output).use { zip ->
                val entries = linkedMapOf(
                    "manifest.json" to JSONObject().put("session_id", sessionId).toString(),
                    "runtime/session.json" to JSONObject().put("session_id", sessionId).toString(),
                    "runtime/runtime_events.jsonl" to "",
                    "device/gpu_info.json" to "{}",
                    "device/gles_info.json" to "{}",
                    "renderer/render_config.json" to "{}",
                    "renderer/render_pass_metrics.csv" to "",
                    "renderer/frame_metrics.csv" to "",
                    "screenshots/status.json" to "{}",
                )
                entries.forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
            output.toByteArray()
        }
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(archiveBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        val count = WaterWorldSafDiagnosticsZipValidator.validate(
            openInputStream = { ByteArrayInputStream(archiveBytes) },
            expectedSessionId = sessionId,
            expectedSha256 = expectedSha,
        )
        assertEquals(9, count)
        assertTrue(runCatching {
            WaterWorldSafDiagnosticsZipValidator.validate(
                openInputStream = { ByteArrayInputStream(archiveBytes) },
                expectedSessionId = sessionId,
                expectedSha256 = "0".repeat(64),
            )
        }.isFailure)
    }

    @Test
    fun debugDrawerExposesRuntimeDiagnosticsExportAction() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val drawer = WaterWorldDiagnosticsDrawer(context, {}, {}, {})
        assertEquals("导出诊断包", drawer.runtimeDiagnosticsButton.text.toString())
        assertEquals(WaterWorldDiagnosticsDrawer.TAG_RUNTIME_DIAGNOSTICS_BUTTON, drawer.runtimeDiagnosticsButton.tag)
        assertFalse(drawer.isExpanded)
        drawer.release()
    }
}
