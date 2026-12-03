# R1.4 ANR Root Cause Report

- Status: `ROOT_CAUSE_CONFIRMED` for the reproduced production blocking mechanism.
- Classification: `MIXED_FAILURE` — production main-thread pause wait, long GL-thread capture work, and an instrumentation focus/lifecycle transition as the trigger.
- Historical ANR: API36 run [46927234495](https://github.com/pan277942135/AI-Orb-Demo/actions/runs/46927234495), device timestamp `Dec 2, 2026 4:45:34 PM`; InputDispatcher waited `5057ms` for `FocusEvent(hasFocus=false)` on `WaterWorldPreviewActivity`.
- Historical evidence limit: the R1.3 artifact has the ANR summary and `(nothing)`, but no saved thread dump. The stacks below are from an API36 swangle reproduction of the same synchronous production `onPause()` implementation. The R1.3 candidate SHA `2a9f32edadbf9734d96f582b1ec30ce93d0a54c7` has the same `surface.onPause()` call before `super.onPause()`.

## Evidence and event sequence

1. R1.3 round 01 (`2a9f32edadbf9734d96f582b1ec30ce93d0a54c7`) last recorded `APK_LAUNCH`; its `lastanr.txt` records the 5057ms focus-loss timeout. The same snapshot shows the test package's `InstrumentationActivityInvoker$EmptyActivity` resumed while `WaterWorldPreviewActivity` was `DESTROYED` and finishing. That identifies a test-managed focus/lifecycle transition as the trigger, but does not explain why the app stopped servicing it.
2. R1.4 diagnostic run `47023951545`, source `b72e6a79c383b33e212b31ad5d1546e9d33e687`, reached `PAGE_STATE_READY` at `2026-12-03T03:05:16.379Z`. Its direct-launch test then timed out because `By.desc()` required an exact accessibility label while the production button appended live prewarm progress. Instrumentation teardown called `onPause()`.
3. The reproduced `ON_PAUSE_BEGIN` was logged at `2026-12-03T03:06:33.508Z` on PID/TID `2731/2731`. At `03:06:35.305Z` and again at `03:06:37.618Z`, the main thread was still waiting inside `GLSurfaceView.onPause()`. The latter is at least `4109ms` after pause began; no pause-end record was emitted before the process was cleaned up.
4. At those same samples, `GLThread 45` (OS TID `3112`) was still in `onDrawFrame()` servicing prewarm capture. Its stack sampled `GLES20.glGetIntegerv()` and then `GLES20.glIsEnabled()` in native GLES calls under `TransitionGlStateSnapshot.capture()` / `TransitionMaskCapture.capture()`. `OrbGlyphPboWait` was separately waiting on `CountDownLatch.await()` in `TransitionGlCaptureBridge.capture()` for the GL capture service.
5. R1.4 `dumpsys activity lastanr` reported `<no ANR has occurred since boot>`. This reproduction did not produce a system InputDispatcher ANR; it captured the same unsafe main-to-GL pause wait before the 5-second threshold. The API36 QEMU process stayed alive.

## Main thread stack

Representative complete stack from the `THREAD_STATE` record at `03:06:37.618Z` (app PID `2731`, main OS TID `2731`):

```text
Thread[main,5,main]
java.lang.Object.wait(Native Method)
java.lang.Object.wait(Object.java:405)
java.lang.Object.wait(Object.java:543)
android.opengl.GLSurfaceView$GLThread.onPause(GLSurfaceView.java:1733)
android.opengl.GLSurfaceView.onPause(GLSurfaceView.java:579)
com.example.waterworld.WaterWorldPreviewActivity.onPause(WaterWorldPreviewActivity.kt:2201)
android.app.Activity.performPause(Activity.java:9370)
android.app.Instrumentation.callActivityOnPause(Instrumentation.java:1771)
androidx.test.runner.MonitoringInstrumentation.callActivityOnPause(MonitoringInstrumentation.java:804)
android.app.ActivityThread.performPauseActivityIfNeeded(ActivityThread.java:5904)
android.app.ActivityThread.performPauseActivity(ActivityThread.java:5865)
android.app.ActivityThread.handlePauseActivity(ActivityThread.java:5817)
android.app.servertransaction.PauseActivityItem.execute(PauseActivityItem.java:60)
android.app.servertransaction.ActivityTransactionItem.execute(ActivityTransactionItem.java:63)
android.app.servertransaction.TransactionExecutor.executeLifecycleItem(TransactionExecutor.java:169)
android.app.servertransaction.TransactionExecutor.executeTransactionItems(TransactionExecutor.java:101)
android.app.servertransaction.TransactionExecutor.execute(TransactionExecutor.java:80)
android.app.ActivityThread$H.handleMessage(ActivityThread.java:2823)
android.os.Handler.dispatchMessage(Handler.java:110)
android.os.Looper.loopOnce(Looper.java:248)
android.os.Looper.loop(Looper.java:338)
android.app.ActivityThread.main(ActivityThread.java:9067)
java.lang.reflect.Method.invoke(Native Method)
com.android.internal.os.RuntimeInit$MethodAndArgsCaller.run(RuntimeInit.java:593)
com.android.internal.os.ZygoteInit.main(ZygoteInit.java:932)
```

## GL and related thread stacks

The GL thread was not waiting for the pause request. It was inside the production prewarm capture callback on `Preview.onDrawFrame()`:

```text
Thread[GLThread 45,5,main]  (app PID 2731, OS TID 3112)
android.opengl.GLES20.glGetIntegerv(Native Method)
com.example.waterworld.TransitionGlStateSnapshot$Companion.capture$ints(TransitionMaskCapture.kt:342)
com.example.waterworld.TransitionGlStateSnapshot$Companion.capture$int(TransitionMaskCapture.kt:343)
com.example.waterworld.TransitionGlStateSnapshot$Companion.capture(TransitionMaskCapture.kt:345)
com.example.waterworld.TransitionMaskCapture.capture(TransitionMaskCapture.kt:451)
com.example.waterworld.WaterWorldStaticRenderer.captureTransitionMask$app(WaterWorldStaticRenderer.kt:611)
com.example.waterworld.WaterWorldStaticRenderer.renderDynamic$lambda$16(WaterWorldStaticRenderer.kt:1304)
com.example.waterworld.WaterWorldStaticRenderer$$ExternalSyntheticLambda17.invoke(D8$$SyntheticClass:0)
com.example.waterworld.transition.TransitionGlCaptureBridge.serviceOne(TransitionGlCaptureBridge.kt:125)
com.example.waterworld.transition.OrbGlyphTransitionRenderer.servicePrewarm(OrbGlyphTransitionRenderer.kt:444)
com.example.waterworld.transition.OrbGlyphTransitionRenderer.renderPostFinalIfActive(OrbGlyphTransitionRenderer.kt:913)
com.example.waterworld.WaterWorldStaticRenderer.renderDynamic(WaterWorldStaticRenderer.kt:1294)
com.example.waterworld.WaterWorldStaticRenderer.renderDynamic$default(WaterWorldStaticRenderer.kt:904)
com.example.waterworld.WaterWorldPreviewActivity$Preview.onDrawFrame(WaterWorldPreviewActivity.kt:2670)
android.opengl.GLSurfaceView$GLThread.guardedRun(GLSurfaceView.java:1573)
android.opengl.GLSurfaceView$GLThread.run(GLSurfaceView.java:1272)
```

A second sample 2313ms later was still in the same call path, at `GLES20.glIsEnabled()`. `RenderThread` was TID `3105`. The named `OrbGlyphPboWait` thread was parked in `CountDownLatch.await()` from `TransitionGlCaptureBridge.capture()` while waiting for GL-side capture service; it was not the main-thread wait.

## Root cause and driver assessment

`WaterWorldPreviewActivity.onPause()` synchronously called `surface.onPause()`. `GLSurfaceView.onPause()` waits for its GL thread to acknowledge the pause. At the same time, the GL thread was servicing a transition prewarm mask capture and making synchronous GLES state queries. The main thread therefore remained inside `Object.wait()` while waiting for the GL thread to finish the current callback. The R1.3 5057ms focus-loss event and the R1.4 reproduction show the same production pause path; the original R1.3 thread stacks were not retained, so the historic event's exact instruction pointer cannot be recovered.

The instrumentation lifecycle/focus transition exposed the issue; it was not the sole cause. The production Activity blocked its main thread during a valid pause. The GL samples reached native GLES entry points, but there is no native backtrace proving a defective or permanently blocked GLES driver. The two samples show the capture progressing from one GL state query to another while still inside the same capture; classify this as app main/GL blocking, not a confirmed driver defect. No QEMU crash or emulator exit was observed.

Native collection limits were recorded: `debuggerd` returned `debuggerd: root is required`; the original shell `kill -3 2731` returned `/system/bin/sh: kill: 2731: Operation not permitted`; `/data/anr` was empty during the non-ANR reproduction. A valid API36 bugreport ZIP was retained as an alternate system snapshot. No target native backtrace is claimed.

## Minimal repair and validation

- `WaterWorldPreviewActivity.onPause()` now enqueues `surface.onPause()` on a dedicated single-thread lifecycle executor and returns to the Android main loop without waiting for GL. `onResume()` and GL release are queued on that same executor, preserving pause/resume/destroy order and the existing GL lifecycle calls.
- The direct-launch test uses `By.descContains()` for the stable button label, because the actual content description includes live prewarm progress. The separate ActivityScenario test measures the lifecycle call and requires pause dispatch to return within 1000ms.
- Local targeted build, lint, app/test APK assembly, 35 frozen asset checks, and all 8 R1.4 host tests passed. Full local unit suite: 278/279 passed; the sole failure is the unchanged historical E05 threshold (`0.0413 > 0.04`). API36 post-fix runtime validation is pending the next exact-Main workflow run; only that run can establish the six business-round outcome.

## Evidence files

- Original R1.3 ANR summary: `historical-r1-3-anr/api36-evidence/current/round_01/crash_tombstones/lastanr.txt`
- Original R1.3 round report and instrumentation record: `historical-r1-3-anr/api36-evidence/current/round_01/round_report.md`, `instrumentation.log`, `instrumentation.xml`
- Reproduced stacks: `prior-diagnostic/device-session/anr_diagnostics/app_main_thread.txt`, `gl_thread.txt`, `instrumentation_thread.txt`, `asset_capture_evidence_threads.txt`, `native_thread.txt`
- Pause and capture timing: `prior-diagnostic/device-session/runtime_logs/logcat_all.txt`
- Direct test selector failure: `prior-diagnostic/device-session/diagnostic_tests/directActivityLaunchReachesReadyWithoutActivityScenario/instrumentation.log` and `instrumentation.log.result.json`
- System capture and permission receipts: `prior-diagnostic/device-session/anr_diagnostics/incident_*/`, `prior-diagnostic/device-session/runtime_logs/bugreport.zip`, `prior-diagnostic/device-session/anr_diagnostics/lastanr.txt`
