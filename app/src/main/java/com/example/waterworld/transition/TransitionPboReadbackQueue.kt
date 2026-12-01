package com.example.waterworld.transition

import android.opengl.GLES30
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import java.nio.ByteBuffer

/** Two reusable GLES3 pixel-pack buffers. All methods are GL-thread-only and never wait. */
internal class TransitionPboReadbackQueue(private val slotCount: Int = MAX_IN_FLIGHT) {
    data class Completion(val captureId: String, val result: Result<TransitionMaskCaptureResult>)

    private data class Slot(
        var pbo: Int = 0,
        var fence: Long = 0L,
        var request: TransitionMaskCaptureRequest? = null,
        var width: Int = 0,
        var height: Int = 0,
        var channels: Int = 0,
        var format: Int = 0,
        var sourceSha256: String? = null,
        var sourceTextureSha256: String? = null,
        var capacityBytes: Int = 0,
        var byteCount: Int = 0,
        var fenceSubmitNs: Long = 0L,
    )

    private val slots = Array(slotCount) { Slot() }
    private var completedCount = 0
    private var failedCount = 0
    private var maxInFlightObserved = 0
    private var totalFenceWaitNs = 0L
    private var totalMapCopyNs = 0L
    private var allocatedBytes = 0L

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
        val slot = slots.firstOrNull { it.fence == 0L } ?: return false
        require(width > 0 && height > 0 && channels in 1..4)
        val byteCount = Math.multiplyExact(Math.multiplyExact(width, height), channels)
        if (slot.pbo == 0) {
            val ids = IntArray(1)
            GLES30.glGenBuffers(1, ids, 0)
            check(ids[0] != 0) { "PBO_ALLOC_FAILED:${request.captureId}" }
            slot.pbo = ids[0]
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, slot.pbo)
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, byteCount, null, GLES30.GL_STREAM_READ)
        GLES30.glReadPixels(0, 0, width, height, format, GLES30.GL_UNSIGNED_BYTE, 0)
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) { "GPU_READBACK_FAILED:${request.captureId}:0x${error.toString(16)}" }
        val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        check(fence != 0L) { "GPU_READBACK_FAILED:FENCE_CREATE:${request.captureId}" }
        slot.fence = fence
        slot.request = request
        slot.width = width
        slot.height = height
        slot.channels = channels
        slot.format = format
        slot.sourceSha256 = sourceSha256
        slot.sourceTextureSha256 = sourceTextureSha256
        slot.capacityBytes = byteCount
        slot.byteCount = byteCount
        slot.fenceSubmitNs = System.nanoTime()
        allocatedBytes = slots.sumOf { it.capacityBytes.toLong() }
        maxInFlightObserved = maxOf(maxInFlightObserved, inFlightCount)
        return true
    }

    /** Polls fences with timeout zero and maps only already-signaled buffers. */
    fun poll(): List<Completion> {
        check(Thread.currentThread().name.contains("GL", ignoreCase = true) || EGLThreadGuard.isCurrentThread()) {
            "PBO_POLL_MUST_RUN_ON_GL_THREAD"
        }
        val completed = ArrayList<Completion>(slotCount)
        for (slot in slots) {
            val request = slot.request ?: continue
            val fenceWaitStartedNs = System.nanoTime()
            val wait = GLES30.glClientWaitSync(slot.fence, 0, 0L)
            totalFenceWaitNs += (System.nanoTime() - fenceWaitStartedNs).coerceAtLeast(0L)
            if (wait == GLES30.GL_TIMEOUT_EXPIRED) continue
            if (wait == GLES30.GL_WAIT_FAILED) {
                failedCount++
                completed += Completion(request.captureId, Result.failure(IllegalStateException("GPU_READBACK_FAILED:FENCE_WAIT:${request.captureId}")))
                clearSlot(slot, deleteSync = true)
                continue
            }
            val copyStartedNs = System.nanoTime()
            try {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, slot.pbo)
                val mapped = GLES30.glMapBufferRange(
                    GLES30.GL_PIXEL_PACK_BUFFER,
                    0,
                    slot.byteCount,
                    GLES30.GL_MAP_READ_BIT,
                ) as? ByteBuffer ?: error("GPU_READBACK_FAILED:MAP_NULL:${request.captureId}")
                val pixels = ByteArray(slot.byteCount)
                mapped.position(0)
                mapped.get(pixels)
                check(GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)) { "GPU_READBACK_FAILED:UNMAP:${request.captureId}" }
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
                )
                completedCount++
                completed += Completion(request.captureId, Result.success(result))
            } catch (error: Throwable) {
                failedCount++
                completed += Completion(request.captureId, Result.failure(error))
            } finally {
                totalMapCopyNs += (System.nanoTime() - copyStartedNs).coerceAtLeast(0L)
                clearSlot(slot, deleteSync = true)
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            }
        }
        return completed
    }

    /** Context-loss path: abandon object names without issuing GL calls in the new context. */
    fun abandonContext() {
        slots.forEach { slot ->
            slot.pbo = 0
            slot.fence = 0L
            slot.request = null
            slot.capacityBytes = 0
            slot.byteCount = 0
        }
        allocatedBytes = 0L
    }

    fun release() {
        slots.forEach { slot ->
            if (slot.fence != 0L) GLES30.glDeleteSync(slot.fence)
            if (slot.pbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(slot.pbo), 0)
            slot.fence = 0L
            slot.pbo = 0
            slot.request = null
            slot.capacityBytes = 0
            slot.byteCount = 0
        }
        allocatedBytes = 0L
    }

    fun metricsJson() = org.json.JSONObject()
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

    private fun clearSlot(slot: Slot, deleteSync: Boolean) {
        if (deleteSync && slot.fence != 0L) GLES30.glDeleteSync(slot.fence)
        slot.fence = 0L
        slot.request = null
        slot.width = 0
        slot.height = 0
        slot.channels = 0
        slot.format = 0
        slot.sourceSha256 = null
        slot.sourceTextureSha256 = null
        slot.fenceSubmitNs = 0L
    }

    private object EGLThreadGuard {
        fun isCurrentThread(): Boolean = try {
            android.opengl.EGL14.eglGetCurrentContext() != android.opengl.EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) { false }
    }

    companion object {
        const val MAX_IN_FLIGHT = 2
    }
}
