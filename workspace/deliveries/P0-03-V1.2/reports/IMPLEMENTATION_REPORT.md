# Implementation Report — P0-03 V1.2

All changes are in production code under `app/src/main/java/com/example/waterworld/transition/`
plus the shader object and the static renderer's admission plan. No resource in
`app/src/main/assets/transition_visual_execution/v1_1/` was modified; every frozen SHA still verifies
at load time.

## P0-1 — 46-object authored liquid teardown

| Before | After |
|---|---|
| `particleReleaseCurve` kept as an untyped `JSONObject`, `shapeRetentionCurve` not parsed | Both curves parsed into `AuthoredCurve` for all 46 objects |
| Curve keys unvalidated | Domain, monotonic time, bounded values, interpolation whitelist, key arity validated with stable error codes |
| `timeAtDissolveFront` used a fixed `inverseSmoothstep` | Uses the authored release curve's exact inverse (shaping function inverted by bisection) |
| GPU dissolve used `smoothstep(progress …)` on a linear value | GPU samples a 256×46 **RG8** LUT (`R` = retention, `G` = release) per object row; front = `release × (1 − residual)`; tear width = `mix(0.085, 0.004, retention)`; residual silhouette band preserved |

Files: `AuthoredCurve.kt` (new), `OrbGlyphVisualExecutionResources.kt`, `TransitionRuntimeModels.kt`,
`OrbGlyphObjectDissolveRenderer.kt`, `OrbGlyphShaders.kt`, `TransitionParticleLineageValidator.kt`.

## P0-2 — 15 paths / 38 instances / real 3D mesh

| Before | After |
|---|---|
| `upload()` de-duplicated by `authoredPathId` → 14 instances | 38 independent instances, de-duplication forbidden by an explicit require |
| 8 floats/vertex, 2D ribbon, `z = 0` | 18 floats / 72 bytes, position+tangent+normal frames, indexed triangles, authored depth spine |
| `GL_TRIANGLE_STRIP`, 2 vertices per sample | `GL_TRIANGLES` + `GL_UNSIGNED_SHORT` index buffer, 2 triangles per quad |
| `GOLD_FLOW_03` silently dropped | Drawn as an independent accent instance from its authored geometry, lifecycle and depth order |
| Draw call per path template | One VAO/VBO/IBO, 38 `glDrawElements` instances with per-instance release/opacity/depth/phase uniforms |

Files: `OrbGlyphEnergyMeshBuilder.kt` (new), `OrbGlyphEnergyStreamRenderer.kt` (rewritten),
`OrbGlyphShaders.kt` (`ENERGY_STREAM_VERTEX/FRAGMENT` rewritten).

## P0-3 / P0-4 — 43 stroke meshes + crystal material on real geometry

| Before | After |
|---|---|
| 43 stroke ids, no geometry; Voronoi R8 texture reveal only | 43 indexed stroke meshes built from `GLYPH_STROKES.json` |
| Short strokes were linear-resampled only | The 10 two-point strokes are expanded through a controlled cubic Bezier that keeps both authored anchors exactly (collinear, because the asset is collinear — no curvature invented) |
| `connectionNodes` empty and unused | Junctions resolved geometrically (endpoint-to-endpoint within 2.5 px), de-duplicated |
| One global reveal texture | Per-stroke formation window from `formationOrder`; reveal along the stroke's own length; formed strokes never retract |
| Crystal material sampled over the glyph quad | Crystal program samples all 8 frozen material fields + environment in glyph-canvas space on the stroke geometry |

Files: `OrbGlyphStrokeMeshBuilder.kt` (new), `OrbGlyphStrokeMeshRenderer.kt` (new),
`OrbGlyphShaders.kt` (`STROKE_CRYSTAL_VERTEX/FRAGMENT` new), `OrbGlyphVisualExecutionResources.kt`
(`VisualGlyphStroke` now carries `sourceGeometricPathId`, authored point count and anchors).

## P0-5 — Visual acceptance tooling

`tools/tab3_transition/kf01_kf06_visual_acceptance.py` compares device captures against the frozen
reference using the frozen ROI and the frozen thresholds (IoU ≥ 0.85, centroid drift ≤ 0.05,
contrast error ≤ 0.20), and writes OVERLAY, DIFF heatmaps and the acceptance report.
Self-test on the reference frames themselves returns `PASS` with IoU 1.0000 (tool sanity check).
With no device captures it returns `GPU_VISUAL_NOT_RUN` — it cannot and does not claim PASS.

## P0-6 — Prewarm

`TransitionPrewarmStageLedger` records the eight R2.1 stages with real wall-clock timings and is
written into `prewarm_runtime_manifest` evidence. Stages 1–6 now execute before READY, and the 43
stroke meshes are built inside the prewarm budget (`strokeMeshRenderer.prepareGeometry`).
Stages 7 (lineage validator) and 8 (immutable ReadyBundle commit) still run in attempt preparation
because they depend on the per-attempt glyph mask and target rect; they are reported as
`DEFERRED_TO_ATTEMPT`, never as complete. See `PREWARM_PERFORMANCE_REPORT.md`.

## Scope respected

- No force-push, no history rewrite, no branch creation.
- Tab1/Tab2 business code untouched.
- AI Orb V2 / Water World V2.1 core rendering architecture untouched.
- No frozen resource edited, no acceptance threshold changed.
- `REQUIRED_SHADER_PROGRAM_COUNT` **raised** 21 → 22 (new `OrbGlyph.StrokeCrystal`), never lowered.
