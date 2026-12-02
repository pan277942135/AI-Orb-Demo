#!/usr/bin/env python3
"""Run one API36 AVD session with a waitable emulator process and bounded evidence sampling."""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import signal
import shutil
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from typing import Any


API_LEVEL = 36
SYSTEM_IMAGE = "system-images;android-36;google_apis;x86_64"
EMULATOR_OPTIONS = [
    "-no-window", "-no-snapshot", "-noaudio", "-no-boot-anim",
    "-camera-back", "none", "-camera-front", "none",
]
SUPPORTED_GPU_RENDERERS = ("swiftshader", "swangle")
HOST_SAMPLE_SECONDS = 5.0
GUEST_SAMPLE_SECONDS = 15.0


def now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def write_json(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def run_capture(command: list[str], *, timeout: int = 20, input_text: str | None = None) -> dict[str, Any]:
    try:
        result = subprocess.run(
            command, input=input_text, text=True, capture_output=True,
            timeout=timeout, check=False,
        )
        return {
            "command": command,
            "returnCode": result.returncode,
            "stdout": result.stdout,
            "stderr": result.stderr,
        }
    except subprocess.TimeoutExpired as error:
        stdout = error.stdout or ""
        stderr = error.stderr or ""
        if isinstance(stdout, bytes):
            stdout = stdout.decode(errors="replace")
        if isinstance(stderr, bytes):
            stderr = stderr.decode(errors="replace")
        return {
            "command": command,
            "returnCode": 124,
            "stdout": stdout,
            "stderr": stderr,
            "timedOut": True,
        }
    except OSError as error:
        return {"command": command, "returnCode": 127, "stdout": "", "stderr": str(error)}


def proc_status(pid: int) -> dict[str, Any] | None:
    proc = Path(f"/proc/{pid}")
    try:
        raw_stat = (proc / "stat").read_text()
        tail = raw_stat[raw_stat.rfind(")") + 2 :].split()
        status_text = (proc / "status").read_text(errors="replace")
        status = {
            key: value.strip()
            for key, value in re.findall(r"^(Name|State|VmPeak|VmSize|VmRSS|VmSwap|Threads|Pid|PPid):\s*(.+)$", status_text, re.MULTILINE)
        }
        cmdline = [part.decode(errors="replace") for part in (proc / "cmdline").read_bytes().split(b"\0") if part]
        try:
            pss = re.search(r"^Pss:\s*(.+)$", (proc / "smaps_rollup").read_text(errors="replace"), re.MULTILINE)
            pss_value = pss.group(1).strip() if pss else "NOT_ACCESSIBLE"
        except OSError:
            pss_value = "NOT_ACCESSIBLE"
        try:
            exe = os.readlink(proc / "exe")
        except OSError:
            exe = "NOT_ACCESSIBLE"
        try:
            cgroup = (proc / "cgroup").read_text(errors="replace").strip().splitlines()
        except OSError:
            cgroup = ["NOT_ACCESSIBLE"]
        try:
            uptime_seconds = float(Path("/proc/uptime").read_text().split()[0])
            started_epoch = time.time() - uptime_seconds + int(tail[19]) / os.sysconf("SC_CLK_TCK")
            process_started_utc = datetime.fromtimestamp(started_epoch, timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
        except (OSError, ValueError, IndexError, AttributeError):
            process_started_utc = "NOT_ACCESSIBLE"
        return {
            "pid": pid,
            "ppid": int(tail[1]),
            "processGroup": int(tail[2]),
            "state": status.get("State", "UNKNOWN").split(" ", 1)[0],
            "startTimeTicks": int(tail[19]),
            "processStartTimeUtc": process_started_utc,
            "executablePath": exe,
            "commandLine": cmdline,
            "rss": status.get("VmRSS", "NOT_ACCESSIBLE"),
            "pss": pss_value,
            "vmSwap": status.get("VmSwap", "NOT_ACCESSIBLE"),
            "threadCount": status.get("Threads", "NOT_ACCESSIBLE"),
            "status": status,
            "cgroup": cgroup,
        }
    except (OSError, IndexError, ValueError):
        return None


def proc_table() -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for entry in Path("/proc").iterdir():
        if not entry.name.isdigit():
            continue
        row = proc_status(int(entry.name))
        if row:
            rows.append(row)
    return rows


def qemu_processes(port: int, avd_name: str) -> list[dict[str, Any]]:
    matches = []
    for row in proc_table():
        args = row["commandLine"]
        if not args or not any(Path(arg).name.startswith("qemu-system-") for arg in args[:2]):
            continue
        try:
            port_index = args.index("-port")
            avd_index = args.index("-avd")
            actual_port = int(args[port_index + 1])
            actual_avd = args[avd_index + 1]
        except (ValueError, IndexError):
            continue
        if actual_port == port and actual_avd == avd_name:
            matches.append(row)
    return matches


def cgroup_v2_ancestors(pid: int) -> list[dict[str, Any]]:
    try:
        lines = Path(f"/proc/{pid}/cgroup").read_text().splitlines()
    except OSError:
        return [{"status": "NOT_ACCESSIBLE", "pid": pid}]
    relative = next((line.split(":", 2)[2] for line in lines if line.startswith("0::")), None)
    if relative is None:
        return [{"status": "NOT_ACCESSIBLE", "reason": "cgroup-v2-path-not-found", "pid": pid}]
    mount = Path("/sys/fs/cgroup")
    candidate = (mount / relative.lstrip("/")).resolve()
    try:
        candidate.relative_to(mount.resolve())
    except ValueError:
        return [{"status": "NOT_ACCESSIBLE", "reason": "cgroup-path-escaped-mount", "pid": pid}]
    result = []
    metrics = (
        "memory.current", "memory.max", "memory.high", "memory.events",
        "memory.events.local", "memory.stat", "memory.pressure",
        "memory.swap.current", "memory.swap.max",
    )
    group = candidate
    while True:
        values: dict[str, Any] = {"path": str(group)}
        for name in metrics:
            try:
                values[name] = (group / name).read_text(errors="replace").strip()
            except OSError as error:
                values[name] = f"NOT_ACCESSIBLE:{error.__class__.__name__}"
        result.append(values)
        if group == mount.resolve() or group.parent == group:
            break
        group = group.parent
    return result


def host_memory_snapshot(qemu: list[dict[str, Any]], supervisor_pid: int) -> dict[str, Any]:
    try:
        meminfo = {
            key: int(value)
            for key, value in re.findall(r"^(MemTotal|MemAvailable|SwapTotal|SwapFree):\s+(\d+) kB$", Path("/proc/meminfo").read_text(), re.MULTILINE)
        }
    except OSError:
        meminfo = {"status": "NOT_ACCESSIBLE"}
    try:
        pressure = Path("/proc/pressure/memory").read_text().strip()
    except OSError as error:
        pressure = f"NOT_ACCESSIBLE:{error.__class__.__name__}"
    return {
        "sampledAt": now(),
        "meminfoKb": meminfo,
        "memoryPressure": pressure,
        "supervisorCgroups": cgroup_v2_ancestors(supervisor_pid),
        "qemuCgroups": cgroup_v2_ancestors(qemu[0]["pid"]) if qemu else [],
    }


def read_session_state(path: Path, session_id: str) -> dict[str, Any]:
    try:
        state = json.loads(path.read_text(encoding="utf-8"))
        if state.get("sessionId") == session_id:
            return state
    except (OSError, ValueError):
        pass
    return {}


def capture_crashpad(evidence_dir: Path, stdout_path: Path, stderr_path: Path) -> dict[str, Any]:
    text = "\n".join(
        path.read_text(errors="replace") for path in (stdout_path, stderr_path) if path.is_file()
    )
    logged_paths = re.findall(r"Storing crashdata in:\s*(\S+)", text)
    candidates = {Path(item) for item in logged_paths}
    for root in (Path("/tmp/android-runner"), Path.home() / ".android"):
        try:
            candidates.update(path for path in root.glob("*crash*") if "emu" in path.name.lower() or "crashpad" in path.name.lower())
        except OSError:
            continue
    entries = []
    for path in sorted(candidates, key=str):
        if not path.exists():
            entries.append({"path": str(path), "status": "MISSING"})
            continue
        if path.is_dir():
            files = []
            try:
                for child in path.rglob("*"):
                    if child.is_file():
                        try:
                            files.append({"path": str(child.relative_to(path)), "sizeBytes": child.stat().st_size})
                        except OSError:
                            files.append({"path": str(child.relative_to(path)), "status": "NOT_ACCESSIBLE"})
                    if len(files) >= 500:
                        break
                entries.append({"path": str(path), "status": "DIRECTORY_INDEXED", "files": files, "truncated": len(files) >= 500})
            except OSError as error:
                entries.append({"path": str(path), "status": "NOT_ACCESSIBLE", "reason": str(error)})
        else:
            try:
                entries.append({"path": str(path), "status": "FILE_INDEXED", "sizeBytes": path.stat().st_size})
            except OSError as error:
                entries.append({"path": str(path), "status": "NOT_ACCESSIBLE", "reason": str(error)})
    report = {
        "capturedAt": now(),
        "loggedCrashpadPaths": logged_paths,
        "entries": entries,
        "status": "INDEXED" if entries else "NOT_FOUND_IN_VISIBLE_LOCATIONS",
    }
    write_json(evidence_dir / "crashpad_index.json", report)
    return report


def qemu_exit_from_trace(prefix: Path, pid: int | None) -> tuple[int | None, str | None] | None:
    if pid is None:
        return None
    trace = Path(f"{prefix}.{pid}")
    try:
        lines = trace.read_text(errors="replace").splitlines()
    except OSError:
        return None
    for line in reversed(lines):
        exited = re.search(r"\+\+\+ exited with (\d+) \+\+\+", line)
        if exited:
            return int(exited.group(1)), None
        killed = re.search(r"\+\+\+ killed by (SIG[A-Z0-9]+)(?: \(.*\))? \+\+\+", line)
        if killed:
            return -int(getattr(signal, killed.group(1), 0)), killed.group(1)
    return None


def qemu_signal_detail_from_trace(prefix: Path, pid: int | None) -> dict[str, str] | None:
    if pid is None:
        return None
    try:
        lines = Path(f"{prefix}.{pid}").read_text(errors="replace").splitlines()
    except OSError:
        return None
    for line in reversed(lines):
        match = re.search(
            r"--- (SIG[A-Z0-9]+) \{si_signo=(SIG[A-Z0-9]+), si_code=([^,}]+)(?:, si_addr=([^}]+))?",
            line,
        )
        if match:
            detail = {"signal": match.group(1), "signalCode": match.group(3).strip()}
            if match.group(4):
                detail["faultAddress"] = match.group(4).strip()
            return detail
    return None


def qemu_process_tree_signal_details(prefix: Path) -> list[dict[str, str | int]]:
    details: list[dict[str, str | int]] = []
    for trace in sorted(prefix.parent.glob(prefix.name + ".*")):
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
                detail: dict[str, str | int] = {
                    "pidOrTid": int(trace.name.rsplit(".", 1)[-1]),
                    "signal": match.group(1),
                    "signalCode": match.group(3).strip(),
                }
                if match.group(4):
                    detail["faultAddress"] = match.group(4).strip()
                details.append(detail)
    return details


def signal_name_for_exit(
    traced_status: tuple[int | None, str | None] | None,
    return_code: int | None,
) -> str | None:
    if traced_status is not None:
        return traced_status[1]
    if return_code is None or return_code >= 0:
        return None
    try:
        return signal.Signals(-return_code).name
    except ValueError:
        return f"SIGNAL_{-return_code}"


def collect_kernel_diagnostics(path: Path) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as stream:
        for command in (["dmesg", "--ctime"], ["journalctl", "-k", "-b", "--no-pager"]):
            result = run_capture(command, timeout=15)
            output = "\n".join((result.get("stdout", ""), result.get("stderr", ""))).strip()
            stream.write(f"\n--- command={command!r} exit={result['returnCode']} captured_at={now()} ---\n")
            if result["returnCode"] != 0:
                stream.write(f"NOT_ACCESSIBLE exit={result['returnCode']}\n{output}\n")
            else:
                matches = [line for line in output.splitlines() if re.search(r"out of memory|oom-kill|killed process|segfault|general protection|qemu", line, re.IGNORECASE)]
                stream.write("\n".join(matches) if matches else "NO_MATCHING_KERNEL_DIAGNOSTICS\n")
                stream.write("\n")


def append_jsonl(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as stream:
        stream.write(json.dumps(value, separators=(",", ":"), default=str) + "\n")
        stream.flush()


class SessionMonitor:
    def __init__(self, *, evidence_dir: Path, session_id: str, avd_name: str, port: int,
                 launcher: subprocess.Popen[bytes], status_file: Path, package_name: str) -> None:
        self.evidence_dir = evidence_dir
        self.session_id = session_id
        self.avd_name = avd_name
        self.port = port
        self.launcher = launcher
        self.status_file = status_file
        self.package_name = package_name
        self.stop_event = threading.Event()
        self.shutdown_requested = False
        self.qemu_seen = False
        self.last_qemu: dict[str, Any] | None = None
        self.guest_logcat: subprocess.Popen[bytes] | None = None
        self.thread = threading.Thread(target=self._run, name=f"api36-monitor-{session_id}", daemon=True)
        self._guest_logcat_out = (evidence_dir / "guest_logcat.log").open("wb")
        self._guest_logcat_err = (evidence_dir / "guest_logcat_stderr.log").open("wb")

    def start(self) -> None:
        self.thread.start()

    def start_guest_logcat(self) -> None:
        if self.guest_logcat is not None:
            return
        adb = os.environ.get("ADB", "adb")
        self.guest_logcat = subprocess.Popen(
            [adb, "-s", f"emulator-{self.port}", "logcat", "-b", "all", "-v", "threadtime"],
            stdout=self._guest_logcat_out,
            stderr=self._guest_logcat_err,
            start_new_session=True,
        )
        write_json(self.evidence_dir / "guest_logcat_status.json", {
            "startedAt": now(), "pid": self.guest_logcat.pid,
            "command": [adb, "-s", f"emulator-{self.port}", "logcat", "-b", "all", "-v", "threadtime"],
        })

    def set_shutdown_requested(self) -> None:
        self.shutdown_requested = True
        state = read_session_state(self.status_file, self.session_id)
        state.update({"sessionId": self.session_id, "shutdownRequested": True, "shutdownRequestedAt": now()})
        write_json(self.status_file, state)

    def stop(self) -> None:
        self.stop_event.set()
        self.thread.join(timeout=10)
        if self.guest_logcat is not None and self.guest_logcat.poll() is None:
            self.guest_logcat.terminate()
            try:
                self.guest_logcat.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.guest_logcat.kill()
                self.guest_logcat.wait(timeout=5)
        self._guest_logcat_out.close()
        self._guest_logcat_err.close()

    def _guest_snapshot(self) -> dict[str, Any]:
        adb = os.environ.get("ADB", "adb")
        serial = f"emulator-{self.port}"
        state = run_capture([adb, "-s", serial, "get-state"], timeout=3)
        result: dict[str, Any] = {"sampledAt": now(), "adbState": (state.get("stdout") or state.get("stderr", "")).strip(), "adbExitCode": state["returnCode"]}
        if state["returnCode"] != 0 or state.get("stdout", "").strip() != "device":
            return result
        for name, command in (
            ("activity", [adb, "-s", serial, "shell", "dumpsys", "activity", "activities"]),
            ("process", [adb, "-s", serial, "shell", "pidof", self.package_name]),
            ("appMeminfo", [adb, "-s", serial, "shell", "dumpsys", "meminfo", self.package_name]),
            ("surfaceFlinger", [adb, "-s", serial, "shell", "dumpsys", "SurfaceFlinger", "--display-id"]),
        ):
            timeout = 6 if name == "appMeminfo" else 4
            captured = run_capture(command, timeout=timeout)
            value = (captured.get("stdout", "") + captured.get("stderr", "")).strip()
            if name == "activity":
                result[name] = [line.strip() for line in value.splitlines() if re.search(r"ResumedActivity|mResumedActivity|topResumedActivity", line)][:10]
            elif name == "appMeminfo":
                result[name] = [line.strip() for line in value.splitlines() if re.search(r"TOTAL PSS|Native Heap|Dalvik Heap|TOTAL RSS", line, re.IGNORECASE)][:20]
            elif name == "surfaceFlinger":
                result[name] = [line.strip() for line in value.splitlines() if re.search(r"GLES|OpenGL|display", line, re.IGNORECASE)][:20]
            else:
                result[name] = value
            result[f"{name}ExitCode"] = captured["returnCode"]
        return result

    def _run(self) -> None:
        sample = 0
        last_guest = 0.0
        while not self.stop_event.is_set():
            sample += 1
            qemus = qemu_processes(self.port, self.avd_name)
            if qemus:
                self.qemu_seen = True
                self.last_qemu = qemus[0]
            qemu_receipt = {
                "alive": bool(qemus),
                "count": len(qemus),
                "processes": qemus,
                "observedAt": now(),
            }
            append_jsonl(self.evidence_dir / "emulator_process_timeline.jsonl", {
                "sessionId": self.session_id,
                "sample": sample,
                "sampledAt": now(),
                "launcherPid": self.launcher.pid,
                "launcherReturnCode": self.launcher.poll(),
                "qemuProcess": qemu_receipt,
                "shutdownRequested": self.shutdown_requested,
            })
            memory = host_memory_snapshot(qemus, os.getpid())
            append_jsonl(self.evidence_dir / "host_memory_timeline.jsonl", memory)
            self._append_cgroup_details(memory)
            self._append_host_pressure(memory)
            self._append_process_tree(qemus)
            launcher_alive = self.launcher.poll() is None
            qemu_alive = bool(qemus) or (not self.qemu_seen and launcher_alive)
            unexpected_exit = (
                (self.qemu_seen and not qemus) or (not launcher_alive and not qemus)
            ) and not self.shutdown_requested
            state = {
                "sessionId": self.session_id,
                "sampledAt": now(),
                "avdName": self.avd_name,
                "port": self.port,
                "launcherPid": self.launcher.pid,
                "launcherReturnCode": self.launcher.poll(),
                "processAlive": qemu_alive,
                "unexpectedExit": unexpected_exit,
                "qemuProcess": {
                    "alive": bool(qemus),
                    "observedBefore": self.qemu_seen,
                    "matchedQemuCount": len(qemus),
                    "processes": qemus,
                },
                "shutdownRequested": self.shutdown_requested,
            }
            write_json(self.status_file, state)
            if sample % 3 == 0 or self.launcher.poll() is not None:
                guest = self._guest_snapshot()
                append_jsonl(self.evidence_dir / "guest_metrics.jsonl", {"sessionId": self.session_id, **guest})
                if guest.get("adbState") == "device":
                    self.start_guest_logcat()
                elif guest.get("adbState"):
                    write_json(self.evidence_dir / "adb_devices_at_disconnect.json", run_capture([os.environ.get("ADB", "adb"), "devices", "-l"], timeout=5))
            if unexpected_exit:
                append_jsonl(self.evidence_dir / "emulator_process_timeline.jsonl", {
                    "sessionId": self.session_id, "sampledAt": now(), "event": "UNEXPECTED_PROCESS_DISAPPEARANCE",
                    "launcherReturnCode": self.launcher.poll(), "lastQemuProcess": self.last_qemu,
                })
            self.stop_event.wait(HOST_SAMPLE_SECONDS)

    def _append_cgroup_details(self, memory: dict[str, Any]) -> None:
        for label, key in (("supervisor", "supervisorCgroups"), ("qemu", "qemuCgroups")):
            groups = memory.get(key, [])
            for group in groups:
                prefix = f"[{memory['sampledAt']}] [{label}] {group.get('path', group.get('status', 'UNKNOWN'))}"
                for metric in ("memory.current", "memory.max", "memory.high", "memory.events", "memory.events.local", "memory.stat", "memory.pressure", "memory.swap.current", "memory.swap.max"):
                    value = group.get(metric)
                    if value is not None:
                        suffix = "\n" + "\n".join("  " + line for line in str(value).splitlines())
                        with (self.evidence_dir / ("cgroup_memory_events.log" if "events" in metric else "cgroup_memory_stat.log")).open("a", encoding="utf-8") as stream:
                            stream.write(f"{prefix} {metric}={suffix}\n")

    def _append_host_pressure(self, memory: dict[str, Any]) -> None:
        with (self.evidence_dir / "host_memory_pressure.log").open("a", encoding="utf-8") as stream:
            stream.write(f"[{memory['sampledAt']}] {memory.get('memoryPressure', 'NOT_ACCESSIBLE')}\n")

    def _append_process_tree(self, qemus: list[dict[str, Any]]) -> None:
        result = run_capture(["ps", "-eo", "pid,ppid,pgid,sid,lstart,rss,vsz,%mem,stat,args", "--sort=-rss"], timeout=6)
        text = result.get("stdout", "")
        lines = text.splitlines()
        selected = [line for line in lines[:26]]
        pids = {str(row["pid"]) for row in qemus}
        for line in lines[1:]:
            if any(re.search(rf"\b{pid}\b", line) for pid in pids):
                selected.append(line)
        with (self.evidence_dir / "host_process_tree.log").open("a", encoding="utf-8") as stream:
            stream.write(f"\n--- {now()} exit={result['returnCode']} ---\n")
            stream.write("\n".join(dict.fromkeys(selected)))
            stream.write("\n")


def wait_for_boot(process: subprocess.Popen[bytes], monitor: SessionMonitor, *, port: int,
                  timeout_seconds: int, evidence_dir: Path) -> tuple[bool, str]:
    adb = os.environ.get("ADB", "adb")
    serial = f"emulator-{port}"
    deadline = time.monotonic() + timeout_seconds
    last_state = "WAITING_FOR_ADB"
    while time.monotonic() < deadline:
        code = process.poll()
        if code is not None and not qemu_processes(port, os.environ.get("AVD_NAME", "")):
            return False, f"EMULATOR_PROCESS_EXIT_DURING_BOOT:{code}"
        session_state = read_session_state(monitor.status_file, monitor.session_id)
        if session_state.get("unexpectedExit") is True:
            return False, "EMULATOR_PROCESS_EXIT_DURING_BOOT:matching-QEMU-disappeared"
        state = run_capture([adb, "-s", serial, "get-state"], timeout=4)
        if state["returnCode"] == 0 and state.get("stdout", "").strip() == "device":
            monitor.start_guest_logcat()
            boot = run_capture([adb, "-s", serial, "shell", "getprop", "sys.boot_completed"], timeout=5)
            last_state = (boot.get("stdout") or boot.get("stderr", "")).strip()
            if boot["returnCode"] == 0 and last_state == "1":
                break
        else:
            last_state = (state.get("stdout") or state.get("stderr", "")).strip() or f"ADB_EXIT_{state['returnCode']}"
        time.sleep(2)
    else:
        return False, f"EMULATOR_BOOT_TIMEOUT:last_state={last_state}"

    # Match the validated action's post-boot device configuration.
    for command in (
        [adb, "-s", serial, "shell", "input", "keyevent", "82"],
        [adb, "-s", serial, "shell", "settings", "put", "global", "window_animation_scale", "0.0"],
        [adb, "-s", serial, "shell", "settings", "put", "global", "transition_animation_scale", "0.0"],
        [adb, "-s", serial, "shell", "settings", "put", "global", "animator_duration_scale", "0.0"],
    ):
        result = run_capture(command, timeout=10)
        append_jsonl(evidence_dir / "emulator_bootstrap_commands.jsonl", result)
        if result["returnCode"] != 0:
            return False, f"EMULATOR_BOOTSTRAP_COMMAND_FAILED:{command}:{result['returnCode']}"
    return True, "sys.boot_completed=1"


def stop_emulator(process: subprocess.Popen[bytes], monitor: SessionMonitor, *, port: int,
                  evidence_dir: Path) -> int | None:
    serial = f"emulator-{port}"
    adb = os.environ.get("ADB", "adb")
    qemus = qemu_processes(port, monitor.avd_name)
    if monitor.qemu_seen and not qemus and process.poll() is None:
        monitor.set_shutdown_requested()
        write_json(evidence_dir / "emulator_shutdown_wait.json", {
            "at": now(), "status": "MATCHED_QEMU_ALREADY_EXITED", "signal": "SIGTERM",
        })
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            return process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            try:
                return process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                return process.poll()
    if process.poll() is None or qemus:
        monitor.set_shutdown_requested()
        state = run_capture([adb, "-s", serial, "get-state"], timeout=4)
        if state["returnCode"] == 0 and state.get("stdout", "").strip() == "device":
            command = run_capture([adb, "-s", serial, "emu", "kill"], timeout=15)
            write_json(evidence_dir / "emulator_shutdown_request.json", command)
        else:
            write_json(evidence_dir / "emulator_shutdown_request.json", {
                "requestedAt": now(), "adbState": state,
                "method": "PROCESS_SIGNAL_FALLBACK", "status": "ADB_NOT_READY",
            })
        try:
            if process.poll() is None:
                process.wait(timeout=35)
            else:
                deadline = time.monotonic() + 35
                while qemu_processes(port, monitor.avd_name) and time.monotonic() < deadline:
                    time.sleep(1)
        except subprocess.TimeoutExpired:
            write_json(evidence_dir / "emulator_shutdown_wait.json", {
                "at": now(), "status": "LAUNCHER_WAIT_TIMEOUT", "signal": "SIGTERM",
            })
        if qemu_processes(port, monitor.avd_name):
            write_json(evidence_dir / "emulator_shutdown_wait.json", {
                "at": now(), "status": "QEMU_STILL_ALIVE_AFTER_ADB_KILL", "signal": "SIGTERM",
            })
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            deadline = time.monotonic() + 10
            while qemu_processes(port, monitor.avd_name) and time.monotonic() < deadline:
                time.sleep(0.5)
            if qemu_processes(port, monitor.avd_name):
                write_json(evidence_dir / "emulator_shutdown_wait.json", {
                    "at": now(), "status": "QEMU_SURVIVED_SIGTERM", "signal": "SIGKILL",
                })
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            if process.poll() is None:
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    pass
    return process.poll()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--avd-name", required=True)
    parser.add_argument("--evidence-dir", type=Path, required=True)
    parser.add_argument("--session-id", required=True)
    parser.add_argument("--port", type=int, default=5554)
    parser.add_argument("--boot-timeout-seconds", type=int, default=600)
    parser.add_argument("--workload-timeout-seconds", type=int, default=1500)
    parser.add_argument("--gpu-renderer", choices=SUPPORTED_GPU_RENDERERS, default="swiftshader")
    parser.add_argument("workload", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if args.workload and args.workload[0] == "--":
        args.workload = args.workload[1:]
    if not args.workload:
        parser.error("workload command is required after --")

    evidence_dir = args.evidence_dir.resolve()
    evidence_dir.mkdir(parents=True, exist_ok=True)
    session_key = re.sub(r"[^A-Za-z0-9_.-]", "_", args.session_id)
    runner_temp = Path(os.environ.get("RUNNER_TEMP", "/tmp")).expanduser().resolve()
    android_user_home = runner_temp / f"r1_3_android_user_{session_key}"
    avd_home = android_user_home / "avd"
    # Give each session a clean Android user home and align the CLI tools'
    # user-home and AVD-home contracts. Newer command-line tools consult
    # ANDROID_USER_HOME while older emulator tools consult ANDROID_AVD_HOME;
    # inherited runner values can otherwise make avdmanager report success
    # while writing config.ini somewhere the emulator cannot see.
    android_user_home.mkdir(parents=True, exist_ok=True)
    avd_home.mkdir(parents=True, exist_ok=True)
    os.environ["ANDROID_USER_HOME"] = str(android_user_home)
    os.environ["ANDROID_AVD_HOME"] = str(avd_home)
    os.environ["AVD_NAME"] = args.avd_name
    os.environ["EMULATOR_PORT"] = str(args.port)
    os.environ["ANDROID_SERIAL"] = f"emulator-{args.port}"
    os.environ["R13_SESSION_DIR"] = str(evidence_dir)
    status_file = evidence_dir / "emulator_process_status.json"
    os.environ["API36_EMULATOR_STATE_FILE"] = str(status_file)
    android_home = Path(os.environ["ANDROID_HOME"])
    avdmanager = android_home / "cmdline-tools" / "latest" / "bin" / "avdmanager"
    emulator = android_home / "emulator" / "emulator"
    adb = android_home / "platform-tools" / "adb"
    env = os.environ.copy()
    env["ADB"] = str(adb)
    os.environ["ADB"] = str(adb)

    create = run_capture([
        str(avdmanager), "create", "avd", "--force", "-n", args.avd_name,
        "--package", SYSTEM_IMAGE, "--device", "pixel_2",
    ], timeout=180, input_text="no\n")
    create["androidUserHome"] = str(android_user_home)
    create["androidAvdHome"] = str(avd_home)
    write_json(evidence_dir / "avdmanager_create.json", create)
    if create["returnCode"] != 0:
        write_json(status_file, {
            "sessionId": args.session_id, "avdName": args.avd_name,
            "processAlive": False, "failureStage": "AVD_CREATE",
            "lastSuccessfulStage": "SESSION_INITIALIZED",
            "classification": "EMULATOR_CONFIGURATION_FAILURE", "result": create,
        })
        return 30

    listing = run_capture([str(avdmanager), "list", "avd"], timeout=60)
    listing["androidUserHome"] = str(android_user_home)
    listing["androidAvdHome"] = str(avd_home)
    write_json(evidence_dir / "avdmanager_list_avd.json", listing)
    config_path = avd_home / f"{args.avd_name}.avd" / "config.ini"
    discovered_paths = re.findall(r"(?m)^\s*Path:\s*(.+?)\s*$", listing.get("stdout", ""))
    for raw_path in discovered_paths:
        discovered = Path(raw_path).expanduser()
        candidate = discovered if discovered.name == "config.ini" else discovered / "config.ini"
        if candidate.is_file():
            config_path = candidate.resolve()
            avd_home = config_path.parent.parent
            android_user_home = avd_home.parent
            os.environ["ANDROID_USER_HOME"] = str(android_user_home)
            os.environ["ANDROID_AVD_HOME"] = str(avd_home)
            break
    write_json(evidence_dir / "avd_location.json", {
        "avdName": args.avd_name,
        "androidUserHome": str(android_user_home),
        "androidAvdHome": str(avd_home),
        "expectedConfigPath": str(config_path),
        "configExists": config_path.is_file(),
        "avdmanagerListExitCode": listing["returnCode"],
        "avdmanagerListedPaths": discovered_paths,
    })
    if not config_path.is_file():
        write_json(status_file, {
            "sessionId": args.session_id,
            "avdName": args.avd_name,
            "processAlive": False,
            "failureStage": "AVD_CONFIGURE",
            "lastSuccessfulStage": "AVD_MANAGER_CREATE",
            "classification": "EMULATOR_CONFIGURATION_FAILURE",
            "expectedConfigPath": str(config_path),
            "avdmanagerListExitCode": listing["returnCode"],
            "avdmanagerListedPaths": discovered_paths,
        })
        return 31

    config = run_capture([
        sys.executable,
        str(Path(__file__).with_name("configure_api36_avd.py")),
        str(evidence_dir / "avd"),
        args.avd_name,
    ], timeout=30)
    (evidence_dir / "avd").mkdir(parents=True, exist_ok=True)
    write_json(evidence_dir / "avd" / "config-command.json", config)
    if config["returnCode"] != 0:
        write_json(status_file, {
            "sessionId": args.session_id, "avdName": args.avd_name,
            "processAlive": False, "failureStage": "AVD_CONFIGURE",
            "lastSuccessfulStage": "AVD_MANAGER_CREATE",
            "classification": "EMULATOR_CONFIGURATION_FAILURE", "result": config,
        })
        return 31

    emulator_options = ["-gpu", args.gpu_renderer, *EMULATOR_OPTIONS]
    emulator_command = [str(emulator), "-port", str(args.port), "-avd", args.avd_name, *emulator_options]
    tracer = shutil.which("strace")
    tracer_preflight = run_capture([tracer, "-e", "trace=exit", "--", "true"], timeout=10) if tracer else {
        "command": [], "returnCode": 127, "stdout": "", "stderr": "strace is not installed",
    }
    write_json(evidence_dir / "strace_preflight.json", tracer_preflight)
    if tracer_preflight["returnCode"] != 0:
        tracer = None
    trace_prefix = evidence_dir / "emulator_strace.log"
    if tracer:
        command = [
            tracer, "-ff", "-tt", "-e", "trace=execve,fork,vfork,wait4,waitid,exit,exit_group",
            "-e", "signal=SIGSEGV,SIGABRT,SIGKILL,SIGTERM,SIGINT,SIGBUS,SIGILL,SIGFPE",
            "-o", str(trace_prefix), "--", *emulator_command,
        ]
    else:
        command = emulator_command
    write_json(evidence_dir / "emulator_command.json", {
        "sessionId": args.session_id,
        "command": command,
        "emulatorCommand": emulator_command,
        "processStatusTracer": "strace process/signal trace" if tracer else "NOT_AVAILABLE",
        "cwd": str(Path.cwd()),
        "startedAt": now(),
        "avdName": args.avd_name,
        "port": args.port,
        "androidUserHome": str(android_user_home),
        "androidAvdHome": str(avd_home),
        "systemImage": SYSTEM_IMAGE,
        "gpuRenderer": args.gpu_renderer,
        "hardware": {"cpu": 4, "ram": "4096M", "heap": "576M", "display": "360x640@160"},
        "options": emulator_options,
    })
    stdout = (evidence_dir / "emulator_stdout.log").open("wb")
    stderr = (evidence_dir / "emulator_stderr.log").open("wb")
    started_at = now()
    try:
        launcher = subprocess.Popen(command, stdout=stdout, stderr=stderr, env=env, start_new_session=True)
    except OSError as error:
        stdout.close()
        stderr.close()
        write_json(status_file, {
            "sessionId": args.session_id, "avdName": args.avd_name,
            "processAlive": False, "failureStage": "EMULATOR_LAUNCH",
            "lastSuccessfulStage": "AVD_CONFIGURE",
            "classification": "EMULATOR_PROCESS_EXIT", "error": str(error),
        })
        return 32

    monitor = SessionMonitor(
        evidence_dir=evidence_dir, session_id=args.session_id, avd_name=args.avd_name,
        port=args.port, launcher=launcher, status_file=status_file,
        package_name="com.aistudio.aiorbdemo.vxkrmq",
    )
    monitor.start()
    boot_ok, boot_message = wait_for_boot(
        launcher, monitor, port=args.port, timeout_seconds=args.boot_timeout_seconds,
        evidence_dir=evidence_dir,
    )
    write_json(evidence_dir / "emulator_boot_result.json", {
        "sessionId": args.session_id, "startedAt": started_at, "finishedAt": now(),
        "passed": boot_ok, "message": boot_message, "launcherPid": launcher.pid,
        "qemuProcess": qemu_processes(args.port, args.avd_name),
    })
    workload_status: int | None = None
    workload_started = False
    workload_aborted_for_qemu_exit = False
    if boot_ok:
        workload_env = os.environ.copy()
        workload_env.update({
            "ANDROID_SERIAL": f"emulator-{args.port}",
            "EMULATOR_PORT": str(args.port),
            "AVD_NAME": args.avd_name,
            "R13_SESSION_DIR": str(evidence_dir),
            "API36_EMULATOR_STATE_FILE": str(status_file),
            "API36_EMULATOR_SESSION_ID": args.session_id,
            "API36_GPU_RENDERER": args.gpu_renderer,
        })
        workload_path = evidence_dir / "workload.log"
        workload_err_path = evidence_dir / "workload_stderr.log"
        with workload_path.open("wb") as workload_out, workload_err_path.open("wb") as workload_err:
            workload = subprocess.Popen(
                args.workload, cwd=Path.cwd(), env=workload_env,
                stdout=workload_out, stderr=workload_err, start_new_session=True,
            )
            workload_started = True
            deadline = time.monotonic() + args.workload_timeout_seconds
            while workload.poll() is None and time.monotonic() < deadline:
                if monitor.qemu_seen and not qemu_processes(args.port, args.avd_name):
                    append_jsonl(evidence_dir / "session_events.jsonl", {
                        "at": now(), "event": "QEMU_EXITED_WHILE_WORKLOAD_RUNNING",
                        "launcherReturnCode": launcher.poll(),
                    })
                    workload_aborted_for_qemu_exit = True
                    try:
                        os.killpg(workload.pid, signal.SIGTERM)
                        workload.wait(timeout=10)
                    except (ProcessLookupError, subprocess.TimeoutExpired):
                        try:
                            os.killpg(workload.pid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                        try:
                            workload.wait(timeout=5)
                        except subprocess.TimeoutExpired:
                            pass
                    workload_status = 41
                    break
                time.sleep(1)
            if workload.poll() is None and not workload_aborted_for_qemu_exit:
                append_jsonl(evidence_dir / "session_events.jsonl", {"at": now(), "event": "WORKLOAD_TIMEOUT", "timeoutSeconds": args.workload_timeout_seconds})
                try:
                    os.killpg(workload.pid, signal.SIGTERM)
                    workload.wait(timeout=10)
                except (ProcessLookupError, subprocess.TimeoutExpired):
                    try:
                        os.killpg(workload.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    workload.wait(timeout=10)
                workload_status = 124
            elif workload_aborted_for_qemu_exit:
                pass
            else:
                workload_status = workload.returncode
    else:
        append_jsonl(evidence_dir / "session_events.jsonl", {"at": now(), "event": "WORKLOAD_NOT_RUN", "reason": boot_message})

    qemu_before_shutdown = qemu_processes(args.port, args.avd_name)
    monitored_state = read_session_state(status_file, args.session_id)
    process_exited_unexpectedly = bool(monitored_state.get("unexpectedExit")) or (
        monitor.qemu_seen and not qemu_before_shutdown
    ) or (not qemu_before_shutdown and launcher.poll() is not None)
    launcher_return_before_shutdown = launcher.poll()
    qemu_pid_for_trace = (
        qemu_before_shutdown[0]["pid"] if qemu_before_shutdown
        else (monitor.last_qemu or {}).get("pid")
    )
    traced_qemu_exit = qemu_exit_from_trace(trace_prefix, qemu_pid_for_trace) if process_exited_unexpectedly else None
    exit_code = stop_emulator(launcher, monitor, port=args.port, evidence_dir=evidence_dir)
    monitor.stop()
    stdout.close()
    stderr.close()
    collect_kernel_diagnostics(evidence_dir / "kernel_diagnostics.log")
    crashpad = capture_crashpad(evidence_dir, evidence_dir / "emulator_stdout.log", evidence_dir / "emulator_stderr.log")
    qemu_after_shutdown = qemu_processes(args.port, args.avd_name)
    traced_after_shutdown = qemu_exit_from_trace(trace_prefix, qemu_pid_for_trace)
    traced_status = traced_qemu_exit or traced_after_shutdown
    if traced_status is not None:
        actual_qemu_return_code, signal_name = traced_status
        exit_status_kind = "STRACE_QEMU_PROCESS_STATUS"
    elif launcher.pid == (qemu_before_shutdown[0]["pid"] if qemu_before_shutdown else None):
        actual_qemu_return_code = exit_code
        exit_status_kind = "QEMU_PROCESS_WAIT_STATUS"
    elif qemu_before_shutdown and launcher.pid != qemu_before_shutdown[0]["pid"]:
        actual_qemu_return_code = None
        exit_status_kind = "LAUNCHER_STATUS_ONLY_QEMU_WAIT_STATUS_UNAVAILABLE"
    elif launcher_return_before_shutdown is not None:
        actual_qemu_return_code = launcher_return_before_shutdown
        exit_status_kind = "LAUNCHER_EXIT_WITHOUT_MATCHED_QEMU"
    else:
        actual_qemu_return_code = exit_code
        exit_status_kind = "PROCESS_STATUS_UNRESOLVED"
    signal_name = signal_name_for_exit(traced_status, actual_qemu_return_code)
    signal_detail = qemu_signal_detail_from_trace(trace_prefix, qemu_pid_for_trace)
    signal_tree_details = qemu_process_tree_signal_details(trace_prefix)
    unexpected_qemu_exit = process_exited_unexpectedly or (
        actual_qemu_return_code not in (None, 0) and not monitor.shutdown_requested
    )
    classification = (
        "EXPECTED_SHUTDOWN" if not unexpected_qemu_exit and workload_status == 0
        else "EMULATOR_PROCESS_EXIT" if unexpected_qemu_exit
        else "BOOT_FAILURE" if not boot_ok
        else "WORKLOAD_FAILURE" if workload_status not in (None, 0)
        else "UNKNOWN_RUNTIME_FAILURE"
    )
    exit_receipt = {
        "sessionId": args.session_id,
        "avdName": args.avd_name,
        "startedAt": started_at,
        "finishedAt": now(),
        "launcherPid": launcher.pid,
        "launcherReturnCode": exit_code,
        "launcherExitedBeforeShutdownRequest": process_exited_unexpectedly,
        "qemuPidAtLastSample": monitor.last_qemu.get("pid") if monitor.last_qemu else None,
        "qemuProcessBeforeShutdown": qemu_before_shutdown,
        "qemuProcessAfterShutdown": qemu_after_shutdown,
        "qemuExitCode": actual_qemu_return_code,
        "qemuExitSignal": signal_name,
        "qemuSignalDetail": signal_detail,
        "qemuProcessTreeSignalDetails": signal_tree_details,
        "qemuExitStatusKind": exit_status_kind,
        "gpuRenderer": args.gpu_renderer,
        "classification": classification,
        "workloadCommand": args.workload,
        "processStatusTracer": "strace process/signal trace" if tracer else "NOT_AVAILABLE",
        "workloadStarted": workload_started,
        "workloadExitCode": workload_status,
        "workloadAbortedForQemuExit": workload_aborted_for_qemu_exit,
        "emulatorBootPassed": boot_ok,
        "bootMessage": boot_message,
        "crashpad": crashpad,
        "lastQemuState": monitor.last_qemu,
        "shutdownRequested": monitor.shutdown_requested,
    }
    write_json(evidence_dir / "emulator_exit_status.json", exit_receipt)
    write_json(status_file, {
        "sessionId": args.session_id,
        "sampledAt": now(),
        "processAlive": bool(qemu_after_shutdown),
        "unexpectedExit": unexpected_qemu_exit,
        "shutdownRequested": monitor.shutdown_requested,
        "qemuProcess": {"alive": bool(qemu_after_shutdown), "processes": qemu_after_shutdown},
        "exitStatus": exit_receipt,
    })
    if workload_status not in (0, None):
        return workload_status
    if not boot_ok or unexpected_qemu_exit:
        return 40
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
