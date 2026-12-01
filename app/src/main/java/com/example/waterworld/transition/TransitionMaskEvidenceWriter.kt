package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskCapture
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Writes PNG evidence away from the source-mask processing and GL threads. */
internal class TransitionMaskEvidenceWriter(
    private val evidenceDirectory: File,
    private val queueCapacity: Int = QUEUE_CAPACITY,
) {
    data class Summary(val expectedCount: Int, val completeCount: Int, val failedCount: Int) {
        val isComplete: Boolean get() = expectedCount == CAPTURE_COUNT && completeCount == CAPTURE_COUNT && failedCount == 0
    }

    private val lock = Any()
    private val manifestLock = Any()
    private val rows = LinkedHashMap<String, JSONObject>(CAPTURE_COUNT)
    private val closed = AtomicBoolean(false)
    private val executor = ThreadPoolExecutor(
        1,
        1,
        15L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCapacity),
        { task -> Thread(task, "OrbGlyphMaskEvidence").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    init {
        require(queueCapacity in 1..MAX_QUEUE_CAPACITY)
        check(evidenceDirectory.mkdirs() || evidenceDirectory.isDirectory)
    }

    /** Returns QUEUED or an evidence-only failure status; this method never waits for file I/O. */
    fun enqueue(request: TransitionMaskCaptureRequest, result: TransitionMaskCaptureResult): String {
        require(result.status == "CAPTURED" && result.captureId == request.captureId)
        val pixels = checkNotNull(result.maskPixelsTopLeft) { "MASK_MEMORY_BUFFER_MISSING:${request.captureId}" }
        val row = JSONObject()
            .put("captureId", request.captureId)
            .put("rawMaskSha256", result.rawMaskSha256 ?: JSONObject.NULL)
            .put("pngSha256", JSONObject.NULL)
            .put("outputPath", request.outputPath.relativeTo(evidenceDirectory).path.replace(File.separatorChar, '/'))
            .put("width", result.width)
            .put("height", result.height)
            .put("status", "PENDING")
            .put("error", JSONObject.NULL)

        synchronized(lock) {
            check(!closed.get()) { "MASK_EVIDENCE_WRITER_CLOSED" }
            require(!rows.containsKey(request.captureId)) { "DUPLICATE_MASK_EVIDENCE_CAPTURE:${request.captureId}" }
            rows[request.captureId] = row
            // Check before copying the 1.5 MB grayscale mask so a full queue stays bounded.
            if (executor.queue.remainingCapacity() == 0) {
                row.put("status", "FAILED_QUEUE_FULL").put("error", "MASK_EVIDENCE_QUEUE_FULL")
                return "FAILED_QUEUE_FULL"
            }
            val pixelsCopy = pixels.copyOf()
            val ownedResult = result.copy(maskPixelsTopLeft = pixelsCopy, rawReadbackBottomUp = null)
            try {
                executor.execute {
                    try {
                        val written = TransitionMaskCapture().writeMaskEvidencePng(request, ownedResult)
                        synchronized(lock) {
                            row.put("status", "COMPLETE")
                                .put("pngSha256", written.pngSha256 ?: JSONObject.NULL)
                                .put("error", JSONObject.NULL)
                        }
                    } catch (error: Throwable) {
                        request.outputPath.delete()
                        synchronized(lock) {
                            row.put("status", "FAILED_WRITE")
                                .put("error", error.message ?: error.javaClass.simpleName)
                        }
                    } finally {
                        pixelsCopy.fill(0)
                        writeManifest()
                    }
                }
                return "QUEUED"
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                pixelsCopy.fill(0)
                row.put("status", "FAILED_QUEUE_FULL").put("error", "MASK_EVIDENCE_QUEUE_FULL")
                return "FAILED_QUEUE_FULL"
            }
        }
    }

    /** Call only from an evidence/copy worker. It does not participate in business completion. */
    fun finish(timeout: Long = DEFAULT_FINISH_TIMEOUT_SECONDS): Summary {
        require(timeout > 0L)
        closed.set(true)
        executor.shutdown()
        if (!executor.awaitTermination(timeout, TimeUnit.SECONDS)) {
            executor.shutdownNow()
            throw IllegalStateException("MASK_EVIDENCE_WRITER_TIMEOUT")
        }
        writeManifest()
        return synchronized(lock) {
            val complete = rows.values.count { it.optString("status") == "COMPLETE" }
            val failed = rows.values.count { it.optString("status") !in setOf("COMPLETE", "PENDING") }
            Summary(rows.size, complete, failed)
        }
    }

    private fun writeManifest() = synchronized(manifestLock) {
        val snapshot = synchronized(lock) { rows.values.map { JSONObject(it.toString()) } }
        val complete = snapshot.count { it.optString("status") == "COMPLETE" }
        val failed = snapshot.count { it.optString("status") !in setOf("COMPLETE", "PENDING") }
        val pending = snapshot.size - complete - failed
        val state = when {
            pending > 0 -> "WRITING"
            snapshot.size == CAPTURE_COUNT && failed == 0 -> "COMPLETE"
            else -> "PARTIAL"
        }
        val manifest = JSONObject()
            .put("schemaVersion", 1)
            .put("expectedCaptureCount", CAPTURE_COUNT)
            .put("captureCount", snapshot.size)
            .put("completedCaptureCount", complete)
            .put("failedCaptureCount", failed)
            .put("pendingCaptureCount", pending)
            .put("status", state)
            .put("captures", JSONArray().also { array -> snapshot.forEach(array::put) })
        val target = File(evidenceDirectory, MANIFEST_NAME)
        val temp = File(evidenceDirectory, "$MANIFEST_NAME.${System.nanoTime()}.tmp")
        try {
            temp.writeText(manifest.toString(2) + "\n")
            if (target.exists()) check(target.delete()) { "MASK_EVIDENCE_MANIFEST_REPLACE_FAILED" }
            check(temp.renameTo(target)) { "MASK_EVIDENCE_MANIFEST_PUBLISH_FAILED" }
        } finally {
            temp.delete()
        }
    }

    companion object {
        const val CAPTURE_COUNT = 82
        const val QUEUE_CAPACITY = 2
        const val MAX_QUEUE_CAPACITY = 2
        const val MANIFEST_NAME = "transition_mask_evidence_manifest.json"
        private const val DEFAULT_FINISH_TIMEOUT_SECONDS = 180L
    }
}
