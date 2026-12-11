package com.example.waterworld

import android.content.Intent
import android.opengl.EGL14
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Field
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Captures static production FISH-pass output on the app's real GLES renderer. */
@RunWith(AndroidJUnit4::class)
class FourFishStaticRenderCaptureTest {

    @Test
    fun captureStaticFishPassAndPerFishIsolation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val outputDir = File(requireNotNull(context.getExternalFilesDir(null)), "fourfish_static_t0")
        if (outputDir.exists()) outputDir.deleteRecursively()
        assertTrue("FOURFISH_OUTPUT_DIRECTORY_CREATE_FAILED", outputDir.mkdirs())

        val result = AtomicReference<Result<JSONObject>?>()
        val latch = CountDownLatch(1)
        ActivityScenario.launch<WaterWorldPreviewActivity>(
            Intent(context, WaterWorldPreviewActivity::class.java),
        ).use { scenario ->
            val deadline = SystemClock.elapsedRealtime() + 90_000L
            var ready = false
            while (SystemClock.elapsedRealtime() < deadline && !ready) {
                scenario.onActivity { activity ->
                    if (activity.pageState !in setOf(
                            WaterWorldPreviewActivity.PageState.LOADING,
                            WaterWorldPreviewActivity.PageState.READY,
                        )
                    ) {
                        throw AssertionError("FOURFISH_PAGE_FAILED:${activity.pageState}")
                    }
                    ready = activity.pageState == WaterWorldPreviewActivity.PageState.READY
                }
                if (!ready) Thread.sleep(200L)
            }
            assertTrue("FOURFISH_PAGE_NOT_READY", ready)

            scenario.onActivity { activity ->
                activity.setStaticReferenceMode(true)
                val surface = privateField(activity, "surface") as GLSurfaceView
                val preview = requireNotNull(privateField(activity, "preview"))
                surface.queueEvent {
                    try {
                        val renderer = requireNotNull(privateField(preview, "engine")) {
                            "FOURFISH_PRODUCTION_RENDERER_NOT_INITIALIZED"
                        }
                        val render = renderer.javaClass.getMethod(
                            "render",
                            WaterWorldRenderGraph.DiagnosticMode::class.java,
                            WaterWorldMotionContract.SharedFrameSnapshot::class.java,
                            File::class.java,
                        )
                        val capture = renderer.javaClass.getMethod("capture", File::class.java)
                        val passMap = privateField(renderer, "drawsByPass") as MutableMap<Any, MutableList<Any>>
                        val fishItems = requireNotNull(passMap[WaterWorldRenderGraph.PassId.FISH]) {
                            "FOURFISH_FISH_PASS_NOT_FOUND"
                        }
                        val allFishItems = ArrayList(fishItems)
                        val fishIdentities = allFishItems.map { describeFishDraw(it, context) }
                        check(fishIdentities.size == 4) { "FOURFISH_EXPECTED_4_DRAW_ITEMS:${fishIdentities.size}:$fishIdentities" }

                        val metadata = JSONObject()
                            .put("schema", "fourfish-static-production-capture/1.0")
                            .put("sourceSha", InstrumentationRegistry.getArguments().getString("sourceSha") ?: "NOT_PROVIDED")
                            .put("packageName", context.packageName)
                            .put("versionName", context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "UNKNOWN")
                            .put("deviceManufacturer", Build.MANUFACTURER)
                            .put("deviceModel", Build.MODEL)
                            .put("apiLevel", Build.VERSION.SDK_INT)
                            .put("glVendor", GLES30.glGetString(GLES30.GL_VENDOR) ?: "UNKNOWN")
                            .put("glRenderer", GLES30.glGetString(GLES30.GL_RENDERER) ?: "UNKNOWN")
                            .put("glVersion", GLES30.glGetString(GLES30.GL_VERSION) ?: "UNKNOWN")
                            .put("eglContext", EGL14.eglGetCurrentContext().toString())
                            .put("pageState", WaterWorldPreviewActivity.PageState.READY.name)
                            .put("captureMode", WaterWorldRenderGraph.DiagnosticMode.PASS_FISH.name)
                            .put("snapshot", "SharedFrameSnapshot.staticZero()")
                            .put("animationClicked", false)
                            .put("fishDraws", JSONArray(fishIdentities))

                        val prewarmStatus = runCatching { privateField(activity, "transitionPrewarmStatus") }.getOrNull()
                        metadata.put("prewarmStatusAtCapture", prewarmStatus?.toString() ?: "NOT_READABLE")
                        val frames = JSONArray()

                        fun capture(name: String, drawItems: List<Any>) {
                            fishItems.clear()
                            fishItems.addAll(drawItems)
                            val before = glStateSnapshot()
                            val telemetry = render.invoke(
                                renderer,
                                WaterWorldRenderGraph.DiagnosticMode.PASS_FISH,
                                WaterWorldMotionContract.SharedFrameSnapshot.staticZero(),
                                null,
                            ) as JSONObject
                            val afterRender = glStateSnapshot()
                            val png = File(outputDir, "$name.png")
                            val sha = capture.invoke(renderer, png) as String
                            check(png.isFile && png.length() > 10_000L) { "FOURFISH_CAPTURE_FILE_INVALID:$name" }
                            val frame = JSONObject()
                                .put("name", name)
                                .put("drawCount", drawItems.size)
                                .put("png", png.name)
                                .put("pngBytes", png.length())
                                .put("pngSha256", sha)
                                .put("drawTelemetry", telemetry)
                                .put("glBefore", before)
                                .put("glAfterRender", afterRender)
                            frames.put(frame)
                        }

                        try {
                            capture("fish_pass_empty", emptyList())
                            for ((index, item) in allFishItems.withIndex()) {
                                val id = fishIdentities[index].getString("objectId")
                                capture("fish_${(index + 1).toString().padStart(2, '0')}_${safeName(id)}", listOf(item))
                            }
                            capture("fish_pass_all", allFishItems)
                        } finally {
                            fishItems.clear()
                            fishItems.addAll(allFishItems)
                        }

                        metadata.put("frames", frames)
                        metadata.put("productionRendererClass", renderer.javaClass.name)
                        metadata.put("captureStartedMonotonicMs", SystemClock.elapsedRealtime())
                        File(outputDir, "capture.json").writeText(metadata.toString(2) + "\n")
                        result.set(Result.success(metadata))
                    } catch (failure: Throwable) {
                        result.set(Result.failure(failure))
                    } finally {
                        latch.countDown()
                    }
                }
                surface.requestRender()
            }
            assertTrue("FOURFISH_GL_CAPTURE_TIMEOUT", latch.await(180, TimeUnit.SECONDS))
        }

        val metadata = requireNotNull(result.get()).getOrThrow()
        assertEquals(4, metadata.getJSONArray("fishDraws").length())
        assertEquals(6, metadata.getJSONArray("frames").length())
    }

    private fun describeFishDraw(item: Any, context: android.content.Context): JSONObject {
        val binding = requireNotNull(fieldValue(item, "binding"))
        val model = requireNotNull(fieldValue(binding, "model")) as FloatArray
        val meshPath = fieldValue(binding, "meshPath").toString()
        val packagedMeshBytes = context.assets.open("water_world_v2_1/$meshPath").use { it.readBytes() }
        val packagedMesh = JSONObject(String(packagedMeshBytes, Charsets.UTF_8))
        return JSONObject()
            .put("objectId", fieldValue(binding, "objectId").toString())
            .put("materialName", fieldValue(binding, "materialName").toString())
            .put("meshPath", meshPath)
            .put("packagedMeshSha256", sha256(packagedMeshBytes))
            .put("packagedMeshVertexCount", packagedMesh.getJSONArray("vertices").length())
            .put("packagedMeshIndexCount", packagedMesh.getJSONArray("indices").length())
            .put("texturePath", fieldValue(binding, "texturePath")?.toString() ?: JSONObject.NULL)
            .put("textureSha256", fieldValue(binding, "textureSha256")?.toString() ?: JSONObject.NULL)
            .put("sourceMeshSha256", runCatching { fieldValue(item, "sourceSha256")?.toString() }.getOrNull() ?: "NOT_EXPOSED_BY_THIS_REVISION")
            .put("textureId", fieldValue(item, "texture") as Int)
            .put("modelMatrix", JSONArray(model.toList()))
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString(separator = "") { byte -> "%02x".format(byte) }

    private fun glStateSnapshot(): JSONObject {
        val activeTexture = glInts(GLES30.GL_ACTIVE_TEXTURE)[0]
        val colorWriteMask = glBools(GLES30.GL_COLOR_WRITEMASK, 4)
        val depthWriteMask = glBools(GLES30.GL_DEPTH_WRITEMASK, 1)[0]
        val activeTextureBindings = JSONArray()
        for (unit in 0..1) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
            activeTextureBindings.put(
                JSONObject()
                    .put("unit", unit)
                    .put("texture2d", glInts(GLES30.GL_TEXTURE_BINDING_2D)[0]),
            )
        }
        GLES30.glActiveTexture(activeTexture)

        val value = JSONObject()
            .put("stencilTest", GLES30.glIsEnabled(GLES30.GL_STENCIL_TEST))
            .put("scissorTest", GLES30.glIsEnabled(GLES30.GL_SCISSOR_TEST))
            .put("depthTest", GLES30.glIsEnabled(GLES30.GL_DEPTH_TEST))
            .put("blend", GLES30.glIsEnabled(GLES30.GL_BLEND))
            .put("colorWriteMask", JSONArray(colorWriteMask.toList()))
            .put("depthWriteMask", depthWriteMask)
            .put("stencilFunc", glInts(GLES30.GL_STENCIL_FUNC)[0])
            .put("stencilRef", glInts(GLES30.GL_STENCIL_REF)[0])
            .put("stencilValueMask", glInts(GLES30.GL_STENCIL_VALUE_MASK)[0])
            .put("stencilWriteMask", glInts(GLES30.GL_STENCIL_WRITEMASK)[0])
            .put("stencilFail", glInts(GLES30.GL_STENCIL_FAIL)[0])
            .put("stencilDepthFail", glInts(GLES30.GL_STENCIL_PASS_DEPTH_FAIL)[0])
            .put("stencilDepthPass", glInts(GLES30.GL_STENCIL_PASS_DEPTH_PASS)[0])
            .put("scissorBox", intsJson(glInts(GLES30.GL_SCISSOR_BOX)))
            .put("framebuffer", glInts(GLES30.GL_FRAMEBUFFER_BINDING)[0])
            .put("viewport", intsJson(glInts(GLES30.GL_VIEWPORT)))
            .put("activeTexture", activeTexture)
            .put("texture2dBindings", activeTextureBindings)
            .put("currentProgram", glInts(GLES30.GL_CURRENT_PROGRAM)[0])
            .put("vertexArray", glInts(GLES30.GL_VERTEX_ARRAY_BINDING)[0])
            .put("arrayBuffer", glInts(GLES30.GL_ARRAY_BUFFER_BINDING)[0])
            .put("elementArrayBuffer", glInts(GLES30.GL_ELEMENT_ARRAY_BUFFER_BINDING)[0])
            .put("packAlignment", glInts(GLES30.GL_PACK_ALIGNMENT)[0])
            .put("unpackAlignment", glInts(GLES30.GL_UNPACK_ALIGNMENT)[0])
            .put("glError", GLES30.glGetError())
        return value
    }

    private fun glInts(parameter: Int): IntArray {
        val count = when (parameter) {
            GLES30.GL_COLOR_WRITEMASK, GLES30.GL_SCISSOR_BOX, GLES30.GL_VIEWPORT -> 4
            else -> 1
        }
        val values = IntArray(count)
        GLES30.glGetIntegerv(parameter, values, 0)
        return values
    }

    private fun glBools(parameter: Int, count: Int): BooleanArray {
        val values = BooleanArray(count)
        GLES30.glGetBooleanv(parameter, values, 0)
        return values
    }

    private fun intsJson(values: IntArray): JSONArray = JSONArray(values.toList())

    private fun privateField(owner: Any, name: String): Any? = field(owner.javaClass, name).get(owner)

    private fun fieldValue(owner: Any, name: String): Any? = field(owner.javaClass, name).get(owner)

    private fun field(type: Class<*>, name: String): Field {
        var current: Class<*>? = type
        while (current != null) {
            try {
                val value = current.getDeclaredField(name)
                value.isAccessible = true
                return value
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        throw NoSuchFieldException("${type.name}.$name")
    }

    private fun safeName(value: String): String = value.replace(Regex("[^A-Za-z0-9_.-]"), "_")
}
