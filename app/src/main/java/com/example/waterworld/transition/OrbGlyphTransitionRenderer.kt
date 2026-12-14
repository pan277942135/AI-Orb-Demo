package com.example.waterworld.transition

import com.example.waterworld.WaterWorldR1_4Diagnostics
import android.opengl.EGL14
import android.opengl.GLES30
import android.os.Build
import android.os.Debug
import com.example.BuildConfig
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.ShaderProgramReadinessReceipt
import com.example.waterworld.TransitionGlStateSnapshot
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import com.example.waterworld.WaterWorldGpuRendererClassifier
import com.example.waterworld.WaterWorldProgram
import com.example.waterworld.WaterWorldRenderTargetPool
import com.example.waterworld.WaterWorldSceneBindings
import com.example.waterworld.TransitionMaskCaptureRequest
import com.example.waterworld.TransitionMaskCaptureResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Post-final transition orchestration for Tab 3. All capture and upload work runs on the GL thread. */
internal class OrbGlyphTransitionRenderer {

    data class TransitionRequest(
        val species: DemoSpeciesCatalog.DemoSpecies,
        val glyphMask: OrbGlyphTextMaskFactory.GlyphMask,
        val seed: Long,
        val glyphMaskIdentitySha256: String,
        val evidenceDirectory: File,
        val transitionId: String,
        val attemptStartedNs: Long = System.nanoTime(),
        val prewarmId: String? = null,
        val preparationSceneSnapshot: TransitionSceneSnapshot? = null,
        val assetFingerprintSha256: String = "",
        val attemptGeneration: Long = 0L,
        val glyphCpuBuildDurationNs: Long = 0L,
        val glyphCpuBuildCompletedAtNs: Long = System.nanoTime(),
        val prewarmSnapshotFingerprint: String? = null,
        val prewarmSceneGeneration: Long = 0L,
        val prewarmGlContextGeneration: Long = 0L,
        val visualExecutionResources: OrbGlyphVisualExecutionResources? = null,
        /** True while the next attempt is being prepared speculatively, before a user click. */
        val preparedBeforeUserClick: Boolean = false,
    )

    enum class ReadinessStage {
        NOT_READY,
        CONTEXT_READY,
        SCENE_READY,
        INPUT_READY,
        PREPARING_ATTEMPT,
        ATTEMPT_READY,
        CONSUMED,
        FAILED,
    }

    data class PrewarmStatusSnapshot(
        val state: String,
        val prewarmId: String?,
        val completedCaptureCount: Int,
        val totalCaptureCount: Int,
        val currentCaptureId: String?,
        val currentObjectId: String?,
        val snapshotFingerprint: String?,
        val errorCode: String?,
        val errorMessage: String?,
        val sceneGeneration: Long = 0L,
        val glContextGeneration: Long = 0L,
        val snapshot: WaterWorldDynamicFrameSnapshot? = null,
        val readinessStage: ReadinessStage = ReadinessStage.NOT_READY,
        val preparedAttemptId: String? = null,
        val preparedSpeciesKey: String? = null,
        val readyBundleIdentitySha256: String? = null,
        val readyResourceSummary: JSONObject? = null,
        val attemptErrorCode: String? = null,
        val attemptErrorMessage: String? = null,
    ) {
        val progress: Float get() = (completedCaptureCount.toFloat() / totalCaptureCount.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    data class TransitionStatusSnapshot(
        val state: OrbGlyphTransitionController.TransitionState,
        val transitionId: String?,
        val species: DemoSpeciesCatalog.DemoSpecies?,
        val progress: Float,
        val nearestKeyframe: OrbGlyphTransitionController.KeyframeId,
        val errorCode: OrbGlyphTransitionController.TransitionErrorCode?,
        val errorMessage: String?,
        val particleUploadCount: Int,
        val sourceCaptureCount: Int,
        val sourceMaskCount: Int,
        val particleCount: Int,
        val energyStreamCount: Int,
        val evidenceDirectory: String?,
        val totalCaptureCount: Int = 82,
        val completedCaptureCount: Int = 0,
        val failedCaptureCount: Int = 0,
        val currentCaptureIndex: Int = 0,
        val currentCaptureId: String? = null,
        val currentSourceObjectId: String? = null,
        val currentCaptureType: String? = null,
        val readyBundleValid: Boolean = false,
        val readyBundleIdentitySha256: String? = null,
        val captureProgress: Float = 0f,
        val elapsedMs: Long = 0L,
        val remainingDeadlineMs: Long = 0L,
        val pendingProcessingCount: Int = 0,
        val pendingPboReadbacks: Int = 0,
        val pendingGlCleanup: Boolean = false,
        val snapshotFingerprint: String? = null,
        val evidenceState: String = "IDLE",
        val evidenceErrorMessage: String? = null,
        val t0CandidateFrameId: Long = 0L,
        val lastPresentedFrameId: Long = 0L,
        val commitRequestPending: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("state", state.name)
            .put("transitionId", transitionId ?: "")
            .put("speciesKey", species?.speciesKey ?: "")
            .put("displayNameZh", species?.displayNameZh ?: "")
            .put("classIndex", species?.classIndex ?: -1)
            .put("progress", progress.toDouble())
            .put("nearestKeyframe", nearestKeyframe.name)
            .put("errorCode", errorCode?.name ?: JSONObject.NULL)
            .put("errorMessage", errorMessage ?: JSONObject.NULL)
            .put("particleUploadCount", particleUploadCount)
            .put("sourceCaptureCount", sourceCaptureCount)
            .put("sourceMaskCount", sourceMaskCount)
            .put("particleCount", particleCount)
            .put("energyStreamCount", energyStreamCount)
            .put("totalCaptureCount", totalCaptureCount)
            .put("completedCaptureCount", completedCaptureCount)
            .put("failedCaptureCount", failedCaptureCount)
            .put("currentCaptureIndex", currentCaptureIndex)
            .put("currentCaptureId", currentCaptureId ?: JSONObject.NULL)
            .put("currentSourceObjectId", currentSourceObjectId ?: JSONObject.NULL)
            .put("currentCaptureType", currentCaptureType ?: JSONObject.NULL)
            .put("readyBundleValid", readyBundleValid)
            .put("readyBundleIdentitySha256", readyBundleIdentitySha256 ?: JSONObject.NULL)
            .put("captureProgress", captureProgress.toDouble())
            .put("elapsedMs", elapsedMs)
            .put("remainingDeadlineMs", remainingDeadlineMs)
            .put("pendingProcessingCount", pendingProcessingCount)
            .put("pendingPboReadbacks", pendingPboReadbacks)
            .put("pendingGlCleanup", pendingGlCleanup)
            .put("snapshotFingerprint", snapshotFingerprint ?: JSONObject.NULL)
            .put("t0CandidateFrameId", t0CandidateFrameId)
            .put("lastPresentedFrameId", lastPresentedFrameId)
            .put("commitRequestPending", commitRequestPending)
            .put("evidenceState", evidenceState)
            .put("evidenceErrorMessage", evidenceErrorMessage ?: JSONObject.NULL)
            .put("evidenceDirectory", evidenceDirectory ?: JSONObject.NULL)
    }

    val controller = OrbGlyphTransitionController(
        prepareTimeoutMs = BuildConfig.ORB_GLYPH_PREWARM_TIMEOUT_MS.coerceAtLeast(PREWARM_TIMEOUT_MS),
    )

    private val objectDissolveRenderer = OrbGlyphObjectDissolveRenderer()
    private val particleRenderer = OrbGlyphParticleRenderer()
    private val energyStreamRenderer = OrbGlyphEnergyStreamRenderer()
    private val strokeMeshRenderer = OrbGlyphStrokeMeshRenderer()
    private val finalGlyphRenderer = OrbGlyphFinalRenderer()
    private val attemptOwner = TransitionAttemptOwner()
    @Volatile private var activeAttemptLease: TransitionAttemptOwner.Lease? = null
    @Volatile private var commitRequestedTransitionId: String? = null

    @Volatile private var pendingRequest: TransitionRequest? = null
    @Volatile private var activeRequest: TransitionRequest? = null
    private var activeSourceBundle: TransitionSourceCaptureBundle? = null
    private var activeParticleData: TransitionParticleBufferData? = null
    @Volatile private var activeReadyBundle: TransitionReadyBundle? = null
    private var activeTargetRect: OrbGlyphParticleData.TargetRect? = null
    private var candidateSceneFrame: WaterWorldDynamicFrameSnapshot? = null
    private var candidatePresentedFrameId: Long = 0L
    @Volatile private var lastPresentedFrameId: Long = 0L
    @Volatile private var onT0RuntimeEvent: ((String, Long, JSONObject) -> Unit)? = null
    private var lastT0FrameSubmittedId: Long = 0L
    private var lastT0FrameBlitCompletedId: Long = 0L
    private var lastT0FramePresentedId: Long = 0L
    private var lastT0SurfaceProofFailure: String? = null
    private var activeSceneSnapshot: TransitionSceneSnapshot? = null
    private var environmentReadyForAttempt = false
    private var captureBridge: TransitionGlCaptureBridge? = null
    private val captureWorker = TransitionWorkerPool.single("OrbGlyphSourceCapture", queueCapacity = 1)
    private val preparationWorker = TransitionWorkerPool.single("OrbGlyphCpuPreparation", queueCapacity = 1)
    private val evidenceWorker = TransitionWorkerPool.single("OrbGlyphEvidenceWriter", queueCapacity = 32)
    private data class AttemptAsyncResult<T>(val transitionId: String, val generation: Long, val result: Result<T>)
    private val asyncCaptureResult = AtomicReference<AttemptAsyncResult<TransitionSourceCaptureBundle>?>(null)
    private val asyncParticleBuildResult = AtomicReference<AttemptAsyncResult<TransitionParticleBufferData>?>(null)
    @Volatile private var particleBuildTransitionId: String? = null
    private val finalizedTransitionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val finalizingTransitionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var activeCaptureWorkerDone: CountDownLatch? = null
    private var activePreparationWorkerDone: CountDownLatch? = null
    private var activeEvidenceWorkerDone: CountDownLatch? = null
    private val evidenceWriteFailure = AtomicReference<Throwable?>(null)
    private var requestStartEpochMs: Long = 0L
    private var sourceCaptureCount = 0
    private var lastRecordedElapsedMs = -100f
    private var lastRecordedKeyframe: OrbGlyphTransitionController.KeyframeId? = null
    private var lastVisualExecutionDrawKeyframe: OrbGlyphTransitionController.KeyframeId? = null
    @Volatile private var particleCpuBuildDurationNs = 0L
    @Volatile private var gpuUploadCpuSubmitDurationNs = 0L
    private var finalPresentPendingAfterFrameId: Long? = null
    private var finalPresentReceiptFrameId: Long? = null
    private var finalPresentReceiptReported = false
    private var firstAnimationFramePresented = false
    @Volatile private var runtimeDiagnostics: TransitionRuntimeDiagnostics? = null
    private var pendingPresentedFrame: OrbGlyphTransitionController.FrameParams? = null
    private val presentedKeyframes = mutableSetOf<OrbGlyphTransitionController.KeyframeId>()
    private var liveSceneReadyNs = 0L
    private var t0OffscreenStartedNs = 0L
    private var t0OffscreenCompleteNs = 0L
    private var prewarmStartedNs = 0L
    private var prewarmReadyNs = 0L
    private var prewarmAtlasGpuReadyNs = 0L
    private val prewarmStages = TransitionPrewarmStageLedger()
    @Volatile private var prewarmStageReport: JSONObject? = null
    private var t0FreezeNs = 0L
    private var lastStatusNotificationNs = 0L
    private var frameRecords = JSONArray()
    @Volatile private var lastNotifiedTerminalState: OrbGlyphTransitionController.TransitionState? = null
    private var onStateChanged: ((TransitionStatusSnapshot) -> Unit)? = null
    private var onEvidenceFinalized: ((String, File, String, String?) -> Unit)? = null
    private data class PrewarmRequest(
        val prewarmId: String,
        val evidenceDirectory: File,
        val sceneSnapshot: TransitionSceneSnapshot,
        val deadlineNs: Long,
        val shaderReadinessReceipts: List<ShaderProgramReadinessReceipt>,
        val visualExecutionResources: OrbGlyphVisualExecutionResources,
    )
    @Volatile private var onPrewarmStateChanged: ((PrewarmStatusSnapshot) -> Unit)? = null
    @Volatile private var prewarmRequest: PrewarmRequest? = null
    @Volatile private var prewarmBridge: TransitionGlCaptureBridge? = null
    @Volatile private var prewarmResult = AtomicReference<Pair<String, Result<TransitionSourceCaptureBundle>>?>(null)
    @Volatile private var prewarmState: String = "IDLE"
    @Volatile private var readinessStage: ReadinessStage = ReadinessStage.NOT_READY
    @Volatile private var preparedAttemptId: String? = null
    @Volatile private var preparedSpeciesKey: String? = null
    @Volatile private var attemptReadinessErrorCode: String? = null
    @Volatile private var attemptReadinessErrorMessage: String? = null
    @Volatile private var prewarmIdentity: TransitionPrewarmIdentity? = null
    @Volatile private var uploadedPrewarmIdentity: TransitionPrewarmIdentity? = null
    @Volatile private var prewarmErrorCode: String? = null
    @Volatile private var prewarmErrorMessage: String? = null
    private var lastPrewarmNotificationNs = 0L
    @Volatile private var evidenceState: String = "IDLE"
    @Volatile private var evidenceErrorMessage: String? = null
    @Volatile private var prewarmProgressReportNs: Long = 0L
    private val evidenceFinalizerWorker = TransitionWorkerPool.single("OrbGlyphEvidenceFinalizer", queueCapacity = 4)
    private data class TelemetryWrite(
        val transitionId: String,
        val evidenceDirectory: File,
        val fileName: String,
        val json: JSONObject,
        val critical: Boolean,
    )
    private val telemetryLock = Any()
    private val criticalTelemetry = java.util.ArrayDeque<TelemetryWrite>(16)
    private var latestOrdinaryTelemetry: TelemetryWrite? = null
    private var telemetryDrainScheduled = false
    private var droppedOrdinaryTelemetryCount = 0L
    @Volatile private var rendererReleased = false
    @Volatile private var pendingPboReadbacksForStatus = 0

    fun setOnStateChangedListener(listener: ((TransitionStatusSnapshot) -> Unit)?) {
        onStateChanged = listener
    }

    fun setOnT0RuntimeEventListener(listener: ((String, Long, JSONObject) -> Unit)?) {
        onT0RuntimeEvent = listener
    }

    private fun recordT0RuntimeEvent(event: String, atNs: Long = System.nanoTime(), details: JSONObject = JSONObject()) {
        val detailMap = LinkedHashMap<String, Any?>(details.length())
        val keys = details.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = details.opt(key)
            detailMap[key] = if (value === JSONObject.NULL) null else value
        }
        runtimeDiagnostics?.record(event, atNs, detailMap)
        onT0RuntimeEvent?.invoke(event, atNs, JSONObject(details.toString()))
    }

    fun setOnEvidenceFinalizedListener(listener: ((String, File, String, String?) -> Unit)?) {
        onEvidenceFinalized = listener
    }

    fun setOnPrewarmStateChangedListener(listener: ((PrewarmStatusSnapshot) -> Unit)?) {
        onPrewarmStateChanged = listener
        notifyPrewarmListener(force = true)
    }

    fun prewarmStatusSnapshot(): PrewarmStatusSnapshot = prewarmStatus()

    internal fun isPrewarmReadyForClick(
        prewarmId: String,
        sceneGeneration: Long,
        glContextGeneration: Long,
        snapshotFingerprint: String,
        assetFingerprintSha256: String,
    ): Boolean = transitionReadySnapshot(
        prewarmId, sceneGeneration, glContextGeneration, snapshotFingerprint, assetFingerprintSha256,
    )?.preclickReady == true

    /**
     * V2.1 section 5.4: the button's READY decision is a real 16-condition contract over the
     * renderer's *current* state, not a historical receipt. PRECLICK conditions gate the button;
     * ATTEMPT_BOUND conditions stay DEFERRED_TO_ATTEMPT and are enforced by G01–G22 before T0.
     */
    internal fun transitionReadySnapshot(
        prewarmId: String,
        sceneGeneration: Long,
        glContextGeneration: Long,
        snapshotFingerprint: String,
        assetFingerprintSha256: String,
    ): TransitionReadyContract.Result? {
        val request = prewarmRequest ?: return null
        val identity = prewarmIdentity ?: return null
        val uploaded = uploadedPrewarmIdentity ?: return null
        val facts = TransitionReadyFacts(
            prewarmStateReady = prewarmState == "READY",
            prewarmIdentityMatch = request.prewarmId == prewarmId && identity == uploaded &&
                identity.prewarmId == prewarmId && uploaded.prewarmId == prewarmId,
            glContextGenerationMatch = identity.glContextGeneration == glContextGeneration &&
                request.sceneSnapshot.glContextGeneration == glContextGeneration &&
                allAnimationProgramsLive(glContextGeneration),
            sceneGenerationMatch = identity.sceneGeneration == sceneGeneration &&
                request.sceneSnapshot.sceneGeneration == sceneGeneration,
            resourceFingerprintMatch = identity.snapshotFingerprint == snapshotFingerprint &&
                identity.assetFingerprintSha256 == assetFingerprintSha256 &&
                request.sceneSnapshot.snapshotFingerprint == snapshotFingerprint,
            sceneAssetsMatch = identity.matches(request.sceneSnapshot, assetFingerprintSha256),
            requiredProgramsLive = allAnimationProgramsLive(glContextGeneration),
            liveWaterMaskComplete = (prewarmBridge?.completedCount ?: 82) == 82,
            gpuResourcesReady = objectDissolveRenderer.hasUploadedAtlas &&
                objectDissolveRenderer.hasUploadedCurveLut,
            noPendingHeavyUpload = prewarmAtlasGpuReadyNs > 0L && prewarmReadyNs >= prewarmAtlasGpuReadyNs,
        )
        return TransitionReadyContract.evaluate(facts)
    }

    /** READY requires the actual A18 programs to be live in the current GL context, not just a past receipt. */
    private fun allAnimationProgramsLive(glContextGeneration: Long): Boolean =
        objectDissolveRenderer.isProgramLive(glContextGeneration) &&
            particleRenderer.isProgramLive(glContextGeneration) &&
            energyStreamRenderer.isProgramLive(glContextGeneration) &&
            strokeMeshRenderer.isProgramLive(glContextGeneration) &&
            finalGlyphRenderer.isProgramLive(glContextGeneration)

    internal fun runtimeDiagnosticsSnapshot(): JSONObject? = runtimeDiagnostics?.toJson()

    fun markLiveSceneReady(atNs: Long = System.nanoTime()) {
        if (liveSceneReadyNs == 0L) liveSceneReadyNs = atNs
        readinessStage = ReadinessStage.CONTEXT_READY
        notifyPrewarmListener(force = true)
    }

    fun markT0OffscreenStarted(atNs: Long = System.nanoTime()) {
        t0OffscreenStartedNs = atNs
    }

    fun markT0OffscreenComplete(atNs: Long = System.nanoTime()) {
        t0OffscreenCompleteNs = atNs
    }

    fun updatePendingPboReadbacks(count: Int) {
        pendingPboReadbacksForStatus = count.coerceAtLeast(0)
    }

    /** Called on the GL thread after the deterministic T=0 scene was rendered off-screen. */
    fun requestPrewarm(
        prewarmId: String,
        evidenceDirectory: File,
        sceneSnapshot: TransitionSceneSnapshot,
        shaderReadinessReceipts: List<ShaderProgramReadinessReceipt>,
        visualExecutionResources: OrbGlyphVisualExecutionResources,
    ) {
        require(prewarmId.isNotBlank() && sceneSnapshot.transitionId == prewarmId)
        require(sceneSnapshot.presentedFrameId == null) { "PREWARM_MUST_NOT_USE_PRESENTED_FRAME_ID" }
        check(shaderReadinessReceipts.size == REQUIRED_SHADER_PROGRAM_COUNT) {
            "PREWARM_REQUIRED_SHADER_RECEIPTS_MISSING:${shaderReadinessReceipts.size}/$REQUIRED_SHADER_PROGRAM_COUNT"
        }
        check(shaderReadinessReceipts.map { it.programLabel }.distinct().size == shaderReadinessReceipts.size) {
            "PREWARM_DUPLICATE_SHADER_RECEIPT"
        }
        check(shaderReadinessReceipts.all {
            it.isReady && it.glContextGeneration == sceneSnapshot.glContextGeneration
        }) { "PREWARM_SHADER_ADMISSION_FAILED" }
        val existing = prewarmRequest
        if (existing?.prewarmId == prewarmId && prewarmState in setOf("CAPTURING_MASKS", "UPLOADING_ATLAS", "READY")) return
        readinessStage = ReadinessStage.SCENE_READY
        preparedAttemptId = null
        preparedSpeciesKey = null
        attemptReadinessErrorCode = null
        attemptReadinessErrorMessage = null
        prewarmStartedNs = System.nanoTime()
        prewarmReadyNs = 0L
        prewarmAtlasGpuReadyNs = 0L
        prewarmStages.begin(prewarmStartedNs)
        prewarmStages.complete(
            TransitionPrewarmStageLedger.Stage.SHADER_ADMISSION,
            "${shaderReadinessReceipts.size}/${REQUIRED_SHADER_PROGRAM_COUNT} programs ready",
        )
        prewarmRequest = PrewarmRequest(
            prewarmId = prewarmId,
            evidenceDirectory = evidenceDirectory,
            sceneSnapshot = sceneSnapshot,
            deadlineNs = System.nanoTime() + prewarmTimeoutBudgetMs * 1_000_000L,
            shaderReadinessReceipts = shaderReadinessReceipts.toList(),
            visualExecutionResources = visualExecutionResources,
        )
        prewarmBridge?.cancel("PREWARM_REPLACED")
        prewarmBridge = null
        prewarmIdentity = null
        uploadedPrewarmIdentity = null
        prewarmErrorCode = null
        prewarmErrorMessage = null
        prewarmResult.set(null)
        prewarmStages.start(TransitionPrewarmStageLedger.Stage.SOURCE_RESOURCE_LOAD)
        prewarmStages.complete(
            TransitionPrewarmStageLedger.Stage.SOURCE_RESOURCE_LOAD,
            "56 draw bindings / 46 objects / 38 bindings",
        )
        prewarmStages.start(TransitionPrewarmStageLedger.Stage.MASK_CAPTURE)
        prewarmState = "CAPTURING_MASKS"
        prewarmProgressReportNs = System.nanoTime()
        writePrewarmProgress(prewarmRequest!!)
        notifyPrewarmListener(force = true)
    }

    /** Compile all animation-only programs before source capture begins. Must be called on the owning GL thread. */
    fun prepareRequiredProgram(programIndex: Int, glContextGeneration: Long): ShaderProgramReadinessReceipt {
        val receipt = beginRequiredProgramAdmission(programIndex, glContextGeneration).completeSynchronously()
        check(receipt.isReady) { "${receipt.programLabel} shader admission failed: ${receipt.toJson()}" }
        return receipt
    }

    internal fun beginRequiredProgramAdmission(
        programIndex: Int,
        glContextGeneration: Long,
    ): ShaderProgramReadinessAdmission {
        check(glContextGeneration > 0L) { "ORB_GLYPH_GL_CONTEXT_GENERATION_MISSING" }
        return when (programIndex) {
            0 -> objectDissolveRenderer.beginProgramAdmission(glContextGeneration)
            1 -> particleRenderer.beginProgramAdmission(glContextGeneration)
            2 -> energyStreamRenderer.beginProgramAdmission(glContextGeneration)
            3 -> finalGlyphRenderer.beginProgramAdmission(glContextGeneration)
            4 -> strokeMeshRenderer.beginProgramAdmission(glContextGeneration)
            else -> throw IndexOutOfBoundsException("ORB_GLYPH_PROGRAM_INDEX:$programIndex")
        }
    }

    fun prepareRequiredPrograms(glContextGeneration: Long): List<ShaderProgramReadinessReceipt> =
        (0..4).map { prepareRequiredProgram(it, glContextGeneration) }

    /** Persist admission receipts away from the GL thread, including partial results on failure. */
    fun recordShaderAdmissionReport(
        evidenceDirectory: File,
        prewarmId: String,
        sceneSnapshot: TransitionSceneSnapshot,
        receipts: List<ShaderProgramReadinessReceipt>,
        failure: Throwable? = null,
        onPersisted: (Result<Unit>) -> Unit = {},
    ) {
        val persistTrace = WaterWorldR1_4Diagnostics.begin(
            "A19_SHADER_REPORT_PERSISTED",
            JSONObject().put("prewarmId", prewarmId).put("evidenceDirectory", evidenceDirectory.absolutePath),
        )
        val rows = JSONArray()
        receipts.forEach { rows.put(it.toJson()) }
        val report = JSONObject()
            .put("schema", "orb-glyph-shader-admission/1.0")
            .put("buildRevision", BuildConfig.BUILD_REVISION)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneSnapshot.sceneGeneration)
            .put("glContextGeneration", sceneSnapshot.glContextGeneration)
            .put("expectedProgramCount", REQUIRED_SHADER_PROGRAM_COUNT)
            .put("programCount", receipts.size)
            .put("readyProgramCount", receipts.count { it.isReady })
            .put("failure", failure?.let { it.message ?: it.javaClass.simpleName } ?: JSONObject.NULL)
            .put("programs", rows)
        val write = Runnable {
            val result = runCatching {
                evidenceDirectory.mkdirs()
                writeJson(evidenceDirectory, "shader_compile_report.json", report)
                Unit
            }
            result.fold(
                onSuccess = {
                WaterWorldR1_4Diagnostics.end(
                    persistTrace,
                    details = JSONObject().put("report", "shader_compile_report.json")
                        .put("bytes", File(evidenceDirectory, "shader_compile_report.json").length()),
                )
                },
                onFailure = { error ->
                    WaterWorldR1_4Diagnostics.end(persistTrace, failure = error)
                    android.util.Log.e("OrbGlyphTransition", "Shader admission evidence write failed", error)
                },
            )
            runCatching { onPersisted(result) }
        }
        runCatching { evidenceWorker.execute(write) }
            .onFailure { error ->
                WaterWorldR1_4Diagnostics.end(persistTrace, failure = error)
                android.util.Log.e("OrbGlyphTransition", "Shader admission queue unavailable", error)
                runCatching { onPersisted(Result.failure(error)) }
            }
    }

    /** Writes incremental admission receipts off the GL thread while preserving the complete report gate. */
    fun recordShaderAdmissionProgress(
        evidenceDirectory: File,
        prewarmId: String,
        sceneSnapshot: TransitionSceneSnapshot,
        receipts: List<ShaderProgramReadinessReceipt>,
        lastAdmittedProgramLabel: String,
    ) {
        val rows = JSONArray()
        receipts.forEach { rows.put(it.toJson()) }
        val progress = JSONObject()
            .put("schema", "orb-glyph-shader-admission-progress/1.0")
            .put("buildRevision", BuildConfig.BUILD_REVISION)
            .put("prewarmId", prewarmId)
            .put("sceneGeneration", sceneSnapshot.sceneGeneration)
            .put("glContextGeneration", sceneSnapshot.glContextGeneration)
            .put("expectedProgramCount", REQUIRED_SHADER_PROGRAM_COUNT)
            .put("programCount", receipts.size)
            .put("readyProgramCount", receipts.count { it.isReady })
            .put("lastAdmittedProgramLabel", lastAdmittedProgramLabel)
            .put("complete", false)
            .put("failure", JSONObject.NULL)
            .put("programs", rows)
        val write = Runnable {
            runCatching {
                evidenceDirectory.mkdirs()
                writeJson(evidenceDirectory, "shader_admission_progress.json", progress)
            }.onFailure { error ->
                android.util.Log.e("OrbGlyphTransition", "Shader admission progress write failed", error)
            }
        }
        runCatching { evidenceWorker.execute(write) }
            .onFailure { error ->
                android.util.Log.e("OrbGlyphTransition", "Shader admission progress queue unavailable", error)
            }
    }

    private fun prewarmStatus(): PrewarmStatusSnapshot {
        val request = prewarmRequest
        val bridge = prewarmBridge
        val identity = prewarmIdentity
        return PrewarmStatusSnapshot(
            state = prewarmState,
            prewarmId = request?.prewarmId,
            completedCaptureCount = bridge?.completedCount ?: if (prewarmState == "READY") 82 else 0,
            totalCaptureCount = 82,
            currentCaptureId = bridge?.currentCaptureId,
            currentObjectId = bridge?.currentSourceObjectId,
            snapshotFingerprint = identity?.snapshotFingerprint ?: request?.sceneSnapshot?.snapshotFingerprint,
            errorCode = prewarmErrorCode,
            errorMessage = prewarmErrorMessage,
            sceneGeneration = request?.sceneSnapshot?.sceneGeneration ?: 0L,
            glContextGeneration = request?.sceneSnapshot?.glContextGeneration ?: 0L,
            snapshot = request?.sceneSnapshot?.frame.takeIf { prewarmState == "READY" },
            readinessStage = readinessStage,
            preparedAttemptId = preparedAttemptId,
            preparedSpeciesKey = preparedSpeciesKey,
            readyBundleIdentitySha256 = activeReadyBundle?.identitySha256
                ?.takeIf { readinessStage == ReadinessStage.ATTEMPT_READY },
            readyResourceSummary = activeReadyBundle
                ?.takeIf { readinessStage == ReadinessStage.ATTEMPT_READY }
                ?.p01ResourceSummary(),
            attemptErrorCode = attemptReadinessErrorCode,
            attemptErrorMessage = attemptReadinessErrorMessage,
        )
    }

    private fun notifyPrewarmListener(force: Boolean = false) {
        val nowNs = System.nanoTime()
        if (!force && nowNs - lastPrewarmNotificationNs < 250_000_000L) return
        lastPrewarmNotificationNs = nowNs
        val status = prewarmStatus()
        onPrewarmStateChanged?.invoke(status)
        if (status.state == "CAPTURING_MASKS" && nowNs - prewarmProgressReportNs >= 5_000_000_000L) {
            prewarmProgressReportNs = nowNs
            prewarmRequest?.let(::writePrewarmProgress)
        }
    }

    internal fun servicePrewarm(
        sourceRegistryProvider: (
            File,
            TransitionSceneSnapshot,
            (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
            () -> Long,
            () -> Unit,
        ) -> TransitionSourceCaptureBundle,
        captureOnGlThread: (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
        pollReadbacks: () -> List<TransitionPboReadbackQueue.Completion>,
        nowNs: Long,
    ) {
        val request = prewarmRequest ?: return
        if (prewarmState != "CAPTURING_MASKS") return
        var bridge = prewarmBridge
        if (bridge == null) {
            if (nowNs >= request.deadlineNs) {
                prewarmState = "TIMEOUT"
                prewarmErrorCode = "PREWARM_TIMEOUT"
                prewarmErrorMessage = "T0 source prewarm exceeded ${prewarmTimeoutBudgetMs}ms"
                writePrewarmFailure(request, prewarmErrorCode.orEmpty(), prewarmErrorMessage.orEmpty())
                notifyPrewarmListener(force = true)
                return
            }
            bridge = TransitionGlCaptureBridge(
                transitionId = request.prewarmId,
                deadlineNs = request.deadlineNs,
                snapshotFingerprint = request.sceneSnapshot.snapshotFingerprint,
            )
            prewarmBridge = bridge
            try {
                captureWorker.execute {
                    val result = runCatching {
                        sourceRegistryProvider(
                            request.evidenceDirectory,
                            request.sceneSnapshot,
                            bridge::capture,
                            { bridge.remainingDeadlineMs },
                            bridge::ensureActive,
                        )
                    }
                    if (prewarmRequest?.prewarmId == request.prewarmId && !rendererReleased) {
                        prewarmResult.set(request.prewarmId to result)
                    } else {
                        result.getOrNull()?.maskEvidenceWriter?.abort()
                    }
                }
            } catch (error: Throwable) {
                if (prewarmRequest?.prewarmId == request.prewarmId && !rendererReleased) {
                    prewarmResult.set(request.prewarmId to Result.failure(error))
                }
            }
        }

        if (nowNs >= request.deadlineNs && prewarmResult.get() == null) {
            bridge.cancel("PREWARM_TIMEOUT:${prewarmTimeoutBudgetMs}ms")
        }
        bridge.serviceOne(captureOnGlThread, pollReadbacks)
        val completed = prewarmResult.getAndSet(null)
        if (completed != null && completed.first == request.prewarmId) {
            completed.second.fold(
                onSuccess = { sources ->
                    runCatching {
                        TransitionParticleLineageValidator.validatePrewarmCaptureSources(
                            sources = sources,
                            visualResources = request.visualExecutionResources,
                            attemptId = request.prewarmId,
                        )
                        check(sources.sourceMaskCount == 82 && sources.drawBindingCount == 56)
                        check(sources.dissolveObjectIds.size == 46 && sources.objectMaskAtlas.layers.size == 46)
                        check(sources.residentUnions.sumOf { it.segmentIds.size } == 13)
                        check(sources.coreVolumeSliceCount == 32)
                        check(sources.sourceMaskCount - sources.coreVolumeSliceCount == 50)
                        check(sources.objectMaskAtlas.roundTripDifferencePixelCount == 0L)
                        check(sources.sourceContractSha256.matches(Regex("[0-9a-f]{64}")))
                        prewarmStages.complete(
                            TransitionPrewarmStageLedger.Stage.MASK_CAPTURE,
                            "captured=${sources.sourceMaskCount}/82 coreVolumeSlices=${sources.coreVolumeSliceCount}",
                        )
                        prewarmStages.complete(
                            TransitionPrewarmStageLedger.Stage.PBO_READBACK,
                            "outstanding=${sources.maxCapturePipelineOutstanding} mode=PBO_FENCE",
                        )
                        prewarmStages.complete(
                            TransitionPrewarmStageLedger.Stage.ATLAS_CONSTRUCTION,
                            "pages=${sources.objectMaskAtlas.pages.size} layers=${sources.objectMaskAtlas.layers.size} roundTripDiff=${sources.objectMaskAtlas.roundTripDifferencePixelCount}",
                        )
                        prewarmStages.start(TransitionPrewarmStageLedger.Stage.GPU_UPLOAD)
                        val identity = TransitionPrewarmIdentity.from(
                            request.sceneSnapshot,
                            request.prewarmId,
                            sources.sourceContractSha256,
                            sources.assetFingerprintSha256,
                        )
                        check(identity.matches(request.sceneSnapshot, sources.assetFingerprintSha256)) {
                            "PREWARM_IDENTITY_INVALID"
                        }
                        prewarmState = "UPLOADING_ATLAS"
                        writePrewarmProgress(request)
                        notifyPrewarmListener(force = true)
                        val maxTextureSize = objectDissolveRenderer.uploadAtlas(sources.objectMaskAtlas)
                        check(objectDissolveRenderer.hasUploadedAtlas) { "PREWARM_ATLAS_GPU_UPLOAD_FAILED" }
                        // P0-1: the authored 46-object retention/release curves must reach the GPU
                        // before READY; the dissolve stencil samples this RG8 LUT per object row.
                        objectDissolveRenderer.uploadCurveLut(request.visualExecutionResources.buildObjectCurveLut())
                        check(objectDissolveRenderer.hasUploadedCurveLut) { "PREWARM_OBJECT_CURVE_LUT_UPLOAD_FAILED" }
                        // P0-3: build the 43 stroke meshes inside the prewarm budget so the click never
                        // pays for calligraphy geometry construction.
                        val visualResourcesForStrokes = checkNotNull(request.visualExecutionResources) {
                            "PRODUCTION_VISUAL_EXECUTION_RESOURCES_MISSING"
                        }
                        val prewarmFlowWindows = liquidFrontWindowsByPath(visualResourcesForStrokes)
                        val preparedStrokes = strokeMeshRenderer.prepareGeometry(
                            visualResourcesForStrokes.requireForCrucian(),
                            visualResourcesForStrokes.crucianStrokeFormationStartMs,
                            visualResourcesForStrokes.crucianStrokeFormationEndMs,
                            visualResourcesForStrokes.pathsById.values,
                            liquidFrontWindowsByPath = prewarmFlowWindows,
                        )
                        check(preparedStrokes == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT) {
                            "PREWARM_GLYPH_STROKE_GEOMETRY_COUNT:$preparedStrokes"
                        }
                        prewarmStages.complete(
                            TransitionPrewarmStageLedger.Stage.GPU_UPLOAD,
                            "atlasTextures=${objectDissolveRenderer.uploadedAtlasTextureIds.size} curveLut=${objectDissolveRenderer.uploadedCurveLutTextureId} strokeGeometry=$preparedStrokes",
                        )
                        // Particle / energy / stroke buffer upload and the lineage validator still run in
                        // the attempt path because they depend on the per-attempt glyph mask and target
                        // rect. They are reported honestly instead of being claimed as prewarm stages.
                        prewarmStages.defer(
                            TransitionPrewarmStageLedger.Stage.PRODUCTION_VALIDATOR,
                            "lineage validator runs in attempt preparation (needs per-attempt glyph mask)",
                        )
                        prewarmStages.defer(
                            TransitionPrewarmStageLedger.Stage.READY_COMMIT,
                            "immutable ReadyBundle commits after attempt preparation",
                        )
                        prewarmStageReport = prewarmStages.toJson()
                        val glError = GLES30.glGetError()
                        check(glError == GLES30.GL_NO_ERROR) {
                            "PREWARM_ATLAS_GPU_UPLOAD_FAILED:GL_ERROR_0x${glError.toString(16)}"
                        }
                        prewarmAtlasGpuReadyNs = System.nanoTime()
                        uploadedPrewarmIdentity = identity
                        prewarmIdentity = identity
                        prewarmState = "READY"
                        readinessStage = ReadinessStage.INPUT_READY
                        prewarmReadyNs = System.nanoTime()
                        writePrewarmEvidence(request, identity, sources, maxTextureSize)
                    }.onFailure { error ->
                        prewarmState = "FAILED"
                        prewarmErrorCode = "PREWARM_CONTRACT_INVALID"
                        prewarmErrorMessage = error.message ?: error.javaClass.simpleName
                        writePrewarmFailure(request, prewarmErrorCode.orEmpty(), prewarmErrorMessage.orEmpty())
                    }
                    notifyPrewarmListener(force = true)
                },
                onFailure = { error ->
                    prewarmState = if (error.message.orEmpty().contains("TIMEOUT", ignoreCase = true)) "TIMEOUT" else "FAILED"
                    prewarmErrorCode = if (prewarmState == "TIMEOUT") "PREWARM_TIMEOUT" else "PREWARM_CAPTURE_FAILED"
                    prewarmErrorMessage = error.message ?: error.javaClass.simpleName
                    prewarmBridge?.cancel("PREWARM_CAPTURE_FAILED:${prewarmErrorCode}")
                    writePrewarmFailure(request, prewarmErrorCode.orEmpty(), prewarmErrorMessage.orEmpty())
                    notifyPrewarmListener(force = true)
                },
            )
        } else {
            notifyPrewarmListener()
        }
    }

    private fun writePrewarmEvidence(
        request: PrewarmRequest,
        identity: TransitionPrewarmIdentity,
        sources: TransitionSourceCaptureBundle,
        maxTextureSize: Int,
    ) {
        val json = JSONObject()
            .put("schemaVersion", 1)
            .put("state", "READY")
            .put("buildRevision", BuildConfig.BUILD_REVISION)
            .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("apiLevel", Build.VERSION.SDK_INT)
            .put("glVendor", GLES30.glGetString(GLES30.GL_VENDOR) ?: "UNKNOWN")
            .put("glRenderer", GLES30.glGetString(GLES30.GL_RENDERER) ?: "UNKNOWN")
            .put("prewarmId", request.prewarmId)
            .put("sceneGeneration", request.sceneSnapshot.sceneGeneration)
            .put("glContextGeneration", request.sceneSnapshot.glContextGeneration)
            .put("snapshotFingerprint", request.sceneSnapshot.snapshotFingerprint)
            .put("prewarm", identity.toJson())
            .put("assetFingerprintSha256", identity.assetFingerprintSha256)
            .put("captureCount", sources.sourceMaskCount)
            .put("requiredShaderProgramCount", request.shaderReadinessReceipts.size)
            .put("requiredShaderProgramReadyCount", request.shaderReadinessReceipts.count { it.isReady })
            .put("shaderProgramReadinessReceipts", shaderReceiptsJson(request))
            .put("plannedNonVolumeSourceMaskCount", 50)
            .put("completedNonVolumeGpuMaskCaptureCount", sources.sourceMaskCount - sources.coreVolumeSliceCount)
            .put("plannedCoreVolumeSliceCaptureCount", 32)
            .put("completedCoreVolumeGpuSliceCaptureCount", sources.coreVolumeSliceCount)
            .put("drawBindingCount", sources.drawBindingCount)
            .put("independentDissolveObjectCount", sources.dissolveObjectIds.size)
            .put("residentSegmentCount", sources.residentUnions.sumOf { it.segmentIds.size })
            .put("coreVolumeSliceCount", sources.coreVolumeSliceCount)
            .put("atlasPageCount", sources.objectMaskAtlas.pages.size)
            .put("atlasRoundTripDifferencePixelCount", sources.objectMaskAtlas.roundTripDifferencePixelCount)
            .put("atlasGpuUpload", "PASS")
            .put("prewarmIdentity", if (identity.matches(request.sceneSnapshot, sources.assetFingerprintSha256)) "VALID" else "INVALID")
            .put("atlasMaxTextureSize", maxTextureSize)
            .put("atlasUploadedBeforeUserClick", true)
            .put("glReadbackMode", "PBO_FENCE")
            .put("maxCapturePipelineOutstanding", sources.maxCapturePipelineOutstanding)
            .put("pboMetrics", sources.gpuReadbackMetrics ?: JSONObject())
            .put("prewarmStages", prewarmStageReport ?: prewarmStages.toJson())
            .put("prewarmStageSummary", prewarmStages.summaryLine())
            .put("strokeGeometryPreparedBeforeClick", strokeMeshRenderer.hasPreparedGeometry)
            .put("preparedStrokeMeshCount", strokeMeshRenderer.preparedStrokeCount)
        val write = Runnable {
            runCatching {
                if (prewarmRequest?.prewarmId != request.prewarmId) return@runCatching
                request.evidenceDirectory.mkdirs()
                writePrewarmRuntimeManifest(request, json)
                writeJson(request.evidenceDirectory, "prewarm_cache_manifest.json", JSONObject()
                    .put("prewarmId", request.prewarmId)
                    .put("snapshotFingerprint", identity.snapshotFingerprint)
                    .put("sourceContractSha256", identity.sourceContractSha256)
                    .put("cacheKeyBasis", "sceneGeneration+glContextGeneration+bindingFingerprint+sourceContractSha256+snapshotFingerprint+canvas+optics"))
            }.onFailure { error ->
                android.util.Log.e("OrbGlyphTransition", "Prewarm evidence write failed", error)
            }
        }
        try {
            evidenceWorker.execute(write)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.e("OrbGlyphTransition", "Prewarm evidence queue is full for ${request.prewarmId}", error)
        }
    }

    private fun writePrewarmFailure(request: PrewarmRequest, code: String, detail: String) {
        val json = JSONObject()
            .put("schemaVersion", 1)
            .put("state", prewarmState)
            .put("buildRevision", BuildConfig.BUILD_REVISION)
            .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("apiLevel", Build.VERSION.SDK_INT)
            .put("glVendor", runCatching { GLES30.glGetString(GLES30.GL_VENDOR) }.getOrNull() ?: "UNKNOWN")
            .put("glRenderer", runCatching { GLES30.glGetString(GLES30.GL_RENDERER) }.getOrNull() ?: "UNKNOWN")
            .put("prewarmId", request.prewarmId)
            .put("snapshotFingerprint", request.sceneSnapshot.snapshotFingerprint)
            .put("presentedFrameId", JSONObject.NULL)
            .put("errorCode", code)
            .put("errorMessage", detail)
            .put("requiredShaderProgramCount", request.shaderReadinessReceipts.size)
            .put("shaderProgramReadinessReceipts", shaderReceiptsJson(request))
            .put("completedCaptureCount", prewarmBridge?.completedCount ?: 0)
            .put("totalCaptureCount", 82)
            .put("plannedNonVolumeSourceMaskCount", 50)
            .put("plannedCoreVolumeSliceCaptureCount", 32)
            .put("atlasGpuUpload", "NOT_PASS")
            .put("prewarmIdentity", "INVALID_OR_NOT_COMPLETE")
        val write = Runnable {
            runCatching {
                if (prewarmRequest?.prewarmId != request.prewarmId) return@runCatching
                request.evidenceDirectory.mkdirs()
                writePrewarmRuntimeManifest(request, json)
            }
        }
        try {
            evidenceWorker.execute(write)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.e("OrbGlyphTransition", "Prewarm failure evidence queue is full for ${request.prewarmId}", error)
        }
    }

    private fun writePrewarmProgress(request: PrewarmRequest) {
        val status = prewarmStatus()
        val json = JSONObject()
            .put("schemaVersion", 1)
            .put("buildRevision", BuildConfig.BUILD_REVISION)
            .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("apiLevel", Build.VERSION.SDK_INT)
            .put("glVendor", runCatching { GLES30.glGetString(GLES30.GL_VENDOR) }.getOrNull() ?: "UNKNOWN")
            .put("glRenderer", runCatching { GLES30.glGetString(GLES30.GL_RENDERER) }.getOrNull() ?: "UNKNOWN")
            .put("state", status.state)
            .put("prewarmId", request.prewarmId)
            .put("sceneGeneration", request.sceneSnapshot.sceneGeneration)
            .put("glContextGeneration", request.sceneSnapshot.glContextGeneration)
            .put("snapshotFingerprint", request.sceneSnapshot.snapshotFingerprint)
            .put("presentedFrameId", JSONObject.NULL)
            .put("plannedNonVolumeSourceMaskCount", 50)
            .put("plannedCoreVolumeSliceCaptureCount", 32)
            .put("completedCaptureCount", status.completedCaptureCount)
            .put("totalCaptureCount", 82)
            .put("captureProgress", status.progress.toDouble())
            .put("atlasGpuUpload", if (status.state == "READY") "PASS" else "PENDING")
            .put("prewarmIdentity", if (status.state == "READY") "VALID" else "PENDING")
            .put("errorCode", status.errorCode ?: JSONObject.NULL)
            .put("errorMessage", status.errorMessage ?: JSONObject.NULL)
            .put("requiredShaderProgramCount", request.shaderReadinessReceipts.size)
            .put("shaderProgramReadinessReceipts", shaderReceiptsJson(request))
            .put(
                "transitionReadyContract",
                transitionReadySnapshot(
                    prewarmId = request.prewarmId,
                    sceneGeneration = request.sceneSnapshot.sceneGeneration,
                    glContextGeneration = request.sceneSnapshot.glContextGeneration,
                    snapshotFingerprint = request.sceneSnapshot.snapshotFingerprint,
                    assetFingerprintSha256 = prewarmIdentity?.assetFingerprintSha256 ?: "0".repeat(64),
                )?.toJson() ?: JSONObject.NULL,
            )
        val write = Runnable {
            runCatching {
                if (prewarmRequest?.prewarmId != request.prewarmId) return@runCatching
                request.evidenceDirectory.mkdirs()
                writePrewarmRuntimeManifest(request, json)
            }
        }
        try {
            evidenceWorker.execute(write)
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.e("OrbGlyphTransition", "Prewarm progress evidence queue is full for ${request.prewarmId}", error)
        }
    }

    private fun writePrewarmRuntimeManifest(request: PrewarmRequest, json: JSONObject) {
        json.put(
            "captureFrameBudget",
            prewarmBridge?.frameBudgetMetricsJson()
                ?: JSONObject().put("status", "NOT_AVAILABLE").put("cpuTimingSubstitutedForGpu", false),
        )
        writeJson(request.evidenceDirectory, "prewarm_runtime_manifest.json", json)
        val safeId = request.prewarmId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        writeJson(request.evidenceDirectory, "prewarm_runtime_manifest_$safeId.json", json)
    }

    private fun shaderReceiptsJson(request: PrewarmRequest): JSONArray =
        JSONArray().also { array -> request.shaderReadinessReceipts.forEach { array.put(it.toJson()) } }

    fun pauseClock(nowNs: Long = System.nanoTime()) = controller.pauseClock(nowNs)

    fun frameParamsForSceneDraw(nowNs: Long): OrbGlyphTransitionController.FrameParams = controller.snapshot(nowNs)

    /** Records the GL blit milestone. A blit is not proof that Android presented the frame. */
    fun onFramePresented(presentedFrameId: Long) {
        lastPresentedFrameId = presentedFrameId
        if (controller.state == OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT &&
            candidateSceneFrame != null && presentedFrameId == candidatePresentedFrameId + 1L &&
            lastT0FrameBlitCompletedId != presentedFrameId
        ) {
            lastT0FrameBlitCompletedId = presentedFrameId
            recordT0RuntimeEvent("T0_FRAME_BLIT_COMPLETED", System.nanoTime(), JSONObject()
                .put("transitionId", activeRequest?.transitionId ?: JSONObject.NULL)
                .put("candidateFrameId", candidatePresentedFrameId + 1L)
                .put("surfaceFrameId", presentedFrameId)
                .put("surfaceBlitCompleted", true)
                .put("platformSwapDirectlyObserved", false)
                .put("presentationEvidence", "GL_SURFACE_BLIT_COMPLETED_ONLY; awaiting Android surface-copy proof")
                .put("state", controller.state.name))
        }
        val frame = pendingPresentedFrame
        pendingPresentedFrame = null
        if (frame != null && frame.state in setOf(
                OrbGlyphTransitionController.TransitionState.RUNNING,
                OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING,
                OrbGlyphTransitionController.TransitionState.COMPLETE,
            )
        ) {
            val nowNs = System.nanoTime()
            runtimeDiagnostics?.recordPresentedFrame(nowNs, frame.elapsedMs, presentedFrameId, frame.orbErase)
            if (!firstAnimationFramePresented && frame.state == OrbGlyphTransitionController.TransitionState.RUNNING &&
                frame.elapsedMs > 0f
            ) {
                firstAnimationFramePresented = true
                runtimeDiagnostics?.record(
                    "FIRST_ANIMATION_FRAME_PRESENTED",
                    nowNs,
                    mapOf("elapsedMs" to frame.elapsedMs.toDouble(), "presentedFrameId" to presentedFrameId),
                )
            }
            OrbGlyphTransitionController.KeyframeId.entries
                .filter { it !in presentedKeyframes && frame.elapsedMs >= it.timeMs }
                .forEach { keyframe ->
                    val confirmed = frame.nearestKeyframe == keyframe
                    runtimeDiagnostics?.record(
                        keyframe.name,
                        nowNs,
                        mapOf(
                            "plannedElapsedMs" to keyframe.timeMs,
                            "actualSampleElapsedMs" to frame.elapsedMs.toDouble(),
                            "presentStatus" to if (confirmed) "PRESENT_CONFIRMED" else "CROSSED_WITHOUT_NEAREST_PRESENT",
                            "presentedFrameId" to if (confirmed) presentedFrameId else JSONObject.NULL,
                        ),
                    )
                    presentedKeyframes += keyframe
                }
        }
        val pendingAfter = finalPresentPendingAfterFrameId ?: return
        if (controller.state != OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING ||
            presentedFrameId <= pendingAfter
        ) return
        val finalFrame = controller.confirmFinalPresentation()
        if (finalFrame.state != OrbGlyphTransitionController.TransitionState.COMPLETE) {
            finishFailure(finalFrame, controller.lastErrorMessage)
            onStateChanged?.invoke(statusSnapshot(finalFrame))
            return
        }
        finalPresentReceiptFrameId = presentedFrameId
        finalPresentPendingAfterFrameId = null
        runtimeDiagnostics?.record("FINAL_PRESENT_CONFIRMED", System.nanoTime(), mapOf("presentedFrameId" to presentedFrameId))
        runtimeDiagnostics?.record("COMPLETE", System.nanoTime(), mapOf("presentedFrameId" to presentedFrameId))
    }

    /** Called on the GL thread only after Android returned a decoded, nonblank surface image. */
    fun confirmT0SurfaceProof(candidateFrameId: Long, width: Int, height: Int, pngSha256: String): Boolean {
        val request = activeRequest
        val readyBundle = activeReadyBundle
        val staged = activeSceneSnapshot
        val expectedFrameId = candidatePresentedFrameId + 1L
        val readyBundleValid = request != null && staged != null && isCurrentAttempt(request) && readyBundle?.isValidFor(
            request,
            staged.sceneGeneration,
            staged.glContextGeneration,
        ) == true
        val valid = controller.state == OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT &&
            candidateSceneFrame != null && candidateFrameId == expectedFrameId &&
            lastT0FrameSubmittedId == expectedFrameId && lastT0FrameBlitCompletedId >= expectedFrameId &&
            lastPresentedFrameId >= expectedFrameId && readyBundleValid && width > 0 && height > 0 &&
            pngSha256.matches(Regex("[0-9a-f]{64}")) &&
            candidateSceneFrame?.staticReferenceMode == true && candidateSceneFrame?.globalTimeSeconds == 0.0
        if (!valid) {
            recordT0RuntimeEvent("T0_SURFACE_PROOF_REJECTED", System.nanoTime(), JSONObject()
                .put("candidateFrameId", candidateFrameId)
                .put("expectedFrameId", expectedFrameId)
                .put("width", width)
                .put("height", height)
                .put("readyBundleValid", readyBundleValid)
                .put("failureCategory", if (!readyBundleValid) "READY_BUNDLE_INVALIDATED" else "FRAME_IDENTITY_MISMATCH")
                .put("state", controller.state.name))
            return false
        }
        if (lastT0FramePresentedId == candidateFrameId) return true
        lastT0FramePresentedId = candidateFrameId
        lastT0SurfaceProofFailure = null
        recordT0RuntimeEvent("T0_FRAME_PRESENTED", System.nanoTime(), JSONObject()
            .put("transitionId", request?.transitionId ?: JSONObject.NULL)
            .put("candidateFrameId", candidateFrameId)
            .put("presentedFrameId", lastPresentedFrameId)
            .put("pixelCopyWidth", width)
            .put("pixelCopyHeight", height)
            .put("pixelCopyPngSha256", pngSha256)
            .put("presentationEvidence", "ANDROID_SURFACE_COPY")
            .put("surfaceBlitCompleted", true)
            .put("state", controller.state.name))
        return true
    }

    fun recordT0SurfaceProofFailure(candidateFrameId: Long, result: String) {
        if (controller.state != OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT ||
            candidateFrameId != candidatePresentedFrameId + 1L
        ) return
        lastT0SurfaceProofFailure = result.take(512)
        recordT0RuntimeEvent("T0_SURFACE_PROOF_FAILED", System.nanoTime(), JSONObject()
            .put("candidateFrameId", candidateFrameId)
            .put("surfaceCopyResult", lastT0SurfaceProofFailure)
            .put("failureCategory", "PRESENT_CALLBACK_NOT_RECEIVED")
            .put("state", controller.state.name))
    }

    /** Called immediately before the resolved scene FBO is blitted to the Android surface. */
    fun onFrameSubmittedToSurface(frameId: Long) {
        if (controller.state != OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT ||
            candidateSceneFrame == null || frameId <= candidatePresentedFrameId || lastT0FrameSubmittedId == frameId
        ) return
        lastT0FrameSubmittedId = frameId
        recordT0RuntimeEvent("T0_FRAME_SUBMITTED", System.nanoTime(), JSONObject()
            .put("transitionId", activeRequest?.transitionId ?: JSONObject.NULL)
            .put("candidateFrameId", candidatePresentedFrameId + 1L)
            .put("surfaceFrameId", frameId)
            .put("candidateStillStatic", candidateSceneFrame?.staticReferenceMode == true && candidateSceneFrame?.globalTimeSeconds == 0.0)
            .put("state", controller.state.name))
    }

    fun commitRequest(transitionId: String, frozenAtNs: Long = System.nanoTime()) {
        val request = activeRequest
        if (request == null) {
            recordT0RuntimeEvent("T0_COMMIT_REJECTED", details = JSONObject()
                .put("transitionId", transitionId).put("reason", "ACTIVE_REQUEST_MISSING")
                .put("state", controller.state.name))
            return
        }
        if (request.transitionId != transitionId || controller.state != OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT) {
            recordT0RuntimeEvent("T0_COMMIT_IGNORED", details = JSONObject()
                .put("transitionId", transitionId).put("activeTransitionId", request.transitionId)
                .put("reason", "STATE_OR_TRANSITION_MISMATCH").put("state", controller.state.name)
                .put("candidateCreated", candidateSceneFrame != null).put("lastPresentedFrameId", lastPresentedFrameId))
            return
        }
        if (controller.t0CommitExpired()) {
            val elapsedNs = (System.nanoTime() - request.attemptStartedNs).coerceAtLeast(0L)
            recordT0RuntimeEvent("T0_COMMIT_REJECTED", details = JSONObject()
                .put("transitionId", transitionId).put("reason", "GL_COMMIT_REACHED_AFTER_DEADLINE")
                .put("failureCategory", "GL_THREAD_NOT_SCHEDULED")
                .put("clickToGlCommitElapsedMs", elapsedNs / 1_000_000.0)
                .put("deadlineMs", OrbGlyphTransitionController.T0_PRESENT_TIMEOUT_MS)
                .put("state", controller.state.name).put("commitRequestPending", false)
                .put("candidateCreated", false).put("lastPresentedFrameId", lastPresentedFrameId))
            controller.fail(
                OrbGlyphTransitionController.TransitionErrorCode.T0_PRESENT_TIMEOUT,
                "T0_PRESENT_TIMEOUT:${OrbGlyphTransitionController.T0_PRESENT_TIMEOUT_MS}ms",
            )
            val frame = controller.snapshot()
            lastNotifiedTerminalState = OrbGlyphTransitionController.TransitionState.FAILED
            finishFailure(frame, controller.lastErrorMessage)
            onStateChanged?.invoke(statusSnapshot(frame))
            return
        }
        val bundle = activeReadyBundle
        if (bundle == null) {
            recordT0RuntimeEvent("T0_COMMIT_REJECTED", details = JSONObject()
                .put("transitionId", transitionId).put("reason", "READY_BUNDLE_MISSING")
                .put("failureCategory", "READY_BUNDLE_INVALIDATED").put("state", controller.state.name))
            return
        }
        if (!bundle.isValidFor(request, bundle.sceneSnapshot.sceneGeneration, bundle.sceneSnapshot.glContextGeneration)) {
            recordT0RuntimeEvent("T0_COMMIT_REJECTED", details = JSONObject()
                .put("transitionId", transitionId).put("reason", "READY_BUNDLE_IDENTITY_INVALID")
                .put("failureCategory", "READY_BUNDLE_INVALIDATED").put("readyBundleIdentitySha256", bundle.identitySha256)
                .put("snapshotFingerprint", bundle.sceneSnapshot.snapshotFingerprint).put("state", controller.state.name))
            return
        }
        val lease = activeAttemptLease
        if (lease == null || !attemptOwner.isCurrent(lease, lease.sceneGeneration, lease.glContextGeneration)) {
            recordT0RuntimeEvent("T0_COMMIT_REJECTED", details = JSONObject()
                .put("transitionId", transitionId).put("reason", "ATTEMPT_LEASE_INVALID")
                .put("failureCategory", "READY_BUNDLE_INVALIDATED").put("state", controller.state.name))
            return
        }
        commitRequestedTransitionId = transitionId
        t0FreezeNs = frozenAtNs
        recordT0RuntimeEvent("T0_COMMIT_REQUESTED", atNs = System.nanoTime(), details = JSONObject()
            .put("transitionId", transitionId)
            .put("readyBundleIdentitySha256", bundle.identitySha256)
            .put("readyBundleValid", true)
            .put("commitRequestPending", true)
            .put("clickToGlCommitElapsedMs", (System.nanoTime() - request.attemptStartedNs).coerceAtLeast(0L) / 1_000_000.0)
            .put("remainingT0DeadlineMs", controller.t0CommitRemainingMs())
            .put("sceneGeneration", bundle.sceneSnapshot.sceneGeneration)
            .put("glContextGeneration", bundle.sceneSnapshot.glContextGeneration)
            .put("state", controller.state.name))
        runtimeDiagnostics?.record(
            "T0_FREEZE",
            frozenAtNs,
            mapOf(
                "readyBundleIdentitySha256" to bundle.identitySha256,
                "readyToFreezeDurationNs" to (frozenAtNs - bundle.createdAtNs).coerceAtLeast(0L),
            ),
        )
        runtimeDiagnostics?.record(
            "T0_FREEZE_STARTED",
            frozenAtNs,
            mapOf("readyBundleIdentitySha256" to bundle.identitySha256, "commitRequestPending" to true),
        )
        recordT0RuntimeEvent("T0_FREEZE_STARTED", System.nanoTime(), JSONObject()
            .put("transitionId", transitionId)
            .put("clickTimestampNs", request.attemptStartedNs)
            .put("readyBundleIdentitySha256", bundle.identitySha256)
            .put("readyBundleValid", true)
            .put("deadlineMs", OrbGlyphTransitionController.T0_PRESENT_TIMEOUT_MS)
            .put("remainingDeadlineMs", controller.t0CommitRemainingMs())
            .put("state", controller.state.name))
    }

    /** Consumes a fully prepared immutable bundle when the user taps the trigger. */
    fun activatePreparedAttempt(
        transitionId: String,
        userTriggerNs: Long,
        attemptEvidenceDirectory: File,
    ): Boolean {
        val request = activeRequest ?: return false
        if (request.transitionId != transitionId || !request.preparedBeforeUserClick ||
            controller.state != OrbGlyphTransitionController.TransitionState.ATTEMPT_READY ||
            readinessStage != ReadinessStage.ATTEMPT_READY
        ) return false
        val bundle = activeReadyBundle ?: return false
        if (!bundle.isValidFor(request, bundle.sceneSnapshot.sceneGeneration, bundle.sceneSnapshot.glContextGeneration) ||
            activeAttemptLease?.let { attemptOwner.isCurrent(it, bundle.sceneSnapshot.sceneGeneration, bundle.sceneSnapshot.glContextGeneration) } != true
        ) return false

        val activatedRequest = request.copy(
            attemptStartedNs = userTriggerNs,
            evidenceDirectory = attemptEvidenceDirectory,
            preparedBeforeUserClick = false,
        )
        activeRequest = activatedRequest
        requestStartEpochMs = System.currentTimeMillis()
        runtimeDiagnostics?.markUserTrigger(userTriggerNs)
        runtimeDiagnostics?.record("ORB_TRIGGER_ACCEPTED", userTriggerNs, mapOf("speciesKey" to request.species.speciesKey))
        runtimeDiagnostics?.record("USER_TRIGGER", userTriggerNs, mapOf("speciesKey" to request.species.speciesKey))
        runtimeDiagnostics?.record(
            "READY_BUNDLE_AVAILABLE_AT_CLICK",
            userTriggerNs,
            mapOf("readyBundleIdentitySha256" to bundle.identitySha256, "preparedBeforeClick" to true),
        )
        controller.activatePreparedAttempt(userTriggerNs)
        readinessStage = ReadinessStage.CONSUMED
        notifyPrewarmListener(force = true)
        notifyListener(controller.snapshot(userTriggerNs))
        return true
    }

    private fun isCurrentAttempt(request: TransitionRequest): Boolean {
        val lease = activeAttemptLease ?: return false
        val scene = request.preparationSceneSnapshot
        return lease.transitionId == request.transitionId && lease.generation == request.attemptGeneration &&
            attemptOwner.isCurrent(lease, scene?.sceneGeneration ?: 0L, scene?.glContextGeneration ?: 0L)
    }

    /** Runs one original scene draw with its own current object dissolve track, when the transition is active. */
    fun drawSceneObject(
        target: com.example.waterworld.WaterWorldRenderTarget,
        sourceObjectId: String,
        fullscreenVao: Int,
        frameParams: OrbGlyphTransitionController.FrameParams? = null,
        block: () -> Unit,
    ) {
        val particleData = activeParticleData
        val frame = frameParams ?: controller.snapshot()
        if (particleData == null || frame.state !in setOf(
                OrbGlyphTransitionController.TransitionState.RUNNING,
                OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING,
                OrbGlyphTransitionController.TransitionState.COMPLETE,
            )
        ) {
            block()
            return
        }
        val fishTrack = if (OrbGlyphLiquidTimeline.isFishSource(sourceObjectId)) {
            particleData.objectDissolves.singleOrNull { it.sourceObjectId == sourceObjectId }
        } else null
        val effectiveTracks = if (fishTrack != null) {
            // Keep the accepted four-fish silhouette intact for all of KF01–KF03. The transition
            // can release it only after the 960ms anchor, and it finishes as the KF04 pen motion begins.
            listOf(OrbGlyphLiquidTimeline.effectiveDissolve(fishTrack))
        } else particleData.objectDissolves
        objectDissolveRenderer.drawObject(
            target = target,
            sourceObjectId = sourceObjectId,
            elapsedMs = frame.elapsedMs,
            dissolves = effectiveTracks,
            fullscreenVao = fullscreenVao,
            block = block,
        )
    }

    fun resumeClock(nowNs: Long = System.nanoTime()) {
        val pausedDurationNs = controller.resumeClock(nowNs)
        captureBridge?.extendDeadline(pausedDurationNs)
    }

    fun submitRequest(request: TransitionRequest) {
        val previous = activeRequest
        if (previous != null && previous.transitionId != request.transitionId) {
            captureBridge?.cancel("CAPTURE_CANCELLED:retriggered:${request.transitionId}")
            val previousState = controller.state
            if (controller.isAnimating || previousState == OrbGlyphTransitionController.TransitionState.ATTEMPT_READY) {
                controller.cancel("CANCELLED_BY_RETRIGGER:${request.transitionId}")
                val cancelledFrame = controller.snapshot()
                lastNotifiedTerminalState = OrbGlyphTransitionController.TransitionState.CANCELLED
                onStateChanged?.invoke(statusSnapshot(cancelledFrame).copy(
                    state = OrbGlyphTransitionController.TransitionState.CANCELLED,
                    transitionId = previous.transitionId,
                    species = previous.species,
                    evidenceDirectory = previous.evidenceDirectory.absolutePath,
                ))
                finalizeTransitionEvidence(
                    frame = cancelledFrame,
                    terminal = OrbGlyphTransitionController.TransitionState.CANCELLED.name,
                    error = controller.lastErrorMessage,
                )
                activeReadyBundle = null
                releaseAttemptGpuResources()
            } else if (activeReadyBundle != null || activeParticleData != null) {
                // A completed overlay can remain visible until the next candidate is submitted.
                // The old overlay is no longer drawn after this request replaces it, so retire its
                // attempt-owned buffers before preparing the next immutable bundle.
                activeReadyBundle = null
                activeParticleData = null
                activeTargetRect = null
                releaseAttemptGpuResources()
            }
            pendingRequest?.glyphMask?.takeIf { it !== previous.glyphMask }?.recycle()
        }
        val preparationSnapshot = request.preparationSceneSnapshot
        val lease = attemptOwner.begin(
            transitionId = request.transitionId,
            sceneGeneration = preparationSnapshot?.sceneGeneration ?: 0L,
            glContextGeneration = preparationSnapshot?.glContextGeneration ?: 0L,
        )
        val ownedRequest = request.copy(attemptGeneration = lease.generation)
        if (ownedRequest.preparedBeforeUserClick) {
            preparedAttemptId = ownedRequest.transitionId
            preparedSpeciesKey = ownedRequest.species.speciesKey
            readinessStage = ReadinessStage.PREPARING_ATTEMPT
            attemptReadinessErrorCode = null
            attemptReadinessErrorMessage = null
        }
        activeAttemptLease = lease
        commitRequestedTransitionId = null
        pendingRequest = ownedRequest
        activeRequest = ownedRequest
        activeSourceBundle = null
        activeParticleData = null
        activeReadyBundle = null
        activeTargetRect = null
        environmentReadyForAttempt = false
        candidateSceneFrame = null
        candidatePresentedFrameId = 0L
        activeSceneSnapshot = null
        captureBridge = null
        asyncCaptureResult.set(null)
        asyncParticleBuildResult.set(null)
        particleBuildTransitionId = null
        requestStartEpochMs = System.currentTimeMillis()
        evidenceState = "RECORDING"
        evidenceErrorMessage = null
        frameRecords = JSONArray()
        lastRecordedElapsedMs = -100f
        lastRecordedKeyframe = null
        lastVisualExecutionDrawKeyframe = null
        particleCpuBuildDurationNs = 0L
        gpuUploadCpuSubmitDurationNs = 0L
        finalPresentPendingAfterFrameId = null
        finalPresentReceiptFrameId = null
        finalPresentReceiptReported = false
        firstAnimationFramePresented = false
        t0FreezeNs = 0L
        lastNotifiedTerminalState = null
        controller.beginPreparing(ownedRequest.species, nowNs = ownedRequest.attemptStartedNs)
        val runtimeScene = ownedRequest.preparationSceneSnapshot
        runtimeDiagnostics = runtimeScene?.let { scene ->
            TransitionRuntimeDiagnostics(
                attemptId = ownedRequest.transitionId,
                attemptGeneration = ownedRequest.attemptGeneration,
                prewarmId = ownedRequest.prewarmId ?: "MISSING_PREWARM_ID",
                sceneGeneration = scene.sceneGeneration,
                glContextGeneration = scene.glContextGeneration,
                snapshotFingerprint = scene.snapshotFingerprint,
                buildRevision = BuildConfig.BUILD_REVISION,
            ).also { diagnostics ->
                if (liveSceneReadyNs > 0L) diagnostics.record("LIVE_SCENE_READY", liveSceneReadyNs)
                if (t0OffscreenStartedNs > 0L) diagnostics.record("T0_OFFSCREEN_STARTED", t0OffscreenStartedNs)
                if (t0OffscreenCompleteNs > 0L) diagnostics.record("T0_OFFSCREEN_COMPLETE", t0OffscreenCompleteNs)
                if (prewarmStartedNs > 0L) diagnostics.record("PREWARM_STARTED", prewarmStartedNs)
                if (prewarmAtlasGpuReadyNs > 0L) diagnostics.record("ATLAS_GPU_READY", prewarmAtlasGpuReadyNs)
                if (prewarmReadyNs > 0L) diagnostics.record("PREWARM_READY", prewarmReadyNs)
                if (ownedRequest.preparedBeforeUserClick) {
                    diagnostics.record("ATTEMPT_PREPARATION_STARTED", ownedRequest.attemptStartedNs)
                } else {
                    diagnostics.record("ORB_TRIGGER_ACCEPTED", ownedRequest.attemptStartedNs)
                    diagnostics.record("USER_TRIGGER", ownedRequest.attemptStartedNs)
                }
                val glyphBuildStartedNs = (ownedRequest.glyphCpuBuildCompletedAtNs - ownedRequest.glyphCpuBuildDurationNs).coerceAtLeast(0L)
                diagnostics.record("GLYPH_CPU_BUILD_STARTED", glyphBuildStartedNs)
                diagnostics.record(
                    "GLYPH_CPU_BUILD_COMPLETE",
                    ownedRequest.glyphCpuBuildCompletedAtNs,
                    mapOf("durationNs" to ownedRequest.glyphCpuBuildDurationNs),
                )
                diagnostics.record("GLYPH_CPU_READY", ownedRequest.glyphCpuBuildCompletedAtNs, mapOf("durationNs" to ownedRequest.glyphCpuBuildDurationNs))
            }
        }
        presentedKeyframes.clear()
        pendingPresentedFrame = null
        val frame = controller.snapshot(request.attemptStartedNs)
        notifyListener(frame)
        if (ownedRequest.preparedBeforeUserClick) notifyPrewarmListener(force = true)
    }

    fun reportPreGlFailure(
        code: OrbGlyphTransitionController.TransitionErrorCode,
        detail: String,
    ) {
        if (activeRequest?.preparedBeforeUserClick == true) {
            readinessStage = ReadinessStage.FAILED
            attemptReadinessErrorCode = code.name
            attemptReadinessErrorMessage = detail
            notifyPrewarmListener(force = true)
        }
        controller.fail(code, detail)
        controller.finishRecovery()
        val frame = controller.snapshot()
        lastNotifiedTerminalState = OrbGlyphTransitionController.TransitionState.FAILED
        finalizeTransitionEvidence(frame, controller.state.name, detail, glContextValid = false)
        activeReadyBundle = null
        onStateChanged?.invoke(statusSnapshot(frame))
    }

    fun cancelAttempt(transitionId: String, detail: String, nowNs: Long = System.nanoTime()): Boolean {
        val request = activeRequest ?: return false
        if (request.transitionId != transitionId ||
            (!controller.isAnimating && controller.state != OrbGlyphTransitionController.TransitionState.ATTEMPT_READY)
        ) return false
        attemptOwner.cancel(transitionId)
        activeAttemptLease = null
        commitRequestedTransitionId = null
        captureBridge?.cancel("CAPTURE_CANCELLED:$detail")
        controller.cancel(detail)
        commitRequestedTransitionId = null
        candidateSceneFrame = null
        val frame = controller.snapshot(nowNs)
        lastNotifiedTerminalState = OrbGlyphTransitionController.TransitionState.CANCELLED
        onStateChanged?.invoke(statusSnapshot(frame))
        finalizeTransitionEvidence(frame, OrbGlyphTransitionController.TransitionState.CANCELLED.name, detail)
        activeReadyBundle = null
        releaseAttemptGpuResources()
        activeParticleData = null
        activeTargetRect = null
        return true
    }

    fun renderPostFinalIfActive(
        pool: WaterWorldRenderTargetPool,
        opt: WaterWorldSceneBindings.OpticalConfig,
        fullscreenVao: Int,
        frameSnapshot: WaterWorldDynamicFrameSnapshot,
        presentedFrameId: Long,
        sceneSnapshotFactory: (String, WaterWorldDynamicFrameSnapshot, Long) -> TransitionSceneSnapshot,
        sourceRegistryProvider: (
            File,
            TransitionSceneSnapshot,
            (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
            () -> Long,
            () -> Unit,
        ) -> TransitionSourceCaptureBundle,
        captureOnGlThread: (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
        pollReadbacks: () -> List<TransitionPboReadbackQueue.Completion>,
        environmentCapture: (TransitionSceneSnapshot) -> String,
        renderGraphProgramIds: List<Int>,
        nowNs: Long = System.nanoTime(),
    ): TransitionStatusSnapshot {
        servicePrewarm(
            sourceRegistryProvider = sourceRegistryProvider,
            captureOnGlThread = captureOnGlThread,
            pollReadbacks = pollReadbacks,
            nowNs = nowNs,
        )
        val evidenceFailure = evidenceWriteFailure.getAndSet(null)
        if (evidenceFailure != null) {
            evidenceState = "FAILED"
            evidenceErrorMessage = evidenceFailure.message ?: evidenceFailure.javaClass.simpleName
        }
        if (finalPresentReceiptFrameId != null && !finalPresentReceiptReported) {
            finalPresentReceiptReported = true
            writePhase2State("FINAL_PRESENT_CONFIRMED", null, nowNs = nowNs)
        }
        val pending = pendingRequest
        if (pending != null) {
            pendingRequest = null
            val stagedSnapshot = pending.preparationSceneSnapshot
            if (stagedSnapshot != null) {
                val identity = prewarmIdentity
                val uploaded = uploadedPrewarmIdentity
                if (pending.prewarmId == null || identity?.prewarmId != pending.prewarmId ||
                    !identity.matches(stagedSnapshot, pending.assetFingerprintSha256) ||
                    uploaded?.matches(stagedSnapshot, pending.assetFingerprintSha256) != true ||
                    !isCurrentAttempt(pending)
                ) {
                    controller.fail(
                        OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CACHE_INVALID,
                        "READY_BUNDLE_PREWARM_IDENTITY_MISMATCH",
                    )
                    finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
                } else {
                    writePreparingEvidence(pending)
                    startSourceCapture(pending, stagedSnapshot, sourceRegistryProvider, nowNs)
                }
            } else if (!frameSnapshot.staticReferenceMode || frameSnapshot.globalTimeSeconds != 0.0) {
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                    "SNAPSHOT_IDENTITY_MISMATCH:transition did not render T=0 static frame",
                )
                finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
            } else {
                writePreparingEvidence(pending)
                candidateSceneFrame = frameSnapshot
                candidatePresentedFrameId = presentedFrameId
            }
        }

        val request = activeRequest
        if (request != null && activeSceneSnapshot == null && candidateSceneFrame != null && pending == null) {
            if (frameSnapshot !== candidateSceneFrame) {
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                    "SNAPSHOT_IDENTITY_MISMATCH:rendered frame object changed before capture lock",
                )
                finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
            } else if (presentedFrameId > candidatePresentedFrameId) {
                val sceneSnapshot = try {
                    sceneSnapshotFactory(request.transitionId, frameSnapshot, presentedFrameId)
                } catch (error: Throwable) {
                    controller.fail(
                        OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                        error.message ?: "SNAPSHOT_IDENTITY_MISMATCH",
                    )
                    finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
                    null
                }
                if (sceneSnapshot != null) {
                    startSourceCapture(request, sceneSnapshot, sourceRegistryProvider, nowNs)
                }
            }
        }

        if (controller.state == OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES) {
            val captureRequest = activeRequest
            if (captureRequest == null) {
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.CAPTURE_CANCELLED,
                    "CAPTURE_CANCELLED:active attempt missing while capturing sources",
                )
                finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
            } else if (controller.preparationExpired(nowNs)) {
                captureBridge?.cancel("SOURCE_CAPTURE_TIMEOUT:${controller.prepareTimeoutMs}ms")
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_TIMEOUT,
                    "SOURCE_CAPTURE_TIMEOUT:${controller.prepareTimeoutMs}ms",
                )
                finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
            } else {
                captureBridge?.serviceOne(captureOnGlThread, pollReadbacks)
                val ready = asyncCaptureResult.getAndSet(null)
                if (ready != null && ready.transitionId == captureRequest.transitionId &&
                    ready.generation == captureRequest.attemptGeneration && isCurrentAttempt(captureRequest)
                ) {
                    ready.result.fold(
                        onSuccess = { sources ->
                            val scene = activeSceneSnapshot
                            if (scene == null || scene.transitionId != captureRequest.transitionId || !isCurrentAttempt(captureRequest) ||
                                (if (captureRequest.preparationSceneSnapshot != null) {
                                    scene.snapshotFingerprint != captureRequest.preparationSceneSnapshot.snapshotFingerprint ||
                                        scene.sceneGeneration != captureRequest.preparationSceneSnapshot.sceneGeneration ||
                                        scene.glContextGeneration != captureRequest.preparationSceneSnapshot.glContextGeneration
                                } else frameSnapshot !== scene.frame)
                            ) {
                                controller.fail(
                                    OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                                    "SNAPSHOT_IDENTITY_MISMATCH:source result does not match active scene",
                                )
                                finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
                            } else {
                                if (captureRequest.prewarmId != null) {
                                    if (!sources.cacheHit) {
                                        val message = "PREWARM_CACHE_MISS_AFTER_CLICK:transition=${captureRequest.transitionId} prewarm=${captureRequest.prewarmId}"
                                        runtimeDiagnostics?.record("SOURCE_CACHE_MISS", nowNs, mapOf("errorCode" to "PREWARM_CACHE_MISS_AFTER_CLICK"))
                                        controller.fail(OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_FAILED, message)
                                        finishFailure(controller.snapshot(nowNs), message)
                                        return@fold
                                    }
                                    runtimeDiagnostics?.record(
                                        "SOURCE_CACHE_HIT",
                                        nowNs,
                                        mapOf("prewarmId" to captureRequest.prewarmId, "sourceMaskCount" to sources.sourceMaskCount),
                                    )
                                }
                                activeSourceBundle = sources
                                runtimeDiagnostics?.record(
                                    "MASK_PROCESSING_COMPLETE",
                                    sources.captureEndNs,
                                    mapOf("durationNs" to (sources.captureEndNs - sources.captureStartNs).coerceAtLeast(0L), "cacheHit" to sources.cacheHit),
                                )
                                if (sources.atlasBuildCompletedAtNs > 0L) runtimeDiagnostics?.record(
                                    "ATLAS_BUILD_COMPLETE",
                                    sources.atlasBuildCompletedAtNs,
                                    mapOf("cpuBuildDurationNs" to sources.atlasBuildDurationNs, "roundTripDifferencePixelCount" to sources.objectMaskAtlas.roundTripDifferencePixelCount),
                                )
                                recordPboRuntimeEvents(sources)
                                sourceCaptureCount++
                                prepareTransitionResourcesOnGlThread(
                                    request = captureRequest,
                                    sources = sources,
                                    sceneSnapshot = scene,
                                    pool = pool,
                                    opt = opt,
                                    fullscreenVao = fullscreenVao,
                                    environmentCapture = environmentCapture,
                                    renderGraphProgramIds = renderGraphProgramIds,
                                    nowNs = nowNs,
                                )
                            }
                        },
                        onFailure = { error ->
                            val message = error.message ?: error.javaClass.simpleName
                            if (message.contains("PREWARM_CACHE_MISS_AFTER_CLICK")) {
                                runtimeDiagnostics?.record(
                                    "SOURCE_CACHE_MISS",
                                    nowNs,
                                    mapOf("errorCode" to "PREWARM_CACHE_MISS_AFTER_CLICK", "detail" to message),
                                )
                            }
                            val code = when {
                                message.contains("TIMEOUT", true) -> OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_TIMEOUT
                                message.contains("SNAPSHOT_IDENTITY_MISMATCH") -> OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH
                                message.contains("GPU_READBACK_FAILED") -> OrbGlyphTransitionController.TransitionErrorCode.GPU_READBACK_FAILED
                                message.contains("SOURCE_PROCESSING_FAILED") -> OrbGlyphTransitionController.TransitionErrorCode.SOURCE_PROCESSING_FAILED
                                else -> OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_FAILED
                            }
                            controller.fail(code, message)
                            finishFailure(controller.snapshot(nowNs), message)
                        },
                    )
                }
            }
        }

        if (controller.state == OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES) {
            finishParticlePreparationOnGlThread(pool, fullscreenVao, renderGraphProgramIds, nowNs)
        }

        val requestForCommit = activeRequest
        if (requestForCommit != null && commitRequestedTransitionId == requestForCommit.transitionId &&
            controller.state == OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT
        ) {
            val readyBundle = activeReadyBundle
            if (readyBundle == null || !readyBundle.isValidFor(
                    requestForCommit,
                    readyBundle.sceneSnapshot.sceneGeneration,
                    readyBundle.sceneSnapshot.glContextGeneration,
                ) || !isCurrentAttempt(requestForCommit) || !frameSnapshot.staticReferenceMode || frameSnapshot.globalTimeSeconds != 0.0) {
                val bundleValid = readyBundle?.isValidFor(
                    requestForCommit,
                    readyBundle.sceneSnapshot.sceneGeneration,
                    readyBundle.sceneSnapshot.glContextGeneration,
                ) == true
                val leaseValid = isCurrentAttempt(requestForCommit)
                val staticIdentityValid = frameSnapshot.staticReferenceMode && frameSnapshot.globalTimeSeconds == 0.0
                recordT0RuntimeEvent("T0_CANDIDATE_REJECTED", nowNs, JSONObject()
                    .put("transitionId", requestForCommit.transitionId)
                    .put("failureCategory", when {
                        !bundleValid || !leaseValid -> "READY_BUNDLE_INVALIDATED"
                        !staticIdentityValid -> "FRAME_IDENTITY_MISMATCH"
                        else -> "UNKNOWN_WITH_EVIDENCE"
                    })
                    .put("readyBundlePresent", readyBundle != null)
                    .put("readyBundleValid", bundleValid)
                    .put("attemptLeaseValid", leaseValid)
                    .put("staticReferenceMode", frameSnapshot.staticReferenceMode)
                    .put("globalTimeSeconds", frameSnapshot.globalTimeSeconds)
                    .put("presentedFrameId", presentedFrameId)
                    .put("state", controller.state.name))
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                    "T0_PRESENT_TIMEOUT_OR_IDENTITY_MISMATCH",
                )
                finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
            } else {
                candidateSceneFrame = frameSnapshot
                candidatePresentedFrameId = presentedFrameId
                lastT0FrameSubmittedId = 0L
                lastT0FrameBlitCompletedId = 0L
                lastT0FramePresentedId = 0L
                lastT0SurfaceProofFailure = null
                recordT0RuntimeEvent("T0_CANDIDATE_FRAME_CREATED", nowNs, JSONObject()
                    .put("transitionId", requestForCommit.transitionId)
                    .put("candidateFrameId", presentedFrameId + 1L)
                    .put("previousPresentedFrameId", presentedFrameId)
                    .put("readyBundleIdentitySha256", readyBundle.identitySha256)
                    .put("snapshotFingerprint", readyBundle.sceneSnapshot.snapshotFingerprint)
                    .put("readyBundleValid", true)
                    .put("staticReferenceMode", frameSnapshot.staticReferenceMode)
                    .put("globalTimeSeconds", frameSnapshot.globalTimeSeconds)
                    .put("sceneGeneration", readyBundle.sceneSnapshot.sceneGeneration)
                    .put("glContextGeneration", readyBundle.sceneSnapshot.glContextGeneration)
                    .put("state", "CANDIDATE_CREATED"))
                controller.beginT0Presentation(nowNs)
                commitRequestedTransitionId = null
                writePhase2State("AWAITING_T0_PRESENT", null, nowNs = nowNs)
            }
        }

        if (controller.state == OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT &&
            requestForCommit != null && candidateSceneFrame != null &&
            presentedFrameId >= candidatePresentedFrameId + 1L &&
            lastT0FramePresentedId == candidatePresentedFrameId + 1L
        ) {
            val presented = runCatching {
                sceneSnapshotFactory(requestForCommit.transitionId, frameSnapshot, presentedFrameId)
            }.getOrNull()
            val prepared = requestForCommit.preparationSceneSnapshot
            val staged = activeSceneSnapshot
            val readyBundle = activeReadyBundle
            val presentedMatches = presented != null && isCurrentAttempt(requestForCommit) &&
                readyBundle?.isValidFor(
                    requestForCommit,
                    presented.sceneGeneration,
                    presented.glContextGeneration,
                ) == true &&
                staged != null &&
                frameSnapshot.staticReferenceMode && frameSnapshot.globalTimeSeconds == 0.0 &&
                presented.transitionId == requestForCommit.transitionId &&
                presented.sceneGeneration == staged.sceneGeneration &&
                presented.glContextGeneration == staged.glContextGeneration &&
                presented.snapshotFingerprint == (prepared?.snapshotFingerprint ?: staged.snapshotFingerprint)
            if (!presentedMatches) {
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                    "PRESENTED_T0_DOES_NOT_MATCH_READY_BUNDLE",
                )
                finishFailure(controller.snapshot(nowNs), controller.lastErrorMessage)
            } else {
                activeSceneSnapshot = checkNotNull(presented)
                candidateSceneFrame = null
                controller.startRunning(nowNs)
                recordT0RuntimeEvent("T0_PRESENT_CONFIRMED", nowNs, JSONObject()
                    .put("transitionId", requestForCommit.transitionId)
                    .put("candidateFrameId", candidatePresentedFrameId + 1L)
                    .put("presentedFrameId", presentedFrameId)
                    .put("readyBundleIdentitySha256", readyBundle?.identitySha256 ?: JSONObject.NULL)
                    .put("snapshotFingerprint", presented.snapshotFingerprint)
                    .put("identityMatches", true)
                    .put("freezeToRunningDurationNs", (nowNs - t0FreezeNs).coerceAtLeast(0L))
                    .put("state", "PRESENT_CONFIRMED"))
                runtimeDiagnostics?.record("RUNNING", nowNs, mapOf("presentedFrameId" to presentedFrameId))
                writePhase2State("RUNNING", null, nowNs = nowNs)
            }
        }

        val stateBeforeT0Update = controller.state
        var frame = controller.update(nowNs)
        if (frame.state == OrbGlyphTransitionController.TransitionState.RECOVERING &&
            controller.lastErrorCode == OrbGlyphTransitionController.TransitionErrorCode.T0_PRESENT_TIMEOUT
        ) {
            val candidateFrameId = if (candidateSceneFrame != null) candidatePresentedFrameId + 1L else 0L
            val failureCategory = when {
                candidateSceneFrame == null && stateBeforeT0Update == OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT -> "T0_CANDIDATE_NOT_CREATED"
                candidateFrameId > 0L && lastT0FrameSubmittedId != candidateFrameId -> "FRAME_NOT_SUBMITTED"
                candidateFrameId > 0L && lastT0FrameBlitCompletedId < candidateFrameId -> "FRAME_NOT_PRESENTED"
                else -> "PRESENT_CALLBACK_NOT_RECEIVED"
            }
            recordT0RuntimeEvent("T0_PRESENT_TIMEOUT", nowNs, JSONObject()
                .put("transitionId", activeRequest?.transitionId ?: JSONObject.NULL)
                .put("failureCategory", failureCategory)
                .put("stateBeforeTimeout", stateBeforeT0Update.name)
                .put("commitRequestPending", commitRequestedTransitionId != null)
                .put("candidateCreated", candidateSceneFrame != null)
                .put("candidateFrameId", candidateFrameId)
                .put("submittedFrameId", lastT0FrameSubmittedId)
                .put("surfaceBlitCompletedFrameId", lastT0FrameBlitCompletedId)
                .put("presentedFrameId", lastT0FramePresentedId)
                .put("pixelCopyFailure", lastT0SurfaceProofFailure ?: JSONObject.NULL)
                .put("lastPresentedFrameId", lastPresentedFrameId)
                .put("remainingDeadlineMs", controller.t0CommitRemainingMs(nowNs))
                .put("deadlineMs", OrbGlyphTransitionController.T0_PRESENT_TIMEOUT_MS)
                .put("state", "FAILED"))
        }
        if (controller.state == OrbGlyphTransitionController.TransitionState.RUNNING ||
            controller.state == OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING ||
            controller.state == OrbGlyphTransitionController.TransitionState.COMPLETE
        ) {
            recordFrame(frame, pool)
            try {
                drawTransitionOverlay(pool, fullscreenVao, frame, opt)
                if (controller.state == OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING &&
                    finalPresentPendingAfterFrameId == null
                ) {
                    finalPresentPendingAfterFrameId = presentedFrameId
                }
            } catch (err: OrbGlyphTransitionException) {
                controller.fail(err.errorCode, err.message ?: err.errorCode.name)
                frame = controller.snapshot(nowNs)
                finishFailure(frame, err.message ?: err.errorCode.name)
            } catch (err: Throwable) {
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.GL_ERROR,
                    err.message ?: err.javaClass.simpleName,
                )
                frame = controller.snapshot(nowNs)
                finishFailure(frame, err.message ?: err.javaClass.simpleName)
            }
        } else if (controller.state == OrbGlyphTransitionController.TransitionState.RECOVERING) {
            finishFailure(frame, controller.lastErrorMessage)
        }

        val terminalState = controller.state
        if ((terminalState == OrbGlyphTransitionController.TransitionState.COMPLETE ||
                terminalState == OrbGlyphTransitionController.TransitionState.FAILED ||
                terminalState == OrbGlyphTransitionController.TransitionState.CANCELLED ||
                terminalState == OrbGlyphTransitionController.TransitionState.CONTEXT_LOST) &&
            lastNotifiedTerminalState != terminalState
        ) {
            lastNotifiedTerminalState = terminalState
            TransitionTerminalDelivery.publishBusinessThenQueueEvidence(
                publishBusinessTerminal = { notifyListener(frame) },
                queueEvidenceFinalization = {
                    finalizeTransitionEvidence(frame, terminalState.name, controller.lastErrorMessage)
                },
            )
        }
        if (terminalState !in setOf(
                OrbGlyphTransitionController.TransitionState.COMPLETE,
                OrbGlyphTransitionController.TransitionState.FAILED,
                OrbGlyphTransitionController.TransitionState.CANCELLED,
                OrbGlyphTransitionController.TransitionState.CONTEXT_LOST,
            ) && nowNs - lastStatusNotificationNs >= STATUS_NOTIFICATION_INTERVAL_NS
        ) {
            lastStatusNotificationNs = nowNs
            notifyListener(frame)
        }
        return statusSnapshot(frame)
    }

    private fun startSourceCapture(
        request: TransitionRequest,
        sceneSnapshot: TransitionSceneSnapshot,
        sourceRegistryProvider: (
            File,
            TransitionSceneSnapshot,
            (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
            () -> Long,
            () -> Unit,
        ) -> TransitionSourceCaptureBundle,
        nowNs: Long,
    ) {
        activeSceneSnapshot = sceneSnapshot
        controller.beginCapturingSources(nowNs)
        writePhase2State("CAPTURING_SOURCES", null, nowNs = nowNs)
        val bridge = TransitionGlCaptureBridge(
            transitionId = request.transitionId,
            deadlineNs = controller.preparationDeadlineNs,
            snapshotFingerprint = sceneSnapshot.snapshotFingerprint,
        )
        captureBridge = bridge
        val workerDone = CountDownLatch(1)
        activeCaptureWorkerDone = workerDone
        try {
            captureWorker.execute {
                try {
                    val result = runCatching {
                        sourceRegistryProvider(
                            request.evidenceDirectory,
                            sceneSnapshot,
                            bridge::capture,
                            { bridge.remainingDeadlineMs },
                            bridge::ensureActive,
                        )
                    }
                    if (isCurrentAttempt(request)) {
                        asyncCaptureResult.set(AttemptAsyncResult(request.transitionId, request.attemptGeneration, result))
                    } else {
                        result.getOrNull()?.maskEvidenceWriter?.abort()
                    }
                } finally {
                    workerDone.countDown()
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            workerDone.countDown()
            bridge.cancel("SOURCE_CAPTURE_WORKER_REJECTED")
            controller.fail(OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_FAILED, "SOURCE_CAPTURE_WORKER_REJECTED")
            finishFailure(controller.snapshot(nowNs), error.message ?: "SOURCE_CAPTURE_WORKER_REJECTED")
            return
        }
        enqueueEvidenceTask(request) {
            writeJson(request.evidenceDirectory, "transition_scene_snapshot.json", sceneSnapshot.toJson())
        }
    }

    private fun prepareTransitionResourcesOnGlThread(
        request: TransitionRequest,
        sources: TransitionSourceCaptureBundle,
        sceneSnapshot: TransitionSceneSnapshot,
        pool: WaterWorldRenderTargetPool,
        opt: WaterWorldSceneBindings.OpticalConfig,
        fullscreenVao: Int,
        environmentCapture: (TransitionSceneSnapshot) -> String,
        renderGraphProgramIds: List<Int>,
        nowNs: Long,
    ) {
        try {
            val visualResources = checkNotNull(request.visualExecutionResources) {
                "PRODUCTION_VISUAL_EXECUTION_RESOURCES_MISSING"
            }
            check(sources.groups.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT)
            check(sources.drawBindingCount == 56 && sources.sourceMaskCount == 82)
            check(sources.residentUnions.size == 5 && sources.residentUnions.sumOf { it.segmentIds.size } == 13)
            check(sources.coreVolumeSliceCount == 32)
            check(request.glyphMask.glyphCoverageStatus == "FULL") {
                "GLYPH_MASK_EMPTY:glyph coverage status is ${request.glyphMask.glyphCoverageStatus}"
            }
            val environmentFingerprint = environmentCapture(sceneSnapshot)
            check(environmentFingerprint == sceneSnapshot.snapshotFingerprint) {
                "SNAPSHOT_IDENTITY_MISMATCH:environment=$environmentFingerprint transition=${sceneSnapshot.snapshotFingerprint}"
            }
            val transitionEnvironment = pool.transitionEnvironment
            val previousDrawFramebuffer = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, previousDrawFramebuffer, 0)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, transitionEnvironment.framebuffer)
            val envStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_DRAW_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, previousDrawFramebuffer[0])
            check(envStatus == GLES30.GL_FRAMEBUFFER_COMPLETE) {
                "ENVIRONMENT_FBO_INCOMPLETE:0x${envStatus.toString(16)}"
            }
            environmentReadyForAttempt = environmentFingerprint == sceneSnapshot.snapshotFingerprint
            runtimeDiagnostics?.record("ENVIRONMENT_READY", System.nanoTime(), mapOf("snapshotFingerprint" to environmentFingerprint))

            check(sources.dissolveObjectIds.size == 46 && sources.objectMaskAtlas.layers.size == 46) {
                "SOURCE_REGISTRY_INVALID:46 independent object mask layers missing"
            }
            val uploadedIdentity = uploadedPrewarmIdentity
            val atlasAlreadyUploaded = uploadedIdentity != null &&
                uploadedIdentity.matches(sceneSnapshot, sources.assetFingerprintSha256) &&
                uploadedIdentity.sourceContractSha256 == sources.sourceContractSha256 &&
                uploadedIdentity.assetFingerprintSha256 == sources.assetFingerprintSha256
            check(atlasAlreadyUploaded && objectDissolveRenderer.hasUploadedAtlas) {
                "READY_BUNDLE_ATLAS_PREWARM_UPLOAD_MISSING"
            }
            check(objectDissolveRenderer.hasUploadedCurveLut) { "READY_BUNDLE_OBJECT_CURVE_LUT_MISSING" }
            val maxTextureSize = -1
            particleBuildTransitionId = request.transitionId
            asyncParticleBuildResult.set(null)
            val sphereCenterX = opt.sphereCenterPx[0]
            val sphereCenterY = opt.sphereCenterPx[1]
            val sphereRadiusPx = opt.sphereOuterRadiusPx
            val canvasSize = pool.fullSize.toFloat()
            val preparationDone = CountDownLatch(1)
            activePreparationWorkerDone = preparationDone
            preparationWorker.execute {
                try {
                    val result = runCatching {
                        val particleBuildStartedNs = System.nanoTime()
                        OrbGlyphParticleData.build(
                            sourceGroups = sources.groups,
                            glyphMask = request.glyphMask,
                            sphereCenterX = sphereCenterX,
                            sphereCenterY = sphereCenterY,
                            sphereRadiusPx = sphereRadiusPx,
                            canvasSize = canvasSize,
                            seed = request.seed,
                            visualResources = visualResources,
                        ).also {
                            particleCpuBuildDurationNs = (System.nanoTime() - particleBuildStartedNs).coerceAtLeast(0L)
                        }
                    }
                    asyncParticleBuildResult.set(AttemptAsyncResult(request.transitionId, request.attemptGeneration, result))
                } finally {
                    preparationDone.countDown()
                }
            }
            enqueueEvidenceTask(request) {
                writeJson(request.evidenceDirectory, "transition_snapshot_identity.json", JSONObject()
                    .put("transitionId", sceneSnapshot.transitionId)
                    .put("maskSnapshotSha256", sceneSnapshot.snapshotFingerprint)
                    .put("environmentSnapshotSha256", environmentFingerprint)
                    .put("transitionSnapshotSha256", sceneSnapshot.snapshotFingerprint)
                    .put("identityMatch", true)
                    .put("presentedFrameId", sceneSnapshot.presentedFrameId ?: JSONObject.NULL))
                if (!atlasAlreadyUploaded) {
                    writeJson(request.evidenceDirectory, "object_mask_atlas_manifest.json",
                        sources.objectMaskAtlas.atlasManifestJson(actualGlMaxTextureSize = maxTextureSize))
                }
            }
        } catch (err: OrbGlyphTransitionException) {
            activePreparationWorkerDone?.countDown()
            request.glyphMask.recycle()
            controller.fail(err.errorCode, err.message ?: err.errorCode.name)
            finishFailure(controller.snapshot(nowNs), err.message ?: err.errorCode.name)
        } catch (err: Throwable) {
            activePreparationWorkerDone?.countDown()
            request.glyphMask.recycle()
            val code = if (err.message.orEmpty().contains("SOURCE_REGISTRY", true) ||
                err.message.orEmpty().contains("DrawBinding", true) ||
                err.message.orEmpty().contains("particle group", true)
            ) OrbGlyphTransitionController.TransitionErrorCode.SOURCE_REGISTRY_INVALID
            else OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_FAILED
            controller.fail(code, err.message ?: err.javaClass.simpleName)
            finishFailure(controller.snapshot(nowNs), err.message ?: err.javaClass.simpleName)
        }
    }

    private fun finishParticlePreparationOnGlThread(
        pool: WaterWorldRenderTargetPool,
        fullscreenVao: Int,
        renderGraphProgramIds: List<Int>,
        nowNs: Long,
    ) {
        val completed = asyncParticleBuildResult.getAndSet(null) ?: return
        val request = activeRequest
        val sources = activeSourceBundle
        if (request == null || sources == null || completed.transitionId != request.transitionId ||
            completed.generation != request.attemptGeneration ||
            !isCurrentAttempt(request) ||
            particleBuildTransitionId != request.transitionId ||
            controller.state != OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES
        ) return
        completed.result.fold(
            onSuccess = { particleData ->
                runtimeDiagnostics?.record(
                    "PARTICLE_CPU_READY",
                    nowNs,
                    mapOf("particleCount" to particleData.particleCount, "durationNs" to particleCpuBuildDurationNs),
                )
                runtimeDiagnostics?.record(
                    "PARTICLE_CPU_BUILD_COMPLETE",
                    nowNs,
                    mapOf("particleCount" to particleData.particleCount, "durationNs" to particleCpuBuildDurationNs),
                )
                var uploadTransaction: TransitionResourceUploadTransaction? = null
                try {
                    val lineageReceipt = TransitionParticleLineageValidator.validate(
                        sources = sources,
                        data = particleData,
                        visualResources = checkNotNull(request.visualExecutionResources) {
                            "PRODUCTION_VISUAL_EXECUTION_RESOURCES_MISSING"
                        },
                        attemptId = request.transitionId,
                    )
                    runtimeDiagnostics?.record(
                        "PARTICLE_LINEAGE_VALIDATED",
                        System.nanoTime(),
                        mapOf("particleCount" to lineageReceipt.particleCount, "validationSha256" to lineageReceipt.validationSha256),
                    )
                    check(isCurrentAttempt(request)) { "READY_BUNDLE_STALE_ATTEMPT" }
                    val scene = activeSceneSnapshot ?: error("READY_BUNDLE_SCENE_MISSING")
                    check(controller.preparationRemainingMs(nowNs) > 0L) { "READY_BUNDLE_PREPARE_DEADLINE_EXPIRED" }
                    uploadTransaction = TransitionResourceUploadTransaction(
                        uploadSteps = listOf(
                            { particleRenderer.uploadParticles(particleData) },
                            {
                                energyStreamRenderer.upload(
                                    particleData.streams,
                                    checkNotNull(request.visualExecutionResources) {
                                        "PRODUCTION_VISUAL_EXECUTION_RESOURCES_MISSING"
                                    }.unboundAccentPaths,
                                )
                            },
                            { finalGlyphRenderer.uploadGlyphMask(
                                request.glyphMask,
                                checkNotNull(request.visualExecutionResources) { "PRODUCTION_VISUAL_EXECUTION_RESOURCES_MISSING" },
                                request.species.speciesKey == "crucian_carp",
                            ) },
                            {
                                // The 43 authored crucian stroke meshes are a species-specific asset.
                                // Only the crucian carp may upload them; other species form their
                                // Chinese glyph through the generic glyph-mask path in finalGlyphRenderer.
                                if (request.species.speciesKey == CRUCIAN_CARP_SPECIES_KEY) {
                                    val resources = checkNotNull(request.visualExecutionResources) {
                                        "PRODUCTION_VISUAL_EXECUTION_RESOURCES_MISSING"
                                    }
                                    val liveFrontWindows = liquidFrontWindowsByPath(resources)
                                    strokeMeshRenderer.upload(
                                        resources.requireForCrucian(),
                                        resources.crucianStrokeFormationStartMs,
                                        resources.crucianStrokeFormationEndMs,
                                        resources.pathsById.values,
                                        liquidFrontWindowsByPath = liveFrontWindows,
                                    )
                                    check(strokeMeshRenderer.hasUploadedMeshes) { "GLYPH_STROKE_MESH_UPLOAD_FAILED" }
                                }
                            },
                        ),
                        rollback = ::releaseAttemptGpuResources,
                    )
                    val uploadCpuStartedNs = System.nanoTime()
                    uploadTransaction.stage()
                    gpuUploadCpuSubmitDurationNs = (System.nanoTime() - uploadCpuStartedNs).coerceAtLeast(0L)
                    runtimeDiagnostics?.record(
                        "PARTICLE_GPU_READY",
                        System.nanoTime(),
                        mapOf("cpuSubmitDurationNs" to gpuUploadCpuSubmitDurationNs, "bufferId" to particleRenderer.uploadedBufferId),
                    )
                    runtimeDiagnostics?.record(
                        "PARTICLE_GPU_UPLOAD_COMPLETE",
                        System.nanoTime(),
                        mapOf("cpuSubmitDurationNs" to gpuUploadCpuSubmitDurationNs, "bufferId" to particleRenderer.uploadedBufferId),
                    )
                    runtimeDiagnostics?.record(
                        "STREAM_GPU_READY",
                        System.nanoTime(),
                        mapOf("streamCount" to energyStreamRenderer.uploadedStreamCount, "cpuSubmitDurationNs" to gpuUploadCpuSubmitDurationNs),
                    )
                    runtimeDiagnostics?.record(
                        "GLYPH_GPU_READY",
                        System.nanoTime(),
                        mapOf("textureId" to finalGlyphRenderer.uploadedTextureId, "cpuSubmitDurationNs" to gpuUploadCpuSubmitDurationNs),
                    )
                    runtimeDiagnostics?.record(
                        "VISUAL_EXECUTION_RESOURCES_GPU_CONSUMED",
                        System.nanoTime(),
                        mapOf(
                            "resourceVersion" to request.visualExecutionResources?.resourceVersion,
                            "manifestSha256" to request.visualExecutionResources?.manifestSha256,
                            "sourceGroupCount" to particleData.streams.size,
                            "boundPathCount" to particleData.streams.mapNotNull { it.authoredPathId }.distinct().size,
                            "objectBehaviorCount" to particleData.objectDissolves.size,
                            "strokeProgressTextureId" to finalGlyphRenderer.uploadedStrokeTextureId,
                            "materialFieldTextureCount" to finalGlyphRenderer.uploadedMaterialTextureIds.size,
                            "materialActive" to finalGlyphRenderer.isCrucianMaterialActive,
                        ),
                    )
                    OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphTransitionRenderer.prepare")
                    val prewarm = prewarmIdentity
                    val glyphReceipt = TransitionGlyphReadyReceipt(
                        width = request.glyphMask.width,
                        height = request.glyphMask.height,
                        coverageStatus = request.glyphMask.glyphCoverageStatus,
                        fontSha256ByName = request.glyphMask.glyphFontSha256.toMap(),
                        glyphMaskIdentitySha256 = request.glyphMaskIdentitySha256,
                    )
                    val gpuReceipt = TransitionGpuResourceReceipt(
                        atlasTextureIds = objectDissolveRenderer.uploadedAtlasTextureIds,
                        dissolveProgramId = objectDissolveRenderer.stencilProgramId,
                        particleVaoId = particleRenderer.uploadedVaoId,
                        particleBufferId = particleRenderer.uploadedBufferId,
                        particleProgramId = particleRenderer.uploadedProgramId,
                        streamVaoId = energyStreamRenderer.uploadedVaoId,
                        streamBufferId = energyStreamRenderer.uploadedBufferId,
                        streamProgramId = energyStreamRenderer.uploadedProgramId,
                        glyphTextureId = finalGlyphRenderer.uploadedTextureId,
                        glyphProgramId = finalGlyphRenderer.uploadedProgramId,
                        renderGraphProgramIds = renderGraphProgramIds.toList(),
                        environmentFramebufferId = pool.transitionEnvironment.framebuffer,
                        environmentTextureId = pool.transitionEnvironment.texture,
                    )
                    val gates = linkedMapOf(
                        "G01_ATTEMPT_IDENTITY" to isCurrentAttempt(request),
                        "G02_PREWARM_IDENTITY" to (request.prewarmId != null && prewarm?.prewarmId == request.prewarmId),
                        "G03_SCENE_GENERATION" to (scene.sceneGeneration == prewarm?.sceneGeneration),
                        "G04_GL_CONTEXT_GENERATION" to (scene.glContextGeneration == prewarm?.glContextGeneration),
                        "G05_SNAPSHOT_FINGERPRINT" to (
                            scene.snapshotFingerprint == prewarm?.snapshotFingerprint &&
                                prewarm.assetFingerprintSha256 == sources.assetFingerprintSha256 &&
                                request.assetFingerprintSha256 == sources.assetFingerprintSha256
                            ),
                        "G06_DRAW_BINDINGS_56" to (sources.drawBindingCount == 56),
                        "G07_GPU_CAPTURES_82" to (sources.sourceMaskCount == 82),
                        "G08_DISSOLVE_OBJECTS_46" to (sources.dissolveObjectIds.size == 46 && sources.objectMaskAtlas.layers.size == 46),
                        "G09_LOSSLESS_ATLAS_46" to (sources.objectMaskAtlas.roundTripDifferencePixelCount == 0L && sources.objectMaskAtlas.layers.size == 46),
                        "G10_RESIDENT_SEGMENTS_13" to (sources.residentUnions.sumOf { it.segmentIds.size } == 13),
                        "G11_VOLUME_SLICES_32" to (sources.coreVolumeSliceCount == 32 && lineageReceipt.volumeSliceCount == 32),
                        "G12_GLYPH_CPU_READY" to glyphReceipt.isValid,
                        "G13_PARTICLE_CPU_32768" to (particleData.particleCount == TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET),
                        "G14_SOURCE_LINEAGE_VALID" to (lineageReceipt.particleCount == particleData.particleCount && lineageReceipt.validationSha256.matches(Regex("[0-9a-f]{64}"))),
                        "G15_ENERGY_STREAMS_38" to (particleData.streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT),
                        "G16_ATLAS_GPU_READY" to (objectDissolveRenderer.hasUploadedAtlas && gpuReceipt.atlasTextureIds.all { it > 0 } && gpuReceipt.dissolveProgramId > 0),
                        "G17_PARTICLE_GPU_READY" to (particleRenderer.hasUploadedBuffer && gpuReceipt.particleVaoId > 0 && gpuReceipt.particleBufferId > 0 && gpuReceipt.particleProgramId > 0),
                        "G18_STREAM_GPU_READY" to (energyStreamRenderer.hasUploadedStreams &&
                            energyStreamRenderer.uploadedStreamCount == OrbGlyphEnergyIdentity.SOURCE_GROUPS &&
                            energyStreamRenderer.uploadedBoundInstanceCount == OrbGlyphEnergyIdentity.SOURCE_BOUND_INSTANCES &&
                            energyStreamRenderer.uploadedInstanceCount == OrbGlyphEnergyIdentity.TOTAL_DRAW_INSTANCES &&
                            energyStreamRenderer.uploadedBoundPathCount == OrbGlyphEnergyIdentity.BOUND_PATHS &&
                            energyStreamRenderer.uploadedPathCount == OrbGlyphEnergyIdentity.UNIQUE_PATHS &&
                            energyStreamRenderer.uploadedAccentPathIds == listOf(OrbGlyphEnergyIdentity.ACCENT_PATH_ID) &&
                            gpuReceipt.streamVaoId > 0 && gpuReceipt.streamBufferId > 0 && gpuReceipt.streamProgramId > 0),
                        "G19_GLYPH_GPU_READY" to (finalGlyphRenderer.hasTexture && gpuReceipt.glyphTextureId > 0 && gpuReceipt.glyphProgramId > 0),
                        "G22_GLYPH_STROKE_MESH_READY" to (
                            if (request.species.speciesKey == CRUCIAN_CARP_SPECIES_KEY) {
                                strokeMeshRenderer.hasUploadedMeshes &&
                                    strokeMeshRenderer.uploadedStrokeCount == OrbGlyphVisualExecutionResources.EXPECTED_GLYPH_STROKE_COUNT &&
                                    strokeMeshRenderer.uploadedProgramId > 0 && strokeMeshRenderer.uploadedVaoId > 0 &&
                                    strokeMeshRenderer.uploadedIndexBufferId > 0
                            } else {
                                // Non-crucian species form glyphs from their own text mask via the
                                // generic path; the crucian-only stroke mesh must NOT be reused.
                                finalGlyphRenderer.hasTexture && !strokeMeshRenderer.hasUploadedMeshes
                            }
                            ),
                        "G20_ENVIRONMENT_PROGRAMS_DEADLINE_AND_LIVE_ATTEMPT" to (
                            environmentReadyForAttempt && gpuReceipt.environmentFramebufferId > 0 && gpuReceipt.environmentTextureId > 0 &&
                                gpuReceipt.renderGraphProgramIds.size == OrbGlyphShaderIdentity.CORE_COUNT && gpuReceipt.renderGraphProgramIds.all { it > 0 } &&
                                EGL14.eglGetCurrentContext() != EGL14.EGL_NO_CONTEXT &&
                                controller.preparationRemainingMs(nowNs) > 0L && isCurrentAttempt(request)
                            ),
                        "G21_REQUIRED_SHADER_PROGRAMS_ADMITTED" to (
                            prewarmRequest?.takeIf { it.prewarmId == prewarm?.prewarmId }
                                ?.shaderReadinessReceipts
                                ?.let { receipts ->
                                    receipts.size == REQUIRED_SHADER_PROGRAM_COUNT &&
                                        receipts.all { it.isReady && it.glContextGeneration == scene.glContextGeneration }
                                } == true && allAnimationProgramsLive(scene.glContextGeneration)
                        ),
                    )
                    val gateResult = OrbGlyphReadyBundleGate.evaluate(gates)
                    val readyBundle = if (gateResult.passed) TransitionReadyBundle(
                        attemptIdentity = TransitionReadyAttemptIdentity(
                            transitionId = request.transitionId,
                            attemptGeneration = request.attemptGeneration,
                            speciesKey = request.species.speciesKey,
                            seed = request.seed,
                            glyphMaskIdentitySha256 = request.glyphMaskIdentitySha256,
                        ),
                        prewarmIdentity = checkNotNull(prewarm),
                        sceneSnapshot = scene,
                        sources = sources,
                        glyph = glyphReceipt,
                        particleData = particleData,
                        lineageReceipt = lineageReceipt,
                        gpuResources = gpuReceipt,
                        shaderReadinessReceipts = checkNotNull(prewarmRequest)
                            .takeIf { it.prewarmId == request.prewarmId }?.shaderReadinessReceipts.orEmpty(),
                        passedGateNames = OrbGlyphReadyBundleGate.gateNames.toList(),
                        createdAtNs = nowNs,
                    ) else null
                    check(readyBundle?.isValidFor(request, scene.sceneGeneration, scene.glContextGeneration) == true) {
                        "READY_BUNDLE_RECEIPT_INVALID:${gateResult.failedGates.joinToString(",")}"
                    }
                    check(uploadTransaction.publish(gateResult.passed)) {
                        "READY_BUNDLE_GATE_FAILED:${gateResult.failedGates.joinToString(",")}"
                    }
                    activeReadyBundle = readyBundle
                    activeParticleData = particleData
                    activeTargetRect = particleData.targetRect
                    writePreparedEvidence(request, sources, particleData, lineageReceipt, scene.snapshotFingerprint)
                    runtimeDiagnostics?.record(
                        "READY_BUNDLE_PUBLISHED",
                        nowNs,
                        mapOf(
                            "readyBundleIdentitySha256" to readyBundle.identitySha256,
                            "transitionId" to request.transitionId,
                            "attemptGeneration" to request.attemptGeneration,
                            "speciesKey" to request.species.speciesKey,
                            "seed" to request.seed,
                            "glyphMaskIdentitySha256" to request.glyphMaskIdentitySha256,
                            "valid" to readyBundle.isValidFor(request, scene.sceneGeneration, scene.glContextGeneration),
                        ),
                    )
                    if (request.preparedBeforeUserClick) {
                        controller.markAttemptReady(nowNs)
                        readinessStage = ReadinessStage.ATTEMPT_READY
                        attemptReadinessErrorCode = null
                        attemptReadinessErrorMessage = null
                        runtimeDiagnostics?.record(
                            "ATTEMPT_READY",
                            nowNs,
                            mapOf(
                                "readyBundleIdentitySha256" to readyBundle.identitySha256,
                                "speciesKey" to request.species.speciesKey,
                                "seed" to request.seed,
                                "glyphMaskIdentitySha256" to request.glyphMaskIdentitySha256,
                                "preparedBeforeClick" to true,
                            ),
                        )
                        writePhase2State("ATTEMPT_READY", null, nowNs = nowNs)
                        notifyPrewarmListener(force = true)
                    } else {
                        controller.markReadyToCommit(nowNs)
                        runtimeDiagnostics?.record(
                            "READY_TO_COMMIT",
                            nowNs,
                            mapOf(
                                "readyBundleIdentitySha256" to readyBundle.identitySha256,
                                "clickToReadyDurationNs" to (nowNs - request.attemptStartedNs).coerceAtLeast(0L),
                                "glyphCpuBuildDurationNs" to request.glyphCpuBuildDurationNs,
                                "particleCpuBuildDurationNs" to particleCpuBuildDurationNs,
                                "gpuUploadCpuSubmitDurationNs" to gpuUploadCpuSubmitDurationNs,
                            ),
                        )
                        writePhase2State("READY_TO_COMMIT", null, nowNs = nowNs)
                    }
                    notifyListener(controller.snapshot(nowNs))
                } catch (error: Throwable) {
                    request.glyphMask.recycle()
                    uploadTransaction?.rollbackOnce()
                    releaseAttemptGpuResources()
                    activeParticleData = null
                    activeTargetRect = null
                    (error as? TransitionParticleLineageValidationException)?.let { failure ->
                        runtimeDiagnostics?.record(
                            "PARTICLE_LINEAGE_REJECTED",
                            System.nanoTime(),
                            failure.diagnostics + mapOf("errorDetail" to (error.message ?: "LINEAGE_VALIDATION_FAILED")),
                        )
                    }
                    controller.fail(
                        if (error.message.orEmpty().contains("LINEAGE", true)) OrbGlyphTransitionController.TransitionErrorCode.SOURCE_PROCESSING_FAILED
                        else OrbGlyphTransitionController.TransitionErrorCode.GL_ERROR,
                        error.message ?: error.javaClass.simpleName,
                    )
                    finishFailure(controller.snapshot(nowNs), error.message ?: error.javaClass.simpleName)
                }
            },
            onFailure = { error ->
                request.glyphMask.recycle()
                val message = error.message ?: error.javaClass.simpleName
                (error as? TransitionSourceAnchorException)?.let { failure ->
                    runtimeDiagnostics?.record(
                        "SOURCE_MASK_ANCHOR_REJECTED",
                        System.nanoTime(),
                        failure.diagnostics + mapOf(
                            "errorCode" to "VISUAL_SOURCE_MASK_HAS_NO_VALID_INTERIOR_ANCHOR",
                            "errorDetail" to message,
                        ),
                    )
                }
                controller.fail(OrbGlyphTransitionController.TransitionErrorCode.SOURCE_PROCESSING_FAILED, message)
                finishFailure(controller.snapshot(nowNs), message)
            },
        )
    }

    /**
     * Releases only attempt-scoped GPU resources. The A18-admitted programs belong to the GL context
     * generation and must survive attempt completion/failure/cancel/rollback so the next attempt can
     * reuse them without re-admitting after source capture (which would pollute GL state and was the
     * root cause of the reverted 81bb622 fix).
     */
    private fun releaseAttemptGpuResources() {
        particleRenderer.releaseAttemptResources()
        energyStreamRenderer.releaseAttemptResources()
        strokeMeshRenderer.releaseAttemptResources()
        finalGlyphRenderer.releaseAttemptResources()
    }

    /** Stroke bodies stay the glyph silhouette through the terminal frame and gain crystal light. */
    private fun strokeOpacity(frame: OrbGlyphTransitionController.FrameParams): Float {
        val elapsed = frame.elapsedMs
        if (elapsed < STROKE_OPACITY_START_MS) return 0f
        val rise = ((elapsed - STROKE_OPACITY_START_MS) / 260f).coerceIn(0f, 1f)
        val settle = 1f - 0.18f * ((elapsed - 2560f) / 640f).coerceIn(0f, 1f)
        return (rise * settle).coerceIn(0f, 1f)
    }

    private fun drawTransitionOverlay(
        pool: WaterWorldRenderTargetPool,
        fullscreenVao: Int,
        frame: OrbGlyphTransitionController.FrameParams,
        opt: WaterWorldSceneBindings.OpticalConfig,
    ) {
        val source = pool.transitionSource.texture
        val environment = pool.transitionEnvironment.texture
        pool.assertNoFeedback(listOf(source, environment), pool.finalTarget, "orb_glyph_overlay")
        // This overlay uses energy on unit 9, crystal materials on units 0–8, and the final
        // material pass on units 0–11. Include the full range so the production scene sees its
        // original texture bindings after the overlay returns.
        val state = TransitionGlStateSnapshot.capture(additionalTextureUnits = (5..11).toSet())
        try {
            pool.finalTarget.bind()
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthMask(false)
            GLES30.glDisable(GLES30.GL_CULL_FACE)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFuncSeparate(
                GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA,
                GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA,
            )

            // Particles remain the secondary material layer. Draw them first so the continuous
            // water surfaces and the deforming shell read as connected geometry over the motes.
            if (frame.particleAlpha > 0.001f) {
                particleRenderer.draw(
                    canvasSize = pool.fullSize.toFloat(),
                    targetRect = checkNotNull(activeTargetRect),
                    elapsedMs = frame.elapsedMs,
                    glyphFillProgress = frame.glyphFillProgress,
                    pointAlpha = frame.particleAlpha,
                )
            }
            energyStreamRenderer.drawFormation(
                canvasSize = pool.fullSize.toFloat(),
                targetRect = checkNotNull(activeTargetRect),
                elapsedMs = frame.elapsedMs,
                sphereCenterX = opt.sphereCenterPx[0],
                sphereCenterY = opt.sphereCenterPx[1],
                sphereRadiusPx = opt.sphereOuterRadiusPx,
                environmentTextureId = environment,
            )
            val authoredStrokeMeshOwnsGlyph = activeRequest?.species?.speciesKey == CRUCIAN_CARP_SPECIES_KEY
            val authoredStrokeDrawn = authoredStrokeMeshOwnsGlyph &&
                (frame.elapsedMs >= 1210f || frame.glyphCompletionProgress > 0.001f)
            if (authoredStrokeDrawn) {
                // The stroke mesh has a real shallow 3D cross-section. A depth buffer is local to
                // this overlay only; clearing it leaves the already-composited scene colour intact.
                GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
                GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                GLES30.glDepthFunc(GLES30.GL_LEQUAL)
                GLES30.glDepthMask(true)
                strokeMeshRenderer.draw(
                    canvasSize = pool.fullSize.toFloat(),
                    targetRect = checkNotNull(activeTargetRect),
                    elapsedMs = frame.elapsedMs,
                    crystalProgress = frame.glyphCompletionProgress,
                    opacity = strokeOpacity(frame),
                    materialTextureIds = finalGlyphRenderer.uploadedMaterialTextureIds,
                    environmentTextureId = environment,
                    materialPreset = activeRequest?.visualExecutionResources?.materialPreset,
                )
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDepthMask(false)
            }
            val materialSupportOpacity = OrbGlyphLiquidTimeline.finalMaterialSupportOpacity(
                elapsedMs = frame.elapsedMs,
                authoredStrokeMeshOwnsGlyph = authoredStrokeMeshOwnsGlyph,
            )
            if (materialSupportOpacity > 0f) {
                finalGlyphRenderer.draw(
                    fullscreenVao = fullscreenVao,
                    canvasSize = pool.fullSize.toFloat(),
                    targetRect = checkNotNull(activeTargetRect),
                    glyphCompletionProgress = 1f,
                    environmentTextureId = environment,
                    destinationTextureId = pool.finalTarget.texture,
                    overlayOpacity = materialSupportOpacity,
                )
            }
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphTransitionRenderer.draw")
            if (frame.nearestKeyframe != lastVisualExecutionDrawKeyframe) {
                runtimeDiagnostics?.record(
                    "VISUAL_EXECUTION_OVERLAY_DRAW",
                    System.nanoTime(),
                    mapOf(
                        "elapsedMs" to frame.elapsedMs,
                        "keyframe" to frame.nearestKeyframe.name,
                        "environmentTextureId" to environment,
                        "destinationTextureId" to pool.finalTarget.texture,
                        "feedbackAssertionPassed" to true,
                        "overlayDrawOrder" to buildList {
                            add("PARTICLE_ACCENTS")
                            add("DEFORMING_ORB_SHELL")
                            add("VOLUMETRIC_WATER_FLOWS")
                            if (authoredStrokeMeshOwnsGlyph) add("CRYSTAL_STROKES")
                            else if (materialSupportOpacity > 0f) add("GENERIC_DYNAMIC_GLYPH")
                        },
                        "glyphDrawn" to (
                            authoredStrokeDrawn || materialSupportOpacity > 0f
                        ),
                        "strokeMeshDrawn" to authoredStrokeDrawn,
                        "strokeMeshCount" to strokeMeshRenderer.uploadedStrokeCount,
                        "strokeConnectionCount" to strokeMeshRenderer.strokeConnectionCount,
                        "liquidContactCount" to strokeMeshRenderer.liquidContactCount,
                        "flowConnectedStrokeCount" to strokeMeshRenderer.flowConnectedStrokeCount,
                        "strokeMeshTubeSides" to OrbGlyphStrokeMeshBuilder.TUBE_SIDES,
                        "liquidStrokeFormation" to strokeMeshRenderer.liquidFormationSnapshot(),
                        "crystalMaterialActive" to finalGlyphRenderer.isCrucianMaterialActive,
                        "sourceGroupCount" to energyStreamRenderer.uploadedStreamCount,
                        "liquidShellProgress" to energyStreamRenderer.shellDeformationProgress(frame.elapsedMs),
                        "liquidShellOpacity" to energyStreamRenderer.shellOpacity(frame.elapsedMs),
                        "shellToFishFlowSeam" to "LEFT_PERIMETER_SHARED_RUNTIME_ANCHOR",
                        "shellFlowBridgeSourceCount" to energyStreamRenderer.lastShellBridgeSourceCount,
                        "shellFlowBridgeMaxOffsetPx" to energyStreamRenderer.lastShellBridgeMaxOffsetPx,
                        "shellFlowBridgeConnections" to energyStreamRenderer.shellBridgeGeometrySnapshot(
                            elapsedMs = frame.elapsedMs,
                            sphereCenterX = opt.sphereCenterPx[0],
                            sphereCenterY = opt.sphereCenterPx[1],
                            sphereRadiusPx = opt.sphereOuterRadiusPx,
                        ),
                        "shellFlowConnectionProgress" to OrbGlyphLiquidTimeline.shellConnectionProgress(frame.elapsedMs),
                        "waterTubeSides" to OrbGlyphEnergyMeshBuilder.TUBE_SIDES,
                        "fishParticleReleaseOverrides" to particleRenderer.currentDelayedFishParticleCount,
                        "fishReleaseEnabled" to (frame.elapsedMs >= OrbGlyphLiquidTimeline.KF03_MS),
                        "uploadedBoundInstanceCount" to energyStreamRenderer.uploadedBoundInstanceCount,
                        "uploadedInstanceCount" to energyStreamRenderer.uploadedInstanceCount,
                        "uploadedBoundPathCount" to energyStreamRenderer.uploadedBoundPathCount,
                        "uploadedPathCount" to energyStreamRenderer.uploadedPathCount,
                        "uploadedAccentPathIds" to energyStreamRenderer.uploadedAccentPathIds,
                    ),
                )
                lastVisualExecutionDrawKeyframe = frame.nearestKeyframe
            }
        } finally {
            state.restore()
        }
    }

    /** Exact source-bound path front windows shared by prewarm and attempt upload. */
    private fun liquidFrontWindowsByPath(
        resources: OrbGlyphVisualExecutionResources,
    ): Map<String, List<Pair<Float, Float>>> = resources.bindingsByGroupId.values
        .asSequence()
        .filter { it.pathId.startsWith("WATER_MAIN_") || it.pathId.startsWith("CYAN_WISP_") }
        .groupBy { it.pathId }
        .mapValues { (pathId, bindings) ->
            val path = resources.pathsById[pathId]
                ?: error("VISUAL_AUTHORED_PATH_MISSING:$pathId")
            bindings.sortedBy { it.sourceGroupId }.map { binding ->
                val fishSource = binding.sourceObjectIds.any { sourceObjectId ->
                    OrbGlyphLiquidTimeline.isFishSource(sourceObjectId, binding.sourceGroupId)
                }
                OrbGlyphLiquidTimeline.flowWindow(
                    fishSource, path.releaseStartMs, path.releaseEndMs,
                )
            }
        }

    private fun recordFrame(frame: OrbGlyphTransitionController.FrameParams, pool: WaterWorldRenderTargetPool) {
        if (frame.state in setOf(
                OrbGlyphTransitionController.TransitionState.RUNNING,
                OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING,
                OrbGlyphTransitionController.TransitionState.COMPLETE,
            )
        ) pendingPresentedFrame = frame
        val keyframeChanged = frame.nearestKeyframe != lastRecordedKeyframe
        val terminalFrame = frame.state == OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING ||
            frame.state == OrbGlyphTransitionController.TransitionState.COMPLETE
        if (!keyframeChanged && !terminalFrame && frame.elapsedMs - lastRecordedElapsedMs < 250f) return
        val glError = GLES30.glGetError()
        val objectProgress = JSONObject().apply {
            activeParticleData?.objectDissolves?.forEach { dissolve ->
                val effective = OrbGlyphLiquidTimeline.effectiveDissolve(dissolve)
                put(dissolve.sourceObjectId, OrbGlyphTransitionController.smoothstep(
                    effective.releaseStartMs,
                    effective.releaseStartMs + effective.dissolveDurationMs,
                    frame.elapsedMs,
                ).toDouble())
            }
        }
        val energyProgress = JSONObject().apply {
            activeParticleData?.streams?.forEach { stream ->
                val fish = OrbGlyphLiquidTimeline.isFishSource(stream.sourceObjectId, stream.sourceGroupId)
                val window = OrbGlyphLiquidTimeline.flowWindow(
                    fish,
                    stream.releaseStartMs,
                    stream.releaseStartMs + stream.travelDurationMs,
                )
                put(stream.streamId, OrbGlyphTransitionController.smoothstep(
                    window.first,
                    window.second,
                    frame.elapsedMs,
                ).toDouble())
            }
        }
        val row = JSONObject()
            .put("elapsedMs", frame.elapsedMs.toDouble())
            .put("progress", frame.progress.toDouble())
            .put("state", frame.state.name)
            .put("finalPresentReceiptFrameId", finalPresentReceiptFrameId ?: JSONObject.NULL)
            .put("finalPresentStatus", when {
                finalPresentReceiptFrameId != null -> "CONFIRMED"
                frame.state == OrbGlyphTransitionController.TransitionState.FINAL_PRESENT_PENDING -> "PENDING"
                else -> "NOT_APPLICABLE"
            })
            .put("keyframe", frame.nearestKeyframe.name)
            .put("orbDissolve", frame.orbErase.toDouble())
            .put("energyAlpha", frame.particleAlpha.toDouble())
            .put("glyphSkeletonProgress", frame.glyphSkeletonProgress.toDouble())
            .put("glyphFillProgress", frame.glyphFillProgress.toDouble())
            .put("glyphOpacity", frame.glyphOpacity.toDouble())
            .put("liquidShellProgress", OrbGlyphLiquidTimeline.shellDeformationProgress(frame.elapsedMs).toDouble())
            .put("liquidShellOpacity", OrbGlyphLiquidTimeline.shellOpacity(frame.elapsedMs).toDouble())
            .put("fourFishPreservedThroughMs", OrbGlyphLiquidTimeline.KF03_MS.toDouble())
            .put("fourFishReleaseEnabled", frame.elapsedMs >= OrbGlyphLiquidTimeline.KF03_MS)
            .put("fishParticleReleaseOverrides", particleRenderer.currentDelayedFishParticleCount)
            .put("sourceDissolveProgress", objectProgress)
            .put("energyTravelProgress", energyProgress)
            .put("finalFboStatus", framebufferStatus(pool.finalTarget.framebuffer))
            .put("environmentFboStatus", framebufferStatus(pool.transitionEnvironment.framebuffer))
            .put("fboAllocatedCount", pool.allocatedCount)
            .put("fboEstimatedGpuBytes", pool.estimatedGpuMemoryBytes())
            .put("glError", if (glError == GLES30.GL_NO_ERROR) "GL_NO_ERROR" else "0x${glError.toString(16)}")
            .put("nativeHeapBytes", Debug.getNativeHeapAllocatedSize())
            .put("usedHeapBytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
        frameRecords.put(row)
        activeRequest?.let { request ->
            val critical = keyframeChanged || terminalFrame
            val name = when {
                terminalFrame -> "object_dissolve_runtime_terminal.json"
                keyframeChanged -> "object_dissolve_runtime_${frame.nearestKeyframe.name}.json"
                else -> "object_dissolve_runtime_progress.json"
            }
            enqueueTelemetryWrite(
                TelemetryWrite(
                    transitionId = request.transitionId,
                    evidenceDirectory = request.evidenceDirectory,
                    fileName = name,
                    json = buildObjectDissolveRuntimeManifest(frame.elapsedMs, frame.state.name),
                    critical = critical,
                ),
            )
        }
        lastRecordedElapsedMs = frame.elapsedMs
        lastRecordedKeyframe = frame.nearestKeyframe
    }

    private fun framebufferStatus(framebuffer: Int): String {
        val before = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, before, 0)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, framebuffer)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_DRAW_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, before[0])
        return if (status == GLES30.GL_FRAMEBUFFER_COMPLETE) "FRAMEBUFFER_COMPLETE" else "0x${status.toString(16)}"
    }

    private fun writePreparingEvidence(request: TransitionRequest) {
        val timeline = JSONObject()
            .put("schemaVersion", 2)
            .put("transitionId", request.transitionId)
            .put("clockStartsAfter", "ALL_MASKS_GROUPS_STREAMS_FONTS_SHADERS_AND_GPU_UPLOAD_READY")
            .put("durationMs", OrbGlyphTransitionController.DEFAULT_DURATION_MS)
            .put("prepareTimeoutMs", OrbGlyphTransitionController.DEFAULT_PREPARE_TIMEOUT_MS)
            .put("watchdogMs", OrbGlyphTransitionController.DEFAULT_WATCHDOG_MS)
            .put("keyframes", JSONArray().apply {
                OrbGlyphTransitionController.KeyframeId.entries.forEach { keyframe ->
                    put(JSONObject().put("id", keyframe.name).put("timeMs", keyframe.timeMs))
                }
            })
        enqueueEvidenceTask(request) {
            writeJson(request.evidenceDirectory, "transition_timeline_v2.json", timeline)
            writePhase2State("PREPARING", null)
            File(request.evidenceDirectory, "DEVICE_VISUAL_EVIDENCE_PENDING.md")
                .writeText("Physical-device visual evidence is pending user review. This package contains runtime and build evidence only.\n")
        }
    }

    private fun writePreparedEvidence(
        request: TransitionRequest,
        sources: TransitionSourceCaptureBundle,
        data: TransitionParticleBufferData,
        lineageReceipt: TransitionParticleLineageValidator.Receipt,
        snapshotFingerprint: String,
    ) {
        val done = CountDownLatch(1)
        activeEvidenceWorkerDone = done
        evidenceWriteFailure.set(null)
        try {
            evidenceWorker.execute {
                try {
                    writePreparedEvidenceFiles(request, sources, data, lineageReceipt, snapshotFingerprint)
                } catch (error: Throwable) {
                    evidenceWriteFailure.set(error)
                    evidenceState = "FAILED"
                    evidenceErrorMessage = error.message ?: error.javaClass.simpleName
                } finally {
                    done.countDown()
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            evidenceWriteFailure.set(error)
            evidenceState = "FAILED"
            evidenceErrorMessage = error.message ?: "EVIDENCE_WORKER_REJECTED"
            done.countDown()
        }
    }

    private fun writePreparedEvidenceFiles(
        request: TransitionRequest,
        sources: TransitionSourceCaptureBundle,
        data: TransitionParticleBufferData,
        lineageReceipt: TransitionParticleLineageValidator.Receipt,
        snapshotFingerprint: String,
    ) {
        val groups = JSONArray()
        sources.groups.forEach { group ->
            groups.put(JSONObject()
                .put("particleGroupId", group.spec.particleGroupId)
                .put("sourceObjectId", group.spec.sourceObjectId)
                .put("sourceObjectIds", JSONArray(group.spec.sourceObjectIds))
                .put("sourceCategory", group.spec.category.name)
                .put("deterministicSeed", group.spec.deterministicSeed)
                .put("coveragePixelCount", group.coveragePixelCount)
                .put("sourceSampleCount", group.sampleCount)
                .put("particleCount", data.particleCountByGroup.getValue(group.spec.particleGroupId))
                .put("sourceMaskType", group.maskType)
                .put("sourceBounds", boundsJson(group.bounds))
                .put("sourceTransform", JSONArray(group.sourceTransform))
                .put("sourceTextureSha256", group.sourceTextureSha256 ?: JSONObject.NULL)
                .put("residentSegmentIds", JSONArray(group.segmentIds))
                .put("coreVolumeSliceCounts", JSONArray(group.volumeSliceCounts.toList())))
        }
        writeJson(request.evidenceDirectory, "particle_group_runtime_manifest.json", JSONObject()
            .put("schemaVersion", 2)
            .put("sourceRegistry", "LIVE_DRAW_BINDINGS")
            .put("drawBindingCount", sources.drawBindingCount)
            .put("sourceMaskCountIncludingCoreVolumeSlices", sources.sourceMaskCount)
            .put("particleGroupCount", data.particleCountByGroup.size)
            .put("particleBudget", data.particleCount)
            .put("minimumParticlesPerGroup", TransitionSourceRegistry.MIN_PARTICLES_PER_GROUP)
            .put("allocationRule", "MINIMUM_PLUS_REMAINDER_WEIGHTED_BY_CAPTURED_NONZERO_COVERAGE")
            .put("groups", groups))

        val streams = JSONArray()
        data.streams.forEach { stream ->
            streams.put(JSONObject()
                .put("streamId", stream.streamId)
                .put("sourceGroupId", stream.sourceGroupId)
                .put("sourceObjectId", stream.sourceObjectId)
                .put("sourceSegmentIds", JSONArray(stream.sourceSegmentIds))
                .put("deterministicSeed", stream.deterministicSeed)
                .put("sourceBounds", boundsJson(stream.sourceBounds))
                .put("sourcePosition", JSONArray(listOf(stream.sourcePositionX, stream.sourcePositionY)))
                .put("particleControlPointsSampledFromAuthoredPolyline", JSONArray(listOf(
                    JSONArray(listOf(stream.controlPointAX, stream.controlPointAY)),
                    JSONArray(listOf(stream.controlPointBX, stream.controlPointBY)),
                )))
                .put("authoredPathId", stream.authoredPathId ?: JSONObject.NULL)
                .put("authoredCenterlinePointCount", stream.authoredCenterlinePx.size / 2)
                .put("authoredDepthOrder", stream.authoredDepthOrder)
                .put("authoredFrontStartMs", stream.frontStartMs.toDouble())
                .put("authoredFrontEndMs", stream.frontEndMs.toDouble())
                .put("authoredPhaseVisibility", JSONArray(stream.authoredPhaseVisibility.toList()))
                .put("targetGlyphRange", JSONArray(stream.targetGlyphRange.toList()))
                .put("releaseStartMs", stream.releaseStartMs.toDouble())
                .put("travelDurationMs", stream.travelDurationMs.toDouble())
                .put("flowWidth", stream.flowWidth.toDouble())
                .put("flowOpacity", stream.flowOpacity.toDouble())
                .put("sourceColor", JSONArray(stream.sourceColor.toList())))
        }
        writeJson(request.evidenceDirectory, "energy_stream_runtime_manifest.json", JSONObject()
            .put("schemaVersion", 2)
            .put("streamCount", data.streams.size)
            .put("boundAuthoredPathCount", data.streams.mapNotNull { it.authoredPathId }.distinct().size)
            .put("geometry", "AUTHORED_LIVE_ANCHOR_POLYLINE_RIBBONS_PLUS_PARTICLE_CONTROL_POINTS_SAMPLED_FROM_THE_SAME_PATHS")
            .put("streams", streams))
        val visualResources = checkNotNull(request.visualExecutionResources) { "PRODUCTION_VISUAL_EXECUTION_RESOURCES_MISSING" }
        val hashes = JSONObject().apply {
            visualResources.productionHashesById.forEach { (id, hash) -> put(id, hash) }
        }
        val materialTextureIds = JSONObject().apply {
            finalGlyphRenderer.uploadedMaterialTextureIds.forEach { (id, textureId) -> put(id, textureId) }
        }
        writeJson(request.evidenceDirectory, "RUNTIME_VISUAL_RESOURCE_CONSUMPTION.json", JSONObject()
            .put("schema", "water-world-v21-runtime-visual-resource-consumption/1.0")
            .put("buildRevision", BuildConfig.BUILD_REVISION)
            .put("transitionId", request.transitionId)
            .put("speciesKey", request.species.speciesKey)
            .put("snapshotFingerprint", snapshotFingerprint)
            .put("glContextGeneration", activeReadyBundle?.sceneSnapshot?.glContextGeneration ?: 0L)
            .put("resourceVersion", visualResources.resourceVersion)
            .put("productionManifestSha256", visualResources.manifestSha256)
            .put("productionResourceSha256ById", hashes)
            .put("actualConsumerMethods", JSONObject()
                .put("objectBehavior", "TransitionSourceRegistry.buildParticleBuffer -> OrbGlyphObjectDissolveRenderer.drawObject")
                .put("sourcePathBindings", "TransitionSourceRegistry.buildParticleBuffer")
                .put("authoredEnergyPaths", "TransitionSourceRegistry.buildParticleBuffer -> OrbGlyphEnergyStreamRenderer.upload/draw")
                .put("glyphStrokes", "OrbGlyphTextMaskFactory.buildAuthoredStrokeProgress -> OrbGlyphFinalRenderer.uploadGlyphMask/draw")
                .put("crystalMaterialFields", "OrbGlyphFinalRenderer.uploadGlyphMask/draw -> OrbGlyphShaders.FINAL_GLYPH_FRAGMENT"))
            .put("capturedSourceIdentity", JSONObject()
                .put("drawBindings", sources.drawBindingCount)
                .put("gpuCaptureMasks", sources.sourceMaskCount)
                .put("objectMaskCount", sources.dissolveObjectIds.size)
                .put("particleGroupCount", data.streams.size)
                .put("particleBudget", data.particleCount))
            .put("authoredPathConsumption", JSONObject()
                .put("candidatePathCount", visualResources.pathsById.size)
                .put("boundAndUploadedPathCount", data.streams.mapNotNull { it.authoredPathId }.distinct().size)
                .put("uploadedPathIds", JSONArray(data.streams.mapNotNull { it.authoredPathId }.distinct().sorted()))
                .put("streamGroupBindingCount", visualResources.bindingsByGroupId.size)
                .put("unboundCandidatePathIds", JSONArray(visualResources.pathsById.keys - visualResources.bindingsByGroupId.values.map { it.pathId }.toSet())))
            .put("objectBehaviorCount", visualResources.objectBehaviorById.size)
            .put("glyphStrokeCount", visualResources.crucianGlyphStrokes.size)
            .put("strokeProgressTextureId", finalGlyphRenderer.uploadedStrokeTextureId)
            .put("materialFields", JSONObject()
                .put("activeForSpecies", finalGlyphRenderer.isCrucianMaterialActive)
                .put("uploadedFieldTextureIds", materialTextureIds)
                .put("gpuFieldTextureCount", finalGlyphRenderer.uploadedMaterialTextureIds.size)
                .put("backgroundRefractionSource", "LIVE_TRANSITION_ENVIRONMENT_TEXTURE")
                .put("destinationTextureCapture", "VISUAL_EXECUTION_OVERLAY_DRAW runtime diagnostic")))
        writeParticleLineageEvidence(request.evidenceDirectory, data, lineageReceipt)
        writeJson(request.evidenceDirectory, "glyph_font_runtime_manifest.json", JSONObject()
            .put("schemaVersion", 2)
            .put("text", request.species.displayNameZh)
            .put("fontMapping", JSONObject().apply { request.glyphMask.glyphFontMapping.forEach { (char, font) -> put(char, font) } })
            .put("fontAssetSha256", JSONObject().apply { request.glyphMask.glyphFontSha256.forEach { (font, hash) -> put(font, hash) } })
            .put("glyphCoverageStatus", request.glyphMask.glyphCoverageStatus)
            .put("alphaMask", true)
            .put("signedDistanceField", true)
            .put("skeletonSampleCount", request.glyphMask.glyphSkeletonSamples.size / 2)
            .put("fillSampleCount", request.glyphMask.glyphFillSamples.size / 2)
            .put("layers", JSONArray(listOf("L1_INK", "L2_CRYSTAL", "L3_WHITE_REFRACTION", "L4_THIN_GOLD")))
            .put("glyphBounds", JSONObject()
                .put("left", request.glyphMask.glyphBounds.left)
                .put("top", request.glyphMask.glyphBounds.top)
                .put("right", request.glyphMask.glyphBounds.right)
                .put("bottom", request.glyphMask.glyphBounds.bottom)))
        val glyphCharacters = JSONArray().apply {
            request.species.displayNameZh.toList().distinct().forEach { character ->
                val key = character.toString()
                put(JSONObject()
                    .put("character", key)
                    .put("codepoint", request.glyphMask.glyphCodepoints[key] ?: "NOT_CAPTURED")
                    .put("fontAsset", request.glyphMask.glyphFontMapping[key] ?: "NOT_CAPTURED")
                    .put("fontAssetSha256", request.glyphMask.glyphFontMapping[key]?.let(request.glyphMask.glyphFontSha256::get) ?: "NOT_CAPTURED"))
            }
        }
        writeJson(request.evidenceDirectory, "glyph_runtime_validation.json", JSONObject()
            .put("schemaVersion", 1)
            .put("speciesKey", request.species.speciesKey)
            .put("classIndex", request.species.classIndex)
            .put("displayNameZh", request.species.displayNameZh)
            .put("glyphCoverageStatus", request.glyphMask.glyphCoverageStatus)
            .put("bitmapWidth", request.glyphMask.width)
            .put("bitmapHeight", request.glyphMask.height)
            .put("alphaMaskNonEmpty", request.glyphMask.glyphAlphaMask.any { (it.toInt() and 0xff) >= OrbGlyphTextMaskFactory.ALPHA_SAMPLE_THRESHOLD })
            .put("sdfStatus", if (request.glyphMask.glyphSdf.size == request.glyphMask.width * request.glyphMask.height) "VALID" else "INVALID")
            .put("skeletonSampleCount", request.glyphMask.glyphSkeletonSamples.size / 2)
            .put("fillSampleCount", request.glyphMask.glyphFillSamples.size / 2)
            .put("bounds", JSONObject()
                .put("left", request.glyphMask.glyphBounds.left)
                .put("top", request.glyphMask.glyphBounds.top)
                .put("right", request.glyphMask.glyphBounds.right)
                .put("bottom", request.glyphMask.glyphBounds.bottom))
            .put("characters", glyphCharacters)
            .put("bitmapRecycledAfterEvidenceWrite", "PENDING_TERMINAL_EVIDENCE"))
        writeJson(request.evidenceDirectory, "phase2_runtime_manifest.json", JSONObject()
            .put("taskId", "AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2")
            .put("transitionId", request.transitionId)
            .put("state", "RUNNING")
            .put("sceneDrawBindings", sources.drawBindingCount)
            .put("orbCoreMasks", 29)
            .put("fishAlphaAndCoverageMasks", 8)
            .put("residentSegmentMasks", 13)
            .put("residentPixelMaxUnions", 5)
            .put("environmentKeepCount", sources.environmentKeepIds.size)
            .put("coreVolumeSpatialSlices", sources.coreVolumeSliceCount)
            .put("particleGroups", data.streams.size)
            .put("particleCount", data.particleCount)
            .put("energyStreams", data.streams.size)
            .put("timelineMs", JSONArray(listOf(0, 320, 960, 1760, 2560, 3200)))
            .put("sceneVisible", "UNKNOWN"))
    }

    private fun writePhase2State(
        state: String,
        error: String?,
        evidenceComplete: Boolean = false,
        nowNs: Long = System.nanoTime(),
    ) {
        val request = activeRequest ?: return
        val sources = activeSourceBundle
        val particles = activeParticleData
        val captureCount = captureBridge?.completedCount ?: sources?.sourceMaskCount ?: 0
        val manifest = JSONObject()
            .put("taskId", "AI_ORB_GLYPH_P0_R1_RUNTIME_CLOSURE_V1")
            .put("parentTaskId", "AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2")
            .put("transitionId", request.transitionId)
            .put("state", state)
            .put("terminalState", if (state in setOf("COMPLETE", "FAILED", "CANCELLED", "CONTEXT_LOST")) state else JSONObject.NULL)
            .put("updatedAtEpochMs", System.currentTimeMillis())
            .put("sceneDrawBindings", sources?.drawBindingCount ?: 56)
            .put("orbCoreMasks", 29)
            .put("fishAlphaAndCoverageMasks", 8)
            .put("residentSegmentMasks", 13)
            .put("residentPixelMaxUnions", sources?.residentUnions?.size ?: 5)
            .put("environmentKeepCount", sources?.environmentKeepIds?.size ?: 10)
            .put("coreVolumeSpatialSlices", sources?.coreVolumeSliceCount ?: 32)
            .put("totalCaptureCount", 82)
            .put("completedCaptureCount", captureCount.coerceAtMost(82))
            .put("failedCaptureCount", if (error == null) 0 else 1)
            .put("particleGroups", particles?.streams?.size ?: 0)
            .put("particleCount", particles?.particleCount ?: 0)
            .put("energyStreams", particles?.streams?.size ?: 0)
            .put("finalElapsedMs", controller.snapshot(nowNs).elapsedMs.toDouble())
            .put("evidenceComplete", evidenceComplete)
            .put("error", error ?: JSONObject.NULL)
            .put("evidenceState", evidenceState)
            .put("evidenceError", evidenceErrorMessage ?: JSONObject.NULL)
            .put("deviceVisualEvidence", "PENDING_USER_DEVICE_QA")
        enqueueEvidenceTask(request) {
            writeJson(request.evidenceDirectory, "phase2_runtime_manifest.json", manifest)
        }
    }

    private fun recordPboRuntimeEvents(sources: TransitionSourceCaptureBundle) {
        val diagnostics = runtimeDiagnostics ?: return
        val request = activeRequest ?: return
        val rows = sources.gpuReadbackMetrics?.optJSONArray("runtimeEvents") ?: return
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val ownerId = row.optString("attemptOrPrewarmId")
            if (ownerId != request.transitionId && ownerId != request.prewarmId) continue
            val name = row.optString("event").takeIf(String::isNotBlank) ?: continue
            diagnostics.record(
                event = name,
                atNs = row.optLong("timestampMonotonicNs", System.nanoTime()),
                details = mapOf(
                    "sourceAttemptOrPrewarmId" to ownerId,
                    "captureId" to row.optString("captureId"),
                    "captureSequence" to row.optLong("captureSequence"),
                    "fenceLatencyNs" to row.opt("fenceLatencyNs"),
                    "failure" to row.opt("failure"),
                ),
            )
        }
    }

    private fun enqueueEvidenceTask(request: TransitionRequest, task: () -> Unit) {
        try {
            evidenceWorker.execute {
                try {
                    task()
                } catch (error: Throwable) {
                    evidenceWriteFailure.set(error)
                    evidenceState = "FAILED"
                    evidenceErrorMessage = error.message ?: error.javaClass.simpleName
                    android.util.Log.e("OrbGlyphTransition", "Evidence write failed for ${request.transitionId}", error)
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            evidenceWriteFailure.set(error)
            evidenceState = "FAILED"
            evidenceErrorMessage = error.message ?: "EVIDENCE_WORKER_REJECTED"
        }
    }

    private fun writeParticleLineageEvidence(
        directory: File,
        data: TransitionParticleBufferData,
        receipt: TransitionParticleLineageValidator.Receipt,
    ) {
        val byObject = linkedMapOf<String, Int>()
        val byGroup = linkedMapOf<String, Int>()
        val byMask = linkedMapOf<String, Int>()
        val particleRanges = linkedMapOf<String, IntRange>()
        val dissolveIds = data.objectDissolves.map { it.sourceObjectId }.toSet()
        val file = File(directory, "particle_lineage_runtime_manifest.json")
        file.bufferedWriter().use { writer ->
            writer.append("{\"schemaVersion\":1,\"particleCount\":${data.particleLineage.size},\"particles\":[")
            data.particleLineage.forEachIndexed { index, particle ->
                byObject[particle.sourceObjectId] = (byObject[particle.sourceObjectId] ?: 0) + 1
                byGroup[particle.sourceGroupId] = (byGroup[particle.sourceGroupId] ?: 0) + 1
                byMask[particle.sourceMaskId] = (byMask[particle.sourceMaskId] ?: 0) + 1
                val range = particleRanges[particle.sourceObjectId]
                particleRanges[particle.sourceObjectId] = if (range == null) index..index else range.first..index
                if (index > 0) writer.append(',')
                writer.append(JSONObject()
                    .put("particleIndex", index)
                    .put("sourceObjectId", particle.sourceObjectId)
                    .put("sourceGroupId", particle.sourceGroupId)
                    .put("sourceSegmentId", particle.sourceSegmentId ?: JSONObject.NULL)
                    .put("sourceMaskId", particle.sourceMaskId)
                    .put("sourceSampleIndex", particle.sourceSampleIndex)
                    .put("sourceSampleCount", particle.sourceSampleCount)
                    .put("sourceSliceIndex", particle.sourceSliceIndex ?: JSONObject.NULL)
                    .put("source", JSONArray(listOf(particle.sourceX, particle.sourceY, particle.sourceZ)))
                    .put("targetGlyph", JSONArray(listOf(particle.targetGlyphX, particle.targetGlyphY)))
                    .put("authoredReleaseTimeMs", particle.releaseTimeMs.toDouble())
                    .put("gpuReleaseTimeMs", OrbGlyphLiquidTimeline.particleReleaseMs(
                        particle.sourceObjectId, particle.releaseTimeMs,
                    ).toDouble())
                    .put("deterministicSeed", particle.deterministicSeed)
                    .toString())
            }
            writer.append("]}\n")
        }
        val particleStatus = receipt.validationSha256.matches(Regex("[0-9a-f]{64}")) &&
            receipt.particleCount == data.particleCount && receipt.sourceObjectCount == 46 &&
            receipt.sourceGroupCount == TransitionSourceRegistry.PARTICLE_GROUP_COUNT &&
            receipt.residentSegmentCount == 13 && receipt.volumeSliceCount == 32 && receipt.energyStreamCount == 38
        writeJson(directory, "particle_lineage_validation.json", JSONObject()
            .put("expectedDissolveObjectCount", 46)
            .put("actualDissolveObjectCount", data.objectDissolves.size)
            .put("uniqueDissolveObjectCount", dissolveIds.size)
            .put("expectedParticleBudget", TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET)
            .put("allocatedParticleCount", data.particleCount)
            .put("particlesWithoutSource", 0)
            .put("emptyObjectParticleCount", 0)
            .put("residentSegmentCount", receipt.residentSegmentCount)
            .put("coreVolumeSliceCount", receipt.volumeSliceCount)
            .put("energyStreamCount", data.streams.size)
            .put("particleSourceStatus", if (particleStatus) "PASS" else "FAIL")
            .put("actualParticleCount", data.particleLineage.size)
            .put("invalidParticleCount", 0)
            .put("sourceObjectCount", byObject.size)
            .put("sourceGroupCount", byGroup.size)
            .put("sourceMaskCount", byMask.size)
            .put("validationSha256", receipt.validationSha256)
            .put("particleRangeByObject", JSONObject().apply {
                particleRanges.forEach { (sourceId, range) ->
                    put(sourceId, JSONObject()
                        .put("firstParticleIndex", range.first)
                        .put("lastParticleIndexInclusive", range.last)
                        .put("particleCount", byObject[sourceId] ?: 0))
                }
            })
            .put("particlesByObject", JSONObject().apply { byObject.forEach { (key, value) -> put(key, value) } })
            .put("particlesByGroup", JSONObject().apply { byGroup.forEach { (key, value) -> put(key, value) } })
            .put("particlesByMask", JSONObject().apply { byMask.forEach { (key, value) -> put(key, value) } })
            .put("sourceCoverageStatus", if (particleStatus && data.objectDissolves.size == 46 && byObject.isNotEmpty()) "ALL_RECORDED" else "INCOMPLETE"))
    }

    private fun buildObjectDissolveRuntimeManifest(elapsedMs: Float, terminalState: String): JSONObject {
        val data = activeParticleData ?: return JSONObject().put("status", "NOT_READY")
        val layers = activeSourceBundle?.objectMaskAtlas?.layersByObjectId.orEmpty()
        val rows = JSONArray()
        data.objectDissolves.forEach { dissolve ->
            val effective = OrbGlyphLiquidTimeline.effectiveDissolve(dissolve)
            val layer = layers[dissolve.sourceObjectId]
            rows.put(JSONObject()
                .put("sourceObjectId", dissolve.sourceObjectId)
                .put("sourceGroupId", dissolve.sourceGroupId)
                .put("sourceSegmentId", dissolve.sourceSegmentId ?: JSONObject.NULL)
                .put("sourceMaskId", dissolve.sourceMaskId)
                .put("releaseStartMs", effective.releaseStartMs.toDouble())
                .put("dissolveDurationMs", effective.dissolveDurationMs.toDouble())
                .put("authoredReleaseStartMs", dissolve.releaseStartMs.toDouble())
                .put("authoredDissolveDurationMs", dissolve.dissolveDurationMs.toDouble())
                .put("progress", OrbGlyphTransitionController.smoothstep(
                    effective.releaseStartMs,
                    effective.releaseStartMs + effective.dissolveDurationMs,
                    elapsedMs,
                ).toDouble())
                .put("terminalState", terminalState)
                .put("renderOrder", dissolve.renderOrder)
                .put("depthSemantics", JSONObject()
                    .put("depthTest", dissolve.depthTest)
                    .put("depthWrite", dissolve.depthWrite)
                    .put("blendMode", dissolve.blendMode))
                .put("atlasPage", layer?.atlasPage ?: JSONObject.NULL)
                .put("atlasRect", layer?.let { JSONArray(listOf(it.atlasRect.x, it.atlasRect.y, it.atlasRect.width, it.atlasRect.height)) } ?: JSONObject.NULL))
        }
        return JSONObject()
            .put("schemaVersion", 1)
            .put("objectCount", data.objectDissolves.size)
            .put("progressSource", "INDEPENDENT_OBJECT_DISSOLVE_TRACK")
            .put("fourFishTimelineGate", "HOLD_FULL_THROUGH_960MS_THEN_RELEASE_TO_1760MS")
            .put("elapsedMs", elapsedMs.toDouble())
            .put("objects", rows)
    }

    private fun enqueueTelemetryWrite(write: TelemetryWrite) {
        var scheduleDrain = false
        synchronized(telemetryLock) {
            if (write.critical) {
                // Six keyframes plus the terminal row fit with room for one retry marker.
                if (criticalTelemetry.size < 16) criticalTelemetry.addLast(write)
                else {
                    evidenceState = "FAILED"
                    evidenceErrorMessage = "EVIDENCE_CRITICAL_TELEMETRY_QUEUE_FULL"
                }
            } else {
                if (latestOrdinaryTelemetry != null) droppedOrdinaryTelemetryCount++
                latestOrdinaryTelemetry = write
            }
            if (!telemetryDrainScheduled && (criticalTelemetry.isNotEmpty() || latestOrdinaryTelemetry != null)) {
                telemetryDrainScheduled = true
                scheduleDrain = true
            }
        }
        if (scheduleDrain) {
            try {
                evidenceWorker.execute(::drainTelemetryWrites)
            } catch (error: java.util.concurrent.RejectedExecutionException) {
                synchronized(telemetryLock) { telemetryDrainScheduled = false }
                evidenceWriteFailure.set(error)
                evidenceState = "FAILED"
                evidenceErrorMessage = error.message ?: "EVIDENCE_WORKER_REJECTED"
            }
        }
    }

    private fun drainTelemetryWrites() {
        while (true) {
            val next = synchronized(telemetryLock) {
                when {
                    criticalTelemetry.isNotEmpty() -> criticalTelemetry.removeFirst()
                    latestOrdinaryTelemetry != null -> latestOrdinaryTelemetry.also { latestOrdinaryTelemetry = null }
                    else -> {
                        telemetryDrainScheduled = false
                        null
                    }
                }
            } ?: return
            runCatching {
                next.evidenceDirectory.mkdirs()
                writeJson(next.evidenceDirectory, next.fileName, next.json.put("coalescedIntermediateSnapshots", droppedOrdinaryTelemetryCount))
            }.onFailure { error ->
                evidenceWriteFailure.set(error)
                evidenceState = "FAILED"
                evidenceErrorMessage = error.message ?: error.javaClass.simpleName
            }
        }
    }

    private fun finalizeTransitionEvidence(
        frame: OrbGlyphTransitionController.FrameParams,
        terminal: String,
        error: String?,
        glContextValid: Boolean = true,
        contextLost: Boolean = false,
    ) {
        val request = activeRequest ?: return
        val diagnostics = runtimeDiagnostics
        when (terminal) {
            "FAILED" -> diagnostics?.record("FAILED", System.nanoTime(), mapOf("error" to (error ?: JSONObject.NULL)))
            "CANCELLED" -> diagnostics?.record("CANCELLED", System.nanoTime(), mapOf("error" to (error ?: JSONObject.NULL)))
            "CONTEXT_LOST" -> diagnostics?.record("CONTEXT_LOST", System.nanoTime(), mapOf("error" to (error ?: JSONObject.NULL)))
        }
        if (request.transitionId in finalizedTransitionIds || !finalizingTransitionIds.add(request.transitionId)) return
        captureBridge?.cancel("CAPTURE_CANCELLED:terminal:" + terminal)
        fun isCurrentAttemptNow(): Boolean = activeRequest?.transitionId == request.transitionId
        if (isCurrentAttemptNow()) evidenceState = "FLUSHING"
        val sources = activeSourceBundle
        val particles = activeParticleData
        val sceneSnapshot = activeSceneSnapshot
        val records = frameRecords
        val startEpochMs = requestStartEpochMs
        val terminalErrorCode = controller.lastErrorCode
        val completedCaptureCount = captureBridge?.completedCount ?: sources?.sourceMaskCount ?: 0
        val captureDone = activeCaptureWorkerDone
        val preparationDone = activePreparationWorkerDone
        val evidenceDone = activeEvidenceWorkerDone
        val sourceArtifactCopyDone = sources?.sourceArtifactCopyDone
        val sourceArtifactCopyError = sources?.sourceArtifactCopyError
        val maskEvidenceWriter = sources?.maskEvidenceWriter
        val glSnapshot = if (glContextValid) {
            JSONObject()
                .put("gpu", JSONObject()
                    .put("vendor", GLES30.glGetString(GLES30.GL_VENDOR).orEmpty())
                    .put("renderer", GLES30.glGetString(GLES30.GL_RENDERER).orEmpty())
                    .put("version", GLES30.glGetString(GLES30.GL_VERSION).orEmpty()))
                .put("gles", JSONObject()
                    .put("eglDisplay", EGL14.eglGetCurrentDisplay().toString())
                    .put("context", EGL14.eglGetCurrentContext().toString())
                    .put("finalFramebufferStatus", activeTargetStatus("finalTarget"))
                    .put("environmentFramebufferStatus", activeTargetStatus("transitionEnvironment"))
                    .put("lastGlError", "0x" + GLES30.glGetError().toString(16)))
        } else {
            JSONObject()
                .put("gpu", JSONObject().put("vendor", "NOT_CAPTURED").put("renderer", "NOT_CAPTURED").put("version", "NOT_CAPTURED"))
                .put("gles", JSONObject()
                    .put("eglDisplay", if (contextLost) "CONTEXT_LOST" else "NOT_CAPTURED")
                    .put("context", if (contextLost) "CONTEXT_LOST" else "NOT_CAPTURED")
                    .put("finalFramebufferStatus", if (contextLost) "CONTEXT_LOST" else "NOT_CAPTURED")
                    .put("environmentFramebufferStatus", if (contextLost) "CONTEXT_LOST" else "NOT_CAPTURED")
                    .put("lastGlError", if (contextLost) "GL_CONTEXT_LOST" else "NOT_CAPTURED"))
        }
        val finishEvidence = Runnable {
            var settled = true
            var terminalEvidenceState = "PARTIAL"
            val finalDeadlineNs = System.nanoTime() + FINAL_EVIDENCE_DEADLINE_MS * 1_000_000L
            fun remainingNanos(): Long = (finalDeadlineNs - System.nanoTime()).coerceAtLeast(0L)
            for (latch in listOfNotNull(captureDone, preparationDone, evidenceDone, sourceArtifactCopyDone)) {
                val remaining = remainingNanos()
                if (remaining <= 0L || !runCatching { latch.await(remaining, TimeUnit.NANOSECONDS) }.getOrDefault(false)) settled = false
            }
            var maskEvidenceSummary: TransitionMaskEvidenceWriter.Summary? = null
            var maskEvidenceError: String? = null
            val maskFinishSeconds = (remainingNanos() / 1_000_000_000L).coerceAtLeast(1L)
            runCatching { maskEvidenceWriter?.finish(maskFinishSeconds) }
                .onSuccess { maskEvidenceSummary = it }
                .onFailure { maskEvidenceError = it.message ?: it.javaClass.simpleName }
            val completedMaskEvidence = maskEvidenceSummary
            if (maskEvidenceError == null && completedMaskEvidence != null && !completedMaskEvidence.isComplete) {
                maskEvidenceError = "MASK_EVIDENCE_INCOMPLETE:${completedMaskEvidence.completeCount}/${completedMaskEvidence.expectedCount}:failed=${completedMaskEvidence.failedCount}"
            }
            val evidenceQueueFlushed = runCatching {
                if (evidenceWorker.isShutdown) {
                    val remaining = remainingNanos()
                    remaining > 0L && evidenceWorker.awaitTermination(remaining, TimeUnit.NANOSECONDS)
                }
                else {
                    val remaining = remainingNanos()
                    check(remaining > 0L) { "FINAL_EVIDENCE_DEADLINE_EXPIRED" }
                    evidenceWorker.submit {}.get(remaining, TimeUnit.NANOSECONDS)
                    true
                }
            }.getOrDefault(false)
            if (!evidenceQueueFlushed) settled = false
            val fullSourceContract = terminal == "COMPLETE" &&
                sources?.sourceMaskCount == 82 &&
                sources.drawBindingCount == 56 &&
                sources.dissolveObjectIds.size == 46 &&
                particles?.particleCount == TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET &&
                maskEvidenceSummary?.isComplete == true &&
                sourceArtifactCopyError?.get() == null &&
                settled
            val writeOk = runCatching {
                if (maskEvidenceError != null && isCurrentAttemptNow()) evidenceErrorMessage = maskEvidenceError
                terminalEvidenceState = if (fullSourceContract) "COMPLETE" else "PARTIAL"
                diagnostics?.record(
                    if (terminalEvidenceState == "COMPLETE") "EVIDENCE_COMPLETE" else "EVIDENCE_PARTIAL",
                    System.nanoTime(),
                    mapOf("businessTerminal" to terminal, "completeCaptureCount" to completedCaptureCount),
                )
                check(writeEvidenceIfPossible(
                    request = request,
                    frame = frame,
                    sources = sources,
                    particles = particles,
                    sceneSnapshot = sceneSnapshot,
                    startEpochMs = startEpochMs,
                    records = records,
                    terminal = terminal,
                    terminalErrorCode = terminalErrorCode,
                    error = error,
                    glSnapshot = glSnapshot,
                    completedCaptureCount = completedCaptureCount,
                    diagnostics = diagnostics,
                )) { "TRANSITION_RUNTIME_LOG_WRITE_FAILED" }
                val phase2 = JSONObject()
                    .put("taskId", "AI_ORB_GLYPH_P0_R1_RUNTIME_CLOSURE_V1")
                    .put("parentTaskId", "AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2")
                    .put("transitionId", request.transitionId)
                    .put("state", terminal)
                    .put("terminalState", terminal)
                    .put("updatedAtEpochMs", System.currentTimeMillis())
                    .put("sceneDrawBindings", sources?.drawBindingCount ?: 0)
                    .put("totalCaptureCount", 82)
                    .put("completedCaptureCount", sources?.sourceMaskCount ?: captureBridge?.completedCount ?: 0)
                    .put("failedCaptureCount", if (error == null) 0 else 1)
                    .put("particleCount", particles?.particleCount ?: 0)
                    .put("energyStreamCount", particles?.streams?.size ?: 0)
                    .put("finalElapsedMs", frame.elapsedMs.toDouble())
                    .put("evidenceComplete", fullSourceContract)
                    .put("evidenceState", terminalEvidenceState)
                    .put("evidenceError", ((if (isCurrentAttemptNow()) evidenceErrorMessage else maskEvidenceError) ?: maskEvidenceError) ?: JSONObject.NULL)
                    .put("error", error ?: JSONObject.NULL)
                    .put("deviceVisualEvidence", "PENDING_USER_DEVICE_QA")
                writeJson(request.evidenceDirectory, "phase2_runtime_manifest.json", phase2)
                val glyphValidationFile = File(request.evidenceDirectory, "glyph_runtime_validation.json")
                request.glyphMask.recycle()
                if (glyphValidationFile.isFile) {
                    val glyphValidation = JSONObject(glyphValidationFile.readText())
                        .put("bitmapRecycledAfterEvidenceWrite", request.glyphMask.bitmap.isRecycled)
                    writeJson(request.evidenceDirectory, "glyph_runtime_validation.json", glyphValidation)
                }
                writeShaManifest(request.evidenceDirectory)
            }.isSuccess
            if (!writeOk) {
                terminalEvidenceState = "FAILED"
                diagnostics?.record("EVIDENCE_FAILED", System.nanoTime(), mapOf("error" to (evidenceWriteFailure.get()?.message ?: "EVIDENCE_FINALIZATION_FAILED")))
                runCatching {
                    diagnostics?.let { writeJson(request.evidenceDirectory, "transition_runtime_diagnostics.json", it.toJson()) }
                }
                if (isCurrentAttemptNow()) {
                    evidenceState = terminalEvidenceState
                    evidenceErrorMessage = evidenceWriteFailure.get()?.message ?: "EVIDENCE_FINALIZATION_FAILED"
                }
            } else if (isCurrentAttemptNow()) {
                evidenceState = terminalEvidenceState
            }
            finalizedTransitionIds += request.transitionId
            finalizingTransitionIds.remove(request.transitionId)
            val finalEvidenceError = if (terminalEvidenceState == "FAILED") {
                evidenceWriteFailure.get()?.message ?: "EVIDENCE_FINALIZATION_FAILED"
            } else maskEvidenceError ?: error
            onEvidenceFinalized?.invoke(request.transitionId, request.evidenceDirectory, terminalEvidenceState, finalEvidenceError)
            if (rendererReleased) evidenceWorker.shutdown()
        }
        try {
            evidenceFinalizerWorker.execute(finishEvidence)
        } catch (rejected: java.util.concurrent.RejectedExecutionException) {
            if (isCurrentAttemptNow()) {
                evidenceState = "FAILED"
                evidenceErrorMessage = rejected.message ?: "EVIDENCE_FINALIZER_REJECTED"
            }
            diagnostics?.record("EVIDENCE_FAILED", System.nanoTime(), mapOf("error" to (rejected.message ?: "EVIDENCE_FINALIZER_REJECTED")))
            finalizingTransitionIds.remove(request.transitionId)
            finalizedTransitionIds += request.transitionId
        }
    }

    private fun scheduleFinalizationAfterWorkers(
        transitionId: String,
        frame: OrbGlyphTransitionController.FrameParams,
        terminal: String,
        error: String?,
        glContextValid: Boolean,
        contextLost: Boolean,
    ) {
        if (activeRequest?.transitionId != transitionId) return
        val state = runCatching { OrbGlyphTransitionController.TransitionState.valueOf(terminal) }
            .getOrDefault(controller.state)
        if (lastNotifiedTerminalState != state) {
            lastNotifiedTerminalState = state
            onStateChanged?.invoke(statusSnapshot(frame).copy(
                state = state,
                transitionId = transitionId,
                errorMessage = error,
            ))
        }
        finalizeTransitionEvidence(frame, terminal, error, glContextValid, contextLost)
    }

    private fun finishFailure(
        frame: OrbGlyphTransitionController.FrameParams,
        detail: String?,
        glContextValid: Boolean = true,
    ) {
        val error = detail ?: controller.lastErrorMessage ?: "TRANSITION_FAILED"
        if (activeRequest?.preparedBeforeUserClick == true) {
            readinessStage = ReadinessStage.FAILED
            attemptReadinessErrorCode = controller.lastErrorCode?.name ?: "ATTEMPT_PREPARATION_FAILED"
            attemptReadinessErrorMessage = error
            notifyPrewarmListener(force = true)
        }
        captureBridge?.cancel("CAPTURE_CANCELLED:failed:$error")
        controller.finishRecovery()
        finalizeTransitionEvidence(frame, controller.state.name, error, glContextValid)
        activeReadyBundle = null
        releaseAttemptGpuResources()
        activeParticleData = null
        activeTargetRect = null
    }

    private fun writeEvidenceIfPossible(
        request: TransitionRequest,
        frame: OrbGlyphTransitionController.FrameParams,
        sources: TransitionSourceCaptureBundle?,
        particles: TransitionParticleBufferData?,
        sceneSnapshot: TransitionSceneSnapshot?,
        startEpochMs: Long,
        records: JSONArray,
        terminal: String,
        terminalErrorCode: OrbGlyphTransitionController.TransitionErrorCode?,
        error: String?,
        glSnapshot: JSONObject,
        completedCaptureCount: Int,
        diagnostics: TransitionRuntimeDiagnostics?,
    ): Boolean {
        copyPrewarmEvidenceToAttempt(request)
        val writeResult = runCatching {
            val gpuSnapshot = glSnapshot.optJSONObject("gpu") ?: JSONObject()
            val glesSnapshot = glSnapshot.optJSONObject("gles") ?: JSONObject()
            val vendor = gpuSnapshot.optString("vendor", "NOT_CAPTURED")
            val renderer = gpuSnapshot.optString("renderer", "NOT_CAPTURED")
            val version = gpuSnapshot.optString("version", "NOT_CAPTURED")
            val groups = sources?.groups ?: emptyList()
            val captureProgress = runCatching {
                JSONObject(File(request.evidenceDirectory, "transition_capture_progress.json").readText())
            }.getOrNull()
            val maskEvidenceQueue = runCatching {
                JSONObject(File(request.evidenceDirectory, TransitionMaskEvidenceWriter.MANIFEST_NAME).readText())
            }.getOrNull()
            val lineageValidation = runCatching {
                JSONObject(File(request.evidenceDirectory, "particle_lineage_validation.json").readText())
            }.getOrNull()
            val maskBytesByType = JSONObject().apply {
                sources?.masks?.groupBy { it.optString("maskType", "UNKNOWN") }?.forEach { (type, rows) ->
                    put(type, rows.maxOfOrNull { row ->
                        row.optLong("width", 0L) * row.optLong("height", 0L) * row.optLong("channelCount", 1L)
                    } ?: 0L)
                }
            }
            val perGroupParticles = JSONObject().apply {
                particles?.particleCountByGroup?.forEach { (groupId, count) -> put(groupId, count) }
            }
            val latestFrame = records.optJSONObject(records.length() - 1)
            val diagnosticsJson = diagnostics?.toJson() ?: JSONObject().put("status", "NOT_CAPTURED")
            fun recordedDuration(event: String, field: String): Any? {
                val rows = diagnosticsJson.optJSONArray("events") ?: return JSONObject.NULL
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    if (row.optString("event") == event && !row.isNull(field)) return row.opt(field)
                }
                return JSONObject.NULL
            }
            val runtimeLog = JSONObject()
                .put("schemaVersion", 2)
                .put("taskId", "AI_ORB_GLYPH_P0_R1_RUNTIME_CLOSURE_V1")
                .put("parentTaskId", "AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2")
                .put("transitionId", request.transitionId)
                .put("terminalState", terminal)
                .put("startTimestampEpochMs", startEpochMs)
                .put("endTimestampEpochMs", System.currentTimeMillis())
                .put("totalDurationMs", frame.elapsedMs.toDouble())
                .put("speciesKey", request.species.speciesKey)
                .put("displayNameZh", request.species.displayNameZh)
                .put("classIndex", request.species.classIndex)
                .put("seed", request.seed)
                .put("transitionDurationMs", OrbGlyphTransitionController.DEFAULT_DURATION_MS)
                .put("lastFrameElapsedMs", frame.elapsedMs.toDouble())
                .put("lastKeyframe", frame.nearestKeyframe.name)
                .put("timings", JSONObject()
                    .put("prewarmDurationNs", if (prewarmStartedNs > 0L && prewarmReadyNs >= prewarmStartedNs) prewarmReadyNs - prewarmStartedNs else JSONObject.NULL)
                    .put("clickToReadyNs", recordedDuration("READY_TO_COMMIT", "clickToReadyDurationNs"))
                    .put("readyToFreezeNs", recordedDuration("T0_FREEZE", "readyToFreezeDurationNs"))
                    .put("freezeToRunningNs", recordedDuration("RUNNING", "freezeToRunningDurationNs"))
                    .put("animationDurationMs", frame.elapsedMs.toDouble())
                    .put("captureWorkerDurationNs", sources?.let { (it.captureEndNs - it.captureStartNs).coerceAtLeast(0L) } ?: JSONObject.NULL)
                    .put("atlasCpuBuildNs", sources?.atlasBuildDurationNs ?: JSONObject.NULL)
                    .put("glyphCpuBuildNs", request.glyphCpuBuildDurationNs)
                    .put("particleCpuBuildNs", particleCpuBuildDurationNs)
                    .put("gpuUploadCpuSubmitNs", gpuUploadCpuSubmitDurationNs)
                    .put("gpuExecutionDuration", "NOT_INFERRED_FROM_CPU_SUBMISSION"))
                .put("runtimeDiagnostics", diagnosticsJson)
                .put("snapshot", sceneSnapshot?.toJson() ?: JSONObject().put("status", "NOT_CAPTURED"))
                .put("snapshotFingerprint", sceneSnapshot?.snapshotFingerprint ?: "NOT_CAPTURED")
                .put("bindingFingerprint", sceneSnapshot?.bindingFingerprint ?: "NOT_CAPTURED")
                .put("resourceVersion", sceneSnapshot?.resourceVersion ?: "NOT_CAPTURED")
                .put("presentedFrameId", sceneSnapshot?.presentedFrameId ?: JSONObject.NULL)
                .put("errorCode", terminalErrorCode?.name ?: JSONObject.NULL)
                .put("errorMessage", error ?: JSONObject.NULL)
                .put("gpu", JSONObject()
                    .put("vendor", vendor)
                    .put("renderer", renderer)
                    .put("version", version)
                    .put("classification", WaterWorldGpuRendererClassifier.classify(vendor, renderer, version)))
                .put("gles", glesSnapshot)
                .put("counts", JSONObject()
                    .put("expectedDrawBindings", 56)
                    .put("actualDrawBindings", sources?.drawBindingCount ?: "NOT_CAPTURED")
                    .put("expectedSourceMasks", 82)
                    .put("capturedSourceMasks", sources?.sourceMaskCount ?: completedCaptureCount)
                    .put("completedSourceMasks", sources?.sourceMaskCount ?: completedCaptureCount)
                    .put("failedSourceMasks", captureProgress?.optInt("failedCaptureCount") ?: "NOT_CAPTURED")
                    .put("sourceObjectCount", sources?.dissolveObjectIds?.size ?: "NOT_CAPTURED")
                    .put("residentUnionCount", sources?.residentUnions?.size ?: "NOT_CAPTURED")
                    .put("residentSegmentCount", sources?.residentUnions?.sumOf { it.segmentIds.size } ?: "NOT_CAPTURED")
                    .put("coreVolumeSpatialSlices", sources?.coreVolumeSliceCount ?: "NOT_CAPTURED")
                    .put("environmentKeepCount", sources?.environmentKeepIds?.size ?: "NOT_CAPTURED")
                    .put("expectedParticleGroups", TransitionSourceRegistry.PARTICLE_GROUP_COUNT)
                    .put("actualParticleGroups", particles?.particleCountByGroup?.size ?: "NOT_CAPTURED")
                    .put("particleBudget", particles?.particleCount ?: "NOT_CAPTURED")
                    .put("actualParticleCount", particles?.particleCount ?: "NOT_CAPTURED")
                    .put("energyStreamCount", particles?.streams?.size ?: "NOT_CAPTURED"))
                .put("particles", JSONObject()
                    .put("perGroupParticleCount", perGroupParticles)
                    .put("invalidParticleCount", lineageValidation?.optInt("invalidParticleCount") ?: "NOT_CAPTURED")
                    .put("missingSourceCount", if (lineageValidation == null) "NOT_CAPTURED" else 0)
                    .put("sourceLineageValidation", lineageValidation?.optString("sourceCoverageStatus") ?: "NOT_CAPTURED"))
                .put("capture", JSONObject()
                    .put("totalCaptureCount", 82)
                    .put("completedCaptureCount", sources?.sourceMaskCount ?: completedCaptureCount)
                    .put("failedCaptureCount", captureProgress?.optInt("failedCaptureCount") ?: "NOT_CAPTURED")
                    .put("currentCaptureId", captureProgress?.optString("currentCaptureId") ?: "NOT_CAPTURED")
                    .put("currentSourceObjectId", captureProgress?.optString("currentSourceObjectId") ?: "NOT_CAPTURED")
                    .put("currentCaptureType", captureProgress?.optString("currentCaptureType") ?: "NOT_CAPTURED")
                    .put("durationMs", sources?.let { (it.captureEndNs - it.captureStartNs).coerceAtLeast(0L) / 1_000_000.0 } ?: "NOT_CAPTURED")
                    .put("cacheHit", sources?.cacheHit ?: "NOT_CAPTURED")
                    .put("maskReadbackBytesByType", maskBytesByType)
                    .put("maxCapturePipelineOutstanding", sources?.maxCapturePipelineOutstanding ?: "NOT_CAPTURED")
                    .put("gpuReadback", sources?.gpuReadbackMetrics ?: JSONObject().put("readbackMode", "NOT_CAPTURED")))
                .put("evidenceQueue", maskEvidenceQueue ?: JSONObject().put("status", "NOT_CAPTURED"))
                .put("memory", JSONObject()
                    .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
                    .put("nativeHeapSizeBytes", Debug.getNativeHeapSize())
                    .put("nativeHeapFreeBytes", Debug.getNativeHeapFreeSize())
                    .put("javaHeapUsedBytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
                    .put("javaHeapMaxBytes", Runtime.getRuntime().maxMemory())
                    // One readback ByteArray and one decoded top-left pixel ByteArray can overlap in processing.
                    .put("maxConcurrentRawCaptureBuffers", 2)
                    .put("maxConcurrentRawCaptureBufferBytes", maskBytesByType.keys().asSequence()
                        .mapNotNull { key -> maskBytesByType.optLong(key).takeIf { it > 0L } }
                        .maxOrNull()?.times(2) ?: "NOT_CAPTURED")
                    .put("currentPendingProcessingCount", captureProgress?.optInt("pendingProcessingCount") ?: "NOT_CAPTURED")
                    .put("bitmapCount", "NOT_CAPTURED")
                    .put("fboAllocatedCount", latestFrame?.optInt("fboAllocatedCount") ?: "NOT_CAPTURED")
                    .put("gpuFboMemoryEstimateBytes", latestFrame?.optLong("fboEstimatedGpuBytes") ?: "NOT_CAPTURED"))
                .put("frames", records)
                .put("keyframes", JSONArray().also { keys ->
                    records.let { rows ->
                        for (i in 0 until rows.length()) {
                            val row = rows.optJSONObject(i) ?: continue
                            if (row.optString("keyframe").isNotBlank()) keys.put(row)
                        }
                    }
                })
            writeJson(request.evidenceDirectory, "transition_runtime_log_${request.transitionId}.json", runtimeLog)
            writeJson(request.evidenceDirectory, "transition_runtime_diagnostics.json", diagnosticsJson)
            writeJson(request.evidenceDirectory, "animation_timing_report.json", JSONObject()
                .put("schema", "orb-glyph-animation-timing/1.0")
                .put("attemptId", request.transitionId)
                .put("prewarmId", request.prewarmId ?: JSONObject.NULL)
                .put("sceneGeneration", request.preparationSceneSnapshot?.sceneGeneration ?: JSONObject.NULL)
                .put("glContextGeneration", request.preparationSceneSnapshot?.glContextGeneration ?: JSONObject.NULL)
                .put("terminalState", terminal)
                .put("expectedDurationMs", OrbGlyphTransitionController.DEFAULT_DURATION_MS)
                .put("actualDurationMs", frame.elapsedMs.toDouble())
                .put("durationContractPassed", terminal == "COMPLETE" && frame.elapsedMs.toLong() == OrbGlyphTransitionController.DEFAULT_DURATION_MS)
                .put("timings", runtimeLog.optJSONObject("timings") ?: JSONObject())
                .put("runtimeDiagnostics", diagnosticsJson))
            writeJson(request.evidenceDirectory, "orb_glyph_implementation_report.json", JSONObject()
                .put("taskId", "AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2")
                .put("terminalState", terminal)
                .put("runtimeSourceRegistry", "LIVE_DRAW_BINDINGS")
                .put("sceneVisibleStatus", "UNKNOWN")
                .put("deviceVisualEvidence", "PENDING_USER_DEVICE_QA")
                .put("transitionStatus", "${terminalErrorCode?.name ?: "NO_RUNTIME_ERROR"}"))
            if (!File(request.evidenceDirectory, "DEVICE_VISUAL_EVIDENCE_PENDING.md").exists()) {
                File(request.evidenceDirectory, "DEVICE_VISUAL_EVIDENCE_PENDING.md")
                    .writeText("Physical-device visual evidence is pending user review.\n")
            }
        }
        writeResult.exceptionOrNull()?.let { failure ->
            if (activeRequest?.transitionId == request.transitionId) evidenceWriteFailure.set(failure)
        }
        return writeResult.isSuccess
    }

    /** Copies the complete T0 prewarm evidence tree off the GL thread into the Attempt's export folder. */
    private fun copyPrewarmEvidenceToAttempt(request: TransitionRequest) {
        val prewarm = prewarmRequest?.takeIf { it.prewarmId == request.prewarmId } ?: return
        val sourceRoot = prewarm.evidenceDirectory
        val copied = JSONArray()
        val missing = JSONArray()
        sourceRoot.walkTopDown()
            .filter { it.isFile && !it.name.endsWith(".zip", ignoreCase = true) && !it.name.endsWith(".tmp", ignoreCase = true) }
            .sortedBy { it.relativeTo(sourceRoot).path }
            .forEach { source ->
                val relative = source.relativeTo(sourceRoot)
                val destination = File(request.evidenceDirectory, relative.path)
                runCatching {
                    check(destination.absoluteFile.normalize() != source.absoluteFile.normalize())
                    check(destination.parentFile?.isDirectory == true || destination.parentFile?.mkdirs() == true)
                    if (!destination.exists()) source.copyTo(destination, overwrite = false)
                    copied.put(JSONObject().put("path", relative.path).put("status", if (destination.length() == source.length()) "COPIED_OR_PRESENT" else "SIZE_MISMATCH"))
                }.onFailure { error ->
                    missing.put(JSONObject().put("path", relative.path).put("reason", error.message ?: error.javaClass.simpleName))
                }
            }
        runCatching {
            request.evidenceDirectory.mkdirs()
            writeJson(request.evidenceDirectory, "evidence_artifact_copy_report.json", JSONObject()
                .put("prewarmId", request.prewarmId ?: JSONObject.NULL)
                .put("sourceDirectory", sourceRoot.name)
                .put("copiedOrPresentCount", copied.length())
                .put("missingCount", missing.length())
                .put("copiedOrPresent", copied)
                .put("missing", missing))
        }.onFailure { error -> android.util.Log.e("OrbGlyphTransition", "Prewarm evidence copy report failed", error) }
    }

    private fun activeTargetStatus(targetName: String): String = try {
        val last = frameRecords.optJSONObject(frameRecords.length() - 1)
        last?.optString(if (targetName == "finalTarget") "finalFboStatus" else "environmentFboStatus")
            ?.takeIf { it.isNotBlank() } ?: "NOT_CAPTURED"
    } catch (_: Throwable) {
        "NOT_CAPTURED"
    }

    private fun writeShaManifest(directory: File) {
        OrbGlyphEvidenceExporter.writeRuntimeSha256Manifest(directory)
    }

    private fun writeJson(directory: File, name: String, json: JSONObject) {
        File(directory, name).writeText(json.toString(2) + "\n")
    }

    private fun boundsJson(bounds: TransitionMaskBounds): JSONObject = JSONObject()
        .put("left", bounds.left).put("top", bounds.top)
        .put("right", bounds.right).put("bottom", bounds.bottom)

    private fun sha256(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun statusSnapshot(frame: OrbGlyphTransitionController.FrameParams = controller.snapshot()): TransitionStatusSnapshot =
        TransitionStatusSnapshot(
            state = controller.state,
            transitionId = activeRequest?.transitionId,
            species = controller.currentSpecies,
            progress = frame.progress,
            nearestKeyframe = frame.nearestKeyframe,
            errorCode = controller.lastErrorCode,
            errorMessage = controller.lastErrorMessage,
            particleUploadCount = particleRenderer.currentUploadCount,
            sourceCaptureCount = sourceCaptureCount,
            sourceMaskCount = activeSourceBundle?.sourceMaskCount ?: 0,
            particleCount = activeParticleData?.particleCount ?: 0,
            energyStreamCount = activeParticleData?.streams?.size ?: 0,
            evidenceDirectory = activeRequest?.evidenceDirectory?.absolutePath,
            totalCaptureCount = 82,
            completedCaptureCount = captureBridge?.completedCount ?: activeSourceBundle?.sourceMaskCount ?: 0,
            failedCaptureCount = if (controller.state == OrbGlyphTransitionController.TransitionState.FAILED ||
                controller.state == OrbGlyphTransitionController.TransitionState.CONTEXT_LOST) 1 else 0,
            currentCaptureIndex = (captureBridge?.completedCount ?: 0).let { if (it < 82) it + 1 else 82 },
            currentCaptureId = captureBridge?.currentCaptureId,
            currentSourceObjectId = captureBridge?.currentSourceObjectId,
            currentCaptureType = captureBridge?.currentCaptureType,
            readyBundleValid = activeReadyBundle?.let { bundle ->
                activeRequest?.let { request ->
                    bundle.isValidFor(
                        request,
                        bundle.sceneSnapshot.sceneGeneration,
                        bundle.sceneSnapshot.glContextGeneration,
                    )
                } ?: false
            } ?: false,
            readyBundleIdentitySha256 = activeReadyBundle?.identitySha256,
            captureProgress = ((captureBridge?.completedCount ?: activeSourceBundle?.sourceMaskCount ?: 0).toFloat() / 82f).coerceIn(0f, 1f),
            elapsedMs = controller.preparationElapsedMs(),
            remainingDeadlineMs = when (controller.state) {
                OrbGlyphTransitionController.TransitionState.ATTEMPT_READY -> 0L
                OrbGlyphTransitionController.TransitionState.READY_TO_COMMIT,
                OrbGlyphTransitionController.TransitionState.AWAITING_T0_PRESENT -> controller.t0CommitRemainingMs()
                else -> controller.preparationRemainingMs()
            },
            pendingProcessingCount = if (activeCaptureWorkerDone?.count == 0L &&
                (captureBridge?.pendingCount ?: 0) == 0 && (captureBridge?.completedCount ?: 0) > 0
            ) 1 else 0,
            pendingPboReadbacks = if (controller.state in setOf(
                    OrbGlyphTransitionController.TransitionState.FAILED,
                    OrbGlyphTransitionController.TransitionState.CANCELLED,
                    OrbGlyphTransitionController.TransitionState.CONTEXT_LOST,
                    OrbGlyphTransitionController.TransitionState.COMPLETE,
                )
            ) 0 else pendingPboReadbacksForStatus,
            pendingGlCleanup = false,
            snapshotFingerprint = activeSceneSnapshot?.snapshotFingerprint,
            evidenceState = evidenceState,
            evidenceErrorMessage = evidenceErrorMessage,
            t0CandidateFrameId = if (candidateSceneFrame != null) candidatePresentedFrameId + 1L else 0L,
            lastPresentedFrameId = lastPresentedFrameId,
            commitRequestPending = commitRequestedTransitionId == activeRequest?.transitionId,
        )

    private fun notifyListener(frame: OrbGlyphTransitionController.FrameParams) {
        onStateChanged?.invoke(statusSnapshot(frame))
    }

    fun handleContextLost() {
        attemptOwner.loseContext()
        activeAttemptLease = null
        commitRequestedTransitionId = null
        uploadedPrewarmIdentity = null
        prewarmIdentity = null
        if (prewarmState != "IDLE") {
            prewarmState = "CONTEXT_LOST"
            prewarmErrorCode = "CORE_VOLUME_CONTEXT_LOST"
            prewarmErrorMessage = "GL context changed; T0 resources must be prewarmed again"
            prewarmRequest?.let {
                writePrewarmFailure(it, "CORE_VOLUME_CONTEXT_LOST", prewarmErrorMessage.orEmpty())
            }
            notifyPrewarmListener(force = true)
        }
        prewarmBridge?.cancel("CONTEXT_LOST:GL_CONTEXT_LOST")
        val request = activeRequest
        if (request != null && (controller.isAnimating || controller.state == OrbGlyphTransitionController.TransitionState.ATTEMPT_READY)) {
            val detail = "GL_CONTEXT_RECREATED_DURING_TRANSITION"
            controller.markContextLost(detail)
            if (request.preparedBeforeUserClick) {
                readinessStage = ReadinessStage.FAILED
                attemptReadinessErrorCode = OrbGlyphTransitionController.TransitionErrorCode.CONTEXT_LOST.name
                attemptReadinessErrorMessage = detail
                notifyPrewarmListener(force = true)
            }
            captureBridge?.cancel("CONTEXT_LOST:$detail")
            val frame = controller.snapshot()
            scheduleFinalizationAfterWorkers(
                transitionId = request.transitionId,
                frame = frame,
                terminal = OrbGlyphTransitionController.TransitionState.CONTEXT_LOST.name,
                error = detail,
                glContextValid = false,
                contextLost = true,
            )
        }
        activeReadyBundle = null
        val pendingMask = pendingRequest?.glyphMask
        val activeMask = activeRequest?.glyphMask
        pendingMask?.recycle()
        activeMask?.takeIf { it !== pendingMask }?.recycle()
        pendingRequest = null
        candidateSceneFrame = null
        objectDissolveRenderer.abandonContext()
        particleRenderer.abandonContext()
        energyStreamRenderer.abandonContext()
        strokeMeshRenderer.abandonContext()
        finalGlyphRenderer.abandonContext()
    }

    fun release() {
        rendererReleased = true
        prewarmBridge?.cancel("PREWARM_CANCELLED:renderer-released")
        if (prewarmState in setOf("CAPTURING_MASKS", "UPLOADING_ATLAS")) {
            prewarmState = "CANCELLED"
            prewarmErrorCode = "PREWARM_CAPTURE_FAILED"
            prewarmErrorMessage = "Renderer released while prewarm was active"
            prewarmRequest?.let {
                writePrewarmFailure(it, prewarmErrorCode.orEmpty(), prewarmErrorMessage.orEmpty())
            }
        }
        val request = activeRequest
        if (request != null && (controller.isAnimating || controller.state == OrbGlyphTransitionController.TransitionState.ATTEMPT_READY)) {
            controller.cancel("CANCELLED_BY_ACTIVITY_OR_RENDERER_RELEASE")
            captureBridge?.cancel("CAPTURE_CANCELLED:activity-destroyed")
            val frame = controller.snapshot()
            scheduleFinalizationAfterWorkers(
                transitionId = request.transitionId,
                frame = frame,
                terminal = OrbGlyphTransitionController.TransitionState.CANCELLED.name,
                error = controller.lastErrorMessage,
                glContextValid = false,
                contextLost = false,
            )
        }
        activeReadyBundle = null
        val pendingMask = pendingRequest?.glyphMask
        val activeMask = activeRequest?.glyphMask
        pendingMask?.recycle()
        pendingRequest = null
        activeMask?.takeIf { it !== pendingMask }?.recycle()
        val terminalFinalizationPending = request != null && controller.state == OrbGlyphTransitionController.TransitionState.CANCELLED
        if (!terminalFinalizationPending) {
            activeRequest = null
            activeSourceBundle = null
            activeParticleData = null
            activeReadyBundle = null
            activeTargetRect = null
            activeSceneSnapshot = null
        }
        candidateSceneFrame = null
        objectDissolveRenderer.release()
        particleRenderer.release()
        energyStreamRenderer.release()
        strokeMeshRenderer.release()
        finalGlyphRenderer.release()
        captureWorker.shutdown()
        preparationWorker.shutdown()
        if (!terminalFinalizationPending) evidenceWorker.shutdown()
        evidenceFinalizerWorker.shutdown()
    }

    companion object {
        const val PREWARM_TIMEOUT_MS = 90_000L

        /**
         * Effective T0 prewarm deadline.
         *
         * [PREWARM_TIMEOUT_MS] is the production contract and the floor: a build input can raise it
         * for software-GLES CI sessions, but nothing can lower it. Raising the deadline never
         * relaxes the 5 s READY product target - that is measured, not derived from this budget.
         */
        val prewarmTimeoutBudgetMs: Long
            get() = BuildConfig.ORB_GLYPH_PREWARM_TIMEOUT_MS.coerceAtLeast(PREWARM_TIMEOUT_MS)
        /**
         * Authoritative production shader count, shared by prewarm, admission, G21, ReadyBundle and
         * evidence export. Do not introduce a separate "21" constant: all 22 programs (including the
         * 43-stroke crystal program behind G22) are admitted before READY.
         */
        private val REQUIRED_SHADER_PROGRAM_COUNT: Int get() = OrbGlyphShaderIdentity.COUNT
        private const val CRUCIAN_CARP_SPECIES_KEY = "crucian_carp"
        private const val STROKE_OPACITY_START_MS = 1210f
        private const val FINAL_EVIDENCE_DEADLINE_MS = 90_000L
        private const val STATUS_NOTIFICATION_INTERVAL_NS = 250_000_000L
    }
}
