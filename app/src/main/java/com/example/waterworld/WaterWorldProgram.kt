package com.example.waterworld

import android.opengl.GLES30
import com.example.orb.gl.ShaderProgramReadinessAdmission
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
            WaterWorldR1_4Diagnostics.event(
                "SHADER_PROGRAM_READY",
                details = org.json.JSONObject()
                    .put("program", label)
                    .put("programId", id)
                    .put("contextGeneration", glContextGeneration)
                    .put("vertexSourceSha256", vertexSourceSha256)
                    .put("fragmentSourceSha256", fragmentSourceSha256)
                    .put("compileDurationMs", compileDurationMs)
                    .put("linkDurationMs", linkDurationMs)
                    .put("driverInfoLog", driverInfoLog),
            )
        } catch (failure: Throwable) {
            WaterWorldR1_4Diagnostics.error(
                "SHADER_PROGRAM_FAILED",
                org.json.JSONObject().put("program", label).put("contextGeneration", glContextGeneration),
                failure,
            )
            if (candidate != 0) GLES30.glDeleteProgram(candidate)
            throw failure
        } finally {
            if (vertex != 0) GLES30.glDeleteShader(vertex)
            if (fragment != 0) GLES30.glDeleteShader(fragment)
        }
    }

    /** Validate link state, named live uniforms, sampler-unit ranges, and GL error state. */
    fun readinessReceipt(
        glContextGeneration: Long,
        requiredUniforms: List<String> = emptyList(),
        samplerUnitBindings: Map<String, Int> = emptyMap(),
    ): ShaderProgramReadinessReceipt =
        beginReadinessAdmission(glContextGeneration, requiredUniforms, samplerUnitBindings)
            .completeSynchronously()

    internal fun beginReadinessAdmission(
        glContextGeneration: Long,
        requiredUniforms: List<String> = emptyList(),
        samplerUnitBindings: Map<String, Int> = emptyMap(),
    ): ShaderProgramReadinessAdmission = ShaderProgramReadinessAdmission(
        programId = id,
        programLabel = label,
        vertexSourceSha256 = vertexSourceSha256,
        fragmentSourceSha256 = fragmentSourceSha256,
        compileDurationMs = compileDurationMs,
        linkDurationMs = linkDurationMs,
        programInfoLog = driverInfoLog,
        programContextGeneration = this.glContextGeneration,
        receiptContextGeneration = glContextGeneration,
        requiredUniforms = requiredUniforms,
        samplerUnitBindings = samplerUnitBindings,
    )

    fun use() {
        check(!released) { "Cannot use released GLSL program" }
        GLES30.glUseProgram(id)
    }

    /**
     * Context-level liveness check used by READY gates. A program is live only when it was compiled
     * for the currently active GL context generation and has not been released. This prevents a
     * historical shader-admission receipt from proving the existence of a program that a prior
     * attempt already released.
     */
    fun isLive(expectedContextGeneration: Long): Boolean =
        !released && id > 0 && glContextGeneration == expectedContextGeneration

    fun uniform(name: String): Int = uniformCache.getOrPut(name) {
        try {
            GLES30.glGetUniformLocation(id, name).also {
                check(it >= 0) { "Missing scene uniform $name" }
            }
        } catch (failure: Throwable) {
            WaterWorldR1_4Diagnostics.error(
                "SHADER_UNIFORM_MISSING",
                org.json.JSONObject().put("program", label).put("uniform", name).put("programId", id),
                failure,
            )
            throw failure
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
        WaterWorldR1_4Diagnostics.event(
            "SHADER_PROGRAM_RELEASED",
            details = org.json.JSONObject().put("program", label).put("programId", id).put("contextGeneration", glContextGeneration),
        )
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
