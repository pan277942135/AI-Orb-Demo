#!/usr/bin/env python3
"""Host-driven five-run cold startup diagnostic for Goal V3.1 P01."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from decimal import Decimal
from pathlib import Path
from typing import Any


PACKAGE_DEFAULT = "com.aistudio.aiorbdemo.vxkrmq"
ACTIVITY = "com.example.MainActivity"
RUN_ID_EXTRA = "orb_glyph_p01_cold_start_run_id"
REQUEST_NS_EXTRA = "orb_glyph_p01_cold_start_request_ns"
LOGCAT_FILTER = ["OrbGlyphP01:I", "OrbGlyphP01App:I"]
REQUIRED_STAGES = (
    "WATER_WORLD_ACTIVITY_CREATED",
    "FIRST_FINAL_SCENE_FRAME",
    "CONTEXT_READY",
    "SCENE_READY",
    "INPUT_READY",
    "ATTEMPT_PREPARATION_STARTED",
    "ATTEMPT_READY",
)
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
BOUNDS_RE = re.compile(r"^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$")


class P01Error(RuntimeError):
    pass


def elapsed_realtime_ns_from_proc_uptime(text: str) -> int:
    """Convert /proc/uptime's CLOCK_BOOTTIME reading to nanoseconds."""
    fields = text.strip().split()
    if not fields:
        raise ValueError("PROC_UPTIME_EMPTY")
    return int(Decimal(fields[0]) * Decimal(1_000_000_000))


def water_world_tab_center(xml_text: str, label: str = "水下世界") -> tuple[int, int]:
    """Return the center of the visible Water World tab in a UIAutomator hierarchy."""
    root = ET.fromstring(xml_text)
    matches = []
    for node in root.iter():
        if node.attrib.get("text") != label and node.attrib.get("content-desc") != label:
            continue
        bounds = BOUNDS_RE.match(node.attrib.get("bounds", ""))
        if bounds is None:
            continue
        left, top, right, bottom = (int(value) for value in bounds.groups())
        if right > left and bottom > top:
            matches.append(((left + right) // 2, (top + bottom) // 2))
    if not matches:
        raise ValueError("WATER_WORLD_TAB_NOT_VISIBLE")
    return matches[0]


def parse_p01_log_rows(text: str) -> list[dict[str, Any]]:
    rows = []
    for line in text.splitlines():
        start = line.find("{")
        if start < 0:
            continue
        try:
            row = json.loads(line[start:])
        except json.JSONDecodeError:
            continue
        if isinstance(row, dict) and row.get("event"):
            rows.append(row)
    return rows


def write_json(path: Path, payload: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


class Runner:
    def __init__(self, serial: str, package: str, evidence_dir: Path, apk: Path | None, timeout_s: int):
        self.serial = serial
        self.package = package
        self.evidence_dir = evidence_dir
        self.apk = apk
        self.timeout_s = timeout_s

    def adb(self, *args: str, timeout: float = 30.0, check: bool = True) -> str:
        command = ["adb", "-s", self.serial, *args]
        result = subprocess.run(command, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout)
        if check and result.returncode != 0:
            raise P01Error("ADB_COMMAND_FAILED: " + " ".join(command) + "\n" + result.stdout[-4000:])
        return result.stdout

    def read_request_timestamp_ns(self) -> int:
        return elapsed_realtime_ns_from_proc_uptime(self.adb("shell", "cat", "/proc/uptime"))

    def stop_target_process(self) -> None:
        self.adb("shell", "am", "force-stop", self.package, timeout=20.0)
        deadline = time.monotonic() + 15.0
        while time.monotonic() < deadline:
            pids = self.adb("shell", "pidof", self.package, timeout=10.0, check=False).strip()
            if not pids:
                return
            time.sleep(0.1)
        raise P01Error("TARGET_PROCESS_SURVIVED_FORCE_STOP")

    def dump_visible_water_world_tab(self, run_dir: Path) -> tuple[int, int, str]:
        remote = "/sdcard/p01_uiautomator_window.xml"
        deadline = time.monotonic() + 60.0
        last_xml = ""
        last_dump = ""
        while time.monotonic() < deadline:
            last_dump = self.adb("shell", "uiautomator", "dump", remote, timeout=25.0, check=False)
            last_xml = self.adb("shell", "cat", remote, timeout=10.0, check=False)
            (run_dir / "uiautomator-window.xml").write_text(last_xml, encoding="utf-8")
            try:
                x, y = water_world_tab_center(last_xml)
                (run_dir / "uiautomator-dump.log").write_text(last_dump, encoding="utf-8")
                return x, y, last_dump
            except (ValueError, ET.ParseError):
                time.sleep(1.0)
        (run_dir / "uiautomator-dump.log").write_text(last_dump, encoding="utf-8")
        raise P01Error("WATER_WORLD_TAB_NOT_FOUND_AFTER_LAUNCH")

    def log_rows(self) -> tuple[str, list[dict[str, Any]]]:
        log = self.adb("logcat", "-d", "-v", "raw", "-s", *LOGCAT_FILTER, timeout=20.0)
        return log, parse_p01_log_rows(log)

    def wait_for_attempt_ready(self, run_id: str, run_dir: Path) -> tuple[str, list[dict[str, Any]]]:
        deadline = time.monotonic() + self.timeout_s
        latest_log = ""
        latest_rows: list[dict[str, Any]] = []
        while time.monotonic() < deadline:
            latest_log, latest_rows = self.log_rows()
            run_events = [row for row in latest_rows if row.get("runId") == run_id]
            if any(row.get("event") == "ATTEMPT_READY" for row in run_events):
                (run_dir / "p01-logcat.log").write_text(latest_log, encoding="utf-8")
                return latest_log, latest_rows
            failure = next(
                (
                    row for row in run_events
                    if row.get("event") in {"ATTEMPT_PREPARATION_FAILED", "PREWARM_FAILED"}
                ),
                None,
            )
            if failure is not None:
                (run_dir / "p01-logcat.log").write_text(latest_log, encoding="utf-8")
                raise P01Error("P01_STARTUP_FAILED: " + json.dumps(failure, ensure_ascii=False))
            time.sleep(0.5)
        (run_dir / "p01-logcat.log").write_text(latest_log, encoding="utf-8")
        raise P01Error("P01_ATTEMPT_READY_TIMEOUT: " + run_id)

    def process_run(self, index: int) -> dict[str, Any]:
        run_id = f"p01_{index:02d}_{time.time_ns()}"
        run_dir = self.evidence_dir / f"run_{index:02d}"
        run_dir.mkdir(parents=True, exist_ok=True)
        self.stop_target_process()
        process_after_stop = self.adb("shell", "pidof", self.package, timeout=10.0, check=False).strip()
        if process_after_stop:
            raise P01Error("COLD_PROCESS_NOT_STOPPED")

        self.adb("logcat", "-c", timeout=15.0)
        request_ns = self.read_request_timestamp_ns()
        launch = self.adb(
            "shell", "am", "start", "-W", "-n", f"{self.package}/{ACTIVITY}",
            "--es", RUN_ID_EXTRA, run_id,
            "--el", REQUEST_NS_EXTRA, str(request_ns),
            timeout=60.0,
        )
        (run_dir / "launcher-start.txt").write_text(launch, encoding="utf-8")
        if "Status: ok" not in launch:
            raise P01Error("MAIN_ACTIVITY_LAUNCH_FAILED")

        tab_x, tab_y, dump_log = self.dump_visible_water_world_tab(run_dir)
        tap = self.adb("shell", "input", "tap", str(tab_x), str(tab_y), timeout=20.0)
        (run_dir / "water-world-tab-tap.txt").write_text(
            f"x={tab_x}\ny={tab_y}\n{tap}", encoding="utf-8",
        )
        _, rows = self.wait_for_attempt_ready(run_id, run_dir)

        app_create = next((row for row in rows if row.get("event") == "APPLICATION_CREATE"), None)
        if app_create is None:
            raise P01Error("P01_STAGE_MISSING: APPLICATION_CREATE")
        run_events = [row for row in rows if row.get("runId") == run_id]

        def stage(name: str) -> dict[str, Any]:
            value = next((row for row in run_events if row.get("event") == name), None)
            if value is None:
                raise P01Error("P01_STAGE_MISSING: " + name)
            return value

        for required_stage in REQUIRED_STAGES:
            stage(required_stage)

        activity = stage("WATER_WORLD_ACTIVITY_CREATED")
        first_frame = stage("FIRST_FINAL_SCENE_FRAME")
        context_ready = stage("CONTEXT_READY")
        scene_ready = stage("SCENE_READY")
        input_ready = stage("INPUT_READY")
        attempt_preparation_started = stage("ATTEMPT_PREPARATION_STARTED")
        attempt_ready = stage("ATTEMPT_READY")
        details = attempt_ready.get("details") or {}
        resources = details.get("readyResources") or {}
        request_to_ready_ms = (
            int(attempt_ready["timestampElapsedRealtimeNs"]) - request_ns
        ) / 1_000_000.0

        app_ns = int(app_create["timestampElapsedRealtimeNs"])
        activity_ns = int(activity["timestampElapsedRealtimeNs"])
        first_frame_ns = int(first_frame["timestampElapsedRealtimeNs"])
        context_ns = int(context_ready["timestampElapsedRealtimeNs"])
        scene_ns = int(scene_ready["timestampElapsedRealtimeNs"])
        input_ready_ns = int(input_ready["timestampElapsedRealtimeNs"])
        attempt_preparation_ns = int(attempt_preparation_started["timestampElapsedRealtimeNs"])
        attempt_ns = int(attempt_ready["timestampElapsedRealtimeNs"])
        if (
            app_ns < request_ns or activity_ns < app_ns or scene_ns < context_ns or
            input_ready_ns < scene_ns or attempt_preparation_ns < input_ready_ns or
            attempt_ns < attempt_preparation_ns
        ):
            raise P01Error("P01_STAGE_CLOCK_OR_ORDER_INVALID")
        if first_frame_ns > attempt_ns or request_to_ready_ms < 0:
            raise P01Error("P01_FIRST_FRAME_OR_DURATION_INVALID")
        if int(details.get("completedCaptureCount", -1)) != 82:
            raise P01Error("P01_ATTEMPT_READY_WITH_INCOMPLETE_SOURCE_CAPTURE")
        ready_sha = str(details.get("readyBundleIdentitySha256", ""))
        if not SHA256_RE.fullmatch(ready_sha):
            raise P01Error("P01_READY_BUNDLE_IDENTITY_MISSING")
        if details.get("readinessStage") != "ATTEMPT_READY":
            raise P01Error("P01_READINESS_STAGE_MISMATCH")
        if not isinstance(resources, dict) or resources.get("schema") != "orb-glyph-p01-ready-resource-summary/1.0":
            raise P01Error("P01_READY_RESOURCE_SUMMARY_MISSING")
        source = resources.get("source") or {}
        glyph = resources.get("glyph") or {}
        particles = resources.get("particles") or {}
        gpu = resources.get("gpu") or {}
        shaders = resources.get("shaders") or {}
        if int(source.get("maskCaptureCount", -1)) != 82 or int(source.get("drawBindingCount", -1)) != 56:
            raise P01Error("P01_SOURCE_RESOURCE_COUNTS_INCOMPLETE")
        if glyph.get("coverageStatus") != "FULL" or int(glyph.get("fontCount", 0)) < 1:
            raise P01Error("P01_GLYPH_RESOURCE_RECEIPT_INVALID")
        if int(particles.get("particleCount", 0)) < 1 or int(particles.get("energyStreamCount", 0)) < 1:
            raise P01Error("P01_PARTICLE_RESOURCE_RECEIPT_INVALID")
        shader_count = int(shaders.get("requiredCount", 0))
        if not gpu.get("receiptValid") or shader_count < 1 or int(shaders.get("readyCount", -1)) != shader_count:
            raise P01Error("P01_GPU_RESOURCE_RECEIPT_INVALID")

        return {
            "runId": run_id,
            "coldProcessVerified": True,
            "requestElapsedRealtimeNs": request_ns,
            "applicationCreateElapsedRealtimeNs": app_ns,
            "waterWorldActivityCreateElapsedRealtimeNs": activity_ns,
            "firstFinalSceneFrameElapsedRealtimeNs": first_frame_ns,
            "contextReadyElapsedRealtimeNs": context_ns,
            "sceneReadyElapsedRealtimeNs": scene_ns,
            "inputReadyElapsedRealtimeNs": input_ready_ns,
            "attemptPreparationStartedElapsedRealtimeNs": attempt_preparation_ns,
            "attemptReadyElapsedRealtimeNs": attempt_ns,
            "requestToAttemptReadyMs": request_to_ready_ms,
            "requestToAttemptReadyWithinFiveSeconds": request_to_ready_ms <= 5_000.0,
            "inputSource": "BUNDLED_DEMO_DEFAULT_SPECIES_AND_TEST_SEED",
            "externalInputDependencyMs": 0.0,
            "sceneToInputReadyPrewarmMs": (input_ready_ns - scene_ns) / 1_000_000.0,
            "inputReadyToAttemptPreparationStartMs": (attempt_preparation_ns - input_ready_ns) / 1_000_000.0,
            "attemptPreparationMs": (attempt_ns - attempt_preparation_ns) / 1_000_000.0,
            "waterWorldTabBoundsCenterPx": [tab_x, tab_y],
            "prewarmId": details.get("prewarmId"),
            "preparedAttemptId": details.get("preparedAttemptId"),
            "preparedSpeciesKey": details.get("preparedSpeciesKey"),
            "readyBundleIdentitySha256": ready_sha,
            "completedCaptureCount": int(details["completedCaptureCount"]),
            "totalCaptureCount": int(details.get("totalCaptureCount", 82)),
            "readyResources": resources,
            "firstSceneFrameContract": (first_frame.get("details") or {}).get("surfaceSwap"),
            "stageEvents": run_events,
        }


def build_report(runner: Runner, runs: list[dict[str, Any]], status: str, failure: str | None = None) -> dict[str, Any]:
    report: dict[str, Any] = {
        "schema": "orb-glyph-p01-five-cold-starts/1.0",
        "sourceRevision": os.environ.get("GITHUB_SHA"),
        "apkSha256": hashlib.sha256(runner.apk.read_bytes()).hexdigest() if runner.apk and runner.apk.is_file() else None,
        "apiLevel": 36,
        "classification": "API36_EMULATOR_DIAGNOSTIC_ONLY",
        "targetDeviceP01Acceptance": "NOT_EVALUATED",
        "targetP01ThresholdMs": 5_000,
        "inputScenario": "BUNDLED_DEMO_DEFAULT_SPECIES_AND_TEST_SEED_AVAILABLE",
        "inputDependencyWaitMs": 0,
        "requestClock": "Android /proc/uptime sampled in CLOCK_BOOTTIME nanoseconds before am start; app stages use SystemClock.elapsedRealtimeNanos",
        "requestClockResolution": "10 ms as exposed by /proc/uptime; the sample precedes and therefore conservatively includes ADB command dispatch",
        "firstFrameMeasurement": "production render completed immediately before GLSurfaceView performs its implicit EGL surface swap",
        "status": status,
        "completedRunCount": len(runs),
        "runs": runs,
    }
    if runs:
        values = [row["requestToAttemptReadyMs"] for row in runs if "requestToAttemptReadyMs" in row]
        report["maximumRequestToAttemptReadyMs"] = max(values) if values else None
        report["api36EmulatorRunsWithinFiveSeconds"] = len(values) == 5 and all(
            row.get("requestToAttemptReadyWithinFiveSeconds") is True for row in runs
        )
    if failure:
        report["failure"] = failure
    return report


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL", "emulator-5554"))
    parser.add_argument("--package", default=PACKAGE_DEFAULT)
    parser.add_argument("--evidence-dir", required=True)
    parser.add_argument("--apk")
    parser.add_argument("--attempt-ready-timeout-seconds", type=int, default=900)
    args = parser.parse_args()

    evidence_dir = Path(args.evidence_dir)
    evidence_dir.mkdir(parents=True, exist_ok=True)
    apk = Path(args.apk) if args.apk else None
    runner = Runner(args.serial, args.package, evidence_dir, apk, args.attempt_ready_timeout_seconds)
    runs: list[dict[str, Any]] = []
    errors: list[str] = []
    summary_path = evidence_dir / "P01_FIVE_COLD_STARTS.json"

    api_level = runner.adb("shell", "getprop", "ro.build.version.sdk").strip()
    if api_level != "36":
        raise P01Error("P01_API36_RUNNER_EXPECTED: " + api_level)

    for index in range(1, 6):
        try:
            row = runner.process_run(index)
            row["status"] = "ATTEMPT_READY"
            runs.append(row)
        except Exception as exc:  # Continue to capture all five independent launches.
            error = f"run_{index:02d}: {type(exc).__name__}: {exc}"
            errors.append(error)
            runs.append({"runId": f"run_{index:02d}", "status": "FAILED", "failure": error})
        finally:
            try:
                runner.stop_target_process()
            except Exception as exc:
                errors.append(f"run_{index:02d}_cleanup: {type(exc).__name__}: {exc}")
        write_json(
            summary_path,
            build_report(runner, runs, "IN_PROGRESS", "; ".join(errors) if errors else None),
        )

    status = "API36_DIAGNOSTIC_COMPLETE" if not errors and len(runs) == 5 else "FAILED"
    report = build_report(runner, runs, status, "; ".join(errors) if errors else None)
    write_json(summary_path, report)
    print(json.dumps(report, ensure_ascii=False))
    return 0 if status == "API36_DIAGNOSTIC_COMPLETE" else 1


if __name__ == "__main__":
    raise SystemExit(main())
