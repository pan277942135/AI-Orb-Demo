#!/usr/bin/env python3
"""Pack the small, directly reviewable output of one Orb production run."""
from __future__ import annotations

import argparse
import hashlib
import json
import zipfile
from pathlib import Path


ROUND04_05_FRAMES = (
    "orb_before_click.png", "orb_t0.png", "orb_t320.png", "orb_t960.png",
    "orb_t1760.png", "orb_t2560.png", "orb_t3200.png",
)
ROUND04_05_REPORTS = (
    "orb_click_runtime.json", "transition_runtime_diagnostics.json",
    "orb_click_runtime_events.jsonl", "surface_geometry.json",
    "round05_saf_export_e2e.json", "screenshot_capture_diagnostic.json",
)
ROUND06_FRAMES = tuple(f"KF{index:02d}.png" for index in range(1, 7))


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def create(evidence: Path, round_name: str) -> dict:
    root = evidence.resolve()
    output_dir = root / "reviewable"
    output_dir.mkdir(parents=True, exist_ok=True)
    staged: dict[str, Path] = {}

    def add(source: Path, relative: str) -> bool:
        if not source.is_file() or source.stat().st_size == 0:
            return False
        destination = output_dir / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(source.read_bytes())
        staged[relative] = destination
        return True

    visual_root = root / "visual"
    if round_name == "round06":
        frame_status = {
            name: add(visual_root / "round06" / name, f"frames/{name}") for name in ROUND06_FRAMES
        }
        round06_reports = (
            "orb_click_runtime.json", "transition_runtime_diagnostics.json",
            "runtime_frame_index.json", "surface_geometry.json",
        )
        report_status = {
            name: add(visual_root / "round06" / name, f"runtime/{name}") for name in round06_reports
        }
    else:
        frame_status = {name: add(visual_root / name, f"frames/{name}") for name in ROUND04_05_FRAMES}
        report_status = {name: add(visual_root / name, f"runtime/{name}") for name in ROUND04_05_REPORTS}
    add(visual_root / "orb_click_transition.mp4", "runtime/orb_click_transition.mp4")
    add(root / "api36" / round_name / "session_result.json", "runtime/session_result.json")
    add(root / "api36" / round_name / "session.txt", "runtime/session.txt")
    add(root / "delivery" / "BUILD_IDENTITY.json", "build/BUILD_IDENTITY.json")
    add(root / "delivery" / "APK_SHA256", "build/APK_SHA256")
    add(root / "api36-session-exit.txt", "runtime/api36-session-exit.txt")
    add(root / "FINAL_STATUS.json", "runtime/FINAL_STATUS.json")

    attempt_id = None
    click_path = output_dir / "runtime/orb_click_runtime.json"
    if click_path.is_file():
        try:
            attempt_id = json.loads(click_path.read_text(encoding="utf-8")).get("transitionId")
        except (OSError, ValueError):
            pass
    external = root / "api36" / round_name / "app_external_files"
    if attempt_id and external.is_dir():
        for path in external.rglob("build_identity.json"):
            try:
                identity = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                continue
            if identity.get("attemptId") != attempt_id:
                continue
            attempt_dir = path.parent
            for name in (
                "build_identity.json", "orb_click_runtime_events.jsonl", "attempt_journal.json",
                "animation_timing_report.json", "transition_runtime_diagnostics.json",
                "transition_runtime_log_" + attempt_id + ".json",
            ):
                add(attempt_dir / name, f"attempt/{name}")
            break

    session = {}
    session_path = output_dir / "runtime/session_result.json"
    if session_path.is_file():
        try:
            session = json.loads(session_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            session = {}
    required_runtime_frames = ROUND06_FRAMES if round_name == "round06" else ROUND04_05_FRAMES[1:]
    runtime_state = "CAPTURED_DIAGNOSTIC_ONLY" if all(
        frame_status[name] for name in required_runtime_frames
    ) else "INCOMPLETE_OR_NOT_RUN"
    export_path = output_dir / "runtime/round05_saf_export_e2e.json"
    if export_path.is_file():
        try:
            export_state = "PASS" if json.loads(export_path.read_text(encoding="utf-8")).get("exportContractPass") is True else "FAIL"
        except (OSError, ValueError):
            export_state = "INVALID_REPORT"
    else:
        export_state = "NOT_RUN"

    summary = {
        "schema": "orb-round-review-bundle/1.0",
        "sourceSha": session.get("sourceSha"),
        "testRound": round_name,
        "runtimeCaptureStatus": runtime_state,
        "softwareGlesVisualAcceptance": "NOT_ESTABLISHED",
        "huaweiDeviceVisualAcceptance": "PENDING_USER_DEVICE_EVIDENCE",
        "exportStatus": export_state,
        "sessionPass": session.get("pass"),
        "frames": frame_status,
        "reports": report_status,
        "videoPresent": "runtime/orb_click_transition.mp4" in staged,
        "files": {name: {"bytes": path.stat().st_size, "sha256": digest(path)} for name, path in sorted(staged.items())},
    }
    (output_dir / "SUMMARY.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    lines = [f"{digest(path)}  {name}" for name, path in sorted(staged.items())]
    (output_dir / "SHA256SUMS").write_text("\n".join(lines) + "\n", encoding="utf-8")
    archive = output_dir / "REVIEWABLE_EVIDENCE.zip"
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=5) as zipped:
        for path in sorted(output_dir.rglob("*")):
            if path.is_file() and path != archive:
                zipped.write(path, path.relative_to(output_dir).as_posix())
    result = {"archive": str(archive), "bytes": archive.stat().st_size, "sha256": digest(archive), **summary}
    print(json.dumps(result, indent=2))
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--evidence", required=True)
    parser.add_argument("--round", required=True, choices=("round04", "round05", "round06"))
    args = parser.parse_args()
    create(Path(args.evidence), args.round)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
