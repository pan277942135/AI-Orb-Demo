package com.example.waterworld

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.EGL14
import android.opengl.GLES30
import android.os.Debug
import com.example.orb.scene.OrbFluidVolumeRenderer
import com.example.orb.gl.ShaderProgramReadinessAdmission
import com.example.orb.gl.CoreFluidShaders
import com.example.orb.v3.CoreVolumeLifecycleState
import com.example.orb.v3.MasterFidelityV32
import com.example.waterworld.transition.OrbGlyphTransitionController
import com.example.waterworld.transition.OrbGlyphTransitionRenderer
import com.example.waterworld.transition.TransitionRuntimeContract
import com.example.waterworld.transition.TransitionSourceCaptureCoordinator
import com.example.waterworld.transition.TransitionSourceCaptureBundle
import com.example.waterworld.transition.TransitionSceneSnapshot
import com.example.waterworld.transition.TransitionPboReadbackQueue
import com.example.waterworld.transition.TransitionMaskCapturePipeline
import com.example.waterworld.transition.TransitionAssetFingerprintRegistry
import com.example.waterworld.transition.TransitionAssetStageCache
import com.example.waterworld.transition.TransitionWorkerPool
import com.example.waterworld.transition.OrbGlyphVisualExecutionResources
import com.example.waterworld.transition.OrbGlyphShaderIdentity
import com.example.orb.gl.ShaderProgramReadinessReceipt
import com.example.orb.v3.OrbV3AssetPathResolver
import com.example.orb.v3.OrbWebpAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.cos
import kotlin.math.sin

/**
 * Production Android OpenGL ES 3.0 renderer for Water World V2.1 (Work 1.6 / Work 2 / Work 3 / Work 3.1 Core 3D Volume).
 *
 * Executes all 11 canonical composition stages and 5 independent optical nodes via
 * [WaterWorldRenderGraph], [WaterWorldRenderTargetPool], [WaterWorldTextureCache], and [WaterWorldShaders],
 * plus AI Orb V3's real 32 Z-slice `GL_TEXTURE_3D` (`256x256x32`) raymarched Core fluid volume inside
 * Pass `04_WATER_INTERIOR` via [OrbFluidVolumeRenderer.drawVolumeOnly] (zero duplicate glass shell).
 */
internal class WaterWorldStaticRenderer(
    private val root: File,
    private val assetManager: AssetManager? = null,
    private val backdropMode: BackdropMode = BackdropMode.WATER_WORLD_NATIVE,
    private val stagedTransitionAssets: WaterWorldAssetLoader.StagedTransitionAssets? = null,
    private val stagedMotionProfile: WaterWorldMotionProfile? = null,
    private val stagedVisualExecutionResources: OrbGlyphVisualExecutionResources? = null,
) {

    enum class BackdropMode {
        /** Tab 3 native full dark ocean backdrop (100% frozen Work 2/3/3.1/3.2 behavior). */
        WATER_WORLD_NATIVE,
        /**
         * Tab 2 composite backdrop: keeps full refraction backdrop inside the crystal sphere
         * while leaving outside pixels pure black so only the 5 orbiting Residents, 9 outer
         * bubbles, and soft bloom composite cleanly over Tab 2's underwater PNG background.
         */
        TRANSPARENT_COMPOSITE,
    }

    data class Binding(
        val objectId: String,
        val passId: WaterWorldRenderGraph.PassId = WaterWorldRenderGraph.PassId.NEAR_ECOLOGY,
        val shaderProgram: WaterWorldRenderGraph.ShaderProgramId = WaterWorldRenderGraph.ShaderProgramId.TRANSPARENT,
        val materialName: String = "plant",
        val meshPath: String,
        val model: FloatArray,
        val tint: FloatArray,
        val coreColor: FloatArray = floatArrayOf(1f, 0.95f, 0.85f),
        val texturePath: String?,
        val textureSha256: String?,
        val emission: Float,
        val ambient: Float,
        val lightDirection: FloatArray,
        val lightColor: FloatArray,
        val depthTest: Boolean = true,
        val depthWrite: Boolean = false,
        val blendMode: WaterWorldRenderGraph.BlendMode = WaterWorldRenderGraph.BlendMode.ALPHA,
        val alphaCutoff: Float = 0f,
        val fresnel: Float = 0f,
        val shellSide: Float = 0f,
        val sphereClip: Boolean = false,
        val ribbonStyle: Float = 0f,
        val hypothesisStatus: String = "GROUND_TRUTH_VERIFIED"
    )

    data class PresentViewport(
        val left: Int,
        val bottom: Int,
        val side: Int,
        val surfaceWidth: Int,
        val surfaceHeight: Int
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("left", left)
            .put("bottom", bottom)
            .put("side", side)
            .put("surfaceWidth", surfaceWidth)
            .put("surfaceHeight", surfaceHeight)
            .put("coordinateOrigin", "OPENGL_BOTTOM_LEFT")
            .put("scaleToCanvas", if (side > 0) side.toDouble() / 1254.0 else 0.0)
            .put("letterboxHorizontalPx", (surfaceWidth - side).coerceAtLeast(0))
            .put("letterboxVerticalPx", (surfaceHeight - side).coerceAtLeast(0))
    }

    private data class DrawItem(
        val binding: Binding,
        val mesh: WaterWorldMesh,
        val residentLiquidMeshV2: WaterWorldMesh?,
        val texture: Int,
        val sourceSha256: String,
        val residentGroupKey: String?,
        val residentSegmentMapping: WaterWorldResidentContractV1.SegmentMapping?,
        val plantElementId: String?,
        val rockElementId: String?,
    )

    private data class ResidentPassGlState(
        val blendEnabled: Boolean,
        val blendFactors: List<Int>,
        val blendEquations: List<Int>,
        val depthEnabled: Boolean,
        val depthFunction: Int,
        val depthWrite: Int,
        val currentProgram: Int,
        val activeTexture: Int,
        val vertexArray: Int,
        val arrayBuffer: Int,
    ) {
        fun restore() {
            if (blendEnabled) GLES30.glEnable(GLES30.GL_BLEND) else GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glBlendFuncSeparate(blendFactors[0], blendFactors[1], blendFactors[2], blendFactors[3])
            GLES30.glBlendEquationSeparate(blendEquations[0], blendEquations[1])
            if (depthEnabled) GLES30.glEnable(GLES30.GL_DEPTH_TEST) else GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthFunc(depthFunction)
            GLES30.glDepthMask(depthWrite != 0)
            GLES30.glUseProgram(currentProgram)
            GLES30.glActiveTexture(activeTexture)
            GLES30.glBindVertexArray(vertexArray)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, arrayBuffer)
        }

        companion object {
            fun capture(): ResidentPassGlState {
                fun int(name: Int): Int = IntArray(1).also { GLES30.glGetIntegerv(name, it, 0) }[0]
                return ResidentPassGlState(
                    blendEnabled = GLES30.glIsEnabled(GLES30.GL_BLEND),
                    blendFactors = listOf(int(GLES30.GL_BLEND_SRC_RGB), int(GLES30.GL_BLEND_DST_RGB), int(GLES30.GL_BLEND_SRC_ALPHA), int(GLES30.GL_BLEND_DST_ALPHA)),
                    blendEquations = listOf(int(GLES30.GL_BLEND_EQUATION_RGB), int(GLES30.GL_BLEND_EQUATION_ALPHA)),
                    depthEnabled = GLES30.glIsEnabled(GLES30.GL_DEPTH_TEST),
                    depthFunction = int(GLES30.GL_DEPTH_FUNC),
                    depthWrite = int(GLES30.GL_DEPTH_WRITEMASK),
                    currentProgram = int(GLES30.GL_CURRENT_PROGRAM),
                    activeTexture = int(GLES30.GL_ACTIVE_TEXTURE),
                    vertexArray = int(GLES30.GL_VERTEX_ARRAY_BINDING),
                    arrayBuffer = int(GLES30.GL_ARRAY_BUFFER_BINDING),
                )
            }
        }
    }

    private val loader = WaterWorldAssetLoader(root)
    private val renderGraph = WaterWorldRenderGraph()
    private val drawsByPass = LinkedHashMap<WaterWorldRenderGraph.PassId, MutableList<DrawItem>>()
    private val allDraws = mutableListOf<DrawItem>()
    private var cachedResidentGeometryMetrics: JSONObject? = null
    private var cachedFishGeometryMetrics: JSONObject? = null
    private var cachedDerivedAssetManifest: JSONObject? = null
    private var cachedSourceFingerprints: JSONObject? = null
    private val scratchModel = FloatArray(16)
    private val scratchBeamBuf = FloatArray(18)
    private var textureCache: WaterWorldTextureCache? = null
    private var shaders: WaterWorldShaders? = null
    private var targetPool: WaterWorldRenderTargetPool? = null
    private var opticalConfig: WaterWorldSceneBindings.OpticalConfig? = null
    private var motionProfile: WaterWorldMotionProfile = WaterWorldMotionProfile.defaultProfile()
    private var whiteTexture = 0
    private var fullscreenVao = 0
    private var waterNormalTex = 0
    private var waterDepthTex = 0
    private var causticsHeightTex = 0
    private var glassShellMaskTex = 0
    private var coreVolumeRenderer: OrbFluidVolumeRenderer? = null
    private var coreVolumeCamera: WaterWorldCoreMotionAdapter.AlignedVolumeCamera? = null
    private var coreFidelity: MasterFidelityV32? = null
    private var coreQualityTier: MasterFidelityV32.QualityFit.Tier = MasterFidelityV32.QualityFit.Tier.BALANCED
    private var detectedCoreQualityTier: MasterFidelityV32.QualityFit.Tier = MasterFidelityV32.QualityFit.Tier.BALANCED
    private var coreQualityTierOverride: MasterFidelityV32.QualityFit.Tier? = null
    private var coreQualitySelectionReason: String = "AWAITING_GL_CONTEXT"
    private var detectedGpuBackendClassification: String = "BACKEND_UNKNOWN"
    private var coreRaymarchSteps: Int = MasterFidelityV32.QualityFit().raymarchStepsBalanced
    private val residentVisibilityOverrides = mutableMapOf<String, Boolean>()
    @Volatile private var residentGeometryV2Enabled = true
    private var gpuTimerQueryRing: WaterWorldGpuTimerQueryRing? = null
    private val orbGlyphTransitionRenderer = OrbGlyphTransitionRenderer()
    private val transitionMaskCapture = TransitionMaskCapture()
    private val transitionPboReadbackQueue = TransitionPboReadbackQueue()
    private val transitionArtifactCopyExecutor = TransitionWorkerPool.single("OrbGlyphSourceEvidenceCopy", queueCapacity = 1)
    private val evidenceInputStager = TransitionWorkerPool.single("OrbGlyphEvidenceInputStager", queueCapacity = 4)
    private var environmentOnlyCapture = false
    private var sceneGeneration = 0L
    private var glContextGeneration = 0L
    private var sourceRegistryCacheKey: String? = null
    private var sourceRegistryCache: TransitionSourceCaptureBundle? = null
    private var sourceRegistryCacheDirectory: File? = null
    private var transitionT0SceneFingerprint: String? = null
    private var transitionPrewarmStartup: TransitionPrewarmStartup? = null
    private var transitionAssetFingerprintRegistry: TransitionAssetFingerprintRegistry? = null
    private var transitionPrewarmSceneSnapshot: TransitionSceneSnapshot? = null
    private var stagedParticleSourceContract: Pair<String, String>? = null
    private var coreVolumeUploadTrace: WaterWorldR1_4Diagnostics.Span? = null
    @Volatile private var lastCoreInspection: OrbFluidVolumeRenderer.CoreGpuInspection? = null
    @Volatile private var actualCoreUniformSteps: Int? = null
    @Volatile private var actualCoreUniformBindingStatus: String = "NOT_SAMPLED"
    private var actualCoreUniformProgramId: Int = 0
    @Volatile private var lastPresentViewport: PresentViewport? = null
    @Volatile private var presentedFrameId: Long = 0L
    @Volatile private var glErrorCount: Int = 0

    private data class ShaderAdmissionStep(
        val stage: String,
        val label: String,
        val stageProgramCount: Int,
        val begin: () -> ShaderProgramReadinessAdmission,
    )

    private class TransitionPrewarmStartup(
        val prewarmId: String,
        val evidenceDirectory: File,
        val sceneSnapshot: TransitionSceneSnapshot,
        val frameSnapshot: WaterWorldDynamicFrameSnapshot,
        val shaderSteps: List<ShaderAdmissionStep>,
    ) {
        val admissionQueue = BoundedGlesWorkQueue(shaderSteps)
        val receipts = mutableListOf<ShaderProgramReadinessReceipt>()
        var activeStep: ShaderAdmissionStep? = null
        var activeAdmission: ShaderProgramReadinessAdmission? = null
        var activeProgramIndex = -1
        var activeProgramSpan: WaterWorldR1_4Diagnostics.Span? = null
        var activeProgramGlStepCount = 0
        var admissionStage: String? = null
        var admissionStageSpan: WaterWorldR1_4Diagnostics.Span? = null
        var admittedProgramsInStage = 0
        var shaderReportQueued = false
        val shaderReportResult = AtomicReference<Result<Unit>?>(null)
    }

    internal val diagnosticSceneGeneration: Long get() = sceneGeneration
    internal val diagnosticGlContextGeneration: Long get() = glContextGeneration

    internal fun isTransitionPrewarmReadyForClick(
        prewarmId: String,
        requestedSceneGeneration: Long,
        requestedGlContextGeneration: Long,
        snapshotFingerprint: String,
    ): Boolean {
        val assets = transitionAssetFingerprintRegistry ?: return false
        return sceneGeneration == requestedSceneGeneration &&
            glContextGeneration == requestedGlContextGeneration &&
            orbGlyphTransitionRenderer.isPrewarmReadyForClick(
                prewarmId = prewarmId,
                sceneGeneration = requestedSceneGeneration,
                glContextGeneration = requestedGlContextGeneration,
                snapshotFingerprint = snapshotFingerprint,
                assetFingerprintSha256 = assets.registrySha256,
            )
    }

    internal fun transitionRuntimeDiagnosticsSnapshot(): JSONObject? =
        orbGlyphTransitionRenderer.runtimeDiagnosticsSnapshot()
    internal val transitionPrewarmStartupPending: Boolean get() = transitionPrewarmStartup != null

    /** Services bounded shader admission work, then one capture step without a per-operation live-scene frame. */
    internal fun serviceTransitionPrewarm(
        prewarmId: String,
    ): OrbGlyphTransitionRenderer.PrewarmStatusSnapshot {
        if (transitionPrewarmStartup != null) {
            var shaderGlOperations = 0
            while (transitionPrewarmStartup != null && shaderGlOperations < MAX_SHADER_ADMISSION_OPERATIONS_PER_SERVICE) {
                val startup = checkNotNull(transitionPrewarmStartup)
                check(startup.prewarmId == prewarmId) { "TRANSITION_PREWARM_ID_CHANGED" }
                val hadActiveAdmission = startup.activeAdmission != null
                val hadQueuedProgram = startup.admissionQueue.hasNext
                if (advanceTransitionPrewarm(prewarmId)) break
                when {
                    hadActiveAdmission -> shaderGlOperations++
                    hadQueuedProgram -> Unit // Begin the next program, then spend the bounded GL operation budget.
                    else -> break // The off-thread report is queued or still being persisted.
                }
            }
            if (transitionPrewarmStartup != null) {
                return orbGlyphTransitionRenderer.prewarmStatusSnapshot()
            }
        }

        val before = orbGlyphTransitionRenderer.prewarmStatusSnapshot().state
        if (before == "CAPTURING_MASKS") {
            orbGlyphTransitionRenderer.servicePrewarm(
                sourceRegistryProvider = { directory, sceneSnapshot, capture, remainingDeadlineMs, ensureActive ->
                    captureTransitionSourceRegistry(
                        directory,
                        sceneSnapshot,
                        capture,
                        remainingDeadlineMs,
                        ensureActive,
                    )
                },
                captureOnGlThread = { request ->
                    captureTransitionMask(request, deferEvidenceProcessing = true)
                },
                pollReadbacks = transitionPboReadbackQueue::poll,
                nowNs = System.nanoTime(),
            )
            orbGlyphTransitionRenderer.updatePendingPboReadbacks(transitionPboReadbackQueue.inFlightCount)
        }

        val state = orbGlyphTransitionRenderer.prewarmStatusSnapshot().state
        if (state in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST") &&
            transitionPboReadbackQueue.inFlightCount > 0
        ) {
            transitionPboReadbackQueue.release()
        }
        return orbGlyphTransitionRenderer.prewarmStatusSnapshot()
    }

    internal fun setOrbGlyphTransitionListener(
        listener: ((OrbGlyphTransitionRenderer.TransitionStatusSnapshot) -> Unit)?
    ) {
        orbGlyphTransitionRenderer.setOnStateChangedListener(listener)
    }

    internal fun setOrbGlyphT0RuntimeEventListener(listener: ((String, Long, JSONObject) -> Unit)?) {
        orbGlyphTransitionRenderer.setOnT0RuntimeEventListener(listener)
    }

    internal fun confirmOrbGlyphT0SurfaceProof(
        candidateFrameId: Long,
        width: Int,
        height: Int,
        pngSha256: String,
    ): Boolean = orbGlyphTransitionRenderer.confirmT0SurfaceProof(candidateFrameId, width, height, pngSha256)

    internal fun recordOrbGlyphT0SurfaceProofFailure(candidateFrameId: Long, result: String) {
        orbGlyphTransitionRenderer.recordT0SurfaceProofFailure(candidateFrameId, result)
    }

    internal fun setOrbGlyphEvidenceFinalizedListener(listener: ((String, File, String, String?) -> Unit)?) {
        orbGlyphTransitionRenderer.setOnEvidenceFinalizedListener(listener)
    }

    internal fun setOrbGlyphPrewarmStateChangedListener(
        listener: ((OrbGlyphTransitionRenderer.PrewarmStatusSnapshot) -> Unit)?,
    ) {
        orbGlyphTransitionRenderer.setOnPrewarmStateChangedListener(listener)
    }

    internal fun submitOrbGlyphTransition(request: OrbGlyphTransitionRenderer.TransitionRequest) {
        orbGlyphTransitionRenderer.submitRequest(request)
    }

    internal fun prepareOrbGlyphTransition(request: OrbGlyphTransitionRenderer.TransitionRequest) {
        val prewarm = orbGlyphTransitionRenderer.prewarmStatusSnapshot()
        val snapshot = checkNotNull(transitionPrewarmSceneSnapshot) { "T0_PREWARM_SCENE_MISSING" }
        val assets = checkNotNull(transitionAssetFingerprintRegistry) { "ASSET_FINGERPRINT_REGISTRY_NOT_STAGED" }
        check(prewarm.state == "READY" && prewarm.prewarmId == snapshot.transitionId) { "T0_PREWARM_NOT_READY" }
        check(request.prewarmId == prewarm.prewarmId &&
            request.prewarmSnapshotFingerprint == prewarm.snapshotFingerprint &&
            request.prewarmSceneGeneration == prewarm.sceneGeneration &&
            request.prewarmGlContextGeneration == prewarm.glContextGeneration &&
            isTransitionPrewarmReadyForClick(
                prewarmId = requireNotNull(request.prewarmId),
                requestedSceneGeneration = request.prewarmSceneGeneration,
                requestedGlContextGeneration = request.prewarmGlContextGeneration,
                snapshotFingerprint = requireNotNull(request.prewarmSnapshotFingerprint),
            )
        ) { "PREWARM_IDENTITY_CHANGED_BEFORE_GL_SUBMIT" }
        orbGlyphTransitionRenderer.submitRequest(request.copy(
            prewarmId = snapshot.transitionId,
            preparationSceneSnapshot = snapshot.copy(transitionId = request.transitionId, presentedFrameId = null),
            assetFingerprintSha256 = assets.registrySha256,
        ))
    }

    /** Consumes the pre-click ready bundle and starts its short T0 commit window on the GL thread. */
    internal fun activatePreparedOrbGlyphTransition(
        transitionId: String,
        userTriggerNs: Long,
        attemptEvidenceDirectory: File,
    ): Boolean {
        val activated = orbGlyphTransitionRenderer.activatePreparedAttempt(
            transitionId = transitionId,
            userTriggerNs = userTriggerNs,
            attemptEvidenceDirectory = attemptEvidenceDirectory,
        )
        if (!activated) return false
        orbGlyphTransitionRenderer.commitRequest(transitionId, frozenAtNs = userTriggerNs)
        return true
    }

    internal fun commitOrbGlyphTransition(transitionId: String, frozenAtNs: Long) {
        orbGlyphTransitionRenderer.commitRequest(transitionId, frozenAtNs)
    }

    internal fun cancelOrbGlyphTransition(transitionId: String, detail: String) {
        if (orbGlyphTransitionRenderer.cancelAttempt(transitionId, detail)) {
            transitionPboReadbackQueue.release()
        }
    }

    internal fun reportOrbGlyphPreGlFailure(
        code: OrbGlyphTransitionController.TransitionErrorCode,
        detail: String,
    ) {
        orbGlyphTransitionRenderer.reportPreGlFailure(code, detail)
    }

    internal fun currentOrbGlyphTransitionStatus(): OrbGlyphTransitionRenderer.TransitionStatusSnapshot =
        orbGlyphTransitionRenderer.statusSnapshot()

    internal fun pauseTransitionClock() = orbGlyphTransitionRenderer.pauseClock()

    internal fun resumeTransitionClock() = orbGlyphTransitionRenderer.resumeClock()

    internal fun transitionMaskBindings(): List<TransitionMaskBindingKey> =
        allDraws.map { draw ->
            TransitionMaskBindingKey(
                objectId = draw.binding.objectId,
                passId = draw.binding.passId,
                materialName = draw.binding.materialName,
                shaderProgram = draw.binding.shaderProgram,
                meshPath = draw.binding.meshPath,
                texturePath = draw.binding.texturePath,
                textureSha256 = draw.binding.textureSha256,
                modelMatrix = draw.binding.model.toList(),
                alphaCutoff = draw.binding.alphaCutoff,
                sphereClip = draw.binding.sphereClip,
                hypothesisStatus = draw.binding.hypothesisStatus,
                sourceColor = draw.binding.tint.toList(),
                depthTest = draw.binding.depthTest,
                depthWrite = draw.binding.depthWrite,
                blendMode = draw.binding.blendMode.name,
            )
        }

    internal fun transitionMaskSnapshot(): WaterWorldDynamicFrameSnapshot =
        WaterWorldMotionEvaluator.evaluate(
            profile = motionProfile,
            timeSeconds = 0.0,
            frameId = 0L,
            randomSeed = motionProfile.deterministicSeed,
            staticReferenceMode = true,
        )

    /** Stages immutable T=0 input once; shader admission then advances through bounded GL service steps. */
    internal fun startTransitionPrewarm(prewarmId: String, evidenceDirectory: File) {
        require(prewarmId.isNotBlank())
        if (transitionPrewarmStartup?.prewarmId == prewarmId) return
        WaterWorldR1_4Diagnostics.setSceneGeneration(sceneGeneration)
        WaterWorldR1_4Diagnostics.setGlContextGeneration(glContextGeneration)
        orbGlyphTransitionRenderer.markLiveSceneReady()
        val snapshot = transitionMaskSnapshot()
        val prewarmScene = lockTransitionSceneSnapshot(prewarmId, snapshot, presentedFrameId = null)
        transitionPrewarmSceneSnapshot = prewarmScene
        stageEvidenceInputs(evidenceDirectory, prewarmId, prewarmScene)
        transitionPrewarmStartup = TransitionPrewarmStartup(
            prewarmId = prewarmId,
            evidenceDirectory = evidenceDirectory,
            sceneSnapshot = prewarmScene,
            frameSnapshot = snapshot,
            shaderSteps = buildTransitionShaderAdmissionSteps(),
        )
    }

    /** Advances one GLES operation per frame; the complete report and T=0 remain strictly ordered. */
    internal fun advanceTransitionPrewarm(prewarmId: String): Boolean {
        val startup = transitionPrewarmStartup ?: return true
        check(startup.prewarmId == prewarmId) { "TRANSITION_PREWARM_ID_CHANGED" }
        try {
            if (startup.activeAdmission == null && startup.admissionQueue.hasNext) {
                val step = checkNotNull(startup.admissionQueue.takeOne())
                val index = startup.admissionQueue.completedCount - 1
                if (startup.admissionStage != step.stage) {
                    startup.admissionStageSpan?.let { previous ->
                        WaterWorldR1_4Diagnostics.end(
                            previous,
                            details = JSONObject().put("admittedProgramCount", startup.admittedProgramsInStage),
                        )
                    }
                    startup.admissionStage = step.stage
                    startup.admittedProgramsInStage = 0
                    startup.admissionStageSpan = WaterWorldR1_4Diagnostics.begin(
                        step.stage,
                        JSONObject().put("firstProgramIndex", index).put("programCount", step.stageProgramCount),
                    )
                }
                startup.activeStep = step
                startup.activeProgramIndex = index
                startup.activeProgramGlStepCount = 0
                startup.activeProgramSpan = WaterWorldR1_4Diagnostics.begin(
                    "${step.stage}_PROGRAM",
                    JSONObject().put("programIndex", index).put("programLabel", step.label),
                )
                startup.activeAdmission = WaterWorldR1_4Diagnostics.trace(
                    "${step.stage}_PROGRAM_CREATE",
                    JSONObject().put("programIndex", index).put("programLabel", step.label),
                ) { step.begin() }
                return false
            }

            val admission = startup.activeAdmission
            if (admission != null) {
                val step = checkNotNull(startup.activeStep)
                startup.activeProgramGlStepCount++
                val receipt = WaterWorldR1_4Diagnostics.trace(
                    "${step.stage}_GLES_STEP",
                    JSONObject()
                        .put("programIndex", startup.activeProgramIndex)
                        .put("programLabel", step.label)
                        .put("stepIndex", startup.activeProgramGlStepCount)
                        .put("operation", admission.currentOperationName),
                ) { admission.advanceOneGlOperation() }
                if (receipt == null) return false

                startup.receipts += receipt
                check(receipt.isReady && receipt.glContextGeneration == glContextGeneration) {
                    "REQUIRED_SHADER_ADMISSION_FAILED:${receipt.programLabel}"
                }
                startup.activeProgramSpan?.let { programSpan ->
                    WaterWorldR1_4Diagnostics.end(
                        programSpan,
                        details = JSONObject()
                            .put("glOperationCount", startup.activeProgramGlStepCount)
                            .put("ready", receipt.isReady),
                    )
                }
                startup.activeProgramSpan = null
                startup.activeAdmission = null
                startup.activeStep = null
                startup.admittedProgramsInStage++
                orbGlyphTransitionRenderer.recordShaderAdmissionProgress(
                    evidenceDirectory = startup.evidenceDirectory,
                    prewarmId = startup.prewarmId,
                    sceneSnapshot = startup.sceneSnapshot,
                    receipts = startup.receipts,
                    lastAdmittedProgramLabel = receipt.programLabel,
                )
                if (!startup.admissionQueue.hasNext ||
                    startup.admissionQueue.peekNext()?.stage != step.stage
                ) {
                    startup.admissionStageSpan?.let { last ->
                        WaterWorldR1_4Diagnostics.end(
                            last,
                            details = JSONObject().put("admittedProgramCount", startup.admittedProgramsInStage),
                        )
                    }
                    startup.admissionStageSpan = null
                    startup.admissionStage = null
                    startup.admittedProgramsInStage = 0
                }
                if (!startup.admissionQueue.hasNext) {
                    check(startup.receipts.size == REQUIRED_TRANSITION_SHADER_PROGRAM_COUNT) {
                        "REQUIRED_SHADER_PROGRAM_COUNT_MISMATCH:${startup.receipts.size}/$REQUIRED_TRANSITION_SHADER_PROGRAM_COUNT"
                    }
                    check(startup.receipts.map { it.programLabel }.distinct().size == startup.receipts.size) {
                        "REQUIRED_SHADER_PROGRAM_DUPLICATE"
                    }
                }
                return false
            }

            if (!startup.shaderReportQueued) {
                startup.shaderReportQueued = true
                orbGlyphTransitionRenderer.recordShaderAdmissionReport(
                    evidenceDirectory = startup.evidenceDirectory,
                    prewarmId = startup.prewarmId,
                    sceneSnapshot = startup.sceneSnapshot,
                    receipts = startup.receipts,
                    onPersisted = startup.shaderReportResult::set,
                )
                return false
            }
            val reportResult = startup.shaderReportResult.get() ?: return false
            reportResult.getOrThrow()

            val pool = checkNotNull(targetPool)
            orbGlyphTransitionRenderer.markT0OffscreenStarted()
            WaterWorldR1_4Diagnostics.trace("A20_T0_OFFSCREEN_RENDER") {
                renderDynamic(
                    snapshot = startup.frameSnapshot,
                    mode = WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE,
                    includeTransitionOverlay = false,
                    outputTarget = pool.transitionT0SceneSource,
                )
            }
            orbGlyphTransitionRenderer.markT0OffscreenComplete()
            transitionT0SceneFingerprint = startup.sceneSnapshot.snapshotFingerprint
            orbGlyphTransitionRenderer.requestPrewarm(
                startup.prewarmId,
                startup.evidenceDirectory,
                startup.sceneSnapshot,
                startup.receipts,
                checkNotNull(stagedVisualExecutionResources) { "VISUAL_EXECUTION_RESOURCES_NOT_STAGED" },
            )
            transitionPrewarmStartup = null
            return true
        } catch (failure: Throwable) {
            startup.activeProgramSpan?.let { WaterWorldR1_4Diagnostics.end(it, failure = failure) }
            startup.activeProgramSpan = null
            startup.admissionStageSpan?.let { WaterWorldR1_4Diagnostics.end(it, failure = failure) }
            startup.admissionStageSpan = null
            orbGlyphTransitionRenderer.recordShaderAdmissionReport(
                evidenceDirectory = startup.evidenceDirectory,
                prewarmId = startup.prewarmId,
                sceneSnapshot = startup.sceneSnapshot,
                receipts = startup.receipts,
                failure = failure,
            )
            transitionPrewarmStartup = null
            throw failure
        }
    }

    private fun buildTransitionShaderAdmissionSteps(): List<ShaderAdmissionStep> {
        val coreShaders = checkNotNull(shaders) { "WATER_WORLD_SHADERS_NOT_INITIALIZED" }
        val volume = checkNotNull(coreVolumeRenderer) { "CORE_VOLUME_RENDERER_NOT_INITIALIZED" }
        val steps = buildList {
            coreShaders.allPrograms().forEach { program ->
                // Mirror the production draw bindings; avoid driver-wide active-uniform reflection here.
                val samplerBindings = when (program.label) {
                    "WaterWorld.OPAQUE",
                    "WaterWorld.PARTICLE_BOKEH",
                    "WaterWorld.PRESENT" -> mapOf("uTexture" to 0)
                    "WaterWorld.TRANSPARENT" -> mapOf(
                        "uTexture" to 0,
                        "uCausticsTex" to 1,
                        "uWaterNormalTex" to 2,
                    )
                    "WaterWorld.WATER" -> mapOf(
                        "uSceneSnapshot" to 0,
                        "uWaterbedTex" to 1,
                        "uWaterNormalTex" to 2,
                        "uWaterDepthTex" to 3,
                        "uCausticsTex" to 4,
                    )
                    "WaterWorld.GLASS" -> mapOf("uSceneSnapshot" to 0, "uGlassShellMask" to 1)
                    "WaterWorld.CAUSTICS" -> mapOf("uWaterNormalTex" to 0, "uCausticsTex" to 1)
                    "WaterWorld.BLOOM_BRIGHT" -> mapOf("uSceneTex" to 0)
                    "WaterWorld.BLOOM_BLUR" -> mapOf("uInputTex" to 0)
                    "WaterWorld.BLOOM_COMPOSITE" -> mapOf(
                        "uSceneTex" to 0,
                        "uBloomHalfTex" to 1,
                        "uBloomQuarterTex" to 2,
                    )
                    else -> emptyMap()
                }
                add(ShaderAdmissionStep("A15_CORE_SHADER_ADMISSION", program.label, 12) {
                    program.beginReadinessAdmission(
                        glContextGeneration,
                        samplerUnitBindings = samplerBindings,
                    )
                })
            }
            add(ShaderAdmissionStep("A16_DENSITY_SLICE_SHADER_ADMISSION", "OrbFluidVolumeRenderer", 2) {
                volume.beginProductionShaderReadiness(0)
            })
            add(ShaderAdmissionStep("A16_DENSITY_SLICE_SHADER_ADMISSION", "OrbFluidVolumeDensitySliceDiagnostic", 2) {
                volume.beginProductionShaderReadiness(1)
            })
            val maskLabels = listOf("TransitionMask.Mesh", "TransitionMask.Resident", "TransitionMask.Fullscreen")
            maskLabels.forEachIndexed { index, label ->
                add(ShaderAdmissionStep("A17_TRANSITION_MASK_SHADER_ADMISSION", label, 3) {
                    transitionMaskCapture.beginProgramAdmission(index, glContextGeneration)
                })
            }
            val glyphLabels = listOf(
                "OrbGlyph.ObjectDissolveStencil", "OrbGlyph.Particle", "OrbGlyph.EnergyStream", "OrbGlyph.FinalGlyph",
                "OrbGlyph.StrokeCrystal",
            )
            glyphLabels.forEachIndexed { index, label ->
                add(ShaderAdmissionStep("A18_ORB_GLYPH_SHADER_ADMISSION", label, 5) {
                    orbGlyphTransitionRenderer.beginRequiredProgramAdmission(index, glContextGeneration)
                })
            }
        }
        check(steps.size == REQUIRED_TRANSITION_SHADER_PROGRAM_COUNT) {
            "REQUIRED_SHADER_ADMISSION_PLAN_MISMATCH:${steps.size}/$REQUIRED_TRANSITION_SHADER_PROGRAM_COUNT"
        }
        return steps
    }

    /** Copies asset/decode evidence from cache off the GL thread before it is bundled with a transition. */
    private fun stageEvidenceInputs(
        evidenceDirectory: File,
        prewarmId: String,
        sceneSnapshot: TransitionSceneSnapshot,
    ) {
        val expected = listOf(
            "asset_stage_report.json",
            "orb_v3_asset_validation.json",
            "core_volume_decode_report.json",
            "core_volume_upload_report.json",
        )
        val task = Runnable {
            val rows = JSONArray()
            var copiedReportCount = 0
            expected.forEach { name ->
                val source = File(root, name)
                val outcome = runCatching {
                    check(source.isFile && source.length() > 0L) { "SOURCE_REPORT_NOT_PRESENT:${source.path}" }
                    val target = File(evidenceDirectory, name)
                    check(target.parentFile?.isDirectory == true || target.parentFile?.mkdirs() == true)
                    source.copyTo(target, overwrite = true)
                    copiedReportCount++
                    "COPIED"
                }.getOrElse { error -> "MISSING:${error.message ?: error.javaClass.simpleName}" }
                rows.put(JSONObject().put("name", name).put("status", outcome))
            }
            runCatching {
                evidenceDirectory.mkdirs()
                File(evidenceDirectory, "evidence_input_stage_report.json").writeText(JSONObject()
                    .put("schema", "orb-glyph-evidence-input-stage/1.0")
                    .put("buildRevision", com.example.BuildConfig.BUILD_REVISION)
                    .put("prewarmId", prewarmId)
                    .put("sceneGeneration", sceneSnapshot.sceneGeneration)
                    .put("glContextGeneration", sceneSnapshot.glContextGeneration)
                    .put("expectedReports", expected.size)
                    .put("copiedReports", copiedReportCount)
                    .put("reports", rows)
                    .toString(2) + "\n")
            }.onFailure { error -> android.util.Log.e("WaterWorldRenderer", "Evidence input manifest write failed", error) }
        }
        runCatching { evidenceInputStager.execute(task) }
            .onFailure { error -> android.util.Log.e("WaterWorldRenderer", "Evidence input staging rejected", error) }
    }

    internal fun lockTransitionSceneSnapshot(
        transitionId: String,
        frame: WaterWorldDynamicFrameSnapshot,
        presentedFrameId: Long?,
    ): TransitionSceneSnapshot {
        val opt = checkNotNull(opticalConfig)
        val canvasSize = checkNotNull(targetPool).fullSize
        return TransitionSceneSnapshot.create(
            transitionId = transitionId,
            sceneGeneration = sceneGeneration,
            glContextGeneration = glContextGeneration,
            presentedFrameId = presentedFrameId,
            frame = frame,
            bindings = transitionMaskBindings(),
            sphereCenterPx = opt.sphereCenterPx,
            sphereRadiusPx = opt.sphereOuterRadiusPx,
            canvasSize = canvasSize,
            presentViewport = lastPresentViewport?.let { viewport ->
                mapOf(
                    "left" to viewport.left,
                    "bottom" to viewport.bottom,
                    "side" to viewport.side,
                    "surfaceWidth" to viewport.surfaceWidth,
                    "surfaceHeight" to viewport.surfaceHeight,
                    "coordinateOrigin" to "OPENGL_BOTTOM_LEFT",
                    "scaleToCanvas" to if (viewport.side > 0) viewport.side.toDouble() / canvasSize else 0.0,
                    "letterboxHorizontalPx" to (viewport.surfaceWidth - viewport.side).coerceAtLeast(0),
                    "letterboxVerticalPx" to (viewport.surfaceHeight - viewport.side).coerceAtLeast(0),
                )
            },
        )
    }

    internal fun captureTransitionSourceRegistry(
        evidenceDirectory: File,
        sceneSnapshot: TransitionSceneSnapshot,
        capture: (TransitionMaskCaptureRequest) -> TransitionMaskCaptureResult,
        remainingDeadlineMs: () -> Long,
        ensureActive: () -> Unit,
    ): TransitionSourceCaptureBundle {
        ensureActive()
        val bindings = transitionMaskBindings()
        val stagedContract = checkNotNull(stagedParticleSourceContract) { "TRANSITION_SOURCE_CONTRACT_NOT_STAGED" }
        val assetFingerprintSha = checkNotNull(transitionAssetFingerprintRegistry) { "ASSET_FINGERPRINT_REGISTRY_NOT_STAGED" }.registrySha256
        val particles = stagedContract.first
        val sourceContractSha = stagedContract.second
        val specs = TransitionRuntimeContract.loadParticleGroups(particles, bindings)
        val bindingFingerprint = TransitionSceneSnapshot.bindingFingerprint(bindings)
        check(sceneSnapshot.sceneGeneration == sceneGeneration && sceneSnapshot.glContextGeneration == glContextGeneration)
        check(sceneSnapshot.bindingFingerprint == bindingFingerprint) { "SOURCE_CACHE_INVALID:live binding fingerprint changed" }
        val key = sha256Text(
            "scene=$sceneGeneration|bindings=$bindingFingerprint|resource=${sceneSnapshot.resourceVersion}" +
                "|source_contract=$sourceContractSha|assets=$assetFingerprintSha" +
                "|snapshot=${sceneSnapshot.snapshotFingerprint}|gl=$glContextGeneration"
        )
        val cached = sourceRegistryCache
        val prewarmSnapshot = transitionPrewarmSceneSnapshot
        val isPostClickAttempt = prewarmSnapshot != null && sceneSnapshot.transitionId != prewarmSnapshot.transitionId
        val cacheHit = cached != null && sourceRegistryCacheKey == key
        if (isPostClickAttempt && !cacheHit) {
            val cacheMiss = JSONObject()
                .put("schemaVersion", 1)
                .put("status", "CACHE_MISS")
                .put("failureStage", "POST_CLICK_SOURCE_REGISTRY_LOOKUP")
                .put("errorCode", "PREWARM_CACHE_MISS_AFTER_CLICK")
                .put("transitionId", sceneSnapshot.transitionId)
                .put("prewarmId", prewarmSnapshot.transitionId)
                .put("expectedCacheKey", sourceRegistryCacheKey ?: JSONObject.NULL)
                .put("actualCacheKey", key)
                .put("expectedSnapshotFingerprint", prewarmSnapshot.snapshotFingerprint)
                .put("actualSnapshotFingerprint", sceneSnapshot.snapshotFingerprint)
                .put("expectedSceneGeneration", prewarmSnapshot.sceneGeneration)
                .put("actualSceneGeneration", sceneSnapshot.sceneGeneration)
                .put("expectedGlContextGeneration", prewarmSnapshot.glContextGeneration)
                .put("actualGlContextGeneration", sceneSnapshot.glContextGeneration)
                .put("expectedBindingFingerprint", prewarmSnapshot.bindingFingerprint)
                .put("actualBindingFingerprint", bindingFingerprint)
                .put("expectedResourceVersion", prewarmSnapshot.resourceVersion)
                .put("actualResourceVersion", sceneSnapshot.resourceVersion)
                .put("expectedSourceContractSha256", cached?.sourceContractSha256 ?: JSONObject.NULL)
                .put("actualSourceContractSha256", sourceContractSha)
                .put("expectedAssetFingerprintSha256", cached?.assetFingerprintSha256 ?: JSONObject.NULL)
                .put("actualAssetFingerprintSha256", assetFingerprintSha)
                .put("gpuCaptureRestarted", false)
            runCatching {
                evidenceDirectory.mkdirs()
                File(evidenceDirectory, "prewarm_cache_manifest.json").writeText(cacheMiss.toString(2) + "\n")
                writeSourceCacheIdentity(evidenceDirectory, key, bindingFingerprint, sourceContractSha, assetFingerprintSha, cacheHit = false)
            }.onFailure { error ->
                android.util.Log.e("WaterWorldStaticRenderer", "Unable to persist PREWARM_CACHE_MISS_AFTER_CLICK evidence", error)
            }
            throw IllegalStateException("PREWARM_CACHE_MISS_AFTER_CLICK:expected=${sourceRegistryCacheKey ?: "MISSING"} actual=$key")
        }
        if (cached != null && sourceRegistryCacheKey == key) {
            ensureActive()
            val copyDone = CountDownLatch(1)
            val copyError = AtomicReference<Throwable?>()
            val copyTask = Runnable {
                try {
                    val maskEvidence = cached.maskEvidenceWriter?.finish()
                    if (maskEvidence != null && !maskEvidence.isComplete) {
                        copyError.compareAndSet(null, IllegalStateException(
                            "MASK_EVIDENCE_INCOMPLETE:${maskEvidence.completeCount}/${maskEvidence.expectedCount}:failed=${maskEvidence.failedCount}"
                        ))
                    }
                    sourceRegistryCacheDirectory?.let { copySourceCaptureArtifacts(it, evidenceDirectory) }
                    writeSourceCacheIdentity(evidenceDirectory, key, bindingFingerprint, sourceContractSha, assetFingerprintSha, cacheHit = true)
                    File(evidenceDirectory, "prewarm_cache_manifest.json").writeText(JSONObject()
                        .put("status", "CACHE_HIT")
                        .put("transitionId", sceneSnapshot.transitionId)
                        .put("prewarmId", prewarmSnapshot?.transitionId ?: JSONObject.NULL)
                        .put("cacheKeySha256", key)
                        .put("sceneGeneration", sceneSnapshot.sceneGeneration)
                        .put("glContextGeneration", sceneSnapshot.glContextGeneration)
                        .put("bindingFingerprintSha256", bindingFingerprint)
                        .put("sourceContractSha256", sourceContractSha)
                        .put("assetFingerprintSha256", assetFingerprintSha)
                        .put("snapshotFingerprint", sceneSnapshot.snapshotFingerprint)
                        .put("presentedFrameId", sceneSnapshot.presentedFrameId ?: JSONObject.NULL)
                        .put("gpuCaptureRestarted", false)
                        .put("completedCaptureCount", 82)
                        .put("prewarmSourceDirectory", sourceRegistryCacheDirectory?.name ?: JSONObject.NULL)
                        .toString(2) + "\n")
                    File(evidenceDirectory, "transition_capture_progress.json").writeText(JSONObject()
                        .put("schemaVersion", 1)
                        .put("totalCaptureCount", 82)
                        .put("completedCaptureCount", 82)
                        .put("failedCaptureCount", 0)
                        .put("currentCaptureIndex", 82)
                        .put("currentStatus", "CACHE_HIT")
                        .put("captureProgress", 1.0)
                        .put("cacheHit", true)
                        .put("pendingProcessingCount", 0)
                        .toString(2) + "\n")
                } catch (error: Throwable) {
                    copyError.set(error)
                } finally {
                    copyDone.countDown()
                }
            }
            runCatching { transitionArtifactCopyExecutor.execute(copyTask) }
                .onFailure { error -> copyError.set(error); copyDone.countDown() }
            val now = System.nanoTime()
            return cached.copy(
                captureStartNs = now,
                captureEndNs = now,
                cacheHit = true,
                sourceArtifactCopyDone = copyDone,
                sourceArtifactCopyError = copyError,
            )
        }
        val opt = checkNotNull(opticalConfig)
        val capturePlan = TransitionSourceCaptureCoordinator.planCaptureRequests(
            bindings = bindings,
            specs = specs,
            snapshot = sceneSnapshot.frame,
            snapshotFingerprint = sceneSnapshot.snapshotFingerprint,
            outputDirectory = evidenceDirectory,
            transitionId = sceneSnapshot.transitionId,
            sceneGeneration = sceneSnapshot.sceneGeneration,
            glContextGeneration = sceneSnapshot.glContextGeneration,
        )
        val pipeline = TransitionMaskCapturePipeline(capturePlan, capture)
        val capturedBundle = try {
            TransitionSourceCaptureCoordinator.capture(
                bindings = bindings,
                specs = specs,
                sourceContractSha256 = sourceContractSha,
                snapshot = sceneSnapshot.frame,
                snapshotFingerprint = sceneSnapshot.snapshotFingerprint,
                outputDirectory = evidenceDirectory,
                sphereCenterPx = sceneSnapshot.sphereCenterPx.toFloatArray(),
                sphereInnerRadiusPx = opt.sphereInnerRadiusPx,
                capture = pipeline::capture,
                transitionId = sceneSnapshot.transitionId,
                sceneGeneration = sceneSnapshot.sceneGeneration,
                glContextGeneration = sceneSnapshot.glContextGeneration,
                remainingDeadlineMs = remainingDeadlineMs,
                ensureActive = ensureActive,
            )
        } finally {
            pipeline.close()
        }
        val bundle = capturedBundle.copy(
            gpuReadbackMetrics = transitionPboReadbackQueue.metricsJson(),
            maxCapturePipelineOutstanding = pipeline.maximumOutstandingObserved,
            assetFingerprintSha256 = assetFingerprintSha,
        )
        sourceRegistryCacheKey = key
        sourceRegistryCache = bundle
        sourceRegistryCacheDirectory = evidenceDirectory
        writeSourceCacheIdentity(evidenceDirectory, key, bindingFingerprint, sourceContractSha, assetFingerprintSha, cacheHit = false)
        return bundle
    }

    private fun captureEnvironmentSnapshot(snapshot: WaterWorldDynamicFrameSnapshot) {
        val pool = checkNotNull(targetPool)
        pool.copyColor(pool.finalTarget, pool.transitionSource, "orb_glyph_save_full_scene_before_environment")
        val coreInspection = lastCoreInspection
        environmentOnlyCapture = true
        try {
            renderDynamic(snapshot, WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE)
            pool.copyColor(pool.finalTarget, pool.transitionEnvironment, "orb_glyph_capture_environment_keep")
        } finally {
            environmentOnlyCapture = false
            lastCoreInspection = coreInspection
            pool.copyColor(pool.transitionSource, pool.finalTarget, "orb_glyph_restore_full_scene_after_environment")
        }
    }

    private fun copySourceCaptureArtifacts(source: File, destination: File) {
        if (source.canonicalFile == destination.canonicalFile) return
        check(destination.mkdirs() || destination.isDirectory)
        val rootNames = setOf(
            "transition_source_registry.json", "transition_mask_capture_manifest.json",
            "core_volume_mapping.json", "resident_union_manifest.json",
            "transition_source_object_manifest.json", "transition_capture_progress.json",
            "object_mask_layer_manifest.json", "object_mask_atlas_manifest.json",
            "object_composite_validation.json", "prewarm_runtime_manifest.json", "prewarm_cache_manifest.json",
            "transition_mask_evidence_manifest.json",
        )
        source.walkTopDown().filter { it.isFile }.forEach { file ->
            val relative = file.relativeTo(source)
            val include = relative.path.startsWith("source_masks/") ||
                relative.path.startsWith("resident_unions/") || relative.name in rootNames ||
                relative.name.startsWith("resident_union_")
            if (include) {
                val out = File(destination, relative.path)
                out.parentFile?.mkdirs()
                file.copyTo(out, overwrite = true)
            }
        }
    }

    private fun writeSourceCacheIdentity(
        directory: File,
        cacheKey: String,
        bindingFingerprint: String,
        sourceContractSha: String,
        assetFingerprintSha: String,
        cacheHit: Boolean,
    ) {
        File(directory, "transition_source_cache_identity.json").writeText(
            JSONObject()
                .put("cacheKeySha256", cacheKey)
                .put("sceneGeneration", sceneGeneration)
                .put("liveBindingFingerprintSha256", bindingFingerprint)
                .put("sourceContractSha256", sourceContractSha)
                .put("assetFingerprintSha256", assetFingerprintSha)
                .put("resourceVersion", "water-world-v2-1")
                .put("glContextGeneration", glContextGeneration)
                .put("cacheHit", cacheHit)
                .put("captureMode", "ONE_TIME_PER_SCENE_BINDINGS_RESOURCE_AND_GL_CONTEXT")
                .toString(2) + "\n"
        )
    }

    private fun sha256Text(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    internal fun captureTransitionMask(
        request: TransitionMaskCaptureRequest,
        deferEvidenceProcessing: Boolean = false,
    ): TransitionMaskCaptureResult {
        val pool = checkNotNull(targetPool) { "Mask capture requires initialized render target pool" }
        val glStateSnapshot = if (request.maskType == TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK) {
            null
        } else {
            TransitionGlStateSnapshot.capture()
        }
        var targetKey: String? = null
        try {
            if (request.maskType == TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK &&
                transitionT0SceneFingerprint != request.snapshotFingerprint
            ) {
                renderDynamic(
                    request.snapshot,
                    WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE,
                    includeTransitionOverlay = false,
                    outputTarget = pool.transitionT0SceneSource,
                )
                transitionT0SceneFingerprint = request.snapshotFingerprint
            }
            val s = checkNotNull(shaders) { "Mask capture requires initialized render graph shaders" }
            val opt = checkNotNull(opticalConfig) { "Mask capture requires loaded scene optics" }
            val isCoreVolume = request.objectId == TransitionMaskCapture.CORE_VOLUME_OBJECT_ID
            val item = if (isCoreVolume) null else {
                allDraws.singleOrNull { it.binding.objectId == request.objectId }
                    ?: error("Unknown DrawBinding ID: " + request.objectId)
            }
            if (item != null) {
                check(item.binding.passId == request.passId) {
                    "DrawBinding " + request.objectId + " is in " + item.binding.passId.wireId +
                        ", request=" + request.passId.wireId
                }
            } else {
                check(request.passId == WaterWorldRenderGraph.PassId.WATER_INTERIOR) {
                    "CoreVolume3D belongs to 04_WATER_INTERIOR"
                }
            }

            val fingerprintRegistry = checkNotNull(transitionAssetFingerprintRegistry) {
                "ASSET_FINGERPRINT_MISSING:registry not staged for ${request.objectId}"
            }
            val sourceSha = fingerprintRegistry.sourceSha256ForCapture(request)
            val sourceTextureSha = item?.binding?.textureSha256
            if (request.maskType == TransitionMaskCaptureRequest.MaskType.SCENE_VISIBLE_MASK) {
                return transitionMaskCapture.unknownVisibility(request, sourceSha, sourceTextureSha)
            }
            if (request.maskType == TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK) {
                require(item?.binding?.texturePath != null) {
                    "SOURCE_ALPHA_MASK unavailable for DrawBinding: " + request.objectId
                }
            }

            val isCoreVolumeSlice = request.maskType == TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE
            targetKey = if (isCoreVolumeSlice) "coreVolumeSliceCapture" else "maskCapture"
            val target = if (isCoreVolumeSlice) pool.coreVolumeSliceCapture else pool.maskCapture
            val sourceTextures = listOfNotNull(item?.texture?.takeIf { it > 0 })
            pool.assertNoFeedback(sourceTextures, target, "transition_mask_" + request.objectId)
            return transitionMaskCapture.capture(
                request = request,
                target = target,
                sourceSha256 = sourceSha,
                sourceTextureSha256 = sourceTextureSha,
                deferEvidenceProcessing = deferEvidenceProcessing,
                pboReadbackQueue = if (deferEvidenceProcessing) transitionPboReadbackQueue else null,
                glStateSnapshot = checkNotNull(glStateSnapshot),
            ) {
                withGpuTiming("TRANSITION_MASK_DRAW") { when {
                    isCoreVolume && isCoreVolumeSlice -> drawCoreDensitySlice(request)
                    isCoreVolume -> drawCoreDensityMask(request, pool)
                    request.maskType == TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK ->
                        drawContributionMask(request, checkNotNull(item), s, opt, pool)
                    request.maskType == TransitionMaskCaptureRequest.MaskType.PROJECTED_COVERAGE_MASK &&
                        request.objectId in SCREEN_SPACE_DRAW_IDS ->
                        drawScreenSpaceCoverageMask(request.objectId, s, opt)
                    item?.binding?.materialName == "resident" -> drawResidentCoverageMask(item, s, opt)
                    else -> drawMeshCoverageMask(request, checkNotNull(item), s, opt, pool)
                } }
            }
        } finally {
            targetKey?.let(pool::markIdle)
            glStateSnapshot?.restore()
        }
    }

    internal fun captureTransitionMaskWithGlStateProbe(request: TransitionMaskCaptureRequest): TransitionMaskCaptureResult {
        val original = TransitionGlStateSnapshot.capture()
        try {
            GLES30.glViewport(2, 3, 321, 322)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFuncSeparate(GLES30.GL_ONE, GLES30.GL_ZERO, GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glBlendEquationSeparate(GLES30.GL_FUNC_REVERSE_SUBTRACT, GLES30.GL_FUNC_ADD)
            GLES30.glEnable(GLES30.GL_CULL_FACE)
            GLES30.glCullFace(GLES30.GL_FRONT)
            GLES30.glFrontFace(GLES30.GL_CW)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
            GLES30.glDepthFunc(GLES30.GL_GREATER)
            GLES30.glDepthMask(false)
            GLES30.glColorMask(false, true, false, true)
            GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
            GLES30.glScissor(3, 5, 101, 103)
            GLES30.glEnable(GLES30.GL_STENCIL_TEST)
            GLES30.glStencilFuncSeparate(GLES30.GL_FRONT, GLES30.GL_GREATER, 2, 0x3F)
            GLES30.glStencilMaskSeparate(GLES30.GL_FRONT, 0x12)
            GLES30.glStencilOpSeparate(GLES30.GL_FRONT, GLES30.GL_KEEP, GLES30.GL_REPLACE, GLES30.GL_INCR)
            GLES30.glStencilFuncSeparate(GLES30.GL_BACK, GLES30.GL_LESS, 4, 0x7F)
            GLES30.glStencilMaskSeparate(GLES30.GL_BACK, 0x24)
            GLES30.glStencilOpSeparate(GLES30.GL_BACK, GLES30.GL_ZERO, GLES30.GL_DECR, GLES30.GL_INVERT)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 8)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 8)
            GLES30.glClearStencil(3)
            GLES30.glClearColor(0.13f, 0.27f, 0.41f, 0.59f)
            val expected = TransitionGlStateSnapshot.capture()
            val result = captureTransitionMask(request)
            val actual = TransitionGlStateSnapshot.capture()
            check(actual == expected) { "GL state changed across Transition Mask Capture: before=$expected after=$actual" }
            return result
        } finally {
            original.restore()
        }
    }

    internal fun currentPresentViewport(): PresentViewport? = lastPresentViewport
    internal fun currentPresentedFrameId(): Long = presentedFrameId
    internal fun currentGlErrorCount(): Int = glErrorCount
    internal val finalTargetTextureId: Int get() = targetPool?.finalTarget?.texture ?: 0
    internal val finalTargetSize: Int get() = targetPool?.fullSize ?: 1254
    internal val activeOpticalConfig: WaterWorldSceneBindings.OpticalConfig? get() = opticalConfig
    internal val activeBackdropMode: BackdropMode get() = backdropMode
    internal val requiresCoreVolume: Boolean get() = assetManager != null
    internal val isCoreVolumeReady: Boolean
        get() = coreVolumeRenderer?.isVolumeReady ?: (assetManager == null)
    internal val coreVolumeLifecycleState: CoreVolumeLifecycleState
        get() = coreVolumeRenderer?.lifecycleState ?: CoreVolumeLifecycleState.CORE_VOLUME_LOADING
    internal val coreVolumeStatusMessage: String
        get() = coreVolumeRenderer?.volumeTelemetry?.statusMessage ?: "Pending Core 3D Volume"

    internal fun pollCoreVolumeUpload(): Boolean {
        val coreVol = coreVolumeRenderer ?: return false
        val trace = coreVolumeUploadTrace ?: WaterWorldR1_4Diagnostics.begin(
            "A12_VOLUME_TEXTURE_UPLOAD",
            JSONObject().put("sceneGeneration", sceneGeneration).put("glContextGeneration", glContextGeneration),
        ).also { coreVolumeUploadTrace = it }
        return try {
            val result = coreVol.uploadReadyAssetsIfNeeded(assetManager)
            if (coreVol.isVolumeReady) {
                WaterWorldR1_4Diagnostics.end(
                    trace,
                    details = JSONObject().put("uploadReady", true)
                        .put("lifecycleState", coreVol.lifecycleState.name),
                )
                coreVolumeUploadTrace = null
            } else if (coreVol.lifecycleState == com.example.orb.v3.CoreVolumeLifecycleState.CORE_VOLUME_ERROR) {
                val failure = IllegalStateException("CORE_VOLUME_ERROR:${coreVol.volumeTelemetry.statusMessage}")
                WaterWorldR1_4Diagnostics.end(trace, failure = failure)
                coreVolumeUploadTrace = null
            }
            result
        } catch (failure: Throwable) {
            WaterWorldR1_4Diagnostics.end(trace, failure = failure)
            coreVolumeUploadTrace = null
            throw failure
        }
    }

    internal fun handleCoreContextLost() {
        transitionPrewarmSceneSnapshot = null
        transitionPrewarmStartup = null
        transitionPboReadbackQueue.abandonContext()
        orbGlyphTransitionRenderer.handleContextLost()
        gpuTimerQueryRing?.contextLost()
        gpuTimerQueryRing = null
        glContextGeneration = NEXT_GL_CONTEXT_GENERATION.incrementAndGet()
        WaterWorldR1_4Diagnostics.setGlContextGeneration(glContextGeneration)
        coreVolumeRenderer?.handleContextLost(glContextGeneration)
    }

    internal fun setCoreQualityTierOverride(tier: MasterFidelityV32.QualityFit.Tier?) {
        val fidelity = checkNotNull(coreFidelity) { "CORE_FIDELITY_CONFIG_NOT_LOADED_FOR_PRODUCTION_DRAW" }
        coreQualityTierOverride = tier
        coreQualityTier = tier ?: detectedCoreQualityTier
        coreQualitySelectionReason = if (tier == null) {
            when (detectedGpuBackendClassification) {
                "HARDWARE_GLES_DETECTED" -> "AUTO_HARDWARE_GLES_HIGH"
                "SOFTWARE_GLES_DETECTED" -> "AUTO_SOFTWARE_GLES_SAFE_BALANCED"
                else -> "AUTO_BACKEND_UNKNOWN_SAFE_BALANCED"
            }
        } else "QA_OVERRIDE:${tier.name}"
        coreRaymarchSteps = fidelity.quality.raymarchStepsFor(coreQualityTier)
        WaterWorldR1_4Diagnostics.event(
            "CORE_QUALITY_AB_OVERRIDE",
            details = JSONObject()
                .put("overrideTier", tier?.name ?: "AUTO")
                .put("effectiveTier", coreQualityTier.name)
                .put("raymarchSteps", coreRaymarchSteps)
                .put("configSha256", fidelity.configSha256),
        )
    }

    internal fun setResidentGroupVisible(groupKey: String, visible: Boolean) {
        require(groupKey in RESIDENT_GROUP_KEYS) { "Unknown Resident group: $groupKey" }
        residentVisibilityOverrides[groupKey] = visible
        WaterWorldR1_4Diagnostics.event(
            "RESIDENT_VISIBILITY_AB_TOGGLE",
            details = JSONObject().put("groupKey", groupKey).put("visible", visible),
        )
    }

    internal fun setResidentGeometryV2Enabled(enabled: Boolean) {
        residentGeometryV2Enabled = enabled
        cachedResidentGeometryMetrics = null
        WaterWorldR1_4Diagnostics.event(
            "RESIDENT_GEOMETRY_AB_TOGGLE",
            details = JSONObject().put("enabled", enabled).put("mode", if (enabled) "LIQUID_SWEEP_V2" else "LEGACY_RIBBON_V1"),
        )
    }

    private fun residentMesh(item: DrawItem): WaterWorldMesh =
        if (residentGeometryV2Enabled) item.residentLiquidMeshV2 ?: item.mesh else item.mesh

    fun initialize(bindings: List<Binding>) {
        val loaded = WaterWorldSceneBindings.loadScene(root)
        initialize(loaded.copy(bindings = bindings))
    }

    fun initialize(scene: WaterWorldSceneBindings.LoadedScene) {
        check(shaders == null) { "Renderer already initialized" }
        sceneGeneration++
        glContextGeneration = NEXT_GL_CONTEXT_GENERATION.incrementAndGet()
        gpuTimerQueryRing = WaterWorldGpuTimerQueryRing.createIfSupported()
        WaterWorldR1_4Diagnostics.setSceneGeneration(sceneGeneration)
        WaterWorldR1_4Diagnostics.setGlContextGeneration(glContextGeneration)
        val bindings = scene.bindings
        require(bindings.isNotEmpty() && bindings.map { it.objectId }.distinct().size == bindings.size) {
            "Bindings must be non-empty with unique objectIds"
        }
        renderGraph.validateGraph()
        try {
            val fidelity = if (assetManager != null) {
                (coreFidelity ?: MasterFidelityV32.loadVerifiedFromAssets(assetManager)).also {
                    it.requireProductionConfiguration()
                }
            } else {
                null
            }
            coreFidelity = fidelity
            val glVendor = GLES30.glGetString(GLES30.GL_VENDOR).orEmpty()
            val glRenderer = GLES30.glGetString(GLES30.GL_RENDERER).orEmpty()
            val glVersion = GLES30.glGetString(GLES30.GL_VERSION).orEmpty()
            val gpuClass = WaterWorldGpuRendererClassifier.classify(glVendor, glRenderer, glVersion)
            detectedGpuBackendClassification = gpuClass
            detectedCoreQualityTier = if (gpuClass == "HARDWARE_GLES_DETECTED") {
                MasterFidelityV32.QualityFit.Tier.HIGH
            } else {
                MasterFidelityV32.QualityFit.Tier.BALANCED
            }
            coreQualityTier = coreQualityTierOverride ?: detectedCoreQualityTier
            coreQualitySelectionReason = when {
                coreQualityTierOverride != null -> "QA_OVERRIDE:${coreQualityTierOverride!!.name}"
                gpuClass == "HARDWARE_GLES_DETECTED" -> "AUTO_HARDWARE_GLES_HIGH"
                gpuClass == "SOFTWARE_GLES_DETECTED" -> "AUTO_SOFTWARE_GLES_SAFE_BALANCED"
                else -> "AUTO_BACKEND_UNKNOWN_SAFE_BALANCED"
            }
            coreRaymarchSteps = fidelity?.quality?.raymarchStepsFor(coreQualityTier)
                ?: MasterFidelityV32.QualityFit().raymarchStepsBalanced
            if (fidelity != null) {
                WaterWorldR1_4Diagnostics.event(
                    "CORE_FIDELITY_READY",
                    details = JSONObject()
                        .put("schemaVersion", fidelity.schemaVersion)
                        .put("masterSha256", fidelity.masterSha256)
                        .put("configSha256", fidelity.configSha256)
                        .put("loadedFromAssets", fidelity.loadedFromAssets)
                        .put("rendererBackend", gpuClass)
                        .put("qualityTier", coreQualityTier.name)
                        .put("raymarchSteps", coreRaymarchSteps),
                )
            }
            loader.resetUploadedStats()
            motionProfile = stagedMotionProfile ?: WaterWorldMotionProfile.loadFromAssetRoot(root)
            opticalConfig = scene.opticalConfig
            shaders = WaterWorldShaders(glContextGeneration)
            targetPool = WaterWorldRenderTargetPool(scene.canvasSize)

            val vaoArr = IntArray(1)
            GLES30.glGenVertexArrays(1, vaoArr, 0)
            fullscreenVao = vaoArr[0]

            val texIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            whiteTexture = texIds[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, whiteTexture)
            val pixel = ByteBuffer.allocateDirect(4).put(byteArrayOf(-1, -1, -1, -1))
            pixel.position(0)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, 1, 1, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixel
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)

            val cache = WaterWorldTextureCache(
                uploader = { path, sha ->
                    loader.texture(path, sha, stagedTransitionAssets?.textureAssetsByPath?.get(path))
                },
                deleter = { id -> GLES30.glDeleteTextures(1, intArrayOf(id), 0) }
            )
            textureCache = cache

            val opt = scene.opticalConfig
            waterNormalTex = cache.acquire(opt.waterNormalTex.path, opt.waterNormalTex.sha256)
            waterDepthTex = cache.acquire(opt.waterDepthTex.path, opt.waterDepthTex.sha256)
            causticsHeightTex = cache.acquire(opt.causticsHeightTex.path, opt.causticsHeightTex.sha256)
            glassShellMaskTex = cache.acquire(opt.glassShellMaskTex.path, opt.glassShellMaskTex.sha256)

            WaterWorldRenderGraph.PassId.entries.forEach { drawsByPass[it] = mutableListOf() }
            val stagedDrawFingerprints = LinkedHashMap<String, String>(bindings.size)
            val stagedMeshAssets = TransitionAssetStageCache(loader::jsonWithFingerprint)
            for (binding in bindings) {
                require(binding.model.size == 16 && binding.tint.size == 4)
                require(binding.lightDirection.size == 3 && binding.lightColor.size == 3)
                require((binding.model + binding.tint + binding.lightDirection + binding.lightColor).all { it.isFinite() })
                require(binding.emission.isFinite() && binding.ambient.isFinite())
                val texture = binding.texturePath?.let { path ->
                    cache.acquire(path, requireNotNull(binding.textureSha256))
                } ?: whiteTexture
                val isPlantMesh = binding.materialName == "plant"
                val isResidentMesh = binding.passId == WaterWorldRenderGraph.PassId.RESIDENT_BACK ||
                    binding.passId == WaterWorldRenderGraph.PassId.RESIDENT_FRONT
                val stagedMesh = stagedTransitionAssets?.let { staged ->
                    checkNotNull(staged.meshAssetsByPath[binding.meshPath]) {
                        "STAGED_MESH_ASSET_MISSING:${binding.meshPath}"
                    }
                } ?: stagedMeshAssets.get(binding.meshPath)
                stagedDrawFingerprints[binding.objectId] = stagedMesh.sha256
                val mesh = WaterWorldMesh(
                    json = stagedMesh.json,
                    subdividePlantGrid = isPlantMesh,
                    computeRibbonHalfWidths = isResidentMesh,
                )
                val residentV2Mesh = if (isResidentMesh) {
                    WaterWorldMesh(json = stagedMesh.json, residentLiquidGeometryV2 = true)
                } else null
                val residentKey = resolveResidentGroupKey(binding.objectId)
                val residentSegMap = if (isResidentMesh) {
                    WaterWorldResidentContractV1.mappingForSegment(binding.objectId)
                } else {
                    null
                }
                val plantId = resolvePlantElementId(binding.objectId, isPlantMesh)
                val rockId = resolveRockElementId(binding.objectId, binding.materialName == "rock")
                val item = DrawItem(binding, mesh, residentV2Mesh, texture, stagedMesh.sha256, residentKey, residentSegMap, plantId, rockId)
                allDraws += item
                drawsByPass.getValue(binding.passId) += item
            }

            val stagedContract = stagedTransitionAssets?.let {
                it.particleSourceContract to it.particleSourceContractSha256
            } ?: assetManager?.let { manager ->
                val contractBytes = manager.open("transition_contracts/particle_source_contract.json").use { it.readBytes() }
                contractBytes.toString(Charsets.UTF_8) to sha256Text(contractBytes.toString(Charsets.UTF_8))
            }
            stagedParticleSourceContract = stagedContract

            transitionAssetFingerprintRegistry = stagedTransitionAssets?.fingerprintRegistry ?: assetManager?.let { manager ->
                val orbV3Validation = OrbWebpAssetLoader.validateAll(manager)
                val manifest = orbV3Validation.manifest
                val coreFingerprints = TransitionAssetFingerprintRegistry.stageCoreVolumeFromValidatedAssets(
                    manifest.volume.slices.map { slice ->
                        TransitionAssetFingerprintRegistry.CoreVolumeSliceSource(
                            index = slice.zIndex,
                            path = OrbV3AssetPathResolver.validateVolumeSlice(slice.zIndex, slice.path),
                            expectedSha256 = slice.sha256,
                        )
                    },
                    orbV3Validation,
                )
                val mapFingerprints = orbV3Validation.entries
                    .filter { it.sliceIndex == null }
                    .associate { it.assetPath to it.sha256 }
                TransitionAssetFingerprintRegistry.staged(
                    stagedDrawFingerprints,
                    coreFingerprints.sliceSha256,
                    coreFingerprints.aggregateSha256,
                    textureSha256ByPath = mapFingerprints,
                    sourceContractSha256 = stagedContract?.second.orEmpty(),
                )
            }

            coreVolumeCamera = WaterWorldCoreMotionAdapter.buildAlignedVolumeCamera(
                canvasWidth = scene.canvasSize.toFloat(),
                canvasHeight = scene.canvasSize.toFloat(),
                sphereCenterX = opt.sphereCenterPx[0],
                sphereCenterY = opt.sphereCenterPx[1],
                sphereInnerRadiusPx = opt.sphereInnerRadiusPx,
            )
            if (assetManager != null) {
                check(stagedParticleSourceContract != null) { "TRANSITION_SOURCE_CONTRACT_NOT_STAGED" }
                val volRenderer = OrbFluidVolumeRenderer()
                volRenderer.configureRuntimeEvidence(root, sceneGeneration, glContextGeneration)
                WaterWorldR1_4Diagnostics.trace(
                    "A11_CORE_VOLUME_INIT",
                    JSONObject().put("sceneGeneration", sceneGeneration)
                        .put("glContextGeneration", glContextGeneration),
                ) {
                    volRenderer.init(subdivisions = 4, assetManager = assetManager, glContextGeneration = glContextGeneration)
                }
                coreVolumeRenderer = volRenderer
            }
            checkError("initialize")
        } catch (failure: Throwable) {
            release()
            throw failure
        }
    }

    /**
     * Backward-compatible Work 1.6 / Work 2 render entry point.
     * Delegates to [renderDynamic] using exact T=0 static snapshot when `staticReferenceMode` is true
     * or `timeSeconds == 0.0`.
     */
    fun render(
        mode: WaterWorldRenderGraph.DiagnosticMode = WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE,
        snapshot: WaterWorldMotionContract.SharedFrameSnapshot = WaterWorldMotionContract.SharedFrameSnapshot.staticZero(),
        capturePassDir: File? = null
    ): JSONObject {
        require(snapshot.timeSeconds >= 0.0 && snapshot.timeSeconds.isFinite())
        val dynamicSnapshot = WaterWorldMotionEvaluator.evaluate(
            profile = motionProfile,
            timeSeconds = snapshot.timeSeconds,
            frameId = snapshot.frameIndex,
            randomSeed = motionProfile.deterministicSeed,
            staticReferenceMode = snapshot.staticReferenceMode || snapshot.timeSeconds <= 0.0,
        )
        return renderDynamic(dynamicSnapshot, mode, capturePassDir)
    }

    /**
     * Work 3 authoritative dynamic render pass: consumes ONE immutable [WaterWorldDynamicFrameSnapshot]
     * across all 11 composition stages and all 5 independent optical nodes with zero per-frame
     * texture uploads or mesh rebuilds.
     */
    fun renderDynamic(
        snapshot: WaterWorldDynamicFrameSnapshot,
        mode: WaterWorldRenderGraph.DiagnosticMode = WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE,
        capturePassDir: File? = null,
        includeTransitionOverlay: Boolean = true,
        outputTarget: WaterWorldRenderTarget? = null,
    ): JSONObject {
        val frameClockNs = System.nanoTime()
        gpuTimerQueryRing?.poll()
        val transitionFrameParams = orbGlyphTransitionRenderer.frameParamsForSceneDraw(frameClockNs)
        val cpuStartNs = frameClockNs
        val s = checkNotNull(shaders) { "Renderer not initialized" }
        val pool = checkNotNull(targetPool) { "Target pool not initialized" }
        val finalOutputTarget = outputTarget ?: pool.finalTarget
        require(finalOutputTarget.size == pool.fullSize && finalOutputTarget.height == pool.fullSize) {
            "Final output target must match the square scene canvas"
        }
        val opt = checkNotNull(opticalConfig) { "Optical config not initialized" }
        val cache = checkNotNull(textureCache) { "Texture cache not initialized" }
        require(snapshot.globalTimeSeconds >= 0.0 && snapshot.globalTimeSeconds.isFinite())

        val passRecords = mutableListOf<WaterWorldRenderGraph.PassExecutionRecord>()
        val passPngShas = JSONObject()
        val opticalPngShas = JSONObject()
        val opticalNodesExecuted = mutableSetOf<String>()
        var residentPassStateRestoreCount = 0

        val canvasW = pool.fullSize.toFloat()
        val canvasH = pool.fullSize.toFloat()

        // Clear main scene FBO
        pool.scene.bind()
        GLES30.glDepthMask(true)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT or GLES30.GL_STENCIL_BUFFER_BIT)

        for (stage in renderGraph.stages) {
            val stageStartNs = System.nanoTime()
            val allStageDraws = drawsByPass[stage.passId].orEmpty()
            val candidateDraws = if (environmentOnlyCapture) {
                allStageDraws.filter { it.binding.objectId in ENVIRONMENT_KEEP_DRAW_IDS }
            } else allStageDraws
            val stageDraws = if (stage.passId == WaterWorldRenderGraph.PassId.RESIDENT_BACK ||
                stage.passId == WaterWorldRenderGraph.PassId.RESIDENT_FRONT
            ) {
                candidateDraws.filter { item ->
                    val group = item.residentGroupKey
                    group == null || residentVisibilityOverrides[group] != false
                }
            } else candidateDraws
            var drawCount = 0

            val stageTimerPass = gpuTimerPassName(stage.passId)
            if (stageTimerPass != null) gpuTimerQueryRing?.begin(stageTimerPass)
            try {
            when (stage.passId) {
                WaterWorldRenderGraph.PassId.BACKGROUND -> {
                    pool.scene.bind()
                    GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                    GLES30.glDepthFunc(GLES30.GL_LEQUAL)
                    GLES30.glDepthMask(true)
                    GLES30.glDisable(GLES30.GL_BLEND)
                    s.opaque.use()
                    GLES30.glUniform2f(s.opaque.uniform("uCanvas"), canvasW, canvasH)
                    GLES30.glUniform1i(s.opaque.uniform("uDeformMode"), 0)
                    GLES30.glUniform4f(s.opaque.uniform("uDeformParams"), 0f, 0f, 0f, 0f)
                    GLES30.glUniform2f(s.opaque.uniform("uSphereCenter"), opt.sphereCenterPx[0], opt.sphereCenterPx[1])
                    GLES30.glUniform1f(s.opaque.uniform("uTopGlareSuppression"), opt.topGlareSuppression)
                    GLES30.glUniform1f(s.opaque.uniform("uVignetteStrength"), opt.vignetteStrength)
                    GLES30.glUniform3fv(s.opaque.uniform("uDeepTint"), 1, opt.bgDeepTint, 0)
                    GLES30.glUniform2fv(s.opaque.uniform("uHaloCenter"), 1, opt.bgHaloCenter, 0)
                    GLES30.glUniform1f(s.opaque.uniform("uHaloRadius"), opt.bgHaloRadius)
                    GLES30.glUniform3fv(s.opaque.uniform("uHaloColor"), 1, opt.bgHaloColor, 0)
                    GLES30.glUniform1f(s.opaque.uniform("uHaloIntensity"), opt.bgHaloIntensity)
                    val backdropMaskRadius = if (backdropMode == BackdropMode.TRANSPARENT_COMPOSITE) {
                        opt.sphereOuterRadiusPx * 1.06f
                    } else {
                        0f
                    }
                    GLES30.glUniform1f(s.opaque.uniform("uSphereBackdropRadius"), backdropMaskRadius)
                    GLES30.glUniform1i(s.opaque.uniform("uTexture"), 0)
                    for (item in stageDraws) {
                        orbGlyphTransitionRenderer.drawSceneObject(pool.scene, item.binding.objectId, fullscreenVao, transitionFrameParams) {
                            GLES30.glUniformMatrix4fv(s.opaque.uniform("uModel"), 1, false, item.binding.model, 0)
                            bindTex(0, item.texture)
                            item.mesh.draw()
                        }
                        drawCount++
                    }
                    drawCount += renderBokehLayer(s, opt, snapshot, "BG", pool.scene)
                    opticalNodesExecuted += WaterWorldRenderGraph.OpticalNodeId.BOKEH.wireId
                }

                WaterWorldRenderGraph.PassId.RESIDENT_BACK,
                WaterWorldRenderGraph.PassId.RESIDENT_FRONT -> {
                    val residentPassGlState = TransitionGlStateSnapshot.capture(additionalTextureUnits = setOf(3))
                    try {
                        pool.copyColor(pool.scene, pool.snapshot, "resident_refraction_${stage.passId.wireId}")
                        pool.scene.bind()
                        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
                        GLES30.glDepthMask(false)
                        GLES30.glEnable(GLES30.GL_BLEND)
                        GLES30.glBlendFuncSeparate(
                            GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA,
                            GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA,
                        )
                        GLES30.glBlendEquationSeparate(GLES30.GL_FUNC_ADD, GLES30.GL_FUNC_ADD)
                        s.residentRibbon.use()
                        GLES30.glUniform2f(s.residentRibbon.uniform("uCanvas"), canvasW, canvasH)
                        GLES30.glUniform1i(s.residentRibbon.uniform("uResidentGeometryMode"), if (residentGeometryV2Enabled) 2 else 0)
                        GLES30.glUniform1i(s.residentRibbon.uniform("uSceneColor"), 3)
                        GLES30.glUniform1f(s.residentRibbon.uniform("uRefractionStrength"), 0.0065f)
                        bindTex(3, pool.snapshot.texture)
                        GLES30.glUniform3f(
                            s.residentRibbon.uniform("uCoreCenterPx"),
                            opt.sphereCenterPx[0],
                            opt.sphereCenterPx[1],
                            0f,
                        )
                        GLES30.glUniform1f(s.residentRibbon.uniform("uCoreRadiusPx"), opt.sphereInnerRadiusPx)
                        for (item in stageDraws) {
                            orbGlyphTransitionRenderer.drawSceneObject(pool.scene, item.binding.objectId, fullscreenVao, transitionFrameParams) {
                            val rState = item.residentGroupKey?.let { snapshot.residentStates[it] }
                            val segMap = item.residentSegmentMapping
                                ?: WaterWorldResidentContractV1.mappingForSegment(item.binding.objectId)
                            val deformMode = if (!snapshot.staticReferenceMode && rState != null) 3 else 0
                            val orbitActive = !snapshot.staticReferenceMode && rState?.orbitalEnabled == true
                            val orbitMat = if (orbitActive) {
                                rState.orbitalRotationMat3
                            } else {
                                WaterWorldResidentOrbitalMath.IDENTITY_MAT3_READONLY
                            }
                            GLES30.glUniform1i(s.residentRibbon.uniform("uDeformMode"), deformMode)
                            GLES30.glUniform1i(s.residentRibbon.uniform("uResidentOrbitEnabled"), if (orbitActive) 1 else 0)
                            GLES30.glUniformMatrix3fv(s.residentRibbon.uniform("uResidentOrbitMat"), 1, false, orbitMat, 0)
                            GLES30.glUniform4f(
                                s.residentRibbon.uniform("uSegmentArcRange"),
                                segMap.segmentArcLengthStart,
                                segMap.segmentArcLengthEnd,
                                segMap.localUvDirection,
                                segMap.localFlowPhaseOffset,
                            )
                            if (deformMode == 3 && rState != null) {
                                GLES30.glUniform4f(
                                    s.residentRibbon.uniform("uDeformParams"),
                                    rState.widthAmplitude,
                                    rState.lateralWavePx,
                                    rState.wavePhaseRad,
                                    rState.widthTimePhaseRad,
                                )
                                GLES30.glUniform1f(s.residentRibbon.uniform("uFlowOffsetU"), rState.flowOffsetU)
                                GLES30.glUniform1f(s.residentRibbon.uniform("uBrightnessScale"), rState.brightnessScale)
                                GLES30.glUniform4f(
                                    s.residentRibbon.uniform("uResidentFlowParams"),
                                    rState.flowActive,
                                    rState.brightnessAmplitude,
                                    rState.brightnessTimePhaseRad,
                                    rState.flowDirection,
                                )
                            } else {
                                GLES30.glUniform4f(s.residentRibbon.uniform("uDeformParams"), 0f, 0f, 0f, 0f)
                                GLES30.glUniform1f(s.residentRibbon.uniform("uFlowOffsetU"), 0f)
                                GLES30.glUniform1f(s.residentRibbon.uniform("uBrightnessScale"), 1f)
                                GLES30.glUniform4f(s.residentRibbon.uniform("uResidentFlowParams"), 0f, 0f, 0f, 1f)
                            }
                            GLES30.glUniformMatrix4fv(s.residentRibbon.uniform("uModel"), 1, false, item.binding.model, 0)
                            GLES30.glUniform4fv(s.residentRibbon.uniform("uTint"), 1, item.binding.tint, 0)
                            GLES30.glUniform3fv(s.residentRibbon.uniform("uCoreColor"), 1, item.binding.coreColor, 0)
                            GLES30.glUniform1f(s.residentRibbon.uniform("uEmission"), item.binding.emission)
                            GLES30.glUniform1f(s.residentRibbon.uniform("uRibbonStyle"), item.binding.ribbonStyle)
                            residentMesh(item).draw()
                            }
                            drawCount++
                        }
                    } finally {
                        residentPassGlState.restore()
                        residentPassStateRestoreCount += 1
                    }
                }

                WaterWorldRenderGraph.PassId.SPHERE_BACK -> {
                    if (!environmentOnlyCapture) {
                        pool.copyColor(pool.scene, pool.snapshot, "pass03_pre_glass_back")
                        orbGlyphTransitionRenderer.drawSceneObject(pool.scene, "sphere_back", fullscreenVao, transitionFrameParams) {
                            renderGlassPass(s, opt, snapshot, pool.snapshot, pool.scene, passSide = 0, diagnosticOnly = false)
                        }
                        drawCount = 1
                        opticalNodesExecuted += WaterWorldRenderGraph.OpticalNodeId.GLASS_REFRACTION.wireId
                    }
                }

                WaterWorldRenderGraph.PassId.WATER_INTERIOR -> {
                    if (!environmentOnlyCapture) {
                    pool.copyColor(pool.scene, pool.snapshot, "pass04_pre_water")
                    val waterbedTex = stageDraws.firstOrNull()?.texture ?: whiteTexture
                    orbGlyphTransitionRenderer.drawSceneObject(pool.scene, "water", fullscreenVao, transitionFrameParams) {
                        withGpuTiming("WATER") {
                            renderWaterPass(s, opt, snapshot, pool.snapshot, waterbedTex, pool.scene, diagnosticOnly = false)
                        }
                    }
                    drawCount = 1
                    opticalNodesExecuted += WaterWorldRenderGraph.OpticalNodeId.WATER_NORMAL_DISTORTION.wireId

                    // Work 3.1 Real 32 Z-Slice GL_TEXTURE_3D Core Volume Sub-pass inside Pass 04_WATER_INTERIOR.
                    // Strictly zero duplicate glass shell, zero FBO feedback, zero silent 2D fallback on error.
                    val coreVol = coreVolumeRenderer
                    val coreCam = coreVolumeCamera
                    if (coreVol != null && coreCam != null) {
                        coreVol.uploadReadyAssetsIfNeeded(assetManager)
                        if (coreVol.volumeTelemetry.hasError) {
                            throw IllegalStateException("CORE_VOLUME_ERROR: ${coreVol.volumeTelemetry.statusMessage}")
                        }
                        if (coreVol.isVolumeReady) {
                            pool.copyColor(pool.scene, pool.snapshot, "pass04_pre_core_3d_volume")
                            val orbMotion = WaterWorldCoreMotionAdapter.toAIOrbMotionSnapshot(snapshot)
                            orbGlyphTransitionRenderer.drawSceneObject(pool.scene, "water", fullscreenVao, transitionFrameParams) {
                                pool.scene.bind()
                                withGpuTiming("CORE_VOLUME") {
                                lastCoreInspection = coreVol.drawVolumeOnly(
                                    modelMatrix = coreCam.modelMatrix,
                                    invModelMatrix = coreCam.invModelMatrix,
                                    viewMatrix = coreCam.viewMatrix,
                                    projMatrix = coreCam.projMatrix,
                                    cameraPos = coreCam.cameraPos,
                                    refractionTexId = pool.snapshot.texture,
                                    fboWidth = pool.fullSize,
                                    fboHeight = pool.fullSize,
                                    motion = orbMotion,
                                    densityScale = snapshot.coreState.densityScale,
                                    colorShift = snapshot.coreState.colorShift,
                                    diagMode = OrbFluidVolumeRenderer.CoreDiagMode.PRODUCTION_COMPOSITE,
                                    fidelity = checkNotNull(coreFidelity) { "CORE_FIDELITY_CONFIG_NOT_LOADED_FOR_PRODUCTION_DRAW" },
                                    raymarchSteps = coreRaymarchSteps,
                                )
                                }
                                recordCoreUniformReadback(checkNotNull(lastCoreInspection))
                            }
                            drawCount += 1

                            val requestedCoreDiag = coreDiagModeFor(mode)
                            if (requestedCoreDiag != null) {
                                pool.diagnostic.bind()
                                GLES30.glClearColor(0.008f, 0.036f, 0.058f, 1f)
                                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                                withGpuTiming("CORE_VOLUME_DIAGNOSTIC") {
                                lastCoreInspection = coreVol.drawVolumeOnly(
                                    modelMatrix = coreCam.modelMatrix,
                                    invModelMatrix = coreCam.invModelMatrix,
                                    viewMatrix = coreCam.viewMatrix,
                                    projMatrix = coreCam.projMatrix,
                                    cameraPos = coreCam.cameraPos,
                                    refractionTexId = pool.snapshot.texture,
                                    fboWidth = pool.fullSize,
                                    fboHeight = pool.fullSize,
                                    motion = orbMotion,
                                    densityScale = snapshot.coreState.densityScale,
                                    colorShift = snapshot.coreState.colorShift,
                                    diagMode = requestedCoreDiag,
                                    fidelity = checkNotNull(coreFidelity) { "CORE_FIDELITY_CONFIG_NOT_LOADED_FOR_PRODUCTION_DRAW" },
                                    raymarchSteps = coreRaymarchSteps,
                                )
                                }
                                recordCoreUniformReadback(checkNotNull(lastCoreInspection))
                            }
                        }
                    }

                    if (capturePassDir != null || mode == WaterWorldRenderGraph.DiagnosticMode.OPTICAL_WATER_DISTORTION) {
                        withGpuTiming("WATER_DIAGNOSTIC") {
                            renderWaterPass(s, opt, snapshot, pool.snapshot, waterbedTex, pool.diagnostic, diagnosticOnly = true)
                        }
                        if (capturePassDir != null) {
                            opticalPngShas.put(
                                "water_normal_distortion",
                                captureTarget(pool.diagnostic, File(capturePassDir, "opt_water_normal_distortion.png"))
                            )
                        }
                    }
                    }
                }

                WaterWorldRenderGraph.PassId.FAR_ECOLOGY,
                WaterWorldRenderGraph.PassId.FISH,
                WaterWorldRenderGraph.PassId.NEAR_ECOLOGY -> {
                    pool.scene.bind()
                    GLES30.glEnable(GLES30.GL_DEPTH_TEST)
                    GLES30.glDepthFunc(GLES30.GL_LEQUAL)
                    GLES30.glEnable(GLES30.GL_BLEND)
                    GLES30.glBlendFuncSeparate(
                        GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA,
                        GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA
                    )
                    for (item in stageDraws) {
                        val b = item.binding
                        GLES30.glDepthMask(b.depthWrite)
                        orbGlyphTransitionRenderer.drawSceneObject(pool.scene, b.objectId, fullscreenVao, transitionFrameParams) {
                            if (b.shaderProgram == WaterWorldRenderGraph.ShaderProgramId.PARTICLE_BOKEH) {
                                drawParticleQuad(s, opt, snapshot, item, canvasW, canvasH, isOuterDroplet = false)
                            } else {
                                drawTransparentEntity(
                                    s, opt, snapshot, item, canvasW, canvasH,
                                    farHaze = if (stage.passId == WaterWorldRenderGraph.PassId.FAR_ECOLOGY) 0.45f else 0f
                                )
                            }
                        }
                        drawCount++
                    }
                }

                WaterWorldRenderGraph.PassId.LIGHTING -> {
                    if (!environmentOnlyCapture) {
                        orbGlyphTransitionRenderer.drawSceneObject(pool.scene, "underwater_caustics_lighting", fullscreenVao, transitionFrameParams) {
                            renderCausticsPass(s, opt, snapshot, pool.scene, diagnosticOnly = false)
                        }
                        drawCount = 1
                        opticalNodesExecuted += WaterWorldRenderGraph.OpticalNodeId.CAUSTICS.wireId
                        if (capturePassDir != null || mode == WaterWorldRenderGraph.DiagnosticMode.OPTICAL_CAUSTICS) {
                            pool.diagnostic.bind()
                            GLES30.glClearColor(0f, 0f, 0f, 1f)
                            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                            renderCausticsPass(s, opt, snapshot, pool.diagnostic, diagnosticOnly = true)
                            if (capturePassDir != null) {
                                opticalPngShas.put(
                                    "caustics",
                                    captureTarget(pool.diagnostic, File(capturePassDir, "opt_caustics.png"))
                                )
                            }
                        }
                    }
                }

                WaterWorldRenderGraph.PassId.SPHERE_FRONT -> {
                    if (!environmentOnlyCapture) {
                        pool.copyColor(pool.scene, pool.snapshot, "pass09_pre_glass_front")
                        orbGlyphTransitionRenderer.drawSceneObject(pool.scene, "sphere_front", fullscreenVao, transitionFrameParams) {
                            renderGlassPass(s, opt, snapshot, pool.snapshot, pool.scene, passSide = 1, diagnosticOnly = false)
                        }
                        drawCount = 1
                        opticalNodesExecuted += WaterWorldRenderGraph.OpticalNodeId.GLASS_REFRACTION.wireId
                        if (capturePassDir != null || mode == WaterWorldRenderGraph.DiagnosticMode.OPTICAL_GLASS_REFRACTION) {
                            renderGlassPass(s, opt, snapshot, pool.snapshot, pool.diagnostic, passSide = 1, diagnosticOnly = true)
                            if (capturePassDir != null) {
                                opticalPngShas.put(
                                    "glass_refraction",
                                    captureTarget(pool.diagnostic, File(capturePassDir, "opt_glass_refraction.png"))
                                )
                            }
                        }
                    }
                }

                WaterWorldRenderGraph.PassId.FINAL_COMPOSITE -> {
                    runBloomChain(s, opt, snapshot, pool, diagnosticOnly = false, outputTarget = finalOutputTarget)
                    opticalNodesExecuted += WaterWorldRenderGraph.OpticalNodeId.BLOOM.wireId
                    if (capturePassDir != null || mode == WaterWorldRenderGraph.DiagnosticMode.OPTICAL_BLOOM) {
                        runBloomChain(s, opt, snapshot, pool, diagnosticOnly = true)
                        if (capturePassDir != null) {
                            opticalPngShas.put(
                                "bloom",
                                captureTarget(pool.diagnostic, File(capturePassDir, "opt_bloom.png"))
                            )
                        }
                    }
                    drawCount += renderBokehLayer(s, opt, snapshot, "FG", finalOutputTarget)
                    finalOutputTarget.bind()
                    GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                    GLES30.glDepthMask(false)
                    GLES30.glEnable(GLES30.GL_BLEND)
                    GLES30.glBlendFuncSeparate(
                        GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA,
                        GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA
                    )
                    for (item in stageDraws) {
                        drawParticleQuad(s, opt, snapshot, item, canvasW, canvasH, isOuterDroplet = true)
                        drawCount++
                    }
                    if (capturePassDir != null || mode == WaterWorldRenderGraph.DiagnosticMode.OPTICAL_BOKEH) {
                        pool.diagnostic.bind()
                        GLES30.glClearColor(0f, 0f, 0f, 1f)
                        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                        renderBokehLayer(s, opt, snapshot, "BG", pool.diagnostic)
                        renderBokehLayer(s, opt, snapshot, "FG", pool.diagnostic)
                        if (capturePassDir != null) {
                            opticalPngShas.put(
                                "bokeh",
                                captureTarget(pool.diagnostic, File(capturePassDir, "opt_bokeh.png"))
                            )
                        }
                    }
                }
            }

            } finally {
                if (stageTimerPass != null) gpuTimerQueryRing?.end()
            }
            checkError(stage.passId.wireId)
            val stageMs = (System.nanoTime() - stageStartNs) / 1_000_000.0
            passRecords += WaterWorldRenderGraph.PassExecutionRecord(
                passId = stage.passId,
                drawCount = drawCount,
                elapsedCpuMs = stageMs,
                fboComplete = true,
                depthWriteEnabled = stage.depthWrite,
                opticalNodesApplied = stage.opticalNodes.map { it.wireId }
            )

            val currentTarget = if (stage.passId == WaterWorldRenderGraph.PassId.FINAL_COMPOSITE) {
                finalOutputTarget
            } else {
                pool.scene
            }
            if (capturePassDir != null) {
                val pFile = File(capturePassDir, "${stage.passId.wireId.lowercase()}.png")
                passPngShas.put(stage.passId.wireId, captureTarget(currentTarget, pFile))
            }
            if ((mode == WaterWorldRenderGraph.DiagnosticMode.PASS_RESIDENT_BACK &&
                    stage.passId == WaterWorldRenderGraph.PassId.RESIDENT_BACK) ||
                (mode == WaterWorldRenderGraph.DiagnosticMode.PASS_FISH &&
                    stage.passId == WaterWorldRenderGraph.PassId.FISH) ||
                (mode == WaterWorldRenderGraph.DiagnosticMode.PASS_RESIDENT_FRONT &&
                    stage.passId == WaterWorldRenderGraph.PassId.RESIDENT_FRONT)
            ) {
                pool.copyColor(currentTarget, pool.diagnostic, "diag_${stage.passId.wireId}")
            }
        }

        if (mode != WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE) {
            pool.copyColor(pool.diagnostic, pool.finalTarget, "present_diagnostic_${mode.name}")
        }

        val orbGlyphTransitionStatus = if (includeTransitionOverlay &&
            mode == WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE && !environmentOnlyCapture
        ) {
            orbGlyphTransitionRenderer.updatePendingPboReadbacks(transitionPboReadbackQueue.inFlightCount)
            val status = orbGlyphTransitionRenderer.renderPostFinalIfActive(
                pool = pool,
                opt = opt,
                fullscreenVao = fullscreenVao,
                frameSnapshot = snapshot,
                presentedFrameId = presentedFrameId,
                sceneSnapshotFactory = ::lockTransitionSceneSnapshot,
                sourceRegistryProvider = { directory, sceneSnapshot, capture, remainingDeadlineMs, ensureActive ->
                    captureTransitionSourceRegistry(directory, sceneSnapshot, capture, remainingDeadlineMs, ensureActive)
                },
                captureOnGlThread = { request -> captureTransitionMask(request, deferEvidenceProcessing = true) },
                pollReadbacks = transitionPboReadbackQueue::poll,
                environmentCapture = { sceneSnapshot ->
                    captureEnvironmentSnapshot(sceneSnapshot.frame)
                    sceneSnapshot.snapshotFingerprint
                },
                renderGraphProgramIds = s.allPrograms().map { it.id },
                nowNs = frameClockNs,
            )
            val terminal = status.state in setOf(
                OrbGlyphTransitionController.TransitionState.COMPLETE,
                OrbGlyphTransitionController.TransitionState.FAILED,
                OrbGlyphTransitionController.TransitionState.CANCELLED,
                OrbGlyphTransitionController.TransitionState.CONTEXT_LOST,
            )
            val prewarmState = orbGlyphTransitionRenderer.prewarmStatusSnapshot().state
            val prewarmTerminal = prewarmState in setOf("FAILED", "TIMEOUT", "CANCELLED", "CONTEXT_LOST")
            if ((terminal || prewarmTerminal) && transitionPboReadbackQueue.inFlightCount > 0) {
                transitionPboReadbackQueue.release()
            }
            orbGlyphTransitionRenderer.updatePendingPboReadbacks(transitionPboReadbackQueue.inFlightCount)
            status
        } else {
            orbGlyphTransitionRenderer.statusSnapshot()
        }

        GLES30.glDepthMask(true)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        val totalCpuMs = (System.nanoTime() - cpuStartNs) / 1_000_000.0
        gpuTimerQueryRing?.poll()
        val executedPassesArr = JSONArray()
        val passRecordsArr = JSONArray()
        passRecords.forEach {
            executedPassesArr.put(it.passId.wireId)
            passRecordsArr.put(it.toJson())
        }
        val glVendor = GLES30.glGetString(GLES30.GL_VENDOR).orEmpty()
        val glRenderer = GLES30.glGetString(GLES30.GL_RENDERER).orEmpty()
        val glVersion = GLES30.glGetString(GLES30.GL_VERSION).orEmpty()
        val glslVersion = GLES30.glGetString(GLES30.GL_SHADING_LANGUAGE_VERSION).orEmpty()
        val gpuStatus = WaterWorldGpuRendererClassifier.classify(glVendor, glRenderer, glVersion)
        val rendererClass = when (gpuStatus) {
            "SOFTWARE_GLES_DETECTED" -> "ANDROID_SOFTWARE_GLES_DETECTED"
            "HARDWARE_GLES_DETECTED" -> "ANDROID_HARDWARE_GLES_DETECTED"
            else -> "BACKEND_UNKNOWN"
        }

        val fboMemBytes = pool.estimatedGpuMemoryBytes()
        val coreTexMemBytes = coreVolumeRenderer?.volumeTelemetry?.gpuMemoryBytes ?: 0L
        val texMemBytes = loader.uploadedTextureBytes + coreTexMemBytes
        val totalMemBytes = fboMemBytes + texMemBytes
        val mbDiv = 1024.0 * 1024.0
        val gpuTimerMetrics = gpuTimerQueryRing?.metricsJson()
            ?: JSONObject().put("status", "GPU_TIMER_UNAVAILABLE").put("cpuTimingSubstituted", false)
        val runtimeMem = Runtime.getRuntime()
        val javaHeapUsedMb = (runtimeMem.totalMemory() - runtimeMem.freeMemory()) / mbDiv
        val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / mbDiv
        val coreValidation = WaterWorldCoreMotionAdapter.validateRotationMatrix(snapshot.coreState.rotationMat3)
        val coreInspectionJson = lastCoreInspection?.toJson() ?: JSONObject()
            .put("core3DVolumeEnabled", false)
            .put("coreRenderMode", OrbFluidVolumeRenderer.CoreRenderMode.CORE_VOLUME_ONLY.name)
            .put("coreVolumeLifecycleState", coreVolumeLifecycleState.name)
            .put("statusMessage", coreVolumeStatusMessage)

        return JSONObject()
            .put("sceneVersion", "water-world-v2.1-work3.1-core3d-gpu")
            .put("glVendor", glVendor)
            .put("glRenderer", glRenderer)
            .put("glVersion", glVersion)
            .put("glslVersion", glslVersion)
            .put("androidApi", android.os.Build.VERSION.SDK_INT)
            .put("deviceModel", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim())
            .put("renderResolution", JSONArray(listOf(pool.fullSize, pool.fullSize)))
            .put("fboFormat", "GL_RGBA8+GL_DEPTH_COMPONENT24")
            .put("shaderPrograms", JSONArray(WaterWorldShaders.SHADER_PROGRAM_NAMES))
            .put("shaderProgramCount", s.allPrograms().size + if (coreVolumeRenderer != null) 1 else 0)
            .put("shaderCompileLinkOk", true)
            .put("uniqueTextureCount", cache.uniqueGpuTextureCount() + 1 + if (isCoreVolumeReady) 4 else 0)
            .put("logicalTextureAliasCount", cache.logicalAliasCount())
            .put("textureUploadCount", cache.totalUploadCount)
            .put("textureCacheHits", cache.totalCacheHitCount)
            .put("estimatedFboMemoryMb", fboMemBytes / mbDiv)
            .put("estimatedTextureMemoryMb", texMemBytes / mbDiv)
            .put("estimatedCore3dVolumeMemoryMb", coreTexMemBytes / mbDiv)
            .put("estimatedTotalGpuMemoryMb", totalMemBytes / mbDiv)
            .put("javaHeapUsedMb", javaHeapUsedMb)
            .put("nativeHeapAllocatedMb", nativeHeapMb)
            .put("glErrorCount", glErrorCount)
            .put("presentedFrameId", presentedFrameId)
            .put("presentViewport", lastPresentViewport?.toJson() ?: JSONObject.NULL)
            .put("cpuFrameTimeMs", totalCpuMs)
            .put("gpuFrameTimeMs", JSONObject.NULL)
            .put("gpuFrameTimeStatus", "NOT_AVAILABLE_NO_AGGREGATE_QUERY")
            .put("gpuTimerStatus", gpuTimerMetrics.optString("status", "GPU_TIMER_UNAVAILABLE"))
            .put("gpuTimerMetrics", gpuTimerMetrics)
            .put("gpuBackendIdentity", JSONObject()
                .put("classification", gpuStatus)
                .put("vendor", glVendor)
                .put("renderer", glRenderer)
                .put("version", glVersion)
                .put("maleoonDetected", "$glVendor $glRenderer".contains("maleoon", ignoreCase = true))
                .put("source", "EGL_CONTEXT_GL_VENDOR_RENDERER_VERSION"))
            .put("residentGeometryMetrics", residentGeometryMetrics())
            .put("fishGeometryMetrics", fishGeometryMetrics())
            .put("derivedAssetManifest", derivedAssetManifest())
            .put("sourceFingerprints", sourceFingerprints())
            .put("actualCoreUniforms", JSONObject()
                .put("uRaymarchStepsRequested", coreRaymarchSteps)
                .put("uRaymarchStepsReadback", actualCoreUniformSteps ?: JSONObject.NULL)
                .put("bindingStatus", actualCoreUniformBindingStatus)
                .put("programId", actualCoreUniformProgramId)
                .put("qualityTier", coreQualityTier.name)
                .put("override", coreQualityTierOverride?.name ?: "AUTO")
                .put("qualitySelectionReason", coreQualitySelectionReason)
                .put("gpuBackendClassification", gpuStatus)
                .put("volumeSlices", WaterWorldMotionContract.CORE_VOLUME_SLICE_COUNT)
                .put("uCoreRotationMat3", JSONArray(snapshot.coreState.rotationMat3.toList())))
            .put("rendererClass", rendererClass)
            .put("hardwareGpuVerified", false)
            .put("gpuBackendClassification", gpuStatus)
            .put("hardwareGpuVerificationStatus", "NOT_VERIFIED_BY_RENDERER")
            .put("devicePerformanceVerificationStatus", "USER_DEVICE_QA_PENDING")
            .put("deviceVisualVerificationStatus", "USER_DEVICE_QA_PENDING")
            .put("gpuRendererClass", gpuStatus)
            .put("drawCount", allDraws.size + if (lastCoreInspection != null) 1 else 0)
            .put("passCount", passRecords.size)
            .put("stageCount", 11)
            .put("opticalNodeCount", opticalNodesExecuted.size)
            .put("executedPasses", executedPassesArr)
            .put("passRecords", passRecordsArr)
            .put("opticalNodesExecuted", JSONArray(opticalNodesExecuted.toList()))
            .put("diagnosticMode", mode.name)
            .put("frameId", snapshot.frameId)
            .put("timeSeconds", snapshot.globalTimeSeconds)
            .put("staticReferenceMode", snapshot.staticReferenceMode)
            .put("motionElementCount", snapshot.elementStates.size)
            .put("motionDependencyCount", snapshot.dependencyStates.size)
            .put("coreVolumeSliceCount", snapshot.coreState.sliceCount)
            .put("coreVolumeSliceSemantics", snapshot.coreState.sliceSemantics)
            .put("coreFilamentStatus", snapshot.coreState.filamentStatus)
            .put("core3DVolumeEnabled", lastCoreInspection?.core3DVolumeEnabled ?: false)
            .put("coreVolumeLifecycleState", coreVolumeLifecycleState.name)
            .put("coreRotationMatDet", coreValidation.determinant.toDouble())
            .put("coreRotationMatOrthoError", coreValidation.maxOrthogonalityError.toDouble())
            .put("core3dGpuInspection", coreInspectionJson)
            .put("coreFidelity", coreFidelity?.let { JSONObject(it.toRuntimeSummaryJson()) }
                ?: JSONObject().put("status", "NOT_APPLICABLE_OFFSCREEN"))
            .put("coreFidelityLoadedFromAssets", coreFidelity?.loadedFromAssets ?: false)
            .put("coreFidelityConfigSha256", coreFidelity?.configSha256 ?: "NOT_AVAILABLE")
            .put("coreFidelityStatus", if (coreFidelity?.loadedFromAssets == true) "VERIFIED_ASSET" else "NOT_APPLICABLE_OFFSCREEN")
            .put("coreQualityTier", coreQualityTier.name)
            .put("coreQualityTierOverride", coreQualityTierOverride?.name ?: "AUTO")
            .put("coreRaymarchSteps", coreRaymarchSteps)
            .put("residentAlphaMode", "PREMULTIPLIED")
            .put("residentBlendFunction", "GL_ONE,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ONE_MINUS_SRC_ALPHA")
            .put("residentPassStateRestoreCount", residentPassStateRestoreCount)
            .put("actualRenderParameters", JSONObject()
                .put("bloomStrength", opt.bloomStrength * snapshot.waterOptics.bloomResponseScale)
                .put("backRefractionStrength", opt.backRefractionStrength * snapshot.waterOptics.glassRefractionScale)
                .put("frontRefractionStrength", opt.frontRefractionStrength * snapshot.waterOptics.glassRefractionScale)
                .put("waterNormalStrength", opt.waterNormalStrength)
                .put("residentAlphaMode", "PREMULTIPLIED")
                .put("residentBlendFunction", "GL_ONE,GL_ONE_MINUS_SRC_ALPHA,GL_ONE,GL_ONE_MINUS_SRC_ALPHA")
                .put("residentOrbitSpeedRadPerSecMax", snapshot.residentStates.values.maxOfOrNull { kotlin.math.abs(it.orbitalAngularVelocityRadPerSec) } ?: 0f)
                .put("fishTailAmplitudeMaxPx", snapshot.fishStates.values.maxOfOrNull { it.tailAmpPx } ?: 0f)
                .put("fishBodyWaveAmplitudeRatio", 0.22)
                .put("plantSwayAmplitudeMaxPx", snapshot.plantStates.values.maxOfOrNull { it.swayAmpPx } ?: 0f))
            .put("residentVisibilityByGroup", JSONObject().also { states ->
                RESIDENT_GROUP_KEYS.forEach { group -> states.put(group, residentVisibilityOverrides[group] != false) }
            })
            .put("residentSegmentDrawCountByGroup", JSONObject().also { counts ->
                RESIDENT_GROUP_KEYS.forEach { group ->
                    val count = listOf(WaterWorldRenderGraph.PassId.RESIDENT_BACK, WaterWorldRenderGraph.PassId.RESIDENT_FRONT)
                        .sumOf { pass -> drawsByPass[pass].orEmpty().count { it.residentGroupKey == group && residentVisibilityOverrides[group] != false } }
                    counts.put(group, count)
                }
            })
            .put("fboComplete", passRecords.all { it.fboComplete })
            .put("orbGlyphTransition", orbGlyphTransitionStatus.toJson())
            .put("passPngSha256", passPngShas)
            .put("opticalPngSha256", opticalPngShas)
    }

    private fun drawMeshCoverageMask(
        request: TransitionMaskCaptureRequest,
        item: DrawItem,
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        pool: WaterWorldRenderTargetPool,
    ) {
        val binding = item.binding
        val program = transitionMaskCapture.meshProgram()
        program.use()
        GLES30.glUniform2f(program.uniform("uCanvas"), pool.fullSize.toFloat(), pool.fullSize.toFloat())
        GLES30.glUniformMatrix4fv(program.uniform("uModel"), 1, false, binding.model, 0)
        GLES30.glUniform1i(program.uniform("uDeformMode"), 0)
        GLES30.glUniform4f(program.uniform("uDeformParams"), 0f, 0f, 0f, 0f)
        GLES30.glUniform4fv(program.uniform("uTint"), 1, binding.tint, 0)
        GLES30.glUniform1f(program.uniform("uAlphaCutoff"), binding.alphaCutoff)
        GLES30.glUniform1f(program.uniform("uSphereClip"), if (binding.sphereClip) 1f else 0f)
        GLES30.glUniform2f(program.uniform("uSphereCenter"), opt.sphereCenterPx[0], opt.sphereCenterPx[1])
        GLES30.glUniform1f(program.uniform("uSphereInnerRadius"), opt.sphereInnerRadiusPx)
        val mode = when {
            request.maskType == TransitionMaskCaptureRequest.MaskType.SOURCE_ALPHA_MASK -> 0
            binding.shaderProgram == WaterWorldRenderGraph.ShaderProgramId.PARTICLE_BOKEH -> 2
            else -> 1
        }
        GLES30.glUniform1i(program.uniform("uMaskMode"), mode)
        GLES30.glUniform1i(
            program.uniform("uIsOuterDroplet"),
            if (binding.passId == WaterWorldRenderGraph.PassId.FINAL_COMPOSITE) 1 else 0,
        )
        GLES30.glUniform1f(program.uniform("uAlphaScale"), 1f)
        pool.assertNoFeedback(listOf(item.texture), checkNotNull(targetPool).maskCapture, "mask_" + binding.objectId)
        bindTex(0, item.texture)
        GLES30.glUniform1i(program.uniform("uTexture"), 0)
        item.mesh.draw()
    }

    private fun drawResidentCoverageMask(
        item: DrawItem,
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
    ) {
        val binding = item.binding
        val mapping = checkNotNull(item.residentSegmentMapping)
        val program = transitionMaskCapture.residentProgram()
        program.use()
        GLES30.glUniform2f(program.uniform("uCanvas"), 1254f, 1254f)
        GLES30.glUniformMatrix4fv(program.uniform("uModel"), 1, false, binding.model, 0)
        GLES30.glUniform1i(program.uniform("uDeformMode"), 0)
        GLES30.glUniform1i(program.uniform("uResidentGeometryMode"), if (residentGeometryV2Enabled) 2 else 0)
        GLES30.glUniform4f(program.uniform("uDeformParams"), 0f, 0f, 0f, 0f)
        GLES30.glUniform4f(
            program.uniform("uSegmentArcRange"),
            mapping.segmentArcLengthStart,
            mapping.segmentArcLengthEnd,
            mapping.localUvDirection,
            mapping.localFlowPhaseOffset,
        )
        GLES30.glUniformMatrix3fv(
            program.uniform("uResidentOrbitMat"),
            1,
            false,
            WaterWorldResidentOrbitalMath.IDENTITY_MAT3_READONLY,
            0,
        )
        GLES30.glUniform3f(
            program.uniform("uCoreCenterPx"),
            opt.sphereCenterPx[0],
            opt.sphereCenterPx[1],
            0f,
        )
        GLES30.glUniform1f(program.uniform("uCoreRadiusPx"), opt.sphereInnerRadiusPx)
        GLES30.glUniform1i(program.uniform("uResidentOrbitEnabled"), 0)
        GLES30.glUniform4fv(program.uniform("uTint"), 1, binding.tint, 0)
        GLES30.glUniform1f(program.uniform("uRibbonStyle"), binding.ribbonStyle)
        residentMesh(item).draw()
    }

    private fun drawScreenSpaceCoverageMask(
        objectId: String,
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
    ) {
        val program = transitionMaskCapture.fullscreenProgram()
        program.use()
        GLES30.glUniform2f(program.uniform("uCanvas"), 1254f, 1254f)
        GLES30.glUniform2f(program.uniform("uSphereCenter"), opt.sphereCenterPx[0], opt.sphereCenterPx[1])
        GLES30.glUniform1f(program.uniform("uSphereOuterRadius"), opt.sphereOuterRadiusPx)
        GLES30.glUniform1f(program.uniform("uSphereInnerRadius"), opt.sphereInnerRadiusPx)
        val kind = when (objectId) {
            "sphere_back" -> 0
            "water" -> 1
            "underwater_caustics_lighting" -> 2
            "sphere_front" -> 3
            else -> error("No screen-space mask mapping for " + objectId)
        }
        GLES30.glUniform1i(program.uniform("uScreenMaskKind"), kind)
        drawFullscreenTriangle()
    }

    private fun drawContributionMask(
        request: TransitionMaskCaptureRequest,
        item: DrawItem,
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        pool: WaterWorldRenderTargetPool,
    ) {
        when (request.objectId) {
            "sphere_back", "sphere_front" -> {
                pool.copyColor(pool.transitionT0SceneSource, pool.snapshot, "mask_glass_t0_source_" + request.objectId)
                renderGlassPass(
                    s = s,
                    opt = opt,
                    snapshot = request.snapshot,
                    snapshotTarget = pool.snapshot,
                    dst = pool.maskCapture,
                    passSide = if (request.objectId == "sphere_back") 0 else 1,
                    diagnosticOnly = true,
                )
            }
            "water" -> {
                pool.copyColor(pool.transitionT0SceneSource, pool.snapshot, "mask_water_t0_source")
                renderWaterPass(
                    s = s,
                    opt = opt,
                    snapshot = request.snapshot,
                    snapshotTarget = pool.snapshot,
                    waterbedTex = item.texture,
                    dst = pool.maskCapture,
                    diagnosticOnly = true,
                )
            }
            "underwater_caustics_lighting" -> {
                renderCausticsPass(s, opt, request.snapshot, pool.maskCapture, diagnosticOnly = true)
            }
            else -> error("CONTRIBUTION_MASK is unsupported for DrawBinding " + request.objectId)
        }
    }

    private fun drawCoreDensityMask(
        request: TransitionMaskCaptureRequest,
        pool: WaterWorldRenderTargetPool,
    ) {
        require(request.maskType == TransitionMaskCaptureRequest.MaskType.CONTRIBUTION_MASK) {
            "CoreVolume3D requires CONTRIBUTION_MASK with CORE_DENSITY diagnostics"
        }
        val renderer = checkNotNull(coreVolumeRenderer) { "Core 3D renderer is unavailable" }
        val camera = checkNotNull(coreVolumeCamera) { "Core 3D camera is unavailable" }
        check(renderer.isVolumeReady) { "Core 3D 32-slice volume is not ready" }
        pool.copyColor(pool.transitionT0SceneSource, pool.snapshot, "mask_core_volume_t0_refraction_source")
        pool.maskCapture.bind()
        val coreMotion = WaterWorldCoreMotionAdapter.toAIOrbMotionSnapshot(request.snapshot)
        renderer.drawVolumeOnly(
            modelMatrix = camera.modelMatrix,
            invModelMatrix = camera.invModelMatrix,
            viewMatrix = camera.viewMatrix,
            projMatrix = camera.projMatrix,
            cameraPos = camera.cameraPos,
            refractionTexId = pool.snapshot.texture,
            fboWidth = pool.fullSize,
            fboHeight = pool.fullSize,
            motion = coreMotion,
            densityScale = request.snapshot.coreState.densityScale,
            colorShift = request.snapshot.coreState.colorShift,
            diagMode = OrbFluidVolumeRenderer.CoreDiagMode.CORE_DENSITY,
            fidelity = checkNotNull(coreFidelity) { "CORE_FIDELITY_CONFIG_NOT_LOADED_FOR_PRODUCTION_DRAW" },
            raymarchSteps = coreRaymarchSteps,
        )
    }

    private fun drawCoreDensitySlice(request: TransitionMaskCaptureRequest) {
        require(request.maskType == TransitionMaskCaptureRequest.MaskType.CORE_VOLUME_DENSITY_SLICE)
        val sliceIndex = checkNotNull(request.sliceIndex)
        val drawSlice = {
        val renderer = checkNotNull(coreVolumeRenderer) { "Core 3D renderer is unavailable" }
        val binding = renderer.prepareVolumeDensitySlice(sliceIndex)
        request.gpuCaptureMetadata = TransitionMaskGpuCaptureMetadata(
            sliceIndex = binding.sliceIndex,
            zCoordinate = binding.zCoordinate,
            sourceTextureId = binding.sourceTextureId,
            shaderProgramId = binding.shaderProgramId,
        )
        GLES30.glBindVertexArray(fullscreenVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) { "Core Volume density slice draw GL error: 0x${error.toString(16)}" }
        }
        if (sliceIndex == 0) {
            WaterWorldR1_4Diagnostics.trace(
                "A21_FIRST_VOLUME_SLICE_CAPTURE",
                JSONObject().put("captureId", request.captureId).put("sliceIndex", sliceIndex)
                    .put("sceneGeneration", sceneGeneration).put("glContextGeneration", glContextGeneration),
            ) { drawSlice() }
        } else {
            drawSlice()
        }
    }

    private fun drawTransparentEntity(
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        snapshot: WaterWorldDynamicFrameSnapshot,
        item: DrawItem,
        canvasW: Float,
        canvasH: Float,
        farHaze: Float
    ) {
        val b = item.binding
        s.transparent.use()
        GLES30.glUniform2f(s.transparent.uniform("uCanvas"), canvasW, canvasH)

        var modelToUse = b.model
        var deformMode = 0
        var p0 = 0f
        var p1 = 0f
        var p2 = 0f
        var p3 = 0f
        var effectiveFarHaze = farHaze

        if (!snapshot.staticReferenceMode) {
            if (b.materialName == "fish") {
                val fishState = snapshot.fishStates[b.objectId]
                if (fishState != null) {
                    writeFishModelMatrix(b.model, fishState, scratchModel)
                    modelToUse = scratchModel
                    deformMode = 1
                    p0 = fishState.tailAmpPx
                    p1 = fishState.tailPhaseRad
                    p2 = fishState.finAmpPx
                    p3 = fishState.finPhaseRad
                    // Subtle depth tint when fish glides through rear arc (z < 0)
                    if (fishState.offsetZ < 0f) {
                        effectiveFarHaze = (effectiveFarHaze + (-fishState.offsetZ) * 0.16f).coerceAtMost(0.32f)
                    }
                }
            } else if (b.materialName == "plant") {
                val plantState = item.plantElementId?.let { snapshot.plantStates[it] }
                if (plantState != null) {
                    deformMode = 2
                    val farScale = if (farHaze > 0.01f) 0.72f else 1.0f
                    p0 = plantState.swayAmpPx * farScale
                    p1 = plantState.swayPhaseRad
                    p2 = plantState.leafFlutterAmpPx * farScale
                    p3 = plantState.leafFlutterPhaseRad
                }
            }
        }

        GLES30.glUniform1i(s.transparent.uniform("uDeformMode"), deformMode)
        GLES30.glUniform4f(s.transparent.uniform("uDeformParams"), p0, p1, p2, p3)
        GLES30.glUniform4f(
            s.transparent.uniform("uFishRigWeights"),
            WaterWorldFishMotionRigV2.HEAD_ANCHOR_START_U,
            WaterWorldFishMotionRigV2.TAIL_PEDUNCLE_CENTER_T,
            WaterWorldFishMotionRigV2.PECTORAL_FIN_CENTER_U,
            WaterWorldFishMotionRigV2.TAIL_FIN_EXTENT_T,
        )
        GLES30.glUniformMatrix4fv(s.transparent.uniform("uModel"), 1, false, modelToUse, 0)
        GLES30.glUniform4fv(s.transparent.uniform("uTint"), 1, b.tint, 0)
        GLES30.glUniform3fv(s.transparent.uniform("uKeyColor"), 1, b.lightColor, 0)
        GLES30.glUniform1f(s.transparent.uniform("uAmbient"), b.ambient)
        GLES30.glUniform1f(s.transparent.uniform("uAlphaCutoff"), b.alphaCutoff)
        GLES30.glUniform1f(s.transparent.uniform("uSphereClip"), if (b.sphereClip) 1f else 0f)
        GLES30.glUniform2f(s.transparent.uniform("uSphereCenter"), opt.sphereCenterPx[0], opt.sphereCenterPx[1])
        GLES30.glUniform1f(s.transparent.uniform("uSphereInnerRadius"), opt.sphereInnerRadiusPx)
        val matMode = when {
            b.materialName == "fish" -> 0
            b.materialName == "plant" -> 1
            b.objectId == "rock_03" -> 3
            else -> 2
        }
        GLES30.glUniform1i(s.transparent.uniform("uMaterialMode"), matMode)
        GLES30.glUniform1f(s.transparent.uniform("uFarHaze"), effectiveFarHaze)
        val wo = snapshot.waterOptics
        val rockGain = if (snapshot.staticReferenceMode) 1f else (item.rockElementId?.let { snapshot.rockStates[it]?.causticsGain } ?: 1f)
        GLES30.glUniform2f(s.transparent.uniform("uWaterNormalOffset"), wo.waterNormalOffsetU, wo.waterNormalOffsetV)
        GLES30.glUniform1f(s.transparent.uniform("uCausticsPhase"), wo.causticsPhaseRad)
        GLES30.glUniform1f(s.transparent.uniform("uCausticsGain"), rockGain)
        bindTex(0, item.texture)
        GLES30.glUniform1i(s.transparent.uniform("uTexture"), 0)
        bindTex(1, causticsHeightTex)
        GLES30.glUniform1i(s.transparent.uniform("uCausticsTex"), 1)
        bindTex(2, waterNormalTex)
        GLES30.glUniform1i(s.transparent.uniform("uWaterNormalTex"), 2)
        item.mesh.draw()
    }

    private fun drawParticleQuad(
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        snapshot: WaterWorldDynamicFrameSnapshot,
        item: DrawItem,
        canvasW: Float,
        canvasH: Float,
        isOuterDroplet: Boolean
    ) {
        val b = item.binding
        val bState = if (isOuterDroplet) {
            snapshot.outerBubbleStates[b.objectId]
        } else {
            snapshot.innerBubbleStates[b.objectId]
        }
        val alphaScale = if (!snapshot.staticReferenceMode && bState != null) bState.alphaMul else 1f
        if (alphaScale < 0.002f) return

        val modelToUse = if (!snapshot.staticReferenceMode && bState != null) {
            writeBubbleModelMatrix(b.model, item.mesh.centerX, item.mesh.centerY, bState, scratchModel)
            scratchModel
        } else {
            b.model
        }

        s.particleBokeh.use()
        GLES30.glUniform2f(s.particleBokeh.uniform("uCanvas"), canvasW, canvasH)
        GLES30.glUniform1i(s.particleBokeh.uniform("uDeformMode"), 0)
        GLES30.glUniform4f(s.particleBokeh.uniform("uDeformParams"), 0f, 0f, 0f, 0f)
        GLES30.glUniformMatrix4fv(s.particleBokeh.uniform("uModel"), 1, false, modelToUse, 0)
        GLES30.glUniform4fv(s.particleBokeh.uniform("uTint"), 1, b.tint, 0)
        GLES30.glUniform1f(s.particleBokeh.uniform("uSphereClip"), if (b.sphereClip) 1f else 0f)
        GLES30.glUniform2f(s.particleBokeh.uniform("uSphereCenter"), opt.sphereCenterPx[0], opt.sphereCenterPx[1])
        GLES30.glUniform1f(s.particleBokeh.uniform("uSphereInnerRadius"), opt.sphereInnerRadiusPx)
        GLES30.glUniform1i(s.particleBokeh.uniform("uIsOuterDroplet"), if (isOuterDroplet) 1 else 0)
        GLES30.glUniform1f(s.particleBokeh.uniform("uAlphaScale"), alphaScale)
        bindTex(0, item.texture)
        GLES30.glUniform1i(s.particleBokeh.uniform("uTexture"), 0)
        item.mesh.draw()
    }

    private fun renderWaterPass(
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        snapshot: WaterWorldDynamicFrameSnapshot,
        snapshotTarget: WaterWorldRenderTarget,
        waterbedTex: Int,
        dst: WaterWorldRenderTarget,
        diagnosticOnly: Boolean
    ) {
        check(snapshotTarget.texture != dst.texture) { "FBO feedback in Water pass" }
        dst.bind()
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        if (diagnosticOnly) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glDisable(GLES30.GL_BLEND)
        } else {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        }
        val wo = snapshot.waterOptics
        s.water.use()
        GLES30.glUniform2f(s.water.uniform("uCanvas"), dst.size.toFloat(), dst.height.toFloat())
        GLES30.glUniform2f(s.water.uniform("uSphereCenter"), opt.sphereCenterPx[0], opt.sphereCenterPx[1])
        GLES30.glUniform1f(s.water.uniform("uSphereInnerRadius"), opt.sphereInnerRadiusPx)
        GLES30.glUniform1f(s.water.uniform("uNormalStrength"), opt.waterNormalStrength)
        GLES30.glUniform1f(s.water.uniform("uMeniscusBaseY"), opt.meniscusBaseYNorm)
        GLES30.glUniform1f(s.water.uniform("uMeniscusAmp"), opt.meniscusWaveAmpNorm)
        GLES30.glUniform1f(s.water.uniform("uMeniscusThick"), opt.meniscusThicknessNorm)
        GLES30.glUniform3fv(s.water.uniform("uAirDomeTop"), 1, opt.airDomeTopColor, 0)
        GLES30.glUniform3fv(s.water.uniform("uAirDomeWarm"), 1, opt.airDomeWarmColor, 0)
        GLES30.glUniform3fv(s.water.uniform("uWaterShallow"), 1, opt.waterShallowColor, 0)
        GLES30.glUniform3fv(s.water.uniform("uWaterMid"), 1, opt.waterMidColor, 0)
        GLES30.glUniform3fv(s.water.uniform("uWaterDeep"), 1, opt.waterDeepColor, 0)
        GLES30.glUniform1f(s.water.uniform("uWaterbedBlend"), opt.waterbedBlend)
        GLES30.glUniform1i(s.water.uniform("uDiagnosticOnly"), if (diagnosticOnly) 1 else 0)
        GLES30.glUniform2f(s.water.uniform("uWaterNormalOffset"), wo.waterNormalOffsetU, wo.waterNormalOffsetV)
        GLES30.glUniform2f(s.water.uniform("uMeniscusPhases"), wo.meniscusWavePhaseRad, wo.meniscusSecondaryPhaseRad)
        bindTex(0, snapshotTarget.texture); GLES30.glUniform1i(s.water.uniform("uSceneSnapshot"), 0)
        bindTex(1, waterbedTex); GLES30.glUniform1i(s.water.uniform("uWaterbedTex"), 1)
        bindTex(2, waterNormalTex); GLES30.glUniform1i(s.water.uniform("uWaterNormalTex"), 2)
        bindTex(3, waterDepthTex); GLES30.glUniform1i(s.water.uniform("uWaterDepthTex"), 3)
        bindTex(4, causticsHeightTex); GLES30.glUniform1i(s.water.uniform("uCausticsTex"), 4)
        drawFullscreenTriangle()
    }

    private fun renderGlassPass(
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        snapshot: WaterWorldDynamicFrameSnapshot,
        snapshotTarget: WaterWorldRenderTarget,
        dst: WaterWorldRenderTarget,
        passSide: Int,
        diagnosticOnly: Boolean
    ) {
        check(snapshotTarget.texture != dst.texture) { "FBO feedback in Glass pass $passSide" }
        dst.bind()
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_BLEND)
        val wo = snapshot.waterOptics
        s.glass.use()
        GLES30.glUniform2f(s.glass.uniform("uCanvas"), dst.size.toFloat(), dst.height.toFloat())
        GLES30.glUniform2f(s.glass.uniform("uSphereCenter"), opt.sphereCenterPx[0], opt.sphereCenterPx[1])
        GLES30.glUniform1f(s.glass.uniform("uSphereOuterRadius"), opt.sphereOuterRadiusPx)
        GLES30.glUniform1i(s.glass.uniform("uPassSide"), passSide)
        GLES30.glUniform1f(
            s.glass.uniform("uRefractionStrength"),
            if (passSide == 0) opt.backRefractionStrength else opt.frontRefractionStrength
        )
        GLES30.glUniform1f(s.glass.uniform("uDispersion"), opt.chromaticDispersion)
        GLES30.glUniform1f(s.glass.uniform("uFresnelPower"), opt.fresnelPower)
        GLES30.glUniform3fv(s.glass.uniform("uRimCool"), 1, opt.rimColorCool, 0)
        GLES30.glUniform3fv(s.glass.uniform("uRimWarm"), 1, opt.rimColorWarm, 0)
        GLES30.glUniform3fv(s.glass.uniform("uAbsorption"), 1, opt.glassAbsorptionColor, 0)
        GLES30.glUniform2fv(s.glass.uniform("uTopLeftFlare"), 1, opt.topLeftFlareNorm, 0)
        GLES30.glUniform1f(s.glass.uniform("uTopLeftRadius"), opt.topLeftFlareRadius)
        GLES30.glUniform3fv(s.glass.uniform("uTopLeftColor"), 1, opt.topLeftFlareColor, 0)
        GLES30.glUniform1f(s.glass.uniform("uTopLeftIntensity"), opt.topLeftFlareIntensity)
        GLES30.glUniform2fv(s.glass.uniform("uBottomRightFlare"), 1, opt.bottomRightFlareNorm, 0)
        GLES30.glUniform1f(s.glass.uniform("uBottomRightRadius"), opt.bottomRightFlareRadius)
        GLES30.glUniform3fv(s.glass.uniform("uBottomRightColor"), 1, opt.bottomRightFlareColor, 0)
        GLES30.glUniform1f(s.glass.uniform("uBottomRightIntensity"), opt.bottomRightFlareIntensity)
        GLES30.glUniform2fv(s.glass.uniform("uRightRimArc"), 1, opt.rightRimArcNorm, 0)
        GLES30.glUniform1f(s.glass.uniform("uRightRimIntensity"), opt.rightRimArcIntensity)
        GLES30.glUniform1i(s.glass.uniform("uDiagnosticOnly"), if (diagnosticOnly) 1 else 0)
        GLES30.glUniform1f(s.glass.uniform("uGlassRefractionScale"), wo.glassRefractionScale)
        GLES30.glUniform1f(s.glass.uniform("uGlassFresnelScale"), wo.glassFresnelScale)
        GLES30.glUniform1f(s.glass.uniform("uGlassOpticalPhase"), wo.glassOpticalPhaseRad)
        bindTex(0, snapshotTarget.texture); GLES30.glUniform1i(s.glass.uniform("uSceneSnapshot"), 0)
        bindTex(1, glassShellMaskTex); GLES30.glUniform1i(s.glass.uniform("uGlassShellMask"), 1)
        drawFullscreenTriangle()
    }

    private fun renderCausticsPass(
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        snapshot: WaterWorldDynamicFrameSnapshot,
        dst: WaterWorldRenderTarget,
        diagnosticOnly: Boolean
    ) {
        dst.bind()
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        if (diagnosticOnly) {
            GLES30.glDisable(GLES30.GL_BLEND)
        } else {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        }
        val wo = snapshot.waterOptics
        s.caustics.use()
        GLES30.glUniform2f(s.caustics.uniform("uCanvas"), dst.size.toFloat(), dst.height.toFloat())
        GLES30.glUniform2f(s.caustics.uniform("uSphereCenter"), opt.sphereCenterPx[0], opt.sphereCenterPx[1])
        GLES30.glUniform1f(s.caustics.uniform("uSphereInnerRadius"), opt.sphereInnerRadiusPx)
        GLES30.glUniform2fv(s.caustics.uniform("uSunOrigin"), 1, opt.sunOriginNorm, 0)
        GLES30.glUniform1f(s.caustics.uniform("uGodRayIntensity"), opt.godRayIntensity)
        GLES30.glUniform3fv(s.caustics.uniform("uGodRayColor"), 1, opt.godRayColor, 0)
        for (i in 0 until minOf(6, opt.godRayBeams.size)) {
            scratchBeamBuf[i * 3] = opt.godRayBeams[i].angleDeg
            scratchBeamBuf[i * 3 + 1] = opt.godRayBeams[i].widthDeg
            scratchBeamBuf[i * 3 + 2] = opt.godRayBeams[i].strength
        }
        GLES30.glUniform3fv(s.caustics.uniform("uBeams"), 6, scratchBeamBuf, 0)
        GLES30.glUniform1f(s.caustics.uniform("uSurfaceCausticStrength"), opt.surfaceCausticStrength)
        GLES30.glUniform1f(s.caustics.uniform("uBedCausticStrength"), opt.bedCausticStrength)
        GLES30.glUniform3fv(s.caustics.uniform("uBedCausticColor"), 1, opt.bedCausticColor, 0)
        GLES30.glUniform1i(s.caustics.uniform("uDiagnosticOnly"), if (diagnosticOnly) 1 else 0)
        GLES30.glUniform2f(s.caustics.uniform("uWaterNormalOffset"), wo.waterNormalOffsetU, wo.waterNormalOffsetV)
        GLES30.glUniform1f(s.caustics.uniform("uCausticsPhase"), wo.causticsPhaseRad)
        GLES30.glUniform1f(s.caustics.uniform("uLightingShimmer"), wo.lightingShimmerScale)
        bindTex(0, waterNormalTex); GLES30.glUniform1i(s.caustics.uniform("uWaterNormalTex"), 0)
        bindTex(1, causticsHeightTex); GLES30.glUniform1i(s.caustics.uniform("uCausticsTex"), 1)
        drawFullscreenTriangle()
    }

    private fun runBloomChain(
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        snapshot: WaterWorldDynamicFrameSnapshot,
        pool: WaterWorldRenderTargetPool,
        diagnosticOnly: Boolean,
        outputTarget: WaterWorldRenderTarget = pool.finalTarget,
    ) {
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_BLEND)

        pool.bloomHalfA.bind()
        s.bloomBright.use()
        bindTex(0, pool.scene.texture)
        GLES30.glUniform1i(s.bloomBright.uniform("uSceneTex"), 0)
        GLES30.glUniform1f(s.bloomBright.uniform("uThreshold"), opt.bloomThreshold)
        GLES30.glUniform1f(s.bloomBright.uniform("uSoftKnee"), opt.bloomSoftKnee)
        drawFullscreenTriangle()

        blurPass(s, pool.bloomHalfA, pool.bloomHalfB, horizontal = true)
        blurPass(s, pool.bloomHalfB, pool.bloomHalfA, horizontal = false)

        pool.copyColor(pool.bloomHalfA, pool.bloomQuarterA, "bloom_downsample_4x", GLES30.GL_LINEAR)
        blurPass(s, pool.bloomQuarterA, pool.bloomQuarterB, horizontal = true)
        blurPass(s, pool.bloomQuarterB, pool.bloomQuarterA, horizontal = false)

        val outTarget = if (diagnosticOnly) pool.diagnostic else outputTarget
        check(outTarget.texture != pool.scene.texture) { "FBO feedback in Bloom composite" }
        outTarget.bind()
        s.bloomComposite.use()
        bindTex(0, pool.scene.texture); GLES30.glUniform1i(s.bloomComposite.uniform("uSceneTex"), 0)
        bindTex(1, pool.bloomHalfA.texture); GLES30.glUniform1i(s.bloomComposite.uniform("uBloomHalfTex"), 1)
        bindTex(2, pool.bloomQuarterA.texture); GLES30.glUniform1i(s.bloomComposite.uniform("uBloomQuarterTex"), 2)
        GLES30.glUniform1f(s.bloomComposite.uniform("uBloomStrength"), opt.bloomStrength * snapshot.waterOptics.bloomResponseScale)
        GLES30.glUniform1f(s.bloomComposite.uniform("uMaxContribution"), opt.bloomMaxContribution)
        GLES30.glUniform1i(s.bloomComposite.uniform("uDiagnosticOnly"), if (diagnosticOnly) 1 else 0)
        drawFullscreenTriangle()
    }

    private fun blurPass(
        s: WaterWorldShaders,
        src: WaterWorldRenderTarget,
        dst: WaterWorldRenderTarget,
        horizontal: Boolean
    ) {
        check(src.texture != dst.texture) { "FBO feedback in Bloom blur" }
        dst.bind()
        s.bloomBlur.use()
        bindTex(0, src.texture)
        GLES30.glUniform1i(s.bloomBlur.uniform("uInputTex"), 0)
        if (horizontal) {
            GLES30.glUniform2f(s.bloomBlur.uniform("uTexelStep"), 1f / src.size.toFloat(), 0f)
        } else {
            GLES30.glUniform2f(s.bloomBlur.uniform("uTexelStep"), 0f, 1f / src.height.toFloat())
        }
        drawFullscreenTriangle()
    }

    private fun renderBokehLayer(
        s: WaterWorldShaders,
        opt: WaterWorldSceneBindings.OpticalConfig,
        snapshot: WaterWorldDynamicFrameSnapshot,
        layer: String,
        dst: WaterWorldRenderTarget
    ): Int {
        dst.bind()
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        s.bokehOrb.use()
        val wo = snapshot.waterOptics
        var count = 0
        for ((idx, orb) in opt.bokehOrbs.withIndex()) {
            if (orb.layer != layer) continue
            if (backdropMode == BackdropMode.TRANSPARENT_COMPOSITE && layer == "BG") {
                val dx = orb.x - (opt.sphereCenterPx[0] / dst.size.toFloat())
                val dy = orb.y - (opt.sphereCenterPx[1] / dst.height.toFloat())
                if (dx * dx + dy * dy > 0.36f * 0.36f) continue
            }
            val sign = if (idx % 2 == 0) 1f else -1f
            val cx = orb.x + wo.bokehDriftOffsetU * sign
            val cy = orb.y + wo.bokehDriftOffsetV * (if (idx % 3 == 0) -1f else 1f)
            val shimmer = if (snapshot.staticReferenceMode) 1f else (1f + 0.05f * sin(wo.bokehPhaseRad + idx * 1.1f))
            GLES30.glUniform2f(s.bokehOrb.uniform("uCenter"), cx, cy)
            GLES30.glUniform1f(s.bokehOrb.uniform("uRadius"), orb.radius)
            GLES30.glUniform3fv(s.bokehOrb.uniform("uColor"), 1, orb.color, 0)
            GLES30.glUniform1f(s.bokehOrb.uniform("uAlpha"), orb.alpha * shimmer)
            GLES30.glUniform1f(s.bokehOrb.uniform("uSoftness"), orb.softness)
            drawFullscreenTriangle()
            count++
        }
        return count
    }

    private fun bindTex(unit: Int, texId: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
    }

    private fun recordCoreUniformReadback(inspection: OrbFluidVolumeRenderer.CoreGpuInspection) {
        if (actualCoreUniformProgramId == inspection.programId &&
            actualCoreUniformSteps == coreRaymarchSteps &&
            actualCoreUniformBindingStatus == "VERIFIED_READBACK"
        ) return
        val value = IntArray(1)
        runCatching {
            GLES30.glGetUniformiv(inspection.programId, inspection.raymarchStepsUniformLocation, value, 0)
            val error = GLES30.glGetError()
            check(error == GLES30.GL_NO_ERROR) { "CORE_UNIFORM_READBACK_GL_ERROR_0x${error.toString(16)}" }
            actualCoreUniformProgramId = inspection.programId
            actualCoreUniformSteps = value[0]
            actualCoreUniformBindingStatus = if (value[0] == coreRaymarchSteps) "VERIFIED_READBACK" else "UNIFORM_READBACK_MISMATCH"
        }.onFailure { failure ->
            actualCoreUniformBindingStatus = "READBACK_FAILED:${failure.message ?: failure.javaClass.simpleName}"
        }
        WaterWorldR1_4Diagnostics.event(
            "CORE_RAYMARCH_UNIFORM_READBACK",
            details = JSONObject()
                .put("requestedSteps", coreRaymarchSteps)
                .put("actualSteps", actualCoreUniformSteps ?: JSONObject.NULL)
                .put("programId", inspection.programId)
                .put("uniformLocation", inspection.raymarchStepsUniformLocation)
                .put("status", actualCoreUniformBindingStatus),
        )
    }

    private fun residentGeometryMetrics(): JSONObject = cachedResidentGeometryMetrics ?: run {
        val objects = JSONArray()
        val groups = JSONArray()
        val residentItems = allDraws.filter { it.residentGroupKey != null }
        residentItems.sortedBy { it.binding.objectId }.forEach { item ->
            val liquid = item.residentLiquidMeshV2
            objects.put(JSONObject()
                .put("objectId", item.binding.objectId)
                .put("groupKey", item.residentGroupKey)
                .put("segmentId", item.residentSegmentMapping?.segmentId ?: "NOT_AVAILABLE")
                .put("passId", item.binding.passId.wireId)
                .put("sourceMeshPath", item.binding.meshPath)
                .put("sourceMeshSha256", item.sourceSha256)
                .put("legacyVertexCount", item.mesh.vertexCount)
                .put("legacyIndexCount", item.mesh.indexCount)
                .put("liquidSweepVertexCount", liquid?.vertexCount ?: JSONObject.NULL)
                .put("liquidSweepIndexCount", liquid?.indexCount ?: JSONObject.NULL)
                .put("liquidSweepFloatsPerVertex", liquid?.floatsPerVertex ?: JSONObject.NULL)
                .put("liquidSweepDerivedGeometrySha256", liquid?.derivedGeometrySha256 ?: "NOT_AVAILABLE")
                .put("activeGeometry", if (residentGeometryV2Enabled) "LIQUID_SWEEP_V2" else "LEGACY_RIBBON_V1"))
        }
        RESIDENT_GROUP_KEYS.forEach { group ->
            val items = residentItems.filter { it.residentGroupKey == group }
            val segments = items.mapNotNull { it.residentSegmentMapping?.segmentId }.distinct().sorted()
            val expectedSegments = WaterWorldResidentContractV1.CANONICAL_SEGMENT_MAPPINGS
                .count { it.parentResidentGroup == group }
            groups.put(JSONObject()
                .put("groupKey", group)
                .put("objectCount", items.size)
                .put("segmentCount", segments.size)
                .put("expectedSegmentCount", expectedSegments)
                .put("segmentIds", JSONArray(segments))
                .put("geometryV2Enabled", residentGeometryV2Enabled)
                .put("geometryV2MeshCount", items.count { it.residentLiquidMeshV2 != null })
                .put("sourceMeshSha256", JSONArray(items.map { it.sourceSha256 }.distinct().sorted()))
                .put("derivedGeometrySha256", JSONArray(items.mapNotNull { it.residentLiquidMeshV2?.derivedGeometrySha256 }.sorted())))
        }
        JSONObject()
            .put("status", if (residentItems.isNotEmpty() && residentItems.all { it.residentLiquidMeshV2 != null }) "AVAILABLE" else "INCOMPLETE")
            .put("residentCount", RESIDENT_GROUP_KEYS.size)
            .put("expectedResidentCount", WaterWorldResidentContractV1.TOTAL_RESIDENTS)
            .put("totalSegmentCount", WaterWorldResidentContractV1.TOTAL_SEGMENTS)
            .put("backSegmentCount", WaterWorldResidentContractV1.BACK_SEGMENTS)
            .put("frontSegmentCount", WaterWorldResidentContractV1.FRONT_SEGMENTS)
            .put("activeGeometry", if (residentGeometryV2Enabled) "LIQUID_SWEEP_V2" else "LEGACY_RIBBON_V1")
            .put("groups", groups)
            .put("objects", objects)
            .also { cachedResidentGeometryMetrics = it }
    }

    private fun fishGeometryMetrics(): JSONObject = cachedFishGeometryMetrics ?: run {
        val fishItems = allDraws.filter { it.binding.materialName == "fish" }.sortedBy { it.binding.objectId }
        val rows = JSONArray()
        fishItems.forEach { item ->
            rows.put(JSONObject()
                .put("fishId", item.binding.objectId)
                .put("meshPath", item.binding.meshPath)
                .put("sourceMeshSha256", item.sourceSha256)
                .put("vertexCount", item.mesh.vertexCount)
                .put("indexCount", item.mesh.indexCount)
                .put("floatsPerVertex", item.mesh.floatsPerVertex)
                .put("geometrySha256", item.mesh.derivedGeometrySha256)
                .put("identity", "FULL_AUTHORED_MESH"))
        }
        JSONObject()
            .put("status", if (fishItems.size == 4 && fishItems.all { it.mesh.vertexCount == 119 && it.mesh.indexCount == 576 }) "AVAILABLE" else "INCOMPLETE")
            .put("fishCount", fishItems.size)
            .put("expectedFishCount", 4)
            .put("rig", WaterWorldFishMotionRigV2.toJson())
            .put("bodyWavePrimaryRatio", WaterWorldFishMotionRigV2.BODY_PRIMARY_AMPLITUDE_RATIO)
            .put("bodyWaveSecondaryRatio", WaterWorldFishMotionRigV2.BODY_SECONDARY_AMPLITUDE_RATIO)
            .put("bodyWaveAmplitudeRatio", WaterWorldFishMotionRigV2.BODY_PRIMARY_AMPLITUDE_RATIO + WaterWorldFishMotionRigV2.BODY_SECONDARY_AMPLITUDE_RATIO)
            .put("finMotion", "AUTHORED_UV_WEIGHTED_TAIL_PECTORAL_DORSAL_PELVIC_GPU_DEFORMATION")
            .put("expectedVertexCount", 119)
            .put("expectedIndexCount", 576)
            .put("fullMeshPreserved", fishItems.size == 4 && fishItems.all { it.mesh.vertexCount == 119 && it.mesh.indexCount == 576 })
            .put("fish", rows)
            .also { cachedFishGeometryMetrics = it }
    }

    private fun derivedAssetManifest(): JSONObject = cachedDerivedAssetManifest ?: run {
        val residentDerived = JSONArray()
        allDraws.filter { it.residentGroupKey != null }.sortedBy { it.binding.objectId }.forEach { item ->
            val mesh = item.residentLiquidMeshV2 ?: return@forEach
            residentDerived.put(JSONObject()
                .put("assetId", item.binding.objectId)
                .put("generator", "WaterWorldMesh.buildResidentLiquidSweep")
                .put("sourcePath", item.binding.meshPath)
                .put("sourceSha256", item.sourceSha256)
                .put("outputGeometrySha256", mesh.derivedGeometrySha256)
                .put("vertexCount", mesh.vertexCount)
                .put("indexCount", mesh.indexCount)
                .put("floatsPerVertex", mesh.floatsPerVertex)
                .put("builtOnceAtSceneInitialization", true))
        }
        val coreShaderSha = sha256Text(listOf(
            CoreFluidShaders.INNER_FLUID_VERT,
            CoreFluidShaders.INNER_FLUID_FRAG,
            CoreFluidShaders.CORE_GLASS_VERT,
            CoreFluidShaders.CORE_GLASS_FRAG,
        ).joinToString("\u0000"))
        val fishShaderSha = sha256Text(WaterWorldShaders.MESH_VERTEX + "\u0000" + WaterWorldShaders.TRANSPARENT_FRAGMENT)
        JSONObject()
            .put("status", "AVAILABLE")
            .put("residentLiquidGeometryV2", residentDerived)
            .put("coreOpticalShader", JSONObject()
                .put("generation", "CORE_VOLUME_AND_CRYSTAL_GLASS_GLSL")
                .put("sourceSha256", coreShaderSha)
                .put("includes", JSONArray(listOf("INNER_FLUID_VERT", "INNER_FLUID_FRAG", "CORE_GLASS_VERT", "CORE_GLASS_FRAG")))
                .put("filament", "PROCEDURAL_SHADER_FIELD"))
            .put("fishGeometry", JSONObject()
                .put("status", "ORIGINAL_FULL_MESH_RETAINED")
                .put("shaderSourceSha256", fishShaderSha)
                .put("meshCount", allDraws.count { it.binding.materialName == "fish" }))
            .also { cachedDerivedAssetManifest = it }
    }

    private fun sourceFingerprints(): JSONObject = cachedSourceFingerprints ?: run {
        val meshes = JSONArray()
        allDraws.map { it.binding.meshPath to it.sourceSha256 }.distinct().sortedBy { it.first }.forEach { (path, sha) ->
            meshes.put(JSONObject().put("path", path).put("sha256", sha))
        }
        val textures = JSONArray()
        allDraws.mapNotNull { item -> item.binding.texturePath?.let { it to item.binding.textureSha256 } }
            .distinct().sortedBy { it.first }.forEach { (path, sha) ->
                textures.put(JSONObject().put("path", path).put("sha256", sha ?: "NOT_AVAILABLE"))
            }
        val registry = transitionAssetFingerprintRegistry
        val coreSlices = JSONArray().apply { registry?.coreVolumeSliceSha256?.forEachIndexed { index, sha ->
            put(JSONObject().put("sliceIndex", index).put("sha256", sha))
        } }
        JSONObject()
            .put("status", if (registry != null && meshes.length() > 0) "AVAILABLE" else "PARTIAL")
            .put("resourceVersion", registry?.resourceVersion ?: "NOT_AVAILABLE")
            .put("fingerprintRegistrySha256", registry?.registrySha256 ?: "NOT_AVAILABLE")
            .put("coreVolumeAggregateSha256", registry?.coreVolumeSourceSha256 ?: "NOT_AVAILABLE")
            .put("coreVolumeSlices", coreSlices)
            .put("meshes", meshes)
            .put("textures", textures)
            .put("coreOpticalShaderBundleSha256", derivedAssetManifest().optJSONObject("coreOpticalShader")?.optString("sourceSha256") ?: "NOT_AVAILABLE")
            .also { cachedSourceFingerprints = it }
    }

    private inline fun <T> withGpuTiming(passId: String, block: () -> T): T {
        gpuTimerQueryRing?.begin(passId)
        return try {
            block()
        } finally {
            gpuTimerQueryRing?.end()
        }
    }

    private fun gpuTimerPassName(passId: WaterWorldRenderGraph.PassId): String? = when (passId) {
        WaterWorldRenderGraph.PassId.RESIDENT_BACK -> "RESIDENT_BACK"
        WaterWorldRenderGraph.PassId.RESIDENT_FRONT -> "RESIDENT_FRONT"
        WaterWorldRenderGraph.PassId.FISH -> "FISH"
        WaterWorldRenderGraph.PassId.FAR_ECOLOGY -> "ECOLOGY_FAR"
        WaterWorldRenderGraph.PassId.NEAR_ECOLOGY -> "ECOLOGY_NEAR"
        WaterWorldRenderGraph.PassId.SPHERE_BACK,
        WaterWorldRenderGraph.PassId.SPHERE_FRONT -> "GLASS"
        WaterWorldRenderGraph.PassId.LIGHTING -> "CAUSTICS"
        WaterWorldRenderGraph.PassId.FINAL_COMPOSITE -> "BLOOM"
        WaterWorldRenderGraph.PassId.WATER_INTERIOR -> null
        WaterWorldRenderGraph.PassId.BACKGROUND -> "BACKGROUND"
    }

    private fun drawFullscreenTriangle() {
        GLES30.glBindVertexArray(fullscreenVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindVertexArray(0)
    }

    /** Present the exact offscreen 1254x1254 scene centered into the Android surface without cropping. */
    fun present(width: Int, height: Int): PresentViewport {
        require(width > 0 && height > 0)
        val fbo = checkNotNull(targetPool).finalTarget
        val side = minOf(width, height)
        val left = (width - side) / 2
        val bottom = (height - side) / 2
        val viewport = PresentViewport(left, bottom, side, width, height)
        lastPresentViewport = viewport
        orbGlyphTransitionRenderer.onFrameSubmittedToSurface(presentedFrameId + 1L)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fbo.framebuffer)
        GLES30.glBlitFramebuffer(
            0, 0, fbo.size, fbo.height,
            left, bottom, left + side, bottom + side,
            GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR
        )
        checkError("present")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        presentedFrameId += 1L
        orbGlyphTransitionRenderer.onFramePresented(presentedFrameId)
        return viewport
    }

    /**
     * Inserts an OpenGL ES 3.0 GPU command fence and waits for completion. Returns `true` only when
     * the GL driver actually signaled the fence without timeout or error.
     */
    fun waitForGpuFenceSync(timeoutNs: Long = 100_000_000L): Boolean {
        val sync = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        if (sync == 0L) return false
        return try {
            val status = GLES30.glClientWaitSync(sync, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs)
            status == GLES30.GL_ALREADY_SIGNALED || status == GLES30.GL_CONDITION_SATISFIED
        } finally {
            GLES30.glDeleteSync(sync)
        }
    }

    fun capture(file: File): String = captureTarget(checkNotNull(targetPool).finalTarget, file)

    internal fun captureStaticParityFrame(directory: File): JSONObject {
        require(!directory.exists()) { "Parity evidence directory must be new" }
        check(directory.mkdirs())
        val snapshot = transitionMaskSnapshot()
        val telemetry = renderDynamic(
            snapshot = snapshot,
            mode = WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE,
        )
        val output = File(directory, "final_scene.png")
        val renderSha = captureTarget(checkNotNull(targetPool).finalTarget, output)
        val display = EGL14.eglGetCurrentDisplay()
        val gpuStatus = WaterWorldGpuRendererClassifier.classify(
            telemetry.optString("glVendor"),
            telemetry.optString("glRenderer"),
            telemetry.optString("glVersion"),
        )
        telemetry.put("finalScenePngSha256", renderSha)
        telemetry.put("eglVendor", EGL14.eglQueryString(display, EGL14.EGL_VENDOR).orEmpty())
        telemetry.put("eglVersion", EGL14.eglQueryString(display, EGL14.EGL_VERSION).orEmpty())
        telemetry.put("eglExtensions", EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty())
        telemetry.put("hardwareGpuVerified", false)
        telemetry.put("gpuBackendClassification", gpuStatus)
        telemetry.put("hardwareGpuVerificationStatus", "NOT_VERIFIED_BY_RENDERER")
        telemetry.put("devicePerformanceVerificationStatus", "USER_DEVICE_QA_PENDING")
        telemetry.put("deviceVisualVerificationStatus", "USER_DEVICE_QA_PENDING")
        telemetry.put("rendererClass", when (gpuStatus) {
            "SOFTWARE_GLES_DETECTED" -> "ANDROID_SOFTWARE_GLES_DETECTED"
            "HARDWARE_GLES_DETECTED" -> "ANDROID_HARDWARE_GLES_DETECTED"
            else -> "BACKEND_UNKNOWN"
        })
        telemetry.put("maskCaptureCanvas", JSONArray(listOf(1254, 1254)))
        telemetry.put("maskCaptureFboFormat", checkNotNull(targetPool).maskCapture.colorFormat.name)
        File(directory, "gpu_telemetry.json").writeText(telemetry.toString(2))
        return telemetry
    }

    fun capturePasses(
        directory: File,
        snapshot: WaterWorldDynamicFrameSnapshot? = null,
    ): JSONObject {
        require(!directory.exists()) { "Capture evidence directory must be new" }
        check(directory.mkdirs())
        val effectiveSnapshot = snapshot ?: WaterWorldDynamicFrameSnapshot.staticZero(motionProfile)
        val telemetry = renderDynamic(
            snapshot = effectiveSnapshot,
            mode = WaterWorldRenderGraph.DiagnosticMode.FINAL_SCENE,
            capturePassDir = directory
        )
        val finalSha = captureTarget(checkNotNull(targetPool).finalTarget, File(directory, "final_fbo.png"))
        telemetry.put("finalFboPngSha256", finalSha)
        val gpuStatus = WaterWorldGpuRendererClassifier.classify(
            telemetry.optString("glVendor"),
            telemetry.optString("glRenderer"),
            telemetry.optString("glVersion"),
        )
        telemetry.put("gpuRendererClass", gpuStatus)
        telemetry.put("rendererClass", when (gpuStatus) {
            "SOFTWARE_GLES_DETECTED" -> "ANDROID_SOFTWARE_GLES_DETECTED"
            "HARDWARE_GLES_DETECTED" -> "ANDROID_HARDWARE_GLES_DETECTED"
            else -> "BACKEND_UNKNOWN"
        })
        telemetry.put("gpuBackendClassification", gpuStatus)
        telemetry.put("hardwareGpuVerificationStatus", "NOT_VERIFIED_BY_RENDERER")
        telemetry.put("hardwareGpuVerified", false)
        telemetry.put("devicePerformanceVerificationStatus", "USER_DEVICE_QA_PENDING")
        telemetry.put("deviceVisualVerificationStatus", "USER_DEVICE_QA_PENDING")
        File(directory, "ANDROID_GPU_TELEMETRY.json").writeText(telemetry.toString(2))
        return telemetry
    }

    private fun captureTarget(fbo: WaterWorldRenderTarget, file: File): String {
        fbo.bind()
        val bytes = ByteBuffer.allocateDirect(fbo.size * fbo.height * 4)
        GLES30.glReadPixels(0, 0, fbo.size, fbo.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bytes)
        checkError("capture")
        val pixels = IntArray(fbo.size * fbo.height)
        for (y in 0 until fbo.height) {
            for (x in 0 until fbo.size) {
                val i = (y * fbo.size + x) * 4
                val r = bytes.get(i).toInt() and 255
                val g = bytes.get(i + 1).toInt() and 255
                val b = bytes.get(i + 2).toInt() and 255
                val a = bytes.get(i + 3).toInt() and 255
                pixels[(fbo.height - 1 - y) * fbo.size + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bitmap = Bitmap.createBitmap(pixels, fbo.size, fbo.height, Bitmap.Config.ARGB_8888)
        try {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        val decoded = requireNotNull(BitmapFactory.decodeFile(file.path))
        try {
            check(decoded.width == fbo.size && decoded.height == fbo.height)
        } finally {
            decoded.recycle()
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun release() {
        transitionPrewarmStartup = null
        transitionPboReadbackQueue.release()
        gpuTimerQueryRing?.release()
        gpuTimerQueryRing = null
        transitionArtifactCopyExecutor.shutdown()
        evidenceInputStager.shutdown()
        orbGlyphTransitionRenderer.release()
        transitionMaskCapture.release()
        for (draw in allDraws) {
            draw.mesh.release()
            draw.residentLiquidMeshV2?.release()
        }
        allDraws.clear()
        drawsByPass.clear()
        coreVolumeRenderer?.release()
        coreVolumeRenderer = null
        coreVolumeCamera = null
        lastCoreInspection = null
        actualCoreUniformSteps = null
        actualCoreUniformProgramId = 0
        actualCoreUniformBindingStatus = "NOT_SAMPLED"
        textureCache?.releaseAll()
        textureCache = null
        targetPool?.releaseAll()
        targetPool = null
        shaders?.release()
        shaders = null
        opticalConfig = null
        sourceRegistryCache = null
        sourceRegistryCacheKey = null
        sourceRegistryCacheDirectory = null
        environmentOnlyCapture = false
        if (whiteTexture != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(whiteTexture), 0)
            whiteTexture = 0
        }
        if (fullscreenVao != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(fullscreenVao), 0)
            fullscreenVao = 0
        }
        waterNormalTex = 0
        waterDepthTex = 0
        causticsHeightTex = 0
        glassShellMaskTex = 0
    }

    private fun checkError(pass: String) {
        val error = GLES30.glGetError()
        if (error != GLES30.GL_NO_ERROR) {
            glErrorCount += 1
            throw IllegalStateException("WaterWorld $pass GL error 0x${error.toString(16)}")
        }
    }

    internal companion object {
        /** Authoritative 22-program list shared with admission, G21, ReadyBundle and evidence. */
        private val REQUIRED_TRANSITION_SHADER_PROGRAM_COUNT: Int get() = OrbGlyphShaderIdentity.COUNT
        private const val MAX_SHADER_ADMISSION_OPERATIONS_PER_SERVICE = 64
        private val NEXT_GL_CONTEXT_GENERATION = AtomicLong(0L)
        internal val RESIDENT_GROUP_KEYS = listOf("G01", "G02", "A01", "A02", "C01")
        private val ENVIRONMENT_KEEP_DRAW_IDS = buildSet {
            add("background")
            (1..9).forEach { add("B%02d".format(it)) }
        }
        private val SCREEN_SPACE_DRAW_IDS = setOf(
            "sphere_back",
            "water",
            "underwater_caustics_lighting",
            "sphere_front",
        )

        internal fun coreDiagModeFor(mode: WaterWorldRenderGraph.DiagnosticMode): OrbFluidVolumeRenderer.CoreDiagMode? = when (mode) {
            WaterWorldRenderGraph.DiagnosticMode.CORE_VOLUME_ONLY -> OrbFluidVolumeRenderer.CoreDiagMode.CORE_VOLUME_ONLY_ISOLATED
            WaterWorldRenderGraph.DiagnosticMode.CORE_DENSITY -> OrbFluidVolumeRenderer.CoreDiagMode.CORE_DENSITY
            WaterWorldRenderGraph.DiagnosticMode.CORE_FLOW -> OrbFluidVolumeRenderer.CoreDiagMode.CORE_FLOW
            WaterWorldRenderGraph.DiagnosticMode.CORE_CAUSTICS -> OrbFluidVolumeRenderer.CoreDiagMode.CORE_CAUSTICS
            WaterWorldRenderGraph.DiagnosticMode.CORE_OPTICAL_DEPTH -> OrbFluidVolumeRenderer.CoreDiagMode.CORE_OPTICAL_DEPTH
            WaterWorldRenderGraph.DiagnosticMode.CORE_ROTATION -> OrbFluidVolumeRenderer.CoreDiagMode.CORE_ROTATION
            else -> null
        }

        internal fun resolveResidentGroupKey(objectId: String): String? = when {
            objectId.startsWith("G01") -> "G01"
            objectId.startsWith("G02") -> "G02"
            objectId.startsWith("A01") -> "A01"
            objectId.startsWith("A02") -> "A02"
            objectId.startsWith("C01") -> "C01"
            else -> null
        }

        internal fun resolvePlantElementId(objectId: String, isPlant: Boolean): String? {
            if (!isPlant) return null
            return if (objectId.contains("left")) "WW_PLANT_LEFT" else "WW_PLANT_RIGHT"
        }

        internal fun resolveRockElementId(objectId: String, isRock: Boolean): String? {
            if (!isRock) return null
            return when {
                objectId.contains("03") -> "WW_ROCK_03"
                objectId.contains("02") || objectId.contains("right") -> "WW_ROCK_02"
                else -> "WW_ROCK_01"
            }
        }

        /**
         * Builds column-major 4x4 transform: `T(pivot + offset) * Rz(pitch) * S(facingScaleX * depthScale, depthScale, 1) * T(-pivot)`
         * keeping `baseModel` Z translation intact (`baseModel[14]`).
         */
        internal fun writeFishModelMatrix(
            baseModel: FloatArray,
            fish: WaterWorldDynamicFrameSnapshot.FishMotionState,
            out: FloatArray,
        ) {
            val sx = fish.facingScaleX * fish.depthScale
            val sy = fish.depthScale
            val c = cos(fish.pitchRad)
            val s = sin(fish.pitchRad)
            val a = c * sx
            val b = -s * sy
            val d = s * sx
            val e = c * sy
            val tx = fish.pivotX + fish.offsetX - (a * fish.pivotX + b * fish.pivotY)
            val ty = fish.pivotY + fish.offsetY - (d * fish.pivotX + e * fish.pivotY)
            out[0] = a; out[1] = d; out[2] = 0f; out[3] = 0f
            out[4] = b; out[5] = e; out[6] = 0f; out[7] = 0f
            out[8] = 0f; out[9] = 0f; out[10] = 1f; out[11] = 0f
            out[12] = tx; out[13] = ty; out[14] = baseModel[14] + fish.offsetZ * 6f; out[15] = 1f
        }

        /**
         * Builds column-major 4x4 bubble transform around mesh center:
         * `T(center + offset) * S(scaleMul, scaleMul, 1) * T(-center)` preserving `baseModel[14]`.
         */
        internal fun writeBubbleModelMatrix(
            baseModel: FloatArray,
            centerX: Float,
            centerY: Float,
            bubble: WaterWorldDynamicFrameSnapshot.BubbleMotionState,
            out: FloatArray,
        ) {
            val sc = bubble.scaleMul
            val tx = centerX + bubble.offsetX - sc * centerX
            val ty = centerY + bubble.offsetY - sc * centerY
            out[0] = sc; out[1] = 0f; out[2] = 0f; out[3] = 0f
            out[4] = 0f; out[5] = sc; out[6] = 0f; out[7] = 0f
            out[8] = 0f; out[9] = 0f; out[10] = 1f; out[11] = 0f
            out[12] = tx; out[13] = ty; out[14] = baseModel[14]; out[15] = 1f
        }
    }
}
