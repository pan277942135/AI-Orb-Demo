package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OrbGlyphReadyBundleGateTest {
    @Test
    fun everyProductionReadyGateBlocksIndependently() {
        val ready = OrbGlyphReadyBundleGate.gateNames.associateWith { true }
        assertTrue(OrbGlyphReadyBundleGate.evaluate(ready).passed)
        OrbGlyphReadyBundleGate.gateNames.forEach { failedGate ->
            val result = OrbGlyphReadyBundleGate.evaluate(ready + (failedGate to false))
            assertFalse("$failedGate must block READY_TO_COMMIT", result.passed)
            assertEquals(listOf(failedGate), result.failedGates)
        }
    }

    @Test
    fun prewarmQueueEventsDoNotRequireLiveSceneFrames() {
        assertFalse(TransitionRenderSchedule.shouldRenderContinuously(
            pageReady = true, motionPlaying = false, transitionActive = false,
        ))
        assertFalse(TransitionRenderSchedule.shouldRenderContinuously(
            pageReady = false, motionPlaying = true, transitionActive = true,
        ))
        assertTrue(TransitionRenderSchedule.shouldRenderContinuously(
            pageReady = true, motionPlaying = false, transitionActive = false,
            pendingPboReadbacks = 1,
        ))
        assertTrue(TransitionRenderSchedule.shouldRenderContinuously(
            pageReady = true, motionPlaying = false, transitionActive = false,
            pendingGlCleanup = true,
        ))
    }

    @Test
    fun attemptLeaseRejectsLateResultsAfterRetriggerAndContextLoss() {
        val owner = TransitionAttemptOwner()
        val first = owner.begin("attempt-1", 7L, 11L)
        assertTrue(owner.isCurrent(first, 7L, 11L))
        val second = owner.begin("attempt-2", 7L, 11L)
        assertFalse(owner.isCurrent(first, 7L, 11L))
        assertTrue(owner.isCurrent(second, 7L, 11L))
        owner.loseContext()
        assertFalse(owner.isCurrent(second, 7L, 11L))
    }

    @Test
    fun sameAttemptIdWithNewGenerationRejectsTheOldWorkerResult() {
        val owner = TransitionAttemptOwner()
        val oldLease = owner.begin("reused-id", 7L, 11L)
        val newLease = owner.begin("reused-id", 7L, 11L)
        assertNotEquals(oldLease.generation, newLease.generation)
        assertFalse(owner.isCurrent(oldLease, 7L, 11L))
        assertTrue(owner.isCurrent(newLease, 7L, 11L))
    }

    @Test
    fun statusSnapshotDoesNotAdvanceBusinessClockAndPresentHasItsOwnDeadline() {
        val controller = OrbGlyphTransitionController()
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(0), 1_000_000_000L)
        controller.markReadyToCommit(1_500_000_000L)
        controller.beginT0Presentation(1_600_000_000L)
        val waiting = controller.snapshot(1_800_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT, waiting.state)
        assertEquals(OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT, controller.state)
        controller.update(2_601_000_001L)
        assertEquals(OrbGlyphTransitionController.TransitionErrorCode.T0_PRESENT_TIMEOUT, controller.lastErrorCode)
        assertEquals(OrbGlyphTransitionController.TransitionState.RECOVERING, controller.state)

        val running = OrbGlyphTransitionController()
        running.beginPreparing(DemoSpeciesCatalog.byIndex(1), 10_000_000_000L)
        running.markReadyToCommit(10_100_000_000L)
        running.beginT0Presentation(10_200_000_000L)
        running.startRunning(10_300_000_000L)
        val status = running.snapshot(10_800_000_000L)
        assertEquals(500f, status.elapsedMs, 0.01f)
        assertEquals(OrbGlyphTransitionController.TransitionState.RUNNING, running.state)
        assertEquals(OrbGlyphTransitionController.TransitionState.RUNNING, running.update(10_800_000_000L).state)
    }

    @Test
    fun preparationBudgetEndsAtReadyToCommitAndT0UsesItsOwnDeadline() {
        val controller = OrbGlyphTransitionController()
        val start = 1_000_000_000L
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(0), start)
        val readyAt = start + 29_500_000_000L
        controller.markReadyToCommit(readyAt)
        controller.beginT0Presentation(readyAt + 1L)
        assertEquals(
            OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT,
            controller.update(readyAt + 900_000_000L).state,
        )
        controller.startRunning(readyAt + 950_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.RUNNING, controller.state)
        assertEquals(null, controller.lastErrorCode)
    }

    @Test
    fun attemptReadyDoesNotExpireAndStartsT0DeadlineOnlyWhenConsumed() {
        val controller = OrbGlyphTransitionController(prepareTimeoutMs = 30_000L)
        val startedAt = 1_000_000_000L
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(0), startedAt)
        controller.markAttemptReady(startedAt + 1_000_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.ATTEMPT_READY, controller.state)
        assertFalse("ATTEMPT_READY holds resources without animating", controller.isAnimating)
        assertEquals(
            OrbGlyphTransitionController.TransitionState.ATTEMPT_READY,
            controller.update(startedAt + 120_000_000_000L).state,
        )
        assertFalse("waiting for a click has no T0 deadline", controller.t0CommitExpired(startedAt + 120_000_000_000L))

        val clickedAt = startedAt + 120_000_000_000L
        controller.activatePreparedAttempt(clickedAt)
        assertEquals(OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT, controller.state)
        assertEquals(OrbGlyphTransitionController.T0_PRESENT_TIMEOUT_MS, controller.t0CommitRemainingMs(clickedAt))
        assertTrue(controller.t0CommitExpired(clickedAt + 1_001_000_000L))
    }

    @Test
    fun pausingAtT0FreezesItsIndependentCommitDeadline() {
        val controller = OrbGlyphTransitionController()
        val readyAt = 10_100_000_000L
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(0), 10_000_000_000L)
        controller.markReadyToCommit(readyAt)
        controller.beginT0Presentation(readyAt + 1L)
        controller.pauseClock(readyAt + 800_000_000L)
        val pauseDuration = 10_000_000_000L
        assertEquals(pauseDuration, controller.resumeClock(readyAt + 800_000_000L + pauseDuration))
        assertEquals(
            OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT,
            controller.update(readyAt + 800_000_000L + pauseDuration + 100_000_000L).state,
        )
        assertEquals(
            OrbGlyphTransitionController.TransitionErrorCode.T0_PRESENT_TIMEOUT,
            controller.update(readyAt + 800_000_000L + pauseDuration + 250_000_000L).let {
                controller.lastErrorCode
            },
        )
    }

    @Test
    fun animationCannotCompleteUntilFinalFramePresentationReceipt() {
        val controller = OrbGlyphTransitionController()
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(2), 1_000_000_000L)
        controller.markReadyToCommit(1_100_000_000L)
        controller.beginT0Presentation(1_200_000_000L)
        controller.startRunning(1_300_000_000L)
        val final = controller.update(4_500_000_000L)
        assertEquals(OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING, final.state)
        assertEquals(OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING, controller.state)
        assertEquals(OrbGlyphTransitionController.TransitionState.COMPLETE, controller.confirmFinalPresentation(4_516_000_000L).state)
    }

    @Test
    fun finalFrameWithoutSuccessfulPresentFailsOnItsOwnDeadline() {
        val controller = OrbGlyphTransitionController()
        controller.beginPreparing(DemoSpeciesCatalog.byIndex(2), 1_000_000_000L)
        controller.markReadyToCommit(1_100_000_000L)
        controller.beginT0Presentation(1_200_000_000L)
        controller.startRunning(1_300_000_000L)
        assertEquals(
            OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING,
            controller.update(4_500_000_000L).state,
        )
        assertEquals(
            OrbGlyphTransitionController.TransitionErrorCode.FINAL_PRESENT_TIMEOUT,
            controller.update(5_501_000_001L).let { controller.lastErrorCode },
        )
        assertEquals(OrbGlyphTransitionController.TransitionState.RECOVERING, controller.state)
    }

    @Test
    fun blockedEvidenceFinalizerCannotDelayBusinessTerminalDelivery() {
        val businessDelivered = CountDownLatch(1)
        val evidenceStarted = CountDownLatch(1)
        val releaseEvidence = CountDownLatch(1)
        val worker = Thread({
            TransitionTerminalDelivery.publishBusinessThenQueueEvidence(
                publishBusinessTerminal = { businessDelivered.countDown() },
                queueEvidenceFinalization = {
                    evidenceStarted.countDown()
                    check(releaseEvidence.await(2, TimeUnit.SECONDS))
                },
            )
        }, "ControlledEvidenceFinalizer")
        worker.start()
        try {
            assertTrue(businessDelivered.await(1, TimeUnit.SECONDS))
            assertTrue(evidenceStarted.await(1, TimeUnit.SECONDS))
            assertTrue("Evidence finalization is still blocked after business delivery", worker.isAlive)
        } finally {
            releaseEvidence.countDown()
            worker.join(1_000L)
        }
    }
}
