# Work P0 V2.0 Implementation Report

## Source changes

The implementation keeps the existing Water World assets, draw bindings, 11-pass render graph, five optical nodes, 46-source dissolve/atlas, resident segments, 32 volume slices, 38 stream groups, glyph fonts and six-frame 3200 ms timeline. Changes are limited to Tab 3 transition runtime, its resource staging, tests, CI delivery and this evidence set.

| P0 | Production repair | Validation evidence | Result |
|---|---|---|---|
| 01 — staging/hash | Background stage registry owns mesh/texture/volume fingerprints; production GL capture uses registry lookups. | `TransitionAssetFingerprintRegistryTest`; source-chain audit. | Implemented; source-audit/software verified. |
| 02 — T0/cache | Deterministic off-screen T0 identity includes scene, GL Context, resources, snapshot, canvas and optics; prewarm has independent frame scheduling. | `TransitionPrewarmAndCapturePipelineTest`, `OrbGlyphReadyBundleGateTest`. | Implemented; software identity verified. |
| 03 — PBO/fence | Full capture identity, two reusable slots, nonblocking polling, copy/unmap cleanup, cancel drain/release and Context Lost abandon. | `TransitionPboReadbackQueueTest`, `TransitionPrewarmAndCapturePipelineTest`. | Implemented; fake-GL verified. |
| 04 — ReadyBundle | Actual production renderer publishes one immutable ReadyBundle only after G01–G20 pass; Activity commits/freeze only after receipt validation. | `OrbGlyphReadyBundleGateTest`; source flow audit. | Implemented; 20 independent negative gates pass. |
| 05 — lineage | Actual particle buffer is joined to source objects, masks, groups, samples, slices/depth and targets before upload. | `TransitionParticleLineageClosureTest`. | Implemented; positive and corrupt-fixture rejection verified. |
| 06 — upload transaction | Particle, stream and glyph uploads stage before ReadyBundle publication and roll back on failure. | `TransitionResourceUploadTransactionTest`. | Implemented; rollback contract verified. |
| 07 — frame/present | One controller frame parameter set drives all consumers; final 3200 ms frame waits for successful Present submission before COMPLETE. | `OrbGlyphReadyBundleGateTest`, `OrbGlyphTransitionContractTest`. | Implemented; software controller contract verified. |
| 08 — GL state | Transition draw paths scope stencil/depth/blend/scissor state and preserve per-object mask ownership. | `TransitionObjectCompositorTest`, `TransitionObjectMaskAtlasTest`. | Implemented; software compositor/state contract verified. |
| 09 — clocks/watchdog | Preparation, T0 commit, animation and lifecycle pause clocks are independent; watchdog ignores Activity pause. | `OrbGlyphReadyBundleGateTest`, `OrbGlyphTransitionContractTest`. | Implemented; software time contract verified. |
| 10 — Attempt/Context | Generation leases reject stale worker/readback results; scene and GL Context identities invalidate receipts. | `OrbGlyphReadyBundleGateTest`, `TransitionPrewarmAndCapturePipelineTest`. | Implemented; software lifecycle contract verified. |
| 11 — business/Evidence | Progress/PNG/evidence/ZIP/journal work is bounded; progress snapshots coalesce; terminal business delivery precedes Evidence queueing. | `TransitionMaskEvidenceWriterTest`, `TransitionWorkerPoolTest`, `OrbGlyphReadyBundleGateTest`. | Implemented; bounded queue and terminal ordering verified. |
| 12 — consumer tests | Production validators, gates, queue, transaction, compositor and evidence writer are exercised; six core protections have mutation Red-Green proof. | New transition tests and preserved R1/R1.1/R1.2/Tab3 regressions. | Implemented; see `V2_TEST_REPORT.md`. |

## Frozen runtime contracts

- 56 Draw Bindings; 46 independent object tracks/layers; 10 EnvironmentKeep objects.
- 13 resident segments across five groups; 32 Core Volume slices.
- 38 source groups/energy streams; 32,768 particles; 82 planned capture entries.
- 1254×1254 ordinary mask canvas; 256×256 volume slices.
- KF01–KF06: 0, 320, 960, 1760, 2560, 3200 ms.
- No source asset, font, reference image or visual tuning value was modified.

## External/device boundary

Software completion is distinct from device evidence. The workflow builds a Debug APK and uploads it at the exact Main SHA. Physical GPU capture, Huawei CMS-AL20/API 36 frame rate, memory, ANR and visual acceptance remain `NOT_RUN` for user device QA.
