# TEST REPORT — P0-03 V1.3

**Source commit:** `cf0c1b343ba7823bf81ab6202599b2f2a122bedf`
**Command:** `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest --offline --continue`
**Environment:** JDK 21.0.13, Gradle 9.3.1, Robolectric 4.18.1, API 36 sandbox, no GPU, no device.

## Result

| Metric | Value |
|---|---:|
| Tests executed | 333 |
| Failed | 1 |
| Skipped | 1 |
| Passed | 331 |

Compared with the previous round (322 tests, 1 failed, 1 skipped) this round **adds 11 tests and
introduces no new failure**.

## The one failure is pre-existing and untouched

`com.example.AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss`

- Fails on `docs/v3/AI_ORB_V3_2_VISUAL_LOSS.json` line 140 (`E05_emeraldCentroid_le_004D`).
- Five offline gates are recorded as failing in that file:
  `E05_emeraldCentroid` 0.0413 > 0.04, `E06_sapphireAreaRelErr` 0.2755 > 0.15,
  `E06_sapphireCentroid` 0.0862 > 0.04, `E07_aquaAreaRelErr` 0.2039 > 0.15,
  `E07_aquaCentroid` 0.1261 > 0.04.
- This is a **Tab 1 Orb V3.2 crystal-resident geometry defect**, unrelated to Tab 3 and not caused by
  this round. It is left failing on purpose: deleting the test, flipping `pass` to `true` or relaxing
  the thresholds would be falsification. It stays as an open P1 item.

The skipped test is `R14RealCaptureEvidenceReplayTest` (requires real capture evidence that only a
GPU run can produce).

## New tests in this round (11)

| Test class | Count | What it proves |
|---|---:|---|
| `OrbGlyphGlyphMaskPrewarmCacheTest` | 8 | full-catalog prewarm, ownership transfer, pixel-identical to inline build, refill, idempotency, honest miss reasons, bounded eviction, bitmap release |
| `OrbGlyphClickMaskResolutionTest` | 2 | the click path really consumes the cache (`hitCount == 1`, `missCount == 0`) and reports a cold miss honestly while still producing a valid mask |
| `GlyphPrewarmCostProbeTest` | 1 | measurement harness; asserts structure only, never a timing threshold (timings are machine dependent) |

## What these tests cannot prove

- No GL, no GPU: the shader-driven six-frame visuals are still `NOT_RUN`.
- No emulator and no `/dev/kvm` in this environment, so no instrumentation run and no on-device
  frame capture. `DEVICE_QA_PENDING`.
- The 5 s READY budget is not re-measured; only CPU cost of the glyph path is measured here.
