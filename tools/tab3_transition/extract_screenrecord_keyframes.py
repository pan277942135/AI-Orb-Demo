#!/usr/bin/env python3
"""Extract source-frame screenrecord samples for DIAGNOSTIC_ONLY review.

The sampler plans at least 30 fps across the requested animation duration,
including both endpoints. It reads decoded source-frame PTS values, assigns
distinct source frames to planned timestamps, and records missed samples. It
never duplicates or interpolates a frame. Images remain unmodified; labels live
in the JSON sidecar only.

This is visual guidance from a software-GLES emulator recording. It does not
establish formal GPU or device visual acceptance.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import statistics
import subprocess
import tempfile
from pathlib import Path

ENVIRONMENT = "SOFTWARE_GLES_SWIFTSHADER_RECORDING"
LABEL = "DIAGNOSTIC_ONLY"
CONTRACT_OFFSETS_MS = {
    "KF01": 0,
    "KF02": 320,
    "KF03": 960,
    "KF04": 1760,
    "KF05": 2560,
    "KF06": 3200,
}
SHOWINFO_RE = re.compile(r"\bn:\s*(\d+)\s+pts:\s*(-?\d+).*?pts_time:\s*(-?[\d.]+|N/A)")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def resolve_ffmpeg() -> str | None:
    found = shutil.which("ffmpeg")
    if found:
        return found
    try:
        import imageio_ffmpeg  # type: ignore
        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return None


def plan_timestamps(duration_ms: int, fps: int) -> list[int]:
    if duration_ms <= 0:
        raise ValueError("duration_ms must be positive")
    if fps < 30:
        raise ValueError("fps must be at least 30")
    count = round(duration_ms * fps / 1000)
    return [round(index * 1000 / fps) for index in range(count + 1)]


def match_unique_frames(
    frame_pts_ms: list[float], target_pts_ms: list[float], tolerance_ms: float,
) -> dict[int, int]:
    """Maximize matched targets, then minimize absolute timing error.

    Dynamic programming ensures an ordered, one-to-one mapping. A target that
    cannot be represented by a real source frame within tolerance is omitted.
    """
    target_count, frame_count = len(target_pts_ms), len(frame_pts_ms)
    # Each cell stores (matches, negative absolute-error sum, decision).
    table: list[list[tuple[int, float, str]]] = [
        [(0, 0.0, "") for _ in range(frame_count + 1)]
        for _ in range(target_count + 1)
    ]
    for target_index in range(1, target_count + 1):
        for frame_end in range(1, frame_count + 1):
            skip_frame = table[target_index][frame_end - 1]
            skip_target = table[target_index - 1][frame_end]
            best = skip_frame if (skip_frame[0], skip_frame[1]) >= (skip_target[0], skip_target[1]) else skip_target
            error = abs(frame_pts_ms[frame_end - 1] - target_pts_ms[target_index - 1])
            if error <= tolerance_ms:
                prior = table[target_index - 1][frame_end - 1]
                matched = (prior[0] + 1, prior[1] - error, "match")
                if (matched[0], matched[1]) > (best[0], best[1]):
                    best = matched
            # Preserve which prior cell won so the path can be reconstructed.
            if best == skip_frame:
                decision = "skip_frame"
            elif best == skip_target:
                decision = "skip_target"
            else:
                decision = "match"
            table[target_index][frame_end] = (best[0], best[1], decision)

    matched: dict[int, int] = {}
    target_index, frame_end = target_count, frame_count
    while target_index > 0 and frame_end > 0:
        decision = table[target_index][frame_end][2]
        if decision == "match":
            matched[target_index - 1] = frame_end - 1
            target_index -= 1
            frame_end -= 1
        elif decision == "skip_frame":
            frame_end -= 1
        else:
            target_index -= 1
    return matched


def decode_source_timestamps(ffmpeg: str, mp4: Path) -> tuple[list[dict], str]:
    command = [
        ffmpeg, "-hide_banner", "-loglevel", "info", "-i", str(mp4),
        "-map", "0:v:0", "-vf", "showinfo", "-an", "-f", "null", "-",
    ]
    result = subprocess.run(command, capture_output=True, text=True, check=False)
    combined = result.stderr + "\n" + result.stdout
    rows = []
    for line in combined.splitlines():
        match = SHOWINFO_RE.search(line)
        if not match or match.group(3) == "N/A":
            continue
        rows.append({
            "frameIndex": int(match.group(1)),
            "pts": int(match.group(2)),
            "ptsMs": float(match.group(3)) * 1000.0,
        })
    if result.returncode != 0 or not rows:
        raise RuntimeError(f"Unable to decode source frame PTS (ffmpeg exit {result.returncode})")
    # A malformed stream may repeat an index; only preserve unique decoded frames.
    unique = {}
    for row in rows:
        unique.setdefault(row["frameIndex"], row)
    return [unique[index] for index in sorted(unique)], combined[-12000:]


def extract_source_frames(ffmpeg: str, mp4: Path, frame_indices: list[int], out_dir: Path) -> dict[int, Path]:
    if not frame_indices:
        return {}
    out_dir.mkdir(parents=True, exist_ok=True)
    expression = "select=" + "+".join(f"eq(n\\,{index})" for index in frame_indices)
    pattern = out_dir / "selected-%04d.png"
    command = [
        ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-i", str(mp4),
        "-map", "0:v:0", "-vf", expression, "-vsync", "0", "-frames:v", str(len(frame_indices)),
        "-start_number", "0", str(pattern),
    ]
    result = subprocess.run(command, capture_output=True, text=True, check=False)
    if result.returncode != 0:
        raise RuntimeError(f"Unable to extract source frames: {result.stderr[-3000:]}")
    extracted = {}
    for output_index, source_index in enumerate(frame_indices):
        path = out_dir / f"selected-{output_index:04d}.png"
        if path.is_file() and path.stat().st_size:
            extracted[source_index] = path
    return extracted


def nearest_frame(frame_rows: list[dict], target_ms: float, tolerance_ms: float) -> int | None:
    if not frame_rows:
        return None
    candidate = min(frame_rows, key=lambda row: abs(row["ptsMs"] - target_ms))
    if abs(candidate["ptsMs"] - target_ms) > tolerance_ms:
        return None
    return int(candidate["frameIndex"])


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--mp4", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--t0-offset-ms", type=float, default=0.0,
                        help="estimated location of animation t0 inside the mp4")
    parser.add_argument("--t0-source", default="UNVERIFIED",
                        help="provenance for the t0 offset; report only, never upgrades diagnostic frames")
    parser.add_argument("--t0-uncertainty-ms", type=float, default=None)
    parser.add_argument("--fps", type=int, default=30)
    parser.add_argument("--duration-ms", type=int, default=3200)
    parser.add_argument("--round", default="round_05")
    parser.add_argument("--sha-source", default="")
    args = parser.parse_args()

    mp4 = Path(args.mp4).resolve()
    out = Path(args.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    if not mp4.is_file() or mp4.stat().st_size == 0:
        print(json.dumps({"status": "MP4_MISSING", "path": str(mp4)}))
        return 2
    ffmpeg = resolve_ffmpeg()
    if not ffmpeg:
        summary = {
            "status": "FFMPEG_UNAVAILABLE", "environment": ENVIRONMENT, "label": LABEL,
            "note": "No decoded frames substituted; capture remains diagnostic-only.",
        }
        (out / "EXTRACTION_SUMMARY.json").write_text(json.dumps(summary, indent=2) + "\n")
        print(json.dumps(summary))
        return 3

    try:
        targets_ms = plan_timestamps(args.duration_ms, args.fps)
        frame_rows, decode_log = decode_source_timestamps(ffmpeg, mp4)
    except (ValueError, RuntimeError) as error:
        summary = {"status": "SOURCE_FRAME_DECODE_FAILED", "label": LABEL, "error": str(error)}
        (out / "EXTRACTION_SUMMARY.json").write_text(json.dumps(summary, indent=2) + "\n")
        print(json.dumps(summary))
        return 4

    ordered_pts = [row["ptsMs"] for row in frame_rows]
    intervals = [right - left for left, right in zip(ordered_pts, ordered_pts[1:]) if right > left]
    frame_interval_ms = statistics.median(intervals) if intervals else 1000.0 / args.fps
    tolerance_ms = max(1.0, frame_interval_ms / 2.0 + 0.5)
    t0_mp4_ms = args.t0_offset_ms
    target_recording_ms = [t0_mp4_ms + point for point in targets_ms]
    matched = match_unique_frames(ordered_pts, target_recording_ms, tolerance_ms)
    sample_source_indices = set(matched.values())
    keyframe_source_indices = {
        name: nearest_frame(frame_rows, t0_mp4_ms + offset, tolerance_ms)
        for name, offset in CONTRACT_OFFSETS_MS.items()
    }
    all_source_indices = sorted(sample_source_indices | {index for index in keyframe_source_indices.values() if index is not None})

    with tempfile.TemporaryDirectory(prefix="screenrecord-frames-") as temporary:
        extracted = extract_source_frames(ffmpeg, mp4, all_source_indices, Path(temporary))
        dense_dir = out / "DENSE_GRID"
        contract_dir = out / "KF_DENSE"
        dense_dir.mkdir(parents=True, exist_ok=True)
        contract_dir.mkdir(parents=True, exist_ok=True)
        samples = []
        for target_index, target_ms in enumerate(targets_ms):
            source_index = matched.get(target_index)
            source_row = frame_rows[source_index] if source_index is not None else None
            source_path = extracted.get(source_index) if source_index is not None else None
            dest = dense_dir / f"t{target_ms:05d}ms.png"
            if source_path and source_path.is_file():
                shutil.copy2(source_path, dest)
            else:
                dest = None
            samples.append({
                "sampleIndex": target_index,
                "plannedAnimationOffsetMs": target_ms,
                "targetRecordingPtsMs": target_recording_ms[target_index],
                "sourceFrameIndex": source_index if dest else None,
                "sourcePtsMs": source_row["ptsMs"] if source_row and dest else None,
                "timingErrorMs": round(source_row["ptsMs"] - target_recording_ms[target_index], 3) if source_row and dest else None,
                "path": str(dest.relative_to(out)) if dest else None,
                "extracted": dest is not None,
                "sha256": sha256_file(dest) if dest else None,
            })

        keyframes = []
        for keyframe, offset in CONTRACT_OFFSETS_MS.items():
            source_index = keyframe_source_indices[keyframe]
            source_row = frame_rows[source_index] if source_index is not None else None
            source_path = extracted.get(source_index) if source_index is not None else None
            dest = contract_dir / f"{keyframe}.png"
            if source_path and source_path.is_file():
                shutil.copy2(source_path, dest)
            else:
                dest = None
            keyframes.append({
                "keyframeId": keyframe,
                "contractOffsetMs": offset,
                "targetRecordingPtsMs": t0_mp4_ms + offset,
                "sourceFrameIndex": source_index if dest else None,
                "sourcePtsMs": source_row["ptsMs"] if source_row and dest else None,
                "timingErrorMs": round(source_row["ptsMs"] - (t0_mp4_ms + offset), 3) if source_row and dest else None,
                "path": str(dest.relative_to(out)) if dest else None,
                "extracted": dest is not None,
                "sha256": sha256_file(dest) if dest else None,
            })

    extracted_count = sum(row["extracted"] for row in samples)
    distinct_source_indices = [row["sourceFrameIndex"] for row in samples if row["extracted"]]
    no_duplicate_frames = len(distinct_source_indices) == len(set(distinct_source_indices))
    alignment_verified = (
        args.t0_source not in ("", "UNVERIFIED", "ESTIMATED", "UNVERIFIED_CI_DELAY_ESTIMATE")
        and args.t0_uncertainty_ms is not None
        and args.t0_uncertainty_ms <= 1.0
    )
    plan_pass = extracted_count == len(targets_ms) and no_duplicate_frames and args.fps >= 30
    manifest = {
        "schema": "screenrecord-source-frame-sampling/2.0",
        "taskId": "WATER_WORLD_P0_03A_DIAGNOSTIC",
        "environment": ENVIRONMENT,
        "label": LABEL,
        "status": "DIAGNOSTIC_ONLY" if extracted_count else "EXTRACTION_FAILED",
        "note": "Real decoded screenrecord frames only. Unmodified source pixels, source PTS and frame indices are recorded. Missing frames are retained as missing; there are no duplicates or interpolation.",
        "mp4": {"path": str(mp4), "sha256": sha256_file(mp4), "bytes": mp4.stat().st_size},
        "sourceSha": args.sha_source,
        "round": args.round,
        "sampling": {
            "plannedFps": args.fps,
            "durationMs": args.duration_ms,
            "plannedSamples": len(targets_ms),
            "capturedSamples": extracted_count,
            "distinctSourceFrameCount": len(set(distinct_source_indices)),
            "sourceFrameMedianIntervalMs": round(frame_interval_ms, 3),
            "sourceMatchToleranceMs": round(tolerance_ms, 3),
            "sourceFramesUnique": no_duplicate_frames,
            "samplingPlanComplete": plan_pass,
            "interpolationUsed": False,
            "duplicationUsed": False,
        },
        "timingAlignment": {
            "t0OffsetInRecordingMs": args.t0_offset_ms,
            "t0Source": args.t0_source,
            "t0UncertaintyMs": args.t0_uncertainty_ms,
            "alignmentVerified": alignment_verified,
            "formalTimingAcceptance": "DEFERRED_TO_VERIFIED_RUNTIME_EVENT_AND_DEVICE_EVIDENCE",
        },
        "decodeLogTail": decode_log,
        "samples": samples,
        "contractKeyframes": keyframes,
        "formalVisualAcceptance": "DEFERRED_TO_DEVICE_EVIDENCE",
    }
    (out / "SCREENRECORD_KEYFRAME_DIAGNOSTIC.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    summary = {
        "status": manifest["status"], "environment": ENVIRONMENT, "label": LABEL,
        "plannedSamples": len(targets_ms), "capturedSamples": extracted_count,
        "sourceFramesUnique": no_duplicate_frames, "samplingPlanComplete": plan_pass,
        "keyframesExtracted": sum(row["extracted"] for row in keyframes),
        "timingAlignmentVerified": alignment_verified, "out": str(out),
    }
    (out / "EXTRACTION_SUMMARY.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary))
    return 0 if extracted_count > 0 else 5


if __name__ == "__main__":
    raise SystemExit(main())
