#!/usr/bin/env python3
"""Split API36 kill-3 ART thread dumps into role-specific evidence files."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
from typing import Any


THREAD_HEADER = re.compile(r'"([^"]+)"\s+prio=')
THREAD_STATE_LINE = re.compile(
    r"^\s*\d{2}-\d{2}\s+[\d:.]+\s+(\d+)\s+(\d+)\s+[VDIWEF]\s+THREAD_STATE:\s?(.*)$"
)
THREAD_STATE_HEADER = re.compile(r"^Thread\[(.*?),\s*\d+,\s*[^\]]+\]$")
PID_PREFIX = re.compile(r"^\s*\d{2}-\d{2}\s+[\d:.]+\s+(\d+)\s+\d+\s+[VDIWEF]\b")
DIAGNOSTIC_JSON = re.compile(r"R1_4_DIAGNOSTIC[^\{]*(\{.*\})")


def _json_lines(path: Path) -> list[dict[str, Any]]:
    rows = []
    if not path.is_file():
        return rows
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        try:
            value = json.loads(line)
        except ValueError:
            continue
        if isinstance(value, dict):
            rows.append(value)
    return rows


def diagnostic_pids(log_path: Path) -> set[int]:
    values: set[int] = set()
    if not log_path.is_file():
        return values
    for line in log_path.read_text(encoding="utf-8", errors="replace").splitlines():
        match = DIAGNOSTIC_JSON.search(line)
        if not match:
            continue
        try:
            pid = int(json.loads(match.group(1)).get("pid", 0))
        except (ValueError, TypeError):
            continue
        if pid > 0:
            values.add(pid)
    return values


def parse_thread_blocks(log_path: Path) -> list[dict[str, Any]]:
    blocks: list[dict[str, Any]] = []
    current_lines: list[str] = []
    current_name: str | None = None
    current_pid: int | None = None
    current_tid: int | None = None
    dump_active = False
    thread_state_active = False

    def flush() -> None:
        nonlocal current_lines, current_name, current_pid, current_tid
        if current_name is not None and current_lines:
            blocks.append({
                "name": current_name,
                "pid": current_pid,
                "tid": current_tid,
                "text": "\n".join(current_lines),
            })
        current_lines = []
        current_name = None
        current_pid = None
        current_tid = None

    if not log_path.is_file():
        return blocks
    for line in log_path.read_text(encoding="utf-8", errors="replace").splitlines():
        thread_state = THREAD_STATE_LINE.match(line)
        if thread_state:
            if not thread_state_active:
                flush()
                dump_active = False
                thread_state_active = True
            body = thread_state.group(3).strip()
            state_header = THREAD_STATE_HEADER.match(body)
            if state_header:
                flush()
                current_name = state_header.group(1)
                current_pid = int(thread_state.group(1))
                current_tid = int(thread_state.group(2))
                current_lines = [body]
            elif current_name is not None:
                current_lines.append(body)
            continue
        if thread_state_active:
            flush()
            thread_state_active = False

        if "DALVIK THREADS" in line or "ART THREAD DUMP" in line.upper():
            flush()
            dump_active = True
            continue
        end_match = re.search(r"----- end (\d+) -----", line)
        if end_match:
            flush()
            dump_active = False
            continue
        header = THREAD_HEADER.search(line)
        if header:
            if not dump_active:
                # Some Android releases omit the banner but still use the canonical header.
                dump_active = True
            flush()
            current_name = header.group(1)
            pid_match = PID_PREFIX.match(line)
            current_pid = int(pid_match.group(1)) if pid_match else None
            if pid_match:
                fields = line.split()
                current_tid = int(fields[3]) if len(fields) > 3 and fields[3].isdigit() else None
            current_lines = [line]
            continue
        if dump_active and current_name is not None:
            current_lines.append(line)
    flush()
    return blocks


def _write_blocks(path: Path, blocks: list[dict[str, Any]], expected: str) -> None:
    if blocks:
        text = "\n\n".join(block["text"] for block in blocks)
    else:
        text = f"{expected}\nNo matching ART thread block was extractable. Inspect logcat_all.txt and incident debuggerd outputs.\n"
    path.write_text(text.rstrip() + "\n", encoding="utf-8")


def extract(evidence_root: Path) -> dict[str, Any]:
    diagnostics = evidence_root / "anr_diagnostics"
    runtime = evidence_root / "runtime_logs"
    log_paths = [runtime / "logcat_all.txt", runtime / "logcat_final_snapshot.txt"]
    blocks = [block for path in log_paths for block in parse_thread_blocks(path)]
    app_pids = diagnostic_pids(runtime / "logcat_all.txt") | diagnostic_pids(runtime / "logcat_final_snapshot.txt")
    watcher_rows = _json_lines(diagnostics / "watcher_events.jsonl")
    test_pids = {
        int(pid)
        for row in watcher_rows
        for pid in row.get("cachedPids", {}).get("instrumentation", [])
        if str(pid).isdigit()
    }
    app_main = [block for block in blocks if block["name"].lower() == "main" and block["pid"] in app_pids]
    gl = [block for block in blocks if "glthread" in block["name"].lower() and block["pid"] in app_pids]
    render = [block for block in blocks if "renderthread" in block["name"].lower() and block["pid"] in app_pids]
    workers = [
        block for block in blocks
        if block["pid"] in app_pids and any(token in block["name"].lower() for token in (
            "waterworldassetstaging", "transitionpreparation", "capture", "evidence", "transitionattemptjournal",
        ))
    ]
    instrumentation = [
        block for block in blocks
        if (
            block["pid"] in test_pids and block["name"].lower() in {"main", "instr"}
        ) or (
            block["pid"] in app_pids
            and (block["name"].lower().startswith("instr:")
                 or block["name"].lower() == "instrumentationconnectionthread")
        )
    ]
    diagnostics.mkdir(parents=True, exist_ok=True)
    _write_blocks(diagnostics / "app_main_thread.txt", app_main, "APP_MAIN_THREAD_STACK_NOT_CAPTURED")
    _write_blocks(diagnostics / "gl_thread.txt", gl, "GL_THREAD_STACK_NOT_CAPTURED")
    _write_blocks(diagnostics / "render_thread.txt", render, "RENDER_THREAD_STACK_NOT_CAPTURED")
    _write_blocks(diagnostics / "instrumentation_thread.txt", instrumentation, "INSTRUMENTATION_THREAD_STACK_NOT_CAPTURED")
    _write_blocks(diagnostics / "asset_capture_evidence_threads.txt", workers, "APP_WORKER_THREAD_STACK_NOT_CAPTURED")

    debuggerd_paths = sorted(diagnostics.glob("incident_*/**/debuggerd_backtrace.txt"))
    if debuggerd_paths:
        native_text = "\n\n".join(
            f"===== {path.relative_to(evidence_root)} =====\n{path.read_text(encoding='utf-8', errors='replace')}"
            for path in debuggerd_paths
        )
    else:
        native_text = "NATIVE_BACKTRACE_NOT_CAPTURED\nNo incident debuggerd backtrace file was available.\n"
    (diagnostics / "native_thread.txt").write_text(native_text.rstrip() + "\n", encoding="utf-8")

    lastanr_paths = sorted(diagnostics.glob("incident_*/**/dumpsys_activity_lastanr.txt"))
    lastanr_text = "\n\n".join(
        f"===== {path.relative_to(evidence_root)} =====\n{path.read_text(encoding='utf-8', errors='replace')}"
        for path in lastanr_paths
    ) if lastanr_paths else "NO_LASTANR_CAPTURED\n"
    (diagnostics / "lastanr.txt").write_text(lastanr_text.rstrip() + "\n", encoding="utf-8")

    receipts = sorted(diagnostics.glob("incident_*/trigger_receipt.json"))
    dispatch_rows = []
    for path in receipts:
        try:
            row = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        for request in row.get("kill3Requests", []):
            dispatch_rows.append({
                "incidentId": row.get("incidentId"),
                "role": request.get("role"),
                "pid": request.get("pid"),
                "dispatchLatencyMs": request.get("dispatchLatencyMs"),
                "exitCode": request.get("exitCode"),
            })
    dispatch_pass = bool(dispatch_rows) and all(
        isinstance(row.get("dispatchLatencyMs"), (int, float))
        and row["dispatchLatencyMs"] <= 250
        and row.get("exitCode") == 0
        for row in dispatch_rows
    )
    summary = {
        "schema": "water-world-r1-4-thread-capture-summary/1.0",
        "parsedThreadBlockCount": len(blocks),
        "appDiagnosticPidCount": len(app_pids),
        "instrumentationPidCount": len(test_pids),
        "appMainThreadBlocks": len(app_main),
        "glThreadBlocks": len(gl),
        "renderThreadBlocks": len(render),
        "appWorkerThreadBlocks": len(workers),
        "instrumentationThreadBlocks": len(instrumentation),
        "nativeBacktraceFiles": len(debuggerd_paths),
        "kill3Dispatches": dispatch_rows,
        "allKill3RequestsDispatchedWithin250ms": dispatch_pass,
        "generatedFrom": [str(path.relative_to(evidence_root)) for path in log_paths if path.is_file()],
    }
    (diagnostics / "thread_capture_summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    return summary


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--evidence-root", type=Path, required=True)
    args = parser.parse_args()
    summary = extract(args.evidence_root.resolve())
    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
