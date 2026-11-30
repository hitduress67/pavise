#!/usr/bin/env bash
# Measures what the recorder costs while it records: CPU time and context switches per
# second for the app process. Battery drain on a phone is dominated by the encoder and by
# how often the recording threads wake up, and both show here.
#
#   baseline:  bash scripts/power-probe.sh baseline
#   after:     bash scripts/power-probe.sh after
#
# Run by .github/workflows/power.yml with an emulator already booted. Absolute numbers are
# from an x86_64 emulator with software encoding, so they are not phone numbers — what
# matters is the ratio between the two runs.
set -uo pipefail

LABEL="${1:-run}"
PKG=com.pavise.dashcam
APK=$(ls dist/Pavise-*-x86_64.apk | head -1)
OUT="power-$LABEL.txt"

say() { printf '\n== %s\n' "$*" | tee -a "$OUT"; }
: > "$OUT"

tap_primary() {
  size=$(adb shell wm size | tr -d '\r' | awk -F'[: x]+' 'END{print $(NF-1)"x"$NF}')
  W=${size%x*}; H=${size#*x}
  adb shell input tap $((W / 2)) $((H * 627 / 1000))
}

# utime+stime in clock ticks (100/s on Android)
cpu_ticks() {
  adb shell "awk '{print \$14+\$15}' /proc/$1/stat" 2>/dev/null | tr -d '\r'
}
# voluntary + involuntary context switches summed over every thread
ctx_switches() {
  adb shell "grep -h ctxt_switches /proc/$1/task/*/status 2>/dev/null | awk '{s+=\$2} END{print s+0}'" \
    2>/dev/null | tr -d '\r'
}

say "install"
adb install -r -g "$APK" | tail -1
for p in android.permission.CAMERA android.permission.RECORD_AUDIO android.permission.POST_NOTIFICATIONS; do
  adb shell pm grant "$PKG" "$p" 2>/dev/null || true
done

say "launch + start recording"
adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity" | tail -2
sleep 8
tap_primary
sleep 6

PID=$(adb shell pidof "$PKG" | tr -d '\r')
echo "pid: $PID" | tee -a "$OUT"
[ -n "$PID" ] || { echo "FAIL: app not running" | tee -a "$OUT"; exit 1; }

# let the encoder settle (the 8 s size probe may still be running) before sampling
sleep 20

T0_CPU=$(cpu_ticks "$PID"); T0_CTX=$(ctx_switches "$PID"); T0=$(date +%s)
say "sampling for 60 s while recording"
sleep 60
T1_CPU=$(cpu_ticks "$PID"); T1_CTX=$(ctx_switches "$PID"); T1=$(date +%s)

WALL=$((T1 - T0))
if [ -z "$T1_CPU" ] || [ -z "$T0_CPU" ]; then
  echo "FAIL: could not read /proc/$PID/stat (process died?)" | tee -a "$OUT"
  adb logcat -d -s Pavise:V | tail -30 | tee -a "$OUT"
  exit 1
fi

read -r CPU_PCT CTX_RATE <<< "$(awk -v c0="$T0_CPU" -v c1="$T1_CPU" -v k0="$T0_CTX" -v k1="$T1_CTX" -v w="$WALL" \
  'BEGIN{
     cpu = (c1-c0)/100.0;            # ticks -> seconds of CPU
     printf "%.1f %.0f", (cpu/w)*100, (k1-k0)/w
   }')"

{
  echo
  echo "== result ($LABEL)"
  echo "wall seconds:        $WALL"
  echo "CPU seconds used:    $(awk -v c0="$T0_CPU" -v c1="$T1_CPU" 'BEGIN{printf "%.2f", (c1-c0)/100}')"
  echo "CPU % of one core:   $CPU_PCT"
  echo "context switches/s:  $CTX_RATE"
  echo
  adb shell dumpsys cpuinfo 2>/dev/null | grep -i "pavise" | head -3
  echo
  echo "segments finalised:  $(adb logcat -d -s Pavise:I | grep -c 'closed PAVISE_')"
} | tee -a "$OUT"

cat "$OUT"
