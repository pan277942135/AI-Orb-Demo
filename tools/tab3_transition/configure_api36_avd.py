#!/usr/bin/env python3
"""Record and strictly validate the API36 AVD hardware settings before launch."""

from __future__ import annotations

import json
import os
from pathlib import Path
import subprocess
import sys


def main() -> int:
    evidence = Path(sys.argv[1])
    avd_home = Path(os.environ.get("ANDROID_AVD_HOME", Path.home() / ".android" / "avd"))
    config = avd_home / "api36-pixel2.avd" / "config.ini"
    if not config.is_file():
        raise SystemExit(f"AVD_CONFIG_MISSING:{config}")

    values: dict[str, str] = {}
    for line in config.read_text(encoding="utf-8", errors="replace").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()

    expected = {"hw.ramSize": "4096M", "hw.heapSize": "576M", "hw.cpu.ncore": "4"}
    mismatches = {
        key: {"expected": value, "actual": values.get(key)}
        for key, value in expected.items()
        if values.get(key) != value
    }
    if mismatches:
        raise SystemExit("AVD_CONFIG_MISMATCH:" + json.dumps(mismatches, sort_keys=True))

    evidence.mkdir(parents=True, exist_ok=True)
    (evidence / "config.ini").write_bytes(config.read_bytes())
    (evidence / "config-receipt.json").write_text(
        json.dumps(
            {
                "avdName": "api36-pixel2",
                "avdHome": str(avd_home),
                "configPath": str(config),
                "hardware": expected,
                "status": "PASS",
            },
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    emulator = Path(os.environ["ANDROID_HOME"]) / "emulator" / "emulator"
    version = subprocess.run(
        [str(emulator), "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, check=True,
    ).stdout
    (evidence / "emulator-version.txt").write_text(version, encoding="utf-8")
    print(f"AVD_CONFIG_PASS:{config}:{expected}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
