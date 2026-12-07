# Work P0-03A: Production Code & Consumption Trace Audit
Identifies exact gaps where authored asset specifications are dropped or unconsumed by production Kotlin code and GLSL shaders:
1. **`shapeRetentionCurve` & `particleReleaseCurve`:** Unconsumed in `OrbGlyphObjectDissolveRenderer.kt` and `OrbGlyphShaders.kt` (planar linear wipe used instead of curved tear-down).
2. **`GOLD_FLOW_03`:** Defined in `ENERGY_PATHS.json` but has 0 bindings in `SOURCE_PATH_BINDINGS.json` and is dropped during upload in `OrbGlyphEnergyStreamRenderer.kt`.
3. **Flat 2D `Z=0` Ribbons:** `OrbGlyphEnergyStreamRenderer` and `OrbGlyphShaders` use 8-float 2D vertices with hardcoded `Z=0`.
4. **Voronoi-Only Stroke Reveal:** `OrbGlyphFinalRenderer` samples an R8 Voronoi texture instead of rendering dynamic calligraphic stroke geometry.
