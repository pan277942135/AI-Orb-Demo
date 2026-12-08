package com.example.waterworld.transition

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Authored per-object dissolve curve from `OBJECT_BEHAVIOR.json`.
 *
 * Two curves are authored for every one of the 46 production objects:
 * `shapeRetentionCurve` (how much of the original silhouette is still held) and
 * `particleReleaseCurve` (how far the liquid release front has travelled).
 *
 * Both are normalized to `x in [0,1]` (object-local time) and `y in [0,1]`.
 * The curves are validated once at load time and then consumed twice:
 *  - on the CPU to derive per-particle release times (`timeAtDissolveFront`),
 *  - on the GPU as a 256x46 RG8 lookup texture sampled by the dissolve stencil shader.
 */
internal class AuthoredCurve private constructor(
    val curveId: String,
    val keyTime: FloatArray,
    val keyValue: FloatArray,
    val interpolation: Interpolation,
    val releaseStyle: String?,
) {
    enum class Interpolation { LINEAR, SMOOTHSTEP, CUBIC_EASE }

    val keyCount: Int get() = keyTime.size

    fun sample(normalizedT: Float): Float {
        val t = normalizedT.coerceIn(0f, 1f)
        if (t <= keyTime.first()) return keyValue.first()
        if (t >= keyTime.last()) return keyValue.last()
        var upper = 1
        while (upper < keyTime.size && keyTime[upper] < t) upper++
        val lower = upper - 1
        val span = (keyTime[upper] - keyTime[lower]).coerceAtLeast(1e-6f)
        val local = ((t - keyTime[lower]) / span).coerceIn(0f, 1f)
        val shaped = shape(local)
        return keyValue[lower] + (keyValue[upper] - keyValue[lower]) * shaped
    }

    /** Inverse mapping used to place a particle's release time on the authored curve. */
    fun inverse(value: Float): Float {
        val target = value.coerceIn(0f, 1f)
        val increasing = keyValue.last() >= keyValue.first()
        if (increasing) {
            if (target <= keyValue.first()) return keyTime.first()
            if (target >= keyValue.last()) return keyTime.last()
        } else {
            if (target >= keyValue.first()) return keyTime.first()
            if (target <= keyValue.last()) return keyTime.last()
        }
        var upper = 1
        while (upper < keyValue.size) {
            val previous = keyValue[upper - 1]
            val current = keyValue[upper]
            val straddles = if (increasing) target <= current && target >= previous else target >= current && target <= previous
            if (straddles) break
            upper++
        }
        if (upper >= keyValue.size) return keyTime.last()
        val lower = upper - 1
        val valueSpan = keyValue[upper] - keyValue[lower]
        if (abs(valueSpan) < 1e-6f) return keyTime[lower]
        val fraction = ((target - keyValue[lower]) / valueSpan).coerceIn(0f, 1f)
        // Undo the interpolation shaping so the inverse is exact for non-linear curves as well.
        val local = inverseShape(fraction)
        return keyTime[lower] + (keyTime[upper] - keyTime[lower]) * local
    }

    private fun shape(local: Float): Float = when (interpolation) {
        Interpolation.LINEAR -> local
        Interpolation.SMOOTHSTEP -> local * local * (3f - 2f * local)
        Interpolation.CUBIC_EASE -> local * local * local * (local * (local * 6f - 15f) + 10f)
    }

    private fun inverseShape(value: Float): Float {
        if (interpolation == Interpolation.LINEAR) return value.coerceIn(0f, 1f)
        var low = 0f
        var high = 1f
        repeat(24) {
            val mid = (low + high) * 0.5f
            if (shape(mid) < value) low = mid else high = mid
        }
        return (low + high) * 0.5f
    }

    fun sampleLut(sampleCount: Int): FloatArray =
        FloatArray(sampleCount) { index -> sample(index.toFloat() / (sampleCount - 1).coerceAtLeast(1)) }

    /** Structural self-check used by the production validator and JVM contract tests. */
    fun validate(): List<String> {
        val problems = ArrayList<String>(4)
        if (keyCount < 2) problems += "KEY_COUNT_LT_2"
        if (keyTime.size != keyValue.size) problems += "KEY_LENGTH_MISMATCH"
        for (index in keyTime.indices) {
            val t = keyTime[index]
            val v = keyValue[index]
            if (!t.isFinite() || t < 0f || t > 1f) problems += "TIME_OUT_OF_RANGE@$index"
            if (!v.isFinite() || v < 0f || v > 1f) problems += "VALUE_OUT_OF_RANGE@$index"
            if (index > 0 && t <= keyTime[index - 1]) problems += "TIME_NOT_MONOTONIC@$index"
        }
        return problems
    }

    override fun toString(): String =
        "AuthoredCurve($curveId, keys=$keyCount, interpolation=$interpolation)"

    companion object {
        private val SUPPORTED_INTERPOLATIONS = Interpolation.entries.map { it.name }.toSet()

        fun parse(curveId: String, json: JSONObject): AuthoredCurve {
            val keys = json.getJSONArray("keys")
            require(keys.length() >= 2) { "OBJECT_CURVE_KEY_COUNT:$curveId:${keys.length()}" }
            val times = FloatArray(keys.length())
            val values = FloatArray(keys.length())
            for (index in 0 until keys.length()) {
                val pair = keys.getJSONArray(index)
                require(pair.length() == 2) { "OBJECT_CURVE_KEY_ARITY:$curveId:$index" }
                times[index] = pair.getDouble(0).toFloat()
                values[index] = pair.getDouble(1).toFloat()
            }
            val interpolationName = json.optString("interpolation", "LINEAR").uppercase()
            require(interpolationName in SUPPORTED_INTERPOLATIONS) {
                "OBJECT_CURVE_INTERPOLATION_UNSUPPORTED:$curveId:$interpolationName"
            }
            val curve = AuthoredCurve(
                curveId = curveId,
                keyTime = times,
                keyValue = values,
                interpolation = Interpolation.valueOf(interpolationName),
                releaseStyle = json.optString("releaseStyle").takeIf { it.isNotBlank() },
            )
            val problems = curve.validate()
            require(problems.isEmpty()) { "OBJECT_CURVE_INVALID:$curveId:${problems.joinToString(",")}" }
            require(times.first() == 0f && times.last() == 1f) { "OBJECT_CURVE_TIME_DOMAIN:$curveId" }
            return curve
        }

        /** Deterministic RG8 LUT row used by the GPU dissolve path. */
        fun packLutRow(shapeRetention: AuthoredCurve, particleRelease: AuthoredCurve, width: Int): ByteArray {
            val retention = shapeRetention.sampleLut(width)
            val release = particleRelease.sampleLut(width)
            val row = ByteArray(width * 2)
            for (index in 0 until width) {
                row[index * 2] = encodeUnorm8(retention[index])
                row[index * 2 + 1] = encodeUnorm8(release[index])
            }
            return row
        }

        fun encodeUnorm8(value: Float): Byte =
            (min(255f, max(0f, value.coerceIn(0f, 1f) * 255f + 0.5f))).toInt().toByte()
    }
}
