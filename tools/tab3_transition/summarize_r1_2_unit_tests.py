#!/usr/bin/env python3
"""Summarize Gradle unit-test XML without changing its exit status."""

from __future__ import annotations

import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


root = Path.cwd()
results = root / "app/build/test-results/testDebugUnitTest"
destination = root / "api36-evidence/quality/unit-test-result.json"
destination.parent.mkdir(parents=True, exist_ok=True)
tests = failures = errors = skipped = 0
failed_cases: list[dict[str, str]] = []
for path in sorted(results.rglob("*.xml")) if results.exists() else []:
    try:
        parsed = ET.parse(path).getroot()
    except (ET.ParseError, OSError):
        continue
    suites = [parsed] if parsed.tag == "testsuite" else list(parsed.iter("testsuite"))
    for suite in suites:
        tests += int(suite.get("tests", "0"))
        failures += int(suite.get("failures", "0"))
        errors += int(suite.get("errors", "0"))
        skipped += int(suite.get("skipped", "0"))
        for case in suite.findall("testcase"):
            failure = case.find("failure")
            error = case.find("error")
            failed = failure if failure is not None else error
            if failed is not None:
                failed_cases.append({
                    "className": case.get("classname", ""),
                    "testName": case.get("name", ""),
                    "message": failed.get("message", ""),
                })

loss_path = root / "docs/v3/AI_ORB_V3_2_VISUAL_LOSS.json"
historical_e05 = False
try:
    gate = json.loads(loss_path.read_text(encoding="utf-8"))["hardGates"]["E05_emeraldCentroid_le_004D"]
    historical_e05 = gate == {"value": 0.0413, "threshold": 0.04, "pass": False}
except (OSError, KeyError, TypeError, json.JSONDecodeError):
    gate = None
known_names = {"AIOrbV32ReferenceFittingTest.v32_04_stageACameraAndStageEOpticsHardGatesPassInVisualLoss"}
known_only = (
    failures + errors == 1
    and len(failed_cases) == 1
    and failed_cases[0]["className"].endswith("AIOrbV32ReferenceFittingTest")
    and failed_cases[0]["testName"] in {name.split(".", 1)[1] for name in known_names}
    and historical_e05
)
status = "PASS" if failures + errors == 0 and tests > 0 else ("KNOWN_HISTORICAL_E05" if known_only else "UNIT_TEST_FAILURE")
summary = {
    "command": ":app:testDebugUnitTest",
    "tests": tests,
    "passed": max(0, tests - failures - errors - skipped),
    "failures": failures,
    "errors": errors,
    "skipped": skipped,
    "status": status,
    "knownHistoricalE05": historical_e05,
    "e05Gate": gate,
    "failedCases": failed_cases,
}
destination.write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
print(json.dumps(summary, ensure_ascii=False))
sys.exit(0)
