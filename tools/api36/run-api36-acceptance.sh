#!/usr/bin/env bash
set -Eeuo pipefail

BASELINE_MODE="${1:-false}"
EVIDENCE_DIR="api36-evidence"
PACKAGE_ID="com.aistudio.aiorbdemo.vxkrmq"
mkdir -p "$EVIDENCE_DIR/apk" "$EVIDENCE_DIR/video" "$EVIDENCE_DIR/screenshots"
SCREENRECORD_PID=""

collect_evidence() {
  local exit_code=$?
  trap - EXIT
  set +e
  if [[ -n "$SCREENRECORD_PID" ]]; then
    kill -INT "$SCREENRECORD_PID" 2>/dev/null
    wait "$SCREENRECORD_PID"
  fi
  adb devices -l > "$EVIDENCE_DIR/adb-devices.txt" 2>&1
  adb shell getprop > "$EVIDENCE_DIR/emulator-properties.txt" 2>&1
  adb shell dumpsys SurfaceFlinger > "$EVIDENCE_DIR/gl-renderer.txt" 2>&1
  adb logcat -d -v threadtime > "$EVIDENCE_DIR/logcat.txt" 2>&1
  adb pull /sdcard/Movies/Tab2Api36Acceptance.mp4 "$EVIDENCE_DIR/video/tab2-business-acceptance.mp4" > "$EVIDENCE_DIR/video/adb-pull.log" 2>&1
  adb pull "/sdcard/Android/data/${PACKAGE_ID}/files/tab2-api36-evidence" "$EVIDENCE_DIR/instrumentation" > "$EVIDENCE_DIR/instrumentation-pull.log" 2>&1
  cp -R app/build/outputs/androidTest-results/connected/debug "$EVIDENCE_DIR/instrumentation-results" 2>/dev/null
  cp app/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected/*.xml "$EVIDENCE_DIR/" 2>/dev/null
  cp app/build/outputs/apk/debug/app-debug.apk "$EVIDENCE_DIR/apk/AI-Orb-Demo-debug.apk" 2>/dev/null
  if [[ -f "$EVIDENCE_DIR/apk/AI-Orb-Demo-debug.apk" ]]; then
    sha256sum "$EVIDENCE_DIR/apk/AI-Orb-Demo-debug.apk" > "$EVIDENCE_DIR/apk/SHA256SUMS"
    stat -c 'apk_size_bytes=%s' "$EVIDENCE_DIR/apk/AI-Orb-Demo-debug.apk" > "$EVIDENCE_DIR/apk/APK_SIZE.txt"
  fi
  exit "$exit_code"
}
trap collect_evidence EXIT

adb wait-for-device
adb devices -l > "$EVIDENCE_DIR/adb-devices.txt"
grep -Eq 'emulator-[0-9]+[[:space:]]+device([[:space:]]|$)' "$EVIDENCE_DIR/adb-devices.txt"

python3 -m unittest discover -s tools/api36/tests -p 'test_p01_cold_start_acceptance.py' -v

BOOT_COMPLETED="$(adb shell getprop sys.boot_completed | tr -d '\r')"
API_LEVEL="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
ANDROID_VERSION="$(adb shell getprop ro.build.version.release | tr -d '\r')"
test "$BOOT_COMPLETED" = "1"
test "$API_LEVEL" = "36"
test "$ANDROID_VERSION" = "16"
{
  printf 'adb_device=ONLINE\nboot_completed=%s\napi_level=%s\nandroid_version=%s\n' "$BOOT_COMPLETED" "$API_LEVEL" "$ANDROID_VERSION"
  adb shell wm size
  adb shell wm density
} > "$EVIDENCE_DIR/emulator-properties.txt"

APP_APK="app/build/outputs/apk/debug/app-debug.apk"
test -s "$APP_APK"
SOURCE_PACKAGE_ID="$(sed -n 's/^[[:space:]]*applicationId = "\([^"]*\)".*/\1/p' app/build.gradle.kts | head -n 1)"
test -n "$SOURCE_PACKAGE_ID"
AAPT_BIN="$(find "$ANDROID_HOME/build-tools" -maxdepth 2 -name aapt -type f | sort -V | tail -n 1)"
test -x "$AAPT_BIN"
PACKAGE_ID="$("$AAPT_BIN" dump badging "$APP_APK" | sed -n "s/^package: name='\([^']*\)'.*/\1/p" | head -n 1)"
test -n "$PACKAGE_ID"
test "$PACKAGE_ID" = "$SOURCE_PACKAGE_ID"
adb install -r "$APP_APK"
adb shell pm path "$PACKAGE_ID" | tee "$EVIDENCE_DIR/apk/installed-package-path.txt"
adb shell dumpsys package "$PACKAGE_ID" > "$EVIDENCE_DIR/apk/installed-package-dump.txt"
adb shell monkey -p "$PACKAGE_ID" 1
sleep 3
adb logcat -c

adb shell mkdir -p /sdcard/Movies
timeout --signal=INT 120s adb shell screenrecord --time-limit 120 /sdcard/Movies/Tab2Api36Acceptance.mp4 > "$EVIDENCE_DIR/video/screenrecord-host.log" 2>&1 &
SCREENRECORD_PID=$!

./gradlew :app:connectedDebugAndroidTest \
  "-Pandroid.testInstrumentationRunnerArguments.tab2Baseline=${BASELINE_MODE}" \
  --configuration-cache \
  --configuration-cache-problems=fail \
  --stacktrace

wait "$SCREENRECORD_PID"
SCREENRECORD_PID=""

if [[ "$BASELINE_MODE" != "true" ]]; then
  python3 tools/api36/run_p01_cold_start_acceptance.py \
    --package "$PACKAGE_ID" \
    --evidence-dir "$EVIDENCE_DIR/p01" \
    --apk "$APP_APK"
fi
