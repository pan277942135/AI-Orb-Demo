package com.example.waterworld

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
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
        listOf("initial", "t005s", "t010s", "t020s").forEach { screenshotStates[it] = "NOT_AVAILABLE" }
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
    fun recordScreenshot(name: String, pngBytes: ByteArray, success: Boolean, reason: String? = null) {
        if (name !in screenshotStates) return
        if (success && pngBytes.isNotEmpty()) {
            screenshotStates[name] = "CAPTURED"
            enqueue {
                val target = File(screenshotsDir, "$name.png")
                target.writeBytes(pngBytes)
                recordEvent("SCREENSHOT", "PixelCopy", "${name.uppercase(Locale.US)}_CAPTURED", "PASS",
                    JSONObject().put("path", "screenshots/${target.name}").put("byteCount", pngBytes.size))
            }
        } else {
            screenshotStates[name] = "NOT_AVAILABLE"
            recordEvent("SCREENSHOT", "PixelCopy", "${name.uppercase(Locale.US)}_NOT_AVAILABLE", "WARN",
                JSONObject().put("reason", reason ?: "PixelCopy returned no image"))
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
        val backend = telemetry.optString("hardwareGpuVerificationStatus", "").ifBlank { "NOT_AVAILABLE" }
        val gpu = JSONObject().put("status", if (gpuRenderer == "NOT_AVAILABLE") "NOT_AVAILABLE" else "AVAILABLE")
            .put("vendor", gpuVendor).put("renderer", gpuRenderer).put("backendClass", backend)
            .put("hardwareGpuVerified", if (telemetry.has("hardwareGpuVerified")) telemetry.optBoolean("hardwareGpuVerified") else JSONObject.NULL)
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
            .put("gpuFrameTimeMs", telemetry.optString("gpuFrameTimeMs", "GPU_TIMER_UNAVAILABLE")))
        val fidelity = telemetry.optJSONObject("coreFidelity") ?: JSONObject()
        val renderConfig = JSONObject()
            .put("status", if (telemetry.has("coreFidelity")) "AVAILABLE" else "NOT_AVAILABLE")
            .put("coreFidelity", fidelity)
            .put("coreFidelityLoadedFromAssets", if (telemetry.has("coreFidelityLoadedFromAssets")) telemetry.optBoolean("coreFidelityLoadedFromAssets") else JSONObject.NULL)
            .put("coreRaymarchSteps", if (telemetry.has("coreRaymarchSteps")) telemetry.optInt("coreRaymarchSteps") else JSONObject.NULL)
            .put("coreQualityTier", telemetry.optString("coreQualityTier", "NOT_AVAILABLE"))
            .put("residentAlphaMode", telemetry.optString("residentAlphaMode", "NOT_AVAILABLE"))
            .put("residentBlendFunction", telemetry.optString("residentBlendFunction", "NOT_AVAILABLE"))
            .put("fishBodyWaveAmplitudeRatio", 0.15)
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
            .put("bodyWaveAmplitudeRatio", 0.15)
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
        writeText("assets/asset_manifest.json", assetManifestBytes?.toString(Charsets.UTF_8) ?: unavailable("Manifest asset was not readable").toString(2) + "\n")
        writeJson("assets/asset_integrity.json", JSONObject()
            .put("status", if (assetManifestBytes != null && masterBytes != null) "AVAILABLE" else "PARTIAL")
            .put("assetManifestSha256", assetManifestBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("masterFidelitySha256", masterBytes?.let(::sha256) ?: "NOT_AVAILABLE")
            .put("masterLoadedFromAssets", telemetry.optBoolean("coreFidelityLoadedFromAssets", false))
            .put("coreSliceCount", telemetry.optInt("coreVolumeSliceCount", 0))
            .put("expectedCoreSliceCount", 32)
            .put("coreFidelityConfigSha256", telemetry.optString("coreFidelityConfigSha256", "NOT_AVAILABLE")))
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
        val readme = """Tab3 Runtime Diagnostics\n\nSession: $sessionId\nStarted UTC: $startedAtUtc\nMain Git SHA: ${mainGitSha.ifBlank { "NOT_AVAILABLE" }}\nAPK SHA-256: ${apkSha ?: "NOT_AVAILABLE"}\n\nThis archive contains app-owned structured runtime events, bounded performance samples, renderer/device summaries and any screenshots captured by PixelCopy. logcat_filtered.txt is marked NOT_AVAILABLE when Android blocks app-level system-log access. Missing samples are labeled NOT_AVAILABLE in their JSON status records.\n\nGPU timing is reported only when an actual GPU timer query was sampled; CPU-side renderer timing is identified separately. This archive does not claim hardware GPU visual acceptance.\n""".trimIndent() + "\n"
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
                "assets/asset_manifest.json", "assets/asset_integrity.json", "screenshots/status.json",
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
                val bytes = zip.getInputStream(entry).use { input ->
                    val crc = CRC32()
                    val buffer = ByteArray(8192)
                    var length: Int
                    var total = 0
                    while (input.read(buffer).also { length = it } >= 0) {
                        if (length > 0) { crc.update(buffer, 0, length); total += length }
                    }
                    check(crc.value == entry.crc) { "DIAGNOSTICS_CRC_MISMATCH:${entry.name}" }
                    check(total.toLong() == item.optLong("size_bytes")) { "DIAGNOSTICS_SIZE_MISMATCH:${entry.name}" }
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
        }
    }

    private fun apkSha256(): String? {
        apkSha256Cache?.let { return it }
        val apk = File(context.applicationInfo.sourceDir)
        return if (apk.isFile) sha256File(apk).also { apkSha256Cache = it } else null
    }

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
        private const val TAG = "Tab3Diagnostics"
        private fun utcNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
    }
}
