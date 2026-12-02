#!/usr/bin/env bash

api36_capture_host_snapshot() {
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

api36_start_host_monitor() {
  local directory="$1" serial="$2" active="$1/monitor.active"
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

api36_stop_host_monitor() {
  local directory="$1" monitor_pid
  rm -f "$directory/monitor.active"
  if [ -s "$directory/monitor.pid" ]; then
    monitor_pid="$(cat "$directory/monitor.pid")"
    wait "$monitor_pid" 2>/dev/null || true
  fi
  api36_capture_host_snapshot "$directory/host-after-instrumentation.txt"
  {
    dmesg --ctime 2>&1 | grep -Ei 'out of memory|oom-kill|killed process' || true
    journalctl -k -b --no-pager 2>&1 | grep -Ei 'out of memory|oom-kill|killed process' || true
  } > "$directory/kernel-oom-events.txt"
}
