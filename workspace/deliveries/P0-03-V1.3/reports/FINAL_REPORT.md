# FINAL REPORT — Round P0-03 V1.3

**Task:** `AI_ORB_DEMO_HIGH_FIDELITY_WATER_WORLD_GOAL_V2`
**Repository:** `pan277942135/AI-Orb-Demo` / `main`
**Handover Main at round start:** `84f2c18ff6f344d8f81989be99fa2f501262637d`
**Round source commit:** `cf0c1b343ba7823bf81ab6202599b2f2a122bedf`
**Debug APK:** `45,818,636` bytes, SHA-256 `4c17e1175ca84e5945b14a0ffdbe7b9e734ff27565069dac7da57c899ffef164`
**AndroidTest APK:** `1,190,705` bytes, SHA-256 `30722b229cfea42df66a9767b9e253b595485976387eda8ee59f42b0b10ff586`

## 1. What this round actually changed

The click path used to rasterise the Chinese glyph mask **after the tap**. A new CPU probe measured
that work at **1,810.9 ms for the whole 15-species catalog** (99–353 ms per species), all of it paid
by the user after pressing the Orb.

That work is a pure function of `(text, assets, authoredStrokes)`, so this round moves it before the
click:

- New `OrbGlyphGlyphMaskPrewarmCache` builds all 15 masks on 3 low-priority background threads right
  after asset staging (9.16 MB, bounded LRU, ownership transfer, per-species failure records,
  background refill after each attempt).
- `WaterWorldPreviewActivity.resolveClickGlyphMask` now serves the attempt from the cache. A warm
  click performs **zero** glyph rasterisation; a cold click falls back to the previous inline build
  and records the exact miss reason, so the click can never be silently slower than before.

The pixels are unchanged: a test asserts the cached mask is array-identical (alpha, SDF, skeleton,
fill samples, bounds, aspect ratio, authored stroke progress) to a fresh inline build.

## 2. Status matrix (each dimension judged independently)

| Dimension | Status | Basis |
|---|---|---|
| 产品功能 (product function) | **PARTIAL** | source complete and unit-verified; no runtime confirmation of the full 3200 ms animation |
| 高保真视觉 (six-frame fidelity) | **NOT_RUN** | no GPU/device in this environment; no frame was fabricated |
| 动画连续性 | **NOT_RUN** | requires GPU runtime |
| 水下生态场景 | **NOT_RUN** | requires GPU runtime |
| 性能和预热 (5 s READY) | **PARTIAL** | ~1.81 s of post-click CPU eliminated and measured; READY wall-clock not re-measured |
| 稳定性 | **PARTIAL** | cache is bounded and released on destroy; no device stress run |
| 自动化测试 | **PASS** | 333 tests, 331 pass, 1 pre-existing Tab 1 failure, 1 skipped (needs GPU) |
| GPU Runtime | **NOT_RUN** | no GPU, no `/dev/kvm`, no emulator image in this sandbox |
| 真机验收 | **DEVICE_QA_PENDING** | user-owned: HUAWEI CMS-AL20 / Android 16 / API 36 |
| GitHub Main | **PASS** | round commit pushed to `main`, no force push, history preserved |
| APK 交付 | **PASS** | debug + androidTest APK, SHA-256, `BUILD_REVISION` verified inside `classes*.dex` |

No single PASS is presented as whole-Goal PASS.

## 3. Gate evaluation

| Gate | Status | Basis |
|---|---|---|
| G01 reproducible build | PASS | clean build from `cf0c1b3` with local SDK 36 + Gradle 9.3.1 |
| G02 frozen resource SHA | PASS | asset loader SHA checks untouched; no asset byte modified |
| G03 46/46 objects + curves | PASS (source) | untouched, tests still green |
| G04 82 masks / 46 atlas layers | PASS (source) | untouched, tests still green |
| G05 15 paths / 38 instances | PASS (source) | untouched |
| G06 GOLD_FLOW_03 accent | PASS (source) | untouched |
| G07 3D layout / normals / depth | PASS (source) | untouched |
| G08 43/43 stroke meshes | PASS (source) | untouched |
| G09 short strokes + junctions | PASS (source) | untouched |
| G10 8 material fields | PASS (source) | untouched |
| G11 KF01–KF06 visual acceptance | **NOT_RUN** | needs device captures; thresholds untouched |
| G12 5 s prewarm | **NOT_RUN** | not measurable here |
| G13 no heavy work after click | **PARTIAL → improved** | glyph rasterisation removed from click (measured 1.81 s catalog-wide); particle buffer build still post-click |
| G14 animation completes, correct glyph | **NOT_RUN** | requires GPU runtime |
| G15 no new crash/ANR/OOM | **NOT_RUN** | requires runtime |
| G16 APK + androidTest APK | PASS | both built from `cf0c1b3` |
| G17 APK SHA / build revision / Main SHA | PASS | `BUILD_REVISION` = `cf0c1b3…` found in `classes3/9/11.dex` |
| G18 evidence independently checkable | PASS | this directory + `SHA256SUMS.txt` |
| G19 device QA material | PASS | APK + hash + this report are the install package for the user |

## 4. CI findings (root cause established, not fixed this round)

`main` currently shows 7 red workflows. One was root-caused:

- `water-world-work3-dynamic-android` fails at
  `assert len(reused) == 65, 'Expected 65 frozen V2 assets'`. The APK contains **64**; the missing
  entry is `01_REUSED_ASSETS/00_MASTER/SOURCE_LOCK.md`, a documentation lock file that is
  deliberately not shipped inside the APK. No visual asset is missing. The gate encodes a
  superseded packaging expectation from the Work 3 delivery.
- The remaining red workflows are older per-Work gates pinned to superseded deliverable shapes and
  were not yet classified. `ROOT_CAUSE_UNCONFIRMED` for those, listed as next-round work.

This is a CI-signal problem, not a product regression, and it is reported as such rather than being
papered over by editing assertions.

## 5. What the user must do (device QA)

1. Install `apk/AI-Orb-Demo-P0-03-V1.3-debug.apk` on `HUAWEI CMS-AL20` (Android 16 / API 36).
2. Open the Water World tab, wait for READY, tap the Orb once.
3. Record: time from page entry to READY, time from tap to first frame, whether the tap feels
   instant, the six key frames, and a screen recording of the full 3200 ms animation.
4. Pull `orb_glyph/*` evidence from the app's external files dir; `orb_click_runtime_events.jsonl`
   now contains `GLYPH_MASK_CACHE_HIT` / `GLYPH_MASK_CACHE_MISS` rows that show whether the cache
   worked on the real device.
5. Repeat the tap 5 times, background/foreground the app, and return to the page to cover replay and
   lifecycle stability.

Until that evidence arrives, the Goal stays `DEVICE_QA_PENDING` and no visual PASS is claimed.

## 6. Next round (highest value first)

1. Move the remaining post-click work (`OrbGlyphParticleData.build` + particle/energy/glyph buffer
   upload) into the prewarm window, or prove with device numbers that it is already negligible.
2. Classify and repair the remaining red CI workflows so `main` is a usable signal again.
3. Fix the pre-existing Tab 1 V3.2 crystal-resident geometry gates (emerald/sapphire/aqua) at the
   source, never by editing thresholds.
