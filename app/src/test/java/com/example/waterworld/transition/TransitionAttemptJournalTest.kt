package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TransitionAttemptJournalTest {
    @Test
    fun journalAtomicallyReplacesThePreviousAttemptStage() {
        val directory = File(System.getProperty("java.io.tmpdir"), "orb-glyph-journal-${UUID.randomUUID()}")
        val file = File(directory, "attempt_journal.json")
        try {
            val journal = TransitionAttemptJournal(file) { source, target ->
                check(source.renameTo(target)) { "Temporary journal rename failed" }
            }
            journal.write(entry(stage = "GLYPH_PREPARATION", state = "PREPARING"))
            journal.write(entry(stage = "GPU_CAPTURE", state = "PREPARING", completed = 9, lastSuccessfulStage = "T0_PRESENT_CONFIRMED"))

            val persisted = journal.read()
            assertNotNull(persisted)
            assertEquals("attempt-1", persisted?.getString("attemptId"))
            assertEquals("GPU_CAPTURE", persisted?.getString("stageId"))
            assertEquals(9, persisted?.getInt("completedCaptureCount"))
            assertEquals("T0_PRESENT_CONFIRMED", persisted?.getString("lastSuccessfulStage"))
            assertTrue(file.isFile)
            assertFalse(File(directory, "attempt_journal.json.tmp").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun entry(stage: String, state: String, completed: Int = 0, lastSuccessfulStage: String? = null) = TransitionAttemptJournalEntry(
        attemptId = "attempt-1",
        attemptStartedNs = 10L,
        selectedSpecies = "crucian_carp",
        seed = 42L,
        stageId = stage,
        businessState = state,
        evidenceState = "RECORDING",
        lastProgressNs = 12L,
        completedCaptureCount = completed,
        prewarmId = "prewarm-1",
        snapshotFingerprint = "fingerprint-1",
        lastSuccessfulStage = lastSuccessfulStage,
    )
}
