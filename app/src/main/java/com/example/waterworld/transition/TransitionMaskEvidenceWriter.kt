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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Writes PNG evidence away from the source-mask processing and GL threads. */
internal class TransitionMaskEvidenceWriter(
    private val evidenceDirectory: File,
    private val queueCapacity: Int = QUEUE_CAPACITY,
    private val writeProgressSnapshot: (File, JSONObject) -> Unit = { directory, progress ->
        val target = File(directory, CAPTURE_PROGRESS_NAME)
        val temporary = File(directory, "$CAPTURE_PROGRESS_NAME.${System.nanoTime()}.tmp")
        try {
            temporary.writeText(progress.toString(2) + "\n")
            if (target.exists()) check(target.delete()) { "MASK_EVIDENCE_PROGRESS_REPLACE_FAILED" }
            check(temporary.renameTo(target)) { "MASK_EVIDENCE_PROGRESS_PUBLISH_FAILED" }
        } finally {
            temporary.delete()
        }
    },
    private val writeEvidence: (TransitionMaskCaptureRequest, TransitionMaskCaptureResult) -> TransitionMaskCaptureResult =
        { request, result -> TransitionMaskCapture().writeMaskEvidencePng(request, result) },
) {
    data class Summary(val expectedCount: Int, val completeCount: Int, val failedCount: Int) {
        val isComplete: Boolean get() = expectedCount == CAPTURE_COUNT && completeCount == CAPTURE_COUNT && failedCount == 0
    }

    private val lock = Any()
    private val manifestLock = Any()
    private val rows = LinkedHashMap<String, JSONObject>(CAPTURE_COUNT)
    private val closed = AtomicBoolean(false)
    private val aborted = AtomicBoolean(false)
    private val latestProgress = AtomicReference<JSONObject?>(null)
    private val progressDrainScheduled = AtomicBoolean(false)
    private val progressWriteFailure = AtomicReference<Throwable?>(null)
    private val queueHighWater = AtomicInteger(0)
    private val inlineSpillCount = AtomicInteger(0)
    private val queueRejectionCount = AtomicInteger(0)
    private val progressCoalescedCount = AtomicInteger(0)
    private val executor = ThreadPoolExecutor(
        1,
        1,
        15L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCapacity),
        { task -> Thread(task, "OrbGlyphMaskEvidence").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    private val progressExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(1),
        { task -> Thread(task, "OrbGlyphCaptureProgressEvidence").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )

    init {
        require(queueCapacity in 1..MAX_QUEUE_CAPACITY)
        check(evidenceDirectory.mkdirs() || evidenceDirectory.isDirectory)
    }

    /** Bounded queue spills synchronously on the CPU capture worker rather than dropping mask evidence. */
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
        var writeInline = false
        synchronized(lock) {
            check(!closed.get()) { "MASK_EVIDENCE_WRITER_CLOSED" }
            require(!rows.containsKey(request.captureId)) { "DUPLICATE_MASK_EVIDENCE_CAPTURE:${request.captureId}" }
            rows[request.captureId] = row
            // The source capture worker owns this CPU path; inline writes keep memory bounded and lossless.
            if (executor.queue.remainingCapacity() == 0) {
                writeInline = true
                inlineSpillCount.incrementAndGet()
                row.put("status", "WRITING_INLINE")
            } else {
                val pixelsCopy = pixels.copyOf()
                val ownedResult = result.copy(maskPixelsTopLeft = pixelsCopy, rawReadbackBottomUp = null)
                try {
                    executor.execute {
                        try {
                            val written = writeEvidence(request, ownedResult)
                            if (!aborted.get()) synchronized(lock) {
                                row.put("status", "COMPLETE")
                                    .put("pngSha256", written.pngSha256 ?: JSONObject.NULL)
                                    .put("error", JSONObject.NULL)
                            }
                        } catch (error: Throwable) {
                            request.outputPath.delete()
                            if (!aborted.get()) synchronized(lock) {
                                row.put("status", "FAILED_WRITE")
                                    .put("error", error.message ?: error.javaClass.simpleName)
                            }
                        } finally {
                            pixelsCopy.fill(0)
                            writeManifest()
                        }
                    }
                    updateQueueHighWater()
                    return "QUEUED"
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    queueRejectionCount.incrementAndGet()
                    pixelsCopy.fill(0)
                    writeInline = true
                    inlineSpillCount.incrementAndGet()
                    row.put("status", "WRITING_INLINE")
                }
            }
        }
        if (!writeInline) return "QUEUED"
        return try {
            val written = writeEvidence(request, result.copy(rawReadbackBottomUp = null))
            synchronized(lock) {
                row.put("status", "COMPLETE")
                    .put("pngSha256", written.pngSha256 ?: JSONObject.NULL)
                    .put("error", JSONObject.NULL)
            }
            writeManifest()
            "WRITTEN_INLINE"
        } catch (error: Throwable) {
            request.outputPath.delete()
            synchronized(lock) {
                row.put("status", "FAILED_WRITE").put("error", error.message ?: error.javaClass.simpleName)
            }
            writeManifest()
            "FAILED_WRITE"
        }
    }

    /** Coalesces capture progress snapshots and writes them away from the source-capture worker. */
    fun enqueueProgress(progress: JSONObject) {
        check(!closed.get()) { "MASK_EVIDENCE_WRITER_CLOSED" }
        if (latestProgress.getAndSet(JSONObject(progress.toString())) != null) progressCoalescedCount.incrementAndGet()
        scheduleProgressDrain()
    }

    /** Call only from an evidence/copy worker. It does not participate in business completion. */
    fun finish(timeout: Long = DEFAULT_FINISH_TIMEOUT_SECONDS): Summary {
        require(timeout > 0L)
        closed.set(true)
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout)
        executor.shutdown()
        val pngRemainingNs = remainingNanos(deadlineNs)
        if (pngRemainingNs <= 0L || !executor.awaitTermination(pngRemainingNs, TimeUnit.NANOSECONDS)) {
            executor.shutdownNow()
            throw IllegalStateException("MASK_EVIDENCE_WRITER_TIMEOUT")
        }
        if (latestProgress.get() != null) scheduleProgressDrain()
        progressExecutor.shutdown()
        val progressRemainingNs = remainingNanos(deadlineNs)
        if (progressRemainingNs <= 0L || !progressExecutor.awaitTermination(progressRemainingNs, TimeUnit.NANOSECONDS)) {
            progressExecutor.shutdownNow()
            throw IllegalStateException("MASK_EVIDENCE_PROGRESS_WRITER_TIMEOUT")
        }
        progressWriteFailure.get()?.let { throw IllegalStateException("MASK_EVIDENCE_PROGRESS_WRITE_FAILED", it) }
        writeManifest()
        return synchronized(lock) {
            val complete = rows.values.count { it.optString("status") == "COMPLETE" }
            val failed = rows.values.count { it.optString("status") !in setOf("COMPLETE", "PENDING") }
            Summary(rows.size, complete, failed)
        }
    }

    /** Stops queued evidence writes when source capture itself fails or its attempt is superseded. */
    fun abort() {
        if (!aborted.compareAndSet(false, true)) return
        closed.set(true)
        executor.shutdownNow()
        progressExecutor.shutdownNow()
        latestProgress.set(null)
        synchronized(lock) {
            rows.values.forEach { row ->
                if (row.optString("status") !in setOf("COMPLETE", "FAILED_WRITE")) {
                    row.put("status", "ABORTED").put("error", "SOURCE_CAPTURE_ABORTED")
                }
            }
        }
        writeManifest()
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
            .put("pngQueueHighWater", queueHighWater.get())
            .put("pngQueueCapacity", queueCapacity)
            .put("pngInlineSpillCount", inlineSpillCount.get())
            .put("pngQueueRejectionCount", queueRejectionCount.get())
            .put("progressCoalescedCount", progressCoalescedCount.get())
            .put("pngEvidenceDrops", 0)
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

    private fun updateQueueHighWater() {
        val observed = executor.activeCount + executor.queue.size
        while (true) {
            val current = queueHighWater.get()
            if (observed <= current || queueHighWater.compareAndSet(current, observed)) return
        }
    }

    private fun scheduleProgressDrain() {
        if (!progressDrainScheduled.compareAndSet(false, true)) return
        try {
            progressExecutor.execute(::drainProgress)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            progressDrainScheduled.set(false)
            if (!progressExecutor.isShutdown) progressWriteFailure.compareAndSet(null, error)
        }
    }

    private fun drainProgress() {
        try {
            while (true) {
                val progress = latestProgress.getAndSet(null) ?: break
                try {
                    writeProgress(progress)
                } catch (error: Throwable) {
                    progressWriteFailure.compareAndSet(null, error)
                }
            }
        } finally {
            progressDrainScheduled.set(false)
            if (latestProgress.get() != null && !progressExecutor.isShutdown) scheduleProgressDrain()
        }
    }

    private fun writeProgress(progress: JSONObject) {
        writeProgressSnapshot(evidenceDirectory, progress)
    }

    private fun remainingNanos(deadlineNs: Long): Long = (deadlineNs - System.nanoTime()).coerceAtLeast(0L)

    companion object {
        const val CAPTURE_COUNT = 82
        const val QUEUE_CAPACITY = 2
        const val MAX_QUEUE_CAPACITY = 2
        const val MANIFEST_NAME = "transition_mask_evidence_manifest.json"
        const val CAPTURE_PROGRESS_NAME = "transition_capture_progress.json"
        private const val DEFAULT_FINISH_TIMEOUT_SECONDS = 180L
    }
}
