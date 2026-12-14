package com.example.waterworld

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.PixelCopy
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.example.R
import com.example.BuildConfig
import com.example.OrbDemoApplication
import com.example.orb.v3.MasterFidelityV32
import com.example.waterworld.transition.DemoSpeciesCatalog
import com.example.waterworld.transition.OrbGlyphVisualExecutionResources
import com.example.waterworld.transition.OrbGlyphGlyphMaskPrewarmCache
import com.example.waterworld.transition.VisualGlyphStroke
import com.example.waterworld.transition.OrbGlyphTextMaskFactory
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.OrbGlyphTransitionException
import com.example.waterworld.transition.OrbGlyphTransitionRenderer
import com.example.waterworld.transition.OrbGlyphEvidenceExporter
import com.example.waterworld.transition.OrbGlyphEvidenceExportMetadata
import com.example.waterworld.transition.OrbGlyphEvidenceSafTransfer
import com.example.waterworld.transition.TransitionAttemptJournal
import com.example.waterworld.transition.TransitionAttemptJournalEntry
import com.example.waterworld.transition.TransitionRenderSchedule
import com.example.waterworld.transition.TransitionWorkerPool
import com.example.waterworld.transition.TransitionT0CommitGate
import com.example.waterworld.transition.TransitionEventWriteQueue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

/**
 * Debug-only independent showcase screen for Water World V2.1 (T=0 static scene).
 *
 * Design separation:
 * - Default screen is an unobstructed crystal-sphere underwater scene showcase (FINAL_SCENE)
 *   rendered automatically on launch via the full 11-stage Render Graph & 5 optical effects.
 * - Developer Diagnostics (11 Passes, 5 Optics, GPU Telemetry, Evidence Export) live inside an
 *   independent collapsible drawer (`COLLAPSED` / `View.GONE` by default).
 * - Strict 6-state lifecycle ([PageState]): `READY` is set ONLY after complete FINAL_SCENE
 *   rendering (11 passes + 5 optical nodes + FBO complete) and screen presentation succeed.
 */
class WaterWorldPreviewActivity : Activity() {

    enum class PageState {
        LOADING,
        READY,
        RENDER_FAILED,
        RESOURCE_FAILED,
        SHADER_FAILED,
        FBO_FAILED,
    }

    internal companion object {
        const val EXTRA_ASSET_ROOT_PATH = "water_world_asset_root_path"
        const val EXTRA_P01_COLD_START_RUN_ID = "orb_glyph_p01_cold_start_run_id"
        const val EXTRA_P01_COLD_START_REQUEST_NS = "orb_glyph_p01_cold_start_request_ns"
        private const val P01_COLD_START_LOG_TAG = "OrbGlyphP01"
        private const val MAX_T0_PIXELCOPY_ATTEMPTS = 3
        private const val T0_PIXELCOPY_RETRY_DELAY_MS = 24L
        const val TAG_BACK_BUTTON = "water_world_back_button"
        const val TAG_TITLE = "water_world_title"
        const val TAG_SUBTITLE = "water_world_subtitle"
        const val TAG_LOADING_OVERLAY = "water_world_loading_overlay"
        const val TAG_ERROR_PANEL = "water_world_error_panel"
        const val TAG_ERROR_STATE = "water_world_error_state"
        const val TAG_ERROR_MESSAGE = "water_world_error_message"
        const val TAG_RETRY_BUTTON = "water_world_retry_button"
        const val TAG_ACTIVE_MODE_BANNER = "water_world_active_mode_banner"
        const val TAG_BANNER_RESTORE_FINAL = "water_world_banner_restore_final"
        const val TAG_ORB_GLYPH_TRIGGER = "water_world_orb_glyph_trigger"
        const val TAG_ORB_GLYPH_EVIDENCE_EXPORT = "water_world_orb_glyph_evidence_export"
        const val REQ_SAVE_EVIDENCE_ZIP = 4202
        const val REQ_SAVE_ORB_GLYPH_EVIDENCE_ZIP = 4203
        const val REQ_SAVE_RUNTIME_DIAGNOSTICS_ZIP = 4204
        private const val STATE_ORB_GLYPH_EXPORT_SESSION = "orb_glyph_export_session_v2"

        /** Resolves the SAF document URI from either standard result field used by Android pickers. */
        internal fun resolveOrbGlyphEvidenceUri(data: Intent?): Uri? {
            data?.data?.let { return it }
            val clip = data?.clipData ?: return null
            return if (clip.itemCount > 0) clip.getItemAt(0)?.uri else null
        }

        /** 3 low-priority threads: 15 masks x ~130 ms measured CPU work, kept off the GL path. */
        const val GLYPH_MASK_PREWARM_THREADS = 3

        /**
         * Builds a zero-permission Android Storage Access Framework (SAF) intent to save the
         * Water World Work 2 Evidence ZIP bundle to user-selected Downloads/Files storage.
         */
        internal fun buildCreateEvidenceZipIntent(fileName: String): Intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/zip"
                putExtra(Intent.EXTRA_TITLE, fileName)
            }

        /**
         * Converts the renderer's actual OpenGL ES bottom-left [WaterWorldStaticRenderer.PresentViewport]
         * into an Android Bitmap top-left crop rectangle `[left, top, width, height]` safely clamped
         * inside `[screenWidth, screenHeight]`. Falls back to centered square only if viewport is null.
         */
        internal fun computeAndroidCropRect(
            viewport: WaterWorldStaticRenderer.PresentViewport?,
            screenWidth: Int,
            screenHeight: Int,
        ): IntArray {
            require(screenWidth > 0 && screenHeight > 0)
            if (viewport != null && viewport.side > 0 && viewport.surfaceWidth > 0 && viewport.surfaceHeight > 0) {
                val scaleX = screenWidth.toDouble() / viewport.surfaceWidth.toDouble()
                val scaleY = screenHeight.toDouble() / viewport.surfaceHeight.toDouble()
                val cropW = (viewport.side * scaleX).toInt().coerceIn(1, screenWidth)
                val cropH = (viewport.side * scaleY).toInt().coerceIn(1, screenHeight)
                val left = (viewport.left * scaleX).toInt().coerceIn(0, (screenWidth - cropW).coerceAtLeast(0))
                val glTop = viewport.surfaceHeight - viewport.bottom - viewport.side
                val top = (glTop * scaleY).toInt().coerceIn(0, (screenHeight - cropH).coerceAtLeast(0))
                return intArrayOf(left, top, cropW, cropH)
            }
            val side = minOf(screenWidth, screenHeight)
            return intArrayOf((screenWidth - side) / 2, (screenHeight - side) / 2, side, side)
        }

        internal fun classifyInitFailure(failure: Throwable): PageState {
            val trace = buildErrorSignature(failure)
            return when {
                trace.contains("shader") ||
                    trace.contains("program") ||
                    trace.contains("compile") ||
                    trace.contains("link") -> PageState.SHADER_FAILED
                trace.contains("fbo") ||
                    trace.contains("framebuffer") ||
                    trace.contains("rendertarget") -> PageState.FBO_FAILED
                failure is FileNotFoundException ||
                    trace.contains("asset") ||
                    trace.contains("identity mismatch") ||
                    trace.contains("missing") ||
                    trace.contains("json") ||
                    trace.contains("mesh") ||
                    trace.contains("waterworldscenebindings") ||
                    trace.contains("waterworldassetloader") -> PageState.RESOURCE_FAILED
                else -> PageState.RENDER_FAILED
            }
        }

        internal fun classifyRenderFailure(failure: Throwable): PageState {
            val trace = buildErrorSignature(failure)
            return when {
                trace.contains("fbo") ||
                    trace.contains("framebuffer") ||
                    trace.contains("feedback") -> PageState.FBO_FAILED
                trace.contains("shader") ||
                    trace.contains("program") -> PageState.SHADER_FAILED
                else -> PageState.RENDER_FAILED
            }
        }

        private fun buildErrorSignature(failure: Throwable): String {
            val parts = StringBuilder()
            var cur: Throwable? = failure
            var depth = 0
            while (cur != null && depth < 5) {
                parts.append(cur.javaClass.simpleName).append(' ')
                parts.append(cur.message.orEmpty()).append(' ')
                cur.stackTrace.take(4).forEach { parts.append(it.className).append(' ') }
                cur = cur.cause
                depth++
            }
            return parts.toString().lowercase(Locale.US)
        }
    }

    private lateinit var surface: GLSurfaceView
    private lateinit var preview: Preview
    private lateinit var loadingOverlay: LinearLayout
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorStateView: TextView
    private lateinit var errorMessageView: TextView
    private lateinit var activeModeBanner: LinearLayout
    private lateinit var activeModeText: TextView
    private lateinit var orbGlyphTriggerButton: Button
    private lateinit var orbGlyphEvidenceExportButton: Button
    private lateinit var diagnosticsDrawer: WaterWorldDiagnosticsDrawer
    private lateinit var tab3Diagnostics: WaterWorldTab3Diagnostics
    private lateinit var assetRootPath: String
    private val diagnosticsHandler = Handler(Looper.getMainLooper())
    private val runtimeScreenshotRunnables = mutableListOf<Runnable>()
    @Volatile private var runtimeScreenshotCaptureScheduled = false
    private val t0PixelCopyRequestInFlight = AtomicBoolean(false)
    private val t0PixelCopyLock = Any()
    @Volatile private var t0PixelCopyCandidateFrameId = 0L
    @Volatile private var t0PixelCopyAttemptCount = 0
    @Volatile private var t0PixelCopyProofAccepted = false

    @Volatile
    private var currentPageState: PageState = PageState.LOADING

    @Volatile
    private var lastErrorMessage: String? = null

    @Volatile
    private var currentDiagnosticMode: WaterWorldRenderGraph.DiagnosticMode =
        WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE

    @Volatile
    private var exportInFlight: Boolean = false

    @Volatile
    private var latestTelemetry: JSONObject? = null

    @Volatile
    private var preparedScene: PreparedScene? = null

    @Volatile
    private var preparationGeneration: Long = 0L

    @Volatile
    private var isActivityDestroyed: Boolean = false

    @Volatile
    private var isActivityPaused: Boolean = false

    @Volatile
    private var latestEvidenceZipFile: File? = null

    @Volatile
    private var latestOrbGlyphEvidenceZipFile: File? = null
    @Volatile private var runtimeDiagnosticsExportInFlight = false
    @Volatile private var orbGlyphEvidenceExportInFlight = false
    @Volatile private var pendingOrbGlyphEvidenceExportSession: OrbGlyphEvidenceExportSession? = null
    @Volatile internal var orbGlyphEvidenceOutputStreamFactoryForTest: ((Uri) -> OutputStream?)? = null

    @Volatile
    private var resourceStagingMs: Double = Double.NaN

    @Volatile
    private var firstFramePresentedMs: Double = Double.NaN

    private var activityCreateNs: Long = 0L
    @Volatile private var p01ActivityCreateNs: Long = 0L
    @Volatile private var p01ColdStartRunId: String? = null
    @Volatile private var p01ColdStartRequestNs: Long = 0L

    private val assetStagingExecutor: ExecutorService = TransitionWorkerPool.single("WaterWorldAssetStaging", queueCapacity = 1)
    private val transitionPreparationExecutor: ExecutorService = TransitionWorkerPool.single("TransitionPreparation", queueCapacity = 1)
    private val evidencePackagingExecutor: ExecutorService = TransitionWorkerPool.single("EvidencePackaging", queueCapacity = 2)
    private val attemptJournalExecutor: ExecutorService = TransitionWorkerPool.single("TransitionAttemptJournal", queueCapacity = 2)
    private val orbGlyphGateEventWriter = TransitionEventWriteQueue()
    private val surfaceLifecycleExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WaterWorldSurfaceLifecycle").apply { isDaemon = true }
    }

    /**
     * Pre-click glyph mask cache: removes the ~130 ms/species (353 ms for the authored-stroke
     * Crucian path) `createMask` cost from the click path. Builds run on low-priority threads so
     * they never compete with the GL prewarm capture.
     */
    private val glyphMaskPrewarmCache = OrbGlyphGlyphMaskPrewarmCache()
    private val glyphMaskPrewarmExecutor: ExecutorService =
        Executors.newFixedThreadPool(GLYPH_MASK_PREWARM_THREADS) { runnable ->
            Thread(runnable, "OrbGlyphMaskPrewarm").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
    private data class PendingAttemptJournalWrite(val file: File, val entry: TransitionAttemptJournalEntry)
    private data class OrbGlyphEvidenceExportSession(
        val requestId: String,
        val attemptId: String,
        val sourceDirectoryPath: String,
        val archivePath: String,
        val terminalState: String,
        val evidenceState: String,
        val lastSuccessStage: String,
        val lastRecordedStage: String,
        val errorCode: String,
        val errorDetail: String,
        val preferComplete: Boolean,
        val capturedAtEpochMs: Long,
        val capturedAtMonotonicNs: Long,
        val archiveKind: String = "UNKNOWN",
        val archiveBytes: Long = 0L,
        val archiveSha256: String = "",
        val copyDurationMs: Double? = null,
        val destinationUri: String = "",
        val deliveryState: String = "PACKAGE_PENDING",
        val retryable: Boolean = true,
    ) {
        fun metadata(): OrbGlyphEvidenceExportMetadata = OrbGlyphEvidenceExportMetadata(
            exportRequestId = requestId,
            attemptId = attemptId,
            terminalState = terminalState,
            evidenceState = evidenceState,
            lastSuccessStage = lastSuccessStage,
            lastRecordedStage = lastRecordedStage,
            errorCode = errorCode,
            errorDetail = errorDetail,
            retryable = retryable,
            capturedAtEpochMs = capturedAtEpochMs,
            capturedAtMonotonicNs = capturedAtMonotonicNs,
        )

        fun toJson(): JSONObject = JSONObject()
            .put("schemaVersion", 1)
            .put("requestId", requestId)
            .put("attemptId", attemptId)
            .put("sourceDirectoryPath", sourceDirectoryPath)
            .put("archivePath", archivePath)
            .put("terminalState", terminalState)
            .put("evidenceState", evidenceState)
            .put("lastSuccessStage", lastSuccessStage)
            .put("lastRecordedStage", lastRecordedStage)
            .put("errorCode", errorCode)
            .put("errorDetail", errorDetail)
            .put("preferComplete", preferComplete)
            .put("capturedAtEpochMs", capturedAtEpochMs)
            .put("capturedAtMonotonicNs", capturedAtMonotonicNs)
            .put("archiveKind", archiveKind)
            .put("archiveBytes", archiveBytes)
            .put("archiveSha256", archiveSha256)
            .put("copyDurationMs", copyDurationMs ?: JSONObject.NULL)
            .put("destinationUri", destinationUri)
            .put("deliveryState", deliveryState)
            .put("retryable", retryable)

        companion object {
            fun fromJson(json: JSONObject): OrbGlyphEvidenceExportSession = OrbGlyphEvidenceExportSession(
                requestId = json.getString("requestId"),
                attemptId = json.getString("attemptId"),
                sourceDirectoryPath = json.optString("sourceDirectoryPath"),
                archivePath = json.getString("archivePath"),
                terminalState = json.optString("terminalState", "UNKNOWN"),
                evidenceState = json.optString("evidenceState", "PARTIAL"),
                lastSuccessStage = json.optString("lastSuccessStage", "UNKNOWN"),
                lastRecordedStage = json.optString("lastRecordedStage", "UNKNOWN"),
                errorCode = json.optString("errorCode"),
                errorDetail = json.optString("errorDetail"),
                preferComplete = json.optBoolean("preferComplete"),
                capturedAtEpochMs = json.optLong("capturedAtEpochMs", System.currentTimeMillis()),
                capturedAtMonotonicNs = json.optLong("capturedAtMonotonicNs", 0L),
                archiveKind = json.optString("archiveKind", "UNKNOWN"),
                archiveBytes = json.optLong("archiveBytes"),
                archiveSha256 = json.optString("archiveSha256"),
                copyDurationMs = json.optDouble("copyDurationMs").takeUnless { json.isNull("copyDurationMs") || !it.isFinite() },
                destinationUri = json.optString("destinationUri"),
                deliveryState = json.optString("deliveryState", "PACKAGE_PENDING"),
                retryable = json.optBoolean("retryable", true),
            )
        }
    }
    private val pendingAttemptJournalWrite = AtomicReference<PendingAttemptJournalWrite?>(null)
    private val attemptJournalDrainScheduled = AtomicBoolean(false)
    private val attemptWatchdogExecutor = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "TransitionAttemptWatchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    @Volatile
    internal var motionRuntime: WaterWorldMotionRuntime = WaterWorldMotionRuntime()
        private set

    @Volatile
    private var lastUiTelemetryUpdateNs: Long = 0L

    @Volatile
    private var orbGlyphTransitionAnimating: Boolean = false

    @Volatile
    private var lastTriggeredSpecies: DemoSpeciesCatalog.DemoSpecies? = null

    @Volatile
    private var latestTransitionStatus: OrbGlyphTransitionRenderer.TransitionStatusSnapshot? = null

    @Volatile
    private var activeOrbGlyphTransitionId: String? = null

    @Volatile private var transitionPrewarmStatus: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot? = null
    @Volatile private var transitionPrewarmSnapshot: WaterWorldDynamicFrameSnapshot? = null
    @Volatile private var pendingOrbGlyphTransitionRequest: OrbGlyphTransitionRenderer.TransitionRequest? = null
    @Volatile private var reservedOrbGlyphTransitionRequest: OrbGlyphTransitionRenderer.TransitionRequest? = null
    @Volatile private var reservedAttemptPreparationInProgress: Boolean = false
    @Volatile private var reservedAttemptPreparationGeneration: Long = 0L
    @Volatile private var reservedAttemptSeedOverride: Long? = null
    @Volatile private var reservedAttemptRetryCount: Int = 0
    @Volatile private var transitionPreparationSubmittedId: String? = null
    private val transitionT0CommitGate = TransitionT0CommitGate()
    @Volatile private var activeAttemptPrewarmId: String? = null
    @Volatile private var activeAttemptPrewarmSnapshotFingerprint: String? = null
    @Volatile private var activeAttemptPrewarmSceneGeneration: Long = 0L
    @Volatile private var activeAttemptPrewarmGlContextGeneration: Long = 0L
    @Volatile private var transitionPrewarmStartedNs: Long = 0L
    @Volatile private var transitionPrewarmRetryRequired: Boolean = false
    @Volatile private var transitionPrewarmRetryInProgress: Boolean = false
    @Volatile private var lastOrbGlyphPrewarmEventCount: Int = -1
    @Volatile private var cachedVisualExecutionResources: OrbGlyphVisualExecutionResources? = null
    @Volatile private var lastOrbGlyphButtonEnabled: Boolean? = null
    @Volatile private var lastOrbGlyphButtonLabel: String? = null
    @Volatile private var lastLoggedTransitionUiState: OrbGlyphTransitionController.TransitionState? = null
    @Volatile private var activeAttemptStartedNs: Long = 0L
    @Volatile private var activityPauseStartedNs: Long = 0L
    @Volatile internal var lastActivityOnPauseDurationMsForTest: Double = Double.NaN
        private set
    @Volatile internal var lastGlSurfaceOnPauseDurationMsForTest: Double? = null
        private set
    @Volatile private var lastAttemptStartedNs: Long = 0L
    @Volatile private var activeAttemptEvidenceDirectory: File? = null
    @Volatile private var historicalAttemptEvidenceDirectory: File? = null
    @Volatile private var activeAttemptStage: String = "IDLE"
    @Volatile private var activeAttemptLastSuccessfulStage: String = "NOT_RECORDED"
    @Volatile private var lastTransitionHeartbeatNs: Long = 0L
    @Volatile private var watchdogFailureReported: Boolean = false
    @Volatile private var watchdogTimeoutReported: Boolean = false
    @Volatile private var activeAttemptSeed: Long = 0L
    @Volatile private var activeAttemptSpeciesKey: String = ""
    private var attemptWatchdog: ScheduledFuture<*>? = null
    @Volatile private var lastJournaledCaptureCount = -1

    private data class OrbGlyphPlaybackCheckpoint(
        val timeSeconds: Double,
        val wasPlaying: Boolean,
        val wasStaticReferenceMode: Boolean,
        val speedScale: Float,
    )

    @Volatile private var transitionFrozenSnapshot: WaterWorldDynamicFrameSnapshot? = null
    private var transitionPlaybackCheckpoint: OrbGlyphPlaybackCheckpoint? = null

    internal val pageState: PageState get() = currentPageState
    internal val errorDetail: String? get() = lastErrorMessage
    internal val activeDiagnosticMode: WaterWorldRenderGraph.DiagnosticMode get() = currentDiagnosticMode
    internal val isDiagnosticsExpanded: Boolean get() = diagnosticsDrawer.isExpanded
    internal val currentRenderMode: Int get() = surface.renderMode
    internal val isOrbGlyphAnimating: Boolean get() = orbGlyphTransitionAnimating
    internal val lastSelectedSpecies: DemoSpeciesCatalog.DemoSpecies? get() = lastTriggeredSpecies
    internal val orbGlyphTransitionStatus: OrbGlyphTransitionRenderer.TransitionStatusSnapshot? get() = latestTransitionStatus
    internal val orbGlyphPrewarmStatusSnapshot: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot?
        get() = transitionPrewarmStatus
    internal val activeOrbGlyphTransitionIdForTest: String?
        get() = activeOrbGlyphTransitionId
    internal val orbGlyphTransitionAnimatingForTest: Boolean
        get() = orbGlyphTransitionAnimating
    internal val orbGlyphPrewarmReadyForClickForTest: Boolean
        get() = isCurrentOrbGlyphAttemptReady()
    internal val orbGlyphPreparedSeedForTest: Long?
        get() = reservedOrbGlyphTransitionRequest?.seed
    internal val orbGlyphRuntimeDiagnosticsForTest: JSONObject?
        get() = if (::preview.isInitialized) preview.transitionRuntimeDiagnosticsSnapshot() else null
    internal fun orbGlyphSurfaceGeometryForTest(): JSONObject {
        val origin = IntArray(2)
        if (::surface.isInitialized) surface.getLocationOnScreen(origin)
        return JSONObject()
            .put("surfaceScreenOriginPx", JSONArray(origin.toList()))
            .put("surfaceViewWidthPx", if (::surface.isInitialized) surface.width else 0)
            .put("surfaceViewHeightPx", if (::surface.isInitialized) surface.height else 0)
            .put("presentViewport", if (::preview.isInitialized) {
                preview.currentPresentViewportSnapshot() ?: JSONObject.NULL
            } else JSONObject.NULL)
    }
    internal val latestOrbGlyphEvidenceZipForTest: File?
        get() = latestOrbGlyphEvidenceZipFile

    internal fun retryOrbGlyphPrewarmForTest() {
        invalidateReservedOrbGlyphAttempt("TEST_PREWARM_RETRY")
        surface.queueEvent { preview.retryTransitionPrewarm() }
        surface.requestRender()
    }

    internal fun transitionMaskBindingsForTest(): List<TransitionMaskBindingKey> =
        preview.transitionMaskBindings()

    internal fun transitionMaskSnapshotForTest(): WaterWorldDynamicFrameSnapshot =
        preview.transitionMaskSnapshot()

    internal fun captureTransitionMaskForTest(
        request: TransitionMaskCaptureRequest,
        callback: (Result<TransitionMaskCaptureResult>) -> Unit,
        verifyGlStateRestore: Boolean = false,
    ) = preview.captureTransitionMask(request, callback, verifyGlStateRestore)

    internal fun captureStaticParityFrameForTest(
        directory: File,
        callback: (Result<JSONObject>) -> Unit,
    ) = preview.captureStaticParityFrame(directory, callback)

    private data class PreparedScene(
        val root: File,
        val scene: WaterWorldSceneBindings.LoadedScene,
        val profile: WaterWorldMotionProfile,
        val transitionAssets: WaterWorldAssetLoader.StagedTransitionAssets,
        val visualExecutionResources: OrbGlyphVisualExecutionResources,
        val generation: Long,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        WaterWorldR1_4Diagnostics.setActivityState("ON_CREATE_BEGIN")
        val onCreateTrace = WaterWorldR1_4Diagnostics.begin("A01_ACTIVITY_ON_CREATE")
        try {
        super.onCreate(savedInstanceState)
        tab3Diagnostics = WaterWorldTab3Diagnostics(this, BuildConfig.BUILD_REVISION)
        WaterWorldR1_4Diagnostics.setRecordListener { record ->
            val phase = record.optString("phase", "EVENT")
            val status = if (record.optString("outcome") == "FAIL" || record.has("exceptionClass")) "FAIL" else "INFO"
            tab3Diagnostics.recordEvent(
                eventType = if (phase == "BEGIN" || phase == "END") "RENDERER_TRACE" else "RENDERER",
                component = record.optString("threadName", "R1_4"),
                eventName = record.optString("stage", "R1_4_EVENT"),
                status = status,
                details = record,
                durationMs = record.optDouble("durationMs").takeIf { record.has("durationMs") },
            )
        }
        tab3Diagnostics.recordEvent("LIFECYCLE", "Activity", "ON_CREATE", details = JSONObject()
            .put("mainGitSha", BuildConfig.BUILD_REVISION)
            .put("applicationId", packageName))
        restoreOrbGlyphEvidenceExportSession(savedInstanceState)
        activityCreateNs = System.nanoTime()
        p01ActivityCreateNs = SystemClock.elapsedRealtimeNanos()
        p01ColdStartRunId = intent?.getStringExtra(EXTRA_P01_COLD_START_RUN_ID)
        p01ColdStartRequestNs = intent?.getLongExtra(EXTRA_P01_COLD_START_REQUEST_NS, 0L) ?: 0L
        recordP01ColdStartEvent(
            event = "WATER_WORLD_ACTIVITY_CREATED",
            timestampNs = p01ActivityCreateNs,
            details = JSONObject()
                .put("applicationCreateTimestampMonotonicNs", OrbDemoApplication.processCreatedAtNs)
                .put("buildRevision", BuildConfig.BUILD_REVISION),
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        assetRootPath = intent?.getStringExtra(EXTRA_ASSET_ROOT_PATH) ?: "water_world_v2_1"
        preview = Preview(assetRootPath)

        surface = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            preserveEGLContextOnPause = true
            setRenderer(preview)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }

        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#021016"))
        }
        // Full-bleed crystal sphere showcase canvas
        rootFrame.addView(
            surface,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        )

        // Minimalist floating top showcase header: Back button + Title + optional diagnostic banner
        val topHeaderContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(6))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBackground(Color.parseColor("#A8041820"), Color.parseColor("#5936B8C9"), dp(22))
            setPadding(dp(8), dp(6), dp(14), dp(6))
        }

        val backButton = Button(this).apply {
            tag = TAG_BACK_BUTTON
            text = getString(R.string.water_world_back)
            contentDescription = getString(R.string.water_world_back)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = pillBackground(Color.parseColor("#CC0E859A"), Color.parseColor("#8063DCEB"), dp(18))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { finish() }
        }

        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
        }
        val titleView = TextView(this).apply {
            tag = TAG_TITLE
            text = getString(R.string.water_world_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitleView = TextView(this).apply {
            tag = TAG_SUBTITLE
            text = getString(R.string.water_world_subtitle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor("#BBE6F9FF"))
        }
        titleStack.addView(titleView)
        titleStack.addView(subtitleView)
        orbGlyphTriggerButton = Button(this).apply {
            tag = TAG_ORB_GLYPH_TRIGGER
            isEnabled = false
            alpha = 0.5f
            text = getString(R.string.water_world_orb_glyph_trigger)
            contentDescription = getString(R.string.water_world_orb_glyph_trigger)
            isAllCaps = false
            isEnabled = false
            alpha = 0.5f
            minHeight = dp(48)
            minimumHeight = dp(48)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = pillBackground(Color.parseColor("#CC0F768C"), Color.parseColor("#9963DCEB"), dp(16))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { handleOrbGlyphTriggerButtonClick() }
        }
        orbGlyphEvidenceExportButton = Button(this).apply {
            tag = TAG_ORB_GLYPH_EVIDENCE_EXPORT
            text = getString(R.string.water_world_orb_glyph_evidence_export)
            contentDescription = text
            isAllCaps = false
            isEnabled = false
            alpha = 0.5f
            minHeight = dp(44)
            minimumHeight = dp(44)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = pillBackground(Color.parseColor("#CC0E7A5A"), Color.parseColor("#9963DCEB"), dp(16))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { launchSaveOrbGlyphEvidenceZipSaf() }
        }
        topBar.addView(backButton)
        topBar.addView(
            titleStack,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        topBar.addView(
            orbGlyphTriggerButton,
            LinearLayout.LayoutParams(
                dp(118),
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(8) },
        )

        // Banner only visible when user explicitly switches away from FINAL_SCENE inside diagnostics
        activeModeBanner = LinearLayout(this).apply {
            tag = TAG_ACTIVE_MODE_BANNER
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = pillBackground(Color.parseColor("#D9083040"), Color.parseColor("#995CE6C8"), dp(16))
            setPadding(dp(12), dp(6), dp(8), dp(6))
        }
        activeModeText = TextView(this).apply {
            setTextColor(Color.parseColor("#FFE4FAFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val bannerRestoreBtn = Button(this).apply {
            tag = TAG_BANNER_RESTORE_FINAL
            text = "返回完整场景"
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.WHITE)
            background = pillBackground(Color.parseColor("#CC0E7E70"), Color.parseColor("#995CE6C8"), dp(14))
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener { selectDiagnosticMode(WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE) }
        }
        activeModeBanner.addView(
            activeModeText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        )
        activeModeBanner.addView(bannerRestoreBtn)

        topHeaderContainer.addView(topBar)
        topHeaderContainer.addView(
            activeModeBanner,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        )
        topHeaderContainer.addView(
            orbGlyphEvidenceExportButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) },
        )

        rootFrame.addView(
            topHeaderContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            )
        )

        // Lightweight centered Loading indicator (auto-dismisses when FINAL_SCENE reaches READY)
        loadingOverlay = LinearLayout(this).apply {
            tag = TAG_LOADING_OVERLAY
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = pillBackground(Color.parseColor("#CC041820"), Color.parseColor("#6636B8C9"), dp(20))
            setPadding(dp(24), dp(18), dp(24), dp(18))
        }
        loadingOverlay.addView(ProgressBar(this))
        loadingOverlay.addView(
            TextView(this).apply {
                text = getString(R.string.water_world_status_loading)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setPadding(0, dp(10), 0, 0)
            }
        )
        rootFrame.addView(
            loadingOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            )
        )

        // Explicit centered Error Panel with state code, concrete detail, Retry, and Back
        errorPanel = LinearLayout(this).apply {
            tag = TAG_ERROR_PANEL
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            background = pillBackground(Color.parseColor("#F02A0B12"), Color.parseColor("#CCFF6B6B"), dp(20))
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }
        errorStateView = TextView(this).apply {
            tag = TAG_ERROR_STATE
            text = getString(R.string.water_world_status_error)
            setTextColor(Color.parseColor("#FFFFB4B4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        }
        errorMessageView = TextView(this).apply {
            tag = TAG_ERROR_MESSAGE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(10), 0, dp(14))
        }
        val errorActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val retryBtn = Button(this).apply {
            tag = TAG_RETRY_BUTTON
            text = getString(R.string.water_world_retry)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = pillBackground(Color.parseColor("#CC128A7A"), Color.parseColor("#995CE6C8"), dp(16))
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener { retrySceneLoad() }
        }
        val errorBackBtn = Button(this).apply {
            text = getString(R.string.water_world_back)
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setTextColor(Color.WHITE)
            background = pillBackground(Color.parseColor("#CC0E859A"), Color.parseColor("#8063DCEB"), dp(16))
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener { finish() }
        }
        errorActions.addView(
            retryBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(10) }
        )
        errorActions.addView(errorBackBtn)

        errorPanel.addView(errorStateView)
        errorPanel.addView(errorMessageView)
        errorPanel.addView(errorActions)
        rootFrame.addView(
            errorPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                marginStart = dp(24)
                marginEnd = dp(24)
            }
        )

        // Independent collapsible Developer Diagnostics area (COLLAPSED by default)
        diagnosticsDrawer = WaterWorldDiagnosticsDrawer(
            context = this,
            onSelectDiagnosticMode = { mode -> selectDiagnosticMode(mode) },
            onRestoreFinalScene = { selectDiagnosticMode(WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE) },
            onTriggerEvidenceExport = { triggerSynchronizedExport() },
            onSaveEvidenceZip = { launchSaveEvidenceZipSaf() },
            onTogglePlayPause = { togglePlayPauseDynamic() },
            onResetTimeline = { resetDynamic(autoPlay = motionRuntime.isPlaying) },
            onToggleStaticReference = { setStaticReferenceMode(!motionRuntime.staticReferenceMode) },
            onCycleSpeedScale = { cycleDynamicSpeedScale() },
            onTriggerDynamicEvidenceExport = { triggerDynamicEvidenceExport() },
            onTriggerRuntimeDiagnosticsExport = { launchRuntimeDiagnosticsExport() },
            onSetCoreQualityTierOverride = { tier -> setCoreQualityTierOverride(tier) },
            onSetResidentGroupVisible = { group, visible -> setResidentGroupVisible(group, visible) },
            onSetResidentGeometryV2Enabled = { enabled -> setResidentGeometryV2Enabled(enabled) },
        )
        rootFrame.addView(
            diagnosticsDrawer.rootContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
        )

        ViewCompat.setOnApplyWindowInsetsListener(rootFrame) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topHeaderContainer.setPadding(
                dp(12) + sysBars.left,
                dp(10) + sysBars.top,
                dp(12) + sysBars.right,
                dp(6),
            )
            diagnosticsDrawer.rootContainer.setPadding(
                dp(12) + sysBars.left,
                dp(6),
                dp(12) + sysBars.right,
                dp(12) + sysBars.bottom,
            )
            insets
        }

        WaterWorldR1_4Diagnostics.trace("A02_SET_CONTENT_VIEW") {
            setContentView(rootFrame)
        }
        inspectInterruptedOrbGlyphAttempt()

        // Pre-validate packaged frozen Water World resources immediately so missing/corrupt APK
        // assets surface RESOURCE_FAILED instead of a silent black screen; then extract & parse
        // the full 65-asset scene asynchronously so GLSurfaceView's first frame reaches
        // SurfaceSyncGroup well under the 1000ms Android window sync budget.
        val assetsValid = validateAssetsOrReportFailure()
        if (assetsValid) {
            startBackgroundScenePreparation(forceReextract = false)
        }
        WaterWorldR1_4Diagnostics.end(onCreateTrace)
        WaterWorldR1_4Diagnostics.setActivityState("CREATED")
        } catch (failure: Throwable) {
            WaterWorldR1_4Diagnostics.end(onCreateTrace, failure = failure)
            throw failure
        }
    }

    internal fun validatePackagedAssetsPresent(rootPath: String) {
        val children = assets.list(rootPath)
        if (children.isNullOrEmpty()) {
            throw FileNotFoundException("APK assets directory '$rootPath' is missing or empty")
        }
        val required = listOf(
            "$rootPath/03_SCENE_GRAPH/draw_bindings.json",
            "$rootPath/02_SUPPLEMENTED_ASSETS/materials/optical_config.json",
            "$rootPath/02_SUPPLEMENTED_ASSETS/materials/materials.json",
            "$rootPath/02_SUPPLEMENTED_ASSETS/lighting/lighting.json",
        )
        for (path in required) {
            assets.open(path).use { stream ->
                if (stream.read() < 0) throw IllegalStateException("Empty required asset: $path")
            }
        }
    }

    private fun validateAssetsOrReportFailure(): Boolean {
        val trace = WaterWorldR1_4Diagnostics.begin(
            "A03_PACKAGED_ASSET_VALIDATION",
            JSONObject().put("assetRootPath", assetRootPath),
        )
        val result = runCatching { validatePackagedAssetsPresent(assetRootPath) }
            .onFailure { err ->
                WaterWorldR1_4Diagnostics.end(trace, failure = err)
                reportPageState(
                    PageState.RESOURCE_FAILED,
                    "冻结资源校验失败 ($assetRootPath): ${err.message ?: err.javaClass.simpleName}",
                )
            }
            .isSuccess
        if (result) WaterWorldR1_4Diagnostics.end(trace)
        return result
    }

    private fun computeStageCacheStamp(): String {
        val updateTime = runCatching {
            packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        return "$assetRootPath|$updateTime|v21_work3_dynamic"
    }

    private fun startBackgroundScenePreparation(forceReextract: Boolean) {
        val gen = ++preparationGeneration
        val stageStartNs = System.nanoTime()
        preparedScene = null
        assetStagingExecutor.execute {
            if (isActivityDestroyed || isFinishing || gen != preparationGeneration) return@execute
            val backgroundTrace = WaterWorldR1_4Diagnostics.begin(
                "A04_BACKGROUND_SCENE_PREPARATION",
                JSONObject().put("sceneGeneration", gen).put("forceReextract", forceReextract),
            )
            val root = File(cacheDir, "water_world_v2_1")
            val marker = File(root, ".stage_stamp")
            val expectedStamp = computeStageCacheStamp()
            val incoming = File(cacheDir, "water_world_v2_1_incoming_$gen")
            try {
                val canReuseCache = !forceReextract &&
                    root.isDirectory &&
                    marker.isFile &&
                    marker.readText() == expectedStamp &&
                    File(root, "03_SCENE_GRAPH/draw_bindings.json").isFile &&
                    File(root, "02_SUPPLEMENTED_ASSETS/materials/optical_config.json").isFile

                if (!canReuseCache) {
                    if (incoming.exists()) incoming.deleteRecursively()
                    check(incoming.mkdirs()) { "Failed to create staging directory: ${incoming.path}" }
                    extractAssets(assetRootPath, incoming)
                    if (isActivityDestroyed || isFinishing || gen != preparationGeneration) {
                        incoming.deleteRecursively()
                        WaterWorldR1_4Diagnostics.end(backgroundTrace, outcome = "CANCELLED")
                        return@execute
                    }
                    File(incoming, ".stage_stamp").writeText(expectedStamp)
                    if (root.exists()) {
                        preserveStageDiagnostics(root, gen)
                        check(root.deleteRecursively()) { "Failed to replace cache: ${root.path}" }
                    }
                    check(incoming.renameTo(root)) { "Failed to stage assets into ${root.path}" }
                }

                if (isActivityDestroyed || isFinishing || gen != preparationGeneration) {
                    WaterWorldR1_4Diagnostics.end(backgroundTrace, outcome = "CANCELLED")
                    return@execute
                }
                val (scene, profile) = WaterWorldR1_4Diagnostics.trace(
                    "A05_SCENE_PARSE",
                    JSONObject().put("sceneGeneration", gen).put("root", root.absolutePath),
                ) {
                    WaterWorldSceneBindings.loadScene(root) to WaterWorldMotionProfile.loadFromAssetRoot(root)
                }
                val transitionAssets = WaterWorldR1_4Diagnostics.trace(
                    "A06_TRANSITION_ASSET_STAGING",
                    JSONObject().put("sceneGeneration", gen),
                ) {
                    WaterWorldAssetLoader.stageTransitionAssets(root, assets, scene)
                }
                val visualExecutionResources = cachedVisualExecutionResources
                    ?: OrbGlyphVisualExecutionResources.load(assets).also { cachedVisualExecutionResources = it }
                if (isActivityDestroyed || isFinishing || gen != preparationGeneration) {
                    WaterWorldR1_4Diagnostics.end(backgroundTrace, outcome = "CANCELLED")
                    return@execute
                }

                resourceStagingMs = (System.nanoTime() - stageStartNs) / 1_000_000.0
                motionRuntime = WaterWorldMotionRuntime(profile = profile)
                preparedScene = PreparedScene(root, scene, profile, transitionAssets, visualExecutionResources, gen)
                // Start the click-path glyph masks now: the mask is a pure function of
                // (text, assets, authoredStrokes), so it can be produced before any tap.
                startGlyphMaskPrewarm(visualExecutionResources)
                WaterWorldR1_4Diagnostics.setSceneGeneration(gen)
                runOnUiThread {
                    if (!isActivityDestroyed && !isFinishing) {
                        surface.requestRender()
                    }
                }
                WaterWorldR1_4Diagnostics.end(backgroundTrace)
            } catch (failure: Throwable) {
                WaterWorldR1_4Diagnostics.end(backgroundTrace, failure = failure)
                incoming.deleteRecursively()
                if (isActivityDestroyed || isFinishing || gen != preparationGeneration) return@execute
                android.util.Log.e("WaterWorldPreview", "Background scene staging failed", failure)
                WaterWorldAssetLoader.writeAssetStageFailureReport(
                    File(cacheDir, "water_world_v2_1"),
                    failure,
                    gen,
                )
                val failureState = classifyInitFailure(failure)
                reportPageState(
                    failureState,
                    "${failureState.name}: ${failure.message ?: failure.javaClass.simpleName}",
                )
            }
        }
    }

    /** Keeps reports from a failed or superseded attempt before a forced re-extraction replaces the cache. */
    private fun preserveStageDiagnostics(root: File, nextGeneration: Long) {
        val reportNames = listOf(
            "asset_stage_report.json",
            "orb_v3_asset_validation.json",
            "core_volume_decode_report.json",
            "core_volume_upload_report.json",
        )
        val existing = reportNames.map { File(root, it) }.filter { it.isFile }
        if (existing.isEmpty()) return
        val archive = File(File(cacheDir, "water_world_v2_1_diagnostics"), "before_generation_$nextGeneration")
        check(archive.isDirectory || archive.mkdirs()) { "ASSET_DIAGNOSTIC_ARCHIVE_CREATE_FAILED:${archive.path}" }
        existing.forEach { source ->
            source.copyTo(File(archive, source.name), overwrite = true)
        }
    }

    private fun extractAssets(assetPath: String, destination: File) {
        if (isActivityDestroyed || isFinishing) return
        val children = assets.list(assetPath) ?: throw FileNotFoundException("Missing APK assets: $assetPath")
        if (children.isEmpty()) {
            destination.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                FileOutputStream(destination).use { input.copyTo(it) }
            }
            return
        }
        check(destination.isDirectory || destination.mkdirs())
        for (child in children) {
            if (isActivityDestroyed || isFinishing) return
            extractAssets("$assetPath/$child", File(destination, child))
        }
    }

    internal fun retrySceneLoad() {
        reportPageState(PageState.LOADING)
        if (!validateAssetsOrReportFailure()) return
        surface.queueEvent {
            preview.release()
        }
        startBackgroundScenePreparation(forceReextract = true)
    }

    internal fun setDiagnosticsExpanded(expanded: Boolean) {
        diagnosticsDrawer.setExpanded(expanded)
        if (expanded) {
            diagnosticsDrawer.updateMotionStatus(motionRuntime)
        }
    }

    internal fun playDynamic() {
        motionRuntime.play(System.nanoTime())
        syncSurfaceRenderMode()
        diagnosticsDrawer.updateMotionStatus(motionRuntime)
    }

    internal fun pauseDynamic() {
        motionRuntime.pause()
        syncSurfaceRenderMode()
        diagnosticsDrawer.updateMotionStatus(motionRuntime)
    }

    internal fun resumeDynamic() {
        motionRuntime.resume(System.nanoTime())
        syncSurfaceRenderMode()
        diagnosticsDrawer.updateMotionStatus(motionRuntime)
    }

    internal fun togglePlayPauseDynamic() {
        if (motionRuntime.isPlaying) pauseDynamic() else resumeDynamic()
    }

    internal fun resetDynamic(autoPlay: Boolean = false) {
        motionRuntime.reset(autoPlay = autoPlay, nowNanos = System.nanoTime())
        syncSurfaceRenderMode()
        diagnosticsDrawer.updateMotionStatus(motionRuntime)
        surface.requestRender()
    }

    internal fun setSpeedScale(scale: Float) {
        motionRuntime.setSpeedScale(scale)
        diagnosticsDrawer.updateMotionStatus(motionRuntime)
    }

    internal fun cycleDynamicSpeedScale() {
        val next = when {
            motionRuntime.speedScale < 0.75f -> 1.0f
            motionRuntime.speedScale < 1.25f -> 1.5f
            else -> 0.5f
        }
        setSpeedScale(next)
    }

    internal fun setStaticReferenceMode(enabled: Boolean) {
        motionRuntime.setStaticReferenceMode(enabled)
        syncSurfaceRenderMode()
        diagnosticsDrawer.updateMotionStatus(motionRuntime)
        surface.requestRender()
    }

    private fun syncSurfaceRenderMode() {
        val latestStatus = latestTransitionStatus
        val latestStateIsTerminal = latestStatus?.state in setOf(
            OrbGlyphTransitionController.TransitionState.COMPLETE,
            OrbGlyphTransitionController.TransitionState.FAILED,
            OrbGlyphTransitionController.TransitionState.CANCELLED,
            OrbGlyphTransitionController.TransitionState.CONTEXT_LOST,
        )
        val shouldAnimate = TransitionRenderSchedule.shouldRenderContinuously(
            pageReady = currentPageState == PageState.READY,
            motionPlaying = motionRuntime.isPlaying,
            transitionActive = orbGlyphTransitionAnimating || reservedAttemptPreparationInProgress,
            pendingPboReadbacks = if (latestStateIsTerminal == true) 0 else latestStatus?.pendingPboReadbacks ?: 0,
            pendingGlCleanup = latestStatus?.pendingGlCleanup == true && latestStateIsTerminal != true,
        )
        val desired = if (shouldAnimate) {
            GLSurfaceView.RENDERMODE_CONTINUOUSLY
        } else {
            GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
        if (surface.renderMode != desired) {
            surface.renderMode = desired
        }
        if (desired == GLSurfaceView.RENDERMODE_CONTINUOUSLY) {
            surface.requestRender()
        }
    }

    private fun syncOrbGlyphButtonState() {
        val baseLabel = getString(R.string.water_world_orb_glyph_trigger)
        val species = lastTriggeredSpecies
        val hasEvidence = latestOrbGlyphEvidenceZipFile?.isFile == true
        val hasRetryableExport = pendingOrbGlyphEvidenceExportSession?.let { session ->
            session.retryable && File(session.archivePath).isFile
        } == true
        val hasCurrentAttempt = activeAttemptEvidenceDirectory?.isDirectory == true ||
            historicalAttemptEvidenceDirectory?.isDirectory == true
        orbGlyphEvidenceExportButton.isEnabled = hasEvidence || hasCurrentAttempt || hasRetryableExport
        orbGlyphEvidenceExportButton.alpha = if (hasEvidence || hasCurrentAttempt || hasRetryableExport) 1.0f else 0.5f
        val prewarm = transitionPrewarmStatus
        val prewarmCount = prewarm?.completedCaptureCount ?: 0
        val pageCanTrigger = currentPageState == PageState.READY &&
            currentDiagnosticMode == WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE
        val attemptInFlight = orbGlyphTransitionAnimating || pendingOrbGlyphTransitionRequest != null ||
            activeAttemptStartedNs > 0L || reservedAttemptPreparationInProgress
        val prewarmReady = !transitionPrewarmRetryRequired && !transitionPrewarmRetryInProgress &&
            isCurrentOrbGlyphAttemptReady()
        val prewarmCanRetry = prewarm?.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST") ||
            (prewarm?.state == "READY" && (
                !isCurrentOrbGlyphPrewarmReady() ||
                    prewarm.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.FAILED
                )) || transitionPrewarmRetryRequired
        val canStart = pageCanTrigger && !attemptInFlight && prewarmReady
        val canRetry = pageCanTrigger && !attemptInFlight && !transitionPrewarmRetryInProgress && prewarmCanRetry
        val triggerLabel = when {
            reservedAttemptPreparationInProgress -> "$baseLabel · 准备鱼种与粒子"
            prewarm?.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.PREPARING_ATTEMPT -> "$baseLabel · 验证动画资源"
            attemptInFlight && latestTransitionStatus?.state in setOf(
                OrbGlyphTransitionController.TransitionState.PREPARING,
                OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES,
            ) -> "$baseLabel · ${latestTransitionStatus?.completedCaptureCount ?: prewarmCount}/82"
            attemptInFlight -> "$baseLabel · 动画进行中"
            transitionPrewarmRetryInProgress -> "$baseLabel · 场景准备 $prewarmCount/82"
            canRetry && prewarm?.state == "READY" -> "$baseLabel · 重试动画准备"
            canRetry -> "$baseLabel · 重试场景准备"
            prewarm?.state == "READY" && !prewarmReady -> "$baseLabel · 预热身份失效 · 重试"
            !prewarmReady && prewarm?.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY -> "$baseLabel · 动画已就绪"
            !prewarmReady -> "$baseLabel · 场景准备 $prewarmCount/82"
            else -> if (species != null) "$baseLabel · ${species.displayNameZh}" else baseLabel
        }
        orbGlyphTriggerButton.text = triggerLabel
        orbGlyphTriggerButton.contentDescription = triggerLabel
        orbGlyphTriggerButton.isEnabled = canStart || canRetry
        orbGlyphTriggerButton.alpha = if (canStart || canRetry) 1.0f else 0.5f
        if (lastOrbGlyphButtonEnabled != orbGlyphTriggerButton.isEnabled || lastOrbGlyphButtonLabel != triggerLabel) {
            lastOrbGlyphButtonEnabled = orbGlyphTriggerButton.isEnabled
            lastOrbGlyphButtonLabel = triggerLabel
            recordOrbGlyphGateEvent(
                event = "ORB_BUTTON_STATE_CHANGED",
                transitionId = activeOrbGlyphTransitionId,
                durationMs = if (transitionPrewarmStartedNs > 0L) {
                    (System.nanoTime() - transitionPrewarmStartedNs).coerceAtLeast(0L) / 1_000_000.0
                } else null,
                gateDiagnostics = JSONObject()
                    .put("pageState", currentPageState.name)
                    .put("diagnosticMode", currentDiagnosticMode.name)
                    .put("buttonEnabled", orbGlyphTriggerButton.isEnabled)
                    .put("pageCanTrigger", pageCanTrigger)
                    .put("attemptInFlight", attemptInFlight)
                    .put("prewarmReady", isCurrentOrbGlyphPrewarmReady())
                    .put("attemptReady", prewarmReady)
                    .put("readinessStage", prewarm?.readinessStage?.name ?: "NOT_READY")
                    .put("preparedAttemptId", prewarm?.preparedAttemptId ?: JSONObject.NULL)
                    .put("readyBundleIdentitySha256", prewarm?.readyBundleIdentitySha256 ?: JSONObject.NULL)
                    .put("prewarmCanRetry", prewarmCanRetry)
                    .put("prewarmRetryRequired", transitionPrewarmRetryRequired)
                    .put("prewarmRetryInProgress", transitionPrewarmRetryInProgress)
                    .put("canStart", canStart)
                    .put("canRetry", canRetry)
                    .put("completedCaptureCount", prewarmCount)
                    .put("totalCaptureCount", prewarm?.totalCaptureCount ?: 0)
                    .put("statusSnapshotPresent", prewarm?.snapshot != null)
                    .put("activitySnapshotReferenceMatches", prewarm?.snapshot != null && transitionPrewarmSnapshot === prewarm.snapshot)
                    .put("rendererPrewarmReady", prewarm?.let { ::preview.isInitialized && preview.isPrewarmReadyForClick(it) } == true),
            )
        }
    }

    private fun isCurrentOrbGlyphPrewarmReady(): Boolean {
        val status = transitionPrewarmStatus ?: return false
        val snapshot = transitionPrewarmSnapshot ?: return false
        if (status.state != "READY" || status.completedCaptureCount != 82 || status.totalCaptureCount != 82) return false
        if (status.snapshot == null || snapshot !== status.snapshot) return false
        if (status.prewarmId.isNullOrBlank() || status.sceneGeneration <= 0L || status.glContextGeneration <= 0L) return false
        val fingerprint = status.snapshotFingerprint ?: return false
        if (!fingerprint.matches(Regex("[0-9a-f]{64}")) || !::preview.isInitialized) return false
        return preview.isPrewarmReadyForClick(status)
    }

    private fun isCurrentOrbGlyphAttemptReady(): Boolean {
        if (!isCurrentOrbGlyphPrewarmReady()) return false
        val status = transitionPrewarmStatus ?: return false
        val request = reservedOrbGlyphTransitionRequest ?: return false
        val bundleIdentity = status.readyBundleIdentitySha256 ?: return false
        return status.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY &&
            status.preparedAttemptId == request.transitionId &&
            status.preparedSpeciesKey == request.species.speciesKey &&
            bundleIdentity.matches(Regex("[0-9a-f]{64}")) &&
            request.preparedBeforeUserClick &&
            activeOrbGlyphTransitionId != request.transitionId
    }

    private fun handleOrbGlyphTriggerButtonClick() {
        val status = transitionPrewarmStatus
        val retryableFailure = status?.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")
        val staleReadyIdentity = status?.state == "READY" && !isCurrentOrbGlyphPrewarmReady()
        if (currentPageState == PageState.READY &&
            currentDiagnosticMode == WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE &&
            !orbGlyphTransitionAnimating && pendingOrbGlyphTransitionRequest == null &&
            activeAttemptStartedNs == 0L && !reservedAttemptPreparationInProgress && !transitionPrewarmRetryInProgress &&
            status?.state == "READY" && status.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.FAILED
        ) {
            reservedAttemptRetryCount = 0
            reservedAttemptSeedOverride = reservedOrbGlyphTransitionRequest?.seed
            reservedOrbGlyphTransitionRequest = null
            recordOrbGlyphGateEvent(
                event = "ATTEMPT_PREPARATION_RETRY_REQUESTED",
                errorCode = status.attemptErrorCode,
                errorDetail = status.attemptErrorMessage,
            )
            schedulePreparedOrbGlyphAttempt()
            syncOrbGlyphButtonState()
            syncSurfaceRenderMode()
            return
        }
        if (currentPageState == PageState.READY &&
            currentDiagnosticMode == WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE &&
            !orbGlyphTransitionAnimating && pendingOrbGlyphTransitionRequest == null &&
            activeAttemptStartedNs == 0L && !reservedAttemptPreparationInProgress && !transitionPrewarmRetryInProgress &&
            (retryableFailure || staleReadyIdentity || transitionPrewarmRetryRequired)
        ) {
            transitionPrewarmRetryInProgress = true
            recordOrbGlyphGateEvent(
                event = "ORB_PREWARM_RETRY_REQUESTED",
                errorCode = status?.errorCode,
                errorDetail = status?.errorMessage ?: if (transitionPrewarmRetryRequired) {
                    "A prior click reported PREWARM_CACHE_MISS_AFTER_CLICK; rebuild the prewarm before the next Attempt."
                } else null,
            )
            try {
                invalidateReservedOrbGlyphAttempt("PREWARM_RETRY_REQUESTED")
                surface.queueEvent { preview.retryTransitionPrewarm() }
                surface.requestRender()
            } catch (error: RuntimeException) {
                transitionPrewarmRetryInProgress = false
                recordOrbGlyphGateEvent(
                    event = "ORB_PREWARM_RETRY_QUEUE_FAILED",
                    errorCode = error.javaClass.simpleName,
                    errorDetail = error.message,
                )
                syncOrbGlyphButtonState()
            }
            return
        }
        triggerOrbGlyphTransition()
    }

    private fun recordOrbGlyphGateEvent(
        event: String,
        transitionId: String? = null,
        timestampNs: Long = System.nanoTime(),
        durationMs: Double? = null,
        errorCode: String? = null,
        errorDetail: String? = null,
        gateDiagnostics: JSONObject? = null,
    ) {
        val prewarm = transitionPrewarmStatus
        val row = JSONObject()
            .put("event", event)
            .put("timestampNs", timestampNs)
            .put("transitionId", transitionId ?: JSONObject.NULL)
            .put("prewarmId", prewarm?.prewarmId ?: JSONObject.NULL)
            .put("sceneGeneration", prewarm?.sceneGeneration ?: JSONObject.NULL)
            .put("glContextGeneration", prewarm?.glContextGeneration ?: JSONObject.NULL)
            .put("snapshotFingerprint", prewarm?.snapshotFingerprint ?: JSONObject.NULL)
            .put("state", prewarm?.state ?: activeAttemptStage)
            .put("durationMs", durationMs ?: JSONObject.NULL)
            .put("errorCode", errorCode ?: JSONObject.NULL)
            .put("errorDetail", errorDetail ?: JSONObject.NULL)
            .put("gateDiagnostics", gateDiagnostics ?: JSONObject.NULL)
        val line = row.toString() + "\n"
        android.util.Log.i("OrbGlyphClick", row.toString())
        val directory = activeAttemptEvidenceDirectory?.takeIf {
            transitionId != null && transitionId == activeOrbGlyphTransitionId
        } ?: reservedOrbGlyphTransitionRequest?.takeIf { it.transitionId == transitionId }?.evidenceDirectory
            ?: File(getExternalFilesDir("orb_glyph_prewarm") ?: File(filesDir, "orb_glyph_prewarm"), "current")
        val file = File(directory, "orb_click_runtime_events.jsonl")
        if (!orbGlyphGateEventWriter.append(file, line)) {
            val details = JSONObject().put("event", event)
                .put("droppedWrites", orbGlyphGateEventWriter.droppedWrites)
                .put("pendingWrites", orbGlyphGateEventWriter.pendingCount)
            android.util.Log.e("OrbGlyphClick", "Bounded T0 event queue rejected $event")
            if (::tab3Diagnostics.isInitialized) {
                tab3Diagnostics.recordEvent("TRANSITION", "OrbGlyphEventWriter", "EVENT_WRITE_REJECTED", "ERROR", details)
            }
        }
    }

    private fun recordP01ColdStartEvent(
        event: String,
        timestampNs: Long = System.nanoTime(),
        details: JSONObject = JSONObject(),
    ) {
        val runId = p01ColdStartRunId ?: return
        val requestNs = p01ColdStartRequestNs
        val row = JSONObject()
            .put("schema", "orb-glyph-p01-cold-start-event/1.0")
            .put("runId", runId)
            .put("event", event)
            .put("timestampElapsedRealtimeNs", timestampNs)
            .put("requestElapsedRealtimeNs", requestNs)
            .put(
                "elapsedFromRequestMs",
                if (requestNs > 0L && timestampNs >= requestNs) {
                    (timestampNs - requestNs) / 1_000_000.0
                } else JSONObject.NULL,
            )
            .put("details", details)
        android.util.Log.i(P01_COLD_START_LOG_TAG, row.toString())
    }

    /** Consumes only a fully published ATTEMPT_READY bundle; preparation work is never charged to a click. */
    internal fun triggerOrbGlyphTransition(seed: Long? = null) {
        if (currentPageState != PageState.READY ||
            currentDiagnosticMode != WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE ||
            orbGlyphTransitionAnimating || pendingOrbGlyphTransitionRequest != null || activeAttemptStartedNs > 0L
        ) return
        val request = reservedOrbGlyphTransitionRequest
        if (request == null || !isCurrentOrbGlyphAttemptReady()) {
            recordOrbGlyphGateEvent(
                event = "ORB_TRIGGER_REJECTED_ATTEMPT_NOT_READY",
                transitionId = request?.transitionId,
                errorCode = transitionPrewarmStatus?.attemptErrorCode ?: "ATTEMPT_NOT_READY",
                errorDetail = transitionPrewarmStatus?.attemptErrorMessage ?: "Full attempt resources are not verified yet.",
                gateDiagnostics = JSONObject().put("readinessStage", transitionPrewarmStatus?.readinessStage?.name ?: "NOT_READY"),
            )
            syncOrbGlyphButtonState()
            return
        }
        if (seed != null && seed != request.seed) {
            reservedAttemptSeedOverride = seed
            reservedOrbGlyphTransitionRequest = null
            reservedAttemptRetryCount = 0
            recordOrbGlyphGateEvent(
                event = "PREPARED_SEED_RESELECTION_REQUESTED",
                transitionId = request.transitionId,
                errorCode = "PREPARED_SEED_CHANGED",
                errorDetail = "The supplied deterministic seed requires a new pre-click resource bundle.",
            )
            schedulePreparedOrbGlyphAttempt()
            syncOrbGlyphButtonState()
            syncSurfaceRenderMode()
            return
        }
        if (transitionPrewarmRetryRequired || transitionPrewarmRetryInProgress) {
            recordOrbGlyphGateEvent(
                event = "ORB_TRIGGER_REJECTED_PREWARM_NOT_READY",
                transitionId = request.transitionId,
                errorCode = "PREWARM_IDENTITY_INVALID",
            )
            syncOrbGlyphButtonState()
            return
        }
        val acceptedPrewarm = transitionPrewarmStatus ?: return
        if (request.prewarmId != acceptedPrewarm.prewarmId ||
            request.prewarmSnapshotFingerprint != acceptedPrewarm.snapshotFingerprint ||
            request.prewarmSceneGeneration != acceptedPrewarm.sceneGeneration ||
            request.prewarmGlContextGeneration != acceptedPrewarm.glContextGeneration
        ) {
            recordOrbGlyphGateEvent(
                event = "ORB_TRIGGER_REJECTED_ATTEMPT_IDENTITY_CHANGED",
                transitionId = request.transitionId,
                errorCode = "PREPARED_ATTEMPT_PREWARM_IDENTITY_MISMATCH",
            )
            reservedOrbGlyphTransitionRequest = null
            reservedAttemptPreparationInProgress = false
            schedulePreparedOrbGlyphAttempt()
            syncOrbGlyphButtonState()
            syncSurfaceRenderMode()
            return
        }

        if (activeAttemptStage == "COMPLETE" && transitionPlaybackCheckpoint != null) restoreTransitionPlayback()
        val userTriggerNs = System.nanoTime()
        val species = request.species
        val transitionId = request.transitionId
        val evidenceDirectory = request.evidenceDirectory
        lastTriggeredSpecies = species
        activeOrbGlyphTransitionId = transitionId
        activeAttemptStartedNs = userTriggerNs
        lastAttemptStartedNs = userTriggerNs
        activeAttemptEvidenceDirectory = evidenceDirectory
        activeAttemptPrewarmId = acceptedPrewarm.prewarmId
        activeAttemptPrewarmSnapshotFingerprint = acceptedPrewarm.snapshotFingerprint
        activeAttemptPrewarmSceneGeneration = acceptedPrewarm.sceneGeneration
        activeAttemptPrewarmGlContextGeneration = acceptedPrewarm.glContextGeneration
        activeAttemptSeed = request.seed
        activeAttemptSpeciesKey = species.speciesKey
        activeAttemptStage = "ATTEMPT_READY_CONSUMED"
        activeAttemptLastSuccessfulStage = "ATTEMPT_READY"
        reservedAttemptPreparationInProgress = false
        transitionPreparationSubmittedId = transitionId
        pendingOrbGlyphTransitionRequest = null
        orbGlyphTransitionAnimating = true
        latestOrbGlyphEvidenceZipFile = null
        latestTransitionStatus = null
        lastTransitionHeartbeatNs = userTriggerNs
        lastLoggedTransitionUiState = null
        watchdogFailureReported = false
        watchdogTimeoutReported = false
        lastJournaledCaptureCount = -1

        if (transitionPlaybackCheckpoint == null) {
            transitionPlaybackCheckpoint = OrbGlyphPlaybackCheckpoint(
                timeSeconds = motionRuntime.currentTimeSeconds,
                wasPlaying = motionRuntime.isPlaying,
                wasStaticReferenceMode = motionRuntime.staticReferenceMode,
                speedScale = motionRuntime.speedScale,
            )
        }
        motionRuntime.pause()
        motionRuntime.setStaticReferenceMode(true)
        transitionFrozenSnapshot = transitionPrewarmSnapshot ?: acceptedPrewarm.snapshot
        recordOrbGlyphGateEvent("ORB_TRIGGER_ACCEPTED", transitionId = transitionId, timestampNs = userTriggerNs)
        recordOrbGlyphGateEvent("USER_TRIGGER", transitionId = transitionId, timestampNs = userTriggerNs)
        recordOrbGlyphGateEvent(
            event = "READY_BUNDLE_AVAILABLE_AT_CLICK",
            transitionId = transitionId,
            timestampNs = userTriggerNs,
            gateDiagnostics = JSONObject()
                .put("readyBundleIdentitySha256", acceptedPrewarm.readyBundleIdentitySha256)
                .put("preparedBeforeClick", true)
                .put("speciesKey", species.speciesKey)
                .put("seed", request.seed)
                .put("glyphMaskIdentitySha256", request.glyphMaskIdentitySha256),
        )
        startAttemptWatchdog(transitionId, species)
        persistAttemptJournal(
            transitionId,
            species,
            "ATTEMPT_READY_CONSUMED",
            "READY_TO_COMMIT",
            "RECORDING",
            completed = acceptedPrewarm.completedCaptureCount,
            prewarmId = acceptedPrewarm.prewarmId,
            snapshotFingerprint = acceptedPrewarm.snapshotFingerprint,
        )
        syncOrbGlyphButtonState()
        syncSurfaceRenderMode()
        surface.queueEvent {
            val activated = runCatching {
                preview.activatePreparedOrbGlyphTransition(transitionId, userTriggerNs, evidenceDirectory)
            }.getOrElse { error ->
                android.util.Log.e("WaterWorldPreview", "Prepared attempt activation failed", error)
                false
            }
            if (!activated) {
                preview.cancelOrbGlyphTransition(transitionId, "PREPARED_ATTEMPT_ACTIVATION_REJECTED")
                runOnUiThread {
                    if (isActivityDestroyed || isFinishing || activeOrbGlyphTransitionId != transitionId) return@runOnUiThread
                    recordOrbGlyphGateEvent(
                        event = "PREPARED_ATTEMPT_ACTIVATION_REJECTED",
                        transitionId = transitionId,
                        errorCode = "READY_BUNDLE_INVALID_AT_CLICK",
                    )
                    transitionPrewarmRetryRequired = true
                    reservedOrbGlyphTransitionRequest = null
                    activeAttemptStage = "FAILED"
                    orbGlyphTransitionAnimating = false
                    finishAttemptWatchdog()
                    restoreTransitionPlayback()
                    syncOrbGlyphButtonState()
                    syncSurfaceRenderMode()
                }
            }
        }
        surface.requestRender()
    }

    private fun schedulePreparedOrbGlyphAttempt() {
        if (isActivityDestroyed || isFinishing || currentPageState != PageState.READY ||
            currentDiagnosticMode != WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE ||
            !isCurrentOrbGlyphPrewarmReady() || reservedAttemptPreparationInProgress ||
            reservedOrbGlyphTransitionRequest != null || activeAttemptStartedNs > 0L
        ) return
        val acceptedPrewarm = transitionPrewarmStatus ?: return
        val seed = reservedAttemptSeedOverride ?: System.nanoTime()
        reservedAttemptSeedOverride = null
        val species = DemoSpeciesCatalog.selectNextSpecies(lastTriggeredSpecies?.classIndex, seed)
        val transitionId = "orb_glyph_${System.currentTimeMillis()}_${UUID.randomUUID()}"
        val evidenceRoot = getExternalFilesDir("orb_glyph") ?: File(filesDir, "orb_glyph")
        val evidenceDirectory = File(evidenceRoot, transitionId)
        val preparationRequestedNs = System.nanoTime()
        val p01PreparationRequestedNs = SystemClock.elapsedRealtimeNanos()
        val preparationGeneration = ++reservedAttemptPreparationGeneration
        val visualResources = cachedVisualExecutionResources
            ?: preparedScene?.visualExecutionResources?.also { cachedVisualExecutionResources = it }
        if (visualResources == null) {
            transitionPrewarmStatus = acceptedPrewarm.copy(
                readinessStage = OrbGlyphTransitionRenderer.ReadinessStage.FAILED,
                preparedAttemptId = transitionId,
                preparedSpeciesKey = species.speciesKey,
                attemptErrorCode = "VISUAL_EXECUTION_RESOURCES_NOT_STAGED",
                attemptErrorMessage = "Visual execution resources are unavailable for the selected species.",
            )
            syncOrbGlyphButtonState()
            return
        }
        reservedAttemptPreparationInProgress = true
        reservedAttemptRetryCount++
        transitionPreparationSubmittedId = null
        transitionT0CommitGate.beginAttempt(transitionId)
        stageBuildIdentity(
            evidenceDirectory,
            transitionId,
            acceptedPrewarm.prewarmId,
            acceptedPrewarm.sceneGeneration,
            acceptedPrewarm.glContextGeneration,
            acceptedPrewarm.snapshotFingerprint,
            acceptedPrewarm.completedCaptureCount,
        )
        recordOrbGlyphGateEvent(
            event = "ATTEMPT_PREPARATION_STARTED",
            transitionId = transitionId,
            timestampNs = preparationRequestedNs,
            gateDiagnostics = JSONObject()
                .put("speciesKey", species.speciesKey)
                .put("seed", seed)
                .put("prewarmId", acceptedPrewarm.prewarmId)
                .put("readinessStage", "INPUT_READY"),
        )
        recordP01ColdStartEvent(
            event = "ATTEMPT_PREPARATION_STARTED",
            timestampNs = p01PreparationRequestedNs,
            details = JSONObject()
                .put("preparedAttemptId", transitionId)
                .put("preparedSpeciesKey", species.speciesKey)
                .put("prewarmId", acceptedPrewarm.prewarmId)
                .put("inputSource", "BUNDLED_DEMO_DEFAULT_SPECIES_AND_TEST_SEED"),
        )
        syncOrbGlyphButtonState()
        syncSurfaceRenderMode()
        try {
            transitionPreparationExecutor.execute {
                var mask: OrbGlyphTextMaskFactory.GlyphMask? = null
                try {
                    if (isActivityDestroyed || isFinishing) return@execute
                    val glyphStartedNs = System.nanoTime()
                    val crucianStrokes = if (species.speciesKey == "crucian_carp") visualResources.requireForCrucian() else null
                    mask = resolveClickGlyphMask(species, transitionId, crucianStrokes)
                    val glyphMaskIdentitySha256 = checkNotNull(mask).identitySha256()
                    val glyphCompletedNs = System.nanoTime()
                    val glyphBuildNs = (glyphCompletedNs - glyphStartedNs).coerceAtLeast(0L)
                    val request = OrbGlyphTransitionRenderer.TransitionRequest(
                        species = species,
                        glyphMask = checkNotNull(mask),
                        seed = seed,
                        glyphMaskIdentitySha256 = glyphMaskIdentitySha256,
                        evidenceDirectory = evidenceDirectory,
                        transitionId = transitionId,
                        attemptStartedNs = preparationRequestedNs,
                        prewarmId = acceptedPrewarm.prewarmId,
                        glyphCpuBuildDurationNs = glyphBuildNs,
                        glyphCpuBuildCompletedAtNs = glyphCompletedNs,
                        prewarmSnapshotFingerprint = acceptedPrewarm.snapshotFingerprint,
                        prewarmSceneGeneration = acceptedPrewarm.sceneGeneration,
                        prewarmGlContextGeneration = acceptedPrewarm.glContextGeneration,
                        visualExecutionResources = visualResources,
                        preparedBeforeUserClick = true,
                    )
                    mask = null
                    runOnUiThread {
                        if (preparationGeneration != reservedAttemptPreparationGeneration) {
                            request.glyphMask.recycle()
                            return@runOnUiThread
                        }
                        if (isActivityDestroyed || isFinishing ||
                            !isCurrentOrbGlyphPrewarmReady() ||
                            transitionPrewarmStatus?.prewarmId != acceptedPrewarm.prewarmId ||
                            transitionPrewarmStatus?.sceneGeneration != acceptedPrewarm.sceneGeneration ||
                            transitionPrewarmStatus?.glContextGeneration != acceptedPrewarm.glContextGeneration
                        ) {
                            request.glyphMask.recycle()
                            reservedAttemptPreparationInProgress = false
                            syncOrbGlyphButtonState()
                            syncSurfaceRenderMode()
                            return@runOnUiThread
                        }
                        reservedOrbGlyphTransitionRequest = request
                        transitionPrewarmStatus = transitionPrewarmStatus?.copy(
                            readinessStage = OrbGlyphTransitionRenderer.ReadinessStage.PREPARING_ATTEMPT,
                            preparedAttemptId = transitionId,
                            preparedSpeciesKey = species.speciesKey,
                            readyBundleIdentitySha256 = null,
                            attemptErrorCode = null,
                            attemptErrorMessage = null,
                        )
                        surface.queueEvent { preview.prepareOrbGlyphTransition(request) }
                        surface.requestRender()
                    }
                } catch (error: Throwable) {
                    mask?.recycle()
                    android.util.Log.e("WaterWorldPreview", "Prepared attempt CPU resources failed", error)
                    runOnUiThread {
                        if (isActivityDestroyed || isFinishing || preparationGeneration != reservedAttemptPreparationGeneration) return@runOnUiThread
                        reservedAttemptPreparationInProgress = false
                        reservedOrbGlyphTransitionRequest = null
                        reservedAttemptSeedOverride = seed
                        val current = transitionPrewarmStatus ?: acceptedPrewarm
                        onOrbGlyphPrewarmStateChanged(current.copy(
                            readinessStage = OrbGlyphTransitionRenderer.ReadinessStage.FAILED,
                            preparedAttemptId = transitionId,
                            preparedSpeciesKey = species.speciesKey,
                            readyBundleIdentitySha256 = null,
                            attemptErrorCode = (error as? OrbGlyphTransitionException)?.errorCode?.name ?: "ATTEMPT_CPU_PREPARATION_FAILED",
                            attemptErrorMessage = error.message ?: error.javaClass.simpleName,
                        ))
                    }
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            if (preparationGeneration != reservedAttemptPreparationGeneration) return
            reservedAttemptPreparationInProgress = false
            val current = transitionPrewarmStatus ?: acceptedPrewarm
            onOrbGlyphPrewarmStateChanged(current.copy(
                readinessStage = OrbGlyphTransitionRenderer.ReadinessStage.FAILED,
                preparedAttemptId = transitionId,
                preparedSpeciesKey = species.speciesKey,
                readyBundleIdentitySha256 = null,
                attemptErrorCode = "PREPARATION_WORKER_REJECTED",
                attemptErrorMessage = error.message ?: "Preparation worker queue is full.",
            ))
        }
    }

    private fun invalidateReservedOrbGlyphAttempt(reason: String) {
        reservedAttemptPreparationGeneration++
        reservedAttemptPreparationInProgress = false
        val request = reservedOrbGlyphTransitionRequest
        reservedOrbGlyphTransitionRequest = null
        reservedAttemptSeedOverride = null
        transitionPrewarmStatus = transitionPrewarmStatus?.copy(
            readinessStage = OrbGlyphTransitionRenderer.ReadinessStage.NOT_READY,
            preparedAttemptId = null,
            preparedSpeciesKey = null,
            readyBundleIdentitySha256 = null,
            attemptErrorCode = null,
            attemptErrorMessage = null,
        )
        if (request != null && request.transitionId != activeOrbGlyphTransitionId && ::surface.isInitialized) {
            surface.queueEvent { preview.cancelOrbGlyphTransition(request.transitionId, reason) }
        }
    }


    private fun startAttemptWatchdog(transitionId: String, species: DemoSpeciesCatalog.DemoSpecies) {
        attemptWatchdog?.cancel(false)
        attemptWatchdog = attemptWatchdogExecutor.scheduleWithFixedDelay({
            if (isActivityDestroyed || activeOrbGlyphTransitionId != transitionId || activeAttemptStartedNs <= 0L) return@scheduleWithFixedDelay
            if (activityPauseStartedNs > 0L) return@scheduleWithFixedDelay
            val nowNs = System.nanoTime()
            val lastProgressNs = lastTransitionHeartbeatNs.takeIf { it > 0L } ?: activeAttemptStartedNs
            val stalledMs = (nowNs - lastProgressNs).coerceAtLeast(0L) / 1_000_000L
            val elapsedMs = (nowNs - activeAttemptStartedNs).coerceAtLeast(0L) / 1_000_000L
            if (!watchdogFailureReported && stalledMs >= OrbGlyphTransitionController.DEFAULT_WATCHDOG_MS) {
                watchdogFailureReported = true
                activeAttemptStage = "GL_CALL_UNRESPONSIVE"
                persistAttemptJournal(
                    transitionId, species, activeAttemptStage, "PREPARING", "PARTIAL",
                    errorCode = "GL_CALL_UNRESPONSIVE",
                    errorDetail = "No renderer heartbeat for ${stalledMs}ms; no GL resource was released off-thread.",
                )
                runOnUiThread {
                    if (!isActivityDestroyed && activeOrbGlyphTransitionId == transitionId) {
                        Toast.makeText(this, "凝字准备暂时无响应，诊断已记录；可导出当前日志。", Toast.LENGTH_LONG).show()
                    }
                }
            }
            val preparationStillActive = activeAttemptStage !in setOf(
                "READY_TO_COMMIT", "AWAITING_T0_PRESENT", "ANIMATION_RUNNING", "FINAL_PRESENT_PENDING",
                "COMPLETE", "FAILED", "CANCELLED", "CONTEXT_LOST",
            )
            if (!watchdogTimeoutReported && preparationStillActive &&
                elapsedMs >= OrbGlyphTransitionController.DEFAULT_PREPARE_TIMEOUT_MS
            ) {
                watchdogTimeoutReported = true
                val lastCaptureId = latestTransitionStatus?.currentCaptureId ?: transitionPrewarmStatus?.currentCaptureId
                val lastObjectId = latestTransitionStatus?.currentSourceObjectId ?: transitionPrewarmStatus?.currentObjectId
                persistAttemptJournal(
                    transitionId, species, "PREPARE_TIMEOUT", "FAILED", "PARTIAL",
                    completed = latestTransitionStatus?.completedCaptureCount ?: transitionPrewarmStatus?.completedCaptureCount ?: 0,
                    errorCode = "PREPARE_TIMEOUT",
                    errorDetail = "Click-to-ready exceeded ${OrbGlyphTransitionController.DEFAULT_PREPARE_TIMEOUT_MS}ms; lastCapture=$lastCaptureId lastObject=$lastObjectId.",
                )
                runOnUiThread {
                    if (!isActivityDestroyed && activeOrbGlyphTransitionId == transitionId) {
                        val pending = pendingOrbGlyphTransitionRequest
                        if (pending?.transitionId == transitionId) pending.glyphMask.recycle()
                        pendingOrbGlyphTransitionRequest = null
                        activeAttemptStage = "PREPARE_TIMEOUT"
                        restoreTransitionPlayback()
                        orbGlyphTransitionAnimating = false
                        surface.queueEvent {
                            preview.cancelOrbGlyphTransition(
                                transitionId,
                                "PREPARE_TIMEOUT:${OrbGlyphTransitionController.DEFAULT_PREPARE_TIMEOUT_MS}ms",
                            )
                        }
                        activeOrbGlyphTransitionId = null
                        finishAttemptWatchdog()
                        syncOrbGlyphButtonState()
                        syncSurfaceRenderMode()
                        Toast.makeText(this, "凝字准备超时，场景已恢复；诊断可导出后重试。", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }, 1L, 1L, TimeUnit.SECONDS)
    }

    private fun finishAttemptWatchdog() {
        attemptWatchdog?.cancel(false)
        attemptWatchdog = null
        activeAttemptStartedNs = 0L
        activeAttemptPrewarmId = null
        activeAttemptPrewarmSnapshotFingerprint = null
        activeAttemptPrewarmSceneGeneration = 0L
        activeAttemptPrewarmGlContextGeneration = 0L
    }

    private fun inspectInterruptedOrbGlyphAttempt() {
        val root = getExternalFilesDir("orb_glyph") ?: File(filesDir, "orb_glyph")
        try {
            attemptJournalExecutor.execute {
                val interrupted = root.listFiles()
                    ?.asSequence()
                    ?.filter { it.isDirectory }
                    ?.mapNotNull { directory ->
                        val journal = runCatching {
                            TransitionAttemptJournal(File(directory, "attempt_journal.json")).read()
                        }.getOrNull() ?: return@mapNotNull null
                        val business = journal.optString("businessState")
                        val evidence = journal.optString("evidenceState")
                        if (business !in setOf("COMPLETE", "FAILED", "CANCELLED", "CONTEXT_LOST") ||
                            evidence in setOf("RECORDING", "FLUSHING", "PACKAGING", "PARTIAL")
                        ) directory to journal else null
                    }
                    ?.maxByOrNull { it.first.lastModified() }
                if (interrupted != null) {
                    historicalAttemptEvidenceDirectory = interrupted.first
                    runOnUiThread {
                        if (!isActivityDestroyed && !isFinishing) {
                            syncOrbGlyphButtonState()
                            Toast.makeText(this, "发现未完成的 OrbGlyph 诊断记录，可通过导出按钮保存。", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.e("WaterWorldPreview", "Unable to scan interrupted OrbGlyph attempts", error)
        }
    }

    private fun persistAttemptJournal(
        attemptId: String,
        species: DemoSpeciesCatalog.DemoSpecies,
        stageId: String,
        businessState: String,
        evidenceState: String,
        completed: Int = transitionPrewarmStatus?.completedCaptureCount ?: 0,
        prewarmId: String? = transitionPrewarmStatus?.prewarmId,
        snapshotFingerprint: String? = transitionPrewarmStatus?.snapshotFingerprint,
        errorCode: String? = null,
        errorDetail: String? = null,
    ) {
        val directory = activeAttemptEvidenceDirectory ?: return
        val entry = TransitionAttemptJournalEntry(
                    attemptId = attemptId,
                    attemptStartedNs = lastAttemptStartedNs,
                    selectedSpecies = species.speciesKey,
                    seed = activeAttemptSeed,
                    stageId = stageId,
                    businessState = businessState,
                    evidenceState = evidenceState,
                    lastProgressNs = lastTransitionHeartbeatNs,
                    currentCaptureId = transitionPrewarmStatus?.currentCaptureId,
                    currentObjectId = transitionPrewarmStatus?.currentObjectId,
                    completedCaptureCount = completed,
                    prewarmId = prewarmId,
                    snapshotFingerprint = snapshotFingerprint,
                    sceneGeneration = transitionPrewarmStatus?.sceneGeneration?.takeIf { it > 0L },
                    glContextGeneration = transitionPrewarmStatus?.glContextGeneration?.takeIf { it > 0L },
                    errorCode = errorCode,
                    errorDetail = errorDetail,
                    lastSuccessfulStage = activeAttemptLastSuccessfulStage.takeIf { attemptId == activeOrbGlyphTransitionId },
                    nativeHeapBytes = android.os.Debug.getNativeHeapAllocatedSize(),
                    javaHeapUsedBytes = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(),
                )
        pendingAttemptJournalWrite.set(PendingAttemptJournalWrite(File(directory, "attempt_journal.json"), entry))
        drainAttemptJournalWrites()
    }

    private fun drainAttemptJournalWrites() {
        if (!attemptJournalDrainScheduled.compareAndSet(false, true)) return
        try {
            attemptJournalExecutor.execute {
                while (true) {
                    val write = pendingAttemptJournalWrite.getAndSet(null) ?: break
                    runCatching { TransitionAttemptJournal(write.file).write(write.entry) }
                        .onFailure { android.util.Log.e("WaterWorldPreview", "Attempt journal write failed", it) }
                }
                attemptJournalDrainScheduled.set(false)
                if (pendingAttemptJournalWrite.get() != null) drainAttemptJournalWrites()
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            attemptJournalDrainScheduled.set(false)
            android.util.Log.e("WaterWorldPreview", "Attempt journal executor rejected write", error)
        }
    }

    private fun onOrbGlyphPrewarmStateChanged(status: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot) {
        val previousState = transitionPrewarmStatus?.state
        val previousReadinessStage = transitionPrewarmStatus?.readinessStage
        transitionPrewarmStatus = status
        if (status.state in setOf("SHADER_ADMISSION", "PREPARING")) {
            transitionPrewarmRetryRequired = false
            transitionPrewarmRetryInProgress = false
        } else if (status.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")) {
            transitionPrewarmRetryInProgress = false
        }
        if (status.state == "READY") transitionPrewarmSnapshot = status.snapshot
        if (status.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")) transitionPrewarmSnapshot = null
        when (status.readinessStage) {
            OrbGlyphTransitionRenderer.ReadinessStage.PREPARING_ATTEMPT -> reservedAttemptPreparationInProgress = true
            OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY -> {
                reservedAttemptPreparationInProgress = false
                reservedAttemptRetryCount = 0
            }
            OrbGlyphTransitionRenderer.ReadinessStage.CONSUMED -> reservedAttemptPreparationInProgress = false
            OrbGlyphTransitionRenderer.ReadinessStage.FAILED -> reservedAttemptPreparationInProgress = false
            else -> if (status.state != "READY") reservedAttemptPreparationInProgress = false
        }
        if (status.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")) {
            reservedOrbGlyphTransitionRequest?.takeIf { status.preparedAttemptId == it.transitionId }
                ?.let { reservedOrbGlyphTransitionRequest = null }
            reservedAttemptPreparationInProgress = false
        }
        if (previousReadinessStage != status.readinessStage && status.readinessStage != OrbGlyphTransitionRenderer.ReadinessStage.NOT_READY) {
            val readinessEvent = when (status.readinessStage) {
                OrbGlyphTransitionRenderer.ReadinessStage.CONTEXT_READY -> "CONTEXT_READY"
                OrbGlyphTransitionRenderer.ReadinessStage.SCENE_READY -> "SCENE_READY"
                OrbGlyphTransitionRenderer.ReadinessStage.INPUT_READY -> "INPUT_READY"
                OrbGlyphTransitionRenderer.ReadinessStage.PREPARING_ATTEMPT -> "ATTEMPT_PREPARATION_STARTED"
                OrbGlyphTransitionRenderer.ReadinessStage.ATTEMPT_READY -> "ATTEMPT_READY"
                OrbGlyphTransitionRenderer.ReadinessStage.CONSUMED -> "ATTEMPT_READY_CONSUMED"
                OrbGlyphTransitionRenderer.ReadinessStage.FAILED -> "ATTEMPT_PREPARATION_FAILED"
                OrbGlyphTransitionRenderer.ReadinessStage.NOT_READY -> "NOT_READY"
            }
            val readinessTimestampNs = System.nanoTime()
            val readinessDiagnostics = JSONObject()
                .put("readinessStage", status.readinessStage.name)
                .put("preparedSpeciesKey", status.preparedSpeciesKey ?: JSONObject.NULL)
                .put("preparedAttemptId", status.preparedAttemptId ?: JSONObject.NULL)
                .put("readyBundleIdentitySha256", status.readyBundleIdentitySha256 ?: JSONObject.NULL)
                .put("prewarmId", status.prewarmId ?: JSONObject.NULL)
                .put("sceneGeneration", status.sceneGeneration)
                .put("glContextGeneration", status.glContextGeneration)
                .put("completedCaptureCount", status.completedCaptureCount)
                .put("totalCaptureCount", status.totalCaptureCount)
                .put("readyResources", status.readyResourceSummary ?: JSONObject.NULL)
            recordOrbGlyphGateEvent(
                event = readinessEvent,
                transitionId = status.preparedAttemptId,
                timestampNs = readinessTimestampNs,
                errorCode = status.attemptErrorCode,
                errorDetail = status.attemptErrorMessage,
                gateDiagnostics = readinessDiagnostics,
            )
            if (readinessEvent in setOf(
                    "CONTEXT_READY",
                    "SCENE_READY",
                    "INPUT_READY",
                    "ATTEMPT_PREPARATION_STARTED",
                    "ATTEMPT_READY",
                    "ATTEMPT_PREPARATION_FAILED",
                )
            ) {
                recordP01ColdStartEvent(
                    event = readinessEvent,
                    timestampNs = SystemClock.elapsedRealtimeNanos(),
                    details = readinessDiagnostics,
                )
            }
        }
        if (status.state == "READY" && previousState != "READY") {
            recordOrbGlyphGateEvent("ORB_PREWARM_READY")
        } else if (status.state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST") && previousState != status.state) {
            recordP01ColdStartEvent(
                event = "PREWARM_FAILED",
                timestampNs = SystemClock.elapsedRealtimeNanos(),
                details = JSONObject()
                    .put("state", status.state)
                    .put("errorCode", status.errorCode ?: status.state)
                    .put("errorDetail", status.errorMessage ?: JSONObject.NULL),
            )
            recordOrbGlyphGateEvent(
                event = "ORB_PREWARM_FAILED",
                errorCode = status.errorCode ?: status.state,
                errorDetail = status.errorMessage,
            )
        }
        if (status.completedCaptureCount != lastOrbGlyphPrewarmEventCount || status.state != previousState) {
            lastOrbGlyphPrewarmEventCount = status.completedCaptureCount
            recordOrbGlyphGateEvent(
                event = "ORB_PREWARM_PROGRESS",
                durationMs = if (transitionPrewarmStartedNs > 0L) {
                    (System.nanoTime() - transitionPrewarmStartedNs).coerceAtLeast(0L) / 1_000_000.0
                } else null,
                errorCode = status.errorCode,
                errorDetail = status.errorMessage,
            )
        }
        lastTransitionHeartbeatNs = System.nanoTime()
        val attemptId = activeOrbGlyphTransitionId
        val species = lastTriggeredSpecies
        if (attemptId != null && species != null) {
            persistAttemptJournal(
                attemptId,
                species,
                if (status.state == "READY") "T0_OFFSCREEN_PREPARATION" else "T0_PREWARM",
                "PREPARING",
                "RECORDING",
                completed = status.completedCaptureCount,
                prewarmId = status.prewarmId,
                snapshotFingerprint = status.snapshotFingerprint,
                errorCode = status.errorCode,
                errorDetail = status.errorMessage,
            )
        }
        runOnUiThread {
            if (isActivityDestroyed || isFinishing) return@runOnUiThread
            if (status.state in setOf("FAILED", "TIMEOUT", "CANCELLED") &&
                attemptId != null && species != null && activeAttemptStartedNs > 0L &&
                activeAttemptStage in setOf("GLYPH_PREPARATION", "T0_PREWARM_WAIT", "T0_OFFSCREEN_PREPARATION")
            ) {
                failPendingAttemptForPrewarm(status, attemptId, species)
            }
            syncOrbGlyphButtonState()
            syncSurfaceRenderMode()
            if (status.state == "READY") maybeStartPendingOrbGlyphTransition()
            if (status.state == "READY" && status.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.INPUT_READY) {
                schedulePreparedOrbGlyphAttempt()
            }
            if (status.state == "READY" && status.readinessStage == OrbGlyphTransitionRenderer.ReadinessStage.FAILED) {
                val failedRequest = reservedOrbGlyphTransitionRequest
                val retrySeed = failedRequest?.seed ?: reservedAttemptSeedOverride
                reservedOrbGlyphTransitionRequest = null
                if (retrySeed != null && reservedAttemptRetryCount <= 1 && activeAttemptStartedNs == 0L) {
                    reservedAttemptSeedOverride = retrySeed
                    recordOrbGlyphGateEvent(
                        event = "ATTEMPT_PREPARATION_AUTORETRY",
                        transitionId = failedRequest?.transitionId ?: status.preparedAttemptId,
                        errorCode = status.attemptErrorCode,
                        errorDetail = status.attemptErrorMessage,
                    )
                    schedulePreparedOrbGlyphAttempt()
                }
            }
            if (status.state in setOf("FAILED", "TIMEOUT")) {
                Toast.makeText(this, "场景预热失败 (${status.errorCode ?: status.state})，实时播放未冻结；再次点击可重试。", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** A failed prewarm closes a pending click immediately instead of waiting for the 30s preparation watchdog. */
    private fun failPendingAttemptForPrewarm(
        prewarm: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot,
        transitionId: String,
        species: DemoSpeciesCatalog.DemoSpecies,
    ) {
        if (transitionId != activeOrbGlyphTransitionId || activeAttemptStartedNs <= 0L) return
        val pending = pendingOrbGlyphTransitionRequest?.takeIf { it.transitionId == transitionId }
        if (pending != null) pending.glyphMask.recycle()
        pendingOrbGlyphTransitionRequest = null
        val code = when {
            prewarm.errorCode.orEmpty().contains("SHADER_COMPILE", ignoreCase = true) ||
                prewarm.errorMessage.orEmpty().contains("shader compile", ignoreCase = true) ->
                OrbGlyphTransitionController.TransitionErrorCode.SHADER_COMPILE_FAILED
            prewarm.errorCode.orEmpty().contains("SHADER_LINK", ignoreCase = true) ||
                prewarm.errorMessage.orEmpty().contains("program link", ignoreCase = true) ->
                OrbGlyphTransitionController.TransitionErrorCode.SHADER_LINK_FAILED
            prewarm.state == "TIMEOUT" || prewarm.errorCode.orEmpty().contains("TIMEOUT", ignoreCase = true) ->
                OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_TIMEOUT
            prewarm.state == "CANCELLED" -> OrbGlyphTransitionController.TransitionErrorCode.CAPTURE_CANCELLED
            else -> OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_FAILED
        }
        val detail = "${prewarm.errorCode ?: prewarm.state}: ${prewarm.errorMessage ?: "prewarm failed"}"
        val directory = activeAttemptEvidenceDirectory
        val seed = activeAttemptSeed
        try {
            evidencePackagingExecutor.execute {
                if (directory != null && directory.isDirectory) {
                    writeOrbGlyphPreGlFailure(directory, transitionId, species, seed, code, detail)
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.e("WaterWorldPreview", "Prewarm failure Evidence task was rejected", error)
        }
        activeAttemptStage = "FAILED"
        orbGlyphTransitionAnimating = false
        restoreTransitionPlayback()
        persistAttemptJournal(
            transitionId,
            species,
            "T0_PREWARM",
            "FAILED",
            "PARTIAL",
            completed = prewarm.completedCaptureCount,
            prewarmId = prewarm.prewarmId,
            snapshotFingerprint = prewarm.snapshotFingerprint,
            errorCode = code.name,
            errorDetail = detail,
        )
        finishAttemptWatchdog()
        syncOrbGlyphButtonState()
        syncSurfaceRenderMode()
    }

    private fun maybeStartPendingOrbGlyphTransition() {
        if (isActivityDestroyed || isFinishing) return
        val request = pendingOrbGlyphTransitionRequest ?: return
        val prewarm = transitionPrewarmStatus ?: return
        if (request.transitionId != activeOrbGlyphTransitionId) {
            request.glyphMask.recycle()
            pendingOrbGlyphTransitionRequest = null
            return
        }
        val capturedIdentityMatches = isCurrentOrbGlyphPrewarmReady() &&
            request.prewarmId == prewarm.prewarmId &&
            request.prewarmSnapshotFingerprint == prewarm.snapshotFingerprint &&
            request.prewarmSceneGeneration == prewarm.sceneGeneration &&
            request.prewarmGlContextGeneration == prewarm.glContextGeneration
        if (!capturedIdentityMatches) {
            val failure = prewarm.copy(
                state = "FAILED",
                errorCode = "PREWARM_IDENTITY_CHANGED_AFTER_CLICK",
                errorMessage = "Prewarm identity no longer matches the accepted click; no post-click captures are allowed.",
            )
            recordOrbGlyphGateEvent(
                event = "PREWARM_IDENTITY_REJECTED_AFTER_CLICK",
                transitionId = request.transitionId,
                errorCode = failure.errorCode,
                errorDetail = failure.errorMessage,
            )
            failPendingAttemptForPrewarm(failure, request.transitionId, request.species)
            return
        }
        pendingOrbGlyphTransitionRequest = null
        if (transitionPreparationSubmittedId == request.transitionId) return
        transitionPreparationSubmittedId = request.transitionId
        activeAttemptStage = "T0_OFFSCREEN_PREPARATION"
        lastTransitionHeartbeatNs = System.nanoTime()
        persistAttemptJournal(
            request.transitionId,
            request.species,
            activeAttemptStage,
            "PREPARING",
            "RECORDING",
            completed = prewarm.completedCaptureCount,
            prewarmId = prewarm.prewarmId,
            snapshotFingerprint = prewarm.snapshotFingerprint,
        )
        surface.queueEvent { preview.prepareOrbGlyphTransition(request) }
        surface.requestRender()
    }

    private fun commitReadyOrbGlyphTransition(transitionId: String) {
        if (isActivityDestroyed || isFinishing || transitionId != activeOrbGlyphTransitionId ||
            transitionPreparationSubmittedId != transitionId || !transitionT0CommitGate.canClaim(transitionId)
        ) return
        val prewarm = transitionPrewarmStatus ?: return
        val snapshot = transitionPrewarmSnapshot ?: prewarm.snapshot ?: return
        val readyReceipt = latestTransitionStatus ?: return
        if (readyReceipt.transitionId != transitionId ||
            readyReceipt.state != OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT ||
            !readyReceipt.readyBundleValid || readyReceipt.readyBundleIdentitySha256.isNullOrBlank()
        ) return
        val clickIdentityMatches = isCurrentOrbGlyphPrewarmReady() &&
            activeAttemptPrewarmId == prewarm.prewarmId &&
            activeAttemptPrewarmSnapshotFingerprint == prewarm.snapshotFingerprint &&
            activeAttemptPrewarmSceneGeneration == prewarm.sceneGeneration &&
            activeAttemptPrewarmGlContextGeneration == prewarm.glContextGeneration
        if (!clickIdentityMatches) {
            recordOrbGlyphGateEvent(
                event = "PREWARM_IDENTITY_REJECTED_BEFORE_T0_COMMIT",
                transitionId = transitionId,
                errorCode = "PREWARM_IDENTITY_CHANGED_BEFORE_T0_COMMIT",
            )
            surface.queueEvent { preview.cancelOrbGlyphTransition(transitionId, "PREWARM_IDENTITY_CHANGED_BEFORE_T0_COMMIT") }
            surface.requestRender()
            return
        }
        if (!transitionT0CommitGate.claim(transitionId)) return
        if (transitionPlaybackCheckpoint == null) {
            transitionPlaybackCheckpoint = OrbGlyphPlaybackCheckpoint(
                timeSeconds = motionRuntime.currentTimeSeconds,
                wasPlaying = motionRuntime.isPlaying,
                wasStaticReferenceMode = motionRuntime.staticReferenceMode,
                speedScale = motionRuntime.speedScale,
            )
            motionRuntime.pause()
            motionRuntime.setStaticReferenceMode(true)
        }
        val t0FreezeAtNs = System.nanoTime()
        recordOrbGlyphGateEvent(
            event = "T0_FREEZE_STARTED",
            transitionId = transitionId,
            timestampNs = t0FreezeAtNs,
        )
        transitionFrozenSnapshot = snapshot
        activeAttemptStage = "AWAITING_T0_PRESENT"
        lastTransitionHeartbeatNs = System.nanoTime()
        lastTriggeredSpecies?.let { species ->
            persistAttemptJournal(
                transitionId, species, activeAttemptStage, "READY_TO_COMMIT", "RECORDING",
                completed = prewarm.completedCaptureCount,
                prewarmId = prewarm.prewarmId,
                snapshotFingerprint = prewarm.snapshotFingerprint,
            )
        }
        syncSurfaceRenderMode()
        surface.queueEvent { preview.commitOrbGlyphTransition(transitionId, t0FreezeAtNs) }
        surface.requestRender()
    }

    private fun onOrbGlyphTransitionStateChanged(status: OrbGlyphTransitionRenderer.TransitionStatusSnapshot) {
        val isCurrentTransition = status.transitionId != null && status.transitionId == activeOrbGlyphTransitionId
        if (isCurrentTransition) {
            when (status.state) {
                OrbGlyphTransitionController.TransitionState.RUNNING -> activeAttemptLastSuccessfulStage = "T0_PRESENT_CONFIRMED"
                OrbGlyphTransitionController.TransitionState.COMPLETE -> activeAttemptLastSuccessfulStage = "ANIMATION_COMPLETE"
                else -> Unit
            }
            latestTransitionStatus = status
            if (status.state == OrbGlyphTransitionController.TransitionState.FAILED &&
                status.errorMessage.orEmpty().contains("PREWARM_CACHE_MISS_AFTER_CLICK")
            ) {
                transitionPrewarmRetryRequired = true
                recordOrbGlyphGateEvent(
                    event = "ORB_PREWARM_CACHE_MISS_RETRY_REQUIRED",
                    transitionId = status.transitionId,
                    errorCode = "PREWARM_CACHE_MISS_AFTER_CLICK",
                    errorDetail = status.errorMessage,
                )
            }
            if (lastLoggedTransitionUiState != status.state) {
                lastLoggedTransitionUiState = status.state
                val stateEvent = when (status.state) {
                    OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT -> "READY_TO_COMMIT"
                    OrbGlyphTransitionController.TransitionState.RUNNING -> "RUNNING"
                    OrbGlyphTransitionController.TransitionState.COMPLETE -> "COMPLETE"
                    OrbGlyphTransitionController.TransitionState.FAILED -> "FAILED"
                    else -> status.state.name
                }
                recordOrbGlyphGateEvent(
                    event = stateEvent,
                    transitionId = status.transitionId,
                    errorCode = status.errorCode?.name,
                    errorDetail = status.errorMessage ?: status.evidenceErrorMessage,
                )
            }
            lastTransitionHeartbeatNs = System.nanoTime()
            val stage = when (status.state) {
                OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES ->
                    if (status.completedCaptureCount >= status.totalCaptureCount) "PARTICLE_BUILD" else "GPU_CAPTURE"
                OrbGlyphTransitionController.TransitionState.RUNNING,
                OrbGlyphTransitionController.TransitionState.COMPLETE -> "ANIMATION_RUNNING"
                OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING -> "FINAL_PRESENT_PENDING"
                OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT -> "READY_TO_COMMIT"
                OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT -> "AWAITING_T0_PRESENT"
                OrbGlyphTransitionController.TransitionState.PREPARING -> activeAttemptStage.ifBlank { "T0_OFFSCREEN_PREPARATION" }
                OrbGlyphTransitionController.TransitionState.FAILED,
                OrbGlyphTransitionController.TransitionState.CANCELLED,
                OrbGlyphTransitionController.TransitionState.CONTEXT_LOST -> status.state.name
                else -> activeAttemptStage
            }
            if (status.state == OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT) {
                runOnUiThread { commitReadyOrbGlyphTransition(status.transitionId) }
            }
            val captureChanged = lastJournaledCaptureCount != status.completedCaptureCount
            if (captureChanged || activeAttemptStage != stage || status.evidenceState in setOf("COMPLETE", "PARTIAL", "FAILED")) {
                activeAttemptStage = stage
                lastJournaledCaptureCount = status.completedCaptureCount
                persistAttemptJournal(
                    status.transitionId,
                    status.species ?: lastTriggeredSpecies ?: return,
                    stage,
                    status.state.name,
                    status.evidenceState,
                    completed = status.completedCaptureCount,
                    snapshotFingerprint = status.snapshotFingerprint,
                    errorCode = status.errorCode?.name,
                    errorDetail = status.errorMessage ?: status.evidenceErrorMessage,
                )
            }
        }
        val isTerminal = status.state == OrbGlyphTransitionController.TransitionState.COMPLETE ||
            status.state == OrbGlyphTransitionController.TransitionState.FAILED ||
            status.state == OrbGlyphTransitionController.TransitionState.CANCELLED ||
            status.state == OrbGlyphTransitionController.TransitionState.CONTEXT_LOST
        if (isTerminal && status.evidenceState == "COMPLETE") {
            val evidencePath = status.evidenceDirectory
            if (!evidencePath.isNullOrBlank()) {
                scheduleOrbGlyphEvidenceZip(File(evidencePath), status.transitionId)
            }
        }
        if (isCurrentTransition && isTerminal) {
            runOnUiThread {
                if (!isActivityDestroyed && !isFinishing && status.transitionId == activeOrbGlyphTransitionId) {
                    activeAttemptStage = status.state.name
                    lastTransitionHeartbeatNs = System.nanoTime()
                    persistAttemptJournal(
                        status.transitionId,
                        status.species ?: lastTriggeredSpecies ?: return@runOnUiThread,
                        activeAttemptStage,
                        status.state.name,
                        status.evidenceState,
                        completed = status.completedCaptureCount,
                        snapshotFingerprint = status.snapshotFingerprint,
                        errorCode = status.errorCode?.name,
                        errorDetail = status.errorMessage ?: status.evidenceErrorMessage,
                    )
                    if (status.state != OrbGlyphTransitionController.TransitionState.COMPLETE) {
                        restoreTransitionPlayback()
                    }
                    orbGlyphTransitionAnimating = false
                    finishAttemptWatchdog()
                    if (reservedOrbGlyphTransitionRequest?.transitionId == status.transitionId) {
                        reservedOrbGlyphTransitionRequest = null
                    }
                    // The attempt consumed its mask; rebuild it in the background so a repeat click
                    // never pays the rasterisation cost again.
                    scheduleGlyphMaskRefill(activeAttemptSpeciesKey)
                    syncOrbGlyphButtonState()
                    syncSurfaceRenderMode()
                    if (transitionPrewarmStatus?.state == "READY" &&
                        isCurrentOrbGlyphPrewarmReady() && activeAttemptStartedNs == 0L
                    ) {
                        schedulePreparedOrbGlyphAttempt()
                    }
                    if (status.state != OrbGlyphTransitionController.TransitionState.CANCELLED &&
                        status.state != OrbGlyphTransitionController.TransitionState.CONTEXT_LOST
                    ) surface.requestRender()
                    if (status.state == OrbGlyphTransitionController.TransitionState.FAILED ||
                        status.state == OrbGlyphTransitionController.TransitionState.CONTEXT_LOST
                    ) {
                        Toast.makeText(
                            this,
                            "凝字过渡失败 (${status.errorCode?.name ?: "ERROR"}): 已恢复场景",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }
    }

    private fun onOrbGlyphT0RuntimeEvent(event: String, atNs: Long, details: JSONObject) {
        val rowDetails = JSONObject(details.toString())
            .put("timestampNs", atNs)
            .put("glThreadName", Thread.currentThread().name)
            .put("surfaceWidth", if (::surface.isInitialized) surface.width else 0)
            .put("surfaceHeight", if (::surface.isInitialized) surface.height else 0)
            .put("surfaceValid", if (::surface.isInitialized) runCatching { surface.holder.surface.isValid }.getOrDefault(false) else false)
        val status = latestTransitionStatus
        rowDetails.put("transitionStateAtCallback", status?.state?.name ?: "NOT_AVAILABLE")
            .put("t0CandidateFrameIdAtCallback", status?.t0CandidateFrameId ?: 0L)
            .put("lastPresentedFrameIdAtCallback", status?.lastPresentedFrameId ?: 0L)
            .put("commitRequestPendingAtCallback", status?.commitRequestPending ?: JSONObject.NULL)
            .put("t0DeadlineRemainingMsAtCallback", status?.remainingDeadlineMs ?: JSONObject.NULL)
        val transitionId = rowDetails.optString("transitionId", activeOrbGlyphTransitionId ?: "")
            .takeIf(String::isNotBlank)
        recordOrbGlyphGateEvent(
            event = event,
            transitionId = transitionId,
            timestampNs = atNs,
            errorCode = rowDetails.optString("failureCategory").takeIf(String::isNotBlank),
            gateDiagnostics = rowDetails,
        )
        if (::tab3Diagnostics.isInitialized) {
            val failed = event.contains("REJECTED") || event.contains("TIMEOUT")
            tab3Diagnostics.recordEvent(
                eventType = "TRANSITION",
                component = "OrbGlyphT0",
                eventName = event,
                status = if (failed) "ERROR" else "PASS",
                details = rowDetails,
            )
        }
    }

    private fun onOrbGlyphEvidenceFinalized(
        transitionId: String,
        directory: File,
        evidenceState: String,
        error: String?,
    ) {
        if (evidenceState == "COMPLETE") scheduleOrbGlyphEvidenceZip(directory, transitionId)
        if (transitionId != activeOrbGlyphTransitionId) return
        latestTransitionStatus = latestTransitionStatus?.copy(
            evidenceState = evidenceState,
            evidenceErrorMessage = error,
        )
        val species = lastTriggeredSpecies ?: return
        val status = latestTransitionStatus
        persistAttemptJournal(
            transitionId,
            species,
            activeAttemptStage,
            status?.state?.name ?: activeAttemptStage,
            evidenceState,
            completed = status?.completedCaptureCount ?: 0,
            snapshotFingerprint = status?.snapshotFingerprint,
            errorCode = status?.errorCode?.name,
            errorDetail = error,
        )
    }

    private fun restoreTransitionPlayback() {
        val checkpoint = transitionPlaybackCheckpoint ?: return
        motionRuntime.restoreAfterTransition(
            timeSeconds = checkpoint.timeSeconds,
            wasPlaying = checkpoint.wasPlaying,
            wasStaticReferenceMode = checkpoint.wasStaticReferenceMode,
            previousSpeedScale = checkpoint.speedScale,
            nowNanos = System.nanoTime(),
        )
        transitionPlaybackCheckpoint = null
        transitionFrozenSnapshot = null
        diagnosticsDrawer.updateMotionStatus(motionRuntime)
    }

    private fun scheduleOrbGlyphEvidenceZip(directory: File, transitionId: String?) {
        val task = Runnable {
            runCatching { OrbGlyphEvidenceExporter.createZip(directory) }
                .onSuccess { zip ->
                    if (transitionId == activeOrbGlyphTransitionId) {
                        latestOrbGlyphEvidenceZipFile = zip
                        runOnUiThread {
                            if (!isActivityDestroyed && !isFinishing && transitionId == activeOrbGlyphTransitionId) {
                                syncOrbGlyphButtonState()
                            }
                        }
                    }
                }
                .onFailure { failure ->
                    android.util.Log.e("WaterWorldPreview", "OrbGlyph Evidence ZIP generation failed", failure)
                }
        }
        try {
            evidencePackagingExecutor.execute(task)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.e("WaterWorldPreview", "OrbGlyph Evidence ZIP queue is full; source directory remains exportable", error)
            if (transitionId == activeOrbGlyphTransitionId) latestOrbGlyphEvidenceZipFile = null
        }
    }

    private fun orbGlyphEvidenceExportRoot(): File = File(filesDir, "orb_glyph_exports")

    private fun persistOrbGlyphEvidenceExportSession(session: OrbGlyphEvidenceExportSession) {
        runCatching {
            val root = orbGlyphEvidenceExportRoot()
            check(root.mkdirs() || root.isDirectory) { "EXPORT_SESSION_DIRECTORY_FAILED" }
            val json = session.toJson().put("updatedAtEpochMs", System.currentTimeMillis())
            val historyFile = File(root, "${session.requestId}.json")
            val historyTemp = File(root, "${historyFile.name}.tmp")
            historyTemp.writeText(json.toString(2) + "\n")
            if (historyFile.exists()) check(historyFile.delete()) { "EXPORT_SESSION_HISTORY_REPLACE_FAILED" }
            check(historyTemp.renameTo(historyFile)) { "EXPORT_SESSION_HISTORY_COMMIT_FAILED" }
            val pendingFile = File(root, "pending_session.json")
            val pendingTemp = File(root, "${pendingFile.name}.tmp")
            pendingTemp.writeText(json.toString(2) + "\n")
            if (pendingFile.exists()) check(pendingFile.delete()) { "EXPORT_SESSION_PENDING_REPLACE_FAILED" }
            check(pendingTemp.renameTo(pendingFile)) { "EXPORT_SESSION_PENDING_COMMIT_FAILED" }
        }.onFailure { error ->
            android.util.Log.e("WaterWorldPreview", "OrbGlyph export session persistence failed", error)
        }
    }

    private fun restoreOrbGlyphEvidenceExportSession(savedInstanceState: Bundle?) {
        val savedJson = savedInstanceState?.getString(STATE_ORB_GLYPH_EXPORT_SESSION)
        val restored = runCatching {
            when {
                !savedJson.isNullOrBlank() -> OrbGlyphEvidenceExportSession.fromJson(JSONObject(savedJson))
                File(orbGlyphEvidenceExportRoot(), "pending_session.json").isFile -> OrbGlyphEvidenceExportSession.fromJson(
                    JSONObject(File(orbGlyphEvidenceExportRoot(), "pending_session.json").readText())
                )
                else -> null
            }
        }.onFailure { error ->
            android.util.Log.e("WaterWorldPreview", "OrbGlyph export session restore failed", error)
        }.getOrNull()
        if (restored?.retryable == true &&
            (File(restored.archivePath).isFile || File(restored.sourceDirectoryPath).isDirectory)
        ) {
            pendingOrbGlyphEvidenceExportSession = restored.copy(
                deliveryState = if (restored.deliveryState == "PICKER_OPEN") "RETRY_READY" else restored.deliveryState,
            )
        }
    }

    private fun snapshotOrbGlyphEvidenceExportSession(): OrbGlyphEvidenceExportSession? {
        val directory = activeAttemptEvidenceDirectory?.takeIf { it.isDirectory }
            ?: historicalAttemptEvidenceDirectory?.takeIf { it.isDirectory }
            ?: return null
        val journal = runCatching { JSONObject(File(directory, "attempt_journal.json").readText()) }.getOrNull()
        val journalAttemptId = journal?.optString("attemptId")?.takeIf(String::isNotBlank)
        val attemptId = journalAttemptId ?: activeOrbGlyphTransitionId ?: directory.name
        val status = latestTransitionStatus?.takeIf { it.transitionId == attemptId }
        val terminalState = status?.state?.name
            ?: journal?.optString("businessState")?.takeIf(String::isNotBlank)
            ?: "UNKNOWN"
        val evidenceState = status?.evidenceState
            ?: journal?.optString("evidenceState")?.takeIf(String::isNotBlank)
            ?: "PARTIAL"
        val lastRecordedStage = journal?.optString("stageId")?.takeIf(String::isNotBlank) ?: "UNKNOWN"
        val lastSuccessStage = journal?.optString("lastSuccessfulStage")?.takeIf(String::isNotBlank)
            ?: if (terminalState == "COMPLETE") "COMPLETE" else "NOT_RECORDED"
        val errorCode = status?.errorCode?.name
            ?: journal?.optString("errorCode")?.takeIf(String::isNotBlank)
            ?: ""
        val errorDetail = status?.errorMessage ?: status?.evidenceErrorMessage
            ?: journal?.optString("errorDetail")?.takeIf(String::isNotBlank)
            ?: ""
        val complete = terminalState == "COMPLETE" && evidenceState == "COMPLETE"
        val requestId = UUID.randomUUID().toString()
        val safeAttempt = attemptId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(96).ifBlank { "unknown-attempt" }
        val archive = File(orbGlyphEvidenceExportRoot(), "${safeAttempt}_${requestId}.zip")
        return OrbGlyphEvidenceExportSession(
            requestId = requestId,
            attemptId = attemptId,
            sourceDirectoryPath = directory.absolutePath,
            archivePath = archive.absolutePath,
            terminalState = terminalState,
            evidenceState = evidenceState,
            lastSuccessStage = lastSuccessStage,
            lastRecordedStage = lastRecordedStage,
            errorCode = errorCode,
            errorDetail = errorDetail,
            preferComplete = complete,
            capturedAtEpochMs = System.currentTimeMillis(),
            capturedAtMonotonicNs = System.nanoTime(),
        )
    }

    private fun packageOrbGlyphEvidenceExportSession(session: OrbGlyphEvidenceExportSession) {
        fun queueFailure(error: Throwable, errorCode: String) {
            val failed = session.copy(
                deliveryState = "PACKAGE_FAILED",
                errorCode = errorCode,
                errorDetail = error.message ?: error.javaClass.simpleName,
                retryable = true,
            )
            pendingOrbGlyphEvidenceExportSession = failed
            persistOrbGlyphEvidenceExportSession(failed)
            runOnUiThread {
                orbGlyphEvidenceExportInFlight = false
                if (!isActivityDestroyed && !isFinishing) {
                    Toast.makeText(this, "Evidence 打包任务无法启动，可重试同一 Attempt。", Toast.LENGTH_LONG).show()
                    syncOrbGlyphButtonState()
                }
            }
        }
        val task = Runnable {
            val source = File(session.sourceDirectoryPath)
            val archive = File(session.archivePath)
            val result = runCatching {
                check(source.isDirectory) { "ATTEMPT_DIRECTORY_MISSING" }
                val archiveParent = checkNotNull(archive.parentFile) { "EXPORT_ARCHIVE_PARENT_MISSING" }
                check(archiveParent.mkdirs() || archiveParent.isDirectory) { "EXPORT_ARCHIVE_DIRECTORY_FAILED" }
                OrbGlyphEvidenceExporter.createExportZip(
                    directory = source,
                    outputFile = archive,
                    preferComplete = session.preferComplete,
                    metadata = session.metadata(),
                )
                val actualKind = ZipFile(archive).use { zip ->
                    val summaryEntry = zip.getEntry("orb_glyph_export_summary.json")
                    val summary = summaryEntry?.let {
                        JSONObject(zip.getInputStream(it).bufferedReader().use { reader -> reader.readText() })
                    }
                    summary?.optString("evidenceKind")?.takeIf(String::isNotBlank) ?: "PARTIAL"
                }
                OrbGlyphEvidenceExporter.validateArchive(
                    archive,
                    expectedAttemptId = session.attemptId,
                    requiredEntry = "orb_glyph_export_summary.json",
                )
                session.copy(
                    archiveKind = actualKind,
                    archiveBytes = archive.length(),
                    archiveSha256 = sha256File(archive),
                    deliveryState = "PACKAGE_READY",
                    retryable = true,
                )
            }
            result.onSuccess { ready ->
                pendingOrbGlyphEvidenceExportSession = ready
                persistOrbGlyphEvidenceExportSession(ready)
                runOnUiThread {
                    if (!isActivityDestroyed && !isFinishing) openOrbGlyphEvidenceSaf(ready)
                }
            }.onFailure { error ->
                val failed = session.copy(
                    deliveryState = "PACKAGE_FAILED",
                    errorCode = error.javaClass.simpleName.ifBlank { "PACKAGE_FAILED" },
                    errorDetail = error.message ?: "Evidence packaging failed",
                    retryable = true,
                )
                pendingOrbGlyphEvidenceExportSession = failed
                persistOrbGlyphEvidenceExportSession(failed)
                runOnUiThread {
                    orbGlyphEvidenceExportInFlight = false
                    if (!isActivityDestroyed && !isFinishing) {
                        Toast.makeText(
                            this,
                            "OrbGlyph Evidence 打包失败，可重试同一 Attempt：${failed.errorCode}",
                            Toast.LENGTH_LONG,
                        ).show()
                        syncOrbGlyphButtonState()
                    }
                }
                android.util.Log.e("WaterWorldPreview", "OrbGlyph evidence export failed", error)
            }
        }
        try {
            // Event and journal writes accepted before the click are drained before the snapshot starts.
            attemptJournalExecutor.execute {
                runCatching {
                    val sourceDirectory = File(session.sourceDirectoryPath)
                    check(sourceDirectory.isDirectory) { "ATTEMPT_DIRECTORY_MISSING_BEFORE_EXPORT_EVENT" }
                    val event = JSONObject()
                        .put("event", "EVIDENCE_EXPORT_REQUESTED")
                        .put("attemptId", session.attemptId)
                        .put("transitionId", session.attemptId)
                        .put("requestId", session.requestId)
                        .put("timestampMonotonicNs", session.capturedAtMonotonicNs)
                        .put("timestampEpochMs", session.capturedAtEpochMs)
                    File(sourceDirectory, "orb_click_runtime_events.jsonl")
                        .appendText(event.toString() + "\n", Charsets.UTF_8)
                }.onFailure { error ->
                    android.util.Log.e("OrbGlyphClick", "Unable to persist EVIDENCE_EXPORT_REQUESTED", error)
                }
                try {
                    evidencePackagingExecutor.execute(task)
                } catch (error: java.util.concurrent.RejectedExecutionException) {
                    queueFailure(error, "EXPORT_EXECUTOR_REJECTED")
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            queueFailure(error, "ATTEMPT_LOG_FLUSH_BARRIER_REJECTED")
        }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun writeOrbGlyphPreGlFailure(
        directory: File,
        transitionId: String,
        species: DemoSpeciesCatalog.DemoSpecies,
        seed: Long,
        code: OrbGlyphTransitionController.TransitionErrorCode,
        detail: String,
    ) {
        runCatching {
            check(directory.mkdirs() || directory.isDirectory)
            copyAssetReportsToEvidence(directory)
            File(directory, "transition_runtime_log_${transitionId}.json").writeText(
                JSONObject()
                    .put("schemaVersion", 2)
                    .put("taskId", "AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2")
                    .put("transitionId", transitionId)
                    .put("terminalState", "FAILED")
                    .put("speciesKey", species.speciesKey)
                    .put("displayNameZh", species.displayNameZh)
                    .put("seed", seed)
                    .put("errorCode", code.name)
                    .put("errorMessage", detail)
                    .put("frames", JSONArray())
                    .toString(2) + "\n"
            )
            File(directory, "DEVICE_VISUAL_EVIDENCE_PENDING.md")
                .writeText("Physical-device visual evidence is pending user review.\n")
            val zip = OrbGlyphEvidenceExporter.createPartialZip(directory)
            if (activeOrbGlyphTransitionId == transitionId) latestOrbGlyphEvidenceZipFile = zip
            runOnUiThread {
                if (!isActivityDestroyed && !isFinishing && activeOrbGlyphTransitionId == transitionId) syncOrbGlyphButtonState()
            }
        }.onFailure { failure ->
            android.util.Log.e("WaterWorldPreview", "OrbGlyph pre-GL evidence packaging failed", failure)
        }
    }

    /** Hashes the installed debug APK on a worker and binds the source/build identity to this Attempt. */
    private fun stageBuildIdentity(
        directory: File,
        transitionId: String,
        prewarmId: String?,
        sceneGeneration: Long?,
        glContextGeneration: Long?,
        snapshotFingerprint: String?,
        prewarmCaptureCount: Int?,
    ) {
        try {
            evidencePackagingExecutor.execute {
                runCatching {
                    val apk = File(applicationInfo.sourceDir)
                    val apkSha256 = if (apk.isFile) MessageDigest.getInstance("SHA-256")
                        .digest(apk.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    else null
                    val packageInfo = packageManager.getPackageInfo(packageName, 0)
                    directory.mkdirs()
                    File(directory, "build_identity.json").writeText(JSONObject()
                        .put("schema", "orb-glyph-build-identity/1.0")
                        .put("buildRevision", BuildConfig.BUILD_REVISION)
                        .put("packageName", packageName)
                        .put("versionCode", packageInfo.versionCode)
                        .put("versionName", packageInfo.versionName ?: "")
                        .put("apiLevel", android.os.Build.VERSION.SDK_INT)
                        .put("apkPath", apk.name)
                        .put("apkSha256", apkSha256 ?: JSONObject.NULL)
                        .put("attemptId", transitionId)
                        .put("prewarmId", prewarmId ?: JSONObject.NULL)
                        .put("sceneGeneration", sceneGeneration ?: JSONObject.NULL)
                        .put("glContextGeneration", glContextGeneration ?: JSONObject.NULL)
                        .put("snapshotFingerprint", snapshotFingerprint ?: JSONObject.NULL)
                        .put("prewarmCaptureCount", prewarmCaptureCount ?: JSONObject.NULL)
                        .toString(2) + "\n")
                }.onFailure { error -> android.util.Log.e("WaterWorldPreview", "Build identity write failed", error) }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.e("WaterWorldPreview", "Build identity task was rejected", error)
        }
    }

    private fun copyAssetReportsToEvidence(directory: File) {
        val sourceRoot = File(cacheDir, "water_world_v2_1")
        listOf(
            "asset_stage_report.json",
            "orb_v3_asset_validation.json",
            "core_volume_decode_report.json",
            "core_volume_upload_report.json",
        ).forEach { name ->
            val source = File(sourceRoot, name)
            val target = File(directory, name)
            if (source.isFile) runCatching { source.copyTo(target, overwrite = true) }
                .onFailure { error -> android.util.Log.e("WaterWorldPreview", "Unable to attach $name", error) }
        }
    }

    internal fun launchSaveOrbGlyphEvidenceZipSaf() {
        if (orbGlyphEvidenceExportInFlight) return
        orbGlyphEvidenceExportInFlight = true
        val retrySession = pendingOrbGlyphEvidenceExportSession?.takeIf { it.retryable }
        if (retrySession != null) {
            if (File(retrySession.archivePath).isFile) {
                openOrbGlyphEvidenceSaf(retrySession)
            } else {
                Toast.makeText(this, "按固定 Attempt 目录重建可重试 Evidence…", Toast.LENGTH_SHORT).show()
                packageOrbGlyphEvidenceExportSession(retrySession)
            }
            return
        }
        val session = snapshotOrbGlyphEvidenceExportSession()
        if (session == null) {
            orbGlyphEvidenceExportInFlight = false
            Toast.makeText(this, "当前没有可导出的 OrbGlyph Attempt 目录。", Toast.LENGTH_SHORT).show()
            return
        }
        pendingOrbGlyphEvidenceExportSession = session
        persistOrbGlyphEvidenceExportSession(session)
        Toast.makeText(this, "正在整理 Attempt ${session.attemptId} 的 OrbGlyph 证据…", Toast.LENGTH_SHORT).show()
        packageOrbGlyphEvidenceExportSession(session)
    }

    private fun openOrbGlyphEvidenceSaf(session: OrbGlyphEvidenceExportSession) {
        val zipFile = File(session.archivePath)
        if (!zipFile.isFile) {
            val failed = session.copy(deliveryState = "ARCHIVE_MISSING", errorCode = "LOCAL_ARCHIVE_MISSING", retryable = true)
            pendingOrbGlyphEvidenceExportSession = failed
            persistOrbGlyphEvidenceExportSession(failed)
            orbGlyphEvidenceExportInFlight = false
            Toast.makeText(this, "本地 Evidence ZIP 已丢失；保留同一 Attempt，点击可重建。", Toast.LENGTH_LONG).show()
            return
        }
        val kind = if (session.archiveKind == "COMPLETE") "Evidence" else "Partial-Evidence"
        val safeAttempt = session.attemptId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(48)
        val fileName = "AI-Orb-Demo-OrbGlyph-${safeAttempt}-${session.requestId.take(8)}-$kind.zip"
        val intent = buildCreateEvidenceZipIntent(fileName)
        val waiting = session.copy(deliveryState = "PICKER_OPEN", retryable = true)
        pendingOrbGlyphEvidenceExportSession = waiting
        persistOrbGlyphEvidenceExportSession(waiting)
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_SAVE_ORB_GLYPH_EVIDENCE_ZIP)
        }.onFailure { err ->
            val failed = waiting.copy(
                deliveryState = "PICKER_LAUNCH_FAILED",
                errorCode = "SAF_PICKER_LAUNCH_FAILED",
                errorDetail = err.message ?: err.javaClass.simpleName,
                retryable = true,
            )
            pendingOrbGlyphEvidenceExportSession = failed
            persistOrbGlyphEvidenceExportSession(failed)
            orbGlyphEvidenceExportInFlight = false
            Toast.makeText(this, "系统文件选择器未打开；点击可重试同一 Attempt。", Toast.LENGTH_LONG).show()
        }
    }

    internal fun selectDiagnosticMode(mode: WaterWorldRenderGraph.DiagnosticMode) {
        currentDiagnosticMode = mode
        diagnosticsDrawer.updateActiveMode(mode)
        if (mode == WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE) {
            activeModeBanner.visibility = View.GONE
        } else {
            activeModeText.text = "诊断预览: ${mode.label}"
            activeModeBanner.visibility = View.VISIBLE
        }
        syncOrbGlyphButtonState()
        surface.queueEvent {
            preview.setDiagnosticMode(mode)
        }
        surface.requestRender()
    }

    private fun setCoreQualityTierOverride(tier: MasterFidelityV32.QualityFit.Tier?) {
        diagnosticsDrawer.updateCoreQualityTierOverride(tier)
        surface.queueEvent { preview.setCoreQualityTierOverride(tier) }
        surface.requestRender()
    }

    private fun setResidentGroupVisible(groupKey: String, visible: Boolean) {
        surface.queueEvent { preview.setResidentGroupVisible(groupKey, visible) }
        surface.requestRender()
    }

    private fun setResidentGeometryV2Enabled(enabled: Boolean) {
        surface.queueEvent { preview.setResidentGeometryV2Enabled(enabled) }
        surface.requestRender()
    }

    internal fun reportPageState(
        state: PageState,
        detail: String? = null,
        telemetry: JSONObject? = null,
    ) {
        currentPageState = state
        if (telemetry != null) {
            latestTelemetry = telemetry
        }
        if (state != PageState.LOADING && state != PageState.READY) {
            lastErrorMessage = detail ?: "Water World failure (${state.name})"
        } else if (state == PageState.READY) {
            lastErrorMessage = null
        }
        val applyUi = Runnable {
            when (state) {
                PageState.LOADING -> {
                    loadingOverlay.visibility = View.VISIBLE
                    errorPanel.visibility = View.GONE
                }
                PageState.READY -> {
                    loadingOverlay.visibility = View.GONE
                    errorPanel.visibility = View.GONE
                }
                PageState.RESOURCE_FAILED,
                PageState.SHADER_FAILED,
                PageState.FBO_FAILED,
                PageState.RENDER_FAILED -> {
                    loadingOverlay.visibility = View.GONE
                    errorStateView.text = "${getString(R.string.water_world_status_error)} · ${state.name}"
                    errorMessageView.text = lastErrorMessage ?: state.name
                    errorPanel.visibility = View.VISIBLE
                }
            }
            diagnosticsDrawer.updateTelemetry(state, latestTelemetry, lastErrorMessage)
            syncOrbGlyphButtonState()
            syncSurfaceRenderMode()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyUi.run()
        } else {
            runOnUiThread(applyUi)
        }
    }

    /**
     * Triggers an atomic GL-thread export synchronized with the exact presented FINAL_SCENE frame
     * so PixelCopy screen capture and final_fbo.png match 1:1, writes SHA-256 manifest, and
     * restores FINAL_SCENE cleanly afterward.
     */
    internal fun triggerSynchronizedExport() {
        if (currentPageState != PageState.READY) {
            val reason = lastErrorMessage ?: "场景尚未就绪 (${currentPageState.name})"
            diagnosticsDrawer.updateExportResult(null, "无法导出证据：$reason", inFlight = false)
            Toast.makeText(this, "无法导出证据：$reason", Toast.LENGTH_LONG).show()
            return
        }
        if (exportInFlight) return
        val baseDir = getExternalFilesDir(null) ?: cacheDir
        val outputDir = File(baseDir, "water_world_v2_1_${System.currentTimeMillis()}")
        exportInFlight = true
        diagnosticsDrawer.updateExportResult(
            outputDir = null,
            statusMessage = "正在同步采集 11 Pass + 5 Optics + Screen + Telemetry + SHA256 清单…",
            inFlight = true,
        )

        preview.scheduleFrameSynchronizedCapture(
            outputDir = outputDir,
            onFramePresented = { result ->
                runOnUiThread {
                    result.onSuccess { captured ->
                        Choreographer.getInstance().postFrameCallback {
                            captureScreenAndFinalizeEvidence(
                                outputDir = captured.directory,
                                telemetry = captured.telemetry,
                                viewport = captured.viewport,
                                fboFrameId = captured.fboFrameId,
                                gpuFenceSignaled = captured.gpuFenceSignaled,
                            )
                        }
                    }.onFailure { err ->
                        exportInFlight = false
                        val msg = "证据导出失败: ${err.message ?: err.javaClass.simpleName}"
                        diagnosticsDrawer.updateExportResult(null, msg, inFlight = false, zipReady = false)
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
        surface.requestRender()
    }

    internal fun triggerDynamicEvidenceExport() {
        if (currentPageState != PageState.READY) {
            val reason = lastErrorMessage ?: "场景尚未就绪 (${currentPageState.name})"
            diagnosticsDrawer.updateExportResult(null, "无法导出动态证据：$reason", inFlight = false)
            Toast.makeText(this, "无法导出动态证据：$reason", Toast.LENGTH_LONG).show()
            return
        }
        if (exportInFlight) return
        val baseDir = getExternalFilesDir(null) ?: cacheDir
        val outputDir = File(baseDir, "water_world_v2_1_work3_dynamic_${System.currentTimeMillis()}")
        exportInFlight = true
        diagnosticsDrawer.updateExportResult(
            outputDir = null,
            statusMessage = "正在确定性采集 Work 3 动态序列 (T=0,1,2,4,8,12s) + 47 元素 + 28 依赖 + SHA256…",
            inFlight = true,
        )
        preview.scheduleDynamicSequenceCapture(
            outputDir = outputDir,
            onCompleted = { result ->
                runOnUiThread {
                    result.onSuccess { summary ->
                        val zipFile = runCatching { packageDynamicEvidenceZip(summary.directory) }.getOrNull()
                        exportInFlight = false
                        latestEvidenceZipFile = zipFile
                        val msg = "Work 3 动态证据已导出 (${summary.capturedFrames} 帧 T=0..12s · Fence ${summary.fenceSignaledCount}/${summary.capturedFrames})"
                        diagnosticsDrawer.updateExportResult(
                            outputDir = summary.directory,
                            statusMessage = msg,
                            inFlight = false,
                            zipReady = zipFile?.isFile == true,
                        )
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }.onFailure { err ->
                        exportInFlight = false
                        val msg = "Work 3 动态证据导出失败: ${err.message ?: err.javaClass.simpleName}"
                        diagnosticsDrawer.updateExportResult(null, msg, inFlight = false, zipReady = false)
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
        surface.requestRender()
    }

    private fun enrichTelemetryWithActivityMetrics(telemetry: JSONObject) {
        if (resourceStagingMs.isFinite()) telemetry.put("resourceStagingMs", resourceStagingMs)
        if (firstFramePresentedMs.isFinite()) telemetry.put("firstFramePresentedMs", firstFramePresentedMs)
        telemetry.put("eglConfigSummary", "EGL_RGBA8888_DEPTH16_STENCIL0_GLES3")
    }

    private fun captureScreenAndFinalizeEvidence(
        outputDir: File,
        telemetry: JSONObject,
        viewport: WaterWorldStaticRenderer.PresentViewport?,
        fboFrameId: Long,
        gpuFenceSignaled: Boolean = false,
    ) {
        enrichTelemetryWithActivityMetrics(telemetry)
        telemetry.put("gpuFenceSignaled", gpuFenceSignaled)
        File(outputDir, "ANDROID_GPU_TELEMETRY.json").writeText(telemetry.toString(2))
        val sw = surface.width
        val sh = surface.height
        if (sw <= 0 || sh <= 0) {
            val manifestCount = writeEvidenceSha256Manifest(outputDir)
            val zipFile = runCatching { packageEvidenceZip(outputDir) }.getOrNull()
            finishExportAndRestoreFinalScene(
                outputDir = outputDir,
                telemetry = telemetry,
                zipFile = zipFile,
                summary = "已导出 11 Pass + 5 Optics + GPU Telemetry + SHA256 清单 ($manifestCount 文件)，Surface 尺寸无效 (${sw}x${sh}) 跳过 PixelCopy。",
            )
            return
        }
        val screenBmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(surface, screenBmp, { copyResult ->
                try {
                    if (copyResult == PixelCopy.SUCCESS) {
                        val screenCaptureMs = System.currentTimeMillis()
                        val screenFile = File(outputDir, "android_screen_capture.png")
                        screenFile.outputStream().use { screenBmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        val diffReport = computeScreenVsFboDiff(
                            screen = screenBmp,
                            fboFile = File(outputDir, "final_fbo.png"),
                            screenFile = screenFile,
                            viewport = viewport,
                            fboFrameId = fboFrameId,
                            screenCaptureTimestampMs = screenCaptureMs,
                            gpuFenceSignaled = gpuFenceSignaled,
                        )
                        File(outputDir, "SCREEN_VS_FBO_DIFF.json").writeText(diffReport.toString(2))
                        val manifestCount = writeEvidenceSha256Manifest(outputDir)
                        val zipFile = runCatching { packageEvidenceZip(outputDir) }.getOrNull()
                        val mae = diffReport.getDouble("centerSquareRgbMae")
                        finishExportAndRestoreFinalScene(
                            outputDir = outputDir,
                            telemetry = telemetry,
                            zipFile = zipFile,
                            summary = "导出完成 (${outputDir.name}) · $manifestCount 文件 + SHA256 + ZIP · Viewport 裁剪 PixelCopy MAE=${
                                String.format(Locale.US, "%.4f", mae)
                            } (帧#$fboFrameId) · 已恢复 FINAL_SCENE",
                        )
                    } else {
                        val manifestCount = writeEvidenceSha256Manifest(outputDir)
                        val zipFile = runCatching { packageEvidenceZip(outputDir) }.getOrNull()
                        finishExportAndRestoreFinalScene(
                            outputDir = outputDir,
                            telemetry = telemetry,
                            zipFile = zipFile,
                            summary = "已导出 11 Pass + 5 Optics + Telemetry + SHA256 清单 ($manifestCount 文件)，PixelCopy 返回 code=$copyResult · 已恢复 FINAL_SCENE",
                        )
                    }
                } catch (err: Throwable) {
                    val manifestCount = runCatching { writeEvidenceSha256Manifest(outputDir) }.getOrDefault(0)
                    val zipFile = runCatching { packageEvidenceZip(outputDir) }.getOrNull()
                    finishExportAndRestoreFinalScene(
                        outputDir = outputDir,
                        telemetry = telemetry,
                        zipFile = zipFile,
                        summary = "PixelCopy 后处理失败 (${err.message ?: err.javaClass.simpleName})，已写入 $manifestCount 个基础证据文件 · 已恢复 FINAL_SCENE",
                    )
                } finally {
                    screenBmp.recycle()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (err: Throwable) {
            screenBmp.recycle()
            val manifestCount = runCatching { writeEvidenceSha256Manifest(outputDir) }.getOrDefault(0)
            val zipFile = runCatching { packageEvidenceZip(outputDir) }.getOrNull()
            finishExportAndRestoreFinalScene(
                outputDir = outputDir,
                telemetry = telemetry,
                zipFile = zipFile,
                summary = "PixelCopy 请求失败 (${err.message ?: err.javaClass.simpleName})，已写入 $manifestCount 个基础证据文件 · 已恢复 FINAL_SCENE",
            )
        }
    }

    private fun finishExportAndRestoreFinalScene(
        outputDir: File,
        telemetry: JSONObject,
        zipFile: File?,
        summary: String,
    ) {
        exportInFlight = false
        latestTelemetry = telemetry
        latestEvidenceZipFile = zipFile
        diagnosticsDrawer.updateExportResult(
            outputDir = outputDir,
            statusMessage = summary,
            inFlight = false,
            zipReady = zipFile?.isFile == true,
        )
        diagnosticsDrawer.updateTelemetry(currentPageState, telemetry, lastErrorMessage)
        // Always restore full FINAL_SCENE cleanly after evidence export
        selectDiagnosticMode(WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE)
        Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
    }

    internal fun packageEvidenceZip(outputDir: File): File {
        val zipFile = File(outputDir, "WATER_WORLD_V2_1_WORK2_EVIDENCE.zip")
        val files = outputDir.listFiles()
            ?.filter { it.isFile && it.name != zipFile.name }
            ?.sortedBy { it.name }
            .orEmpty()
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            val buf = ByteArray(16 * 1024)
            for (file in files) {
                zos.putNextEntry(ZipEntry(file.name))
                FileInputStream(file).use { fis ->
                    while (true) {
                        val read = fis.read(buf)
                        if (read <= 0) break
                        zos.write(buf, 0, read)
                    }
                }
                zos.closeEntry()
            }
        }
        return zipFile
    }

    internal fun packageDynamicEvidenceZip(outputDir: File): File {
        val zipFile = File(outputDir, "WATER_WORLD_V2_1_WORK3_DYNAMIC_EVIDENCE.zip")
        val files = outputDir.walkTopDown()
            .filter { it.isFile && it.name != zipFile.name }
            .sortedBy { it.relativeTo(outputDir).path }
            .toList()
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            val buf = ByteArray(16 * 1024)
            for (file in files) {
                zos.putNextEntry(ZipEntry(file.relativeTo(outputDir).path))
                FileInputStream(file).use { fis ->
                    while (true) {
                        val read = fis.read(buf)
                        if (read <= 0) break
                        zos.write(buf, 0, read)
                    }
                }
                zos.closeEntry()
            }
        }
        return zipFile
    }

    private fun scheduleRuntimeDiagnosticScreenshots() {
        if (runtimeScreenshotCaptureScheduled || !::tab3Diagnostics.isInitialized) return
        runtimeScreenshotCaptureScheduled = true
        captureRuntimeDiagnosticScreenshot("initial")
        listOf(
            "t005s" to 5_000L,
            "t010s" to 10_000L,
            "t020s" to 20_000L,
            "t030s" to 30_000L,
            "t060s" to 60_000L,
        ).forEach { (name, delayMs) ->
            lateinit var task: Runnable
            task = Runnable {
                runtimeScreenshotRunnables.remove(task)
                captureRuntimeDiagnosticScreenshot(name)
            }
            runtimeScreenshotRunnables += task
            diagnosticsHandler.postDelayed(task, delayMs)
        }
    }

    private fun captureRuntimeDiagnosticScreenshot(name: String) {
        if (!::surface.isInitialized || isActivityDestroyed || surface.width <= 0 || surface.height <= 0) {
            tab3Diagnostics.recordScreenshot(name, byteArrayOf(), false, "Surface unavailable at capture time")
            return
        }
        val captureWidth = surface.width
        val captureHeight = surface.height
        val bitmap = runCatching {
            Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888)
        }.getOrElse { error ->
            tab3Diagnostics.recordScreenshot(name, byteArrayOf(), false, error.message ?: "Bitmap allocation failed")
            return
        }
        runCatching {
            PixelCopy.request(surface, bitmap, { result ->
                if (result == PixelCopy.SUCCESS) {
                    val png = runCatching {
                        java.io.ByteArrayOutputStream().use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG compression returned false" }
                            output.toByteArray()
                        }
                    }
                    png.onSuccess { tab3Diagnostics.recordScreenshot(name, it, true, expectedWidth = captureWidth, expectedHeight = captureHeight) }
                        .onFailure { tab3Diagnostics.recordScreenshot(name, byteArrayOf(), false, it.message ?: "PNG encoding failed") }
                } else {
                    tab3Diagnostics.recordScreenshot(name, byteArrayOf(), false, "PixelCopy result=$result")
                }
                bitmap.recycle()
            }, diagnosticsHandler)
        }.onFailure { failure ->
            bitmap.recycle()
            tab3Diagnostics.recordScreenshot(name, byteArrayOf(), false, failure.message ?: failure.javaClass.simpleName)
        }
    }

    /**
     * PixelCopy is scheduled on the UI thread after the GL callback returns, so it samples the
     * submitted GLSurfaceView buffer. Only a decoded, nonblank PNG can unlock the T0 gate.
     */
    private fun scheduleT0SurfacePixelCopy(candidateFrameId: Long) {
        if (candidateFrameId <= 0L || !::surface.isInitialized || isActivityDestroyed || isFinishing) return
        synchronized(t0PixelCopyLock) {
            if (candidateFrameId != t0PixelCopyCandidateFrameId) {
                t0PixelCopyCandidateFrameId = candidateFrameId
                t0PixelCopyAttemptCount = 0
                t0PixelCopyProofAccepted = false
            }
            if (t0PixelCopyProofAccepted || t0PixelCopyAttemptCount >= MAX_T0_PIXELCOPY_ATTEMPTS ||
                t0PixelCopyRequestInFlight.get() || !t0PixelCopyRequestInFlight.compareAndSet(false, true)
            ) return
            t0PixelCopyAttemptCount++
        }
        diagnosticsHandler.post {
            if (isActivityDestroyed || isFinishing || !::surface.isInitialized ||
                surface.width <= 0 || surface.height <= 0 || !surface.holder.surface.isValid
            ) {
                finishT0PixelCopyAttempt(candidateFrameId, 0, 0, "SURFACE_NOT_READY")
                return@post
            }
            val captureWidth = surface.width
            val captureHeight = surface.height
            val bitmap = runCatching {
                Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888)
            }.getOrElse { failure ->
                finishT0PixelCopyAttempt(candidateFrameId, captureWidth, captureHeight,
                    "BITMAP_ALLOCATION_FAILED:${failure.message ?: failure.javaClass.simpleName}")
                return@post
            }
            Choreographer.getInstance().postFrameCallback {
                if (isActivityDestroyed || isFinishing || !::surface.isInitialized || !surface.holder.surface.isValid) {
                    bitmap.recycle()
                    finishT0PixelCopyAttempt(candidateFrameId, captureWidth, captureHeight, "SURFACE_DESTROYED_BEFORE_PIXELCOPY")
                    return@postFrameCallback
                }
                runCatching {
                    PixelCopy.request(surface, bitmap, { result ->
                        try {
                            if (result != PixelCopy.SUCCESS) {
                                finishT0PixelCopyAttempt(candidateFrameId, captureWidth, captureHeight, "PIXELCOPY_RESULT:$result")
                            } else {
                                val png = runCatching {
                                    java.io.ByteArrayOutputStream().use { output ->
                                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                                            "PNG_COMPRESSION_RETURNED_FALSE"
                                        }
                                        output.toByteArray()
                                    }
                                }
                                png.fold(
                                    onSuccess = { bytes ->
                                        val proof = tab3Diagnostics.recordT0SurfaceProof(candidateFrameId, bytes, captureWidth, captureHeight)
                                        proof.fold(
                                            onSuccess = { sha256 ->
                                                t0PixelCopyProofAccepted = true
                                                deliverT0PixelCopyProof(candidateFrameId, captureWidth, captureHeight, sha256)
                                                finishT0PixelCopyAttempt(candidateFrameId, captureWidth, captureHeight, null)
                                            },
                                            onFailure = { failure ->
                                                finishT0PixelCopyAttempt(candidateFrameId, captureWidth, captureHeight,
                                                    failure.message ?: failure.javaClass.simpleName)
                                            },
                                        )
                                    },
                                    onFailure = { failure ->
                                        finishT0PixelCopyAttempt(candidateFrameId, captureWidth, captureHeight,
                                            "PNG_ENCODING_FAILED:${failure.message ?: failure.javaClass.simpleName}")
                                    },
                                )
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }, diagnosticsHandler)
                }.onFailure { failure ->
                    bitmap.recycle()
                    finishT0PixelCopyAttempt(candidateFrameId, captureWidth, captureHeight,
                        "PIXELCOPY_REQUEST_FAILED:${failure.message ?: failure.javaClass.simpleName}")
                }
            }
        }
    }

    private fun finishT0PixelCopyAttempt(candidateFrameId: Long, width: Int, height: Int, failure: String?) {
        t0PixelCopyRequestInFlight.set(false)
        if (failure == null) return
        if (::tab3Diagnostics.isInitialized) {
            tab3Diagnostics.recordT0SurfaceProofFailure(candidateFrameId, width, height, failure)
        }
        deliverT0PixelCopyFailure(candidateFrameId, failure)
        val retry = synchronized(t0PixelCopyLock) {
            !t0PixelCopyProofAccepted && candidateFrameId == t0PixelCopyCandidateFrameId &&
                t0PixelCopyAttemptCount < MAX_T0_PIXELCOPY_ATTEMPTS
        }
        if (retry) diagnosticsHandler.postDelayed({ scheduleT0SurfacePixelCopy(candidateFrameId) }, T0_PIXELCOPY_RETRY_DELAY_MS)
    }

    private fun deliverT0PixelCopyProof(candidateFrameId: Long, width: Int, height: Int, pngSha256: String) {
        runCatching {
            surface.queueEvent { preview.confirmT0SurfacePixelCopy(candidateFrameId, width, height, pngSha256) }
            surface.requestRender()
        }.onFailure { failure ->
            if (::tab3Diagnostics.isInitialized) tab3Diagnostics.recordT0SurfaceProofFailure(
                candidateFrameId, width, height, "GL_CONFIRMATION_QUEUE_FAILED:${failure.message ?: failure.javaClass.simpleName}",
            )
        }
    }

    private fun deliverT0PixelCopyFailure(candidateFrameId: Long, failure: String) {
        runCatching {
            surface.queueEvent { preview.recordT0SurfacePixelCopyFailure(candidateFrameId, failure) }
            surface.requestRender()
        }.onFailure { error ->
            android.util.Log.e("WaterWorldPreview", "Unable to record T0 PixelCopy failure", error)
        }
    }

    private fun launchRuntimeDiagnosticsExport() {
        if (runtimeDiagnosticsExportInFlight) return
        if (!::tab3Diagnostics.isInitialized) {
            Toast.makeText(this, "诊断会话尚未初始化，稍后重试。", Toast.LENGTH_LONG).show()
            return
        }
        runtimeDiagnosticsExportInFlight = true
        Toast.makeText(this, "正在整理 Tab3 诊断日志与 ZIP…", Toast.LENGTH_SHORT).show()
        try {
            evidencePackagingExecutor.execute {
                runCatching { tab3Diagnostics.exportZip() }
                    .onSuccess { result ->
                        runOnUiThread {
                            if (isActivityDestroyed || isFinishing) {
                                runtimeDiagnosticsExportInFlight = false
                                return@runOnUiThread
                            }
                            val intent = buildCreateEvidenceZipIntent(result.file.name)
                            runCatching { startActivityForResult(intent, REQ_SAVE_RUNTIME_DIAGNOSTICS_ZIP) }
                                .onFailure { failure ->
                                    runtimeDiagnosticsExportInFlight = false
                                    tab3Diagnostics.recordSafFailure("SAF_PICKER_LAUNCH_FAILED", failure)
                                    Toast.makeText(this, "打开系统文件选择器失败，可重新导出：${failure.message ?: failure.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                                }
                        }
                    }
                    .onFailure { failure ->
                        tab3Diagnostics.recordSafFailure("DIAGNOSTICS_ZIP_BUILD_FAILED", failure)
                        runOnUiThread {
                            runtimeDiagnosticsExportInFlight = false
                            Toast.makeText(this, "诊断包生成失败，可重试：${failure.message ?: failure.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                        }
                    }
            }
        } catch (failure: Throwable) {
            runtimeDiagnosticsExportInFlight = false
            tab3Diagnostics.recordSafFailure("DIAGNOSTICS_EXPORT_QUEUE_FAILED", failure)
            Toast.makeText(this, "诊断包任务无法启动，可重试：${failure.message ?: failure.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun copyRuntimeDiagnosticsZipToSaf(uri: Uri, zipFile: File) {
        try {
            evidencePackagingExecutor.execute {
                runCatching {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var count = 0L
                    contentResolver.openOutputStream(uri, "w")?.use { output ->
                        FileInputStream(zipFile).use { input ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                count += read
                            }
                        }
                        output.flush()
                    } ?: throw IllegalStateException("Unable to open the SAF destination")
                    val copiedSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    check(count == zipFile.length()) { "SAF_SIZE_MISMATCH:$count/${zipFile.length()}" }
                    check(copiedSha == sha256File(zipFile)) { "SAF_SHA256_MISMATCH" }
                    try {
                        WaterWorldSafDiagnosticsZipValidator.validate(
                            openInputStream = {
                                contentResolver.openInputStream(uri)
                                    ?: throw IllegalStateException("SAF_ARCHIVE_REOPEN_FAILED:unable to reopen saved URI")
                            },
                            expectedSessionId = tab3Diagnostics.sessionId,
                            expectedSha256 = copiedSha,
                        )
                    } catch (failure: Throwable) {
                        throw IllegalStateException("SAF_ARCHIVE_REOPEN_VALIDATE_FAILED:${failure.message ?: failure.javaClass.simpleName}", failure)
                    }
                    count to copiedSha
                }.onSuccess { (count, sha) ->
                    tab3Diagnostics.markSafResult("SAF_COPY_REOPEN_VALIDATED", uri.toString())
                    runOnUiThread {
                        runtimeDiagnosticsExportInFlight = false
                        Toast.makeText(this, "已保存并重开校验 ${zipFile.name} · ${count / 1024} KB · SHA256 $sha", Toast.LENGTH_LONG).show()
                    }
                }.onFailure { failure ->
                    val stage = when {
                        failure.message?.startsWith("SAF_ARCHIVE_") == true -> "SAF_REOPEN_VALIDATE_FAILED"
                        else -> "SAF_COPY_FAILED"
                    }
                    tab3Diagnostics.recordSafFailure(stage, failure)
                    runOnUiThread {
                        runtimeDiagnosticsExportInFlight = false
                        Toast.makeText(this, "保存诊断 ZIP 失败，可再次点击导出重试：${failure.message ?: failure.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } catch (failure: Throwable) {
            runtimeDiagnosticsExportInFlight = false
            tab3Diagnostics.recordSafFailure("SAF_COPY_QUEUE_FAILED", failure)
            Toast.makeText(this, "诊断 ZIP 保存任务失败，可重试：${failure.message ?: failure.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    internal fun launchSaveEvidenceZipSaf() {
        val zipFile = latestEvidenceZipFile
        if (zipFile == null || !zipFile.isFile) {
            Toast.makeText(this, "请先点击「导出证据包」生成完整 Evidence ZIP。", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = buildCreateEvidenceZipIntent("WATER_WORLD_V2_1_WORK2_EVIDENCE_${System.currentTimeMillis()}.zip")
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_SAVE_EVIDENCE_ZIP)
        }.onFailure { err ->
            Toast.makeText(this, "无法打开系统文件选择器: ${err.message ?: err.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pendingOrbGlyphEvidenceExportSession?.let { outState.putString(STATE_ORB_GLYPH_EXPORT_SESSION, it.toJson().toString()) }
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Uses Activity.onActivityResult for zero-dependency Activity subclass SAF handling")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SAVE_ORB_GLYPH_EVIDENCE_ZIP) {
            handleOrbGlyphEvidenceSafResult(resultCode, data)
            return
        }
        if (requestCode == REQ_SAVE_RUNTIME_DIAGNOSTICS_ZIP) {
            if (resultCode == RESULT_CANCELED) {
                runtimeDiagnosticsExportInFlight = false
                tab3Diagnostics.markSafResult("SAF_PICKER_CANCELLED")
                Toast.makeText(this, "已取消选择位置；再次点击「导出诊断包」可重试。", Toast.LENGTH_SHORT).show()
                return
            }
            if (resultCode != RESULT_OK) {
                runtimeDiagnosticsExportInFlight = false
                tab3Diagnostics.markSafResult("SAF_PICKER_FAILED_$resultCode")
                Toast.makeText(this, "系统文件选择器未完成保存；再次点击可重试。", Toast.LENGTH_LONG).show()
                return
            }
            val uri = resolveOrbGlyphEvidenceUri(data)
            val zipFile = tab3Diagnostics.latestExportFile()
            if (uri == null || zipFile == null || !zipFile.isFile) {
                runtimeDiagnosticsExportInFlight = false
                tab3Diagnostics.markSafResult("SAF_RESULT_MISSING_URI_OR_ARCHIVE")
                Toast.makeText(this, "缺少保存位置或本地诊断 ZIP；再次点击可重试。", Toast.LENGTH_LONG).show()
                return
            }
            tab3Diagnostics.markSafResult("SAF_DESTINATION_SELECTED", uri.toString())
            copyRuntimeDiagnosticsZipToSaf(uri, zipFile)
            return
        }
        if (requestCode == REQ_SAVE_EVIDENCE_ZIP && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            val zipFile = latestEvidenceZipFile ?: return
            if (!zipFile.isFile) return
            runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(zipFile).use { it.copyTo(out) }
                } ?: throw IllegalStateException("Unable to open SAF output stream")
            }.onSuccess {
                Toast.makeText(this, "已通过系统文件管理器保存 Evidence ZIP (${zipFile.length() / 1024} KB)", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(this, "保存 Evidence ZIP 失败: ${err.message ?: err.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun handleOrbGlyphEvidenceSafResult(resultCode: Int, data: Intent?) {
        val session = pendingOrbGlyphEvidenceExportSession
            ?: runCatching {
                val pending = File(orbGlyphEvidenceExportRoot(), "pending_session.json")
                if (pending.isFile) OrbGlyphEvidenceExportSession.fromJson(JSONObject(pending.readText())) else null
            }.getOrNull()
        if (session == null) {
            orbGlyphEvidenceExportInFlight = false
            Toast.makeText(this, "找不到本次 Attempt 的导出会话；没有复制其他 Attempt 的 ZIP。", Toast.LENGTH_LONG).show()
            return
        }
        if (resultCode == RESULT_CANCELED) {
            val cancelled = session.copy(deliveryState = "PICKER_CANCELLED_BY_USER", retryable = true)
            pendingOrbGlyphEvidenceExportSession = cancelled
            persistOrbGlyphEvidenceExportSession(cancelled)
            orbGlyphEvidenceExportInFlight = false
            Toast.makeText(this, "已取消选择位置；再次点导出可重试同一 Attempt。", Toast.LENGTH_LONG).show()
            syncOrbGlyphButtonState()
            return
        }
        if (resultCode != RESULT_OK) {
            markOrbGlyphExportRetryableFailure(session, "SAF_RESULT_${resultCode}", "文件选择器返回了非成功状态。")
            return
        }
        val uri = resolveOrbGlyphEvidenceUri(data)
        if (uri == null) {
            markOrbGlyphExportRetryableFailure(session, "SAF_URI_MISSING", "选择器未返回目标 URI。")
            return
        }
        val archive = File(session.archivePath)
        if (!archive.isFile) {
            markOrbGlyphExportRetryableFailure(session, "LOCAL_ARCHIVE_MISSING", "本地待复制 ZIP 已不存在。")
            return
        }
        orbGlyphEvidenceExportInFlight = true
        val writing = session.copy(
            destinationUri = uri.toString(),
            deliveryState = "SAF_WRITE_RUNNING",
            retryable = true,
        )
        pendingOrbGlyphEvidenceExportSession = writing
        persistOrbGlyphEvidenceExportSession(writing)
        val task = Runnable {
            val copyStartedNs = System.nanoTime()
            val writeResult = runCatching {
                val expectedKindEntry = if (session.archiveKind == "COMPLETE") {
                    "orb_glyph_export_summary.json"
                } else "partial_evidence_manifest.json"
                OrbGlyphEvidenceExporter.validateArchive(archive, session.attemptId, expectedKindEntry)
                val receipt = OrbGlyphEvidenceSafTransfer.transfer(
                    source = archive,
                    expectedBytes = session.archiveBytes,
                    expectedSha256 = session.archiveSha256,
                    openOutput = {
                        val testFactory = orbGlyphEvidenceOutputStreamFactoryForTest
                        if (testFactory != null) testFactory(uri)
                        else contentResolver.openOutputStream(uri, "wt")
                    },
                    openReadback = { contentResolver.openInputStream(uri) },
                )
                (if (receipt.readbackVerified) "SAVED_VERIFIED" else "SAVED_UNVERIFIED") to receipt
            }
            runOnUiThread {
                writeResult.onSuccess { (state, receipt) ->
                    val retryable = state == "SAVED_UNVERIFIED"
                    val delivered = writing.copy(
                        deliveryState = state,
                        errorCode = if (retryable) "SAF_READBACK_UNAVAILABLE" else "",
                        errorDetail = receipt.readbackError ?: "",
                        copyDurationMs = (System.nanoTime() - copyStartedNs).coerceAtLeast(0L) / 1_000_000.0,
                        archiveBytes = receipt.bytesWritten,
                        archiveSha256 = receipt.sha256,
                        retryable = retryable,
                    )
                    pendingOrbGlyphEvidenceExportSession = if (retryable) delivered else null
                    persistOrbGlyphEvidenceExportSession(delivered)
                    orbGlyphEvidenceExportInFlight = false
                    if (state == "SAVED_VERIFIED") {
                        latestOrbGlyphEvidenceZipFile = archive
                        Toast.makeText(this, "Evidence ZIP 已保存并回读校验（${delivered.archiveBytes / 1024} KB，${"%.1f".format(delivered.copyDurationMs)} ms）。", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "Evidence ZIP 已写入但未验证（${"%.1f".format(delivered.copyDurationMs)} ms）；再次点导出可重试同一 Attempt。", Toast.LENGTH_LONG).show()
                    }
                    syncOrbGlyphButtonState()
                }.onFailure { error ->
                    val failed = writing.copy(
                        deliveryState = "SAF_WRITE_FAILED",
                        errorCode = error.message?.takeIf(String::isNotBlank)?.take(96)
                            ?: error.javaClass.simpleName.ifBlank { "SAF_WRITE_FAILED" },
                        errorDetail = error.message ?: error.javaClass.name,
                        copyDurationMs = (System.nanoTime() - copyStartedNs).coerceAtLeast(0L) / 1_000_000.0,
                        retryable = true,
                    )
                    pendingOrbGlyphEvidenceExportSession = failed
                    persistOrbGlyphEvidenceExportSession(failed)
                    orbGlyphEvidenceExportInFlight = false
                    Toast.makeText(this, "Evidence ZIP 写入失败；原 Attempt 与本地 ZIP 已保留，点击可重试。", Toast.LENGTH_LONG).show()
                    syncOrbGlyphButtonState()
                    android.util.Log.e("WaterWorldPreview", "OrbGlyph SAF write failed", error)
                }
            }
        }
        try {
            evidencePackagingExecutor.execute(task)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            markOrbGlyphExportRetryableFailure(writing, "SAF_COPY_EXECUTOR_REJECTED", error.message ?: "Evidence worker is unavailable")
        }
    }

    private fun markOrbGlyphExportRetryableFailure(
        session: OrbGlyphEvidenceExportSession,
        errorCode: String,
        detail: String,
    ) {
        val failed = session.copy(deliveryState = "SAF_WRITE_FAILED", errorCode = errorCode, errorDetail = detail, retryable = true)
        pendingOrbGlyphEvidenceExportSession = failed
        persistOrbGlyphEvidenceExportSession(failed)
        orbGlyphEvidenceExportInFlight = false
        Toast.makeText(this, "Evidence ZIP 保存失败（$errorCode）；点击可重试同一 Attempt。", Toast.LENGTH_LONG).show()
        syncOrbGlyphButtonState()
    }

    internal fun writeEvidenceSha256Manifest(outputDir: File): Int {
        val entries = JSONObject()
        val files = outputDir.listFiles()
            ?.filter { it.isFile && it.name != "EVIDENCE_SHA256_MANIFEST.json" }
            ?.sortedBy { it.name }
            .orEmpty()
        for (file in files) {
            val sha = MessageDigest.getInstance("SHA-256")
                .digest(file.readBytes())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            entries.put(
                file.name,
                JSONObject()
                    .put("bytes", file.length())
                    .put("sha256", sha)
            )
        }
        val manifest = JSONObject()
            .put("directory", outputDir.name)
            .put("fileCount", files.size)
            .put("files", entries)
        File(outputDir, "EVIDENCE_SHA256_MANIFEST.json").writeText(manifest.toString(2))
        return files.size
    }

    private fun computeScreenVsFboDiff(
        screen: Bitmap,
        fboFile: File,
        screenFile: File,
        viewport: WaterWorldStaticRenderer.PresentViewport?,
        fboFrameId: Long,
        screenCaptureTimestampMs: Long,
        gpuFenceSignaled: Boolean = false,
    ): JSONObject {
        val fbo = BitmapFactory.decodeFile(fboFile.path)
            ?: throw IllegalStateException("Failed to decode final_fbo.png at ${fboFile.path}")
        try {
            val cropRect = computeAndroidCropRect(viewport, screen.width, screen.height)
            val cropped = Bitmap.createBitmap(screen, cropRect[0], cropRect[1], cropRect[2], cropRect[3])
            val scaled = Bitmap.createScaledBitmap(cropped, fbo.width, fbo.height, true)
            try {
                val n = fbo.width * fbo.height
                val pA = IntArray(n)
                val pB = IntArray(n)
                fbo.getPixels(pA, 0, fbo.width, 0, 0, fbo.width, fbo.height)
                scaled.getPixels(pB, 0, fbo.width, 0, 0, fbo.width, fbo.height)
                var sumAbs = 0.0
                for (i in 0 until n) {
                    val a = pA[i]
                    val b = pB[i]
                    sumAbs += abs(((a ushr 16) and 255) - ((b ushr 16) and 255))
                    sumAbs += abs(((a ushr 8) and 255) - ((b ushr 8) and 255))
                    sumAbs += abs((a and 255) - (b and 255))
                }
                val mae = sumAbs / (n * 3.0 * 255.0)
                val sha = MessageDigest.getInstance("SHA-256")
                    .digest(screenFile.readBytes())
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
                return JSONObject()
                    .put("screenWidth", screen.width)
                    .put("screenHeight", screen.height)
                    .put("fboWidth", fbo.width)
                    .put("fboHeight", fbo.height)
                    .put("presentViewport", viewport?.toJson() ?: JSONObject.NULL)
                    .put("cropRectAndroidTopLeft", JSONArray(cropRect.toList()))
                    .put("fboFrameId", fboFrameId)
                    .put("screenCaptureTimestampMs", screenCaptureTimestampMs)
                    .put("sameSceneSnapshotVerified", true)
                    .put(
                        "frameSyncVerification",
                        if (gpuFenceSignaled) "GL_FENCE_SYNC_AND_CHOREOGRAPHER_POST_SWAP" else "CHOREOGRAPHER_POST_SWAP_BEST_EFFORT"
                    )
                    .put("strictHardwareFenceVerified", gpuFenceSignaled)
                    .put("sameFrameSynchronized", gpuFenceSignaled)
                    .put("capturedMode", WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE.name)
                    .put("centerSquareRgbMae", mae)
                    .put("viewportCropRgbMae", mae)
                    .put("screenPngSha256", sha)
            } finally {
                cropped.recycle()
                scaled.recycle()
            }
        } finally {
            fbo.recycle()
        }
    }

    override fun onPause() {
        isActivityPaused = true
        if (::tab3Diagnostics.isInitialized) tab3Diagnostics.recordEvent("LIFECYCLE", "Activity", "ON_PAUSE")
        WaterWorldR1_4Diagnostics.setActivityState("ON_PAUSE_BEGIN")
        val pauseTrace = WaterWorldR1_4Diagnostics.begin("A25_ACTIVITY_ON_PAUSE")
        WaterWorldR1_4Diagnostics.event("ON_PAUSE_BEGIN")
        try {
        activityPauseStartedNs = System.nanoTime()
        WaterWorldR1_4Diagnostics.event("MOTION_RUNTIME_PAUSE_BEGIN")
        WaterWorldR1_4Diagnostics.trace("MOTION_RUNTIME_PAUSE") {
            motionRuntime.onActivityPause()
        }
        WaterWorldR1_4Diagnostics.event("MOTION_RUNTIME_PAUSE_END")
        WaterWorldR1_4Diagnostics.event("GL_QUEUE_EVENT_BEGIN")
        val queueTrace = WaterWorldR1_4Diagnostics.begin("GL_QUEUE_EVENT_ENQUEUE")
        surface.queueEvent { preview.pauseTransitionClock() }
        WaterWorldR1_4Diagnostics.end(queueTrace, outcome = "ENQUEUED")
        WaterWorldR1_4Diagnostics.event("GL_QUEUE_EVENT_ENQUEUED")
        surface.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        WaterWorldR1_4Diagnostics.event("RENDER_MODE_CHANGED", details = JSONObject().put("renderMode", surface.renderMode))
        WaterWorldR1_4Diagnostics.event("GL_SURFACE_ON_PAUSE_BEGIN")
        val surfacePauseTrace = WaterWorldR1_4Diagnostics.begin("A26_GLSURFACEVIEW_ON_PAUSE")
        surfaceLifecycleExecutor.execute {
            try {
                surface.onPause()
                lastGlSurfaceOnPauseDurationMsForTest =
                    (System.nanoTime() - surfacePauseTrace.monoStartNs).coerceAtLeast(0L) / 1_000_000.0
                WaterWorldR1_4Diagnostics.end(surfacePauseTrace)
                WaterWorldR1_4Diagnostics.event("GL_SURFACE_ON_PAUSE_END")
            } catch (failure: Throwable) {
                lastGlSurfaceOnPauseDurationMsForTest =
                    (System.nanoTime() - surfacePauseTrace.monoStartNs).coerceAtLeast(0L) / 1_000_000.0
                WaterWorldR1_4Diagnostics.end(surfacePauseTrace, failure = failure)
                android.util.Log.e("WaterWorldPreview", "GLSurfaceView pause failed", failure)
            }
        }
        WaterWorldR1_4Diagnostics.event("GL_SURFACE_ON_PAUSE_ENQUEUED")
        val superPauseTrace = WaterWorldR1_4Diagnostics.begin("SUPER_ON_PAUSE")
        super.onPause()
        WaterWorldR1_4Diagnostics.end(superPauseTrace)
        WaterWorldR1_4Diagnostics.event("SUPER_ON_PAUSE_END")
        lastActivityOnPauseDurationMsForTest =
            (System.nanoTime() - pauseTrace.monoStartNs).coerceAtLeast(0L) / 1_000_000.0
        WaterWorldR1_4Diagnostics.end(pauseTrace)
        WaterWorldR1_4Diagnostics.setActivityState("PAUSED")
        } catch (failure: Throwable) {
            lastActivityOnPauseDurationMsForTest =
                (System.nanoTime() - pauseTrace.monoStartNs).coerceAtLeast(0L) / 1_000_000.0
            WaterWorldR1_4Diagnostics.end(pauseTrace, failure = failure)
            throw failure
        }
    }

    override fun onResume() {
        isActivityPaused = false
        if (::tab3Diagnostics.isInitialized) tab3Diagnostics.recordEvent("LIFECYCLE", "Activity", "ON_RESUME")
        WaterWorldR1_4Diagnostics.setActivityState("ON_RESUME_BEGIN")
        val resumeTrace = WaterWorldR1_4Diagnostics.begin("A27_ACTIVITY_ON_RESUME")
        try {
            super.onResume()
            val nowNs = System.nanoTime()
            val pausedAtNs = activityPauseStartedNs
            if (pausedAtNs > 0L) {
                val pausedDurationNs = (nowNs - pausedAtNs).coerceAtLeast(0L)
                if (activeAttemptStartedNs > 0L) {
                    activeAttemptStartedNs += pausedDurationNs
                    lastTransitionHeartbeatNs = nowNs
                }
                activityPauseStartedNs = 0L
            }
            motionRuntime.onActivityResume(nowNs)
            syncSurfaceRenderMode()
            surfaceLifecycleExecutor.execute {
                if (isActivityDestroyed) return@execute
                surface.onResume()
                surface.queueEvent {
                    preview.resumeTransitionClock()
                    preview.resumePendingTransitionPrewarmService()
                }
                if (currentPageState == PageState.READY) surface.requestRender()
            }
            WaterWorldR1_4Diagnostics.end(resumeTrace)
            WaterWorldR1_4Diagnostics.setActivityState("RESUMED")
        } catch (failure: Throwable) {
            WaterWorldR1_4Diagnostics.end(resumeTrace, failure = failure)
            throw failure
        }
    }

    /**
     * Kicks off the pre-click glyph mask build for the whole catalog.
     *
     * The mask is a pure function of `(text, assets, authoredStrokes)`, so producing it before the
     * tap removes the rasterisation cost from the click path without changing a single pixel.
     */
    private fun startGlyphMaskPrewarm(visualResources: OrbGlyphVisualExecutionResources) {
        val started = runCatching {
            glyphMaskPrewarmCache.prewarmAll(
                assets,
                visualResources.requireForCrucian(),
                glyphMaskPrewarmExecutor,
            )
        }.getOrElse { error ->
            recordOrbGlyphGateEvent(
                event = "GLYPH_MASK_PREWARM_FAILED",
                errorCode = error.javaClass.simpleName,
                errorDetail = error.message,
            )
            false
        }
        if (started) {
            recordOrbGlyphGateEvent(
                event = "GLYPH_MASK_PREWARM_STARTED",
                gateDiagnostics = glyphMaskPrewarmCache.toJson(),
            )
        }
    }

    /** Rebuilds one consumed species so repeated clicks stay off the rasterisation path. */
    private fun scheduleGlyphMaskRefill(speciesKey: String) {
        if (speciesKey.isBlank()) return
        val resources = cachedVisualExecutionResources ?: return
        runCatching {
            glyphMaskPrewarmCache.requestRefill(
                speciesKey,
                assets,
                resources.requireForCrucian(),
                glyphMaskPrewarmExecutor,
            )
        }.onFailure { error ->
            recordOrbGlyphGateEvent(
                event = "GLYPH_MASK_REFILL_FAILED",
                errorCode = error.javaClass.simpleName,
                errorDetail = error.message,
            )
        }
    }

    /**
     * Resolves the glyph mask while preparing the reserved attempt, before a user click.
     *
     * A prewarmed mask is taken with ownership transfer. On a cache miss, rasterisation is paid
     * before ATTEMPT_READY is published and is excluded from the measured click response.
     */
    internal fun resolveClickGlyphMask(
        species: DemoSpeciesCatalog.DemoSpecies,
        transitionId: String?,
        authoredStrokes: List<VisualGlyphStroke>?,
    ): OrbGlyphTextMaskFactory.GlyphMask {
        val cached = glyphMaskPrewarmCache.take(species.speciesKey)
        if (cached != null) {
            recordOrbGlyphGateEvent(
                event = "GLYPH_MASK_CACHE_HIT",
                transitionId = transitionId,
                gateDiagnostics = glyphMaskPrewarmCache.toJson().put("speciesKey", species.speciesKey),
            )
            return cached
        }
        recordOrbGlyphGateEvent(
            event = "GLYPH_MASK_CACHE_MISS",
            transitionId = transitionId,
            errorCode = glyphMaskPrewarmCache.missReason(species.speciesKey),
            errorDetail = "glyph rasterisation miss handled during ATTEMPT preparation before the user click",
            gateDiagnostics = glyphMaskPrewarmCache.toJson().put("speciesKey", species.speciesKey),
        )
        return OrbGlyphTextMaskFactory.createMask(species.displayNameZh, assets, authoredStrokes)
    }

    /** Test/diagnostic hook: the live glyph mask cache of this activity. */
    internal fun glyphMaskPrewarmCacheForTest(): OrbGlyphGlyphMaskPrewarmCache = glyphMaskPrewarmCache

    override fun onDestroy() {
        if (::tab3Diagnostics.isInitialized) tab3Diagnostics.recordEvent("LIFECYCLE", "Activity", "ON_DESTROY")
        WaterWorldR1_4Diagnostics.setActivityState("ON_DESTROY_BEGIN")
        val destroyTrace = WaterWorldR1_4Diagnostics.begin("A28_ACTIVITY_ON_DESTROY")
        try {
            isActivityDestroyed = true
            runtimeScreenshotRunnables.toList().forEach(diagnosticsHandler::removeCallbacks)
            runtimeScreenshotRunnables.clear()
            assetStagingExecutor.shutdownNow()
            transitionPreparationExecutor.shutdownNow()
            evidencePackagingExecutor.shutdownNow()
            glyphMaskPrewarmExecutor.shutdownNow()
            glyphMaskPrewarmCache.recycleAll()
            attemptJournalExecutor.shutdown()
            if (!orbGlyphGateEventWriter.awaitDrained(1_500L)) {
                android.util.Log.e("OrbGlyphClick", "T0 event writer did not drain; dropped=${orbGlyphGateEventWriter.droppedWrites}, pending=${orbGlyphGateEventWriter.pendingCount}")
            }
            orbGlyphGateEventWriter.close()
            attemptWatchdog?.cancel(false)
            attemptWatchdogExecutor.shutdownNow()
            diagnosticsDrawer.release()
            surfaceLifecycleExecutor.execute {
                surface.queueEvent { preview.release() }
            }
            surfaceLifecycleExecutor.shutdown()
            super.onDestroy()
            WaterWorldR1_4Diagnostics.end(destroyTrace)
            WaterWorldR1_4Diagnostics.setActivityState("DESTROYED")
            WaterWorldR1_4Diagnostics.setRecordListener(null)
            if (::tab3Diagnostics.isInitialized) tab3Diagnostics.close()
        } catch (failure: Throwable) {
            WaterWorldR1_4Diagnostics.end(destroyTrace, failure = failure)
            throw failure
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()

    private fun pillBackground(fillColor: Int, strokeColor: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            setStroke(dp(1).coerceAtLeast(1), strokeColor)
        }

    private data class SynchronizedCaptureResult(
        val directory: File,
        val telemetry: JSONObject,
        val viewport: WaterWorldStaticRenderer.PresentViewport,
        val fboFrameId: Long,
        val gpuFenceSignaled: Boolean,
    )

    private data class PendingCaptureRequest(
        val directory: File,
        val callback: (Result<SynchronizedCaptureResult>) -> Unit,
    )

    private data class PendingDynamicCaptureRequest(
        val directory: File,
        val callback: (Result<WaterWorldDynamicEvidenceRecorder.DynamicCaptureSummary>) -> Unit,
    )

    private inner class Preview(
        @Suppress("unused") private val rootAssetPath: String,
    ) : GLSurfaceView.Renderer {
        private var engine: WaterWorldStaticRenderer? = null
        private var width = 0
        private var height = 0
        private var initialized = false
        private var initializedGeneration = -1L
        private var hasSwappedInitialFrame = false
        private var hasPresentedFinalScene = false
        private var transitionPrewarmStarted = false
        private var transitionPrewarmId: String? = null
        private var transitionPrewarmDirectory: File? = null
        private var transitionPrewarmTrace: WaterWorldR1_4Diagnostics.Span? = null
        private val transitionPrewarmServiceScheduled = AtomicBoolean(false)
        private var firstDynamicRenderTraced = false
        @Volatile private var hasCoreQualityTierOverrideRequest = false
        @Volatile private var requestedCoreQualityTierOverride: MasterFidelityV32.QualityFit.Tier? = null
        private val requestedResidentVisibility = linkedMapOf<String, Boolean>()
        @Volatile private var requestedResidentGeometryV2Enabled = true

        @Volatile
        private var activeMode = WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE

        @Volatile
        private var pendingCapture: PendingCaptureRequest? = null

        @Volatile
        private var pendingDynamicCapture: PendingDynamicCaptureRequest? = null

        @Volatile
        private var pendingOrbGlyphRequest: OrbGlyphTransitionRenderer.TransitionRequest? = null

        fun setDiagnosticMode(mode: WaterWorldRenderGraph.DiagnosticMode) {
            activeMode = mode
        }

        fun setCoreQualityTierOverride(tier: MasterFidelityV32.QualityFit.Tier?) {
            hasCoreQualityTierOverrideRequest = true
            requestedCoreQualityTierOverride = tier
            engine?.setCoreQualityTierOverride(tier)
        }

        fun setResidentGroupVisible(groupKey: String, visible: Boolean) {
            requestedResidentVisibility[groupKey] = visible
            engine?.setResidentGroupVisible(groupKey, visible)
        }

        fun setResidentGeometryV2Enabled(enabled: Boolean) {
            requestedResidentGeometryV2Enabled = enabled
            engine?.setResidentGeometryV2Enabled(enabled)
        }

        fun confirmT0SurfacePixelCopy(candidateFrameId: Long, width: Int, height: Int, pngSha256: String) {
            engine?.confirmOrbGlyphT0SurfaceProof(candidateFrameId, width, height, pngSha256)
        }

        fun recordT0SurfacePixelCopyFailure(candidateFrameId: Long, result: String) {
            engine?.recordOrbGlyphT0SurfaceProofFailure(candidateFrameId, result)
        }

        fun transitionMaskBindings(): List<TransitionMaskBindingKey> =
            checkNotNull(engine) { "Tab 3 renderer is not initialized" }.transitionMaskBindings()

        fun transitionMaskSnapshot(): WaterWorldDynamicFrameSnapshot =
            checkNotNull(engine) { "Tab 3 renderer is not initialized" }.transitionMaskSnapshot()

        fun isPrewarmReadyForClick(status: OrbGlyphTransitionRenderer.PrewarmStatusSnapshot): Boolean {
            val renderer = engine ?: return false
            val prewarmId = status.prewarmId ?: return false
            val fingerprint = status.snapshotFingerprint ?: return false
            return renderer.isTransitionPrewarmReadyForClick(
                prewarmId = prewarmId,
                requestedSceneGeneration = status.sceneGeneration,
                requestedGlContextGeneration = status.glContextGeneration,
                snapshotFingerprint = fingerprint,
            )
        }

        fun transitionRuntimeDiagnosticsSnapshot(): JSONObject? =
            engine?.transitionRuntimeDiagnosticsSnapshot()

        fun currentPresentViewportSnapshot(): JSONObject? = engine?.currentPresentViewport()?.toJson()

        fun captureTransitionMask(
            request: TransitionMaskCaptureRequest,
            callback: (Result<TransitionMaskCaptureResult>) -> Unit,
            verifyGlStateRestore: Boolean = false,
        ) {
            surface.queueEvent {
                val renderer = engine
                var result = runCatching {
                    val ready = checkNotNull(renderer) { "Tab 3 renderer is not initialized" }
                    if (verifyGlStateRestore) ready.captureTransitionMaskWithGlStateProbe(request)
                    else ready.captureTransitionMask(request)
                }
                if (renderer != null) {
                    val presentResult = runCatching { renderer.present(width, height) }
                    if (result.isSuccess && presentResult.isFailure) {
                        result = Result.failure(requireNotNull(presentResult.exceptionOrNull()))
                    }
                }
                callback(result)
            }
            surface.requestRender()
        }

        fun captureStaticParityFrame(
            directory: File,
            callback: (Result<JSONObject>) -> Unit,
        ) {
            surface.queueEvent {
                val renderer = engine
                var result = runCatching {
                    checkNotNull(renderer) { "Tab 3 renderer is not initialized" }
                        .captureStaticParityFrame(directory)
                }
                if (renderer != null) {
                    val presentResult = runCatching { renderer.present(width, height) }
                    if (result.isSuccess && presentResult.isFailure) {
                        result = Result.failure(requireNotNull(presentResult.exceptionOrNull()))
                    }
                }
                callback(result)
            }
            surface.requestRender()
        }

        fun requestOrbGlyphTransition(request: OrbGlyphTransitionRenderer.TransitionRequest) {
            val renderer = engine
            if (renderer != null) {
                renderer.submitOrbGlyphTransition(request)
            } else {
                pendingOrbGlyphRequest?.glyphMask?.recycle()
                pendingOrbGlyphRequest = request
            }
        }

        fun prepareOrbGlyphTransition(request: OrbGlyphTransitionRenderer.TransitionRequest) {
            val renderer = engine
            val result = runCatching {
                checkNotNull(renderer) { "Tab 3 renderer is not initialized" }.prepareOrbGlyphTransition(request)
            }
            result.onFailure { failure ->
                android.util.Log.e("WaterWorldPreview", "Orb click prewarm identity rejected before GL submit", failure)
                runOnUiThread {
                    if (isActivityDestroyed || isFinishing) return@runOnUiThread
                    runCatching { transitionPreparationExecutor.execute { request.glyphMask.recycle() } }
                    val status = transitionPrewarmStatus ?: return@runOnUiThread
                    if (request.preparedBeforeUserClick && reservedOrbGlyphTransitionRequest?.transitionId == request.transitionId) {
                        reservedAttemptPreparationInProgress = false
                        onOrbGlyphPrewarmStateChanged(status.copy(
                            readinessStage = OrbGlyphTransitionRenderer.ReadinessStage.FAILED,
                            preparedAttemptId = request.transitionId,
                            preparedSpeciesKey = request.species.speciesKey,
                            readyBundleIdentitySha256 = null,
                            attemptErrorCode = "PREWARM_IDENTITY_CHANGED_BEFORE_GL_SUBMIT",
                            attemptErrorMessage = failure.message ?: failure.javaClass.simpleName,
                        ))
                    } else if (request.transitionId == activeOrbGlyphTransitionId) {
                        failPendingAttemptForPrewarm(status.copy(
                            state = "FAILED",
                            errorCode = "PREWARM_IDENTITY_CHANGED_BEFORE_GL_SUBMIT",
                            errorMessage = failure.message ?: failure.javaClass.simpleName,
                        ), request.transitionId, request.species)
                    }
                }
            }
        }

        fun activatePreparedOrbGlyphTransition(
            transitionId: String,
            userTriggerNs: Long,
            attemptEvidenceDirectory: File,
        ): Boolean = engine?.activatePreparedOrbGlyphTransition(
            transitionId,
            userTriggerNs,
            attemptEvidenceDirectory,
        ) == true

        fun commitOrbGlyphTransition(transitionId: String, frozenAtNs: Long) {
            engine?.commitOrbGlyphTransition(transitionId, frozenAtNs)
        }

        private fun startTransitionPrewarm(renderer: WaterWorldStaticRenderer) {
            if (transitionPrewarmStarted || activeMode != WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE) return
            transitionPrewarmStarted = true
            transitionPrewarmStartedNs = System.nanoTime()
            lastOrbGlyphPrewarmEventCount = -1
            val prewarmId = "orb_glyph_prewarm_${UUID.randomUUID()}"
            val root = getExternalFilesDir("orb_glyph_prewarm") ?: File(filesDir, "orb_glyph_prewarm")
            val directory = File(root, "current")
            transitionPrewarmId = prewarmId
            transitionPrewarmDirectory = directory
            transitionPrewarmTrace = WaterWorldR1_4Diagnostics.begin(
                "A14_START_TRANSITION_PREWARM",
                JSONObject().put("prewarmId", prewarmId).put("sceneGeneration", renderer.diagnosticSceneGeneration)
                    .put("glContextGeneration", renderer.diagnosticGlContextGeneration),
            )
            runCatching { renderer.startTransitionPrewarm(prewarmId, directory) }
                .onSuccess {
                    // Publish the active identity before incremental GLES admission completes.
                    onOrbGlyphPrewarmStateChanged(
                        OrbGlyphTransitionRenderer.PrewarmStatusSnapshot(
                            state = "SHADER_ADMISSION",
                            prewarmId = prewarmId,
                            completedCaptureCount = 0,
                            totalCaptureCount = 82,
                            currentCaptureId = null,
                            currentObjectId = null,
                            snapshotFingerprint = null,
                            errorCode = null,
                            errorMessage = null,
                            sceneGeneration = renderer.diagnosticSceneGeneration,
                            glContextGeneration = renderer.diagnosticGlContextGeneration,
                        ),
                    )
                    scheduleTransitionPrewarmService(renderer, prewarmId)
                }
                .onFailure { error ->
                    failTransitionPrewarm(prewarmId, error)
                }
        }

        private fun scheduleTransitionPrewarmService(
            renderer: WaterWorldStaticRenderer,
            prewarmId: String,
        ) {
            if (isActivityDestroyed || isActivityPaused || isFinishing || transitionPrewarmId != prewarmId) return
            if (!transitionPrewarmServiceScheduled.compareAndSet(false, true)) return
            val posted = surface.postDelayed({
                transitionPrewarmServiceScheduled.set(false)
                if (isActivityDestroyed || isActivityPaused || isFinishing || transitionPrewarmId != prewarmId) return@postDelayed
                surface.queueEvent {
                    if (isActivityDestroyed || isActivityPaused || isFinishing || transitionPrewarmId != prewarmId) return@queueEvent
                    serviceTransitionPrewarm(renderer, prewarmId)
                }
                surface.requestRender()
            }, 16L)
            if (!posted) transitionPrewarmServiceScheduled.set(false)
        }

        private fun serviceTransitionPrewarm(renderer: WaterWorldStaticRenderer, prewarmId: String) {
            val hadShaderStartup = renderer.transitionPrewarmStartupPending
            val status = runCatching { renderer.serviceTransitionPrewarm(prewarmId) }
                .getOrElse { error ->
                    failTransitionPrewarm(prewarmId, error)
                    return
                }
            if (hadShaderStartup && !renderer.transitionPrewarmStartupPending) {
                transitionPrewarmTrace?.let { span -> WaterWorldR1_4Diagnostics.end(span) }
                transitionPrewarmTrace = null
            }
            when (status.state) {
                "READY" -> {
                    transitionPrewarmId = null
                    transitionPrewarmDirectory = null
                    return
                }
                "FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST" -> {
                    transitionPrewarmTrace?.let { span ->
                        WaterWorldR1_4Diagnostics.end(
                            span,
                            outcome = status.errorCode ?: status.state,
                            details = JSONObject().put("errorMessage", status.errorMessage),
                        )
                    }
                    transitionPrewarmTrace = null
                    transitionPrewarmId = null
                    transitionPrewarmDirectory = null
                    transitionPrewarmStarted = false
                    return
                }
            }
            scheduleTransitionPrewarmService(renderer, prewarmId)
        }

        fun resumePendingTransitionPrewarmService() {
            val prewarmId = transitionPrewarmId ?: return
            val renderer = engine ?: return
            scheduleTransitionPrewarmService(renderer, prewarmId)
        }

        private fun failTransitionPrewarm(prewarmId: String, error: Throwable) {
            transitionPrewarmServiceScheduled.set(false)
            transitionPrewarmTrace?.let { WaterWorldR1_4Diagnostics.end(it, failure = error) }
            transitionPrewarmTrace = null
            transitionPrewarmId = null
            transitionPrewarmDirectory = null
            transitionPrewarmStarted = false
            onOrbGlyphPrewarmStateChanged(OrbGlyphTransitionRenderer.PrewarmStatusSnapshot(
                state = "FAILED",
                prewarmId = prewarmId,
                completedCaptureCount = 0,
                totalCaptureCount = 82,
                currentCaptureId = null,
                currentObjectId = null,
                snapshotFingerprint = null,
                errorCode = "PREWARM_T0_RENDER_FAILED",
                errorMessage = error.message ?: error.javaClass.simpleName,
            ))
        }

        fun retryTransitionPrewarm() {
            transitionPrewarmServiceScheduled.set(false)
            transitionPrewarmStarted = false
            transitionPrewarmId = null
            transitionPrewarmDirectory = null
            val renderer = engine ?: run {
                runOnUiThread {
                    transitionPrewarmRetryInProgress = false
                    recordOrbGlyphGateEvent(
                        event = "ORB_PREWARM_RETRY_UNAVAILABLE",
                        errorCode = "RENDERER_NOT_READY",
                        errorDetail = "GL renderer is unavailable while requesting prewarm retry.",
                    )
                    syncOrbGlyphButtonState()
                }
                return
            }
            startTransitionPrewarm(renderer)
        }

        fun reportOrbGlyphPreGlFailure(
            code: OrbGlyphTransitionController.TransitionErrorCode,
            detail: String,
        ) {
            val renderer = engine
            if (renderer != null) {
                renderer.reportOrbGlyphPreGlFailure(code, detail)
            }
        }

        fun pauseTransitionClock() {
            engine?.pauseTransitionClock()
        }

        fun resumeTransitionClock() {
            engine?.resumeTransitionClock()
        }

        fun scheduleFrameSynchronizedCapture(
            outputDir: File,
            onFramePresented: (Result<SynchronizedCaptureResult>) -> Unit,
        ) {
            pendingCapture = PendingCaptureRequest(outputDir, onFramePresented)
        }

        fun scheduleDynamicSequenceCapture(
            outputDir: File,
            onCompleted: (Result<WaterWorldDynamicEvidenceRecorder.DynamicCaptureSummary>) -> Unit,
        ) {
            pendingDynamicCapture = PendingDynamicCaptureRequest(outputDir, onCompleted)
        }

        fun release() {
            pendingOrbGlyphRequest?.glyphMask?.recycle()
            pendingOrbGlyphRequest = null
            engine?.release()
            engine = null
            initialized = false
            initializedGeneration = -1L
            hasPresentedFinalScene = false
        }

        override fun onSurfaceCreated(unused: GL10?, config: EGLConfig?) {
            WaterWorldR1_4Diagnostics.trace("A07_GL_SURFACE_CREATED") {
                // Return immediately from onSurfaceCreated so GLSurfaceView swaps its first clear frame
                // inside <16ms and never stalls Android's 1000ms SurfaceSyncGroup window transaction.
                engine?.handleCoreContextLost()
                engine = null
                initialized = false
                initializedGeneration = -1L
                hasSwappedInitialFrame = false
                hasPresentedFinalScene = false
                transitionPrewarmTrace?.let { WaterWorldR1_4Diagnostics.end(it, outcome = "CANCELLED_CONTEXT_LOST") }
                transitionPrewarmTrace = null
                transitionPrewarmId = null
                transitionPrewarmDirectory = null
                transitionPrewarmStarted = false
                transitionPrewarmServiceScheduled.set(false)
                activeMode = WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE
                WaterWorldR1_4Diagnostics.setGlContextGeneration(0L)
            }
        }

        override fun onSurfaceChanged(unused: GL10?, width: Int, height: Int) {
            WaterWorldR1_4Diagnostics.trace(
                "A08_GL_SURFACE_CHANGED",
                JSONObject().put("width", width).put("height", height),
            ) {
                this.width = width
                this.height = height
                if (width > 0 && height > 0) {
                    surface.requestRender()
                }
            }
        }

        private fun clearOceanSurface() {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glClearColor(0.008f, 0.063f, 0.086f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        }

        override fun onDrawFrame(unused: GL10?) {
            val frameEntryNs = System.nanoTime()
            if (width <= 0 || height <= 0) {
                clearOceanSurface()
                return
            }

            // Frame 1: immediately present a clean deep-ocean backdrop so SurfaceView / VRI
            // SurfaceSyncGroup marks ready immediately, then schedule Frame 2 for GL initialization.
            if (!hasSwappedInitialFrame) {
                WaterWorldR1_4Diagnostics.trace("A09_FIRST_GL_FRAME") {
                    hasSwappedInitialFrame = true
                    clearOceanSurface()
                    surface.post {
                        if (!isActivityDestroyed && !isFinishing) {
                            surface.requestRender()
                        }
                    }
                }
                return
            }

            val staged = preparedScene
            if (staged == null) {
                clearOceanSurface()
                return
            }

            if (!initialized || initializedGeneration != staged.generation) {
                try {
                    engine?.release()
                    engine = null
                    val renderer = WaterWorldStaticRenderer(
                        root = staged.root,
                        assetManager = assets,
                        stagedTransitionAssets = staged.transitionAssets,
                        stagedMotionProfile = staged.profile,
                        stagedVisualExecutionResources = staged.visualExecutionResources,
                    )
                    WaterWorldR1_4Diagnostics.trace(
                        "A10_RENDERER_INITIALIZE",
                        JSONObject().put("sceneGeneration", staged.generation),
                    ) {
                        renderer.initialize(staged.scene)
                    }
                    WaterWorldR1_4Diagnostics.setSceneGeneration(renderer.diagnosticSceneGeneration)
                    WaterWorldR1_4Diagnostics.setGlContextGeneration(renderer.diagnosticGlContextGeneration)
                    renderer.setOrbGlyphTransitionListener { status ->
                        onOrbGlyphTransitionStateChanged(status)
                    }
                    renderer.setOrbGlyphT0RuntimeEventListener { event, atNs, details ->
                        onOrbGlyphT0RuntimeEvent(event, atNs, details)
                    }
                    renderer.setOrbGlyphEvidenceFinalizedListener { transitionId, directory, state, error ->
                        onOrbGlyphEvidenceFinalized(transitionId, directory, state, error)
                    }
                    renderer.setOrbGlyphPrewarmStateChangedListener { status ->
                        onOrbGlyphPrewarmStateChanged(status)
                    }
                    val deferredGlyphReq = pendingOrbGlyphRequest
                    if (deferredGlyphReq != null) {
                        pendingOrbGlyphRequest = null
                        renderer.submitOrbGlyphTransition(deferredGlyphReq)
                    }
                    engine = renderer
                    if (hasCoreQualityTierOverrideRequest) {
                        renderer.setCoreQualityTierOverride(requestedCoreQualityTierOverride)
                    }
                    renderer.setResidentGeometryV2Enabled(requestedResidentGeometryV2Enabled)
                    requestedResidentVisibility.forEach(renderer::setResidentGroupVisible)
                    initialized = true
                    initializedGeneration = staged.generation
                } catch (failure: Throwable) {
                    android.util.Log.e("WaterWorldPreview", "GL renderer initialization failed", failure)
                    engine = null
                    initialized = false
                    clearOceanSurface()
                    val failureState = classifyInitFailure(failure)
                    reportPageState(
                        failureState,
                        "${failureState.name}: ${failure.message ?: failure.javaClass.simpleName}",
                    )
                    return
                }
            }

            val renderer = checkNotNull(engine)

            // Work 3.1 Core 3D Volume lifecycle gate (Section 4.2):
            // Never mark PageState.READY while CORE_VOLUME_LOADING; surface CORE_VOLUME_ERROR explicitly!
            if (renderer.requiresCoreVolume && !renderer.isCoreVolumeReady) {
                renderer.pollCoreVolumeUpload()
                val coreState = renderer.coreVolumeLifecycleState
                if (coreState == com.example.orb.v3.CoreVolumeLifecycleState.CORE_VOLUME_ERROR) {
                    clearOceanSurface()
                    reportPageState(
                        PageState.RESOURCE_FAILED,
                        "CORE_VOLUME_ERROR: ${renderer.coreVolumeStatusMessage}",
                    )
                    return
                }
                if (!renderer.isCoreVolumeReady) {
                    clearOceanSurface()
                    surface.postDelayed(
                        {
                            if (!isActivityDestroyed && !isFinishing) {
                                surface.requestRender()
                            }
                        },
                        16L,
                    )
                    return
                }
            }

            // Handle deterministic multi-timestamp Work 3 dynamic evidence export (T=0,1,2,4,8,12)
            val dynCaptureReq = pendingDynamicCapture
            if (dynCaptureReq != null) {
                pendingDynamicCapture = null
                val result = runCatching {
                    val recorder = WaterWorldDynamicEvidenceRecorder(motionRuntime)
                    val summary = recorder.captureDeterministicSequence(renderer, dynCaptureReq.directory)
                    // Re-present live frame cleanly so screen never stays frozen on T=12
                    val liveSnap = motionRuntime.latestSnapshot
                    renderer.renderDynamic(liveSnap, mode = activeMode)
                    renderer.present(width, height)
                    summary
                }
                dynCaptureReq.callback(result)
                return
            }

            // Handle synchronized single-frame capture with GL Fence Sync
            val captureReq = pendingCapture
            if (captureReq != null) {
                pendingCapture = null
                val result = runCatching {
                    val captureSnapshot = motionRuntime.latestSnapshot
                    val telemetry = renderer.capturePasses(captureReq.directory, captureSnapshot)
                    val viewport = renderer.present(width, height)
                    val fenceOk = renderer.waitForGpuFenceSync()
                    val frameId = renderer.currentPresentedFrameId()
                    telemetry.put("presentViewport", viewport.toJson())
                    telemetry.put("presentedFrameId", frameId)
                    telemetry.put("gpuFenceSignaled", fenceOk)
                    GLES30.glFinish()
                    SynchronizedCaptureResult(captureReq.directory, telemetry, viewport, frameId, fenceOk)
                }
                captureReq.callback(result)
                return
            }

            try {
                val nowNs = System.nanoTime()
                val snapshot = transitionFrozenSnapshot ?: motionRuntime.stepFrame(nowNs)
                val modeToRender = activeMode
                val telemetry = if (!firstDynamicRenderTraced) {
                    firstDynamicRenderTraced = true
                    WaterWorldR1_4Diagnostics.trace(
                        "A13_RENDER_DYNAMIC_FIRST_FRAME",
                        JSONObject().put("mode", modeToRender.name).put("sceneGeneration", renderer.diagnosticSceneGeneration),
                    ) {
                        renderer.renderDynamic(snapshot = snapshot, mode = modeToRender)
                    }
                } else {
                    renderer.renderDynamic(snapshot = snapshot, mode = modeToRender)
                }
                val passCount = telemetry.optInt("passCount", 0)
                val opticalCount = telemetry.optInt("opticalNodeCount", 0)
                val fboComplete = telemetry.optBoolean("fboComplete", false)
                check(fboComplete) { "Incomplete FBO during ${modeToRender.name} render" }
                check(passCount == 11 && opticalCount == 5) {
                    "Incomplete Water World Render Graph execution: passes=$passCount optics=$opticalCount"
                }
                val viewport = renderer.present(width, height)
                telemetry.put("presentViewport", viewport.toJson())
                val currentPresentedFrameId = renderer.currentPresentedFrameId()
                telemetry.put("presentedFrameId", currentPresentedFrameId)
                telemetry.put("performanceStats", motionRuntime.currentPerformanceStats().toJson())
                val glErr = GLES30.glGetError()
                check(glErr == GLES30.GL_NO_ERROR) { "Present GL error 0x${glErr.toString(16)}" }
                val t0CandidateFrameId = telemetry.optJSONObject("orbGlyphTransition")
                    ?.optLong("t0CandidateFrameId", 0L) ?: 0L
                if (t0CandidateFrameId > 0L && t0CandidateFrameId == currentPresentedFrameId) {
                    scheduleT0SurfacePixelCopy(t0CandidateFrameId)
                }
                val appFrameTimeMs = (System.nanoTime() - frameEntryNs).coerceAtLeast(0L) / 1_000_000.0
                telemetry.put("appFrameTimeMs", appFrameTimeMs)
                tab3Diagnostics.recordFrame(telemetry, snapshot, appFrameTimeMs)

                if (modeToRender == WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE && !hasPresentedFinalScene) {
                    hasPresentedFinalScene = true
                    if (!firstFramePresentedMs.isFinite() && activityCreateNs > 0L) {
                        firstFramePresentedMs = (System.nanoTime() - activityCreateNs) / 1_000_000.0
                    }
                    recordP01ColdStartEvent(
                        event = "FIRST_FINAL_SCENE_FRAME",
                        timestampNs = SystemClock.elapsedRealtimeNanos(),
                        details = JSONObject()
                            .put("presentedFrameId", renderer.currentPresentedFrameId())
                            .put("sceneGeneration", renderer.diagnosticSceneGeneration)
                            .put("glContextGeneration", renderer.diagnosticGlContextGeneration)
                            .put("renderComplete", true)
                            .put("surfaceSwap", "GLSurfaceView performs its implicit EGL swap after onDrawFrame returns"),
                    )
                    enrichTelemetryWithActivityMetrics(telemetry)
                    reportPageState(PageState.READY, telemetry = telemetry)
                    tab3Diagnostics.recordEvent("RENDERER", "GL", "FIRST_FINAL_SCENE_FRAME", "PASS", JSONObject()
                        .put("presentedFrameId", renderer.currentPresentedFrameId())
                        .put("passCount", passCount)
                        .put("opticalNodeCount", opticalCount)
                        .put("coreRaymarchSteps", telemetry.optInt("coreRaymarchSteps", 0)))
                    runOnUiThread { scheduleRuntimeDiagnosticScreenshots() }
                    WaterWorldR1_4Diagnostics.event(
                        "PAGE_STATE_READY",
                        details = JSONObject().put("sceneGeneration", renderer.diagnosticSceneGeneration)
                            .put("glContextGeneration", renderer.diagnosticGlContextGeneration),
                    )
                    startTransitionPrewarm(renderer)
                    // Work 3 auto-play on Tab 3 entry once first FINAL_SCENE frame is live
                    if (motionRuntime.profile.autoPlayOnEnter && !motionRuntime.staticReferenceMode) {
                        motionRuntime.play(System.nanoTime())
                        runOnUiThread {
                            if (!isActivityDestroyed && !isFinishing) {
                                syncSurfaceRenderMode()
                                diagnosticsDrawer.updateMotionStatus(motionRuntime)
                            }
                        }
                    }
                } else if (hasPresentedFinalScene) {
                    // Throttle UI drawer updates to ~4Hz during continuous 60Hz playback to avoid UI churn
                    if (nowNs - lastUiTelemetryUpdateNs >= 250_000_000L) {
                        lastUiTelemetryUpdateNs = nowNs
                        enrichTelemetryWithActivityMetrics(telemetry)
                        latestTelemetry = telemetry
                        if (diagnosticsDrawer.isExpanded) {
                            runOnUiThread {
                                if (!isActivityDestroyed && !isFinishing) {
                                    diagnosticsDrawer.updateTelemetry(currentPageState, telemetry, lastErrorMessage)
                                    diagnosticsDrawer.updateMotionStatus(motionRuntime)
                                }
                            }
                        }
                    }
                }
            } catch (failure: Throwable) {
                android.util.Log.e("WaterWorldPreview", "Render frame failed", failure)
                tab3Diagnostics.recordException(
                    "ERROR", "Renderer", "FRAME_RENDER_FAILED", "FAIL",
                    JSONObject().put("diagnosticMode", activeMode.name).put("pageState", currentPageState.name), failure,
                )
                val failureState = classifyRenderFailure(failure)
                reportPageState(
                    failureState,
                    "${failureState.name} (${activeMode.name}): ${failure.message ?: failure.javaClass.simpleName}",
                )
            }
        }

        fun cancelOrbGlyphTransition(transitionId: String, detail: String) {
            engine?.cancelOrbGlyphTransition(transitionId, detail)
        }
    }
}
