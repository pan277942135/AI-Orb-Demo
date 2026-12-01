package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** Bounded look-ahead for readback waits. CPU mask analysis stays on the single source worker. */
internal class TransitionMaskCapturePipeline(
    private val requests: List<TransitionMaskCaptureRequest>,
    private val captureOnReadbackWorker: (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
    private val maxInFlight: Int = MAX_IN_FLIGHT,
) : AutoCloseable {
    private val lock = Any()
    private val futures = ConcurrentHashMap<Int, Future<TransitionMaskCaptureResult>>()
    private val executor = ThreadPoolExecutor(
        maxInFlight,
        maxInFlight,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(maxInFlight),
        ThreadFactory { task -> Thread(task, "OrbGlyphPboWait").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private var nextToSubmit = 0
    private var nextToConsume = 0
    private var closed = false
    private var maxOutstandingObserved = 0

    init {
        require(maxInFlight in 1..MAX_IN_FLIGHT)
        require(requests.map { it.captureId }.distinct().size == requests.size)
    }

    val outstandingCount: Int get() = futures.size
    val maximumOutstandingObserved: Int get() = synchronized(lock) { maxOutstandingObserved }

    fun capture(request: TransitionMaskCaptureRequest): TransitionMaskCaptureResult {
        val index = synchronized(lock) {
            check(!closed) { "CAPTURE_PIPELINE_CLOSED" }
            check(nextToConsume < requests.size) { "CAPTURE_PIPELINE_OVER_CONSUMED:${request.captureId}" }
            val expected = requests[nextToConsume]
            check(expected.captureId == request.captureId && sameCaptureIdentity(expected, request)) {
                "CAPTURE_ORDER_MISMATCH:expected=${expected.captureId}:actual=${request.captureId}"
            }
            val current = nextToConsume++
            submitThrough(current + maxInFlight - 1)
            current
        }
        val future = futures.remove(index)
            ?: error("CAPTURE_PIPELINE_FUTURE_MISSING:${request.captureId}")
        return try {
            future.get()
        } catch (error: java.util.concurrent.ExecutionException) {
            throw (error.cause ?: error)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(true)
            throw IllegalStateException("CAPTURE_CANCELLED:readback-wait-interrupted:${request.captureId}", error)
        }
    }

    private fun submitThrough(lastIndex: Int) {
        while (nextToSubmit <= lastIndex && nextToSubmit < requests.size) {
            val index = nextToSubmit++
            futures[index] = executor.submit<TransitionMaskCaptureResult> {
                captureOnReadbackWorker(requests[index])
            }
            maxOutstandingObserved = maxOf(maxOutstandingObserved, futures.size)
        }
        check(futures.size <= maxInFlight) { "CAPTURE_PIPELINE_BOUND_EXCEEDED:${futures.size}/$maxInFlight" }
    }

    private fun sameCaptureIdentity(expected: TransitionMaskCaptureRequest, actual: TransitionMaskCaptureRequest): Boolean =
        expected.objectId == actual.objectId &&
            expected.passId == actual.passId &&
            expected.maskType == actual.maskType &&
            expected.outputPath.absolutePath == actual.outputPath.absolutePath &&
            expected.expectedWidth == actual.expectedWidth &&
            expected.expectedHeight == actual.expectedHeight &&
            expected.sliceIndex == actual.sliceIndex &&
            expected.snapshotFingerprint == actual.snapshotFingerprint &&
            expected.transitionId == actual.transitionId

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            futures.values.forEach { it.cancel(true) }
            futures.clear()
        }
        executor.shutdownNow()
    }

    companion object {
        const val MAX_IN_FLIGHT = 2
    }
}
