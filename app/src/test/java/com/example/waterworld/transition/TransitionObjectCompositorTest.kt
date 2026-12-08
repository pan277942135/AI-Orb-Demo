package com.example.waterworld.transition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitionObjectCompositorTest {
    private val environment = TransitionCompositeColor(0.02f, 0.03f, 0.08f, 1f)

    private fun layer(
        id: String,
        order: Int,
        color: TransitionCompositeColor,
        progress: Float,
        seed: Long,
    ) = TransitionCompositeLayer(
        sourceObjectId = id,
        renderOrder = order,
        depth = if (id == "front") 0.2f else 0.7f,
        depthTest = true,
        depthWrite = true,
        blendMode = TransitionCompositeBlend.OPAQUE_COVERAGE,
        premultipliedColor = color,
        sourceCoverage = 255,
        dissolveProgress = progress,
        deterministicSeed = seed,
    )

    @Test
    fun frontDissolveRevealsBackObjectBeforeEnvironment() {
        val back = layer("back", 1, TransitionCompositeColor(0.05f, 0.8f, 0.12f, 1f), 0f, 9L)
        val front = layer("front", 2, TransitionCompositeColor(0.9f, 0.08f, 0.04f, 1f), 0f, 13L)
        val visible = TransitionObjectCompositor.compositePixel(environment, listOf(back, front), 4, 7)
        assertTrue(visible.red > visible.green)

        val partialPixels = (0 until 128).map { x ->
            TransitionObjectCompositor.compositePixel(
                environment,
                listOf(back, front.copy(dissolveProgress = 0.5f)),
                x,
                7,
            )
        }
        assertTrue(partialPixels.any { it.red > it.green })
        assertTrue(partialPixels.any { it.green > it.red })

        val revealed = TransitionObjectCompositor.compositePixel(
            environment,
            listOf(back, front.copy(dissolveProgress = 1f)),
            4,
            7,
        )
        assertTrue(revealed.green > revealed.red)
        assertEquals(0.8f, revealed.green, 0.002f)
    }

    @Test
    fun overlappingMasksAndEqualCoverageDoNotSelectAnOwner() {
        val first = byteArrayOf(0, 128.toByte(), 255.toByte())
        val second = byteArrayOf(0, 128.toByte(), 255.toByte())
        val result = TransitionObjectCompositor.validateIndependentCoverage(mapOf("A" to first, "B" to second))
        assertEquals(2, result.uniqueObjectIdCount)
        assertEquals(2, result.overlapPixelCount)
        assertEquals(2, result.maxOverlapLayersPerPixel)
        assertEquals(0, result.lostCoveragePixelCount)
    }

    @Test
    fun premultipliedAlphaAndCoverageEdgesRemainExplicit() {
        val source = TransitionCompositeLayer(
            sourceObjectId = "transparent-front",
            renderOrder = 1,
            depth = 0.2f,
            depthTest = true,
            depthWrite = false,
            blendMode = TransitionCompositeBlend.PREMULTIPLIED_ALPHA,
            premultipliedColor = TransitionCompositeColor(0.25f, 0f, 0f, 0.5f),
            sourceCoverage = 128,
            dissolveProgress = 0f,
            deterministicSeed = 3L,
        )
        val result = TransitionObjectCompositor.compositePixel(environment, listOf(source), 1, 1)
        assertTrue(result.red > environment.red)
        assertTrue(result.red < 0.25f)
        assertTrue(result.alpha <= 1f)
        val empty = TransitionObjectCompositor.compositePixel(
            environment,
            listOf(source.copy(sourceCoverage = 0)),
            1,
            1,
        )
        assertEquals(environment, empty)
    }

    @Test
    fun gpuStencilPrepassUsesContinuousDirectedFrontWithBoundedEdgeNoise() {
        assertTrue(OrbGlyphObjectDissolveRenderer.retainsStencilValue(1))
        assertFalse(OrbGlyphObjectDissolveRenderer.retainsStencilValue(0))

        val shader = OrbGlyphShaders.OBJECT_DISSOLVE_STENCIL_FRAGMENT
        assertTrue(shader.contains("dot(localUv - vec2(0.5), direction)"))
        assertTrue(shader.contains("float projectedFront"))
        // P0-1: the front is driven by the authored per-object curves sampled from the RG8 LUT,
        // not by a fixed inverse-smoothstep of the linear progress value.
        assertTrue(shader.contains("uniform sampler2D uCurveLut"))
        assertTrue(shader.contains("texture(uCurveLut, vec2(localT, uCurveRow)).rg"))
        assertTrue(shader.contains("float shapeRetention"))
        assertTrue(shader.contains("float releaseFront"))
        assertTrue(shader.contains("float front = releaseFront * (1.0 - residual)"))
        assertTrue(shader.contains("smoothstep(front - 0.010 + edgeNoise, front + 0.018 + edgeNoise, projectedFront)"))
        // The torn edge widens only as authored shape retention falls; it is never unbounded.
        assertTrue(shader.contains("mix(0.085, 0.004, clamp(shapeRetention, 0.0, 1.0))"))
        assertFalse(shader.contains("* 0.035"))
        val rendererPath = "app/src/main/java/com/example/waterworld/transition/OrbGlyphObjectDissolveRenderer.kt"
        val rendererSource = listOf(java.io.File("."), java.io.File(".."), java.io.File("/workspace/AI-Orb-Demo"))
            .map { java.io.File(it, rendererPath) }
            .firstOrNull { it.isFile }
            ?.readText()
            ?: error("Dissolve renderer source not found")
        assertTrue(rendererSource.contains("glStencilFunc(GLES30.GL_EQUAL, RETAINED_STENCIL_VALUE"))
        // The LUT is uploaded once during prewarm and bound per object row at draw time.
        assertTrue(rendererSource.contains("fun uploadCurveLut(lut: ObjectCurveLut)"))
        assertTrue(rendererSource.contains("GLES30.GL_RG8"))
        assertTrue(rendererSource.contains("shader.uniform(\"uCurveRow\")"))
        assertTrue(rendererSource.contains("OBJECT_CURVE_LUT_NOT_UPLOADED"))
    }
}
