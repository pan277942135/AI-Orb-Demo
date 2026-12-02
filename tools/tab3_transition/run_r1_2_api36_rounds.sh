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
source_base="$(git -C "$repo_root" rev-parse "$source_sha"^ 2>/dev/null)"
apk_sha=""
emulator_version="$(cat "$GITHUB_WORKSPACE/api36-evidence/avd/emulator-version.txt" 2>/dev/null || cat "$GITHUB_WORKSPACE/api36-evidence/emulator-version.txt" 2>/dev/null || true)"
config_path="$GITHUB_WORKSPACE/api36-evidence/avd/config.ini"
test_status=0

mkdir -p "$rounds_root"
if [ -s "$apk_path" ]; then
  apk_sha="$(sha256sum "$apk_path" | cut -d' ' -f1)"
  printf '%s  AI-Orb-Demo-P0-V2.0-R1.2-debug.apk\n' "$apk_sha" > "$rounds_root/APK_SHA256"
fi
adb_bounded() {
  local limit="${ADB_COMMAND_TIMEOUT_SECONDS:-15}"
  timeout --signal=TERM --kill-after=3s "${limit}s" adb -s "$serial" "$@"
}

emulator_api="$(adb_bounded shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
emulator_abi="$(adb_bounded shell getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')"

update_ledger() {
  python3 - "$rounds_root" "$source_sha" "$apk_sha" "$emulator_api" "$emulator_abi" "$emulator_version" "$test_status" <<'PY'
import json, pathlib, sys
root = pathlib.Path(sys.argv[1]); source, apk, api, abi, emulator, exit_code = sys.argv[2:]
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
        rows.append({"round":f"round_{index:02d}","candidateSourceSha":source,"apkSha256":apk or None,"emulatorApi":int(api or 0),"emulatorAbi":abi,"emulatorVersion":emulator.strip(),"roundStatus":"NOT_RUN","reason":"Earlier round failed; inspect its evidence before retrying."})
ledger = {"taskId":"ORB_GLYPH_P0_V2_0_R1_2_GLES_API36_SIX_ROUND_CLOSURE","sourceSha":source,"apkSha256":apk or None,"emulator":{"runner":"ubuntu-24.04","api":int(api or 0),"abi":abi,"version":emulator.strip(),"gpu":"SwiftShader"},"rounds":rows,"sixRoundsPassed":len(rows)==6 and all(row.get("roundStatus")=="PASS" for row in rows),"runnerExitCode":int(exit_code)}
(root / "SIX_ROUND_EXECUTION_LEDGER.json").write_text(json.dumps(ledger, indent=2) + "\n")
if rows:
    (root / "BUILD_IDENTITY.json").write_text(json.dumps({"sourceSha":source,"apkSha256":apk or None,"emulatorApi":int(api or 0),"emulatorAbi":abi,"emulatorVersion":emulator.strip()},indent=2)+"\n")
PY
}

trap 'test_status=1; update_ledger; exit 143' TERM
trap 'test_status=1; update_ledger; exit 130' INT
update_ledger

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
  printf '{"round":"%s","candidateSourceSha":"%s","apkSha256":"%s","emulatorApi":%s,"emulatorAbi":"%s","emulatorVersion":"%s","testObjective":"%s","roundStatus":"IN_PROGRESS"}\n' \
    "$round_name" "$source_sha" "$apk_sha" "${emulator_api:-0}" "$emulator_abi" "$emulator_version" "$title" \
    > "$round_dir/round-state.json"
  update_ledger
  {
    printf 'api=%s\nabi=%s\nemulator_version=%s\n' "$emulator_api" "$emulator_abi" "$emulator_version"
    printf 'boot_completed=%s\n' "$(adb_bounded shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')"
    printf 'uptime='; adb_bounded shell uptime 2>&1
  } > "$round_dir/emulator_boot.log"
  if [ -s "$config_path" ]; then cp "$config_path" "$round_dir/emulator_config.ini"; fi
  if [ "$sequence" -eq 1 ] && [ -s "$apk_path" ]; then
    cp "$apk_path" "$round_dir/AI-Orb-Demo-P0-V2.0-R1.2-debug.apk"
  fi
  python3 - "$round_dir/emulator_config.json" "$round_dir/emulator_config.ini" "$emulator_api" "$emulator_abi" "$emulator_version" <<'PY'
import json, pathlib, sys
destination, config, api, abi, version = sys.argv[1:]
values = {}
if pathlib.Path(config).exists():
    for line in pathlib.Path(config).read_text(errors="replace").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            values[key] = value
json.dump({"runner":"ubuntu-24.04","api":int(api or 0),"abi":abi,"emulatorVersion":version.strip(),"gpu":"SwiftShader","kvmRequired":True,"hw.ramSize":values.get("hw.ramSize"),"hw.heapSize":values.get("hw.heapSize"),"hw.cpu.ncore":values.get("hw.cpu.ncore")}, open(destination,"w"), indent=2)
open(destination,"a").write("\n")
PY
  adb_bounded shell getprop > "$round_dir/emulator-properties.txt" 2>&1
  timeout --signal=TERM --kill-after=3s 10s adb devices -l > "$round_dir/adb_devices.txt" 2>&1
  adb_bounded shell dumpsys meminfo "$package_name" > "$round_dir/app_meminfo_before.txt" 2>&1
  adb_bounded shell am force-stop "$package_name" >/dev/null 2>&1
  adb_bounded shell pm clear "$package_name" > "$round_dir/app-data-reset.txt" 2>&1

  build_status=0
  printf 'prebuilt_sha256=%s\n' "$apk_sha" > "$round_dir/build.log"
  printf '%s  %s\n' "$apk_sha" AI-Orb-Demo-P0-V2.0-R1.2-debug.apk > "$round_dir/apk.sha256"
  aapt dump badging "$apk_path" > "$round_dir/apk-badging.txt" 2>&1
  ADB_COMMAND_TIMEOUT_SECONDS=120 adb_bounded install -r "$apk_path" > "$round_dir/apk-install.log" 2>&1
  install_status=$?
  if [ "$install_status" -eq 0 ]; then
    ADB_COMMAND_TIMEOUT_SECONDS=120 adb_bounded install -r "$test_apk_path" > "$round_dir/test-apk-install.log" 2>&1
    install_status=$?
  fi
  printf 'exit_code=%s\n' "$install_status" > "$round_dir/apk-install-status.txt"
  python3 - "$round_dir/build_identity.json" "$source_sha" "$apk_sha" "$round_name" "$emulator_api" "$emulator_abi" "$emulator_version" <<'PY'
import json, sys
json.dump({"schema":"orb-glyph-build-identity/1.0","buildRevision":sys.argv[2],"apkSha256":sys.argv[3] or None,"round":sys.argv[4],"emulatorApi":int(sys.argv[5] or 0),"emulatorAbi":sys.argv[6],"emulatorVersion":sys.argv[7].strip()},open(sys.argv[1],"w"),indent=2)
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
  recording_path="/sdcard/Movies/ai_orb_r1_2_${round_name}.mp4"
  record_status=1
  if [ "$launch_status" -eq 0 ]; then
    if [ "$sequence" -eq 5 ]; then
      recording_path=/sdcard/Movies/ai_orb_r1_2_round05_ci.mp4
      echo 'Round 5 starts recording after prewarm, immediately before the real animation tap.' > "$round_dir/screenrecord-start.log"
    else
      adb_bounded shell "mkdir -p /sdcard/Movies; screenrecord --time-limit 60 $recording_path >/dev/null 2>&1 &" \
        > "$round_dir/screenrecord-start.log" 2>&1
    fi
    echo "$recording_path" > "$round_dir/screenrecord-device-path.txt"
  fi
  if [ "$build_status" -eq 0 ] && [ "$install_status" -eq 0 ] && [ "$launch_status" -eq 0 ]; then
    python3 "$runner" --serial "$serial" --test-package "$test_package" \
      --selector "com.example.waterworld.OrbGlyphP0R1_2Api36RoundTest#$method" \
      --expected-tests 1 --timeout-seconds 900 \
      --log "$round_dir/instrumentation.log" --junit "$round_dir/instrumentation.xml"
    instrumentation_status=$?
  else
    instrumentation_status=1
    echo 'BUILD_INSTALL_OR_LAUNCH_GATE_FAILED' > "$round_dir/instrumentation.log"
    printf '<?xml version="1.0" encoding="UTF-8"?><testsuite name="%s" tests="1" failures="1"><testcase classname="%s" name="%s"><failure message="build/install/launch gate failed"/></testcase></testsuite>\n' \
      "$method" "com.example.waterworld.OrbGlyphP0R1_2Api36RoundTest" "$method" > "$round_dir/instrumentation.xml"
  fi
  printf 'exit_code=%s\n' "$instrumentation_status" > "$round_dir/instrumentation-status.txt"
  if [ "$launch_status" -eq 0 ]; then
    adb_bounded shell 'kill -2 $(pidof screenrecord) 2>/dev/null || true' >/dev/null 2>&1
    sleep 1
    timeout --signal=TERM --kill-after=3s 30s adb -s "$serial" pull "$recording_path" "$round_dir/screenrecord.mp4" > "$round_dir/screenrecord-pull.log" 2>&1
    record_status=$?
    if [ ! -s "$round_dir/screenrecord.mp4" ]; then record_status=1; fi
  fi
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
  if [ -s "$round_dir/app_external_files/orb_glyph_prewarm/current/shader_compile_report.json" ]; then
    cp "$round_dir/app_external_files/orb_glyph_prewarm/current/shader_compile_report.json" "$round_dir/shader_compile_report.json"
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
  prewarm_dir="$round_dir/app_external_files/orb_glyph_prewarm/current"
  for name in shader_compile_report.json prewarm_runtime_manifest.json transition_capture_progress.json transition_mask_capture_manifest.json transition_mask_evidence_manifest.json; do
    if [ -s "$prewarm_dir/$name" ]; then cp "$prewarm_dir/$name" "$round_dir/$name"; fi
  done
  latest_attempt_dir="$(find "$round_dir/app_external_files/orb_glyph" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort | tail -1)"
  if [ -n "$latest_attempt_dir" ]; then
    for name in transition_runtime_diagnostics.json animation_timing_report.json attempt_journal.json build_identity.json; do
      if [ -s "$latest_attempt_dir/$name" ]; then cp "$latest_attempt_dir/$name" "$round_dir/$name"; fi
    done
  fi

  python3 - "$round_dir" "$round_name" "$title" "$method" "$source_sha" "$apk_sha" "$emulator_api" "$emulator_abi" "$emulator_version" "$build_status" "$install_status" "$launch_status" "$instrumentation_status" "$pull_status" "$record_status" "$junit_copy_status" "$source_base" <<'PY'
import json, pathlib, re, sys, xml.etree.ElementTree as ET
(directory, round_name, title, method, source, apk, api, abi, emulator,
 build, install, launch, instrumentation, pull, recording, junit_copy, base) = sys.argv[1:]
root = pathlib.Path(directory)
codes = {"build":int(build), "install":int(install), "launch":int(launch), "instrumentation":int(instrumentation), "evidencePull":int(pull), "screenrecord":int(recording)}
status = "PASS" if all(value == 0 for value in codes.values()) else "FAIL"
tests = failures = 0
for path in (root / "junit").rglob("*.xml"):
    try: parsed = ET.parse(path).getroot()
    except (ET.ParseError, OSError): continue
    suites = [parsed] if parsed.tag == "testsuite" else list(parsed.iter("testsuite"))
    for suite in suites:
        tests += int(suite.get("tests", 0))
        failures += int(suite.get("failures", 0)) + int(suite.get("errors", 0))
text = ""
for name in ("instrumentation.log", "logcat_all.txt", "build.log"):
    path = root / name
    if path.exists(): text += path.read_text(errors="replace") + "\n"
category = "NONE" if status == "PASS" else "APP_CODE_DEFECT"
if status != "PASS":
    if int(install) != 0 or int(launch) != 0: category = "EMULATOR_INFRA_BLOCKED" if int(build) == 0 else "APP_CODE_DEFECT"
    if re.search(r"S0032|Shader compile failed|GLSL.*compile", text, re.I): category = "GLSL_COMPILE_DEFECT"
    elif re.search(r"Program link failed|GLSL.*link", text, re.I): category = "GLSL_LINK_DEFECT"
    elif re.search(r"EGL_BAD|GL_CONTEXT_LOST|OpenGL ES context", text, re.I): category = "GPU_RUNTIME_DEFECT"
    elif re.search(r"ANR|lowmemorykiller|OutOfMemoryError", text, re.I): category = "MEMORY_DEFECT"
    elif re.search(r"ActivityScenario|recreate|RESUMED|STARTED", text, re.I): category = "LIFECYCLE_DEFECT"
    elif re.search(r"Evidence|ZIP|SAF|partial_evidence", text, re.I): category = "EVIDENCE_DEFECT"
    elif re.search(r"UiAutomator|button visible|SAF save", text, re.I): category = "UI_AUTOMATION_DEFECT"
    elif int(pull) != 0 or int(recording) != 0: category = "EMULATOR_INFRA_BLOCKED"
if status == "PASS" and (tests != 1 or failures != 0):
    status = "FAIL"; category = "UI_AUTOMATION_DEFECT"
    codes["expectedJUnitTestCount"] = 1
    if failures == 0: failures = 1
identity_errors = []
identity_file = root / "build_identity.json"
if identity_file.is_file():
    try:
        identity = json.loads(identity_file.read_text())
        if identity.get("buildRevision") != source: identity_errors.append("BUILD_REVISION_MISMATCH")
        if identity.get("apkSha256") != apk: identity_errors.append("APK_SHA256_MISMATCH")
    except (ValueError, OSError): identity_errors.append("BUILD_IDENTITY_INVALID_JSON")
else:
    identity_errors.append("BUILD_IDENTITY_MISSING")
codes["buildIdentity"] = 0 if not identity_errors else 1
if identity_errors:
    status = "FAIL"; category = "EVIDENCE_DEFECT"
report = {
    "round":round_name,"baseCommitSha":base,"candidateSourceSha":source,
    "apkSha256":apk or None,"emulatorApi":int(api or 0),"emulatorAbi":abi,
    "emulatorVersion":emulator.strip(),"glRenderer":None,"testObjective":title,
    "testsExecuted":tests,"testsPassed":max(0,tests-failures),"testsFailed":failures,
    "failureRootCause":None if status == "PASS" else (";".join(identity_errors) if identity_errors else "See instrumentation.log, logcat_all.txt, app_external_files runtime evidence, and JUnit XML."),
    "modifiedFiles":[],
    "fixDescription":"No source mutation between objective-specific acceptance rounds; all gates use this exact candidate SHA. A failing gate stops later rounds for root-cause review before another exact-head run.",
    "retestResult":"PASS_ON_THIS_CANDIDATE" if status == "PASS" else "PENDING_SOURCE_REVIEW",
    "progressDelta":(title + " gate passed on API36") if status == "PASS" else (title + " remains unverified after this failure"),
    "roundStatus":status,"failureClassification":category,
    "evidenceZip":"r1_2_round_evidence.zip","exitCodes":codes,
}
gl_file = root / "gl_device_info.json"
if gl_file.exists():
    try: report["glRenderer"] = json.loads(gl_file.read_text()).get("glRenderer")
    except (ValueError, OSError): pass
(root / "round-metadata.json").write_text(json.dumps(report, indent=2) + "\n")
(root / "failure_classification.json").write_text(json.dumps({"classification":category,"roundStatus":status,"exitCodes":codes,"rootCause":report["failureRootCause"]},indent=2)+"\n")
(root / "round_report.md").write_text(f"# {round_name} — {title}\n\n- Source SHA: `{source}`\n- APK SHA-256: `{apk or 'NOT_BUILT'}`\n- Emulator: API {api}, {abi}, {emulator.strip()}\n- GL renderer: `{report['glRenderer'] or 'NOT_CAPTURED'}`\n- Build / install / launch / test / evidence pull exit codes: `{codes}`\n- JUnit: {tests} executed, {max(0,tests-failures)} passed, {failures} failed\n- Classification: `{category}`\n- Result: **{status}**\n\nLogs, screenshots, process/memory/GFX telemetry, app runtime manifests, APK fingerprint, and the evidence archive are stored in this round directory.\n")
if status != "PASS": raise SystemExit(1)
PY
  round_status=$?
  (cd "$round_dir" && zip -qr r1_2_round_evidence.zip . -x r1_2_round_evidence.zip AI-Orb-Demo-P0-V2.0-R1.2-debug.apk)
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
