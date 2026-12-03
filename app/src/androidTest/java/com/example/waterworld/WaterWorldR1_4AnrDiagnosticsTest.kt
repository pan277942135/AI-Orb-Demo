package com.example.waterworld

import com.example.R
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Separates direct production Activity launch from ActivityScenario lifecycle orchestration. */
@RunWith(AndroidJUnit4::class)
class WaterWorldR1_4AnrDiagnosticsTest {
    @Test
    fun directActivityLaunchReachesReadyWithoutActivityScenario() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val readyButtonLabel = target.getString(R.string.water_world_orb_glyph_trigger)
        target.startActivity(
            Intent(target, WaterWorldPreviewActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val deadline = System.nanoTime() + 90_000_000_000L
        var lastEnabled: Boolean? = null
        while (System.nanoTime() < deadline) {
            val button = device.findObject(By.descContains(readyButtonLabel))
            lastEnabled = button?.isEnabled
            if (lastEnabled == true) return
            Thread.sleep(200L)
        }
        error("DIRECT_ACTIVITY_READY_TIMEOUT:buttonEnabled=$lastEnabled label=$readyButtonLabel")
    }

    @Test
    fun activityScenarioPauseResumeLifecycleIsIsolated() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(target, WaterWorldPreviewActivity::class.java)
        ActivityScenario.launch<WaterWorldPreviewActivity>(intent).use { scenario ->
            waitForReady(scenario)
            val pauseStartedAtMs = SystemClock.elapsedRealtime()
            scenario.moveToState(Lifecycle.State.STARTED)
            val pauseCallDurationMs = SystemClock.elapsedRealtime() - pauseStartedAtMs
            assertTrue(
                "ActivityScenario pause call waited ${pauseCallDurationMs}ms for GLSurfaceView",
                pauseCallDurationMs < 1_000L,
            )
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitForReady(scenario)
            scenario.onActivity { activity ->
                assertEquals(WaterWorldPreviewActivity.PageState.READY, activity.pageState)
            }
        }
    }

    private fun waitForReady(scenario: ActivityScenario<WaterWorldPreviewActivity>) {
        val deadline = System.nanoTime() + 90_000_000_000L
        var state: WaterWorldPreviewActivity.PageState? = null
        while (System.nanoTime() < deadline) {
            scenario.onActivity { state = it.pageState }
            if (state == WaterWorldPreviewActivity.PageState.READY) return
            Thread.sleep(200L)
        }
        assertNotNull("Water World never entered READY; final state=$state", state)
        assertTrue("Water World PageState=$state", state == WaterWorldPreviewActivity.PageState.READY)
    }
}
