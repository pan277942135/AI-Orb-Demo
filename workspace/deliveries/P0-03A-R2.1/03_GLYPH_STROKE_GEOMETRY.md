# R2.1 Task 03: Calligraphy Stroke Geometry Implementation
Defines how 43 authored strokes are triangulated into dynamic calligraphic geometry instead of relying on a static 2D Voronoi R8 reveal texture.

## 1. Gap Remediation
- **Short Strokes:** 10 strokes with $\le 2$ centerline points are expanded via cubic B-spline control points.
- **Width Resampling:** Width profiles are linearly interpolated to match centerline point counts 1:1.
- **Junctions:** Connection nodes in `GLYPH_STROKES.json` are parsed to ensure continuity at stroke intersections.
