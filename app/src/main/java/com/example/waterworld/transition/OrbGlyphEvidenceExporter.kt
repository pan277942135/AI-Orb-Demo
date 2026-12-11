package com.example.waterworld.transition

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONObject
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray

internal data class OrbGlyphEvidenceExportMetadata(
    val exportRequestId: String,
    val attemptId: String,
    val terminalState: String,
    val evidenceState: String,
    val lastSuccessStage: String,
    val lastRecordedStage: String,
    val errorCode: String,
    val errorDetail: String,
    val retryable: Boolean,
    val capturedAtEpochMs: Long = System.currentTimeMillis(),
    val capturedAtMonotonicNs: Long? = null,
)

/** Packages one transition's runtime evidence without including a copy of the ZIP inside itself. */
internal object OrbGlyphEvidenceExporter {
    private data class ExportIndexEvidence(
        val keyEvents: JSONObject,
        val exceptions: JSONObject,
        val frameIndex: JSONObject,
    )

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

    @Synchronized
    fun createZip(
        directory: File,
        outputFile: File? = null,
        metadata: OrbGlyphEvidenceExportMetadata? = null,
    ): File {
        require(directory.isDirectory) { "OrbGlyph evidence directory is missing: ${directory.path}" }
        validateRuntimeEvidence(directory)
        createSha256Manifest(directory)
        val zip = outputFile ?: File(directory.parentFile ?: directory, "${directory.name}_Evidence.zip")
        val temp = File(zip.parentFile ?: directory, "${zip.name}.${System.nanoTime()}.tmp")
        val tempParent = temp.parentFile ?: directory
        check(tempParent.mkdirs() || tempParent.isDirectory) { "Unable to create export directory: ${temp.parent}" }
        try {
            ZipOutputStream(FileOutputStream(temp)).use { output ->
                val entries = org.json.JSONArray()
                val unavailable = org.json.JSONArray()
                val buffer = ByteArray(16 * 1024)
                directory.walkTopDown()
                    .filter { it.isFile && !it.name.endsWith(".zip", ignoreCase = true) && !it.name.endsWith(".tmp", ignoreCase = true) }
                    .sortedBy { it.relativeTo(directory).path }
                    .forEach { file ->
                        val relativePath = file.relativeTo(directory).path.replace(File.separatorChar, '/')
                        val digest = MessageDigest.getInstance("SHA-256")
                        var bytes = 0L
                        output.putNextEntry(ZipEntry(relativePath))
                        FileInputStream(file).use { input ->
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                bytes += count
                            }
                        }
                        output.closeEntry()
                        entries.put(JSONObject()
                            .put("path", relativePath)
                            .put("bytes", bytes)
                            .put("sha256", digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }))
                    }
                val indexes = buildExportIndexes(directory, metadata)
                addGeneratedJsonEntry(output, "orb_glyph_key_events.json", indexes.keyEvents, entries)
                addGeneratedJsonEntry(output, "orb_glyph_exceptions.json", indexes.exceptions, entries)
                addGeneratedJsonEntry(output, "orb_glyph_frame_index.json", indexes.frameIndex, entries)
                val summary = exportSummary(directory, metadata, "COMPLETE", entries, unavailable, requiredDiagnostics(), indexes)
                output.putNextEntry(ZipEntry("orb_glyph_export_summary.json"))
                output.write(withManifestHash(summary).toByteArray(Charsets.UTF_8))
                output.closeEntry()
            }
            validateArchive(temp, expectedAttemptId = metadata?.attemptId, requiredEntry = "orb_glyph_export_summary.json")
            require(ZipFile(temp).use { it.getEntry("DEVICE_VISUAL_EVIDENCE_PENDING.md") != null }) {
                "OrbGlyph Evidence ZIP is missing the device QA pending marker"
            }
            replaceAtomically(temp, zip)
        } finally {
            temp.delete()
        }
        return zip
    }

    /** Creates a best-effort diagnostic snapshot without weakening the strict FULL validator. */
    @Synchronized
    fun createPartialZip(
        directory: File,
        outputFile: File? = null,
        metadata: OrbGlyphEvidenceExportMetadata? = null,
        packageErrorCode: String = "",
        packageErrorDetail: String = "",
    ): File {
        require(directory.isDirectory) { "OrbGlyph evidence directory is missing: ${directory.path}" }
        val zip = outputFile ?: File(directory.parentFile ?: directory, "${directory.name}_Partial_Evidence.zip")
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
                val requiredDiagnostics = requiredDiagnostics()
                val summaryMetadata = metadata?.copy(
                    errorCode = packageErrorCode.ifBlank { metadata.errorCode },
                    errorDetail = packageErrorDetail.ifBlank { metadata.errorDetail },
                    retryable = true,
                )
                val indexes = buildExportIndexes(directory, summaryMetadata)
                addGeneratedJsonEntry(output, "orb_glyph_key_events.json", indexes.keyEvents, included)
                addGeneratedJsonEntry(output, "orb_glyph_exceptions.json", indexes.exceptions, included)
                addGeneratedJsonEntry(output, "orb_glyph_frame_index.json", indexes.frameIndex, included)
                val includedPaths = (0 until included.length()).map { included.getJSONObject(it).getString("path") }.toSet()
                requiredDiagnostics.filterNot(includedPaths::contains).forEach { path ->
                    unavailable.put(JSONObject().put("path", path).put("reason", "NOT_PRESENT_AT_EXPORT"))
                }
                val manifest = exportSummary(directory, summaryMetadata, "PARTIAL", included, unavailable, requiredDiagnostics, indexes)
                    .put("snapshotMode", "BEST_EFFORT_FILE_SNAPSHOT")
                    .put("sourceDirectory", directory.name)
                    .put("includedFileCount", included.length())
                    .put("unavailableFileCount", unavailable.length())
                    .put("missingRequiredItems", org.json.JSONArray(requiredDiagnostics.filterNot(includedPaths::contains)))
                if (metadata == null) {
                    manifest.put("exportRequestId", JSONObject.NULL)
                        .put("attemptId", readAttemptId(directory) ?: JSONObject.NULL)
                        .put("terminalState", readTerminalState(directory) ?: "UNKNOWN")
                        .put("evidenceState", "PARTIAL")
                        .put("lastSuccessStage", readLastStage(directory) ?: "UNKNOWN")
                        .put("lastRecordedStage", readRecordedStage(directory) ?: "UNKNOWN")
                        .put("errorCode", packageErrorCode)
                        .put("errorDetail", packageErrorDetail)
                        .put("retryable", true)
                }
                val manifestText = withManifestHash(manifest)
                output.putNextEntry(ZipEntry("partial_evidence_manifest.json"))
                output.write(manifestText.toByteArray(Charsets.UTF_8))
                output.closeEntry()
                output.putNextEntry(ZipEntry("orb_glyph_export_summary.json"))
                output.write(manifestText.toByteArray(Charsets.UTF_8))
                output.closeEntry()
            }
            require(temp.isFile && temp.length() > 0L) { "Partial Evidence ZIP is empty" }
            validateArchive(temp, expectedAttemptId = metadata?.attemptId, requiredEntry = "partial_evidence_manifest.json")
            replaceAtomically(temp, zip)
            return zip
        } finally {
            temp.delete()
        }
    }

    /** Packages a click-time Attempt snapshot and retains a readable PARTIAL archive if FULL validation fails. */
    fun createExportZip(
        directory: File,
        outputFile: File,
        preferComplete: Boolean,
        metadata: OrbGlyphEvidenceExportMetadata,
    ): File {
        if (preferComplete) {
            val complete = runCatching { createZip(directory, outputFile, metadata) }
            if (complete.isSuccess) return checkNotNull(complete.getOrNull())
            val failure = complete.exceptionOrNull()
            return createPartialZip(
                directory = directory,
                outputFile = outputFile,
                metadata = metadata.copy(
                    evidenceState = "PARTIAL",
                    errorCode = metadata.errorCode.ifBlank { "STRICT_COMPLETE_VALIDATION_FAILED" },
                    errorDetail = listOf(metadata.errorDetail, failure?.message ?: failure?.javaClass?.simpleName)
                        .filterNotNull().filter(String::isNotBlank).joinToString("; "),
                    retryable = true,
                ),
                packageErrorCode = "STRICT_COMPLETE_VALIDATION_FAILED",
                packageErrorDetail = failure?.message ?: failure?.javaClass?.simpleName.orEmpty(),
            )
        }
        return createPartialZip(directory, outputFile, metadata)
    }

    fun validateArchive(file: File, expectedAttemptId: String? = null, requiredEntry: String? = null) {
        require(file.isFile && file.length() > 0L) { "Evidence ZIP is missing or empty" }
        ZipFile(file).use { archive ->
            val entries = archive.entries().asSequence().toList()
            require(entries.isNotEmpty()) { "Evidence ZIP is empty" }
            require(entries.all { !it.name.endsWith(".zip", ignoreCase = true) }) {
                "OrbGlyph Evidence ZIP must not contain a ZIP archive"
            }
            require(requiredEntry == null || archive.getEntry(requiredEntry) != null) {
                "Evidence ZIP is missing required entry: $requiredEntry"
            }
            val archivedFileDigests = mutableMapOf<String, Pair<Long, String>>()
            entries.filterNot { it.isDirectory }.forEach { entry ->
                val digest = MessageDigest.getInstance("SHA-256")
                var bytes = 0L
                archive.getInputStream(entry).use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                        bytes += count
                    }
                }
                archivedFileDigests[entry.name] = bytes to digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            }
            val manifestEntryName = when {
                archive.getEntry("partial_evidence_manifest.json") != null -> "partial_evidence_manifest.json"
                archive.getEntry("orb_glyph_export_summary.json") != null -> "orb_glyph_export_summary.json"
                else -> null
            }
            if (manifestEntryName != null) {
                val manifest = JSONObject(archive.getInputStream(archive.getEntry(manifestEntryName)).bufferedReader().use { it.readText() })
                val expectedManifestHash = manifest.optString("manifestPayloadSha256")
                require(expectedManifestHash.matches(Regex("[0-9a-f]{64}"))) { "Evidence manifest SHA-256 is missing" }
                manifest.remove("manifestPayloadSha256")
                val actualManifestHash = calculateManifestPayloadSha256(manifest)
                require(actualManifestHash == expectedManifestHash) { "Evidence manifest SHA-256 mismatch" }
                val manifestAttemptId = manifest.optString("attemptId")
                require(expectedAttemptId.isNullOrBlank() || manifestAttemptId == expectedAttemptId) {
                    "Attempt ID mismatch: expected=$expectedAttemptId manifest=$manifestAttemptId"
                }
                val fileRows = manifest.optJSONArray("files") ?: JSONArray()
                for (index in 0 until fileRows.length()) {
                    val row = fileRows.getJSONObject(index)
                    val path = row.getString("path")
                    val actual = archivedFileDigests[path] ?: error("Evidence manifest entry is missing: $path")
                    require(actual.first == row.getLong("bytes") && actual.second == row.getString("sha256")) {
                        "Evidence manifest file hash mismatch: $path"
                    }
                }
            }
            if (!expectedAttemptId.isNullOrBlank()) {
                val journalEntry = archive.getEntry("attempt_journal.json")
                if (journalEntry != null) {
                    val journal = JSONObject(archive.getInputStream(journalEntry).bufferedReader().use { it.readText() })
                    val journalId = journal.optString("attemptId")
                    require(journalId.isBlank() || journalId == expectedAttemptId) {
                        "Attempt ID mismatch: expected=$expectedAttemptId journal=$journalId"
                    }
                }
                val runtimeEntries = entries.filter { it.name.startsWith("transition_runtime_log_") && it.name.endsWith(".json") }
                runtimeEntries.forEach { entry ->
                    val runtime = JSONObject(archive.getInputStream(entry).bufferedReader().use { it.readText() })
                    val transitionId = runtime.optString("transitionId")
                    require(transitionId.isBlank() || transitionId == expectedAttemptId) {
                        "Attempt ID mismatch: expected=$expectedAttemptId runtime=$transitionId"
                    }
                }
            }
        }
    }

    private fun exportSummary(
        directory: File,
        metadata: OrbGlyphEvidenceExportMetadata?,
        evidenceKind: String,
        files: org.json.JSONArray,
        unavailable: org.json.JSONArray,
        required: List<String>,
        indexes: ExportIndexEvidence,
    ): JSONObject {
        val missing = required.filterNot { path ->
            (0 until files.length()).any { files.getJSONObject(it).optString("path") == path }
        }
        val attemptId = metadata?.attemptId ?: readAttemptId(directory).orEmpty()
        return JSONObject()
            .put("schemaVersion", 2)
            .put("evidenceKind", evidenceKind)
            .put("exportRequestId", metadata?.exportRequestId ?: JSONObject.NULL)
            .put("attemptId", attemptId.ifBlank { JSONObject.NULL })
            .put("terminalState", metadata?.terminalState ?: readTerminalState(directory) ?: "UNKNOWN")
            .put("evidenceState", metadata?.evidenceState ?: evidenceKind)
            .put("lastSuccessStage", metadata?.lastSuccessStage ?: readLastStage(directory) ?: "UNKNOWN")
            .put("lastRecordedStage", metadata?.lastRecordedStage ?: readRecordedStage(directory) ?: "UNKNOWN")
            .put("errorCode", metadata?.errorCode.orEmpty())
            .put("errorDetail", metadata?.errorDetail.orEmpty())
            .put("retryable", metadata?.retryable ?: true)
            .put("capturedAtEpochMs", metadata?.capturedAtEpochMs ?: System.currentTimeMillis())
            .put("capturedAtMonotonicNs", metadata?.capturedAtMonotonicNs ?: JSONObject.NULL)
            .put("sourceDirectory", directory.name)
            .put("files", files)
            .put("unavailableFiles", unavailable)
            .put("missingRequiredItems", org.json.JSONArray(missing))
            .put("keyEvents", indexes.keyEvents)
            .put("exceptions", indexes.exceptions)
            .put("frameIndex", indexes.frameIndex)
            .put("manifestHashAlgorithm", "SHA-256")
    }

    private fun withManifestHash(manifest: JSONObject): String {
        manifest.remove("manifestPayloadSha256")
        // Hash the JSON round-trip form so Android org.json's number/string normalization is identical
        // when validateArchive parses the emitted manifest again.
        val normalized = JSONObject(manifest.toString())
        val hash = calculateManifestPayloadSha256(normalized)
        return normalized.put("manifestPayloadSha256", hash).toString(2) + "\n"
    }

    internal fun calculateManifestPayloadSha256(manifest: JSONObject): String = MessageDigest.getInstance("SHA-256")
        .digest(canonicalJson(manifest).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun canonicalJson(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(prefix = "{", postfix = "}") { key ->
            "${JSONObject.quote(key)}:${canonicalJson(value.opt(key))}"
        }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { index -> canonicalJson(value.opt(index)) }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    private fun addGeneratedJsonEntry(
        output: ZipOutputStream,
        path: String,
        json: JSONObject,
        included: JSONArray,
    ) {
        val bytes = (json.toString(2) + "\n").toByteArray(Charsets.UTF_8)
        output.putNextEntry(ZipEntry(path))
        output.write(bytes)
        output.closeEntry()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        included.put(JSONObject().put("path", path).put("bytes", bytes.size).put("sha256", sha))
    }

    private fun buildExportIndexes(
        directory: File,
        metadata: OrbGlyphEvidenceExportMetadata?,
    ): ExportIndexEvidence {
        val eventRows = mutableListOf<JSONObject>()
        val malformedEventLines = JSONArray()
        val eventFile = File(directory, "orb_click_runtime_events.jsonl")
        if (eventFile.isFile) {
            eventFile.useLines(Charsets.UTF_8) { lines ->
                lines.forEachIndexed { index, line ->
                    if (line.isBlank()) return@forEachIndexed
                    runCatching { JSONObject(line) }
                        .onSuccess { eventRows += it.put("source", "orb_click_runtime_events.jsonl") }
                        .onFailure { malformedEventLines.put(JSONObject().put("line", index + 1).put("error", it.message ?: it.javaClass.simpleName)) }
                }
            }
        }
        val diagnosticsFile = File(directory, "transition_runtime_diagnostics.json")
        val diagnostics = runCatching { if (diagnosticsFile.isFile) JSONObject(diagnosticsFile.readText()) else null }.getOrNull()
        diagnostics?.optJSONArray("events")?.let { rows ->
            for (index in 0 until rows.length()) {
                rows.optJSONObject(index)?.let { row -> eventRows += JSONObject(row.toString()).put("source", "transition_runtime_diagnostics.json") }
            }
        }
        val events = JSONArray()
        eventRows.sortedBy { it.optLong("timestampMonotonicNs", it.optLong("timestampNs", Long.MAX_VALUE)) }
            .forEach(events::put)
        val keyEvents = JSONObject()
            .put("schemaVersion", 1)
            .put("attemptId", metadata?.attemptId ?: readAttemptId(directory) ?: JSONObject.NULL)
            .put("status", if (events.length() > 0) "AVAILABLE" else "NO_EVENTS_CAPTURED")
            .put("sourceFilePresent", eventFile.isFile)
            .put("eventCount", events.length())
            .put("malformedLineCount", malformedEventLines.length())
            .put("malformedLines", malformedEventLines)
            .put("events", events)

        val frameRows = JSONArray()
        val runtimeFiles = directory.listFiles()
            ?.filter { it.name.startsWith("transition_runtime_log_") && it.extension == "json" }
            .orEmpty()
            .sortedBy { it.name }
        runtimeFiles.forEach { file ->
            val runtime = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return@forEach
            val attempt = runtime.optString("transitionId")
            runtime.optJSONArray("frames")?.let { frames ->
                for (index in 0 until frames.length()) {
                    val row = frames.optJSONObject(index) ?: continue
                    frameRows.put(JSONObject()
                        .put("attemptId", attempt)
                        .put("sourceFile", file.name)
                        .put("sampleIndex", index)
                        .put("sampleElapsedMs", row.optDouble("elapsedMs", Double.NaN).takeIf { it.isFinite() } ?: JSONObject.NULL)
                        .put("keyframe", row.optString("keyframe").ifBlank { JSONObject.NULL })
                        .put("state", row.optString("state").ifBlank { JSONObject.NULL })
                        .put("finalPresentStatus", row.optString("finalPresentStatus").ifBlank { JSONObject.NULL })
                        .put("imageCaptureStatus", "NOT_CAPTURED"))
                }
            }
        }
        val presentedKeyframes = diagnostics?.optJSONArray("events") ?: JSONArray()
        val keyframeIndex = JSONArray()
        val plannedTimes = listOf(0, 320, 960, 1760, 2560, 3200)
        plannedTimes.forEachIndexed { index, plannedMs ->
            val keyframeId = "KF${(index + 1).toString().padStart(2, '0')}"
            val presentation = (0 until presentedKeyframes.length()).mapNotNull(presentedKeyframes::optJSONObject)
                .firstOrNull { it.optString("event") == keyframeId }
            keyframeIndex.put(JSONObject()
                .put("id", keyframeId)
                .put("plannedElapsedMs", plannedMs)
                .put("actualSampleElapsedMs", presentation?.opt("actualSampleElapsedMs") ?: JSONObject.NULL)
                .put("presentedAtMonotonicNs", presentation?.opt("timestampMonotonicNs") ?: JSONObject.NULL)
                .put("presentStatus", presentation?.optString("presentStatus") ?: "NOT_CAPTURED")
                .put("presentedFrameId", presentation?.opt("presentedFrameId") ?: JSONObject.NULL)
                .put("imageCaptureStatus", "NOT_CAPTURED"))
        }
        val frameIndex = JSONObject()
            .put("schemaVersion", 1)
            .put("attemptId", metadata?.attemptId ?: readAttemptId(directory) ?: JSONObject.NULL)
            .put("status", if (runtimeFiles.isNotEmpty()) "TELEMETRY_AVAILABLE" else "NOT_CAPTURED")
            .put("imageEvidence", "NOT_CAPTURED")
            .put("sampleCount", frameRows.length())
            .put("keyframes", keyframeIndex)
            .put("recordedSamples", frameRows)

        val exceptions = JSONArray()
        if (!metadata?.errorCode.isNullOrBlank() || !metadata?.errorDetail.isNullOrBlank()) {
            exceptions.put(JSONObject()
                .put("attemptId", metadata?.attemptId ?: JSONObject.NULL)
                .put("stage", metadata?.lastRecordedStage ?: "UNKNOWN")
                .put("errorCode", metadata?.errorCode ?: "")
                .put("message", metadata?.errorDetail ?: "")
                .put("stackTrace", JSONObject.NULL)
                .put("stackTraceStatus", "NOT_CAPTURED"))
        }
        runtimeFiles.forEach { file ->
            val runtime = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return@forEach
            val code = runtime.optString("errorCode")
            val message = runtime.optString("errorMessage")
            if (code.isNotBlank() || message.isNotBlank()) {
                exceptions.put(JSONObject()
                    .put("attemptId", runtime.optString("transitionId").takeIf(String::isNotBlank) ?: JSONObject.NULL)
                    .put("sourceFile", file.name)
                    .put("errorCode", code)
                    .put("message", message)
                    .put("exceptionClass", runtime.optString("exceptionClass").ifBlank { JSONObject.NULL })
                    .put("stackTrace", runtime.opt("stackTrace") ?: JSONObject.NULL)
                    .put("stackTraceStatus", if (runtime.has("stackTrace")) "CAPTURED" else "NOT_CAPTURED"))
            }
        }
        return ExportIndexEvidence(
            keyEvents = keyEvents,
            exceptions = JSONObject()
                .put("schemaVersion", 1)
                .put("attemptId", metadata?.attemptId ?: readAttemptId(directory) ?: JSONObject.NULL)
                .put("status", if (exceptions.length() > 0) "AVAILABLE" else "NO_ERRORS_RECORDED")
                .put("exceptionCount", exceptions.length())
                .put("exceptions", exceptions),
            frameIndex = frameIndex,
        )
    }

    private fun requiredDiagnostics(): List<String> = listOf(
                    "orb_click_runtime_events.jsonl",
                    "orb_glyph_key_events.json",
                    "orb_glyph_exceptions.json",
                    "orb_glyph_frame_index.json",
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

    private fun replaceAtomically(temp: File, target: File) {
        check(temp.isFile && temp.length() > 0L) { "Evidence ZIP temporary output is missing or empty" }
        if (target.exists()) check(target.delete()) { "Unable to replace previous Evidence ZIP" }
        check(temp.renameTo(target)) { "Unable to atomically publish Evidence ZIP" }
    }

    private fun readAttemptId(directory: File): String? = runCatching {
        JSONObject(File(directory, "attempt_journal.json").readText()).optString("attemptId")
            .takeIf(String::isNotBlank)
    }.getOrNull()

    private fun readTerminalState(directory: File): String? = runCatching {
        val journal = JSONObject(File(directory, "attempt_journal.json").readText())
        journal.optString("businessState").takeIf(String::isNotBlank)
    }.getOrNull()

    private fun readLastStage(directory: File): String? = runCatching {
        val journal = JSONObject(File(directory, "attempt_journal.json").readText())
        journal.optString("lastSuccessfulStage").takeIf(String::isNotBlank)
    }.getOrNull()

    private fun readRecordedStage(directory: File): String? = runCatching {
        JSONObject(File(directory, "attempt_journal.json").readText())
            .optString("stageId").takeIf(String::isNotBlank)
    }.getOrNull()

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
                "orb_click_runtime_events.jsonl",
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
