package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionResourceUploadTransactionTest {
    @Test
    fun partialGpuUploadFailureRollsBackAllStagedResourcesExactlyOnce() {
        val events = mutableListOf<String>()
        val transaction = TransitionResourceUploadTransaction(
            uploadSteps = listOf(
                { events += "particle-uploaded" },
                { events += "stream-upload-failed"; error("STREAM_GPU_UPLOAD_FAILED") },
                { events += "glyph-uploaded" },
            ),
            rollback = { events += "rollback" },
        )

        val failure = runCatching { transaction.stage() }.exceptionOrNull()

        assertEquals("STREAM_GPU_UPLOAD_FAILED", failure?.message)
        assertEquals(TransitionResourceUploadTransaction.State.ROLLED_BACK, transaction.state)
        assertEquals(listOf("particle-uploaded", "stream-upload-failed", "rollback"), events)
        transaction.rollbackOnce()
        assertEquals(1, events.count { it == "rollback" })
    }

    @Test
    fun resourcesPublishOnlyAfterReadyBundlePassesAndRejectedBundleRollsBack() {
        var rollbackCount = 0
        val rejected = TransitionResourceUploadTransaction(listOf({}), { rollbackCount++ })
        rejected.stage()
        assertFalse(rejected.publish(readyBundlePassed = false))
        assertEquals(TransitionResourceUploadTransaction.State.ROLLED_BACK, rejected.state)
        assertEquals(1, rollbackCount)

        val accepted = TransitionResourceUploadTransaction(listOf({}), { rollbackCount++ })
        accepted.stage()
        assertTrue(accepted.publish(readyBundlePassed = true))
        assertEquals(TransitionResourceUploadTransaction.State.PUBLISHED, accepted.state)
        accepted.rollbackOnce()
        assertEquals(1, rollbackCount)
    }
}
