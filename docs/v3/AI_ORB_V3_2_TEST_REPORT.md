# AI Orb V3.2 — Verification Status

**Updated:** 2026-12-10

**Reference master:** `public/assets/aistudio/____________910d1531.png` (`1254 × 1254`, SHA-256 `910d15313b39ee2afa277356c46290e2cb7739b80a60e9ab4efaa14a29d74122`)
**Real GPU status:** `PENDING_REAL_GPU_CAPTURE`

## Current status

The offline V3.2 fit and generated WebP assets pass the frozen 17 hard gates. Exact-HEAD Android CI is still required to verify the updated runtime configuration and APK. No GPU or device visual pass is claimed.

The previous version of this report described a different generated configuration and claimed a 77/77 Gradle pass without an exact Main SHA. The auditable exact-head CI run for Main `3b45166b59cc8b931fa3b6f35c19723c5a336c02` completed 358 tests with one failure at `AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss`: the checked-in fit had E05 centroid error `0.0413D` and E06/E07 area/centroid errors above their frozen limits. Those thresholds remain unchanged.

The current source fit was rerun from the locked master and its outputs were regenerated. A new exact-head Android CI run for that repaired source is pending.

## Offline verification on current workspace changes

| Check | Result |
|---|---|
| `tools/orb-v3-generator/fitting/optimize_reference_scene.py` | PASS, stages A–E and 17/17 offline hard gates; `L_total=0.11547` |
| `tools/orb-v3-generator/generate_orb_volume.py` + `generate_manifest.py` | PASS, 32 slices and updated SHA-256 manifest |
| `validate_webp_assets.py` | PASS, 35/35 assets |
| `validate_volume_continuity.py` | PASS; max adjacent alpha MAE `0.0288`, upper sphere mean alpha `0.1901` |
| `fitting/validate_fit.py` | PASS, decoded WebP E03 `2.6%`, E05 `6.0%`, E06 `11.5%`, E07 `2.0%`; 360° loop error `0.000000` |
| `test_v32_closure_gates.py` | PASS; 10/10 negative gates rejected, canonical/WebP probes and crystal-lens geometry passed |

The regenerated config SHA-256 is `98123fac41021dd408db2b0b288cf8566f6f06d413e6a1d0ae313c973e5cc758`. The decoded WebP checks are CPU verification; they do not substitute for rendering the Android GLES scene.

## Real-device GPU review

Install the exact-head V3.2 debug APK on an Android GLES 3.0 device, export the six-frame GPU evidence package from the diagnostics panel, and compare `REFERENCE_LOCKED_FRAME_GPU.png`, `CAVITY_ONLY_GPU.png`, `FLUID_VOLUME_ONLY_GPU.png`, `RIBBONS_ONLY_GPU.png`, `GLASS_ONLY_GPU.png`, and `FULL_RENDER_GPU.png` against the locked master. Keep status at `PENDING_REAL_GPU_CAPTURE` until actual GPU frames and review are recorded.
