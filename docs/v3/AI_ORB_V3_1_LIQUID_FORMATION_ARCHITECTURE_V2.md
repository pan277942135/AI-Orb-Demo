# V3.1 Liquid Formation Renderer — Production Architecture Audit

**Repository:** `pan277942135/AI-Orb-Demo`

**Current audited Main before this change:** `4376304bfea52a24722fef495a8a0fdaeb27c4c2`

**Frozen visual master:** `app/src/main/assets/Water World：鲫鱼凝字六帧分镜.png`

**Master SHA-256:** `9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8`

**Status:** Round06 production geometry refinement in progress; no visual or device pass claimed.

## Production ownership and draw route

The base scene remains the existing `WaterWorldRenderGraph`. Its background, resident layers, Orb glass, 3D water core, ecology, caustics, four fish meshes, camera and bindings are preserved. The V3.1 transition executes in the existing production overlay after the T0 scene/environment capture:

```mermaid
flowchart LR
  subgraph S[Existing WaterWorldRenderGraph — preserved]
    B[Background] --> R[Resident layers]
    R --> O[Orb glass + water core]
    O --> E[Ecology + caustics]
    E --> F[Four production fish meshes]
    F --> C[Scene composite]
  end
  C --> T[T0 source + environment capture]
  T --> D[Existing object mask/dissolve passes]
  D --> P[One controller elapsedMs]
  P --> A[Particle accents]
  P --> H[Deforming hemispheric membrane]
  H --> W[Fish paths bridged to the live shell seam]
  P --> W[Authored 8-sided water tubes]
  W --> J[Water/cyan contact map]
  J --> G[43 authored crystal stroke tubes + endpoint graph]
  G --> M[Generic dynamic-name fallback for other species]
  A --> X[Production final target]
  H --> X
  W --> X
  G --> X
  M --> X
```

The transition timeline remains `0/320/960/1760/2560/3200 ms`. `OrbGlyphLiquidTimeline` adapts the controller's existing clock; it does not own another clock. The four fish keep their production mesh path and remain whole through KF03 / 960ms before the transition dissolve window.

## What changed in this refinement

- Stroke contact resolution uses only authored `WATER_MAIN_*` and `CYAN_WISP_*` paths. `GOLD_FLOW_*` stays a local highlight and cannot seed the main glyph body.
- The CPU geometry builder checks tube-to-stroke envelope contact, stores path/stroke coordinates and authored arrival time, and uses the contact point as the stroke reveal origin. Authored stroke endpoint joins propagate that origin to connected strokes. Geometry is prepared with the scene assets before the click and keyed by source-path identity.
- Per-frame overlay diagnostics now report contact count, connected-stroke count, mesh order and per-stroke contact receipts. The receipts identify their coordinate source as authored template paths; they are not a presented-frame confirmation.
- The crystal stroke shader uses the tube-side coordinate to shade broad faces and side walls. It does not need a flat full-text overlay to create the authored crucian glyph silhouette.
- For crucian, `OrbGlyphLiquidTimeline` returns no final full-mask support opacity after KF05. Other species retain the existing dynamic-name fallback while volumetric stroke paths for those names remain unimplemented.
- Endpoint connections are unique per stroke pair and are attached to each stroke mesh for the liquid-formation graph.
- The shell mesh now carries an analytic unit-hemisphere Z/normal field instead of reconstructing the dome from a flat projected disc. The opening is placed on the fish-side (left) perimeter to meet the authored crucian source routes.
- Fish-bound water tubes receive a per-attempt bridge offset from their live captured T0 source anchor to the same deforming elliptical shell seam. The offset grows from KF02 through KF03, tapers along each tube without moving its glyph endpoint, and is computed without per-frame allocations. Non-fish streams retain zero bridge offset.
- Keyframe diagnostics include the shell-side seam mode, bridge-source count, maximum offset and shared-clock connection progress. This records submitted geometry state, not presented-frame visual confirmation.

### Component responsibilities

| Component | Production responsibility |
|---|---|
| `OrbGlyphLiquidTimeline` | Shared keyframe times, fish release gate and species-specific glyph-pass selection. |
| `OrbGlyphEnergyMeshBuilder` | Convert authored energy centerlines into indexed 8-sided tubes with width, color, opacity and depth profiles; build a projected hemisphere with analytic depth. |
| `OrbGlyphEnergyStreamRenderer.drawFormation` | Draw the deforming hemisphere against the captured environment, then bridge fish source rings to its live ellipse seam and draw production water paths on the same `elapsedMs`. |
| `OrbGlyphStrokeMeshBuilder` | Build capped 3D stroke tubes, find water/cyan contact seeds, deduplicate authored stroke joins and propagate reveal origins through the glyph graph. |
| `OrbGlyphStrokeMeshRenderer` | Prepare/validate the keyed geometry before READY, upload the attempt mesh, draw every authored stroke on the shared controller clock and expose contact receipts. |
| `OrbGlyphTransitionRenderer.drawTransitionOverlay` | Preserve the existing production click route, draw accents below continuous surfaces, draw authored crucian tubes, keep generic dynamic names for other species, and restore GL state. |
| `OrbGlyphFinalRenderer` | Supplies the existing mask/material resources and non-crucian fallback; it is not composited as a complete low-opacity crucian word after KF05. |

The dynamic overlay snapshots and restores texture units 0–11. The frozen four-fish mesh resources, static renderer, mesh binding, camera and draw path are outside the source diff.

## Limits that remain

- The shell remains a projected front membrane with environment/Fresnel/specular shading. It is not a watertight, two-sided, mass-conserving Orb volume. The fish-to-shell boundary is now shader-connected, but shell and water tubes are not yet welded into one watertight remeshed object.
- Water remains driven by authored paths, not a real-time fluid solve. Contact seeds are resolved against the frozen authored path and glyph coordinate assets; the dynamic per-attempt centerline can move with captured source anchors. A real frame must confirm the seeded geometry still meets visually at T0.
- Water tubes and glyph tubes are separate meshes that overlap at authored contacts. The new reveal origin makes the draw sequence contact-aware, but does not weld the surfaces into one volume or conserve liquid mass.
- The volumetric authored stroke set is specific to 「鲫鱼」. Other species still use the legacy dynamic-name fallback and have not met the V2.0 volumetric glyph requirement.
- No six-frame image, continuous 3200ms recording or Huawei GPU result has been reviewed for this refinement. API36 software GLES must not be counted as real GPU or device acceptance.

## Evidence and gate state

The earlier exact-head run for `1a7abe82621ec74812e4f47f6a6b7508077bc5be` was `48793486821` ([GitHub run](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/48793486821)); it recorded **371 JVM tests, 2 failures, 1 skipped**. Those failures were the per-pair junction assertion and a stale tube-side shader assertion, both addressed by the previous refinement.

The latest exact-head run before Round06 was `48812014878` for Main `4376304bfea52a24722fef495a8a0fdaeb27c4c2` ([GitHub run](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/48812014878)). The build succeeded and **373 JVM tests passed, 0 failed, 1 skipped**. Its debug APK was 45,243,173 bytes with SHA-256 `f5c6ca57de5b13d7f0a97a5e35946fd63e87d90a9dce48612deda6541c46d946`. The selected API36 production gate was not established (`API36_SELECTED_PRODUCTION_GATE_NOT_ESTABLISHED`); the run's artifact contents were not readable from this environment. No Android frame verdict is inferred from the artifact's existence.

| Gate | Current status |
|---|---|
| Main/master/static-fish source identity | `PASS_SOURCE_AUDIT` |
| Static four-fish renderer/resource diff | `PASS_DIFF_AUDIT` |
| Shared 3200ms clock / KF03 fish hold | `IMPLEMENTED; prior unit coverage exists` |
| Water-to-authored-stroke contact topology | `IMPLEMENTED IN SOURCE; exact-head tests pending` |
| Crucian full-word alpha support after KF05 | `REMOVED IN SOURCE; exact-head tests pending` |
| Candidate build and unit regression | `NOT_RUN LOCALLY; targeted geometry tests added` |
| API36 software GLES visual run | `NOT_ESTABLISHED` |
| Readable production KF01–KF06 plus continuous video | `L2_VISUAL_BLOCKED` |
| Real GPU / Huawei CMS-AL20 | `DEVICE_VISUAL_QA_PENDING` |
| OrbGlyph SAF end-to-end on Huawei provider | `NOT_RUN` |

This audit is a traceable engineering checkpoint. The V3.1 acceptance contract, four-fish Huawei baseline and final user visual acceptance responsibility remain unchanged. Neither unit success nor APK assembly can complete the Goal.
