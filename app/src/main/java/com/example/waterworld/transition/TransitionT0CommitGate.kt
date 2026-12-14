package com.example.waterworld.transition

/**
 * Keeps the user click and the GL T0 commit as separate milestones. A click consumes a prepared
 * attempt, but the commit is only claimed after the renderer reports READY_TO_COMMIT.
 */
internal class TransitionT0CommitGate {
    private var activeTransitionId: String? = null
    private var submittedTransitionId: String? = null

    @Synchronized
    fun beginAttempt(transitionId: String) {
        require(transitionId.isNotBlank())
        activeTransitionId = transitionId
        submittedTransitionId = null
    }

    @Synchronized
    fun canClaim(transitionId: String): Boolean =
        activeTransitionId == transitionId && submittedTransitionId != transitionId

    @Synchronized
    fun claim(transitionId: String): Boolean {
        if (!canClaim(transitionId)) return false
        submittedTransitionId = transitionId
        return true
    }
}
