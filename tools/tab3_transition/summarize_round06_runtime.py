#!/usr/bin/env python3
"""Create a directly readable, compact Round06 runtime/failure diagnostic bundle."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Any


STAGE_ORDER = tuple(f"S{number:02d}" for number in range(1, 16))
RUNTIME_REQUIRED = ("S03", "S04", "S05", "S06", "S07", "S08", "S09", "S10")


def read_json(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
        return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


def read_text(path: Path, limit: int = 2_000_000) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")[-limit:]
    except OSError:
        return ""


def junit_failure(root: Path) -> dict[str, Any] | None:
    candidates = sorted((root / "api36").glob("**/instrumentation.xml"))
    candidates += sorted((root / "api36").glob("**/*junit*.xml"))
    seen: set[Path] = set()
    for path in candidates:
        if path in seen:
            continue
        seen.add(path)
        try:
            xml = ET.parse(path).getroot()
        except (OSError, ET.ParseError):
            continue
        for case in xml.iter("testcase"):
            failure = next((child for child in case if child.tag in {"failure", "error"}), None)
            if failure is None:
                continue
            message = failure.attrib.get("message", "")
            stack = (failure.text or "").strip()
            location = re.search(r"\(([^()]+\.kt:\d+)\)", stack)
            return {
                "file": str(path.relative_to(root)),
                "test": f"{case.attrib.get('classname', '')}#{case.attrib.get('name', '')}",
                "kind": failure.tag,
                "message": message,
                "sourceLocation": location.group(1) if location else None,
                "stackTrace": stack[:12_000],
            }
    return None


def _rows(path: Path) -> list[dict[str, Any]]:
    value = read_json(path)
    rows = value.get("stages", [])
    return [row for row in rows if isinstance(row, dict) and row.get("stageId")]


def _status_rows(root: Path) -> dict[str, dict[str, Any]]:
    combined: dict[str, dict[str, Any]] = {}
    for path in (root / "host_stage_receipts.json", root / "round06_stage_receipts.json"):
        for row in _rows(path):
            combined[row["stageId"]] = row
    return combined


def _api_session_exit(root: Path) -> int | None:
    text = read_text(root / "api36-session-exit.txt", 4_000)
    match = re.search(r"exit_code=(-?\d+)", text)
    return int(match.group(1)) if match else None


def _workload_exit(root: Path) -> int | None:
    for path in (
        root / "api36" / "emulator_exit_status.json",
        root / "api36" / "status.json",
    ):
        value = read_json(path)
        for key in ("workloadExitCode", "workloadExitStatus", "exitCode", "exit_code"):
            item = value.get(key)
            if isinstance(item, int):
                return item
    for path in (root / "api36").glob("**/workload.log"):
        text = read_text(path, 200_000)
        match = re.search(r"(?:WORKLOAD_EXIT_CODE|exit_code)=(-?\d+)", text)
        if match:
            return int(match.group(1))
    return None


def _apk_gate(root: Path) -> dict[str, Any]:
    identity = read_json(root / "delivery" / "BUILD_IDENTITY.json")
    artifacts = identity.get("artifacts", {}) if isinstance(identity.get("artifacts"), dict) else {}
    apk_name = next((name for name in artifacts if name.endswith("-debug.apk")), None)
    apk = root / "delivery" / apk_name if apk_name else None
    row = artifacts.get(apk_name, {}) if apk_name else {}
    sha_ok = False
    bytes_ok = False
    if apk and apk.is_file():
        data = apk.read_bytes()
        sha_ok = hashlib.sha256(data).hexdigest() == row.get("sha256")
        bytes_ok = len(data) == row.get("bytes")
    abis = row.get("abis", []) if isinstance(row, dict) else []
    abi_ok = "arm64-v8a" in abis
    signers = identity.get("signerCertificateSha256", {})
    signer_ok = isinstance(signers, dict) and bool(signers.get("debug"))
    passed = bool(identity and apk and sha_ok and bytes_ok and abi_ok and signer_ok)
    return {
        "status": "PASS" if passed else "BLOCKED",
        "apkFile": apk_name,
        "apkPresent": bool(apk and apk.is_file()),
        "sha256MatchesIdentity": sha_ok,
        "byteLengthMatchesIdentity": bytes_ok,
        "arm64V8aPresent": abi_ok,
        "signerFingerprintPresent": signer_ok,
        "identity": identity or None,
    }


def build_report(evidence: Path, source_sha: str) -> dict[str, Any]:
    root = evidence.resolve()
    host = read_json(root / "host_stage_receipts.json")
    app = read_json(root / "round06_stage_receipts.json")
    runtime = read_json(root / "visual" / "round06" / "orb_click_runtime.json")
    session = read_json(root / "api36" / "round06" / "session_result.json")
    failure = junit_failure(root)
    rows = _status_rows(root)
    stages: list[dict[str, Any]] = []
    for stage_id in STAGE_ORDER:
        row = rows.get(stage_id)
        if row is None:
            reason = "UPSTREAM_STAGE_NOT_REACHED"
            if stage_id in ("S12", "S13", "S14", "S15"):
                reason = "SAF_IS_A_SEPARATE_GATE_AND_WAS_NOT_RUN_IN_ROUND06"
            stages.append({
                "stageId": stage_id, "status": "NOT_RUN", "sourceSha": source_sha,
                "details": {"reason": reason},
            })
        else:
            stages.append(row)
    status_by_id = {row["stageId"]: row["status"] for row in stages}
    first_failed = next((stage for stage in STAGE_ORDER if status_by_id.get(stage) == "FAIL"), None)
    if first_failed is None:
        first_failed = app.get("firstFailedStage")
    first_blocked = next((stage for stage in STAGE_ORDER if status_by_id.get(stage) == "BLOCKED"), None)
    last_successful = next((stage for stage in reversed(STAGE_ORDER) if status_by_id.get(stage) == "PASS"), None)
    api_exit = _api_session_exit(root)
    instrumentation = session.get("instrumentationExitCode")
    runtime_ok = bool(
        session.get("pass") is True
        and instrumentation == 0
        and all(status_by_id.get(stage) == "PASS" for stage in RUNTIME_REQUIRED)
    )
    if runtime_ok:
        runtime_status = "PASS"
    elif first_failed or (instrumentation not in (None, 0) and failure):
        runtime_status = "FAIL"
    elif first_blocked:
        runtime_status = "BLOCKED"
    else:
        runtime_status = "NOT_RUN"

    frame_index = read_json(root / "visual" / "round06" / "runtime_frame_index.json")
    static_screenshot = root / "visual" / "round06" / "orb_before_click.png"
    static_snapshot = read_json(root / "visual" / "round06" / "transition_scene_snapshot.json")
    if not static_snapshot and isinstance(runtime.get("snapshot"), dict):
        static_snapshot = runtime["snapshot"]
    static_fish_count = static_snapshot.get("fishMotionStateCount", 0)
    frame_rows = frame_index.get("keyframes", []) if isinstance(frame_index.get("keyframes"), list) else []
    captured_frames = [row for row in frame_rows if isinstance(row, dict) and row.get("captured") is True]
    frame_ids = [row.get("frameId") for row in captured_frames]
    frame_hashes = [row.get("sha256") for row in captured_frames]
    unique_frame_ids = len(frame_ids) == 6 and len(set(frame_ids)) == 6
    unique_frame_hashes = len(frame_hashes) == 6 and len(set(frame_hashes)) == 6
    video = root / "visual" / "orb_click_transition.mp4"
    visual_capture_complete = (
        len(captured_frames) == 6 and unique_frame_ids and unique_frame_hashes and
        video.is_file() and video.stat().st_size > 0
    )
    visual_reason = "SOFTWARE_GLES_OR_INCOMPLETE_CAPTURE; L2 GPU/HUAWEI VISUAL ACCEPTANCE NOT ESTABLISHED"
    if visual_capture_complete:
        visual_reason = "SIX_REAL_SCREENSHOTS_AND_RECORDING_CAPTURED_ON_SWANGLE; DEVICE_VISUAL_ACCEPTANCE_STILL_REQUIRED"

    apk = _apk_gate(root)
    attempt_identity = rows.get("G_ATTEMPT_IDENTITY", {})
    attempt_identity_status = attempt_identity.get("status", "NOT_RUN")
    attempt_files = rows.get("G_ATTEMPT_EVIDENCE_FILES", {})
    attempt_files_status = attempt_files.get("status", "NOT_RUN")
    internal_evidence_status = status_by_id.get("S11", "NOT_RUN")
    gates = {
        "G_STATIC": {
            "status": "NOT_RUN",
            "reason": "A diagnostic pre-click frame and T0 pose snapshot do not establish protected Huawei static-visual acceptance.",
            "preClickScreenshotCaptured": static_screenshot.is_file() and static_screenshot.stat().st_size > 0,
            "t0FishMotionStateCount": static_fish_count,
            "fishMeshAndTextureIdentity": "NOT_CAPTURED_IN_ROUND06_RUNTIME_TEST",
            "pixelCropAssessment": "NOT_RUN",
        },
        "G_RUNTIME": {"status": runtime_status, "firstFailedStage": first_failed, "lastSuccessfulStage": last_successful},
        "G_VISUAL": {"status": "BLOCKED", "captureComplete": visual_capture_complete, "reason": visual_reason},
        "G_EVIDENCE": {
            "status": "PASS" if attempt_identity_status == "PASS" and attempt_files_status == "PASS" and internal_evidence_status == "PASS" else "BLOCKED",
            "attemptIdentityStatus": attempt_identity_status,
            "attemptEvidenceFilesStatus": attempt_files_status,
            "internalEvidenceStatus": internal_evidence_status,
            "runtimeDiagnosticsAvailable": bool(session or app or host),
        },
        "G_SAF": {"status": "NOT_RUN", "reason": "SAF export remains independent and is not exercised in Round06 runtime test"},
        "G_PERFORMANCE": {"status": "NOT_RUN", "reason": "API36 emulator diagnostics are not Huawei performance acceptance"},
        "G_APK": apk,
        "G_DEVICE": {"status": "BLOCKED", "reason": "Huawei device visual/export evidence has not been returned"},
    }
    return {
        "schema": "round06-runtime-diagnostics/1.0",
        "sourceSha": source_sha,
        "testRound": "round06",
        "historicalRound05Failure": "ROUND05_HISTORICAL_ROOT_CAUSE_UNRESOLVED",
        "api36SessionExitCode": api_exit,
        "workloadExitCode": _workload_exit(root),
        "instrumentationExitCode": instrumentation,
        "runtimeStatus": runtime_status,
        "firstFailedStage": first_failed,
        "firstBlockedStage": first_blocked,
        "lastSuccessfulStage": last_successful,
        "firstInstrumentationFailure": failure,
        "runtimeSummary": runtime or None,
        "sessionResult": session or None,
        "stages": stages,
        "gates": gates,
        "attemptId": runtime.get("transitionId") or app.get("attemptId"),
        "rendererBackend": runtime.get("rendererBackend"),
        "recordingPresent": video.is_file() and video.stat().st_size > 0,
        "frameCaptureCount": len(captured_frames),
        "distinctPresentedFrameIds": len(set(frame_ids)),
        "distinctFrameHashes": len(set(frame_hashes)),
        "safExportStatus": "NOT_RUN",
        "notes": [
            "Round05 historical root cause stays unresolved because its large archive was not retrieved.",
            "Round06 runtime does not depend on SAF picker, archive export, or external URI write.",
            "A passing emulator runtime receipt does not establish visual fidelity or Huawei device acceptance.",
        ],
    }


def _failure_excerpt(root: Path) -> str:
    paths = [
        root / "api36-session.log",
        root / "api36" / "round06" / "workload.log",
        root / "api36" / "round06" / "workload_stderr.log",
        root / "api36" / "round06" / "instrumentation" / "instrumentation.log",
        root / "visual" / "round06" / "transition_runtime_diagnostics.json",
        root / "visual" / "round06" / "build_identity.json",
        root / "visual" / "round06" / "glyph_font_runtime_manifest.json",
        root / "visual" / "round06" / "glyph_runtime_validation.json",
    ]
    output = []
    pattern = re.compile(r"FAIL|FAILED|ERROR|Exception|Assertion|TIMEOUT|BLOCKED|ANR|FATAL", re.IGNORECASE)
    for path in paths:
        text = read_text(path)
        if not text:
            continue
        lines = text.splitlines()
        relevant = [line for line in lines if pattern.search(line)]
        if not relevant:
            relevant = lines[-40:]
        output.append(f"===== {path.relative_to(root)} =====\n" + "\n".join(relevant[-120:]))
    return "\n".join(output)[:100_000]


def create_bundle(evidence: Path, source_sha: str) -> dict[str, Any]:
    root = evidence.resolve()
    out_dir = root / "round06"
    out_dir.mkdir(parents=True, exist_ok=True)
    report = build_report(root, source_sha)
    report_path = out_dir / "ROUND06_RUNTIME_DIAGNOSTICS.json"
    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    excerpt_path = out_dir / "FAILURE_EXCERPT.txt"
    excerpt_path.write_text(_failure_excerpt(root) or "No failure excerpt captured.\n", encoding="utf-8")

    archive = out_dir / "ROUND06_RUNTIME_DIAGNOSTICS.zip"
    candidates = [
        report_path, excerpt_path,
        root / "host_stage_receipts.json", root / "round06_stage_receipts.json",
        root / "api36" / "round06" / "session_result.json",
        root / "api36" / "round06" / "session.txt",
        root / "api36" / "round06" / "instrumentation" / "instrumentation.xml",
        root / "api36" / "round06" / "instrumentation" / "instrumentation.log",
        root / "api36" / "round06" / "instrumentation" / "exit-code.txt",
        root / "api36-session.log", root / "api36-session-exit.txt",
        root / "api36" / "emulator_exit_status.json", root / "api36" / "status.json",
        root / "api36" / "round06" / "device" / "adb-state-before.txt",
        root / "api36" / "round06" / "device" / "app-install.txt",
        root / "api36" / "round06" / "device" / "androidtest-install.txt",
        root / "api36" / "round06" / "device" / "getprop.txt",
        root / "api36" / "round06" / "device" / "wm-size.txt",
        root / "delivery" / "BUILD_IDENTITY.json", root / "delivery" / "APK_SHA256",
        root / "delivery" / "apksigner-verify.txt",
        root / "visual" / "round06" / "orb_click_runtime.json",
        root / "visual" / "round06" / "runtime_frame_index.json",
        root / "visual" / "round06" / "transition_runtime_diagnostics.json",
        root / "visual" / "round06" / "attempt_evidence_copy_status.json",
    ]
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zipped:
        seen: set[Path] = set()
        for path in candidates:
            if path.is_file() and path not in seen:
                seen.add(path)
                zipped.write(path, path.relative_to(root).as_posix())
    with zipfile.ZipFile(archive) as zipped:
        bad_member = zipped.testzip()
        if bad_member:
            raise RuntimeError(f"ROUND06_RUNTIME_DIAGNOSTICS_ZIP_CRC_FAILED:{bad_member}")
    sha = hashlib.sha256(archive.read_bytes()).hexdigest()
    (out_dir / "ROUND06_RUNTIME_DIAGNOSTICS.zip.sha256").write_text(
        f"{sha}  ROUND06_RUNTIME_DIAGNOSTICS.zip\n", encoding="utf-8"
    )
    result = {
        "archive": str(archive), "bytes": archive.stat().st_size, "sha256": sha,
        "api36SessionExitCode": report["api36SessionExitCode"],
        "instrumentationExitCode": report["instrumentationExitCode"],
        "runtimeStatus": report["runtimeStatus"],
        "firstFailedStage": report["firstFailedStage"],
        "lastSuccessfulStage": report["lastSuccessfulStage"],
        "instrumentationFailure": report["firstInstrumentationFailure"],
        "api36SessionResult": report["sessionResult"],
        "stages": report["stages"],
        "gates": report["gates"],
    }
    print(json.dumps(result, indent=2))
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--source-sha", required=True)
    args = parser.parse_args()
    result = create_bundle(args.evidence, args.source_sha)
    summary_file = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_file:
        with Path(summary_file).open("a", encoding="utf-8") as stream:
            stream.write(
                "\n## Round06 runtime diagnostic\n\n"
                f"- Source SHA: {args.source_sha}\n"
                f"- Runtime: **{result['runtimeStatus']}**\n"
                f"- First failed stage: {result['firstFailedStage'] or 'NONE_CAPTURED'}\n"
                f"- Last successful stage: {result['lastSuccessfulStage'] or 'NONE_CAPTURED'}\n"
                f"- Diagnostics ZIP: {result['bytes']} bytes, SHA-256 {result['sha256']}\n"
                f"- L2 visual gate: **{result['gates']['G_VISUAL']['status']}**\n"
                f"- SAF gate: **{result['gates']['G_SAF']['status']}**\n"
            )
            stream.write("\n| Stage | Status | Duration ms | Detail |\n|---|---:|---:|---|\n")
            for stage in report["stages"]:
                details = stage.get("details", {})
                detail = details.get("reason") or details.get("summary") or stage.get("message") or ""
                stream.write(
                    f"| {stage['stageId']} | {stage['status']} | "
                    f"{stage.get('durationMs', '')} | {str(detail).replace('|', '/')} |\n"
                )
            failure = report["firstInstrumentationFailure"]
            if failure:
                stream.write(
                    "\n### First instrumentation failure\n\n"
                    f"- Test: {failure['test']}\n"
                    f"- Assertion: {failure['message']}\n"
                    f"- Source: {failure['sourceLocation'] or 'NOT_RESOLVED'}\n\n"
                    + failure["stackTrace"][:12_000] + "\n"
                )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
