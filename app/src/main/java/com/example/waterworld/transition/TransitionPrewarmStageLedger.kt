package com.example.waterworld.transition

import org.json.JSONArray
import org.json.JSONObject

/**
 * Records the eight R2.1 prewarm stages with real wall-clock timings.
 *
 * Stages that are not yet executed are reported as `NOT_RUN` or `DEFERRED_TO_ATTEMPT` instead of
 * being silently treated as complete — a prewarm receipt must never claim a stage it did not run.
 */
internal class TransitionPrewarmStageLedger {
    enum class Stage(val label: String, val contractOrder: Int) {
        SHADER_ADMISSION("SHADER_ADMISSION", 1),
        SOURCE_RESOURCE_LOAD("SOURCE_RESOURCE_LOAD", 2),
        MASK_CAPTURE("MASK_CAPTURE", 3),
        PBO_READBACK("PBO_READBACK", 4),
        ATLAS_CONSTRUCTION("ATLAS_CONSTRUCTION", 5),
        GPU_UPLOAD("GPU_UPLOAD", 6),
        PRODUCTION_VALIDATOR("PRODUCTION_VALIDATOR", 7),
        READY_COMMIT("READY_COMMIT", 8),
    }

    enum class Status { NOT_RUN, RUNNING, COMPLETE, DEFERRED_TO_ATTEMPT, FAILED }

    private data class Entry(
        var status: Status = Status.NOT_RUN,
        var startNs: Long = 0L,
        var endNs: Long = 0L,
        var detail: String = "",
    )

    private val entries = linkedMapOf<Stage, Entry>().apply { Stage.entries.forEach { put(it, Entry()) } }
    private var begunNs = 0L

    fun begin(atNs: Long = System.nanoTime()) {
        begunNs = atNs
    }

    fun start(stage: Stage, atNs: Long = System.nanoTime()) {
        val entry = entries.getValue(stage)
        if (entry.status == Status.COMPLETE) return
        entry.status = Status.RUNNING
        entry.startNs = if (entry.startNs == 0L) atNs else entry.startNs
    }

    fun complete(stage: Stage, detail: String = "", atNs: Long = System.nanoTime()) {
        val entry = entries.getValue(stage)
        if (entry.startNs == 0L) entry.startNs = atNs
        entry.endNs = atNs
        entry.status = Status.COMPLETE
        if (detail.isNotEmpty()) entry.detail = detail
    }

    fun defer(stage: Stage, reason: String) {
        val entry = entries.getValue(stage)
        if (entry.status == Status.COMPLETE) return
        entry.status = Status.DEFERRED_TO_ATTEMPT
        entry.detail = reason
    }

    fun fail(stage: Stage, reason: String, atNs: Long = System.nanoTime()) {
        val entry = entries.getValue(stage)
        entry.endNs = atNs
        entry.status = Status.FAILED
        entry.detail = reason
    }

    fun statusOf(stage: Stage): Status = entries.getValue(stage).status

    fun durationMs(stage: Stage): Double {
        val entry = entries.getValue(stage)
        if (entry.startNs == 0L || entry.endNs == 0L) return 0.0
        return (entry.endNs - entry.startNs) / 1_000_000.0
    }

    /** Total prewarm duration measured from [begin] to the latest completed stage. */
    fun totalMs(nowNs: Long = System.nanoTime()): Double {
        if (begunNs == 0L) return 0.0
        val lastEnd = entries.values.filter { it.endNs > 0L }.maxOfOrNull { it.endNs } ?: nowNs
        return (lastEnd - begunNs) / 1_000_000.0
    }

    fun allStagesResolved(): Boolean = entries.values.none { it.status == Status.RUNNING || it.status == Status.NOT_RUN }

    fun completedStageCount(): Int = entries.values.count { it.status == Status.COMPLETE }

    fun deferredStages(): List<Stage> = entries.filterValues { it.status == Status.DEFERRED_TO_ATTEMPT }.keys.toList()

    fun toJson(nowNs: Long = System.nanoTime()): JSONObject {
        val stages = JSONArray()
        entries.forEach { (stage, entry) ->
            stages.put(
                JSONObject()
                    .put("order", stage.contractOrder)
                    .put("stage", stage.label)
                    .put("status", entry.status.name)
                    .put("durationMs", durationMs(stage))
                    .put("detail", entry.detail),
            )
        }
        return JSONObject()
            .put("schema", "orb-glyph-prewarm-stages/1.0")
            .put("totalMs", totalMs(nowNs))
            .put("completedStageCount", completedStageCount())
            .put("deferredStageCount", deferredStages().size)
            .put("stages", stages)
    }

    fun summaryLine(): String = Stage.entries.joinToString(", ") { stage ->
        "${stage.label}=${statusOf(stage).name}(%.1fms)".format(durationMs(stage))
    }
}
