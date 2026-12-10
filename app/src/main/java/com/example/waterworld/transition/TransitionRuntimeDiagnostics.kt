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
) {
    private val events = ArrayDeque<JSONObject>(MAX_EVENTS)
    private val frameIntervalsNs = ArrayDeque<Long>(MAX_FRAME_INTERVALS)
    private var lastFrameNs = 0L
    @Volatile private var userTriggerNs: Long? = null

    /** Candidate preparation is not click latency; start click metrics only when the user consumes it. */
    @Synchronized
    fun markUserTrigger(atNs: Long) {
        check(userTriggerNs == null || userTriggerNs == atNs) { "USER_TRIGGER_TIMESTAMP_ALREADY_SET" }
        userTriggerNs = atNs
    }

    @Synchronized
    fun record(event: String, atNs: Long = System.nanoTime(), details: Map<String, Any?> = emptyMap()) {
        require(event.isNotBlank())
        if (events.size == MAX_EVENTS) events.removeFirst()
        val ageMs = ((System.nanoTime() - atNs).coerceAtLeast(0L) / 1_000_000L)
        val row = JSONObject()
            .put("event", event)
            .put("timestampNs", atNs)
            .put("timestampMonotonicNs", atNs)
            .put("timestampEpochMs", (System.currentTimeMillis() - ageMs).coerceAtLeast(0L))
            .put("elapsedFromClickMs", userTriggerNs?.let { ((atNs - it).coerceAtLeast(0L) / 1_000_000.0) } ?: JSONObject.NULL)
            .put("attemptId", attemptId)
            .put("transitionId", attemptId)
            .put("attemptGeneration", attemptGeneration)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneGeneration)
            .put("glContextGeneration", glContextGeneration)
            .put("snapshotFingerprint", snapshotFingerprint)
            .put("buildRevision", buildRevision)
            .put("state", details["state"]?.toString() ?: event)
            .put("durationMs", details["durationMs"] ?: JSONObject.NULL)
            .put("errorCode", details["errorCode"] ?: JSONObject.NULL)
            .put("errorDetail", details["errorDetail"] ?: JSONObject.NULL)
        details.forEach { (key, value) -> row.put(key, value ?: JSONObject.NULL) }
        events.addLast(row)
    }

    @Synchronized
    fun recordPresentedFrame(atNs: Long, elapsedMs: Float, frameId: Long, orbErase: Float) {
        if (lastFrameNs > 0L) {
            val interval = (atNs - lastFrameNs).coerceAtLeast(0L)
            if (frameIntervalsNs.size == MAX_FRAME_INTERVALS) frameIntervalsNs.removeFirst()
            frameIntervalsNs.addLast(interval)
        }
        lastFrameNs = atNs
        record("FRAME_PRESENT_CONFIRMED", atNs, mapOf("elapsedMs" to elapsedMs.toDouble(), "presentedFrameId" to frameId))
        record("ORB_DISSOLVE_PROGRESS", atNs, mapOf(
            "elapsedMs" to elapsedMs.toDouble(),
            "orbErase" to orbErase.toDouble(),
            "presentedFrameId" to frameId,
        ))
    }

    @Synchronized
    fun toJson(): JSONObject {
        val sortedMs = frameIntervalsNs.map { it / 1_000_000.0 }.sorted()
        val clickNs = events.firstOrNull { it.optString("event") == "ORB_TRIGGER_ACCEPTED" }
            ?.optLong("timestampMonotonicNs")
            ?: events.firstOrNull { it.optString("event") == "USER_TRIGGER" }?.optLong("timestampMonotonicNs")
            ?: userTriggerNs
        fun eventNs(name: String): Long? = events.firstOrNull { it.optString("event") == name }
            ?.optLong("timestampMonotonicNs")
        fun fromClickMs(name: String): Any = clickNs?.let { click -> eventNs(name)
            ?.takeIf { it >= click }
            ?.let { timestamp -> (timestamp - click) / 1_000_000.0 }
        } ?: JSONObject.NULL
        fun beforeClickDurationMs(start: String, end: String): Any {
            val click = clickNs ?: return JSONObject.NULL
            val startNs = eventNs(start) ?: return JSONObject.NULL
            val endNs = eventNs(end) ?: return JSONObject.NULL
            if (startNs > endNs || endNs > click) return JSONObject.NULL
            return (endNs - startNs) / 1_000_000.0
        }
        val readyBundleAgeAtClickMs = clickNs?.let { click ->
            eventNs("READY_BUNDLE_PUBLISHED")?.takeIf { it <= click }
                ?.let { (click - it) / 1_000_000.0 }
        } ?: JSONObject.NULL
        fun betweenMs(start: String, end: String): Any {
            val startNs = eventNs(start) ?: return JSONObject.NULL
            val endNs = eventNs(end) ?: return JSONObject.NULL
            return (endNs - startNs).coerceAtLeast(0L) / 1_000_000.0
        }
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
            .put("clickToGlyphReadyMs", fromClickMs("GLYPH_CPU_BUILD_COMPLETE"))
            .put("clickToReadyBundleMs", fromClickMs("READY_BUNDLE_PUBLISHED"))
            .put("clickToT0CommitMs", fromClickMs("T0_FREEZE"))
            .put("clickToRunningMs", fromClickMs("RUNNING"))
            .put("clickToFirstVisibleFrameMs", fromClickMs("FIRST_ANIMATION_FRAME_PRESENTED"))
            .put("preClickGlyphPreparationMs", beforeClickDurationMs("ATTEMPT_PREPARATION_STARTED", "GLYPH_CPU_BUILD_COMPLETE"))
            .put("readyBundleAgeAtClickMs", readyBundleAgeAtClickMs)
            .put("freezeToRunningMs", betweenMs("T0_FREEZE", "RUNNING"))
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
