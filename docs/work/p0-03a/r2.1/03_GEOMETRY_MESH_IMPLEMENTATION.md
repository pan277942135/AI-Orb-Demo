# R2.1 Task 03: 3D Dynamic Water Light Mesh Implementation Contract
Defines the technical specifications for replacing flat 2D `Z=0` energy stream ribbons with true 3D dynamic meshes featuring non-uniform width, curvature adaptation, normals, tangents, and binormals.

## 1. Vertex Data Contract
Each vertex in the 3D dynamic mesh buffer carries 16 floats:
- `position.xyz` (3 floats)
- `tangent.xyz` (3 floats)
- `normal.xyz` (3 floats)
- `uv.xy` (2 floats)
- `width` (1 float)
- `alpha` (1 float)
- `color.rgb` (3 floats)
- `depthLayer` (1 int)
- `pathId` (1 int)
- `phase` (1 float)

## 2. Implementation Algorithm
1. **Spline Sampling:** Sample the authored centerline Bezier / polyline at adaptive arc-length intervals.
2. **Tangent & Binormal Calculation:** Compute $T = P_{i+1} - P_{i-1}$, $N = ( -T.y, T.x, 0 ) / |T|$, $B = T 	imes N$.
3. **Cross-Section Extrusion:** Generate left and right vertex pairs at distance $\pm 	ext{width}(t) / 2$ along $N$.
4. **Triangle Strip Indexing:** Emit 2 triangles per segment quad.
