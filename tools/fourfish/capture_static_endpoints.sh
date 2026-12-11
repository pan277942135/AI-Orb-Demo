#!/usr/bin/env bash
set -euo pipefail

workspace="${GITHUB_WORKSPACE:-$(cd "$(dirname "$0")/../.." && pwd)}"
evidence_root="${FOURFISH_EVIDENCE_ROOT:?FOURFISH_EVIDENCE_ROOT is required}"
serial="${ANDROID_SERIAL:-emulator-5554}"
adb_bin="${ADB:-adb}"
package_name="com.aistudio.aiorbdemo.vxkrmq"
test_package="${package_name}.test"
test_selector="com.example.waterworld.FourFishStaticRenderCaptureTest#captureStaticFishPassAndPerFishIsolation"
mkdir -p "$evidence_root"

capture_one() {
  local label="$1" sha="$2" apk="$3" test_apk="$4"
  local destination="$evidence_root/$label"
  mkdir -p "$destination"
  test -s "$apk"
  test -s "$test_apk"

  "$adb_bin" -s "$serial" uninstall "$test_package" > "$destination/uninstall-test.log" 2>&1 || true
  "$adb_bin" -s "$serial" uninstall "$package_name" > "$destination/uninstall-app.log" 2>&1 || true
  "$adb_bin" -s "$serial" install "$apk" > "$destination/install-app.log" 2>&1
  "$adb_bin" -s "$serial" install "$test_apk" > "$destination/install-test.log" 2>&1
  "$adb_bin" -s "$serial" shell wm size > "$destination/display-size.txt"
  "$adb_bin" -s "$serial" shell wm density > "$destination/display-density.txt"
  "$adb_bin" -s "$serial" shell getprop ro.build.fingerprint > "$destination/device-fingerprint.txt"

  set +e
  timeout --signal=TERM --kill-after=5s 240s "$adb_bin" -s "$serial" shell am instrument -w -r \
    -e class "$test_selector" \
    -e sourceSha "$sha" \
    "$test_package/androidx.test.runner.AndroidJUnitRunner" \
    > "$destination/instrumentation.log" 2>&1
  local instrumentation_status=$?
  set -e
  printf 'exit_code=%s\n' "$instrumentation_status" > "$destination/instrumentation-exit.txt"
  "$adb_bin" -s "$serial" logcat -d -v threadtime > "$destination/logcat.txt" 2>&1 || true

  local guest_capture="/sdcard/Android/data/$package_name/files/fourfish_static_t0"
  if "$adb_bin" -s "$serial" shell "test -d '$guest_capture'"; then
    "$adb_bin" -s "$serial" pull "$guest_capture" "$destination/capture"
  else
    printf 'CAPTURE_DIRECTORY_MISSING=%s\n' "$guest_capture" > "$destination/capture-pull-failure.txt"
  fi

  python3 - "$destination" "$sha" "$instrumentation_status" <<'PY'
import hashlib, json, pathlib, re, sys
root = pathlib.Path(sys.argv[1])
sha = sys.argv[2]
exit_code = int(sys.argv[3])
log = (root / "instrumentation.log").read_text(errors="replace")
pngs = sorted((root / "capture").rglob("*.png"))
capture_json = next(iter((root / "capture").rglob("capture.json")), None)
result = {
    "sourceSha": sha,
    "instrumentationExitCode": exit_code,
    "instrumentationTerminalCode": re.findall(r"INSTRUMENTATION_CODE:\s*(-?\d+)", log),
    "instrumentationCompleted": "OK (1 test)" in log and exit_code == 0,
    "captureJsonPresent": capture_json is not None,
    "pngCount": len(pngs),
    "pngFiles": [
        {"path": str(path.relative_to(root)), "bytes": path.stat().st_size,
         "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
        for path in pngs
    ],
}
(root / "capture-result.json").write_text(json.dumps(result, indent=2) + "\n")
if not result["instrumentationCompleted"] or not result["captureJsonPresent"] or len(pngs) != 6:
    raise SystemExit("FOURFISH_PRODUCTION_CAPTURE_INCOMPLETE")
PY
}

capture_one known_good_run_1 "$FOURFISH_GOOD_SHA" "$FOURFISH_GOOD_APK" "$FOURFISH_GOOD_TEST_APK"
capture_one known_good_run_2 "$FOURFISH_GOOD_SHA" "$FOURFISH_GOOD_APK" "$FOURFISH_GOOD_TEST_APK"
capture_one candidate_run_1 "$FOURFISH_CANDIDATE_SHA" "$FOURFISH_CANDIDATE_APK" "$FOURFISH_CANDIDATE_TEST_APK"
capture_one candidate_run_2 "$FOURFISH_CANDIDATE_SHA" "$FOURFISH_CANDIDATE_APK" "$FOURFISH_CANDIDATE_TEST_APK"

python3 - "$evidence_root" <<'PY'
import json, pathlib, sys
root = pathlib.Path(sys.argv[1])
summary = {name: json.loads((root / name / "capture-result.json").read_text())
           for name in ("known_good_run_1", "known_good_run_2", "candidate_run_1", "candidate_run_2")}
summary["status"] = "ENDPOINT_CAPTURE_COMPLETE"
(root / "endpoint-summary.json").write_text(json.dumps(summary, indent=2) + "\n")
PY
