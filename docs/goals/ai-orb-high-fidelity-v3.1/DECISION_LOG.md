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
