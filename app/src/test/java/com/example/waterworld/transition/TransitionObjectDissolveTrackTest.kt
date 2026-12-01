package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TransitionObjectDissolveTrackTest {
    @Test
    fun tracksAdvanceIndependentlyAndReachTheirOwnTerminalState() {
        val first = TransitionObjectDissolve(
            sourceObjectId = "first",
            sourceGroupId = "orb_core:first",
            sourceMaskId = "mask:first",
            sourceSegmentId = null,
            objectIndex = 0,
            renderOrder = 2,
            depthTest = true,
            depthWrite = true,
            blendMode = "OPAQUE",
            releaseStartMs = 0f,
            dissolveDurationMs = 100f,
        )
        val second = first.copy(
            sourceObjectId = "second",
            sourceGroupId = "orb_core:second",
            sourceMaskId = "mask:second",
            objectIndex = 1,
            renderOrder = 3,
            releaseStartMs = 100f,
            dissolveDurationMs = 200f,
        )
        val at50 = listOf(first, second).associate { track ->
            track.sourceObjectId to OrbGlyphTransitionController.smoothstep(
                track.releaseStartMs,
                track.releaseStartMs + track.dissolveDurationMs,
                50f,
            )
        }
        assertEquals(0.5f, at50.getValue("first"), 0.001f)
        assertEquals(0f, at50.getValue("second"), 0.001f)
        val at200 = listOf(first, second).associate { track ->
            track.sourceObjectId to OrbGlyphTransitionController.smoothstep(
                track.releaseStartMs,
                track.releaseStartMs + track.dissolveDurationMs,
                200f,
            )
        }
        assertEquals(1f, at200.getValue("first"), 0.001f)
        assertNotEquals(at200.getValue("first"), at200.getValue("second"))
        assertEquals(0.5f, at200.getValue("second"), 0.001f)
    }
}
