package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/** Bridges the CPU capture coordinator to a bounded two-slot GL-thread readback batch per frame. */
internal class TransitionGlCaptureBridge(
    val transitionId: String,
    deadlineNs: Long,
    private val snapshotFingerprint: String,
    private val glServiceBudgetNs: Long = DEFAULT_GL_SERVICE_BUDGET_NS,
    private val budgetClockNs: () -> Long = System::nanoTime,
) {
    private class Job(val request: TransitionMaskCaptureRequest) {
        val ready = CountDownLatch(1)
        val result = AtomicReference<TransitionMaskCaptureResult?>()
        val failure = AtomicReference<Throwable?>()
    }

    private val pending = ConcurrentLinkedQueue<Job>()
    private val inFlight = java.util.concurrent.ConcurrentHashMap<TransitionCaptureIdentity, Job>()
    private val completed = AtomicInteger()
    private val serviceFrames = ArrayDeque<JSONObject>()
    private var serviceFrameCount = 0L
    private var budgetLimitedFrameCount = 0L
    private var overBudgetFrameCount = 0L
    private var singleCaptureOverBudgetCount = 0L
    private var maxServiceCpuNs = 0L
    private var maxCaptureSubmissionCpuNs = 0L
    private var maxSubmissionsPerFrame = 0
    private var maxPipelineOutstanding = 0
    @Volatile private var deadlineNs: Long = deadlineNs
    @Volatile private var cancelled = false
    @Volatile private var cancelReason = "CAPTURE_CANCELLED"
    @Volatile private var currentRequest: TransitionMaskCaptureRequest? = null

    val completedCount: Int get() = completed.get()
    val pendingCount: Int get() = pending.size + inFlight.size
    val currentCaptureId: String? get() = currentRequest?.captureId
    val currentSourceObjectId: String? get() = currentRequest?.objectId
    val currentCaptureType: String? get() = currentRequest?.maskType?.name
    val isCancelled: Boolean get() = cancelled
    val remainingDeadlineMs: Long get() = ((deadlineNs - System.nanoTime()).coerceAtLeast(0L) / 1_000_000L)

    init {
        require(glServiceBudgetNs > 0L)
    }

    fun ensureActive() {
        check(!cancelled) { cancelReason }
        check(System.nanoTime() < deadlineNs) { "SOURCE_CAPTURE_TIMEOUT:${currentRequest?.captureId ?: transitionId}" }
    }

    fun capture(request: TransitionMaskCaptureRequest): TransitionMaskCaptureResult {
        check(request.transitionId == transitionId) { "CAPTURE_CANCELLED:transition-id-mismatch:${request.captureId}" }
        check(request.snapshotFingerprint == snapshotFingerprint) { "SNAPSHOT_IDENTITY_MISMATCH:${request.captureId}" }
        check(!cancelled) { cancelReason }
        check(System.nanoTime() < deadlineNs) { "SOURCE_CAPTURE_TIMEOUT:${request.captureId}" }
        val job = Job(request)
        pending.add(job)
        try {
            while (!cancelled && System.nanoTime() < deadlineNs) {
                val remaining = deadlineNs - System.nanoTime()
                if (job.ready.await(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)) break
            }
        } catch (interrupted: InterruptedException) {
            pending.remove(job)
            inFlight.remove(request.captureIdentity)
            job.failure.set(IllegalStateException("CAPTURE_CANCELLED:readback-wait-interrupted:${request.captureId}", interrupted))
            job.ready.countDown()
            Thread.currentThread().interrupt()
            throw IllegalStateException("CAPTURE_CANCELLED:readback-wait-interrupted:${request.captureId}", interrupted)
        }
        if (cancelled) error(cancelReason)
        if (job.ready.count > 0L) error("SOURCE_CAPTURE_TIMEOUT:${request.captureId}")
        check(System.nanoTime() < deadlineNs) { "SOURCE_CAPTURE_TIMEOUT:${request.captureId}" }
        job.failure.get()?.let { throw it }
        return checkNotNull(job.result.get()) { "GPU_READBACK_FAILED:${request.captureId}" }
    }

    fun extendDeadline(pausedDurationNs: Long) {
        if (pausedDurationNs > 0L) deadlineNs += pausedDurationNs
    }

    /** Poll old fences, then fill both bounded readback slots when work is already queued. */
    fun serviceOne(
        captureOnGlThread: (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
        pollReadbacks: () -> List<TransitionPboReadbackQueue.Completion> = { emptyList() },
    ): Boolean {
        val serviceStartedNs = budgetClockNs()
        val pendingAtStart = pending.size
        val inFlightAtStart = inFlight.size
        var polledCompletions = 0
        var captureAttempts = 0
        var submissionCpuNs = 0L
        var budgetLimited = false
        var stopReason = "NOT_SET"
        // Cancelling wakes CPU waiters immediately, but GL owns the PBOs. Continue polling old
        // fences so signaled slots are unmapped and recycled without submitting new captures.
        if (cancelled) {
            val completions = pollReadbacks()
            polledCompletions = completions.size
            val didWork = completions.isNotEmpty()
            recordServiceFrame(serviceStartedNs, pendingAtStart, inFlightAtStart, polledCompletions,
                captureAttempts, submissionCpuNs, budgetLimited, "CANCELLED")
            return didWork
        }
        var didWork = false
        val readbackCompletions = pollReadbacks()
        polledCompletions = readbackCompletions.size
        for (completion in readbackCompletions) {
            val exact = inFlight.remove(completion.identity)
            val stale = if (exact == null) {
                inFlight.entries.firstOrNull { it.key.captureId == completion.captureId }
            } else null
            val job = exact ?: stale?.let { entry -> inFlight.remove(entry.key) }
            if (job == null) continue
            if (exact == null) {
                job.failure.set(IllegalStateException("GPU_READBACK_FAILED:stale-capture-identity:${completion.captureId}"))
                job.ready.countDown()
                didWork = true
                continue
            }
            completion.result.fold(
                onSuccess = { result ->
                    try {
                        validateResult(job, result)
                        job.result.set(result)
                        completed.incrementAndGet()
                    } catch (error: Throwable) {
                        job.failure.set(error)
                    }
                },
                onFailure = job.failure::set,
            )
            job.ready.countDown()
            didWork = true
        }
        currentRequest = inFlight.values.firstOrNull()?.request
        var submittedThisFrame = 0
        while (submittedThisFrame < TransitionPboReadbackQueue.MAX_IN_FLIGHT &&
            System.nanoTime() < deadlineNs && inFlight.size < TransitionPboReadbackQueue.MAX_IN_FLIGHT
        ) {
            if ((budgetClockNs() - serviceStartedNs).coerceAtLeast(0L) >= glServiceBudgetNs) {
                budgetLimited = true
                stopReason = "GL_SERVICE_CPU_BUDGET"
                break
            }
            val job = pending.poll() ?: break
            submittedThisFrame++
            captureAttempts++
            if (cancelled || System.nanoTime() >= deadlineNs) {
                job.failure.set(IllegalStateException(if (cancelled) cancelReason else "SOURCE_CAPTURE_TIMEOUT:${job.request.captureId}"))
                job.ready.countDown()
                didWork = true
                continue
            }
            currentRequest = job.request
            val submissionStartedNs = budgetClockNs()
            try {
                check(job.request.snapshot.staticReferenceMode && job.request.snapshot.globalTimeSeconds == 0.0) {
                    "SNAPSHOT_IDENTITY_MISMATCH:${job.request.captureId}:not-static-T0"
                }
                val result = captureOnGlThread(job.request)
                check(result.captureId == job.request.captureId) { "GPU_READBACK_FAILED:capture-id-mismatch" }
                check(result.transitionId == transitionId) { "CAPTURE_CANCELLED:readback-transition-id-mismatch:${job.request.captureId}" }
                if (result.status == "READBACK_PENDING" && result.readbackMode == "PBO_FENCE") {
                    check(result.fboComplete == true && result.glError == "GL_NO_ERROR") {
                        "GPU_READBACK_FAILED:${result.detail ?: result.status}:${result.glError}"
                    }
                    val identity = job.request.captureIdentity
                    check(inFlight.putIfAbsent(identity, job) == null) {
                        "GPU_READBACK_FAILED:duplicate-capture-identity:${identity.captureId}"
                    }
                    if (cancelled && inFlight.remove(identity) != null) {
                        job.failure.set(IllegalStateException(cancelReason))
                        job.ready.countDown()
                    }
                } else {
                    validateResult(job, result)
                    job.result.set(result)
                    completed.incrementAndGet()
                    job.ready.countDown()
                }
                didWork = true
            } catch (error: Throwable) {
                job.failure.set(error)
                job.ready.countDown()
                didWork = true
            }
            submissionCpuNs += (budgetClockNs() - submissionStartedNs).coerceAtLeast(0L)
            currentRequest = inFlight.values.firstOrNull()?.request
        }
        if (stopReason == "NOT_SET") {
            stopReason = when {
                System.nanoTime() >= deadlineNs -> "DEADLINE"
                inFlight.size >= TransitionPboReadbackQueue.MAX_IN_FLIGHT -> "PBO_SLOTS_FULL"
                submittedThisFrame >= TransitionPboReadbackQueue.MAX_IN_FLIGHT -> "PER_FRAME_SUBMISSION_LIMIT"
                pending.isEmpty() -> "CAPTURE_QUEUE_EMPTY"
                else -> "NO_ADMISSIBLE_CAPTURE"
            }
        }
        recordServiceFrame(serviceStartedNs, pendingAtStart, inFlightAtStart, polledCompletions,
            captureAttempts, submissionCpuNs, budgetLimited, stopReason)
        return didWork
    }

    /** Per-frame admission telemetry is CPU-side GL-thread service time, not GPU execution time. */
    @Synchronized
    fun frameBudgetMetricsJson(): JSONObject {
        val frames = JSONArray()
        serviceFrames.forEach { frames.put(JSONObject(it.toString())) }
        return JSONObject()
            .put("status", "MEASURED_GL_THREAD_ADMISSION_BUDGET")
            .put("scope", "GL-thread CPU service and bounded PBO submissions; not GPU execution timing")
            .put("budgetNs", glServiceBudgetNs)
            .put("budgetMs", glServiceBudgetNs / 1_000_000.0)
            .put("maximumPboSubmissionsPerFrame", TransitionPboReadbackQueue.MAX_IN_FLIGHT)
            .put("serviceFrameCount", serviceFrameCount)
            .put("budgetLimitedFrameCount", budgetLimitedFrameCount)
            .put("overBudgetFrameCount", overBudgetFrameCount)
            .put("singleCaptureOverBudgetCount", singleCaptureOverBudgetCount)
            .put("maxServiceCpuNs", maxServiceCpuNs)
            .put("maxCaptureSubmissionCpuNs", maxCaptureSubmissionCpuNs)
            .put("maxSubmissionsObservedPerFrame", maxSubmissionsPerFrame)
            .put("maxPipelineOutstanding", maxPipelineOutstanding)
            .put("retainedFrameSampleCount", serviceFrames.size)
            .put("frames", frames)
            .put("cpuTimingSubstitutedForGpu", false)
    }

    @Synchronized
    private fun recordServiceFrame(
        startedNs: Long,
        pendingBefore: Int,
        inFlightBefore: Int,
        completedReadbacks: Int,
        captureAttempts: Int,
        submissionCpuNs: Long,
        budgetLimited: Boolean,
        stopReason: String,
    ) {
        val endedNs = budgetClockNs()
        val serviceCpuNs = (endedNs - startedNs).coerceAtLeast(0L)
        serviceFrameCount++
        if (budgetLimited) budgetLimitedFrameCount++
        if (serviceCpuNs > glServiceBudgetNs) overBudgetFrameCount++
        if (captureAttempts == 1 && submissionCpuNs > glServiceBudgetNs) singleCaptureOverBudgetCount++
        maxServiceCpuNs = maxOf(maxServiceCpuNs, serviceCpuNs)
        maxCaptureSubmissionCpuNs = maxOf(maxCaptureSubmissionCpuNs, submissionCpuNs)
        maxSubmissionsPerFrame = maxOf(maxSubmissionsPerFrame, captureAttempts)
        val pendingAfter = pending.size
        val inFlightAfter = inFlight.size
        maxPipelineOutstanding = maxOf(maxPipelineOutstanding, pendingBefore + inFlightBefore, pendingAfter + inFlightAfter)
        if (serviceFrames.size == MAX_FRAME_SAMPLES) serviceFrames.removeFirst()
        serviceFrames.addLast(JSONObject()
            .put("serviceFrame", serviceFrameCount)
            .put("startedAtMonotonicNs", startedNs)
            .put("endedAtMonotonicNs", endedNs)
            .put("serviceCpuNs", serviceCpuNs)
            .put("submissionCpuNs", submissionCpuNs)
            .put("budgetNs", glServiceBudgetNs)
            .put("budgetExceeded", serviceCpuNs > glServiceBudgetNs)
            .put("budgetLimited", budgetLimited)
            .put("captureAttempts", captureAttempts)
            .put("completedReadbacks", completedReadbacks)
            .put("pendingBefore", pendingBefore)
            .put("pendingAfter", pendingAfter)
            .put("pboInFlightBefore", inFlightBefore)
            .put("pboInFlightAfter", inFlightAfter)
            .put("pboSlotCapacity", TransitionPboReadbackQueue.MAX_IN_FLIGHT)
            .put("stopReason", stopReason))
    }

    private fun validateResult(job: Job, result: TransitionMaskCaptureResult) {
        check(result.captureId == job.request.captureId) { "GPU_READBACK_FAILED:capture-id-mismatch" }
        check(result.transitionId == transitionId) {
            "CAPTURE_CANCELLED:readback-transition-id-mismatch:${job.request.captureId}"
        }
        check(result.status == "READBACK_COMPLETE" && result.fboComplete == true && result.glError == "GL_NO_ERROR") {
            "GPU_READBACK_FAILED:${result.detail ?: result.status}:${result.glError}"
        }
        if (result.readbackMode == "PBO_FENCE") {
            check(result.captureIdentity == job.request.captureIdentity) {
                "GPU_READBACK_FAILED:full-capture-identity-mismatch:${job.request.captureId}"
            }
        }
    }

    fun cancel(reason: String = "CAPTURE_CANCELLED") {
        cancelReason = reason
        cancelled = true
        while (true) {
            val job = pending.poll() ?: break
            job.failure.set(IllegalStateException(reason))
            job.ready.countDown()
        }
        inFlight.values.forEach { job ->
            job.failure.set(IllegalStateException(reason))
            job.ready.countDown()
        }
        inFlight.clear()
        currentRequest = null
    }

    companion object {
        const val DEFAULT_GL_SERVICE_BUDGET_NS = 4_000_000L
        private const val MAX_FRAME_SAMPLES = 512
    }
}
