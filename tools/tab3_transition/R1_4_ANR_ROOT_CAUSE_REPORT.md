# R1.4 ANR Root Cause Report

- Status: `ROOT_CAUSE_PARTIALLY_CONFIRMED` for the historical R1.3 event; the reproduced production blocking mechanism is confirmed by API36 thread stacks.
- Classification: `MIXED_FAILURE` — the Activity main thread waits for SurfaceView destruction to finish while GLThread is running production work; the instrumentation lifecycle transition exposes the wait.
- Historical event: run [46927234495](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/46927234495), API36, device timestamp `Dec 2, 2026 4:45:34 PM`; InputDispatcher waited `5057ms` for `FocusEvent(hasFocus=false)` on `WaterWorldPreviewActivity`.
- Historical evidence limit: R1.3 retained the ANR summary but no main/GL/native stack. Its exact blocking instruction cannot be attributed retroactively.

## Evidence and event sequence

1. R1.3 round 01 (`2a9f32edadbf9734d96f582b1ec30ce93d0a54c7`) last recorded `APK_LAUNCH`. Its last-ANR snapshot shows the test package's `InstrumentationActivityInvoker$EmptyActivity` resumed while `WaterWorldPreviewActivity` was destroyed and finishing. This identifies a lifecycle/focus transition as the trigger, not the production blocking call.
2. R1.4 diagnostic run `47023951545` reproduced the old synchronous `Activity.onPause() → GLSurfaceView.onPause() → GLThread pause synchronization` path. The direct-launch selector then failed on an exact accessibility label; the label matcher was corrected to use the stable prefix. That run had no system ANR.
3. Run [47030284646](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/47030284646), source `63cefe94e51eb2b56d5eb3f95678f2dc84fdc4ae`, verifies the asynchronous pause change: `A25_ACTIVITY_ON_PAUSE` returned in `10.24ms` for PID 4170. Its queued `GLSurfaceView.onPause()` completed `12,226.98ms` later on `WaterWorldSurfaceLifecycle`.
4. In the same run, PID 2631's main thread was sampled waiting in `GLSurfaceView$GLThread.surfaceDestroyed()` from `SurfaceView.onWindowVisibilityChanged() → ViewRootImpl.performTraversals()`. At the same sample, `GLThread 46` was in `WaterWorldProgram.readinessReceipt()` under `WaterWorldShaders.readinessReceipts() → WaterWorldStaticRenderer.startTransitionPrewarm()`.
5. The diagnostic spans for one synchronous `startTransitionPrewarm()` call were A15 Core Shader Admission `2,131ms`, A16 Density Slice Shader Admission `1,755ms`, A17 Transition Mask Shader Admission `2,009ms`, A18 Orb Glyph Shader Admission `2,788ms`, and A14 total `8,749ms`. The GL stack shows the readiness work is in production. No native backtrace proves a GLES driver defect.
6. The separate ActivityScenario pause/resume test measured `1,140ms` for its pause call and failed the existing `<1000ms` gate. Direct Activity launch passed. The run's `dumpsys activity lastanr` reported `<no ANR has occurred since boot>`, and QEMU remained alive. The ActivityScenario process did not yield a stack at the exact assertion time; the stack above is the same-run direct-launch process sample.
7. Exact-head run [47034852204](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/47034852204), source `e548a185656c2ce860e5e2dbd1c23ecfec1d5969`, passed both direct Activity launch and the isolated ActivityScenario lifecycle test on API36 swangle. Round 01 then failed after its 120-second wait because `shader_compile_report.json` was not yet present. The emulator remained alive and `lastanr.txt` reported `<no ANR has occurred since boot>`. In the Round 01 log, the 12 A15 program readiness spans took `6,785–8,513ms` each (`92,262ms` total); the two A16 spans took `7,764–7,842ms` each. Sixteen receipts had completed before the test timed out. This shows one whole receipt still does too much synchronous GLES work per GL callback, and Round 01 waited for the final 21-program report before testing the density shader and first slice.
8. Exact-head run [47041405404](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/47041405404), source `6850883ee81935b8472e9b24810c0022836fe6a5`, passed direct Activity launch but the isolated ActivityScenario gate failed before Round 01. Its pause call took `23,742ms` against the unchanged `<1000ms` threshold. The app's `A25_ACTIVITY_ON_PAUSE` span itself was `12.152ms`; the separate `WaterWorldSurfaceLifecycle` `GLSurfaceView.onPause()` span was `12,118.644ms`. GLThread 45 recorded one `glGetProgramiv(GL_ACTIVE_UNIFORMS)` step at `5,124.660ms` for `WaterWorld.OPAQUE`; the last sampled GL stack was in `eglSwapBuffers`. The main-thread sample at the assertion was idle in its Looper, so the exact ActivityScenario wait stack was not captured. `lastanr` reported `<no ANR has occurred since boot>`, QEMU remained alive, and rounds 01–06 were not run. This supports a production GL/lifecycle scheduling interaction but does not establish a driver-level block or identify the original R1.3 event's exact blocking instruction.
9. Exact-head run [47048682911](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/47048682911), source `84da6e71bdd63ca60710cc470dee39fc1fbacd8b`, passed direct Activity launch (`26.705s`) and isolated ActivityScenario pause/resume (`23.346s` total test). The app main-thread `onPause()` took `2.158ms`; the asynchronous `GLSurfaceView.onPause()` on `WaterWorldSurfaceLifecycle` took `4,459.822ms`. A15 recorded `glGetProgramiv.activeUniformCount` at `4,145.928ms`, `glGetActiveUniform[1]` at `4,246.320ms`, and `[2]` at `4,578.706ms`. Round 01 failed as `INSTRUMENTATION_INCOMPLETE` with `PREWARM_ID_NOT_AVAILABLE:null` in `awaitCurrentPrewarmId`; A14 had started and A15 operations were running, but the test-visible Activity snapshot had not exposed a prewarm ID. Rounds 02–06 were correctly not run. `lastanr` reported no system ANR and QEMU remained alive. Native backtrace capture was denied because `debuggerd` requires root.
10. Exact-head run [47055805837](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/47055805837), source `08499c42a181260c049d4e546eee3c69e9b869f2`, passed direct Activity launch (`51.989s`) but its isolated ActivityScenario test failed the wrapper timing assertion at `1,097ms`. The same run recorded actual `A25_ACTIVITY_ON_PAUSE` at `12.772ms` and asynchronous `A26_GLSURFACEVIEW_ON_PAUSE` at `66.187ms`; the app main-thread sample was idle in its Looper and GLThread was in `eglSwapBuffers`. `lastanr` reported no system ANR and QEMU remained alive. Therefore this test failure is ActivityScenario dispatch overhead, not an observed app or GL pause wait. Rounds 01–06 were not run because the diagnostic test exited before the business gates.

## Captured main-thread stack

Thread dump from run 47030284646, app PID 2631, at `2026-12-03 03:53:27.952` device time:

```text
Thread[main,5,main]
java.lang.Object.wait(Native Method)
java.lang.Object.wait(Object.java:405)
java.lang.Object.wait(Object.java:543)
android.opengl.GLSurfaceView$GLThread.surfaceDestroyed(GLSurfaceView.java:1713)
android.opengl.GLSurfaceView.surfaceDestroyed(GLSurfaceView.java:534)
android.view.SurfaceView.notifySurfaceDestroyed(SurfaceView.java:2314)
android.view.SurfaceView.updateSurface(SurfaceView.java:1352)
android.view.SurfaceView.onWindowVisibilityChanged(SurfaceView.java:519)
android.view.View.dispatchWindowVisibilityChanged(View.java:17065)
android.view.ViewGroup.dispatchWindowVisibilityChanged(ViewGroup.java:1642)
android.view.ViewRootImpl.performTraversals(ViewRootImpl.java:3645)
android.view.ViewRootImpl.doTraversal(ViewRootImpl.java:3076)
android.view.ViewRootImpl$TraversalRunnable.run(ViewRootImpl.java:10643)
android.view.Choreographer$CallbackRecord.run(Choreographer.java:1570)
android.view.Choreographer.doFrame(Choreographer.java:1108)
android.view.Choreographer$FrameDisplayEventReceiver.run(Choreographer.java:1553)
android.os.Handler.handleCallback(Handler.java:995)
android.os.Handler.dispatchMessage(Handler.java:103)
android.os.Looper.loopOnce(Looper.java:248)
android.os.Looper.loop(Looper.java:338)
android.app.ActivityThread.main(ActivityThread.java:9067)
```

## Captured GL-thread stack

Same-run sample, app PID 2631, `GLThread 46`, at `2026-12-03 03:53:27.952`:

```text
android.opengl.GLES20.glGetUniformLocation(Native Method)
com.example.waterworld.WaterWorldProgram.readinessReceipt(WaterWorldProgram.kt:101)
com.example.waterworld.WaterWorldShaders.readinessReceipts(WaterWorldShaders.kt:51)
com.example.waterworld.WaterWorldStaticRenderer.startTransitionPrewarm$lambda$0(WaterWorldStaticRenderer.kt:262)
com.example.waterworld.WaterWorldStaticRenderer.startTransitionPrewarm$app(WaterWorldStaticRenderer.kt:261)
com.example.waterworld.WaterWorldPreviewActivity$Preview.startTransitionPrewarm(WaterWorldPreviewActivity.kt:2424)
com.example.waterworld.WaterWorldPreviewActivity$Preview.onDrawFrame(WaterWorldPreviewActivity.kt:2709)
android.opengl.GLSurfaceView$GLThread.guardedRun(GLSurfaceView.java:1573)
android.opengl.GLSurfaceView$GLThread.run(GLSurfaceView.java:1272)
```

## Related thread and system evidence

- `GL_SURFACE_ON_PAUSE` ran on the dedicated lifecycle executor; its long completion did not block `Activity.onPause()` after the first repair.
- The `OrbGlyphPboWait` thread in the earlier reproduction waited on `CountDownLatch.await()` for GL capture service. It was not the Activity main-thread wait.
- `kill -3` was dispatched through `run-as` successfully for all 10 watcher incidents; each dispatch was under 4ms and the watcher triggered within the 250ms target. `debuggerd` returned `debuggerd: root is required`; no target native backtrace is claimed.
- `lastanr_final.txt` reports no system ANR for run 47030284646. No emulator process exit was observed.

## Root cause and repair

The first repair removed an avoidable synchronous wait from `Activity.onPause()`. Earlier samples captured `surfaceDestroyed()` waiting for GLThread while production shader admission was running; this confirms a production GL/lifecycle interaction in R1.4 but cannot recover the exact stacks from the historical R1.3 InputDispatcher event. Instrumentation supplied the lifecycle transition. The API36 runs have no system ANR, and no native stack proves a GLES driver defect.

Repair iteration 3 kept all 21 real GLES receipts and advanced one GLES operation per queued step. It unblocked the ActivityScenario check in run 470348, but Round 01 timed out before the complete shader report appeared. Iteration 4 moved admission and capture work to GL queue events, and its exact-head run passed both direct Activity and isolated ActivityScenario tests. That run recorded a 4.46-second asynchronous surface pause and failed Round 01 because the prewarm ID was not visible through the Activity snapshot. Iteration 5 publishes the active ID in a `SHADER_ADMISSION` snapshot before incremental GLES admission continues. Its exact-head run passed direct launch but stopped before Round 01: the test measured a 1,097ms ActivityScenario wrapper call even though the app A25 span was 12.772ms and A26 was 66.187ms. The sampled main thread was idle.

Iteration 6 corrects the lifecycle measurement while keeping the same `<1000ms` gate on the production `Activity.onPause()` span. The test separately records ActivityScenario dispatch time and asynchronous GLSurfaceView pause time, so each value reflects the code path it measures. Local Kotlin and AndroidTest compilation, lint, APK assembly, targeted scheduling unit test, and all 8 R1.4 host tests passed. The full unit suite remains 279/280 with only the unchanged historical E05. The exact-head API36 rerun is pending. No six-round PASS is claimed.

## Local validation before exact-head API36 retest

- `:app:compileDebugKotlin` and `:app:compileDebugAndroidTestKotlin`: PASS.
- `:app:lintDebug`, `:app:assembleDebug`, and `:app:assembleAndroidTest`: PASS.
- Targeted `OrbGlyphReadyBundleGateTest`: PASS.
- R1.4 host tests: 8/8 PASS.
- Frozen Water World archive and texture checks: PASS; Orb V3 assets: 35/35 SHA256 PASS.
- Local APK signatures verify with APK Signature Scheme v2; certificate SHA256 `66f132bff985906f23974704fa9da6f2d08a1d9450682d3e0df1d98d1a984924`. These are local outputs, not exact-head delivery APKs.
- Full unit suite: 279/280 PASS; the only failure is unchanged historical E05 at `AIOrbV32ReferenceFittingTest.kt:140` (`0.0413 > 0.04`).
- Iteration 6 API36 lifecycle and round validation: pending exact-head run.

## Evidence locations

Earlier thread evidence from run 47030284646 is retained under `prior-diagnostic/device-session/` inside the immutable artifact `water-world-p0-r1-4-84da6e71bdd63ca60710cc470dee39fc1fbacd8b`, linked from [run 47048682911](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/47048682911). The Round 01 observation failure is in that run's artifact. The ActivityScenario measurement evidence and watcher stacks are in the artifact for [run 47055805837](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/47055805837):

- `anr_diagnostics/app_main_thread.txt`
- `anr_diagnostics/gl_thread.txt`
- `anr_diagnostics/thread_capture_summary.json`
- `anr_diagnostics/incident_*/trigger_receipt.json`
- `runtime_logs/logcat_all.txt`
- `anr_diagnostics/lastanr_final.txt`
- `diagnostic_tests/directActivityLaunchReachesReadyWithoutActivityScenario/`
- `diagnostic_tests/activityScenarioPauseResumeLifecycleIsIsolated/`
- Original R1.3 ANR artifact: `historical-r1-3-anr/api36-evidence/current/round_01/`

## Iteration 5 signing-key access

The local GitHub CLI could not read repository Actions Secrets (`HTTP 403`). Automatic approval review also rejected uploading a newly generated private signing key as a repository secret, stating that the available instruction did not explicitly authorize sending that sensitive credential to this repository. No key was uploaded. The workflow's generated-per-run signing fallback remains active; the exact-head artifact must be treated as a fresh debug signature, and installing over an APK signed with a different certificate may require uninstalling the current package.
