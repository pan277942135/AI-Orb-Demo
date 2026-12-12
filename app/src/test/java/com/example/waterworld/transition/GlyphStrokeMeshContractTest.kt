package com.example.waterworld.transition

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
import kotlin.math.abs
import kotlin.math.hypot

/**
 * P0-3 / P0-4 contract tests: all 43 authored strokes become real dynamic meshes, short strokes are
 * expanded with controlled cubic geometry that preserves the authored endpoints, junctions are
 * resolved, and the formation order never retracts an already-formed stroke.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GlyphStrokeMeshContractTest {

    private fun resources(): OrbGlyphVisualExecutionResources =
        OrbGlyphVisualExecutionResources.load(RuntimeEnvironment.getApplication().assets)

    private fun meshSet(): OrbGlyphStrokeMeshBuilder.StrokeMeshSet {
        val resources = resources()
        return OrbGlyphStrokeMeshBuilder.build(
            resources.requireForCrucian(),
            resources.crucianStrokeFormationStartMs,
            resources.crucianStrokeFormationEndMs,
            resources.pathsById.values,
        )
    }

    @Test
    fun allFortyThreeAuthoredStrokesBecomeMeshes() {
        val resources = resources()
        val set = meshSet()
        assertEquals(43, set.meshCount)
        assertEquals(43, set.meshes.map { it.strokeId }.distinct().size)
        assertEquals((1..43).toSet(), set.meshes.map { it.formationOrder }.toSet())
        assertEquals(27, set.meshes.count { it.characterRegion == "LEFT_CHARACTER_鲫" })
        assertEquals(16, set.meshes.count { it.characterRegion == "RIGHT_CHARACTER_鱼" })
        set.meshes.forEach { mesh ->
            assertTrue("${mesh.strokeId} vertexCount", mesh.vertexCount >= 12)
            assertEquals(mesh.vertexCount * OrbGlyphStrokeMeshBuilder.FLOATS_PER_VERTEX, mesh.vertices.size)
            val ringCount = (mesh.vertexCount - 2) / OrbGlyphStrokeMeshBuilder.VERTICES_PER_RING
            assertEquals(2, mesh.vertexCount % OrbGlyphStrokeMeshBuilder.VERTICES_PER_RING)
            assertEquals(
                (ringCount - 1) * OrbGlyphStrokeMeshBuilder.TUBE_SIDES * 6 +
                    OrbGlyphStrokeMeshBuilder.TUBE_SIDES * 6,
                mesh.indexCount,
            )
            mesh.indices.forEach { index ->
                assertTrue("${mesh.strokeId} index $index", index >= 0 && index < mesh.vertexCount)
            }
            var triangle = 0
            while (triangle < mesh.indices.size) {
                val a = mesh.indices[triangle].toInt()
                val b = mesh.indices[triangle + 1].toInt()
                val c = mesh.indices[triangle + 2].toInt()
                assertTrue("${mesh.strokeId} degenerate triangle", a != b && b != c && a != c)
                triangle += 3
            }
            assertTrue("${mesh.strokeId} length", mesh.lengthPx > 0.5f)
            assertTrue("${mesh.strokeId} inside canvas", OrbGlyphStrokeMeshBuilder.strokeIsInsideCanvas(mesh))
        }
        assertTrue(set.totalVertices > 43 * 12)
        assertTrue(set.totalVertices < 65536)
        assertEquals(resources.crucianGlyphStrokes.size, set.meshCount)
    }

    @Test
    fun shortStrokesAreExpandedWithoutMovingTheAuthoredEndpoints() {
        val resources = resources()
        val set = meshSet()
        val shortStrokes = resources.requireForCrucian().filter { it.authoredCenterlinePointCount in 1..2 }
        assertEquals(10, shortStrokes.size)
        assertEquals(10, set.shortStrokeCount)
        shortStrokes.forEach { stroke ->
            val mesh = set.meshes.single { it.strokeId == stroke.id }
            assertTrue("${stroke.id} expanded", mesh.expandedShortStroke)
            val stride = OrbGlyphStrokeMeshBuilder.FLOATS_PER_VERTEX
            val startX = stroke.centerlineScenePx[0]
            val startY = stroke.centerlineScenePx[1]
            val endX = stroke.centerlineScenePx[stroke.centerlineScenePx.size - 2]
            val endY = stroke.centerlineScenePx[stroke.centerlineScenePx.size - 1]
            // The fourth circumference vertex points along depth and keeps the authored XY centerline.
            val ringCount = (mesh.vertexCount - 2) / OrbGlyphStrokeMeshBuilder.VERTICES_PER_RING
            val centerlineSide = OrbGlyphStrokeMeshBuilder.TUBE_SIDES / 4
            val first = centerlineSide * stride
            val last = ((ringCount - 1) * OrbGlyphStrokeMeshBuilder.VERTICES_PER_RING + centerlineSide) * stride
            assertEquals(startX, mesh.vertices[first], 0.6f)
            assertEquals(startY, mesh.vertices[first + 1], 0.6f)
            assertEquals(endX, mesh.vertices[last], 0.6f)
            assertEquals(endY, mesh.vertices[last + 1], 0.6f)
            assertEquals(
                "authored chord length",
                hypot(endX - startX, endY - startY),
                mesh.lengthPx,
                0.6f,
            )
        }
    }

    @Test
    fun shortStrokeExpansionPreservesBothAnchorsAndIsContinuous() {
        val expanded = OrbGlyphStrokeMeshBuilder.expandShortStroke(floatArrayOf(10f, 20f, 110f, 120f))
        assertEquals(26, expanded.size)
        assertEquals(10f, expanded[0], 1e-3f)
        assertEquals(20f, expanded[1], 1e-3f)
        assertEquals(110f, expanded[expanded.size - 2], 1e-3f)
        assertEquals(120f, expanded[expanded.size - 1], 1e-3f)
        // A collinear authored pair stays collinear: the expansion invents no curvature.
        for (index in 0 until expanded.size / 2) {
            val x = expanded[index * 2]
            val y = expanded[index * 2 + 1]
            assertEquals("collinear @$index", (x - 10f), (y - 20f), 1e-2f)
        }
        // Monotonic progression along the chord.
        var previous = -1f
        for (index in 0 until expanded.size / 2) {
            val x = expanded[index * 2]
            assertTrue("monotonic @$index", x > previous)
            previous = x
        }
    }

    @Test
    fun widthProfileIsResampledOneToOneWithTheCentreline() {
        val resources = resources()
        val set = meshSet()
        resources.requireForCrucian().forEach { stroke ->
            val mesh = set.meshes.single { it.strokeId == stroke.id }
            val sampleCount = (mesh.vertexCount - 2) / OrbGlyphStrokeMeshBuilder.VERTICES_PER_RING
            val widths = (0 until sampleCount).map {
                mesh.vertices[it * OrbGlyphStrokeMeshBuilder.VERTICES_PER_RING * OrbGlyphStrokeMeshBuilder.FLOATS_PER_VERTEX + 9]
            }
            assertTrue("${stroke.id} widths positive", widths.all { it > 0f })
            assertTrue("${stroke.id} width range", widths.max() - widths.min() > 0.2f)
            // The mesh must follow the authored width profile, not a constant brush.
            val authoredMax = stroke.widthProfilePx.max()
            assertEquals("${stroke.id} max width", authoredMax, widths.max(), authoredMax * 0.25f + 0.5f)
        }
    }

    @Test
    fun formationWindowsAreMonotonicAndFinishInsideTheAuthoredInterval() {
        val resources = resources()
        val set = meshSet()
        var previousEnd = -1f
        set.meshes.sortedBy { it.formationOrder }.forEach { mesh ->
            assertTrue("${mesh.strokeId} window", mesh.formationEndMs > mesh.formationStartMs)
            assertTrue("${mesh.strokeId} ordered", mesh.formationStartMs >= previousEnd - 1f)
            assertTrue("${mesh.strokeId} inside interval", mesh.formationStartMs >= resources.crucianStrokeFormationStartMs)
            assertTrue("${mesh.strokeId} inside interval", mesh.formationEndMs <= resources.crucianStrokeFormationEndMs + 0.01f)
            previousEnd = mesh.formationStartMs
        }
        // The last authored stroke must be complete before KF05 (2560 ms).
        assertEquals(2560f > set.meshes.maxOf { it.formationEndMs }, true)
    }

    @Test
    fun alreadyFormedStrokesNeverRetractAcrossTheTimeline() {
        val set = meshSet()
        var previousFormed = 0
        var previousVisible = 0
        var elapsed = 0f
        while (elapsed <= 3200f) {
            val formed = OrbGlyphStrokeMeshBuilder.formedCount(set.meshes, elapsed)
            assertTrue("formed count must not decrease at $elapsed", formed >= previousFormed)
            val visible = set.meshes.count { OrbGlyphStrokeMeshBuilder.revealProgress(it, elapsed) > 0f }
            assertTrue("visible count must not decrease at $elapsed", visible >= previousVisible)
            set.meshes.forEach { mesh ->
                if (elapsed >= mesh.formationEndMs) {
                    assertEquals("${mesh.strokeId} fully revealed at $elapsed", 1f,
                        OrbGlyphStrokeMeshBuilder.revealProgress(mesh, elapsed), 0f)
                }
            }
            previousFormed = formed
            previousVisible = visible
            elapsed += 40f
        }
        assertEquals(43, previousFormed)
        assertEquals(43, previousVisible)
        // KF04 must already show a meaningful number of formed segments.
        val formedAtKf04 = OrbGlyphStrokeMeshBuilder.formedCount(set.meshes, 1760f)
        assertTrue("KF04 formed=$formedAtKf04", formedAtKf04 in 8..43)
        assertEquals(0, OrbGlyphStrokeMeshBuilder.formedCount(set.meshes, 1200f))
    }

    @Test
    fun junctionsBetweenAuthoredStrokesAreResolvedGeometrically() {
        val set = meshSet()
        assertNotNull(set.connections)
        assertTrue("at least one junction expected", set.connections.isNotEmpty())
        assertTrue("authored water/cyan paths must contact stroke tubes", set.liquidContactCount >= 12)
        assertTrue("contacts must propagate through the authored stroke graph", set.flowConnectedStrokeCount >= 35)
        set.connections.forEach { connection ->
            assertTrue("gap ${connection.gapPx}", connection.gapPx <= 2.5f)
            assertTrue(connection.fromStrokeId != connection.toStrokeId)
        }
        set.meshes.forEach { mesh ->
            assertEquals(
                "${mesh.strokeId} retains every actual graph edge",
                set.connections.count { it.fromStrokeId == mesh.strokeId || it.toStrokeId == mesh.strokeId },
                mesh.connectionNodes.size,
            )
            if (mesh.liquidContact != null) {
                assertEquals(mesh.liquidContact.strokeT, mesh.revealOriginT, 0f)
            }
        }
        // Connection list must be de-duplicated per stroke pair.
        val pairs = set.connections.map { listOf(it.fromStrokeId, it.toStrokeId).sorted().joinToString("|") }
        assertEquals(pairs.size, pairs.distinct().size)
    }

    @Test
    fun meshCoverageMatchesTheAuthoredGlyphRegion() {
        val set = meshSet()
        val bounds = OrbGlyphStrokeMeshBuilder.coverageBounds(set.meshes)
        val canvas = OrbGlyphVisualExecutionResources.CANVAS_SIZE
        assertTrue("bounds min ${bounds[0]},${bounds[1]}", bounds[0] >= 0f && bounds[1] >= 0f)
        assertTrue("bounds max ${bounds[2]},${bounds[3]} vs $canvas", bounds[2] <= canvas && bounds[3] <= canvas)
        // The two characters occupy a wide horizontal band; the mesh must not collapse to a corner.
        assertTrue("coverage width ${bounds[2] - bounds[0]}", bounds[2] - bounds[0] > 300f)
        assertTrue("coverage height ${bounds[3] - bounds[1]}", bounds[3] - bounds[1] > 150f)
        assertTrue("total length ${OrbGlyphStrokeMeshBuilder.totalLengthPx(set.meshes)}",
            OrbGlyphStrokeMeshBuilder.totalLengthPx(set.meshes) > 1800f)
        assertTrue(OrbGlyphStrokeMeshBuilder.minimumStrokeLengthPx(set.meshes) > 1f)
    }

    @Test
    fun strokeVertexLayoutIsFullySpecified() {
        assertEquals(12, OrbGlyphStrokeMeshBuilder.FLOATS_PER_VERTEX)
        assertEquals(48, OrbGlyphStrokeMeshBuilder.STRIDE_BYTES)
        val attributes = OrbGlyphStrokeMeshRenderer.ATTRIBUTES
        assertEquals(7, attributes.size)
        var expectedOffset = 0
        attributes.forEachIndexed { index, attribute ->
            assertEquals(index, attribute.location)
            assertEquals(expectedOffset, attribute.offsetFloats)
            expectedOffset += attribute.size
        }
        assertEquals(12, expectedOffset)
        val shader = OrbGlyphShaders.STROKE_CRYSTAL_VERTEX
        attributes.forEach { assertTrue(shader.contains("layout(location = ${it.location})")) }
        // The crystal pass must sample all eight frozen material fields plus the environment.
        val fragment = OrbGlyphShaders.STROKE_CRYSTAL_FRAGMENT
        listOf(
            "uMaterialFillTex", "uMaterialSdfTex", "uMaterialHeightTex", "uMaterialNormalTex",
            "uMaterialBevelTex", "uDirectionalHighlightTex", "uGoldEdgeTex", "uVolumeGlowTex", "uEnvironmentTex",
        ).forEach { uniform ->
            assertTrue("missing $uniform", fragment.contains("uniform sampler2D $uniform"))
            assertTrue("unread $uniform", fragment.contains("texture($uniform"))
        }
        assertFalse(fragment.contains("uGlyphTex"))
    }

    @Test
    fun strokeRevealUsesAlongStrokeParameterNotAFullScreenFade() {
        val fragment = OrbGlyphShaders.STROKE_CRYSTAL_FRAGMENT
        assertTrue(fragment.contains("smoothstep(uStrokeProgress - 0.02, uStrokeProgress + 0.02, vAlongT)"))
        assertTrue(fragment.contains("if (revealEdge >= 0.999) discard"))
        // Real geometry implies a per-vertex side coordinate, not a texture pop-in.
        assertTrue(fragment.contains("float sideFace = 1.0 - smoothstep(0.86, 1.0, abs(vSide));"))
        assertTrue(fragment.contains("interior *= mix(0.68, 1.0, sideFace);"))
        assertFalse(fragment.contains("uStrokeProgressTex"))
    }

    @Test
    fun waterAndCyanContactsBecomePerStrokeRevealOrigins() {
        val set = meshSet()
        val contacted = set.meshes.filter { it.liquidContact != null }
        assertTrue("at least twelve authored strokes physically meet liquid tubes", contacted.size >= 12)
        contacted.forEach { mesh ->
            val contact = requireNotNull(mesh.liquidContact)
            assertTrue(contact.streamId.startsWith("WATER_MAIN_") || contact.streamId.startsWith("CYAN_WISP_"))
            assertTrue(contact.pathT in 0f..1f)
            assertTrue(contact.strokeT in 0f..1f)
            assertTrue(contact.distancePx >= 0f)
            assertTrue(contact.arrivalMs in 0f..OrbGlyphLiquidTimeline.KF06_MS)
            assertEquals(contact.strokeT, mesh.revealOriginT, 0f)
        }
        // Their endpoints continue through the authored join graph on the same controller clock.
        assertTrue(set.flowConnectedStrokeCount >= 35)
    }

    @Test
    fun actualPathFrontArrivalDelaysStrokeFormationUntilGeometricContact() {
        val stroke = VisualGlyphStroke(
            id = "late-contact-stroke",
            sourceCharacterRegion = "TEST",
            centerlineScenePx = floatArrayOf(0f, 0f, 100f, 0f),
            widthProfilePx = floatArrayOf(4f, 4f),
            formationOrder = 1,
            sourceGeometricPathId = "test-path",
            authoredCenterlinePointCount = 2,
            startAnchor = floatArrayOf(0f, 0f),
            endAnchor = floatArrayOf(100f, 0f),
        )
        val path = VisualEnergyPath(
            streamId = "WATER_MAIN_TEST",
            streamRole = "MAIN_WATER_LIGHT",
            entryAnchor = floatArrayOf(50f, -20f),
            exitAnchor = floatArrayOf(50f, 20f),
            targetAnchor = floatArrayOf(50f, 0f),
            centerlinePx = floatArrayOf(50f, -20f, 50f, 20f),
            widthProfilePx = floatArrayOf(2f, 2f),
            opacityProfile = floatArrayOf(1f, 1f),
            colorProfile = floatArrayOf(0.1f, 0.7f, 0.8f, 0.1f, 0.7f, 0.8f),
            depthOrder = 0,
            phaseVisibility = floatArrayOf(0f, 0f, 0.2f, 0.6f, 1f, 1f),
            releaseStartMs = 1600f,
            releaseEndMs = 1800f,
        )
        val set = OrbGlyphStrokeMeshBuilder.build(
            listOf(stroke), formationStartMs = 1000f, formationEndMs = 2000f, liquidPaths = listOf(path),
        )
        val mesh = set.meshes.single()
        val contact = requireNotNull(mesh.liquidContact)
        assertEquals(1700f, contact.arrivalMs, 0.01f)
        assertEquals("LIVE_PATH_FRONT_CONTACT", mesh.formationTimingSource)
        assertEquals(contact.arrivalMs, mesh.formationStartMs, 0.01f)
        assertTrue(mesh.formationEndMs <= 2000f)
    }

    @Test
    fun earliestLiquidArrivalSeedsConnectedStrokeSequenceWithoutLateOverlapReset() {
        val first = VisualGlyphStroke(
            id = "connected-first-stroke",
            sourceCharacterRegion = "TEST",
            centerlineScenePx = floatArrayOf(0f, 0f, 100f, 0f),
            widthProfilePx = floatArrayOf(4f, 4f),
            formationOrder = 1,
            sourceGeometricPathId = "test-first",
            authoredCenterlinePointCount = 2,
            startAnchor = floatArrayOf(0f, 0f),
            endAnchor = floatArrayOf(100f, 0f),
        )
        val second = VisualGlyphStroke(
            id = "connected-second-stroke",
            sourceCharacterRegion = "TEST",
            centerlineScenePx = floatArrayOf(100f, 0f, 200f, 0f),
            widthProfilePx = floatArrayOf(4f, 4f),
            formationOrder = 2,
            sourceGeometricPathId = "test-second",
            authoredCenterlinePointCount = 2,
            startAnchor = floatArrayOf(100f, 0f),
            endAnchor = floatArrayOf(200f, 0f),
        )
        fun path(streamId: String, x: Float, startMs: Float, endMs: Float) = VisualEnergyPath(
            streamId = streamId,
            streamRole = "MAIN_WATER_LIGHT",
            entryAnchor = floatArrayOf(x, -20f),
            exitAnchor = floatArrayOf(x, 20f),
            targetAnchor = floatArrayOf(x, 0f),
            centerlinePx = floatArrayOf(x, -20f, x, 20f),
            widthProfilePx = floatArrayOf(2f, 2f),
            opacityProfile = floatArrayOf(1f, 1f),
            colorProfile = floatArrayOf(0.1f, 0.7f, 0.8f, 0.1f, 0.7f, 0.8f),
            depthOrder = 0,
            phaseVisibility = floatArrayOf(0f, 0f, 0.2f, 0.6f, 1f, 1f),
            releaseStartMs = startMs,
            releaseEndMs = endMs,
        )
        val set = OrbGlyphStrokeMeshBuilder.build(
            listOf(first, second),
            formationStartMs = 1000f,
            formationEndMs = 2390f,
            liquidPaths = listOf(
                path("WATER_MAIN_LATE", 50f, 1800f, 2000f),
                path("WATER_MAIN_EARLY", 150f, 1100f, 1150f),
            ),
        )

        assertEquals(1125f, set.meshes[0].formationStartMs, 0.01f)
        assertEquals(1695f, set.meshes[1].formationStartMs, 0.01f)
        assertEquals("CONNECTED_COMPONENT_CONTACT", set.meshes[0].formationTimingSource)
        assertEquals("LIVE_PATH_FRONT_CONTACT", set.meshes[1].formationTimingSource)
        assertEquals(1900f, requireNotNull(set.meshes[0].liquidContact).arrivalMs, 0.01f)
        assertEquals(1125f, requireNotNull(set.meshes[1].liquidContact).arrivalMs, 0.01f)
    }

    @Test
    fun fishBoundPathUsesItsLiveKf03GatedFrontWindowForStrokeContact() {
        val stroke = VisualGlyphStroke(
            id = "fish-contact-stroke",
            sourceCharacterRegion = "TEST",
            centerlineScenePx = floatArrayOf(0f, 0f, 100f, 0f),
            widthProfilePx = floatArrayOf(4f, 4f),
            formationOrder = 1,
            sourceGeometricPathId = "test-path",
            authoredCenterlinePointCount = 2,
            startAnchor = floatArrayOf(0f, 0f),
            endAnchor = floatArrayOf(100f, 0f),
        )
        val path = VisualEnergyPath(
            streamId = "WATER_MAIN_TEST",
            streamRole = "MAIN_WATER_LIGHT",
            entryAnchor = floatArrayOf(50f, -20f),
            exitAnchor = floatArrayOf(50f, 20f),
            targetAnchor = floatArrayOf(50f, 0f),
            centerlinePx = floatArrayOf(50f, -20f, 50f, 20f),
            widthProfilePx = floatArrayOf(2f, 2f),
            opacityProfile = floatArrayOf(1f, 1f),
            colorProfile = floatArrayOf(0.1f, 0.7f, 0.8f, 0.1f, 0.7f, 0.8f),
            depthOrder = 0,
            phaseVisibility = floatArrayOf(0f, 0f, 0.2f, 0.6f, 1f, 1f),
            releaseStartMs = 100f,
            releaseEndMs = 300f,
        )
        val set = OrbGlyphStrokeMeshBuilder.build(
            listOf(stroke),
            formationStartMs = 1000f,
            formationEndMs = 2000f,
            liquidPaths = listOf(path),
            liquidFrontWindowsByPath = mapOf("WATER_MAIN_TEST" to listOf(960f to 1200f)),
        )
        val contact = requireNotNull(set.meshes.single().liquidContact)
        assertEquals(1080f, contact.arrivalMs, 0.01f)
        assertEquals("LIVE_BOUND_STREAM_WINDOWS", contact.frontWindowSource)
        assertEquals(1080f, set.meshes.single().formationStartMs, 0.01f)
    }

    @Test
    fun resamplingKeepsAuthoredEndpointsAndTargetSpacing() {
        val points = floatArrayOf(0f, 0f, 50f, 0f, 50f, 200f)
        val samples = OrbGlyphStrokeMeshBuilder.resampleArcLength(points)
        val count = samples.size / 3
        assertEquals(0f, samples[0], 1e-3f)
        assertEquals(0f, samples[1], 1e-3f)
        assertEquals(50f, samples[(count - 1) * 3], 1e-3f)
        assertEquals(200f, samples[(count - 1) * 3 + 1], 1e-3f)
        var total = 0f
        for (index in 1 until count) {
            total += hypot(
                samples[index * 3] - samples[(index - 1) * 3],
                samples[index * 3 + 1] - samples[(index - 1) * 3 + 1],
            )
        }
        assertEquals(250f, total, 4f)
        assertTrue(abs(samples[2]) <= 1f)
    }
}
