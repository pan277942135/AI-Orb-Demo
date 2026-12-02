package com.example.waterworld

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Staged API36 gates for the pinned, unmodified Main renderer. */
@RunWith(AndroidJUnit4::class)
class Tab3BaselineRenderCaptureTest {

    @Test
    fun baselineActivityReadyAndStableFor60s() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val reportDir = stageDirectory(context)
        mark(context, reportDir, "ACTIVITY_LAUNCH_BEGIN")
        mark(context, reportDir, "SCENE_PREPARATION_BEGIN")
        var lastPageState: WaterWorldPreviewActivity.PageState? = null
        ActivityScenario.launch<WaterWorldPreviewActivity>(
            Intent(context, WaterWorldPreviewActivity::class.java),
        ).use { scenario ->
            mark(context, reportDir, "ACTIVITY_CREATED")
            val deadline = SystemClock.elapsedRealtime() + 90_000L
            var ready = false
            while (SystemClock.elapsedRealtime() < deadline && !ready) {
                scenario.onActivity { activity ->
                    val state = activity.pageState
                    if (state != lastPageState) {
                        mark(context, reportDir, "PAGE_STATE", JSONObject().put("state", state.name))
                        lastPageState = state
                    }
                    ready = state == WaterWorldPreviewActivity.PageState.READY
                    if (state !in setOf(WaterWorldPreviewActivity.PageState.LOADING, WaterWorldPreviewActivity.PageState.READY)) {
                        throw AssertionError("BASELINE_PAGE_FAILED:${state.name}:${activity.lastErrorMessageForTest()}")
                    }
                }
                if (!ready) Thread.sleep(200L)
            }
            assertTrue("BASELINE_ACTIVITY_NOT_READY:lastPageState=$lastPageState", ready)
            mark(context, reportDir, "SCENE_PREPARATION_COMPLETE")
            mark(context, reportDir, "PAGE_READY")
            inspectGlSurface(scenario, context, reportDir)
            mark(context, reportDir, "FIRST_FRAME_PRESENTED", JSONObject().put("pageState", lastPageState?.name))
            val stableUntil = SystemClock.elapsedRealtime() + 60_000L
            while (SystemClock.elapsedRealtime() < stableUntil) {
                scenario.onActivity { activity ->
                    assertEquals("PAGE_READY_LOST_DURING_STABILITY_GATE", WaterWorldPreviewActivity.PageState.READY, activity.pageState)
                }
                Thread.sleep(1_000L)
            }
            mark(context, reportDir, "PAGE_READY_STABLE_60S")
        }
        mark(context, reportDir, "ACTIVITY_SCENARIO_CLOSED")
    }

    @Test
    fun captureOriginalMainFinalSceneAtStaticT0() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val stageDir = stageDirectory(context)
        val outputDir = File(
            requireNotNull(context.getExternalFilesDir(null)),
            "tab3_transition_p0_01_v1_3/baseline",
        )
        require(!outputDir.exists()) { "BASELINE_OUTPUT_DIRECTORY_ALREADY_EXISTS: $outputDir" }
        assertTrue(outputDir.mkdirs())

        mark(context, stageDir, "ACTIVITY_LAUNCH_BEGIN")
        mark(context, stageDir, "SCENE_PREPARATION_BEGIN")
        val complete = AtomicReference<Result<Pair<String, JSONObject>>?>()
        val latch = CountDownLatch(1)
        try {
            ActivityScenario.launch<WaterWorldPreviewActivity>(
                Intent(context, WaterWorldPreviewActivity::class.java),
            ).use { scenario ->
                mark(context, stageDir, "ACTIVITY_CREATED")
                val deadline = SystemClock.elapsedRealtime() + 90_000L
                var ready = false
                var lastPageState: WaterWorldPreviewActivity.PageState? = null
                while (SystemClock.elapsedRealtime() < deadline && !ready) {
                    scenario.onActivity { activity ->
                        val state = activity.pageState
                        if (state != lastPageState) {
                            mark(context, stageDir, "PAGE_STATE", JSONObject().put("state", state.name))
                            lastPageState = state
                        }
                        ready = state == WaterWorldPreviewActivity.PageState.READY
                        if (state !in setOf(WaterWorldPreviewActivity.PageState.LOADING, WaterWorldPreviewActivity.PageState.READY)) {
                            throw AssertionError("BASELINE_PAGE_FAILED:${state.name}:${activity.lastErrorMessageForTest()}")
                        }
                    }
                    if (!ready) Thread.sleep(200L)
                }
                assertTrue("BASELINE_ACTIVITY_NOT_READY:lastPageState=$lastPageState", ready)
                mark(context, stageDir, "SCENE_PREPARATION_COMPLETE")
                mark(context, stageDir, "PAGE_READY")
                inspectGlSurface(scenario, context, stageDir)
                mark(context, stageDir, "FIRST_FRAME_PRESENTED", JSONObject().put("pageState", lastPageState?.name))

                scenario.onActivity { activity ->
                    mark(context, stageDir, "STATIC_REFERENCE_MODE_BEGIN")
                    activity.setStaticReferenceMode(true)
                    mark(context, stageDir, "STATIC_REFERENCE_MODE_READY")
                    val surface = privateField(activity, "surface") as GLSurfaceView
                    val preview = requireNotNull(privateField(activity, "preview"))
                    mark(context, stageDir, "GL_QUEUE_EVENT_SUBMITTED")
                    surface.queueEvent {
                        try {
                            mark(context, stageDir, "GL_QUEUE_EVENT_ENTERED", glContextInfo())
                            val renderer = requireNotNull(privateField(preview, "engine")) {
                                "BASELINE_RENDERER_NOT_INITIALIZED"
                            }
                            mark(context, stageDir, "RENDERER_INITIALIZED")
                            val render = renderer.javaClass.getMethod(
                                "render",
                                WaterWorldRenderGraph.DiagnosticMode::class.java,
                                WaterWorldMotionContract.SharedFrameSnapshot::class.java,
                                File::class.java,
                            )
                            mark(context, stageDir, "FINAL_SCENE_RENDER_BEGIN")
                            val telemetry = render.invoke(
                                renderer,
                                WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE,
                                WaterWorldMotionContract.SharedFrameSnapshot.staticZero(),
                                null,
                            ) as JSONObject
                            mark(context, stageDir, "FINAL_SCENE_RENDER_COMPLETE", telemetry)

                            val targetPool = requireNotNull(privateField(renderer, "targetPool"))
                            val target = targetPool.javaClass.getMethod("getFinalTarget").invoke(targetPool)
                            target.javaClass.getMethod("bind").invoke(target)
                            val width = (target.javaClass.getMethod("getSize").invoke(target) as Number).toInt()
                            val height = (target.javaClass.getMethod("getHeight").invoke(target) as Number).toInt()
                            require(width == 1254 && height == 1254) { "BASELINE_CAPTURE_SIZE_MISMATCH:${width}x$height" }

                            val readback = ByteBuffer.allocateDirect(width * height * 4)
                            mark(context, stageDir, "GPU_READBACK_BEGIN", JSONObject().put("width", width).put("height", height))
                            GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readback)
                            val readbackError = GLES30.glGetError()
                            check(readbackError == GLES30.GL_NO_ERROR) { "BASELINE_GPU_READBACK_GL_ERROR:0x${readbackError.toString(16)}" }
                            mark(context, stageDir, "GPU_READBACK_COMPLETE", JSONObject().put("bytes", readback.capacity()).put("glError", "GL_NO_ERROR"))

                            mark(context, stageDir, "PNG_ENCODING_BEGIN", JSONObject().put("width", width).put("height", height))
                            val pixels = IntArray(width * height)
                            for (y in 0 until height) {
                                for (x in 0 until width) {
                                    val index = (y * width + x) * 4
                                    val red = readback.get(index).toInt() and 255
                                    val green = readback.get(index + 1).toInt() and 255
                                    val blue = readback.get(index + 2).toInt() and 255
                                    val alpha = readback.get(index + 3).toInt() and 255
                                    pixels[(height - 1 - y) * width + x] =
                                        (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                                }
                            }
                            val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
                            val png = File(outputDir, "final_scene.png")
                            try {
                                png.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                            } finally {
                                bitmap.recycle()
                            }
                            val sha = sha256(png)
                            mark(context, stageDir, "PNG_ENCODING_COMPLETE", JSONObject().put("sha256", sha).put("bytes", png.length()))

                            mark(context, stageDir, "PNG_VALIDATION_BEGIN")
                            val decoded = android.graphics.BitmapFactory.decodeFile(png.path)
                            check(decoded != null && decoded.width == width && decoded.height == height) {
                                "BASELINE_PNG_VALIDATION_FAILED:${decoded?.width}x${decoded?.height}"
                            }
                            decoded.recycle()
                            mark(context, stageDir, "PNG_VALIDATION_COMPLETE", JSONObject().put("sha256", sha))
                            telemetry
                                .put("finalScenePngSha256", sha)
                                .put("finalScenePngWidth", width)
                                .put("finalScenePngHeight", height)
                                .put("baselineCaptureImplementation", "instrumented-test-equivalent-of-WaterWorldStaticRenderer.captureTarget")
                            File(outputDir, "gpu_telemetry.json").writeText(telemetry.toString(2))
                            File(outputDir, "capture_metadata.json").writeText(
                                JSONObject()
                                    .put("sourceRevision", "UNMODIFIED_MAIN_PARENT_OF_DIAGNOSTIC_COMMIT")
                                    .put("staticReferenceMode", true)
                                    .put("globalTimeSeconds", 0.0)
                                    .put("width", width)
                                    .put("height", height)
                                    .put("finalScenePngSha256", sha)
                                    .put("glContext", EGL14.eglGetCurrentContext().toString())
                                    .toString(2),
                            )
                            mark(context, stageDir, "TELEMETRY_WRITTEN", JSONObject().put("pngSha256", sha))
                            complete.set(Result.success(sha to telemetry))
                        } catch (failure: Throwable) {
                            mark(context, stageDir, "GL_CAPTURE_FAILURE", JSONObject().put("error", failure.toString()))
                            complete.set(Result.failure(failure))
                        } finally {
                            latch.countDown()
                        }
                    }
                    surface.requestRender()
                }
                assertTrue("BASELINE_GL_CAPTURE_TIMEOUT", latch.await(90, TimeUnit.SECONDS))
                val (sha, telemetry) = requireNotNull(complete.get()).getOrThrow()
                assertEquals(1254, telemetry.optInt("canvasWidth", 1254))
                assertTrue(File(outputDir, "final_scene.png").length() > 10_000)
                assertEquals(64, sha.length)
            }
            mark(context, stageDir, "ACTIVITY_SCENARIO_CLOSED")
            mark(context, stageDir, "INSTRUMENTATION_COMPLETE")
        } catch (failure: Throwable) {
            mark(context, stageDir, "INSTRUMENTATION_FAILURE", JSONObject().put("error", failure.toString()))
            throw failure
        }
    }

    private fun inspectGlSurface(
        scenario: ActivityScenario<WaterWorldPreviewActivity>,
        context: Context,
        reportDir: File,
    ) {
        val latch = CountDownLatch(1)
        val result = AtomicReference<JSONObject?>()
        scenario.onActivity { activity ->
            val surface = privateField(activity, "surface") as GLSurfaceView
            mark(context, reportDir, "GL_SURFACE_CREATED")
            mark(context, reportDir, "GL_QUEUE_EVENT_SUBMITTED")
            surface.queueEvent {
                val info = glContextInfo()
                    .put("rendererInitialized", runCatching {
                        val preview = requireNotNull(privateField(activity, "preview"))
                        privateField(preview, "engine") != null
                    }.getOrDefault(false))
                result.set(info)
                mark(context, reportDir, "GL_QUEUE_EVENT_ENTERED", info)
                latch.countDown()
            }
            surface.requestRender()
        }
        assertTrue("BASELINE_GL_QUEUE_EVENT_TIMEOUT", latch.await(15, TimeUnit.SECONDS))
        val info = requireNotNull(result.get())
        File(reportDir, "gl_device_info.json").writeText(info.toString(2) + "\n")
        assertTrue("GLES renderer missing: $info", info.optString("glRenderer").isNotBlank())
        assertTrue("GLES version missing: $info", info.optString("glVersion").isNotBlank())
        assertTrue("EGL context is current: $info", info.optBoolean("eglContextCurrent"))
        assertTrue("production renderer initialized: $info", info.optBoolean("rendererInitialized"))
        mark(context, reportDir, "RENDERER_INITIALIZED", info)
    }

    private fun glContextInfo(): JSONObject = JSONObject()
        .put("glVendor", GLES30.glGetString(GLES30.GL_VENDOR).orEmpty())
        .put("glRenderer", GLES30.glGetString(GLES30.GL_RENDERER).orEmpty())
        .put("glVersion", GLES30.glGetString(GLES30.GL_VERSION).orEmpty())
        .put("eglContext", EGL14.eglGetCurrentContext().toString())
        .put("eglContextCurrent", EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT)

    private fun stageDirectory(context: Context): File =
        File(requireNotNull(context.getExternalFilesDir(null)), "r1_3_api36")

    private fun mark(context: Context, directory: File, stage: String, details: JSONObject = JSONObject()) {
        val memory = runCatching {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val process = manager.runningAppProcesses?.firstOrNull { it.processName == context.packageName }
            val pss = process?.pid?.let { manager.getProcessMemoryInfo(intArrayOf(it)).firstOrNull()?.totalPss }
            JSONObject().put("targetAppPid", process?.pid ?: JSONObject.NULL).put("targetAppPssKb", pss ?: JSONObject.NULL)
        }.getOrDefault(JSONObject().put("targetAppMemory", "NOT_ACCESSIBLE"))
        val event = JSONObject()
            .put("timestampUtc", System.currentTimeMillis())
            .put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
            .put("stage", stage)
            .put("targetPackage", context.packageName)
            .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
            .put("memory", memory)
            .put("details", details)
        runCatching {
            directory.mkdirs()
            synchronized(STAGE_LOCK) { File(directory, "stage-events.jsonl").appendText(event.toString() + "\n") }
        }
        Log.i(STAGE_TAG, event.toString())
    }

    private fun privateField(owner: Any, name: String): Any? {
        val field = owner.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(owner)
    }

    private fun sha256(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes())
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun WaterWorldPreviewActivity.lastErrorMessageForTest(): String =
        runCatching { privateField(this, "lastErrorMessage") as? String }.getOrNull().orEmpty()

    companion object {
        private const val STAGE_TAG = "R1_3_BASELINE_STAGE"
        private val STAGE_LOCK = Any()
    }
}
