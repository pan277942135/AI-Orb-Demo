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
            assertEquals((mesh.vertexCount / 2 - 1) * 6, mesh.indexCount)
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
            assertEquals("side uv @$vertex", vertex % 2.toFloat(), mesh.vertices[offset + 9], 0f)
            assertEquals("depth layer @$vertex", path.depthOrder.toFloat(), mesh.vertices[offset + 16], 0f)
        }
        assertTrue("mesh must have depth variation, not z = 0", maxZ - minZ > 1f)
        // Ribbon width must vary along the authored width profile.
        val widths = (0 until mesh.vertexCount step 2).map { mesh.vertices[it * stride + 11] }
        assertTrue("width profile must not be constant", widths.max() - widths.min() > 0.01f)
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
