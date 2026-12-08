# Baseline Report — P0-03 V1.2

**Repository:** `pan277942135/AI-Orb-Demo`
**Handover Main SHA:** `6de0154cc0440c37161c3a121b57f48d8226f1bb`
**WorkBuddy HEAD after this round:** `3f4ecd750ff96202198b0611920dd044cc1c262b`

## 1. Environment Recovery (from zero)

| Item | Value |
|---|---|
| JDK | Temurin 21.0.13.1+2 (`/opt/jdk21`) |
| Gradle | 9.3.1 via repo wrapper (downloaded on first run) |
| AGP / Kotlin | 9.1.1 / 2.4.21 (unchanged from repo) |
| Android SDK | installed fresh: platform-tools, `platforms;android-36`, `platforms;android-36.1`, `build-tools;36.0.0`, `build-tools;36.1.0` |
| compileSdk | 36.1 (`compileSdk { version = release(36) { minorApiLevel = 1 } }`) |

Environment obstacles found and resolved (outside the repo, no source change):

1. `/root/.gradle/init.gradle` shipped with the sandbox was syntactically invalid
   (`mavelCentral()`, unquoted URL). It was removed; the repo's own
   `settings.gradle.kts` repositories (`google()`, `mavenCentral()`) are used unchanged.
2. `debug.keystore` is git-ignored and absent, so `:app:validateSigningDebug` failed.
   A standard Android debug keystore was generated locally (`androiddebugkey`, store/key
   password `android`). It is **not** committed.

## 2. Baseline Build

| Step | Result |
|---|---|
| `:app:assembleDebug` | SUCCESS — 45,809,443 bytes, SHA-256 `11a339f9cd5adfb08268c8cd162757263fccfaea7575062d4ff481a2aa97f83f` |
| `:app:assembleDebugAndroidTest` | SUCCESS — 1,189,975 bytes |
| `:app:testDebugUnitTest` | 322 tests, 1 failed, 1 skipped |
| `:app:lintDebug` | see `LINT_REPORT.txt` in the evidence bundle |

## 3. Baseline Failure Register

| # | Test | Classification | Status |
|---|---|---|---|
| F1 | `AIOrbV32ReferenceFittingTest#v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss` | Pre-existing AI Orb V3.2 visual-fit failure (E05/E06/E07), documented in the task book as out of scope | **Still failing** — not masked, not skipped, thresholds untouched |
| F2 | `TransitionObjectCompositorTest#gpuStencilPrepassUsesContinuousDirectedFrontWithBoundedEdgeNoise` | Caused by the P0-1 dissolve shader change (test asserted the old fixed `0.035` noise and `progress` smoothstep) | Fixed by re-specifying the contract test for the authored-curve shader (stricter: LUT sampling, residual band, bounded tear) |
| F3 | `OrbGlyphTransitionContractTest#t10_transitionShadersHaveNoDeadUniformsOrForbiddenTransitionReads` | Caused by P0-2 (a declared-but-unread `uPhase` uniform and the `GL_TRIANGLE_STRIP` assertion) | Fixed: dead uniform removed from shader and renderer; assertion upgraded to indexed `GL_TRIANGLES` |

F2/F3 were introduced by this round's own changes and were fixed in the same round. No
pre-existing failure was converted into a skip, and no acceptance threshold was lowered.

## 4. Verified Production Gaps (against real code, not class names)

| Claim in task book | Verified in code | Evidence |
|---|---|---|
| `shapeRetentionCurve` never parsed | TRUE | `VisualObjectBehavior` only held `particleReleaseCurve` as a raw `JSONObject` |
| `timeAtDissolveFront` uses fixed `inverseSmoothstep` | TRUE | `TransitionRuntimeModels.inverseSmoothstep` |
| Dissolve shader drives a linear wipe | TRUE | `OBJECT_DISSOLVE_STENCIL_FRAGMENT` used `uProgress * (1 - residual)` |
| Energy streams de-duplicated by `authoredPathId` | TRUE | `upload()` used `unique.putIfAbsent(pathId, ...)` → 14 instances instead of 38 |
| Energy vertex layout is 8 floats / 2D | TRUE | `FLOATS_PER_VERTEX = 8`, `z = 0` in the vertex shader |
| `GOLD_FLOW_03` unbound | TRUE | 15 paths, 14 distinct bound path ids, `GOLD_FLOW_03` has no binding |
| 43 strokes have no geometry | TRUE | `GLYPH_STROKES.json` parsed, but only a Voronoi R8 `strokeProgress` texture was drawn |
| `servicePrewarm()` sets READY after atlas upload | TRUE | `prewarmState = "READY"` immediately after `uploadAtlas` |

Additional finding not in the task book: the R2.1 "16 floats" vertex contract is arithmetically
inconsistent with its own attribute list (18 floats). Resolved explicitly in code, JSON, docs and tests.
