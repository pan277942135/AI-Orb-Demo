package com.example.waterworld

import android.os.Process
import android.util.Log
import com.example.BuildConfig
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/** Bounded, structured lifecycle/GL timing marks used by the R1.4 API36 diagnosis. */
internal object WaterWorldR1_4Diagnostics {
    private const val TAG = "R1_4_DIAGNOSTIC"
    private const val STACK_TAG = "R1_4_DIAG_STACK"
    private const val MAX_STACK_CHUNK = 2_500
    private val nextId = AtomicLong()
    private val formatter = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
    }

    @Volatile private var enabled = BuildConfig.DEBUG
    @Volatile private var activityState = "PRE_CREATE"
    @Volatile private var sceneGeneration = 0L
    @Volatile private var glContextGeneration = 0L
    @Volatile private var recordListener: ((JSONObject) -> Unit)? = null

    fun setRecordListener(listener: ((JSONObject) -> Unit)?) {
        recordListener = listener
    }

    class Span internal constructor(
        val id: Long,
        val stage: String,
        val wallStart: String,
        val monoStartNs: Long,
        val context: JSONObject,
    )

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    fun setActivityState(value: String) {
        activityState = value
        event("ACTIVITY_STATE", "STATE", JSONObject().put("state", value))
    }

    fun setSceneGeneration(value: Long) {
        sceneGeneration = value
    }

    fun setGlContextGeneration(value: Long) {
        glContextGeneration = value
    }

    fun begin(stage: String, details: JSONObject = JSONObject()): Span {
        val mono = System.nanoTime()
        val id = nextId.incrementAndGet()
        val wall = wallClock()
        if (enabled) emit(record(id, stage, "BEGIN", wall, mono, details = details))
        return Span(id, stage, wall, mono, JSONObject(details.toString()))
    }

    fun end(
        span: Span,
        outcome: String = "PASS",
        failure: Throwable? = null,
        details: JSONObject = JSONObject(),
    ) {
        if (!enabled) return
        val nowNs = System.nanoTime()
        val record = record(
            id = span.id,
            stage = span.stage,
            phase = "END",
            wall = wallClock(),
            monoNs = nowNs,
            startWall = span.wallStart,
            startMonoNs = span.monoStartNs,
            outcome = if (failure == null) outcome else "FAIL",
            failure = failure,
            details = JSONObject(span.context.toString()).apply { merge(details) },
        )
        emit(record)
        if (failure != null) emitStack(span.id, failure)
    }

    fun event(stage: String, phase: String = "EVENT", details: JSONObject = JSONObject()) {
        if (!enabled) return
        emit(record(nextId.incrementAndGet(), stage, phase, wallClock(), System.nanoTime(), details = details))
    }

    fun error(stage: String, details: JSONObject = JSONObject(), failure: Throwable) {
        if (!enabled) return
        val eventId = nextId.incrementAndGet()
        emit(record(eventId, stage, "ERROR", wallClock(), System.nanoTime(), failure = failure, details = details))
        emitStack(eventId, failure)
    }

    fun <T> trace(stage: String, details: JSONObject = JSONObject(), action: () -> T): T {
        val span = begin(stage, details)
        try {
            val result = action()
            end(span)
            return result
        } catch (failure: Throwable) {
            end(span, failure = failure)
            throw failure
        }
    }

    private fun record(
        id: Long,
        stage: String,
        phase: String,
        wall: String,
        monoNs: Long,
        startWall: String? = null,
        startMonoNs: Long? = null,
        outcome: String? = null,
        failure: Throwable? = null,
        details: JSONObject = JSONObject(),
    ): JSONObject = JSONObject()
        .put("schema", "waterworld-r1-4-diagnostic/1.0")
        .put("eventId", id)
        .put("wallClockUtc", wall)
        .put("monotonicNs", monoNs)
        .put("pid", Process.myPid())
        .put("tid", Process.myTid())
        .put("threadName", Thread.currentThread().name)
        .put("activityLifecycleState", activityState)
        .put("sceneGeneration", sceneGeneration)
        .put("glContextGeneration", glContextGeneration)
        .put("stage", stage)
        .put("phase", phase)
        .also { row ->
            if (startWall != null) row.put("startWallClockUtc", startWall)
            if (startMonoNs != null) {
                row.put("startMonotonicNs", startMonoNs)
                row.put("durationMs", (monoNs - startMonoNs).coerceAtLeast(0L) / 1_000_000.0)
            }
            if (outcome != null) row.put("outcome", outcome)
            if (failure != null) {
                row.put("exceptionClass", failure.javaClass.name)
                row.put("exceptionMessage", failure.message ?: "")
            }
            row.put("details", details)
        }

    private fun emit(record: JSONObject) {
        Log.i(TAG, record.toString())
        runCatching { recordListener?.invoke(JSONObject(record.toString())) }
            .onFailure { Log.w(TAG, "Tab3 diagnostics listener failed", it) }
    }

    private fun emitStack(eventId: Long, failure: Throwable) {
        val stack = Log.getStackTraceString(failure).ifBlank { "${failure.javaClass.name}: ${failure.message.orEmpty()}" }
        stack.chunked(MAX_STACK_CHUNK).forEachIndexed { part, chunk ->
            Log.e(STACK_TAG, "eventId=$eventId part=${part + 1} text=$chunk")
        }
    }

    private fun JSONObject.merge(other: JSONObject) {
        val keys = other.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            put(key, other.opt(key))
        }
    }

    private fun wallClock(): String {
        val threadFormatter = formatter.get() ?: SimpleDateFormat(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            Locale.US,
        ).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.also(formatter::set)
        return threadFormatter.format(Date())
    }
}
