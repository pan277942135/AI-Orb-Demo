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
 * P0-2 contract tests: 15 authored paths, 38 independent source-group instances, one standalone
 * accent (`GOLD_FLOW_03`), and a genuinely three-dimensional indexed mesh with an unambiguous
 * vertex layout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EnergyPathMeshContractTest {

    private fun resources(): OrbGlyphVisualExecutionResources =
        OrbGlyphVisualExecutionResources.load(RuntimeEnvironment.getApplication().assets)

    @Test
    fun vertexLayoutIsFullySpecifiedAndContiguous() {
        assertEquals(18, OrbGlyphEnergyMeshBuilder.FLOATS_PER_VERTEX)
        assertEquals(72, OrbGlyphEnergyMeshBuilder.STRIDE_BYTES)
        assertEquals(18, OrbGlyphEnergyStreamRenderer.FLOATS_PER_VERTEX)
        assertEquals(72, OrbGlyphEnergyStreamRenderer.STRIDE_BYTES)
        val attributes = OrbGlyphEnergyStreamRenderer.ATTRIBUTES
        assertEquals(9, attributes.size)
        var expectedOffset = 0
        attributes.forEachIndexed { index, attribute ->
            assertEquals("location $index", index, attribute.location)
            assertEquals("offset of location $index", expectedOffset, attribute.offsetFloats)
            expectedOffset += attribute.size
        }
        assertEquals(18, expectedOffset)
        // Shader locations must match the declared attribute table exactly.
        val shader = OrbGlyphShaders.ENERGY_STREAM_VERTEX
        attributes.forEach { attribute ->
            assertTrue(
                "missing layout(location = ${attribute.location})",
                shader.contains("layout(location = ${attribute.location})"),
            )
        }
        assertTrue(shader.contains("in vec3 aPosition"))
        assertTrue(shader.contains("in vec3 aTangent"))
        assertTrue(shader.contains("in vec3 aNormal"))
        assertTrue(shader.contains("in float aDepthLayer"))
        assertTrue(shader.contains("in float aPhase"))
    }

    @Test
    fun fifteenAuthoredPathsAreAllRetainedAndGoldFlowAccentIsUnbound() {
        val resources = resources()
        assertEquals(15, resources.pathsById.size)
        assertEquals(38, resources.bindingsByGroupId.size)
        assertEquals(14, resources.bindingsByGroupId.values.map { it.pathId }.distinct().size)
        val accents = resources.unboundAccentPaths
        assertEquals(1, accents.size)
        assertEquals("GOLD_FLOW_03", accents.single().streamId)
        assertTrue("accent role", accents.single().streamRole.contains("GOLD"))
        // Shared path templates still keep 38 distinct source groups.
        val groupsPerPath = resources.bindingsByGroupId.values.groupingBy { it.pathId }.eachCount()
        assertEquals(8, groupsPerPath.getValue("WATER_MAIN_04"))
        assertTrue(resources.bindingsByGroupId.keys.distinct().size == 38)
    }

    @Test
    fun everyBindingInstanceBuildsAnIndependent3dMesh() {
        val resources = resources()
        val streams = resources.bindingsByGroupId.values.sortedBy { it.sourceGroupId }.map { binding ->
            val path = resources.pathsById.getValue(binding.pathId)
            OrbGlyphEnergyMeshBuilder.accentStream(path).copy(
                streamId = "energy:${binding.sourceGroupId}",
                sourceGroupId = binding.sourceGroupId,
                sourceObjectId = binding.sourceObjectIds.first(),
                sourceSegmentIds = binding.sourceObjectIds,
            )
        }
        assertEquals(38, streams.size)
        assertEquals(38, streams.map { it.sourceGroupId }.distinct().size)
        val meshes = streams.map { OrbGlyphEnergyMeshBuilder.build(it) }
        assertEquals(38, meshes.size)
        var totalVertices = 0
        meshes.forEach { mesh ->
            assertTrue("vertexCount", mesh.vertexCount >= 16)
            assertEquals(mesh.vertexCount * OrbGlyphEnergyMeshBuilder.FLOATS_PER_VERTEX, mesh.vertices.size)
            val ringCount = mesh.vertexCount / OrbGlyphEnergyMeshBuilder.VERTICES_PER_RING
            assertEquals(0, mesh.vertexCount % OrbGlyphEnergyMeshBuilder.VERTICES_PER_RING)
            assertEquals(
                (ringCount - 1) * OrbGlyphEnergyMeshBuilder.TUBE_SIDES * 6,
                mesh.indexCount,
            )
            assertEquals(mesh.indexCount, mesh.indices.size)
            // Every index must reference a real vertex inside this instance.
            mesh.indices.forEach { index ->
                assertTrue("index $index out of range", index >= 0 && index < mesh.vertexCount)
            }
            // Triangles must not be degenerate (repeated vertex inside one triangle).
            var triangle = 0
            while (triangle < mesh.indices.size) {
                val a = mesh.indices[triangle].toInt()
                val b = mesh.indices[triangle + 1].toInt()
                val c = mesh.indices[triangle + 2].toInt()
                assertTrue("degenerate triangle at $triangle", a != b && b != c && a != c)
                triangle += 3
            }
            totalVertices += mesh.vertexCount
        }
        assertTrue("vertex budget must fit unsigned short indices", totalVertices < 65536)
    }

    @Test
    fun meshIsGenuinelyThreeDimensionalWithUnitFrames() {
        val resources = resources()
        val path = resources.pathsById.getValue("WATER_MAIN_01")
        val mesh = OrbGlyphEnergyMeshBuilder.build(OrbGlyphEnergyMeshBuilder.accentStream(path))
        val stride = OrbGlyphEnergyMeshBuilder.FLOATS_PER_VERTEX
        var minZ = Float.MAX_VALUE
        var maxZ = -Float.MAX_VALUE
        for (vertex in 0 until mesh.vertexCount) {
            val offset = vertex * stride
            val tx = mesh.vertices[offset + 3]
            val ty = mesh.vertices[offset + 4]
            val tz = mesh.vertices[offset + 5]
            val nx = mesh.vertices[offset + 6]
            val ny = mesh.vertices[offset + 7]
            val nz = mesh.vertices[offset + 8]
            assertEquals("tangent unit length @$vertex", 1f, kotlin.math.sqrt(tx * tx + ty * ty + tz * tz), 1e-3f)
            assertEquals("normal unit length @$vertex", 1f, kotlin.math.sqrt(nx * nx + ny * ny + nz * nz), 1e-3f)
            // Tangent and normal must be orthogonal for a valid extrusion frame.
            assertEquals("frame orthogonal @$vertex", 0f, tx * nx + ty * ny + tz * nz, 2e-3f)
            val z = mesh.vertices[offset + 2]
            minZ = kotlin.math.min(minZ, z)
            maxZ = kotlin.math.max(maxZ, z)
            val ringSide = vertex % OrbGlyphEnergyMeshBuilder.VERTICES_PER_RING
            assertEquals(
                "circumference uv @$vertex",
                ringSide.toFloat() / OrbGlyphEnergyMeshBuilder.TUBE_SIDES,
                mesh.vertices[offset + 9],
                1e-6f,
            )
            assertEquals("depth layer @$vertex", path.depthOrder.toFloat(), mesh.vertices[offset + 16], 0f)
        }
        assertTrue("mesh must have depth variation, not z = 0", maxZ - minZ > 1f)
        // Tube cross-section must carry visible depth thickness in addition to path depth.
        val firstRing = 0
        val zValues = (firstRing until firstRing + OrbGlyphEnergyMeshBuilder.VERTICES_PER_RING)
            .map { mesh.vertices[it * stride + 2] }
        assertTrue("tube cross-section must have depth thickness", zValues.max() - zValues.min() > 1f)
        // Authored width profile is sampled once per ring and remains variable.
        val ringCount = mesh.vertexCount / OrbGlyphEnergyMeshBuilder.VERTICES_PER_RING
        val widths = (0 until ringCount).map {
            mesh.vertices[it * OrbGlyphEnergyMeshBuilder.VERTICES_PER_RING * stride + 11]
        }
        assertTrue("width profile must not be constant", widths.max() - widths.min() > 0.01f)
    }

    @Test
    fun shellSurfaceIsAnIndexedHemisphereAndUsesTheFrozenTimeline() {
        val resources = resources()
        val reference = OrbGlyphEnergyMeshBuilder.accentStream(resources.unboundAccentPaths.single())
        val mesh = OrbGlyphEnergyStreamRenderer().buildShellSurface(reference)
        assertEquals(1 + 32 * 96, mesh.vertexCount)
        assertEquals(96 * 3 + 31 * 96 * 6, mesh.indexCount)
        assertEquals(mesh.vertexCount * OrbGlyphEnergyMeshBuilder.FLOATS_PER_VERTEX, mesh.vertices.size)
        assertTrue(mesh.indices.all { it.toInt() >= 0 && it.toInt() < mesh.vertexCount })
        val stride = OrbGlyphEnergyMeshBuilder.FLOATS_PER_VERTEX
        for (vertex in 1 until mesh.vertexCount) {
            val x = mesh.vertices[vertex * stride]
            val y = mesh.vertices[vertex * stride + 1]
            assertTrue("shell unit-disc x", x in -1f..1f)
            assertTrue("shell unit-disc y", y in -1f..1f)
            assertTrue("shell unit-disc radius", x * x + y * y <= 1.0001f)
            val z = mesh.vertices[vertex * stride + 2]
            assertTrue("shell stores analytic hemisphere height", z in 0f..1f)
            assertEquals("hemisphere lies on unit sphere", 1f, x * x + y * y + z * z, 0.0002f)
        }
        assertEquals("front pole has real depth", 1f, mesh.vertices[2], 0f)
        assertEquals(0f, OrbGlyphLiquidTimeline.shellOpacity(0f), 0f)
        assertTrue(OrbGlyphLiquidTimeline.shellOpacity(320f) > 0f)
        assertEquals(1f, OrbGlyphLiquidTimeline.shellDeformationProgress(960f), 0f)
        assertTrue(OrbGlyphLiquidTimeline.shellOpacity(960f) > 0f)
        assertEquals(0f, OrbGlyphLiquidTimeline.shellOpacity(2560f), 0f)
        assertEquals(0f, OrbGlyphLiquidTimeline.shellConnectionProgress(320f), 0f)
        assertEquals(1f, OrbGlyphLiquidTimeline.shellConnectionProgress(960f), 0f)
        // The authored crucian stroke mesh owns the glyph through KF06; do not Alpha-fade the
        // complete text mask over its forming and crystal-settling phases.
        assertEquals(0f, OrbGlyphLiquidTimeline.finalMaterialSupportOpacity(2560f, true), 0f)
        assertEquals(0f, OrbGlyphLiquidTimeline.finalMaterialSupportOpacity(3200f, true), 0f)
        // Other fish species keep their existing dynamic-name fallback until volumetric paths exist.
        assertEquals(OrbGlyphLiquidTimeline.FINAL_MATERIAL_SUPPORT_OPACITY,
            OrbGlyphLiquidTimeline.finalMaterialSupportOpacity(2560f, false), 0f)
    }

    @Test
    fun fishFlowBridgeTerminatesOnTheSharedShellSeam() {
        val centerX = 626.5f
        val centerY = 596.3f
        val radius = 422.3f
        val sourceX = 235f
        val sourceY = 690f
        val offset = OrbGlyphLiquidTimeline.shellBridgeOffset(
            sourceX, sourceY, centerX, centerY, radius, progress = 1f,
        )
        val bridgedX = sourceX + offset[0]
        val bridgedY = sourceY + offset[1]
        val dx = sourceX - centerX
        val dy = sourceY - centerY
        val d = kotlin.math.hypot(dx, dy)
        val seamRadius = radius * 0.96f / kotlin.math.sqrt(
            (dx / d) * (dx / d) / (1.46f * 1.46f) +
                (dy / d) * (dy / d) / (0.72f * 0.72f),
        )
        assertEquals(seamRadius, kotlin.math.hypot(bridgedX - centerX, bridgedY - centerY), 0.001f)
        assertEquals(0f, OrbGlyphLiquidTimeline.shellBridgeOffset(
            sourceX, sourceY, centerX, centerY, radius, progress = 0f,
        ).sum(), 0f)
        assertEquals(0f, OrbGlyphLiquidTimeline.shellBridgeOffset(
            sourceX, sourceY, centerX, centerY, 0f, progress = 1f,
        ).sum(), 0f)
    }

    @Test
    fun productionFishBridgeTargetsTheTimeDeformedShellFromTheUploadedPathVertex() {
        val centerX = 626.5f
        val centerY = 596.3f
        val radius = 422.3f
        // This authored path start intentionally differs from the sampled source centroid. The
        // production vertex shader offsets aPosition, so its bridge origin must be the path vertex.
        val pathStartX = 238.4f
        val pathStartY = 688.2f
        val bridge = FloatArray(4)
        OrbGlyphLiquidTimeline.fillDeformedShellBridge(
            flowStartX = pathStartX,
            flowStartY = pathStartY,
            shellCenterX = centerX,
            shellCenterY = centerY,
            shellRadius = radius,
            progress = 1f,
            elapsedMs = 640f,
            output = bridge,
        )
        assertEquals(bridge[2], pathStartX + bridge[0], 0.0001f)
        assertEquals(bridge[3], pathStartY + bridge[1], 0.0001f)
        assertTrue(bridge.all(Float::isFinite))

        val otherTime = FloatArray(4)
        OrbGlyphLiquidTimeline.fillDeformedShellBridge(
            flowStartX = pathStartX,
            flowStartY = pathStartY,
            shellCenterX = centerX,
            shellCenterY = centerY,
            shellRadius = radius,
            progress = 1f,
            elapsedMs = 920f,
            output = otherTime,
        )
        assertTrue("the seam follows the production deformation clock",
            kotlin.math.hypot(
                (bridge[2] - otherTime[2]).toDouble(),
                (bridge[3] - otherTime[3]).toDouble(),
            ) > 0.01)

        val noConnection = FloatArray(4)
        OrbGlyphLiquidTimeline.fillDeformedShellBridge(
            flowStartX = pathStartX,
            flowStartY = pathStartY,
            shellCenterX = centerX,
            shellCenterY = centerY,
            shellRadius = radius,
            progress = 0f,
            elapsedMs = 640f,
            output = noConnection,
        )
        assertEquals(0f, noConnection[0], 0f)
        assertEquals(0f, noConnection[1], 0f)
    }

    @Test
    fun fourFishSourcesStayGatedThroughKf03AcrossParticlesAndEnergyFlows() {
        val fishIds = (1..4).map { "WW_FISH_${it.toString().padStart(2, '0')}" }
        assertTrue(OrbGlyphLiquidTimeline.isShellFeedSource("WW_FISH_01", "four_fish:WW_FISH_01"))
        assertTrue(OrbGlyphLiquidTimeline.isShellFeedSource("sphere_front", "orb_core:sphere_front"))
        assertTrue(OrbGlyphLiquidTimeline.isShellFeedSource("water", "orb_core:water"))
        assertFalse(OrbGlyphLiquidTimeline.isShellFeedSource("plant_left", "orb_core:plant_left"))
        val fishPath = OrbGlyphEnergyMeshBuilder.accentStream(resources().pathsById.getValue("WATER_MAIN_01"))
        val authoredTrack = TransitionObjectDissolve(
            sourceObjectId = fishIds.first(),
            sourceGroupId = "four_fish:${fishIds.first()}",
            sourceMaskId = "fish-mask",
            sourceSegmentId = null,
            objectIndex = 0,
            renderOrder = 0,
            depthTest = true,
            depthWrite = false,
            blendMode = "ALPHA",
            releaseStartMs = 460f,
            dissolveDurationMs = 420f,
        )
        val effectiveTrack = OrbGlyphLiquidTimeline.effectiveDissolve(authoredTrack)
        assertEquals(960f, effectiveTrack.releaseStartMs, 0f)
        assertEquals(800f, effectiveTrack.dissolveDurationMs, 0f)
        fishIds.forEach { fishId ->
            assertEquals(960f, OrbGlyphLiquidTimeline.particleReleaseMs(fishId, 460f), 0f)
            assertEquals(960f to 800f, OrbGlyphLiquidTimeline.fishReleaseWindow())
            assertEquals(0f, OrbGlyphLiquidTimeline.energyPhaseVisibility(
                fishPath.copy(
                    sourceObjectId = fishId,
                    sourceGroupId = "four_fish:$fishId",
                    authoredPhaseVisibility = floatArrayOf(0f, 0.2f, 0.48f, 0.66f, 0.8f, 0.9f),
                ),
                959f,
            ), 0f)
        }
    }

    @Test
    fun accentInstanceKeepsAuthoredGeometryLifecycleAndDepth() {
        val resources = resources()
        val path = resources.unboundAccentPaths.single()
        val stream = OrbGlyphEnergyMeshBuilder.accentStream(path)
        assertEquals("GOLD_FLOW_03", stream.authoredPathId)
        assertEquals(path.depthOrder, stream.authoredDepthOrder)
        assertEquals(path.releaseStartMs, stream.frontStartMs, 0f)
        assertEquals(path.releaseEndMs, stream.frontEndMs, 0f)
        assertTrue(stream.authoredCenterlinePx.contentEquals(path.centerlinePx))
        assertTrue(stream.authoredWidthProfilePx.contentEquals(path.widthProfilePx))
        assertTrue(stream.authoredPhaseVisibility.contentEquals(path.phaseVisibility))
        val mesh = OrbGlyphEnergyMeshBuilder.build(stream)
        assertNotNull(mesh)
        assertTrue(mesh.vertexCount > 16)
        // Accent geometry must stay inside the authored 1254px scene canvas.
        val stride = OrbGlyphEnergyMeshBuilder.FLOATS_PER_VERTEX
        for (vertex in 0 until mesh.vertexCount) {
            val x = mesh.vertices[vertex * stride]
            val y = mesh.vertices[vertex * stride + 1]
            assertTrue("accent x $x outside canvas", x > -32f && x < 1286f)
            assertTrue("accent y $y outside canvas", y > -32f && y < 1286f)
        }
    }

    @Test
    fun instancePhaseIsDeterministicAndInstanceSpecific() {
        val resources = resources()
        val streams = resources.bindingsByGroupId.values.map { binding ->
            OrbGlyphEnergyMeshBuilder.accentStream(resources.pathsById.getValue(binding.pathId)).copy(
                sourceGroupId = binding.sourceGroupId,
                streamId = binding.sourceGroupId,
            )
        }
        val phases = streams.associate { it.sourceGroupId to OrbGlyphEnergyMeshBuilder.phaseOf(it) }
        phases.forEach { (groupId, phase) ->
            assertTrue("$groupId phase bounded", phase in 0f..1f)
            assertEquals("$groupId phase deterministic", phase, OrbGlyphEnergyMeshBuilder.phaseOf(
                streams.first { it.sourceGroupId == groupId },
            ), 0f)
        }
        assertTrue("phases must differ between instances", phases.values.distinct().size > 30)
    }

    @Test
    fun adaptiveSamplingFollowsArcLengthAndKeepsEndpoints() {
        val centerline = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 400f, 100f)
        val samples = OrbGlyphEnergyMeshBuilder.adaptiveSamples(centerline, 4)
        assertEquals(0f, samples[0], 1e-3f)
        assertEquals(0f, samples[1], 1e-3f)
        val lastIndex = samples.size / 3 - 1
        assertEquals(400f, samples[lastIndex * 3], 1e-3f)
        assertEquals(100f, samples[lastIndex * 3 + 1], 1e-3f)
        // Consecutive samples must stay close to the requested segment length.
        var previousLength = 0f
        for (index in 1..lastIndex) {
            val dx = samples[index * 3] - samples[(index - 1) * 3]
            val dy = samples[index * 3 + 1] - samples[(index - 1) * 3 + 1]
            val length = hypot(dx, dy)
            assertTrue("segment $index length $length", length > 0f && length <= 8f)
            previousLength += length
        }
        assertEquals("total arc length", 500f, previousLength, 6f)
        assertTrue(abs(samples[2]) <= 4f)
    }
}
