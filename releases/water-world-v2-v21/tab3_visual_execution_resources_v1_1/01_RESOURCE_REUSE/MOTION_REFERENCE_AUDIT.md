# Motion reference audit — decoded video findings

Both candidate MP4s were probed with `ffprobe`, fully decoded with FFmpeg, and reviewed as contact sheets. Their image sequences show a centered aqua globe with orbiting cyan/white/gold ribbons, watery interior shading, green flowing fins, bubbles and a dark teal background. Across the sampled frames those elements rotate or ripple in place. No fish ecology, six-step Orb breakup, or Chinese calligraphic formation appears. Neither clip can be aligned frame-to-frame with frozen KF01–KF06.

| File | Stream details | Finding |
|---|---|---|
| `public/assets/aistudio/SVID_20261120_144715_1_af7572d7.mp4` | H.264, 868×1918, 4.555 s, 80 frames | `UNRELATED_REFERENCE` to the six-frame dissolve sequence; style-only context (liquid orbit ribbons, glow and bubbles). |
| `public/assets/aistudio/SVID_20261122_125445_1_06d6959e.mp4` | H.264, 868×1920, 11.883 s, 296 frames | `UNRELATED_REFERENCE` to the six-frame dissolve sequence; style-only context (orb loops and fluid interior). |

The R1 paths are `AUTHORED_DESIGN` anchored to the frozen stills and V1.0 color-support candidate IDs. No trajectory is described as restored from original motion. The original runtime-time mapping remains `UNRESOLVED`; this design follows the existing 0/320/960/1760/2560/3200 ms production contract.
