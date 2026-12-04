# R1 offline recomposition evaluation — visual gate blocked

The candidates were rendered from V1.0 masks, authored R1 dissolve timing, 15 flow paths, V1.0 glyph geometry, generated SDF/height/bevel/normal fields and the 3200 ms timeline. Candidate frames contain no reference-frame pixels. All comparisons use the fixed-camera transform.

## Result

The execution resources and previews are structurally complete, but the final recompose does **not** approach the frozen high-fidelity appearance closely enough for visual admission. Three targeted corrections were performed; before/after comparisons are retained in `09_PREVIEWS/ITERATION_0_*`, `ITERATION_1_*` and `ITERATION_2_*`.

- KF01/KF02: the orb, four fish and plants remain recognizable, but fish, rocks, water and shell read as simplified flat mask fills compared with the detailed reference materials.
- KF03: the filled sphere shell and most of the spherical water proxy are released by 960 ms. Fish remain identifiable, but outer energy paths still read as an orb-like orbit around the scene, unlike the reference's irregular liquid release; ecology remains too flat.
- KF04: the same glyph identity progressively appears, but the result reads too much like a font fill crossed by vector bands, rather than continuous liquid calligraphy.
- KF05/KF06: `鲫鱼` is legible, and a white refraction band, gold edge and afterglow are present. The material lacks the reference's layered glass depth and hand-shaped stroke profile; several paths cross the glyph mechanically.

Global SSIM/MAE are diagnostic only and do not override subject mismatch. R5 and R7 are blocked. Do not mark `VISUAL_EXECUTION_RESOURCE_ADMISSION_PASS`; RT01–RT08 also remain pending because no device/GPU runtime was run.
