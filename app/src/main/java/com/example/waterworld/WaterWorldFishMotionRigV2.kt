package com.example.waterworld

import org.json.JSONObject

/** Explicit 2.5D UV rig contract used by the production Transparent vertex shader. */
internal object WaterWorldFishMotionRigV2 {
    const val HEAD_ANCHOR_START_U = 0.82f
    const val TAIL_PEDUNCLE_CENTER_T = 0.48f
    const val PECTORAL_FIN_CENTER_U = 0.64f
    const val TAIL_FIN_EXTENT_T = 0.22f
    const val BODY_PRIMARY_AMPLITUDE_RATIO = 0.15f
    const val BODY_SECONDARY_AMPLITUDE_RATIO = 0.07f

    fun toJson(): JSONObject = JSONObject()
        .put("rig", "FishMotionRigV2_UV_WEIGHTED_2_5D")
        .put("headAnchorStartU", HEAD_ANCHOR_START_U)
        .put("bodyCenterline", "CONTINUOUS_UV_WEIGHTED_SPINE_WAVE")
        .put("tailPeduncleCenterT", TAIL_PEDUNCLE_CENTER_T)
        .put("tailFinExtentT", TAIL_FIN_EXTENT_T)
        .put("pectoralFinCenterU", PECTORAL_FIN_CENTER_U)
        .put("bodyWavePrimaryRatio", BODY_PRIMARY_AMPLITUDE_RATIO)
        .put("bodyWaveSecondaryRatio", BODY_SECONDARY_AMPLITUDE_RATIO)
        .put("meshSpace", "AUTHORED_UV_2_5D; NOT A FULL 3D SKELETON")
}
