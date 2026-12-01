# Work P0 R1 implementation report

**Task ID:** `AI_ORB_GLYPH_P0_R1_RUNTIME_CLOSURE_V1`
**Repository:** `pan277942135/AI-Orb-Demo`
**Branch:** `main`
**Status:** `PARTIAL`

## 1. Main and frozen baseline

- Starting Main SHA: `eaddb93215fe1e502ce3c206677ddd459122282a`.
- All changes were made on local `main`; no branch was created.
- Frozen Water World, particle, energy-stream, font, and visual-loss contracts were left unchanged.
- The known V3.2 baseline failure and all five measured gate values are recorded in [R1_BASELINE_AUDIT.md](R1_BASELINE_AUDIT.md).
- Final local commit, remote Main result, and hosted CI result are recorded in the matching static evidence manifest after commit.

## 2. Changes made

### Snapshot and trigger flow

- Added `TransitionSceneSnapshot` with the frozen T=0 frame, all 56 live binding transforms, scene/context generations, resource version, sphere/canvas geometry, presented frame ID, binding fingerprint, and content fingerprint.
- Orb Glyph trigger pauses dynamic playback, switches to the static T=0 reference frame, waits for the next presented frame, and only then locks the snapshot and starts source capture.
- Source masks and EnvironmentKeep capture use the locked frame. Cache identity includes scene generation, GL context generation, resource version, binding fingerprint, and snapshot fingerprint. A changed identity rejects reuse.
- Playback state is restored on terminal callbacks; transition time pauses across Activity pause/resume, and lost-context renderers abandon handles without issuing deletes against the replacement context.

### Source capture and lineage

- The source registry keeps the frozen 56 binding partition, 50 regular captures, 32 CoreVolume spatial slices, 5 resident unions, 13 separately identified segments, 38 groups, and 10 EnvironmentKeep IDs.
- Capture requests and readbacks carry transition IDs and snapshot fingerprints. The GL bridge services at most one GPU readback per rendered frame; CPU conversion, histogram, PNG, and SHA work runs off the GL thread.
- A preparation deadline and cancellation callback are checked before capture and during CPU processing. Cancelled processing removes an incomplete PNG. Capture progress records include numeric remaining deadline, current item, status transitions, error code, counts, and duration.
- Particle lineage stores object/group/segment/mask/sample IDs, sample count and coordinates, CoreVolume Z/slice, target coordinates, and deterministic seed. The frozen 32,768 particle budget, 38 streams, and minimum group allocation remain unchanged.

### Dissolve, glyphs, and evidence

- The dissolve shader accepts 46 per-object progress values. Fish alpha and projected coverage identities, resident segment identities, and CoreVolume slice lineage are retained in the manifests and particle data.
- Glyph generation validates the frozen font hashes and real glyph coverage, computes Alpha/SDF masks, and uses deterministic Zhang-Suen thinning for skeleton samples. All 15 catalog names are exercised by the R1 glyph test; `鮰` remains mapped to Noto Sans SC.
- Terminal transitions share `finalizeTransitionEvidence`; runtime logs, phase-2 terminal manifest, glyph validation, SHA manifest, and terminal callback are ordered so ZIP export follows terminal evidence writing. The exporter checks terminal state, KF06 for COMPLETE, referenced file hashes, and ZIP contents.

### Material limitation

The current dissolve texture is a single RG8 owner/coverage map. When projected masks overlap, only one owner is retained at a pixel (maximum coverage, deterministic first owner on ties). The implementation therefore cannot prove fully independent removal of every overlapping object layer; a fully occluded object can also fail the owned-sample check. The source identities, per-object schedules, and lineage are implemented, but full independent visual dissolve remains unverified and can fail this ownership constraint. This prevents a `SOFTWARE_RUNTIME_CLOSURE_PASS` claim.

## 3. Test and build results

| Check | Result | Evidence / scope |
|---|---|---|
| R1 glyph tests | PASS, 2 tests | API 34 Robolectric; all 15 frozen species names, glyph/font coverage, SDF/skeleton/fill samples, determinism, and bitmap recycle |
| R1 transition/source tests | PASS, 14 tests | Plain JVM contracts; snapshot identity, 56/38/46/13/32 accounting, particle lineage/budget, per-frame capture limit, pause clock, and CPU cancel gate |
| R1 Evidence exporter test | PASS, 1 test | API 34 Robolectric; COMPLETE fixture → SHA manifest → valid ZIP |
| R1 focused total | PASS, 17 tests | JUnit XML files included in the static evidence ZIP |
| Existing 101-test selector set | NOT RUN on this tree | The selectors include API 36 Robolectric configuration; the task explicitly prohibits API 36 tests. Baseline Main result was 101 passed. |
| Full Unit Test Suite | NOT RUN on this tree | Same API 36 constraint. Baseline Main was 210 passed, 1 pre-existing V3.2 failure; no R1 test or visual-loss contract was changed. |
| `:app:assembleDebug` | PASS | Builds the delivery APK |
| `:app:assembleAndroidTest` / `compileDebugAndroidTestKotlin` | PASS | Compile/package only; instrumentation was not run |
| `:app:compileReleaseKotlin` | PASS | Kotlin compilation only |
| `:app:lintDebug` | PASS | 185 warnings, 0 errors/fatals |
| Frozen Water World archive verification | PASS | 65 source assets, 56 DrawBindings, 11 stages, 5 optical nodes; master not bound as texture |
| API 36 / emulator / instrumented / visual GPU checks | NOT RUN | Explicitly prohibited for this task |

The existing full-suite failure remains `AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss`: its first failed assertion is line 140, `E05_emeraldCentroid_le_004D` (`0.0413` versus `0.04`). The four other pre-existing failed gates and exact values are in the baseline audit.

The original baseline JUnit XML was not retained. The baseline test totals were recorded before R1; the exact failing assertion is identified from the unchanged test source and its measured value from the unchanged baseline JSON.

## 4. APK delivery

The Debug APK was inspected for package identity, resource contents, R1 runtime strings, and absence of a storyboard/master image. The matching final APK identity manifest in the static evidence ZIP records its filename, size, SHA-256, application ID, version, and Main SHA.

## 5. Evidence ZIP

The deliverable is `STATIC_BUILD_EVIDENCE`. It contains the implementation/baseline reports, current focused JUnit XML, Lint report, APK identity and SHA, Main SHA, CI status, and a device-QA pending marker. It is not a runtime transition ZIP and does not claim that the app completed a GPU transition. The Evidence exporter test uses a test fixture; no fabricated runtime capture is delivered.

## 6. Main push and hosted CI

The `gh` client reports that the configured `GH_TOKEN` is invalid. The repository also has an API36 real-GLES workflow that auto-triggers on every push to Main; running it would violate this task's explicit no-API36 constraint. The final delivery manifest records whether a non-forced Main push was possible and the resulting exact-head CI status. No feature branch or PR is used as a workaround.

## 7. Remaining verification

- Confirm dissolve behavior with overlapping source layers on a real device/GPU; no such run was performed.
- Review the runtime `COMPLETE` evidence ZIP produced by an actual device transition; the unit fixture is not runtime evidence.
- Run the existing selector/full unit suite only in an environment permitted to use its configured Robolectric SDK, without modifying the frozen V3.2 failure.
- Complete Main push and hosted exact-head CI if repository credentials and the no-API36 workflow constraint permit them.

## 8. User device QA

Physical-device review is pending. Check the frozen T=0 frame, each OrbCore/fish/resident overlap, 13 resident segment handoffs, 32 CoreVolume Z slices, all KF01–KF06 timings, pause/resume and retrigger behavior, final Chinese glyph layers, and the exported runtime ZIP. Preserve the runtime log, phase-2 manifest, source/capture manifests, glyph validation, runtime SHA manifest, and final ZIP for review.
