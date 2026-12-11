# V3.1 Liquid Formation Renderer — Architecture Audit and Candidate

**Repository:** `pan277942135/AI-Orb-Demo`
**Audited Main SHA:** `9d74ee76f81a09801ca87dc94f482021d9771136`
**Frozen visual master:** `app/src/main/assets/Water World：鲫鱼凝字六帧分镜.png`
**Master SHA-256:** `9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8`
**Status:** implementation candidate; build, runtime images, GPU and device gates have not passed in this checkout.

## Existing production route (audited at Main)

```mermaid
flowchart LR
  subgraph G[WaterWorldRenderGraph — same production scene]
    BG[01 Background] --> RB[02 Resident back]
    RB --> SB[03 Sphere back glass]
    SB --> WI[04 Water interior + GL_TEXTURE_3D core]
    WI --> FE[05 Far ecology]
    FE --> LI[06 Caustics lighting]
    LI --> FI[07 Four-fish meshes]
    FI --> NE[08 Near ecology]
    NE --> SF[09 Sphere front glass]
    SF --> RF[10 Resident front]
    RF --> FC[11 Final composite]
  end
  FC --> SRC[T0 scene/environment capture]
  SRC --> D[Stencil object dissolve on each original scene draw]
  D --> P[Post-final overlay]
  P --> ES[Energy paths: 38 instances, 2 vertices per sample]
  P --> PT[Point sprites: 32,768 particles]
  P --> ST[Crucian strokes: 43 planar 2-vertex strips]
  P --> FG[Full-target glyph/material overlay]
```

The graph already includes a glass shader, a water normal-distortion pass, a 32-slice 3D water core, caustics, separate fish draws, a final scene composite and an environment snapshot. Those pieces are real production resources and remain in use.

The transition controller already owns one 3200ms clock with anchors `0/320/960/1760/2560/3200`. The limiting issue was the composition after the scene passes: object masks removed the original surfaces while independent particles, thin path strips, planar strokes and a full-target glyph layer were added later. The energy vertex format had tangent, normal and depth fields, but the builder emitted only a left/right pair per path sample. The stroke mesh also emitted a left/right pair at `z=0`. Metadata alone did not create a water volume or glyph body.

## Candidate production route

```mermaid
flowchart LR
  S[Unchanged WaterWorld scene and accepted fish meshes] --> T[One controller FrameParams.elapsedMs]
  T --> TL[OrbGlyphLiquidTimeline]
  TL --> PT[Secondary particle accents]
  TL --> SH[Deforming shell surface in existing energy program]
  TL --> WT[Closed 8-sided water-flow tubes from authored source paths]
  TL --> FG[Fish dissolve, flow and particle release held until KF03 / 960ms]
  TL --> GT[Authored glyph stroke order, KF04–KF05]
  PT --> C[Production final target — particles under continuous surfaces]
  SH --> C
  WT --> C
  FG --> C
  GT --> C
  C --> M[Low-opacity material support from KF05; formed mesh remains primary]
```

Candidate changes use the existing render target, environment snapshot, captured source identity, attempt data and GLES context. The production call remains `drawTransitionOverlay`; `drawFormation` submits the shell and authored water paths with the same elapsed value. No second animation clock or separate demo renderer was introduced.

### Candidate ownership and rendering

| Component | Candidate responsibility |
|---|---|
| `OrbGlyphLiquidTimeline` | Shared KF boundaries, fish release window, particle/flow delay and shell visibility. It consumes the controller time; it does not advance a clock. |
| `OrbGlyphEnergyMeshBuilder` | Resample each authored source path and emit an eight-sided, depth-bearing tube section with varying authored width, color and opacity. |
| `OrbGlyphEnergyStreamRenderer.drawFormation` | In one call, draw the displaced shell surface against the captured environment, then the 38 source-bound flow instances and authored accent path. |
| `OrbGlyphTransitionRenderer.drawSceneObject` | Preserve all fish source meshes through 960ms, then use the existing source dissolve/mask route through 1760ms. |
| `OrbGlyphParticleRenderer.uploadParticles` | Preserve lineage validation on authored input, then change only uploaded fish release times to 960ms; the exported manifest records authored and GPU times. |
| `OrbGlyphStrokeMeshBuilder` / `OrbGlyphStrokeMeshRenderer` | Emit eight-sided capped stroke volumes along the authored centerlines; preserve width profile, formation order and KF timing, shade their actual normals, and use a shallow camera tilt/depth buffer. |
| `OrbGlyphFinalRenderer` | Starts after KF05 at 26% support opacity; it no longer supplies the only visible glyph body during KF04–KF05. |

The accepted four-fish static mesh, topology, mesh binding, camera and static draw path are untouched by this candidate. Dynamic fish meshes use the original production draw path; their release timing is adjusted only while the transition is active.

The overlay snapshots and restores every touched texture unit (0–11), including the new shell environment sampler on unit 9 and the existing final-material samplers on units 10–11. Draw order is emitted in the per-frame visual diagnostic record so a production capture can confirm the continuous surfaces remain above the particle accents.

## Known candidate limits and open gates

- The shell is a displaced triangulated membrane with an opening wedge, T0 environment sampling and Fresnel/specular shading. It is not yet a two-sided thick liquid volume and does not simulate surface tension or conservation of fluid mass.
- Flow uses the frozen authored centerlines and their release fronts. The tube geometry adds true cross-sectional depth, but the centerlines themselves are not generated by a real-time fluid solve or deformed from a shell boundary.
- Glyph strokes are capped 3D tubes around the authored stroke centerlines. The generic full-glyph material still supplies supporting fill at low opacity; a measured comparison is needed to tune its role and establish whether more continuous flow-to-stroke geometry is needed.
- No frame, video, APK or GPU result is claimed for this candidate. The local Gradle wrapper could not download Gradle (`UnknownHostException: services.gradle.org`); no `gradle`, `kotlinc`, `adb` or Android emulator command is available in this environment. The Cloud desktop inventory also contains no Android Studio/emulator.
- The accepted Huawei static four-fish result is user-reported and remains the protected baseline. It does not qualify this candidate's transition fish or the new shell/volume shaders.

## Gate status

| Gate | Status |
|---|---|
| Main and frozen master identity | `PASS_SOURCE_AUDIT` |
| Static four-fish renderer and mesh assets unchanged in candidate diff | `PASS_DIFF_AUDIT` |
| Shared KF timeline and KF03 fish gate in CPU code | `IMPLEMENTED_NOT_BUILT` |
| Energy and glyph volume mesh contracts | `IMPLEMENTED_NOT_BUILT` |
| Focused unit tests | `NOT_RUN` — Gradle unavailable in environment |
| Candidate Android build and ARM64 APK | `NOT_RUN` |
| Six actual production frames and continuous 3200ms video | `NOT_RUN` |
| API36 / real GPU | `NOT_RUN` |
| Huawei CMS-AL20 transition visual QA | `DEVICE_VISUAL_QA_PENDING` |

The V3.1 acceptance contract remains unchanged. This audit is a traceable candidate checkpoint, not Goal completion or a high-fidelity visual pass.
