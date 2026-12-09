#!/usr/bin/env bash
set -u

workspace="${GITHUB_WORKSPACE:-$(pwd)}"
session_dir="${R13_SESSION_DIR:?R13_SESSION_DIR is required}"
serial="${ANDROID_SERIAL:-emulator-5554}"
baseline_dir="${TAB3_BASELINE_DIR:?TAB3_BASELINE_DIR is required}"
package_name=com.aistudio.aiorbdemo.vxkrmq
test_package=com.aistudio.aiorbdemo.vxkrmq.test
runner="$workspace/tools/tab3_transition/run_android_instrumentation_method.py"
report="$session_dir/API36_STABILITY_GATE_REPORT.json"
events="$session_dir/stability_gate_events.jsonl"
baseline_apk="$baseline_dir/app/build/outputs/apk/debug/app-debug.apk"
baseline_test_apk="$baseline_dir/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
last_successful="EMULATOR_BOOT"
adb="${ADB:-adb}"
check_failure_classification=UNKNOWN_RUNTIME_FAILURE

mkdir -p "$session_dir/stability"

init_report() {
  python3 - "$report" "$session_dir" "${API36_EMULATOR_SESSION_ID:-baseline}" <<'PY'
import json, pathlib, sys
destination, session, session_id = sys.argv[1:]
data = {
  "schema": "r1_3-api36-stability-gates/1.0",
  "sessionId": session_id,
  "sessionDirectory": session,
  "runner": "ubuntu-24.04",
  "api": 36,
  "abi": "x86_64",
  "gpu": "SwiftShader",
  "avdName": __import__("os").environ.get("AVD_NAME"),
  "gates": [
    {"gate":"D1_IDLE_180S","status":"NOT_RUN"},
    {"gate":"D2_INSTALL_IDLE_60S","status":"NOT_RUN"},
    {"gate":"D3_ACTIVITY_READY_STABLE_60S","status":"NOT_RUN"},
    {"gate":"D4_STATIC_T0_CAPTURE","status":"NOT_RUN"},
  ],
  "lastSuccessfulStage": "EMULATOR_BOOT",
  "classification": "IN_PROGRESS",
}
pathlib.Path(destination).write_text(json.dumps(data, indent=2) + "\n")
PY
}

record_gate() {
  local name="$1" status="$2" stage="$3" details="$4" classification="$5"
  python3 - "$report" "$events" "$name" "$status" "$stage" "$details" "$classification" <<'PY'
import json, pathlib, sys, time
report_path, event_path, name, status, stage, details, classification = sys.argv[1:]
event = {"gate":name,"status":status,"lastSuccessfulStage":stage,"details":details,"classification":classification,"finishedAtEpochMs":int(time.time()*1000)}
with pathlib.Path(event_path).open("a", encoding="utf-8") as stream:
    stream.write(json.dumps(event) + "\n")
report = json.loads(pathlib.Path(report_path).read_text())
row = next(item for item in report["gates"] if item["gate"] == name)
row.update(event)
done = [item for item in report["gates"] if item.get("status") != "NOT_RUN"]
report["lastSuccessfulStage"] = next((item["lastSuccessfulStage"] for item in reversed(done) if item["status"] == "PASS"), "EMULATOR_BOOT")
report["classification"] = "PASS" if all(item.get("status") == "PASS" for item in report["gates"]) else classification
report["finishedAtEpochMs"] = int(time.time()*1000)
pathlib.Path(report_path).write_text(json.dumps(report, indent=2) + "\n")
PY
}

write_failure() {
  local classification="$1" failed_step="$2" message="$3"
  python3 - "$session_dir/failure_classification.json" "$classification" "$failed_step" "$message" <<'PY'
import json, pathlib, sys, time
path, classification, step, message = sys.argv[1:]
pathlib.Path(path).write_text(json.dumps({"classification":classification,"failedStep":step,"message":message,"timestampEpochMs":int(time.time()*1000)},indent=2)+"\n")
PY
}

enrich_stage_events() {
  local stage_root="$1"
  python3 - "$stage_root" "$session_dir/host_memory_timeline.jsonl" "$session_dir/emulator_process_timeline.jsonl" <<'PY'
import datetime, json, pathlib, sys
root, timeline, process_timeline = map(pathlib.Path, sys.argv[1:])
hosts = []
processes = []
try:
    for line in timeline.read_text(errors="replace").splitlines():
        try:
            row=json.loads(line)
            stamp=datetime.datetime.fromisoformat(row["sampledAt"].replace("Z", "+00:00")).timestamp()
            hosts.append((stamp,row))
        except (ValueError, KeyError, TypeError):
            pass
except OSError:
    pass
try:
    for line in process_timeline.read_text(errors="replace").splitlines():
        try:
            row=json.loads(line)
            stamp=datetime.datetime.fromisoformat(row["sampledAt"].replace("Z", "+00:00")).timestamp()
            process=(row.get("qemuProcess") or {}).get("processes", [])
            processes.append((stamp, process[0] if process else None))
        except (ValueError, KeyError, TypeError):
            pass
except OSError:
    pass
for path in root.rglob("stage-events.jsonl"):
    output=path.with_name("stage-events-with-host-context.jsonl")
    enriched=[]
    for line in path.read_text(errors="replace").splitlines():
        try: event=json.loads(line)
        except ValueError: continue
        epoch=event.get("timestampUtc", 0)/1000.0
        nearest=min(hosts, key=lambda item:abs(item[0]-epoch), default=None)
        if nearest:
            stamp, host=nearest
            qemu_rows=host.get("qemuCgroups", [])
            proc=min(processes, key=lambda item:abs(item[0]-epoch), default=None)
            qemu_proc=proc[1] if proc else None
            event["hostSampleAgeSeconds"]=round(abs(stamp-epoch), 3)
            event["hostQemuPid"]=qemu_proc.get("pid") if qemu_proc else None
            event["hostQemuRss"]=qemu_proc.get("rss") if qemu_proc else "NOT_ACCESSIBLE"
            event["hostQemuPss"]=qemu_proc.get("pss") if qemu_proc else "NOT_ACCESSIBLE"
            event["hostMemAvailableKb"]=(host.get("meminfoKb") or {}).get("MemAvailable")
            event["hostMemoryPressure"]=host.get("memoryPressure", "NOT_ACCESSIBLE")
            event["hostQemuCgroupCurrent"]=qemu_rows[0].get("memory.current") if qemu_rows else None
        else:
            event["hostSampleAgeSeconds"]=None
            event["hostQemuPid"]=None
            event["hostQemuRss"]="NOT_ACCESSIBLE"
            event["hostQemuPss"]="NOT_ACCESSIBLE"
            event["hostMemAvailableKb"]=None
            event["hostMemoryPressure"]="NOT_ACCESSIBLE"
        enriched.append(json.dumps(event, separators=(",",":")))
    output.write_text("\n".join(enriched)+("\n" if enriched else ""))
PY
}

adb_bounded() {
  local command="$1" limit="${2:-15}"
  shift 2
  timeout --signal=TERM --kill-after=2s "${limit}s" "$adb" -s "$serial" "$command" "$@"
}

check_session_alive() {
  local device_state session_state
  device_state="$(timeout --signal=TERM --kill-after=2s 5s "$adb" -s "$serial" get-state 2>&1)"
  if [ "$device_state" != device ]; then
    printf 'ADB_DEVICE_STATE=%s\n' "$device_state" >&2
    check_failure_classification=ADB_TRANSPORT_FAILURE
    return 1
  fi
  session_state="$(python3 - "${API36_EMULATOR_STATE_FILE:?API36_EMULATOR_STATE_FILE is required}" <<'PY'
import datetime, json, pathlib, sys
try:
    value=json.loads(pathlib.Path(sys.argv[1]).read_text())
    sampled=value.get("sampledAt")
    age=(datetime.datetime.now(datetime.timezone.utc)-datetime.datetime.fromisoformat(sampled.replace("Z", "+00:00"))).total_seconds()
    qemu=value.get("qemuProcess", {})
    if age > 30: print("STALE")
    elif value.get("unexpectedExit") is True: print("DEAD")
    elif value.get("processAlive") is True and qemu.get("alive") is True: print("ALIVE")
    else: print("UNKNOWN")
except (OSError, ValueError, TypeError, AttributeError): print("UNKNOWN")
PY
  )"
  if [ "$session_state" = DEAD ]; then
    printf 'EMULATOR_PROCESS_EXIT: %s\n' "$session_state" >&2
    check_failure_classification=EMULATOR_PROCESS_EXIT
    return 1
  fi
  if [ "$session_state" != ALIVE ]; then
    printf 'EMULATOR_PROCESS_STATUS_%s\n' "$session_state" >&2
    check_failure_classification=EMULATOR_PROCESS_STATUS_UNAVAILABLE
    return 1
  fi
  return 0
}

wait_stable() {
  local duration="$1" label="$2" deadline
  deadline=$((SECONDS + duration))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if ! check_session_alive; then
      return 1
    fi
    sleep 5
  done
  check_session_alive
}

fail_gate() {
  local gate="$1" last="$2" code="$3" detail="$4"
  local stage_root="/sdcard/Android/data/$package_name/files/r1_3_api36"
  mkdir -p "$session_dir/stability/app-stages"
  timeout --signal=TERM --kill-after=3s 45s "$adb" -s "$serial" pull "$stage_root" \
    "$session_dir/stability/app-stages" > "$session_dir/stability/app-stages/pull-on-failure.log" 2>&1 || true
  enrich_stage_events "$session_dir/stability/app-stages"
  timeout --signal=TERM --kill-after=2s 10s "$adb" -s "$serial" logcat -d -v threadtime \
    > "$session_dir/stability/app-stages/logcat-at-gate-failure.txt" 2>&1 || true
  record_gate "$gate" FAIL "$last" "$detail" "$code"
  write_failure "$code" "$gate" "$detail"
  exit 1
}

init_report
boot_result="$session_dir/emulator_boot_result.json"
if [ ! -s "$boot_result" ]; then
  fail_gate D1_IDLE_180S NONE EMULATOR_BOOT_FAILURE "emulator_boot_result.json missing"
fi
api="$(adb_bounded shell 8 getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')"
abi="$(adb_bounded shell 8 getprop ro.product.cpu.abi 2>/dev/null | tr -d '\r')"
display="$(adb_bounded shell 8 wm size 2>/dev/null | tr -d '\r' | tail -1)"
density="$(adb_bounded shell 8 wm density 2>/dev/null | tr -d '\r' | tail -1)"
version="$(cat "$session_dir/avd/emulator-version.txt" 2>/dev/null | head -1)"
config="$session_dir/avd/config.ini"
printf 'api=%s\nabi=%s\nversion=%s\ndisplay=%s\ndensity=%s\navd=%s\n' \
  "$api" "$abi" "$version" "$display" "$density" "${AVD_NAME:-UNKNOWN}" \
  > "$session_dir/emulator_config_runtime.txt"
for expected in 'hw.ramSize=4096M' 'hw.heapSize=576M' 'hw.cpu.ncore=4' 'hw.lcd.width=540' 'hw.lcd.height=960' 'hw.lcd.density=160'; do
  if ! grep -Fxq "$expected" "$config"; then
    fail_gate D1_IDLE_180S NONE EMULATOR_CONFIGURATION_FAILURE "AVD configuration missing $expected"
  fi
done
if [ "$api" != 36 ] || [ "$abi" != x86_64 ] || ! grep -Fq 'Physical size: 540x960' <<<"$display" || ! grep -Fq 'Physical density: 160' <<<"$density"; then
  fail_gate D1_IDLE_180S NONE EMULATOR_CONFIGURATION_FAILURE "API/ABI/display contract failed: api=$api abi=$abi display=$display density=$density"
fi
timeout --signal=TERM --kill-after=2s 10s "$adb" devices -l > "$session_dir/adb_devices_after_boot.txt" 2>&1
if ! grep -Eq 'emulator-[0-9]+[[:space:]]+device([[:space:]]|$)' "$session_dir/adb_devices_after_boot.txt"; then
  fail_gate D1_IDLE_180S NONE ADB_TRANSPORT_FAILURE "ADB device list did not contain an online emulator"
fi

if ! wait_stable 180 D1; then
  fail_gate D1_IDLE_180S EMULATOR_BOOT "$check_failure_classification" "API36 emulator or ADB failed during 180 second idle gate"
fi
last_successful="D1_IDLE_180S"
record_gate D1_IDLE_180S PASS "$last_successful" "API36 booted, ADB remained online for 180 seconds, and the matching QEMU process remained alive" NONE

if [ ! -s "$baseline_apk" ] || [ ! -s "$baseline_test_apk" ]; then
  fail_gate D2_INSTALL_IDLE_60S "$last_successful" APK_BUILD_FAILURE "Pinned baseline APK or instrumentation APK missing"
fi
mkdir -p "$session_dir/stability/D2"
ADB_COMMAND_TIMEOUT_SECONDS=120 adb_bounded install 120 -r "$baseline_apk" > "$session_dir/stability/D2/baseline-apk-install.log" 2>&1
install_apk_status=$?
ADB_COMMAND_TIMEOUT_SECONDS=120 adb_bounded install 120 -r "$baseline_test_apk" > "$session_dir/stability/D2/baseline-test-apk-install.log" 2>&1
install_test_status=$?
if [ "$install_apk_status" -ne 0 ] || [ "$install_test_status" -ne 0 ]; then
  fail_gate D2_INSTALL_IDLE_60S "$last_successful" APK_INSTALL_FAILURE "baseline install exits: app=$install_apk_status test=$install_test_status"
fi
adb_bounded shell 10 pm path "$package_name" > "$session_dir/stability/D2/package-app-path.txt" 2>&1
adb_bounded shell 10 pm path "$test_package" > "$session_dir/stability/D2/package-test-path.txt" 2>&1
if ! grep -q 'package:' "$session_dir/stability/D2/package-app-path.txt" || ! grep -q 'package:' "$session_dir/stability/D2/package-test-path.txt"; then
  fail_gate D2_INSTALL_IDLE_60S "$last_successful" APK_INSTALL_FAILURE "Package Manager did not report both installed APKs"
fi
if ! wait_stable 60 D2; then
  fail_gate D2_INSTALL_IDLE_60S "$last_successful" "$check_failure_classification" "API36 emulator or ADB failed during 60 second post-install idle gate"
fi
adb_bounded shell 10 dumpsys meminfo "$package_name" > "$session_dir/stability/D2/guest-meminfo.txt" 2>&1
meminfo_status=$?
if [ "$meminfo_status" -ne 0 ]; then
  fail_gate D2_INSTALL_IDLE_60S "$last_successful" ADB_TRANSPORT_FAILURE "Guest meminfo collection failed after install: exit=$meminfo_status"
fi
last_successful="D2_INSTALL_IDLE_60S"
record_gate D2_INSTALL_IDLE_60S PASS "$last_successful" "Baseline APK and test APK installed; ADB and matching QEMU remained alive for 60 seconds without Activity launch" NONE

mkdir -p "$session_dir/stability/D3"
python3 "$runner" --serial "$serial" --test-package "$test_package" \
  --selector com.example.waterworld.Tab3BaselineRenderCaptureTest#baselineActivityReadyAndStableFor60s \
  --expected-tests 1 --timeout-seconds 240 \
  --emulator-state-file "$API36_EMULATOR_STATE_FILE" \
  --log "$session_dir/stability/D3/instrumentation.log" \
  --junit "$session_dir/stability/D3/instrumentation.xml"
d3_status=$?
if [ "$d3_status" -ne 0 ]; then
  classification="$(python3 - "$session_dir/stability/D3/instrumentation.log.result.json" <<'PY'
import json, pathlib, sys
try: print(json.loads(pathlib.Path(sys.argv[1]).read_text()).get("failureClassification","UNKNOWN_RUNTIME_FAILURE"))
except (OSError, ValueError): print("UNKNOWN_RUNTIME_FAILURE")
PY
  )"
  fail_gate D3_ACTIVITY_READY_STABLE_60S "$last_successful" "$classification" "D3 instrumentation did not return a valid terminal result; see D3 stage events and live Guest logcat"
fi
last_successful="D3_ACTIVITY_READY_STABLE_60S"
record_gate D3_ACTIVITY_READY_STABLE_60S PASS "$last_successful" "WaterWorld reached PageState.READY, EGL/GLES context was queried from the GL thread, and the page remained READY for 60 seconds" NONE

mkdir -p "$session_dir/stability/D4"
python3 "$runner" --serial "$serial" --test-package "$test_package" \
  --selector com.example.waterworld.Tab3BaselineRenderCaptureTest#captureOriginalMainFinalSceneAtStaticT0 \
  --expected-tests 1 --timeout-seconds 240 \
  --emulator-state-file "$API36_EMULATOR_STATE_FILE" \
  --log "$session_dir/stability/D4/instrumentation.log" \
  --junit "$session_dir/stability/D4/instrumentation.xml"
d4_status=$?
if [ "$d4_status" -ne 0 ]; then
  classification="$(python3 - "$session_dir/stability/D4/instrumentation.log.result.json" <<'PY'
import json, pathlib, sys
try: print(json.loads(pathlib.Path(sys.argv[1]).read_text()).get("failureClassification","UNKNOWN_RUNTIME_FAILURE"))
except (OSError, ValueError): print("UNKNOWN_RUNTIME_FAILURE")
PY
  )"
  fail_gate D4_STATIC_T0_CAPTURE "$last_successful" "$classification" "D4 static final-scene capture failed; inspect stage-events.jsonl, guest_logcat.log, host timeline, and exit receipt"
fi

capture_root="/sdcard/Android/data/$package_name/files/tab3_transition_p0_01_v1_3/baseline"
ADB_COMMAND_TIMEOUT_SECONDS=60 adb_bounded pull 60 "$capture_root" "$session_dir/stability/D4/capture" \
  > "$session_dir/stability/D4/adb-pull.log" 2>&1
pull_status=$?
stage_root="/sdcard/Android/data/$package_name/files/r1_3_api36"
timeout --signal=TERM --kill-after=3s 45s "$adb" -s "$serial" pull "$stage_root" "$session_dir/stability/D4/app-stages" \
  > "$session_dir/stability/D4/stage-pull.log" 2>&1
stage_pull_status=$?
enrich_stage_events "$session_dir/stability/D4/app-stages"
png="$(find "$session_dir/stability/D4/capture" -type f -name final_scene.png -print -quit 2>/dev/null)"
if [ "$pull_status" -ne 0 ] || [ ! -s "$png" ]; then
  fail_gate D4_STATIC_T0_CAPTURE "$last_successful" EVIDENCE_FAILURE "D4 instrumentation passed but host pull of final_scene.png failed; pull_exit=$pull_status"
fi
.venv/bin/python - "$png" <<'PY'
from PIL import Image
import sys
with Image.open(sys.argv[1]) as image:
    image.verify()
with Image.open(sys.argv[1]) as image:
    if image.size != (1254, 1254): raise SystemExit(f"BASELINE_PNG_SIZE_INVALID:{image.size}")
PY
png_status=$?
if [ "$png_status" -ne 0 ]; then
  fail_gate D4_STATIC_T0_CAPTURE "$last_successful" EVIDENCE_FAILURE "D4 final_scene.png is invalid or not 1254x1254"
fi
stage_file="$(find "$session_dir/stability/D4/app-stages" -type f -name stage-events.jsonl -print -quit 2>/dev/null)"
gl_file="$(find "$session_dir/stability/D4/app-stages" -type f -name gl_device_info.json -print -quit 2>/dev/null)"
telemetry_file="$(find "$session_dir/stability/D4/capture" -type f -name gpu_telemetry.json -print -quit 2>/dev/null)"
if [ "$stage_pull_status" -ne 0 ] || [ -z "$stage_file" ] || [ ! -s "$gl_file" ] || [ ! -s "$telemetry_file" ]; then
  fail_gate D4_STATIC_T0_CAPTURE "$last_successful" EVIDENCE_FAILURE "D4 stage log, GL context receipt, telemetry, or app-stage pull is missing"
fi
python3 - "$stage_file" "$gl_file" "$telemetry_file" <<'PY'
import json, pathlib, sys
stage, gl, telemetry = map(pathlib.Path, sys.argv[1:])
events = [json.loads(line) for line in stage.read_text().splitlines() if line.strip()]
stages = {item.get("stage") for item in events}
required = {
    "ACTIVITY_LAUNCH_BEGIN", "ACTIVITY_CREATED", "SCENE_PREPARATION_BEGIN",
    "SCENE_PREPARATION_COMPLETE", "GL_SURFACE_CREATED", "RENDERER_INITIALIZED",
    "FIRST_FRAME_PRESENTED", "PAGE_READY", "STATIC_REFERENCE_MODE_BEGIN",
    "STATIC_REFERENCE_MODE_READY", "GL_QUEUE_EVENT_SUBMITTED", "GL_QUEUE_EVENT_ENTERED",
    "FINAL_SCENE_RENDER_BEGIN", "FINAL_SCENE_RENDER_COMPLETE", "GPU_READBACK_BEGIN",
    "GPU_READBACK_COMPLETE", "PNG_ENCODING_BEGIN", "PNG_ENCODING_COMPLETE",
    "TELEMETRY_WRITTEN", "ACTIVITY_SCENARIO_CLOSED", "INSTRUMENTATION_COMPLETE",
}
missing = sorted(required - stages)
if missing:
    raise SystemExit("D4_STAGE_EVENTS_MISSING:" + ",".join(missing))
gl_info = json.loads(gl.read_text())
if not gl_info.get("eglContextCurrent") or not gl_info.get("glRenderer") or not gl_info.get("glVersion"):
    raise SystemExit("D4_GL_CONTEXT_RECEIPT_INVALID")
json.loads(telemetry.read_text())
PY
stage_validation_status=$?
if [ "$stage_validation_status" -ne 0 ]; then
  fail_gate D4_STATIC_T0_CAPTURE "$last_successful" EVIDENCE_FAILURE "D4 stage, GL, or telemetry evidence failed validation"
fi
cp "$png" "$session_dir/stability/D4/final_scene.png"
mkdir -p "$workspace/api36-evidence/baseline"
cp "$png" "$workspace/api36-evidence/baseline/final_scene.png"
sha256sum "$workspace/api36-evidence/baseline/final_scene.png" \
  > "$workspace/api36-evidence/baseline/final_scene.png.sha256"
last_successful="D4_STATIC_T0_CAPTURE"
record_gate D4_STATIC_T0_CAPTURE PASS "$last_successful" "Rendered static T0, performed 1254x1254 GPU readback and PNG validation, wrote telemetry, and returned a terminal instrumentation result" NONE
exit 0
