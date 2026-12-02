#!/usr/bin/env bash

api36_dump_process_cgroup() {
  local pid="${1:-$$}" hierarchy controllers path group metric
  [ -r "/proc/$pid/cgroup" ] || return 0
  printf '\n--- cgroup for pid %s ---\n' "$pid"
  cat "/proc/$pid/cgroup" 2>&1
  while IFS=: read -r hierarchy controllers path; do
    if [ "$hierarchy" = 0 ]; then
      group="/sys/fs/cgroup${path}"
      for metric in memory.current memory.max memory.high memory.events memory.events.local memory.swap.current memory.swap.max; do
        if [ -r "$group/$metric" ]; then
          printf '\n--- %s/%s ---\n' "$group" "$metric"
          cat "$group/$metric"
        fi
      done
    elif [[ ",$controllers," == *,memory,* ]]; then
      group="/sys/fs/cgroup/memory${path}"
      for metric in memory.usage_in_bytes memory.limit_in_bytes memory.failcnt memory.oom_control memory.memsw.usage_in_bytes memory.memsw.limit_in_bytes; do
        if [ -r "$group/$metric" ]; then
          printf '\n--- %s/%s ---\n' "$group" "$metric"
          cat "$group/$metric"
        fi
      done
    fi
  done < "/proc/$pid/cgroup"
}

api36_capture_host_snapshot() {
  local output="$1"
  mkdir -p "$(dirname "$output")"
  {
    printf 'captured_at=%s\n' "$(date -u +%FT%TZ)"
    free -b
    awk '/MemTotal|MemAvailable|SwapTotal|SwapFree/ {print}' /proc/meminfo
    ps -eo pid,ppid,rss,vsz,%mem,comm --sort=-rss | head -20
    api36_dump_process_cgroup "$$"
    for metric in \
      /sys/fs/cgroup/memory.current \
      /sys/fs/cgroup/memory.max \
      /sys/fs/cgroup/memory.events \
      /sys/fs/cgroup/memory/memory.usage_in_bytes \
      /sys/fs/cgroup/memory/memory.limit_in_bytes \
      /sys/fs/cgroup/memory/memory.failcnt \
      /sys/fs/cgroup/memory/memory.oom_control \
      /proc/pressure/memory; do
      if [ -r "$metric" ]; then
        printf '\n--- %s ---\n' "$metric"
        cat "$metric"
      fi
    done
    printf '\n--- cgroup memory mounts ---\n'
    grep -E ' - cgroup2? .*memory' /proc/self/mountinfo 2>&1 || true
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
        for metric in \
          /sys/fs/cgroup/memory.events \
          /sys/fs/cgroup/memory/memory.usage_in_bytes \
          /sys/fs/cgroup/memory/memory.limit_in_bytes \
          /sys/fs/cgroup/memory/memory.failcnt \
          /sys/fs/cgroup/memory/memory.oom_control; do
          if [ -r "$metric" ]; then printf '%s=' "$metric"; tr '\n' ';' < "$metric"; printf '\n'; fi
        done
        qemu_pid="$(pgrep -xo qemu-system-x86 || true)"
        if [ -n "$qemu_pid" ] && [ -r "/proc/$qemu_pid/status" ]; then
          printf 'qemu_pid=%s\n' "$qemu_pid"
          grep -E '^(Name|State|VmPeak|VmSize|VmRSS|VmSwap|Threads|Sig)' "/proc/$qemu_pid/status" || true
          tr '\0' ' ' < "/proc/$qemu_pid/cmdline" 2>/dev/null || true
          printf '\n'
          api36_dump_process_cgroup "$qemu_pid"
        fi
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
  mkdir -p "$directory/emulator_crash"
  {
    printf 'captured_at=%s\n' "$(date -u +%FT%TZ)"
    find /tmp/android-runner -maxdepth 1 -type f -name 'emu-crash*' -printf '%p %s bytes\n' 2>/dev/null || true
  } > "$directory/emulator_crash/index.txt"
  find /tmp/android-runner -maxdepth 1 -type f -name 'emu-crash*' \
    -exec cp -- {} "$directory/emulator_crash/" \; 2>/dev/null || true
  {
    dmesg --ctime 2>&1 | grep -Ei 'out of memory|oom-kill|killed process' || true
    journalctl -k -b --no-pager 2>&1 | grep -Ei 'out of memory|oom-kill|killed process' || true
  } > "$directory/kernel-oom-events.txt"
}
