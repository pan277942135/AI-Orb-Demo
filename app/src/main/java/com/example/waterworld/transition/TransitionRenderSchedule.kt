package com.example.waterworld.transition

/** Shared UI/render-thread scheduling decision, including off-screen prewarm while playback is paused. */
internal object TransitionRenderSchedule {
    fun shouldRenderContinuously(
        pageReady: Boolean,
        motionPlaying: Boolean,
        transitionActive: Boolean,
        prewarmCapturing: Boolean,
        pendingPboReadbacks: Int = 0,
        pendingGlCleanup: Boolean = false,
    ): Boolean = pageReady && (
        motionPlaying || transitionActive || prewarmCapturing || pendingPboReadbacks > 0 || pendingGlCleanup
    )
}
