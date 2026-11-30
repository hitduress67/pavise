#!/usr/bin/env bash
# On-device smoke test, run by .github/workflows/emulator.yml with an AVD already
# booted and adb connected.
#
# Proves the pipeline that no host test can: the .so loads, the Java shell starts the
# foreground service, the Rust engine opens Camera2 with the encoder surface, and a
# real MP4 lands on disk.
set -euo pipefail

PKG=com.pavise.dashcam
APK=$(ls dist/Pavise-*-x86_64.apk | head -1)
DIR="/sdcard/Android/data/$PKG/files/Dashcam"

say() { printf '\n== %s\n' "$*"; }

say "device"
adb shell getprop ro.build.version.release
adb shell getprop ro.product.cpu.abi

say "install $APK"
adb install -r -g "$APK"

say "grant runtime permissions"
for p in android.permission.CAMERA android.permission.RECORD_AUDIO \
         android.permission.POST_NOTIFICATIONS; do
  adb shell pm grant "$PKG" "$p" 2>/dev/null || echo "  (already granted: $p)"
done

say "launch"
adb logcat -c
adb shell am start -W -n "$PKG/.MainActivity"
sleep 6
adb exec-out screencap -p > screenshot-1-launch.png

say "start recording (service, as the UI button does)"
adb shell am start-foreground-service -a "$PKG.START" -n "$PKG/.DashcamService" \
  --ei retention 2 --es mode back --es lens normal --ez audio false --ei segment 5
sleep 25
adb exec-out screencap -p > screenshot-2-recording.png

say "files on disk"
adb shell ls -l "$DIR" 2>/dev/null || adb shell su 0 ls -l "$DIR" 2>/dev/null || echo "  (shell cannot list $DIR — relying on logcat)"

say "native status"
adb shell dumpsys activity services "$PKG" | head -20 || true

say "logcat (Pavise)"
adb logcat -d -s Pavise:V AndroidRuntime:E libc:E DEBUG:E | tail -80 || true

say "stop recording"
adb shell am start-foreground-service -a "$PKG.STOP" -n "$PKG/.DashcamService" || true
sleep 4
adb shell ls -l "$DIR" 2>/dev/null || adb shell su 0 ls -l "$DIR" 2>/dev/null || true
adb exec-out screencap -p > screenshot-3-stopped.png

say "assertions"
# The engine logs every finalised segment from native code, which is stronger
# evidence than a directory listing and immune to scoped-storage quirks.
STARTED=$(adb logcat -d -s Pavise:I | grep -c "engine start" || true)
CLOSED=$(adb logcat -d -s Pavise:I | grep -c "closed PAVISE_" || true)
echo "engine start lines: $STARTED"
echo "finalised segments: $CLOSED"

COUNT=$(adb shell ls "$DIR" 2>/dev/null | grep -c '\.mp4' || true)
SIZE=$(adb shell du -sk "$DIR" 2>/dev/null | awk '{print $1}' || echo 0)
echo "mp4 files visible to shell: ${COUNT:-unknown}, directory size: ${SIZE:-unknown} kB"

FAIL=0
if [ "${STARTED:-0}" -lt 1 ]; then
  echo "FAIL: the engine never logged a start — nativeStart was refused"
  FAIL=1
fi
if [ "${CLOSED:-0}" -lt 1 ]; then
  echo "FAIL: no segment was finalised — camera or encoder produced no frames"
  FAIL=1
fi
if adb logcat -d | grep -q "UnsatisfiedLinkError\|FATAL EXCEPTION"; then
  echo "FAIL: crash or missing native symbol in logcat"
  adb logcat -d | grep -A5 "UnsatisfiedLinkError\|FATAL EXCEPTION" | head -30
  FAIL=1
fi
if [ "${COUNT:-0}" -ge 1 ] && [ "${SIZE:-0}" -lt 20 ]; then
  echo "FAIL: recordings are suspiciously small — the encoder wrote no frames"
  FAIL=1
fi

if [ "$FAIL" -ne 0 ]; then
  say "pulling everything for diagnosis"
  adb shell ls -laR "$DIR" || true
  exit 1
fi

echo
echo "PASS: the app launched, recorded with Camera2 + MediaCodec, and finalised files"
