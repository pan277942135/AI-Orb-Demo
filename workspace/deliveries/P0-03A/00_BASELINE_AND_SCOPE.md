# Work P0-03A: Baseline and Scope Contract
**Task ID:** `WATER_WORLD_P0_03A_HIGH_FIDELITY_IMPLEMENTATION_CONTRACT_V2`  
**Repository:** `pan277942135/AI-Orb-Demo`  
**Baseline Main SHA:** `2002c4efa6f8ad4b5153e13258ac55df25b4b37a`  
**Environment Git Status:** `MAIN_PUSH_BLOCKED` (AI Studio container lacks `.git` repository and remote credentials; workspace writable, build and Robolectric staging tests verified).  
**Sole Visual Reference:** `app/src/main/assets/Water World：鲫鱼凝字六帧分镜.png` (SHA-256: `9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8`).  

## 1. Scope Boundaries (Strict)
- **Documentation & Implementation Contract Freeze ONLY.**
- **MUST NOT** modify `app/src/main` production source code.
- **MUST NOT** modify original design assets.
- **MUST NOT** rebuild APK, run full instrumented tests, create new git branches, or force-push.
- **MUST STOP** immediately upon completing P0-03A deliverables.

## 2. Re-Verified Asset Inventory (14/14 V1.1 Production Resources)
All 14 resources in `app/src/main/assets/transition_visual_execution/v1_1/` are 100% verified with exact byte counts and SHA-256 matches:
1. `OBJECT_BEHAVIOR.json` (`69429` bytes, 46 objects)
2. `ENERGY_PATHS.json` (`403818` bytes, 15 paths)
3. `SOURCE_PATH_BINDINGS.json` (`17315` bytes, 38 bindings)
4. `GLYPH_STROKES.json` (`65413` bytes, 43 strokes for「鲫鱼」)
5. `CRYSTAL_MATERIAL_PRESET.json` (`1887` bytes, 12 parameters)
6–13. Eight material PNG files (`crucian_glyph_fill_mask.png`, `crucian_glyph_sdf.png`, `crucian_glyph_height_field.png`, `crucian_glyph_normal_map.png`, `crucian_glyph_bevel_field.png`, `crucian_directional_highlight_mask.png`, `crucian_gold_edge_profile.png`, `crucian_volume_glow_profile.png`, all `972x542` cropped from `1254x1254` rect `[141, 366, 1113, 908]`).
14. `TIMELINE.json` (`413` bytes, duration = 3200ms).
