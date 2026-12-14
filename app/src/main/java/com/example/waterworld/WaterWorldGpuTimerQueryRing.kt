package com.example.waterworld

import android.opengl.GLES30
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/** Nonblocking EXT_disjoint_timer_query ring. All GL calls are confined to the owning GL thread. */
internal class WaterWorldGpuTimerQueryRing private constructor(
    private val queryIds: IntArray,
) {
    data class Sample(val passId: String, val durationNs: Long, val submittedAtNs: Long, val capturedAtNs: Long)

    private data class Slot(
        val queryId: Int,
        var pending: Boolean = false,
        var passId: String = "",
        var submittedAtNs: Long = 0L,
    )

    private val slots = queryIds.map(::Slot)
    private val samples = ArrayDeque<Sample>(MAX_RETAINED_SAMPLES)
    private var activeSlot: Slot? = null
    private var supported = true
    private var queryRingFullCount = 0L
    private var unavailablePollCount = 0L
    private var disjointSampleCount = 0L
    private var resultErrorCount = 0L

    val status: String
        get() = when {
            !supported -> "GPU_TIMER_QUERY_ERROR"
            samples.isEmpty() -> "EXT_DISJOINT_TIMER_QUERY_SUPPORTED_NOT_SAMPLED"
            else -> "EXT_DISJOINT_TIMER_QUERY_SAMPLED"
        }

    fun begin(passId: String) {
        if (!supported || activeSlot != null) return
        poll()
        val slot = slots.firstOrNull { !it.pending } ?: run {
            queryRingFullCount++
            return
        }
        runCatching {
            GLES30.glBeginQuery(GL_TIME_ELAPSED_EXT, slot.queryId)
            checkNoGlError("GPU_TIMER_BEGIN:${passId}")
            slot.passId = passId
            activeSlot = slot
        }.onFailure {
            supported = false
            resultErrorCount++
            activeSlot = null
        }
    }

    fun end() {
        val slot = activeSlot ?: return
        runCatching {
            GLES30.glEndQuery(GL_TIME_ELAPSED_EXT)
            checkNoGlError("GPU_TIMER_END:${slot.passId}")
            slot.submittedAtNs = System.nanoTime()
            slot.pending = true
        }.onFailure {
            supported = false
            resultErrorCount++
            slot.pending = false
        }.also { activeSlot = null }
    }

    /** Checks availability only; this path never waits for a pending GPU query. */
    fun poll() {
        if (!supported || activeSlot != null) return
        val disjoint = IntArray(1)
        runCatching {
            GLES30.glGetIntegerv(GL_GPU_DISJOINT_EXT, disjoint, 0)
            checkNoGlError("GPU_TIMER_DISJOINT_POLL")
            slots.filter { it.pending }.forEach { slot ->
                val available = IntArray(1)
                GLES30.glGetQueryObjectuiv(slot.queryId, GLES30.GL_QUERY_RESULT_AVAILABLE, available, 0)
                checkNoGlError("GPU_TIMER_AVAILABILITY:${slot.passId}")
                if (available[0] == GLES30.GL_FALSE) {
                    unavailablePollCount++
                    return@forEach
                }
                if (disjoint[0] != 0) {
                    disjointSampleCount++
                } else {
                    val result = IntArray(1)
                    GLES30.glGetQueryObjectuiv(slot.queryId, GLES30.GL_QUERY_RESULT, result, 0)
                    checkNoGlError("GPU_TIMER_RESULT:${slot.passId}")
                    val nanos = result[0].toLong() and UINT32_MASK
                    samples.addLast(Sample(slot.passId, nanos, slot.submittedAtNs, System.nanoTime()))
                    while (samples.size > MAX_RETAINED_SAMPLES) samples.removeFirst()
                }
                slot.pending = false
                slot.passId = ""
                slot.submittedAtNs = 0L
            }
        }.onFailure {
            supported = false
            resultErrorCount++
        }
    }

    fun metricsJson(): JSONObject {
        val byPass = JSONObject()
        val rawSamples = JSONArray()
        for (passId in samples.map { it.passId }.distinct()) {
            val durations = samples.filter { it.passId == passId }.map { it.durationNs }.sorted()
            byPass.put(passId, JSONObject()
                .put("sampleCount", durations.size)
                .put("p50Ns", percentile(durations, 0.50))
                .put("p95Ns", percentile(durations, 0.95))
                .put("maxNs", durations.maxOrNull() ?: 0L)
                .put("source", "GL_EXT_disjoint_timer_query GL_TIME_ELAPSED_EXT"))
        }
        samples.forEach { sample ->
            rawSamples.put(JSONObject()
                .put("passId", sample.passId)
                .put("durationNs", sample.durationNs)
                .put("querySubmittedAtMonotonicNs", sample.submittedAtNs)
                .put("capturedAtMonotonicNs", sample.capturedAtNs)
                .put("source", "GL_EXT_disjoint_timer_query"))
        }
        return JSONObject()
            .put("status", status)
            .put("measurementUnit", "nanoseconds")
            .put("sampleCount", samples.size)
            .put("pendingQueryCount", slots.count { it.pending })
            .put("activeQuery", activeSlot != null)
            .put("queryRingFullCount", queryRingFullCount)
            .put("unavailablePollCount", unavailablePollCount)
            .put("disjointSampleCount", disjointSampleCount)
            .put("queryErrorCount", resultErrorCount)
            .put("cpuTimingSubstituted", false)
            .put("perPass", byPass)
            .put("samples", rawSamples)
    }

    fun metricsCsv(): String = buildString {
        append("pass_id,duration_ns,query_submitted_at_monotonic_ns,captured_at_monotonic_ns,source\n")
        samples.forEach { sample ->
            append(sample.passId).append(',').append(sample.durationNs).append(',')
                .append(sample.submittedAtNs).append(',').append(sample.capturedAtNs).append(",GL_EXT_disjoint_timer_query\n")
        }
    }

    fun release() {
        if (activeSlot != null) runCatching { GLES30.glEndQuery(GL_TIME_ELAPSED_EXT) }
        activeSlot = null
        if (supported) runCatching { GLES30.glDeleteQueries(queryIds.size, queryIds, 0) }
        slots.forEach { it.pending = false }
    }

    fun contextLost() {
        activeSlot = null
        supported = false
        slots.forEach { it.pending = false }
    }

    private fun checkNoGlError(operation: String) {
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) { "$operation:GL_ERROR_0x${error.toString(16)}" }
    }

    private fun percentile(values: List<Long>, fraction: Double): Long =
        values.getOrNull(((values.size - 1) * fraction).toInt().coerceIn(0, (values.size - 1).coerceAtLeast(0))) ?: 0L

    companion object {
        private const val GL_TIME_ELAPSED_EXT = 0x88BF
        private const val GL_GPU_DISJOINT_EXT = 0x8FBB
        private const val UINT32_MASK = 0xffff_ffffL
        private const val QUERY_RING_SIZE = 64
        private const val MAX_RETAINED_SAMPLES = 1_024

        fun createIfSupported(): WaterWorldGpuTimerQueryRing? {
            val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
            if (!extensions.contains("GL_EXT_disjoint_timer_query")) return null
            val ids = IntArray(QUERY_RING_SIZE)
            GLES30.glGenQueries(ids.size, ids, 0)
            val error = GLES30.glGetError()
            if (error != GLES30.GL_NO_ERROR || ids.any { it == 0 }) {
                if (ids.any { it != 0 }) GLES30.glDeleteQueries(ids.size, ids, 0)
                return null
            }
            return WaterWorldGpuTimerQueryRing(ids)
        }
    }
}
