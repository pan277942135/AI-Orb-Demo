# R1.1 Local Verification Report

## Focused source and integration coverage

- Final filtered selection: 58 tests passed; 0 failures; 0 errors.
- Included `OrbV3AssetPathResolverTest`, `OrbV3AssetManifestContractTest`, `OrbVolumeTexture3DGenerationTest`, production AssetManager staging, fingerprint-registry negatives, V3 asset/decoder coverage and the existing OrbGlyph readiness/prewarm tests.
- Exact `.github/workflows/water-world-work16-android.yml` filter rerun: 174 tests passed; 0 failures; 0 errors, with `:app:lintDebug` successful.
- The new stale-generation test delayed one decode until a newer generation had reported success, then verified the old callback did not replace the current report.
- The staging integration test verified real APK AssetManager reads for all 35 assets, all 56 draw-binding identities, the three maps, and exact legacy path+bytes Core Volume aggregate SHA256.

## Required build matrix

The final build/test run completed successfully for:

- `:app:compileDebugKotlin`
- `:app:compileDebugAndroidTestKotlin`
- `:app:assembleDebug`
- `:app:assembleAndroidTest`
- `:app:compileReleaseKotlin`
- `:app:lintDebug`

The final matrix log is `artifacts/p0-v2.0/logs/r1-1-final-build-matrix.log`.

## Full unfiltered testDebugUnitTest

- Command: `./gradlew :app:testDebugUnitTest --no-daemon --console=plain`
- Final run: 279 tests completed; 278 passed; 1 failed; 0 errors; 0 skipped.
- Only failure: `AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss` at `AIOrbV32ReferenceFittingTest.kt:140`.
- Frozen source value: E05 emerald centroid = 0.0413; the unchanged threshold is 0.04. The visual-loss JSON also records E06/E07 hard gates as failed.
- This task changed neither those reference assets, the visual-loss JSON, nor the threshold. The test was kept in the full suite; it is not in the repository's filtered CI selection.
- Full-suite log: `artifacts/p0-v2.0/logs/r1-1-final-full-suite.log`.

## Device runtime

- Robolectric API 36 validates AssetManager staging and Android WebP decoding; this does not represent a physical device GPU run.
- Physical API 36 GLES Core Volume upload, all 82 GPU captures, atlas GPU readback and visual acceptance: **NOT_RUN**. No Android GPU device is attached to this hosted environment.
