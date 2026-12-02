#!/usr/bin/env bash
set +e
mkdir -p "$GITHUB_WORKSPACE/api36-evidence/baseline" "$GITHUB_WORKSPACE/api36-evidence/current"
mkdir -p "$GITHUB_WORKSPACE/api36-evidence/avd"
write_failure() {
  printf '%s\n' "$1" > "$GITHUB_WORKSPACE/api36-evidence/failure-classification.txt"
  printf 'failed_step=%s\n' "$2" >> "$GITHUB_WORKSPACE/api36-evidence/failure-classification.txt"
}
printf 'runtime_started=%s\n' "$(date -u +%FT%TZ)" > "$GITHUB_WORKSPACE/api36-evidence/runtime-started.txt"
adb wait-for-device
boot_deadline=$((SECONDS + 180))
boot_completed="$(adb shell getprop sys.boot_completed | tr -d '\r')"
while [ "$boot_completed" != 1 ] && [ "$SECONDS" -lt "$boot_deadline" ]; do
  sleep 2
  boot_completed="$(adb shell getprop sys.boot_completed | tr -d '\r')"
done
printf 'sys.boot_completed=%s\n' "$boot_completed" > "$GITHUB_WORKSPACE/api36-evidence/avd/boot-completed.txt"
if [ "$boot_completed" != 1 ]; then
  write_failure EMULATOR_BOOT_FAILURE api36_emulator_boot
  exit 91
fi
adb shell getprop > "$GITHUB_WORKSPACE/api36-evidence/emulator-properties.txt"
adb shell dumpsys SurfaceFlinger > "$GITHUB_WORKSPACE/api36-evidence/surfaceflinger-before.txt"
api_level="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
if [ "$api_level" != 36 ]; then
  write_failure API_LEVEL_MISMATCH api36_api_level_gate
  exit 92
fi
abi="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
printf 'api=%s\nabi=%s\n' "$api_level" "$abi" > "$GITHUB_WORKSPACE/api36-evidence/avd/device-config.txt"
if [ "$abi" != x86_64 ]; then
  write_failure ABI_MISMATCH api36_abi_gate
  exit 93
fi
adb devices -l > "$GITHUB_WORKSPACE/api36-evidence/avd/adb-devices.txt"

cd "$TAB3_BASELINE_DIR"
bash ./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.example.waterworld.Tab3BaselineRenderCaptureTest \
  --stacktrace > "$GITHUB_WORKSPACE/api36-evidence/baseline/gradle-instrumentation.log" 2>&1
baseline_status=$?
echo "exit_code=$baseline_status" > "$GITHUB_WORKSPACE/api36-evidence/baseline/exit-status.txt"
adb pull /sdcard/Android/data/com.aistudio.aiorbdemo.vxkrmq/files/tab3_transition_p0_01_v1_3/baseline \
  "$GITHUB_WORKSPACE/api36-evidence/baseline/capture" \
  > "$GITHUB_WORKSPACE/api36-evidence/baseline/adb-pull.log" 2>&1
baseline_pull_status=$?
echo "exit_code=$baseline_pull_status" > "$GITHUB_WORKSPACE/api36-evidence/baseline/adb-pull-status.txt"
baseline_png="$(find "$GITHUB_WORKSPACE/api36-evidence/baseline/capture" -type f -name final_scene.png -print -quit 2>/dev/null)"
if [ -n "$baseline_png" ]; then
  cp "$baseline_png" "$GITHUB_WORKSPACE/api36-evidence/baseline/final_scene.png"
else
  echo 'BASELINE_FINAL_SCENE_NOT_FOUND_AFTER_ADB_PULL' > "$GITHUB_WORKSPACE/api36-evidence/baseline/capture-status.txt"
fi
adb logcat -d -v threadtime > "$GITHUB_WORKSPACE/api36-evidence/baseline/logcat.txt" 2>&1

cd "$GITHUB_WORKSPACE"
bash ./tools/tab3_transition/run_r1_2_api36_rounds.sh \
  "$GITHUB_WORKSPACE/api36-evidence/current" "$GITHUB_SHA" \
  > "$GITHUB_WORKSPACE/api36-evidence/r1_2_six_round_runner.log" 2>&1
rounds_status=$?
printf 'exit_code=%s\n' "$rounds_status" > "$GITHUB_WORKSPACE/api36-evidence/current/six-round-runner-status.txt"
bash ./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.example.waterworld.TransitionMaskCaptureGpuTest,com.example.waterworld.TransitionMaskDiagnosticContractTest \
  --stacktrace > api36-evidence/current/gradle-instrumentation.log 2>&1
current_status=$?
echo "exit_code=$current_status" > api36-evidence/current/exit-status.txt
adb pull /sdcard/Android/data/com.aistudio.aiorbdemo.vxkrmq/files/tab3_transition_p0_01_v1_3 \
  api36-evidence/current/instrumentation \
  > api36-evidence/current/adb-pull.log 2>&1
current_pull_status=$?
echo "exit_code=$current_pull_status" > api36-evidence/current/adb-pull-status.txt
adb logcat -d -v threadtime > api36-evidence/current/logcat.txt 2>&1
adb devices -l > api36-evidence/adb-devices.txt 2>&1

if [ "$baseline_status" -ne 0 ]; then
  echo 'INSTRUMENTATION_FAILURE' > api36-evidence/failure-classification.txt
  echo 'failed_step=baseline_instrumentation' >> api36-evidence/failure-classification.txt
  exit "$baseline_status"
fi
if [ "$baseline_pull_status" -ne 0 ]; then
  echo 'ADB_DEVICE_FAILURE' > api36-evidence/failure-classification.txt
  echo 'failed_step=baseline_capture_pull' >> api36-evidence/failure-classification.txt
  exit "$baseline_pull_status"
fi
if [ "$current_status" -ne 0 ]; then
  if grep -Eqi 'shader|GL context|EGL' api36-evidence/current/gradle-instrumentation.log api36-evidence/current/logcat.txt; then
    echo 'GL_CONTEXT_FAILURE' > api36-evidence/failure-classification.txt
  else
    echo 'INSTRUMENTATION_FAILURE' > api36-evidence/failure-classification.txt
  fi
  echo 'failed_step=diagnostic_instrumentation' >> api36-evidence/failure-classification.txt
  exit "$current_status"
fi
if [ "$current_pull_status" -ne 0 ]; then
  echo 'ADB_DEVICE_FAILURE' > api36-evidence/failure-classification.txt
  echo 'failed_step=diagnostic_capture_pull' >> api36-evidence/failure-classification.txt
  exit "$current_pull_status"
fi
if [ "$rounds_status" -ne 0 ]; then
  if [ -s api36-evidence/current/SIX_ROUND_EXECUTION_LEDGER.json ]; then
    echo 'SIX_ROUND_API36_FAILURE' > api36-evidence/failure-classification.txt
    echo 'failed_step=orb_glyph_r1_2_six_rounds' >> api36-evidence/failure-classification.txt
  else
    echo 'INSTRUMENTATION_FAILURE' > api36-evidence/failure-classification.txt
    echo 'failed_step=orb_glyph_r1_2_round_harness' >> api36-evidence/failure-classification.txt
  fi
  exit "$rounds_status"
fi

exit 0
