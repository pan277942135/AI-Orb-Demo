package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskBindingKey
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import com.example.waterworld.WaterWorldMotionProfile
import com.example.waterworld.WaterWorldRenderGraph
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransitionPrewarmAndCapturePipelineTest {
    @Test
    fun stalePboCompletionWithMatchingCaptureIdCannotCompleteDifferentContext() {
        val fingerprint = "f".repeat(64)
        val request = TransitionMaskCaptureRequest(
            objectId = "orb", passId = WaterWorldRenderGraph.PassId.BACKGROUND,
            snapshot = WaterWorldDynamicFrameSnapshot.staticZero(),
            maskType = TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
            threshold = 0f, outputPath = File(System.getProperty("java.io.tmpdir"), "pbo-identity.png"),
            captureId = "capture-1", snapshotFingerprint = fingerprint, transitionId = "attempt-1",
            sceneGeneration = 9L, glContextGeneration = 12L, captureSequence = 4L,
        )
        val bridge = TransitionGlCaptureBridge("attempt-1", System.nanoTime() + TimeUnit.SECONDS.toNanos(4), fingerprint)
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        Thread {
            try { bridge.capture(request) } catch (error: Throwable) { failure.set(error) } finally { done.countDown() }
        }.apply { isDaemon = true; start() }
        while (bridge.pendingCount == 0) Thread.yield()

        fun pending(req: TransitionMaskCaptureRequest) = TransitionMaskCaptureResult(
            captureId = req.captureId, objectId = req.objectId, passId = req.passId.wireId,
            maskType = req.maskType.name, status = "READBACK_PENDING", visibilityStatus = "READBACK_PENDING",
            outputPath = req.outputPath.absolutePath, width = req.expectedWidth, height = req.expectedHeight,
            threshold = 0f, confidence = "PENDING", sourceSha256 = null, sourceTextureSha256 = null,
            renderSha256 = null, alphaHistogram = null, nonzeroPixelCount = 0L, coveragePixelCount = 0L,
            coordinateOrigin = "PNG_TOP_LEFT", readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
            colorFormat = "R8", channelCount = 1, channelSemantic = "R8_LINEAR_INTENSITY",
            alphaSemantic = "NO_ALPHA_CHANNEL", maskEncoding = "PNG_GRAY8_LINEAR_INTENSITY_0_255",
            fboComplete = true, glError = "GL_NO_ERROR", detail = null,
            transitionId = req.transitionId, readbackMode = "PBO_FENCE",
        )
        bridge.serviceOne(captureOnGlThread = { pending(it) })
        val staleIdentity = request.captureIdentity.copy(glContextGeneration = 13L)
        val complete = pending(request).copy(status = "READBACK_COMPLETE", captureIdentity = staleIdentity)
        bridge.serviceOne(captureOnGlThread = { pending(it) }, pollReadbacks = {
            listOf(TransitionPboReadbackQueue.Completion(staleIdentity, Result.success(complete)))
        })
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue(failure.get()?.message.orEmpty().contains("stale-capture-identity"))
        assertEquals(9L, request.captureIdentity.sceneGeneration)
        assertEquals(12L, request.captureIdentity.glContextGeneration)
        assertEquals(4L, request.captureIdentity.sequence)
    }

    @Test
    fun prewarmIdentityMatchesPresentedT0ButNeverClaimsItsFrameId() {
        val frame = WaterWorldDynamicFrameSnapshot.staticZero(WaterWorldMotionProfile.defaultProfile())
        val bindings = List(56) { index ->
            TransitionMaskBindingKey(
                objectId = "binding_$index",
                passId = WaterWorldRenderGraph.PassId.BACKGROUND,
                materialName = "test",
                shaderProgram = WaterWorldRenderGraph.ShaderProgramId.OPAQUE,
                meshPath = "mesh_$index.json",
                texturePath = null,
                textureSha256 = null,
                modelMatrix = List(16) { position -> if (position % 5 == 0) 1f else 0f },
                alphaCutoff = 0f,
                sphereClip = false,
                hypothesisStatus = "TEST_IDENTITY",
                sourceColor = listOf(1f, 1f, 1f, 1f),
            )
        }
        val prewarmSnapshot = TransitionSceneSnapshot.create(
            "prewarm", 7L, 11L, null, frame, bindings, floatArrayOf(627f, 627f), 422f, 1254,
        )
        val identity = TransitionPrewarmIdentity.from(prewarmSnapshot, "prewarm-id", "a".repeat(64))
        val presentedSnapshot = TransitionSceneSnapshot.create(
            "attempt", 7L, 11L, 52L, frame.copy(frameId = 52L), bindings, floatArrayOf(627f, 627f), 422f, 1254,
        )

        assertTrue(identity.matches(prewarmSnapshot))
        assertTrue(identity.matches(presentedSnapshot))
        assertTrue(identity.matches(presentedSnapshot, "0".repeat(64)))
        assertFalse(identity.matches(presentedSnapshot, "b".repeat(64)))
        assertTrue(identity.toJson().isNull("presentedFrameId"))
        assertFalse(identity.matches(presentedSnapshot.copy(glContextGeneration = 12L)))
        assertTrue(runCatching {
            TransitionPrewarmIdentity.from(presentedSnapshot, "invalid", "b".repeat(64))
        }.isFailure)
    }

    @Test
    fun capturePipelinePreservesOrderAndBoundsConcurrentReadbacksToTwo() {
        val snapshot = WaterWorldDynamicFrameSnapshot.staticZero()
        val requests = List(6) { index ->
            TransitionMaskCaptureRequest(
                objectId = "orb_$index",
                passId = WaterWorldRenderGraph.PassId.BACKGROUND,
                snapshot = snapshot,
                maskType = TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK,
                threshold = 0f,
                outputPath = File(System.getProperty("java.io.tmpdir"), "capture-$index.png"),
                captureId = "capture-$index",
                expectedWidth = 1254,
                expectedHeight = 1254,
                snapshotFingerprint = "snapshot-test",
                transitionId = "attempt-test",
            )
        }
        val concurrent = AtomicInteger()
        val maxConcurrent = AtomicInteger()
        val firstPairStarted = CountDownLatch(2)
        val pipeline = TransitionMaskCapturePipeline(requests, captureOnReadbackWorker = { request ->
            val active = concurrent.incrementAndGet()
            maxConcurrent.updateAndGet { maxOf(it, active) }
            try {
                if (request.captureId == "capture-0" || request.captureId == "capture-1") {
                    firstPairStarted.countDown()
                    check(firstPairStarted.await(2, TimeUnit.SECONDS)) { "Both bounded workers did not start" }
                }
                TransitionMaskCaptureResult(
                    captureId = request.captureId,
                    objectId = request.objectId,
                    passId = request.passId.wireId,
                    maskType = request.maskType.name,
                    status = "READBACK_COMPLETE",
                    visibilityStatus = "READBACK_COMPLETE",
                    outputPath = request.outputPath.absolutePath,
                    width = request.expectedWidth,
                    height = request.expectedHeight,
                    threshold = request.threshold,
                    confidence = "PENDING_CPU_PROCESSING",
                    sourceSha256 = null,
                    sourceTextureSha256 = null,
                    renderSha256 = null,
                    alphaHistogram = null,
                    nonzeroPixelCount = 0L,
                    coveragePixelCount = 0L,
                    coordinateOrigin = "PNG_TOP_LEFT",
                    readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
                    colorFormat = "R8",
                    channelCount = 1,
                    channelSemantic = "R8_LINEAR_INTENSITY",
                    alphaSemantic = "NO_ALPHA_CHANNEL",
                    maskEncoding = "PNG_GRAY8_LINEAR_INTENSITY_0_255",
                    fboComplete = true,
                    glError = "GL_NO_ERROR",
                    detail = null,
                    transitionId = request.transitionId,
                    readbackMode = "PBO_FENCE",
                )
            } finally {
                concurrent.decrementAndGet()
            }
        })

        try {
            val resultIds = requests.map { pipeline.capture(it).captureId }
            assertEquals(requests.map { it.captureId }, resultIds)
            assertEquals(2, maxConcurrent.get())
            assertTrue(pipeline.maximumOutstandingObserved <= 2)
        } finally {
            pipeline.close()
        }
    }
}
