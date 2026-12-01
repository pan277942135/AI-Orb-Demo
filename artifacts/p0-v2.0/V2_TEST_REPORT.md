# Work P0 V2.0 Test and Build Report

**Current source base:** `4acbe1971bbb25063d8e453e3e02e6f4ab8d77f4`
**Repository:** `pan277942135/AI-Orb-Demo`, `main`
**Validation status:** software validation complete with one reproduced baseline visual failure; Exact-HEAD Actions run is pending commit and dispatch.

## Test results

| Run | Result | Evidence |
|---|---|---|
| Full Unit/Robolectric suite | 263 tests; 262 passed; 1 failed; 0 errors; 0 skipped | `reports/local-full-junit/` |
| Required Work 1.6 / OrbGlyph CI filter | 153 tests; 153 passed; 0 failures/errors | `reports/ci-filtered-junit/` |
| New runtime-focused selection | Gradle `BUILD SUCCESSFUL` | `logs/targeted-v2-final.log` |
| AndroidTest compile + assemble | PASS | `logs/build-verification-v2-final.log` |
| Release Kotlin compile | PASS | `logs/build-verification-v2-final.log` |
| Debug Lint | PASS; 184 Warning, 0 Error, 0 Fatal | `reports/lint/` |
| Debug APK assembly | PASS | `logs/build-verification-v2-final.log` |

### Reproduced frozen baseline failure

`AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss` fails on both the starting source and candidate at the unchanged assertion on line 140. The failing gate is `E05_emeraldCentroid_le_004D`: value `0.0413`, threshold `0.04`, `pass=false`. The visual-loss JSON SHA-256 is `5d14d12d5f24e23b91799cea7e5fbde4bb7ccc1b2330553ab7429566eddf0390` in both source trees; the test file is byte-identical to the starting tree. The frozen threshold, test and reference asset were not changed. Baseline XML/HTML and candidate full-suite XML are retained under `reports/baseline-comparison/` and `reports/local-full-junit/`.

## Lint baseline comparison

Baseline and candidate each report 184 warnings, zero errors and zero fatal issues. Comparing normalized `(severity, issue id, message, repository-relative file)` keys found **0 new warning keys** and 0 removed keys. Baseline and candidate XML/HTML are in `reports/lint/`; the baseline task output is `logs/baseline-lint-v2.log`.

## Local APK identity

- File: `AI-Orb-Demo-P0-V2.0-debug.apk`
- Size: `46,271,138` bytes
- SHA-256: `add1c221088dd113bd8bd297352bf3c93d9d3b02b118e72099df8f2070401197`
- Package: `com.aistudio.aiorbdemo.vxkrmq`
- Version: `1` / `1.0`
- Build tools: Android 36.0.0
- Signature: `apksigner verify` passed
- DEX: required production implementation classes present; unit-test classes absent
- APK assets: frozen sources present; QA master and storyboard images absent

This local APK is a build-validation artifact. The deliverable APK must be rebuilt by GitHub Actions at the final Main SHA and its exact-SHA identity replaces this local identity.

## Device boundary

No emulator, API 36 managed device, connected AndroidTest, physical GPU capture or Huawei device visual run was executed. GPU driver behavior, actual 82-item capture, frame-time/PSS measurements, ANR and final Chinese glyph appearance remain `DEVICE_QA_PENDING`.
