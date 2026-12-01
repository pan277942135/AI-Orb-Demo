# Work P0 R1 baseline audit

Task ID: `AI_ORB_GLYPH_P0_R1_RUNTIME_CLOSURE_V1`

Repository: `pan277942135/AI-Orb-Demo`
Target: `main`
Baseline commit: `eaddb93215fe1e502ce3c206677ddd459122282a`

## Repository and frozen contracts

- Local branch was `main`; fetched `origin/main` was the same commit.
- Working tree was clean before R1 changes.
- `AGENTS.md` and `docs/DEVELOPMENT_MAIN_ONLY_POLICY_V1.md` require direct Main-only work, with no feature branch or history rewrite.
- Audited the frozen Phase 1 transition contracts and the V2 runtime implementation report. The V3.2 visual-loss JSON was left unchanged.
- Live registry contract in the source declares 56 DrawBindings partitioned as 29 OrbCore, 4 fish, 13 resident segments and 10 EnvironmentKeep objects; 50 regular masks plus 32 CoreVolume slices; 5 resident unions; 38 particle groups and streams; 32,768 particles.

## Baseline verification

| Check | Baseline result |
|---|---|
| R1 selector set (all `com.example.waterworld.*`, `com.example.WaterWorld*`, `ExistingOrbTabRegressionTest`, `AIOrbIntegrationRobolectricTest`) | PASS, 101 tests, 0 failures |
| Full `:app:testDebugUnitTest` | 210 passed, 1 failed (211 total) |
| `:app:assembleDebug` | PASS |
| `:app:assembleAndroidTest` | PASS (compile/package only; no instrumentation run) |
| `:app:compileReleaseKotlin` | PASS |
| `:app:lintDebug` | PASS |
| Frozen archive check | PASS: 65 reused assets, 56 DrawBindings, 11 stages, 5 optical nodes; no master bound as a texture |

The sole pre-existing full-suite failure is `AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss` at `AIOrbV32ReferenceFittingTest.kt:140`. The failing assertion is `assertTrue(E05_emeraldCentroid_le_004D.pass)`; the unchanged `docs/v3/AI_ORB_V3_2_VISUAL_LOSS.json` has `pass=false`, `value=0.0413`, `threshold=0.04`. The same JSON records four more failed gates:

| Gate | Value | Threshold |
|---|---:|---:|
| `E05_emeraldCentroid_le_004D` | 0.0413 | ≤ 0.04 |
| `E06_sapphireAreaRelErr_le_15pct` | 0.2755 | ≤ 0.15 |
| `E06_sapphireCentroid_le_004D` | 0.0862 | ≤ 0.04 |
| `E07_aquaAreaRelErr_le_15pct` | 0.2039 | ≤ 0.15 |
| `E07_aquaCentroid_le_004D` | 0.1261 | ≤ 0.04 |

R1 does not change that test, the visual-loss JSON, or the five frozen gates. The baseline audit preserved the aggregate test result but did not archive the original JUnit XML. The failing assertion is independently identified from the test source, and the values above come from the unchanged Main JSON. No device/GPU conclusion is implied.

## Audited runtime gaps

1. The source registry creates its own T=0 snapshot while the EnvironmentKeep capture receives the frame snapshot, so there is no single snapshot identity or presented-frame lock.
2. The trigger does not freeze dynamic playback before the first transition frame.
3. The source coordinator loops over all 82 GPU captures synchronously. Readback, pixel analysis, PNG encoding and SHA calculation all happen in that call.
4. The dissolve path uploads one union mask and drives it with a global `uEraseProgress`.
5. Resident particles are sampled from the five unions, losing the source segment identity. Particle vertex data does not retain object, mask or sample lineage.
6. Skeleton sampling selects local SDF maxima instead of a topology-preserving skeleton; `glyphCoverageStatus` is set to `FULL` without checking the font glyph.
7. The successful COMPLETE path records frames but does not finalize runtime evidence or update the Phase 2 manifest.
8. Activity lifecycle and GL context loss do not pause/offset the transition clock; context loss cleanup can reach GL deletion methods for handles from the lost context.

The R1 changes and post-change results are recorded in `R1_IMPLEMENTATION_REPORT.md` after implementation.
