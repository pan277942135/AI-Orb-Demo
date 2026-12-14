package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.BuildConfig
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import com.example.waterworld.WaterWorldR1_4Diagnostics
import java.nio.ByteBuffer
import java.util.ArrayDeque
import org.json.JSONObject

internal data class TransitionCaptureIdentity(
    val captureId: String,
    val sessionId: String,
    val sceneGeneration: Long,
    val glContextGeneration: Long,
    val snapshotFingerprint: String,
    val sequence: Long,
) {
    init {
        require(captureId.isNotBlank() && sessionId.isNotBlank())
        require(sceneGeneration >= 0L && glContextGeneration >= 0L && sequence >= 0L)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("captureId", captureId)
        .put("sessionId", sessionId)
        .put("sceneGeneration", sceneGeneration)
        .put("glContextGeneration", glContextGeneration)
        .put("snapshotFingerprint", snapshotFingerprint)
        .put("sequence", sequence)
}

internal enum class TransitionPboFenceWait { TIMEOUT, FAILED, SIGNALED }

/** Device-free seam for exercising the same production PBO queue on Robolectric. */
internal interface TransitionPboGlApi {
    fun genBuffer(): Int
    fun bindPixelPackBuffer(id: Int)
    fun allocatePixelPackBuffer(byteCount: Int)
    fun readPixels(width: Int, height: Int, format: Int)
    fun getError(): Int
    fun fenceSync(): Long
    fun flush()
    fun currentPixelPackBuffer(): Int
    fun waitFence(fence: Long): TransitionPboFenceWait
    fun mapPixelPackBuffer(byteCount: Int): ByteBuffer?
    fun unmapPixelPackBuffer(): Boolean
    fun deleteFence(fence: Long)
    fun deleteBuffer(id: Int)
}

private object AndroidTransitionPboGlApi : TransitionPboGlApi {
    override fun genBuffer(): Int = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
    override fun bindPixelPackBuffer(id: Int) = GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, id)
    override fun allocatePixelPackBuffer(byteCount: Int) =
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, byteCount, null, GLES30.GL_STREAM_READ)
    override fun readPixels(width: Int, height: Int, format: Int) =
        GLES30.glReadPixels(0, 0, width, height, format, GLES30.GL_UNSIGNED_BYTE, 0)
    override fun getError(): Int = GLES30.glGetError()
    override fun fenceSync(): Long = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
    override fun flush() = GLES30.glFlush()
    override fun currentPixelPackBuffer(): Int = IntArray(1).also {
        GLES30.glGetIntegerv(GLES30.GL_PIXEL_PACK_BUFFER_BINDING, it, 0)
    }[0]
    override fun waitFence(fence: Long): TransitionPboFenceWait = when (GLES30.glClientWaitSync(fence, 0, 0L)) {
        GLES30.GL_TIMEOUT_EXPIRED -> TransitionPboFenceWait.TIMEOUT
        GLES30.GL_WAIT_FAILED -> TransitionPboFenceWait.FAILED
        GLES30.GL_ALREADY_SIGNALED, GLES30.GL_CONDITION_SATISFIED -> TransitionPboFenceWait.SIGNALED
        else -> TransitionPboFenceWait.FAILED
    }
    override fun mapPixelPackBuffer(byteCount: Int): ByteBuffer? = GLES30.glMapBufferRange(
        GLES30.GL_PIXEL_PACK_BUFFER, 0, byteCount, GLES30.GL_MAP_READ_BIT,
    ) as? ByteBuffer
    override fun unmapPixelPackBuffer(): Boolean = GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
    override fun deleteFence(fence: Long) = GLES30.glDeleteSync(fence)
    override fun deleteBuffer(id: Int) = GLES30.glDeleteBuffers(1, intArrayOf(id), 0)
}

/** Two reusable GLES3 pixel-pack buffers. All methods are GL-thread-only and never wait. */
internal class TransitionPboReadbackQueue(
    private val slotCount: Int = MAX_IN_FLIGHT,
    private val gl: TransitionPboGlApi = AndroidTransitionPboGlApi,
) {
    data class Completion(val identity: TransitionCaptureIdentity, val result: Result<TransitionMaskCaptureResult>) {
        val captureId: String get() = identity.captureId
    }

    private data class Slot(
        val slotId: Int,
        var pbo: Int = 0,
        var fence: Long = 0L,
        var request: TransitionMaskCaptureRequest? = null,
        var identity: TransitionCaptureIdentity? = null,
        var width: Int = 0,
        var height: Int = 0,
        var channels: Int = 0,
        var format: Int = 0,
        var sourceSha256: String? = null,
        var sourceTextureSha256: String? = null,
        var capacityBytes: Int = 0,
        var byteCount: Int = 0,
        var fenceSubmitNs: Long = 0L,
        var poisoned: Boolean = false,
        var fencePendingReported: Boolean = false,
        var submittedCount: Int = 0,
        var completedCount: Int = 0,
        var failedCount: Int = 0,
    )

    private val slots = Array(slotCount) { Slot(slotId = it) }
    private var completedCount = 0
    private var failedCount = 0
    private var maxInFlightObserved = 0
    private var totalFenceWaitNs = 0L
    private var totalMapCopyNs = 0L
    private var allocatedBytes = 0L
    private val fenceLatencySamplesNs = ArrayDeque<Long>(MAX_FENCE_LATENCY_SAMPLES)
    private val runtimeEvents = ArrayDeque<JSONObject>(MAX_RUNTIME_EVENTS)
    private var totalFenceLatencyNs = 0L
    private var maxFenceLatencyNs = 0L
    private var slotUnavailableCount = 0L

    init { require(slotCount in 1..MAX_IN_FLIGHT) }

    val inFlightCount: Int get() = slots.count { it.fence != 0L }
    val completedReadbacks: Int get() = completedCount
    val failedReadbacks: Int get() = failedCount
    val maxObservedInFlight: Int get() = maxInFlightObserved
    val pboAllocatedBytes: Long get() = allocatedBytes

    fun submit(
        request: TransitionMaskCaptureRequest,
        width: Int,
        height: Int,
        channels: Int,
        format: Int,
        sourceSha256: String?,
        sourceTextureSha256: String?,
    ): Boolean {
        check(Thread.currentThread().name.contains("GL", ignoreCase = true) || EGLThreadGuard.isCurrentThread()) {
            "PBO_SUBMIT_MUST_RUN_ON_GL_THREAD"
        }
        val slot = slots.firstOrNull { it.fence == 0L && !it.poisoned } ?: run {
            slotUnavailableCount++
            return false
        }
        val submitStartedNs = System.nanoTime()
        val submitTrace = WaterWorldR1_4Diagnostics.begin(
            "A22_PBO_SUBMIT",
            JSONObject().put("captureId", request.captureId).put("width", width).put("height", height)
                .put("channels", channels),
        )
        var readIssued = false
        try {
            val byteCount = Math.multiplyExact(Math.multiplyExact(width, height), channels)
            if (slot.pbo == 0) {
                slot.pbo = gl.genBuffer()
                check(slot.pbo != 0) { "PBO_ALLOC_FAILED:${request.captureId}" }
            }
            gl.bindPixelPackBuffer(slot.pbo)
            if (slot.capacityBytes < byteCount) {
                gl.allocatePixelPackBuffer(byteCount)
                check(gl.getError() == GLES30.GL_NO_ERROR) { "PBO_ALLOC_FAILED:${request.captureId}" }
                slot.capacityBytes = byteCount
            }
            gl.readPixels(width, height, format)
            readIssued = true
            val error = gl.getError()
            check(error == GLES30.GL_NO_ERROR) { "GPU_READBACK_FAILED:${request.captureId}:0x${error.toString(16)}" }
            val fence = gl.fenceSync()
            check(fence != 0L) { "GPU_READBACK_FAILED:FENCE_CREATE:${request.captureId}" }
            slot.fence = fence
            slot.request = request
            slot.identity = request.captureIdentity
            slot.width = width
            slot.height = height
            slot.channels = channels
            slot.format = format
            slot.sourceSha256 = sourceSha256
            slot.sourceTextureSha256 = sourceTextureSha256
            slot.byteCount = byteCount
            slot.submittedCount++
            gl.flush()
            slot.fenceSubmitNs = System.nanoTime()
            val submitDurationNs = (System.nanoTime() - submitStartedNs).coerceAtLeast(0L)
            if (request.maskRenderStartNs > 0L && request.maskRenderEndNs >= request.maskRenderStartNs) {
                recordEvent("MASK_RENDER_COMPLETE", checkNotNull(slot.identity), request.maskRenderEndNs, mapOf(
                    "startNs" to request.maskRenderStartNs,
                    "durationNs" to (request.maskRenderEndNs - request.maskRenderStartNs).coerceAtLeast(0L),
                    "pboSlotId" to slot.slotId,
                ))
            }
            recordEvent("CAPTURE_SUBMITTED", checkNotNull(slot.identity), slot.fenceSubmitNs, mapOf(
                "pboSlotId" to slot.slotId,
                "pboBufferId" to slot.pbo,
                "byteCount" to byteCount,
                "width" to width,
                "height" to height,
                "pboSubmitDurationNs" to submitDurationNs,
            ))
            allocatedBytes = slots.sumOf { it.capacityBytes.toLong() }
            maxInFlightObserved = maxOf(maxInFlightObserved, inFlightCount)
            WaterWorldR1_4Diagnostics.end(submitTrace, details = JSONObject().put("fenceCreated", true))
            return true
        } catch (error: Throwable) {
            WaterWorldR1_4Diagnostics.end(submitTrace, failure = error)
            if (readIssued) slot.poisoned = true
            allocatedBytes = slots.sumOf { it.capacityBytes.toLong() }
            throw error
        } finally {
            gl.bindPixelPackBuffer(0)
        }
    }

    /** Polls fences with timeout zero and maps only already-signaled buffers. */
    fun poll(): List<Completion> {
        check(Thread.currentThread().name.contains("GL", ignoreCase = true) || EGLThreadGuard.isCurrentThread()) {
            "PBO_POLL_MUST_RUN_ON_GL_THREAD"
        }
        val completed = ArrayList<Completion>(slotCount)
        val previousPackBuffer = gl.currentPixelPackBuffer()
        try {
        for (slot in slots) {
            val request = slot.request ?: continue
            val fenceWaitStartedNs = System.nanoTime()
            val fenceTrace = WaterWorldR1_4Diagnostics.begin(
                "A23_GPU_FENCE_WAIT",
                JSONObject().put("captureId", request.captureId),
            )
            val wait = try {
                gl.waitFence(slot.fence).also { result ->
                    WaterWorldR1_4Diagnostics.end(fenceTrace, outcome = result.name)
                }
            } catch (failure: Throwable) {
                WaterWorldR1_4Diagnostics.end(fenceTrace, failure = failure)
                throw failure
            }
            totalFenceWaitNs += (System.nanoTime() - fenceWaitStartedNs).coerceAtLeast(0L)
            if (wait == TransitionPboFenceWait.TIMEOUT) {
                if (!slot.fencePendingReported) {
                    recordEvent("FENCE_PENDING", checkNotNull(slot.identity), System.nanoTime(), mapOf("pboSlotId" to slot.slotId))
                    slot.fencePendingReported = true
                }
                continue
            }
            if (wait == TransitionPboFenceWait.SIGNALED) {
                WaterWorldR1_4Diagnostics.event(
                    "A23_GPU_FENCE_SIGNAL",
                    details = JSONObject().put("captureId", request.captureId)
                        .put("fenceLatencyNs", (System.nanoTime() - slot.fenceSubmitNs).coerceAtLeast(0L)),
                )
                val latencyNs = (System.nanoTime() - slot.fenceSubmitNs).coerceAtLeast(0L)
                if (fenceLatencySamplesNs.size == MAX_FENCE_LATENCY_SAMPLES) fenceLatencySamplesNs.removeFirst()
                fenceLatencySamplesNs.addLast(latencyNs)
                totalFenceLatencyNs += latencyNs
                maxFenceLatencyNs = maxOf(maxFenceLatencyNs, latencyNs)
                recordEvent("READBACK_COMPLETE", checkNotNull(slot.identity), System.nanoTime(), mapOf("fenceLatencyNs" to latencyNs, "pboSlotId" to slot.slotId))
            }
            if (wait == TransitionPboFenceWait.FAILED) {
                failedCount++
                slot.failedCount++
                recordEvent("CAPTURE_FAILED", checkNotNull(slot.identity), System.nanoTime(), mapOf("failure" to "FENCE_WAIT", "pboSlotId" to slot.slotId))
                completed += Completion(checkNotNull(slot.identity), Result.failure(IllegalStateException("GPU_READBACK_FAILED:FENCE_WAIT:${request.captureId}")))
                slot.poisoned = true
                clearSlot(slot, deleteSync = true)
                continue
            }
            val copyStartedNs = System.nanoTime()
            val readbackTrace = WaterWorldR1_4Diagnostics.begin(
                "A24_GPU_READBACK_COMPLETE",
                JSONObject().put("captureId", request.captureId).put("byteCount", slot.byteCount),
            )
            var mappedBuffer: ByteBuffer? = null
            var unmapFailed = false
            try {
                gl.bindPixelPackBuffer(slot.pbo)
                val mapped = gl.mapPixelPackBuffer(slot.byteCount)
                    ?: error("GPU_READBACK_FAILED:MAP_NULL:${request.captureId}")
                mappedBuffer = mapped
                val pixels = ByteArray(slot.byteCount)
                mapped.position(0)
                mapped.get(pixels)
                check(gl.unmapPixelPackBuffer()) { "GPU_READBACK_FAILED:UNMAP:${request.captureId}" }
                mappedBuffer = null
                val channelSemantic = if (slot.channels == 1) "R8_LINEAR_INTENSITY" else "RGBA8_LINEAR_LUMINANCE_REC709"
                val result = TransitionMaskCaptureResult(
                    captureId = request.captureId,
                    objectId = request.objectId,
                    passId = request.passId.wireId,
                    maskType = request.maskType.name,
                    status = "READBACK_COMPLETE",
                    visibilityStatus = "READBACK_COMPLETE",
                    outputPath = request.outputPath.absolutePath,
                    width = slot.width,
                    height = slot.height,
                    threshold = request.threshold,
                    confidence = "PENDING_CPU_PROCESSING",
                    sourceSha256 = slot.sourceSha256,
                    sourceTextureSha256 = slot.sourceTextureSha256,
                    renderSha256 = null,
                    alphaHistogram = null,
                    nonzeroPixelCount = 0L,
                    coveragePixelCount = 0L,
                    coordinateOrigin = "PNG_TOP_LEFT",
                    readbackOrigin = "OPENGL_BOTTOM_LEFT_ROWS_FLIPPED",
                    colorFormat = if (slot.channels == 1) "R8" else "RGBA8",
                    channelCount = slot.channels,
                    channelSemantic = channelSemantic,
                    alphaSemantic = if (slot.channels == 1) "NO_ALPHA_CHANNEL" else "GLSL_ALPHA_ONE_CLEAR_ZERO_NOT_ENCODED",
                    maskEncoding = "PNG_GRAY8_LINEAR_INTENSITY_0_255",
                    fboComplete = true,
                    glError = "GL_NO_ERROR",
                    detail = null,
                    rawReadbackBottomUp = pixels,
                    readbackChannels = slot.channels,
                    transitionId = request.transitionId,
                    readbackMode = "PBO_FENCE",
                    captureIdentity = checkNotNull(slot.identity),
                )
                completedCount++
                slot.completedCount++
                completed += Completion(checkNotNull(slot.identity), Result.success(result))
                recordEvent("PBO_MAP_COMPLETE", checkNotNull(slot.identity), System.nanoTime(), mapOf(
                    "pboSlotId" to slot.slotId,
                    "pboBufferId" to slot.pbo,
                    "byteCount" to slot.byteCount,
                    "mapAndCopyCpuDurationNs" to (System.nanoTime() - copyStartedNs).coerceAtLeast(0L),
                    "status" to "READBACK_COMPLETE",
                ))
                WaterWorldR1_4Diagnostics.end(
                    readbackTrace,
                    details = JSONObject().put("readbackMode", "PBO_FENCE")
                        .put("sourceTextureId", request.gpuCaptureMetadata?.sourceTextureId ?: 0),
                )
                WaterWorldR1_4Diagnostics.event(
                    "A24_GPU_READBACK_COMPLETE",
                    details = JSONObject().put("captureId", request.captureId).put("byteCount", slot.byteCount),
                )
            } catch (error: Throwable) {
                WaterWorldR1_4Diagnostics.end(readbackTrace, failure = error)
                WaterWorldR1_4Diagnostics.event(
                    "A24_GPU_READBACK_FAILED",
                    details = JSONObject().put("captureId", request.captureId)
                        .put("failure", error.message ?: error.javaClass.simpleName),
                )
                failedCount++
                slot.failedCount++
                recordEvent("PBO_MAP_FAILED", checkNotNull(slot.identity), System.nanoTime(), mapOf(
                    "pboSlotId" to slot.slotId,
                    "pboBufferId" to slot.pbo,
                    "byteCount" to slot.byteCount,
                    "mapAndCopyCpuDurationNs" to (System.nanoTime() - copyStartedNs).coerceAtLeast(0L),
                    "failure" to (error.message ?: error.javaClass.simpleName),
                ))
                recordEvent("CAPTURE_FAILED", checkNotNull(slot.identity), System.nanoTime(), mapOf("failure" to (error.message ?: error.javaClass.simpleName), "pboSlotId" to slot.slotId))
                completed += Completion(checkNotNull(slot.identity), Result.failure(error))
            } finally {
                if (mappedBuffer != null) {
                    unmapFailed = !runCatching { gl.unmapPixelPackBuffer() }.getOrDefault(false)
                }
                totalMapCopyNs += (System.nanoTime() - copyStartedNs).coerceAtLeast(0L)
                clearSlot(slot, deleteSync = true)
                if (unmapFailed) slot.poisoned = true
            }
        }
        } finally {
            gl.bindPixelPackBuffer(previousPackBuffer)
        }
        return completed
    }

    /** Context-loss path: abandon object names without issuing GL calls in the new context. */
    fun abandonContext() {
        slots.forEach { slot ->
            slot.pbo = 0
            slot.fence = 0L
            slot.request = null
            slot.identity = null
            slot.capacityBytes = 0
            slot.poisoned = false
            slot.byteCount = 0
            slot.width = 0
            slot.height = 0
            slot.channels = 0
            slot.format = 0
            slot.sourceSha256 = null
            slot.sourceTextureSha256 = null
            slot.fenceSubmitNs = 0L
            slot.fencePendingReported = false
        }
        allocatedBytes = 0L
    }

    fun release() {
        slots.forEach { slot ->
            if (slot.fence != 0L) gl.deleteFence(slot.fence)
            if (slot.pbo != 0) gl.deleteBuffer(slot.pbo)
            slot.fence = 0L
            slot.pbo = 0
            slot.request = null
            slot.identity = null
            slot.capacityBytes = 0
            slot.poisoned = false
            slot.byteCount = 0
            slot.width = 0
            slot.height = 0
            slot.channels = 0
            slot.format = 0
            slot.sourceSha256 = null
            slot.sourceTextureSha256 = null
            slot.fenceSubmitNs = 0L
            slot.fencePendingReported = false
        }
        allocatedBytes = 0L
    }

    fun metricsJson(): org.json.JSONObject {
        val sorted = fenceLatencySamplesNs.sorted()
        fun percentile(p: Double): Long? = sorted.getOrNull(
            ((kotlin.math.ceil(sorted.size * p).toInt() - 1).coerceAtLeast(0)),
        )
        return org.json.JSONObject()
        .put("readbackMode", "PBO_FENCE")
        .put("pboSlotCount", slotCount)
        .put("maxInFlightReadbacks", maxInFlightObserved)
        .put("inFlightReadbacks", inFlightCount)
        .put("completedReadbacks", completedCount)
        .put("failedReadbacks", failedCount)
        .put("pboAllocatedBytes", allocatedBytes)
        .put("fencePollMode", "NON_BLOCKING_TIMEOUT_ZERO")
        .put("glFinishUsed", false)
        .put("fencePollCpuNs", totalFenceWaitNs)
        .put("mapAndCopyCpuNs", totalMapCopyNs)
        .put("fenceLatencySampleCount", sorted.size)
        .put("fenceLatencyMeanNs", if (sorted.isEmpty()) org.json.JSONObject.NULL else totalFenceLatencyNs / sorted.size)
        .put("fenceLatencyP50Ns", percentile(0.50) ?: org.json.JSONObject.NULL)
        .put("fenceLatencyP95Ns", percentile(0.95) ?: org.json.JSONObject.NULL)
        .put("fenceLatencyMaxNs", if (sorted.isEmpty()) org.json.JSONObject.NULL else maxFenceLatencyNs)
            .put("slotUnavailableCount", slotUnavailableCount)
            .put("pboSlots", org.json.JSONArray().also { slotRows ->
                slots.forEach { slot ->
                    slotRows.put(org.json.JSONObject()
                        .put("slotId", slot.slotId)
                        .put("bufferId", if (slot.pbo > 0) slot.pbo else org.json.JSONObject.NULL)
                        .put("capacityBytes", slot.capacityBytes)
                        .put("inFlight", slot.fence != 0L)
                        .put("captureId", slot.identity?.captureId ?: org.json.JSONObject.NULL)
                        .put("fence", if (slot.fence != 0L) slot.fence else org.json.JSONObject.NULL)
                        .put("submittedCount", slot.submittedCount)
                        .put("completedCount", slot.completedCount)
                        .put("failedCount", slot.failedCount)
                        .put("poisoned", slot.poisoned))
                }
            })
        .put("runtimeEvents", org.json.JSONArray().also { events -> runtimeEvents.forEach(events::put) })
    }

    private fun recordEvent(
        name: String,
        identity: TransitionCaptureIdentity,
        monotonicNs: Long,
        details: Map<String, Any> = emptyMap(),
    ) {
        if (runtimeEvents.size == MAX_RUNTIME_EVENTS) runtimeEvents.removeFirst()
        val event = JSONObject()
            .put("event", name)
            .put("timestampMonotonicNs", monotonicNs)
            .put("timestampEpochMs", System.currentTimeMillis())
            .put("attemptOrPrewarmId", identity.sessionId)
            .put("captureId", identity.captureId)
            .put("sceneGeneration", identity.sceneGeneration)
            .put("glContextGeneration", identity.glContextGeneration)
            .put("snapshotFingerprint", identity.snapshotFingerprint)
            .put("captureSequence", identity.sequence)
            .put("buildRevision", BuildConfig.BUILD_REVISION)
        details.forEach(event::put)
        runtimeEvents.addLast(event)
    }

    private fun clearSlot(slot: Slot, deleteSync: Boolean) {
        if (deleteSync && slot.fence != 0L) gl.deleteFence(slot.fence)
        slot.fence = 0L
        slot.request = null
        slot.identity = null
        slot.width = 0
        slot.height = 0
        slot.channels = 0
        slot.format = 0
        slot.sourceSha256 = null
        slot.sourceTextureSha256 = null
        slot.fenceSubmitNs = 0L
        slot.fencePendingReported = false
    }

    private object EGLThreadGuard {
        fun isCurrentThread(): Boolean = try {
            android.opengl.EGL14.eglGetCurrentContext() != android.opengl.EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) { false }
    }

    companion object {
        const val MAX_IN_FLIGHT = 2
        private const val MAX_FENCE_LATENCY_SAMPLES = 512
        private const val MAX_RUNTIME_EVENTS = 512
    }
}
