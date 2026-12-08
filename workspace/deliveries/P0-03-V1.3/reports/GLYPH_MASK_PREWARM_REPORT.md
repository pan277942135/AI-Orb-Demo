# GLYPH MASK PREWARM — measured cost and click-path elimination

**Round:** `P0-03-V1.3`
**Source commit:** `cf0c1b343ba7823bf81ab6202599b2f2a122bedf`
**Environment:** Robolectric 4.18.1, `@GraphicsMode(NATIVE)` (real Skia CPU rasteriser), API 36 sandbox, no GL, no device.

## 1. Problem under investigation

`WaterWorldPreviewActivity.triggerOrbGlyphTransition` used to call
`OrbGlyphTextMaskFactory.createMask(...)` **inside the click path**
(`activeAttemptStage = "GLYPH_PREPARATION"`). That work is pure CPU: font bytes + SHA-256
verification, `drawText` onto a 1024x256 ARGB canvas, SDF sweep, skeleton/fill sampling, and for
Crucian the authored 43-stroke progress map.

Without a device this cost had never been measured, so "the click still pays for resource
preparation" (unfinished item 3 of the previous round) could only be described, not quantified.

## 2. Measurement (real numbers, not estimates)

Harness: `app/src/test/java/com/example/waterworld/transition/GlyphPrewarmCostProbeTest.kt`.
One warm-up run, then 5 timed runs per species; median reported.

| Species | Text | Median ms | Bytes |
|---|---|---:|---:|
| bighead_carp | 鳙鱼 | 99.9 | 566,526 |
| black_carp | 青鱼 | 98.7 | 516,536 |
| catfish | 鲶鱼 | 113.9 | 555,590 |
| channel_catfish | 叉尾鮰 | 109.8 | 663,222 |
| chinese_perch | 鳜鱼 | 353.2 | 755,842 |
| **crucian_carp** | **鲫鱼** | **194.7** | 894,566 |
| culter | 翘嘴鱼 | 104.3 | 630,102 |
| grass_carp | 草鱼 | 108.3 | 516,536 |
| redfin_culter | 红梢 | 100.6 | 555,590 |
| silver_carp | 白鲢 | 103.1 | 555,590 |
| snakehead | 黑鱼 | 105.6 | 555,590 |
| striped_bass | 鲈鱼 | 97.0 | 555,590 |
| tilapia | 罗非鱼 | 103.4 | 663,222 |
| white_amur_bream | 鳊鱼 | 104.7 | 663,222 |
| yellow_catfish | 黄骨鱼 | 101.0 | 630,102 |

- **Catalog total (median sum): 1,810.9 ms**
- **Catalog total resident bytes: 9,155,759 (~9.16 MB)**
- Worst single species: `chinese_perch` at 353 ms (Crucian with authored strokes: 195 ms)

These are desktop-class CPU numbers. A phone SoC is typically slower per core, so the click-path
cost on `HUAWEI CMS-AL20` is expected to be **at or above** this range. `DEVICE_QA_PENDING`: the
exact device number still has to come from the user's real run.

## 3. What changed

New production class `OrbGlyphGlyphMaskPrewarmCache` (transition package):

| Property | Implementation |
|---|---|
| Build timing | starts right after asset staging, 3 low-priority (`NORM_PRIORITY - 1`) daemon threads |
| Determinism | mask is a pure function of `(text, assets, authoredStrokes)`; a test asserts the cached mask is array-identical to a fresh inline build |
| Ownership | `take()` removes the entry and transfers ownership; the attempt recycles it as before |
| Memory | bounded LRU, `DEFAULT_MAX_CACHED_MASKS = 15`, `estimatedBytes` reported, `recycleAll()` on destroy |
| Honesty | a miss is recorded with an exact reason (`NOT_PREWARMED` / `BUILD_IN_FLIGHT` / `ALREADY_CONSUMED` / `BUILD_FAILED` / `EVICTED`); the click then falls back to the original inline build |
| Repeat clicks | the terminal transition callback schedules a background refill of the consumed species |
| Evidence | every hit/miss writes `GLYPH_MASK_CACHE_HIT` / `GLYPH_MASK_CACHE_MISS` into `orb_click_runtime_events.jsonl` with the full cache JSON |

Click path after this change: `resolveClickGlyphMask(...)` → cache hit ⇒ **0 ms** rasterisation;
cache miss ⇒ previous behaviour plus a reported reason. No visual change: the pixels are identical
by construction and by test.

## 4. What is still NOT done (honest status)

- The 5 s READY budget was **not re-measured**; this round removes ~1.8 s of *post-click* CPU but the
  prewarm wall-clock has to be confirmed on the device.
- The particle buffer build (`OrbGlyphParticleData.build`) still runs after the click because it
  depends on the per-attempt GL source capture. It remains the largest known post-click cost and is
  the next target.
- GPU runtime, six-frame visual acceptance and device QA are unchanged: `NOT_RUN` / `DEVICE_QA_PENDING`.
