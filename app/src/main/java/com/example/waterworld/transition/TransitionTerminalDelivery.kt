package com.example.waterworld.transition

/** Keeps the UI/business terminal callback observable before any Evidence finalization work is queued. */
internal object TransitionTerminalDelivery {
    fun publishBusinessThenQueueEvidence(
        publishBusinessTerminal: () -> Unit,
        queueEvidenceFinalization: () -> Unit,
    ) {
        publishBusinessTerminal()
        queueEvidenceFinalization()
    }
}
