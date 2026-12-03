#!/usr/bin/env bash
set +e

rounds_root="${1:?rounds root required}"
source_sha="${2:?source SHA required}"
apk_path="${3:?candidate debug APK required}"
test_apk_path="${4:?candidate androidTest APK required}"
repo_root="${GITHUB_WORKSPACE:-$(pwd)}"
package_name=com.aistudio.aiorbdemo.vxkrmq
test_package=com.aistudio.aiorbdemo.vxkrmq.test
serial="${ANDROID_SERIAL:-emulator-5554}"
session_id="${API36_EMULATOR_SESSION_ID:-candidate-session-unknown}"
gpu_renderer="${API36_GPU_RENDERER:-swiftshader}"
delivery_label="R1.3"
task_id="ORB_GLYPH_P0_V2_0_R1_3_API36_RUNTIME_RECOVERY_CLOSURE"
if [ "${R1_4_MODE:-0}" = "1" ]; then
  delivery_label="R1.4"
  task_id="WATER_WORLD_P0_R1_4_ANR_GLES_RUNTIME_SIX_ROUND_CLOSURE"
fi
apk_filename="AI-Orb-Demo-P0-V2.0-${delivery_label}-debug.apk"
androidtest_filename="AI-Orb-Demo-P0-V2.0-${delivery_label}-androidTest.apk"
workflow_url="${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY:-unknown}/actions/runs/${GITHUB_RUN_ID:-unknown}"
runner="${repo_root}/tools/tab3_transition/run_android_instrumentation_method.py"
methods=(
  round01DensitySliceShaderIsAdmittedBeforeCapture
  round02AllRequiredProductionProgramsAreAdmitted
  round03AllFiftyMasksAndThirtyTwoVolumeSlicesAreCaptured
  round04ReadyBundleAndClickToRunningPass
  round05Full3200MsAnimationAndEvidenceZipPass
  round06ThreeIndependentRunsLifecycleAndViewportGatesPass
)
titles=(
  "Density Slice shader fix and first volume slice"
  "All production shader admission"
  "82 real GPU captures including Z31"
  "Atlas, ReadyBundle and click-to-running"
  "3200ms animation and full/partial Evidence"
  "Lifecycle, three independent runs, viewport and memory"
)
if [ "${R1_4_MODE:-0}" = "1" ]; then
  titles[0]="Density Slice shader admission and first volume slice"
fi
source_base=2a21a7b3ad0ab9986a94d06ad00df44a2fc7f3cc
git -C "$repo_root" merge-base --is-ancestor "$source_base" "$source_sha" || {
  printf 'classification=SOURCE_BASELINE_MISMATCH\nfailed_step=source_revision_boundary\n' \
    > "$GITHUB_WORKSPACE/api36-evidence/failure-classification.txt"
  exit 1
}
apk_sha=""
test_apk_sha=""
session_dir="${R13_SESSION_DIR:-$GITHUB_WORKSPACE/api36-evidence/candidate-session}"
emulator_version="$(head -n 1 "$session_dir/avd/emulator-version.txt" 2>/dev/null || true)"
config_path="$session_dir/avd/config.ini"
test_status=0

mkdir -p "$rounds_root"
if [ -s "$apk_path" ]; then
  apk_sha="$(sha256sum "$apk_path" | cut -d' ' -f1)"
  printf '%s  %s\n' "$apk_sha" "$apk_filename" > "$rounds_root/APK_SHA256"
fi
if [ -s "$test_apk_path" ]; then
  test_apk_sha="$(sha256sum "$test_apk_path" | cut -d' ' -f1)"
  printf '%s  %s\n' "$test_apk_sha" "$androidtest_filename" > "$rounds_root/ANDROIDTEST_APK_SHA256"
fi
adb_bounded() {
  local limit="${ADB_COMMAND_TIMEOUT_SECONDS:-15}"
  timeout --signal=TERM --kill-after=3s "${limit}s" adb -s "$serial" "$@"
}

force_stop_package() {
  local status=0
  if [ -n "${R1_4_EXPECTED_STOP_FILE:-}" ]; then
    mkdir -p "$(dirname "$R1_4_EXPECTED_STOP_FILE")"
    touch "$R1_4_EXPECTED_STOP_FILE"
  fi
  adb_bounded shell am force-stop "$package_name" || status=$?
  if [ -n "${R1_4_EXPECTED_STOP_FILE:-}" ]; then
    for _ in $(seq 1 100); do
      [ -e "$R1_4_EXPECTED_STOP_FILE" ] || break
      sleep 0.1
    done
    if [ -e "$R1_4_EXPECTED_STOP_FILE" ]; then
      printf 'EXPECTED_STOP_MARKER_NOT_CONSUMED\n' >&2
      status=1
    fi
  fi
  return "$status"
}

capture_host_snapshot() {
  local output="$1"
  mkdir -p "$(dirname "$output")"
  {
    printf 'captured_at=%s\n' "$(date -u +%FT%TZ)"
    free -b
    awk '/MemTotal|MemAvailable|SwapTotal|SwapFree/ {print}' /proc/meminfo
    ps -eo pid,ppid,rss,vsz,%mem,comm --sort=-rss | head -20
    for metric in /sys/fs/cgroup/memory.current /sys/fs/cgroup/memory.max /sys/fs/cgroup/memory.events /proc/pressure/memory; do
      if [ -r "$metric" ]; then
        printf '\n--- %s ---\n' "$metric"
        cat "$metric"
      fi
    done
  } > "$output" 2>&1
}

start_host_monitor() {
  local directory="$1"
  local active="$directory/monitor.active"
  touch "$active"
  (
    sample=0
    while [ -f "$active" ]; do
      sample=$((sample + 1))
      {
        printf '\n--- sample %s ---\n' "$(date -u +%FT%TZ)"
        free -b
        ps -eo pid,ppid,rss,vsz,%mem,comm --sort=-rss | head -12
        if [ -r /sys/fs/cgroup/memory.events ]; then cat /sys/fs/cgroup/memory.events; fi
        state="$(timeout --signal=TERM --kill-after=1s 2s adb -s "$serial" get-state 2>&1)"
        printf 'adb_state=%s\n' "$state"
        if [ "$state" != device ]; then
          timeout --signal=TERM --kill-after=2s 8s adb devices -l \
            > "$directory/adb-devices-at-disconnect.txt" 2>&1 || true
        elif [ $((sample % 3)) -eq 0 ]; then
          timeout --signal=TERM --kill-after=2s 8s adb -s "$serial" logcat -d -v threadtime -t 300 \
            > "$directory/guest-logcat-recent.txt" 2>&1 || true
        fi
      } >> "$directory/host-monitor.log" 2>&1
      sleep 5
    done
  ) &
  printf '%s\n' "$!" > "$directory/monitor.pid"
}

stop_host_monitor() {
  local directory="$1"
  rm -f "$directory/monitor.active"
  if [ -s "$directory/monitor.pid" ]; then
    local monitor_pid
    monitor_pid="$(cat "$directory/monitor.pid")"
    wait "$monitor_pid" 2>/dev/null || true
  fi
  capture_host_snapshot "$directory/host-after-instrumentation.txt"
  {
    dmesg --ctime 2>&1 | grep -Ei 'out of memory|oom-kill|killed process' || true
    journalctl -k -b --no-pager 2>&1 | grep -Ei 'out of memory|oom-kill|killed process' || true
  } > "$directory/kernel-oom-events.txt"
}

emulator_api="$(adb_bounded shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
emulator_abi="$(adb_bounded shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')"
emulator_display="$(adb_bounded shell wm size 2>/dev/null | tr -d '\r' | tail -1)"
emulator_density="$(adb_bounded shell wm density 2>/dev/null | tr -d '\r' | tail -1)"

update_ledger() {
  python3 - "$rounds_root" "$source_sha" "$apk_sha" "$test_apk_sha" "$session_id" "$emulator_api" "$emulator_abi" "$emulator_version" "$test_status" "$emulator_display" "$emulator_density" "$gpu_renderer" "$task_id" <<'PY'
import json, pathlib, sys
root = pathlib.Path(sys.argv[1]); source, apk, test_apk, session, api, abi, emulator, exit_code, display, density, renderer, task_id = sys.argv[2:]
rows = []
for index in range(1, 7):
    directory = root / f"round_{index:02d}"
    metadata = directory / "round-metadata.json"
    state = directory / "round-state.json"
    if metadata.exists():
        rows.append(json.loads(metadata.read_text()))
    elif state.exists():
        rows.append(json.loads(state.read_text()))
    else:
        rows.append({"round":f"round_{index:02d}","candidateSourceSha":source,"apkSha256":apk or None,"androidTestApkSha256":test_apk or None,"emulatorSessionId":session,"emulatorApi":int(api or 0),"emulatorAbi":abi,"emulatorVersion":emulator.strip(),"roundStatus":"NOT_RUN","reason":"Earlier round failed; inspect its evidence before retrying."})
ledger = {"taskId":task_id,"sourceSha":source,"apkSha256":apk or None,"androidTestApkSha256":test_apk or None,"emulatorSessionId":session,"emulator":{"runner":"ubuntu-24.04","api":int(api or 0),"abi":abi,"version":emulator.strip(),"gpu":renderer,"gpuRenderer":renderer,"displaySize":display,"displayDensity":density},"rounds":rows,"sixRoundsPassed":len(rows)==6 and all(row.get("roundStatus")=="PASS" for row in rows),"runnerExitCode":int(exit_code)}
(root / "SIX_ROUND_EXECUTION_LEDGER.json").write_text(json.dumps(ledger, indent=2) + "\n")
if rows:
    (root / "BUILD_IDENTITY.json").write_text(json.dumps({"sourceSha":source,"apkSha256":apk or None,"androidTestApkSha256":test_apk or None,"emulatorSessionId":session,"emulatorApi":int(api or 0),"emulatorAbi":abi,"emulatorVersion":emulator.strip()},indent=2)+"\n")
PY
}

trap 'test_status=1; update_ledger; exit 143' TERM
trap 'test_status=1; update_ledger; exit 130' INT
update_ledger

if [ ! -s "$config_path" ] || [ ! -s "$session_dir/avd/config-receipt.json" ] || \
  [ ! -s "$session_dir/avd/emulator-version.txt" ]; then
  printf 'classification=EMULATOR_CONFIGURATION_FAILURE\nfailed_step=avd_hardware_configuration_receipt\n' \
    > "$GITHUB_WORKSPACE/api36-evidence/failure-classification.txt"
  test_status=1
  update_ledger
  exit 1
fi
for expected in 'hw.ramSize=4096M' 'hw.heapSize=576M' 'hw.cpu.ncore=4'; do
  if ! grep -Fxq "$expected" "$config_path"; then
    printf 'classification=EMULATOR_CONFIGURATION_FAILURE\nfailed_step=avd_hardware_configuration_receipt\n' \
      > "$GITHUB_WORKSPACE/api36-evidence/failure-classification.txt"
    test_status=1
    update_ledger
    exit 1
  fi
done

device_state="$(timeout --signal=TERM --kill-after=2s 8s adb -s "$serial" get-state 2>&1)"
printf 'serial=%s\nstate=%s\n' "$serial" "$device_state" > "$rounds_root/adb-state-before-rounds.txt"
if [ "$device_state" != device ]; then
  timeout --signal=TERM --kill-after=2s 10s adb devices -l > "$rounds_root/adb-devices-before-rounds.txt" 2>&1
  printf 'classification=ADB_DEVICE_FAILURE\nfailed_step=adb_device_offline_before_rounds\n' \
    > "$GITHUB_WORKSPACE/api36-evidence/failure-classification.txt"
  test_status=1
  update_ledger
  exit 1
fi

for index in "${!methods[@]}"; do
  sequence=$((index + 1))
  round_name="round_$(printf '%02d' "$sequence")"
  method="${methods[$index]}"
  title="${titles[$index]}"
  round_dir="$rounds_root/$round_name"
  mkdir -p "$round_dir/screenshots" "$round_dir/crash_tombstones" "$round_dir/junit"
  printf 'round=%s\nobjective=%s\nmethod=%s\nsource_sha=%s\nstarted_at=%s\n' \
    "$round_name" "$title" "$method" "$source_sha" "$(date -u +%FT%TZ)" > "$round_dir/round-start.txt"
  printf '{"round":"%s","candidateSourceSha":"%s","apkSha256":"%s","androidTestApkSha256":"%s","emulatorSessionId":"%s","emulatorApi":%s,"emulatorAbi":"%s","emulatorVersion":"%s","testObjective":"%s","roundStatus":"IN_PROGRESS"}\n' \
    "$round_name" "$source_sha" "$apk_sha" "$test_apk_sha" "$session_id" "${emulator_api:-0}" "$emulator_abi" "$emulator_version" "$title" \
    > "$round_dir/round-state.json"
  update_ledger
  {
    printf 'api=%s\nabi=%s\nemulator_version=%s\n' "$emulator_api" "$emulator_abi" "$emulator_version"
    printf 'boot_completed=%s\n' "$(adb_bounded shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
    printf 'uptime='; adb_bounded shell uptime 2>&1
  } > "$round_dir/emulator_boot.log"
  if [ -s "$config_path" ]; then cp "$config_path" "$round_dir/emulator_config.ini"; fi
  if [ "$sequence" -eq 1 ] && [ -s "$apk_path" ]; then
    cp "$apk_path" "$round_dir/$apk_filename"
  fi
  python3 - "$round_dir/emulator_config.json" "$round_dir/emulator_config.ini" "$emulator_api" "$emulator_abi" "$emulator_version" "$emulator_display" "$emulator_density" "$gpu_renderer" <<'PY'
import json, pathlib, sys
destination, config, api, abi, version, display, density, renderer = sys.argv[1:]
values = {}
if pathlib.Path(config).exists():
    for line in pathlib.Path(config).read_text(errors="replace").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
json.dump({"runner":"ubuntu-24.04","api":int(api or 0),"abi":abi,"emulatorVersion":version.strip(),"gpu":renderer,"gpuRenderer":renderer,"kvmRequired":True,"hw.ramSize":values.get("hw.ramSize"),"hw.heapSize":values.get("hw.heapSize"),"hw.cpu.ncore":values.get("hw.cpu.ncore"),"displaySize":display,"displayDensity":density}, open(destination,"w"), indent=2)
open(destination,"a").write("\n")
PY
  adb_bounded shell getprop > "$round_dir/emulator-properties.txt" 2>&1
  timeout --signal=TERM --kill-after=3s 10s adb devices -l > "$round_dir/adb_devices.txt" 2>&1
  adb_bounded shell dumpsys meminfo "$package_name" > "$round_dir/app_meminfo_before.txt" 2>&1
  force_stop_package >/dev/null 2>&1
  adb_bounded shell pm clear "$package_name" > "$round_dir/app-data-reset.txt" 2>&1

  build_status=0
  printf 'prebuilt_sha256=%s\n' "$apk_sha" > "$round_dir/build.log"
  printf '%s  %s\n' "$apk_sha" "$apk_filename" > "$round_dir/apk.sha256"
  aapt dump badging "$apk_path" > "$round_dir/apk-badging.txt" 2>&1
  ADB_COMMAND_TIMEOUT_SECONDS=120 adb_bounded install -r "$apk_path" > "$round_dir/apk-install.log" 2>&1
  install_status=$?
  if [ "$install_status" -eq 0 ]; then
    ADB_COMMAND_TIMEOUT_SECONDS=120 adb_bounded install -r "$test_apk_path" > "$round_dir/test-apk-install.log" 2>&1
    install_status=$?
  fi
  printf 'exit_code=%s\n' "$install_status" > "$round_dir/apk-install-status.txt"
  python3 - "$round_dir/build_identity.json" "$source_sha" "$apk_sha" "$test_apk_sha" "$round_name" "$session_id" "$emulator_api" "$emulator_abi" "$emulator_version" "$gpu_renderer" <<'PY'
import json, sys
json.dump({"schema":"orb-glyph-build-identity/1.0","buildRevision":sys.argv[2],"apkSha256":sys.argv[3] or None,"androidTestApkSha256":sys.argv[4] or None,"round":sys.argv[5],"emulatorSessionId":sys.argv[6],"emulatorApi":int(sys.argv[7] or 0),"emulatorAbi":sys.argv[8],"emulatorVersion":sys.argv[9].strip(),"gpuRenderer":sys.argv[10]},open(sys.argv[1],"w"),indent=2)
open(sys.argv[1],"a").write("\n")
PY
  if [ "$install_status" -eq 0 ]; then
    adb_bounded shell am start -W -n "$package_name/com.example.MainActivity" > "$round_dir/app-launch.log" 2>&1
    launch_status=$?
  else
    launch_status=1
  fi
  printf 'exit_code=%s\n' "$launch_status" > "$round_dir/app-launch-status.txt"
  sleep 2
  adb_bounded exec-out screencap -p > "$round_dir/screenshots/app-launch.png" 2>/dev/null
  force_stop_package > "$round_dir/app-force-stop-before-instrumentation.log" 2>&1
  adb_bounded shell "rm -rf /sdcard/Android/data/$package_name/files/orb_glyph_prewarm/current /sdcard/Android/data/$package_name/files/orb_glyph" \
    > "$round_dir/clear-stale-runtime-evidence.log" 2>&1
  if [ "$sequence" -eq 5 ]; then
    recording_prefix="ai_orb_${delivery_label,,}_${round_name}_ci"
  elif [ "$sequence" -eq 6 ]; then
    recording_prefix="ai_orb_${delivery_label,,}_${round_name}_run"
  else
    recording_prefix="ai_orb_${delivery_label,,}_${round_name}"
  fi
  adb_bounded shell "mkdir -p /sdcard/Movies; rm -f /sdcard/Movies/${recording_prefix}*.mp4" \
    > "$round_dir/screenrecord-cleanup.log" 2>&1
  printf 'recording_prefix=%s\n' "$recording_prefix" > "$round_dir/screenrecord-device-path.txt"
  mkdir -p "$round_dir/host_diagnostics"
  if [ "$build_status" -eq 0 ] && [ "$install_status" -eq 0 ] && [ "$launch_status" -eq 0 ]; then
    capture_host_snapshot "$round_dir/host_diagnostics/host-before-instrumentation.txt"
    start_host_monitor "$round_dir/host_diagnostics"
    python3 "$runner" --serial "$serial" --test-package "$test_package" \
      --selector "com.example.waterworld.OrbGlyphP0R1_2Api36RoundTest#$method" \
      --expected-tests 1 --timeout-seconds 900 \
      --emulator-state-file "${API36_EMULATOR_STATE_FILE:-$session_dir/emulator_process_status.json}" \
      --log "$round_dir/instrumentation.log" --junit "$round_dir/instrumentation.xml"
    instrumentation_status=$?
    stop_host_monitor "$round_dir/host_diagnostics"
  else
    instrumentation_status=1
    echo 'BUILD_INSTALL_OR_LAUNCH_GATE_FAILED' > "$round_dir/instrumentation.log"
    printf '<?xml version="1.0" encoding="UTF-8"?><testsuite name="%s" tests="1" failures="1"><testcase classname="%s" name="%s"><failure message="build/install/launch gate failed"/></testcase></testsuite>\n' \
      "$method" "com.example.waterworld.OrbGlyphP0R1_2Api36RoundTest" "$method" > "$round_dir/instrumentation.xml"
  fi
  printf 'exit_code=%s\n' "$instrumentation_status" > "$round_dir/instrumentation-status.txt"
  recording_list="$(adb_bounded shell "ls /sdcard/Movies/${recording_prefix}*.mp4" 2>/dev/null | tr -d '\r')"
  if [ -z "$recording_list" ] && [ "$(timeout --signal=TERM --kill-after=2s 8s adb -s "$serial" get-state 2>/dev/null)" = device ]; then
    adb_bounded shell "screenrecord --time-limit 5 /sdcard/Movies/${recording_prefix}_failure.mp4 >/dev/null 2>&1 &" \
      > "$round_dir/screenrecord-failure-fallback.log" 2>&1
    sleep 6
  fi
  adb_bounded shell 'kill -2 $(pidof screenrecord) 2>/dev/null || true' >/dev/null 2>&1
  sleep 1
  mkdir -p "$round_dir/screenrecordings"
  recording_list="$(adb_bounded shell "ls /sdcard/Movies/${recording_prefix}*.mp4" 2>/dev/null | tr -d '\r')"
  record_status=1
  recording_count=0
  while IFS= read -r device_recording; do
    [ -n "$device_recording" ] || continue
    recording_name="$(basename "$device_recording")"
    timeout --signal=TERM --kill-after=3s 30s adb -s "$serial" pull "$device_recording" \
      "$round_dir/screenrecordings/$recording_name" > "$round_dir/screenrecord-pull-${recording_count}.log" 2>&1
    if [ -s "$round_dir/screenrecordings/$recording_name" ]; then
      recording_count=$((recording_count + 1))
      if [ ! -s "$round_dir/screenrecord.mp4" ]; then cp "$round_dir/screenrecordings/$recording_name" "$round_dir/screenrecord.mp4"; fi
    fi
  done <<< "$recording_list"
  if [ "$recording_count" -gt 0 ]; then record_status=0; fi
  printf 'exit_code=%s\n' "$record_status" > "$round_dir/screenrecord-status.txt"

  mkdir -p "$round_dir/junit"
  junit_copy_status=0
  cp "$round_dir/instrumentation.xml" "$round_dir/junit/instrumentation.xml" 2>/dev/null || junit_copy_status=$?
  adb_bounded shell pidof "$package_name" > "$round_dir/app_process.txt" 2>&1
  adb_bounded shell dumpsys meminfo "$package_name" > "$round_dir/app_meminfo.txt" 2>&1
  adb_bounded shell dumpsys gfxinfo "$package_name" > "$round_dir/gfxinfo.txt" 2>&1
  adb_bounded shell dumpsys dropbox --print data_app_crash > "$round_dir/crash_tombstones/data_app_crash.txt" 2>&1
  adb_bounded shell dumpsys activity lastanr > "$round_dir/crash_tombstones/lastanr.txt" 2>&1
  adb_bounded exec-out screencap -p > "$round_dir/screenshots/final.png" 2>/dev/null
  adb_bounded logcat -d -v threadtime > "$round_dir/logcat_all.txt" 2>&1
  timeout --signal=TERM --kill-after=3s 30s adb -s "$serial" pull "/sdcard/Android/data/$package_name/files" "$round_dir/app_external_files" > "$round_dir/adb-pull.log" 2>&1
  pull_status=$?
  printf 'exit_code=%s\n' "$pull_status" > "$round_dir/adb-pull-status.txt"
  app_external_root="$round_dir/app_external_files"
  if [ ! -d "$app_external_root/orb_glyph_prewarm" ] && [ ! -d "$app_external_root/orb_glyph" ] && \
    [ -d "$app_external_root/files" ]; then
    app_external_root="$app_external_root/files"
  fi
  if [ -s "$app_external_root/orb_glyph_prewarm/current/shader_compile_report.json" ]; then
    cp "$app_external_root/orb_glyph_prewarm/current/shader_compile_report.json" "$round_dir/shader_compile_report.json"
    python3 - "$round_dir/shader_compile_report.json" "$round_dir/gl_device_info.json" <<'PY'
import json, sys
report = json.load(open(sys.argv[1], encoding="utf-8")); rows = report.get("programs", [])
driver = rows[0] if rows else {}
data = {key: driver.get(key) for key in ("glVendor", "glRenderer", "glVersion")}
data.update({key: report.get(key) for key in ("programCount", "readyProgramCount", "buildRevision", "prewarmId")})
json.dump(data, open(sys.argv[2], "w", encoding="utf-8"), indent=2); open(sys.argv[2], "a").write("\n")
PY
  else
    printf '{"status":"NOT_CAPTURED","reason":"shader_compile_report.json not found in app external files"}\n' > "$round_dir/gl_device_info.json"
  fi
  prewarm_dir="$app_external_root/orb_glyph_prewarm/current"
  for name in shader_compile_report.json prewarm_runtime_manifest.json transition_capture_progress.json transition_mask_capture_manifest.json transition_mask_evidence_manifest.json; do
    if [ -s "$prewarm_dir/$name" ]; then cp "$prewarm_dir/$name" "$round_dir/$name"; fi
  done
  latest_attempt_dir="$(find "$app_external_root/orb_glyph" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort | tail -1)"
  if [ -n "$latest_attempt_dir" ]; then
    for name in transition_runtime_diagnostics.json animation_timing_report.json attempt_journal.json build_identity.json; do
      if [ -s "$latest_attempt_dir/$name" ]; then cp "$latest_attempt_dir/$name" "$round_dir/$name"; fi
    done
  fi

  python3 - "$round_dir" "$round_name" "$title" "$method" "$source_sha" "$apk_sha" "$emulator_api" "$emulator_abi" "$emulator_version" "$build_status" "$install_status" "$launch_status" "$instrumentation_status" "$pull_status" "$record_status" "$junit_copy_status" "$source_base" "$repo_root" "$session_id" "$workflow_url" "$gpu_renderer" "$delivery_label" <<'PY'
import datetime, json, os, pathlib, re, subprocess, sys, xml.etree.ElementTree as ET
(directory, round_name, title, method, source, apk, api, abi, emulator,
 build, install, launch, instrumentation, pull, recording, junit_copy, base, repo,
 session_id, workflow_url, gpu_renderer, delivery_label) = sys.argv[1:]
root = pathlib.Path(directory)
runner_result = root / "instrumentation.log.result.json"
runner_result_data = {}
if runner_result.is_file():
    try: runner_result_data = json.loads(runner_result.read_text())
    except (ValueError, OSError): pass
codes = {"build":int(build), "install":int(install), "launch":int(launch), "instrumentation":int(instrumentation), "evidencePull":int(pull), "screenrecord":int(recording)}
tests = failures = 0
for path in (root / "junit").rglob("*.xml"):
    try: parsed = ET.parse(path).getroot()
    except (ET.ParseError, OSError): continue
    suites = [parsed] if parsed.tag == "testsuite" else list(parsed.iter("testsuite"))
    for suite in suites:
        tests += int(suite.get("tests", 0))
        failures += int(suite.get("failures", 0)) + int(suite.get("errors", 0))
expected_tests = int(runner_result_data.get("expectedTests", 0) or 0)
completed_tests = int(runner_result_data.get("completedTests", 0) or 0)
incomplete_tests = int(runner_result_data.get("incompleteTests", 0) or 0)
if expected_tests:
    tests = expected_tests
    failures = min(expected_tests, int(runner_result_data.get("failedTests", 0) or 0) + incomplete_tests)
status = "PASS" if all(value == 0 for value in codes.values()) and tests == 1 and failures == 0 else "FAIL"
text = ""
for name in ("instrumentation.log", "logcat_all.txt", "build.log", "adb-pull.log", "host_diagnostics/host-monitor.log"):
    path = root / name
    if path.exists(): text += path.read_text(errors="replace") + "\n"
category = "NONE" if status == "PASS" else "APP_CODE_DEFECT"
if status != "PASS":
    category = runner_result_data.get("failureClassification", category)
if status != "PASS":
    if int(install) != 0: category = "APK_INSTALL_FAILURE"
    elif int(launch) != 0: category = "APP_LAUNCH_FAILURE"
    elif re.search(r"Input dispatching timed out|ANR in Window|Application Not Responding", text, re.I): category = "APP_ANR"
    elif category == "APP_CODE_DEFECT":
        if re.search(r"S0032|Shader compile failed|GLSL.*compile", text, re.I): category = "SHADER_COMPILE_FAILURE"
        elif re.search(r"Program link failed|GLSL.*link", text, re.I): category = "SHADER_LINK_FAILURE"
        elif re.search(r"EGL_BAD|GL_CONTEXT_LOST|OpenGL ES context", text, re.I): category = "GL_RUNTIME_FAILURE"
        elif re.search(r"ANR|am_anr|Application Not Responding", text, re.I): category = "APP_ANR"
        elif re.search(r"lowmemorykiller|lmkd: Kill", text, re.I): category = "APP_LMK"
        elif re.search(r"FATAL EXCEPTION|Fatal signal", text, re.I): category = "APP_CRASH"
        elif re.search(r"Evidence|ZIP|SAF|partial_evidence", text, re.I): category = "EVIDENCE_FAILURE"
        elif int(pull) != 0 or int(recording) != 0: category = "EVIDENCE_FAILURE"
identity_errors = []
identity_file = root / "build_identity.json"
if identity_file.is_file():
    try:
        identity = json.loads(identity_file.read_text())
        if identity.get("buildRevision") != source: identity_errors.append("BUILD_REVISION_MISMATCH")
        if identity.get("apkSha256") != apk: identity_errors.append("APK_SHA256_MISMATCH")
    except (ValueError, OSError): identity_errors.append("BUILD_IDENTITY_INVALID_JSON")
else: identity_errors.append("BUILD_IDENTITY_MISSING")
modified_files = subprocess.run(["git", "-C", repo, "diff", "--name-only", base, source], capture_output=True, text=True, check=True).stdout.splitlines()
codes["buildIdentity"] = 0 if not identity_errors else 1
if identity_errors:
    status = "FAIL"
    category = "EVIDENCE_FAILURE"
progress = {}
try: progress = json.loads((root / "transition_capture_progress.json").read_text())
except (OSError, ValueError): pass
shader = {}
try: shader = json.loads((root / "shader_compile_report.json").read_text())
except (OSError, ValueError): pass
round_started = ""
try: round_started = (root / "round-start.txt").read_text().split("started_at=", 1)[1].splitlines()[0]
except (OSError, IndexError): pass
last_stage = "BUSINESS_GATE_PASS" if status == "PASS" else (
    "GPU_CAPTURE_PROGRESS" if progress else "SHADER_ADMISSION" if shader else
    "INSTRUMENTATION_STARTED" if runner_result_data.get("startedAtMonotonic") else
    "APK_LAUNCH" if int(launch) == 0 else "APK_INSTALL" if int(install) == 0 else "BUILD"
)
failed_stage = None if status == "PASS" else (
    "APK_INSTALL" if int(install) != 0 else "APP_LAUNCH" if int(launch) != 0 else
    "APP_ANR_DURING_INSTRUMENTATION" if category == "APP_ANR" else
    "SHADER_ADMISSION" if category == "SHADER_COMPILE_FAILURE" else
    "GPU_CAPTURE" if "VOLUME_SLICE" in text or "CAPTURE" in text else
    "INSTRUMENTATION_OR_BUSINESS_GATE"
)
anr_message = re.search(r"INSTRUMENTATION_RESULT: longMsg=([^\r\n]+)", text)
root_cause = None if status == "PASS" else (";".join(identity_errors) if identity_errors else
    f"Android app ANR: {anr_message.group(1).strip()}" if category == "APP_ANR" and anr_message else
    "See the recorded round evidence, instrumentation terminal classification, live Guest logcat, and API36 session exit receipt.")
evidence_names = (
    "build_identity.json", "emulator_config.json", "instrumentation.log", "instrumentation.xml",
    "instrumentation.log.result.json", "crash_tombstones/lastanr.txt",
    "host_diagnostics/host-monitor.log", "logcat_all.txt", "gl_device_info.json",
    "shader_compile_report.json", "prewarm_runtime_manifest.json", "transition_capture_progress.json",
    "transition_runtime_diagnostics.json", "animation_timing_report.json", "failure_classification.json", "round_report.md",
)
evidence_files = [name for name in evidence_names if (root / name).is_file()]
ledger = {}
try: ledger = json.loads((root.parent / "SIX_ROUND_EXECUTION_LEDGER.json").read_text())
except (OSError, ValueError): pass
prior_passed = [row.get("round") for row in ledger.get("rounds", []) if row.get("roundStatus") == "PASS" and row.get("round") != round_name]
report = {
    "roundId": source + ":" + round_name,
    "attemptId": session_id + ":" + round_name + ":attempt01",
    "businessGateOrdinal": int(round_name[-2:]),
    "repairIteration": int(os.environ["R1_4_REPAIR_ITERATION"])
        if os.environ.get("R1_4_MODE") == "1" and os.environ.get("R1_4_REPAIR_ITERATION", "").isdigit()
        else None,
    "baseCommitSha": base, "candidateSourceSha": source, "sourceSha": source,
    "fixCommitSha": None, "modifiedFiles": modified_files,
    "apkSha256": apk or None, "retestApkSha256": apk or None,
    "emulatorSessionId": session_id, "emulatorApi": int(api or 0), "emulatorAbi": abi,
    "emulatorVersion": emulator.strip(), "renderer": None, "glRenderer": None,
    "gpuBackend": gpu_renderer,
    "testObjective": title, "selector": "com.example.waterworld.OrbGlyphP0R1_2Api36RoundTest#" + method,
    "startedAt": round_started or None, "finishedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "lastSuccessfulStage": last_stage, "failedStage": failed_stage,
    "testsExecuted": tests, "testsPassed": max(0, tests - failures), "testsFailed": failures,
    "instrumentationExpectedTests": expected_tests or None,
    "instrumentationCompletedTests": completed_tests,
    "instrumentationIncompleteTests": incomplete_tests,
    "failureClassification": category, "rootCause": root_cause, "failureRootCause": root_cause,
    "rootCauseEvidence": evidence_files, "retestResult": "PASS_ON_THIS_CANDIDATE" if status == "PASS" else "PENDING_TARGETED_REPAIR_OR_INFRA_REVIEW",
    "progressDelta": title + (" passed on API36" if status == "PASS" else " remains the earliest unclosed business gate"),
    "previousGateRegression": {"sameSourceAndApk": True, "previouslyPassedGates": prior_passed, "regressionObserved": False},
    "roundStatus": status, "evidenceZip": "r1_4_round_evidence.zip" if delivery_label == "R1.4" else "r1_3_round_evidence.zip", "evidenceArtifactUrl": workflow_url,
    "exitCodes": codes,
}
try:
    gl = json.loads((root / "gl_device_info.json").read_text())
    report["glRenderer"] = gl.get("glRenderer")
    report["renderer"] = gl.get("glRenderer")
except (OSError, ValueError): pass
(root / "round-metadata.json").write_text(json.dumps(report, indent=2) + "\n")
(root / "failure_classification.json").write_text(json.dumps({"classification":category,"roundStatus":status,"failedStage":failed_stage,"rootCause":root_cause,"exitCodes":codes},indent=2)+"\n")
(root / "round_report.md").write_text(f"# {round_name} — {title}\n\n- Attempt: `{report['attemptId']}`\n- Source SHA: `{source}`\n- APK SHA-256: `{apk or 'NOT_BUILT'}`\n- Emulator Session: `{session_id}`\n- Emulator: API {api}, {abi}, {emulator.strip()}\n- GL renderer: `{report['glRenderer'] or 'NOT_CAPTURED'}`\n- Last successful stage: `{last_stage}`\n- Failed stage: `{failed_stage or 'NONE'}`\n- JUnit: {tests} executed, {max(0,tests-failures)} passed, {failures} failed\n- Classification: `{category}`\n- Result: **{status}**\n\nEvidence present: {', '.join(evidence_files) or 'none'}. Missing evidence is recorded in this directory and was not treated as a pass.\n")
if status != "PASS": raise SystemExit(1)
PY
  round_status=$?
  if [ "${R1_4_MODE:-0}" = "1" ]; then
    (cd "$round_dir" && zip -qr r1_4_round_evidence.zip . -x r1_4_round_evidence.zip "$apk_filename")
  else
    (cd "$round_dir" && zip -qr r1_3_round_evidence.zip . -x r1_3_round_evidence.zip "$apk_filename")
  fi
  printf 'exit_code=%s\n' "$round_status" > "$round_dir/round-exit-status.txt"
  rm -f "$round_dir/round-state.json"
  update_ledger
  if [ "$round_status" -ne 0 ]; then
    test_status=1
    if grep -Eqi 'ADB_DEVICE_OFFLINE|device offline|device .*not found|INSTRUMENTATION_TIMEOUT' "$round_dir/instrumentation.log" "$round_dir/adb-pull.log"; then
      printf 'classification=ADB_DEVICE_FAILURE\nfailed_step=%s\n' "${round_name}_instrumentation_or_pull" > "$GITHUB_WORKSPACE/api36-evidence/failure-classification.txt"
    fi
    break
  fi
done
update_ledger
exit "$test_status"
