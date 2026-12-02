#!/usr/bin/env python3
"""Run one AndroidJUnitRunner selector directly through adb and retain JUnit XML."""

from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import subprocess
import time
import xml.etree.ElementTree as ET


STATUS_PREFIX = "INSTRUMENTATION_STATUS: "
STATUS_CODE_PREFIX = "INSTRUMENTATION_STATUS_CODE: "


def selector_name(selector: str) -> tuple[str, str]:
    class_name, separator, method = selector.partition("#")
    return class_name.rsplit(".", 1)[-1], method or "instrumentation_execution"


def parse_cases(output: str) -> list[dict[str, str]]:
    cases: list[dict[str, str]] = []
    pending: dict[str, str] = {}
    active: dict[str, str] | None = None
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
            active = dict(pending)
        elif code in (0, -1, -2, -3, -4):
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
    return cases


def junit_xml(
    cases: list[dict[str, str]],
    *,
    selector: str,
    output: str,
    process_exit: int,
    elapsed: float,
    expected_tests: int,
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
    instrument_code = re.findall(r"^INSTRUMENTATION_CODE:\s*(-?\d+)\s*$", output, re.MULTILINE)
    if instrument_code and instrument_code[-1] != "-1" and process_exit == 0:
        process_exit = 1
    if not cases:
        process_exit = process_exit if process_exit is not None else 1
    args.junit.write_bytes(junit_xml(
        cases,
        selector=selector,
        output=output,
        process_exit=process_exit,
        elapsed=elapsed,
        expected_tests=args.expected_tests,
    ))
    failures = sum(case["code"] in ("-1", "-2", "-3", "-4", "timeout", "missing") for case in cases)
    if args.expected_tests > 0 and len(cases) != args.expected_tests:
        failures += 1
    if process_exit not in (0, None) or failures:
        return 1
    if args.expected_tests == 0 and not cases:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
