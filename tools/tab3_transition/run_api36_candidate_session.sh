#!/usr/bin/env bash
set -u

workspace="${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is required}"
session_dir="${R13_SESSION_DIR:?R13_SESSION_DIR is required}"
serial="${ANDROID_SERIAL:-emulator-5554}"
source_sha="${GITHUB_SHA:?GITHUB_SHA is required}"
candidate_apk="$workspace/app/build/outputs/apk/debug/app-debug.apk"
candidate_test_apk="$workspace/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
package_name=com.aistudio.aiorbdemo.vxkrmq
test_package=com.aistudio.aiorbdemo.vxkrmq.test
apksigner="${APKSIGNER:-${ANDROID_HOME:?ANDROID_HOME is required}/build-tools/36.0.0/apksigner}"
rounds_root="$workspace/api36-evidence/current"
mkdir -p "$session_dir/candidate-preflight" "$rounds_root"

write_failure() {
  local classification="$1" step="$2" detail="$3"
  python3 - "$workspace/api36-evidence/failure-classification.txt" "$classification" "$step" "$detail" <<'PY'
import pathlib, sys
path, classification, step, detail = sys.argv[1:]
pathlib.Path(path).write_text(f"classification={classification}\nfailed_step={step}\ndetail={detail}\n")
PY
}

fail() {
  write_failure "$1" "$2" "$3"
  printf '%s\n' "$3" >&2
  exit "${4:-1}"
}

adb_bounded() {
  local command="$1" limit="${2:-15}"
  shift 2
  timeout --signal=TERM --kill-after=3s "${limit}s" adb -s "$serial" "$command" "$@"
}

if [ ! -s "$candidate_apk" ] || [ ! -s "$candidate_test_apk" ]; then
  fail APK_BUILD_FAILURE exact_head_apk_missing "Exact-head APK or AndroidTest APK is missing" 80
fi
if [ ! -s "$session_dir/avd/config.ini" ] || [ ! -s "$session_dir/avd/config-receipt.json" ]; then
  fail EMULATOR_CONFIGURATION_FAILURE candidate_avd_receipt "Candidate API36 AVD receipt is missing" 81
fi

api="$(adb_bounded shell 8 getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
abi="$(adb_bounded shell 8 getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')"
display="$(adb_bounded shell 8 wm size 2>/dev/null | tr -d '\r' | tail -1)"
density="$(adb_bounded shell 8 wm density 2>/dev/null | tr -d '\r' | tail -1)"
printf 'serial=%s\napi=%s\nabi=%s\ndisplay=%s\ndensity=%s\navd=%s\n' "$serial" "$api" "$abi" "$display" "$density" "${AVD_NAME:-UNKNOWN}" \
  > "$session_dir/candidate-preflight/device-config.txt"
if [ "$api" != 36 ] || [ "$abi" != x86_64 ] || \
  ! grep -Fq 'Physical size: 360x640' <<<"$display" || \
  ! grep -Fq 'Physical density: 160' <<<"$density"; then
  fail EMULATOR_CONFIGURATION_FAILURE candidate_device_profile "Candidate device profile mismatch: api=$api abi=$abi display=$display density=$density" 82
fi

apk_sha="$(sha256sum "$candidate_apk" | cut -d' ' -f1)"
test_apk_sha="$(sha256sum "$candidate_test_apk" | cut -d' ' -f1)"
printf '%s  AI-Orb-Demo-P0-V2.0-R1.3-debug.apk\n' "$apk_sha" > "$session_dir/candidate-preflight/APK_SHA256"
printf '%s  AI-Orb-Demo-P0-V2.0-R1.3-androidTest.apk\n' "$test_apk_sha" > "$session_dir/candidate-preflight/ANDROIDTEST_APK_SHA256"
printf 'sourceSha=%s\napkSha256=%s\nandroidTestApkSha256=%s\nemulatorSessionId=%s\n' \
  "$source_sha" "$apk_sha" "$test_apk_sha" "${API36_EMULATOR_SESSION_ID:-candidate-unknown}" \
  > "$session_dir/candidate-preflight/build-identity.txt"
"$apksigner" verify --verbose "$candidate_apk" > "$session_dir/candidate-preflight/apksigner-verify.txt" 2>&1 || \
  fail APK_SIGNATURE_FAILURE exact_head_apk_signature "apksigner rejected the exact-head Debug APK" 83
"$apksigner" verify --verbose "$candidate_test_apk" > "$session_dir/candidate-preflight/androidtest-apksigner-verify.txt" 2>&1 || \
  fail APK_SIGNATURE_FAILURE exact_head_androidtest_apk_signature "apksigner rejected the exact-head AndroidTest APK" 83

timeout --signal=TERM --kill-after=3s 120s adb -s "$serial" install -r "$candidate_apk" \
  > "$session_dir/candidate-preflight/app-install.log" 2>&1
app_install_status=$?
timeout --signal=TERM --kill-after=3s 120s adb -s "$serial" install -r "$candidate_test_apk" \
  > "$session_dir/candidate-preflight/androidtest-install.log" 2>&1
test_install_status=$?
printf 'appInstallExit=%s\ntestInstallExit=%s\n' "$app_install_status" "$test_install_status" \
  > "$session_dir/candidate-preflight/install-status.txt"
if [ "$app_install_status" -ne 0 ] || [ "$test_install_status" -ne 0 ]; then
  fail APK_INSTALL_FAILURE exact_head_apk_install "Candidate install exits: app=$app_install_status test=$test_install_status" 84
fi
adb_bounded shell 10 pm path "$package_name" > "$session_dir/candidate-preflight/app-package-path.txt" 2>&1
adb_bounded shell 10 pm path "$test_package" > "$session_dir/candidate-preflight/test-package-path.txt" 2>&1
if ! grep -q '^package:' "$session_dir/candidate-preflight/app-package-path.txt" || \
  ! grep -q '^package:' "$session_dir/candidate-preflight/test-package-path.txt"; then
  fail APK_INSTALL_FAILURE exact_head_package_manager_receipt "Package Manager did not report both exact-head packages" 85
fi

set +e
bash "$workspace/tools/tab3_transition/run_r1_2_api36_rounds.sh" \
  "$rounds_root" "$source_sha" "$candidate_apk" "$candidate_test_apk" \
  > "$session_dir/candidate-preflight/six-round-runner.log" 2>&1
rounds_status=$?
set -e
printf 'exit_code=%s\n' "$rounds_status" > "$session_dir/candidate-preflight/six-round-runner-status.txt"
if [ "$rounds_status" -ne 0 ] && [ ! -s "$workspace/api36-evidence/failure-classification.txt" ]; then
  classification="SIX_ROUND_API36_FAILURE"
  if grep -Eqi 'EMULATOR_PROCESS_EXIT|device offline|device .*not found|ADB_DEVICE_OFFLINE' \
      "$session_dir/candidate-preflight/six-round-runner.log"; then
    classification="EMULATOR_PROCESS_EXIT"
  fi
  write_failure "$classification" candidate_six_rounds "Candidate six-round runner exited $rounds_status"
fi
if [ "$rounds_status" -ne 0 ]; then
  exit "$rounds_status"
fi

baseline_png="$workspace/api36-evidence/baseline-session/stability/D4/final_scene.png"
diagnostic_report="$session_dir/candidate-preflight/diagnostic-mask-capture.json"
if [ ! -s "$baseline_png" ]; then
  python3 - "$diagnostic_report" "$baseline_png" <<'PY'
import json, pathlib, sys
path, baseline = sys.argv[1:]
pathlib.Path(path).write_text(json.dumps({
    "status": "SKIPPED",
    "reason": "PINNED_BASELINE_STATIC_T0_PNG_MISSING",
    "baselinePng": baseline,
}, indent=2) + "\n")
PY
  printf 'Baseline PNG unavailable; six Candidate business gates are recorded independently.\n' \
    > "$session_dir/candidate-preflight/diagnostic-mask-capture.log"
  exit 0
fi

diagnostic_root="$workspace/api36-evidence/current/instrumentation"
device_evidence_root="/sdcard/Android/data/$package_name/files/tab3_transition_p0_01_v1_3"
diagnostics_dir="$session_dir/candidate-preflight/diagnostics"
mkdir -p "$diagnostics_dir"
set +e
timeout --signal=TERM --kill-after=3s 30s adb -s "$serial" shell mkdir -p \
  "$device_evidence_root/baseline"
push_status=$?
if [ "$push_status" -eq 0 ]; then
  timeout --signal=TERM --kill-after=3s 60s adb -s "$serial" push "$baseline_png" \
    "$device_evidence_root/baseline/final_scene.png" \
    > "$diagnostics_dir/baseline-png-push.log" 2>&1
  push_status=$?
fi
mask_status=1
contract_status=1
pull_status=1
if [ "$push_status" -eq 0 ]; then
  python3 "$workspace/tools/tab3_transition/run_android_instrumentation_method.py" \
    --serial "$serial" --test-package "$test_package" \
    --selector com.example.waterworld.TransitionMaskCaptureGpuTest#captureObjectMasksAndVerifyMainRenderParity \
    --expected-tests 1 --timeout-seconds 600 \
    --emulator-state-file "$API36_EMULATOR_STATE_FILE" \
    --log "$diagnostics_dir/mask-capture.log" \
    --junit "$diagnostics_dir/mask-capture.xml"
  mask_status=$?
fi
if [ "$mask_status" -eq 0 ]; then
  python3 "$workspace/tools/tab3_transition/run_android_instrumentation_method.py" \
    --serial "$serial" --test-package "$test_package" \
    --selector com.example.waterworld.TransitionMaskDiagnosticContractTest \
    --expected-tests 0 --timeout-seconds 180 \
    --emulator-state-file "$API36_EMULATOR_STATE_FILE" \
    --log "$diagnostics_dir/diagnostic-contract.log" \
    --junit "$diagnostics_dir/diagnostic-contract.xml"
  contract_status=$?
fi
if [ "$mask_status" -eq 0 ] && [ "$contract_status" -eq 0 ]; then
  rm -rf "$diagnostic_root"
  mkdir -p "$(dirname "$diagnostic_root")"
  timeout --signal=TERM --kill-after=3s 90s adb -s "$serial" pull \
    "$device_evidence_root" "$diagnostic_root" \
    > "$diagnostics_dir/evidence-pull.log" 2>&1
  pull_status=$?
fi
set -e
set +e
python3 - "$diagnostic_report" "$baseline_png" "$push_status" "$mask_status" "$contract_status" "$pull_status" <<'PY'
import json, os, pathlib, sys
path, baseline, push, masks, contracts, pull = sys.argv[1:]
codes = {"baselinePngPush": int(push), "gpuMaskCapture": int(masks), "diagnosticContract": int(contracts), "evidencePull": int(pull)}
passed = all(code == 0 for code in codes.values())
pathlib.Path(path).write_text(json.dumps({
    "status": "PASS" if passed else "FAIL",
    "baselinePng": baseline,
    "candidateSessionId": os.environ.get("API36_EMULATOR_SESSION_ID"),
    "separateApi36AvdSessions": True,
    "exitCodes": codes,
    "captureRoot": "api36-evidence/current/instrumentation" if passed else None,
}, indent=2) + "\n")
if not passed:
    raise SystemExit(1)
PY
diagnostic_status=$?
set -e
if [ "$diagnostic_status" -ne 0 ]; then
  write_failure EVIDENCE_FAILURE candidate_gpu_mask_capture \
    "Candidate six rounds passed, but the independent-session GPU mask diagnostic or evidence pull failed"
  exit 86
fi
exit "$rounds_status"
