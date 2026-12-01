package com.example.waterworld.transition

import android.opengl.EGL14
import android.opengl.GLES30
import android.os.Debug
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
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Post-final transition orchestration for Tab 3. All capture and upload work runs on the GL thread. */
internal class OrbGlyphTransitionRenderer {

    data class TransitionRequest(
        val species: DemoSpeciesCatalog.DemoSpecies,
        val glyphMask: OrbGlyphTextMaskFactory.GlyphMask,
        val seed: Long,
        val evidenceDirectory: File,
        val transitionId: String,
        val attemptStartedNs: Long = System.nanoTime(),
    )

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
        val snapshot: WaterWorldDynamicFrameSnapshot? = null,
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
        val captureProgress: Float = 0f,
        val elapsedMs: Long = 0L,
        val remainingDeadlineMs: Long = 0L,
        val pendingProcessingCount: Int = 0,
        val snapshotFingerprint: String? = null,
        val evidenceState: String = "IDLE",
        val evidenceErrorMessage: String? = null,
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
            .put("captureProgress", captureProgress.toDouble())
            .put("elapsedMs", elapsedMs)
            .put("remainingDeadlineMs", remainingDeadlineMs)
            .put("pendingProcessingCount", pendingProcessingCount)
            .put("snapshotFingerprint", snapshotFingerprint ?: JSONObject.NULL)
            .put("evidenceState", evidenceState)
            .put("evidenceErrorMessage", evidenceErrorMessage ?: JSONObject.NULL)
            .put("evidenceDirectory", evidenceDirectory ?: JSONObject.NULL)
    }

    val controller = OrbGlyphTransitionController()

    private val objectDissolveRenderer = OrbGlyphObjectDissolveRenderer()
    private val particleRenderer = OrbGlyphParticleRenderer()
    private val energyStreamRenderer = OrbGlyphEnergyStreamRenderer()
    private val finalGlyphRenderer = OrbGlyphFinalRenderer()

    @Volatile private var pendingRequest: TransitionRequest? = null
    @Volatile private var activeRequest: TransitionRequest? = null
    private var activeSourceBundle: TransitionSourceCaptureBundle? = null
    private var activeParticleData: TransitionParticleBufferData? = null
    private var activeTargetRect: OrbGlyphParticleData.TargetRect? = null
    private var candidateSceneFrame: WaterWorldDynamicFrameSnapshot? = null
    private var candidatePresentedFrameId: Long = 0L
    private var activeSceneSnapshot: TransitionSceneSnapshot? = null
    private var captureBridge: TransitionGlCaptureBridge? = null
    private val captureWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrbGlyphSourceCapture").apply { isDaemon = true }
    }
    private val preparationWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrbGlyphCpuPreparation").apply { isDaemon = true }
    }
    private val evidenceWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrbGlyphEvidenceWriter").apply { isDaemon = true }
    }
    private val asyncCaptureResult = AtomicReference<Pair<String, Result<TransitionSourceCaptureBundle>>?>(null)
    private val asyncParticleBuildResult = AtomicReference<Pair<String, Result<TransitionParticleBufferData>>?>(null)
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
    private var lastStatusNotificationNs = 0L
    private var frameRecords = JSONArray()
    @Volatile private var lastNotifiedTerminalState: OrbGlyphTransitionController.TransitionState? = null
    private var onStateChanged: ((TransitionStatusSnapshot) -> Unit)? = null
    private data class PrewarmRequest(
        val prewarmId: String,
        val evidenceDirectory: File,
        val sceneSnapshot: TransitionSceneSnapshot,
        val deadlineNs: Long,
    )
    @Volatile private var onPrewarmStateChanged: ((PrewarmStatusSnapshot) -> Unit)? = null
    @Volatile private var prewarmRequest: PrewarmRequest? = null
    @Volatile private var prewarmBridge: TransitionGlCaptureBridge? = null
    @Volatile private var prewarmResult = AtomicReference<Pair<String, Result<TransitionSourceCaptureBundle>>?>(null)
    @Volatile private var prewarmState: String = "IDLE"
    @Volatile private var prewarmIdentity: TransitionPrewarmIdentity? = null
    @Volatile private var uploadedPrewarmIdentity: TransitionPrewarmIdentity? = null
    @Volatile private var prewarmErrorCode: String? = null
    @Volatile private var prewarmErrorMessage: String? = null
    private var lastPrewarmNotificationNs = 0L
    @Volatile private var evidenceState: String = "IDLE"
    @Volatile private var evidenceErrorMessage: String? = null
    private val evidenceFinalizerWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OrbGlyphEvidenceFinalizer").apply { isDaemon = true }
    }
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

    fun setOnStateChangedListener(listener: ((TransitionStatusSnapshot) -> Unit)?) {
        onStateChanged = listener
    }

    fun setOnPrewarmStateChangedListener(listener: ((PrewarmStatusSnapshot) -> Unit)?) {
        onPrewarmStateChanged = listener
        notifyPrewarmListener(force = true)
    }

    fun prewarmStatusSnapshot(): PrewarmStatusSnapshot = prewarmStatus()

    /** Called on the GL thread after the deterministic T=0 scene was rendered off-screen. */
    fun requestPrewarm(prewarmId: String, evidenceDirectory: File, sceneSnapshot: TransitionSceneSnapshot) {
        require(prewarmId.isNotBlank() && sceneSnapshot.transitionId == prewarmId)
        require(sceneSnapshot.presentedFrameId == null) { "PREWARM_MUST_NOT_USE_PRESENTED_FRAME_ID" }
        val existing = prewarmRequest
        if (existing?.prewarmId == prewarmId && prewarmState in setOf("CAPTURING_MASKS", "READY")) return
        prewarmRequest = PrewarmRequest(
            prewarmId = prewarmId,
            evidenceDirectory = evidenceDirectory,
            sceneSnapshot = sceneSnapshot,
            deadlineNs = System.nanoTime() + PREWARM_TIMEOUT_MS * 1_000_000L,
        )
        prewarmBridge?.cancel("PREWARM_REPLACED")
        prewarmBridge = null
        prewarmIdentity = null
        uploadedPrewarmIdentity = null
        prewarmErrorCode = null
        prewarmErrorMessage = null
        prewarmResult.set(null)
        prewarmState = "CAPTURING_MASKS"
        notifyPrewarmListener(force = true)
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
            snapshot = request?.sceneSnapshot?.frame.takeIf { prewarmState == "READY" },
        )
    }

    private fun notifyPrewarmListener(force: Boolean = false) {
        val nowNs = System.nanoTime()
        if (!force && nowNs - lastPrewarmNotificationNs < 250_000_000L) return
        lastPrewarmNotificationNs = nowNs
        onPrewarmStateChanged?.invoke(prewarmStatus())
    }

    private fun servicePrewarm(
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
                prewarmErrorMessage = "T0 source prewarm exceeded ${PREWARM_TIMEOUT_MS}ms"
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
                    prewarmResult.set(request.prewarmId to result)
                }
            } catch (error: Throwable) {
                prewarmResult.set(request.prewarmId to Result.failure(error))
            }
        }

        if (nowNs >= request.deadlineNs && prewarmResult.get() == null) {
            bridge.cancel("PREWARM_TIMEOUT:${PREWARM_TIMEOUT_MS}ms")
        }
        bridge.serviceOne(captureOnGlThread, pollReadbacks)
        val completed = prewarmResult.getAndSet(null)
        if (completed != null && completed.first == request.prewarmId) {
            completed.second.fold(
                onSuccess = { sources ->
                    runCatching {
                        check(sources.sourceMaskCount == 82 && sources.drawBindingCount == 56)
                        check(sources.dissolveObjectIds.size == 46 && sources.objectMaskAtlas.layers.size == 46)
                        check(sources.residentUnions.sumOf { it.segmentIds.size } == 13)
                        check(sources.coreVolumeSliceCount == 32)
                        check(sources.sourceContractSha256.matches(Regex("[0-9a-f]{64}")))
                        val identity = TransitionPrewarmIdentity.from(
                            request.sceneSnapshot,
                            request.prewarmId,
                            sources.sourceContractSha256,
                        )
                        val maxTextureSize = objectDissolveRenderer.uploadAtlas(sources.objectMaskAtlas)
                        uploadedPrewarmIdentity = identity
                        prewarmIdentity = identity
                        prewarmState = "READY"
                        writePrewarmEvidence(request, identity, sources, maxTextureSize)
                    }.onFailure { error ->
                        prewarmState = "FAILED"
                        prewarmErrorCode = "PREWARM_CONTRACT_INVALID"
                        prewarmErrorMessage = error.message ?: error.javaClass.simpleName
                    }
                    notifyPrewarmListener(force = true)
                },
                onFailure = { error ->
                    prewarmState = if (error.message.orEmpty().contains("TIMEOUT", ignoreCase = true)) "TIMEOUT" else "FAILED"
                    prewarmErrorCode = if (prewarmState == "TIMEOUT") "PREWARM_TIMEOUT" else "PREWARM_CAPTURE_FAILED"
                    prewarmErrorMessage = error.message ?: error.javaClass.simpleName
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
            .put("prewarm", identity.toJson())
            .put("captureCount", sources.sourceMaskCount)
            .put("drawBindingCount", sources.drawBindingCount)
            .put("independentDissolveObjectCount", sources.dissolveObjectIds.size)
            .put("residentSegmentCount", sources.residentUnions.sumOf { it.segmentIds.size })
            .put("coreVolumeSliceCount", sources.coreVolumeSliceCount)
            .put("atlasPageCount", sources.objectMaskAtlas.pages.size)
            .put("atlasRoundTripDifferencePixelCount", sources.objectMaskAtlas.roundTripDifferencePixelCount)
            .put("atlasMaxTextureSize", maxTextureSize)
            .put("atlasUploadedBeforeUserClick", true)
            .put("glReadbackMode", "PBO_FENCE")
            .put("maxCapturePipelineOutstanding", sources.maxCapturePipelineOutstanding)
            .put("pboMetrics", sources.gpuReadbackMetrics ?: JSONObject())
        val write = Runnable {
            runCatching {
                request.evidenceDirectory.mkdirs()
                writeJson(request.evidenceDirectory, "prewarm_runtime_manifest.json", json)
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
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            Thread(write, "TransitionPrewarmEvidenceFallback").apply { isDaemon = true; start() }
        }
    }

    private fun writePrewarmFailure(request: PrewarmRequest, code: String, detail: String) {
        val json = JSONObject()
            .put("schemaVersion", 1)
            .put("state", prewarmState)
            .put("prewarmId", request.prewarmId)
            .put("snapshotFingerprint", request.sceneSnapshot.snapshotFingerprint)
            .put("presentedFrameId", JSONObject.NULL)
            .put("errorCode", code)
            .put("errorMessage", detail)
            .put("completedCaptureCount", prewarmBridge?.completedCount ?: 0)
            .put("totalCaptureCount", 82)
        val write = Runnable {
            runCatching {
                request.evidenceDirectory.mkdirs()
                writeJson(request.evidenceDirectory, "prewarm_runtime_manifest.json", json)
            }
        }
        try {
            evidenceWorker.execute(write)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            Thread(write, "TransitionPrewarmFailureEvidenceFallback").apply { isDaemon = true; start() }
        }
    }

    fun pauseClock(nowNs: Long = System.nanoTime()) = controller.pauseClock(nowNs)

    fun frameParamsForSceneDraw(nowNs: Long): OrbGlyphTransitionController.FrameParams = controller.update(nowNs)

    /** Runs one original scene draw with its own current object dissolve track, when the transition is active. */
    fun drawSceneObject(
        target: com.example.waterworld.WaterWorldRenderTarget,
        sourceObjectId: String,
        fullscreenVao: Int,
        frameParams: OrbGlyphTransitionController.FrameParams? = null,
        block: () -> Unit,
    ) {
        val particleData = activeParticleData
        val frame = frameParams ?: controller.update()
        if (particleData == null || frame.state !in setOf(
                OrbGlyphTransitionController.TransitionState.RUNNING,
                OrbGlyphTransitionController.TransitionState.COMPLETE,
            )
        ) {
            block()
            return
        }
        objectDissolveRenderer.drawObject(
            target = target,
            sourceObjectId = sourceObjectId,
            elapsedMs = frame.elapsedMs,
            dissolves = particleData.objectDissolves,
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
            if (controller.isAnimating) {
                controller.cancel("CANCELLED_BY_RETRIGGER:${request.transitionId}")
                val cancelledFrame = controller.update()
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
            }
            pendingRequest?.glyphMask?.takeIf { it !== previous.glyphMask }?.recycle()
        }
        pendingRequest = request
        activeRequest = request
        activeSourceBundle = null
        activeParticleData = null
        activeTargetRect = null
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
        lastNotifiedTerminalState = null
        controller.beginPreparing(request.species, nowNs = request.attemptStartedNs)
        val frame = controller.update(request.attemptStartedNs)
        notifyListener(frame)
    }

    fun reportPreGlFailure(
        code: OrbGlyphTransitionController.TransitionErrorCode,
        detail: String,
    ) {
        controller.fail(code, detail)
        controller.finishRecovery()
        val frame = controller.update()
        finalizeTransitionEvidence(frame, controller.state.name, detail, glContextValid = false)
        onStateChanged?.invoke(statusSnapshot(frame))
    }

    fun cancelAttempt(transitionId: String, detail: String, nowNs: Long = System.nanoTime()) {
        val request = activeRequest ?: return
        if (request.transitionId != transitionId || !controller.isAnimating) return
        captureBridge?.cancel("CAPTURE_CANCELLED:$detail")
        controller.cancel(detail)
        val frame = controller.update(nowNs)
        lastNotifiedTerminalState = OrbGlyphTransitionController.TransitionState.CANCELLED
        onStateChanged?.invoke(statusSnapshot(frame))
        finalizeTransitionEvidence(frame, OrbGlyphTransitionController.TransitionState.CANCELLED.name, detail)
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
        val pending = pendingRequest
        if (pending != null) {
            pendingRequest = null
            if (!frameSnapshot.staticReferenceMode || frameSnapshot.globalTimeSeconds != 0.0) {
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                    "SNAPSHOT_IDENTITY_MISMATCH:transition did not render T=0 static frame",
                )
                finishFailure(controller.update(nowNs), controller.lastErrorMessage)
            } else {
                require(pending.evidenceDirectory.mkdirs() || pending.evidenceDirectory.isDirectory)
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
                finishFailure(controller.update(nowNs), controller.lastErrorMessage)
            } else if (presentedFrameId > candidatePresentedFrameId) {
                val sceneSnapshot = try {
                    sceneSnapshotFactory(request.transitionId, frameSnapshot, presentedFrameId)
                } catch (error: Throwable) {
                    controller.fail(
                        OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                        error.message ?: "SNAPSHOT_IDENTITY_MISMATCH",
                    )
                    finishFailure(controller.update(nowNs), controller.lastErrorMessage)
                    null
                }
                if (sceneSnapshot != null) {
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
                            asyncCaptureResult.set(request.transitionId to result)
                        } finally {
                            workerDone.countDown()
                        }
                    }
                    enqueueEvidenceTask(request) {
                        writeJson(request.evidenceDirectory, "transition_scene_snapshot.json", sceneSnapshot.toJson())
                    }
                }
            }
        }

        if (controller.state == OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES) {
            if (controller.preparationExpired(nowNs)) {
                captureBridge?.cancel("SOURCE_CAPTURE_TIMEOUT:${controller.prepareTimeoutMs}ms")
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_TIMEOUT,
                    "SOURCE_CAPTURE_TIMEOUT:${controller.prepareTimeoutMs}ms",
                )
                finishFailure(controller.update(nowNs), controller.lastErrorMessage)
            } else {
                captureBridge?.serviceOne(captureOnGlThread, pollReadbacks)
                val ready = asyncCaptureResult.getAndSet(null)
                if (ready != null && ready.first == request?.transitionId) {
                    ready.second.fold(
                        onSuccess = { sources ->
                            val scene = activeSceneSnapshot
                            if (scene == null || scene.transitionId != request.transitionId || frameSnapshot !== scene.frame) {
                                controller.fail(
                                    OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH,
                                    "SNAPSHOT_IDENTITY_MISMATCH:source result does not match active scene",
                                )
                                finishFailure(controller.update(nowNs), controller.lastErrorMessage)
                            } else {
                                activeSourceBundle = sources
                                sourceCaptureCount++
                                prepareTransitionResourcesOnGlThread(
                                    request = request,
                                    sources = sources,
                                    sceneSnapshot = scene,
                                    pool = pool,
                                    opt = opt,
                                    fullscreenVao = fullscreenVao,
                                    environmentCapture = environmentCapture,
                                    nowNs = nowNs,
                                )
                            }
                        },
                        onFailure = { error ->
                            val message = error.message ?: error.javaClass.simpleName
                            val code = when {
                                message.contains("TIMEOUT", true) -> OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_TIMEOUT
                                message.contains("SNAPSHOT_IDENTITY_MISMATCH") -> OrbGlyphTransitionController.TransitionErrorCode.SNAPSHOT_IDENTITY_MISMATCH
                                message.contains("GPU_READBACK_FAILED") -> OrbGlyphTransitionController.TransitionErrorCode.GPU_READBACK_FAILED
                                message.contains("SOURCE_PROCESSING_FAILED") -> OrbGlyphTransitionController.TransitionErrorCode.SOURCE_PROCESSING_FAILED
                                else -> OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_FAILED
                            }
                            controller.fail(code, message)
                            finishFailure(controller.update(nowNs), message)
                        },
                    )
                }
            }
        }

        if (controller.state == OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES) {
            finishParticlePreparationOnGlThread(pool, fullscreenVao, nowNs)
        }

        var frame = controller.update(nowNs)
        if (controller.state == OrbGlyphTransitionController.TransitionState.RUNNING ||
            controller.state == OrbGlyphTransitionController.TransitionState.COMPLETE
        ) {
            recordFrame(frame, pool)
            try {
                drawTransitionOverlay(pool, fullscreenVao, frame)
            } catch (err: OrbGlyphTransitionException) {
                controller.fail(err.errorCode, err.message ?: err.errorCode.name)
                frame = controller.update(nowNs)
                finishFailure(frame, err.message ?: err.errorCode.name)
            } catch (err: Throwable) {
                controller.fail(
                    OrbGlyphTransitionController.TransitionErrorCode.GL_ERROR,
                    err.message ?: err.javaClass.simpleName,
                )
                frame = controller.update(nowNs)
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
            notifyListener(frame)
            finalizeTransitionEvidence(frame, terminalState.name, controller.lastErrorMessage)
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

    private fun prepareTransitionResourcesOnGlThread(
        request: TransitionRequest,
        sources: TransitionSourceCaptureBundle,
        sceneSnapshot: TransitionSceneSnapshot,
        pool: WaterWorldRenderTargetPool,
        opt: WaterWorldSceneBindings.OpticalConfig,
        fullscreenVao: Int,
        environmentCapture: (TransitionSceneSnapshot) -> String,
        nowNs: Long,
    ) {
        try {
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

            check(sources.dissolveObjectIds.size == 46 && sources.objectMaskAtlas.layers.size == 46) {
                "SOURCE_REGISTRY_INVALID:46 independent object mask layers missing"
            }
            val uploadedIdentity = uploadedPrewarmIdentity
            val atlasAlreadyUploaded = uploadedIdentity != null && uploadedIdentity.matches(sceneSnapshot) &&
                uploadedIdentity.sourceContractSha256 == sources.sourceContractSha256
            val maxTextureSize = if (atlasAlreadyUploaded) -1 else objectDissolveRenderer.uploadAtlas(sources.objectMaskAtlas)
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
                        OrbGlyphParticleData.build(
                            sourceGroups = sources.groups,
                            glyphMask = request.glyphMask,
                            sphereCenterX = sphereCenterX,
                            sphereCenterY = sphereCenterY,
                            sphereRadiusPx = sphereRadiusPx,
                            canvasSize = canvasSize,
                            seed = request.seed,
                        )
                    }
                    asyncParticleBuildResult.set(request.transitionId to result)
                } finally {
                    preparationDone.countDown()
                }
            }
            evidenceWorker.execute {
                runCatching {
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
                }.onFailure { error -> evidenceWriteFailure.set(error) }
            }
        } catch (err: OrbGlyphTransitionException) {
            activePreparationWorkerDone?.countDown()
            request.glyphMask.recycle()
            controller.fail(err.errorCode, err.message ?: err.errorCode.name)
            finishFailure(controller.update(nowNs), err.message ?: err.errorCode.name)
        } catch (err: Throwable) {
            activePreparationWorkerDone?.countDown()
            request.glyphMask.recycle()
            val code = if (err.message.orEmpty().contains("SOURCE_REGISTRY", true) ||
                err.message.orEmpty().contains("DrawBinding", true) ||
                err.message.orEmpty().contains("particle group", true)
            ) OrbGlyphTransitionController.TransitionErrorCode.SOURCE_REGISTRY_INVALID
            else OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_FAILED
            controller.fail(code, err.message ?: err.javaClass.simpleName)
            finishFailure(controller.update(nowNs), err.message ?: err.javaClass.simpleName)
        }
    }

    private fun finishParticlePreparationOnGlThread(
        pool: WaterWorldRenderTargetPool,
        fullscreenVao: Int,
        nowNs: Long,
    ) {
        val completed = asyncParticleBuildResult.getAndSet(null) ?: return
        val request = activeRequest
        val sources = activeSourceBundle
        if (request == null || sources == null || completed.first != request.transitionId ||
            particleBuildTransitionId != request.transitionId ||
            controller.state != OrbGlyphTransitionController.TransitionState.CAPTURING_SOURCES
        ) return
        completed.second.fold(
            onSuccess = { particleData ->
                try {
                    particleRenderer.uploadParticles(particleData)
                    energyStreamRenderer.upload(particleData.streams)
                    finalGlyphRenderer.uploadGlyphMask(request.glyphMask)
                    activeParticleData = particleData
                    activeTargetRect = particleData.targetRect
                    writePreparedEvidence(request, sources, particleData)
                    OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphTransitionRenderer.prepare")
                    controller.startRunning(nowNs)
                    writePhase2State("RUNNING", null, nowNs = nowNs)
                } catch (error: Throwable) {
                    request.glyphMask.recycle()
                    controller.fail(
                        OrbGlyphTransitionController.TransitionErrorCode.GL_ERROR,
                        error.message ?: error.javaClass.simpleName,
                    )
                    finishFailure(controller.update(nowNs), error.message ?: error.javaClass.simpleName)
                }
            },
            onFailure = { error ->
                request.glyphMask.recycle()
                val message = error.message ?: error.javaClass.simpleName
                controller.fail(OrbGlyphTransitionController.TransitionErrorCode.SOURCE_PROCESSING_FAILED, message)
                finishFailure(controller.update(nowNs), message)
            },
        )
    }

    private fun drawTransitionOverlay(
        pool: WaterWorldRenderTargetPool,
        fullscreenVao: Int,
        frame: OrbGlyphTransitionController.FrameParams,
    ) {
        val source = pool.transitionSource.texture
        val environment = pool.transitionEnvironment.texture
        pool.assertNoFeedback(listOf(source, environment), pool.finalTarget, "orb_glyph_overlay")
        val state = TransitionGlStateSnapshot.capture()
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

            if (frame.particleAlpha > 0.001f) {
                energyStreamRenderer.draw(
                    canvasSize = pool.fullSize.toFloat(),
                    targetRect = checkNotNull(activeTargetRect),
                    elapsedMs = frame.elapsedMs,
                )
                particleRenderer.draw(
                    canvasSize = pool.fullSize.toFloat(),
                    targetRect = checkNotNull(activeTargetRect),
                    elapsedMs = frame.elapsedMs,
                    glyphFillProgress = frame.glyphFillProgress,
                    pointAlpha = frame.particleAlpha,
                )
            }
            if (frame.glyphOpacity > 0.001f) {
                finalGlyphRenderer.draw(
                    fullscreenVao = fullscreenVao,
                    canvasSize = pool.fullSize.toFloat(),
                    targetRect = checkNotNull(activeTargetRect),
                    glyphOpacity = frame.glyphOpacity,
                )
            }
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphTransitionRenderer.draw")
        } finally {
            state.restore()
        }
    }

    private fun recordFrame(frame: OrbGlyphTransitionController.FrameParams, pool: WaterWorldRenderTargetPool) {
        val keyframeChanged = frame.nearestKeyframe != lastRecordedKeyframe
        val terminalFrame = frame.state == OrbGlyphTransitionController.TransitionState.COMPLETE ||
            frame.elapsedMs >= OrbGlyphTransitionController.DEFAULT_DURATION_MS
        if (!keyframeChanged && !terminalFrame && frame.elapsedMs - lastRecordedElapsedMs < 250f) return
        val glError = GLES30.glGetError()
        val objectProgress = JSONObject().apply {
            activeParticleData?.objectDissolves?.forEach { dissolve ->
                put(dissolve.sourceObjectId, OrbGlyphTransitionController.smoothstep(
                    dissolve.releaseStartMs,
                    dissolve.releaseStartMs + dissolve.dissolveDurationMs,
                    frame.elapsedMs,
                ).toDouble())
            }
        }
        val energyProgress = JSONObject().apply {
            activeParticleData?.streams?.forEach { stream ->
                put(stream.streamId, OrbGlyphTransitionController.smoothstep(
                    stream.releaseStartMs,
                    stream.releaseStartMs + stream.travelDurationMs,
                    frame.elapsedMs,
                ).toDouble())
            }
        }
        val row = JSONObject()
            .put("elapsedMs", frame.elapsedMs.toDouble())
            .put("progress", frame.progress.toDouble())
            .put("state", frame.state.name)
            .put("keyframe", frame.nearestKeyframe.name)
            .put("orbDissolve", frame.orbErase.toDouble())
            .put("energyAlpha", frame.particleAlpha.toDouble())
            .put("glyphSkeletonProgress", frame.glyphSkeletonProgress.toDouble())
            .put("glyphFillProgress", frame.glyphFillProgress.toDouble())
            .put("glyphOpacity", frame.glyphOpacity.toDouble())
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
    ) {
        val done = CountDownLatch(1)
        activeEvidenceWorkerDone = done
        evidenceWriteFailure.set(null)
        evidenceWorker.execute {
            try {
                writePreparedEvidenceFiles(request, sources, data)
            } catch (error: Throwable) {
                evidenceWriteFailure.set(error)
                evidenceState = "FAILED"
                evidenceErrorMessage = error.message ?: error.javaClass.simpleName
            } finally {
                done.countDown()
            }
        }
    }

    private fun writePreparedEvidenceFiles(
        request: TransitionRequest,
        sources: TransitionSourceCaptureBundle,
        data: TransitionParticleBufferData,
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
                .put("bezierControlPoints", JSONArray(listOf(
                    JSONArray(listOf(stream.controlPointAX, stream.controlPointAY)),
                    JSONArray(listOf(stream.controlPointBX, stream.controlPointBY)),
                )))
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
            .put("geometry", "INDEPENDENT_CUBIC_BEZIER_TRIANGLE_STRIP_PLUS_MASK_SAMPLED_PARTICLES")
            .put("streams", streams))
        writeParticleLineageManifest(request.evidenceDirectory, data)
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
            .put("finalElapsedMs", controller.update(nowNs).elapsedMs.toDouble())
            .put("evidenceComplete", evidenceComplete)
            .put("error", error ?: JSONObject.NULL)
            .put("evidenceState", evidenceState)
            .put("evidenceError", evidenceErrorMessage ?: JSONObject.NULL)
            .put("deviceVisualEvidence", "PENDING_USER_DEVICE_QA")
        enqueueEvidenceTask(request) {
            writeJson(request.evidenceDirectory, "phase2_runtime_manifest.json", manifest)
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

    private fun writeParticleLineageManifest(directory: File, data: TransitionParticleBufferData) {
        var invalid = 0
        val byObject = linkedMapOf<String, Int>()
        val byGroup = linkedMapOf<String, Int>()
        val byMask = linkedMapOf<String, Int>()
        val particleRanges = linkedMapOf<String, IntRange>()
        val dissolveIds = data.objectDissolves.map { it.sourceObjectId }.toSet()
        val validSourceMaskIds = activeSourceBundle?.groups
            ?.flatMap { group -> group.objectSources.flatMap { it.sourceMaskIds } }
            ?.toSet()
            .orEmpty()
        val file = File(directory, "particle_lineage_runtime_manifest.json")
        file.bufferedWriter().use { writer ->
            writer.append("{\"schemaVersion\":1,\"particleCount\":${data.particleLineage.size},\"particles\":[")
            data.particleLineage.forEachIndexed { index, particle ->
                if (particle.sourceObjectId.isBlank() || particle.sourceGroupId.isBlank() ||
                    particle.sourceMaskId.isBlank() || particle.sourceSampleIndex !in 0 until particle.sourceSampleCount ||
                    (particle.sourceObjectId !in dissolveIds &&
                        particle.sourceObjectId != TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID) ||
                    particle.sourceMaskId !in validSourceMaskIds ||
                    (particle.sourceObjectId == TransitionSourceCaptureCoordinator.CORE_VOLUME_OBJECT_ID && particle.sourceZ !in 0f..1f) ||
                    (particle.sourceSliceIndex != null && particle.sourceSliceIndex !in 0..31) ||
                    !particle.sourceX.isFinite() || !particle.sourceY.isFinite() || !particle.sourceZ.isFinite() ||
                    !particle.targetGlyphX.isFinite() || !particle.targetGlyphY.isFinite()
                ) invalid++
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
                    .put("deterministicSeed", particle.deterministicSeed)
                    .toString())
            }
            writer.append("]}\n")
        }
        check(invalid == 0 && data.particleLineage.size == data.particleCount) {
            "SOURCE_LINEAGE_VALIDATION_FAILED:$invalid/${data.particleCount}"
        }
        val emptyDissolveObjects = dissolveIds.count { (byObject[it] ?: 0) == 0 }
        val residentSegments = data.objectDissolves.count { it.sourceSegmentId != null }
        val coreVolumeSlices = data.particleLineage.mapNotNull { it.sourceSliceIndex }.distinct().size
        val particleStatus = invalid == 0 && data.particleCount == TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET &&
            data.particleLineage.size == data.particleCount && data.objectDissolves.size == 46 &&
            dissolveIds.size == 46 && emptyDissolveObjects == 0 && residentSegments == 13 &&
            coreVolumeSlices == 32 && data.streams.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT
        writeJson(directory, "particle_lineage_validation.json", JSONObject()
            .put("expectedDissolveObjectCount", 46)
            .put("actualDissolveObjectCount", data.objectDissolves.size)
            .put("uniqueDissolveObjectCount", dissolveIds.size)
            .put("expectedParticleBudget", TransitionSourceRegistry.INITIAL_PARTICLE_BUDGET)
            .put("allocatedParticleCount", data.particleCount)
            .put("particlesWithoutSource", invalid)
            .put("emptyObjectParticleCount", emptyDissolveObjects)
            .put("residentSegmentCount", residentSegments)
            .put("coreVolumeSliceCount", coreVolumeSlices)
            .put("energyStreamCount", data.streams.size)
            .put("particleSourceStatus", if (particleStatus) "PASS" else "FAIL")
            .put("actualParticleCount", data.particleLineage.size)
            .put("invalidParticleCount", invalid)
            .put("sourceObjectCount", byObject.size)
            .put("sourceGroupCount", byGroup.size)
            .put("sourceMaskCount", byMask.size)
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
            .put("sourceCoverageStatus", if (data.objectDissolves.size == 46 && byObject.isNotEmpty()) "ALL_RECORDED" else "INCOMPLETE"))
        check(particleStatus) { "PARTICLE_LINEAGE_CLOSURE_FAILED:invalid=$invalid:empty=$emptyDissolveObjects:segments=$residentSegments:slices=$coreVolumeSlices" }
    }

    private fun buildObjectDissolveRuntimeManifest(elapsedMs: Float, terminalState: String): JSONObject {
        val data = activeParticleData ?: return JSONObject().put("status", "NOT_READY")
        val layers = activeSourceBundle?.objectMaskAtlas?.layersByObjectId.orEmpty()
        val rows = JSONArray()
        data.objectDissolves.forEach { dissolve ->
            val layer = layers[dissolve.sourceObjectId]
            rows.put(JSONObject()
                .put("sourceObjectId", dissolve.sourceObjectId)
                .put("sourceGroupId", dissolve.sourceGroupId)
                .put("sourceSegmentId", dissolve.sourceSegmentId ?: JSONObject.NULL)
                .put("sourceMaskId", dissolve.sourceMaskId)
                .put("releaseStartMs", dissolve.releaseStartMs.toDouble())
                .put("dissolveDurationMs", dissolve.dissolveDurationMs.toDouble())
                .put("progress", OrbGlyphTransitionController.smoothstep(
                    dissolve.releaseStartMs,
                    dissolve.releaseStartMs + dissolve.dissolveDurationMs,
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
        if (request.transitionId in finalizedTransitionIds || !finalizingTransitionIds.add(request.transitionId)) return
        captureBridge?.cancel("CAPTURE_CANCELLED:terminal:" + terminal)
        val isCurrentAttempt = activeRequest?.transitionId == request.transitionId
        if (isCurrentAttempt) evidenceState = "FLUSHING"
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
        val businessState = runCatching {
            OrbGlyphTransitionController.TransitionState.valueOf(terminal)
        }.getOrDefault(controller.state)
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
            for (latch in listOfNotNull(captureDone, preparationDone, evidenceDone, sourceArtifactCopyDone)) {
                if (!runCatching { latch.await(30, TimeUnit.SECONDS) }.getOrDefault(false)) settled = false
            }
            var maskEvidenceSummary: TransitionMaskEvidenceWriter.Summary? = null
            var maskEvidenceError: String? = null
            runCatching { maskEvidenceWriter?.finish() }
                .onSuccess { maskEvidenceSummary = it }
                .onFailure { maskEvidenceError = it.message ?: it.javaClass.simpleName }
            val completedMaskEvidence = maskEvidenceSummary
            if (maskEvidenceError == null && completedMaskEvidence != null && !completedMaskEvidence.isComplete) {
                maskEvidenceError = "MASK_EVIDENCE_INCOMPLETE:${completedMaskEvidence.completeCount}/${completedMaskEvidence.expectedCount}:failed=${completedMaskEvidence.failedCount}"
            }
            val evidenceQueueFlushed = runCatching {
                if (evidenceWorker.isShutdown) evidenceWorker.awaitTermination(30, TimeUnit.SECONDS)
                else {
                    evidenceWorker.submit {}.get(30, TimeUnit.SECONDS)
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
                if (maskEvidenceError != null && isCurrentAttempt) evidenceErrorMessage = maskEvidenceError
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
                )) { "TRANSITION_RUNTIME_LOG_WRITE_FAILED" }
                terminalEvidenceState = if (fullSourceContract) "COMPLETE" else "PARTIAL"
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
                    .put("evidenceError", (evidenceErrorMessage ?: maskEvidenceError) ?: JSONObject.NULL)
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
                if (isCurrentAttempt) {
                    evidenceState = terminalEvidenceState
                    evidenceErrorMessage = evidenceWriteFailure.get()?.message ?: "EVIDENCE_FINALIZATION_FAILED"
                }
            } else if (isCurrentAttempt) {
                evidenceState = terminalEvidenceState
            }
            finalizedTransitionIds += request.transitionId
            finalizingTransitionIds.remove(request.transitionId)
            if (isCurrentAttempt && activeRequest?.transitionId == request.transitionId) {
                val current = statusSnapshot(frame).copy(
                    state = businessState,
                    transitionId = request.transitionId,
                    species = request.species,
                    errorCode = controller.lastErrorCode,
                    errorMessage = error,
                    evidenceDirectory = request.evidenceDirectory.absolutePath,
                    evidenceState = evidenceState,
                    evidenceErrorMessage = evidenceErrorMessage,
                )
                onStateChanged?.invoke(current)
            }
            if (rendererReleased) evidenceWorker.shutdown()
        }
        try {
            evidenceFinalizerWorker.execute(finishEvidence)
        } catch (rejected: java.util.concurrent.RejectedExecutionException) {
            if (isCurrentAttempt) {
                evidenceState = "FAILED"
                evidenceErrorMessage = rejected.message ?: "EVIDENCE_FINALIZER_REJECTED"
            }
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
        captureBridge?.cancel("CAPTURE_CANCELLED:failed:$error")
        controller.finishRecovery()
        finalizeTransitionEvidence(frame, controller.state.name, error, glContextValid)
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
    ): Boolean {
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

    fun statusSnapshot(frame: OrbGlyphTransitionController.FrameParams = controller.update()): TransitionStatusSnapshot =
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
            captureProgress = ((captureBridge?.completedCount ?: activeSourceBundle?.sourceMaskCount ?: 0).toFloat() / 82f).coerceIn(0f, 1f),
            elapsedMs = controller.preparationElapsedMs(),
            remainingDeadlineMs = controller.preparationRemainingMs(),
            pendingProcessingCount = if (activeCaptureWorkerDone?.count == 0L &&
                (captureBridge?.pendingCount ?: 0) == 0 && (captureBridge?.completedCount ?: 0) > 0
            ) 1 else 0,
            snapshotFingerprint = activeSceneSnapshot?.snapshotFingerprint,
            evidenceState = evidenceState,
            evidenceErrorMessage = evidenceErrorMessage,
        )

    private fun notifyListener(frame: OrbGlyphTransitionController.FrameParams) {
        onStateChanged?.invoke(statusSnapshot(frame))
    }

    fun handleContextLost() {
        uploadedPrewarmIdentity = null
        prewarmIdentity = null
        if (prewarmState != "IDLE") {
            prewarmState = "CONTEXT_LOST"
            prewarmErrorCode = "GL_CONTEXT_LOST"
            prewarmErrorMessage = "GL context changed; T0 resources must be prewarmed again"
            notifyPrewarmListener(force = true)
        }
        prewarmBridge?.cancel("CONTEXT_LOST:GL_CONTEXT_LOST")
        val request = activeRequest
        if (request != null && controller.isAnimating) {
            val detail = "GL_CONTEXT_RECREATED_DURING_TRANSITION"
            controller.markContextLost(detail)
            captureBridge?.cancel("CONTEXT_LOST:$detail")
            val frame = controller.update()
            scheduleFinalizationAfterWorkers(
                transitionId = request.transitionId,
                frame = frame,
                terminal = OrbGlyphTransitionController.TransitionState.CONTEXT_LOST.name,
                error = detail,
                glContextValid = false,
                contextLost = true,
            )
        }
        val pendingMask = pendingRequest?.glyphMask
        val activeMask = activeRequest?.glyphMask
        pendingMask?.recycle()
        activeMask?.takeIf { it !== pendingMask }?.recycle()
        pendingRequest = null
        candidateSceneFrame = null
        objectDissolveRenderer.abandonContext()
        particleRenderer.abandonContext()
        energyStreamRenderer.abandonContext()
        finalGlyphRenderer.abandonContext()
    }

    fun release() {
        rendererReleased = true
        prewarmBridge?.cancel("PREWARM_CANCELLED:renderer-released")
        prewarmState = if (prewarmState == "READY") "READY" else "CANCELLED"
        val request = activeRequest
        if (request != null && controller.isAnimating) {
            controller.cancel("CANCELLED_BY_ACTIVITY_OR_RENDERER_RELEASE")
            captureBridge?.cancel("CAPTURE_CANCELLED:activity-destroyed")
            val frame = controller.update()
            scheduleFinalizationAfterWorkers(
                transitionId = request.transitionId,
                frame = frame,
                terminal = OrbGlyphTransitionController.TransitionState.CANCELLED.name,
                error = controller.lastErrorMessage,
                glContextValid = false,
                contextLost = false,
            )
        }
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
            activeTargetRect = null
            activeSceneSnapshot = null
        }
        candidateSceneFrame = null
        objectDissolveRenderer.release()
        particleRenderer.release()
        energyStreamRenderer.release()
        finalGlyphRenderer.release()
        captureWorker.shutdown()
        preparationWorker.shutdown()
        if (!terminalFinalizationPending) evidenceWorker.shutdown()
        evidenceFinalizerWorker.shutdown()
    }

    companion object {
        const val PREWARM_TIMEOUT_MS = 90_000L
        private const val STATUS_NOTIFICATION_INTERVAL_NS = 250_000_000L
    }
}
