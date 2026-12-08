package com.example.waterworld.transition

import android.content.res.AssetManager
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pre-click cache for the frozen glyph masks of the whole demo species catalog.
 *
 * Why this exists: `OrbGlyphTextMaskFactory.createMask` is pure CPU work (font bytes + SHA-256
 * verification, `drawText`, SDF sweep, skeleton/fill sampling) and it used to run **inside the
 * click path** (`GLYPH_PREPARATION`). The measured CPU cost is ~130 ms per species and ~353 ms for
 * the authored-stroke Crucian path on a desktop CPU (see `GlyphPrewarmCostProbeTest`), which is a
 * real user-visible wait after the tap on a phone.
 *
 * The mask is a pure function of `(text, assets, authoredStrokes)`, so it can be produced before the
 * click. This cache builds all catalog masks on low-priority background threads and hands the
 * prebuilt mask to the attempt with ownership transfer (`take`), so the click path performs zero
 * glyph rasterisation work on a hit.
 *
 * Honesty rules:
 * - A failed species is recorded as `FAILED` with its message, never silently dropped.
 * - A click that cannot be served from the cache is recorded as a `MISS` with a reason, and the
 *   caller falls back to the original inline build (no behavioural change, no hidden degradation).
 * - The cache is bounded: at most [maxCachedMasks] live masks, LRU-evicted, and `estimatedBytes` is
 *   reported so memory growth stays measurable instead of unbounded.
 */
internal class OrbGlyphGlyphMaskPrewarmCache(
    private val species: List<DemoSpeciesCatalog.DemoSpecies> = DemoSpeciesCatalog.SPECIES,
    private val maxCachedMasks: Int = DEFAULT_MAX_CACHED_MASKS,
) {
    enum class State { NOT_PREWARMED, BUILDING, CACHED, CONSUMED, FAILED }

    data class Snapshot(
        val state: State,
        val buildMs: Double = 0.0,
        val error: String? = null,
        val buildAttempts: Int = 0,
    )

    private val lock = Any()
    private val entries = HashMap<String, Snapshot>()
    private val cache = object : LinkedHashMap<String, OrbGlyphTextMaskFactory.GlyphMask>(16, 0.75f, true) {}
    private val started = AtomicBoolean(false)
    private val hits = AtomicInteger(0)
    private val misses = AtomicInteger(0)
    private val duplicateBuilds = AtomicInteger(0)
    private val evictions = AtomicInteger(0)
    private val failures = AtomicInteger(0)
    private val pendingBuilds = AtomicInteger(0)
    private var totalBuildMs = 0.0
    private var prewarmStartedNs = 0L
    private var prewarmCompletedNs = 0L

    init {
        species.forEach { entries[it.speciesKey] = Snapshot(State.NOT_PREWARMED) }
    }

    val isStarted: Boolean get() = started.get()

    val estimatedBytes: Long
        get() = synchronized(lock) { cache.values.sumOf { estimateBytes(it) } }

    fun snapshotOf(speciesKey: String): Snapshot =
        synchronized(lock) { entries[speciesKey] ?: Snapshot(State.NOT_PREWARMED) }

    /**
     * Starts the background build for every catalog species exactly once.
     *
     * @return true when this call actually started the prewarm, false when it was already started.
     */
    fun prewarmAll(
        assets: AssetManager,
        authoredStrokes: List<VisualGlyphStroke>?,
        executor: ExecutorService,
    ): Boolean {
        if (!started.compareAndSet(false, true)) return false
        prewarmStartedNs = System.nanoTime()
        val targets = species
        pendingBuilds.set(targets.size)
        targets.forEach { target ->
            submitBuild(target, assets, authoredStrokes, executor, isRefill = false)
        }
        return true
    }

    /** Ownership transfer: a returned mask is removed from the cache and belongs to the caller. */
    fun take(speciesKey: String): OrbGlyphTextMaskFactory.GlyphMask? {
        synchronized(lock) {
            val mask = cache.remove(speciesKey)
            if (mask != null) {
                entries[speciesKey] = (entries[speciesKey] ?: Snapshot(State.CACHED)).copy(state = State.CONSUMED)
                hits.incrementAndGet()
                return mask
            }
            misses.incrementAndGet()
            return null        }
    }

    fun missReason(speciesKey: String): String = when (snapshotOf(speciesKey).state) {
        State.NOT_PREWARMED -> "GLYPH_CACHE_NOT_PREWARMED"
        State.BUILDING -> "GLYPH_CACHE_BUILD_IN_FLIGHT"
        State.CONSUMED -> "GLYPH_CACHE_ALREADY_CONSUMED"
        State.FAILED -> "GLYPH_CACHE_BUILD_FAILED"
        State.CACHED -> "GLYPH_CACHE_EVICTED"
    }

    /** Rebuilds one species in the background after an attempt consumed it. */
    fun requestRefill(
        speciesKey: String,
        assets: AssetManager,
        authoredStrokes: List<VisualGlyphStroke>?,
        executor: ExecutorService,
    ): Boolean {
        if (!started.get()) return false
        val target = species.firstOrNull { it.speciesKey == speciesKey } ?: return false
        synchronized(lock) {
            val state = entries[speciesKey]?.state
            if (state == State.BUILDING || state == State.CACHED) return false
            pendingBuilds.incrementAndGet()
        }
        submitBuild(target, assets, authoredStrokes, executor, isRefill = true)
        return true
    }

    private fun submitBuild(
        target: DemoSpeciesCatalog.DemoSpecies,
        assets: AssetManager,
        authoredStrokes: List<VisualGlyphStroke>?,
        executor: ExecutorService,
        isRefill: Boolean,
    ) {
        synchronized(lock) {
            if (!isRefill && entries[target.speciesKey]?.state == State.BUILDING) {
                duplicateBuilds.incrementAndGet()
                return
            }
            val previous = entries[target.speciesKey] ?: Snapshot(State.NOT_PREWARMED)
            entries[target.speciesKey] = previous.copy(state = State.BUILDING)
        }
        val strokes = if (target.speciesKey == CRUCIAN_SPECIES_KEY) authoredStrokes else null
        val submitted = runCatching {
            executor.execute {
                try {
                    val startedAt = System.nanoTime()
                    val result = runCatching {
                        OrbGlyphTextMaskFactory.createMask(target.displayNameZh, assets, strokes)
                    }
                    val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000.0
                    synchronized(lock) {
                        result.fold(
                            onSuccess = { mask ->
                                cache[target.speciesKey] = mask
                                val previous = entries[target.speciesKey] ?: Snapshot(State.CACHED)
                                entries[target.speciesKey] = previous.copy(
                                    state = State.CACHED,
                                    buildMs = elapsedMs,
                                    error = null,
                                    buildAttempts = previous.buildAttempts + 1,
                                )
                                totalBuildMs += elapsedMs
                                evictOverflowLocked()
                            },
                            onFailure = { error ->
                                val previous = entries[target.speciesKey] ?: Snapshot(State.FAILED)
                                entries[target.speciesKey] = previous.copy(
                                    state = State.FAILED,
                                    buildMs = elapsedMs,
                                    error = error.message ?: error.javaClass.simpleName,
                                    buildAttempts = previous.buildAttempts + 1,
                                )
                                failures.incrementAndGet()
                            },
                        )
                    }
                } finally {
                    onBuildFinished()
                }
            }
        }
        if (submitted.isFailure) {
            synchronized(lock) {
                val previous = entries[target.speciesKey] ?: Snapshot(State.FAILED)
                entries[target.speciesKey] = previous.copy(
                    state = State.FAILED,
                    error = submitted.exceptionOrNull()?.message ?: "GLYPH_CACHE_SUBMIT_REJECTED",
                )
                failures.incrementAndGet()
            }
            onBuildFinished()
        }
    }

    /** One count-down per submitted build; the latch therefore always drains. */
    private fun onBuildFinished() {
        val remaining = pendingBuilds.decrementAndGet()
        synchronized(lock) {
            if (remaining <= 0) prewarmCompletedNs = System.nanoTime()
        }
    }

    private fun evictOverflowLocked() {
        while (cache.size > maxCachedMasks) {
            val eldestKey = cache.keys.firstOrNull() ?: return
            cache.remove(eldestKey)?.recycle()
            entries[eldestKey] = (entries[eldestKey] ?: Snapshot(State.CONSUMED)).copy(state = State.CONSUMED)
            evictions.incrementAndGet()
        }
    }

    /** Waits until every submitted build (including refills) finished, or the timeout elapsed. */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (pendingBuilds.get() <= 0) return true
            Thread.sleep(2L)
        }
        return pendingBuilds.get() <= 0
    }

    fun cachedCount(): Int = synchronized(lock) { cache.size }

    fun readyCount(): Int = synchronized(lock) { entries.values.count { it.state == State.CACHED } }

    fun recycleAll() {
        synchronized(lock) {
            cache.values.forEach { it.recycle() }
            cache.clear()
            entries.replaceAll { _, snapshot -> snapshot.copy(state = State.CONSUMED) }
        }
    }

    fun toJson(): JSONObject = synchronized(lock) {
        val rows = JSONArray()
        species.forEach { target ->
            val snapshot = entries[target.speciesKey] ?: Snapshot(State.NOT_PREWARMED)
            rows.put(
                JSONObject()
                    .put("classIndex", target.classIndex)
                    .put("speciesKey", target.speciesKey)
                    .put("text", target.displayNameZh)
                    .put("state", snapshot.state.name)
                    .put("buildMs", snapshot.buildMs)
                    .put("buildAttempts", snapshot.buildAttempts)
                    .put("error", snapshot.error ?: JSONObject.NULL),
            )
        }
        JSONObject()            .put("schema", "orb-glyph-mask-prewarm-cache/1.0")
            .put("started", started.get())
            .put("speciesCount", species.size)
            .put("cachedCount", cache.size)
            .put("readyCount", entries.values.count { it.state == State.CACHED })
            .put("consumedCount", entries.values.count { it.state == State.CONSUMED })
            .put("failedCount", entries.values.count { it.state == State.FAILED })
            .put("hitCount", hits.get())
            .put("missCount", misses.get())
            .put("duplicateBuildCount", duplicateBuilds.get())
            .put("evictionCount", evictions.get())
            .put("estimatedBytes", cache.values.sumOf { estimateBytes(it) })
            .put("totalBuildMs", totalBuildMs)
            .put("prewarmWallMs", if (prewarmStartedNs == 0L || prewarmCompletedNs == 0L) 0.0
            else (prewarmCompletedNs - prewarmStartedNs) / 1_000_000.0)
            .put("maxCachedMasks", maxCachedMasks)
            .put("species", rows)
    }

    fun summaryLine(): String = synchronized(lock) {
        "glyphCache ready=${entries.values.count { it.state == State.CACHED }}/${species.size} " +
            "hits=${hits.get()} misses=${misses.get()} bytes=${cache.values.sumOf { estimateBytes(it) }}"
    }

    companion object {
        const val CRUCIAN_SPECIES_KEY = "crucian_carp"

        /** 15 catalog masks measured at ~9.2 MB total; the cap keeps memory bounded if it grows. */
        const val DEFAULT_MAX_CACHED_MASKS = 15

        fun estimateBytes(mask: OrbGlyphTextMaskFactory.GlyphMask): Long {
            var bytes = if (mask.bitmap.isRecycled) 0L else mask.bitmap.byteCount.toLong()
            bytes += mask.glyphAlphaMask.size
            bytes += mask.glyphSdf.size
            bytes += mask.glyphStrokeProgress?.size ?: 0
            bytes += mask.glyphSkeletonSamples.size * 4L
            bytes += mask.glyphFillSamples.size * 4L
            return bytes
        }
    }
}
