# Work P0-02 R1.1 functional test report

**Task:** `WATER_WORLD_V21_HIGH_FIDELITY_PRODUCTION_P0_02_R1_1`
**Repository:** `pan277942135/AI-Orb-Demo`
**Starting Main:** `4543f54dc5dc38a5b433fa9f32897b6724e4d574`

## Results

- Frozen archive preflight: **PASS** — 65 assets, 56 bindings, 11 stages, 5 optical nodes, source texture hashes verified, master image not texture-bound.
- Production visual resource tests: **PASS** — version/SHA/size, 46 object behaviors, 38 bindings, 15 authored path candidates, 43 stroke chains, eight material fields, and all 15 catalog glyph masks.
- Runtime-model tests: **PASS** — 38 group bindings, 14 bound authored routes, 46 dissolve objects, 32,768 deterministic particle lineage rows, current-mask anchors, continuous authored-stroke coverage, and six-frame energy visibility through KF06.
- Focused rendering-contract tests: **PASS** — directed dissolve front, shader uniform use, timeline contract, and no-feedback consumer guards.
- Full unit suite: **285 passed / 286 total; one pre-existing failure**: `AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss` at `AIOrbV32ReferenceFittingTest.kt:140`. The existing E05 hard threshold is unchanged. No P0-02 tests failed.
- `compileDebugKotlin`: **PASS**.
- `compileDebugAndroidTestKotlin`: **PASS**.
- `lintDebug`: **PASS** (existing warnings remain; see XML/HTML reports).
- `assembleDebug`: **PASS**.
- `assembleAndroidTest`: **PASS**.
- API36 runtime, physical-device run, GPU screenshot review, and three-run multi-species check: **NOT RUN in this workspace** because `adb` and `emulator` are absent. This is recorded as `DEVICE_RUNTIME_INFRA_BLOCKED`; no visual runtime evidence is represented as passing.

## Commands

```text
./gradlew :app:tasks --all
./gradlew :app:testDebugUnitTest --stacktrace
./gradlew :app:compileDebugKotlin :app:compileDebugAndroidTestKotlin :app:lintDebug :app:assembleDebug :app:assembleAndroidTest --stacktrace
```

The task list confirms `:app:assembleAndroidTest` as the AndroidTest assembly task. JUnit XML and build/lint logs are included beside this report.
