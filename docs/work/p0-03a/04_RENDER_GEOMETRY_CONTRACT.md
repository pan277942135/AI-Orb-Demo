# Work P0-03A: Render Geometry Contract (3D Water Light Mesh & 15 Paths)
Defines the technical contract for 3D Water Light Mesh generation, correcting the flat 2D `Z=0` ribbon limitation and fixing the missing `GOLD_FLOW_03` binding issue.

## 1. 15-Path Inventory Audit
- 4 `MAIN_WATER_LIGHT` paths (`WATER_MAIN_01..04`).
- 3 `GOLD_FILAMENT` paths (`GOLD_FLOW_01..03` — noting `GOLD_FLOW_03` currently has 0 bindings in `SOURCE_PATH_BINDINGS.json`, which must be wired in P0-03).
- 8 `SECONDARY_WATER_WISP` paths (`CYAN_WISP_01..08`).

## 2. Vertex Layout Contract
Every vertex must carry:
- `position.xyz` (3 floats)
- `tangent.xyz` (3 floats)
- `normal.xyz` (3 floats)
- `uv.xy` (2 floats)
- `width` (1 float)
- `alpha` (1 float)
- `color.rgb` (3 floats)
- `depthLayer` (1 int)
- `pathId` (1 int)
- `phase` (1 float)
