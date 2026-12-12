#!/usr/bin/env python3
"""Package real Round06 Android captures and frozen-reference comparison outputs."""
from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Any


KEYFRAMES = tuple(f"KF{index:02d}" for index in range(1, 7))
MAX_PRESENT_DELTA_MS = 80.0
REFERENCE_REL = Path("app/src/main/assets/Water World：鲫鱼凝字六帧分镜.png")
REFERENCE_SHA = "9f128be43864ebbaf7d537c1b85cc5d7c886c13966c714a478b4be6ebb2d1ae8"


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_json(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
        return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


def _nearest_row(rows: list[dict[str, Any]], field: str, target: float) -> tuple[dict[str, Any] | None, float | None]:
    candidates = [row for row in rows if isinstance(row.get(field), (int, float))]
    if not candidates:
        return None, None
    row = min(candidates, key=lambda item: abs(float(item[field]) - target))
    return row, abs(float(row[field]) - target)


def _valid_present_receipt(row: dict[str, Any] | None, target_ms: float) -> bool:
    delta = row.get("presentationTargetDeltaMs") if row else None
    presented_elapsed = row.get("presentedElapsedMs") if row else None
    return bool(
        row
        and row.get("presentationCorrelationStatus") == "PRESENT_RECEIPT_DURING_SCREENSHOT_CALL"
        and row.get("frameId") not in (None, -1)
        and row.get("presentedTimestampNs") not in (None, -1)
        and isinstance(delta, (int, float))
        and isinstance(presented_elapsed, (int, float))
        and abs(float(delta)) <= MAX_PRESENT_DELTA_MS
        and abs(float(presented_elapsed) - target_ms) <= MAX_PRESENT_DELTA_MS
    )


def _fish_states_at_frame(
    fish_states: list[Any], runtime_frame: dict[str, Any] | None,
) -> list[dict[str, Any]]:
    """Join the frozen production pose to this frame's source-mask release receipt."""
    progress = runtime_frame.get("sourceDissolveProgress", {}) if runtime_frame else {}
    progress = progress if isinstance(progress, dict) else {}
    release_enabled = runtime_frame.get("fourFishReleaseEnabled") if runtime_frame else None
    output: list[dict[str, Any]] = []
    for fish in fish_states:
        if not isinstance(fish, dict):
            continue
        identities = [str(fish.get(key, "")) for key in ("fishId", "drawId") if fish.get(key)]
        match = next((key for key in progress if key in identities), None)
        if match is None:
            match = next((key for key in progress if any(identity in key or key in identity for identity in identities)), None)
        dissolve = progress.get(match) if match is not None else None
        if isinstance(dissolve, (int, float)):
            visibility = "SOURCE_PRESERVED" if dissolve <= 0.0 else (
                "SOURCE_DISSOLVED" if dissolve >= 1.0 else "SOURCE_DISSOLVE_IN_PROGRESS"
            )
        elif release_enabled is False:
            visibility = "SOURCE_PRESERVED_BY_KF03_RELEASE_GATE"
        else:
            visibility = "SOURCE_DISSOLVE_STATE_NOT_CAPTURED"
        output.append({
            **fish,
            "poseSource": "T0_FROZEN_PRODUCTION_SCENE_SNAPSHOT",
            "sourceObjectIdForDissolve": match,
            "sourceDissolveProgress": dissolve,
            "rendererVisibilityState": visibility,
            "pixelCropAssessment": "NOT_ASSESSED_FROM_PIXELS",
        })
    return output


def build_presented_frame_states(
    frame_rows: list[dict[str, Any]], runtime_log: dict[str, Any], scene_snapshot: dict[str, Any],
    diagnostics: dict[str, Any],
) -> dict[str, Any]:
    """Join real screenshot receipts to renderer diagnostics without inventing visual state."""
    runtime_frames = runtime_log.get("frames", [])
    runtime_frames = [row for row in runtime_frames if isinstance(row, dict)] if isinstance(runtime_frames, list) else []
    event_root = runtime_log.get("runtimeDiagnostics", {})
    events = event_root.get("events", []) if isinstance(event_root, dict) else []
    if not isinstance(events, list):
        events = []
    if not events:
        events = diagnostics.get("events", []) if isinstance(diagnostics.get("events"), list) else []
    overlay_events = [
        row for row in events
        if isinstance(row, dict) and row.get("event") == "VISUAL_EXECUTION_OVERLAY_DRAW"
    ]
    fish_states = scene_snapshot.get("fishMotionStates", [])
    if not isinstance(fish_states, list):
        fish_states = []
    output = []
    for keyframe in KEYFRAMES:
        capture = next((row for row in frame_rows if row.get("keyframe") == keyframe), None)
        target_elapsed = float(capture.get("presentedElapsedMs", capture.get("actualElapsedMs", 0))) if capture else 0.0
        runtime_frame, runtime_delta = _nearest_row(runtime_frames, "elapsedMs", target_elapsed)
        overlay_event, overlay_delta = _nearest_row(overlay_events, "elapsedMs", target_elapsed)
        if capture is None:
            capture_status = "NOT_CAPTURED"
        elif capture.get("captured") is True:
            capture_status = "CAPTURED_REAL_SCREENSHOT"
        else:
            capture_status = "CAPTURE_FAILED"
        output.append({
            "keyframe": keyframe,
            "capture": {
                "status": capture_status,
                "file": capture.get("path") if capture else None,
                "sha256": capture.get("sha256") if capture else None,
                "targetElapsedMs": capture.get("targetElapsedMs") if capture else None,
                "actualElapsedMs": capture.get("actualElapsedMs") if capture else None,
                "captureStartTimestampNs": capture.get("captureStartTimestampNs") if capture else None,
                "presentedFrameId": capture.get("frameId") if capture else None,
                "presentedTimestampNs": capture.get("presentedTimestampNs") if capture else None,
                "captureTimestampNs": capture.get("captureTimestampNs") if capture else None,
                "captureDurationMs": capture.get("captureDurationMs") if capture else None,
                "captureToPresentedDeltaMs": capture.get("captureToPresentedDeltaMs") if capture else None,
                "presentationCorrelationStatus": capture.get("presentationCorrelationStatus") if capture else None,
                "presentationTargetDeltaMs": capture.get("presentationTargetDeltaMs") if capture else None,
            },
            "fish": {
                "poseSource": "transition_scene_snapshot.json:T0_FROZEN_SCENE",
                "sceneSnapshotPresentedFrameId": scene_snapshot.get("presentedFrameId"),
                "fishMotionStateCount": len(fish_states),
                "fishMotionStates": _fish_states_at_frame(fish_states, runtime_frame),
                "timelineReleaseState": (
                    runtime_frame.get("fourFishReleaseEnabled")
                    if runtime_frame else "NOT_CAPTURED"
                ),
                "cropAssessment": "NOT_VISUALLY_ASSESSED_FROM_SCREENSHOT",
            },
            "rendererState": {
                "joinStatus": "JOINED_NEAREST_AVAILABLE" if runtime_frame else "RUNTIME_FRAME_NOT_CAPTURED",
                "joinMethod": "NEAREST_RUNTIME_FRAME_TO_PRESENTED_ELAPSED_MS",
                "runtimeFrameElapsedMs": runtime_frame.get("elapsedMs") if runtime_frame else None,
                "runtimeFrameDeltaMs": runtime_delta,
                "liquidShellProgress": runtime_frame.get("liquidShellProgress") if runtime_frame else None,
                "liquidShellOpacity": runtime_frame.get("liquidShellOpacity") if runtime_frame else None,
                "energyTravelProgress": runtime_frame.get("energyTravelProgress") if runtime_frame else None,
                "sourceDissolveProgress": runtime_frame.get("sourceDissolveProgress") if runtime_frame else None,
                "glyphSkeletonProgress": runtime_frame.get("glyphSkeletonProgress") if runtime_frame else None,
                "glyphFillProgress": runtime_frame.get("glyphFillProgress") if runtime_frame else None,
                "glyphOpacity": runtime_frame.get("glyphOpacity") if runtime_frame else None,
                "glError": runtime_frame.get("glError") if runtime_frame else None,
                "overlayDrawEvent": overlay_event,
                "overlayDrawEventDeltaMs": overlay_delta,
                "actualRenderedPixelsReviewed": False,
            },
        })
    return {
        "schema": "round06-production-presented-frame-states/1.0",
        "transitionId": runtime_log.get("transitionId"),
        "sceneSnapshotFingerprint": scene_snapshot.get("snapshotFingerprint"),
        "sceneSnapshotSha256": None,
        "expectedKeyframes": list(KEYFRAMES),
        "states": output,
        "visualPoseAndCropAssessment": "NOT_ASSESSED_REQUIRES_IMAGE_REVIEW",
        "formalVisualGate": "L2_VISUAL_BLOCKED_SOFTWARE_GLES",
    }


def create(evidence: Path, source_sha: str, repo: Path) -> dict[str, Any]:
    root = evidence.resolve()
    repo = repo.resolve()
    out = root / "round06"
    out.mkdir(parents=True, exist_ok=True)
    frame_dir = root / "visual" / "round06"
    available = {name: (frame_dir / f"{name}.png").is_file() for name in KEYFRAMES}
    reference = repo / REFERENCE_REL
    reference_ok = reference.is_file() and sha256(reference) == REFERENCE_SHA

    comparison_dir = out / "visual_comparison"
    comparison_dir.mkdir(parents=True, exist_ok=True)
    comparison = {
        "status": "GPU_VISUAL_NOT_RUN",
        "reason": "One or more real production screenshot frames are missing.",
        "referenceSha256": sha256(reference) if reference.is_file() else None,
        "expectedReferenceSha256": REFERENCE_SHA,
    }
    if not reference_ok:
        comparison["status"] = "BLOCKED_REFERENCE_IDENTITY"
        comparison["reason"] = "Frozen storyboard is missing or its SHA-256 differs from the accepted identity."
    else:
        command = [
            sys.executable,
            str(repo / "tools" / "tab3_transition" / "kf01_kf06_visual_acceptance.py"),
            "--repo", str(repo),
            "--frames", str(frame_dir),
            "--output", str(comparison_dir),
        ]
        run = subprocess.run(command, capture_output=True, text=True, check=False)
        generated = read_json(comparison_dir / "VISUAL_ACCEPTANCE_REPORT.json")
        comparison = {
            **generated,
            "commandExitCode": run.returncode,
            "stdout": run.stdout[-4_000:],
            "stderr": run.stderr[-4_000:],
        }
        if run.returncode != 0 and not generated:
            comparison = {
                "status": "COMPARISON_TOOL_FAILED",
                "reason": run.stderr[-4_000:] or run.stdout[-4_000:] or f"exit={run.returncode}",
                "referenceSha256": REFERENCE_SHA,
            }

    frame_index = read_json(frame_dir / "runtime_frame_index.json")
    runtime = read_json(frame_dir / "orb_click_runtime.json")
    attempt_snapshot = read_json(frame_dir / "transition_scene_snapshot.json")
    attempt_runtime_log = next(iter(sorted(frame_dir.glob("transition_runtime_log_*.json"))), None)
    full_runtime_log = read_json(attempt_runtime_log) if attempt_runtime_log else {}
    if not attempt_snapshot and isinstance(full_runtime_log.get("snapshot"), dict):
        attempt_snapshot = full_runtime_log["snapshot"]
    transition_diagnostics = read_json(frame_dir / "transition_runtime_diagnostics.json")
    session = read_json(root / "api36" / "round06" / "session_result.json")
    raw_screenshot_rows = frame_index.get("keyframes", []) if isinstance(frame_index.get("keyframes"), list) else []
    screenshot_rows = [row for row in raw_screenshot_rows if isinstance(row, dict)]
    expected_times = dict(zip(KEYFRAMES, (0, 320, 960, 1760, 2560, 3200)))
    rows_by_frame = {row.get("keyframe"): row for row in screenshot_rows}
    valid_rows = []
    invalid_rows = []
    frame_integrity: dict[str, dict[str, Any]] = {}
    for keyframe in KEYFRAMES:
        row = rows_by_frame.get(keyframe)
        capture_path: Path | None = None
        capture_sha_matches = False
        png_signature_valid = False
        if row and isinstance(row.get("path"), str):
            candidate = (frame_dir / row["path"]).resolve()
            if candidate.is_relative_to(frame_dir.resolve()) and candidate.is_file():
                capture_path = candidate
                capture_sha_matches = bool(row.get("sha256")) and sha256(candidate) == row.get("sha256")
                png_signature_valid = candidate.read_bytes()[:8] == b"\x89PNG\r\n\x1a\n"
        frame_integrity[keyframe] = {
            "filePresent": capture_path is not None,
            "sha256MatchesIndex": capture_sha_matches,
            "pngSignatureValid": png_signature_valid,
            "presentationReceiptCorrelated": bool(
                _valid_present_receipt(row, expected_times[keyframe])
            ),
            "withinTargetDeltaLimit": bool(
                row and isinstance(row.get("presentationTargetDeltaMs"), (int, float)) and
                abs(float(row["presentationTargetDeltaMs"])) <= MAX_PRESENT_DELTA_MS
            ),
        }
        valid = bool(
            row
            and row.get("captured") is True
            and capture_path is not None
            and capture_sha_matches
            and png_signature_valid
            and row.get("sourceSha") == source_sha
            and row.get("transitionId") == runtime.get("transitionId")
            and row.get("targetElapsedMs") == expected_times[keyframe]
            and row.get("captureTimestampNs") not in (None, -1)
            and _valid_present_receipt(row, expected_times[keyframe])
            and row.get("rendererBackend")
            and row.get("resolution")
            and row.get("captureMethod")
        )
        (valid_rows if valid else invalid_rows).append(keyframe)
    repeated = {}
    hashes = [row.get("sha256") for row in screenshot_rows if row.get("captured") is True and row.get("sha256")]
    for value in set(hashes):
        if hashes.count(value) > 1:
            repeated[value] = hashes.count(value)
    video = root / "visual" / "orb_click_transition.mp4"
    frame_ids = [row.get("frameId") for row in screenshot_rows if row.get("captured") is True]
    unique_frame_ids = len(set(frame_ids)) == len(frame_ids)
    unique_image_hashes = len(set(hashes)) == len(hashes)
    frame_identity_complete = (
        len(raw_screenshot_rows) == 6 and len(screenshot_rows) == 6 and len(valid_rows) == 6 and
        len(frame_ids) == 6 and unique_frame_ids and
        len(hashes) == 6 and unique_image_hashes
    )
    presented_states = build_presented_frame_states(
        screenshot_rows, full_runtime_log, attempt_snapshot, transition_diagnostics,
    )
    snapshot_path = frame_dir / "transition_scene_snapshot.json"
    presented_states["sceneSnapshotSha256"] = sha256(snapshot_path) if snapshot_path.is_file() else None
    presented_states_path = out / "production_presented_frame_states.json"
    presented_states_path.write_text(json.dumps(presented_states, indent=2) + "\n", encoding="utf-8")
    copy_status = read_json(frame_dir / "attempt_evidence_copy_status.json")
    visual_report = {
        "schema": "round06-production-visual-evidence/1.0",
        "sourceSha": source_sha,
        "attemptId": runtime.get("transitionId"),
        "rendererBackend": runtime.get("rendererBackend"),
        "expectedKeyframes": list(KEYFRAMES),
        "frameFiles": available,
        "capturedFrameCount": sum(available.values()),
        "malformedFrameIndexRowCount": len(raw_screenshot_rows) - len(screenshot_rows),
        "frameIdentityValidation": {
            "validKeyframes": valid_rows,
            "invalidKeyframes": invalid_rows,
            "perFrameFileIntegrity": frame_integrity,
            "sixPresentedFrameIdsAreUnique": unique_frame_ids,
            "sixImageHashesAreUnique": unique_image_hashes,
            "complete": frame_identity_complete,
        },
        "duplicateImageHashes": repeated,
        "attemptEvidenceCopyStatus": copy_status or None,
        "presentedFrameStates": {
            "path": "round06/production_presented_frame_states.json",
            "fishPoseAndCropStatus": presented_states["visualPoseAndCropAssessment"],
            "sourceSceneFishMotionStateCount": len(presented_states.get("states", [{}])[0].get("fish", {}).get("fishMotionStates", [])),
            "rendererRuntimeLogPresent": bool(full_runtime_log),
        },
        "continuousRecording": {
            "present": video.is_file() and video.stat().st_size > 0,
            "bytes": video.stat().st_size if video.is_file() else 0,
            "sha256": sha256(video) if video.is_file() and video.stat().st_size > 0 else None,
        },
        "reference": {
            "path": str(REFERENCE_REL),
            "expectedSha256": REFERENCE_SHA,
            "actualSha256": sha256(reference) if reference.is_file() else None,
            "identityVerified": reference_ok,
        },
        "comparison": comparison,
        "formalVisualGate": "L2_VISUAL_BLOCKED_SOFTWARE_GLES",
        "runtimeGateStatus": session.get("pass"),
        "exportGateStatus": "NOT_RUN",
        "frameIdentityFieldsRequired": [
            "transitionId", "frameId", "targetElapsedMs", "actualElapsedMs",
            "presentedTimestampNs", "captureStartTimestampNs", "captureTimestampNs",
            "presentationCorrelationStatus", "presentationTargetDeltaMs", "sourceSha",
            "rendererBackend", "resolution", "captureMethod",
        ],
    }
    report_path = out / "ROUND06_PRODUCTION_VISUAL_EVIDENCE.json"
    report_path.write_text(json.dumps(visual_report, indent=2) + "\n", encoding="utf-8")
    comparison_path = out / "VISUAL_DIFF_REPORT.json"
    comparison_path.write_text(json.dumps(comparison, indent=2) + "\n", encoding="utf-8")

    archive = out / "ROUND06_PRODUCTION_VISUAL_EVIDENCE.zip"
    candidates = [
        report_path, comparison_path,
        reference if reference_ok else None,
        frame_dir / "orb_before_click.png",
        frame_dir / "runtime_frame_index.json",
        frame_dir / "orb_click_runtime.json",
        frame_dir / "transition_runtime_diagnostics.json",
        frame_dir / "surface_geometry.json",
        frame_dir / "build_identity.json",
        frame_dir / "glyph_font_runtime_manifest.json",
        frame_dir / "glyph_runtime_validation.json",
        frame_dir / "attempt_evidence_copy_status.json",
        frame_dir / "transition_scene_snapshot.json",
        presented_states_path,
        root / "delivery" / "BUILD_IDENTITY.json",
        root / "delivery" / "APK_SHA256",
        root / "delivery" / "apksigner-verify.txt",
        root / "api36" / "round06" / "session_result.json",
        video,
        *(frame_dir / f"{name}.png" for name in KEYFRAMES),
    ]
    candidates.extend(sorted(frame_dir.glob("transition_runtime_log_*.json")))
    comparison_root = comparison_dir
    candidates.extend(sorted(comparison_root.glob("VISUAL_ACCEPTANCE_REPORT.*")))
    candidates.extend(sorted((comparison_root / "OVERLAY").glob("*.png")))
    candidates.extend(sorted((comparison_root / "DIFF").glob("*.png")))
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=5) as zipped:
        for path in candidates:
            if path is None or not path.is_file() or path.stat().st_size == 0:
                continue
            arcname = path.relative_to(root).as_posix() if path.is_relative_to(root) else f"reference/{path.name}"
            zipped.write(path, arcname)
    with zipfile.ZipFile(archive) as zipped:
        bad_member = zipped.testzip()
        if bad_member:
            raise RuntimeError(f"ROUND06_PRODUCTION_VISUAL_EVIDENCE_CRC_FAILED:{bad_member}")
    archive_sha = sha256(archive)
    (out / "ROUND06_PRODUCTION_VISUAL_EVIDENCE.zip.sha256").write_text(
        f"{archive_sha}  ROUND06_PRODUCTION_VISUAL_EVIDENCE.zip\n", encoding="utf-8"
    )

    # Put an optional six-panel overview in the standalone artifact root for quick review.
    try:
        from PIL import Image, ImageDraw

        overlays = [comparison_dir / "OVERLAY" / f"{name}_overlay.png" for name in KEYFRAMES]
        present = [path for path in overlays if path.is_file()]
        if present:
            tile_w, tile_h = 320, 312
            board = Image.new("RGB", (tile_w * 2, tile_h * 3), (12, 18, 24))
            draw = ImageDraw.Draw(board)
            for index, path in enumerate(overlays):
                if not path.is_file():
                    continue
                tile = Image.open(path).convert("RGB")
                tile.thumbnail((tile_w, tile_h - 24), Image.Resampling.LANCZOS)
                x = (index % 2) * tile_w
                y = (index // 2) * tile_h
                draw.text((x + 6, y + 4), KEYFRAMES[index], fill=(245, 230, 180))
                board.paste(tile, (x, y + 22))
            board.save(out / "KF01_KF06_COMPARISON_BOARD.png")
            with zipfile.ZipFile(archive, "a", compression=zipfile.ZIP_DEFLATED, compresslevel=5) as zipped:
                zipped.write(out / "KF01_KF06_COMPARISON_BOARD.png", "KF01_KF06_COMPARISON_BOARD.png")
            archive_sha = sha256(archive)
            (out / "ROUND06_PRODUCTION_VISUAL_EVIDENCE.zip.sha256").write_text(
                f"{archive_sha}  ROUND06_PRODUCTION_VISUAL_EVIDENCE.zip\n", encoding="utf-8"
            )
    except ImportError:
        visual_report["comparisonBoardStatus"] = "NOT_CREATED_PILLOW_UNAVAILABLE"

    result = {
        "archive": str(archive),
        "bytes": archive.stat().st_size,
        "sha256": archive_sha,
        "capturedFrameCount": visual_report["capturedFrameCount"],
        "frameIdentityComplete": visual_report["frameIdentityValidation"]["complete"],
        "recordingPresent": visual_report["continuousRecording"]["present"],
        "comparisonStatus": comparison.get("status", "NOT_RUN"),
        "formalVisualGate": visual_report["formalVisualGate"],
    }
    print(json.dumps(result, indent=2))
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--repo", type=Path, default=Path("."))
    parser.add_argument("--source-sha", required=True)
    args = parser.parse_args()
    create(args.evidence, args.source_sha, args.repo)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
