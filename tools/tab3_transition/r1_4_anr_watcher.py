#!/usr/bin/env python3
"""Live API36 ANR watcher with immediate Java/Native thread-dump requests."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import signal
import subprocess
import threading
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
from typing import Any


LONG_STAGE_TIMEOUTS_MS = {
    "A01_ACTIVITY_ON_CREATE": 1_500,
    "A02_SET_CONTENT_VIEW": 1_000,
    "A04_BACKGROUND_SCENE_PREPARATION": 5_000,
    "A05_SCENE_PARSE": 2_500,
    "A06_TRANSITION_ASSET_STAGING": 2_500,
    "A10_RENDERER_INITIALIZE": 1_500,
    "A11_CORE_VOLUME_INIT": 1_500,
    "A12_VOLUME_TEXTURE_UPLOAD": 3_000,
    "A13_RENDER_DYNAMIC_FIRST_FRAME": 1_500,
    "A14_START_TRANSITION_PREWARM": 1_500,
    "A15_CORE_SHADER_ADMISSION": 1_500,
    "A16_DENSITY_SLICE_SHADER_ADMISSION": 1_500,
    "A17_TRANSITION_MASK_SHADER_ADMISSION": 1_500,
    "A18_ORB_GLYPH_SHADER_ADMISSION": 1_500,
    "A19_SHADER_REPORT_PERSISTED": 1_500,
    "A20_T0_OFFSCREEN_RENDER": 1_500,
    "A21_FIRST_VOLUME_SLICE_CAPTURE": 1_500,
    "A22_PBO_SUBMIT": 1_000,
    "A23_GPU_FENCE_WAIT": 250,
    "A24_GPU_READBACK_COMPLETE": 1_000,
    "A26_GLSURFACEVIEW_ON_PAUSE": 250,
}

def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def parse_diagnostic_record(line: str) -> dict[str, Any] | None:
    if "R1_4_DIAGNOSTIC" not in line:
        return None
    start = line.find("{")
    if start < 0:
        return None
    try:
        value = json.loads(line[start:])
    except (ValueError, TypeError):
        return None
    return value if isinstance(value, dict) else None


def classify_watch_event(line: str, package_name: str) -> dict[str, str] | None:
    diagnostic = parse_diagnostic_record(line)
    if diagnostic:
        stage = str(diagnostic.get("stage", ""))
        if stage in {"ON_PAUSE_BEGIN", "GL_SURFACE_ON_PAUSE_BEGIN"}:
            return {"kind": "ACTIVITY_PAUSE_MARKER", "stage": stage}
        if stage == "ACTIVITY_STATE" and diagnostic.get("details", {}).get("state") == "ON_PAUSE_BEGIN":
            return {"kind": "ACTIVITY_PAUSE_MARKER", "stage": "ON_PAUSE_BEGIN"}
    if package_name in line and "InputDispatcher" in line and any(word in line.lower() for word in ("unresponsive", "timed out", "anr")):
        return {"kind": "INPUT_DISPATCHER_ANR", "stage": "InputDispatcher"}
    if package_name in line and "ActivityManager" in line and "ANR in" in line:
        return {"kind": "ACTIVITY_MANAGER_ANR", "stage": "ActivityManager"}
    if (
        "Fatal signal" in line
        or "Fatal native crash" in line
        or re.search(r"\btombstoned:\s+received signal\b", line, re.IGNORECASE)
    ):
        return {"kind": "NATIVE_CRASH_SIGNAL", "stage": "native-crash"}
    return None


class AnrWatcher:
    def __init__(
        self,
        serial: str,
        package_name: str,
        test_package: str,
        evidence_dir: Path,
        expected_stop_file: Path | None = None,
        max_incidents: int = 10,
    ) -> None:
        self.serial = serial
        self.package_name = package_name
        self.test_package = test_package
        self.evidence_dir = evidence_dir
        self.diag_dir = evidence_dir / "anr_diagnostics"
        self.runtime_dir = evidence_dir / "runtime_logs"
        self.expected_stop_file = expected_stop_file
        self.max_incidents = max_incidents
        self.stop_event = threading.Event()
        self.lock = threading.Lock()
        self.latest_pids: dict[str, list[int]] = {"app": [], "instrumentation": []}
        self.had_app_pid = False
        self.pending: dict[int, tuple[str, threading.Timer]] = {}
        self.incident_count = 0
        self.last_trigger: tuple[str, float] | None = None
        self.logcat: subprocess.Popen[str] | None = None
        self.pid_thread: threading.Thread | None = None
        self.capture_threads: list[threading.Thread] = []
        self.pool = ThreadPoolExecutor(max_workers=6, thread_name_prefix="R1_4AnrCapture")

    def _adb(self, *args: str, timeout: int = 15) -> dict[str, Any]:
        command = ["adb", "-s", self.serial, *args]
        try:
            result = subprocess.run(command, capture_output=True, text=True, timeout=timeout, check=False)
            return {"command": command, "exitCode": result.returncode, "stdout": result.stdout, "stderr": result.stderr}
        except subprocess.TimeoutExpired as error:
            return {
                "command": command,
                "exitCode": 124,
                "stdout": _decode(error.stdout),
                "stderr": _decode(error.stderr),
                "timedOut": True,
            }
        except OSError as error:
            return {"command": command, "exitCode": 127, "stdout": "", "stderr": str(error)}

    def _pid_poll(self) -> None:
        while not self.stop_event.wait(1.0):
            app_result = self._adb("shell", "pidof", self.package_name, timeout=5)
            test_result = self._adb("shell", "pidof", self.test_package, timeout=5)
            app_pids = _pid_values(app_result.get("stdout", ""))
            test_pids = _pid_values(test_result.get("stdout", ""))
            with self.lock:
                previous_app_pids = self.latest_pids["app"]
                self.latest_pids = {"app": app_pids, "instrumentation": test_pids}
                had_app_pid = self.had_app_pid
                if app_pids:
                    self.had_app_pid = True
            if not app_pids and self.expected_stop_file and self.expected_stop_file.exists():
                try:
                    self.expected_stop_file.unlink()
                except OSError:
                    pass
            elif had_app_pid and previous_app_pids and not app_pids:
                self._trigger({"kind": "APP_PROCESS_EXIT", "stage": "process-monitor"}, "App PID disappeared")

    def _start_timer(self, event_id: int, stage: str) -> None:
        timeout_ms = LONG_STAGE_TIMEOUTS_MS.get(stage)
        if timeout_ms is None:
            return

        def expired() -> None:
            with self.lock:
                active = event_id in self.pending
            if active and not self.stop_event.is_set():
                self._trigger(
                    {"kind": "STAGE_TIMEOUT", "stage": stage},
                    f"Diagnostic stage {stage} exceeded {timeout_ms}ms without an END record",
                )

        timer = threading.Timer(timeout_ms / 1000.0, expired)
        timer.daemon = True
        with self.lock:
            self.pending[event_id] = (stage, timer)
        timer.start()

    def _finish_timer(self, event_id: int) -> None:
        with self.lock:
            item = self.pending.pop(event_id, None)
        if item:
            item[1].cancel()

    def _trigger(self, event: dict[str, str], detail: str) -> None:
        now_mono = time.monotonic()
        with self.lock:
            if self.incident_count >= self.max_incidents:
                return
            if self.last_trigger and self.last_trigger[0] == event["stage"] and now_mono - self.last_trigger[1] < 1.5:
                return
            self.last_trigger = (event["stage"], now_mono)
            self.incident_count += 1
            incident = self.incident_count
            pids = {key: list(value) for key, value in self.latest_pids.items()}
        detected_mono_ns = time.monotonic_ns()
        self._append_jsonl(self.diag_dir / "watcher_events.jsonl", {
            "detectedAtUtc": utc_now(),
            "detectedMonotonicNs": detected_mono_ns,
            "incidentId": f"incident_{incident:02d}",
            **event,
            "detail": detail,
            "cachedPids": pids,
        })
        worker = threading.Thread(
            target=self._collect_incident,
            args=(incident, event, detail, detected_mono_ns, pids),
            name=f"R1_4Capture{incident:02d}",
            daemon=True,
        )
        self.capture_threads.append(worker)
        worker.start()

    def _collect_incident(
        self,
        incident: int,
        event: dict[str, str],
        detail: str,
        detected_mono_ns: int,
        pids: dict[str, list[int]],
    ) -> None:
        root = self.diag_dir / f"incident_{incident:02d}"
        root.mkdir(parents=True, exist_ok=True)
        dispatches: list[tuple[str, int, int, subprocess.Popen[str], Path]] = []
        dispatch_started = time.monotonic_ns()
        for role, role_pids in pids.items():
            for pid in role_pids:
                output = root / f"{role}_{pid}_kill3.txt"
                app_uid_package = self.package_name if role == "app" else self.test_package
                command = [
                    "adb", "-s", self.serial, "shell", "run-as", app_uid_package,
                    "kill", "-3", str(pid),
                ]
                try:
                    proc = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
                    dispatches.append((role, pid, time.monotonic_ns(), proc, output))
                except OSError as error:
                    output.write_text(f"launch_failed={error}\n", encoding="utf-8")
        dispatch_done = time.monotonic_ns()
        wait_futures = {
            self.pool.submit(self._collect_role_diagnostics, root, role, pid): (role, pid)
            for role, role_pids in pids.items()
            for pid in role_pids
        }
        kill_results: list[dict[str, Any]] = []
        for role, pid, started_ns, proc, output_path in dispatches:
            try:
                stdout, stderr = proc.communicate(timeout=12)
                result = {
                    "role": role,
                    "pid": pid,
                    "command": proc.args,
                    "exitCode": proc.returncode,
                    "stdout": stdout,
                    "stderr": stderr,
                    "dispatchLatencyMs": (started_ns - detected_mono_ns) / 1_000_000.0,
                }
            except subprocess.TimeoutExpired:
                proc.kill()
                stdout, stderr = proc.communicate()
                result = {
                    "role": role,
                    "pid": pid,
                    "command": proc.args,
                    "exitCode": 124,
                    "stdout": stdout,
                    "stderr": stderr,
                    "timedOut": True,
                    "dispatchLatencyMs": (started_ns - detected_mono_ns) / 1_000_000.0,
                }
            output_path.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
            kill_results.append(result)
        diagnostic_results: list[dict[str, Any]] = []
        # Every adb operation has its own timeout. Wait for those bounded snapshots
        # to finish instead of letting as_completed's outer timeout discard the receipt.
        for future in as_completed(wait_futures):
            role_pid = wait_futures[future]
            try:
                diagnostic_results.append({"role": role_pid[0], "pid": role_pid[1], **future.result()})
            except BaseException as error:
                diagnostic_results.append({"role": role_pid[0], "pid": role_pid[1], "collectorError": repr(error)})
        receipt = {
            "incidentId": f"incident_{incident:02d}",
            "detectedAtUtc": utc_now(),
            "detectedMonotonicNs": detected_mono_ns,
            "event": event,
            "detail": detail,
            "cachedPids": pids,
            "kill3DispatchCompletedAtMonotonicNs": dispatch_done,
            "kill3DispatchWindowMs": (dispatch_done - detected_mono_ns) / 1_000_000.0,
            "kill3Requests": kill_results,
            "threadAndSystemDiagnostics": diagnostic_results,
        }
        if event.get("kind") in {
            "INPUT_DISPATCHER_ANR", "ACTIVITY_MANAGER_ANR", "NATIVE_CRASH_SIGNAL", "APP_PROCESS_EXIT",
        }:
            bugreport_path = root / "bugreport.zip"
            bugreport = self._adb("bugreport", str(bugreport_path), timeout=150)
            (root / "bugreport_command.json").write_text(
                json.dumps(bugreport, indent=2) + "\n", encoding="utf-8",
            )
            receipt["bugreport"] = {
                "exitCode": bugreport["exitCode"],
                "path": str(bugreport_path.name) if bugreport_path.is_file() else None,
                "bytes": bugreport_path.stat().st_size if bugreport_path.is_file() else 0,
            }
        (root / "trigger_receipt.json").write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")

    def _collect_role_diagnostics(self, root: Path, role: str, pid: int) -> dict[str, Any]:
        role_root = root / f"{role}_{pid}"
        role_root.mkdir(parents=True, exist_ok=True)
        debuggerd = self._adb("shell", "debuggerd", "-b", str(pid), timeout=20)
        (role_root / "debuggerd_backtrace.txt").write_text(
            str(debuggerd.get("stdout", "")) + str(debuggerd.get("stderr", "")), encoding="utf-8",
        )
        results: dict[str, Any] = {"debuggerdExitCode": debuggerd["exitCode"], "debuggerdStderr": debuggerd["stderr"]}
        commands = {
            "dumpsys_activity_lastanr.txt": ("shell", "dumpsys", "activity", "lastanr"),
            "dumpsys_activity_processes.txt": ("shell", "dumpsys", "activity", "processes"),
            "dumpsys_input.txt": ("shell", "dumpsys", "input"),
            "dumpsys_window.txt": ("shell", "dumpsys", "window", "windows"),
            "dumpsys_gfxinfo.txt": ("shell", "dumpsys", "gfxinfo", self.package_name),
            "dumpsys_meminfo_app.txt": ("shell", "dumpsys", "meminfo", self.package_name),
            f"ps_T_{pid}.txt": ("shell", "ps", "-T", "-p", str(pid)),
        }
        for filename, args in commands.items():
            result = self._adb(*args, timeout=20)
            (role_root / filename).write_text(
                json.dumps(result, indent=2) + "\n", encoding="utf-8",
            )
            results[filename] = result["exitCode"]
        anr_list = self._adb("shell", "ls", "-la", "/data/anr", timeout=10)
        (role_root / "data_anr_access.txt").write_text(json.dumps(anr_list, indent=2) + "\n", encoding="utf-8")
        results["dataAnrAccessExitCode"] = anr_list["exitCode"]
        anr_pull = self._adb("pull", "/data/anr", str(role_root / "data_anr_raw"), timeout=25)
        (role_root / "data_anr_pull.json").write_text(json.dumps(anr_pull, indent=2) + "\n", encoding="utf-8")
        results["dataAnrPullExitCode"] = anr_pull["exitCode"]
        return results

    def _append_jsonl(self, path: Path, value: dict[str, Any]) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("a", encoding="utf-8") as stream:
            stream.write(json.dumps(value, separators=(",", ":"), sort_keys=True) + "\n")

    def request_stop(self) -> None:
        self.stop_event.set()
        if self.logcat is not None and self.logcat.poll() is None:
            self.logcat.terminate()

    def run(self) -> int:
        self.diag_dir.mkdir(parents=True, exist_ok=True)
        self.runtime_dir.mkdir(parents=True, exist_ok=True)
        stderr_path = self.runtime_dir / "logcat_live_stderr.txt"
        command = ["adb", "-s", self.serial, "logcat", "-b", "all", "-v", "threadtime"]
        with stderr_path.open("w", encoding="utf-8") as stderr, (self.runtime_dir / "logcat_all.txt").open(
            "a", encoding="utf-8", buffering=1,
        ) as log:
            try:
                self.logcat = subprocess.Popen(
                    command,
                    stdout=subprocess.PIPE,
                    stderr=stderr,
                    text=True,
                    bufsize=1,
                )
            except OSError as error:
                (self.runtime_dir / "logcat_start_error.txt").write_text(str(error) + "\n", encoding="utf-8")
                return 127
            self.pid_thread = threading.Thread(target=self._pid_poll, name="R1_4PidPoll", daemon=True)
            self.pid_thread.start()
            self._append_jsonl(self.diag_dir / "watcher_events.jsonl", {
                "event": "WATCHER_STARTED",
                "startedAtUtc": utc_now(),
                "command": command,
            })
            assert self.logcat.stdout is not None
            for line in self.logcat.stdout:
                if self.stop_event.is_set():
                    break
                log.write(line)
                diagnostic = parse_diagnostic_record(line)
                if diagnostic:
                    event_id = int(diagnostic.get("eventId", -1))
                    stage = str(diagnostic.get("stage", ""))
                    phase = str(diagnostic.get("phase", ""))
                    if phase == "BEGIN":
                        self._start_timer(event_id, stage)
                    elif phase == "END":
                        self._finish_timer(event_id)
                event = classify_watch_event(line, self.package_name)
                if event:
                    self._trigger(event, line.strip())
            if self.logcat.poll() is None:
                self.logcat.terminate()
                try:
                    self.logcat.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    self.logcat.kill()
            self.stop_event.set()
            if self.pid_thread:
                self.pid_thread.join(timeout=3)
            with self.lock:
                timers = [timer for _, timer in self.pending.values()]
                self.pending.clear()
            for timer in timers:
                timer.cancel()
        for worker in self.capture_threads:
            worker.join()
        self.pool.shutdown(wait=True, cancel_futures=False)
        (self.diag_dir / "watcher_status.json").write_text(json.dumps({
            "status": "STOPPED",
            "stoppedAtUtc": utc_now(),
            "incidentCount": self.incident_count,
            "logcatExitCode": self.logcat.returncode if self.logcat else None,
        }, indent=2) + "\n", encoding="utf-8")
        return 0


def _pid_values(text: str) -> list[int]:
    values: list[int] = []
    for token in text.replace("\r", " ").split():
        if token.isdigit():
            values.append(int(token))
    return values


def _decode(value: str | bytes | None) -> str:
    if value is None:
        return ""
    return value.decode(errors="replace") if isinstance(value, bytes) else value


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", required=True)
    parser.add_argument("--test-package", required=True)
    parser.add_argument("--evidence-dir", required=True, type=Path)
    parser.add_argument("--expected-stop-file", type=Path)
    parser.add_argument("--max-incidents", type=int, default=10)
    args = parser.parse_args()
    watcher = AnrWatcher(
        serial=args.serial,
        package_name=args.package,
        test_package=args.test_package,
        evidence_dir=args.evidence_dir,
        expected_stop_file=args.expected_stop_file,
        max_incidents=args.max_incidents,
    )
    signal.signal(signal.SIGTERM, lambda _signum, _frame: watcher.request_stop())
    signal.signal(signal.SIGINT, lambda _signum, _frame: watcher.request_stop())
    return watcher.run()


if __name__ == "__main__":
    raise SystemExit(main())
