package com.example.orb.gl

import org.json.JSONObject
import java.security.MessageDigest

/** Immutable evidence that a production GLES program compiled, linked, and passed its admission checks. */
data class ShaderProgramReadinessReceipt(
  val programLabel: String,
  val vertexSourceSha256: String,
  val fragmentSourceSha256: String,
  val compileStatus: String,
  val linkStatus: String,
  val requiredUniformStatus: String,
  val textureUnitStatus: String,
  val glErrorStatus: String,
  val glContextGeneration: Long,
  val compileDurationMs: Double,
  val linkDurationMs: Double,
  val driverInfoLog: String,
  val glVendor: String,
  val glRenderer: String,
  val glVersion: String,
) {
  val isReady: Boolean
    get() = compileStatus == "PASS" && linkStatus == "PASS" &&
      requiredUniformStatus == "PASS" && textureUnitStatus == "PASS" &&
      glErrorStatus == "GL_NO_ERROR" && glContextGeneration > 0L

  fun toJson(): JSONObject = JSONObject()
    .put("programLabel", programLabel)
    .put("vertexSourceSha256", vertexSourceSha256)
    .put("fragmentSourceSha256", fragmentSourceSha256)
    .put("compileStatus", compileStatus)
    .put("linkStatus", linkStatus)
    .put("requiredUniformStatus", requiredUniformStatus)
    .put("textureUnitStatus", textureUnitStatus)
    .put("glErrorStatus", glErrorStatus)
    .put("glContextGeneration", glContextGeneration)
    .put("compileDurationMs", compileDurationMs)
    .put("linkDurationMs", linkDurationMs)
    .put("driverInfoLog", driverInfoLog)
    .put("glVendor", glVendor)
    .put("glRenderer", glRenderer)
    .put("glVersion", glVersion)
    .put("ready", isReady)

  companion object {
    fun sha256(text: String): String = MessageDigest.getInstance("SHA-256")
      .digest(text.toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it.toInt() and 0xff) }
  }
}
