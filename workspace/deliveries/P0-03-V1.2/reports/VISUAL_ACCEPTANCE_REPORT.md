# KF01–KF06 Visual Acceptance Report

**Status:** `GPU_VISUAL_NOT_RUN`

No device GPU capture was available in this environment. Missing frames: KF01, KF02, KF03, KF04, KF05, KF06. The comparison code and thresholds are frozen; run this tool with real device captures to obtain a PASS/FAIL verdict.

- Reference: `app/src/main/assets/Water World：鲫鱼凝字六帧分镜.png` (SHA-256 `9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8`)
- Scope: ANIMATION_VIEWPORT_ONLY (excludes phone bezel, Android status bar, top tab bar, bottom '研发诊断' button, and KF badge)
- Thresholds: IoU ≥ 0.85, centroid drift ≤ 0.05, contrast error ≤ 0.2

| KF | IoU | Centroid drift | Contrast error | Verdict |
|---|---|---|---|---|

Missing captures: KF01, KF02, KF03, KF04, KF05, KF06
