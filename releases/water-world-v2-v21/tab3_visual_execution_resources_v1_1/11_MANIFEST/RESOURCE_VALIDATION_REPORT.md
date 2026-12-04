# Resource validation report — V1.1 incremental design

- Start Main: `df4db04e8a357b3c258861ad1b5fd7ad4ee0f710`; production baseline: `35f5e735d1ba2570968447ece20ffed60d2a0069`.
- Master: `9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8`; frozen V1.0 ZIP: `f597ecc4d900cb6f93016a056abe57b2f295cd936c1be773bc10afc491cbfcd7` (`46304882` bytes, 753 members).
- No production Kotlin, GLSL, Activity, Renderer, APK, Android build, API36 emulator or hardware test was run.
- Dynamic MP4s were decoded and reviewed; both are `UNRELATED_REFERENCE` to the target transition.
- V1.0's historical `RESOURCE_ADMISSION_BLOCKED` report is unchanged. Water remains `RUNTIME_MASK_VALIDATION_PENDING`.
- Resource checks: 46/46 objects; 38/38 deterministic authored source bindings; 7 main/gold streams + 8 secondary paths; 43 glyph geometry paths; 15/15 V1.0 species dependencies; 3200 ms / six frames; independent material fields emitted.
- Recomposition products include six PNGs, per-frame fixed-camera references, overlays, heatmaps, metrics, and a 96-frame, 30 fps continuous design video.

## R0–R8

- R0: PASS
- R1: PASS
- R2: PASS
- R3: PASS
- R4: PASS
- R5: BLOCKED_VISUAL_MATERIAL_FIDELITY
- R6: PASS
- R7: BLOCKED_VISUAL_FIDELITY — offline resources exist but the fixed-camera comparison has a substantial subject gap
- R8: PASS — file inventory, SHA256, dependency references and ZIP CRC verified

R7 is blocked by the visible differences documented in 08_RECOMPOSITION/RECOMPOSITION_EVALUATION.md. Asset parsing, generated image/video decoding, dependency hashes, manifest membership and ZIP CRC are separate R8 integrity checks. No one-number score overrides the fixed-camera subject review.
