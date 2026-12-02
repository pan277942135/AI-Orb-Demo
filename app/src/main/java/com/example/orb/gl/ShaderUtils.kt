package com.example.orb.gl

import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

private const val TAG = "AIOrbGL"

class GlShaderProgram(
  vertexSrc: String,
  fragmentSrc: String,
  val label: String,
  val glContextGeneration: Long = 0L,
) {
  val programId: Int
  val vertexSourceSha256 = ShaderProgramReadinessReceipt.sha256(vertexSrc)
  val fragmentSourceSha256 = ShaderProgramReadinessReceipt.sha256(fragmentSrc)
  val compileDurationMs: Double
  val linkDurationMs: Double
  val driverInfoLog: String
  private val uniformCache = HashMap<String, Int>(32)

  init {
    var vertexShader = 0
    var fragmentShader = 0
    var candidateProgram = 0
    var vertexCompileMs = 0.0
    var fragmentCompileMs = 0.0
    var candidateLinkMs = 0.0
    val logs = mutableListOf<String>()
    try {
      val vertex = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc, "$label.vert")
      vertexShader = vertex.id
      vertexCompileMs = vertex.durationMs
      if (vertex.log.isNotBlank()) logs += "$label.vert: ${vertex.log}"

      val fragment = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc, "$label.frag")
      fragmentShader = fragment.id
      fragmentCompileMs = fragment.durationMs
      if (fragment.log.isNotBlank()) logs += "$label.frag: ${fragment.log}"

      candidateProgram = GLES30.glCreateProgram()
      check(candidateProgram != 0) { "Program allocation failed [$label]" }
      GLES30.glAttachShader(candidateProgram, vertexShader)
      GLES30.glAttachShader(candidateProgram, fragmentShader)
      val linkStartedNs = System.nanoTime()
      GLES30.glLinkProgram(candidateProgram)
      candidateLinkMs = ((System.nanoTime() - linkStartedNs).coerceAtLeast(0L)) / 1_000_000.0

      val linkStatus = IntArray(1)
      GLES30.glGetProgramiv(candidateProgram, GLES30.GL_LINK_STATUS, linkStatus, 0)
      val programLog = GLES30.glGetProgramInfoLog(candidateProgram).orEmpty()
      if (programLog.isNotBlank()) logs += "$label.link: $programLog"
      check(linkStatus[0] != 0) {
        Log.e(TAG, "Program link failed [$label]: $programLog")
        "Program link failed [$label]: $programLog"
      }
      GLES30.glDetachShader(candidateProgram, vertexShader)
      GLES30.glDetachShader(candidateProgram, fragmentShader)
      programId = candidateProgram
      compileDurationMs = vertexCompileMs + fragmentCompileMs
      linkDurationMs = candidateLinkMs
      driverInfoLog = logs.joinToString("\n")
      candidateProgram = 0 // ownership transfers to this instance only after a successful link.
    } catch (failure: Throwable) {
      if (candidateProgram != 0) GLES30.glDeleteProgram(candidateProgram)
      throw failure
    } finally {
      if (vertexShader != 0) GLES30.glDeleteShader(vertexShader)
      if (fragmentShader != 0) GLES30.glDeleteShader(fragmentShader)
    }
  }

  /** Rechecks a linked program on the owning GL context before prewarm can advance. */
  fun readinessReceipt(
    contextGeneration: Long,
    requiredUniforms: List<String> = emptyList(),
    samplerUnitBindings: Map<String, Int> = emptyMap(),
  ): ShaderProgramReadinessReceipt {
    val preexistingError = GLES30.glGetError()
    val linkStatus = IntArray(1)
    GLES30.glGetProgramiv(programId, GLES30.GL_LINK_STATUS, linkStatus, 0)
    val activeCount = IntArray(1)
    GLES30.glGetProgramiv(programId, GLES30.GL_ACTIVE_UNIFORMS, activeCount, 0)
    val activeUniforms = mutableMapOf<String, Int>()
    repeat(activeCount[0].coerceAtLeast(0)) { index ->
      val size = IntArray(1)
      val type = IntArray(1)
      val name = GLES30.glGetActiveUniform(programId, index, size, 0, type, 0).orEmpty()
      if (name.isNotBlank()) activeUniforms[name] = type[0]
    }

    val uniformsToCheck = (requiredUniforms + activeUniforms.keys).distinct()
    val missing = uniformsToCheck.filter { uniformLocation(it) < 0 }
    val maxTextureUnits = IntArray(1)
    GLES30.glGetIntegerv(GLES30.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS, maxTextureUnits, 0)
    val samplerUniforms = activeUniforms.filterValues(::isSamplerType)
    val oldProgram = IntArray(1)
    GLES30.glGetIntegerv(GLES30.GL_CURRENT_PROGRAM, oldProgram, 0)
    val invalidSamplers = mutableListOf<String>()
    GLES30.glUseProgram(programId)
    try {
      samplerUnitBindings.forEach { (name, unit) ->
        val location = uniformLocation(name)
        if (location < 0 || activeUniforms[name]?.let(::isSamplerType) != true) {
          invalidSamplers += "$name:not-an-active-sampler"
        } else if (unit !in 0 until maxTextureUnits[0]) {
          invalidSamplers += "$name:unit=$unit:max=${maxTextureUnits[0]}"
        } else {
          GLES30.glUniform1i(location, unit)
        }
      }
      samplerUniforms.forEach { (name, _) ->
        val location = uniformLocation(name)
        val unit = IntArray(1)
        GLES30.glGetUniformiv(programId, location, unit, 0)
        if (unit[0] !in 0 until maxTextureUnits[0]) {
          invalidSamplers += "$name:unit=${unit[0]}:max=${maxTextureUnits[0]}"
        }
      }
    } finally {
      GLES30.glUseProgram(oldProgram[0])
    }
    val glError = GLES30.glGetError()
    val glStatus = when {
      preexistingError != GLES30.GL_NO_ERROR -> "PREEXISTING_GL_ERROR_0x${preexistingError.toString(16)}"
      glError != GLES30.GL_NO_ERROR -> "GL_ERROR_0x${glError.toString(16)}"
      else -> "GL_NO_ERROR"
    }
    val uniformStatus = if (missing.isEmpty()) "PASS" else "FAIL:${missing.joinToString(",")}"
    val samplerStatus = if (invalidSamplers.isEmpty()) "PASS" else "FAIL:${invalidSamplers.joinToString(",")}"
    return ShaderProgramReadinessReceipt(
      programLabel = label,
      vertexSourceSha256 = vertexSourceSha256,
      fragmentSourceSha256 = fragmentSourceSha256,
      compileStatus = "PASS",
      linkStatus = when {
        glContextGeneration <= 0L || contextGeneration != glContextGeneration -> "FAIL:GL_CONTEXT_GENERATION_MISMATCH"
        linkStatus[0] != 0 -> "PASS"
        else -> "FAIL"
      },
      requiredUniformStatus = uniformStatus,
      textureUnitStatus = samplerStatus,
      glErrorStatus = glStatus,
      glContextGeneration = contextGeneration,
      compileDurationMs = compileDurationMs,
      linkDurationMs = linkDurationMs,
      driverInfoLog = buildString {
        if (driverInfoLog.isNotBlank()) append(driverInfoLog)
        if (glContextGeneration <= 0L || contextGeneration != glContextGeneration) {
          append("\nProgram context generation=$glContextGeneration receipt generation=$contextGeneration")
        }
        if (missing.isNotEmpty()) append("\nMissing uniforms: ${missing.joinToString(",")}")
        if (invalidSamplers.isNotEmpty()) append("\nSampler validation: ${invalidSamplers.joinToString(",")}")
      }.trim(),
      glVendor = GLES30.glGetString(GLES30.GL_VENDOR).orEmpty(),
      glRenderer = GLES30.glGetString(GLES30.GL_RENDERER).orEmpty(),
      glVersion = GLES30.glGetString(GLES30.GL_VERSION).orEmpty(),
    )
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

  fun use() {
    GLES30.glUseProgram(programId)
  }

  fun uniformLocation(name: String): Int {
    return uniformCache.getOrPut(name) { GLES30.glGetUniformLocation(programId, name) }
  }

  fun setFloat(name: String, value: Float) {
    val loc = uniformLocation(name)
    if (loc >= 0) GLES30.glUniform1f(loc, value)
  }

  fun setFloatArray(name: String, values: FloatArray) {
    val loc = uniformLocation(name)
    if (loc >= 0 && values.isNotEmpty()) {
      GLES30.glUniform1fv(loc, values.size, values, 0)
    }
  }

  fun setInt(name: String, value: Int) {
    val loc = uniformLocation(name)
    if (loc >= 0) GLES30.glUniform1i(loc, value)
  }

  fun setVec2(name: String, x: Float, y: Float) {
    val loc = uniformLocation(name)
    if (loc >= 0) GLES30.glUniform2f(loc, x, y)
  }

  fun setVec3(name: String, x: Float, y: Float, z: Float) {
    val loc = uniformLocation(name)
    if (loc >= 0) GLES30.glUniform3f(loc, x, y, z)
  }

  fun setVec3(name: String, v: FloatArray) {
    val loc = uniformLocation(name)
    if (loc >= 0) GLES30.glUniform3f(loc, v[0], v[1], v[2])
  }

  fun setVec4(name: String, x: Float, y: Float, z: Float, w: Float) {
    val loc = uniformLocation(name)
    if (loc >= 0) GLES30.glUniform4f(loc, x, y, z, w)
  }

  fun setMat3(name: String, mat: FloatArray) {
    val loc = uniformLocation(name)
    if (loc >= 0) GLES30.glUniformMatrix3fv(loc, 1, false, mat, 0)
  }

  fun setMat4(name: String, mat: FloatArray) {
    val loc = uniformLocation(name)
    if (loc >= 0) GLES30.glUniformMatrix4fv(loc, 1, false, mat, 0)
  }

  fun release() {
    if (programId != 0) {
      GLES30.glDeleteProgram(programId)
    }
  }

  companion object {
    private data class CompiledShader(val id: Int, val durationMs: Double, val log: String)

    private fun compileShader(type: Int, source: String, name: String): CompiledShader {
      val shader = GLES30.glCreateShader(type)
      check(shader != 0) { "Shader allocation failed [$name]" }
      GLES30.glShaderSource(shader, source)
      val startedNs = System.nanoTime()
      GLES30.glCompileShader(shader)
      val durationMs = (System.nanoTime() - startedNs).coerceAtLeast(0L) / 1_000_000.0
      val compiled = IntArray(1)
      GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
      val log = GLES30.glGetShaderInfoLog(shader).orEmpty()
      if (compiled[0] == 0) {
        GLES30.glDeleteShader(shader)
        Log.e(TAG, "Shader compile failed [$name]: $log")
        throw IllegalStateException("Shader compile failed [$name]: $log")
      }
      return CompiledShader(shader, durationMs, log)
    }
  }
}

class GlMesh(
  val vao: Int,
  val vbo: Int,
  val ebo: Int,
  val indexCount: Int,
  val drawMode: Int = GLES30.GL_TRIANGLES,
) {
  fun draw() {
    GLES30.glBindVertexArray(vao)
    if (ebo != 0) {
      GLES30.glDrawElements(drawMode, indexCount, GLES30.GL_UNSIGNED_INT, 0)
    } else {
      GLES30.glDrawArrays(drawMode, 0, indexCount)
    }
    GLES30.glBindVertexArray(0)
  }

  fun release() {
    if (vao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
    if (vbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
    if (ebo != 0) GLES30.glDeleteBuffers(1, intArrayOf(ebo), 0)
  }
}

class GlFramebuffer(
  val width: Int,
  val height: Int,
  val fboId: Int,
  val colorTexId: Int,
  val depthRboId: Int,
  val isHdr: Boolean,
) {
  fun bind() {
    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
    GLES30.glViewport(0, 0, width, height)
  }

  fun release() {
    if (depthRboId != 0) GLES30.glDeleteRenderbuffers(1, intArrayOf(depthRboId), 0)
    if (colorTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(colorTexId), 0)
    if (fboId != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
  }
}

object GlBufferUtils {
  fun toFloatBuffer(data: FloatArray): FloatBuffer =
    ByteBuffer.allocateDirect(data.size * 4)
      .order(ByteOrder.nativeOrder())
      .asFloatBuffer()
      .apply {
        put(data)
        position(0)
      }

  fun toIntBuffer(data: IntArray): IntBuffer =
    ByteBuffer.allocateDirect(data.size * 4)
      .order(ByteOrder.nativeOrder())
      .asIntBuffer()
      .apply {
        put(data)
        position(0)
      }

  /**
   * Builds a framebuffer with optional depth renderbuffer.
   * Attempts RGBA16F first when preferHdr=true, automatically falling back to RGBA8
   * on GPUs/emulators without EXT_color_buffer_float support.
   */
  fun createFramebuffer(
    width: Int,
    height: Int,
    withDepth: Boolean,
    preferHdr: Boolean,
  ): GlFramebuffer {
    val safeW = width.coerceAtLeast(2)
    val safeH = height.coerceAtLeast(2)

    if (preferHdr) {
      val hdr = tryCreateFbo(safeW, safeH, withDepth, GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT, true)
      if (hdr != null) return hdr
      Log.w(TAG, "RGBA16F FBO unsupported on current GPU; falling back to RGBA8")
    }
    return tryCreateFbo(safeW, safeH, withDepth, GLES30.GL_RGBA8, GLES30.GL_UNSIGNED_BYTE, false)
      ?: throw IllegalStateException("Unable to allocate OpenGL ES 3.0 framebuffer ${safeW}x${safeH}")
  }

  private fun tryCreateFbo(
    width: Int,
    height: Int,
    withDepth: Boolean,
    internalFormat: Int,
    pixelType: Int,
    isHdr: Boolean,
  ): GlFramebuffer? {
    val fboArr = IntArray(1)
    val texArr = IntArray(1)
    GLES30.glGenFramebuffers(1, fboArr, 0)
    GLES30.glGenTextures(1, texArr, 0)

    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texArr[0])
    GLES30.glTexImage2D(
      GLES30.GL_TEXTURE_2D,
      0,
      internalFormat,
      width,
      height,
      0,
      GLES30.GL_RGBA,
      pixelType,
      null,
    )
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
    GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboArr[0])
    GLES30.glFramebufferTexture2D(
      GLES30.GL_FRAMEBUFFER,
      GLES30.GL_COLOR_ATTACHMENT0,
      GLES30.GL_TEXTURE_2D,
      texArr[0],
      0,
    )

    var depthRbo = 0
    if (withDepth) {
      val rboArr = IntArray(1)
      GLES30.glGenRenderbuffers(1, rboArr, 0)
      depthRbo = rboArr[0]
      GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, depthRbo)
      GLES30.glRenderbufferStorage(
        GLES30.GL_RENDERBUFFER,
        GLES30.GL_DEPTH_COMPONENT24,
        width,
        height,
      )
      GLES30.glFramebufferRenderbuffer(
        GLES30.GL_FRAMEBUFFER,
        GLES30.GL_DEPTH_ATTACHMENT,
        GLES30.GL_RENDERBUFFER,
        depthRbo,
      )
    }

    val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0)

    if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
      if (depthRbo != 0) GLES30.glDeleteRenderbuffers(1, intArrayOf(depthRbo), 0)
      GLES30.glDeleteTextures(1, texArr, 0)
      GLES30.glDeleteFramebuffers(1, fboArr, 0)
      return null
    }
    return GlFramebuffer(width, height, fboArr[0], texArr[0], depthRbo, isHdr)
  }
}
