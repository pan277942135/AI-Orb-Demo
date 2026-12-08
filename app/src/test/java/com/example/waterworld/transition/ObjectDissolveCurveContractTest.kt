package com.example.waterworld.transition

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * P0-1 contract tests: the 46 authored object curves must be parsed, validated, sampled on the CPU
 * and packed into the RG8 GPU LUT that the dissolve stencil shader consumes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ObjectDissolveCurveContractTest {

    private fun resources(): OrbGlyphVisualExecutionResources =
        OrbGlyphVisualExecutionResources.load(RuntimeEnvironment.getApplication().assets)

    @Test
    fun everyObjectExposesBothAuthoredCurvesWithValidKeys() {
        val resources = resources()
        assertEquals(46, resources.objectBehaviorById.size)
        resources.objectBehaviorById.forEach { (objectId, behavior) ->
            val retention = behavior.shapeRetentionCurve
            val release = behavior.particleReleaseCurve
            assertNotNull("$objectId shapeRetentionCurve", retention)
            assertNotNull("$objectId particleReleaseCurve", release)
            assertTrue("$objectId retention keys", retention.keyCount >= 2)
            assertTrue("$objectId release keys", release.keyCount >= 2)
            assertEquals("$objectId retention domain", 0f, retention.keyTime.first(), 0f)
            assertEquals("$objectId retention domain", 1f, retention.keyTime.last(), 0f)
            assertEquals("$objectId release domain", 0f, release.keyTime.first(), 0f)
            assertEquals("$objectId release domain", 1f, release.keyTime.last(), 0f)
            assertTrue("$objectId retention validated", retention.validate().isEmpty())
            assertTrue("$objectId release validated", release.validate().isEmpty())
            // The authored release curve must actually rise, otherwise the front would never travel.
            assertTrue("$objectId release monotonic", release.sample(1f) > release.sample(0f))
        }
    }

    @Test
    fun curvesAreContinuousAndBoundedToUnitInterval() {
        val resources = resources()
        resources.objectBehaviorById.values.forEach { behavior ->
            listOf(behavior.shapeRetentionCurve, behavior.particleReleaseCurve).forEach { curve ->
                var previous = curve.sample(0f)
                for (step in 1..256) {
                    val value = curve.sample(step / 256f)
                    assertTrue("${curve.curveId} bounded", value in 0f..1f)
                    // Authored curves may re-condense a residual silhouette (for example IB01 rises
                    // from 0.24 to 0.32), so the contract is bounded continuity, not strict monotonicity.
                    assertTrue(
                        "${curve.curveId} step ${kotlin.math.abs(value - previous)} at $step",
                        kotlin.math.abs(value - previous) <= 0.02f,
                    )
                    previous = value
                }
            }
        }
    }

    @Test
    fun inverseMapsAuthoredReleaseValuesBackOntoLocalTime() {
        val resources = resources()
        resources.objectBehaviorById.values.forEach { behavior ->
            val curve = behavior.particleReleaseCurve
            for (step in 0..32) {
                val t = step / 32f
                val value = curve.sample(t)
                val recovered = curve.inverse(value)
                // Inverse is only exact where the curve is strictly monotonic; allow the flat-plateau
                // tolerance of one LUT texel.
                assertTrue(
                    "${curve.curveId} inverse($value)=$recovered vs t=$t",
                    kotlin.math.abs(recovered - t) <= 0.02f,
                )
            }
        }
    }

    @Test
    fun gpuLutPacksOneRowPerObjectAndMatchesCpuSampling() {
        val resources = resources()
        val lut = resources.buildObjectCurveLut()
        assertEquals(46, lut.height)
        assertEquals(OrbGlyphVisualExecutionResources.CURVE_LUT_WIDTH, lut.width)
        assertEquals(lut.width * lut.height * 2, lut.rg8.size)
        assertEquals(46, lut.rowByObjectId.size)
        resources.objectBehaviorById.forEach { (objectId, behavior) ->
            val row = lut.rowByObjectId.getValue(objectId)
            assertEquals(row, resources.objectCurveRow(objectId))
            for (step in 0..16) {
                val t = step / 16f
                assertEquals(
                    "$objectId retention@$t",
                    behavior.shapeRetentionCurve.sample(t),
                    lut.retentionAt(row, t),
                    1f / 255f + 1e-3f,
                )
                assertEquals(
                    "$objectId release@$t",
                    behavior.particleReleaseCurve.sample(t),
                    lut.releaseAt(row, t),
                    1f / 255f + 1e-3f,
                )
            }
        }
    }

    @Test
    fun runtimeDissolveTracksCarryCurvesAndLutRows() {
        val resources = resources()
        resources.objectBehaviorById.forEach { (objectId, behavior) ->
            assertEquals(behavior.shapeRetentionCurve, resources.objectBehaviorById.getValue(objectId).shapeRetentionCurve)
            assertEquals(0f, behavior.localTimeAt(behavior.releaseStartMs), 0f)
            assertEquals(1f, behavior.localTimeAt(behavior.releaseEndMs), 0f)
            assertTrue(behavior.localTimeAt(behavior.releaseStartMs - 500f) == 0f)
            assertTrue(behavior.localTimeAt(behavior.releaseEndMs + 500f) == 1f)
        }
        val dissolve = TransitionObjectDissolve(
            sourceObjectId = "sphere_back",
            sourceGroupId = "orb_core:sphere_back",
            sourceMaskId = "sphere_back",
            sourceSegmentId = null,
            objectIndex = 0,
            renderOrder = 0,
            depthTest = true,
            depthWrite = true,
            blendMode = "OPAQUE",
            releaseStartMs = 224f,
            dissolveDurationMs = 100f,
            residualVisibility = 0f,
            shapeRetentionCurve = resources.objectBehaviorById.getValue("sphere_back").shapeRetentionCurve,
            particleReleaseCurve = resources.objectBehaviorById.getValue("sphere_back").particleReleaseCurve,
            curveRow = resources.objectCurveRow("sphere_back"),
        )
        assertTrue(dissolve.hasAuthoredCurves)
        assertEquals(1f, dissolve.shapeRetentionAt(0f), 0f)
        assertEquals(0f, dissolve.particleReleaseAt(0f), 0.01f)
        assertEquals(1f, dissolve.particleReleaseAt(1f), 0.01f)
    }

    @Test
    fun malformedCurvesAreRejectedWithStableCodes() {
        val nonMonotonic = JSONObject(
            """{"keys":[[0,1],[0.5,0.8],[0.4,0.6],[1,0.2]],"interpolation":"SMOOTHSTEP"}""",
        )
        val error = runCatching { AuthoredCurve.parse("bad:time", nonMonotonic) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message.orEmpty().contains("OBJECT_CURVE_INVALID"))

        val outOfRange = JSONObject("""{"keys":[[0,1],[1,1.4]],"interpolation":"LINEAR"}""")
        val rangeError = runCatching { AuthoredCurve.parse("bad:value", outOfRange) }.exceptionOrNull()
        assertNotNull(rangeError)
        assertTrue(rangeError!!.message.orEmpty().contains("VALUE_OUT_OF_RANGE"))

        val unsupported = JSONObject("""{"keys":[[0,0],[1,1]],"interpolation":"HERMITE"}""")
        val interpolationError = runCatching { AuthoredCurve.parse("bad:interp", unsupported) }.exceptionOrNull()
        assertNotNull(interpolationError)
        assertTrue(interpolationError!!.message.orEmpty().contains("OBJECT_CURVE_INTERPOLATION_UNSUPPORTED"))

        val singleKey = JSONObject("""{"keys":[[0,0]],"interpolation":"LINEAR"}""")
        assertTrue(runCatching { AuthoredCurve.parse("bad:count", singleKey) }.isFailure)
    }

    @Test
    fun curveInterpolationsDifferAndStayWithinAuthoredKeys() {
        val linear = AuthoredCurve.parse(
            "linear", JSONObject("""{"keys":[[0,0],[1,1]],"interpolation":"LINEAR"}"""),
        )
        val smooth = AuthoredCurve.parse(
            "smooth", JSONObject("""{"keys":[[0,0],[1,1]],"interpolation":"SMOOTHSTEP"}"""),
        )
        val cubic = AuthoredCurve.parse(
            "cubic", JSONObject("""{"keys":[[0,0],[1,1]],"interpolation":"CUBIC_EASE"}"""),
        )
        assertEquals(0.5f, linear.sample(0.5f), 1e-6f)
        assertEquals(0.5f, smooth.sample(0.5f), 1e-6f)
        assertEquals(0.5f, cubic.sample(0.5f), 1e-6f)
        assertTrue(smooth.sample(0.25f) < linear.sample(0.25f))
        assertTrue(cubic.sample(0.25f) < smooth.sample(0.25f))
        assertEquals(0f, linear.sample(-1f), 0f)
        assertEquals(1f, linear.sample(2f), 0f)
    }

    @Test
    fun lutEncodingIsDeterministicAndClamped() {
        assertEquals(0.toByte(), AuthoredCurve.encodeUnorm8(0f))
        assertEquals(255.toByte(), AuthoredCurve.encodeUnorm8(1f))
        assertEquals(0.toByte(), AuthoredCurve.encodeUnorm8(-5f))
        assertEquals(255.toByte(), AuthoredCurve.encodeUnorm8(5f))
        val resources = resources()
        val first = resources.buildObjectCurveLut().rg8
        val second = resources.buildObjectCurveLut().rg8
        assertTrue(first.contentEquals(second))
        assertFalse(first.all { it == 0.toByte() })
    }
}
