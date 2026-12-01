package com.example.waterworld.transition

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/** Bounded, attempt-scoped event and frame interval collector. It performs no disk I/O. */
internal class TransitionRuntimeDiagnostics(
    private val attemptId: String,
    private val attemptGeneration: Long,
    private val prewarmId: String,
    private val sceneGeneration: Long,
    private val glContextGeneration: Long,
    private val snapshotFingerprint: String,
    private val buildRevision: String,
    private val attemptStartedNs: Long,
) {
    private val events = ArrayDeque<JSONObject>(MAX_EVENTS)
    private val frameIntervalsNs = ArrayDeque<Long>(MAX_FRAME_INTERVALS)
    private var lastFrameNs = 0L

    @Synchronized
    fun record(event: String, atNs: Long = System.nanoTime(), details: Map<String, Any?> = emptyMap()) {
        require(event.isNotBlank())
        if (events.size == MAX_EVENTS) events.removeFirst()
        val ageMs = ((System.nanoTime() - atNs).coerceAtLeast(0L) / 1_000_000L)
        val row = JSONObject()
            .put("event", event)
            .put("timestampMonotonicNs", atNs)
            .put("timestampEpochMs", (System.currentTimeMillis() - ageMs).coerceAtLeast(0L))
            .put("elapsedFromClickMs", ((atNs - attemptStartedNs).coerceAtLeast(0L) / 1_000_000.0))
            .put("attemptId", attemptId)
            .put("attemptGeneration", attemptGeneration)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .put("snapshotFingerprint", snapshotFingerprint)
            .put("buildRevision", buildRevision)
        details.forEach { (key, value) -> row.put(key, value ?: JSONObject.NULL) }
        events.addLast(row)
    }

    @Synchronized
    fun recordPresentedFrame(atNs: Long, elapsedMs: Float, frameId: Long) {
        if (lastFrameNs > 0L) {
            val interval = (atNs - lastFrameNs).coerceAtLeast(0L)
            if (frameIntervalsNs.size == MAX_FRAME_INTERVALS) frameIntervalsNs.removeFirst()
            frameIntervalsNs.addLast(interval)
        }
        lastFrameNs = atNs
        record("FRAME_PRESENT_CONFIRMED", atNs, mapOf("elapsedMs" to elapsedMs.toDouble(), "presentedFrameId" to frameId))
    }

    @Synchronized
    fun toJson(): JSONObject {
        val sortedMs = frameIntervalsNs.map { it / 1_000_000.0 }.sorted()
        fun percentile(p: Double): Double? = sortedMs.getOrNull(
            (kotlin.math.ceil(sortedMs.size * p).toInt() - 1).coerceAtLeast(0),
        )
        return JSONObject()
            .put("schemaVersion", 1)
            .put("attemptId", attemptId)
            .put("attemptGeneration", attemptGeneration)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .put("snapshotFingerprint", snapshotFingerprint)
            .put("buildRevision", buildRevision)
            .put("maxRetainedEvents", MAX_EVENTS)
            .put("events", JSONArray().also { array -> events.sortedBy { it.optLong("timestampMonotonicNs") }.forEach(array::put) })
            .put("frameIntervalsMs", JSONObject()
                .put("sampleCount", sortedMs.size)
                .put("p50", percentile(0.50) ?: JSONObject.NULL)
                .put("p95", percentile(0.95) ?: JSONObject.NULL)
                .put("max", sortedMs.maxOrNull() ?: JSONObject.NULL)
                .put("source", "successful GL surface present callback; not display scanout"))
    }

    companion object {
        const val MAX_EVENTS = 512
        const val MAX_FRAME_INTERVALS = 512
    }
}
