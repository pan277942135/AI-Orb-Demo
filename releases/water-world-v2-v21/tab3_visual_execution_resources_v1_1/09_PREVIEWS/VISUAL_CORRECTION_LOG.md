# Visual correction iteration log

## Iteration 0 → 1

- Found: KF03 retained a bright shell ring because the curve returned 0.54 at 960 ms and the grayscale shell mask was amplified 3.25×. Changed the curve to reach zero at KF03 and kept the source mask's soft tonal range.
- Found: the material renderer ignored its generated normal field and the swatch used a different drawing function. Connected the normal map, strengthened white refraction, narrowed gold, and reused the same renderer for the swatch.
- Found: the glyph comparison overlaid binary bright support on a full screenshot. Split it into reference, observed support, authored body and color-coded overlay panels.

## Iteration 1 → 2

- Found: the filled shell was gone at KF03, but energy paths still read as a nearly closed orbit and the glyph body remained flat. Routed one main stream across the glyph field, consumed point width profiles, and interpolated phase visibility.

## Iteration 2 → 3

- Found: independent two-point stream strokes had visible gaps, and the spherical water proxy left a second orb silhouette at KF03. Switched to round-joined variable-width coverage masks, routed main paths through the ecology, reduced KF03 water volume, and increased the white refracted band.

## Final review

- Improved: KF03 filled shell is removed, variable-width paths are continuous, and KF06 has a readable `鲫鱼` with cyan fill, white highlight, gold edge and retained afterglow.
- Remaining: KF01/02 ecology is flat; KF03 still reads as orbital; KF04-KF06 letter form, material depth and path placement differ materially from the reference. Final status is `VISUAL_EXECUTION_RESOURCE_BLOCKED`.
- The output preserves preview snapshots from iterations 0, 1 and 2. No R9 PASS is recorded.
