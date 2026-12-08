#!/usr/bin/env python3
"""KF01..KF06 visual acceptance for Water World V2.1 Tab 3 (P0-03 V1.2).

Compares captured device frames against the frozen six-frame reference
(`app/src/main/assets/Water World：鲫鱼凝字六帧分镜.png`) using the frozen ROI
(`docs/work/p0-03a/REFERENCE_KEYFRAME_ROI.json`) and the frozen thresholds
(`docs/work/p0-03a/13_KF01_KF06_VISUAL_ACCEPTANCE.json`).

Only the Animation Viewport is compared: phone bezel, status bar, tab bar,
diagnostic button and KF badge are excluded by the ROI.

Outputs (into --output):
  OVERLAY/KF0x_overlay.png   reference vs capture, side by side with edges
  DIFF/KF0x_diff.png         per-pixel difference heatmap
  VISUAL_ACCEPTANCE_REPORT.json
  VISUAL_ACCEPTANCE_REPORT.md

If any frame is missing the tool reports GPU_VISUAL_NOT_RUN and never claims PASS.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageStat

KEYFRAMES = ["KF01", "KF02", "KF03", "KF04", "KF05", "KF06"]
FOREGROUND_LUMINANCE_THRESHOLD = 42.0
COMPARE_SIZE = (318, 621)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def crop_viewport(image: Image.Image, keyframe: dict) -> Image.Image:
    viewport = keyframe["appViewportPx"]
    box = (viewport["x0"], viewport["y0"], viewport["x1"], viewport["y1"])
    return image.crop(box).convert("RGB").resize(COMPARE_SIZE, Image.LANCZOS)


def foreground_mask(image: Image.Image) -> list[bool]:
    gray = image.convert("L")
    return [value >= FOREGROUND_LUMINANCE_THRESHOLD for value in gray.getdata()]


def iou(mask_a: list[bool], mask_b: list[bool]) -> float:
    intersection = sum(1 for a, b in zip(mask_a, mask_b) if a and b)
    union = sum(1 for a, b in zip(mask_a, mask_b) if a or b)
    return 1.0 if union == 0 else intersection / union


def centroid(mask: list[bool], width: int, height: int) -> tuple[float, float]:
    total = 0
    sum_x = 0.0
    sum_y = 0.0
    for index, value in enumerate(mask):
        if value:
            total += 1
            sum_x += index % width
            sum_y += index // width
    if total == 0:
        return (0.5, 0.5)
    return (sum_x / total / max(width - 1, 1), sum_y / total / max(height - 1, 1))


def contrast(image: Image.Image) -> float:
    return ImageStat.Stat(image.convert("L")).stddev[0] / 255.0


def write_overlay(reference: Image.Image, capture: Image.Image, path: Path) -> None:
    width, height = COMPARE_SIZE
    canvas = Image.new("RGB", (width * 2 + 8, height), (8, 12, 16))
    canvas.paste(reference, (0, 0))
    canvas.paste(capture, (width + 8, 0))
    draw = ImageDraw.Draw(canvas)
    draw.line([(width + 3, 0), (width + 3, height)], fill=(240, 200, 90), width=2)
    path.parent.mkdir(parents=True, exist_ok=True)
    canvas.save(path)


def write_diff(reference: Image.Image, capture: Image.Image, path: Path) -> None:
    diff = ImageChops.difference(reference, capture).convert("L")
    heat = Image.new("RGB", diff.size)
    pixels = []
    for value in diff.getdata():
        normalized = min(value / 64.0, 1.0)
        pixels.append((int(255 * normalized), int(120 * (1.0 - normalized)), int(255 * (1.0 - normalized))))
    heat.putdata(pixels)
    path.parent.mkdir(parents=True, exist_ok=True)
    heat.save(path)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", default=".", help="repository root")
    parser.add_argument("--frames", required=True, help="directory containing KF01.png .. KF06.png")
    parser.add_argument("--output", required=True, help="evidence output directory")
    args = parser.parse_args()

    repo = Path(args.repo).resolve()
    frames_dir = Path(args.frames).resolve()
    output = Path(args.output).resolve()
    output.mkdir(parents=True, exist_ok=True)

    roi_path = repo / "docs/work/p0-03a/REFERENCE_KEYFRAME_ROI.json"
    acceptance_path = repo / "docs/work/p0-03a/13_KF01_KF06_VISUAL_ACCEPTANCE.json"
    roi = json.loads(roi_path.read_text(encoding="utf-8"))
    acceptance = json.loads(acceptance_path.read_text(encoding="utf-8"))
    criteria = acceptance["acceptanceCriteria"]

    reference_path = repo / roi["referenceImagePath"]
    reference_sha = sha256_file(reference_path)
    if reference_sha != roi["referenceImageSha256"]:
        print(f"REFERENCE_SHA_MISMATCH: {reference_sha}", file=sys.stderr)
        return 2

    reference_image = Image.open(reference_path).convert("RGB")
    keyframes = {row["keyframeId"]: row for row in roi["keyframes"]}

    rows = []
    missing = []
    for keyframe_id in KEYFRAMES:
        capture_path = frames_dir / f"{keyframe_id}.png"
        if not capture_path.is_file():
            missing.append(keyframe_id)
            continue
        capture_image = Image.open(capture_path).convert("RGB")
        reference = crop_viewport(reference_image, keyframes[keyframe_id])
        capture = crop_viewport(capture_image, keyframes[keyframe_id])
        reference_mask = foreground_mask(reference)
        capture_mask = foreground_mask(capture)
        reference_centroid = centroid(reference_mask, *COMPARE_SIZE)
        capture_centroid = centroid(capture_mask, *COMPARE_SIZE)
        drift = (
            (reference_centroid[0] - capture_centroid[0]) ** 2
            + (reference_centroid[1] - capture_centroid[1]) ** 2
        ) ** 0.5
        contrast_error = abs(contrast(reference) - contrast(capture))
        row_iou = iou(reference_mask, capture_mask)
        write_overlay(reference, capture, output / "OVERLAY" / f"{keyframe_id}_overlay.png")
        write_diff(reference, capture, output / "DIFF" / f"{keyframe_id}_diff.png")
        rows.append(
            {
                "keyframeId": keyframe_id,
                "captureSha256": sha256_file(capture_path),
                "iou": round(row_iou, 6),
                "centroidDriftNorm": round(drift, 6),
                "contrastError": round(contrast_error, 6),
                "referenceContrast": round(contrast(reference), 6),
                "captureContrast": round(contrast(capture), 6),
                "passed": row_iou >= criteria["minimumIoU"]
                and drift <= criteria["maxCentroidDriftNorm"]
                and contrast_error <= criteria["maxContrastError"],
            }
        )

    if missing:
        status = "GPU_VISUAL_NOT_RUN"
        summary = (
            "No device GPU capture was available in this environment. "
            f"Missing frames: {', '.join(missing)}. The comparison code and thresholds are frozen; "
            "run this tool with real device captures to obtain a PASS/FAIL verdict."
        )
    else:
        status = "PASS" if all(row["passed"] for row in rows) else "FAIL"
        summary = "All six keyframes satisfy the frozen IoU, centroid and contrast thresholds." if status == "PASS" else (
            "At least one keyframe violates the frozen thresholds. Thresholds were not modified."
        )

    report = {
        "schema": "water-world-kf01-kf06-visual-acceptance-report/1.0",
        "taskId": "WORKBUDDY_WATER_WORLD_P0_03_V1_2",
        "status": status,
        "summary": summary,
        "criteria": criteria,
        "referenceImage": {
            "path": roi["referenceImagePath"],
            "sha256": reference_sha,
            "dimensions": roi["referenceImageDimensions"],
        },
        "scope": roi["acceptanceTargetScope"],
        "compareSize": list(COMPARE_SIZE),
        "foregroundLuminanceThreshold": FOREGROUND_LUMINANCE_THRESHOLD,
        "frames": rows,
        "missingFrames": missing,
    }
    (output / "VISUAL_ACCEPTANCE_REPORT.json").write_text(
        json.dumps(report, indent=2) + "\n", encoding="utf-8"
    )

    lines = [
        "# KF01–KF06 Visual Acceptance Report",
        "",
        f"**Status:** `{status}`",
        "",
        summary,
        "",
        f"- Reference: `{roi['referenceImagePath']}` (SHA-256 `{reference_sha}`)",
        f"- Scope: {roi['acceptanceTargetScope']}",
        f"- Thresholds: IoU ≥ {criteria['minimumIoU']}, centroid drift ≤ {criteria['maxCentroidDriftNorm']}, "
        f"contrast error ≤ {criteria['maxContrastError']}",
        "",
        "| KF | IoU | Centroid drift | Contrast error | Verdict |",
        "|---|---|---|---|---|",
    ]
    for row in rows:
        lines.append(
            f"| {row['keyframeId']} | {row['iou']:.4f} | {row['centroidDriftNorm']:.4f} | "
            f"{row['contrastError']:.4f} | {'PASS' if row['passed'] else 'FAIL'} |"
        )
    if missing:
        lines += ["", f"Missing captures: {', '.join(missing)}"]
    (output / "VISUAL_ACCEPTANCE_REPORT.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    print(json.dumps({"status": status, "rows": len(rows), "missing": missing}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
