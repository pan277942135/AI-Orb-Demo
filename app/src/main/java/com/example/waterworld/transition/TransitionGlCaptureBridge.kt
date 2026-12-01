package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Bridges the CPU capture coordinator to one GL-thread readback job per rendered frame. */
internal class TransitionGlCaptureBridge(
    val transitionId: String,
    deadlineNs: Long,
    private val snapshotFingerprint: String,
) {
    private class Job(val request: TransitionMaskCaptureRequest) {
        val ready = CountDownLatch(1)
        val result = AtomicReference<TransitionMaskCaptureResult?>()
        val failure = AtomicReference<Throwable?>()
    }

    private val pending = ConcurrentLinkedQueue<Job>()
    private val inFlight = java.util.concurrent.ConcurrentHashMap<TransitionCaptureIdentity, Job>()
    private val completed = AtomicInteger()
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

    /** Poll old fences, then submit at most one new mask from the rendered GL frame. */
    fun serviceOne(
        captureOnGlThread: (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
        pollReadbacks: () -> List<TransitionPboReadbackQueue.Completion> = { emptyList() },
    ): Boolean {
        // Cancelling wakes CPU waiters immediately, but GL owns the PBOs. Continue polling old
        // fences so signaled slots are unmapped and recycled without submitting new captures.
        if (cancelled) return pollReadbacks().isNotEmpty()
        var didWork = false
        for (completion in pollReadbacks()) {
            val exact = inFlight.remove(completion.identity)
            val stale = if (exact == null) {
                inFlight.entries.firstOrNull { it.key.captureId == completion.captureId }
            } else null
            val job = exact ?: stale?.let { entry -> inFlight.remove(entry.key) }
            if (job == null) continue
            currentRequest = null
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
        if (System.nanoTime() >= deadlineNs || inFlight.size >= TransitionPboReadbackQueue.MAX_IN_FLIGHT) return didWork
        val job = pending.poll() ?: return didWork
        if (cancelled || System.nanoTime() >= deadlineNs) {
            job.failure.set(IllegalStateException(if (cancelled) cancelReason else "SOURCE_CAPTURE_TIMEOUT:${job.request.captureId}"))
            job.ready.countDown()
            return didWork
        }
        currentRequest = job.request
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
                    currentRequest = null
                }
            } else {
                validateResult(job, result)
                job.result.set(result)
                completed.incrementAndGet()
                currentRequest = null
                job.ready.countDown()
            }
        } catch (error: Throwable) {
            currentRequest = null
            job.failure.set(error)
            job.ready.countDown()
        }
        return true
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
}
