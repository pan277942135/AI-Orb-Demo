# Prewarm Performance Report — P0-03 V1.2

Target: `PAGE_ENTER_TO_READY <= 5000 ms` (R2.1 §05).

## 1. What runs before READY now

| # | Stage | Executes in | Status source |
|---|---|---|---|
| 1 | Shader admission (22 programs) | `WaterWorldStaticRenderer` admission plan | `TransitionPrewarmStageLedger.SHADER_ADMISSION` |
| 2 | Source resource load (56 draw bindings, 46 objects, 38 bindings) | prewarm request | `SOURCE_RESOURCE_LOAD` |
| 3 | Mask capture (82 masks: 50 + 32 core volume slices) | prewarm bridge | `MASK_CAPTURE` |
| 4 | PBO readback (fence, non-blocking) | prewarm bridge | `PBO_READBACK` |
| 5 | Atlas construction (46 lossless R8 layers) | prewarm | `ATLAS_CONSTRUCTION` |
| 6 | GPU upload (atlas + 46-row RG8 curve LUT + 43 stroke meshes geometry) | prewarm | `GPU_UPLOAD` |
| 7 | Production validator (particle lineage) | attempt preparation | `DEFERRED_TO_ATTEMPT` |
| 8 | Immutable `TransitionReadyBundle` commit | attempt preparation | `DEFERRED_TO_ATTEMPT` |

## 2. Honest status

`PREWARM = PARTIAL`.

Stages 1–6 and the calligraphy geometry build genuinely complete before the user clicks, and the
stroke meshes are no longer rebuilt after the click. Stages 7–8 cannot move into prewarm without
changing the public prewarm request contract, because they need the per-attempt glyph mask and the
resolved glyph target rect — both of which are produced by the attempt path today.

The ledger therefore reports them as `DEFERRED_TO_ATTEMPT` instead of claiming a 5 s READY that was
never measured. `servicePrewarm` still sets `prewarmState = "READY"` after stage 6; that state means
"source + atlas + curves + stroke geometry ready", not "full immutable bundle ready".

## 3. What is still required to close P0-6

1. Extend `PrewarmRequest` with the target glyph mask and target rect (both are known before the
   click: the species catalog already fixes 鲫鱼 for `crucian_carp`).
2. Move `OrbGlyphParticleData.build`, the particle/energy/stroke/glyph buffer uploads and
   `TransitionParticleLineageValidator` into `servicePrewarm` after stage 6.
3. Build the immutable `TransitionReadyBundle` in prewarm and make the click a pure
   `reuse(bundle)` path.
4. Measure `PAGE_ENTER_TO_READY` on the HUAWEI CMS-AL20 and attach the timing to the ledger.

## 4. Measurements available in this environment

None. The sandbox has no GPU, no emulator (QEMU SIGSEGV per the task book) and no physical device,
so no `PAGE_ENTER_TO_READY` figure is reported. Reporting a number here would be fabrication.
