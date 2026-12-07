# Work P0-03A: Reference Image Pixel & ROI Analysis
Derived from direct R,G,B scanline analysis of `1024x1536` reference PNG `Water World：鲫鱼凝字六帧分镜.png`.

## 1. Frame Partitioning (6 Keyframes)
- **KF01 (0ms):** Orb condensation stage (animation viewport bounds `[16, 123, 333, 546]`).
- **KF02 (320ms):** Orb teardown and initial water light emission (animation viewport bounds `[355, 123, 670, 546]`).
- **KF03 (960ms):** Fluid circulation and energy wisp acceleration (animation viewport bounds `[690, 123, 1008, 546]`).
- **KF04 (1760ms):** Stroke skeleton reveal and calligraphy formation start (animation viewport bounds `[15, 793, 334, 1217]`).
- **KF05 (2560ms):** Crystal material lighting and specular highlight refinement (animation viewport bounds `[355, 793, 670, 1217]`).
- **KF06 (3200ms):** Final crystallized dual-character glyph「鲫鱼」presentation (animation viewport bounds `[689, 793, 1009, 1217]`).

## 2. Quantitative Color & Luminance Profiles
- **Background Median Luminance:** Dark deep-water teal/slate background across frames (`10.81..15.32` on 0-255 scale).
- **Foreground Active Area Ratios:** Range from `0.3447` (KF06) to `0.5874` (KF02).
- **Color Distribution Ratios (Ice-White / Gold / Cyan / Emerald):**
  - KF01: Ice-White `5.4%`, Gold `3.8%`, Cyan Fluid `8.9%`, Emerald Bio `15.4%`.
  - KF06: Ice-White `4.3%`, Gold `1.1%`, Cyan Fluid `8.1%`, Emerald Bio `7.5%`.
- **Contrast Ratios:** Range from `3.705` (KF03) to `4.572` (KF01).
