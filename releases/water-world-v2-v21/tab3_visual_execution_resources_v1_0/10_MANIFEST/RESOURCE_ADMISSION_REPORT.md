# Resource admission report

**Status: `RESOURCE_ADMISSION_BLOCKED`**

Admission requires all G0–G9 to pass. Resource counts and archive integrity do not override a blocked semantic evidence gate.

## G0_SOURCE_LOCK: PASS

main SHA, remote main, immutable master, source archives, current 56-row draw binding and current inputs are hashed

## G1_SIX_FRAME_CLOSURE: BLOCKED

6/6 exact crops, 6/6 manual effect ROIs, 6/6 coordinate transforms and six independent previews

- Object regions in the storyboard are composite; individual semantic object masks and normalized per-object frame regions cannot be verified from these stills.

## G2_MASK_CLOSURE: BLOCKED

ordinary masks 50/50; non-empty object contribution masks 50/50; resident unions 5/5 pixelwise MAX difference=0; CoreVolume slices=32/32; EnvironmentKeep=10/10

- Water CONTRIBUTION_MASK uses the named frozen reference snapshot as scene input; it is a software proxy, not the current Main renderer's actual scene snapshot.

## G3_DISSOLVE_FIELD_CLOSURE: BLOCKED

46/46 object fields; every field derives from its object mask and the KF06 target region; SDF, direction, front and flow maps emitted

- Water's source field inherits a contribution mask based on a frozen reference snapshot proxy.

## G4_ENERGY_STREAM_CLOSURE: BLOCKED

97 visible color-support component traces; 38/38 source groups have mask and candidate path references; each trace has SVG and JSON geometry

- The frozen storyboard has no source identity or motion history tying any particle group to a visible trace; source-to-path links remain review candidates.

## G5_GLYPH_CLOSURE: BLOCKED

15/15 catalog glyph vectors, fill masks, SDFs, skeleton graphs, stroke-path geometry, metrics and material bindings; TTF cmap coverage checked

- Geometric skeleton-chain ordering is not a verified animation stroke sequence; no standard calligraphic order is asserted.
- The crucian carp font outline has not been pixel-registered to the KF04–KF06 handwritten reference glyph.

## G6_MATERIAL_CLOSURE: BLOCKED

3/3 profiles and 7 measured-support layer records per frame

- Opaque still pixels cannot resolve alpha, roughness, physical refraction strength, emission/bloom contribution, or the semantic identity of overlapping material layers.

## G7_TIMELINE_EVIDENCE: PASS

Six visible recording timer values recorded separately from historical runtime milliseconds; runtime absolute mapping explicitly unresolved

## G8_BINDING_CLOSURE: BLOCKED

56/56 DrawBindings, 46/46 dissolve objects, 38/38 particle groups, 15/15 glyphs and six keyframes have resource references; descriptor count=57

- Particle source groups point to measured candidate paths, but the source-to-visible-trace ownership is unresolved and therefore not an admitted binding.

## G9_FINAL_ZIP: PASS

ZIP CRC=PASS; manifest/files match=True; file count=753
