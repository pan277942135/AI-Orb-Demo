package com.example.waterworld

import android.opengl.GLSurfaceView
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Captures the unmodified Main FINAL_SCENE FBO at the exact deterministic T=0 snapshot. */
@RunWith(AndroidJUnit4::class)
class Tab3BaselineRenderCaptureTest {

    @Test
    fun captureOriginalMainFinalSceneAtStaticT0() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val outputDir = File(requireNotNull(context.getExternalFilesDir(null)), "tab3_transition_p0_01_v1_3/baseline")
        require(!outputDir.exists()) { "BASELINE_OUTPUT_DIRECTORY_ALREADY_EXISTS: $outputDir" }
        assertTrue(outputDir.mkdirs())

        val complete = AtomicReference<Result<Pair<String, JSONObject>>?>()
        val latch = CountDownLatch(1)
        ActivityScenario.launch<WaterWorldPreviewActivity>(Intent(context, WaterWorldPreviewActivity::class.java)).use { scenario ->
            val deadline = System.currentTimeMillis() + 45_000L
            var ready = false
            while (System.currentTimeMillis() < deadline && !ready) {
                scenario.onActivity { activity ->
                    ready = activity.pageState == WaterWorldPreviewActivity.PageState.READY
                }
                if (!ready) Thread.sleep(200L)
            }
            assertTrue("BASELINE_ACTIVITY_NOT_READY", ready)

            scenario.onActivity { activity ->
                activity.setStaticReferenceMode(true)
                val surface = privateField(activity, "surface") as GLSurfaceView
                val preview = requireNotNull(privateField(activity, "preview"))
                surface.queueEvent {
                    try {
                        val renderer = requireNotNull(privateField(preview, "engine")) {
                            "BASELINE_RENDERER_NOT_INITIALIZED"
                        }
                        val render = renderer.javaClass.getMethod(
                            "render",
                            WaterWorldRenderGraph.DiagnosticMode::class.java,
                            WaterWorldMotionContract.SharedFrameSnapshot::class.java,
                            File::class.java,
                        )
                        val telemetry = render.invoke(
                            renderer,
                            WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE,
                            WaterWorldMotionContract.SharedFrameSnapshot.staticZero(),
                            null,
                        ) as JSONObject
                        val png = File(outputDir, "final_scene.png")
                        val sha256 = renderer.javaClass.getMethod("capture", File::class.java)
                            .invoke(renderer, png) as String
                        File(outputDir, "gpu_telemetry.json").writeText(telemetry.toString(2))
                        File(outputDir, "capture_metadata.json").writeText(
                            JSONObject()
                                .put("sourceRevision", "UNMODIFIED_MAIN_PARENT_OF_DIAGNOSTIC_COMMIT")
                                .put("staticReferenceMode", true)
                                .put("globalTimeSeconds", 0.0)
                                .put("width", 1254)
                                .put("height", 1254)
                                .put("finalScenePngSha256", sha256)
                                .toString(2),
                        )
                        complete.set(Result.success(sha256 to telemetry))
                    } catch (failure: Throwable) {
                        complete.set(Result.failure(failure))
                    } finally {
                        latch.countDown()
                    }
                }
                surface.requestRender()
            }
            assertTrue("BASELINE_GL_CAPTURE_TIMEOUT", latch.await(45, TimeUnit.SECONDS))
        }

        val (sha, telemetry) = requireNotNull(complete.get()).getOrThrow()
        assertEquals(1254, telemetry.optInt("canvasWidth", 1254))
        assertTrue(File(outputDir, "final_scene.png").length() > 10_000)
        assertEquals(64, sha.length)
    }

    private fun privateField(owner: Any, name: String): Any? {
        val field = owner.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(owner)
    }
}
