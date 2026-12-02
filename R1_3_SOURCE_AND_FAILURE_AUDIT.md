# Work P0 V2.0 R1.3 — Source and Failure Audit

## Revision boundary

- Workflow source: `ce5d905929cdd95acedfa693787fa8a7271ead0d` (the verified `main` head at task start).
- Pinned production baseline: `614f25495e22175526e68e84ec1ca32fc3707e16`.
- The candidate keeps production sources unchanged unless an exact-head API36 runtime gate identifies a reproducible production defect. R1.3 changes are limited to instrumentation/evidence code, API36 session supervision, test sequencing, and workflow orchestration.

## Previous API36 failure

Run `46852156576`, artifact `15589203110`, reached API36 / x86_64 / KVM with the Pixel 2 profile, SwiftShader, four vCPUs, 4096M RAM, 576M heap, and 360x640 at 160 dpi. The pinned baseline test began, but QEMU and ADB disappeared before AndroidJUnitRunner returned a terminal instrumentation result. The prior monitor retained no waitable QEMU process status, and it collected guest logcat after the failure rather than continuously.

The available cgroup receipt reported `memory.max=max` and `oom_kill=0`; no matching kernel OOM event or useful Crashpad dump was present. Therefore the prior evidence does **not** prove host OOM, app LMK, a shader failure, or a QEMU signal/root cause. The correct prior classification is `QEMU_PROCESS_DISAPPEARED_WITHOUT_FINAL_INSTRUMENTATION_STATUS`, with root cause unresolved.

The pinned `reactivecircus/android-emulator-runner@v2` source at `a421e43855164a8197daf9d8d40fe71c6996bb0d` starts the emulator through a background shell command and runs cleanup only after the supplied script returns. It does not expose a waitable QEMU PID/exit status to the workload. The old `run_api36_hosted_capture.sh` also returned immediately when the baseline test failed, so Candidate was never installed or tested. That explains why the historical run could not distinguish baseline runtime behavior from candidate behavior; it does not explain why QEMU disappeared.

## R1.3 isolation and instrumentation changes

1. A dedicated supervisor starts each API36 emulator in its own process group and uses separate AVD names (`api36-pixel2-baseline` and `api36-pixel2-candidate`). The two sessions run sequentially on one host. Candidate runs under an unconditional workflow guard after a successful build, even when the Baseline step fails.
2. The supervisor continuously records the matching QEMU process timeline, host memory/PSS/cgroup counters, pressure, kernel diagnostics, process tree, and live `adb logcat -b all`. It indexes Crashpad paths and records the launcher/QEMU exit status with an explicit status provenance.
3. Baseline stability is split into D1 idle 180s, D2 install/idle 60s, D3 PageState.READY plus GLES context and 60s stability, and D4 static T0 render/readback/PNG validation. D4 markers separate render, GL queue, `glReadPixels`, encoding, validation, and telemetry.
4. Instrumentation acceptance requires the expected selector and count, every started test to finish, zero skipped/failed tests, ADB command exit 0, and final `INSTRUMENTATION_CODE: -1`. Missing terminal results are retained as incomplete JUnit failures.
5. Candidate Round01 waits for the Density shader receipt and the completed `core-volume-z00` GPU capture. Round02 checks all 21 production shader receipts. Neither round waits for all 82 captures to reach READY; rounds 03–06 retain their existing full-prewarm acceptance requirements.

## Historical constraints kept frozen

- E05 stays at its accepted `0.0413 > 0.04` boundary; R1.3 does not relax its threshold or update reference assets.
- The 35-entry Orb V3 asset SHA manifest is verified in the Debug APK staging step.
- Baseline failures and Candidate failures are reported independently. An APK can be delivered with runtime status `APK_DELIVERED_RUNTIME_UNVERIFIED` when API36 acceptance remains blocked.

## First R1.3 workflow attempt (`46915512473`)

- Both isolated session setup attempts reached `avdmanager create` with exit 0, then stopped at `AVD_CONFIGURE`; neither emulator process nor QEMU was launched. The retained `emulator_process_status.json` and `config-command.json` show that the expected `config.ini` was absent. This run therefore does not reproduce or explain the historical QEMU disappearance.
- The exact-head APK and AndroidTest APK were built and uploaded as artifact `15625521117`. The staging step did not find `apksigner` on `PATH` and recorded exit 127; independent verification with the installed SDK Build Tools `36.0.0/apksigner` confirmed both APK signatures use APK Signature Scheme v2. The 35-row asset manifest passed SHA-256 verification.
- Unit tests reported 278/279; the single failure was the frozen E05 metric `0.0413 > 0.04`. The 16 R1.3 harness tests passed.
- Targeted follow-up aligns `ANDROID_USER_HOME` and `ANDROID_AVD_HOME` in a fresh per-session runner temporary directory, retains `avdmanager list avd` discovery evidence, places build tools on `PATH`, invokes `apksigner` by its SDK path, and records pre-launch failures in the generated reports.

## Current run result

The generated `api36-evidence/R1_3_FINAL_REPORT.md`, gate reports, per-round ledger, emulator exit receipts, and `FINAL_EVIDENCE.zip` are authoritative for the run attached to the workflow SHA. The source audit above records the historical evidence and the corrected test topology; it does not predict the result of the new API36 sessions.
