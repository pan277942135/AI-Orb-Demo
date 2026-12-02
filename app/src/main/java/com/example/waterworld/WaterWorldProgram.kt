package com.example.waterworld

import android.opengl.GLES30
import com.example.orb.gl.ShaderProgramReadinessReceipt

/** Reusable GLSL ES 3.0 program with strict compile/link validation and uniform caching. */
internal open class WaterWorldProgram(
    vertexSource: String = VERTEX,
    fragmentSource: String = FRAGMENT,
    val label: String = "WaterWorldProgram",
    val glContextGeneration: Long = 0L,
) {
    val id: Int
    private val vertexSourceSha256 = ShaderProgramReadinessReceipt.sha256(vertexSource)
    private val fragmentSourceSha256 = ShaderProgramReadinessReceipt.sha256(fragmentSource)
    private val compileDurationMs: Double
    private val linkDurationMs: Double
    private val driverInfoLog: String
    private val uniformCache = HashMap<String, Int>()
    private var released = false

    init {
        var vertex = 0
        var fragment = 0
        var candidate = 0
        val logs = mutableListOf<String>()
        try {
            val vertexResult = compile(GLES30.GL_VERTEX_SHADER, vertexSource, "$label.vert")
            vertex = vertexResult.id
            if (vertexResult.log.isNotBlank()) logs += "$label.vert: ${vertexResult.log}"
            val fragmentResult = compile(GLES30.GL_FRAGMENT_SHADER, fragmentSource, "$label.frag")
            fragment = fragmentResult.id
            if (fragmentResult.log.isNotBlank()) logs += "$label.frag: ${fragmentResult.log}"

            candidate = GLES30.glCreateProgram()
            check(candidate != 0) { "Program allocation failed [$label]" }
            GLES30.glAttachShader(candidate, vertex)
            GLES30.glAttachShader(candidate, fragment)
            val linkStartedNs = System.nanoTime()
            GLES30.glLinkProgram(candidate)
            val linkElapsedMs = (System.nanoTime() - linkStartedNs).coerceAtLeast(0L) / 1_000_000.0
            val status = IntArray(1)
            GLES30.glGetProgramiv(candidate, GLES30.GL_LINK_STATUS, status, 0)
            val programLog = GLES30.glGetProgramInfoLog(candidate).orEmpty()
            if (programLog.isNotBlank()) logs += "$label.link: $programLog"
            check(status[0] == GLES30.GL_TRUE) { "Program link failed [$label]: $programLog" }
            GLES30.glDetachShader(candidate, vertex)
            GLES30.glDetachShader(candidate, fragment)
            id = candidate
            compileDurationMs = vertexResult.durationMs + fragmentResult.durationMs
            linkDurationMs = linkElapsedMs
            driverInfoLog = logs.joinToString("\n")
            candidate = 0 // ownership transfers only after a successful link.
        } catch (failure: Throwable) {
            if (candidate != 0) GLES30.glDeleteProgram(candidate)
            throw failure
        } finally {
            if (vertex != 0) GLES30.glDeleteShader(vertex)
            if (fragment != 0) GLES30.glDeleteShader(fragment)
        }
    }

    /** Validate link state, every active uniform, sampler-unit ranges, and GL error state. */
    fun readinessReceipt(
        glContextGeneration: Long,
        requiredUniforms: List<String> = emptyList(),
        samplerUnitBindings: Map<String, Int> = emptyMap(),
    ): ShaderProgramReadinessReceipt {
        val preexistingError = GLES30.glGetError()
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, linkStatus, 0)
        val uniformCount = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_ACTIVE_UNIFORMS, uniformCount, 0)
        val activeUniformTypes = linkedMapOf<String, Int>()
        repeat(uniformCount[0].coerceAtLeast(0)) { index ->
            val size = IntArray(1)
            val type = IntArray(1)
            val name = GLES30.glGetActiveUniform(id, index, size, 0, type, 0).orEmpty()
            if (name.isNotBlank()) activeUniformTypes[name] = type[0]
        }
        val uniformsToCheck = (requiredUniforms + activeUniformTypes.keys).distinct()
        val missingUniforms = uniformsToCheck.filter { GLES30.glGetUniformLocation(id, it) < 0 }
        val maxTextureUnits = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS, maxTextureUnits, 0)
        val previousProgram = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, previousProgram, 0)
        val samplerFailures = mutableListOf<String>()
        GLES30.glUseProgram(id)
        try {
            samplerUnitBindings.forEach { (name, unit) ->
                val location = GLES30.glGetUniformLocation(id, name)
                if (location < 0 || activeUniformTypes[name]?.let(::isSamplerType) != true) {
                    samplerFailures += "$name:not-an-active-sampler"
                } else if (unit !in 0 until maxTextureUnits[0]) {
                    samplerFailures += "$name:unit=$unit:max=${maxTextureUnits[0]}"
                } else {
                    GLES30.glUniform1i(location, unit)
                }
            }
            activeUniformTypes.filterValues(::isSamplerType).forEach { (name, _) ->
                val location = GLES30.glGetUniformLocation(id, name)
                val unit = IntArray(1)
                GLES30.glGetUniformiv(id, location, unit, 0)
                if (unit[0] !in 0 until maxTextureUnits[0]) {
                    samplerFailures += "$name:unit=${unit[0]}:max=${maxTextureUnits[0]}"
                }
            }
        } finally {
            GLES30.glUseProgram(previousProgram[0])
        }
        val finalError = GLES30.glGetError()
        val errorStatus = when {
            preexistingError != GLES30.GL_NO_ERROR -> "PREEXISTING_GL_ERROR_0x${preexistingError.toString(16)}"
            finalError != GLES30.GL_NO_ERROR -> "GL_ERROR_0x${finalError.toString(16)}"
            else -> "GL_NO_ERROR"
        }
        val missingText = if (missingUniforms.isEmpty()) "PASS" else "FAIL:${missingUniforms.joinToString(",")}"
        val samplerText = if (samplerFailures.isEmpty()) "PASS" else "FAIL:${samplerFailures.joinToString(",")}"
        val activeCountStatus = if (uniformCount[0] >= 0) "PASS" else "FAIL:invalid-active-uniform-count"
        return ShaderProgramReadinessReceipt(
            programLabel = label,
            vertexSourceSha256 = vertexSourceSha256,
            fragmentSourceSha256 = fragmentSourceSha256,
            compileStatus = "PASS",
            linkStatus = when {
                glContextGeneration <= 0L || glContextGeneration != this.glContextGeneration ->
                    "FAIL:GL_CONTEXT_GENERATION_MISMATCH"
                linkStatus[0] == GLES30.GL_TRUE -> "PASS"
                else -> "FAIL"
            },
            requiredUniformStatus = if (activeCountStatus == "PASS") missingText else activeCountStatus,
            textureUnitStatus = samplerText,
            glErrorStatus = errorStatus,
            glContextGeneration = glContextGeneration,
            compileDurationMs = compileDurationMs,
            linkDurationMs = linkDurationMs,
            driverInfoLog = buildString {
                if (driverInfoLog.isNotBlank()) append(driverInfoLog)
                if (glContextGeneration <= 0L || glContextGeneration != this@WaterWorldProgram.glContextGeneration) {
                    append("\nProgram context generation=${this@WaterWorldProgram.glContextGeneration} receipt generation=$glContextGeneration")
                }
                if (missingUniforms.isNotEmpty()) append("\nMissing uniforms: ${missingUniforms.joinToString(",")}")
                if (samplerFailures.isNotEmpty()) append("\nSampler validation: ${samplerFailures.joinToString(",")}")
            }.trim(),
            glVendor = GLES30.glGetString(GLES30.GL_VENDOR).orEmpty(),
            glRenderer = GLES30.glGetString(GLES30.GL_RENDERER).orEmpty(),
            glVersion = GLES30.glGetString(GLES30.GL_VERSION).orEmpty(),
        )
    }

    fun use() {
        check(!released) { "Cannot use released GLSL program" }
        GLES30.glUseProgram(id)
    }

    fun uniform(name: String): Int = uniformCache.getOrPut(name) {
        GLES30.glGetUniformLocation(id, name).also {
            check(it >= 0) { "Missing scene uniform $name" }
        }
    }

    fun optUniform(name: String): Int = uniformCache.getOrPut(name) {
        GLES30.glGetUniformLocation(id, name)
    }

    fun release() {
        if (released) return
        released = true
        uniformCache.clear()
        GLES30.glDeleteProgram(id)
    }

    private data class CompileResult(val id: Int, val durationMs: Double, val log: String)

    private fun compile(type: Int, source: String, shaderLabel: String): CompileResult {
        val shader = GLES30.glCreateShader(type)
        check(shader != 0) { "Shader allocation failed [$shaderLabel]" }
        GLES30.glShaderSource(shader, source)
        val compileStartedNs = System.nanoTime()
        GLES30.glCompileShader(shader)
        val compileElapsedMs = (System.nanoTime() - compileStartedNs).coerceAtLeast(0L) / 1_000_000.0
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        val log = GLES30.glGetShaderInfoLog(shader).orEmpty()
        if (status[0] != GLES30.GL_TRUE) {
            GLES30.glDeleteShader(shader)
            error("Shader compile failed [$shaderLabel]: $log")
        }
        return CompileResult(shader, compileElapsedMs, log)
    }

    private fun isSamplerType(type: Int): Boolean = type in setOf(
        GLES30.GL_SAMPLER_2D, GLES30.GL_SAMPLER_3D, GLES30.GL_SAMPLER_CUBE,
        GLES30.GL_SAMPLER_2D_SHADOW, GLES30.GL_SAMPLER_2D_ARRAY,
        GLES30.GL_SAMPLER_2D_ARRAY_SHADOW, GLES30.GL_SAMPLER_CUBE_SHADOW,
        GLES30.GL_INT_SAMPLER_2D, GLES30.GL_INT_SAMPLER_3D, GLES30.GL_INT_SAMPLER_CUBE,
        GLES30.GL_INT_SAMPLER_2D_ARRAY, GLES30.GL_UNSIGNED_INT_SAMPLER_2D,
        GLES30.GL_UNSIGNED_INT_SAMPLER_3D, GLES30.GL_UNSIGNED_INT_SAMPLER_CUBE,
        GLES30.GL_UNSIGNED_INT_SAMPLER_2D_ARRAY,
    )
    companion object {
        val VERTEX = """#version 300 es
            precision highp float;
            layout(location=0) in vec3 aPosition;
            layout(location=1) in vec3 aNormal;
            layout(location=2) in vec2 aUv;
            uniform mat4 uModel;
            uniform vec2 uCanvas;
            out vec2 vUv;
            out vec3 vNormal;
            void main() {
                vec4 p=uModel*vec4(aPosition,1.0);
                gl_Position=vec4(p.x/uCanvas.x*2.0-1.0,1.0-p.y/uCanvas.y*2.0,p.z/2048.0,1.0);
                vNormal=normalize(transpose(inverse(mat3(uModel)))*aNormal);
                vUv=aUv;
            }
        """.trimIndent()
        val FRAGMENT = """#version 300 es
            precision highp float;
            in vec2 vUv;
            in vec3 vNormal;
            uniform sampler2D uTexture;
            uniform vec4 uTint;
            uniform vec3 uLightDirection;
            uniform vec3 uLightColor;
            uniform float uAmbient;
            uniform float uEmission;
            uniform float uUseTexture;
            uniform float uFresnel;
            uniform float uShellSide;
            out vec4 color;
            void main() {
                if(uShellSide!=0.0 && vNormal.z*uShellSide<0.0) discard;
                vec4 base=mix(vec4(1.0),texture(uTexture,vUv),uUseTexture)*uTint;
                if(base.a<0.001) discard;
                // Ribbon UV.v spans the original stroke width; soften its boundary
                // and concentrate emission around its center instead of a flat opaque band.
                float ribbonWeight=step(0.001,uEmission)*(1.0-uUseTexture);
                float across=abs(vUv.y*2.0-1.0);
                float ribbonAlpha=1.0-smoothstep(0.55,1.0,across);
                float ribbonCrest=exp(-18.0*across*across);
                base.a*=mix(1.0,ribbonAlpha,ribbonWeight);
                base.rgb*=mix(1.0,0.55+0.45*ribbonCrest,ribbonWeight);
                float diffuse=max(dot(normalize(vNormal),normalize(uLightDirection)),0.0);
                float edge=pow(1.0-abs(normalize(vNormal).z),3.0);
                base.a*=mix(1.0,0.025+0.975*edge,uFresnel);
                color=vec4(base.rgb*(vec3(uAmbient)+uLightColor*diffuse+vec3(uEmission)),base.a);
            }
        """.trimIndent()
    }
}
