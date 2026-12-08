# Test Report — P0-03 V1.2

Command: `./gradlew :app:testDebugUnitTest` (JDK 21, Gradle 9.3.1, `--no-daemon`)

| Metric | Value |
|---|---|
| Tests executed | 322 |
| Failures | 1 |
| Skipped | 1 |
| New tests added this round | 26 |

## Failing test (pre-existing, out of scope)

`com.example.AIOrbV32ReferenceFittingTest#v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss`

This is the documented AI Orb V3.2 E05/E06/E07 visual-fit failure. Its reference thresholds were not
touched and it was not converted to a skip.

## New contract tests

| Suite | Tests | What it locks down |
|---|---|---|
| `ObjectDissolveCurveContractTest` | 8 | both curves parsed for 46/46 objects, key validation, bounded continuity, exact inverse, RG8 LUT packing vs CPU sampling, runtime track binding, malformed-curve rejection |
| `EnergyPathMeshContractTest` | 7 | 18-float/72-byte layout + attribute offsets vs shader locations, 15 paths / 38 instances / 14 templates, `GOLD_FLOW_03` accent, unit-length orthogonal frames, 3D depth range, non-degenerate indices, deterministic per-instance phase, arc-length sampling |
| `GlyphStrokeMeshContractTest` | 11 | 43/43 meshes with 27+16 character split, short-stroke expansion preserving anchors, width resampling, monotonic formation windows, no retraction across the timeline, junction resolution, canvas coverage, 12-float layout, material/environment sampling, along-stroke reveal |

## Updated contract tests

- `TransitionObjectCompositorTest#gpuStencilPrepassUsesContinuousDirectedFrontWithBoundedEdgeNoise`
  now asserts the authored-curve shader (LUT sampling, residual band, bounded tear) instead of the
  removed fixed `0.035` noise, and asserts the LUT upload path exists.
- `OrbGlyphTransitionContractTest#t10_...` now asserts indexed `GL_TRIANGLES` +
  `GL_UNSIGNED_SHORT` and that `GL_TRIANGLE_STRIP` is gone, instead of requiring the old strip path.

Both updates tighten or re-target the contract; neither lowers a threshold.

## Not run

- Instrumented `connectedAndroidTest`: no device/emulator available (the task book records the
  API36 QEMU `SIGSEGV`/`-11` `EMULATOR_PROCESS_EXIT` failure). `AI-Orb-Demo-P0-03-V1.2-androidTest.apk`
  is built and ready to run on the user's device.
