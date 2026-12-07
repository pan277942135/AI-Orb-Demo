# R2.1 Task 03: Crystal Material End-to-End Implementation Contract
Defines the 4-layer final material model and shader upgrade path for the 8 prebaked crystal material textures.

## 1. Eight Material Resources Mapped
1. `crucian_glyph_fill_mask.png` -> Texture Unit 3 (Base Shape)
2. `crucian_glyph_sdf.png` -> Texture Unit 4 (SizedBox & Edge SDF)
3. `crucian_glyph_height_field.png` -> Texture Unit 5 (Parallax / Volume Height)
4. `crucian_glyph_normal_map.png` -> Texture Unit 6 (Surface Normals / Bevel)
5. `crucian_glyph_bevel_field.png` -> Texture Unit 7 (Edge Bevel Profile)
6. `crucian_directional_highlight_mask.png` -> Texture Unit 8 (Ice-White Core Highlights)
7. `crucian_gold_edge_profile.png` -> Texture Unit 9 (Metallic Gold Edges)
8. `crucian_volume_glow_profile.png` -> Texture Unit 10 (Internal Cyan Glow)

## 2. Shader Upgrade Spec
Replace hardcoded procedural SDF shading with full 8-texture multi-sample fragment evaluation, dynamic UV aspect-ratio correction, chromatic dispersion refraction, and directional metallic gold edge sheen.
