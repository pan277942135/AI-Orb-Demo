package com.example.orb.gl

import android.opengl.GLES30

/** GLES-thread admission cursor; one uniform/query operation is advanced per queued GL event. */
internal class ShaderProgramReadinessAdmission(
    private val programId: Int,
    private val programLabel: String,
    private val vertexSourceSha256: String,
    private val fragmentSourceSha256: String,
    private val compileDurationMs: Double,
    private val linkDurationMs: Double,
    private val programInfoLog: String,
    private val programContextGeneration: Long,
    private val receiptContextGeneration: Long,
    requiredUniforms: List<String>,
    samplerUnitBindings: Map<String, Int>,
) {
    private enum class Stage {
        PREEXISTING_ERROR,
        LINK_STATUS,
        ACTIVE_UNIFORM_COUNT,
        MAX_TEXTURE_UNITS,
        GL_VENDOR,
        GL_RENDERER,
        GL_VERSION,
        ACTIVE_UNIFORMS,
        UNIFORM_LOCATIONS,
        SAMPLER_BINDING_LOCATION,
        SAMPLER_BINDING_CAPTURE_PROGRAM,
        SAMPLER_BINDING_USE_PROGRAM,
        SAMPLER_BINDING_APPLY,
        SAMPLER_BINDING_RESTORE_PROGRAM,
        ACTIVE_SAMPLER_LOCATION,
        ACTIVE_SAMPLER_CAPTURE_PROGRAM,
        ACTIVE_SAMPLER_USE_PROGRAM,
        ACTIVE_SAMPLER_VALUE,
        ACTIVE_SAMPLER_RESTORE_PROGRAM,
        FINAL_ERROR,
        COMPLETE,
    }

    private var stage = Stage.PREEXISTING_ERROR
    private var preexistingError = GLES30.GL_NO_ERROR
    private var linkStatus = 0
    private var activeUniformCount = -1
    private var maxTextureUnits = 0
    private var glVendor = ""
    private var glRenderer = ""
    private var glVersion = ""
    private var finalError = GLES30.GL_NO_ERROR
    private var activeUniformIndex = 0
    private var uniformLocationIndex = 0
    private var samplerBindingIndex = 0
    private var activeSamplerIndex = 0
    private var pendingSamplerBinding: Pair<String, Int>? = null
    private var pendingSamplerLocation = -1
    private var samplerPreviousProgram = 0
    private var pendingActiveSampler: String? = null
    private var pendingActiveSamplerLocation = -1
    private var activeSamplerPreviousProgram = 0
    private val activeUniformTypes = linkedMapOf<String, Int>()
    private val requiredUniformNames = requiredUniforms.toList()
    private var uniformsToCheck = emptyList<String>()
    private val missingUniforms = mutableListOf<String>()
    private val samplerFailures = mutableListOf<String>()
    private val samplerBindings = samplerUnitBindings.entries.map { it.key to it.value }
    private var activeSamplerNames = emptyList<String>()
    private var completedReceipt: ShaderProgramReadinessReceipt? = null

    val currentOperationName: String
        get() = when (stage) {
            Stage.PREEXISTING_ERROR -> "glGetError.preexisting"
            Stage.LINK_STATUS -> "glGetProgramiv.linkStatus"
            Stage.ACTIVE_UNIFORM_COUNT -> "glGetProgramiv.activeUniformCount"
            Stage.MAX_TEXTURE_UNITS -> "glGetIntegerv.maxCombinedTextureUnits"
            Stage.GL_VENDOR -> "glGetString.vendor"
            Stage.GL_RENDERER -> "glGetString.renderer"
            Stage.GL_VERSION -> "glGetString.version"
            Stage.ACTIVE_UNIFORMS -> "glGetActiveUniform[$activeUniformIndex]"
            Stage.UNIFORM_LOCATIONS -> "glGetUniformLocation[$uniformLocationIndex/${uniformsToCheck.size}]"
            Stage.SAMPLER_BINDING_LOCATION -> "glGetUniformLocation.sampler[$samplerBindingIndex/${samplerBindings.size}]"
            Stage.SAMPLER_BINDING_CAPTURE_PROGRAM -> "glGetIntegerv.currentProgram.samplerBinding[$samplerBindingIndex]"
            Stage.SAMPLER_BINDING_USE_PROGRAM -> "glUseProgram.samplerBinding[$samplerBindingIndex]"
            Stage.SAMPLER_BINDING_APPLY -> "glUniform1i.sampler[$samplerBindingIndex/${samplerBindings.size}]"
            Stage.SAMPLER_BINDING_RESTORE_PROGRAM -> "glUseProgram.restoreSamplerBinding[$samplerBindingIndex]"
            Stage.ACTIVE_SAMPLER_LOCATION -> "glGetUniformLocation.activeSampler[$activeSamplerIndex/${activeSamplerNames.size}]"
            Stage.ACTIVE_SAMPLER_CAPTURE_PROGRAM -> "glGetIntegerv.currentProgram.activeSampler[$activeSamplerIndex]"
            Stage.ACTIVE_SAMPLER_USE_PROGRAM -> "glUseProgram.activeSampler[$activeSamplerIndex]"
            Stage.ACTIVE_SAMPLER_VALUE -> "glGetUniformiv.activeSampler[$activeSamplerIndex/${activeSamplerNames.size}]"
            Stage.ACTIVE_SAMPLER_RESTORE_PROGRAM -> "glUseProgram.restoreActiveSampler[$activeSamplerIndex]"
            Stage.FINAL_ERROR -> "glGetError.final"
            Stage.COMPLETE -> "receipt.complete"
        }

    private val uniformSize = IntArray(1)
    private val uniformType = IntArray(1)
    private val intResult = IntArray(1)

    /** Returns a receipt when admission is complete; otherwise performs one bounded GLES stage. */
    fun advanceOneGlOperation(): ShaderProgramReadinessReceipt? {
        completedReceipt?.let { return it }
        when (stage) {
            Stage.PREEXISTING_ERROR -> {
                preexistingError = GLES30.glGetError()
                stage = Stage.LINK_STATUS
            }
            Stage.LINK_STATUS -> {
                GLES30.glGetProgramiv(programId, GLES30.GL_LINK_STATUS, intResult, 0)
                linkStatus = intResult[0]
                stage = Stage.ACTIVE_UNIFORM_COUNT
            }
            Stage.ACTIVE_UNIFORM_COUNT -> {
                GLES30.glGetProgramiv(programId, GLES30.GL_ACTIVE_UNIFORMS, intResult, 0)
                activeUniformCount = intResult[0]
                stage = Stage.MAX_TEXTURE_UNITS
            }
            Stage.MAX_TEXTURE_UNITS -> {
                GLES30.glGetIntegerv(GLES30.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS, intResult, 0)
                maxTextureUnits = intResult[0]
                stage = Stage.GL_VENDOR
            }
            Stage.GL_VENDOR -> {
                glVendor = GLES30.glGetString(GLES30.GL_VENDOR).orEmpty()
                stage = Stage.GL_RENDERER
            }
            Stage.GL_RENDERER -> {
                glRenderer = GLES30.glGetString(GLES30.GL_RENDERER).orEmpty()
                stage = Stage.GL_VERSION
            }
            Stage.GL_VERSION -> {
                glVersion = GLES30.glGetString(GLES30.GL_VERSION).orEmpty()
                stage = Stage.ACTIVE_UNIFORMS
            }
            Stage.ACTIVE_UNIFORMS -> {
                if (activeUniformIndex < activeUniformCount.coerceAtLeast(0)) {
                    uniformSize[0] = 0
                    uniformType[0] = 0
                    val name = GLES30.glGetActiveUniform(
                        programId, activeUniformIndex, uniformSize, 0, uniformType, 0,
                    ).orEmpty()
                    if (name.isNotBlank()) activeUniformTypes[name] = uniformType[0]
                    activeUniformIndex++
                } else {
                    uniformsToCheck = (requiredUniformNames + activeUniformTypes.keys).distinct()
                    activeSamplerNames = activeUniformTypes.filterValues(::isSamplerType).keys.toList()
                    stage = Stage.UNIFORM_LOCATIONS
                }
            }
            Stage.UNIFORM_LOCATIONS -> {
                if (uniformLocationIndex < uniformsToCheck.size) {
                    val name = uniformsToCheck[uniformLocationIndex++]
                    if (GLES30.glGetUniformLocation(programId, name) < 0) missingUniforms += name
                } else {
                    stage = Stage.SAMPLER_BINDING_LOCATION
                }
            }
            Stage.SAMPLER_BINDING_LOCATION -> {
                if (samplerBindingIndex < samplerBindings.size) {
                    val binding = samplerBindings[samplerBindingIndex]
                    val location = GLES30.glGetUniformLocation(programId, binding.first)
                    val failure = when {
                        location < 0 || activeUniformTypes[binding.first]?.let(::isSamplerType) != true ->
                            "${binding.first}:not-an-active-sampler"
                        binding.second !in 0 until maxTextureUnits ->
                            "${binding.first}:unit=${binding.second}:max=$maxTextureUnits"
                        else -> null
                    }
                    if (failure != null) {
                        samplerFailures += failure
                        samplerBindingIndex++
                    } else {
                        pendingSamplerBinding = binding
                        pendingSamplerLocation = location
                        stage = Stage.SAMPLER_BINDING_CAPTURE_PROGRAM
                    }
                } else {
                    stage = Stage.ACTIVE_SAMPLER_LOCATION
                }
            }
            Stage.SAMPLER_BINDING_CAPTURE_PROGRAM -> {
                val previousProgram = IntArray(1)
                GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, previousProgram, 0)
                samplerPreviousProgram = previousProgram[0]
                stage = Stage.SAMPLER_BINDING_USE_PROGRAM
            }
            Stage.SAMPLER_BINDING_USE_PROGRAM -> {
                GLES30.glUseProgram(programId)
                stage = Stage.SAMPLER_BINDING_APPLY
            }
            Stage.SAMPLER_BINDING_APPLY -> {
                val binding = checkNotNull(pendingSamplerBinding)
                GLES30.glUniform1i(pendingSamplerLocation, binding.second)
                stage = Stage.SAMPLER_BINDING_RESTORE_PROGRAM
            }
            Stage.SAMPLER_BINDING_RESTORE_PROGRAM -> {
                GLES30.glUseProgram(samplerPreviousProgram)
                pendingSamplerBinding = null
                samplerBindingIndex++
                stage = Stage.SAMPLER_BINDING_LOCATION
            }
            Stage.ACTIVE_SAMPLER_LOCATION -> {
                if (activeSamplerIndex < activeSamplerNames.size) {
                    val name = activeSamplerNames[activeSamplerIndex]
                    pendingActiveSampler = name
                    pendingActiveSamplerLocation = GLES30.glGetUniformLocation(programId, name)
                    stage = Stage.ACTIVE_SAMPLER_CAPTURE_PROGRAM
                } else {
                    stage = Stage.FINAL_ERROR
                }
            }
            Stage.ACTIVE_SAMPLER_CAPTURE_PROGRAM -> {
                val previousProgram = IntArray(1)
                GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, previousProgram, 0)
                activeSamplerPreviousProgram = previousProgram[0]
                stage = Stage.ACTIVE_SAMPLER_USE_PROGRAM
            }
            Stage.ACTIVE_SAMPLER_USE_PROGRAM -> {
                GLES30.glUseProgram(programId)
                stage = Stage.ACTIVE_SAMPLER_VALUE
            }
            Stage.ACTIVE_SAMPLER_VALUE -> {
                val name = checkNotNull(pendingActiveSampler)
                val unit = IntArray(1)
                GLES30.glGetUniformiv(programId, pendingActiveSamplerLocation, unit, 0)
                if (unit[0] !in 0 until maxTextureUnits) {
                    samplerFailures += "$name:unit=${unit[0]}:max=$maxTextureUnits"
                }
                stage = Stage.ACTIVE_SAMPLER_RESTORE_PROGRAM
            }
            Stage.ACTIVE_SAMPLER_RESTORE_PROGRAM -> {
                GLES30.glUseProgram(activeSamplerPreviousProgram)
                pendingActiveSampler = null
                activeSamplerIndex++
                stage = Stage.ACTIVE_SAMPLER_LOCATION
            }
            Stage.FINAL_ERROR -> {
                finalError = GLES30.glGetError()
                stage = Stage.COMPLETE
            }
            Stage.COMPLETE -> completedReceipt = createReceipt()
        }
        if (stage == Stage.COMPLETE) completedReceipt = createReceipt()
        return completedReceipt
    }

    fun completeSynchronously(): ShaderProgramReadinessReceipt {
        while (true) advanceOneGlOperation()?.let { return it }
    }

    private fun createReceipt(): ShaderProgramReadinessReceipt {
        val errorStatus = when {
            preexistingError != GLES30.GL_NO_ERROR -> "PREEXISTING_GL_ERROR_0x${preexistingError.toString(16)}"
            finalError != GLES30.GL_NO_ERROR -> "GL_ERROR_0x${finalError.toString(16)}"
            else -> "GL_NO_ERROR"
        }
        val contextMatches = receiptContextGeneration > 0L &&
            receiptContextGeneration == programContextGeneration
        val linkText = when {
            !contextMatches -> "FAIL:GL_CONTEXT_GENERATION_MISMATCH"
            linkStatus == GLES30.GL_TRUE -> "PASS"
            else -> "FAIL"
        }
        val activeCountStatus = if (activeUniformCount >= 0) "PASS" else "FAIL:invalid-active-uniform-count"
        val missingText = if (missingUniforms.isEmpty()) "PASS" else "FAIL:${missingUniforms.joinToString(",")}"
        val samplerText = if (samplerFailures.isEmpty()) "PASS" else "FAIL:${samplerFailures.joinToString(",")}"
        return ShaderProgramReadinessReceipt(
            programLabel = programLabel,
            vertexSourceSha256 = vertexSourceSha256,
            fragmentSourceSha256 = fragmentSourceSha256,
            compileStatus = "PASS",
            linkStatus = linkText,
            requiredUniformStatus = if (activeCountStatus == "PASS") missingText else activeCountStatus,
            textureUnitStatus = samplerText,
            glErrorStatus = errorStatus,
            glContextGeneration = receiptContextGeneration,
            compileDurationMs = compileDurationMs,
            linkDurationMs = linkDurationMs,
            driverInfoLog = buildString {
                if (programInfoLog.isNotBlank()) append(programInfoLog)
                if (!contextMatches) {
                    append("\nProgram context generation=$programContextGeneration receipt generation=$receiptContextGeneration")
                }
                if (missingUniforms.isNotEmpty()) append("\nMissing uniforms: ${missingUniforms.joinToString(",")}")
                if (samplerFailures.isNotEmpty()) append("\nSampler validation: ${samplerFailures.joinToString(",")}")
            }.trim(),
            glVendor = glVendor,
            glRenderer = glRenderer,
            glVersion = glVersion,
        )
    }

    private fun isSamplerType(type: Int): Boolean = type in SAMPLER_TYPES

    private companion object {
        val SAMPLER_TYPES = setOf(
            GLES30.GL_SAMPLER_2D, GLES30.GL_SAMPLER_3D, GLES30.GL_SAMPLER_CUBE,
            GLES30.GL_SAMPLER_2D_SHADOW, GLES30.GL_SAMPLER_2D_ARRAY,
            GLES30.GL_SAMPLER_2D_ARRAY_SHADOW, GLES30.GL_SAMPLER_CUBE_SHADOW,
            GLES30.GL_INT_SAMPLER_2D, GLES30.GL_INT_SAMPLER_3D, GLES30.GL_INT_SAMPLER_CUBE,
            GLES30.GL_INT_SAMPLER_2D_ARRAY, GLES30.GL_UNSIGNED_INT_SAMPLER_2D,
            GLES30.GL_UNSIGNED_INT_SAMPLER_3D, GLES30.GL_UNSIGNED_INT_SAMPLER_CUBE,
            GLES30.GL_UNSIGNED_INT_SAMPLER_2D_ARRAY,
        )
    }
}
