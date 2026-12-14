package com.example.waterworld.transition

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionT0CommitGateTest {
    @Test
    fun clickDoesNotConsumeTheReadyCommitClaim() {
        val gate = TransitionT0CommitGate()
        gate.beginAttempt("transition-1")

        // Click acceptance is not a T0 commit. READY_TO_COMMIT may claim it once afterwards.
        assertTrue(gate.canClaim("transition-1"))
        assertTrue(gate.claim("transition-1"))
        assertFalse(gate.canClaim("transition-1"))
        assertFalse(gate.claim("transition-1"))
    }

    @Test
    fun aNewAttemptGetsAnIndependentCommitClaim() {
        val gate = TransitionT0CommitGate()
        gate.beginAttempt("transition-1")
        assertTrue(gate.claim("transition-1"))

        gate.beginAttempt("transition-2")
        assertTrue(gate.canClaim("transition-2"))
        assertFalse(gate.claim("transition-1"))
        assertTrue(gate.claim("transition-2"))
    }
}
