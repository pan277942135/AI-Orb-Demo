package com.example.waterworld

import com.example.waterworld.transition.OrbGlyphEvidenceExporter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OrbGlyphEvidenceExporterRobolectricTest {

    @Test
    fun partialExportRemainsExplicitlyPartialAndDoesNotRequireFullCaptureFiles() {
        val directory = File(System.getProperty("java.io.tmpdir"), "orb-glyph-partial-${UUID.randomUUID()}")
        assertTrue(directory.mkdirs())
        try {
            File(directory, "attempt_journal.json").writeText(
                JSONObject().put("stageId", "GPU_CAPTURE").put("businessState", "PREPARING").toString()
            )
            File(directory, "diagnostic.txt").writeText("in progress\n")

            val zip = OrbGlyphEvidenceExporter.createPartialZip(directory)
            assertTrue(zip.isFile && zip.length() > 0L)
            ZipFile(zip).use { archive ->
                val manifest = archive.getInputStream(archive.getEntry("partial_evidence_manifest.json"))
                    .bufferedReader().use { JSONObject(it.readText()) }
                assertTrue("PARTIAL" == manifest.getString("evidenceKind"))
                assertTrue("BEST_EFFORT_FILE_SNAPSHOT" == manifest.getString("snapshotMode"))
                assertTrue(archive.getEntry("attempt_journal.json") != null)
                assertTrue(archive.getEntry("diagnostic.txt") != null)
                assertTrue(archive.entries().asSequence().all { !it.name.endsWith(".zip", ignoreCase = true) })
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun completeRuntimeEvidenceRequiresFinalFrameHashAndValidZip() {
        val directory = File(System.getProperty("java.io.tmpdir"), "orb-glyph-evidence-${UUID.randomUUID()}")
        assertTrue(directory.mkdirs())
        val logName = "transition_runtime_log_complete-test.json"
        val revision = "unit-test-build-revision"
        val attemptId = "complete-test"
        val prewarmId = "prewarm-test"
        val sceneGeneration = 17L
        val glContextGeneration = 23L
        val snapshotFingerprint = "b".repeat(64)
        val frames = JSONArray()
            .put(JSONObject().put("elapsedMs", 0.0).put("keyframe", "KF01"))
            .put(JSONObject().put("elapsedMs", 3200.0).put("keyframe", "KF06"))
        File(directory, logName).writeText(JSONObject()
            .put("transitionId", "complete-test")
            .put("terminalState", "COMPLETE")
            .put("lastFrameElapsedMs", 3200.0)
            .put("snapshotFingerprint", snapshotFingerprint)
            .put("snapshot", JSONObject()
                .put("sceneGeneration", sceneGeneration)
                .put("glContextGeneration", glContextGeneration)
                .put("snapshotFingerprint", snapshotFingerprint))
            .put("errorCode", JSONObject.NULL)
            .put("frames", frames)
            .toString(2))
        File(directory, "phase2_runtime_manifest.json").writeText(JSONObject()
            .put("transitionId", "complete-test")
            .put("state", "COMPLETE")
            .put("terminalState", "COMPLETE")
            .put("evidenceComplete", true)
            .toString(2))
        File(directory, "DEVICE_VISUAL_EVIDENCE_PENDING.md").writeText("PENDING_USER_DEVICE_QA\n")
        File(directory, "build_identity.json").writeText(JSONObject()
            .put("buildRevision", revision)
            .put("apkSha256", "a".repeat(64))
            .put("attemptId", attemptId)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .put("snapshotFingerprint", snapshotFingerprint)
            .toString())
        File(directory, "attempt_journal.json").writeText(JSONObject()
            .put("attemptId", attemptId)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .put("snapshotFingerprint", snapshotFingerprint)
            .toString())
        listOf("asset_stage_report.json", "orb_v3_asset_validation.json", "core_volume_decode_report.json", "core_volume_upload_report.json")
            .forEach { File(directory, it).writeText("{}\n") }
        File(directory, "shader_compile_report.json").writeText(JSONObject()
            .put("buildRevision", revision)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .toString())
        File(directory, "prewarm_runtime_manifest.json").writeText(JSONObject()
            .put("buildRevision", revision)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .put("snapshotFingerprint", snapshotFingerprint)
            .toString())
        File(directory, "transition_runtime_diagnostics.json").writeText(JSONObject()
            .put("buildRevision", revision)
            .put("attemptId", attemptId)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .put("snapshotFingerprint", snapshotFingerprint)
            .toString())
        File(directory, "animation_timing_report.json").writeText(JSONObject()
            .put("attemptId", attemptId)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .toString())
        File(directory, "transition_capture_progress.json").writeText(JSONObject()
            .put("completedCaptureCount", 82)
            .put("failedCaptureCount", 0)
            .toString())
        File(directory, "transition_source_registry.json").writeText(JSONObject()
            .put("drawBindingCount", 56)
            .toString())
        val masks = JSONArray()
        val evidenceMasks = JSONArray()
        repeat(82) { index ->
            val relativePath = "source_masks/capture_$index.png"
            val png = File(directory, relativePath)
            png.parentFile?.mkdirs()
            png.writeBytes(byteArrayOf(index.toByte(), 1, 2, 3))
            val sha = MessageDigest.getInstance("SHA-256").digest(png.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            masks.put(JSONObject()
                .put("captureId", "capture-$index")
                .put("status", "COMPLETE")
                .put("outputPath", relativePath)
                .put("rawMaskSha256", "a".repeat(64))
                .put("renderSha256", sha))
            evidenceMasks.put(JSONObject()
                .put("captureId", "capture-$index")
                .put("rawMaskSha256", "a".repeat(64))
                .put("pngSha256", sha)
                .put("outputPath", relativePath)
                .put("status", "COMPLETE"))
        }
        File(directory, "transition_mask_capture_manifest.json").writeText(JSONObject()
            .put("captureCount", 82)
            .put("masks", masks)
            .toString())
        File(directory, "transition_mask_evidence_manifest.json").writeText(JSONObject()
            .put("expectedCaptureCount", 82)
            .put("captureCount", 82)
            .put("completedCaptureCount", 82)
            .put("failedCaptureCount", 0)
            .put("status", "COMPLETE")
            .put("captures", evidenceMasks)
            .toString())
        OrbGlyphEvidenceExporter.writeRuntimeSha256Manifest(directory)
        val zip = OrbGlyphEvidenceExporter.createZip(directory)
        assertTrue(zip.isFile && zip.length() > 0L)
        ZipFile(zip).use { archive ->
            val names = archive.entries().asSequence().map { it.name }.toSet()
            assertTrue(logName in names)
            assertTrue("phase2_runtime_manifest.json" in names)
            assertTrue("runtime_sha256_manifest.json" in names)
            assertTrue("transition_mask_evidence_manifest.json" in names)
            assertTrue("DEVICE_VISUAL_EVIDENCE_PENDING.md" in names)
            assertTrue(names.none { it.endsWith(".zip", ignoreCase = true) })
        }
        val evidenceFile = File(directory, "transition_mask_evidence_manifest.json")
        val evidence = JSONObject(evidenceFile.readText())
        val rows = evidence.getJSONArray("captures")
        rows.getJSONObject(0).put("pngSha256", "0".repeat(64))
        evidenceFile.writeText(evidence.toString())
        assertTrue(runCatching { OrbGlyphEvidenceExporter.createZip(directory) }.isFailure)
        zip.delete()
        directory.deleteRecursively()
    }
}
