package com.example.waterworld.transition

import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.FileOutputStream
import org.json.JSONObject

/** Small stage-boundary journal. It never records per-frame data or retains GL resources. */
internal data class TransitionAttemptJournalEntry(
    val attemptId: String,
    val attemptStartedNs: Long,
    val selectedSpecies: String,
    val seed: Long,
    val stageId: String,
    val businessState: String,
    val evidenceState: String,
    val lastProgressNs: Long,
    val currentCaptureId: String? = null,
    val currentObjectId: String? = null,
    val completedCaptureCount: Int = 0,
    val totalCaptureCount: Int = 82,
    val prewarmId: String? = null,
    val snapshotFingerprint: String? = null,
    val sceneGeneration: Long? = null,
    val glContextGeneration: Long? = null,
    val errorCode: String? = null,
    val errorDetail: String? = null,
    val lastSuccessfulStage: String? = null,
    val nativeHeapBytes: Long? = null,
    val javaHeapUsedBytes: Long? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", 1)
        .put("attemptId", attemptId)
        .put("attemptStartedNs", attemptStartedNs)
        .put("selectedSpecies", selectedSpecies)
        .put("seed", seed)
        .put("stageId", stageId)
        .put("businessState", businessState)
        .put("evidenceState", evidenceState)
        .put("lastProgressNs", lastProgressNs)
        .put("currentCaptureId", currentCaptureId ?: JSONObject.NULL)
        .put("currentObjectId", currentObjectId ?: JSONObject.NULL)
        .put("completedCaptureCount", completedCaptureCount)
        .put("totalCaptureCount", totalCaptureCount)
        .put("prewarmId", prewarmId ?: JSONObject.NULL)
        .put("snapshotFingerprint", snapshotFingerprint ?: JSONObject.NULL)
        .put("sceneGeneration", sceneGeneration ?: JSONObject.NULL)
        .put("glContextGeneration", glContextGeneration ?: JSONObject.NULL)
        .put("errorCode", errorCode ?: JSONObject.NULL)
        .put("errorDetail", errorDetail ?: JSONObject.NULL)
        .put("lastSuccessfulStage", lastSuccessfulStage ?: JSONObject.NULL)
        .put("nativeHeapBytes", nativeHeapBytes ?: JSONObject.NULL)
        .put("javaHeapUsedBytes", javaHeapUsedBytes ?: JSONObject.NULL)
}

internal class TransitionAttemptJournal(
    private val file: File,
    private val atomicRename: (File, File) -> Unit = ::renameOnDevice,
) {
    @Synchronized
    fun write(entry: TransitionAttemptJournalEntry) {
        val parent = checkNotNull(file.parentFile)
        check(parent.mkdirs() || parent.isDirectory) { "ATTEMPT_JOURNAL_DIRECTORY_FAILED:${parent.path}" }
        val temporary = File(parent, "${file.name}.tmp")
        val bytes = (entry.toJson().toString(2) + "\n").toByteArray(Charsets.UTF_8)
        FileOutputStream(temporary).use { stream ->
            stream.write(bytes)
            stream.flush()
            stream.fd.sync()
        }
        atomicRename(temporary, file)
    }

    fun read(): JSONObject? = if (file.isFile) JSONObject(file.readText()) else null

    companion object {
        private fun renameOnDevice(source: File, target: File) {
            try {
                // Both paths share a directory/filesystem; POSIX rename atomically replaces the journal
                // and is available on this app's API 24 minimum without java.nio.file desugaring.
                Os.rename(source.absolutePath, target.absolutePath)
            } catch (error: ErrnoException) {
                throw IllegalStateException("ATTEMPT_JOURNAL_ATOMIC_RENAME_FAILED:${error.message}", error)
            }
        }
    }
}
