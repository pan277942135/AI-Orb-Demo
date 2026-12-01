package com.example.waterworld.transition

import org.json.JSONArray
import org.json.JSONObject

/** Identity for off-screen T=0 resources; it deliberately has no presented-frame identifier. */
internal data class TransitionPrewarmIdentity(
    val prewarmId: String,
    val sceneGeneration: Long,
    val glContextGeneration: Long,
    val resourceVersion: String,
    val bindingFingerprint: String,
    val sourceContractSha256: String,
    val assetFingerprintSha256: String,
    val snapshotFingerprint: String,
    val canvasSize: Int,
    val sphereCenterPx: List<Float>,
    val sphereRadiusPx: Float,
) {
    init {
        require(prewarmId.isNotBlank())
        require(sceneGeneration >= 0L && glContextGeneration >= 0L)
        require(bindingFingerprint.isNotBlank() && sourceContractSha256.isNotBlank())
        require(assetFingerprintSha256.matches(Regex("[0-9a-f]{64}")))
        require(snapshotFingerprint.isNotBlank() && canvasSize > 0)
        require(sphereCenterPx.size == 2 && sphereCenterPx.all(Float::isFinite))
        require(sphereRadiusPx.isFinite() && sphereRadiusPx > 0f)
    }

    fun matches(snapshot: TransitionSceneSnapshot): Boolean =
        sceneGeneration == snapshot.sceneGeneration &&
            glContextGeneration == snapshot.glContextGeneration &&
            resourceVersion == snapshot.resourceVersion &&
            bindingFingerprint == snapshot.bindingFingerprint &&
            snapshotFingerprint == snapshot.snapshotFingerprint &&
            canvasSize == snapshot.canvasSize &&
            sphereCenterPx == snapshot.sphereCenterPx &&
            sphereRadiusPx == snapshot.sphereRadiusPx

    fun matches(snapshot: TransitionSceneSnapshot, assetFingerprintSha256: String): Boolean =
        matches(snapshot) && this.assetFingerprintSha256 == assetFingerprintSha256

    fun toJson(): JSONObject = JSONObject()
        .put("prewarmId", prewarmId)
        .put("sceneGeneration", sceneGeneration)
        .put("glContextGeneration", glContextGeneration)
        .put("resourceVersion", resourceVersion)
        .put("bindingFingerprint", bindingFingerprint)
        .put("sourceContractSha256", sourceContractSha256)
        .put("assetFingerprintSha256", assetFingerprintSha256)
        .put("snapshotFingerprint", snapshotFingerprint)
        .put("canvasSize", canvasSize)
        .put("sphereCenterPx", JSONArray(sphereCenterPx))
        .put("sphereRadiusPx", sphereRadiusPx.toDouble())
        .put("presentedFrameId", JSONObject.NULL)

    companion object {
        fun from(
            snapshot: TransitionSceneSnapshot,
            prewarmId: String,
            sourceContractSha256: String,
            assetFingerprintSha256: String = "0".repeat(64),
        ): TransitionPrewarmIdentity {
            require(snapshot.presentedFrameId == null) {
                "PREWARM_IDENTITY_MUST_NOT_CLAIM_A_PRESENTED_FRAME"
            }
            return TransitionPrewarmIdentity(
                prewarmId = prewarmId,
                sceneGeneration = snapshot.sceneGeneration,
                glContextGeneration = snapshot.glContextGeneration,
                resourceVersion = snapshot.resourceVersion,
                bindingFingerprint = snapshot.bindingFingerprint,
                sourceContractSha256 = sourceContractSha256,
                assetFingerprintSha256 = assetFingerprintSha256,
                snapshotFingerprint = snapshot.snapshotFingerprint,
                canvasSize = snapshot.canvasSize,
                sphereCenterPx = snapshot.sphereCenterPx,
                sphereRadiusPx = snapshot.sphereRadiusPx,
            )
        }
    }
}
