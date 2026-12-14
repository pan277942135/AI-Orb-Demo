package com.example.waterworld

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.example.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Bounded, app-owned runtime evidence for one Tab3 visit. All file I/O is kept off the GL thread. */
internal class WaterWorldTab3Diagnostics(
    private val context: Context,
    private val mainGitSha: String,
    private val monotonicClock: () -> Long = System::nanoTime,
) {
    data class ExportResult(val file: File, val byteCount: Long, val sha256: String)

    val sessionId: String = UUID.randomUUID().toString()
    val startedAtUtc: String = utcNow()
    private val startedAtElapsedMs = SystemClock.elapsedRealtime()
    private val root = File(context.filesDir, "tab3_diagnostics/$sessionId")
    private val screenshotsDir = File(root, "screenshots")
    private val eventFile = File(root, "runtime_events.jsonl")
    private val exceptionFile = File(root, "exceptions.jsonl")
    private val frameFile = File(root, "frame_metrics.csv")
    private val passFile = File(root, "render_pass_metrics.csv")
    private val droppedEvents = AtomicLong(0L)
    private val recentFrameTimes = ArrayDeque<Double>()
    private val frameWindow = mutableListOf<Double>()
    private val passWindow = linkedMapOf<String, MutableList<Double>>()
    private var windowStartNs = 0L
    private var latestStateUpdateNs = 0L
    private var latestTelemetryJson = "{}"
    private var latestSnapshotJson = "{}"
    private val screenshotStates = linkedMapOf<String, String>()
    @Volatile private var closed = false
    @Volatile private var latestExport: File? = null
    @Volatile private var apkSha256Cache: String? = null

    private val io = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(512),
        { runnable -> Thread(runnable, "Tab3Diagnostics-$sessionId").apply { isDaemon = true } },
        { runnable, executor ->
            if (!executor.isShutdown) {
                executor.queue.poll()
                runCatching { executor.execute(runnable) }
                droppedEvents.incrementAndGet()
            }
        },
    )

    init {
        check(root.mkdirs() || root.isDirectory) { "DIAGNOSTICS_SESSION_DIR_CREATE_FAILED:${root.absolutePath}" }
        check(screenshotsDir.mkdirs() || screenshotsDir.isDirectory) { "DIAGNOSTICS_SCREENSHOT_DIR_CREATE_FAILED" }
        frameFile.writeText("timestamp_utc,session_id,frame_count,fps,cpu_mean_ms,cpu_p50_ms,cpu_p95_ms,cpu_p99_ms,cpu_max_ms,gpu_frame_time_status\n")
        passFile.writeText("timestamp_utc,session_id,pass_id,sample_count,cpu_mean_ms,cpu_max_ms\n")
        listOf("initial", "t005s", "t010s", "t020s", "t030s", "t060s").forEach { screenshotStates[it] = "NOT_AVAILABLE" }
        recordEvent("LIFECYCLE", "Activity", "TAB3_SESSION_STARTED", "PASS", JSONObject()
            .put("startedAtUtc", startedAtUtc)
            .put("mainGitSha", mainGitSha.ifBlank { "NOT_AVAILABLE" })
            .put("applicationId", context.packageName))
    }

    fun recordEvent(
        eventType: String,
        component: String,
        eventName: String,
        status: String = "INFO",
        details: JSONObject = JSONObject(),
        durationMs: Double? = null,
    ) {
        val row = JSONObject()
            .put("timestamp", utcNow())
            .put("session_id", sessionId)
            .put("event_type", eventType)
            .put("component", component)
            .put("event_name", eventName)
            .put("status", status)
            .put("details", JSONObject(details.toString()))
        if (durationMs != null && durationMs.isFinite()) row.put("duration_ms", durationMs)
        enqueue { appendRotating(eventFile, row.toString() + "\n", 1_000_000L, 3) }
        if (status == "FAIL" || status == "ERROR") {
            recordException(eventType, component, eventName, status, details)
        }
    }

    fun recordException(
        eventType: String,
        component: String,
        eventName: String,
        status: String,
        details: JSONObject,
        throwable: Throwable? = null,
    ) {
        val row = JSONObject()
            .put("timestamp", utcNow())
            .put("session_id", sessionId)
            .put("event_type", eventType)
            .put("component", component)
            .put("event_name", eventName)
            .put("status", status)
            .put("details", JSONObject(details.toString()))
        if (throwable != null) {
            row.put("exception_class", throwable.javaClass.name)
            row.put("exception_message", throwable.message ?: "")
            row.put("stack_trace", Log.getStackTraceString(throwable).take(24_000))
        }
        enqueue { appendRotating(exceptionFile, row.toString() + "\n", 1_000_000L, 3) }
    }

    /** Called once per presented frame; retains only a one-minute sample window and writes one row/sec. */
    @Synchronized
    fun recordFrame(telemetry: JSONObject, snapshot: WaterWorldDynamicFrameSnapshot, appFrameTimeMs: Double) {
        val nowNs = monotonicClock()
        if (latestStateUpdateNs == 0L || nowNs - latestStateUpdateNs >= 250_000_000L) {
            latestTelemetryJson = telemetry.toString()
            latestSnapshotJson = snapshotToJson(snapshot).toString()
            latestStateUpdateNs = nowNs
        }
        val cpuMs = appFrameTimeMs.takeIf { it.isFinite() && it >= 0.0 }
            ?: telemetry.optDouble("cpuFrameTimeMs", Double.NaN)
        if (!cpuMs.isFinite()) return
        if (windowStartNs == 0L) windowStartNs = nowNs
        frameWindow.add(cpuMs)
        recentFrameTimes.addLast(cpuMs)
        while (recentFrameTimes.size > 3_600) recentFrameTimes.removeFirst()
        val passes = telemetry.optJSONArray("passRecords") ?: JSONArray()
        for (index in 0 until passes.length()) {
            val pass = passes.optJSONObject(index) ?: continue
            val id = pass.optString("passId", "NOT_AVAILABLE")
            val elapsed = pass.optDouble("elapsedCpuMs", Double.NaN)
            if (elapsed.isFinite()) passWindow.getOrPut(id) { mutableListOf() }.add(elapsed)
        }
        if (nowNs - windowStartNs < 1_000_000_000L) return
        val samples = frameWindow.toList()
        val passSamples = passWindow.mapValues { it.value.toList() }
        val rowTime = utcNow()
        val objectState = JSONObject(latestSnapshotJson)
        val seconds = ((nowNs - windowStartNs).coerceAtLeast(1L) / 1_000_000_000.0)
        val fps = samples.size / seconds
        val gpuTimerStatus = telemetry.optString("gpuTimerStatus", telemetry.optString("gpuFrameTimeMs", "GPU_TIMER_UNAVAILABLE"))
        val frameCsv = "$rowTime,$sessionId,${samples.size},${fmt(fps)},${fmt(samples.average())},${fmt(percentile(samples, .50))},${fmt(percentile(samples, .95))},${fmt(percentile(samples, .99))},${fmt(samples.maxOrNull() ?: 0.0)},$gpuTimerStatus\n"
        val passCsv = passSamples.entries.joinToString(separator = "") { (id, values) ->
            "$rowTime,$sessionId,$id,${values.size},${fmt(values.average())},${fmt(values.maxOrNull() ?: 0.0)}\n"
        }
        val perf = JSONObject()
            .put("fps", fps)
            .put("appFrameTimeMsMean", samples.average())
            .put("appFrameTimeMsP50", percentile(samples, .50))
            .put("appFrameTimeMsP95", percentile(samples, .95))
            .put("appFrameTimeMsP99", percentile(samples, .99))
            .put("appFrameTimeMsMax", samples.maxOrNull() ?: 0.0)
            .put("sampleCount", samples.size)
            .put("gpuFrameTimeStatus", gpuTimerStatus)
        frameWindow.clear()
        passWindow.clear()
        windowStartNs = nowNs
        enqueue {
            appendRotating(frameFile, frameCsv, 1_000_000L, 3)
            if (passCsv.isNotEmpty()) appendRotating(passFile, passCsv, 1_000_000L, 3)
            appendRotating(eventFile, eventRow("PERFORMANCE", "Renderer", "PER_SECOND_SUMMARY", "PASS", perf).toString() + "\n", 1_000_000L, 3)
            appendRotating(eventFile, eventRow("OBJECTS", "MotionSnapshot", "PER_SECOND_STATE", "PASS", objectState).toString() + "\n", 1_000_000L, 3)
        }
    }

    @Synchronized
    fun recordScreenshot(
        name: String,
        pngBytes: ByteArray,
        success: Boolean,
        reason: String? = null,
        expectedWidth: Int? = null,
        expectedHeight: Int? = null,
    ) {
        if (name !in screenshotStates) return
        val validation = if (success) validateScreenshotPng(pngBytes, expectedWidth, expectedHeight) else Result.failure(
            IllegalArgumentException(reason ?: "PixelCopy did not succeed"),
        )
        if (validation.isSuccess) {
            screenshotStates[name] = "CAPTURED"
            enqueue {
                val target = File(screenshotsDir, "$name.png")
                target.writeBytes(pngBytes)
                recordEvent("SCREENSHOT", "PixelCopy", "${name.uppercase(Locale.US)}_CAPTURED", "PASS",
                    JSONObject().put("path", "screenshots/${target.name}").put("byteCount", pngBytes.size)
                        .put("width", expectedWidth ?: JSONObject.NULL).put("height", expectedHeight ?: JSONObject.NULL)
                        .put("pixelValidation", "PNG_DECODED_NONBLACK_CONTENT"))
            }
        } else {
            screenshotStates[name] = "NOT_AVAILABLE"
            recordEvent("SCREENSHOT", "PixelCopy", "${name.uppercase(Locale.US)}_NOT_AVAILABLE", "WARN",
                JSONObject().put("reason", reason ?: validation.exceptionOrNull()?.message ?: "Screenshot validation failed"))
        }
    }

    /** Validates and persists the actual SurfaceView buffer used as the T0 presentation receipt. */
    fun recordT0SurfaceProof(
        candidateFrameId: Long,
        pngBytes: ByteArray,
        width: Int,
        height: Int,
    ): Result<String> {
        val validation = validateScreenshotPng(pngBytes, width, height)
        if (validation.isFailure) {
            val error = validation.exceptionOrNull() ?: IllegalArgumentException("T0_PIXELCOPY_VALIDATION_FAILED")
            recordEvent("TRANSITION", "OrbGlyphT0", "T0_PIXELCOPY_IMAGE_INVALID", "WARN", JSONObject()
                .put("candidateFrameId", candidateFrameId)
                .put("width", width)
                .put("height", height)
                .put("reason", error.message ?: error.javaClass.simpleName))
            return Result.failure(error)
        }
        val digest = sha256(pngBytes)
        val fileName = "t0_presented_frame_${candidateFrameId}.png"
        val copy = pngBytes.copyOf()
        enqueue {
            val target = File(screenshotsDir, fileName)
            target.writeBytes(copy)
            recordEvent("TRANSITION", "OrbGlyphT0", "T0_PIXELCOPY_IMAGE_VALIDATED", "PASS", JSONObject()
                .put("candidateFrameId", candidateFrameId)
                .put("width", width)
                .put("height", height)
                .put("byteCount", copy.size)
                .put("pngSha256", digest)
                .put("path", "screenshots/$fileName")
                .put("pixelValidation", "PNG_DECODED_NONBLACK_CONTENT"))
        }
        return Result.success(digest)
    }

    fun recordT0SurfaceProofFailure(candidateFrameId: Long, width: Int, height: Int, reason: String) {
        recordEvent("TRANSITION", "OrbGlyphT0", "T0_PIXELCOPY_ATTEMPT_FAILED", "WARN", JSONObject()
            .put("candidateFrameId", candidateFrameId)
            .put("width", width)
            .put("height", height)
            .put("reason", reason.take(512)))
    }

    private fun validateScreenshotPng(bytes: ByteArray, expectedWidth: Int?, expectedHeight: Int?): Result<Unit> = runCatching {
        require(bytes.size >= PNG_SIGNATURE.size && bytes.copyOfRange(0, PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)) {
            "PNG_SIGNATURE_INVALID"
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "PNG_DIMENSIONS_INVALID" }
        require(expectedWidth == null || bounds.outWidth == expectedWidth) {
            "PNG_WIDTH_MISMATCH:${bounds.outWidth}:expected=$expectedWidth"
        }
        require(expectedHeight == null || bounds.outHeight == expectedHeight) {
            "PNG_HEIGHT_MISMATCH:${bounds.outHeight}:expected=$expectedHeight"
        }
        val sample = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 24 })
            ?: error("PNG_DECODE_FAILED")
        try {
            var litPixels = 0
            var minChannel = 255
            var maxChannel = 0
            for (y in 0 until sample.height) for (x in 0 until sample.width) {
                val pixel = sample.getPixel(x, y)
                val r = (pixel shr 16) and 0xff
                val g = (pixel shr 8) and 0xff
                val b = pixel and 0xff
                minChannel = minOf(minChannel, r, g, b)
                maxChannel = maxOf(maxChannel, r, g, b)
                if (maxOf(r, g, b) >= NONBLACK_CHANNEL_THRESHOLD) litPixels++
            }
            require(litPixels >= MIN_NONBLACK_SAMPLE_PIXELS && maxChannel - minChannel >= MIN_CHANNEL_RANGE) {
                "PNG_BLACK_OR_BLANK_FRAME:litPixels=$litPixels:channelRange=${maxChannel - minChannel}"
            }
        } finally {
            sample.recycle()
        }
    }

    fun recordSafFailure(stage: String, error: Throwable) {
        val details = JSONObject().put("retryable", true)
            .put("message", error.message ?: error.javaClass.simpleName)
        recordEvent("EXPORT", "SAF", stage, "ERROR", details)
        recordException("EXPORT", "SAF", stage, "ERROR", details, error)
    }

    fun markSafResult(result: String, uri: String? = null) {
        recordEvent("EXPORT", "SAF", result, if (result.endsWith("FAILED")) "ERROR" else "INFO",
            JSONObject().put("retryable", true).put("destinationUri", uri ?: JSONObject.NULL))
    }

    fun latestExportFile(): File? = latestExport?.takeIf { it.isFile }

    fun exportZip(): ExportResult {
        flush()
        val apkSha = apkSha256()
        val telemetry = synchronized(this) { JSONObject(latestTelemetryJson) }
        val snapshot = synchronized(this) { JSONObject(latestSnapshotJson) }
        val exportDir = File(root, "export")
        if (exportDir.exists()) exportDir.deleteRecursively()
        check(exportDir.mkdirs() || exportDir.isDirectory) { "DIAGNOSTICS_EXPORT_DIR_CREATE_FAILED" }
        val entries = linkedMapOf<String, File>()
        fun writeText(path: String, content: String): File = File(exportDir, path).apply {
            parentFile?.mkdirs()
            writeText(content)
            entries[path] = this
        }
        fun writeJson(path: String, value: JSONObject): File = writeText(path, value.toString(2) + "\n")
        fun unavailable(reason: String) = JSONObject().put("status", "NOT_AVAILABLE").put("reason", reason)
        fun readJsonFile(file: File): JSONObject? = runCatching {
            if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else null
        }.getOrNull()
        fun csv(values: List<Any?>): String = values.joinToString(",") { csvCell(it) } + "\n"
        val prewarmDirectory = File(
            context.getExternalFilesDir("orb_glyph_prewarm") ?: File(context.filesDir, "orb_glyph_prewarm"),
            "current",
        )
        val prewarmRuntime = readJsonFile(File(prewarmDirectory, "prewarm_runtime_manifest.json"))
        val captureManifest = readJsonFile(File(prewarmDirectory, "transition_mask_capture_manifest.json"))
        val captureProgress = readJsonFile(File(prewarmDirectory, "transition_capture_progress.json"))
        val prewarmCacheManifest = readJsonFile(File(prewarmDirectory, "prewarm_cache_manifest.json"))
        val pboMetrics = prewarmRuntime?.optJSONObject("pboMetrics") ?: JSONObject()
        val pboEvents = pboMetrics.optJSONArray("runtimeEvents") ?: JSONArray()
        val captureRecords = captureManifest?.optJSONArray("masks") ?: captureProgress?.optJSONArray("captures") ?: JSONArray()
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val elapsedMs = (SystemClock.elapsedRealtime() - startedAtElapsedMs).coerceAtLeast(0L)
        val frameSummary = synchronized(this) { recentFrameTimes.toList() }
        val device = JSONObject()
            .put("status", "AVAILABLE")
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("androidRelease", Build.VERSION.RELEASE ?: "NOT_AVAILABLE")
            .put("androidApi", Build.VERSION.SDK_INT)
            .put("applicationId", context.packageName)
            .put("versionCode", version?.let(PackageInfoCompat::getLongVersionCode) ?: JSONObject.NULL)
            .put("versionName", version?.versionName ?: "NOT_AVAILABLE")
        val gpuVendor = telemetry.optString("glVendor", "").ifBlank { "NOT_AVAILABLE" }
        val gpuRenderer = telemetry.optString("glRenderer", "").ifBlank { "NOT_AVAILABLE" }
        val glesVersion = telemetry.optString("glVersion", "").ifBlank { "NOT_AVAILABLE" }
        val backend = telemetry.optString("gpuBackendClassification", telemetry.optString("hardwareGpuVerificationStatus", "")).ifBlank { "NOT_AVAILABLE" }
        val gpu = JSONObject().put("status", if (gpuRenderer == "NOT_AVAILABLE") "NOT_AVAILABLE" else "AVAILABLE")
            .put("vendor", gpuVendor).put("renderer", gpuRenderer).put("backendClass", backend)
            .put("hardwareGpuVerified", if (telemetry.has("hardwareGpuVerified")) telemetry.optBoolean("hardwareGpuVerified") else JSONObject.NULL)
            .put("devicePerformanceVerificationStatus", telemetry.optString("devicePerformanceVerificationStatus", "USER_DEVICE_QA_PENDING"))
            .put("deviceVisualVerificationStatus", telemetry.optString("deviceVisualVerificationStatus", "USER_DEVICE_QA_PENDING"))
        val gles = JSONObject().put("status", if (glesVersion == "NOT_AVAILABLE") "NOT_AVAILABLE" else "AVAILABLE")
            .put("version", glesVersion)
            .put("glslVersion", telemetry.optString("glslVersion", "NOT_AVAILABLE"))
        val runtimeSession = JSONObject()
            .put("schema", "tab3-diagnostics-session/1.0")
            .put("session_id", sessionId)
            .put("started_at_utc", startedAtUtc)
            .put("duration_ms", elapsedMs)
            .put("main_git_sha", mainGitSha.ifBlank { "NOT_AVAILABLE" })
            .put("apk_sha256", apkSha ?: "NOT_AVAILABLE")
            .put("application_id", context.packageName)
            .put("version_code", version?.let(PackageInfoCompat::getLongVersionCode) ?: JSONObject.NULL)
            .put("version_name", version?.versionName ?: "NOT_AVAILABLE")
            .put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("android_api", Build.VERSION.SDK_INT)
            .put("gles_version", glesVersion)
            .put("gpu_vendor", gpuVendor)
            .put("gpu_renderer", gpuRenderer)
            .put("renderer_backend", backend)
            .put("device_performance_verification", telemetry.optString("devicePerformanceVerificationStatus", "USER_DEVICE_QA_PENDING"))
            .put("device_visual_verification", telemetry.optString("deviceVisualVerificationStatus", "USER_DEVICE_QA_PENDING"))
            .put("master_fidelity_config_sha256", telemetry.optString("coreFidelityConfigSha256", "NOT_AVAILABLE"))
            .put("asset_manifest_sha256", assetSha("orb_v3/manifest/ORB_V3_ASSET_MANIFEST.json") ?: "NOT_AVAILABLE")
            .put("dropped_log_events", droppedEvents.get())
            .put("screenshot_status", synchronized(this) {
                JSONObject().apply { screenshotStates.forEach { (name, status) -> put(name, status) } }
            })
            .put("performance_summary", if (frameSummary.isEmpty()) unavailable("No frame samples were recorded") else JSONObject()
                .put("status", "AVAILABLE")
                .put("window", "rolling_60_seconds")
                .put("frame_count", frameSummary.size)
                .put("app_frame_time_ms_p50", percentile(frameSummary, .50))
                .put("app_frame_time_ms_p95", percentile(frameSummary, .95))
                .put("app_frame_time_ms_p99", percentile(frameSummary, .99))
                .put("app_frame_time_ms_max", frameSummary.maxOrNull() ?: 0.0))
            .put("performance_window_seconds", 60)
        writeJson("runtime/session.json", runtimeSession)
        writeDeviceAsset("runtime/runtime_events.jsonl", eventFile, entries)
        writeDeviceAsset("runtime/exceptions.jsonl", exceptionFile, entries)
        writeText("runtime/logcat_filtered.txt", "NOT_AVAILABLE: Android apps cannot read unrestricted system logcat without privileged access. App-owned structured events and exceptions are included in runtime/runtime_events.jsonl and runtime/exceptions.jsonl.\n")
        writeJson("device/device_info.json", device)
        writeJson("device/gpu_info.json", if (gpuRenderer == "NOT_AVAILABLE") unavailable("No completed GL frame was captured") else gpu)
        writeJson("device/gles_info.json", if (glesVersion == "NOT_AVAILABLE") unavailable("No completed GL frame was captured") else gles)
        writeJson("device/renderer_backend.json", JSONObject()
            .put("status", if (backend == "NOT_AVAILABLE") "NOT_AVAILABLE" else "AVAILABLE")
            .put("backend", backend)
            .put("rendererClass", telemetry.optString("rendererClass", "NOT_AVAILABLE"))
            .put("hardwareGpuVerified", if (telemetry.has("hardwareGpuVerified")) telemetry.optBoolean("hardwareGpuVerified") else JSONObject.NULL)
            .put("devicePerformanceVerificationStatus", telemetry.optString("devicePerformanceVerificationStatus", "USER_DEVICE_QA_PENDING"))
            .put("deviceVisualVerificationStatus", telemetry.optString("deviceVisualVerificationStatus", "USER_DEVICE_QA_PENDING"))
            .put("gpuFrameTimeMs", telemetry.opt("gpuFrameTimeMs").let { raw ->
                val numeric = (raw as? Number)?.toDouble()
                if (numeric != null && numeric.isFinite() && numeric >= 0.0) numeric else JSONObject.NULL
            })
            .put("gpuFrameTimeStatus", telemetry.optString("gpuFrameTimeStatus", "GPU_TIMER_UNAVAILABLE")))
        val fidelity = telemetry.optJSONObject("coreFidelity") ?: JSONObject()
        val renderConfig = JSONObject()
            .put("status", if (telemetry.has("coreFidelity")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("coreFidelity", fidelity)
            .put("coreFidelityLoadedFromAssets", if (telemetry.has("coreFidelityLoadedFromAssets")) telemetry.optBoolean("coreFidelityLoadedFromAssets") else JSONObject.NULL)
            .put("coreRaymarchSteps", if (telemetry.has("coreRaymarchSteps")) telemetry.optInt("coreRaymarchSteps") else JSONObject.NULL)
            .put("coreQualityTier", telemetry.optString("coreQualityTier", "NOT_AVAILABLE"))
            .put("residentAlphaMode", telemetry.optString("residentAlphaMode", "NOT_AVAILABLE"))
            .put("residentBlendFunction", telemetry.optString("residentBlendFunction", "NOT_AVAILABLE"))
            .put("fishBodyWaveAmplitudeRatio", 0.22)
            .put("fishBodyWavePrimaryRatio", 0.15)
            .put("fishBodyWaveSecondaryRatio", 0.07)
            .put("fishTailAmplitude", snapshotFishMax(snapshot, "tailAmpPx"))
            .put("residentOrbitSpeedRadPerSecMax", telemetry.optJSONObject("actualRenderParameters")?.optDouble("residentOrbitSpeedRadPerSecMax") ?: JSONObject.NULL)
            .put("plantSwayAmplitudeMaxPx", snapshotMax(snapshot.optJSONArray("plants"), "swayAmpPx"))
            .put("bloomStrength", telemetry.optJSONObject("actualRenderParameters")?.optDouble("bloomStrength") ?: JSONObject.NULL)
            .put("backRefractionStrength", telemetry.optJSONObject("actualRenderParameters")?.optDouble("backRefractionStrength") ?: JSONObject.NULL)
            .put("frontRefractionStrength", telemetry.optJSONObject("actualRenderParameters")?.optDouble("frontRefractionStrength") ?: JSONObject.NULL)
            .put("glassRefractionScale", snapshot.optJSONObject("waterOptics")?.optDouble("glassRefractionScale") ?: JSONObject.NULL)
            .put("actualRenderParameters", telemetry.optJSONObject("actualRenderParameters") ?: JSONObject())
            .put("activeRenderPassCount", telemetry.optInt("passCount", 0))
        writeJson("renderer/render_config.json", renderConfig)
        writeJson("renderer/shader_status.json", JSONObject()
            .put("status", if (telemetry.has("shaderCompileLinkOk")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("compileLinkOk", if (telemetry.has("shaderCompileLinkOk")) telemetry.optBoolean("shaderCompileLinkOk") else JSONObject.NULL)
            .put("shaderPrograms", telemetry.optJSONArray("shaderPrograms") ?: JSONArray())
            .put("shaderProgramCount", telemetry.optInt("shaderProgramCount", 0)))
        writeRotatedCsv("renderer/frame_metrics.csv", frameFile, entries)
        writeRotatedCsv("renderer/render_pass_metrics.csv", passFile, entries)
        writeJson("renderer/gl_errors.json", JSONObject()
            .put("status", if (telemetry.has("glErrorCount")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("glErrorCount", if (telemetry.has("glErrorCount")) telemetry.optInt("glErrorCount") else JSONObject.NULL)
            .put("lastGlError", telemetry.optString("lastGlError", "NOT_AVAILABLE")))
        writeJson("objects/core_metrics.json", JSONObject()
            .put("status", if (snapshot.has("core")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("core", snapshot.optJSONObject("core") ?: JSONObject())
            .put("coreVolumeSliceCount", telemetry.optInt("coreVolumeSliceCount", 0))
            .put("coreVolumeSliceSemantics", telemetry.optString("coreVolumeSliceSemantics", "NOT_AVAILABLE")))
        writeJson("objects/fish_metrics.json", JSONObject()
            .put("status", if (snapshot.has("fish")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("count", snapshot.optJSONArray("fish")?.length() ?: 0)
            .put("bodyWaveAmplitudeRatio", 0.22)
            .put("fish", snapshot.optJSONArray("fish") ?: JSONArray()))
        writeJson("objects/resident_metrics.json", JSONObject()
            .put("status", if (snapshot.has("residents")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("groupCount", snapshot.optJSONArray("residents")?.length() ?: 0)
            .put("meshSegmentCount", 13)
            .put("residentAlphaMode", telemetry.optString("residentAlphaMode", "NOT_AVAILABLE"))
            .put("blendFunction", telemetry.optString("residentBlendFunction", "NOT_AVAILABLE"))
            .put("residents", snapshot.optJSONArray("residents") ?: JSONArray()))
        writeJson("objects/ecology_metrics.json", JSONObject()
            .put("status", if (snapshot.has("plants") || snapshot.has("rocks")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("plants", snapshot.optJSONArray("plants") ?: JSONArray())
            .put("rocks", snapshot.optJSONArray("rocks") ?: JSONArray())
            .put("outerBubbles", snapshot.optJSONArray("outerBubbles") ?: JSONArray())
            .put("innerBubbles", snapshot.optJSONArray("innerBubbles") ?: JSONArray()))
        val assetManifestBytes = readAsset("orb_v3/manifest/ORB_V3_ASSET_MANIFEST.json")
        val masterBytes = readAsset("orb_v3/manifest/MASTER_FIDELITY_V32.json")
        val referenceManifestBytes = readAsset("water_world_v2_1/reference/TAB3_HIGH_FIDELITY_REFERENCE_MANIFEST.json")
        writeText("assets/asset_manifest.json", assetManifestBytes?.toString(Charsets.UTF_8) ?: unavailable("Manifest asset was not readable").toString(2) + "\n")
        writeText("assets/reference_manifest.json", referenceManifestBytes?.toString(Charsets.UTF_8) ?: unavailable("Tab3 visual reference manifest was not packaged").toString(2) + "\n")
        writeJson("assets/derived_asset_manifest.json", telemetry.optJSONObject("derivedAssetManifest") ?: unavailable("Renderer did not provide derived asset fingerprints"))
        writeJson("assets/asset_integrity.json", JSONObject()
            .put("status", if (assetManifestBytes != null && masterBytes != null && referenceManifestBytes != null) "AVAILABLE" else "PARTIAL")
            .put("assetManifestSha256", assetManifestBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("masterFidelitySha256", masterBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("referenceManifestSha256", referenceManifestBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("masterLoadedFromAssets", telemetry.optBoolean("coreFidelityLoadedFromAssets", false))
            .put("coreSliceCount", telemetry.optInt("coreVolumeSliceCount", 0))
            .put("expectedCoreSliceCount", 32)
            .put("coreFidelityConfigSha256", telemetry.optString("coreFidelityConfigSha256", "NOT_AVAILABLE")))
        val referenceManifestJson = referenceManifestBytes?.let { runCatching { JSONObject(it.toString(Charsets.UTF_8)) }.getOrNull() }
        writeJson("assets/source_fingerprints.json", JSONObject()
            .put("status", if (referenceManifestJson != null && assetManifestBytes != null) "AVAILABLE" else "PARTIAL")
            .put("mainGitSha", mainGitSha.ifBlank { "NOT_AVAILABLE" })
            .put("assetManifestSha256", assetManifestBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("masterFidelityConfigSha256", masterBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("referenceManifestSha256", referenceManifestBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("references", referenceManifestJson?.optJSONArray("references") ?: JSONArray())
            .put("sourceAssets", telemetry.optJSONObject("sourceFingerprints") ?: JSONObject()))
        writeText("renderer/actual_uniforms.json", telemetry.optJSONObject("actualCoreUniforms")?.toString(2)?.plus("\n")
            ?: unavailable("Actual Core uniform readback was not provided by the renderer").toString(2) + "\n")
        writeJson("renderer/gpu_timer_metrics.json", telemetry.optJSONObject("gpuTimerMetrics") ?: unavailable("GPU Timer Query is not available or was not sampled"))
        val gpuTimerMetrics = telemetry.optJSONObject("gpuTimerMetrics")
        val gpuTimerSamples = gpuTimerMetrics?.optJSONArray("samples") ?: JSONArray()
        writeText("renderer/gpu_timer_metrics.csv", buildString {
            append("pass_id,duration_ns,query_submitted_at_monotonic_ns,captured_at_monotonic_ns,source\n")
            for (index in 0 until gpuTimerSamples.length()) {
                val sample = gpuTimerSamples.optJSONObject(index) ?: continue
                append(csv(listOf(
                    sample.optString("passId", "NOT_AVAILABLE"),
                    sample.optLong("durationNs").takeIf { sample.has("durationNs") } ?: "NOT_AVAILABLE",
                    sample.optLong("querySubmittedAtMonotonicNs").takeIf { sample.has("querySubmittedAtMonotonicNs") } ?: "NOT_AVAILABLE",
                    sample.optLong("capturedAtMonotonicNs").takeIf { sample.has("capturedAtMonotonicNs") } ?: "NOT_AVAILABLE",
                    sample.optString("source", "NOT_AVAILABLE"),
                )))
            }
            if (gpuTimerSamples.length() == 0) append("NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,${gpuTimerMetrics?.optString("status", "GPU_TIMER_UNAVAILABLE") ?: "GPU_TIMER_UNAVAILABLE"}\n")
        })
        writeJson("objects/resident_geometry_metrics.json", telemetry.optJSONObject("residentGeometryMetrics") ?: unavailable("Resident geometry metrics were not provided"))
        writeJson("objects/resident_motion_metrics.json", snapshot.optJSONObject("residentMotionMetrics") ?: unavailable("Resident motion metrics were not provided"))
        writeJson("objects/fish_geometry_metrics.json", telemetry.optJSONObject("fishGeometryMetrics") ?: unavailable("Fish mesh metrics were not provided"))
        writeJson("objects/fish_motion_metrics.json", JSONObject()
            .put("status", if (snapshot.has("fish")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("fish", snapshot.optJSONArray("fish") ?: JSONArray()))
        val t0Rows = readDeviceLines(eventFile).mapNotNull { line ->
            runCatching { JSONObject(line) }.getOrNull()?.takeIf { row ->
                row.optString("component") == "OrbGlyphT0" || row.optString("event_name").startsWith("T0_")
            }
        }
        writeText("transition/t0_event_chain.jsonl", if (t0Rows.isEmpty()) {
            JSONObject().put("status", "NOT_AVAILABLE").put("reason", "No T0 runtime events were recorded in this session").toString() + "\n"
        } else t0Rows.joinToString("\n", postfix = "\n") { it.toString() })
        writeJson("transition/transition_summary.json", telemetry.optJSONObject("transitionSummary") ?: unavailable("No transition summary was included in renderer telemetry"))
        writeText("transition/t0_frame_metrics.csv", buildString {
            append("timestamp_monotonic_ns,frame_id,event,transition_id,state,presentation_evidence\n")
            t0Rows.forEach { row ->
                val details = row.optJSONObject("details") ?: JSONObject()
                val name = row.optString("event_name", "NOT_AVAILABLE")
                if (name.contains("FRAME") || name.contains("PRESENT")) append(csv(listOf(
                    details.optLong("timestampNs").takeIf { details.has("timestampNs") }
                        ?: details.optLong("monotonicTimestampNs").takeIf { details.has("monotonicTimestampNs") }
                        ?: "NOT_AVAILABLE",
                    details.optLong("presentedFrameId").takeIf { details.has("presentedFrameId") }
                        ?: details.optLong("candidateFrameId").takeIf { details.has("candidateFrameId") }
                        ?: "NOT_AVAILABLE",
                    name,
                    details.optString("transitionId", "NOT_AVAILABLE"),
                    details.optString("state", "NOT_AVAILABLE"),
                    details.optString("presentationEvidence", "NOT_AVAILABLE"),
                )))
            }
            if (t0Rows.isEmpty()) append("NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,No T0 frames were recorded\n")
        })

        val pboEventRows = (0 until pboEvents.length()).mapNotNull { pboEvents.optJSONObject(it) }
        fun pboEvent(captureId: String, eventName: String) = pboEventRows.firstOrNull {
            it.optString("captureId") == captureId && it.optString("event") == eventName
        }
        writeText("prewarm/capture_82_items.csv", buildString {
            append("capture_index,capture_id,object_id,capture_type,stage,start_ns,end_ns,duration_ns,pbo_slot_id,fence_status,byte_count,status\n")
            for (index in 0 until captureRecords.length()) {
                val capture = captureRecords.optJSONObject(index) ?: continue
                val captureId = capture.optString("captureId", "NOT_AVAILABLE")
                val objectId = capture.optString("sourceObjectId", capture.optString("objectId", "NOT_AVAILABLE"))
                val captureType = capture.optString("maskType", "NOT_AVAILABLE")
                val indexValue = capture.optInt("captureIndex", index + 1)
                val submitted = pboEvent(captureId, "CAPTURE_SUBMITTED")
                val maskDraw = pboEvent(captureId, "MASK_RENDER_COMPLETE")
                val fence = pboEvent(captureId, "READBACK_COMPLETE")
                val mapCopy = pboEvent(captureId, "PBO_MAP_COMPLETE")
                val failed = pboEvent(captureId, "CAPTURE_FAILED") ?: pboEvent(captureId, "PBO_MAP_FAILED")
                val slot = submitted?.optInt("pboSlotId") ?: fence?.optInt("pboSlotId") ?: mapCopy?.optInt("pboSlotId")
                val byteCount = submitted?.optLong("byteCount") ?: mapCopy?.optLong("byteCount")
                fun stage(name: String, start: Any?, end: Any?, duration: Any?, status: String) {
                    append(csv(listOf(indexValue, captureId, objectId, captureType, name, start, end, duration,
                        slot ?: "NOT_AVAILABLE", when { failed != null -> "FAILED"; fence != null -> "SIGNALED"; submitted != null -> "PENDING"; else -> "NOT_AVAILABLE" },
                        byteCount ?: "NOT_AVAILABLE", status)))
                }
                if (maskDraw != null) {
                    val end = maskDraw.optLong("timestampMonotonicNs")
                    val duration = maskDraw.optLong("durationNs")
                    stage("MASK_RENDER", maskDraw.optLong("startNs"), end, duration, "COMPLETE")
                } else stage("MASK_RENDER", null, null, null, "NOT_AVAILABLE")
                if (submitted != null) {
                    val end = submitted.optLong("timestampMonotonicNs")
                    val duration = submitted.optLong("pboSubmitDurationNs")
                    stage("GPU_COMMAND_SUBMIT_CPU", end - duration, end, duration, "COMPLETE")
                } else stage("GPU_COMMAND_SUBMIT_CPU", null, null, null, "NOT_AVAILABLE")
                if (submitted != null && fence != null) {
                    stage("PBO_FENCE_LATENCY", submitted.optLong("timestampMonotonicNs"), fence.optLong("timestampMonotonicNs"),
                        fence.optLong("fenceLatencyNs").takeIf { fence.has("fenceLatencyNs") } ?: "NOT_AVAILABLE", "SIGNALED")
                } else stage("PBO_FENCE_LATENCY", submitted?.optLong("timestampMonotonicNs"), null, null,
                    if (failed != null) "FAILED" else "NOT_AVAILABLE")
                if (mapCopy != null) {
                    val end = mapCopy.optLong("timestampMonotonicNs")
                    val duration = mapCopy.optLong("mapAndCopyCpuDurationNs")
                    stage("CPU_PBO_MAP_COPY", end - duration, end, duration, "COMPLETE")
                } else stage("CPU_PBO_MAP_COPY", null, null, null, if (failed != null) "FAILED" else "NOT_AVAILABLE")
                val processStart = capture.optLong("maskProcessingStartNs").takeIf { capture.has("maskProcessingStartNs") && !capture.isNull("maskProcessingStartNs") }
                val processEnd = capture.optLong("maskProcessingEndNs").takeIf { capture.has("maskProcessingEndNs") && !capture.isNull("maskProcessingEndNs") }
                stage("CPU_MASK_PROCESSING", processStart, processEnd,
                    capture.optLong("cpuMaskProcessingDurationNs").takeIf { capture.has("cpuMaskProcessingDurationNs") } ?: "NOT_AVAILABLE",
                    capture.optString("status", "NOT_AVAILABLE"))
                stage("CAPTURE_TOTAL", capture.optLong("startNs").takeIf { capture.has("startNs") } ?: "NOT_AVAILABLE",
                    capture.optLong("endNs").takeIf { capture.has("endNs") } ?: "NOT_AVAILABLE",
                    capture.optLong("totalCaptureDurationNs").takeIf { capture.has("totalCaptureDurationNs") } ?: "NOT_AVAILABLE",
                    capture.optString("status", "NOT_AVAILABLE"))
            }
            if (captureRecords.length() == 0) append("NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,ALL,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE: capture manifest unavailable\n")
        })
        writeText("prewarm/pbo_slot_metrics.csv", buildString {
            append("event,capture_id,pbo_slot_id,pbo_buffer_id,timestamp_monotonic_ns,pbo_submit_duration_ns,fence_latency_ns,map_copy_cpu_ns,byte_count,status\n")
            pboEventRows.forEach { event -> append(csv(listOf(
                event.optString("event", "NOT_AVAILABLE"), event.optString("captureId", "NOT_AVAILABLE"),
                event.opt("pboSlotId")?.takeUnless { it === JSONObject.NULL } ?: "NOT_AVAILABLE",
                event.opt("pboBufferId")?.takeUnless { it === JSONObject.NULL } ?: "NOT_AVAILABLE",
                event.optLong("timestampMonotonicNs").takeIf { event.has("timestampMonotonicNs") } ?: "NOT_AVAILABLE",
                event.optLong("pboSubmitDurationNs").takeIf { event.has("pboSubmitDurationNs") } ?: "NOT_AVAILABLE",
                event.optLong("fenceLatencyNs").takeIf { event.has("fenceLatencyNs") } ?: "NOT_AVAILABLE",
                event.optLong("mapAndCopyCpuDurationNs").takeIf { event.has("mapAndCopyCpuDurationNs") } ?: "NOT_AVAILABLE",
                event.optLong("byteCount").takeIf { event.has("byteCount") } ?: "NOT_AVAILABLE",
                event.optString("status", event.optString("failure", "INFO")),
            ))) }
            if (pboEventRows.isEmpty()) append("NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,PREWARM_PBO_EVIDENCE_NOT_AVAILABLE\n")
        })
        writeText("prewarm/fence_metrics.csv", buildString {
            append("event,capture_id,pbo_slot_id,timestamp_monotonic_ns,fence_latency_ns,status\n")
            pboEventRows.filter { it.optString("event") in setOf("FENCE_PENDING", "READBACK_COMPLETE", "CAPTURE_FAILED") }
                .forEach { event -> append(csv(listOf(
                    event.optString("event"), event.optString("captureId", "NOT_AVAILABLE"),
                    event.optInt("pboSlotId").takeIf { event.has("pboSlotId") } ?: "NOT_AVAILABLE",
                    event.optLong("timestampMonotonicNs").takeIf { event.has("timestampMonotonicNs") } ?: "NOT_AVAILABLE",
                    event.optLong("fenceLatencyNs").takeIf { event.has("fenceLatencyNs") } ?: "NOT_AVAILABLE",
                    if (event.optString("event") == "READBACK_COMPLETE") "SIGNALED" else event.optString("event"),
                ))) }
            if (pboEventRows.none { it.optString("event") in setOf("FENCE_PENDING", "READBACK_COMPLETE", "CAPTURE_FAILED") })
                append("NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,PREWARM_FENCE_EVIDENCE_NOT_AVAILABLE\n")
        })
        val prewarmStages = prewarmRuntime?.optJSONObject("prewarmStages") ?: JSONObject()
        val stageTotalMs = prewarmStages.optDouble("totalMs", Double.NaN).takeIf { it.isFinite() }
        val pipelineOutstanding = prewarmRuntime?.optInt("maxCapturePipelineOutstanding")
        val observedPboConcurrency = pboMetrics.optInt("maxInFlightReadbacks").takeIf { pboMetrics.has("maxInFlightReadbacks") }
        val captureFrameBudget = prewarmRuntime?.optJSONObject("captureFrameBudget")
        writeJson("prewarm/capture_frame_budget.json", captureFrameBudget
            ?: unavailable("No GL-thread capture budget samples were included in the prewarm runtime manifest"))
        val budgetFrames = captureFrameBudget?.optJSONArray("frames") ?: JSONArray()
        writeText("prewarm/capture_frame_budget.csv", buildString {
            append("service_frame,start_ns,end_ns,service_cpu_ns,submission_cpu_ns,budget_ns,budget_exceeded,budget_limited,capture_attempts,completed_readbacks,pending_before,pending_after,pbo_in_flight_before,pbo_in_flight_after,pbo_slot_capacity,stop_reason\n")
            for (index in 0 until budgetFrames.length()) {
                val frame = budgetFrames.optJSONObject(index) ?: continue
                append(csv(listOf(
                    frame.optLong("serviceFrame").takeIf { frame.has("serviceFrame") } ?: "NOT_AVAILABLE",
                    frame.optLong("startedAtMonotonicNs").takeIf { frame.has("startedAtMonotonicNs") } ?: "NOT_AVAILABLE",
                    frame.optLong("endedAtMonotonicNs").takeIf { frame.has("endedAtMonotonicNs") } ?: "NOT_AVAILABLE",
                    frame.optLong("serviceCpuNs").takeIf { frame.has("serviceCpuNs") } ?: "NOT_AVAILABLE",
                    frame.optLong("submissionCpuNs").takeIf { frame.has("submissionCpuNs") } ?: "NOT_AVAILABLE",
                    frame.optLong("budgetNs").takeIf { frame.has("budgetNs") } ?: "NOT_AVAILABLE",
                    frame.optBoolean("budgetExceeded"), frame.optBoolean("budgetLimited"),
                    frame.optInt("captureAttempts").takeIf { frame.has("captureAttempts") } ?: "NOT_AVAILABLE",
                    frame.optInt("completedReadbacks").takeIf { frame.has("completedReadbacks") } ?: "NOT_AVAILABLE",
                    frame.optInt("pendingBefore").takeIf { frame.has("pendingBefore") } ?: "NOT_AVAILABLE",
                    frame.optInt("pendingAfter").takeIf { frame.has("pendingAfter") } ?: "NOT_AVAILABLE",
                    frame.optInt("pboInFlightBefore").takeIf { frame.has("pboInFlightBefore") } ?: "NOT_AVAILABLE",
                    frame.optInt("pboInFlightAfter").takeIf { frame.has("pboInFlightAfter") } ?: "NOT_AVAILABLE",
                    frame.optInt("pboSlotCapacity").takeIf { frame.has("pboSlotCapacity") } ?: "NOT_AVAILABLE",
                    frame.optString("stopReason", "NOT_AVAILABLE"),
                )))
            }
            if (budgetFrames.length() == 0) append("NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NOT_AVAILABLE,NO_CAPTURE_FRAME_BUDGET_EVIDENCE\n")
        })
        writeJson("prewarm/prewarm_summary.json", JSONObject()
            .put("status", if (prewarmRuntime == null) "NOT_AVAILABLE" else prewarmRuntime.optString("state", "NOT_AVAILABLE"))
            .put("reason", if (prewarmRuntime == null) "No prewarm runtime manifest was found in the active evidence directory" else JSONObject.NULL)
            .put("prewarmId", prewarmRuntime?.optString("prewarmId", "NOT_AVAILABLE") ?: "NOT_AVAILABLE")
            .put("completedCaptureCount", prewarmRuntime?.let { it.optInt("captureCount", it.optInt("completedCaptureCount", 0)) } ?: 0)
            .put("expectedCaptureCount", 82)
            .put("captureRecordCount", captureRecords.length())
            .put("targetReadyBundleMs", 5000)
            .put("readyBundleDurationMs", stageTotalMs ?: JSONObject.NULL)
            .put("fiveSecondTarget", when { stageTotalMs == null -> "NOT_AVAILABLE"; stageTotalMs <= 5000.0 -> "PASS"; else -> "MISS" })
            .put("prewarmStages", prewarmStages)
            .put("pboMetrics", pboMetrics)
            .put("pboSlotCount", pboMetrics.optInt("pboSlotCount", 0))
            .put("maxCapturePipelineOutstanding", pipelineOutstanding ?: JSONObject.NULL)
            .put("maximumObservedPboInFlight", observedPboConcurrency ?: JSONObject.NULL)
            .put("captureFrameBudget", captureFrameBudget ?: JSONObject().put("status", "NOT_AVAILABLE"))
            .put("pipelinePboConcurrencyGap", if (pipelineOutstanding != null && observedPboConcurrency != null)
                (pipelineOutstanding - observedPboConcurrency).coerceAtLeast(0) else JSONObject.NULL)
            .put("pboSlotUseRatio", if (pboMetrics.optInt("pboSlotCount", 0) > 0)
                pboMetrics.optDouble("maxInFlightReadbacks", 0.0) / pboMetrics.optInt("pboSlotCount") else JSONObject.NULL)
            .put("prewarmStageTimingStatus", if (prewarmStages.length() == 0) "NOT_AVAILABLE" else "MEASURED_STAGE_LEDGER")
            .put("cpuTimingSubstitutedForGpu", false)
            .put("gpuExecutionStatus", gpuTimerMetrics?.optString("status", "NOT_AVAILABLE") ?: "NOT_AVAILABLE"))

        writeJson("transition/ready_bundle_identity.json", JSONObject()
            .put("status", if (telemetry.optJSONObject("orbGlyphTransition")?.optBoolean("readyBundleValid", false) == true) "VALID" else "NOT_AVAILABLE")
            .put("transitionId", telemetry.optJSONObject("orbGlyphTransition")?.optString("transitionId", "NOT_AVAILABLE") ?: "NOT_AVAILABLE")
            .put("readyBundleIdentitySha256", telemetry.optJSONObject("orbGlyphTransition")?.optString("readyBundleIdentitySha256", "NOT_AVAILABLE") ?: "NOT_AVAILABLE")
            .put("snapshotFingerprint", telemetry.optJSONObject("orbGlyphTransition")?.optString("snapshotFingerprint", "NOT_AVAILABLE") ?: "NOT_AVAILABLE")
            .put("prewarmId", prewarmRuntime?.optString("prewarmId", "NOT_AVAILABLE") ?: "NOT_AVAILABLE")
            .put("cacheHit", prewarmCacheManifest?.optString("status", "NOT_AVAILABLE") == "CACHE_HIT"))
        val copiedPrewarmEvidence = JSONArray()
        listOf(
            "prewarm_runtime_manifest.json", "transition_mask_capture_manifest.json", "transition_capture_progress.json",
            "prewarm_cache_manifest.json", "core_volume_mapping.json", "resident_union_manifest.json",
            "transition_source_registry.json", "object_mask_layer_manifest.json", "object_mask_atlas_manifest.json",
        ).forEach { name ->
            val source = File(prewarmDirectory, name)
            if (source.isFile) {
                val target = File(exportDir, "prewarm/evidence/$name")
                target.parentFile?.mkdirs()
                source.copyTo(target, overwrite = true)
                entries["prewarm/evidence/$name"] = target
                copiedPrewarmEvidence.put(JSONObject().put("path", "prewarm/evidence/$name").put("status", "COPIED")
                    .put("sizeBytes", target.length()).put("sha256", sha256File(target)))
            } else {
                copiedPrewarmEvidence.put(JSONObject().put("path", "prewarm/evidence/$name").put("status", "NOT_AVAILABLE"))
            }
        }
        writeJson("prewarm/evidence_copy_manifest.json", JSONObject().put("items", copiedPrewarmEvidence))
        val screenshotSnapshot = synchronized(this) { screenshotStates.toMap() }
        writeJson("screenshots/status.json", JSONObject().apply {
            screenshotSnapshot.forEach { (name, status) -> put(name, JSONObject().put("status", status)) }
        })
        synchronized(this) {
            screenshotSnapshot.forEach { (name, status) ->
                val source = File(screenshotsDir, "$name.png")
                if (status == "CAPTURED" && source.isFile) {
                    val copy = File(exportDir, "screenshots/$name.png")
                    copy.parentFile?.mkdirs()
                    source.copyTo(copy, overwrite = true)
                    entries["screenshots/$name.png"] = copy
                }
            }
        }
        screenshotsDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("t0_presented_frame_") && it.name.endsWith(".png") }
            ?.sortedBy { it.name }
            ?.forEach { source ->
                val relativePath = "screenshots/${source.name}"
                val copy = File(exportDir, relativePath)
                copy.parentFile?.mkdirs()
                source.copyTo(copy, overwrite = true)
                entries[relativePath] = copy
            }
        val t0Names = t0Rows.map { it.optString("event_name") }
        val t0Failure = t0Rows.firstOrNull { it.optString("status") in setOf("FAIL", "ERROR") }
        val transitionStatus = when {
            "T0_PRESENT_CONFIRMED" in t0Names -> "T0_PRESENT_CONFIRMED"
            t0Failure != null -> "FAILED:${t0Failure.optString("event_name", "UNKNOWN")}"
            t0Rows.isEmpty() -> "NOT_AVAILABLE"
            else -> "INCOMPLETE_EVENT_CHAIN"
        }
        val appApk = File(context.applicationInfo.sourceDir)
        writeJson("delivery/build_identity.json", JSONObject()
            .put("status", if (appApk.isFile && apkSha != null) "AVAILABLE" else "PARTIAL")
            .put("mainGitSha", mainGitSha.ifBlank { "NOT_AVAILABLE" })
            .put("apkSha256", apkSha ?: "NOT_AVAILABLE")
            .put("apkSizeBytes", if (appApk.isFile) appApk.length() else JSONObject.NULL)
            .put("versionCode", version?.let(PackageInfoCompat::getLongVersionCode) ?: JSONObject.NULL)
            .put("versionName", version?.versionName ?: "NOT_AVAILABLE")
            .put("applicationId", context.packageName)
            .put("signingCertificateSha256", signingCertificateSha256() ?: "NOT_AVAILABLE")
            .put("buildRevision", BuildConfig.BUILD_REVISION))
        writeJson("delivery/acceptance_status.json", JSONObject()
            .put("projectImplementation", "IMPLEMENTED_PENDING_CI")
            .put("phase1HardwareQa", "USER_DEVICE_QA_PENDING")
            .put("phaseBResidents", "IMPLEMENTED_UNVERIFIED_ON_DEVICE")
            .put("phaseCCoreOptics", "IMPLEMENTED_UNVERIFIED_ON_DEVICE")
            .put("phaseDFish", "IMPLEMENTED_UNVERIFIED_ON_DEVICE")
            .put("phaseEEcology", "IMPLEMENTED_UNVERIFIED_ON_DEVICE")
            .put("phaseFPerformance", "GPU_QUERY_PENDING_HARDWARE_SAMPLE")
            .put("transitionRuntimeStatus", transitionStatus)
            .put("transitionFullCycle", "NOT_RUN_DEVICE_UNAVAILABLE")
            .put("diagnosticsZip", "CRC_JSON_JSONL_AND_SHA256_VALIDATED")
            .put("deviceModel", "USER_DEVICE_QA_PENDING"))
        val readme = """Tab3 Runtime Diagnostics

Session: $sessionId
Started UTC: $startedAtUtc
Main Git SHA: ${mainGitSha.ifBlank { "NOT_AVAILABLE" }}
APK SHA-256: ${apkSha ?: "NOT_AVAILABLE"}

This archive contains app-owned structured runtime events, bounded performance samples, renderer/device summaries and any screenshots captured by PixelCopy. logcat_filtered.txt is marked NOT_AVAILABLE when Android blocks app-level system-log access. Missing samples are labeled NOT_AVAILABLE in their JSON status records.

GPU timing is reported only when an actual GPU timer query was sampled; CPU-side renderer timing is identified separately. This archive does not claim hardware GPU visual acceptance.
""".trimIndent() + "\n"
        writeText("README.txt", readme)
        val manifest = JSONObject()
            .put("schema", "tab3-diagnostics-manifest/1.0")
            .put("session_id", sessionId)
            .put("main_git_sha", mainGitSha.ifBlank { "NOT_AVAILABLE" })
            .put("apk_sha256", apkSha ?: "NOT_AVAILABLE")
            .put("application_id", context.packageName)
            .put("version_code", version?.let(PackageInfoCompat::getLongVersionCode) ?: JSONObject.NULL)
            .put("version_name", version?.versionName ?: "NOT_AVAILABLE")
            .put("created_at_utc", utcNow())
            .put("reference_manifest_sha256", referenceManifestBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("device_qa", "USER_DEVICE_QA_PENDING")
            .put("entries", JSONArray().apply {
                entries.toSortedMap().forEach { (path, file) ->
                    put(JSONObject().put("path", path).put("size_bytes", file.length()).put("sha256", sha256File(file)))
                }
            })
        val manifestFile = File(exportDir, "manifest.json")
        manifestFile.writeText(manifest.toString(2) + "\n")
        entries["manifest.json"] = manifestFile
        val archive = File(root, "TAB3_DIAGNOSTICS_${sessionId}.zip")
        createZip(entries, archive)
        validateArchive(archive, sessionId)
        latestExport = archive
        return ExportResult(archive, archive.length(), sha256File(archive))
    }

    fun close() {
        if (closed) return
        flush(requireComplete = false)
        recordEvent("LIFECYCLE", "Activity", "TAB3_SESSION_ENDED", "INFO",
            JSONObject().put("durationMs", (SystemClock.elapsedRealtime() - startedAtElapsedMs).coerceAtLeast(0L)))
        flush(requireComplete = false)
        closed = true
        io.shutdown()
    }

    private fun eventRow(type: String, component: String, name: String, status: String, details: JSONObject): JSONObject =
        JSONObject().put("timestamp", utcNow()).put("session_id", sessionId)
            .put("event_type", type).put("component", component).put("event_name", name)
            .put("status", status).put("details", details)

    private fun enqueue(task: () -> Unit) {
        if (closed) return
        runCatching { io.execute(task) }.onFailure { droppedEvents.incrementAndGet() }
    }

    private fun flush(requireComplete: Boolean = true) {
        if (io.isShutdown) return
        val latch = CountDownLatch(1)
        runCatching { io.execute { latch.countDown() } }
        val flushed = latch.await(10, TimeUnit.SECONDS)
        if (requireComplete) check(flushed) { "DIAGNOSTICS_LOG_FLUSH_TIMEOUT" }
    }

    private fun appendRotating(file: File, content: String, maxBytes: Long, generations: Int) {
        runCatching {
            if (file.exists() && file.length() + content.toByteArray(Charsets.UTF_8).size > maxBytes) {
                for (index in generations downTo 1) {
                    val source = if (index == 1) file else File(file.parentFile, "${file.name}.${index - 1}")
                    val target = File(file.parentFile, "${file.name}.$index")
                    if (target.exists()) target.delete()
                    if (source.exists()) source.renameTo(target)
                }
            }
            file.appendText(content, Charsets.UTF_8)
        }.onFailure { Log.w(TAG, "diagnostic append failed: ${file.name}", it) }
    }

    private fun readDeviceLines(source: File): List<String> =
        runCatching { if (source.isFile) source.readLines(Charsets.UTF_8).filter(String::isNotBlank) else emptyList() }
            .getOrDefault(emptyList())

    private fun writeDeviceAsset(path: String, source: File, entries: MutableMap<String, File>) {
        val target = File(root, "package_snapshot/$path")
        target.parentFile?.mkdirs()
        runCatching {
            if (source.isFile) source.copyTo(target, overwrite = true) else target.writeText("")
            entries[path] = target
            (1..3).forEach { generation ->
                val rotated = File(source.parentFile, "${source.name}.$generation")
                if (rotated.isFile) {
                    val destination = File(root, "package_snapshot/${path.removeSuffix(".jsonl")}_$generation.jsonl")
                    destination.parentFile?.mkdirs()
                    rotated.copyTo(destination, overwrite = true)
                    entries[destination.relativeTo(File(root, "package_snapshot")).path] = destination
                }
            }
        }.onFailure { Log.w(TAG, "diagnostic log snapshot failed: $path", it) }
    }

    private fun writeRotatedCsv(path: String, source: File, entries: MutableMap<String, File>) {
        val target = File(root, "package_snapshot/$path")
        target.parentFile?.mkdirs()
        runCatching { source.copyTo(target, overwrite = true) }.onFailure { target.writeText("") }
        entries[path] = target
        (1..3).forEach { generation ->
            val rotated = File(source.parentFile, "${source.name}.$generation")
            if (rotated.isFile) {
                val destination = File(root, "package_snapshot/${path.removeSuffix(".csv")}_$generation.csv")
                destination.parentFile?.mkdirs()
                rotated.copyTo(destination, overwrite = true)
                entries[destination.relativeTo(File(root, "package_snapshot")).path] = destination
            }
        }
    }

    private fun snapshotToJson(snapshot: WaterWorldDynamicFrameSnapshot): JSONObject {
        fun <T> JSONArray.of(values: Collection<T>, convert: (T) -> JSONObject) {
            values.forEach { put(convert(it)) }
        }
        return JSONObject()
            .put("frameId", snapshot.frameId)
            .put("timeSeconds", snapshot.globalTimeSeconds)
            .put("staticReferenceMode", snapshot.staticReferenceMode)
            .put("motionElementCount", snapshot.elementStates.size)
            .put("motionDependencyCount", snapshot.dependencyStates.size)
            .put("fish", JSONArray().apply { of(snapshot.fishStates.values) { fish ->
                JSONObject().put("id", fish.id).put("drawId", fish.drawId).put("pivotX", fish.pivotX).put("pivotY", fish.pivotY)
                    .put("offsetX", fish.offsetX).put("offsetY", fish.offsetY).put("offsetZ", fish.offsetZ)
                    .put("pitchRad", fish.pitchRad).put("facingScaleX", fish.facingScaleX).put("depthScale", fish.depthScale)
                    .put("tailPhaseRad", fish.tailPhaseRad).put("tailAmpPx", fish.tailAmpPx).put("finPhaseRad", fish.finPhaseRad)
                    .put("finAmpPx", fish.finAmpPx).put("pathProgress", fish.pathProgress)
            } })
            .put("residents", JSONArray().apply { of(snapshot.residentStates.values) { resident ->
                JSONObject().put("id", resident.id).put("groupKey", resident.groupKey).put("drawIds", JSONArray(resident.drawIds))
                    .put("flowPhaseRad", resident.flowPhaseRad).put("flowOffsetU", resident.flowOffsetU)
                    .put("widthPulseScale", resident.widthPulseScale).put("brightnessScale", resident.brightnessScale)
                    .put("occlusionStatus", resident.occlusionStatus).put("flowSpeedPerSec", resident.flowSpeedPerSec)
                    .put("flowActive", resident.flowActive).put("widthAmplitude", resident.widthAmplitude)
                    .put("orbitalEnabled", resident.orbitalEnabled).put("orbitalAngleRad", resident.orbitalAngleRad)
                    .put("orbitalAngularVelocityRadPerSec", resident.orbitalAngularVelocityRadPerSec)
            } })
            .put("plants", JSONArray().apply { of(snapshot.plantStates.values) { plant ->
                JSONObject().put("id", plant.id).put("drawIds", JSONArray(plant.drawIds)).put("swayAmpPx", plant.swayAmpPx)
                    .put("swayPhaseRad", plant.swayPhaseRad).put("leafFlutterAmpPx", plant.leafFlutterAmpPx)
                    .put("waterFlowCoupling", plant.waterFlowCoupling)
            } })
            .put("rocks", JSONArray().apply { of(snapshot.rockStates.values) { rock ->
                JSONObject().put("id", rock.id).put("drawIds", JSONArray(rock.drawIds)).put("offsetX", rock.offsetX)
                    .put("offsetY", rock.offsetY).put("rotationRad", rock.rotationRad)
                    .put("physicallyStationary", rock.physicallyStationary).put("causticsPhaseRad", rock.causticsPhaseRad)
                    .put("causticsGain", rock.causticsGain)
            } })
            .put("outerBubbles", JSONArray().apply { of(snapshot.outerBubbleStates.values) { bubble ->
                JSONObject().put("id", bubble.id).put("drawId", bubble.drawId).put("offsetX", bubble.offsetX)
                    .put("offsetY", bubble.offsetY).put("scaleMul", bubble.scaleMul).put("alphaMul", bubble.alphaMul)
                    .put("cycleProgress", bubble.cycleProgress)
            } })
            .put("innerBubbles", JSONArray().apply { of(snapshot.innerBubbleStates.values) { bubble ->
                JSONObject().put("id", bubble.id).put("drawId", bubble.drawId).put("offsetX", bubble.offsetX)
                    .put("offsetY", bubble.offsetY).put("scaleMul", bubble.scaleMul).put("alphaMul", bubble.alphaMul)
                    .put("cycleProgress", bubble.cycleProgress)
            } })
            .put("waterOptics", JSONObject().put("waterNormalOffsetU", snapshot.waterOptics.waterNormalOffsetU)
                .put("waterNormalOffsetV", snapshot.waterOptics.waterNormalOffsetV).put("causticsPhaseRad", snapshot.waterOptics.causticsPhaseRad)
                .put("lightingShimmerScale", snapshot.waterOptics.lightingShimmerScale)
                .put("glassRefractionScale", snapshot.waterOptics.glassRefractionScale)
                .put("glassFresnelScale", snapshot.waterOptics.glassFresnelScale)
                .put("bloomResponseScale", snapshot.waterOptics.bloomResponseScale))
            .put("core", JSONObject().put("sliceCount", snapshot.coreState.sliceCount).put("sliceSemantics", snapshot.coreState.sliceSemantics)
                .put("rotationAngleDeg", snapshot.coreState.rotationAngleDeg).put("angularVelocityDegPerSec", snapshot.coreState.angularVelocityDegPerSec)
                .put("densityScale", snapshot.coreState.densityScale).put("colorShift", snapshot.coreState.colorShift)
                .put("causticsPhaseRad", snapshot.coreState.causticsPhaseRad).put("filamentStatus", snapshot.coreState.filamentStatus))
    }

    private fun snapshotFishMax(snapshot: JSONObject, key: String): Double =
        snapshot.optJSONArray("fish")?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optDouble(key) }.maxOrNull() } ?: 0.0

    private fun snapshotMax(array: JSONArray?, key: String): Double =
        array?.let { values -> (0 until values.length()).mapNotNull { values.optJSONObject(it)?.optDouble(key) }.maxOrNull() } ?: 0.0

    private fun createZip(files: Map<String, File>, archive: File) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(archive))).use { zip ->
            files.toSortedMap().forEach { (path, file) ->
                if (!file.isFile) return@forEach
                zip.putNextEntry(ZipEntry(path))
                BufferedInputStream(FileInputStream(file)).use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun validateArchive(archive: File, expectedSessionId: String) {
        ZipFile(archive).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            val required = setOf(
                "manifest.json", "README.txt", "runtime/session.json", "runtime/runtime_events.jsonl", "runtime/exceptions.jsonl",
                "runtime/logcat_filtered.txt", "device/device_info.json", "device/gpu_info.json", "device/gles_info.json",
                "device/renderer_backend.json", "renderer/render_config.json", "renderer/shader_status.json",
                "renderer/render_pass_metrics.csv", "renderer/frame_metrics.csv", "renderer/gl_errors.json",
                "objects/core_metrics.json", "objects/fish_metrics.json", "objects/resident_metrics.json", "objects/ecology_metrics.json",
                "assets/asset_manifest.json", "assets/reference_manifest.json", "assets/derived_asset_manifest.json", "assets/asset_integrity.json",
                "objects/resident_geometry_metrics.json", "objects/resident_motion_metrics.json", "objects/fish_geometry_metrics.json", "objects/fish_motion_metrics.json",
                "transition/t0_event_chain.jsonl", "transition/t0_frame_metrics.csv", "prewarm/capture_82_items.csv", "prewarm/pbo_slot_metrics.csv", "prewarm/fence_metrics.csv",
                "prewarm/capture_frame_budget.json", "prewarm/capture_frame_budget.csv",
                "transition/ready_bundle_identity.json", "prewarm/prewarm_summary.json",
                "prewarm/evidence_copy_manifest.json",
                "renderer/actual_uniforms.json", "renderer/gpu_timer_metrics.json", "renderer/gpu_timer_metrics.csv",
                "assets/source_fingerprints.json", "delivery/build_identity.json", "delivery/acceptance_status.json", "screenshots/status.json",
            )
            check(names.containsAll(required)) { "DIAGNOSTICS_ARCHIVE_MISSING_ENTRIES:${required - names}" }
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() })
            check(manifest.optString("session_id") == expectedSessionId) { "DIAGNOSTICS_ARCHIVE_SESSION_MISMATCH" }
            check(manifest.optString("main_git_sha").isNotBlank()) { "DIAGNOSTICS_ARCHIVE_MAIN_SHA_MISSING" }
            check(manifest.optString("apk_sha256").isNotBlank()) { "DIAGNOSTICS_ARCHIVE_APK_SHA_MISSING" }
            val listed = manifest.optJSONArray("entries") ?: JSONArray()
            for (index in 0 until listed.length()) {
                val item = listed.getJSONObject(index)
                val entry = zip.getEntry(item.getString("path")) ?: error("DIAGNOSTICS_MANIFEST_ENTRY_MISSING:${item.getString("path")}")
                val digest = MessageDigest.getInstance("SHA-256")
                val bytes = zip.getInputStream(entry).use { input ->
                    val crc = CRC32()
                    val buffer = ByteArray(8192)
                    var length: Int
                    var total = 0
                    while (input.read(buffer).also { length = it } >= 0) {
                        if (length > 0) { crc.update(buffer, 0, length); digest.update(buffer, 0, length); total += length }
                    }
                    check(crc.value == entry.crc) { "DIAGNOSTICS_CRC_MISMATCH:${entry.name}" }
                    check(total.toLong() == item.optLong("size_bytes")) { "DIAGNOSTICS_SIZE_MISMATCH:${entry.name}" }
                    val actualSha = digest.digest().joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
                    check(actualSha == item.optString("sha256")) { "DIAGNOSTICS_SHA256_MISMATCH:${entry.name}" }
                    total
                }
                check(bytes.toLong() == item.optLong("size_bytes"))
            }
            for (entry in zip.entries().asSequence()) {
                when {
                    entry.name.endsWith(".json") -> zip.getInputStream(entry).bufferedReader().use { JSONObject(it.readText()) }
                    entry.name.endsWith(".jsonl") -> zip.getInputStream(entry).bufferedReader().useLines { lines -> lines.filter { it.isNotBlank() }.forEach { JSONObject(it) } }
                }
            }
            val session = JSONObject(zip.getInputStream(zip.getEntry("runtime/session.json")).bufferedReader().use { it.readText() })
            check(session.optString("session_id") == expectedSessionId) { "DIAGNOSTICS_SESSION_FILE_MISMATCH" }
            check(session.optString("main_git_sha") == manifest.optString("main_git_sha")) { "DIAGNOSTICS_MAIN_SHA_MISMATCH" }
            check(session.optString("apk_sha256") == manifest.optString("apk_sha256")) { "DIAGNOSTICS_APK_SHA_MISMATCH" }
            val reference = JSONObject(zip.getInputStream(zip.getEntry("assets/reference_manifest.json")).bufferedReader().use { it.readText() })
            check(reference.optJSONArray("references") != null) { "DIAGNOSTICS_REFERENCE_MANIFEST_INVALID" }
        }
    }

    private fun apkSha256(): String? {
        apkSha256Cache?.let { return it }
        val apk = File(context.applicationInfo.sourceDir)
        return if (apk.isFile) sha256File(apk).also { apkSha256Cache = it } else null
    }

    private fun signingCertificateSha256(): String? = runCatching {
        val packageInfo = if (Build.VERSION.SDK_INT >= 28) {
            context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNATURES)
        }
        val signature = if (Build.VERSION.SDK_INT >= 28) {
            packageInfo.signingInfo?.apkContentsSigners?.firstOrNull()
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures?.firstOrNull()
        } ?: return null
        sha256(signature.toByteArray())
    }.getOrNull()

    private fun assetSha(path: String): String? = readAsset(path)?.let(::sha256)

    private fun readAsset(path: String): ByteArray? = runCatching { context.assets.open(path).use { it.readBytes() } }.getOrNull()

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }

    private fun fmt(value: Double): String = if (value.isFinite()) String.format(Locale.US, "%.4f", value) else "NOT_AVAILABLE"

    private fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.lastIndex)]
    }

    companion object {
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        private const val NONBLACK_CHANNEL_THRESHOLD = 20
        private const val MIN_NONBLACK_SAMPLE_PIXELS = 3
        private const val MIN_CHANNEL_RANGE = 12
        private const val TAG = "Tab3Diagnostics"
        private fun utcNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
    }
}

private fun csvCell(value: Any?): String {
    val plain = when {
        value == null || value === JSONObject.NULL -> "NOT_AVAILABLE"
        else -> value.toString()
    }
    return if (plain.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
        "\"${plain.replace("\"", "\"\"")}\""
    } else plain
}
