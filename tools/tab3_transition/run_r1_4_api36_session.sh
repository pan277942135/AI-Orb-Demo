#!/usr/bin/env bash
set -Eeuo pipefail

repo_root="${GITHUB_WORKSPACE:-$(cd "$(dirname "$0")/../.." && pwd)}"
apk_path="${1:?candidate APK path required}"
test_apk_path="${2:?candidate androidTest APK path required}"
evidence_root="${3:?evidence directory required}"
serial="${ANDROID_SERIAL:-emulator-5554}"
package_name=com.aistudio.aiorbdemo.vxkrmq
test_package=com.aistudio.aiorbdemo.vxkrmq.test
expected_stop_file="$evidence_root/expected-app-stop.marker"
watcher_log="$evidence_root/runtime_logs/anr-watcher-stderr.log"
mkdir -p "$evidence_root/diagnostic_tests" "$evidence_root/runtime_logs"
status=0
watcher_pid=""

adb_bounded() {
  local limit="${ADB_COMMAND_TIMEOUT_SECONDS:-30}"
  timeout --signal=TERM --kill-after=3s "${limit}s" adb -s "$serial" "$@"
}

stop_watcher() {
  if [ -n "$watcher_pid" ] && kill -0 "$watcher_pid" 2>/dev/null; then
    kill -TERM "$watcher_pid" 2>/dev/null || true
    wait "$watcher_pid" || true
  fi
  watcher_pid=""
}

capture_final_device_state() {
  local target="$evidence_root/runtime_logs"
  adb_bounded logcat -b all -d -v threadtime > "$target/logcat_final_snapshot.txt" 2>&1 || true
  adb_bounded shell dumpsys activity > "$evidence_root/anr_diagnostics/dumpsys_activity_final.txt" 2>&1 || true
  adb_bounded shell dumpsys input > "$evidence_root/anr_diagnostics/dumpsys_input_final.txt" 2>&1 || true
  adb_bounded shell dumpsys window windows > "$evidence_root/anr_diagnostics/dumpsys_window_final.txt" 2>&1 || true
  adb_bounded shell dumpsys gfxinfo "$package_name" > "$evidence_root/anr_diagnostics/dumpsys_gfxinfo_final.txt" 2>&1 || true
  adb_bounded shell dumpsys meminfo "$package_name" > "$evidence_root/anr_diagnostics/dumpsys_meminfo_final.txt" 2>&1 || true
  adb_bounded shell dumpsys activity lastanr > "$evidence_root/anr_diagnostics/lastanr_final.txt" 2>&1 || true
}

finish() {
  local original_status=$?
  trap - EXIT
  capture_final_device_state
  stop_watcher
  if [ ! -s "$evidence_root/runtime_logs/bugreport.zip" ]; then
    local incident_bugreport
    incident_bugreport="$(find "$evidence_root/anr_diagnostics" -type f -name bugreport.zip -size +0c 2>/dev/null | sort | tail -1)"
    if [ -n "$incident_bugreport" ]; then
      cp "$incident_bugreport" "$evidence_root/runtime_logs/bugreport.zip"
      printf 'bugreport_reused_from=%s\n' "${incident_bugreport#"$evidence_root/"}" \
        > "$evidence_root/runtime_logs/bugreport-command.log"
    fi
  fi
  if [ ! -s "$evidence_root/runtime_logs/bugreport.zip" ]; then
    timeout --signal=TERM --kill-after=10s 180s adb -s "$serial" bugreport \
      "$evidence_root/runtime_logs/bugreport.zip" \
      > "$evidence_root/runtime_logs/bugreport-command.log" 2>&1 || true
  fi
  printf 'exitCode=%s\nfinishedAtUtc=%s\n' "$original_status" "$(date -u +%FT%TZ)" \
    > "$evidence_root/session-workload-result.txt"
  exit "$original_status"
}
trap finish EXIT

test -s "$apk_path"
test -s "$test_apk_path"
adb_bounded install -r "$apk_path" > "$evidence_root/diagnostic_tests/app-install.txt"
adb_bounded install -r "$test_apk_path" > "$evidence_root/diagnostic_tests/androidtest-install.txt"
adb_bounded shell getprop > "$evidence_root/runtime_logs/device-properties.txt"
adb_bounded shell wm size > "$evidence_root/runtime_logs/initial-display-size.txt"
adb_bounded shell wm density > "$evidence_root/runtime_logs/initial-display-density.txt"

python3 "$repo_root/tools/tab3_transition/r1_4_anr_watcher.py" \
  --serial "$serial" --package "$package_name" --test-package "$test_package" \
  --evidence-dir "$evidence_root" --expected-stop-file "$expected_stop_file" \
  > "$watcher_log" 2>&1 &
watcher_pid=$!
sleep 1
if ! kill -0 "$watcher_pid" 2>/dev/null; then
  cat "$watcher_log"
  echo "R1_4_ANR_WATCHER_FAILED_TO_START" >&2
  exit 1
fi

expected_stop_app() {
  touch "$expected_stop_file"
  adb_bounded shell am force-stop "$package_name"
  for _ in $(seq 1 100); do
    [ -e "$expected_stop_file" ] || return 0
    sleep 0.1
  done
  echo "R1_4_EXPECTED_STOP_MARKER_NOT_CONSUMED" >&2
  return 1
}

run_diagnostic_method() {
  local method="$1"
  local dir="$evidence_root/diagnostic_tests/$method"
  mkdir -p "$dir"
  printf 'method=%s\nstartedAtUtc=%s\n' "$method" "$(date -u +%FT%TZ)" > "$dir/started.txt"
  set +e
  python3 "$repo_root/tools/tab3_transition/run_android_instrumentation_method.py" \
    --serial "$serial" --test-package "$test_package" \
    --selector "com.example.waterworld.WaterWorldR1_4AnrDiagnosticsTest#$method" \
    --expected-tests 1 --timeout-seconds 300 \
    --emulator-state-file "${API36_EMULATOR_STATE_FILE:-}" \
    --log "$dir/instrumentation.log" --junit "$dir/instrumentation.xml"
  local result=$?
  set -e
  printf 'exitCode=%s\nfinishedAtUtc=%s\n' "$result" "$(date -u +%FT%TZ)" > "$dir/result.txt"
  return "$result"
}

# These two launch modes run in separate Instrumentation commands so their lifecycle
# effects and ANR samples can be distinguished before the six business rounds begin.
run_diagnostic_method directActivityLaunchReachesReadyWithoutActivityScenario || exit $?
expected_stop_app
run_diagnostic_method activityScenarioPauseResumeLifecycleIsIsolated || exit $?
expected_stop_app

set +e
R1_4_MODE=1 R1_4_EXPECTED_STOP_FILE="$expected_stop_file" \
  bash "$repo_root/tools/tab3_transition/run_r1_2_api36_rounds.sh" \
  "$evidence_root/rounds" "$GITHUB_SHA" "$apk_path" "$test_apk_path"
status=$?
set -e
exit "$status"
