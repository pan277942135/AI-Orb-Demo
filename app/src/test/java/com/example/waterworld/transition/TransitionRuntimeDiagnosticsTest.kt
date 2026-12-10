package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TransitionRuntimeDiagnosticsTest {
    @Test
    fun preparedCandidateKeepsWorkOutOfClickLatencyMetrics() {
        val diagnostics = TransitionRuntimeDiagnostics(
            attemptId = "prepared-1", attemptGeneration = 1L, prewarmId = "prewarm-1",
            sceneGeneration = 1L, glContextGeneration = 1L, snapshotFingerprint = "snapshot",
            buildRevision = "abc123",
        )
        diagnostics.record("ATTEMPT_PREPARATION_STARTED", 1_000_000_000L)
        diagnostics.record("GLYPH_CPU_BUILD_COMPLETE", 1_200_000_000L)
        diagnostics.record("READY_BUNDLE_PUBLISHED", 2_000_000_000L)
        diagnostics.record("ATTEMPT_READY", 2_100_000_000L)

        val beforeClick = diagnostics.toJson()
        assertTrue(beforeClick.isNull("clickToGlyphReadyMs"))
        assertTrue(beforeClick.isNull("clickToReadyBundleMs"))

        val clickNs = 5_000_000_000L
        diagnostics.markUserTrigger(clickNs)
        diagnostics.record("ORB_TRIGGER_ACCEPTED", clickNs)
        diagnostics.record("READY_BUNDLE_AVAILABLE_AT_CLICK", clickNs)
        diagnostics.record("RUNNING", clickNs + 80_000_000L)
        val afterClick = diagnostics.toJson()
        assertEquals(200.0, afterClick.getDouble("preClickGlyphPreparationMs"), 0.001)
        assertEquals(3_000.0, afterClick.getDouble("readyBundleAgeAtClickMs"), 0.001)
        assertEquals(80.0, afterClick.getDouble("clickToRunningMs"), 0.001)
        assertTrue(afterClick.isNull("clickToGlyphReadyMs"))
        assertTrue(afterClick.isNull("clickToReadyBundleMs"))
    }

    @Test
    fun eventsBindAttemptPrewarmContextAndBuildRevisionAndBoundFrameSamples() {
        val diagnostics = TransitionRuntimeDiagnostics(
            attemptId = "attempt-1", attemptGeneration = 7L, prewarmId = "prewarm-1",
            sceneGeneration = 9L, glContextGeneration = 11L, snapshotFingerprint = "snapshot",
            buildRevision = "abc123",
        )
        diagnostics.record("READY_TO_COMMIT", 2_000_000_000L)
        diagnostics.recordPresentedFrame(3_000_000_000L, 0f, 20L, 0f)
        diagnostics.recordPresentedFrame(3_016_000_000L, 16f, 21L, 0.5f)

        val json = diagnostics.toJson()
        assertEquals("attempt-1", json.getString("attemptId"))
        assertEquals(7L, json.getLong("attemptGeneration"))
        assertEquals("prewarm-1", json.getString("prewarmId"))
        assertEquals("abc123", json.getString("buildRevision"))
        assertEquals(5, json.getJSONArray("events").length())
        val dissolve = json.getJSONArray("events").getJSONObject(4)
        assertEquals("ORB_DISSOLVE_PROGRESS", dissolve.getString("event"))
        assertEquals("attempt-1", dissolve.getString("transitionId"))
        assertEquals(0.5, dissolve.getDouble("orbErase"), 0.001)
        val intervals = json.getJSONObject("frameIntervalsMs")
        assertEquals(1, intervals.getInt("sampleCount"))
        assertEquals(16.0, intervals.getDouble("p50"), 0.001)
        assertTrue(intervals.getString("source").contains("not display scanout"))

        repeat(TransitionRuntimeDiagnostics.MAX_EVENTS + 10) { index -> diagnostics.record("EVENT_$index") }
        assertEquals(TransitionRuntimeDiagnostics.MAX_EVENTS, diagnostics.toJson().getJSONArray("events").length())
        assertFalse(diagnostics.toJson().getJSONArray("events").getJSONObject(0).getString("event") == "READY_TO_COMMIT")
    }
}
