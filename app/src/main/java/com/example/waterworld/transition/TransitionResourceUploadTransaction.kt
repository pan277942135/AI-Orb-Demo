package com.example.waterworld.transition

/** Publishes per-attempt GPU resources only after every real upload and ReadyBundle gate succeeds. */
internal class TransitionResourceUploadTransaction(
    private val uploadSteps: List<() -> Unit>,
    private val rollback: () -> Unit,
) {
    enum class State { NEW, STAGED, PUBLISHED, ROLLED_BACK }

    var state: State = State.NEW
        private set

    fun stage() {
        check(state == State.NEW) { "RESOURCE_TRANSACTION_NOT_NEW:$state" }
        try {
            uploadSteps.forEach { it() }
            state = State.STAGED
        } catch (failure: Throwable) {
            rollbackOnce()
            throw failure
        }
    }

    fun publish(readyBundlePassed: Boolean): Boolean {
        check(state == State.STAGED) { "RESOURCE_TRANSACTION_NOT_STAGED:$state" }
        if (!readyBundlePassed) {
            rollbackOnce()
            return false
        }
        state = State.PUBLISHED
        return true
    }

    fun rollbackOnce() {
        if (state == State.ROLLED_BACK || state == State.PUBLISHED) return
        try {
            rollback()
        } finally {
            state = State.ROLLED_BACK
        }
    }
}
