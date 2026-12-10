#!/usr/bin/env python3
"""Create a small, run-tied review artifact without APKs or raw recordings."""
from __future__ import annotations

import argparse
import json
import os
import tempfile
import zipfile
from pathlib import Path


JSON_REPORTS = (
    "round-metadata.json", "failure_classification.json", "instrumentation.log.result.json",
    "transition_runtime_diagnostics.json", "animation_timing_report.json",
    "orb_click_runtime.json", "screenshot_capture_diagnostic.json",
    "build_identity.json", "emulator_config.json", "gl_device_info.json",
    "prewarm_runtime_manifest.json", "shader_compile_report.json",
    "transition_capture_progress.json", "transition_mask_capture_manifest.json",
    "transition_mask_evidence_manifest.json",
)
TEXT_REPORTS = ("round_report.md", "round-exit-status.txt", "instrumentation-status.txt", "screenrecord-status.txt")
LOG_TAIL_FILES = (
    "instrumentation.log", "logcat_all.txt", "adb-pull.log",
    "host_diagnostics/host-monitor.log", "crash_tombstones/lastanr.txt",
)
VISUAL_DIAGNOSTIC_FILES = (
    "orb_before_click.png", "orb_before_click_control.png", "surface_geometry.json",
    "orb_t0.png", "orb_t320.png", "orb_t500.png", "orb_t960.png",
    "orb_t1760.png", "orb_t2560.png", "orb_t3200.png",
)


def write_tail(source: Path, destination: Path, max_bytes: int = 100_000) -> None:
    if not source.is_file():
        return
    data = source.read_bytes()
    suffix = data[-max_bytes:]
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(suffix)


def add_optional(source: Path, destination: Path, root: Path) -> bool:
    if not source.is_file():
        return False
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(source.read_bytes())
    return True


def make_contact_sheets(evidence: Path, destination: Path) -> list[Path]:
    try:
        from PIL import Image, ImageDraw, ImageFont
    except ImportError:
        return []
    created: list[Path] = []
    for round_dir in sorted((evidence / "screenrecord-diagnostic").glob("round_*")):
        dense = round_dir / "DENSE_GRID"
        paths = sorted(dense.glob("t*ms.png"))
        if not paths:
            continue
        samples = []
        manifest_path = round_dir / "SCREENRECORD_KEYFRAME_DIAGNOSTIC.json"
        manifest = {}
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            pass
        by_path = {row.get("path"): row for row in manifest.get("samples", []) if isinstance(row, dict)}
        for path in paths:
            try:
                image = Image.open(path).convert("RGB")
                image.thumbnail((196, 348), Image.Resampling.LANCZOS)
            except OSError:
                continue
            row = by_path.get(f"DENSE_GRID/{path.name}", {})
            label = f"{path.stem} | src={row.get('sourceFrameIndex', 'NA')} | pts={row.get('sourcePtsMs', 'NA')}"
            samples.append((image.copy(), label))
        if not samples:
            continue
        columns, cell_w, cell_h, label_h = 5, 210, 385, 26
        rows = (len(samples) + columns - 1) // columns
        sheet = Image.new("RGB", (columns * cell_w, rows * (cell_h + label_h)), (20, 24, 30))
        draw = ImageDraw.Draw(sheet)
        for index, (image, label) in enumerate(samples):
            x = (index % columns) * cell_w
            y = (index // columns) * (cell_h + label_h)
            sheet.paste(image, (x + (cell_w - image.width) // 2, y))
            draw.text((x + 3, y + cell_h + 2), label[:36], fill=(255, 226, 96))
        destination.mkdir(parents=True, exist_ok=True)
        output = destination / f"{round_dir.name}_97_SAMPLE_CONTACT_SHEET.jpg"
        sheet.save(output, format="JPEG", quality=76, optimize=True)
        created.append(output)

        keyframe_dir = round_dir / "KF_DENSE"
        keyframe_paths = [keyframe_dir / f"KF0{index}.png" for index in range(1, 7)]
        images = []
        for path in keyframe_paths:
            if not path.is_file():
                continue
            try:
                image = Image.open(path).convert("RGB")
                image.thumbnail((300, 540), Image.Resampling.LANCZOS)
                images.append((image.copy(), path.stem))
            except OSError:
                continue
        if images:
            columns, cell_w, cell_h, label_h = 3, 310, 570, 30
            rows = (len(images) + columns - 1) // columns
            keyframes = Image.new("RGB", (columns * cell_w, rows * (cell_h + label_h)), (20, 24, 30))
            draw = ImageDraw.Draw(keyframes)
            for index, (image, label) in enumerate(images):
                x = (index % columns) * cell_w
                y = (index // columns) * (cell_h + label_h)
                keyframes.paste(image, (x + (cell_w - image.width) // 2, y))
                draw.text((x + 5, y + cell_h + 4), f"{label} | {LABEL_NOTE}", fill=(255, 226, 96))
            output = destination / f"{round_dir.name}_KEYFRAMES_CONTACT_SHEET.jpg"
            keyframes.save(output, format="JPEG", quality=80, optimize=True)
            created.append(output)
    return created


LABEL_NOTE = "DIAGNOSTIC_ONLY"


def build(evidence: Path, source_sha: str, output: Path) -> dict:
    with tempfile.TemporaryDirectory(prefix="candidate-diagnostics-") as temp_name:
        temp = Path(temp_name)
        available: list[str] = []
        top_names = (
            "source-revisions.txt", "failure-classification.txt", "failure-classification.json",
            "candidate-round-failure.json", "SIX_ROUND_EXECUTION_LEDGER.json",
            "R1_3_EXECUTION_LEDGER.json", "R1_3_CANDIDATE_SMOKE_REPORT.json",
        )
        for name in top_names:
            source = evidence / name
            if add_optional(source, temp / name, evidence):
                available.append(name)
        rounds_root = evidence / "current"
        for index in range(1, 7):
            round_name = f"round_{index:02d}"
            source_dir = rounds_root / round_name
            for name in JSON_REPORTS + TEXT_REPORTS:
                source = source_dir / name
                destination = Path("rounds") / round_name / name
                if add_optional(source, temp / destination, evidence):
                    available.append(destination.as_posix())
            junit = source_dir / "instrumentation.xml"
            if add_optional(junit, temp / "rounds" / round_name / "instrumentation.xml", evidence):
                available.append(f"rounds/{round_name}/instrumentation.xml")
            for name in LOG_TAIL_FILES:
                source = source_dir / name
                if source.is_file():
                    destination = temp / "rounds" / round_name / name
                    write_tail(source, destination)
                    available.append(destination.relative_to(temp).as_posix())
            for name in VISUAL_DIAGNOSTIC_FILES:
                source = source_dir / "app_external_files" / "p0_01_orb_visual" / name
                destination = temp / "rounds" / round_name / "visual" / name
                if add_optional(source, destination, evidence):
                    available.append(destination.relative_to(temp).as_posix())
        screenrecord_root = evidence / "screenrecord-diagnostic"
        for round_name in ("round_04", "round_05"):
            for name in ("EXTRACTION_SUMMARY.json", "SCREENRECORD_KEYFRAME_DIAGNOSTIC.json"):
                source = screenrecord_root / round_name / name
                destination = temp / "screenrecord" / round_name / name
                if add_optional(source, destination, evidence):
                    available.append(destination.relative_to(temp).as_posix())
        contact_sheets = make_contact_sheets(evidence, temp / "visual-review")
        available.extend(path.relative_to(temp).as_posix() for path in contact_sheets)

        first_failure = {}
        try:
            first_failure = json.loads((evidence / "candidate-round-failure.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            pass
        summary = [
            "# API36 Candidate diagnostics",
            "",
            f"- Source SHA: `{source_sha}`",
            f"- First failed round: `{first_failure.get('failedRound') or 'not identified'}`",
            f"- Classification: `{first_failure.get('classification') or 'not recorded'}`",
            f"- Failed stage: `{first_failure.get('failedStage') or 'not recorded'}`",
            f"- Root cause: {first_failure.get('rootCause') or 'not recorded'}",
            "- Visual frames and contact sheets: `DIAGNOSTIC_ONLY`; emulator/GPU and device acceptance remain pending.",
            "- Raw APKs and full screenrecordings are excluded; this ZIP is sized for direct review and transfer.",
            "",
            "## Included files",
            "",
            *[f"- `{name}`" for name in sorted(set(available))],
            "",
        ]
        (temp / "SUMMARY.md").write_text("\n".join(summary), encoding="utf-8")
        output.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
            for path in sorted(temp.rglob("*")):
                if path.is_file():
                    archive.write(path, path.relative_to(temp).as_posix())
    return {
        "schema": "candidate-diagnostic-bundle/1.0",
        "sourceSha": source_sha,
        "archive": str(output),
        "bytes": output.stat().st_size,
        "includedFiles": len(available) + 1,
        "contactSheets": [path.name for path in contact_sheets],
        "label": LABEL_NOTE,
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--evidence", required=True)
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    result = build(Path(args.evidence), args.source_sha, Path(args.output))
    print(json.dumps(result))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
