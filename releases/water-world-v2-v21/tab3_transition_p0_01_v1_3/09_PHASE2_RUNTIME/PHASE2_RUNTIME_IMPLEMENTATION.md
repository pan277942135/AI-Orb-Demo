# Work P0 Phase 2 Runtime Implementation

Task ID: `AI_ORB_GLYPH_P0_FULL_TRANSITION_CLOSURE_V2`

This Phase 2 implementation consumes the frozen Phase 1 contracts in `06_TRANSITION_CONTRACTS/`. Those files remain unchanged. Runtime source identities are resolved from the renderer's live 56 `DrawBinding` records and checked against the frozen source groups before any mask is captured.

## Runtime closure

- The first transition in a scene and GL context captures the 29 OrbCore masks, both masks for each of four fish, 13 resident segment masks, and 32 spatial Z slices from the real `CoreVolume3D` volume: 82 GPU captures in total. A single pooled full resolution target handles regular masks; a pooled 256 by 256 R8 target handles CoreVolume slices. Source masks are retained by cache key and reused without per-frame `glReadPixels`.
- Five resident MAX unions are written from the actual segment pixels. Each union PNG is decoded and compared pixel by pixel with the MAX result before it is accepted. `SCENE_VISIBLE` stays `UNKNOWN` because the transition does not claim depth isolated visibility evidence.
- EnvironmentKeep is rendered from the existing scene pipeline using `background` and `B01` through `B09`. The post-final overlay restores that captured scene only under the union of the real captured Orb sources.
- Thirty eight deterministic source groups allocate a 32,768 particle budget with a minimum of 32 particles per group. The remaining particles follow the captured nonzero coverage counts. Each group also has its own cubic Bezier ribbon, source color, target range, release time, travel time, width, opacity, and frozen seed.
- The glyph is rasterized from the bundled MaShanZheng and Noto Sans SC font assets. The frozen matrix routes `鮰` to Noto Sans SC. Runtime creates alpha, SDF, skeleton, and fill samples and draws ink, crystal, white refraction, and thin gold layers.
- The animation clock begins only after source masks, particle groups, ribbons, font assets, shaders, and GPU uploads are ready. The timeline is 0, 320, 960, 1760, 2560, and 3200 ms. Preparation has a 30 second timeout and animation has an 8 second watchdog. A new request reuses source masks and rebuilds the current transition from KF01.
- A retrigger cancels the in-flight transition with a `CANCELLED_BY_RETRIGGER` runtime log before starting the next species. Activity or renderer release records cancellation; a recreated GL context records `CONTEXT_LOST`, ends the old request, and lets the scene initialize from its normal static baseline. Terminal callbacks are scoped by transition ID so a superseded request cannot reset the current UI state.

## Runtime evidence

The app writes per-run source capture, CoreVolume, resident union, particle allocation, energy stream, font mapping, timeline, GL identity, FBO state, memory, error, and frame progress manifests under app specific storage. It packages those files into a ZIP and exposes an OrbGlyph Evidence export button through Android's document picker. Every package contains `DEVICE_VISUAL_EVIDENCE_PENDING.md`; a physical device visual review has not been performed by this implementation step.

The static runtime contract shipped in the APK is `app/src/main/assets/transition_contracts/orb_glyph_runtime_contract_v2.json`. Device captures are generated only when the transition runs; this release directory contains no fabricated GPU captures.
