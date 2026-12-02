#!/usr/bin/env python3
"""Render the requested R1.2 handoff reports from hosted-run evidence only."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import zipfile


ROOT = Path.cwd()
EVIDENCE = ROOT / "api36-evidence"
ROUNDS = EVIDENCE / "current"
PROCESSED = ROOT / "api36-processed"
PACKAGE = ROOT / "api36-final-package"
TASK_ID = "ORB_GLYPH_P0_V2_0_R1_2_GLES_API36_SIX_ROUND_CLOSURE"
APK_NAME = "AI-Orb-Demo-P0-V2.0-R1.2-debug.apk"

ROUND_FILES = [
    "ROUND_01_SHADER_ROOT_CAUSE.md",
    "ROUND_02_SHADER_ADMISSION.md",
    "ROUND_03_GPU_CAPTURE.md",
    "ROUND_04_READY_BUNDLE.md",
    "ROUND_05_ANIMATION_EVIDENCE.md",
    "ROUND_06_STABILITY_FINAL.md",
]
ROUND_TITLES = [
    "Density Slice 根因与首个 Volume Slice",
    "全生产 Shader Compile/Link 准入",
    "50 + 32 项 GPU Capture 与 Z31",
    "Atlas GPU Upload、ReadyBundle 与点击启动",
    "3200ms 动画及完整/部分 Evidence",
    "生命周期、连续三次运行、视口与内存",
]


def read_json(path: Path, fallback=None):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return fallback


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def round_row(index: int, ledger: dict) -> dict:
    wanted = f"round_{index:02d}"
    for row in ledger.get("rounds", []):
        if row.get("round") == wanted:
            return row
    return {"round": wanted, "roundStatus": "NOT_RUN", "reason": "No round metadata was produced."}


def details_for(index: int, directory: Path, row: dict) -> list[str]:
    lines: list[str] = []
    prewarm = read_json(directory / "prewarm_runtime_manifest.json", {})
    shader = read_json(directory / "shader_compile_report.json", {})
    capture = read_json(directory / "transition_mask_evidence_manifest.json", {})
    memory = None
    for candidate in directory.rglob("round06_memory_gate.json"):
        memory = read_json(candidate)
        if memory:
            break
    if index == 1:
        density = next((item for item in shader.get("programs", []) if item.get("programLabel") == "OrbFluidVolumeDensitySliceDiagnostic"), {})
        lines += [
            f"- Density Slice Compile / Link / Uniform / Sampler / GL: `{density.get('compileStatus', 'NOT_CAPTURED')}` / `{density.get('linkStatus', 'NOT_CAPTURED')}` / `{density.get('requiredUniformStatus', 'NOT_CAPTURED')}` / `{density.get('textureUnitStatus', 'NOT_CAPTURED')}` / `{density.get('glErrorStatus', 'NOT_CAPTURED')}`.",
            f"- Prewarm state and captures: `{prewarm.get('state', 'NOT_CAPTURED')}` / `{prewarm.get('captureCount', 'NOT_CAPTURED')}`.",
        ]
    elif index == 2:
        lines += [
            f"- Required programs expected / built / ready: `{shader.get('expectedProgramCount', 'NOT_CAPTURED')}` / `{shader.get('programCount', 'NOT_CAPTURED')}` / `{shader.get('readyProgramCount', 'NOT_CAPTURED')}`.",
            f"- Runtime GL vendor / renderer / version: `{prewarm.get('glVendor', 'NOT_CAPTURED')}` / `{prewarm.get('glRenderer', 'NOT_CAPTURED')}` / `{next((p.get('glVersion') for p in shader.get('programs', []) if p.get('glVersion')), 'NOT_CAPTURED')}`.",
        ]
    elif index == 3:
        lines += [
            f"- Capture evidence status: `{capture.get('status', 'NOT_CAPTURED')}`; expected / complete / failed: `{capture.get('expectedCaptureCount', 'NOT_CAPTURED')}` / `{capture.get('completedCaptureCount', 'NOT_CAPTURED')}` / `{capture.get('failedCaptureCount', 'NOT_CAPTURED')}`.",
            f"- Prewarm non-volume / volume slices: `{prewarm.get('completedNonVolumeGpuMaskCaptureCount', 'NOT_CAPTURED')}` / `{prewarm.get('completedCoreVolumeGpuSliceCaptureCount', 'NOT_CAPTURED')}`; atlas diff: `{prewarm.get('atlasRoundTripDifferencePixelCount', 'NOT_CAPTURED')}`.",
        ]
    elif index == 4:
        lines += [
            f"- ReadyBundle gate: `{prewarm.get('state', 'NOT_CAPTURED')}`; prewarm identity: `{prewarm.get('prewarmIdentity', 'NOT_CAPTURED')}`; atlas upload: `{prewarm.get('atlasGpuUpload', 'NOT_CAPTURED')}`.",
            f"- Counts: bindings `{prewarm.get('drawBindingCount', 'NOT_CAPTURED')}`, dissolve objects `{prewarm.get('independentDissolveObjectCount', 'NOT_CAPTURED')}`, resident segments `{prewarm.get('residentSegmentCount', 'NOT_CAPTURED')}`.",
            "- Click-to-RUNNING and ReadyBundle validity are asserted in the round's instrumentation test and JUnit XML.",
        ]
    elif index == 5:
        animation = read_json(directory / "animation_timing_report.json", {})
        lines += [
            f"- Animation duration / contract: `{animation.get('actualDurationMs', 'NOT_CAPTURED')}` / `{animation.get('durationContractPassed', 'NOT_CAPTURED')}`.",
            "- Full and injected-failure Partial Evidence contents are checked by the round's instrumentation test; screen recording and screenshots are retained with the round evidence.",
        ]
    elif index == 6:
        lines += [
            f"- Round 6 memory evidence: `{json.dumps(memory, ensure_ascii=False, sort_keys=True) if memory else 'NOT_CAPTURED'}`.",
            "- Three independent COMPLETE Attempt IDs, 82 masks and 3200ms timing are asserted by the Round 6 instrumentation test; lifecycle recreation and 360×640 / 390×844 / 430×932 screenshots are retained in app runtime files.",
        ]
    return lines


def main() -> None:
    PACKAGE.mkdir(parents=True, exist_ok=True)
    (PACKAGE / "R1_2_SOURCE_AUDIT.md").write_text((ROOT / "R1_2_SOURCE_AUDIT.md").read_text(encoding="utf-8"), encoding="utf-8")
    (PACKAGE / "R1_2_SHADER_AUDIT.md").write_text((ROOT / "R1_2_SHADER_AUDIT.md").read_text(encoding="utf-8"), encoding="utf-8")
    ledger = read_json(ROUNDS / "SIX_ROUND_EXECUTION_LEDGER.json", {
        "taskId": TASK_ID,
        "sourceSha": os.environ.get("GITHUB_SHA"),
        "rounds": [],
        "sixRoundsPassed": False,
    })
    (PACKAGE / "SIX_ROUND_EXECUTION_LEDGER.json").write_text(json.dumps(ledger, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    statuses = []
    for index, filename in enumerate(ROUND_FILES, 1):
        row = round_row(index, ledger)
        directory = ROUNDS / f"round_{index:02d}"
        metadata_exists = (directory / "round-metadata.json").is_file()
        status = row.get("roundStatus", "NOT_RUN")
        statuses.append(status)
        lines = [
            f"# Round {index:02d} — {ROUND_TITLES[index - 1]}",
            "",
            f"- Task: `{TASK_ID}`",
            f"- Base SHA: `{row.get('baseCommitSha', 'NOT_RECORDED')}`",
            f"- Candidate source SHA: `{row.get('candidateSourceSha', ledger.get('sourceSha', 'NOT_RECORDED'))}`",
            f"- APK SHA-256: `{row.get('apkSha256') or 'NOT_BUILT'}`",
            f"- Emulator: API `{row.get('emulatorApi', 'NOT_RECORDED')}`, ABI `{row.get('emulatorAbi', 'NOT_RECORDED')}`, version `{row.get('emulatorVersion', 'NOT_RECORDED')}`",
            f"- GLES renderer: `{row.get('glRenderer') or 'NOT_CAPTURED'}`",
            f"- Objective: {row.get('testObjective', ROUND_TITLES[index - 1])}",
            f"- Status: **{status}**; classification `{row.get('failureClassification', 'NOT_CLASSIFIED')}`",
            f"- Instrumentation totals: {row.get('testsExecuted', 'NOT_RECORDED')} executed, {row.get('testsPassed', 'NOT_RECORDED')} passed, {row.get('testsFailed', 'NOT_RECORDED')} failed.",
            "",
            "## Runtime evidence",
            "",
        ]
        lines.extend(details_for(index, directory, row) if metadata_exists else ["- Round was not executed; no runtime result is inferred."])
        lines += [
            "",
            "## Failure and source-change record",
            "",
            f"- Reported failure/root cause: `{row.get('failureRootCause') or ('none observed in this passing gate' if status == 'PASS' else 'not established; inspect retained instrumentation.log, logcat_all.txt and JUnit XML')}`.",
            "- Candidate source was held at the exact Main SHA across these objective-specific gates. A failing gate stops later rounds; its evidence is retained so the source can be corrected and the six-round run repeated against a new exact Main SHA.",
            "- Per-round code mutation: none during this exact-head acceptance run. Source corrections are recorded in the source and shader audits and in the candidate commit diff.",
            "",
            "## Evidence files",
            "",
            f"- Round directory: `api36-evidence/current/round_{index:02d}/`.",
            "- Includes build/install/launch status, emulator settings, APK checksum, screenshots, process and memory diagnostics, full logcat, instrumentation logs, JUnit, app runtime reports, and per-round evidence ZIP when the round ran. The candidate APK is retained once in the final package (or inside the first failing round for reproduction), avoiding duplicate 45 MB APK copies.",
            "",
        ]
        (PACKAGE / filename).write_text("\n".join(lines), encoding="utf-8")

    passed = ledger.get("sixRoundsPassed") is True and statuses == ["PASS"] * 6
    renderer = next((row.get("glRenderer") for row in ledger.get("rounds", []) if row.get("glRenderer")), None)
    failure = read_json(EVIDENCE / "failure-classification.json", {})
    unit = read_json(EVIDENCE / "quality/unit-test-result.json", {})
    unit_status = unit.get("status", "NOT_RUN")
    infra_words = ("KVM", "SDK", "EMULATOR", "ADB", "INFRA")
    if passed and unit_status == "UNIT_TEST_FAILURE":
        grade = "APP_DEFECT_NOT_CLOSED"
    elif passed and renderer and "swiftshader" in renderer.lower():
        grade = "SOFTWARE_RENDERER_PASS_DEVICE_GPU_PENDING"
    elif passed:
        grade = "SOFTWARE_RENDERER_PASS_DEVICE_GPU_PENDING" if renderer else "INFRA_BLOCKED"
    elif any(word in str(failure.get("classification", "")).upper() for word in infra_words):
        grade = "INFRA_BLOCKED"
    elif any(status == "FAIL" for status in statuses):
        grade = "APP_DEFECT_NOT_CLOSED"
    else:
        grade = "INFRA_BLOCKED" if not any(status == "PASS" for status in statuses) else "APP_DEFECT_NOT_CLOSED"

    final_apk = next(
        (path for path in sorted(ROUNDS.glob(f"round_*/{APK_NAME}")) if path.is_file()),
        ROOT / "app/build/outputs/apk/debug/app-debug.apk",
    )
    apk_digest = sha256(final_apk) if final_apk.is_file() else None
    if final_apk.is_file():
        (PACKAGE / APK_NAME).write_bytes(final_apk.read_bytes())
        (PACKAGE / "APK_SHA256").write_text(f"{apk_digest}  {APK_NAME}\n", encoding="utf-8")
    build_identity = {
        "taskId": TASK_ID,
        "repository": os.environ.get("GITHUB_REPOSITORY"),
        "workflowRunId": os.environ.get("GITHUB_RUN_ID"),
        "workflowRunUrl": f"{os.environ.get('GITHUB_SERVER_URL', 'https://github.com')}/{os.environ.get('GITHUB_REPOSITORY', '')}/actions/runs/{os.environ.get('GITHUB_RUN_ID', '')}",
        "sourceSha": ledger.get("sourceSha"),
        "candidateApkSha256": apk_digest,
        "emulator": ledger.get("emulator"),
        "sixRoundsPassed": passed,
        "classification": grade,
    }
    (PACKAGE / "BUILD_IDENTITY.json").write_text(json.dumps(build_identity, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    run_url = build_identity["workflowRunUrl"]
    round_summary = "\n".join(f"- Round {i:02d}: **{status}** — {ROUND_TITLES[i - 1]}" for i, status in enumerate(statuses, 1))
    test_report = f"""# R1.2 Final Test Report

- Classification: **{grade}**
- Main source SHA under test: `{ledger.get('sourceSha', 'NOT_RECORDED')}`
- API36 workflow: {run_url}
- Emulator renderer: `{renderer or 'NOT_CAPTURED'}`
- Six rounds all passed: `{passed}`
- Full unit suite: `{unit.get('tests', 'NOT_RUN')}` tests; `{unit.get('passed', 'NOT_RECORDED')}` passed, `{unit.get('failures', 'NOT_RECORDED')}` failed, status `{unit_status}`.
- Frozen E05: `{json.dumps(unit.get('e05Gate'), ensure_ascii=False) if unit.get('e05Gate') else 'NOT_CAPTURED'}`. The source threshold/resource are not changed by R1.2.

{round_summary}

## Verification basis

Round status is read from per-round AndroidJUnitRunner exit codes and JUnit XML. The six instrumentation methods assert production shader admission, actual 82-item capture including all 32 Z slices, Atlas/ReadyBundle readiness, click-to-RUNNING, 3200ms animation and Evidence exports, then lifecycle, three independent completed runs, memory and viewport gates. Missing data remains NOT_CAPTURED/NOT_RUN.

The hosted `:app:testDebugUnitTest` summary is read from Gradle JUnit XML. `KNOWN_HISTORICAL_E05` means its sole failed assertion is the unchanged `0.0413 > 0.04` E05 centroid gate; any additional failure is classified separately.

SwiftShader is software GLES coverage and does not establish the Huawei CMS-AL20 GPU result.
"""
    (PACKAGE / "R1_2_FINAL_TEST_REPORT.md").write_text(test_report, encoding="utf-8")

    final_report = f"""# R1.2 Final Report

## Result

**{grade}**

- Shader precision source fix: `{'implemented; API36 compile/link evidence passed' if passed else 'implemented in candidate source; runtime acceptance not closed'}`.
- 82 real GPU captures: `{'PASS in the API36 instrumentation gates' if passed else 'NOT_ESTABLISHED'}`.
- Click-to-RUNNING: `{'asserted <= 1000ms and passed' if passed else 'NOT_ESTABLISHED'}`.
- 3200ms animation: `{'asserted and passed' if passed else 'NOT_ESTABLISHED'}`.
- Three continuous attempts: `{'asserted and passed in Round 6' if passed else 'NOT_ESTABLISHED'}`.
- Evidence ZIP integrity: `{'full and Partial ZIP assertions passed' if passed else 'NOT_ESTABLISHED'}`.
- Full unit suite: `{unit.get('passed', 'NOT_RECORDED')}/{unit.get('tests', 'NOT_RECORDED')} passed; status `{unit_status}`; E05 gate `{json.dumps(unit.get('e05Gate'), ensure_ascii=False) if unit.get('e05Gate') else 'NOT_CAPTURED'}`.
- Huawei CMS-AL20 GPU acceptance: **PENDING**; the hosted renderer is `{renderer or 'not captured'}`.

## Round outcomes

{round_summary}

## Exact-head delivery

- Source SHA: `{ledger.get('sourceSha', 'NOT_RECORDED')}`
- CI: {run_url}
- APK SHA-256: `{apk_digest or 'NOT_AVAILABLE'}`
- APK file: `{APK_NAME if apk_digest else 'NOT_AVAILABLE'}`
- Evidence archive: `FINAL_EVIDENCE.zip` is assembled from the retained hosted logs, six-round ledger, processed capture evidence and this package. Its checksum is beside the archive when generated.

The API36 workflow installs the exact candidate APK it builds. Downloaded-artifact SHA verification must match `APK_SHA256`. If any round is FAIL or NOT_RUN, this report does not classify the run as a simulator pass.
"""
    (PACKAGE / "R1_2_FINAL_REPORT.md").write_text(final_report, encoding="utf-8")

    zip_path = PACKAGE / "FINAL_EVIDENCE.zip"
    if zip_path.exists():
        zip_path.unlink()
    checksum_path = PACKAGE / "FINAL_EVIDENCE.zip.sha256"
    if checksum_path.exists():
        checksum_path.unlink()
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        for base in (EVIDENCE, PROCESSED, PACKAGE):
            if not base.exists():
                continue
            for path in sorted(p for p in base.rglob("*") if p.is_file()):
                if path == zip_path or path.name.endswith(".tmp"):
                    continue
                if path.name == APK_NAME:
                    continue  # The exact APK is delivered beside the evidence archive.
                archive.write(path, path.relative_to(ROOT).as_posix())
    checksum_path.write_text(f"{sha256(zip_path)}  FINAL_EVIDENCE.zip\n", encoding="utf-8")


if __name__ == "__main__":
    main()
