#!/usr/bin/env python3
"""Summarize static production FISH-pass captures and emit a compact review sheet."""

from __future__ import annotations

import base64
import io
import json
from pathlib import Path
import re
import sys

from PIL import Image, ImageChops, ImageDraw, ImageFont, ImageOps


THRESHOLD = 8


def read_capture(run_dir: Path) -> tuple[dict, dict[str, Image.Image]]:
    metadata_path = next(run_dir.rglob("capture.json"))
    metadata = json.loads(metadata_path.read_text())
    frames = {}
    for item in metadata["frames"]:
        frames[item["name"]] = Image.open(metadata_path.parent / item["png"]).convert("RGB")
    return metadata, frames


def difference_mask(image: Image.Image, empty: Image.Image) -> Image.Image:
    delta = ImageChops.difference(image, empty).convert("L")
    return delta.point(lambda value: 255 if value > THRESHOLD else 0)


def count_mask(mask: Image.Image) -> int:
    return sum(mask.histogram()[1:])


def iou(first: Image.Image, second: Image.Image) -> float:
    overlap = count_mask(ImageChops.multiply(first, second))
    union = count_mask(ImageChops.lighter(first, second))
    return overlap / union if union else 1.0


def safe_name(value: str) -> str:
    return re.sub(r"[^A-Za-z0-9_.-]", "_", value)


def fish_frame_name(index: int, object_id: str) -> str:
    return f"fish_{index + 1:02d}_{safe_name(object_id)}"


def fit_image(image: Image.Image, size: tuple[int, int]) -> Image.Image:
    return ImageOps.contain(image, size, method=Image.Resampling.LANCZOS)


def make_review_sheet(
    fish_rows: list[tuple[str, Image.Image, Image.Image, tuple[int, int, int, int]]],
    output_path: Path,
    comparison_label: str,
) -> bytes:
    panel_width = 275
    image_height = 148
    label_height = 24
    row_height = image_height + label_height
    gap = 6
    width = panel_width * 2 + gap
    height = row_height * len(fish_rows) + gap * (len(fish_rows) + 1)
    sheet = Image.new("RGB", (width, height), (15, 23, 34))
    draw = ImageDraw.Draw(sheet)
    font = ImageFont.load_default()

    for index, (object_id, good, bad, box) in enumerate(fish_rows):
        y = gap + index * (row_height + gap)
        for side, image, label in ((0, good, "GOOD"), (1, bad, comparison_label)):
            x = gap + side * panel_width
            draw.text((x + 2, y + 2), f"Fish {index + 1} · {object_id} · {label}", fill=(245, 247, 250), font=font)
            crop = image.crop(box)
            fitted = fit_image(crop, (panel_width - 4, image_height - 4))
            panel = Image.new("RGB", (panel_width, image_height), (5, 8, 13))
            panel.paste(fitted, ((panel_width - fitted.width) // 2, (image_height - fitted.height) // 2))
            sheet.paste(panel, (x, y + label_height))

    buffer = io.BytesIO()
    sheet.save(buffer, format="JPEG", quality=78, optimize=True)
    data = buffer.getvalue()
    output_path.write_bytes(data)
    return data


def main() -> int:
    evidence = Path(sys.argv[1])
    candidate_run_1 = evidence / "candidate_run_1"
    candidate_run_2 = evidence / "candidate_run_2"
    if not candidate_run_1.is_dir() or not candidate_run_2.is_dir():
        # Read the already archived endpoint run format without relabeling its evidence.
        candidate_run_1 = evidence / "known_bad_run_1"
        candidate_run_2 = evidence / "known_bad_run_2"
    run_specs = {
        "good_1": evidence / "known_good_run_1",
        "good_2": evidence / "known_good_run_2",
        "candidate_1": candidate_run_1,
        "candidate_2": candidate_run_2,
    }
    loaded = {key: read_capture(path) for key, path in run_specs.items()}
    fish_ids = [item["objectId"] for item in loaded["good_1"][0]["fishDraws"]]
    if len(fish_ids) != 4:
        raise SystemExit(f"EXPECTED_FOUR_FISH_IDENTITIES:{fish_ids}")

    masks: dict[str, dict[str, Image.Image]] = {}
    counts: dict[str, dict[str, int]] = {}
    boxes: dict[str, dict[str, tuple[int, int, int, int]]] = {}
    for run, (metadata, frames) in loaded.items():
        ids = [item["objectId"] for item in metadata["fishDraws"]]
        if set(ids) != set(fish_ids):
            raise SystemExit(f"FISH_IDENTITY_MISMATCH:{run}:{ids}")
        empty = frames["fish_pass_empty"]
        masks[run], counts[run], boxes[run] = {}, {}, {}
        for object_id in fish_ids:
            frame_name = fish_frame_name(ids.index(object_id), object_id)
            mask = difference_mask(frames[frame_name], empty)
            masks[run][object_id] = mask
            counts[run][object_id] = count_mask(mask)
            boxes[run][object_id] = mask.getbbox() or (0, 0, 0, 0)

    comparisons = []
    review_rows = []
    for index, object_id in enumerate(fish_ids):
        good_count = counts["good_1"][object_id]
        candidate_count = counts["candidate_1"][object_id]
        good_repeat_iou = iou(masks["good_1"][object_id], masks["good_2"][object_id])
        good_to_candidate_iou = iou(masks["good_1"][object_id], masks["candidate_1"][object_id])
        good_box = boxes["good_1"][object_id]
        left, top, right, bottom = good_box
        width, height = loaded["good_1"][1]["fish_pass_all"].size
        margin = max(8, int(max(right - left, bottom - top) * 0.24))
        crop_box = (
            max(0, left - margin), max(0, top - margin),
            min(width, right + margin), min(height, bottom + margin),
        )
        good_frames = loaded["good_1"][1]
        candidate_frames = loaded["candidate_1"][1]
        good_index = [item["objectId"] for item in loaded["good_1"][0]["fishDraws"]].index(object_id)
        candidate_index = [item["objectId"] for item in loaded["candidate_1"][0]["fishDraws"]].index(object_id)
        good_frame = good_frames[fish_frame_name(good_index, object_id)]
        candidate_frame = candidate_frames[fish_frame_name(candidate_index, object_id)]
        review_rows.append((object_id, good_frame, candidate_frame, crop_box))
        comparisons.append({
            "objectId": object_id,
            "goodPixels": good_count,
            "goodRepeat2Pixels": counts["good_2"][object_id],
            "candidatePixels": candidate_count,
            "candidateRepeat2Pixels": counts["candidate_2"][object_id],
            "goodRepeatMaskIoU": round(good_repeat_iou, 8),
            "goodVsCandidateMaskIoU": round(good_to_candidate_iou, 8),
            "candidateVsGoodCoverageRatio": round(candidate_count / good_count, 8) if good_count else None,
            "goodPixelBounds": list(good_box),
            "candidatePixelBounds": list(boxes["candidate_1"][object_id]),
            "sharedCropBounds": list(crop_box),
        })

    legacy_bad = candidate_run_1.name == "known_bad_run_1"
    review_path = evidence / ("fish_good_bad_review.jpg" if legacy_bad else "fish_good_candidate_review.jpg")
    comparison_label = "BAD" if legacy_bad else "CANDIDATE"
    sheet_bytes = make_review_sheet(review_rows, review_path, comparison_label)
    packaged_fish_meshes = {
        run: [
            {
                "objectId": item["objectId"],
                "meshPath": item.get("meshPath"),
                "sha256": item.get("packagedMeshSha256"),
                "vertexCount": item.get("packagedMeshVertexCount"),
                "indexCount": item.get("packagedMeshIndexCount"),
            }
            for item in metadata["fishDraws"]
        ]
        for run, (metadata, _frames) in loaded.items()
    }
    result = {
        "schema": "fourfish-endpoint-pixel-comparison/1.0",
        "status": "METRICS_ONLY_NO_AUTOMATIC_VISUAL_VERDICT",
        "threshold": THRESHOLD,
        "method": "Per-fish production FISH-pass image minus the same-attempt empty FISH-pass image; fixed staticZero snapshot.",
        "captures": {key: str(value) for key, value in run_specs.items()},
        "renderer": loaded["good_1"][0].get("glRenderer"),
        "apiLevel": loaded["good_1"][0].get("apiLevel"),
        "packagedFishMeshes": packaged_fish_meshes,
        "comparisons": comparisons,
        "reviewImage": review_path.name,
        "reviewImageBytes": len(sheet_bytes),
        "reviewImageBase64": base64.b64encode(sheet_bytes).decode("ascii"),
    }
    json_path = evidence / "pixel-comparison.json"
    json_path.write_text(json.dumps({k: v for k, v in result.items() if k != "reviewImageBase64"}, indent=2) + "\n")
    print("FOURFISH_PIXEL_COMPARISON_BEGIN")
    print(json.dumps({k: v for k, v in result.items() if k != "reviewImageBase64"}, separators=(",", ":")))
    print("FOURFISH_PIXEL_COMPARISON_END")
    print("FOURFISH_REVIEW_JPEG_BASE64_BEGIN")
    encoded = result["reviewImageBase64"]
    for start in range(0, len(encoded), 30_000):
        print(encoded[start:start + 30_000])
    print("FOURFISH_REVIEW_JPEG_BASE64_END")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
