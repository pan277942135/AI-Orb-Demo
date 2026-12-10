package com.example.waterworld

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.example.waterworld.transition.DemoSpeciesCatalog
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.OrbGlyphTransitionRenderer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Hardware/Emulator GPU Instrumentation Test for Tab 3 Orb Dissolve -> Chinese Glyph Formation.
 *
 * Verifies live GLES 3.0 execution in [WaterWorldPreviewActivity], single-shot FBO capture,
 * 4096-particle VBO upload count, continuous 2300ms state machine progression, repeatable triggers,
 * and KF01-KF06 screenshots + JSON telemetry bundle.
 */
@RunWith(AndroidJUnit4::class)
class OrbGlyphTransitionGpuTest {

    @Test
    fun verifyOrbDissolveToChineseGlyphAndRepeatableTrigger() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val outDir = File(requireNotNull(context.getExternalFilesDir(null)), "orb_glyph_transition_evidence")
        outDir.mkdirs()

        val intent = Intent(context, WaterWorldPreviewActivity::class.java)
        ActivityScenario.launch<WaterWorldPreviewActivity>(intent).use { scenario ->
            // 1. Wait for PageState.READY (11 passes + 5 optics + Core 3D Volume)
            val deadline = System.currentTimeMillis() + 30_000L
            var ready = false
            while (System.currentTimeMillis() < deadline && !ready) {
                scenario.onActivity { activity ->
                    ready = activity.pageState == WaterWorldPreviewActivity.PageState.READY
                }
                if (!ready) Thread.sleep(200L)
            }
            assertTrue("Tab 3 must reach PageState.READY before transition test", ready)

            // 2. Wait for the real GPU prewarm before exposing the trigger.
            val prewarmDeadline = System.currentTimeMillis() + 180_000L
            var prewarm: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot? = null
            while (System.currentTimeMillis() < prewarmDeadline && prewarm?.state != "READY") {
                scenario.onActivity { prewarm = it.orbGlyphPrewarmStatusSnapshot }
                if (prewarm?.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")) {
                    error("PREWARM_${prewarm?.state}:${prewarm?.errorCode}:${prewarm?.errorMessage}")
                }
                if (prewarm?.state != "READY") Thread.sleep(200L)
            }
            assertEquals("Prewarm must be READY before the user can start a transition", "READY", prewarm?.state)
            assertEquals(82, prewarm?.completedCaptureCount)

            val attemptReadyDeadline = System.currentTimeMillis() + 720_000L
            var attemptReady: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot? = null
            while (System.currentTimeMillis() < attemptReadyDeadline &&
                attemptReady?.readinessStage != OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY
            ) {
                scenario.onActivity { attemptReady = it.orbGlyphPrewarmStatusSnapshot }
                if (attemptReady?.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")) {
                    error("ATTEMPT_PREPARE_${attemptReady?.state}:${attemptReady?.errorCode}:${attemptReady?.errorMessage}")
                }
                Thread.sleep(200L)
            }
            assertEquals(
                "full production ReadyBundle must be prepared before the trigger is enabled",
                OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY,
                attemptReady?.readinessStage,
            )
            assertTrue("ReadyBundle identity is recorded before click", attemptReady?.readyBundleIdentitySha256?.matches(Regex("[0-9a-f]{64}")) == true)

            // Capture the real ready scene immediately before the click.
            val kf01File = File(outDir, "KF01_ORB_COMPLETE.png")
            assertTrue("Capture KF01", device.takeScreenshot(kf01File))

            // 3. Trigger transition via TopBar button
            val triggerObj = device.wait(
                Until.findObject(By.textContains("解体 → 凝字")),
                5_000L,
            )
            assertNotNull("TopBar trigger button must be visible", triggerObj)
            assertTrue("Trigger is enabled only after the GPU prewarm is READY", triggerObj!!.isEnabled)
            triggerObj.click()

            // 4. Sample KF02..KF06 timestamps across 2300ms transition
            val captures = listOf(
                250L to "KF02_PARTICLE_RELEASE.png",
                800L to "KF03_ORB_DISSOLVE.png",
                1300L to "KF04_PARTICLE_CONVERGE.png",
                1850L to "KF05_GLYPH_FORM.png",
                2450L to "KF06_GLYPH_STABLE.png",
            )
            var lastTime = 0L
            for ((targetMs, name) in captures) {
                val sleepMs = (targetMs - lastTime).coerceAtLeast(50L)
                Thread.sleep(sleepMs)
                lastTime = targetMs
                assertTrue("Capture $name", device.takeScreenshot(File(outDir, name)))
            }

            // 5. Verify COMPLETE state, species name, single upload, single FBO capture
            var firstSpecies: DemoSpeciesCatalog.DemoSpecies? = null
            var completeStatusJson: JSONObject? = null
            val completeDeadline = System.currentTimeMillis() + 5_000L
            var isComplete = false
            while (System.currentTimeMillis() < completeDeadline && !isComplete) {
                scenario.onActivity { activity ->
                    val status = activity.orbGlyphTransitionStatus
                    if (status?.state == OrbGlyphTransitionController.TransitionState.COMPLETE) {
                        isComplete = true
                        firstSpecies = status.species
                        completeStatusJson = status.toJson()
                    }
                }
                if (!isComplete) Thread.sleep(100L)
            }
            assertTrue("Transition must reach COMPLETE", isComplete)
            assertNotNull(firstSpecies)
            assertTrue(firstSpecies!!.displayNameZh.isNotBlank())
            assertEquals(1, completeStatusJson?.optInt("particleUploadCount"))
            assertEquals(1, completeStatusJson?.optInt("sourceCaptureCount"))

            // 6. Verify repeatable click picks a non-repeating second species
            scenario.onActivity { activity ->
                assertTrue("Trigger must re-enable after COMPLETE", activity.isOrbGlyphAnimating.not())
            }
            val repeatBtn = device.wait(Until.findObject(By.textContains("解体 → 凝字")), 5_000L)
            assertNotNull(repeatBtn)
            repeatBtn.click()
            Thread.sleep(2600L)

            var secondSpecies: DemoSpeciesCatalog.DemoSpecies? = null
            scenario.onActivity { activity ->
                secondSpecies = activity.orbGlyphTransitionStatus?.species
                assertFalse(activity.isOrbGlyphAnimating)
            }
            assertNotNull(secondSpecies)
            assertNotEquals(firstSpecies!!.classIndex, secondSpecies!!.classIndex)

            val report = JSONObject()
                .put("firstTransition", completeStatusJson)
                .put("secondSpeciesKey", secondSpecies!!.speciesKey)
                .put("secondSpeciesZh", secondSpecies!!.displayNameZh)
                .put("keyframes", JSONArray(listOf("KF01", "KF02", "KF03", "KF04", "KF05", "KF06")))
            File(outDir, "orb_glyph_transition.json").writeText(report.toString(2))
        }
    }
}
