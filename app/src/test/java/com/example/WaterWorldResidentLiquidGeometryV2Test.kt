package com.example

import com.example.waterworld.WaterWorldMesh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class WaterWorldResidentLiquidGeometryV2Test {
    @Test
    fun sweepBuildsReusableThreeDimensionalSectionsWithValidNormalsAndIndices() {
        val stations = listOf(0f to 0f, 18f to 7f, 39f to 12f, 62f to 9f)
        val vertices = stations.flatMapIndexed { index, (x, y) ->
            val halfWidth = 4f + index * 0.7f
            listOf(
                vertex(x, y - halfWidth, 0f, 0f, 1f, 0f, index / 3f, 0f),
                vertex(x, y + halfWidth, 0f, 0f, -1f, 0f, index / 3f, 1f),
            )
        }

        val mesh = WaterWorldMesh.buildResidentLiquidSweep(vertices, radialSegments = 10)
        assertEquals(15, mesh.floatsPerVertex)
        assertEquals(stations.size * 10, mesh.vertexCount)
        assertEquals((stations.size - 1) * 10 * 6, mesh.indexCount)
        assertTrue(mesh.indices.all { it in 0 until mesh.vertexCount })
        assertTrue("sweep must have nonzero depth", (0 until mesh.vertexCount).any { kotlin.math.abs(mesh.vertexFloats[it * 15 + 2]) > 0.1f })
        for (i in 0 until mesh.vertexCount) {
            val o = i * 15 + 3
            val length = sqrt(mesh.vertexFloats[o] * mesh.vertexFloats[o] + mesh.vertexFloats[o + 1] * mesh.vertexFloats[o + 1] + mesh.vertexFloats[o + 2] * mesh.vertexFloats[o + 2])
            assertEquals(1f, length, 1e-4f)
        }
        val ring = 10
        for (station in 0 until stations.size - 1) {
            for (radial in 0 until ring) {
                val a = (station * ring + radial) * 15
                val b = ((station + 1) * ring + radial) * 15
                assertTrue("neighboring sweep normals do not flip", normalDot(mesh.vertexFloats, a + 3, b + 3) > 0.5f)
            }
        }
    }

    private fun vertex(x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float, u: Float, v: Float) =
        floatArrayOf(x, y, z, nx, ny, nz, u, v)

    private fun normalDot(values: FloatArray, a: Int, b: Int): Float {
        val dot = values[a] * values[b] + values[a + 1] * values[b + 1] + values[a + 2] * values[b + 2]
        val lenA = sqrt(values[a] * values[a] + values[a + 1] * values[a + 1] + values[a + 2] * values[a + 2])
        val lenB = sqrt(values[b] * values[b] + values[b + 1] * values[b + 1] + values[b + 2] * values[b + 2])
        return dot / (lenA * lenB)
    }
}
