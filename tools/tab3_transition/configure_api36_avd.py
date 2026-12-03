#!/usr/bin/env python3
"""Configure the API36 Pixel 2 AVD to the historically verified display profile."""

from __future__ import annotations

import json
import os
from pathlib import Path
import subprocess
import sys


def main() -> int:
    evidence = Path(sys.argv[1])
    avd_name = sys.argv[2] if len(sys.argv) > 2 else "api36-pixel2"
    avd_home = Path(os.environ.get("ANDROID_AVD_HOME", Path.home() / ".android" / "avd"))
    config = avd_home / f"{avd_name}.avd" / "config.ini"
    if not config.is_file():
        raise SystemExit(f"AVD_CONFIG_MISSING:{config}")

    expected = {
        "hw.ramSize": "4096M",
        "hw.heapSize": "576M",
        "hw.cpu.ncore": "4",
        "hw.lcd.width": "360",
        "hw.lcd.height": "640",
        "hw.lcd.density": "160",
    }
    # Reuse the Pixel 2 M04 display dimensions from the successful Yujian_App
    # API28 workflow while keeping the API36 image and GLES workload unchanged.
    output: list[str] = []
    inserted: set[str] = set()
    for line in config.read_text(encoding="utf-8", errors="replace").splitlines():
        key = line.split("=", 1)[0].strip() if "=" in line else ""
        if key in expected:
            if key not in inserted:
                output.append(f"{key}={expected[key]}")
                inserted.add(key)
            continue
        output.append(line)
    for key, value in expected.items():
        if key not in inserted:
            output.append(f"{key}={value}")
    config.write_text("\n".join(output) + "\n", encoding="utf-8")

    values: dict[str, str] = {}
    for line in config.read_text(encoding="utf-8", errors="replace").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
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
                "avdName": avd_name,
                "avdHome": str(avd_home),
                "configPath": str(config),
                "hardware": expected,
                "displayProfile": "Pixel 2 M04 360x640@160dpi (historically verified)",
                "status": "PASS",
            },
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    emulator = Path(os.environ["ANDROID_HOME"]) / "emulator" / "emulator"
    version_result = subprocess.run(
        [str(emulator), "-version"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, check=False,
    )
    (evidence / "emulator-version.txt").write_text(version_result.stdout, encoding="utf-8")
    (evidence / "emulator-version-command.json").write_text(
        json.dumps(
            {
                "command": [str(emulator), "-version"],
                "returnCode": version_result.returncode,
                "output": version_result.stdout,
            },
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )
    if version_result.returncode != 0:
        raise SystemExit(
            "EMULATOR_VERSION_FAILED:"
            f"returnCode={version_result.returncode}:"
            f"output={version_result.stdout.strip()}"
        )
    print(f"AVD_CONFIG_PASS:{avd_name}:{config}:{expected}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
