package com.example.orb.v3

import org.json.JSONObject

/** Structured failure for manifest, asset, decode, upload and generation diagnostics. */
class OrbV3AssetFailure(
  val stage: String,
  val errorCode: String,
  val assetPath: String? = null,
  val sliceIndex: Int? = null,
  val expectedValue: String? = null,
  val actualValue: String? = null,
  val retryable: Boolean = false,
  cause: Throwable? = null,
  val generation: Long? = null,
  val timestampEpochMs: Long = System.currentTimeMillis(),
) : IllegalArgumentException(
  buildString {
    append(errorCode)
    assetPath?.let { append(":path=").append(it) }
    sliceIndex?.let { append(":slice=").append(it) }
    expectedValue?.let { append(":expected=").append(it) }
    actualValue?.let { append(":actual=").append(it) }
  },
  cause,
) {
  fun withGeneration(value: Long): OrbV3AssetFailure = OrbV3AssetFailure(
    stage = stage,
    errorCode = errorCode,
    assetPath = assetPath,
    sliceIndex = sliceIndex,
    expectedValue = expectedValue,
    actualValue = actualValue,
    retryable = retryable,
    cause = cause,
    generation = value,
    timestampEpochMs = timestampEpochMs,
  )

  fun toJson(): JSONObject = JSONObject()
    .put("stage", stage)
    .put("errorCode", errorCode)
    .put("assetPath", assetPath ?: JSONObject.NULL)
    .put("sliceIndex", sliceIndex ?: JSONObject.NULL)
    .put("expectedValue", expectedValue ?: JSONObject.NULL)
    .put("actualValue", actualValue ?: JSONObject.NULL)
    .put("retryable", retryable)
    .put("cause", cause?.let { "${it.javaClass.name}: ${it.message.orEmpty()}" } ?: JSONObject.NULL)
    .put("generation", generation ?: JSONObject.NULL)
    .put("timestampEpochMs", timestampEpochMs)
}
