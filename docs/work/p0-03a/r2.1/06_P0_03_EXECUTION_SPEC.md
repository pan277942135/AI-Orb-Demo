# R2.1 Task 06: Autonomous P0-03 Execution Specification (P0-1..P0-7)
Complete, self-contained development specification for the next Codex instance to implement P0-03 without further research.

## 1. Seven Development Phases
- **P0-1:** Real Liquid Teardown (Consume `shapeRetentionCurve` and `particleReleaseCurve` in `OrbGlyphObjectDissolveRenderer.kt` and `OrbGlyphShaders.kt`).
- **P0-2:** 3D Dynamic Water Light Mesh (Replace flat 2D `Z=0` ribbons in `OrbGlyphEnergyStreamRenderer.kt` with full 3D extruded geometry).
- **P0-3:** Real Calligraphy Stroke Geometry (Triangulate 43 strokes from `GLYPH_STROKES.json` into dynamic stroke meshes).
- **P0-4:** Crystal Material Finalization (Wire all 8 crystal material textures and upgrade `FINAL_GLYPH_FRAGMENT` shader).
- **P0-5:** Six-Frame Visual Verification (Automated diff and IoU acceptance testing).
- **P0-6:** Background Prewarm Finalization (Ensure `PAGE_ENTER_TO_READY <= 5000ms`).
- **P0-7:** APK Delivery & Evidence Packaging.
