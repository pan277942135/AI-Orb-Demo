#!/usr/bin/env bash
set -Eeuo pipefail

repo_root="${GITHUB_WORKSPACE:-$(cd "$(dirname "$0")/../.." && pwd)}"
apk_path="${1:?debug APK path required}"
test_apk_path="${2:?androidTest APK path required}"
evidence_root="${3:?evidence directory required}"
serial="${ANDROID_SERIAL:-emulator-5554}"
package_name="com.aistudio.aiorbdemo.vxkrmq"
test_package="${package_name}.test"
selector="com.example.waterworld.OrbGlyphP0R1_2Api36RoundTest#round04ReadyBundleAndClickToRunningPass"
test_round="${4:-round04}"
case "$test_round" in
  round04)
    selector="com.example.waterworld.OrbGlyphP0R1_2Api36RoundTest#round04ReadyBundleAndClickToRunningPass"
    recording="/sdcard/Movies/ai_orb_r1_3_round_04.mp4"
    ;;
  round05)
    selector="com.example.waterworld.OrbGlyphP0R1_2Api36RoundTest#round05Full3200MsAnimationAndEvidenceZipPass"
    recording="/sdcard/Movies/ai_orb_r1_3_round05_ci.mp4"
    ;;
  *)
    echo "UNSUPPORTED_API36_TEST_ROUND:$test_round" >&2
    exit 2
    ;;
esac
external_files="/sdcard/Android/data/${package_name}/files"

mkdir -p "$evidence_root/device" "$evidence_root/instrumentation" "$evidence_root/app_external_files" "$evidence_root/visual"
test -s "$apk_path"
test -s "$test_apk_path"

adb_bounded() {
  local limit="${ADB_COMMAND_TIMEOUT_SECONDS:-30}"
  timeout --signal=TERM --kill-after=3s "${limit}s" adb -s "$serial" "$@"
}

printf 'selector=%s\ntest_round=%s\nsource_sha=%s\nstarted_at_utc=%s\n' \
  "$selector" "$test_round" "${GITHUB_SHA:-UNKNOWN}" "$(date -u +%FT%TZ)" > "$evidence_root/session.txt"
sha256sum "$apk_path" "$test_apk_path" > "$evidence_root/apk-sha256.txt"
adb_bounded get-state > "$evidence_root/device/adb-state-before.txt"
adb_bounded shell getprop > "$evidence_root/device/getprop.txt"
adb_bounded shell wm size > "$evidence_root/device/wm-size.txt"
adb_bounded shell wm density > "$evidence_root/device/wm-density.txt"
adb_bounded install -r "$apk_path" > "$evidence_root/device/app-install.txt"
adb_bounded install -r "$test_apk_path" > "$evidence_root/device/androidtest-install.txt"
adb_bounded shell am force-stop "$package_name" || true
adb_bounded shell "rm -rf '${external_files}/orb_glyph_prewarm/current' '${external_files}/orb_glyph' '${external_files}/p0_01_orb_visual'" \
  > "$evidence_root/device/clear-stale-evidence.txt" 2>&1
adb_bounded shell "mkdir -p /sdcard/Movies; rm -f '${recording}'" \
  > "$evidence_root/device/recording-cleanup.txt" 2>&1
adb_bounded logcat -c
adb_bounded exec-out screencap -p > "$evidence_root/device/before-test.png"

instrumentation_status=0
set +e
python3 "$repo_root/tools/tab3_transition/run_android_instrumentation_method.py" \
  --serial "$serial" \
  --test-package "$test_package" \
  --selector "$selector" \
  --expected-tests 1 \
  --timeout-seconds 1200 \
  --emulator-state-file "${API36_EMULATOR_STATE_FILE:-}" \
  --log "$evidence_root/instrumentation/instrumentation.log" \
  --junit "$evidence_root/instrumentation/instrumentation.xml"
instrumentation_status=$?
set -e
printf 'exit_code=%s\n' "$instrumentation_status" > "$evidence_root/instrumentation/exit-code.txt"

adb_bounded shell 'kill -2 $(pidof screenrecord) 2>/dev/null || true' > "$evidence_root/device/recording-stop.txt" 2>&1 || true
sleep 1
adb_bounded exec-out screencap -p > "$evidence_root/device/after-test.png" 2>/dev/null || true
adb_bounded logcat -d -v threadtime > "$evidence_root/device/logcat.txt" 2>&1 || true
adb_bounded shell dumpsys activity lastanr > "$evidence_root/device/lastanr.txt" 2>&1 || true
adb_bounded shell dumpsys gfxinfo "$package_name" > "$evidence_root/device/gfxinfo.txt" 2>&1 || true
adb_bounded shell dumpsys meminfo "$package_name" > "$evidence_root/device/meminfo.txt" 2>&1 || true
adb_bounded pull "$external_files" "$evidence_root/app_external_files" > "$evidence_root/device/app-external-files-pull.txt" 2>&1 || true
adb_bounded pull "$recording" "$evidence_root/visual/orb_click_transition.mp4" > "$evidence_root/device/screenrecord-pull.txt" 2>&1 || true
external_root="$evidence_root/app_external_files"
if [ ! -d "$external_root/orb_glyph_prewarm" ] && [ -d "$external_root/files" ]; then
  external_root="$external_root/files"
fi
if [ -d "$external_root/p0_01_orb_visual" ]; then
  cp -a "$external_root/p0_01_orb_visual/." "$evidence_root/visual/"
fi
if [ -s "$external_root/round05_saf_export_e2e.json" ]; then
  cp "$external_root/round05_saf_export_e2e.json" "$evidence_root/visual/round05_saf_export_e2e.json"
fi
if [ -s "$evidence_root/instrumentation/instrumentation.log.result.json" ]; then
  cp "$evidence_root/instrumentation/instrumentation.log.result.json" "$evidence_root/instrumentation-result.json"
fi

python3 - "$evidence_root" "$instrumentation_status" "$recording" "${GITHUB_SHA:-UNKNOWN}" "$selector" "$test_round" <<'PY'
import hashlib
import json
import pathlib
import sys

root = pathlib.Path(sys.argv[1])
instrumentation_status = int(sys.argv[2])
recording_path = sys.argv[3]
source_sha = sys.argv[4]
selector = sys.argv[5]
test_round = sys.argv[6]
external = root / "app_external_files"
if not (external / "orb_glyph_prewarm").is_dir() and (external / "files").is_dir():
    external = external / "files"
visual = external / "p0_01_orb_visual"
report_path = visual / "orb_roi_pixel_diff.json"
try:
    visual_report = json.loads(report_path.read_text(encoding="utf-8"))
except (OSError, ValueError):
    visual_report = {}
try:
    export_report = json.loads((root / "visual/round05_saf_export_e2e.json").read_text(encoding="utf-8"))
except (OSError, ValueError):
    export_report = {}
recording_file = root / "visual" / "orb_click_transition.mp4"
result = {
    "schema": "orb-real-click-p0-api36-session/1.0",
    "taskId": "ORB_REAL_TAP_DISSOLVE_P0_MILESTONE_V1",
    "sourceSha": source_sha,
    "selector": selector,
    "testRound": test_round,
    "instrumentationExitCode": instrumentation_status,
    "screenRecordingDevicePath": recording_path,
    "screenRecordingPresent": recording_file.is_file() and recording_file.stat().st_size > 0,
    "visualEvidenceDirectory": str(visual),
    "visualEvidencePresent": visual.is_dir(),
    "orbRoiPixelDifference": visual_report or None,
    "orbGlyphSafExport": export_report or None,
    "pass": bool(
        instrumentation_status == 0
        and recording_file.is_file()
        and recording_file.stat().st_size > 0
        and (
            visual_report.get("visualChangePass") is True
            if test_round == "round04"
            else export_report.get("exportContractPass") is True
        )
    ),
}
(root / "session_result.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
print(json.dumps(result, indent=2))
PY

  if [ "$instrumentation_status" -ne 0 ] || [ ! -s "$evidence_root/visual/orb_click_transition.mp4" ]; then
  exit 1
fi
python3 - "$evidence_root/session_result.json" <<'PY'
import json, sys
result = json.load(open(sys.argv[1], encoding="utf-8"))
if not result.get("pass"):
    raise SystemExit("API36_SELECTED_PRODUCTION_GATE_NOT_PASSED")
PY
