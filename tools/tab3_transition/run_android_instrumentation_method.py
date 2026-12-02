#!/usr/bin/env python3
"""Run one AndroidJUnitRunner selector directly through adb and retain JUnit XML."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET


STATUS_PREFIX = "INSTRUMENTATION_STATUS: "
STATUS_CODE_PREFIX = "INSTRUMENTATION_STATUS_CODE: "
INSTRUMENTATION_CODE_RE = re.compile(r"^INSTRUMENTATION_CODE:\s*(-?\d+)\s*$", re.MULTILINE)
INSTRUMENTATION_RESULT_RE = re.compile(r"^INSTRUMENTATION_RESULT:\s*([A-Za-z0-9_.-]+)=(.*)$", re.MULTILINE)


@dataclass
class ParsedInstrumentation:
    cases: list[dict[str, str]]
    incomplete_cases: list[dict[str, str]]
    terminal_codes: list[int]
    orphan_terminal_codes: int


def selector_name(selector: str) -> tuple[str, str]:
    class_name, separator, method = selector.partition("#")
    return class_name.rsplit(".", 1)[-1], method or "instrumentation_execution"


def parse_instrumentation(output: str) -> ParsedInstrumentation:
    cases: list[dict[str, str]] = []
    incomplete_cases: list[dict[str, str]] = []
    pending: dict[str, str] = {}
    active: dict[str, str] | None = None
    orphan_terminal_codes = 0
    for line in output.splitlines():
        if line.startswith(STATUS_PREFIX):
            key, separator, value = line[len(STATUS_PREFIX) :].partition("=")
            if separator:
                pending[key] = value
            continue
        if not line.startswith(STATUS_CODE_PREFIX):
            continue
        try:
            code = int(line[len(STATUS_CODE_PREFIX) :].strip())
        except ValueError:
            pending.clear()
            continue
        if code == 1:
            if active is not None:
                incomplete_cases.append(dict(active))
            active = dict(pending)
        elif code in (0, -1, -2, -3, -4):
            if active is None and not pending:
                orphan_terminal_codes += 1
            data = dict(active or {})
            data.update(pending)
            cases.append({
                "class": data.get("class", "unknown.InstrumentationTest"),
                "name": data.get("test", "unknown"),
                "code": str(code),
                "details": data.get("stack") or data.get("stream", ""),
            })
            active = None
        pending.clear()
    if active is not None:
        incomplete_cases.append(dict(active))
    terminal_codes = [int(value) for value in INSTRUMENTATION_CODE_RE.findall(output)]
    return ParsedInstrumentation(cases, incomplete_cases, terminal_codes, orphan_terminal_codes)


def parse_cases(output: str) -> list[dict[str, str]]:
    """Compatibility helper for callers that only need completed test status rows."""
    return parse_instrumentation(output).cases


def _selector_matches(selector: str, case: dict[str, str]) -> bool:
    selected_class, separator, selected_method = selector.partition("#")
    actual_class = case.get("class", "")
    actual_name = case.get("name", "")
    class_matches = actual_class == selected_class if "." in selected_class else actual_class.rsplit(".", 1)[-1] == selected_class
    method_matches = not separator or actual_name == selected_method
    return class_matches and method_matches


def _emulator_alive_from_receipt(receipt_path: Path | None) -> bool | None:
    if receipt_path is None or not receipt_path.is_file():
        return None
    try:
        value = json.loads(receipt_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    qemu = value.get("qemuProcess")
    if isinstance(qemu, dict) and isinstance(qemu.get("alive"), bool):
        return qemu["alive"]
    if isinstance(value.get("processAlive"), bool):
        return value["processAlive"]
    return None


def evaluate_result(
    *,
    selector: str,
    expected_tests: int,
    process_exit: int | None,
    output: str,
    emulator_alive: bool | None = None,
    preflight_ok: bool = True,
) -> dict[str, object]:
    parsed = parse_instrumentation(output)
    failed_codes = {"-1", "-2", "-3", "-4"}
    failed_cases = sum(case["code"] in failed_codes for case in parsed.cases)
    selector_mismatches = [case for case in parsed.cases if not _selector_matches(selector, case)]
    test_count_ok = len(parsed.cases) == expected_tests if expected_tests > 0 else len(parsed.cases) > 0
    terminal_ok = bool(parsed.terminal_codes and parsed.terminal_codes[-1] == -1)
    all_started_finished = not parsed.incomplete_cases and parsed.orphan_terminal_codes == 0
    passed = (
        preflight_ok
        and process_exit == 0
        and test_count_ok
        and failed_cases == 0
        and not selector_mismatches
        and all_started_finished
        and bool(terminal_ok)
    )

    if passed:
        classification = "NONE"
    elif emulator_alive is False:
        classification = "EMULATOR_PROCESS_EXIT"
    elif process_exit == 124 or "INSTRUMENTATION_TIMEOUT" in output:
        classification = "INSTRUMENTATION_TIMEOUT"
    elif not preflight_ok or re.search(r"ADB_EXECUTION_ERROR|device offline|device .*not found|connection refused", output, re.IGNORECASE):
        classification = "ADB_TRANSPORT_FAILURE"
    elif re.search(r"FATAL EXCEPTION|Fatal signal", output, re.IGNORECASE):
        classification = "APP_CRASH"
    elif re.search(r"ANR in |am_anr|Application Not Responding", output, re.IGNORECASE):
        classification = "APP_ANR"
    elif re.search(r"lmkd: Kill|lowmemorykiller.*Killing|Killing .* to free \d+ kB", output, re.IGNORECASE):
        classification = "APP_LMK"
    elif re.search(r"EVIDENCE_FAILURE|REQUIRED_EVIDENCE_MISSING|GUEST_LOG_COLLECTION_FAILURE", output, re.IGNORECASE):
        classification = "EVIDENCE_FAILURE"
    elif re.search(r"S0032|Shader compile failed|GLSL.*compile", output, re.IGNORECASE):
        classification = "SHADER_COMPILE_FAILURE"
    elif re.search(r"EGL_BAD|GL_CONTEXT_LOST|OpenGL ES context", output, re.IGNORECASE):
        classification = "GL_RUNTIME_FAILURE"
    elif not all_started_finished or not terminal_ok or not test_count_ok or selector_mismatches or failed_cases:
        classification = "INSTRUMENTATION_INCOMPLETE"
    else:
        classification = "UNKNOWN_RUNTIME_FAILURE"

    return {
        "passed": passed,
        "failureClassification": classification,
        "adbExitCode": process_exit,
        "expectedTests": expected_tests,
        "completedTests": len(parsed.cases),
        "failedTests": failed_cases,
        "incompleteTests": len(parsed.incomplete_cases),
        "orphanTerminalStatuses": parsed.orphan_terminal_codes,
        "selectorMismatches": selector_mismatches,
        "instrumentationTerminalCodes": parsed.terminal_codes,
        "instrumentationTerminalStatusValid": bool(terminal_ok),
        "emulatorProcessAliveAfterRun": emulator_alive,
    }


def junit_xml(
    cases: list[dict[str, str]],
    *,
    selector: str,
    output: str,
    process_exit: int,
    elapsed: float,
    expected_tests: int,
    terminal_ok: bool,
    incomplete_cases: list[dict[str, str]],
) -> bytes:
    if not cases:
        class_name, method_name = selector_name(selector)
        cases = [{
            "class": class_name,
            "name": method_name,
            "code": "timeout" if process_exit == 124 else "missing",
            "details": output[-12000:] or "AndroidJUnitRunner produced no test status records.",
        }]

    failures = 0
    skipped = 0
    root = ET.Element("testsuite", {
        "name": selector,
        "tests": str(len(cases)),
        "failures": "0",
        "errors": "0",
        "skipped": "0",
        "time": f"{elapsed:.3f}",
    })
    for case in cases:
        element = ET.SubElement(root, "testcase", {
            "classname": case["class"],
            "name": case["name"],
            "time": "0",
        })
        code = case["code"]
        if code == "-3":
            skipped += 1
            ET.SubElement(element, "skipped", {"message": "AndroidJUnitRunner ignored this test"})
            failures += 1
            failure = ET.SubElement(element, "failure", {
                "type": "AndroidInstrumentationSkipped",
                "message": "Required runtime acceptance test was skipped",
            })
            failure.text = case["details"]
        elif code in ("-1", "-2", "-4", "timeout", "missing"):
            failures += 1
            failure = ET.SubElement(element, "failure", {
                "type": "AndroidInstrumentationFailure",
                "message": f"Instrumentation status code {code}",
            })
            failure.text = case["details"]
    for index, case in enumerate(incomplete_cases):
        failures += 1
        element = ET.SubElement(root, "testcase", {
            "classname": case.get("class", selector_name(selector)[0]),
            "name": case.get("test", f"incomplete_test_{index + 1}"),
            "time": "0",
        })
        ET.SubElement(element, "failure", {
            "type": "AndroidInstrumentationIncompleteTest",
            "message": "AndroidJUnitRunner started a test but produced no terminal test status",
        })
    if expected_tests > 0 and len(cases) != expected_tests:
        failures += 1
        element = ET.SubElement(root, "testcase", {
            "classname": selector_name(selector)[0],
            "name": "expected_test_count",
            "time": "0",
        })
        ET.SubElement(element, "failure", {
            "type": "AndroidInstrumentationResultMismatch",
            "message": f"expected {expected_tests} test status records, got {len(cases)}",
        })
    if not terminal_ok:
        failures += 1
        element = ET.SubElement(root, "testcase", {
            "classname": selector_name(selector)[0],
            "name": "instrumentation_terminal_result",
            "time": "0",
        })
        ET.SubElement(element, "failure", {
            "type": "AndroidInstrumentationIncomplete",
            "message": "AndroidJUnitRunner did not return final INSTRUMENTATION_CODE: -1",
        })
    if process_exit not in (0, None) and failures == 0:
        failures += 1
        element = ET.SubElement(root, "testcase", {
            "classname": selector_name(selector)[0],
            "name": "adb_instrumentation_command",
            "time": "0",
        })
        ET.SubElement(element, "failure", {
            "type": "AdbCommandFailure",
            "message": f"adb shell am instrument exit code {process_exit}",
        })
    root.set("tests", str(len(root.findall("testcase"))))
    root.set("failures", str(failures))
    root.set("skipped", str(skipped))
    return ET.tostring(root, encoding="utf-8", xml_declaration=True)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--selector", required=True, help="AndroidJUnitRunner class or class#method selector")
    parser.add_argument("--log", required=True, type=Path)
    parser.add_argument("--junit", required=True, type=Path)
    parser.add_argument("--timeout-seconds", type=int, default=300)
    parser.add_argument("--expected-tests", type=int, default=1, help="Use 0 to accept any positive test count")
    parser.add_argument("--test-package", default="com.aistudio.aiorbdemo.vxkrmq.test")
    parser.add_argument("--emulator-state-file", type=Path, default=None)
    args = parser.parse_args()

    args.log.parent.mkdir(parents=True, exist_ok=True)
    args.junit.parent.mkdir(parents=True, exist_ok=True)
    adb = os.environ.get("ADB", "adb")
    selector = args.selector
    command = [
        adb, "-s", args.serial, "shell", "am", "instrument", "-w", "-r",
        "-e", "class", selector,
        f"{args.test_package}/androidx.test.runner.AndroidJUnitRunner",
    ]
    started = time.monotonic()
    process_exit: int | None = 1
    output = ""
    try:
        try:
            state = subprocess.run(
                [adb, "-s", args.serial, "get-state"], capture_output=True, text=True,
                timeout=10, check=False,
            )
        except subprocess.TimeoutExpired as failure:
            process_exit = 124
            output = f"ADB_DEVICE_OFFLINE serial={args.serial} get-state timed out: {failure}\n"
        else:
            if state.returncode != 0 or state.stdout.strip() != "device":
                output = f"ADB_DEVICE_OFFLINE serial={args.serial} state={state.stdout.strip()!r} stderr={state.stderr.strip()}\n"
            else:
                try:
                    result = subprocess.run(
                        command, capture_output=True, text=True, timeout=args.timeout_seconds,
                        check=False,
                    )
                    process_exit = result.returncode
                    output = result.stdout + result.stderr
                except subprocess.TimeoutExpired as failure:
                    process_exit = 124
                    stdout = failure.stdout or ""
                    stderr = failure.stderr or ""
                    if isinstance(stdout, bytes):
                        stdout = stdout.decode(errors="replace")
                    if isinstance(stderr, bytes):
                        stderr = stderr.decode(errors="replace")
                    output = str(stdout) + str(stderr) + f"\nINSTRUMENTATION_TIMEOUT after {args.timeout_seconds}s\n"
    except OSError as failure:
        output = f"ADB_EXECUTION_ERROR: {failure}\n"

    elapsed = time.monotonic() - started
    args.log.write_text(output, encoding="utf-8", errors="replace")
    cases = parse_cases(output)
    parsed = parse_instrumentation(output)
    if parsed.terminal_codes and parsed.terminal_codes[-1] != -1 and process_exit == 0:
        process_exit = 1
    emulator_alive = _emulator_alive_from_receipt(args.emulator_state_file)
    preflight_ok = not output.startswith("ADB_DEVICE_OFFLINE")
    result = evaluate_result(
        selector=selector,
        expected_tests=args.expected_tests,
        process_exit=process_exit,
        output=output,
        emulator_alive=emulator_alive,
        preflight_ok=preflight_ok,
    )
    terminal_ok = bool(parsed.terminal_codes and parsed.terminal_codes[-1] == -1)
    args.junit.write_bytes(junit_xml(
        parsed.cases,
        selector=selector,
        output=output,
        process_exit=process_exit,
        elapsed=elapsed,
        expected_tests=args.expected_tests,
        terminal_ok=terminal_ok,
        incomplete_cases=parsed.incomplete_cases,
    ))
    result.update({"selector": selector, "startedAtMonotonic": started, "elapsedSeconds": elapsed})
    args.log.with_suffix(args.log.suffix + ".result.json").write_text(
        json.dumps(result, indent=2) + "\n", encoding="utf-8",
    )
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
