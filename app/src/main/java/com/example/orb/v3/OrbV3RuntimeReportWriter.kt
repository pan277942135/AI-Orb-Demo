package com.example.orb.v3

import android.opengl.GLES30
import android.os.Build
import android.os.Debug
import com.example.BuildConfig
import java.io.File
import org.json.JSONObject

/** Writes persistent app-private diagnostics alongside the staged Water World scene. */
internal object OrbV3RuntimeReportWriter {
  fun writeDecode(
    directory: File?,
    manifest: OrbV3AssetManifest?,
    elapsedMs: Double,
    failure: Throwable?,
    generation: Long,
    attempt: Int = 0,
  ) {
    write(directory, "core_volume_decode_report.json", base()
      .put("stage", "WEBP_DECODE")
      .put("assetGeneration", generation)
      .put("expectedSliceCount", 32)
      .put("decodedSliceCount", if (failure == null) 32 else 0)
      .put("expectedMapCount", 3)
      .put("decodedMapCount", if (failure == null) 3 else 0)
      .put("expectedWebpCount", 35)
      .put("failedCount", if (failure == null) 0 else 1)
      .put("attempt", attempt)
      .put("retryable", (failure as? OrbV3AssetFailure)?.retryable ?: false)
      .put("totalDiskBytes", manifest?.totalDiskBytes ?: JSONObject.NULL)
      .put("totalGpuBytes", manifest?.totalGpuMemoryBytes ?: JSONObject.NULL)
      .put("elapsedMs", elapsedMs)
      .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
      .put("status", if (failure == null) "PASS" else "FAILED")
      .put("error", failureJson(failure)))
  }

  fun writeUpload(
    directory: File?,
    telemetry: OrbVolumeTelemetry,
    contextGeneration: Long,
    assetGeneration: Long,
    failure: Throwable?,
  ) {
    write(directory, "core_volume_upload_report.json", base()
      .put("stage", "GL_TEXTURE_UPLOAD")
      .put("assetGeneration", assetGeneration)
      .put("glContextGeneration", contextGeneration)
      .put("volumeTarget", "GL_TEXTURE_3D")
      .put("volumeDimensions", telemetry.dimensionsLabel)
      .put("volumeSliceCount", telemetry.volumeDepth)
      .put("mapCount", 3)
      .put("textureHandleCount", if (telemetry.isLoaded) 4 else 0)
      .put("uploadAttemptCount", telemetry.uploadAttemptCount)
      .put("gpuMemoryBytes", telemetry.gpuMemoryBytes)
      .put("decodeTimeMs", telemetry.decodeTimeMs)
      .put("uploadTimeMs", telemetry.uploadTimeMs)
      .put("glError", "0x${telemetry.lastGlError.toString(16)}")
      .put("uploadGlStatus", telemetry.uploadGlStatus)
      .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
      .put("status", if (failure == null && telemetry.isLoaded && telemetry.uploadGlError == GLES30.GL_NO_ERROR) "PASS" else "FAILED")
      .put("error", failureJson(failure)))
  }

  fun writeContextLost(directory: File?, contextGeneration: Long, assetGeneration: Long) {
    write(directory, "core_volume_upload_report.json", base(gl = true)
      .put("stage", "GL_CONTEXT_LOST")
      .put("assetGeneration", assetGeneration)
      .put("glContextGeneration", contextGeneration)
      .put("glVendor", "CONTEXT_LOST")
      .put("glRenderer", "CONTEXT_LOST")
      .put("status", "CONTEXT_LOST")
      .put("error", JSONObject()
        .put("stage", "GL_CONTEXT")
        .put("errorCode", "CORE_VOLUME_CONTEXT_LOST")
        .put("retryable", true)
        .put("timestampEpochMs", System.currentTimeMillis())))
  }

  private fun base(gl: Boolean = false): JSONObject = JSONObject()
    .put("schemaVersion", 1)
    .put("buildRevision", BuildConfig.BUILD_REVISION)
    .put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
    .put("apiLevel", Build.VERSION.SDK_INT)
    .put("glVendor", if (gl) GLES30.glGetString(GLES30.GL_VENDOR) ?: "UNKNOWN" else "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
    .put("glRenderer", if (gl) GLES30.glGetString(GLES30.GL_RENDERER) ?: "UNKNOWN" else "NOT_AVAILABLE_BEFORE_GL_CONTEXT")
    .put("timestampEpochMs", System.currentTimeMillis())

  private fun failureJson(failure: Throwable?): Any = when (failure) {
    null -> JSONObject.NULL
    is OrbV3AssetFailure -> failure.toJson()
    else -> JSONObject()
      .put("stage", "RUNTIME")
      .put("errorCode", "CORE_VOLUME_GPU_UPLOAD_FAILED")
      .put("retryable", false)
      .put("cause", "${failure.javaClass.name}: ${failure.message.orEmpty()}")
      .put("timestampEpochMs", System.currentTimeMillis())
  }

  private fun write(directory: File?, name: String, json: JSONObject) {
    if (directory == null) return
    runCatching {
      check(directory.isDirectory || directory.mkdirs())
      val report = File(directory, name)
      val next = json.toString(2) + "\n"
      if (report.isFile && report.readText() != next) {
        val history = File(directory, "diagnostic_history")
        check(history.isDirectory || history.mkdirs())
        var archived = File(history, "${report.nameWithoutExtension}_${System.currentTimeMillis()}.json")
        while (archived.exists()) archived = File(history, "${report.nameWithoutExtension}_${System.currentTimeMillis()}_${System.nanoTime()}.json")
        report.copyTo(archived)
      }
      report.writeText(next)
    }
  }
}
