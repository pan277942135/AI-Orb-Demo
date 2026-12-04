# Resource validation report

All work in this report is offline resource derivation. No Android build, API36 emulator, device, hardware GPU capture or runtime animation test was run.

- Source Main SHA: `35f5e735d1ba2570968447ece20ffed60d2a0069`
- Current DrawBindings SHA256: `0518a3a179be9801a37256bc4f626e5be4303d438183be51e0652da55af3ebf7`
- Master SHA256: `9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8`
- Source ZIP A SHA256: `15353563aa30b72e91ef28ce9fe987e113eb6eaafa4c7aeb4d6af1e8eec31ecd`
- Source ZIP B SHA256: `28f8918c39f6e875602d3a7e90775e9d455aa6c4e42783247d1104c3b4509679`
- Main runtime texture archive SHA256: `6b85708fc5eccf8f5c130b1d9c48bfd59abc829b178db9dd0729b4ef7b065095`

## Generated resource counts

- Frame crops and effect ROIs: 6
- Object masks: 50/50; Fish source alpha and projected coverage masks: 8; Resident unions: 5; CoreVolume spatial slices: 32; EnvironmentKeep: 10
- Dissolve fields: 46/46
- Measured energy trace candidates: 97; source groups: 38/38 candidate references
- Glyph resources: 15/15
- Crystal material profiles: 3/3; layers per profile: 7
- Timeline observations: 6/6

## Resource verification detail

- Every 1254×1254 scene mask records normalized bounds, nonzero coverage, alpha min/max/mean and a 256-bin alpha histogram. Source mask PNG dimensions and hashes are recorded in `02_MASKS/mask_manifest.json`.
- Resident union validation compares every output pixel with pixelwise MAX over its source segments; all five reports include the measured pixel difference.
- CoreVolume slice dimensions, spatial Z index, z coordinate, alpha-derived density mask and source texture SHA are recorded individually.
- Energy trace geometry stores Bezier segments, centerline samples, measured width and opacity profiles, RGB samples, branch nodes, source keyframe and candidate classification; each path has an SVG and JSON artifact.
- Font cmap coverage is checked against both shipped TTF assets; vector outlines and raster masks are independent files. Skeleton chains are geometric centerlines, not verified handwriting strokes.
- Material colors and pixel support are measured from the frozen storyboard. Physical alpha, roughness, refraction, emission and semantic layer separation remain explicitly unresolved.
- Every PNG, JSON, SVG and NPZ is opened or parsed before ZIP creation; zero-length resources fail preflight.

## Archive integrity

- Resource files parsed before final report generation: 747
- Final ZIP CRC, per-member SHA256, manifest membership and SHA256SUMS entries are verified after archive creation; see the G9 row below.

## Gate results

### G0_SOURCE_LOCK: PASS

main SHA, remote main, immutable master, source archives, current 56-row draw binding and current inputs are hashed

### G1_SIX_FRAME_CLOSURE: BLOCKED

6/6 exact crops, 6/6 manual effect ROIs, 6/6 coordinate transforms and six independent previews

- Object regions in the storyboard are composite; individual semantic object masks and normalized per-object frame regions cannot be verified from these stills.

### G2_MASK_CLOSURE: BLOCKED

ordinary masks 50/50; non-empty object contribution masks 50/50; resident unions 5/5 pixelwise MAX difference=0; CoreVolume slices=32/32; EnvironmentKeep=10/10

- Water CONTRIBUTION_MASK uses the named frozen reference snapshot as scene input; it is a software proxy, not the current Main renderer's actual scene snapshot.

### G3_DISSOLVE_FIELD_CLOSURE: BLOCKED

46/46 object fields; every field derives from its object mask and the KF06 target region; SDF, direction, front and flow maps emitted

- Water's source field inherits a contribution mask based on a frozen reference snapshot proxy.

### G4_ENERGY_STREAM_CLOSURE: BLOCKED

97 visible color-support component traces; 38/38 source groups have mask and candidate path references; each trace has SVG and JSON geometry

- The frozen storyboard has no source identity or motion history tying any particle group to a visible trace; source-to-path links remain review candidates.

### G5_GLYPH_CLOSURE: BLOCKED

15/15 catalog glyph vectors, fill masks, SDFs, skeleton graphs, stroke-path geometry, metrics and material bindings; TTF cmap coverage checked

- Geometric skeleton-chain ordering is not a verified animation stroke sequence; no standard calligraphic order is asserted.
- The crucian carp font outline has not been pixel-registered to the KF04–KF06 handwritten reference glyph.

### G6_MATERIAL_CLOSURE: BLOCKED

3/3 profiles and 7 measured-support layer records per frame

- Opaque still pixels cannot resolve alpha, roughness, physical refraction strength, emission/bloom contribution, or the semantic identity of overlapping material layers.

### G7_TIMELINE_EVIDENCE: PASS

Six visible recording timer values recorded separately from historical runtime milliseconds; runtime absolute mapping explicitly unresolved

### G8_BINDING_CLOSURE: BLOCKED

56/56 DrawBindings, 46/46 dissolve objects, 38/38 particle groups, 15/15 glyphs and six keyframes have resource references; descriptor count=57

- Particle source groups point to measured candidate paths, but the source-to-visible-trace ownership is unresolved and therefore not an admitted binding.

### G9_FINAL_ZIP: PASS

ZIP CRC=PASS; manifest/files match=True; file count=753
