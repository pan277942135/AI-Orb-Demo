# R2.1 Task 03: 3D Dynamic Water Light Mesh Implementation Contract

Defines the technical specifications for replacing flat 2D `Z=0` energy stream ribbons with true 3D dynamic meshes featuring non-uniform width, curvature adaptation, normals, tangents, and binormals.

**Status: IMPLEMENTED (P0-03 V1.2).** The authoritative implementation is
`app/src/main/java/com/example/waterworld/transition/OrbGlyphEnergyMeshBuilder.kt`
(geometry) plus `OrbGlyphEnergyStreamRenderer.kt` (GPU upload / draw).

## 0. Resolved Vertex-Layout Conflict

The R2.1 draft stated "16 floats" while enumerating `position(3) + tangent(3) + normal(3) + uv(2) +
width(1) + alpha(1) + color(3) + depthLayer(1) + pathId(1) + phase(1)`. That enumeration sums to
**18 floats**, so the "16 floats" figure was an arithmetic error, not a design intent.

The authoritative layout is therefore **18 floats / 72 bytes**, verified by
`EnergyPathMeshContractTest.vertexLayoutIsFullySpecifiedAndContiguous`. `pathId` is *not* a per-vertex
attribute: instances are drawn one-by-one with per-instance uniforms, so a per-vertex path id would be
redundant state. Instance identity is carried by `sourceGroupId` (38 distinct values) instead.

## 1. Vertex Data Contract (authoritative)

| location | attribute | type | floats | offset (bytes) |
|---|---|---|---|---|
| 0 | `aPosition` | vec3 | 3 | 0 |
| 1 | `aTangent` | vec3 | 3 | 12 |
| 2 | `aNormal` | vec3 | 3 | 24 |
| 3 | `aUv` | vec2 (x = side 0/1, y = normalized arc length) | 2 | 36 |
| 4 | `aWidth` | float | 1 | 44 |
| 5 | `aAlpha` | float | 1 | 48 |
| 6 | `aColor` | vec3 | 3 | 52 |
| 7 | `aDepthLayer` | float | 1 | 64 |
| 8 | `aPhase` | float | 1 | 68 |

- Stride: **72 bytes**, index type `GL_UNSIGNED_SHORT`, primitive `GL_TRIANGLES`.
- No attribute is dropped and no `Z = 0` fallback exists: `aPosition.z` carries an authored depth spine
  and `EnergyPathMeshContractTest` asserts `maxZ - minZ > 1`.

## 2. Implementation Algorithm (as shipped)

1. **Arc-length resampling:** the authored centreline is resampled at a fixed 7 px target segment
   length, clamped to `[8, 240]` samples, independent of the authored point count so short polylines
   still produce a smooth ribbon.
2. **Frame:** `T = normalize(P[i+1] - P[i-1])`, binormal `B = (-T.y, T.x, 0) / |T.xy|`,
   normal `N = normalize(B × T)`. Tests assert `|T| = |N| = 1` and `T · N = 0` per vertex.
3. **Cross-section extrusion:** left/right pairs at `± width(t) / 2` along `B`, width linearly
   resampled from `widthProfilePx`.
4. **Indexing:** two triangles per quad, explicit 16-bit indices, verified non-degenerate.
5. **GPU:** one VBO + one IBO + one VAO for the whole production set; 38 instance draws via
   `glDrawElements` with per-instance uniforms (`uFrontStartMs`, `uFrontEndMs`, `uPhaseOpacity`,
   `uFlowOpacity`, `uDepthLayer`).

## 3. Instance Identity Rules

| Rule | Value |
|---|---|
| Authored paths | 15 |
| Source-group bindings | 38 |
| Distinct bound path templates | 14 |
| De-duplication by `authoredPathId` | **forbidden** (previously collapsed 38 instances into 14) |
| Unbound accent path | `GOLD_FLOW_03`, drawn as its own instance |

`WATER_MAIN_04` is shared by 8 source groups and `WATER_MAIN_02` by 8 more; each keeps an independent
live-warped centreline, release window, opacity, colour, depth order and instance phase.

## 4. GOLD_FLOW_03 Accent

`GOLD_FLOW_03` has no source-group binding (`UNBOUND_ACCENT` /
`RESOURCE_LOADED_NOT_CONSUMED` before this change). It is **not** given a synthetic binding. Instead
`OrbGlyphVisualExecutionResources.unboundAccentPaths` exposes it and
`OrbGlyphEnergyMeshBuilder.accentStream()` wraps the authored geometry, width, colour, opacity, depth
order and release window unchanged, then draws it as an independent accent instance after the 38
source-group instances.
