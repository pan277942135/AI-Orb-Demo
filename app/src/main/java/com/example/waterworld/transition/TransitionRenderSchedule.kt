package com.example.waterworld.transition

/** Live scene frame scheduling; off-screen prewarm is serviced through GL queue events. */
internal object TransitionRenderSchedule {
    fun shouldRenderContinuously(
        pageReady: Boolean,
        motionPlaying: Boolean,
        transitionActive: Boolean,
        pendingPboReadbacks: Int = 0,
        pendingGlCleanup: Boolean = false,
    ): Boolean = pageReady && (
        motionPlaying || transitionActive || pendingPboReadbacks > 0 || pendingGlCleanup
    )
}
