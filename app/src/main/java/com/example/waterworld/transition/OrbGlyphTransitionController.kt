package com.example.waterworld.transition

internal class OrbGlyphTransitionException(
    val errorCode: OrbGlyphTransitionController.TransitionErrorCode,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** KF01–KF06 timeline. Preparation time is deliberately excluded from the 3200ms animation clock. */
internal class OrbGlyphTransitionController(
    val durationMs: Long = DEFAULT_DURATION_MS,
    val timeoutMs: Long = DEFAULT_WATCHDOG_MS,
    val prepareTimeoutMs: Long = DEFAULT_PREPARE_TIMEOUT_MS,
) {
    enum class TransitionState {
        IDLE,
        PREPARING,
        CAPTURING_SOURCES,
        /** All attempt-specific resources are immutable and ready; no user click has happened yet. */
        ATTEMPT_READY,
        READY_TO_COMMIT,
        AWAITING_T0_PRESENT,
        RUNNING,
        FINAL_PRESENT_PENDING,
        RECOVERING,
        COMPLETE,
        FAILED,
        CANCELLED,
        CONTEXT_LOST,
    }

    enum class TransitionErrorCode {
        SOURCE_CAPTURE_FAILED,
        SOURCE_CAPTURE_TIMEOUT,
        GPU_READBACK_FAILED,
        SOURCE_PROCESSING_FAILED,
        SOURCE_CACHE_INVALID,
        SNAPSHOT_IDENTITY_MISMATCH,
        CAPTURE_CANCELLED,
        EVIDENCE_WRITE_FAILED,
        SOURCE_REGISTRY_INVALID,
        SOURCE_MASK_EMPTY,
        GLYPH_MASK_EMPTY,
        FONT_ASSET_MISSING,
        SHADER_COMPILE_FAILED,
        SHADER_LINK_FAILED,
        FBO_FEEDBACK,
        FBO_INCOMPLETE,
        GL_ERROR,
        PARTICLE_BUFFER_FAILED,
        TRANSITION_TIMEOUT,
        T0_PRESENT_TIMEOUT,
        FINAL_PRESENT_TIMEOUT,
        CONTEXT_LOST,
        RESOURCE_RELEASE_FAILED,
        CANCELLED_BY_RETRIGGER,
    }

    enum class KeyframeId(val timeMs: Long) {
        KF01(0L),
        KF02(320L),
        KF03(960L),
        KF04(1760L),
        KF05(2560L),
        KF06(3200L),
    }

    data class FrameParams(
        val state: TransitionState,
        val elapsedMs: Float,
        val progress: Float,
        val orbErase: Float,
        val particleIn: Float,
        val particleOut: Float,
        val particleAlpha: Float,
        /** One KF04–KF05 completion value drives particle handoff and final glyph support. */
        val glyphCompletionProgress: Float,
        val particleMorph: Float,
        val glyphSkeletonProgress: Float,
        val nearestKeyframe: KeyframeId,
    ) {
        /** Read-only aliases keep existing diagnostics and particle upload code on this same value. */
        val glyphOpacity: Float get() = glyphCompletionProgress
        val glyphFillProgress: Float get() = glyphCompletionProgress
    }

    @Volatile var state: TransitionState = TransitionState.IDLE
        private set
    @Volatile var currentSpecies: DemoSpeciesCatalog.DemoSpecies? = null
        private set
    @Volatile var lastErrorCode: TransitionErrorCode? = null
        private set
    @Volatile var lastErrorMessage: String? = null
        private set

    private var preparationStartNs: Long = 0L
    private var runStartNs: Long = 0L
    private var lastAnimationTickNs: Long = 0L
    private var readyToCommitStartNs: Long = 0L
    private var t0PresentStartNs: Long = 0L
    private var finalPresentPendingStartNs: Long = 0L
    private var pausedAtNs: Long = 0L
    private var pausedFrame: FrameParams? = null

    val isAnimating: Boolean
        get() = state == TransitionState.PREPARING || state == TransitionState.CAPTURING_SOURCES ||
            state == TransitionState.READY_TO_COMMIT || state == TransitionState.AWAITING_T0_PRESENT ||
            state == TransitionState.RUNNING || state == TransitionState.FINAL_PRESENT_PENDING || state == TransitionState.RECOVERING

    val isOverlayActive: Boolean
        get() = state == TransitionState.RUNNING || state == TransitionState.FINAL_PRESENT_PENDING || state == TransitionState.COMPLETE

    val preparationDeadlineNs: Long
        get() = if (preparationStartNs <= 0L) 0L else preparationStartNs + prepareTimeoutMs * 1_000_000L

    fun preparationElapsedMs(nowNs: Long = System.nanoTime()): Long =
        if (preparationStartNs <= 0L) 0L else ((nowNs - preparationStartNs).coerceAtLeast(0L) / 1_000_000L)

    fun preparationRemainingMs(nowNs: Long = System.nanoTime()): Long =
        (prepareTimeoutMs - preparationElapsedMs(nowNs)).coerceAtLeast(0L)

    fun t0CommitRemainingMs(nowNs: Long = System.nanoTime()): Long =
        if (readyToCommitStartNs <= 0L) T0_PRESENT_TIMEOUT_MS
        else (T0_PRESENT_TIMEOUT_MS - (nowNs - readyToCommitStartNs).coerceAtLeast(0L) / 1_000_000L).coerceAtLeast(0L)

    fun t0CommitExpired(nowNs: Long = System.nanoTime()): Boolean =
        readyToCommitStartNs > 0L && nowNs - readyToCommitStartNs > T0_PRESENT_TIMEOUT_MS * 1_000_000L

    fun beginPreparing(species: DemoSpeciesCatalog.DemoSpecies, nowNs: Long = System.nanoTime()) {
        currentSpecies = species
        lastErrorCode = null
        lastErrorMessage = null
        preparationStartNs = nowNs
        runStartNs = 0L
        readyToCommitStartNs = 0L
        t0PresentStartNs = 0L
        finalPresentPendingStartNs = 0L
        pausedAtNs = 0L
        pausedFrame = null
        state = TransitionState.PREPARING
    }

    fun beginCapturingSources(nowNs: Long = System.nanoTime()) {
        check(state == TransitionState.PREPARING || state == TransitionState.CAPTURING_SOURCES)
        if (preparationExpired(nowNs)) {
            fail(TransitionErrorCode.TRANSITION_TIMEOUT, "SOURCE_PREPARE_TIMEOUT:${prepareTimeoutMs}ms")
        } else {
            state = TransitionState.CAPTURING_SOURCES
        }
    }

    fun preparationExpired(nowNs: Long = System.nanoTime()): Boolean =
        preparationStartNs > 0L && nowNs - preparationStartNs > prepareTimeoutMs * 1_000_000L

    fun startRunning(nowNs: Long = System.nanoTime()) {
        check(state == TransitionState.AWAITING_T0_PRESENT) {
            "Cannot start animation from $state"
        }
        check(!t0CommitExpired(nowNs)) { "T0_PRESENT_TIMEOUT:${T0_PRESENT_TIMEOUT_MS}ms" }
        runStartNs = nowNs
        lastAnimationTickNs = nowNs
        state = TransitionState.RUNNING
    }

    fun update(nowNs: Long = System.nanoTime()): FrameParams {
        if (pausedAtNs > 0L) return pausedFrame ?: zeroFrame(state)
        return when (state) {
        TransitionState.IDLE, TransitionState.FAILED, TransitionState.CANCELLED,
        TransitionState.CONTEXT_LOST, TransitionState.RECOVERING -> zeroFrame(state)
        TransitionState.ATTEMPT_READY -> zeroFrame(state)
        TransitionState.PREPARING, TransitionState.CAPTURING_SOURCES,
        TransitionState.READY_TO_COMMIT, TransitionState.AWAITING_T0_PRESENT -> {
            if (t0CommitExpired(nowNs)) {
                fail(TransitionErrorCode.T0_PRESENT_TIMEOUT, "T0_PRESENT_TIMEOUT:${T0_PRESENT_TIMEOUT_MS}ms")
                zeroFrame(TransitionState.RECOVERING)
            } else if (state in setOf(TransitionState.PREPARING, TransitionState.CAPTURING_SOURCES) &&
                preparationExpired(nowNs)
            ) {
                fail(TransitionErrorCode.TRANSITION_TIMEOUT, "SOURCE_PREPARE_TIMEOUT:${prepareTimeoutMs}ms")
                zeroFrame(TransitionState.RECOVERING)
            } else zeroFrame(state)
        }
        TransitionState.RUNNING -> {
            val stalledNs = (nowNs - lastAnimationTickNs).coerceAtLeast(0L)
            if (lastAnimationTickNs > 0L && stalledNs > timeoutMs * 1_000_000L) {
                fail(TransitionErrorCode.TRANSITION_TIMEOUT, "ANIMATION_STALL:${stalledNs / 1_000_000L}ms>${timeoutMs}ms")
                zeroFrame(TransitionState.RECOVERING)
            } else {
                lastAnimationTickNs = nowNs
                val elapsedMs = ((nowNs - runStartNs).coerceAtLeast(0L)) / 1_000_000f
                if (elapsedMs >= durationMs.toFloat()) {
                    state = TransitionState.FINAL_PRESENT_PENDING
                    finalPresentPendingStartNs = nowNs
                    evaluateAtElapsedMs(durationMs.toFloat(), durationMs, TransitionState.FINAL_PRESENT_PENDING)
                } else evaluateAtElapsedMs(elapsedMs, durationMs, TransitionState.RUNNING)
            }
        }
        TransitionState.FINAL_PRESENT_PENDING -> {
            if (finalPresentPendingStartNs > 0L &&
                nowNs - finalPresentPendingStartNs > FINAL_PRESENT_TIMEOUT_MS * 1_000_000L
            ) {
                fail(TransitionErrorCode.FINAL_PRESENT_TIMEOUT, "FINAL_PRESENT_TIMEOUT:${FINAL_PRESENT_TIMEOUT_MS}ms")
                zeroFrame(TransitionState.RECOVERING)
            } else evaluateAtElapsedMs(durationMs.toFloat(), durationMs, TransitionState.FINAL_PRESENT_PENDING)
        }
        TransitionState.COMPLETE -> evaluateAtElapsedMs(durationMs.toFloat(), durationMs, TransitionState.COMPLETE)
        }
    }

    /** Read-only frame estimate for UI/status and the original scene draw path. */
    fun snapshot(nowNs: Long = System.nanoTime()): FrameParams {
        if (pausedAtNs > 0L) return pausedFrame ?: zeroFrame(state)
        return when (state) {
            TransitionState.RUNNING -> {
                val elapsed = ((nowNs - runStartNs).coerceAtLeast(0L)) / 1_000_000f
                evaluateAtElapsedMs(
                    elapsed.coerceAtMost(durationMs.toFloat()),
                    durationMs,
                    if (elapsed >= durationMs.toFloat()) TransitionState.FINAL_PRESENT_PENDING else TransitionState.RUNNING,
                )
            }
            TransitionState.FINAL_PRESENT_PENDING -> evaluateAtElapsedMs(durationMs.toFloat(), durationMs, TransitionState.FINAL_PRESENT_PENDING)
            TransitionState.COMPLETE -> evaluateAtElapsedMs(durationMs.toFloat(), durationMs, TransitionState.COMPLETE)
            else -> zeroFrame(state)
        }
    }

    fun markReadyToCommit(nowNs: Long = System.nanoTime()) {
        check(state == TransitionState.CAPTURING_SOURCES || state == TransitionState.PREPARING)
        check(!preparationExpired(nowNs)) { "SOURCE_PREPARE_TIMEOUT:${prepareTimeoutMs}ms" }
        readyToCommitStartNs = nowNs
        state = TransitionState.READY_TO_COMMIT
    }

    /** Keep the prepared bundle alive without starting the short post-click commit deadline. */
    fun markAttemptReady(nowNs: Long = System.nanoTime()) {
        check(state == TransitionState.CAPTURING_SOURCES || state == TransitionState.PREPARING)
        check(!preparationExpired(nowNs)) { "SOURCE_PREPARE_TIMEOUT:${prepareTimeoutMs}ms" }
        readyToCommitStartNs = 0L
        state = TransitionState.ATTEMPT_READY
    }

    /** Starts the T0 deadline only after the real user click consumes the prepared bundle. */
    fun activatePreparedAttempt(nowNs: Long = System.nanoTime()) {
        check(state == TransitionState.ATTEMPT_READY) { "Cannot activate prepared attempt from $state" }
        readyToCommitStartNs = nowNs
        state = TransitionState.READY_TO_COMMIT
    }

    fun beginT0Presentation(nowNs: Long = System.nanoTime()) {
        check(state == TransitionState.READY_TO_COMMIT)
        check(!t0CommitExpired(nowNs)) { "T0_PRESENT_TIMEOUT:${T0_PRESENT_TIMEOUT_MS}ms" }
        t0PresentStartNs = nowNs
        state = TransitionState.AWAITING_T0_PRESENT
    }

    fun confirmFinalPresentation(nowNs: Long = System.nanoTime()): FrameParams {
        check(state == TransitionState.FINAL_PRESENT_PENDING) { "Cannot complete before final frame: $state" }
        if (finalPresentPendingStartNs > 0L &&
            nowNs - finalPresentPendingStartNs > FINAL_PRESENT_TIMEOUT_MS * 1_000_000L
        ) {
            fail(TransitionErrorCode.FINAL_PRESENT_TIMEOUT, "FINAL_PRESENT_TIMEOUT:${FINAL_PRESENT_TIMEOUT_MS}ms")
            return zeroFrame(TransitionState.RECOVERING)
        }
        state = TransitionState.COMPLETE
        lastAnimationTickNs = nowNs
        return evaluateAtElapsedMs(durationMs.toFloat(), durationMs, TransitionState.COMPLETE)
    }

    @Synchronized
    fun pauseClock(nowNs: Long = System.nanoTime()) {
        if (pausedAtNs > 0L || !isAnimating) return
        pausedFrame = update(nowNs)
        pausedAtNs = nowNs
    }

    @Synchronized
    fun resumeClock(nowNs: Long = System.nanoTime()): Long {
        if (pausedAtNs <= 0L) return 0L
        val pausedDuration = (nowNs - pausedAtNs).coerceAtLeast(0L)
        if (preparationStartNs > 0L) preparationStartNs += pausedDuration
        if (runStartNs > 0L) runStartNs += pausedDuration
        if (lastAnimationTickNs > 0L) lastAnimationTickNs += pausedDuration
        if (readyToCommitStartNs > 0L) readyToCommitStartNs += pausedDuration
        if (t0PresentStartNs > 0L) t0PresentStartNs += pausedDuration
        if (finalPresentPendingStartNs > 0L) finalPresentPendingStartNs += pausedDuration
        pausedAtNs = 0L
        pausedFrame = null
        return pausedDuration
    }

    fun fail(code: TransitionErrorCode, detail: String) {
        lastErrorCode = code
        lastErrorMessage = detail
        state = TransitionState.RECOVERING
    }

    fun finishRecovery() {
        if (state == TransitionState.RECOVERING) state = TransitionState.FAILED
    }

    fun cancel(detail: String = "TRANSITION_CANCELLED") {
        lastErrorCode = TransitionErrorCode.CANCELLED_BY_RETRIGGER
        lastErrorMessage = detail
        state = TransitionState.CANCELLED
        pausedAtNs = 0L
        pausedFrame = null
    }

    fun markContextLost(detail: String = "GL_CONTEXT_RECREATED_DURING_TRANSITION") {
        lastErrorCode = TransitionErrorCode.CONTEXT_LOST
        lastErrorMessage = detail
        state = TransitionState.CONTEXT_LOST
        pausedAtNs = 0L
        pausedFrame = null
    }

    fun resetToIdle() {
        state = TransitionState.IDLE
        currentSpecies = null
        lastErrorCode = null
        lastErrorMessage = null
        preparationStartNs = 0L
        runStartNs = 0L
        lastAnimationTickNs = 0L
        readyToCommitStartNs = 0L
        t0PresentStartNs = 0L
        finalPresentPendingStartNs = 0L
        pausedAtNs = 0L
        pausedFrame = null
    }

    companion object {
        const val DEFAULT_DURATION_MS = 3200L
        const val DEFAULT_PREPARE_TIMEOUT_MS = 30_000L
        const val DEFAULT_WATCHDOG_MS = 8_000L
        const val T0_PRESENT_TIMEOUT_MS = 1_000L
        const val FINAL_PRESENT_TIMEOUT_MS = 1_000L

        fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            if (edge1 <= edge0) return if (x >= edge1) 1f else 0f
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        fun evaluateAtElapsedMs(
            elapsedMs: Float,
            durationMs: Long = DEFAULT_DURATION_MS,
            state: TransitionState = if (elapsedMs >= durationMs) TransitionState.FINAL_PRESENT_PENDING else TransitionState.RUNNING,
        ): FrameParams {
            val clamped = elapsedMs.coerceIn(0f, durationMs.toFloat())
            val progress = (clamped / durationMs.toFloat()).coerceIn(0f, 1f)
            val orbErase = smoothstep(KeyframeId.KF02.timeMs.toFloat(), KeyframeId.KF03.timeMs.toFloat(), clamped)
            val particleIn = smoothstep(KeyframeId.KF02.timeMs.toFloat(), 500f, clamped)
            val particleOut = 1f - smoothstep(2860f, KeyframeId.KF06.timeMs.toFloat(), clamped)
            val skeleton = smoothstep(KeyframeId.KF03.timeMs.toFloat(), KeyframeId.KF04.timeMs.toFloat(), clamped)
            val glyphCompletion = smoothstep(KeyframeId.KF04.timeMs.toFloat(), KeyframeId.KF05.timeMs.toFloat(), clamped)
            val particleAlpha = (particleIn * particleOut * (1f - glyphCompletion)).coerceIn(0f, 1f)
            val nearest = KeyframeId.entries.minBy { kotlin.math.abs(it.timeMs - clamped) }
            return FrameParams(
                state = state,
                elapsedMs = clamped,
                progress = progress,
                orbErase = orbErase,
                particleIn = particleIn,
                particleOut = particleOut,
                particleAlpha = particleAlpha,
                glyphCompletionProgress = glyphCompletion,
                particleMorph = skeleton,
                glyphSkeletonProgress = skeleton,
                nearestKeyframe = nearest,
            )
        }

        private fun zeroFrame(state: TransitionState) = FrameParams(
            state = state,
            elapsedMs = 0f,
            progress = 0f,
            orbErase = 0f,
            particleIn = 0f,
            particleOut = 1f,
            particleAlpha = 0f,
            glyphCompletionProgress = 0f,
            particleMorph = 0f,
            glyphSkeletonProgress = 0f,
            nearestKeyframe = KeyframeId.KF01,
        )
    }
}
