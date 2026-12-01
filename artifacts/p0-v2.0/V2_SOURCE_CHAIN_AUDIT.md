# Work P0 V2.0 — Production Source Chain Audit

## Source lock

- Repository: `pan277942135/AI-Orb-Demo`
- Branch: `main`
- Required starting Main SHA: `4acbe1971bbb25063d8e453e3e02e6f4ab8d77f4`
- Locked source was fetched and compared before implementation. The working HEAD equaled the required starting SHA; the remote Main had not advanced.
- The final commit SHA and Actions run SHA are recorded by `V2_APK_IDENTITY.json` and the workflow-generated `V2_GITHUB_DELIVERY_REPORT.md`.
- Frozen scene/model/font/Orb assets were not edited. The APK build verifier confirms the frozen archive and its 56 Draw Bindings.

## Audited production call chain

| Stage | Production entry and consumer | Thread / ownership | Failure and release path |
|---|---|---|---|
| Tab 3 scene staging | `WaterWorldPreviewActivity.startBackgroundScenePreparation` → `WaterWorldAssetLoader.stageTransitionAssets` | `WaterWorldAssetStaging`; Activity owns staging result | Stale staging generations are discarded; a failed stage reports page initialization failure. |
| Staged identities | Mesh JSON, texture bytes, particle source contract and 32 volume slices become `StagedTransitionAssets` and `TransitionAssetFingerprintRegistry` | Background staging worker owns disk/AssetManager reads | Hash mismatch or missing source identity fails staging; the GL capture path has no synchronous hash fallback. |
| GL scene initialization | `WaterWorldPreviewActivity` constructs `WaterWorldStaticRenderer` with staged scene, profile and transition assets | GL thread owns GL names; staged byte arrays are immutable inputs | Renderer initialization failure releases its resources and returns the page to an explicit failure state. |
| Live scene and prewarm | `renderDynamic(FINAL_SCENE)` → `lockTransitionSceneSnapshot` → `OrbGlyphTransitionRenderer.requestPrewarm` | GL renders the deterministic off-screen T0 target; Activity independently schedules frames while prewarm needs them | Prewarm timeout/failure does not freeze playback; old GL work is drained or discarded on terminal/context loss. |
| Source capture | `renderPostFinalIfActive` → `TransitionGlCaptureBridge.serviceOne` → `WaterWorldStaticRenderer.captureTransitionMask` | GL performs draw/FBO/PBO submit; `OrbGlyphSourceCapture` waits and performs CPU processing | Full capture identity is checked; PBO has two bounded slots, zero-timeout fence polling, explicit map/unmap cleanup and context abandon. |
| Capture identity | `captureTransitionMask` → `TransitionAssetFingerprintRegistry.sourceSha256ForCapture` | Registry lookup only on GL | Missing staged identity is an explicit error; mesh/core volume files are not reopened for SHA calculation on capture. |
| CPU source processing | `TransitionSourceCaptureCoordinator.capture` → `TransitionSourceRuntime` → coverage/atlas/resident unions | One source-capture worker; source masks are in-memory runtime inputs | Per-attempt lease and cancellation checks guard processing; the bounded Evidence writer emits progress/PNG data separately. |
| Glyph and particles | Activity prepares the selected Chinese glyph; `OrbGlyphParticleData.build` builds the 32,768-particle CPU buffer | Glyph and particle CPU work run on bounded workers | Worker rejection, deadline expiry, bad coverage or stale Attempt fails preparation without freezing T0. |
| Lineage and GPU upload | `TransitionParticleLineageValidator.validate` → `TransitionResourceUploadTransaction.stage` → `OrbGlyphReadyBundleGate.evaluate` | GL thread owns uploads; CPU receipt is immutable and attempt-scoped | Any failed validation/upload/gate rolls back attempt-owned GPU resources exactly once. |
| Ready and commit | `TransitionReadyBundle` → Activity `commitReadyOrbGlyphTransition` → renderer `commitRequest` | Bundle checks Attempt, prewarm, scene and GL Context identity | T0 freeze is allowed only after G01–G20 and a valid ReadyBundle; stale Context/Attempt rejects commit. |
| Animation and presentation | One controller `FrameParams` is used for dissolve, particles, streams and glyph; `onFramePresented` acknowledges final frame | GL frame loop; controller owns monotonic animation time | `RUNNING` requires T0 Present confirmation. `COMPLETE` waits for the 3200 ms final frame and successful surface Present submission. |
| Evidence and journal | `TransitionAttemptJournal`, bounded evidence worker, `TransitionMaskEvidenceWriter`, `OrbGlyphEvidenceExporter` | Journal/evidence/ZIP workers; none are GL-owned | Business terminal delivery precedes queued Evidence finalization. Evidence failure remains `PARTIAL`/`FAILED` and cannot roll back business `COMPLETE`. |

## Thread and I/O audit findings

- Tab 3's production constructor supplies staged `motionProfile` and `StagedTransitionAssets`; `WaterWorldStaticRenderer.initialize` consumes these instead of loading those files on the GL thread.
- `captureTransitionMask` resolves source hashes through the frozen registry. The 32-slice aggregate is computed during staging with one read per slice; repeated DrawBindings share staged mesh reads.
- GPU capture and GL draws do not write progress JSON, encode PNG, package ZIPs or hash files. Capture progress is coalesced on its own bounded writer; source/atlas artifacts are written by capture/evidence workers.
- The `File`, `BitmapFactory.decodeFile`, hash, copy and ZIP calls found in `TransitionSourceRuntime`, renderer finalization and diagnostic capture code are reached from CPU/evidence/diagnostic workers. They are not part of the normal GL capture callback. `capturePassDir` is the explicit diagnostic image export path.
- `TransitionGlCaptureBridge.capture` may await a readback only on its source-capture worker. Fence waits on GL are `glClientWaitSync(..., timeout=0)`; there is no `glFinish` or GL busy loop.
- Worker queues for source capture, CPU preparation, evidence writes, finalization, asset staging, evidence ZIPs, journal writes and source artifact copies have fixed capacities. Saturation is explicit and does not create unbounded fallback threads.
- No instrumentation or Android device was available for real GPU execution. Source/software evidence does not claim 82 hardware captures, frame rate, visual quality, ANR behavior or device memory measurements.

## Frozen contract references

The final APK/package audit and production checks keep the existing contracts: 56 Draw Bindings, 46 independent dissolve objects, 10 EnvironmentKeep objects, 13 resident segments, 32 Core Volume slices, 38 source groups/energy streams, 32,768 particles, 82 planned source captures, 1254×1254 mask canvas, 256×256 volume slices and the 3200 ms KF01–KF06 timeline. Software fixture counts are not represented as device GPU results.
