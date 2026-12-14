package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import com.example.waterworld.WaterWorldRenderGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class TransitionPboReadbackQueueTest {
    @Test
    fun glServiceBudgetStopsSecondCaptureAndExportsQueueCompetitionMetrics() {
        val gl = FakePboGl().apply { wait = TransitionPboFenceWait.TIMEOUT }
        val queue = TransitionPboReadbackQueue(gl = gl)
        val clock = AtomicLong(0L)
        val bridge = TransitionGlCaptureBridge(
            "attempt-1",
            System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
            "snapshot",
            glServiceBudgetNs = 4_000_000L,
            budgetClockNs = clock::get,
        )
        val firstRequest = request("budget-capture-1", 81L)
        val secondRequest = request("budget-capture-2", 82L)
        val firstDone = CountDownLatch(1)
        val secondDone = CountDownLatch(1)
        Thread({ runCatching { bridge.capture(firstRequest) }; firstDone.countDown() }, "CaptureBudgetWaiter1")
            .apply { isDaemon = true; start() }
        Thread({ runCatching { bridge.capture(secondRequest) }; secondDone.countDown() }, "CaptureBudgetWaiter2")
            .apply { isDaemon = true; start() }
        val pendingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (bridge.pendingCount < 2 && System.nanoTime() < pendingDeadline) Thread.yield()
        assertEquals(2, bridge.pendingCount)

        onGl {
            bridge.serviceOne(
                captureOnGlThread = { capture ->
                    clock.addAndGet(5_000_000L)
                    submit(queue, capture)
                },
                pollReadbacks = queue::poll,
            )
        }

        val budget = bridge.frameBudgetMetricsJson()
        assertEquals(1, budget.getInt("serviceFrameCount"))
        assertEquals(1, budget.getInt("budgetLimitedFrameCount"))
        assertEquals(1, budget.getInt("overBudgetFrameCount"))
        assertEquals(1, budget.getInt("singleCaptureOverBudgetCount"))
        assertEquals(1, budget.getInt("maxSubmissionsObservedPerFrame"))
        val frame = budget.getJSONArray("frames").getJSONObject(0)
        assertEquals("GL_SERVICE_CPU_BUDGET", frame.getString("stopReason"))
        assertEquals(1, frame.getInt("captureAttempts"))
        assertEquals(1, frame.getInt("pendingAfter"))
        assertEquals(1, frame.getInt("pboInFlightAfter"))
        assertFalse(budget.getBoolean("cpuTimingSubstitutedForGpu"))

        bridge.cancel("TEST_COMPLETE")
        assertTrue(firstDone.await(1, TimeUnit.SECONDS))
        assertTrue(secondDone.await(1, TimeUnit.SECONDS))
        onGl { queue.release() }
    }

    @Test
    fun unsignaledFenceNeverMapsAndLaterCompletionPreservesPixelsAndIdentity() = onGl {
        val gl = FakePboGl().apply { wait = TransitionPboFenceWait.TIMEOUT }
        val queue = TransitionPboReadbackQueue(slotCount = 1, gl = gl)
        val request = request("capture-1", sequence = 1L)
        assertTrue(queue.submit(request, 1254, 1254, 1, GLES30.GL_RED, "a".repeat(64), null))

        assertTrue(queue.poll().isEmpty())
        assertEquals(0, gl.mapCount)
        assertEquals(1, queue.inFlightCount)

        gl.boundBuffer = 77
        gl.wait = TransitionPboFenceWait.SIGNALED
        val completion = queue.poll().single()
        val result = completion.result.getOrThrow()
        assertEquals(request.captureIdentity, completion.identity)
        assertEquals(request.captureIdentity, result.captureIdentity)
        assertEquals("READBACK_COMPLETE", result.status)
        assertEquals(1254 * 1254, result.rawReadbackBottomUp?.size)
        assertEquals(1, gl.mapCount)
        assertEquals(0, queue.inFlightCount)
        assertEquals(77, gl.boundBuffer)
        val metrics = queue.metricsJson()
        assertEquals(1, metrics.getInt("fenceLatencySampleCount"))
        assertTrue(metrics.getLong("fenceLatencyP50Ns") > 0L)
        assertTrue(metrics.getLong("fenceLatencyP95Ns") > 0L)
        val eventNames = (0 until metrics.getJSONArray("runtimeEvents").length()).map {
            metrics.getJSONArray("runtimeEvents").getJSONObject(it).getString("event")
        }
        assertEquals(listOf("CAPTURE_SUBMITTED", "FENCE_PENDING", "READBACK_COMPLETE", "PBO_MAP_COMPLETE"), eventNames)
        val slot = metrics.getJSONArray("pboSlots").getJSONObject(0)
        assertEquals(1, slot.getInt("submittedCount"))
        assertEquals(1, slot.getInt("completedCount"))
        assertFalse(slot.getBoolean("inFlight"))
    }

    @Test
    fun fenceWaitFailureFailsTheCaptureWithoutMappingAndReleasesFence() = onGl {
        val gl = FakePboGl().apply { wait = TransitionPboFenceWait.FAILED }
        val queue = TransitionPboReadbackQueue(slotCount = 1, gl = gl)
        val request = request("capture-wait-failed", sequence = 2L)
        queue.submit(request, 1254, 1254, 1, GLES30.GL_RED, null, null)

        val completion = queue.poll().single()
        assertTrue(completion.result.isFailure)
        assertTrue(completion.result.exceptionOrNull()?.message.orEmpty().contains("FENCE_WAIT"))
        assertEquals(0, gl.mapCount)
        assertEquals(1, gl.deletedFenceCount)
        assertEquals(0, queue.inFlightCount)
        queue.release()
        assertEquals(1, gl.deletedBufferCount)
    }

    @Test
    fun mapFailureReturnsFailedCompletionAndReleasesSlot() = onGl {
        val gl = FakePboGl().apply { mapReturnsNull = true }
        val queue = TransitionPboReadbackQueue(slotCount = 1, gl = gl)
        queue.submit(request("capture-map-failed", 3L), 1254, 1254, 1, GLES30.GL_RED, null, null)

        val completion = queue.poll().single()
        assertTrue(completion.result.isFailure)
        assertTrue(completion.result.exceptionOrNull()?.message.orEmpty().contains("MAP_NULL"))
        assertEquals(0, queue.inFlightCount)
        assertEquals(1, gl.deletedFenceCount)
        queue.release()
        assertEquals(1, gl.deletedBufferCount)
    }

    @Test
    fun mapCopyFailureStillUnmapsAndReleasesFenceAndSlot() = onGl {
        val byteCount = 1254 * 1254
        val gl = FakePboGl().apply { mappedLimit = byteCount - 1 }
        val queue = TransitionPboReadbackQueue(slotCount = 1, gl = gl)
        queue.submit(request("capture-copy-failed", 30L), 1254, 1254, 1, GLES30.GL_RED, null, null)

        val completion = queue.poll().single()
        assertTrue(completion.result.isFailure)
        assertEquals(1, gl.mapCount)
        assertEquals(1, gl.unmapCount)
        assertEquals(1, gl.deletedFenceCount)
        assertEquals(0, queue.inFlightCount)
    }

    @Test
    fun failedUnmapPoisonsStorageAndPreventsReuseUntilRelease() = onGl {
        val gl = FakePboGl().apply { unmapSucceeds = false }
        val queue = TransitionPboReadbackQueue(slotCount = 1, gl = gl)
        queue.submit(request("capture-unmap-failed", 4L), 1254, 1254, 1, GLES30.GL_RED, null, null)
        assertTrue(queue.poll().single().result.isFailure)
        assertFalse(queue.submit(request("capture-after-unmap-failed", 5L), 1254, 1254, 1, GLES30.GL_RED, null, null))
        assertEquals(1, gl.mapCount)
        queue.release()
        assertEquals(1, gl.deletedBufferCount)
    }

    @Test
    fun storageCapacityIsReusedAndNeverExceedsTheTwoSlotBudget() = onGl {
        val gl = FakePboGl()
        val queue = TransitionPboReadbackQueue(gl = gl)
        repeat(2) { index ->
            val request = request("capture-reuse-$index", index.toLong())
            assertTrue(queue.submit(request, 1254, 1254, 1, GLES30.GL_RED, null, null))
        }
        assertEquals(2, queue.inFlightCount)
        val inFlightSlots = queue.metricsJson().getJSONArray("pboSlots")
        assertEquals(2, (0 until inFlightSlots.length()).count { inFlightSlots.getJSONObject(it).getBoolean("inFlight") })
        assertEquals(2, queue.poll().size)
        repeat(2) { index ->
            val request = request("capture-reuse-${index + 2}", (index + 2).toLong())
            assertTrue(queue.submit(request, 1254, 1254, 1, GLES30.GL_RED, null, null))
            queue.poll().single().result.getOrThrow()
        }
        assertEquals(2, gl.allocatedSlotCount)
        assertEquals(1254L * 1254L * 2L, queue.pboAllocatedBytes)
        assertTrue(queue.maxObservedInFlight <= TransitionPboReadbackQueue.MAX_IN_FLIGHT)
    }

    @Test
    fun contextLossAbandonsOldHandlesWithoutDeletingThemInTheNewContext() = onGl {
        val gl = FakePboGl().apply { wait = TransitionPboFenceWait.TIMEOUT }
        val queue = TransitionPboReadbackQueue(slotCount = 1, gl = gl)
        queue.submit(request("capture-context-lost", 31L), 1254, 1254, 1, GLES30.GL_RED, null, null)

        queue.abandonContext()

        assertEquals(0, queue.inFlightCount)
        assertEquals(0L, queue.pboAllocatedBytes)
        assertEquals(0, gl.deletedFenceCount)
        assertEquals(0, gl.deletedBufferCount)
    }

    @Test
    fun delayedCancelledFenceDoesNotBlockANewAttemptAndCannotCompleteIt() {
        val gl = FakePboGl().apply { wait = TransitionPboFenceWait.TIMEOUT }
        val queue = TransitionPboReadbackQueue(gl = gl)
        val firstRequest = request("cancelled-capture", 40L)
        val firstBridge = TransitionGlCaptureBridge("attempt-1", System.nanoTime() + TimeUnit.SECONDS.toNanos(5), "snapshot")
        val firstDone = CountDownLatch(1)
        val firstResult = AtomicReference<Result<TransitionMaskCaptureResult>?>()
        Thread({ firstResult.set(runCatching { firstBridge.capture(firstRequest) }); firstDone.countDown() }, "CaptureWaiter1")
            .apply { isDaemon = true; start() }
        awaitPending(firstBridge)
        onGl {
            firstBridge.serviceOne(
                captureOnGlThread = { req -> submit(queue, req) },
                pollReadbacks = queue::poll,
            )
        }
        assertEquals(1, queue.inFlightCount)
        firstBridge.cancel("ATTEMPT_CANCELLED")
        assertTrue(firstDone.await(1, TimeUnit.SECONDS))
        assertTrue(firstResult.get()?.isFailure == true)

        val secondRequest = request("new-attempt-capture", 41L).copy(transitionId = "attempt-2")
        val secondBridge = TransitionGlCaptureBridge("attempt-2", System.nanoTime() + TimeUnit.SECONDS.toNanos(5), "snapshot")
        val secondDone = CountDownLatch(1)
        val secondResult = AtomicReference<Result<TransitionMaskCaptureResult>?>()
        Thread({ secondResult.set(runCatching { secondBridge.capture(secondRequest) }); secondDone.countDown() }, "CaptureWaiter2")
            .apply { isDaemon = true; start() }
        awaitPending(secondBridge)
        onGl {
            secondBridge.serviceOne(
                captureOnGlThread = { req -> submit(queue, req) },
                pollReadbacks = queue::poll,
            )
        }
        assertEquals(2, queue.inFlightCount) // The old unsignaled slot is bounded; the new attempt uses slot two.

        gl.wait = TransitionPboFenceWait.SIGNALED
        onGl { secondBridge.serviceOne(captureOnGlThread = { error("Unexpected extra submit") }, pollReadbacks = queue::poll) }
        assertTrue(secondDone.await(1, TimeUnit.SECONDS))
        assertEquals("new-attempt-capture", secondResult.get()?.getOrThrow()?.captureId)
        assertEquals(0, queue.inFlightCount)
        queue.release()
    }

    private fun request(id: String, sequence: Long) = TransitionMaskCaptureRequest(
        objectId = "object-1",
        passId = WaterWorldRenderGraph.PassId.BACKGROUND,
        snapshot = WaterWorldDynamicFrameSnapshot.staticZero(),
        maskType = TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
        threshold = 0f,
        outputPath = File("/tmp/$id.png"),
        captureId = id,
        snapshotFingerprint = "snapshot",
        transitionId = "attempt-1",
        sceneGeneration = 7L,
        glContextGeneration = 11L,
        captureSequence = sequence,
    )

    private fun submit(queue: TransitionPboReadbackQueue, request: TransitionMaskCaptureRequest): TransitionMaskCaptureResult {
        assertTrue(queue.submit(request, 1, 1, 1, GLES30.GL_RED, null, null))
        return TransitionMaskCaptureResult(
            captureId = request.captureId, objectId = request.objectId, passId = request.passId.wireId,
            maskType = request.maskType.name, status = "READBACK_PENDING", visibilityStatus = "READBACK_PENDING",
            outputPath = request.outputPath.absolutePath, width = 1, height = 1, threshold = 0f,
            confidence = "PENDING", sourceSha256 = null, sourceTextureSha256 = null, renderSha256 = null,
            alphaHistogram = null, nonzeroPixelCount = 0L, coveragePixelCount = 0L,
            coordinateOrigin = "PNG_TOP_LEFT", readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
            colorFormat = "R8", channelCount = 1, channelSemantic = "R8_LINEAR_INTENSITY",
            alphaSemantic = "NO_ALPHA_CHANNEL", maskEncoding = "PNG_GRAY8_LINEAR_INTENSITY_0_255",
            fboComplete = true, glError = "GL_NO_ERROR", detail = null,
            transitionId = request.transitionId, readbackMode = "PBO_FENCE",
        )
    }

    private fun awaitPending(bridge: TransitionGlCaptureBridge) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (bridge.pendingCount == 0 && System.nanoTime() < deadline) Thread.yield()
        assertTrue(bridge.pendingCount > 0)
    }

    private fun <T> onGl(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        val thread = Thread({ result.set(runCatching(block)) }, "FakeGLTestThread")
        thread.start()
        thread.join()
        return checkNotNull(result.get()).getOrThrow()
    }

    private class FakePboGl : TransitionPboGlApi {
        var wait: TransitionPboFenceWait = TransitionPboFenceWait.SIGNALED
        var mapReturnsNull = false
        var mappedLimit: Int? = null
        var unmapSucceeds = true
        var mapCount = 0
        var unmapCount = 0
        var allocatedSlotCount = 0
        var deletedFenceCount = 0
        var deletedBufferCount = 0
        var boundBuffer = 77
        private var nextBuffer = 100
        private var nextFence = 1000L
        private val dataByBuffer = mutableMapOf<Int, ByteBuffer>()

        override fun genBuffer(): Int = nextBuffer++.also { allocatedSlotCount++ }
        override fun bindPixelPackBuffer(id: Int) { boundBuffer = id }
        override fun allocatePixelPackBuffer(byteCount: Int) { dataByBuffer[boundBuffer] = ByteBuffer.allocateDirect(byteCount) }
        override fun readPixels(width: Int, height: Int, format: Int) {
            val target = checkNotNull(dataByBuffer[boundBuffer])
            target.clear()
            while (target.hasRemaining()) target.put(0x5a)
            target.flip()
        }
        override fun getError(): Int = GLES30.GL_NO_ERROR
        override fun fenceSync(): Long = nextFence++
        override fun flush() = Unit
        override fun currentPixelPackBuffer(): Int = boundBuffer
        override fun waitFence(fence: Long): TransitionPboFenceWait = wait
        override fun mapPixelPackBuffer(byteCount: Int): ByteBuffer? {
            mapCount++
            if (mapReturnsNull) return null
            return checkNotNull(dataByBuffer[boundBuffer]).duplicate().apply {
                mappedLimit?.let(::limit)
            }
        }
        override fun unmapPixelPackBuffer(): Boolean { unmapCount++; return unmapSucceeds }
        override fun deleteFence(fence: Long) { deletedFenceCount++ }
        override fun deleteBuffer(id: Int) { deletedBufferCount++ }
    }
}
