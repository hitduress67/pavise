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

# The service is exported="false" on purpose, so adb cannot start it — and driving the
# real button is the better test: it covers the UI, the permission check and the
# preview-shutdown-before-record sequence that a direct service call skips.
tap_text() {
  label="$1"
  fx="${2:-0.5}"   # fallback: fraction of width
  fy="${3:-0.627}" # fallback: fraction of height (where the big button sits)
  i=0
  while [ "$i" -lt 5 ]; do
    i=$((i + 1))
    adb shell uiautomator dump /sdcard/window_dump.xml 2>&1 | tail -1
    adb pull /sdcard/window_dump.xml /tmp/window_dump.xml 2>&1 | tail -1
    coords=$(python3 scripts/find_node.py /tmp/window_dump.xml "$label" 2>&1 || true)
    case "$coords" in
      [0-9]*" "[0-9]*)
        echo "  tapping \"$label\" at $coords"
        adb shell input tap $coords
        return 0
        ;;
    esac
    echo "  ui tree: ${coords:-empty}"
    sleep 2
  done

  # The accessibility tree is not always available on an emulator image. The primary
  # button is the only large control at this height, so a proportional tap is a safe
  # fallback — and logcat below proves whether it landed on the right thing.
  size=$(adb shell wm size | tr -d '\r' | awk -F'[: x]+' 'END{print $(NF-1)"x"$NF}')
  W=${size%x*}
  H=${size#*x}
  if [ -n "$W" ] && [ -n "$H" ] && [ "$W" -gt 0 ] 2>/dev/null; then
    X=$(awk "BEGIN{printf \"%d\", $W*$fx}")
    Y=$(awk "BEGIN{printf \"%d\", $H*$fy}")
    echo "  no accessibility node for \"$label\" — tapping ${fx}x${fy} of ${W}x${H} = ($X,$Y)"
    adb shell input tap "$X" "$Y"
    return 0
  fi
  echo "  could not tap \"$label\""
  return 1
}

say "press Start recording"
tap_text "Start recording" || true
sleep 20
adb exec-out screencap -p > screenshot-2-recording.png

say "let the loop close a batch (default batch length is 60 s)"
# The engine may spend up to ~32 s probing sizes/templates before frames flow, so
# allow 60 s of batch plus that.
sleep 90
adb shell ls -l "$DIR" 2>/dev/null || adb shell su 0 ls -l "$DIR" 2>/dev/null || echo "  (shell cannot list $DIR — relying on logcat)"

say "native status"
adb shell dumpsys activity services "$PKG" | head -20 || true

say "logcat (Pavise)"
adb logcat -d -s Pavise:V AndroidRuntime:E libc:E DEBUG:E | tail -80 || true

say "press Stop recording"
tap_text "Stop recording" || true
sleep 5
adb shell ls -l "$DIR" 2>/dev/null || adb shell su 0 ls -l "$DIR" 2>/dev/null || true
adb exec-out screencap -p > screenshot-3-stopped.png

say "assertions"
# The engine logs every finalised segment from native code, which is stronger
# evidence than a directory listing and immune to scoped-storage quirks.
STARTED=$(adb logcat -d -s Pavise:I | grep -c "engine start.*preview=false" || true)
CLOSED=$(adb logcat -d -s Pavise:I | grep -c "closed PAVISE_" || true)
echo "recording engines started: $STARTED"
echo "finalised segments: $CLOSED"

COUNT=$(adb shell ls "$DIR" 2>/dev/null | grep -c '\.mp4' || true)
SIZE=$(adb shell du -sk "$DIR" 2>/dev/null | awk '{print $1}' || echo 0)
echo "mp4 files visible to shell: ${COUNT:-unknown}, directory size: ${SIZE:-unknown} kB"

FAIL=0
if [ "${STARTED:-0}" -lt 1 ]; then
  echo "FAIL: no recording engine started — the tap did not reach Start recording"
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
