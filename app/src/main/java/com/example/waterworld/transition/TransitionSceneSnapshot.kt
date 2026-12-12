package com.example.waterworld.transition

import com.example.waterworld.TransitionMaskBindingKey
import com.example.waterworld.WaterWorldDynamicFrameSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.IdentityHashMap

/** Immutable identity for the exact T=0 scene rendered before transition source capture starts. */
internal data class TransitionSceneSnapshot(
    val transitionId: String,
    val sceneGeneration: Long,
    val glContextGeneration: Long,
    val resourceVersion: String,
    val bindingFingerprint: String,
    val snapshotFingerprint: String,
    /** Null only while T=0 is being prewarmed before it has been shown to the user. */
    val presentedFrameId: Long?,
    val frame: WaterWorldDynamicFrameSnapshot,
    val bindingTransforms: Map<String, List<Float>>,
    val sphereCenterPx: List<Float>,
    val sphereRadiusPx: Float,
    val canvasSize: Int,
    val presentViewport: Map<String, Any>? = null,
) {
    init {
        require(transitionId.isNotBlank())
        require(frame.staticReferenceMode && frame.globalTimeSeconds == 0.0)
        require(presentedFrameId == null || presentedFrameId > 0L)
        require(bindingTransforms.size == 56)
        require(sphereCenterPx.size == 2 && sphereRadiusPx > 0f && canvasSize > 0)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("transitionId", transitionId)
        .put("sceneGeneration", sceneGeneration)
        .put("glContextGeneration", glContextGeneration)
        .put("resourceVersion", resourceVersion)
        .put("bindingFingerprint", bindingFingerprint)
        .put("snapshotFingerprint", snapshotFingerprint)
        .put("presentedFrameId", presentedFrameId ?: JSONObject.NULL)
        .put("timeSeconds", frame.globalTimeSeconds)
        .put("staticReferenceMode", frame.staticReferenceMode)
        .put("frameId", frame.frameId)
        .put("sphereCenterPx", floatArrayJson(sphereCenterPx))
        .put("sphereRadiusPx", sphereRadiusPx.toDouble())
        .put("canvasSize", canvasSize)
        .put("presentViewport", presentViewport?.let { viewport ->
            JSONObject().also { json -> viewport.forEach { (key, value) -> json.put(key, value) } }
        } ?: JSONObject.NULL)
        .put("drawBindings", JSONArray().also { rows ->
            bindingTransforms.toSortedMap().forEach { (id, matrix) ->
                rows.put(JSONObject().put("objectId", id).put("modelMatrix", floatArrayJson(matrix)))
            }
        })
        .put("fishMotionStateCount", frame.fishStates.size)
        .put("fishMotionStates", fishMotionStatesJson())
        .put("motion", frame.toTimelineJson())
        .put("elements", frame.toElementStatesJson())
        .put("dependencies", frame.toDependencyExecutionJson())

    private fun floatArrayJson(values: Iterable<Float>): JSONArray = JSONArray().also { array ->
        values.forEach { array.put(it.toDouble()) }
    }

    private fun fishMotionStatesJson(): JSONArray {
        val rows = JSONArray()
        frame.fishStates.values.sortedBy { it.id }.forEach { fish ->
            val row = JSONObject()
                .put("fishId", fish.id)
                .put("drawId", fish.drawId)
                .put("pivotPx", JSONArray().put(fish.pivotX.toDouble()).put(fish.pivotY.toDouble()))
                .put("offsetPx", JSONArray().put(fish.offsetX.toDouble())
                    .put(fish.offsetY.toDouble()).put(fish.offsetZ.toDouble()))
                .put("pitchRad", fish.pitchRad.toDouble())
                .put("facingScaleX", fish.facingScaleX.toDouble())
                .put("depthScale", fish.depthScale.toDouble())
                .put("tailPhaseRad", fish.tailPhaseRad.toDouble())
                .put("tailAmpPx", fish.tailAmpPx.toDouble())
                .put("finPhaseRad", fish.finPhaseRad.toDouble())
                .put("finAmpPx", fish.finAmpPx.toDouble())
                .put("pathProgress", fish.pathProgress.toDouble())
            val bindings = JSONArray()
            bindingTransforms.toSortedMap().forEach { (bindingId, matrix) ->
                if (bindingId == fish.id || bindingId.contains(fish.id) ||
                    bindingId == fish.drawId || bindingId.contains(fish.drawId)
                ) {
                    val modelMatrix = JSONArray()
                    matrix.forEach { modelMatrix.put(it.toDouble()) }
                    bindings.put(JSONObject().put("objectId", bindingId).put("modelMatrix", modelMatrix))
                }
            }
            row.put("drawBindings", bindings)
            rows.put(row)
        }
        return rows
    }

    companion object {
        const val RESOURCE_VERSION = "water-world-v2-1"

        fun bindingFingerprint(bindings: List<TransitionMaskBindingKey>): String = sha256(
            bindings.sortedBy { it.objectId }.joinToString("\n") { binding ->
                listOf(
                    binding.objectId,
                    binding.passId.wireId,
                    binding.materialName,
                    binding.shaderProgram.name,
                    binding.meshPath,
                    binding.texturePath.orEmpty(),
                    binding.textureSha256.orEmpty(),
                    binding.modelMatrix.joinToString(","),
                    binding.alphaCutoff,
                    binding.sphereClip,
                    binding.hypothesisStatus,
                    binding.sourceColor.joinToString(","),
                    binding.depthTest,
                    binding.depthWrite,
                    binding.blendMode,
                ).joinToString("|")
            }
        )

        fun create(
            transitionId: String,
            sceneGeneration: Long,
            glContextGeneration: Long,
            presentedFrameId: Long?,
            frame: WaterWorldDynamicFrameSnapshot,
            bindings: List<TransitionMaskBindingKey>,
            sphereCenterPx: FloatArray,
            sphereRadiusPx: Float,
            canvasSize: Int,
            presentViewport: Map<String, Any>? = null,
        ): TransitionSceneSnapshot {
            require(bindings.size == 56 && bindings.map { it.objectId }.distinct().size == 56)
            require(sphereCenterPx.size == 2)
            val bindingHash = bindingFingerprint(bindings)
            val transforms = bindings.associate { it.objectId to it.modelMatrix.toList() }
            // Frame serials identify presentations, while the fingerprint describes T=0 scene content.
            val canonicalFrame = frame.copy(frameId = 0L)
            val canonical = canonicalValue(canonicalFrame) + "|$bindingHash|" + transforms.toSortedMap().entries.joinToString {
                "${it.key}:${it.value.joinToString(",")}"
            } + "|${sphereCenterPx.joinToString(",")}|$sphereRadiusPx|$canvasSize|$RESOURCE_VERSION"
            return TransitionSceneSnapshot(
                transitionId = transitionId,
                sceneGeneration = sceneGeneration,
                glContextGeneration = glContextGeneration,
                resourceVersion = RESOURCE_VERSION,
                bindingFingerprint = bindingHash,
                snapshotFingerprint = sha256(canonical),
                presentedFrameId = presentedFrameId,
                frame = frame,
                bindingTransforms = transforms,
                sphereCenterPx = sphereCenterPx.toList(),
                sphereRadiusPx = sphereRadiusPx,
                canvasSize = canvasSize,
                presentViewport = presentViewport,
            )
        }

        private fun canonicalValue(value: Any?): String = canonicalValue(value, IdentityHashMap())

        private fun canonicalValue(value: Any?, seen: IdentityHashMap<Any, Boolean>): String {
            if (value == null) return "null"
            return when (value) {
                is String, is Number, is Boolean, is Char, is Enum<*> -> value.toString()
                is FloatArray -> value.joinToString(prefix = "[", postfix = "]")
                is DoubleArray -> value.joinToString(prefix = "[", postfix = "]")
                is IntArray -> value.joinToString(prefix = "[", postfix = "]")
                is LongArray -> value.joinToString(prefix = "[", postfix = "]")
                is BooleanArray -> value.joinToString(prefix = "[", postfix = "]")
                is Array<*> -> value.joinToString(prefix = "[", postfix = "]") { canonicalValue(it, seen) }
                is Map<*, *> -> value.entries.sortedBy { canonicalValue(it.key, seen) }
                    .joinToString(prefix = "{", postfix = "}") { "${canonicalValue(it.key, seen)}=${canonicalValue(it.value, seen)}" }
                is Iterable<*> -> value.joinToString(prefix = "[", postfix = "]") { canonicalValue(it, seen) }
                else -> {
                    if (seen.put(value, true) != null) return "<cycle:${value.javaClass.name}>"
                    try {
                        value.javaClass.declaredFields
                            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
                            .sortedBy { it.name }
                            .joinToString(prefix = "${value.javaClass.name}{", postfix = "}") { field ->
                                field.isAccessible = true
                                "${field.name}=${canonicalValue(field.get(value), seen)}"
                            }
                    } finally {
                        seen.remove(value)
                    }
                }
            }
        }

        private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
