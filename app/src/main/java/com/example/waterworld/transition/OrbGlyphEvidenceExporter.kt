package com.example.waterworld.transition

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONObject
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Packages one transition's runtime evidence without including a copy of the ZIP inside itself. */
internal object OrbGlyphEvidenceExporter {
    fun writeRuntimeSha256Manifest(directory: File): File {
        require(directory.isDirectory)
        val entries = org.json.JSONArray()
        directory.walkTopDown()
            .filter { it.isFile && it.name != "runtime_sha256_manifest.json" && !it.name.endsWith(".zip", ignoreCase = true) }
            .sortedBy { it.relativeTo(directory).path }
            .forEach { file ->
                entries.put(JSONObject()
                    .put("path", file.relativeTo(directory).path)
                    .put("bytes", file.length())
                    .put("sha256", sha256(file)))
            }
        val manifest = File(directory, "runtime_sha256_manifest.json")
        manifest.writeText(JSONObject().put("fileCount", entries.length()).put("files", entries).toString(2) + "\n")
        return manifest
    }

    fun createSha256Manifest(directory: File): File {
        val manifest = File(directory, "orb_glyph_evidence_sha256.txt")
        val files = directory.walkTopDown()
            .filter { it.isFile && it != manifest && !it.name.endsWith(".zip", ignoreCase = true) }
            .sortedBy { it.relativeTo(directory).path }
        manifest.bufferedWriter().use { writer ->
            files.forEach { file ->
                writer.append(sha256(file)).append("  ").append(file.relativeTo(directory).path).append('\n')
            }
        }
        return manifest
    }

    fun createZip(directory: File): File {
        require(directory.isDirectory) { "OrbGlyph evidence directory is missing: ${directory.path}" }
        validateRuntimeEvidence(directory)
        createSha256Manifest(directory)
        val zip = File(directory.parentFile ?: directory, "${directory.name}_Evidence.zip")
        ZipOutputStream(FileOutputStream(zip)).use { output ->
            val buffer = ByteArray(16 * 1024)
            directory.walkTopDown()
                .filter { it.isFile && !it.name.endsWith(".zip", ignoreCase = true) }
                .sortedBy { it.relativeTo(directory).path }
                .forEach { file ->
                    output.putNextEntry(ZipEntry(file.relativeTo(directory).path.replace(File.separatorChar, '/')))
                    FileInputStream(file).use { input ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                    output.closeEntry()
                }
        }
        ZipFile(zip).use { archive ->
            require(archive.entries().asSequence().all { !it.name.endsWith(".zip", ignoreCase = true) }) {
                "OrbGlyph Evidence ZIP must not contain a ZIP archive"
            }
            require(archive.size() > 0) { "OrbGlyph Evidence ZIP is empty" }
            require(archive.getEntry("DEVICE_VISUAL_EVIDENCE_PENDING.md") != null) {
                "OrbGlyph Evidence ZIP is missing the device QA pending marker"
            }
        }
        return zip
    }

    /** Creates a best-effort diagnostic snapshot without weakening the strict FULL validator. */
    fun createPartialZip(directory: File): File {
        require(directory.isDirectory) { "OrbGlyph evidence directory is missing: ${directory.path}" }
        val zip = File(directory.parentFile ?: directory, "${directory.name}_Partial_Evidence.zip")
        val temp = File(zip.parentFile, "${zip.name}.${System.nanoTime()}.tmp")
        val included = org.json.JSONArray()
        val unavailable = org.json.JSONArray()
        val files = directory.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".zip", ignoreCase = true) && !it.name.endsWith(".tmp", ignoreCase = true) }
            .sortedBy { it.relativeTo(directory).path }
            .toList()
        try {
            ZipOutputStream(FileOutputStream(temp)).use { output ->
                val buffer = ByteArray(16 * 1024)
                files.forEach { file ->
                    val relativePath = file.relativeTo(directory).path.replace(File.separatorChar, '/')
                    try {
                        val digest = MessageDigest.getInstance("SHA-256")
                        var bytes = 0L
                        output.putNextEntry(ZipEntry(relativePath))
                        file.inputStream().use { input ->
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                bytes += count
                            }
                        }
                        output.closeEntry()
                        included.put(JSONObject()
                            .put("path", relativePath)
                            .put("bytes", bytes)
                            .put("sha256", digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }))
                    } catch (error: Throwable) {
                        runCatching { output.closeEntry() }
                        unavailable.put(JSONObject()
                            .put("path", relativePath)
                            .put("error", error.message ?: error.javaClass.simpleName))
                    }
                }
                val requiredDiagnostics = listOf(
                    "build_identity.json",
                    "attempt_journal.json",
                    "asset_stage_report.json",
                    "orb_v3_asset_validation.json",
                    "core_volume_decode_report.json",
                    "core_volume_upload_report.json",
                    "shader_compile_report.json",
                    "prewarm_runtime_manifest.json",
                    "transition_capture_progress.json",
                    "transition_mask_evidence_manifest.json",
                    "transition_mask_capture_manifest.json",
                    "transition_runtime_diagnostics.json",
                    "animation_timing_report.json",
                )
                val includedPaths = (0 until included.length()).map { included.getJSONObject(it).getString("path") }.toSet()
                requiredDiagnostics.filterNot(includedPaths::contains).forEach { path ->
                    unavailable.put(JSONObject().put("path", path).put("reason", "NOT_PRESENT_AT_EXPORT"))
                }
                val manifest = JSONObject()
                    .put("schemaVersion", 1)
                    .put("evidenceKind", "PARTIAL")
                    .put("snapshotMode", "BEST_EFFORT_FILE_SNAPSHOT")
                    .put("capturedAtEpochMs", System.currentTimeMillis())
                    .put("sourceDirectory", directory.name)
                    .put("includedFileCount", included.length())
                    .put("unavailableFileCount", unavailable.length())
                    .put("files", included)
                    .put("unavailableFiles", unavailable)
                output.putNextEntry(ZipEntry("partial_evidence_manifest.json"))
                output.write((manifest.toString(2) + "\n").toByteArray(Charsets.UTF_8))
                output.closeEntry()
            }
            require(temp.isFile && temp.length() > 0L) { "Partial Evidence ZIP is empty" }
            ZipFile(temp).use { archive ->
                require(archive.getEntry("partial_evidence_manifest.json") != null) {
                    "Partial Evidence ZIP is missing its state manifest"
                }
                require(archive.entries().asSequence().all { !it.name.endsWith(".zip", ignoreCase = true) }) {
                    "Partial Evidence ZIP must not contain another ZIP archive"
                }
            }
            if (zip.exists()) check(zip.delete()) { "Unable to replace previous Partial Evidence ZIP" }
            check(temp.renameTo(zip)) { "Unable to atomically publish Partial Evidence ZIP" }
            return zip
        } finally {
            temp.delete()
        }
    }

    private fun validateRuntimeEvidence(directory: File) {
        val logs = directory.listFiles()?.filter { it.name.startsWith("transition_runtime_log_") && it.extension == "json" }.orEmpty()
        require(logs.isNotEmpty() && logs.all { it.isFile && it.length() > 0L }) { "OrbGlyph runtime log is missing or empty" }
        val phase2File = File(directory, "phase2_runtime_manifest.json")
        if (!phase2File.isFile) return // Keep pre-GL failure bundles backwards compatible.
        val manifest = JSONObject(phase2File.readText())
        val terminal = manifest.optString("terminalState", manifest.optString("state"))
        require(terminal in setOf("COMPLETE", "FAILED", "CANCELLED", "CONTEXT_LOST")) {
            "OrbGlyph evidence is not terminal: $terminal"
        }
        val matchingLog = logs.map { it to JSONObject(it.readText()) }
            .firstOrNull { (_, json) -> json.optString("terminalState") == terminal }
            ?.second ?: error("Runtime log terminal state does not match phase2 manifest")
        if (terminal == "COMPLETE") {
            require(manifest.optBoolean("evidenceComplete")) { "COMPLETE evidence manifest is incomplete" }
            val progressFile = File(directory, "transition_capture_progress.json")
            require(progressFile.isFile) { "COMPLETE evidence has no 82 item capture progress manifest" }
            val captureProgress = JSONObject(progressFile.readText())
            require(captureProgress.optInt("completedCaptureCount") == 82 &&
                captureProgress.optInt("failedCaptureCount") == 0
            ) { "COMPLETE evidence capture progress is not 82/82" }
            val bindingFile = File(directory, "transition_source_registry.json")
            require(bindingFile.isFile && JSONObject(bindingFile.readText()).optInt("drawBindingCount") == 56) {
                "COMPLETE evidence is missing the 56 binding source registry"
            }
            val captureManifestFile = File(directory, "transition_mask_capture_manifest.json")
            require(captureManifestFile.isFile) { "COMPLETE evidence is missing the mask capture manifest" }
            val captureManifest = JSONObject(captureManifestFile.readText())
            val captures = captureManifest.optJSONArray("masks")
            require(captureManifest.optInt("captureCount") == 82 && captures?.length() == 82) {
                "COMPLETE evidence does not contain all 82 capture records"
            }
            val evidenceManifestFile = File(directory, "transition_mask_evidence_manifest.json")
            require(evidenceManifestFile.isFile) { "COMPLETE evidence is missing the asynchronous PNG evidence manifest" }
            val evidenceManifest = JSONObject(evidenceManifestFile.readText())
            val evidenceRows = evidenceManifest.optJSONArray("captures")
            require(evidenceManifest.optString("status") == "COMPLETE" &&
                evidenceManifest.optInt("expectedCaptureCount") == 82 &&
                evidenceManifest.optInt("captureCount") == 82 &&
                evidenceManifest.optInt("completedCaptureCount") == 82 &&
                evidenceManifest.optInt("failedCaptureCount") == 0 &&
                evidenceRows?.length() == 82
            ) { "COMPLETE evidence asynchronous PNG status is not 82/82" }
            val evidenceByCaptureId = (0 until checkNotNull(evidenceRows).length()).associate { index ->
                val row = evidenceRows.getJSONObject(index)
                row.getString("captureId") to row
            }
            require(evidenceByCaptureId.size == 82) { "Asynchronous PNG evidence has duplicate capture IDs" }
            for (index in 0 until checkNotNull(captures).length()) {
                val row = captures.getJSONObject(index)
                require(row.optString("status") == "COMPLETE") { "Capture ${row.optString("captureId")} is not COMPLETE" }
                val outputPath = row.optString("outputPath")
                val png = File(directory, outputPath)
                require(outputPath.startsWith("source_masks/") && png.isFile && png.length() > 0L) {
                    "Capture PNG is missing: $outputPath"
                }
                val captureId = row.optString("captureId")
                val evidenceRow = evidenceByCaptureId[captureId]
                    ?: error("Capture PNG evidence row is missing: $captureId")
                require(evidenceRow.optString("status") == "COMPLETE" &&
                    evidenceRow.optString("outputPath") == outputPath
                ) { "Capture PNG evidence is not complete: $captureId" }
                val rawMaskSha = evidenceRow.optString("rawMaskSha256")
                require(rawMaskSha.matches(Regex("[0-9a-f]{64}")) && row.optString("rawMaskSha256") == rawMaskSha) {
                    "Capture raw mask checksum is missing or mismatched: $captureId"
                }
                val expectedPngSha = evidenceRow.optString("pngSha256")
                require(expectedPngSha.matches(Regex("[0-9a-f]{64}")) && sha256(png) == expectedPngSha) {
                    "Capture PNG checksum mismatch: $outputPath"
                }
            }
            val frames = matchingLog.optJSONArray("frames")
            require(frames != null && frames.length() > 0) { "COMPLETE runtime log has no frame records" }
            val hasKf06 = (0 until frames.length()).any { index ->
                frames.optJSONObject(index)?.optString("keyframe") == "KF06"
            }
            require(hasKf06 && matchingLog.optDouble("lastFrameElapsedMs", 0.0) >= 3200.0) {
                "COMPLETE runtime log is missing the final KF06 frame"
            }
            val requiredFiles = listOf(
                "build_identity.json", "attempt_journal.json", "asset_stage_report.json",
                "orb_v3_asset_validation.json", "core_volume_decode_report.json", "core_volume_upload_report.json",
                "shader_compile_report.json", "prewarm_runtime_manifest.json", "transition_capture_progress.json",
                "transition_mask_evidence_manifest.json", "transition_runtime_diagnostics.json", "animation_timing_report.json",
            )
            val missing = requiredFiles.filterNot { File(directory, it).isFile }
            require(missing.isEmpty()) { "COMPLETE Evidence ZIP is missing diagnostics: ${missing.joinToString(",")}" }
            validateCompleteEvidenceIdentity(directory, matchingLog, manifest)
        } else {
            require(matchingLog.optString("errorCode").isNotBlank() || matchingLog.optString("errorMessage").isNotBlank()) {
                "$terminal runtime log is missing the terminal error"
            }
        }
        val shaFile = File(directory, "runtime_sha256_manifest.json")
        require(shaFile.isFile) { "Runtime SHA256 manifest is missing" }
        val shaEntries = JSONObject(shaFile.readText()).getJSONArray("files")
        for (index in 0 until shaEntries.length()) {
            val row = shaEntries.getJSONObject(index)
            val file = File(directory, row.getString("path"))
            require(file.isFile && file.length() == row.getLong("bytes")) { "SHA256 manifest file missing or size changed: ${file.path}" }
            require(sha256(file) == row.getString("sha256")) { "SHA256 manifest mismatch: ${file.path}" }
        }
    }

    private fun validateCompleteEvidenceIdentity(directory: File, runtimeLog: JSONObject, phase2: JSONObject) {
        val build = JSONObject(File(directory, "build_identity.json").readText())
        val journal = JSONObject(File(directory, "attempt_journal.json").readText())
        val shader = JSONObject(File(directory, "shader_compile_report.json").readText())
        val prewarm = JSONObject(File(directory, "prewarm_runtime_manifest.json").readText())
        val diagnostics = JSONObject(File(directory, "transition_runtime_diagnostics.json").readText())
        val timing = JSONObject(File(directory, "animation_timing_report.json").readText())
        val snapshot = runtimeLog.optJSONObject("snapshot") ?: JSONObject()

        val attemptId = runtimeLog.optString("transitionId")
        require(attemptId.isNotBlank()) { "COMPLETE Evidence has no Attempt ID" }
        listOf(
            "build_identity.json" to build.optString("attemptId"),
            "attempt_journal.json" to journal.optString("attemptId"),
            "phase2_runtime_manifest.json" to phase2.optString("transitionId"),
            "transition_runtime_diagnostics.json" to diagnostics.optString("attemptId"),
            "animation_timing_report.json" to timing.optString("attemptId"),
        ).forEach { (name, value) -> require(value == attemptId) { "Evidence Attempt ID mismatch in $name" } }

        val prewarmId = prewarm.optString("prewarmId")
        require(prewarmId.isNotBlank()) { "COMPLETE Evidence has no Prewarm ID" }
        listOf(
            "build_identity.json" to build.optString("prewarmId"),
            "attempt_journal.json" to journal.optString("prewarmId"),
            "shader_compile_report.json" to shader.optString("prewarmId"),
            "transition_runtime_diagnostics.json" to diagnostics.optString("prewarmId"),
            "animation_timing_report.json" to timing.optString("prewarmId"),
        ).forEach { (name, value) -> require(value == prewarmId) { "Evidence Prewarm ID mismatch in $name" } }

        val sceneGeneration = prewarm.optLong("sceneGeneration", -1L)
        val contextGeneration = prewarm.optLong("glContextGeneration", -1L)
        require(sceneGeneration > 0L && contextGeneration > 0L) { "COMPLETE Evidence has no Scene/GL Context generation" }
        listOf(
            "build_identity.json" to build,
            "attempt_journal.json" to journal,
            "shader_compile_report.json" to shader,
            "transition_runtime_diagnostics.json" to diagnostics,
            "animation_timing_report.json" to timing,
            "runtime log snapshot" to snapshot,
        ).forEach { (name, json) ->
            require(json.optLong("sceneGeneration", -1L) == sceneGeneration) { "Evidence Scene Generation mismatch in $name" }
            require(json.optLong("glContextGeneration", -1L) == contextGeneration) { "Evidence GL Context Generation mismatch in $name" }
        }

        val revision = build.optString("buildRevision")
        require(revision.isNotBlank() && revision != "LOCAL") { "COMPLETE Evidence build revision is missing" }
        listOf("shader_compile_report.json" to shader, "prewarm_runtime_manifest.json" to prewarm,
            "transition_runtime_diagnostics.json" to diagnostics).forEach { (name, json) ->
            require(json.optString("buildRevision") == revision) { "Evidence build revision mismatch in $name" }
        }
        require(build.optString("apkSha256").matches(Regex("[0-9a-f]{64}"))) {
            "COMPLETE Evidence has no APK SHA-256"
        }
        val fingerprint = prewarm.optString("snapshotFingerprint")
        require(fingerprint.isNotBlank() && listOf(
            "build_identity.json" to build.optString("snapshotFingerprint"),
            "attempt_journal.json" to journal.optString("snapshotFingerprint"),
            "transition_runtime_diagnostics.json" to diagnostics.optString("snapshotFingerprint"),
            "runtime log" to runtimeLog.optString("snapshotFingerprint"),
            "runtime log snapshot" to snapshot.optString("snapshotFingerprint"),
        ).all { (_, value) -> value == fingerprint }) { "Evidence Snapshot fingerprint mismatch" }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
