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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Post-final transition orchestration for Tab 3. All capture and upload work runs on the GL thread. */
internal class OrbGlyphTransitionRenderer {

    data class TransitionRequest(
        val species: DemoSpeciesCatalog.DemoSpecies,
        val glyphMask: OrbGlyphTextMaskFactory.GlyphMask,
        val seed: Long,
        val evidenceDirectory: File,
        val transitionId: String,
    )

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
            .put("evidenceDirectory", evidenceDirectory ?: JSONObject.NULL)
    }

    val controller = OrbGlyphTransitionController()

    private val backgroundRenderer = OrbGlyphBackgroundRestoreRenderer()
    private val particleRenderer = OrbGlyphParticleRenderer()
    private val energyStreamRenderer = OrbGlyphEnergyStreamRenderer()
    private val finalGlyphRenderer = OrbGlyphFinalRenderer()

    @Volatile private var pendingRequest: TransitionRequest? = null
    private var activeRequest: TransitionRequest? = null
    private var activeSourceBundle: TransitionSourceCaptureBundle? = null
    private var activeParticleData: TransitionParticleBufferData? = null
    private var activeTargetRect: OrbGlyphParticleData.TargetRect? = null
    private var sourceCaptureCount = 0
    private var lastRecordedElapsedMs = -100f
    private var lastRecordedKeyframe: OrbGlyphTransitionController.KeyframeId? = null
    private var frameRecords = JSONArray()
    private var lastNotifiedTerminalState: OrbGlyphTransitionController.TransitionState? = null
    private var onStateChanged: ((TransitionStatusSnapshot) -> Unit)? = null

    fun setOnStateChangedListener(listener: ((TransitionStatusSnapshot) -> Unit)?) {
        onStateChanged = listener
    }

    fun submitRequest(request: TransitionRequest) {
        val previous = activeRequest
        if (previous != null && previous.transitionId != request.transitionId) {
            if (controller.isAnimating) {
                controller.cancel("CANCELLED_BY_RETRIGGER:${request.transitionId}")
                val cancelledFrame = controller.update()
                writeEvidenceIfPossible(cancelledFrame, activeSourceBundle, controller.lastErrorMessage)
                notifyListener(cancelledFrame)
            }
            pendingRequest?.glyphMask?.takeIf { it !== previous.glyphMask }?.recycle()
            previous.glyphMask.recycle()
        }
        pendingRequest = request
        activeRequest = request
        activeSourceBundle = null
        activeParticleData = null
        activeTargetRect = null
        frameRecords = JSONArray()
        lastRecordedElapsedMs = -100f
        lastRecordedKeyframe = null
        lastNotifiedTerminalState = null
        controller.beginPreparing(request.species)
        notifyListener(controller.update())
    }

    fun reportPreGlFailure(
        code: OrbGlyphTransitionController.TransitionErrorCode,
        detail: String,
    ) {
        controller.fail(code, detail)
        controller.finishRecovery()
        writeEvidenceIfPossible(controller.update(), null, detail)
        onStateChanged?.invoke(statusSnapshot(controller.update()))
    }

    fun renderPostFinalIfActive(
        pool: WaterWorldRenderTargetPool,
        opt: WaterWorldSceneBindings.OpticalConfig,
        fullscreenVao: Int,
        frameSnapshot: WaterWorldDynamicFrameSnapshot,
        sourceRegistryProvider: (File) -> TransitionSourceCaptureBundle,
        environmentCapture: (WaterWorldDynamicFrameSnapshot) -> Unit,
        nowNs: Long = System.nanoTime(),
    ): TransitionStatusSnapshot {
        val pending = pendingRequest
        if (pending != null) {
            pendingRequest = null
            prepareTransitionResourcesOnGlThread(
                request = pending,
                pool = pool,
                opt = opt,
                fullscreenVao = fullscreenVao,
                frameSnapshot = frameSnapshot,
                sourceRegistryProvider = sourceRegistryProvider,
                environmentCapture = environmentCapture,
                nowNs = nowNs,
            )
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
                terminalState == OrbGlyphTransitionController.TransitionState.CANCELLED) &&
            lastNotifiedTerminalState != terminalState
        ) {
            lastNotifiedTerminalState = terminalState
            notifyListener(frame)
        }
        return statusSnapshot(frame)
    }

    private fun prepareTransitionResourcesOnGlThread(
        request: TransitionRequest,
        pool: WaterWorldRenderTargetPool,
        opt: WaterWorldSceneBindings.OpticalConfig,
        fullscreenVao: Int,
        frameSnapshot: WaterWorldDynamicFrameSnapshot,
        sourceRegistryProvider: (File) -> TransitionSourceCaptureBundle,
        environmentCapture: (WaterWorldDynamicFrameSnapshot) -> Unit,
        nowNs: Long,
    ) {
        try {
            require(request.evidenceDirectory.mkdirs() || request.evidenceDirectory.isDirectory)
            writePreparingEvidence(request)
            controller.beginCapturingSources(nowNs)
            val sources = sourceRegistryProvider(request.evidenceDirectory)
            check(sources.groups.size == TransitionSourceRegistry.PARTICLE_GROUP_COUNT)
            check(sources.drawBindingCount == 56 && sources.sourceMaskCount == 82)
            check(sources.residentUnions.size == 5 && sources.residentUnions.sumOf { it.segmentIds.size } == 13)
            check(sources.coreVolumeSliceCount == 32)
            activeSourceBundle = sources
            sourceCaptureCount++

            pool.transitionEnvironment
            environmentCapture(frameSnapshot)
            val previousDrawFramebuffer = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_DRAW_FRAMEBUFFER_BINDING, previousDrawFramebuffer, 0)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, pool.transitionEnvironment.framebuffer)
            val envStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_DRAW_FRAMEBUFFER)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, previousDrawFramebuffer[0])
            check(envStatus == GLES30.GL_FRAMEBUFFER_COMPLETE) {
                "ENVIRONMENT_FBO_INCOMPLETE:0x${envStatus.toString(16)}"
            }

            backgroundRenderer.uploadMask(sources.orbDissolveMask, TransitionSourceRegistry.CANVAS_SIZE, TransitionSourceRegistry.CANVAS_SIZE)
            val particleData = OrbGlyphParticleData.build(
                sourceGroups = sources.groups,
                glyphMask = request.glyphMask,
                sphereCenterX = opt.sphereCenterPx[0],
                sphereCenterY = opt.sphereCenterPx[1],
                sphereRadiusPx = opt.sphereOuterRadiusPx,
                canvasSize = pool.fullSize.toFloat(),
                seed = request.seed,
            )
            particleRenderer.uploadParticles(particleData)
            energyStreamRenderer.upload(particleData.streams)
            finalGlyphRenderer.uploadGlyphMask(request.glyphMask)
            activeParticleData = particleData
            activeTargetRect = particleData.targetRect
            writePreparedEvidence(request, sources, particleData)
            OrbGlyphShaders.checkGlErrorOrThrow("OrbGlyphTransitionRenderer.prepare")
            controller.startRunning(System.nanoTime())
        } catch (err: OrbGlyphTransitionException) {
            request.glyphMask.recycle()
            controller.fail(err.errorCode, err.message ?: err.errorCode.name)
            finishFailure(controller.update(), err.message ?: err.errorCode.name)
        } catch (err: Throwable) {
            request.glyphMask.recycle()
            val code = if (err.message.orEmpty().contains("SOURCE_REGISTRY", true) ||
                err.message.orEmpty().contains("DrawBinding", true) ||
                err.message.orEmpty().contains("particle group", true)
            ) OrbGlyphTransitionController.TransitionErrorCode.SOURCE_REGISTRY_INVALID
            else OrbGlyphTransitionController.TransitionErrorCode.SOURCE_CAPTURE_FAILED
            controller.fail(code, err.message ?: err.javaClass.simpleName)
            finishFailure(controller.update(), err.message ?: err.javaClass.simpleName)
        }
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

            if (frame.orbErase > 0.001f) {
                backgroundRenderer.draw(environment, fullscreenVao, frame.orbErase)
            }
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
        if (!keyframeChanged && frame.elapsedMs - lastRecordedElapsedMs < 100f) return
        val glError = GLES30.glGetError()
        frameRecords.put(JSONObject()
            .put("elapsedMs", frame.elapsedMs.toDouble())
            .put("progress", frame.progress.toDouble())
            .put("state", controller.state.name)
            .put("keyframe", frame.nearestKeyframe.name)
            .put("orbDissolve", frame.orbErase.toDouble())
            .put("energyAlpha", frame.particleAlpha.toDouble())
            .put("glyphSkeletonProgress", frame.glyphSkeletonProgress.toDouble())
            .put("glyphFillProgress", frame.glyphFillProgress.toDouble())
            .put("glyphOpacity", frame.glyphOpacity.toDouble())
            .put("finalFboStatus", framebufferStatus(pool.finalTarget.framebuffer))
            .put("environmentFboStatus", framebufferStatus(pool.transitionEnvironment.framebuffer))
            .put("glError", if (glError == GLES30.GL_NO_ERROR) "GL_NO_ERROR" else "0x${glError.toString(16)}")
            .put("nativeHeapBytes", Debug.getNativeHeapAllocatedSize())
            .put("usedHeapBytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()))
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
        writeJson(request.evidenceDirectory, "transition_timeline_v2.json", timeline)
        File(request.evidenceDirectory, "DEVICE_VISUAL_EVIDENCE_PENDING.md")
            .writeText("Physical-device visual evidence is pending user review. This package contains runtime and build evidence only.\n")
    }

    private fun writePreparedEvidence(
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

    private fun finishFailure(
        frame: OrbGlyphTransitionController.FrameParams,
        detail: String?,
        glContextValid: Boolean = true,
    ) {
        val error = detail ?: controller.lastErrorMessage ?: "TRANSITION_FAILED"
        controller.finishRecovery()
        activeRequest?.let { writeEvidenceIfPossible(controller.update(), activeSourceBundle, error, glContextValid) }
    }

    private fun writeEvidenceIfPossible(
        frame: OrbGlyphTransitionController.FrameParams,
        sources: TransitionSourceCaptureBundle?,
        error: String?,
        glContextValid: Boolean = true,
    ) {
        val request = activeRequest ?: return
        runCatching {
            val terminal = controller.state.name
            val vendor = if (glContextValid) GLES30.glGetString(GLES30.GL_VENDOR).orEmpty() else ""
            val renderer = if (glContextValid) GLES30.glGetString(GLES30.GL_RENDERER).orEmpty() else ""
            val version = if (glContextValid) GLES30.glGetString(GLES30.GL_VERSION).orEmpty() else ""
            val groups = sources?.groups ?: emptyList()
            val runtimeLog = JSONObject()
                .put("schemaVersion", 2)
                .put("taskId", "AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2")
                .put("transitionId", request.transitionId)
                .put("terminalState", terminal)
                .put("speciesKey", request.species.speciesKey)
                .put("displayNameZh", request.species.displayNameZh)
                .put("classIndex", request.species.classIndex)
                .put("seed", request.seed)
                .put("transitionDurationMs", OrbGlyphTransitionController.DEFAULT_DURATION_MS)
                .put("lastFrameElapsedMs", frame.elapsedMs.toDouble())
                .put("lastKeyframe", frame.nearestKeyframe.name)
                .put("errorCode", controller.lastErrorCode?.name ?: JSONObject.NULL)
                .put("errorMessage", error ?: controller.lastErrorMessage ?: JSONObject.NULL)
                .put("gpu", JSONObject()
                    .put("vendor", vendor)
                    .put("renderer", renderer)
                    .put("version", version)
                    .put("classification", WaterWorldGpuRendererClassifier.classify(vendor, renderer, version)))
                .put("gles", JSONObject()
                    .put("eglDisplay", if (glContextValid) EGL14.eglGetCurrentDisplay().toString() else "CONTEXT_LOST")
                    .put("context", if (glContextValid) EGL14.eglGetCurrentContext().toString() else "CONTEXT_LOST")
                    .put("finalFramebufferStatus", if (glContextValid) activeTargetStatus("finalTarget") else "CONTEXT_LOST")
                    .put("environmentFramebufferStatus", if (glContextValid) activeTargetStatus("transitionEnvironment") else "CONTEXT_LOST")
                    .put("lastGlError", if (glContextValid) "${GLES30.glGetError().toString(16)}" else "GL_CONTEXT_LOST"))
                .put("counts", JSONObject()
                    .put("drawBindings", sources?.drawBindingCount ?: 0)
                    .put("capturedSourceMasks", sources?.sourceMaskCount ?: 0)
                    .put("validSourceGroups", sources?.validSourceCount ?: groups.size)
                    .put("particleGroups", activeParticleData?.particleCountByGroup?.size ?: groups.size)
                    .put("particles", activeParticleData?.particleCount ?: 0)
                    .put("energyStreams", activeParticleData?.streams?.size ?: 0)
                    .put("residentUnionCount", sources?.residentUnions?.size ?: 0)
                    .put("residentSegmentCount", sources?.residentUnions?.sumOf { it.segmentIds.size } ?: 0)
                    .put("coreVolumeSpatialSlices", sources?.coreVolumeSliceCount ?: 0)
                    .put("environmentKeepCount", sources?.environmentKeepIds?.size ?: 0))
                .put("memory", JSONObject()
                    .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
                    .put("nativeHeapSizeBytes", Debug.getNativeHeapSize())
                    .put("nativeHeapFreeBytes", Debug.getNativeHeapFreeSize())
                    .put("javaHeapUsedBytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory())
                    .put("javaHeapMaxBytes", Runtime.getRuntime().maxMemory()))
                .put("frames", frameRecords)
            writeJson(request.evidenceDirectory, "transition_runtime_log_${request.transitionId}.json", runtimeLog)
            writeJson(request.evidenceDirectory, "orb_glyph_implementation_report.json", JSONObject()
                .put("taskId", "AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2")
                .put("terminalState", terminal)
                .put("runtimeSourceRegistry", "LIVE_DRAW_BINDINGS")
                .put("sceneVisibleStatus", "UNKNOWN")
                .put("deviceVisualEvidence", "PENDING_USER_DEVICE_QA")
                .put("transitionStatus", "${controller.lastErrorCode?.name ?: "NO_RUNTIME_ERROR"}"))
            if (!File(request.evidenceDirectory, "DEVICE_VISUAL_EVIDENCE_PENDING.md").exists()) {
                File(request.evidenceDirectory, "DEVICE_VISUAL_EVIDENCE_PENDING.md")
                    .writeText("Physical-device visual evidence is pending user review.\n")
            }
            writeShaManifest(request.evidenceDirectory)
        }
    }

    private fun activeTargetStatus(targetName: String): String = try {
        val last = frameRecords.optJSONObject(frameRecords.length() - 1)
        last?.optString(if (targetName == "finalTarget") "finalFboStatus" else "environmentFboStatus")
            ?.takeIf { it.isNotBlank() } ?: "NOT_CAPTURED"
    } catch (_: Throwable) {
        "NOT_CAPTURED"
    }

    private fun writeShaManifest(directory: File) {
        val entries = JSONArray()
        directory.walkTopDown().filter { it.isFile && it.name != "runtime_sha256_manifest.json" }.sortedBy { it.relativeTo(directory).path }.forEach { file ->
            entries.put(JSONObject()
                .put("path", file.relativeTo(directory).path)
                .put("bytes", file.length())
                .put("sha256", sha256(file)))
        }
        writeJson(directory, "runtime_sha256_manifest.json", JSONObject().put("fileCount", entries.length()).put("files", entries))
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
        )

    private fun notifyListener(frame: OrbGlyphTransitionController.FrameParams) {
        onStateChanged?.invoke(statusSnapshot(frame))
    }

    fun handleContextLost() {
        if (controller.isAnimating) {
            val detail = "GL_CONTEXT_RECREATED_DURING_TRANSITION"
            controller.fail(OrbGlyphTransitionController.TransitionErrorCode.CONTEXT_LOST, detail)
            finishFailure(controller.update(), detail, glContextValid = false)
            notifyListener(controller.update())
        }
        val pendingMask = pendingRequest?.glyphMask
        val activeMask = activeRequest?.glyphMask
        pendingMask?.recycle()
        activeMask?.takeIf { it !== pendingMask }?.recycle()
        pendingRequest = null
        activeRequest = null
        activeSourceBundle = null
        activeParticleData = null
        activeTargetRect = null
    }

    fun release() {
        if (controller.state == OrbGlyphTransitionController.TransitionState.RECOVERING) {
            val detail = controller.lastErrorMessage ?: "TRANSITION_FAILED_DURING_RELEASE"
            finishFailure(controller.update(), detail)
            notifyListener(controller.update())
        } else if (controller.isAnimating) {
            controller.cancel("CANCELLED_BY_ACTIVITY_OR_RENDERER_RELEASE")
            val frame = controller.update()
            writeEvidenceIfPossible(frame, activeSourceBundle, controller.lastErrorMessage)
            notifyListener(frame)
        }
        val pendingMask = pendingRequest?.glyphMask
        val activeMask = activeRequest?.glyphMask
        pendingMask?.recycle()
        pendingRequest = null
        activeMask?.takeIf { it !== pendingMask }?.recycle()
        activeRequest = null
        activeSourceBundle = null
        activeParticleData = null
        activeTargetRect = null
        backgroundRenderer.release()
        particleRenderer.release()
        energyStreamRenderer.release()
        finalGlyphRenderer.release()
    }
}
