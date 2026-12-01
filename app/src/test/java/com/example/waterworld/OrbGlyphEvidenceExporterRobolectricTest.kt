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
import java.util.UUID
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OrbGlyphEvidenceExporterRobolectricTest {

    @Test
    fun completeRuntimeEvidenceRequiresFinalFrameHashAndValidZip() {
        val directory = File(System.getProperty("java.io.tmpdir"), "orb-glyph-evidence-${UUID.randomUUID()}")
        assertTrue(directory.mkdirs())
        val logName = "transition_runtime_log_complete-test.json"
        val frames = JSONArray()
            .put(JSONObject().put("elapsedMs", 0.0).put("keyframe", "KF01"))
            .put(JSONObject().put("elapsedMs", 3200.0).put("keyframe", "KF06"))
        File(directory, logName).writeText(JSONObject()
            .put("transitionId", "complete-test")
            .put("terminalState", "COMPLETE")
            .put("lastFrameElapsedMs", 3200.0)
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
        OrbGlyphEvidenceExporter.writeRuntimeSha256Manifest(directory)
        val zip = OrbGlyphEvidenceExporter.createZip(directory)
        assertTrue(zip.isFile && zip.length() > 0L)
        ZipFile(zip).use { archive ->
            val names = archive.entries().asSequence().map { it.name }.toSet()
            assertTrue(logName in names)
            assertTrue("phase2_runtime_manifest.json" in names)
            assertTrue("runtime_sha256_manifest.json" in names)
            assertTrue("DEVICE_VISUAL_EVIDENCE_PENDING.md" in names)
            assertTrue(names.none { it.endsWith(".zip", ignoreCase = true) })
        }
        zip.delete()
        directory.deleteRecursively()
    }
}
