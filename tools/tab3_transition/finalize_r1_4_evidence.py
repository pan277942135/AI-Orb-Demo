#!/usr/bin/env python3
"""Build honest R1.4 reports, evidence manifests, and a verified evidence ZIP."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import zipfile
from datetime import datetime, timezone


TASK_ID = "WATER_WORLD_P0_R1_4_ANR_GLES_RUNTIME_SIX_ROUND_CLOSURE"
ROOT_CAUSE_TEMPLATE = Path("tools/tab3_transition/R1_4_ANR_ROOT_CAUSE_REPORT.json")
ROOT_CAUSE_MARKDOWN = Path("tools/tab3_transition/R1_4_ANR_ROOT_CAUSE_REPORT.md")
REQUIRED_EVIDENCE = (
    "SOURCE_LOCK.txt",
    "R1_4_FINAL_REPORT.md",
    "R1_4_EXECUTION_LEDGER.json",
    "DEVICE_QA_README.md",
    "R1_4_ANR_ROOT_CAUSE_REPORT.md",
    "R1_4_ANR_ROOT_CAUSE_REPORT.json",
    "device-session/runtime_logs/logcat_final_snapshot.txt",
    "device-session/anr_diagnostics/lastanr_final.txt",
    "device-session/anr_diagnostics/app_main_thread.txt",
    "device-session/anr_diagnostics/gl_thread.txt",
    "device-session/anr_diagnostics/render_thread.txt",
    "device-session/anr_diagnostics/native_thread.txt",
    "device-session/anr_diagnostics/instrumentation_thread.txt",
    "device-session/anr_diagnostics/thread_capture_summary.json",
    "delivery/BUILD_IDENTITY.json",
    "delivery/apksigner-verify.txt",
    "delivery/asset-sha256-verification.txt",
    "device-session/diagnostic_tests/directActivityLaunchReachesReadyWithoutActivityScenario/instrumentation.log",
    "device-session/diagnostic_tests/activityScenarioPauseResumeLifecycleIsIsolated/instrumentation.log",
    "device-session/rounds/SIX_ROUND_EXECUTION_LEDGER.json",
    "device-session/anr_diagnostics/watcher_events.jsonl",
    "device-session/runtime_logs/bugreport.zip",
)


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def read_json(path: Path) -> dict:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return value if isinstance(value, dict) else {}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def test_zip(path: Path) -> tuple[bool, int, str | None]:
    if not path.is_file():
        return False, 0, "ZIP_MISSING"
    try:
        with zipfile.ZipFile(path) as archive:
            bad_member = archive.testzip()
            return bad_member is None, len(archive.infolist()), bad_member
    except (OSError, zipfile.BadZipFile) as error:
        return False, 0, repr(error)


def parse_rounds(path: Path) -> list[dict]:
    ledger = read_json(path)
    return list(ledger.get("rounds", [])) if isinstance(ledger.get("rounds", []), list) else []


def diagnostic_result(root: Path, method: str) -> dict:
    directory = root / "device-session/diagnostic_tests" / method
    result = read_json(directory / "instrumentation.log.result.json")
    if result:
        return result
    text = (directory / "result.txt").read_text(encoding="utf-8", errors="replace") if (directory / "result.txt").is_file() else ""
    return {"passed": "exitCode=0" in text, "failureClassification": "RESULT_NOT_WRITTEN"}


def load_root_cause(root: Path) -> dict:
    template = read_json(ROOT_CAUSE_TEMPLATE)
    if template:
        source_markdown = ROOT_CAUSE_MARKDOWN
        if source_markdown.is_file():
            shutil.copy2(source_markdown, root / "R1_4_ANR_ROOT_CAUSE_REPORT.md")
        shutil.copy2(ROOT_CAUSE_TEMPLATE, root / "R1_4_ANR_ROOT_CAUSE_REPORT.json")
        return template

    prior = (
        "R1.3 API36 run 46927234495 reported an InputDispatcher timeout for "
        "WaterWorldPreviewActivity after 5057ms waiting for FocusEvent(hasFocus=false). "
        "The prior evidence did not contain the main/GL/native thread stacks."
    )
    report = {
        "schema": "water-world-r1-4-anr-root-cause/1.0",
        "rootCauseStatus": "ROOT_CAUSE_UNRESOLVED",
        "rootCauseClassification": "UNKNOWN",
        "priorAnrRun": "https://github.com/pan277942135/AI-Orb-Demo/actions/runs/46927234495",
        "priorAnrSummary": prior,
        "currentMainThreadStack": "See extracted stack evidence and watcher incident receipts; interpretation pending.",
        "currentGlThreadStack": "See extracted stack evidence and watcher incident receipts; interpretation pending.",
        "currentNativeStack": "See debuggerd and bugreport evidence where available.",
        "blockedMethod": "UNRESOLVED_UNTIL_STACK_EVIDENCE_REVIEW",
        "productionRepairRequired": None,
        "evidencePaths": [
            "device-session/anr_diagnostics/",
            "device-session/runtime_logs/logcat_all.txt",
            "device-session/runtime_logs/bugreport.zip",
        ],
        "reason": "The automatic report does not infer a root cause from an ANR summary or a passing rerun.",
    }
    (root / "R1_4_ANR_ROOT_CAUSE_REPORT.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    (root / "R1_4_ANR_ROOT_CAUSE_REPORT.md").write_text(
        "# R1.4 ANR Root Cause Report\n\n"
        "- Root cause status: `ROOT_CAUSE_UNRESOLVED`\n"
        "- Classification: `UNKNOWN`\n"
        f"- Prior ANR: {prior}\n"
        "- Main, GL, instrumentation, and Native evidence is retained under `device-session/anr_diagnostics/` and `device-session/runtime_logs/`.\n"
        "- The exact blocking method and repair decision require stack interpretation; this report does not infer them from the ANR summary.\n",
        encoding="utf-8",
    )
    return report


def write_device_qa_readme(root: Path, identity: dict) -> None:
    key_source = identity.get("signingKeySource", "NOT_RECORDED")
    signing_note = (
        "This APK was signed with the R1.4 Actions Secret key. Install with `adb install -r` when updating an APK signed by the same certificate."
        if key_source == "GITHUB_ACTIONS_SECRET"
        else "The Actions Secrets API was unavailable during this run, so CI generated a key for this build. The R1.3 APK uses a different certificate; uninstall the existing package before installing this APK. Save this R1.4 APK and certificate fingerprint for subsequent device checks."
    )
    (root / "DEVICE_QA_README.md").write_text(
        "# Huawei device QA\n\n"
        f"- Package: `{identity.get('applicationId', 'NOT_BUILT')}`\n"
        f"- Version: `{identity.get('versionName', 'NOT_BUILT')} ({identity.get('versionCode', 'NOT_BUILT')})`\n"
        f"- Build revision: `{identity.get('buildConfigRevision', 'NOT_BUILT')}`\n"
        f"- APK SHA256: `{identity.get('debugApkSha256', 'NOT_BUILT')}`\n"
        f"- Signing certificate SHA256: `{identity.get('signingCertificateSha256', 'NOT_AVAILABLE')}`\n\n"
        f"{signing_note}\n\n"
        "Install from the `water-world-p0-r1-4-<Main SHA>` GitHub Actions artifact. On the Huawei device, open Water World, run the dissolve-to-glyph transition, repeat pause/resume, and export app diagnostics if a failure occurs. Attach the exported runtime evidence and Android logcat when reporting results.\n",
        encoding="utf-8",
    )


def write_reports(root: Path, source_sha: str, runtime_result: str, unit_result: str) -> dict:
    root.mkdir(parents=True, exist_ok=True)
    rounds_path = root / "device-session/rounds/SIX_ROUND_EXECUTION_LEDGER.json"
    rounds = parse_rounds(rounds_path)
    diag_direct = diagnostic_result(root, "directActivityLaunchReachesReadyWithoutActivityScenario")
    diag_scenario = diagnostic_result(root, "activityScenarioPauseResumeLifecycleIsIsolated")
    identity = read_json(root / "delivery/BUILD_IDENTITY.json")
    root_cause = load_root_cause(root)
    write_device_qa_readme(root, identity)
    # These generated reports are required evidence and will be rewritten below.
    (root / "R1_4_FINAL_REPORT.md").touch(exist_ok=True)
    (root / "R1_4_EXECUTION_LEDGER.json").touch(exist_ok=True)
    six_rounds_pass = len(rounds) == 6 and all(row.get("roundStatus") == "PASS" for row in rounds)
    direct_pass = diag_direct.get("passed") is True
    scenario_pass = diag_scenario.get("passed") is True
    build_pass = bool(identity) and identity.get("sourceSha") == source_sha and identity.get("buildConfigRevision") == source_sha
    root_cause_confirmed = root_cause.get("rootCauseStatus") == "ROOT_CAUSE_CONFIRMED"
    unit_status_path = root / "quality/testDebugUnitTest-status.txt"
    unit_status = unit_status_path.read_text(encoding="utf-8").strip() if unit_status_path.is_file() else "NOT_RUN"
    unit_result_detail = read_json(root / "quality/testDebugUnitTest-result.json")
    exact_round_build = len(rounds) == 6 and all(
        row.get("candidateSourceSha", row.get("sourceSha")) == source_sha
        and row.get("apkSha256") == identity.get("debugApkSha256")
        for row in rounds
    )
    required_status = {
        item: "PRESENT" if (root / item).is_file() else "MISSING"
        for item in REQUIRED_EVIDENCE
    }
    missing_evidence = [item for item, state in required_status.items() if state != "PRESENT"]
    stack_dir = root / "device-session/anr_diagnostics"
    stack_files = sorted(str(path.relative_to(root)) for path in stack_dir.rglob("*") if path.is_file()) if stack_dir.is_dir() else []
    if root_cause.get("rootCauseStatus") == "ROOT_CAUSE_UNRESOLVED":
        status = "R1_4_ROOT_CAUSE_UNRESOLVED"
    elif runtime_result != "success" and not (root / "device-session/rounds/SIX_ROUND_EXECUTION_LEDGER.json").is_file():
        status = "R1_4_BLOCKED"
    elif (six_rounds_pass and exact_round_build and direct_pass and scenario_pass and build_pass
          and root_cause_confirmed and not missing_evidence and runtime_result == "success"
          and unit_status in {"PASS", "KNOWN_HISTORICAL_E05"}):
        status = "R1_4_COMPLETE_DEVICE_QA_PENDING"
    else:
        status = "R1_4_PARTIAL"

    ledger = {
        "schema": "water-world-r1-4-execution-ledger/1.0",
        "taskId": TASK_ID,
        "finalStatus": status,
        "sourceSha": source_sha,
        "runtimeWorkflowOutcome": runtime_result,
        "unitTestWorkflowOutcome": unit_result,
        "unitTestStatus": unit_status,
        "unitTestResult": unit_result_detail,
        "buildIdentity": identity,
        "directActivityLaunch": {"passed": direct_pass, "result": diag_direct},
        "activityScenarioLifecycle": {"passed": scenario_pass, "result": diag_scenario},
        "anrRootCause": root_cause,
        "rounds": rounds,
        "sixRoundsPassed": six_rounds_pass,
        "allRoundsMatchFinalBuild": exact_round_build,
        "evidenceFileStatus": required_status,
        "missingRequiredEvidence": missing_evidence,
        "threadDiagnosticFiles": stack_files,
        "baselineParity": "SEPARATE_HISTORICAL_GATE_NOT_INFERRED_FROM_CANDIDATE_ROUNDS",
        "huaweiDeviceQa": "PENDING_REAL_DEVICE",
        "generatedAtUtc": utc_now(),
    }
    (root / "R1_4_EXECUTION_LEDGER.json").write_text(json.dumps(ledger, indent=2) + "\n", encoding="utf-8")

    report_lines = [
        "# Water World P0 R1.4 Final Report",
        "",
        f"- Status: **{status}**",
        f"- Main source SHA: `{source_sha}`",
        f"- API36 runtime workflow result: `{runtime_result}`",
        f"- Debug unit tests: `{unit_status}` ({unit_result_detail.get('passedTests', 'NOT_REPORTED')}/{unit_result_detail.get('totalTests', 'NOT_REPORTED')} passed); details: `{unit_result_detail.get('failingTests', [])}`",
        f"- Debug APK exact revision: `{identity.get('buildConfigRevision', 'NOT_BUILT')}`",
        f"- ANR root cause: `{root_cause.get('rootCauseStatus', 'ROOT_CAUSE_UNRESOLVED')}` / `{root_cause.get('rootCauseClassification', 'UNKNOWN')}`",
        f"- ANR stack files retained: {len(stack_files)}",
        f"- Direct Activity launch: `{'PASS' if direct_pass else 'NOT_PASS'}`",
        f"- ActivityScenario pause/resume: `{'PASS' if scenario_pass else 'NOT_PASS'}`",
        f"- Six business rounds: `{sum(row.get('roundStatus') == 'PASS' for row in rounds)}/6 PASS`",
        f"- 82 GPU captures: `{next((row.get('roundStatus') for row in rounds if row.get('round') == 'round_03'), 'NOT_RUN')}`; inspect the real capture manifest in Round 03.",
        f"- Full 3200ms animation and retry evidence: `{next((row.get('roundStatus') for row in rounds if row.get('round') == 'round_05'), 'NOT_RUN')}`",
        f"- Lifecycle / independent runs / viewport / memory: `{next((row.get('roundStatus') for row in rounds if row.get('round') == 'round_06'), 'NOT_RUN')}`",
        f"- Debug APK SHA256: `{identity.get('debugApkSha256', 'NOT_BUILT')}`",
        f"- Signing certificate SHA256: `{identity.get('signingCertificateSha256', 'NOT_AVAILABLE')}`",
        f"- Signing key source: `{identity.get('signingKeySource', 'NOT_RECORDED')}`",
        f"- Required evidence files missing: `{len(missing_evidence)}`",
        "- Baseline parity remains a separate historical gate; candidate results do not imply baseline PASS.",
        "- Huawei device QA remains pending until the exact APK is installed and exercised on Huawei hardware.",
        "",
        "## Round Results",
        "",
        "| Round | Status | Failure classification |",
        "|---|---|---|",
    ]
    for index in range(1, 7):
        row = next((item for item in rounds if item.get("round") == f"round_{index:02d}"), {})
        report_lines.append(f"| Round {index:02d} | {row.get('roundStatus', 'NOT_RUN')} | {row.get('failureClassification', 'NONE')} |")
    (root / "R1_4_FINAL_REPORT.md").write_text("\n".join(report_lines) + "\n", encoding="utf-8")
    return ledger


def write_hash_manifest(root: Path) -> None:
    rows = []
    for path in sorted(root.rglob("*")):
        if not path.is_file() or path.name in {
            "runtime_sha256_manifest.json",
            "FINAL_EVIDENCE.zip",
            "FINAL_EVIDENCE.zip.verification.json",
        }:
            continue
        rows.append({
            "path": str(path.relative_to(root)),
            "bytes": path.stat().st_size,
            "sha256": sha256(path),
        })
    (root / "runtime_sha256_manifest.json").write_text(
        json.dumps({"schema": "water-world-r1-4-runtime-sha256/1.0", "files": rows}, indent=2) + "\n",
        encoding="utf-8",
    )


def create_zip(root: Path, destination: Path) -> tuple[bool, int, str | None]:
    if destination.exists():
        destination.unlink()
    with zipfile.ZipFile(destination, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        for path in sorted(root.rglob("*")):
            if not path.is_file() or path == destination:
                continue
            archive.write(path, arcname=str(path.relative_to(root)))
    return test_zip(destination)


def finalize(root: Path, source_sha: str, runtime_result: str, unit_result: str) -> dict:
    ledger = write_reports(root, source_sha, runtime_result, unit_result)
    required_status = {
        item: "PRESENT" if (root / item).is_file() else "MISSING"
        for item in REQUIRED_EVIDENCE
    }
    completeness_path = root / "R1_4_EVIDENCE_COMPLETENESS.json"
    completeness = {
        "schema": "water-world-r1-4-evidence-completeness/1.0",
        "sourceSha": source_sha,
        "status": "COMPLETE" if all(state == "PRESENT" for state in required_status.values()) else "INCOMPLETE",
        "requiredFiles": required_status,
        "missingRequiredFiles": [path for path, value in required_status.items() if value != "PRESENT"],
        "generatedAtUtc": utc_now(),
    }
    completeness_path.write_text(json.dumps(completeness, indent=2) + "\n", encoding="utf-8")
    write_hash_manifest(root)
    destination = root / "delivery/FINAL_EVIDENCE.zip"
    destination.parent.mkdir(parents=True, exist_ok=True)
    good, members, bad_member = create_zip(root, destination)
    completeness["zipTestZipPassed"] = good
    completeness["zipMemberCount"] = members
    completeness["zipBadMember"] = bad_member
    completeness["zipVerifiedAtUtc"] = utc_now()
    completeness_path.write_text(json.dumps(completeness, indent=2) + "\n", encoding="utf-8")
    write_hash_manifest(root)
    good, members, bad_member = create_zip(root, destination)
    verification = {
        "schema": "water-world-r1-4-evidence-zip-verification/1.0",
        "path": str(destination.relative_to(root)),
        "sha256": sha256(destination) if destination.is_file() else None,
        "bytes": destination.stat().st_size if destination.is_file() else 0,
        "testZipPassed": good,
        "memberCount": members,
        "badMember": bad_member,
        "verifiedAtUtc": utc_now(),
    }
    (root / "delivery/FINAL_EVIDENCE.zip.verification.json").write_text(
        json.dumps(verification, indent=2) + "\n", encoding="utf-8",
    )
    return {"ledger": ledger, "completeness": completeness, "zipVerification": verification}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--evidence-root", type=Path, required=True)
    parser.add_argument("--source-sha", required=True)
    parser.add_argument("--runtime-result", required=True)
    parser.add_argument("--unit-result", required=True)
    args = parser.parse_args()
    result = finalize(args.evidence_root.resolve(), args.source_sha, args.runtime_result, args.unit_result)
    print(json.dumps({
        "finalStatus": result["ledger"]["finalStatus"],
        "sixRoundsPassed": result["ledger"]["sixRoundsPassed"],
        "missingRequiredEvidence": result["completeness"]["missingRequiredFiles"],
        "evidenceZipVerification": result["zipVerification"],
    }, indent=2))
    return 0 if result["zipVerification"]["testZipPassed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
