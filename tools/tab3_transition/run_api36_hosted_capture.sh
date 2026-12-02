#!/usr/bin/env bash
set +e

workspace="${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is required}"
baseline_dir="${TAB3_BASELINE_DIR:?TAB3_BASELINE_DIR is required}"
source "$workspace/tools/tab3_transition/api36_host_diagnostics.sh"
evidence="$workspace/api36-evidence"
serial="${ANDROID_SERIAL:-emulator-5554}"
target_package=com.aistudio.aiorbdemo.vxkrmq
test_package=com.aistudio.aiorbdemo.vxkrmq.test
mkdir -p "$evidence/baseline" "$evidence/current" "$evidence/avd"

write_failure() {
  printf 'classification=%s\nfailed_step=%s\n' "$1" "$2" > "$evidence/failure-classification.txt"
}

adb_bounded() {
  local limit="${ADB_COMMAND_TIMEOUT_SECONDS:-15}"
  timeout --signal=TERM --kill-after=5s "${limit}s" adb -s "$serial" "$@"
}

device_ready() {
  local state boot
  state="$(timeout --signal=TERM --kill-after=2s 8s adb -s "$serial" get-state 2>/dev/null)"
  [ "$state" = device ] || return 1
  boot="$(timeout --signal=TERM --kill-after=2s 8s adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
  [ "$boot" = 1 ]
}

wait_for_device_ready() {
  local duration deadline
  duration="$1"
  deadline=$((SECONDS + duration))
  timeout --signal=TERM --kill-after=3s 180s adb wait-for-device >/dev/null 2>&1 || true
  while [ "$SECONDS" -lt "$deadline" ]; do
    if device_ready; then return 0; fi
    sleep 3
  done
  return 1
}

recover_adb_device() {
  local deadline
  timeout --signal=TERM --kill-after=2s 10s adb start-server >/dev/null 2>&1 || true
  timeout --signal=TERM --kill-after=2s 10s adb reconnect offline > "$evidence/adb-reconnect.log" 2>&1 || true
  deadline=$((SECONDS + 90))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if device_ready; then
      timeout --signal=TERM --kill-after=2s 10s adb devices -l > "$evidence/adb-devices-recovered.txt" 2>&1
      return 0
    fi
    sleep 3
    timeout --signal=TERM --kill-after=2s 10s adb reconnect offline >> "$evidence/adb-reconnect.log" 2>&1 || true
  done
  timeout --signal=TERM --kill-after=2s 10s adb devices -l > "$evidence/adb-devices-recovered.txt" 2>&1
  return 1
}

run_instrumentation() {
  local directory="$1" selector="$2" name="$3" expected="${4:-1}"
  python3 "$workspace/tools/tab3_transition/run_android_instrumentation_method.py" \
    --serial "$serial" --test-package "$test_package" --selector "$selector" \
    --expected-tests "$expected" --timeout-seconds 300 \
    --log "$directory/$name.log" --junit "$directory/$name.xml"
}

copy_instrumentation_pair() {
  local directory="$1" name="$2"
  if [ "$directory/$name.log" != "$directory/instrumentation.log" ]; then
    cp "$directory/$name.log" "$directory/instrumentation.log"
  fi
  if [ "$directory/$name.xml" != "$directory/instrumentation.xml" ]; then
    cp "$directory/$name.xml" "$directory/instrumentation.xml"
  fi
}

printf 'runtime_started=%s\n' "$(date -u +%FT%TZ)" > "$evidence/runtime-started.txt"
config_file="$evidence/avd/config.ini"
if [ ! -s "$config_file" ] || [ ! -s "$evidence/avd/config-receipt.json" ] || [ ! -s "$evidence/avd/emulator-version.txt" ]; then
  write_failure EMULATOR_CONFIGURATION_FAILURE avd_hardware_configuration_receipt
  exit 90
fi
for expected in 'hw.ramSize=4096M' 'hw.heapSize=576M' 'hw.cpu.ncore=4'; do
  if ! grep -Fxq "$expected" "$config_file"; then
    write_failure EMULATOR_CONFIGURATION_FAILURE avd_hardware_configuration_receipt
    exit 90
  fi
done
timeout --signal=TERM --kill-after=3s 180s adb wait-for-device > "$evidence/adb-wait-for-device.log" 2>&1
if [ "$?" -ne 0 ] || ! wait_for_device_ready 180; then
  write_failure EMULATOR_BOOT_FAILURE api36_emulator_boot
  exit 91
fi

timeout --signal=TERM --kill-after=3s 15s adb -s "$serial" shell getprop > "$evidence/emulator-properties.txt" 2>&1
timeout --signal=TERM --kill-after=3s 20s adb -s "$serial" shell dumpsys SurfaceFlinger > "$evidence/surfaceflinger-before.txt" 2>&1
{
  printf '%s\n' '--- wm size ---'
  timeout --signal=TERM --kill-after=2s 10s adb -s "$serial" shell wm size 2>&1
  printf '%s\n' '--- wm density ---'
  timeout --signal=TERM --kill-after=2s 10s adb -s "$serial" shell wm density 2>&1
} > "$evidence/avd/runtime-display.txt"
api_level="$(timeout --signal=TERM --kill-after=3s 10s adb -s "$serial" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
abi="$(timeout --signal=TERM --kill-after=3s 10s adb -s "$serial" shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')"
printf 'api=%s\nabi=%s\n' "$api_level" "$abi" > "$evidence/avd/device-config.txt"
cat "$evidence/avd/runtime-display.txt" >> "$evidence/avd/device-config.txt"
timeout --signal=TERM --kill-after=3s 10s adb devices -l > "$evidence/avd/adb-devices.txt" 2>&1
if [ "$api_level" != 36 ]; then
  write_failure API_LEVEL_MISMATCH api36_api_level_gate
  exit 92
fi
if [ "$abi" != x86_64 ]; then
  write_failure ABI_MISMATCH api36_abi_gate
  exit 93
fi
if ! grep -Fq 'Physical size: 360x640' "$evidence/avd/runtime-display.txt" || \
   ! grep -Fq 'Physical density: 160' "$evidence/avd/runtime-display.txt"; then
  write_failure EMULATOR_CONFIGURATION_FAILURE api36_display_profile_gate
  exit 93
fi

# Build the pinned baseline APKs first, then run AndroidJUnitRunner directly.
# This avoids Gradle's hosted UTP device provider, which can leave this API36 AVD
# offline after instrumentation while adb shell calls wait forever.
baseline_apk="$baseline_dir/app/build/outputs/apk/debug/app-debug.apk"
baseline_test_apk="$baseline_dir/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
if [ ! -s "$baseline_apk" ] || [ ! -s "$baseline_test_apk" ]; then
  write_failure BASELINE_BUILD_FAILURE baseline_apk_build
  exit 94
fi
printf 'exit_code=0\nsource=prebuilt_before_emulator_launch\n' > "$evidence/baseline/build-exit-status.txt"

ADB_COMMAND_TIMEOUT_SECONDS=120 adb_bounded install -r "$baseline_apk" > "$evidence/baseline/apk-install.log" 2>&1
baseline_install_status=$?
ADB_COMMAND_TIMEOUT_SECONDS=120 adb_bounded install -r "$baseline_test_apk" > "$evidence/baseline/test-apk-install.log" 2>&1
baseline_test_install_status=$?
printf 'target_exit_code=%s\ntest_exit_code=%s\n' "$baseline_install_status" "$baseline_test_install_status" \
  > "$evidence/baseline/install-status.txt"
if [ "$baseline_install_status" -ne 0 ] || [ "$baseline_test_install_status" -ne 0 ]; then
  write_failure APK_INSTALL_FAILURE baseline_apk_install
  exit 95
fi

baseline_selector=com.example.waterworld.Tab3BaselineRenderCaptureTest#captureOriginalMainFinalSceneAtStaticT0
baseline_test_status=1
for attempt in 1 2; do
  attempt_dir="$evidence/baseline/attempt_$(printf '%02d' "$attempt")"
  baseline_last_attempt="$attempt_dir"
  mkdir -p "$attempt_dir"
  adb_bounded shell am force-stop "$target_package" > "$attempt_dir/force-stop.log" 2>&1
  adb_bounded shell pm clear "$target_package" > "$attempt_dir/pm-clear.log" 2>&1
  host_diag_dir="$evidence/host_diagnostics/baseline_attempt_$(printf '%02d' "$attempt")"
  api36_capture_host_snapshot "$host_diag_dir/host-before-instrumentation.txt"
  api36_start_host_monitor "$host_diag_dir" "$serial"
  run_instrumentation "$attempt_dir" "$baseline_selector" instrumentation
  baseline_test_status=$?
  api36_stop_host_monitor "$host_diag_dir"
  copy_instrumentation_pair "$attempt_dir" instrumentation
  if [ "$baseline_test_status" -eq 0 ]; then break; fi
  baseline_state="$(timeout --signal=TERM --kill-after=2s 8s adb -s "$serial" get-state 2>&1)"
  if ! grep -Eqi 'device offline|device .*not found|ADB_DEVICE_OFFLINE|INSTRUMENTATION_TIMEOUT' "$attempt_dir/instrumentation.log" && [ "$baseline_state" = device ]; then
    break
  fi
  if [ "$attempt" -ge 2 ] || ! recover_adb_device; then
    break
  fi
done
printf 'exit_code=%s\n' "$baseline_test_status" > "$evidence/baseline/exit-status.txt"
if [ "$baseline_test_status" -ne 0 ]; then
  timeout --signal=TERM --kill-after=2s 10s adb -s "$serial" devices -l > "$evidence/adb-devices-after-baseline.txt" 2>&1
  baseline_state="$(timeout --signal=TERM --kill-after=2s 8s adb -s "$serial" get-state 2>&1)"
  printf 'state=%s\n' "$baseline_state" > "$evidence/adb-state-after-baseline.txt"
  if grep -Eqi 'device offline|device .*not found|ADB_DEVICE_OFFLINE|INSTRUMENTATION_TIMEOUT' \
      "$baseline_last_attempt/instrumentation.log" "$evidence/adb-devices-after-baseline.txt" || [ "$baseline_state" != device ]; then
    write_failure ADB_DEVICE_FAILURE baseline_instrumentation_device
  else
    write_failure INSTRUMENTATION_FAILURE baseline_instrumentation
  fi
  timeout --signal=TERM --kill-after=2s 10s adb -s "$serial" logcat -d -v threadtime > "$evidence/baseline/logcat.txt" 2>&1 || true
  exit "$baseline_test_status"
fi

adb_bounded pull /sdcard/Android/data/$target_package/files/tab3_transition_p0_01_v1_3/baseline \
  "$evidence/baseline/capture" > "$evidence/baseline/adb-pull.log" 2>&1
baseline_pull_status=$?
printf 'exit_code=%s\n' "$baseline_pull_status" > "$evidence/baseline/adb-pull-status.txt"
if [ "$baseline_pull_status" -ne 0 ]; then
  if recover_adb_device; then
    adb_bounded pull /sdcard/Android/data/$target_package/files/tab3_transition_p0_01_v1_3/baseline \
      "$evidence/baseline/capture-retry" > "$evidence/baseline/adb-pull-retry.log" 2>&1
    baseline_pull_status=$?
  fi
fi
if [ "$baseline_pull_status" -ne 0 ]; then
  write_failure ADB_DEVICE_FAILURE baseline_capture_pull
  exit 96
fi
baseline_png="$(find "$evidence/baseline/capture" "$evidence/baseline/capture-retry" -type f -name final_scene.png -print -quit 2>/dev/null)"
if [ -z "$baseline_png" ]; then
  echo 'BASELINE_FINAL_SCENE_NOT_FOUND_AFTER_ADB_PULL' > "$evidence/baseline/capture-status.txt"
  write_failure BASELINE_CAPTURE_FAILURE baseline_final_scene
  exit 97
fi
cp "$baseline_png" "$evidence/baseline/final_scene.png"
timeout --signal=TERM --kill-after=2s 10s adb -s "$serial" logcat -d -v threadtime > "$evidence/baseline/logcat.txt" 2>&1 || true

cd "$workspace"
candidate_apk="$workspace/app/build/outputs/apk/debug/app-debug.apk"
candidate_test_apk="$workspace/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
if [ ! -s "$candidate_apk" ] || [ ! -s "$candidate_test_apk" ]; then
  write_failure CANDIDATE_BUILD_FAILURE exact_head_apk_build
  exit 98
fi
printf 'exit_code=0\nsource=prebuilt_before_emulator_launch\n' > "$evidence/current/candidate-build-status.txt"

timeout --signal=TERM --kill-after=2s 120s adb -s "$serial" install -r "$candidate_apk" \
  > "$evidence/current/candidate-apk-install.log" 2>&1
candidate_install_status=$?
timeout --signal=TERM --kill-after=2s 120s adb -s "$serial" install -r "$candidate_test_apk" \
  > "$evidence/current/candidate-test-apk-install.log" 2>&1
candidate_test_install_status=$?
if [ "$candidate_install_status" -ne 0 ] || [ "$candidate_test_install_status" -ne 0 ]; then
  write_failure APK_INSTALL_FAILURE exact_head_apk_install
  exit 99
fi

bash ./tools/tab3_transition/run_r1_2_api36_rounds.sh \
  "$evidence/current" "$GITHUB_SHA" "$candidate_apk" "$candidate_test_apk" \
  > "$evidence/r1_2_six_round_runner.log" 2>&1
rounds_status=$?
printf 'exit_code=%s\n' "$rounds_status" > "$evidence/current/six-round-runner-status.txt"
if [ "$rounds_status" -ne 0 ]; then
  if [ ! -s "$evidence/failure-classification.txt" ]; then
    if grep -Eqi 'device offline|device .*not found|ADB_DEVICE_OFFLINE|INSTRUMENTATION_TIMEOUT' "$evidence/r1_2_six_round_runner.log"; then
      write_failure ADB_DEVICE_FAILURE orb_glyph_r1_2_six_rounds
    else
      write_failure SIX_ROUND_API36_FAILURE orb_glyph_r1_2_six_rounds
    fi
  fi
  timeout --signal=TERM --kill-after=2s 10s adb -s "$serial" logcat -d -v threadtime > "$evidence/current/logcat.txt" 2>&1 || true
  timeout --signal=TERM --kill-after=2s 10s adb devices -l > "$evidence/adb-devices.txt" 2>&1 || true
  exit "$rounds_status"
fi

mkdir -p "$evidence/current/diagnostics"
for diagnostic_class in \
  com.example.waterworld.TransitionMaskCaptureGpuTest \
  com.example.waterworld.TransitionMaskDiagnosticContractTest; do
  diagnostic_name="${diagnostic_class##*.}"
  run_instrumentation "$evidence/current/diagnostics" "$diagnostic_class" "$diagnostic_name" 0
  diagnostic_status=$?
  if [ "$diagnostic_status" -ne 0 ]; then
    write_failure DIAGNOSTIC_INSTRUMENTATION_FAILURE "$diagnostic_name"
    exit "$diagnostic_status"
  fi
done

for file in app/build/outputs/androidTest-results/connected/debug; do
  rm -rf "$file"
done
timeout --signal=TERM --kill-after=2s 30s adb -s "$serial" pull \
  "/sdcard/Android/data/$target_package/files/tab3_transition_p0_01_v1_3" \
  "$evidence/current/instrumentation" > "$evidence/current/adb-pull.log" 2>&1
current_pull_status=$?
printf 'exit_code=%s\n' "$current_pull_status" > "$evidence/current/adb-pull-status.txt"
timeout --signal=TERM --kill-after=2s 10s adb -s "$serial" logcat -d -v threadtime > "$evidence/current/logcat.txt" 2>&1 || true
timeout --signal=TERM --kill-after=2s 10s adb devices -l > "$evidence/adb-devices.txt" 2>&1 || true
if [ "$current_pull_status" -ne 0 ]; then
  write_failure ADB_DEVICE_FAILURE diagnostic_capture_pull
  exit 100
fi
exit 0
