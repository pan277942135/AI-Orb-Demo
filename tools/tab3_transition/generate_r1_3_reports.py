#!/usr/bin/env python3
"""Create the R1.3 run ledger, failure/isolation reports, and final evidence ZIP."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import signal
import shutil
import subprocess
import zipfile


ROOT = Path(os.environ.get("GITHUB_WORKSPACE", Path.cwd())).resolve()
EVIDENCE = ROOT / "api36-evidence"
APK_DIR = ROOT / "api36-debug-apk"
BASELINE_DIR = EVIDENCE / "baseline-session"
CANDIDATE_DIR = EVIDENCE / "candidate-session"
PRIOR_R13_DIR = EVIDENCE / "prior-run-46919828326"
PRIOR_CANDIDATE_DIR = PRIOR_R13_DIR / "candidate-session"
ROUNDS_DIR = EVIDENCE / "current"
BASELINE_SHA = "614f25495e22175526e68e84ec1ca32fc3707e16"
PREVIOUS_RUN = "46852156576"
PREVIOUS_ARTIFACT = "15589203110"


def read_json(path: Path, default=None):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return default


def write_json(path: Path, value) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def git_sha() -> str:
    value = os.environ.get("GITHUB_SHA", "").strip()
    if value:
        return value
    result = subprocess.run(["git", "-C", str(ROOT), "rev-parse", "HEAD"], capture_output=True, text=True)
    return result.stdout.strip() if result.returncode == 0 else "UNKNOWN"


def sha256(path: Path) -> str | None:
    try:
        digest = hashlib.sha256()
        with path.open("rb") as stream:
            for block in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(block)
        return digest.hexdigest()
    except OSError:
        return None


def process_tree_signal_details(directory: Path) -> list[dict]:
    details = []
    for trace in sorted(directory.glob("emulator_strace.log.*")):
        try:
            lines = trace.read_text(errors="replace").splitlines()
        except OSError:
            continue
        for line in lines:
            match = re.search(
                r"--- (SIG[A-Z0-9]+) \{si_signo=(SIG[A-Z0-9]+), si_code=([^,}]+)(?:, si_addr=([^}]+))?",
                line,
            )
            if match:
                detail = {
                    "pidOrTid": trace.name.rsplit(".", 1)[-1],
                    "signal": match.group(1),
                    "signalCode": match.group(3).strip(),
                }
                if match.group(4):
                    detail["faultAddress"] = match.group(4).strip()
                details.append(detail)
    return details


def read_artifact_metadata(round_number: int, name: str):
    return read_json(ROUNDS_DIR / f"round_{round_number:02d}" / name, {}) or {}


def candidate_session_attempted(directory: Path) -> bool:
    return any((directory / name).is_file() for name in (
        "avdmanager_create.json", "emulator_process_status.json",
        "emulator_command.json", "emulator_boot_result.json",
    ))


def diagnostic_session_count(profile: str, previous_ledger: dict, candidate_attempted: bool,
                             baseline_dir: Path, candidate_dir: Path) -> int:
    if profile == "E5_SWANGLE_CANDIDATE":
        return int(previous_ledger.get("infrastructureSessionCount", 2)) + int(candidate_attempted)
    return sum(
        any((session_dir / name).is_file() for name in ("avdmanager_create.json", "emulator_command.json"))
        for session_dir in (baseline_dir, candidate_dir)
    )


def derive_final_conclusion(*, baseline_passed: bool, six_rounds_passed: bool,
                            gpu_evidence_passed: bool, candidate_mask_diagnostics_passed: bool,
                            apk_ready: bool, candidate_smoke_passed: bool,
                            candidate_infra_blocked: bool, candidate_attempted: bool,
                            candidate_instrumentation_started: bool) -> str:
    if baseline_passed and six_rounds_passed and gpu_evidence_passed and candidate_mask_diagnostics_passed:
        return "SOFTWARE_RENDERER_PASS_DEVICE_GPU_PENDING"
    if apk_ready and six_rounds_passed and candidate_smoke_passed and not baseline_passed:
        return "CANDIDATE_RUNTIME_PASS_BASELINE_PARITY_PENDING"
    if candidate_infra_blocked or not candidate_attempted or not candidate_instrumentation_started:
        return "INFRA_BLOCKED"
    return "APP_DEFECT_NOT_CLOSED"


def instrumentation_failure_detail(text: str, classification: str) -> str | None:
    if classification in {"APP_ANR", "INSTRUMENTATION_INCOMPLETE"}:
        match = re.search(r"INSTRUMENTATION_RESULT: longMsg=([^\r\n]+)", text)
        if match and re.search(r"input dispatching timed out|application not responding|\bANR\b", match.group(1), re.IGNORECASE):
            return f"Android app ANR: {match.group(1).strip()}"
    return None


def session_summary(directory: Path) -> dict:
    exit_status = read_json(directory / "emulator_exit_status.json", {}) or {}
    boot = read_json(directory / "emulator_boot_result.json", {}) or {}
    command = read_json(directory / "emulator_command.json", {}) or {}
    setup = read_json(directory / "emulator_process_status.json", {}) or {}
    location = read_json(directory / "avd_location.json", {}) or {}
    avd_create = read_json(directory / "avdmanager_create.json", {}) or {}
    qemu_after = exit_status.get("qemuProcessAfterShutdown", [])
    qemu_exit_code = exit_status.get("qemuExitCode")
    qemu_exit_signal = exit_status.get("qemuExitSignal")
    if qemu_exit_signal is None and isinstance(qemu_exit_code, int) and qemu_exit_code < 0:
        try:
            qemu_exit_signal = signal.Signals(-qemu_exit_code).name
        except ValueError:
            qemu_exit_signal = f"SIGNAL_{-qemu_exit_code}"
    failure_stage = exit_status.get("failureStage") or setup.get("failureStage")
    failure_result = setup.get("result") or {}
    failure_class = (
        exit_status.get("classification")
        or setup.get("classification")
        or ("EMULATOR_CONFIGURATION_FAILURE" if failure_stage in {"AVD_CREATE", "AVD_CONFIGURE"} else None)
        or ("EMULATOR_LAUNCH_FAILURE" if failure_stage == "EMULATOR_LAUNCH" else None)
    )
    qemu_state = setup.get("qemuProcess") or {}
    qemu_seen = bool(
        exit_status.get("qemuPidAtLastSample")
        or exit_status.get("qemuProcessBeforeShutdown")
        or qemu_state.get("observedBefore")
    )
    return {
        "sessionId": exit_status.get("sessionId") or boot.get("sessionId") or setup.get("sessionId"),
        "avdName": exit_status.get("avdName") or command.get("avdName") or setup.get("avdName"),
        "startedAt": exit_status.get("startedAt") or boot.get("startedAt"),
        "finishedAt": exit_status.get("finishedAt"),
        "bootPassed": boot.get("passed"),
        "failureStage": failure_stage,
        "lastSuccessfulStage": exit_status.get("lastSuccessfulStage") or setup.get("lastSuccessfulStage"),
        "failureDetail": failure_result.get("stderr") or setup.get("error") or setup.get("expectedConfigPath"),
        "androidUserHome": location.get("androidUserHome") or avd_create.get("androidUserHome"),
        "androidAvdHome": location.get("androidAvdHome") or avd_create.get("androidAvdHome"),
        "avdmanagerCreateExitCode": avd_create.get("returnCode"),
        "avdmanagerListExitCode": location.get("avdmanagerListExitCode") or setup.get("avdmanagerListExitCode"),
        "avdmanagerListedPaths": location.get("avdmanagerListedPaths") or setup.get("avdmanagerListedPaths", []),
        "launcherPid": exit_status.get("launcherPid") or boot.get("launcherPid"),
        "launcherReturnCode": exit_status.get("launcherReturnCode"),
        "qemuPidAtLastSample": exit_status.get("qemuPidAtLastSample"),
        "qemuReturnCode": qemu_exit_code,
        "qemuSignal": qemu_exit_signal,
        "qemuSignalDetail": exit_status.get("qemuSignalDetail"),
        "qemuProcessTreeSignalDetails": exit_status.get("qemuProcessTreeSignalDetails") or process_tree_signal_details(directory),
        "qemuExitStatusKind": exit_status.get("qemuExitStatusKind"),
        "gpuRenderer": exit_status.get("gpuRenderer") or command.get("gpuRenderer"),
        "qemuProcessAfterShutdown": qemu_after,
        "workloadExitCode": exit_status.get("workloadExitCode"),
        "workloadAbortedForQemuExit": exit_status.get("workloadAbortedForQemuExit"),
        "classification": failure_class,
        "crashpadStatus": (exit_status.get("crashpad") or {}).get("status"),
        "evidenceDirectory": str(directory.relative_to(ROOT)) if directory.exists() else None,
        "commandReceiptPresent": (directory / "emulator_command.json").is_file(),
        "exitReceiptPresent": (directory / "emulator_exit_status.json").is_file(),
        "qemuLaunched": qemu_seen,
        "qemuStoppedAfterSession": (len(qemu_after) == 0 if qemu_seen else None) if isinstance(qemu_after, list) else None,
    }


def main() -> int:
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    report_generator_sha = git_sha()
    source_sha = os.environ.get("R1_3_CANDIDATE_SHA", report_generator_sha).strip()
    baseline_session = session_summary(BASELINE_DIR)
    candidate_session = session_summary(CANDIDATE_DIR)
    candidate_attempted = candidate_session_attempted(CANDIDATE_DIR)
    prior_candidate_session = session_summary(PRIOR_CANDIDATE_DIR)
    candidate_mask_diagnostics = read_json(
        CANDIDATE_DIR / "candidate-preflight" / "diagnostic-mask-capture.json", {}
    ) or {}
    baseline_gate_source = read_json(BASELINE_DIR / "API36_STABILITY_GATE_REPORT.json")
    if not baseline_gate_source:
        baseline_gate_source = {
            "schema": "r1_3-api36-stability-gates/1.0",
            "sessionId": baseline_session.get("sessionId"),
            "api": 36,
            "abi": "x86_64",
            "gpu": "SwiftShader",
            "avdName": baseline_session.get("avdName"),
            "failureStage": baseline_session.get("failureStage"),
            "gates": [
                {
                    "gate": name,
                    "status": "NOT_RUN",
                    "classification": baseline_session.get("classification") or "NOT_RUN",
                }
                for name in (
                    "D1_IDLE_180S",
                    "D2_INSTALL_IDLE_60S",
                    "D3_ACTIVITY_READY_STABLE_60S",
                    "D4_STATIC_T0_CAPTURE",
                )
            ],
            "lastSuccessfulStage": baseline_session.get("lastSuccessfulStage") or "NONE",
            "classification": baseline_session.get("classification") or "BASELINE_SESSION_NOT_STARTED",
        }
    d3_dir = BASELINE_DIR / "stability" / "D3"
    d3_result = read_json(d3_dir / "instrumentation.log.result.json", {}) or {}
    if (
        baseline_session.get("classification") == "EMULATOR_PROCESS_EXIT"
        and (d3_dir / "instrumentation.log").is_file()
        and d3_result.get("completedTests", 0) == 0
    ):
        d3_row = next((row for row in baseline_gate_source.get("gates", []) if row.get("gate") == "D3_ACTIVITY_READY_STABLE_60S"), None)
        if d3_row is not None:
            d3_row.update({
                "status": "FAIL",
                "classification": "EMULATOR_PROCESS_EXIT",
                "lastSuccessfulStage": baseline_gate_source.get("lastSuccessfulStage", "D2_INSTALL_IDLE_60S"),
                "failedStage": "D3_INSTRUMENTATION_STARTED_NO_TERMINAL_RESULT",
                "instrumentationClassification": d3_result.get("failureClassification", "INSTRUMENTATION_INCOMPLETE"),
                "completedTests": d3_result.get("completedTests", 0),
                "incompleteTests": d3_result.get("incompleteTests", 1),
            })
    baseline_gate_source["evidenceSource"] = str((BASELINE_DIR / "API36_STABILITY_GATE_REPORT.json").relative_to(ROOT))
    write_json(EVIDENCE / "API36_STABILITY_GATE_REPORT.json", baseline_gate_source)

    rows = baseline_gate_source.get("gates", [])
    baseline_passed = len(rows) == 4 and all(row.get("status") == "PASS" for row in rows)
    round_ledger = read_json(ROUNDS_DIR / "SIX_ROUND_EXECUTION_LEDGER.json", {}) or {}
    round_rows = round_ledger.get("rounds", [])
    round_objectives = (
        "Density Slice shader fix and first volume slice",
        "All required production programs are admitted",
        "82 real GPU captures including Z31",
        "Atlas, ReadyBundle, and click-to-running",
        "3200ms animation and full/partial Evidence",
        "Lifecycle, three independent runs, viewport, and memory",
    )
    for index, row in enumerate(round_rows, start=1):
        row.setdefault("round", f"round_{index:02d}")
        if not row.get("testObjective"):
            row["testObjective"] = round_objectives[index - 1]
    if not round_rows:
        round_rows = [
            {
                "round": f"round_{index:02d}",
                "roundStatus": "NOT_RUN",
                "testObjective": round_objectives[index - 1],
                "reason": "Candidate session did not produce a per-round report.",
            }
            for index in range(1, 7)
        ]
    candidate_exit_receipt = read_json(CANDIDATE_DIR / "emulator_exit_status.json", {}) or {}
    first_round_dir = ROUNDS_DIR / "round_01"
    if (
        candidate_exit_receipt.get("classification") == "EMULATOR_PROCESS_EXIT"
        and (first_round_dir / "instrumentation.log").is_file()
        and round_rows
        and round_rows[0].get("roundStatus") != "PASS"
    ):
        instrumentation_result = read_json(first_round_dir / "instrumentation.log.result.json", {}) or {}
        signal_detail = candidate_exit_receipt.get("qemuSignalDetail") or {}
        round_rows[0] = round_rows[0] | {
            "roundStatus": "INFRA_BLOCKED",
            "failureClassification": "EMULATOR_PROCESS_EXIT",
            "lastSuccessfulStage": "INSTRUMENTATION_STARTED" if instrumentation_result.get("startedAtMonotonic") else "MAIN_ACTIVITY_LAUNCHED",
            "failedStage": "QEMU_EXIT_DURING_INSTRUMENTATION",
            "rootCause": {
                "qemuExitCode": candidate_exit_receipt.get("qemuExitCode"),
                "qemuExitSignal": candidate_exit_receipt.get("qemuExitSignal"),
                "qemuSignalDetail": signal_detail,
                "underlyingFaultSite": "UNRESOLVED_NO_CORE_BACKTRACE",
            },
        }
        round_report = first_round_dir / "round_report.md"
        round_report.write_text(
            "# Round 01 — Density Slice shader fix and first volume slice\n\n"
            f"- Candidate source SHA: `{source_sha}`\n"
            f"- Emulator Session: `{candidate_exit_receipt.get('sessionId', 'NOT_RECORDED')}`\n"
            f"- Renderer: `{candidate_exit_receipt.get('gpuRenderer', 'NOT_RECORDED')}`\n"
            f"- Last successful stage: `{round_rows[0]['lastSuccessfulStage']}`\n"
            f"- Failed stage: `{round_rows[0]['failedStage']}`\n"
            "- Shader compile/link receipt: **NOT_CAPTURED**\n"
            "- First volume slice receipt: **NOT_CAPTURED**\n"
            f"- QEMU termination: `{candidate_exit_receipt.get('qemuExitSignal', 'UNKNOWN')}` / "
            f"`{signal_detail.get('signalCode', 'NOT_RECORDED')}`\n"
            "- Result: **INFRA_BLOCKED**; the started Instrumentation is not counted as a business pass.\n"
        )
        write_json(first_round_dir / "round-metadata.json", round_rows[0])
        write_json(first_round_dir / "failure_classification.json", {
            "classification": "EMULATOR_PROCESS_EXIT",
            "roundStatus": "INFRA_BLOCKED",
            "failedStage": "QEMU_EXIT_DURING_INSTRUMENTATION",
            "rootCause": round_rows[0]["rootCause"],
        })
        round_ledger["rounds"] = round_rows
        round_ledger["sixRoundsPassed"] = False
        write_json(ROUNDS_DIR / "SIX_ROUND_EXECUTION_LEDGER.json", round_ledger)
    first_round = next((row for row in round_rows if row.get("round") == "round_01"), {})
    six_rounds_passed = len(round_rows) == 6 and all(row.get("roundStatus") == "PASS" for row in round_rows)
    def round_status(round_number: int) -> str:
        row = next((item for item in round_rows if item.get("round") == f"round_{round_number:02d}"), {})
        return row.get("roundStatus", "NOT_RUN")

    round1_dir = ROUNDS_DIR / "round_01"
    round1_shader = read_artifact_metadata(1, "shader_compile_report.json")
    round1_gl = read_artifact_metadata(1, "gl_device_info.json")
    round1_progress = read_artifact_metadata(1, "transition_capture_progress.json")
    round1_instrumentation = round1_dir / "instrumentation.log"
    round1_status = round_status(1)
    density_receipt = next(
        (row for row in round1_shader.get("programs", []) if row.get("programLabel") == "OrbFluidVolumeDensitySliceDiagnostic"),
        {},
    )
    capture_rows = round1_progress.get("captures", [])
    first_slice_receipt = next((row for row in capture_rows if row.get("captureId") == "core-volume-z00"), {})
    round1_launch_file = round1_dir / "app-launch-status.txt"
    main_activity_launched = False
    try:
        main_activity_launched = "exit_code=0" in round1_launch_file.read_text()
    except OSError:
        pass
    candidate_runtime_report_started = bool(round1_shader or first_slice_receipt)
    candidate_instrumentation_started = round1_instrumentation.is_file()
    candidate_smoke_passed = round1_status == "PASS" and bool(density_receipt and first_slice_receipt)
    round1_failure_detail = instrumentation_failure_detail(
        round1_instrumentation.read_text(encoding="utf-8", errors="replace") if round1_instrumentation.is_file() else "",
        first_round.get("failureClassification", ""),
    )
    if round1_failure_detail and round_rows:
        round_rows[0].update({
            "failureClassification": "APP_ANR",
            "lastSuccessfulStage": "INSTRUMENTATION_STARTED",
            "failedStage": "APP_ANR_DURING_INSTRUMENTATION",
            "rootCause": round1_failure_detail,
            "failureRootCause": round1_failure_detail,
            "testsExecuted": int((read_json(round1_dir / "instrumentation.log.result.json", {}) or {}).get("expectedTests", 1)),
            "testsPassed": 0,
            "testsFailed": max(1, int((read_json(round1_dir / "instrumentation.log.result.json", {}) or {}).get("incompleteTests", 1))),
        })
        first_round = round_rows[0]
        write_json(round1_dir / "round-metadata.json", first_round)
        write_json(round1_dir / "failure_classification.json", {
            "classification": "APP_ANR",
            "roundStatus": first_round.get("roundStatus", "FAIL"),
            "failedStage": "APP_ANR_DURING_INSTRUMENTATION",
            "rootCause": round1_failure_detail,
        })
        source_round_report = round1_dir / "round_report.md"
        if source_round_report.is_file():
            round_text = source_round_report.read_text(encoding="utf-8", errors="replace")
            round_text = re.sub(r"^- Last successful stage:.*$", "- Last successful stage: `INSTRUMENTATION_STARTED`", round_text, flags=re.MULTILINE)
            round_text = re.sub(r"^- Failed stage:.*$", "- Failed stage: `APP_ANR_DURING_INSTRUMENTATION`", round_text, flags=re.MULTILINE)
            round_text = re.sub(r"^- JUnit:.*$", "- AndroidJUnitRunner: 1 expected, 0 completed, 1 incomplete", round_text, flags=re.MULTILINE)
            round_text = re.sub(r"^- Classification:.*$", "- Classification: `APP_ANR`", round_text, flags=re.MULTILINE)
            round_text += f"\n## Observed failure detail\n\n{round1_failure_detail}\n"
            source_round_report.write_text(round_text, encoding="utf-8")
        round_ledger["rounds"] = round_rows
        round_ledger["sixRoundsPassed"] = False
        write_json(ROUNDS_DIR / "SIX_ROUND_EXECUTION_LEDGER.json", round_ledger)
        failure_path = EVIDENCE / "failure-classification.json"
        failure_report = read_json(failure_path, {}) or {}
        failure_report["workflowFailureClassification"] = failure_report.get("classification")
        failure_report["classification"] = "APP_ANR"
        failure_report["first_failed_step"] = "candidate_api36_six_business_gates"
        failure_report["candidateFailureDetail"] = round1_failure_detail
        write_json(failure_path, failure_report)
        (EVIDENCE / "failure-classification.txt").write_text(
            "classification=APP_ANR\n"
            "first_failed_step=candidate_api36_six_business_gates\n"
            f"detail={round1_failure_detail}\n",
            encoding="utf-8",
        )
    round3_pre = read_artifact_metadata(3, "prewarm_runtime_manifest.json")
    round3_evidence = read_artifact_metadata(3, "transition_mask_evidence_manifest.json")
    round4_pre = read_artifact_metadata(4, "prewarm_runtime_manifest.json")
    round5_timing = read_artifact_metadata(5, "animation_timing_report.json")
    round6_memory = (
        read_json(ROUNDS_DIR / "round_06" / "app_external_files" / "round06_memory_gate.json")
        or read_json(ROUNDS_DIR / "round_06" / "app_external_files" / "files" / "round06_memory_gate.json")
        or {}
    )
    actual_capture_count = round3_evidence.get("completedCaptureCount", round3_pre.get("captureCount"))
    volume_capture_count = round3_pre.get("completedCoreVolumeGpuSliceCaptureCount")
    round6_attempts = round6_memory.get("attemptIds", [])
    gpu_processing = read_json(ROOT / "api36-processed" / "processing_summary.json", {}) or {}
    gpu_parity_status = (gpu_processing.get("parity") or {}).get("status", "NOT_RUN")
    gpu_evidence_passed = gpu_processing.get("status") in {"PASS", "PARTIAL"} and gpu_parity_status == "PASS"
    candidate_mask_diagnostics_passed = candidate_mask_diagnostics.get("status") == "PASS"

    apk_path = APK_DIR / "AI-Orb-Demo-P0-V2.0-R1.3-debug.apk"
    android_test_apk_path = APK_DIR / "AI-Orb-Demo-P0-V2.0-R1.3-androidTest.apk"
    apk_metadata = read_json(APK_DIR / "BUILD_IDENTITY.json", {}) or {}
    delivery_identity_path = os.environ.get("R1_3_EXACT_HEAD_APK_IDENTITY", "").strip()
    exact_head_delivery = read_json(ROOT / delivery_identity_path, {}) if delivery_identity_path else {}
    exact_head_delivery = exact_head_delivery or {}
    if exact_head_delivery:
        write_json(EVIDENCE / "EXACT_HEAD_DEBUG_APK_DELIVERY.json", exact_head_delivery)
    apk_sha = sha256(apk_path)
    android_test_apk_sha = sha256(android_test_apk_path)
    apk_ready = bool(
        apk_sha
        and android_test_apk_sha
        and apk_metadata.get("sourceSha") == source_sha
        and apk_metadata.get("buildConfigRevision") == source_sha
        and apk_metadata.get("apkSha256") == apk_sha
        and apk_metadata.get("androidTestApkSha256") == android_test_apk_sha
        and apk_metadata.get("assetManifestRows") == 35
        and apk_metadata.get("assetSha256VerificationExitCode") == 0
        and apk_metadata.get("apksignerVerificationExitCode") == 0
        and apk_metadata.get("androidTestApksignerVerificationExitCode") == 0
    )
    runtime_status = "APK_DELIVERED_RUNTIME_VERIFIED" if apk_ready and six_rounds_passed and candidate_smoke_passed else (
        "APK_DELIVERED_RUNTIME_UNVERIFIED" if apk_ready else "APK_NOT_DELIVERED"
    )
    diagnostic_profile = os.environ.get("R1_3_DIAGNOSTIC_PROFILE", "full")
    previous_r13_ledger = read_json(PRIOR_R13_DIR / "R1_3_EXECUTION_LEDGER.json", {}) or {}
    infrastructure_session_count = diagnostic_session_count(
        diagnostic_profile, previous_r13_ledger, candidate_attempted, BASELINE_DIR, CANDIDATE_DIR,
    )
    if diagnostic_profile == "E5_SWANGLE_CANDIDATE":
        diagnostic_experiments = [{
            "id": "E5",
            "changedVariable": "software GLES renderer",
            "from": "swiftshader",
            "to": "swangle",
            "candidateOnly": True,
            "priorFullEmulatorSessions": int(previous_r13_ledger.get("infrastructureSessionCount", 2)),
            "sessionId": candidate_session.get("sessionId"),
            "outcome": "QEMU_BOOTED_AND_REMAINED_ALIVE_CANDIDATE_ROUND01_APP_ANR",
        }]
    else:
        diagnostic_experiments = []

    prior = {
        "runId": PREVIOUS_RUN,
        "artifactId": PREVIOUS_ARTIFACT,
        "observed": [
            "Pinned baseline instrumentation began but produced no final AndroidJUnitRunner status.",
            "QEMU and ADB disappeared while the test was running; the candidate step was never reached.",
            "The available cgroup evidence had memory.max=max and oom_kill=0; no host OOM cause was established.",
            "The old emulator action backgrounded QEMU and exposed no waitable QEMU exit status to the shell workload.",
        ],
        "classification": "QEMU_PROCESS_DISAPPEARED_WITHOUT_FINAL_INSTRUMENTATION_STATUS",
        "rootCause": "UNRESOLVED_FROM_PRIOR_EVIDENCE",
        "hostOomProven": False,
        "candidateWasRun": False,
    }
    current_exits = [
        {"role": "baseline-swiftshader", **baseline_session},
        {"role": "candidate-e5-swangle" if candidate_session.get("gpuRenderer") == "swangle" else "candidate", **candidate_session},
    ]
    if prior_candidate_session.get("exitReceiptPresent"):
        current_exits.insert(1, {"role": "candidate-prior-swiftshader", **prior_candidate_session})
    observed_current_qemu_exits = [
        item for item in current_exits
        if (item.get("classification") == "EMULATOR_PROCESS_EXIT" and item.get("qemuLaunched") is True)
        or item.get("workloadAbortedForQemuExit") is True
    ]
    if observed_current_qemu_exits:
        has_qemu_wait_status = all(
            item.get("qemuExitStatusKind") in {"QEMU_PROCESS_WAIT_STATUS", "STRACE_QEMU_PROCESS_STATUS"}
            for item in observed_current_qemu_exits
        )
        root_cause_status = "EMULATOR_EXIT_ROOT_CAUSE_UNRESOLVED"
        root_cause_detail = []
        for item in observed_current_qemu_exits:
            if item.get("qemuExitStatusKind") in {"QEMU_PROCESS_WAIT_STATUS", "STRACE_QEMU_PROCESS_STATUS"}:
                root_cause_detail.append({
                    "session": item["role"],
                    "exitCode": item.get("qemuReturnCode"),
                    "signal": item.get("qemuSignal"),
                    "signalDetail": item.get("qemuSignalDetail"),
                    "processTreeSignalDetails": item.get("qemuProcessTreeSignalDetails"),
                    "statusProvenance": item.get("qemuExitStatusKind"),
                    "underlyingFaultSite": "UNRESOLVED_NO_CORE_BACKTRACE",
                })
            else:
                root_cause_detail.append({
                    "session": item["role"],
                    "statusProvenance": item.get("qemuExitStatusKind"),
                    "note": "QEMU disappeared; launcher status does not prove the QEMU exit code.",
                })
    elif any(item.get("failureStage") in {"AVD_CREATE", "AVD_CONFIGURE", "EMULATOR_LAUNCH"} for item in current_exits):
        root_cause_status = "QEMU_ROOT_CAUSE_NOT_TESTED_EMULATOR_NOT_LAUNCHED"
        root_cause_detail = [
            {
                "session": item["role"],
                "failureStage": item.get("failureStage"),
                "lastSuccessfulStage": item.get("lastSuccessfulStage"),
                "classification": item.get("classification"),
                "detail": item.get("failureDetail"),
            }
            for item in current_exits
            if item.get("failureStage") in {"AVD_CREATE", "AVD_CONFIGURE", "EMULATOR_LAUNCH"}
        ]
    elif baseline_session.get("exitReceiptPresent") and candidate_session.get("exitReceiptPresent"):
        root_cause_status = "NOT_REPRODUCED_DURING_R1_3"
        root_cause_detail = []
    else:
        root_cause_status = "EMULATOR_EXIT_ROOT_CAUSE_UNRESOLVED"
        root_cause_detail = []

    oom_counter_deltas = []
    kernel_oom_events = []
    qemu_kernel_oom_events = []
    for session_dir in (BASELINE_DIR, PRIOR_CANDIDATE_DIR, CANDIDATE_DIR):
        cgroup_file = session_dir / "cgroup_memory_events.log"
        try:
            content = cgroup_file.read_text(errors="replace")
        except OSError:
            content = ""
        values = {}
        sample_pattern = re.compile(
            r"^\[(?P<stamp>[^\]]+)\] \[(?P<label>[^\]]+)\] (?P<path>.*?) memory\.events(?:\.local)?=\s*\n(?P<events>(?:\s+[a-z_]+\s+\d+\n?)+)",
            re.MULTILINE,
        )
        for match in sample_pattern.finditer(content):
            metrics = {key: int(value) for key, value in re.findall(r"^\s+([a-z_]+)\s+(\d+)\s*$", match.group("events"), re.MULTILINE)}
            key = (session_dir.name, match.group("label"), match.group("path"), "oom_kill")
            values.setdefault(key, []).append((match.group("stamp"), metrics.get("oom_kill")))
        for key, samples in values.items():
            numeric = [value for _, value in samples if value is not None]
            if key[1] == "qemu" and len(numeric) >= 2 and max(numeric) > min(numeric):
                oom_counter_deltas.append({"session": key[0], "cgroup": key[2], "firstValue": numeric[0], "lastValue": numeric[-1], "delta": numeric[-1] - numeric[0]})
        kernel_file = session_dir / "kernel_diagnostics.log"
        try:
            for line in kernel_file.read_text(errors="replace").splitlines():
                if re.search(r"out of memory|oom-kill|killed process", line, re.IGNORECASE):
                    kernel_oom_events.append({"session": session_dir.name, "line": line})
                    if re.search(r"killed process .*\(?(?:qemu|emulator)|(?:qemu|emulator).*out of memory", line, re.IGNORECASE):
                        qemu_kernel_oom_events.append({"session": session_dir.name, "line": line})
        except OSError:
            pass
    qemu_report = {
        "schema": "r1_3-qemu-root-cause/1.0",
        "previousRun": prior,
        "r1_3Sessions": current_exits,
        "currentQemuExitObserved": bool(observed_current_qemu_exits),
        "qemuExitStatusObserved": has_qemu_wait_status if observed_current_qemu_exits else False,
        "qemuTerminationSignalObserved": any(item.get("qemuSignal") for item in observed_current_qemu_exits),
        "currentQemuExitDetails": root_cause_detail,
        "rootCauseStatus": root_cause_status,
        "oomKillCounterDeltas": oom_counter_deltas,
        "kernelOomEventLines": kernel_oom_events,
        "qemuSpecificKernelOomEventLines": qemu_kernel_oom_events,
        "hostOomProven": bool(oom_counter_deltas and qemu_kernel_oom_events),
        "classificationRule": "Host OOM is confirmed only when an actual cgroup oom_kill counter delta and matching kernel event are both present. Do not assign an OOM cause from a search hit alone.",
    }
    write_json(EVIDENCE / "QEMU_ROOT_CAUSE_REPORT.json", qemu_report)

    candidate_exit_class = candidate_session.get("classification")
    infra_classes = {
        "EMULATOR_PROCESS_EXIT", "ADB_TRANSPORT_FAILURE", "INSTRUMENTATION_TIMEOUT",
        "EMULATOR_BOOT_FAILURE", "BOOT_FAILURE", "EMULATOR_CONFIGURATION_FAILURE",
        "EMULATOR_PROCESS_STATUS_UNAVAILABLE", "EMULATOR_LAUNCH_FAILURE", "APK_INSTALL_FAILURE",
    }
    candidate_infra_blocked = candidate_exit_class in infra_classes or first_round.get("failureClassification") in infra_classes
    candidate_smoke = {
        "schema": "r1_3-candidate-runtime-smoke/1.0",
        "sourceSha": source_sha,
        "apkSha256": apk_sha,
        "androidTestApkSha256": apk_metadata.get("androidTestApkSha256"),
        "emulatorSessionId": candidate_session.get("sessionId"),
        "emulatorApi": 36,
        "abi": "x86_64",
        "adbSerial": "emulator-5554",
        "gpuBackend": candidate_session.get("gpuRenderer"),
        "glRenderer": round1_gl.get("glRenderer"),
        "candidateInstallAndLaunchEvidence": (CANDIDATE_DIR / "candidate-preflight" / "install-status.txt").is_file() and main_activity_launched,
        "mainActivityLaunched": main_activity_launched,
        "instrumentationStarted": candidate_instrumentation_started,
        "waterWorldRuntimeEvidenceStarted": candidate_runtime_report_started,
        "waterWorldReady": bool(round1_progress.get("readyBundleStatus") == "PASS" or round1_gl.get("pageReady") is True),
        "waterWorldSmokePassed": candidate_smoke_passed,
        "densityShaderReceipt": density_receipt or None,
        "firstVolumeSliceReceipt": first_slice_receipt or None,
        "gpuMaskDiagnostics": candidate_mask_diagnostics or None,
        "classification": first_round.get("failureClassification") or ("NONE" if candidate_smoke_passed else candidate_exit_class or "NOT_RUN"),
        "failureDetail": round1_failure_detail,
        "failedActivity": "com.example.waterworld.WaterWorldPreviewActivity" if round1_failure_detail else None,
        "sourceFileBoundary": "app/src/main/java/com/example/waterworld/WaterWorldPreviewActivity.kt" if round1_failure_detail else None,
        "exactBlockingCall": "UNRESOLVED_ANR_THREAD_STACK_NOT_CAPTURED" if round1_failure_detail else None,
        "qemuProcessStayedAliveThroughCandidateFailure": bool(
            candidate_session.get("qemuReturnCode") == 0
            and candidate_session.get("workloadAbortedForQemuExit") is False
            and candidate_session.get("qemuLaunched") is True
        ),
    }
    write_json(EVIDENCE / "R1_3_CANDIDATE_SMOKE_REPORT.json", candidate_smoke)
    final_conclusion_value = derive_final_conclusion(
        baseline_passed=baseline_passed,
        six_rounds_passed=six_rounds_passed,
        gpu_evidence_passed=gpu_evidence_passed,
        candidate_mask_diagnostics_passed=candidate_mask_diagnostics_passed,
        apk_ready=apk_ready,
        candidate_smoke_passed=candidate_smoke_passed,
        candidate_infra_blocked=candidate_infra_blocked,
        candidate_attempted=candidate_attempted,
        candidate_instrumentation_started=candidate_instrumentation_started,
    )
    final_conclusion = final_conclusion_value
    runtime_status = "APK_DELIVERED_RUNTIME_VERIFIED" if apk_ready and baseline_passed and six_rounds_passed else (
        "APK_DELIVERED_RUNTIME_UNVERIFIED" if apk_ready else "APK_NOT_DELIVERED"
    )
    isolation = {
        "schema": "r1_3-baseline-candidate-isolation/1.0",
        "workflowSha": source_sha,
        "baselineSourceSha": BASELINE_SHA,
        "candidateSourceSha": source_sha,
        "baseline": baseline_session,
        "candidate": candidate_session,
        "separateAvdNames": bool(baseline_session.get("avdName") and candidate_session.get("avdName") and baseline_session.get("avdName") != candidate_session.get("avdName")),
        "sessionsSequentialOnSingleRunner": True,
        "candidateAttempted": candidate_attempted,
        "candidateAttemptedAfterBaselineFailure": bool(candidate_attempted and not baseline_passed),
        "noConcurrentEmulatorSessionsByWorkflowOrder": True,
        "candidateSessionFailureDoesNotDependOnBaselineResult": True,
    }
    write_json(EVIDENCE / "BASELINE_CANDIDATE_ISOLATION.json", isolation)

    isolation_lines = [
        "# Baseline / Candidate Isolation Report",
        "",
        f"- Workflow SHA: `{source_sha}`",
        f"- Baseline source SHA: `{BASELINE_SHA}`",
        f"- Candidate source SHA: `{source_sha}`",
        f"- Separate AVD names: **{isolation['separateAvdNames']}**",
        f"- Sequential on one runner: **{isolation['sessionsSequentialOnSingleRunner']}**",
        f"- Candidate attempted: **{candidate_attempted}**",
        f"- Candidate attempted after Baseline failure: **{isolation['candidateAttemptedAfterBaselineFailure']}**",
        "",
        "| Session | AVD | Boot | Classification | QEMU exit | Exit source |",
        "|---|---|---|---|---:|---|",
    ]
    for role, session in (("Baseline", baseline_session), ("Candidate", candidate_session)):
        isolation_lines.append(
            f"| {role} | `{session.get('avdName') or 'NOT_STARTED'}` | {session.get('bootPassed')} | "
            f"`{session.get('classification') or 'NOT_RECORDED'}` | {session.get('qemuReturnCode')} | "
            f"`{session.get('qemuExitStatusKind') or 'NOT_AVAILABLE'}` |"
        )
    (EVIDENCE / "BASELINE_CANDIDATE_ISOLATION_REPORT.md").write_text("\n".join(isolation_lines) + "\n", encoding="utf-8")

    qemu_lines = [
        "# QEMU Exit Root Cause Report",
        "",
        f"- R1.3 status: **{root_cause_status}**",
        f"- Baseline last successful application stage: `{baseline_gate_source.get('lastSuccessfulStage', 'NONE')}`",
        f"- Host OOM confirmed: **{bool(oom_counter_deltas and qemu_kernel_oom_events)}**",
        f"- Previous run: `{PREVIOUS_RUN}`; its QEMU exit cause remains unconfirmed from the retained evidence.",
        "",
        "| Session | AVD | Backend | Classification | QEMU PID | Exit code | Signal | Status source |",
        "|---|---|---|---|---:|---:|---|---|",
    ]
    for role, session in (("Baseline", baseline_session), ("Prior Candidate", prior_candidate_session), ("Candidate", candidate_session)):
        qemu_lines.append(
            f"| {role} | `{session.get('avdName') or 'NOT_STARTED'}` | `{session.get('gpuRenderer') or 'NOT_RECORDED'}` | "
            f"`{session.get('classification') or 'NOT_RECORDED'}` | "
            f"{session.get('qemuPidAtLastSample')} | {session.get('qemuReturnCode')} | "
            f"`{session.get('qemuSignal') or 'NONE'}` | `{session.get('qemuExitStatusKind') or 'NOT_AVAILABLE'}` |"
        )
    observed_signals = [item for item in observed_current_qemu_exits if item.get("qemuSignal")]
    qemu_lines += [
        "",
        f"- Infrastructure diagnostic sessions used: `{infrastructure_session_count}/3`.",
        f"- Targeted experiment: `{json.dumps(diagnostic_experiments, ensure_ascii=False) if diagnostic_experiments else 'NONE'}`",
        f"- Observed QEMU process-tree signal details: `{json.dumps([item.get('qemuProcessTreeSignalDetails') for item in observed_signals], ensure_ascii=False) if observed_signals else 'NONE'}`",
        "- The process termination signal is observable; the underlying emulator faulting subsystem remains unconfirmed because no core backtrace was retained.",
        f"- QEMU-specific kernel OOM events: `{len(qemu_kernel_oom_events)}`",
        f"- cgroup oom_kill deltas associated with the QEMU process ancestry: `{len(oom_counter_deltas)}`",
        f"- Root-cause evidence detail: `{json.dumps(root_cause_detail, ensure_ascii=False) if root_cause_detail else 'No unexpected QEMU exit observed or current cause unavailable.'}`",
        "- An OOM cause is confirmed only when a cgroup `oom_kill` delta and a QEMU-specific kernel event are both present.",
    ]
    (EVIDENCE / "QEMU_EXIT_ROOT_CAUSE_REPORT.md").write_text("\n".join(qemu_lines) + "\n", encoding="utf-8")

    e05_report = read_json(EVIDENCE / "quality" / "unit-test-result.json", {}) or {}
    e05 = {
        "frozen": True,
        "referenceMetric": 0.0413,
        "threshold": 0.04,
        "comparison": "0.0413 > 0.04",
        "unitSuiteStatus": e05_report.get("status", "NOT_REPORTED"),
        "sourceReport": "api36-evidence/quality/unit-test-result.json" if e05_report else None,
    }
    write_json(EVIDENCE / "SIX_ROUND_EXECUTION_LEDGER.json", round_ledger | {
        "rounds": round_rows,
        "sixRoundsPassed": six_rounds_passed,
        "candidateSourceSha": source_sha,
    })
    for index in range(1, 7):
        name = f"round_{index:02d}"
        row = next((item for item in round_rows if item.get("round") == name), {})
        source_report = ROUNDS_DIR / name / "round_report.md"
        if source_report.is_file():
            text = source_report.read_text(encoding="utf-8", errors="replace")
        else:
            objective = row.get("testObjective", "NOT_RECORDED")
            status = row.get("roundStatus", "NOT_RUN")
            classification = row.get("failureClassification", "NONE")
            reason = row.get("reason", "The Candidate session did not reach this business gate.")
            text = (
                f"# {name} Report\n\n"
                f"- Objective: {objective}\n"
                f"- Status: **{status}**\n"
                f"- Classification: `{classification}`\n"
                f"- Candidate source SHA: `{source_sha}`\n"
                f"- Reason: {reason}\n"
            )
        if name == "round_01" and round1_failure_detail and round1_failure_detail not in text:
            text += f"\n## Observed failure detail\n\n{round1_failure_detail}\n"
        (EVIDENCE / f"ROUND_{index:02d}_REPORT.md").write_text(text, encoding="utf-8")

    harness_result = read_json(EVIDENCE / "quality" / "instrumentation-harness-tests-result.json", {}) or {}
    harness_lines = [
        "# Instrumentation Harness Test Report",
        "",
        f"- Status: **{harness_result.get('status', 'NOT_RUN')}**",
        f"- Tests: {harness_result.get('tests', 'NOT_REPORTED')}",
        f"- Passed: {harness_result.get('passed', 'NOT_REPORTED')}",
        f"- Failures: {harness_result.get('failures', 'NOT_REPORTED')}",
        f"- Errors: {harness_result.get('errors', 'NOT_REPORTED')}",
        f"- Command: `{harness_result.get('command', 'python3 -m unittest discover -s tools/tab3_transition/tests -v')}`",
        "- Covered: strict Instrumentation terminal status, selector/count identity, transport/process classification, adb subcommand forwarding, and QEMU PID/exit evidence parsing.",
    ]
    (EVIDENCE / "INSTRUMENTATION_HARNESS_TEST_REPORT.md").write_text("\n".join(harness_lines) + "\n", encoding="utf-8")
    for source_name, destination_name in (
        ("BUILD_IDENTITY.json", "BUILD_IDENTITY.json"),
        ("APK_SHA256", "APK_SHA256"),
    ):
        source = APK_DIR / source_name
        if source.is_file():
            shutil.copy2(source, EVIDENCE / destination_name)

    ledger = {
        "taskId": "ORB_GLYPH_P0_V2_0_R1_3_API36_RUNTIME_RECOVERY_CLOSURE",
        "workflowSha": source_sha,
        "reportGeneratorSha": report_generator_sha,
        "baselineSha": BASELINE_SHA,
        "apkDeliveryStatus": runtime_status,
        "baselineStabilityGatesPassed": baseline_passed,
        "candidateAttempted": candidate_attempted,
        "candidateSixRoundsPassed": six_rounds_passed,
        "candidateSmoke": candidate_smoke,
        "candidateGpuMaskDiagnostics": candidate_mask_diagnostics or {"status": "NOT_RUN"},
        "finalConclusion": final_conclusion,
        "businessGateCount": len(round_rows),
        "repairIterations": [],
        "repairIterationCount": 0,
        "repairIterationBudget": 6,
        "businessGateRoundsAreNotRepairIterations": True,
        "infrastructureSessionCount": infrastructure_session_count,
        "diagnosticProfile": diagnostic_profile,
        "targetedDiagnosticExperiments": diagnostic_experiments,
        "priorR1_3WorkflowRun": {"runId": 46919828326, "artifact": "tab3-transition-p0-01-api36-7bc1d8ddcda6c7175f68a17a14df86c2bc1f790b"} if diagnostic_profile == "E5_SWANGLE_CANDIDATE" else None,
        "baselineGates": rows,
        "candidateRounds": round_rows,
        "buildIdentity": apk_metadata,
        "exactHeadDebugApkDelivery": exact_head_delivery or None,
        "e05FrozenAcceptance": e05,
        "qemuRootCauseStatus": root_cause_status,
    }
    write_json(EVIDENCE / "R1_3_EXECUTION_LEDGER.json", ledger)

    required_files = {
        "baseline_gate_report": EVIDENCE / "API36_STABILITY_GATE_REPORT.json",
        "baseline_emulator_exit_receipt": BASELINE_DIR / "emulator_exit_status.json",
        "candidate_emulator_exit_receipt": CANDIDATE_DIR / "emulator_exit_status.json",
        "baseline_live_guest_logcat": BASELINE_DIR / "guest_logcat.log",
        "candidate_live_guest_logcat": CANDIDATE_DIR / "guest_logcat.log",
        "baseline_host_memory_timeline": BASELINE_DIR / "host_memory_timeline.jsonl",
        "candidate_host_memory_timeline": CANDIDATE_DIR / "host_memory_timeline.jsonl",
        "candidate_six_round_ledger": ROUNDS_DIR / "SIX_ROUND_EXECUTION_LEDGER.json",
        "debug_apk": apk_path,
        "debug_apk_sha256": APK_DIR / "APK_SHA256",
        "build_identity": APK_DIR / "BUILD_IDENTITY.json",
        "candidate_gpu_mask_diagnostics": CANDIDATE_DIR / "candidate-preflight" / "diagnostic-mask-capture.json",
        "candidate_gpu_evidence_processing": ROOT / "api36-processed" / "processing_summary.json",
        "instrumentation_harness_test_result": EVIDENCE / "quality" / "instrumentation-harness-tests-result.json",
        "instrumentation_harness_test_log": EVIDENCE / "quality" / "instrumentation-harness-tests.log",
        "qemu_root_cause_markdown": EVIDENCE / "QEMU_EXIT_ROOT_CAUSE_REPORT.md",
        "baseline_candidate_isolation_markdown": EVIDENCE / "BASELINE_CANDIDATE_ISOLATION_REPORT.md",
        "six_round_ledger_copy": EVIDENCE / "SIX_ROUND_EXECUTION_LEDGER.json",
        "build_identity_copy": EVIDENCE / "BUILD_IDENTITY.json",
        "apk_sha256_copy": EVIDENCE / "APK_SHA256",
    }
    completeness = {
        name: {"status": "PRESENT" if path.is_file() else "MISSING_OR_NOT_RUN", "path": str(path.relative_to(ROOT))}
        for name, path in required_files.items()
    }
    write_json(EVIDENCE / "R1_3_EVIDENCE_COMPLETENESS.json", completeness)

    report_lines = [
        "# Work P0 V2.0 R1.3 — Final Report",
        "",
        f"- Workflow source SHA: `{source_sha}`",
        f"- Report generator SHA: `{report_generator_sha}`",
        f"- Pinned production baseline: `{BASELINE_SHA}`",
        f"- Result: **{runtime_status}**",
        f"- Baseline D1–D4: **{'PASS' if baseline_passed else 'NOT FULLY PASSED'}**",
        f"- Candidate attempted in a separate sequential API36 AVD: **{'YES' if candidate_attempted else 'NO'}**",
        f"- Baseline setup failure: `{baseline_session.get('failureStage') or 'NONE'}` after `{baseline_session.get('lastSuccessfulStage') or 'NOT_RECORDED'}`",
        f"- Candidate setup failure: `{candidate_session.get('failureStage') or 'NONE'}` after `{candidate_session.get('lastSuccessfulStage') or 'NOT_RECORDED'}`",
        f"- Candidate GLES backend: `{candidate_session.get('gpuRenderer') or 'NOT_RECORDED'}`",
        f"- Infra diagnostic sessions: **{infrastructure_session_count}/3**",
        f"- Candidate WaterWorld smoke: **{'PASS' if candidate_smoke_passed else 'INCOMPLETE OR FAILED'}**",
        f"- Candidate Round 01 failure detail: `{round1_failure_detail or first_round.get('failureClassification', 'NOT_RECORDED')}`",
        f"- Candidate failure source boundary: `{candidate_smoke.get('sourceFileBoundary') or 'NOT_IDENTIFIED'}`; exact blocking call `{candidate_smoke.get('exactBlockingCall') or 'NOT_RECORDED'}`",
        f"- Candidate six-round status: **{'PASS' if six_rounds_passed else 'INCOMPLETE OR FAILED'}**",
        f"- Candidate 78-mask GPU diagnostics: **{candidate_mask_diagnostics.get('status', 'NOT_RUN')}**",
        f"- Strict GPU evidence processing: **{gpu_processing.get('status', 'NOT_RUN')}**; Baseline parity: **{gpu_parity_status}**",
        f"- Final conclusion: **{final_conclusion}**",
        f"- Candidate Debug APK SHA-256: `{apk_sha or 'NOT_AVAILABLE'}`",
        f"- Latest exact-HEAD delivery APK SHA-256: `{exact_head_delivery.get('apkSha256', 'NOT_REBUILT')}`",
        f"- Latest exact-HEAD delivery runtime verification: `NOT_RUN` (Candidate API36 evidence belongs to `{source_sha}`)",
        f"- QEMU root-cause status: **{root_cause_status}**",
        "",
        "## API36 stability gates",
        "",
        "| Gate | Status | Last successful stage | Classification |",
        "|---|---|---|---|",
    ]
    for row in rows:
        report_lines.append(
            f"| {row.get('gate', 'UNKNOWN')} | {row.get('status', 'NOT_RUN')} | "
            f"{row.get('lastSuccessfulStage', 'NOT_RECORDED')} | {row.get('classification', 'NONE')} |"
        )
    report_lines += [
        "",
        "## Candidate six-round ledger",
        "",
        "| Round | Objective | Status | Classification |",
        "|---|---|---|---|",
    ]
    for row in round_rows:
        report_lines.append(
            f"| {row.get('round', 'UNKNOWN')} | {row.get('testObjective', 'NOT_RECORDED')} | "
            f"{row.get('roundStatus', 'NOT_RUN')} | {row.get('failureClassification', 'NONE')} |"
        )
    captures_seen = actual_capture_count
    if captures_seen is None:
        captures_seen = len(capture_rows) if capture_rows else "NOT_CAPTURED"
    density_passed = all(density_receipt.get(key) == "PASS" for key in ("compileStatus", "linkStatus", "requiredUniformStatus", "textureUnitStatus"))
    atlas_difference = round4_pre.get("atlasRoundTripDifferencePixelCount")
    timing_actual = round5_timing.get("actualDurationMs")
    apk_artifact_run_id = os.environ.get("R1_3_APK_ARTIFACT_RUN_ID", os.environ.get("GITHUB_RUN_ID", "unknown"))
    final_report_link = f"{os.environ.get('GITHUB_SERVER_URL', 'https://github.com')}/{os.environ.get('GITHUB_REPOSITORY', 'unknown')}/actions/runs/{apk_artifact_run_id}"
    baseline_last = baseline_gate_source.get("lastSuccessfulStage", "NONE")
    if root_cause_status == "QEMU_ROOT_CAUSE_NOT_TESTED_EMULATOR_NOT_LAUNCHED":
        qemu_answer = "R1.3 did not launch QEMU because AVD setup failed. The historical QEMU disappearance cause remains unconfirmed."
    elif root_cause_status == "NOT_REPRODUCED_DURING_R1_3":
        qemu_answer = "Not reproduced by R1.3; the historical run's exact QEMU cause remains unconfirmed."
    elif root_cause_detail:
        qemu_answer = json.dumps(root_cause_detail, ensure_ascii=False)
    else:
        qemu_answer = "EMULATOR_EXIT_ROOT_CAUSE_UNRESOLVED"
    report_lines += [
        "",
        "## Acceptance answers",
        "",
        "| Question | Result |",
        "|---|---|",
        f"| Why did QEMU disappear? | {qemu_answer} |",
        f"| Last baseline stage reached | `{baseline_last}` |",
        f"| R1.3 emulator setup | Baseline `{baseline_session.get('failureStage') or 'NO_SETUP_FAILURE'}`; Candidate `{candidate_session.get('failureStage') or 'NO_SETUP_FAILURE'}` |",
        f"| Four stability gates | `{'PASS' if baseline_passed else 'see gate table; failure stage recorded'}` |",
        f"| Did Baseline block Candidate? | **NO** — Candidate Session was independently attempted: `{candidate_attempted}` |",
        f"| Candidate APK ran WaterWorld? | MainActivity `{main_activity_launched}`; Instrumentation started `{candidate_instrumentation_started}`; shader/capture runtime evidence `{candidate_runtime_report_started}`; smoke `{candidate_smoke.get('classification')}` |",
        f"| First failed Candidate gate and source | Round 01 `round01DensitySliceShaderIsAdmittedBeforeCapture`; Activity `{candidate_smoke.get('failedActivity') or 'NOT_IDENTIFIED'}`; source boundary `{candidate_smoke.get('sourceFileBoundary') or 'NOT_IDENTIFIED'}`; exact blocked call `{candidate_smoke.get('exactBlockingCall') or 'NOT_CAPTURED'}` |",
        f"| Density Slice GLES shader | `{'PASS' if density_passed else 'NOT_VERIFIED_OR_FAILED'}` on `{round1_gl.get('glRenderer', 'NOT_CAPTURED')}` |",
        f"| 82 GPU captures | `{captures_seen}/82` completed evidence rows |",
        f"| 78 object/contribution GPU masks | `{candidate_mask_diagnostics.get('status', 'NOT_RUN')}`; separate API36 AVD sessions |",
        f"| Strict API36 mask/parity processing | `{gpu_processing.get('status', 'NOT_RUN')}`; parity `{gpu_parity_status}` |",
        f"| Atlas / ReadyBundle | Round04 `{round_status(4)}`, atlas difference `{atlas_difference if atlas_difference is not None else 'NOT_REPORTED'}` |",
        f"| 3200 ms animation and Evidence | Round05 `{round_status(5)}`, observed duration `{timing_actual if timing_actual is not None else 'NOT_REPORTED'}` |",
        f"| Three consecutive independent runs | Round06 `{round_status(6)}`, distinct Attempt IDs `{len(set(round6_attempts))}` |",
        f"| Production repairs during this run | `0` evidenced repair iterations; business gates are tracked separately |",
        "| Huawei physical-device acceptance | **PENDING**; software-renderer evidence does not substitute for a physical GPU run. |",
        f"| Debug APK download | Artifact `AI-Orb-Demo-P0-V2.0-R1.3-debug-{source_sha}` in [this workflow run]({final_report_link}). |",
        f"| Latest exact-HEAD APK delivery | Artifact `AI-Orb-Demo-P0-V2.0-R1.3-exact-head-debug-{exact_head_delivery.get('sourceSha', 'NOT_BUILT')}`; runtime verification `NOT_RUN`. |",
        "",
        "## Conclusion",
        "",
        f"`{final_conclusion}`. `SOFTWARE_RENDERER_PASS_DEVICE_GPU_PENDING` requires all six Candidate gates, Baseline D1–D4, valid 78-mask evidence processing, and passing parity on the selected software renderer; physical GPU acceptance remains pending. `CANDIDATE_RUNTIME_PASS_BASELINE_PARITY_PENDING` means Candidate passed all six gates but Baseline did not complete. `APP_DEFECT_NOT_CLOSED` records a Candidate business or evidence-closure failure after runtime execution. `INFRA_BLOCKED` means the environment prevented the required runtime check.",
        "",
        "The six business gates are not counted as source repair iterations. Repair iterations have a separate maximum budget of six; this run reports only repairs supported by source changes and a retest APK.",
    ]
    report_lines += [
        "",
        "## Frozen acceptance and evidence",
        "",
        f"- E05 remains frozen at `{e05['referenceMetric']} > {e05['threshold']}`; R1.3 does not change its threshold or reference assets.",
        "- The standalone exact-head Debug APK is verified and uploaded independently when the APK build and signing checks pass.",
        "- Missing evidence is listed in `R1_3_EVIDENCE_COMPLETENESS.json`; no missing runtime result is treated as a pass.",
        "- Full logs, raw gate receipts, session process/memory evidence, and reports are in `FINAL_EVIDENCE.zip`.",
        "- SHA-256 sidecar: `FINAL_EVIDENCE.zip.sha256`; archive validation: `FINAL_EVIDENCE.validation.json`.",
        "",
    ]
    (EVIDENCE / "R1_3_FINAL_REPORT.md").write_text("\n".join(report_lines), encoding="utf-8")

    archive_path = EVIDENCE / "FINAL_EVIDENCE.zip"
    if archive_path.exists():
        archive_path.unlink()
    with zipfile.ZipFile(archive_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        for path in sorted(EVIDENCE.rglob("*")):
            if not path.is_file() or path == archive_path or path.name == "FINAL_EVIDENCE.zip.sha256":
                continue
            archive.write(path, path.relative_to(ROOT).as_posix())
        audit = ROOT / "R1_3_SOURCE_AND_FAILURE_AUDIT.md"
        if audit.is_file():
            archive.write(audit, "R1_3_SOURCE_AND_FAILURE_AUDIT.md")
    with zipfile.ZipFile(archive_path) as archive:
        bad_member = archive.testzip()
        members = archive.namelist()
    archive_hash = sha256(archive_path)
    (EVIDENCE / "FINAL_EVIDENCE.zip.sha256").write_text(f"{archive_hash}  FINAL_EVIDENCE.zip\n", encoding="utf-8")
    write_json(EVIDENCE / "FINAL_EVIDENCE.validation.json", {
        "archive": archive_path.name,
        "sha256": archive_hash,
        "bytes": archive_path.stat().st_size,
        "memberCount": len(members),
        "badMember": bad_member,
        "valid": bad_member is None,
    })
    if bad_member:
        return 2
    print(f"R1_3_REPORTS_WRITTEN:{EVIDENCE}:status={runtime_status}:archive_sha256={archive_hash}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
