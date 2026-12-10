# Decision Log — Goal V3.1

## 2026-12-10 — Establish canonical Goal and acceptance files

- The supplied Goal V3.1 is the source for the canonical Main documents; no matching Goal ID or Goal V3.1 acceptance files were present in the fetched Main tree.
- Created this directory with the complete Goal, a contract extracted from its normative acceptance sections, and explicit state/baseline/issue/evidence registries.
- Corrected the reference path to the single matching six-frame Main asset after verifying its dimensions, SHA-256 and visible six-frame content. The image bytes remain unchanged.
- Current Main SHA at admission: `363ef6ac84c62c61277e860c4714e2d890dea21e`.
- No functional, static visual, dynamic visual, GPU, device or performance gate is inferred to PASS from historical APK filenames or CPU/offline reports.
- Main-only branch and push requirements in `AGENTS.md` take precedence over any generic temporary-branch allowance in the pasted Goal.
- Next entry: audit prior functional/static/dynamic baselines, inspect current static four-fish render, then establish an automated production-capture loop.


## 2026-12-10 — Exact-head 506502e CI audit and workflow hardening

- Fetched origin/main before work; start Main SHA was 506502e31df0a8e1797065b93d6708833ae968bb, and the checkout was clean.
- Exact-head CI passed for V3.2 closure (run 48585957561), Work 3 dynamic runtime (48585957129), Work 3.1 Core3D (48585957156), Work 3.1.1 (48585956963), Work 3.2 orbital motion (48585957411), and Work 1.6 (48585957162).
- Tab2 run 48585957221: its first strict configuration-cache invocation completed compile, JVM tests, lint and APK build. The second invocation reconfigured because Gradle observed creation of ~/.config/.android/cache; the failure is an environment setup precondition, not an application task failure. The workflow now creates this path before the first Gradle invocation.
- Tab3 run 48585957652: exact-head Debug APK was built, signed and installed/launched on API36 x86_64 swangle. The full Debug unit suite and local Tab3 Python suite passed (38/38). Candidate round_04 failed at GPU_CAPTURE after GPU_CAPTURE_PROGRESS. The exact root cause has not been established; do not infer it from the separate older 3b45166 T0 timeout.
- Added a Tab3 CI summary step to print failed-round metadata, JUnit failure text, and selected instrumentation/logcat markers. This addresses the current generic workflow summary so a new exact-head run exposes failure evidence in the authorized GitHub job log.
- Candidate APK internal SHA-256: e872bc4e48aa312f282031ea465262fed58c9c9f65ef5944319fd7e6c9a22150. GitHub artifact 16428830095 is a Debug artifact, not yet locally reviewed for arm64-v8a or Huawei installability. Compact diagnostic artifact 16428905078 (491,599 bytes) and full API36 artifact 16427171742 (205,612,360 bytes) are available under run 48585957652.
- The cloud egress policy blocks materializing GitHub Action artifacts from productionresultssa1.blob.core.windows.net. The user cancelled the request to allow that host; no further policy change was requested. Therefore the production frames and detailed round logs remain unreviewed, and no visual gate was marked PASS.
- Local checks after workflow edits: YAML parsing passed for both changed workflows, git diff --check passed, and python3 -m unittest discover -s tools/tab3_transition/tests -v passed 38/38.
- Next entry: push the Main-only workflow repair, inspect new exact-head Tab2/Tab3 runs and the surfaced round failure, then obtain reviewable production frames through an approved path. Only change Renderer logic when the evidence establishes its root cause. Preserve OPEN-001/002/003, all visual gates, and device-pending state.


## 2026-12-10 — 3551a00 exact-head checkpoint and historical baseline audit

- Current code Main SHA: 3551a006f8f0b60af64dbc082ed93df311db4481; the checkout and origin/main were identical and clean at review.
- Six exact-head ancillary workflows passed: V3.2 closure, Work 3 dynamic, Work 3.1 Core3D, Work 3.1.1, Work 3.2, and Work 1.6. Work 1.6 built a signed Debug APK (45,316,369 bytes; SHA-256 8a2fdbb1bbfe5ed17c9ad759d13d12a41f50b48d186f2190ea681526398a5054; artifact 16456698949) and a software evidence archive (artifact 16456649007). Neither artifact has been materialized locally; no ARM64 device install is claimed.
- Tab2 strict main build, tests, lint, APK, and configuration-cache reuse passed. Its first API36 attempt lost emulator connectivity before tests (device API level reported as 1, zero tests started); a fresh-runner retry is active.
- Tab3 exact-head pinned baseline D1-D4 passed. The six candidate business gates are still running on 3551a00 (run 48646402679) and on the earlier 270de5e validation run (48643370022).
- Historical Work 2 static output and Work 3 dynamic contact sheet are software CPU references, not production Renderer baselines. The exact 529703e API36 Tab3 job failed at round_04 and extracted zero diagnostic frames. LAST_FUNCTIONAL_PASS, best production static, and best production dynamic remain unestablished.
- Main source code has not been changed in this checkpoint; the 3551a00 operation-boundary GL-state snapshot awaits exact-head GPU mask validation. L2 remains unverified because production image artifacts are not locally accessible; the user cancelled the egress allow-host request.
- Next entry: poll active Tab2/Tab3 runs, inspect completed JUnit/runtime logs and artifact metadata, repair only demonstrated defects, then verify APK ABI compatibility and continue toward locally reviewable production frames and full Evidence. Keep the Goal active and Huawei CMS-AL20 acceptance pending.


### Run completion update — 2026-12-10 21:38 UTC

- Intermediate 270de5e Tab3 job 149498712420 completed FAIL: pinned D1-D4 passed, but the candidate failed round_04 at GPU_CAPTURE. The machine-readable classification was INSTRUMENTATION_INCOMPLETE after GPU_CAPTURE_PROGRESS; the Guest log contains `TRANSITION_TIMEOUT:state=null`; the extraction step reported `found=0`. This does not prove visual output or the underlying renderer root cause. Artifact 16458736903 (190,870,891 bytes; SHA-256 dee5f00931d7a5d68b5c9534a1d65e5862ef12175087bc79131add3f0a62addf) and compact diagnostics artifact 16458262164 exist on GitHub, but were not downloaded.
- Intermediate 270de5e Tab2 API36 job 149501798289 completed FAIL with 8/19 AndroidTest failures: six prewarm/source `PROJECTED_COVERAGE_MASK` capture timeouts, `PHOTO_PICKER_TEST_IMAGE_NOT_FOUND`, and `DIRECT_ACTIVITY_READY_TIMEOUT`. Its strict Main build/test/lint/APK/configuration-cache job passed. Diagnostic artifact 16457507270 is metadata-recorded only.
- Exact-code-head 3551a006 Tab2 retry (job 149518533468) and Tab3 candidate session (job 149509627632) remain active at this update. Do not treat the older 270de5e failures as exact-head results.
- Next entry: poll both 3551 jobs, inspect the completed exact-head failure or success evidence, and update the Goal state before making code changes. Keep all L2 visual gates open until production frames are directly viewable and reviewed.


### Exact-head 3551 candidate-step update — 2026-12-10 21:51 UTC

- Tab3 run 48646402679 job 149509627632: pinned baseline D1-D4 passed; the exact-head six-gate candidate step has failed. The DIAGNOSTIC_ONLY keyframe extraction step completed successfully. The full Debug unit suite/E05 and final report/archive steps are still running, so exact failed round/stage/root cause and final artifact metadata are not yet available through completed job logs.
- Tab2 run 48646402925 job 149518533468 remains in the API36 acceptance step after successful strict Main build/test/lint/APK/configuration-cache checks.
- Next entry: wait for both jobs to finish, fetch the completed job logs and artifact metadata, then update the exact candidate failure evidence before changing code. No L2 visual PASS or Goal completion is inferred.


### Exact-head 3551 final API36 result — 2026-12-10 22:18 UTC

- Tab2 run 48646402925 completed FAIL: strict Main build/test/lint/APK/configuration-cache passed, but the API36 AndroidTest job failed 8/19. Six failures are mask/prewarm capture or prewarm READY expectation failures, one is `PHOTO_PICKER_TEST_IMAGE_NOT_FOUND`, and one is `DIRECT_ACTIVITY_READY_TIMEOUT`. The API36 build omitted `-PorbGlyphPrewarmTimeoutMs=720000`; the test helpers allow up to 740 s and the separate Tab3 workflow uses 720 s for software GLES. The Tab2 runner APK therefore retained the 90 s production default. This is a CI diagnostic configuration mismatch, while the picker failure remains independent. Artifact 16462137546 is metadata-only (51,745,722 bytes; SHA-256 c7791a248c6e6a141e0196944ca33b6d264f3d37039e918ef82f57a1d096fabd).
- Tab3 run 48646402679 completed FAIL: pinned baseline D1-D4 passed; exact-head round_04 failed at GPU_CAPTURE as `INSTRUMENTATION_INCOMPLETE` after GPU_CAPTURE_PROGRESS. The source prewarm manifest reports 82/82 complete, 0 failures, but the post-click attempt remained `CAPTURING_SOURCES` through the 120 s gate deadline. Runtime metrics report click-to-glyph-ready 2,793.210839 ms and click-to-ready-bundle 26,929.334699 ms; no T0 commit/RUNNING event was recorded; GPU-ready diagnostics are around 42.830 s. Diagnostic keyframe extraction found 0. Artifacts: full API36 16458194882 (208,241,701 bytes; SHA-256 227d672259b9c64199cb213ea453c558a6463ce73695d3b12eab456f616590ff), compact diagnostics 16460271079 (514,913 bytes; SHA-256 2b0bbf6abf72df7b6d1a758658d972f6124656ce8256ee579966dbd31777280a), APK 16460495772, R1.3 evidence 16459956742. None are locally materialized or visually reviewed.
- The next test correction sets 720 s only on Tab2 API36 diagnostic builds and extends direct-launch readiness to match that build input. Normal/debug delivery builds retain the 90 s default. This does not satisfy P01/P02 or establish a renderer pass. The runtime architecture still performs attempt-specific environment, particle, validation, and GPU work after click; the visible trigger must remain disabled until those exact current-attempt resources are prepared, and P02 remains 100 ms.
- Next entry: commit the CI-only timeout alignment and rerun exact-head Tab2/Tab3; then implement true `ATTEMPT_READY` with the chosen species/seed and immutable ReadyBundle prepared before the click. Add evidence for the precise T0/RUNNING failure and the required repeated-input timing. Do not download artifacts by an alternate route; the user cancelled the file-service egress request. Keep all Goal visual/device gates open and Huawei CMS-AL20 acceptance pending.
