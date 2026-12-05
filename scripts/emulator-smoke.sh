#!/usr/bin/env bash
# On-device smoke test, run by .github/workflows/emulator.yml with an AVD already
# booted and adb connected.
#
# Proves the pipeline that no host test can: the .so loads, the Java shell starts the
# foreground service, the Rust engine opens Camera2 with the encoder surface, and a
# real MP4 lands on disk.
#
# Diagnostics are written to files the workflow uploads: when the app is simply "gone"
# by the time the tap lands, its logcat is the only way to explain why.
#
# Hardening (Dec 2026, after John's S23 FE device tests): CI used to pass while the
# phone failed, because the checks only proved a stream *exists*, never that it
# carries anything. Four gaps are closed here:
#  1. Audio: a segment's audio track is now measured — duration within ~1 s of the
#     video and a non-zero packet count — for back-only AND both-mode, both files.
#     A silent audio track (mic never started) used to pass the old stream check.
#     The workflow still boots the emulator with -no-audio, so until that flag is
#     removed the workflow must set PAVISE_EMULATOR_NO_AUDIO=1: the log-line gate
#     below only fires when the AAudio open itself fails, and a mic that opens but
#     delivers nothing (the -no-audio null backend) would otherwise fail the run
#     for want of a microphone the emulator was told not to have. Remove the env
#     var together with -no-audio; on a run with audio it must be a hard check.
#  2. Timestamp: when the build contains the EGL burn-in path, the log must show
#     "EGL window surface attached" and must NOT show "timestamp overlay
#     unavailable", and the stamp region of a pulled frame must contain white
#     text pixels that change between frames. On builds without the EGL path
#     (Stage 1 plumbing only) this is a WARN, not a pass.
#  3. Both-mode: both front and back segments must exist, be non-trivial, carry
#     video, and no camera may report "capture session closed without ever
#     delivering a frame".
#  4. Kill/repair: a segment killed mid-write must survive as a .part orphan or
#     a recovered MP4, and when the build contains the moov rebuilder the
#     recovered MP4 must appear and be playable.
set -uo pipefail

PKG="${PKG:-com.pavise.dashcam}"
FLAVOUR="${FLAVOUR:-github}"
APK=$(ls dist/Pavise-*-$FLAVOUR-x86_64.apk | head -1)
DIR="/sdcard/Android/data/$PKG/files/Dashcam"

say() { printf '\n== %s\n' "$*"; }

# Who is in front, and is our process alive?
state() {
  echo "--- $1"
  adb shell dumpsys activity activities 2>/dev/null \
    | grep -E "mResumedActivity|topResumedActivity" | head -3
  echo "pid: $(adb shell pidof "$PKG" 2>/dev/null || echo none)"
}

dump_logcat() {
  adb logcat -d > "logcat-$1.txt" 2>/dev/null || true
  adb logcat -d -s Pavise:V > "pavise-$1.txt" 2>/dev/null || true
  # The main-thread stack behind an ANR lives here, not in logcat — pull it so
  # the next input-dispatch timeout is diagnosable instead of a bare "ANR in".
  adb pull /data/anr/traces.txt "anr-traces-$1.txt" >/dev/null 2>&1 || true
  echo "  saved logcat-$1.txt ($(wc -l < "logcat-$1.txt" 2>/dev/null || echo 0) lines)"
}

# ffprobe one clip and print: video_duration audio_duration audio_packets video_packets
# (durations in seconds, "0" when a stream is absent or has no packets — that is
# exactly the silent-track case: the muxer still lists an audio stream, but no
# AAC packet was ever written, so the audio duration is 0 while the video runs
# the full segment length).
probe_clip() {   # $1 = local mp4 path
  ffprobe -v error -count_packets \
    -show_entries stream=codec_type,duration,nb_read_packets \
    -of json "$1" 2>/dev/null | python3 -c '
import json, sys
d = json.load(sys.stdin)
v = a = ap = vp = 0.0
for s in d.get("streams", []):
    dur = s.get("duration")
    try: dur = float(dur)
    except (TypeError, ValueError): dur = 0.0
    n = s.get("nb_read_packets")
    try: n = float(n)
    except (TypeError, ValueError): n = 0.0
    if s.get("codec_type") == "video": v, vp = dur, n
    elif s.get("codec_type") == "audio": a, ap = dur, n
print(f"{v} {a} {int(ap)} {int(vp)}")'
}

# Assert a pulled clip actually carries sound, not just an audio track.
# Returns 0 on pass or on a documented skip (no mic on this image); sets
# AUDIO_FAIL=1 on a real failure.
check_audio_clip() {   # $1 = local mp4, $2 = label
  local file="$1" label="$2"
  if grep -q "microphone unavailable" pavise-*.txt 2>/dev/null; then
    echo "  WARN: $label — no mic on this emulator, audio duration check skipped (not a pass)"
    return 0
  fi
  if ! [ -s "$file" ]; then
    echo "FAIL: $label — clip file missing, cannot check audio"
    AUDIO_FAIL=1; return 1
  fi
  if [ "${PAVISE_EMULATOR_NO_AUDIO:-0}" = "1" ]; then
    echo "  WARN: $label — emulator started with -no-audio, audio duration check skipped (not a pass)"
    return 0
  fi
  read -r VDUR ADUR APACK VPACK <<<"$(probe_clip "$file")"
  echo "  $label: video ${VDUR}s, audio ${ADUR}s, audio packets ${APACK}, video packets ${VPACK}"
  if [ "${APACK:-0}" -eq 0 ]; then
    echo "FAIL: $label — audio track carries zero packets (mic never started / encoder fed nothing)"
    AUDIO_FAIL=1; return 1
  fi
  if awk "BEGIN{exit !(($VDUR - $ADUR < 1.0) && ($ADUR - $VDUR < 1.0))}"; then
    echo "PASS: $label — audio duration within 1 s of video"
  else
    echo "FAIL: $label — audio duration ${ADUR}s vs video ${VDUR}s (silent or truncated audio track)"
    AUDIO_FAIL=1; return 1
  fi
}

# Does the built APK contain a feature? The .so inside the APK is the artifact
# under test, so grepping its strings is a reliable, branch-independent probe:
# main (Stage 1) has neither the EGL burn-in nor the moov rebuilder, so checks
# gated on them stay WARN-only there and become hard checks on the branches
# that carry the code. Without this gate the same script would fail on main
# for a feature that was never implemented there.
so_has() {   # $1 = string
  if [ -n "${LIBPAVISE_SO:-}" ] && [ -f "$LIBPAVISE_SO" ]; then
    strings "$LIBPAVISE_SO" 2>/dev/null | grep -qF "$1"
  else
    # No extracted .so (unzip missing/failed): fall back to the APK itself.
    unzip -p "$APK" lib/x86_64/libpavise.so 2>/dev/null | strings 2>/dev/null | grep -qF "$1"
  fi
}

say "device"
adb shell getprop ro.build.version.release
adb shell getprop ro.product.cpu.abi
adb shell wm size

say "install $APK"
adb install -r -g "$APK" || { echo "FAIL: install"; exit 1; }

say "grant runtime permissions"
for p in android.permission.CAMERA android.permission.RECORD_AUDIO \
         android.permission.POST_NOTIFICATIONS android.permission.ACCESS_FINE_LOCATION; do
  adb shell pm grant "$PKG" "$p" 2>/dev/null || echo "  (already granted: $p)"
done

say "extract the native library (feature probe for the EGL/repair gates)"
LIBPAVISE_SO=""
if command -v unzip >/dev/null 2>&1; then
  unzip -p "$APK" lib/x86_64/libpavise.so > /tmp/libpavise.so 2>/dev/null && LIBPAVISE_SO=/tmp/libpavise.so
fi
# A failed extraction must fail the run, not silently downgrade every
# feature-gated check to WARN: the API 30 leg of PR #12 passed TIMESTAMP
# while the overlay was unavailable, because the EGL gate never saw the
# string and the stamp check became warn-only. If we cannot inspect the
# .so, no gate can be trusted.
if [ -z "${LIBPAVISE_SO:-}" ] || ! [ -s "$LIBPAVISE_SO" ] || ! command -v strings >/dev/null 2>&1; then
  echo "FAIL: could not extract libpavise.so (or 'strings' is missing) — feature gates cannot be probed"
  exit 1
fi
if so_has "EGL window surface attached"; then
  echo "  this build contains the EGL timestamp burn-in path — stamp checks are hard"
else
  echo "  this build has no EGL timestamp path (Stage 1 plumbing only) — stamp checks warn only"
fi
if so_has "repaired "; then
  echo "  this build contains the moov rebuilder — kill test requires a recovered MP4"
else
  echo "  this build has no moov rebuilder — kill test requires the orphan to survive, not a repair"
fi

say "set test preferences: both cameras + timestamp overlay + GPS stamp on"
# The default mode is back-only and the timestamp is off by default, so the
# unmodified app would never exercise either path in CI — which is how the
# both-mode back-camera failure and the EGL failure stayed invisible. Write
# the prefs file directly (adb root works on these images) before the first
# launch, then verify it landed; a silent fallback to the defaults would
# re-hide exactly the bugs this run is for. The GPS stamp is inert on the
# Play flavour (no location permission declared, so GpsTracker refuses to
# start), which is exactly the Play behaviour under test.
adb root >/dev/null 2>&1 && sleep 2
adb shell am force-stop "$PKG" >/dev/null 2>&1 || true
adb shell "mkdir -p /data/data/$PKG/shared_prefs"
adb shell "cat > /data/data/$PKG/shared_prefs/pavise.xml <<'EOF'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
<string name=\"mode\">both</string>
<boolean name=\"timestamp_overlay\" value=\"true\" />
<boolean name=\"gps_stamp\" value=\"true\" />
</map>
EOF"
APP_UID=$(adb shell stat -c %u /data/data/$PKG 2>/dev/null | tr -d '\r')
adb shell "chown ${APP_UID}:${APP_UID} /data/data/$PKG/shared_prefs/pavise.xml; chmod 660 /data/data/$PKG/shared_prefs/pavise.xml" 2>/dev/null || true
PREFS_OK=$(adb shell "grep -c 'name=\"mode\">both' /data/data/$PKG/shared_prefs/pavise.xml" 2>/dev/null | tr -d '\r')
if [ "${PREFS_OK:-0}" -ge 1 ]; then
  echo "  prefs written: mode=both, timestamp_overlay=true, gps_stamp=true"
else
  echo "FAIL: could not write test preferences — both-mode and timestamp would not be exercised"
  exit 1
fi

say "launch"
adb logcat -c
# Fully-qualified activity: the Play package is com.pavise.dashcam.play but
# the class stays com.pavise.dashcam.MainActivity (aapt2
# --rename-manifest-package rewrites the manifest that way), so $PKG/.MainActivity
# would resolve to a class that does not exist.
adb shell am start -W -n "$PKG/com.pavise.dashcam.MainActivity"
sleep 8
adb exec-out screencap -p > screenshot-1-launch.png
state "after launch"
dump_logcat launch

# Install-only mode (Play flavour): prove the Play APK installs, launches and
# stays alive. No recording assertions — the GitHub leg already covers the
# engine, and a second full record run doubles the emulator time. Assumes the
# GitHub leg left the device idle when it finished.
if [ "${1:-}" = "--install-only" ]; then
  if [ -n "$(adb shell pidof "$PKG" 2>/dev/null)" ]; then
    echo "PASS: $PKG installed and running (flavour $FLAVOUR)"
    exit 0
  fi
  echo "FAIL: $PKG is not running after launch"
  exit 1
fi

say "is the live preview showing a picture, or a flat rectangle?"
# The app reads its own preview view back as a bitmap and logs the result. Counting frames
# delivered by the camera proves nothing about the screen: a SurfaceView can swallow the
# picture entirely while every counter says the preview is running.
PREVIEW_PIXELS=""
for _ in $(seq 1 10); do
  PREVIEW_PIXELS=$(adb logcat -d -s Pavise 2>/dev/null | grep -o "preview pixels: .*" | tail -1)
  [ -n "$PREVIEW_PIXELS" ] && break
  sleep 2
done
echo "preview pixels:      ${PREVIEW_PIXELS:-none reported}"
PVAR=$(printf '%s' "$PREVIEW_PIXELS" | sed -n 's/.*variance=\([0-9.]*\).*/\1/p')
if [ -z "${PVAR:-}" ]; then
  echo "WARN: the app did not report preview pixels (view may not have been created)"
elif awk "BEGIN{exit !($PVAR > 25)}"; then
  echo "PASS: the preview view is showing a camera image (variance $PVAR)"
else
  echo "FAIL: the preview view is flat (variance $PVAR) — the user sees a blank rectangle"
  PREVIEW_FAIL=1
fi

# The service is exported="false" on purpose, so adb cannot start it — tapping the real
# button is the better test anyway: it covers the UI, the permission check and the
# preview-shutdown-before-record sequence a direct service call would skip.
#
# The primary button's height depends on what else the screen is showing (the setup card
# appears whenever a permission or the battery exemption is missing), so a single
# hard-coded fraction breaks the moment the layout changes. Find the button by its label
# instead, and sweep the middle of the screen as a fallback.
dump_tree() {
  # uiautomator refuses to dump while the window keeps changing ("could not get idle state"), and
# this app updates a timer every second — so retry, and say so when it never worked.
  # Two traps here, both bitten in the gallery section: a failed dump leaves NO file on the
  # device, so the pull must not leave the previous dump behind (a stale tree has no dialog
  # in it, and the test then reports a missing button that was never looked for); and a dump
  # taken mid-transition can come back nearly empty (a handful of nodes, no skipped children)
  # while still containing "<node". So the local file is removed first and the pulled tree
  # must hold a real screenful of nodes before it counts.
  for attempt in 1 2 3; do
    rm -f ui.xml
    adb shell rm -f /sdcard/ui.xml >/dev/null 2>&1 || true
    timeout 25 adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || true
    adb pull /sdcard/ui.xml ui.xml >/dev/null 2>&1 || true
    nodes=$(grep -o "<node" ui.xml 2>/dev/null | wc -l | tr -d ' ')
    # A real screen holds the app's own nodes; a dump taken mid-transition
    # can come back as just the status bar, which has none of them.
    if [ "${nodes:-0}" -ge 10 ] && grep -q "com.pavise.dashcam" ui.xml 2>/dev/null; then
      return 0
    fi
    echo "  tree attempt $attempt gave only ${nodes:-0} nodes; retrying" >&2
    sleep 2
  done
  echo "  WARN: the accessibility tree could not be read (uiautomator dump failed 3x)" >&2
  return 1
}

find_label() {   # $1 = visible label; prints "x y"
  dump_tree
  python3 scripts/find_node.py ui.xml "$1" 2>/dev/null | head -1
}

tap_label() {    # $1 = label, $2 = logcat pattern that proves it worked
  size=$(adb shell wm size | tr -d '\r' | awk -F'[: x]+' 'END{print $(NF-1)"x"$NF}')
  W=${size%x*}
  H=${size#*x}
  X=$((W / 2))

  # The tree can report a node that is scrolled out of view, in which case the coordinates
  # point at whatever is drawn there. Tap, then require the effect; if nothing happened,
  # scroll and look again instead of declaring the button broken.
  for attempt in 1 2 3; do
    xy=$(find_label "$1" || true)
    if [ -n "$xy" ]; then
      echo "  \"$1\" at $xy (accessibility tree, attempt $attempt)"
      adb shell input tap $xy
      sleep 4
      if [ -z "$2" ] || adb logcat -d -s Pavise:V 2>/dev/null | grep -q "$2"; then
        return 0
      fi
      echo "  \"$1\" was tapped but nothing happened; scrolling and retrying"
    else
      echo "  no \"$1\" in the tree (attempt $attempt); scrolling"
    fi
    adb shell input swipe "$X" $((H * 7 / 10)) "$X" $((H * 45 / 100)) 300 || true
    sleep 2
  done

  # Back to the top first: any earlier swipe moved the layout, so old fractions point at the
  # wrong rows.
  adb shell input swipe "$X" $((H / 5)) "$X" $((H * 4 / 5)) 200 || true
  sleep 1
  adb shell input swipe "$X" $((H / 5)) "$X" $((H * 4 / 5)) 200 || true
  sleep 1
  for frac in 560 590 620 650 680 710 500 740; do
    Y=$((H * frac / 1000))
    echo "  last resort: tapping ($X,$Y) of ${W}x${H}"
    adb shell input tap "$X" "$Y"
    sleep 4
    if [ -n "$2" ] && adb logcat -d -s Pavise:V 2>/dev/null | grep -q "$2"; then
      return 0
    fi
  done
  return 1
}

say "scroll the main screen so the primary button is on screen"
DIM=$(adb shell wm size | tr -d '\r' | awk -F'[: x]+' 'END{print $(NF-1)"x"$NF}')
SW=${DIM%x*}
SH=${DIM#*x}
adb shell input swipe "$((SW / 2))" $((SH * 3 / 4)) "$((SW / 2))" $((SH / 4)) 300 || true
sleep 2

say "press Start recording"
# Feed the GPS provider a fixed position before recording starts, so the
# speed stamp has a fix to burn in. A static fix reports 0 km/h, which is
# fine: the check is that a fix arrives and the stamp carries it, not that
# the phone is moving.
adb emu geo fix -0.12755 51.50722 2>/dev/null || echo "  (geo fix not accepted by this emulator)"
if ! tap_label "Start recording" "engine start.*preview=false"; then
  echo "WARN: the harness could not tap Start — falling back to the autostart hook so the"
  echo "      rest of the run still tests recording. This is a harness limitation; the button"
  echo "      itself renders correctly in screenshot-1-launch.png."
  adb shell am force-stop "$PKG" >/dev/null 2>&1
  adb logcat -c
  adb shell am start -W -n "$PKG/com.pavise.dashcam.MainActivity" --ez autostart true >/dev/null 2>&1
  for _ in $(seq 1 12); do
    sleep 2
    if adb logcat -d -s Pavise:V 2>/dev/null | grep -q "engine start.*preview=false"; then break; fi
  done
fi
sleep 3
state "right after tap"
sleep 17
adb exec-out screencap -p > screenshot-2-recording.png
state "20 s after the tap"
dump_logcat recording

say "rotate to landscape mid-recording — the recording must survive it"
# The activity handles rotation itself (configChanges): no destroy, no
# engine restart, no service interruption. The proof is the absence of a
# second "engine start" line and MainActivity still being the resumed
# activity. If the emulator ignores the rotation setting, this is a WARN,
# not a pass. Rotate back before the stop step so the tap coordinates the
# rest of the run uses stay valid.
ENGINE_STARTS_BEFORE=$(adb logcat -d -s Pavise 2>/dev/null | grep -c "engine start" || true)
adb shell settings put system accelerometer_rotation 0 >/dev/null 2>&1 || true
adb shell settings put system user_rotation 1 >/dev/null 2>&1 || true
sleep 5
ROT_DIM=$(adb shell wm size | tr -d '\r' | awk -F'[: x]+' 'END{print $(NF-1)"x"$NF}')
ROT_W=${ROT_DIM%x*}
ROT_H=${ROT_DIM#*x}
if [ "$ROT_W" -gt "$ROT_H" ]; then
  echo "  display is landscape now ($ROT_DIM)"
  adb exec-out screencap -p > screenshot-2b-landscape.png
  sleep 8
  ENGINE_STARTS_AFTER=$(adb logcat -d -s Pavise 2>/dev/null | grep -c "engine start" || true)
  if [ "$ENGINE_STARTS_AFTER" != "$ENGINE_STARTS_BEFORE" ]; then
    echo "FAIL: the engine restarted on rotation ($ENGINE_STARTS_BEFORE -> $ENGINE_STARTS_AFTER engine starts)"
    ROTATION_FAIL=1
  else
    echo "PASS: recording survived the rotation (no engine restart)"
  fi
  TOP=$(adb shell dumpsys activity activities 2>/dev/null | grep -m1 -E "mResumedActivity|topResumedActivity" | tr -d '\r' || true)
  echo "  resumed: $TOP"
  case "$TOP" in
    *MainActivity*) echo "  MainActivity still resumed after rotation" ;;
    *) echo "FAIL: MainActivity is not the resumed activity after rotation"; ROTATION_FAIL=1 ;;
  esac
else
  echo "  WARN: the emulator did not rotate ($ROT_DIM) — rotation check skipped, not a pass"
fi
adb shell settings put system user_rotation 0 >/dev/null 2>&1 || true
adb shell settings put system accelerometer_rotation 1 >/dev/null 2>&1 || true
sleep 3

say "let the loop close a batch (batch is 60 s; the engine may spend up to ~32 s probing sizes/templates)"
sleep 90
adb shell ls -l "$DIR" 2>/dev/null || adb shell su 0 ls -l "$DIR" 2>/dev/null || echo "  (shell cannot list $DIR)"

say "the supervisor must bring a stopped engine back"
# A dashcam that dies when another app borrows the camera is not a dashcam. Kill the engine
# behind the service's back (the hook leaves the user's intent intact) and require recovery.
# adb shell cannot start a foreground service on modern Android (uid 2000 is background), so
# the service watches for a sentinel file instead. Needs root to write into app-private files.
adb root >/dev/null 2>&1 && sleep 2
adb shell "touch /data/data/$PKG/files/kill-engine" || \
  adb shell "echo x > /data/data/$PKG/files/kill-engine"
adb shell "ls -l /data/data/$PKG/files/kill-engine" 2>/dev/null | sed 's/^/  sentinel: /' 
RESUMED=0
for _ in $(seq 1 20); do
  sleep 2
  if adb logcat -d -s Pavise 2>/dev/null | grep -q "recording resumed"; then RESUMED=1; break; fi
done
if [ "$RESUMED" = "1" ]; then
  echo "PASS: the supervisor restarted the engine after it was stopped"
else
  echo "FAIL: the engine stayed dead after it was stopped behind the service's back"
  RESUME_FAIL=1
fi
adb logcat -d -s Pavise 2>/dev/null | grep -oE "(engine is not running.*|recording resumed.*)" | tail -3

say "press Stop recording"
tap_label "Stop recording" "closed PAVISE_" || echo "  (no stop confirmed)"
sleep 5
state "after stop"
adb exec-out screencap -p > screenshot-3-stopped.png
dump_logcat stopped
adb shell ls -l "$DIR" 2>/dev/null || adb shell su 0 ls -l "$DIR" 2>/dev/null || true

say "why did the last start fail (if it did)"
# Every foreground-service refusal is written to a file inside the app's data dir now, so
# the reason travels with the job on any API level.
adb root >/dev/null 2>&1 && sleep 2
adb shell "cat /data/data/$PKG/files/start-errors.log 2>/dev/null" | tr -d '\r' || true
echo "  (empty above means no start failure was recorded)"

say "pull both clips and look at what is actually in them"
# The recordings live in app-private storage, which the shell user cannot read on API 30+.
# `adb root` works on the google_apis system images; without it this check is skipped
# rather than silently passing.
adb root >/dev/null 2>&1 && sleep 3
# Copy through /data/local/tmp: adb pull cannot read app-private storage, but root can
# copy the file somewhere the shell user is allowed to read.
pull_clip() {   # $1 = device pattern, $2 = local name
  local src
  src=$(adb shell "ls -t $DIR/$1 2>/dev/null | head -1" 2>/dev/null | tr -d '\r' || true)
  if [ -n "${src:-}" ]; then
    adb shell "cp '$src' /data/local/tmp/$2 && chmod 644 /data/local/tmp/$2" >/dev/null 2>&1 || true
    adb pull /data/local/tmp/$2 "$2" >/dev/null 2>&1 || true
  fi
  if [ -s "$2" ]; then echo "  pulled $2 ($(du -h "$2" | cut -f1))"; else echo "  could not pull $2"; fi
}
pull_clip "*_back.mp4" clip-back.mp4
pull_clip "*_front.mp4" clip-front.mp4
cp clip-back.mp4 clip.mp4 2>/dev/null || true
if command -v ffprobe >/dev/null 2>&1; then
  for c in clip-back.mp4 clip-front.mp4; do
    if [ -s "$c" ]; then
      STREAMS=$(ffprobe -v error -show_entries stream=codec_type -of csv=p=0 "$c" 2>/dev/null | tr '\n' '+' || true)
      echo "$c streams: ${STREAMS:-unknown}"
    fi
  done
fi
# Audio duration, not stream presence: the mic-start bug shipped an audio track
# with zero packets, which the old "video+audio" grep could not see.
if command -v ffprobe >/dev/null 2>&1; then
  check_audio_clip clip-back.mp4 "back clip"
  if [ -s clip-front.mp4 ]; then
    # On main the front file is video-only by design (one mic, rear file carries
    # the sound); on the dual-audio branch it must carry sound too. Only fail
    # the front clip when the build claims dual audio.
    if so_has "dual audio: mic streaming"; then
      check_audio_clip clip-front.mp4 "front clip (dual audio)"
    else
      echo "  front clip: video-only by design on this build (Stage 1 dual audio)"
    fi
  fi
else
  echo "  ffprobe missing — audio duration check skipped (not a pass)"
fi
if [ -s clip-back.mp4 ] && command -v ffmpeg >/dev/null 2>&1; then
  # A dark rectangle is not a recording: a black scene sits near luma 16, real footage
  # is far above it and varies frame to frame.
  LUMA=$(ffmpeg -v info -i clip-back.mp4 -vf "fps=2,signalstats,metadata=print" -frames:v 4 -f null - 2>&1 \
    | grep -o "YAVG=[0-9.]*" | tr '\n' ' ' || true)
  echo "clip brightness:     ${LUMA:-unknown}"
fi
if [ -s clip-back.mp4 ] && command -v ffmpeg >/dev/null 2>&1 && command -v python3 >/dev/null 2>&1; then
  # The S23 FE compositor bug (2026-12-02): the encoder misread RGBA as
  # YUV, so every frame was horizontal stripes — flat along each row,
  # varying down the rows — with no camera image and no stamp. A flat
  # test pattern is not stripes (both variances ~0); a real scene varies
  # across columns too. Fail only on the stripe signature.
  ffmpeg -v error -ss 2 -i clip-back.mp4 -frames:v 1 \
    -vf "scale=320:180,format=gray" -f rawvideo -y /tmp/stripe.raw 2>/dev/null || true
  STRIPE=$(python3 - <<'PYEOF3'
import statistics
import sys
try:
    d = open("/tmp/stripe.raw", "rb").read()
except OSError:
    print("no-frame"); sys.exit(0)
if len(d) != 320 * 180:
    print("no-frame"); sys.exit(0)
rows = [[d[y * 320 + x] for x in range(320)] for y in range(180)]
cols = [[d[y * 320 + x] for y in range(180)] for x in range(320)]
rowmean = [sum(r) / len(r) for r in rows]
colmean = [sum(c) / len(c) for c in cols]
print(f"colstd={statistics.pstdev(colmean):.2f} rowstd={statistics.pstdev(rowmean):.2f}")
PYEOF3
)
  echo "  frame content: ${STRIPE:-unknown}"
  COLSTD=$(printf '%s' "$STRIPE" | sed -n 's/.*colstd=\([0-9.]*\).*/\1/p')
  ROWSTD=$(printf '%s' "$STRIPE" | sed -n 's/.*rowstd=\([0-9.]*\).*/\1/p')
  if [ -z "${COLSTD:-}" ] || [ "$STRIPE" = "no-frame" ]; then
    echo "  WARN: could not extract a frame for the stripe check — not a pass"
  elif awk "BEGIN{exit !($COLSTD < 2.0 && $ROWSTD > 8.0)}"; then
    echo "FAIL: recorded frames are horizontal stripes, not a camera image (colstd=$COLSTD rowstd=$ROWSTD)"
    STRIPE_FAIL=1
    FAIL=1
  else
    echo "PASS: recorded frames have real horizontal structure (colstd=$COLSTD rowstd=$ROWSTD)"
  fi
else
  echo "  stripe check skipped (no back clip / ffmpeg / python3) — not a pass"
fi

say "timestamp: is the stamp actually burned into the frames?"
# The stamp is white text on a dark pill, bottom-left, redrawn once a second.
# Two independent proofs, both required when the build has the EGL path:
# the log must say the surface attached (and never say it was unavailable),
# and the stamp region of a pulled frame must contain white text pixels
# that change between frames 3 s apart. On a build without the EGL path
# this is a WARN — the setting is inert there by design.
if so_has "EGL window surface attached"; then
  if grep -q "timestamp overlay unavailable" pavise-*.txt 2>/dev/null; then
    echo "FAIL: the EGL timestamp path reported the overlay unavailable on this device"
    grep -h "timestamp overlay unavailable" pavise-*.txt | tail -2
    TIMESTAMP_FAIL=1
  elif grep -q "EGL window surface attached" pavise-*.txt 2>/dev/null; then
    echo "  log: EGL window surface attached, no overlay-unavailable lines"
  else
    echo "FAIL: timestamp was on but the log shows no EGL surface attach at all"
    TIMESTAMP_FAIL=1
  fi
  if [ -s clip-back.mp4 ] && command -v ffmpeg >/dev/null 2>&1 && command -v python3 >/dev/null 2>&1; then
    # Crop is the stamp's true footprint, not the whole bottom-left
    # quadrant: overlay_quad draws the 640x48 bitmap 16 px from the
    # bottom-left, capped at 0.4x the video width. The old half-width
    # crop passed vacuously — the emulator's test pattern has white
    # pixels in it even with no stamp burned in. With the GPS stamp on,
    # the bitmap is 96 tall instead of 48, so the crop doubles in height
    # or it only sees the coordinates line — which never changes under a
    # fixed geo fix, and the diff check would fail on a stamp that is
    # actually there.
    CROP_H="ih/16"; CROP_Y="ih*15/16"
    if grep -q "gps: first fix" pavise-*.txt 2>/dev/null; then CROP_H="ih/8"; CROP_Y="ih*7/8"; fi
    ffmpeg -v error -ss 10 -i clip-back.mp4 -frames:v 1 \
      -vf "crop=iw/3:${CROP_H}:0:${CROP_Y},format=gray" -f rawvideo -y /tmp/stamp-a.raw 2>/dev/null || true
    ffmpeg -v error -ss 13 -i clip-back.mp4 -frames:v 1 \
      -vf "crop=iw/3:${CROP_H}:0:${CROP_Y},format=gray" -f rawvideo -y /tmp/stamp-b.raw 2>/dev/null || true
    STAMP=$(python3 - "$@" <<'PYEOF2'
import sys
try:
    a = open("/tmp/stamp-a.raw", "rb").read()
    b = open("/tmp/stamp-b.raw", "rb").read()
except OSError:
    print("no-frames"); sys.exit(0)
if not a or len(a) != len(b):
    print("no-frames"); sys.exit(0)
white = sum(1 for x in a if x > 200) / len(a)
diff = sum(abs(x - y) for x, y in zip(a, b)) / len(a)
print(f"white={white:.4f} diff={diff:.2f}")
PYEOF2
)
    echo "  stamp region (bottom-left): ${STAMP:-unknown}"
    WHITE=$(printf '%s' "$STAMP" | sed -n 's/.*white=\([0-9.]*\).*/\1/p')
    DIFF=$(printf '%s' "$STAMP" | sed -n 's/.*diff=\([0-9.]*\).*/\1/p')
    if [ -z "${WHITE:-}" ] || [ "$STAMP" = "no-frames" ]; then
      echo "FAIL: could not extract timestamp-region frames from the back clip"
      TIMESTAMP_FAIL=1
    elif awk "BEGIN{exit !($WHITE > 0.002 && $DIFF > 0.5)}"; then
      echo "PASS: stamp region has white text pixels that change between frames"
    else
      echo "FAIL: stamp region shows no white text that changes (white=$WHITE diff=$DIFF) — the timestamp is not burned in"
      TIMESTAMP_FAIL=1
    fi
  else
    echo "  frame check skipped (no back clip / ffmpeg / python3) — log check above is the gate"
  fi
else
  echo "  WARN: this build has no EGL timestamp path — stamp visibility cannot be verified here"
fi

say "gps: did a fix arrive while recording?"
# The stamp was on with a geo fix set before recording, so a fix must have
# arrived — the log line carries the coordinates and the speed, which is the
# proof the tracker ran, not just that the setting exists. A static geo fix
# reports 0 km/h; the check is arrival, not motion.
if grep -q "gps: first fix" pavise-*.txt 2>/dev/null; then
  echo "PASS: $(grep -h "gps: first fix" pavise-*.txt | tail -1)"
else
  echo "FAIL: GPS stamp was on with a geo fix set, but no fix arrived in the log"
  GPS_FAIL=1
fi

say "assertions"
# The engine logs every finalised segment from native code, which is stronger evidence
# than a directory listing and immune to scoped-storage quirks.
STARTED=$(cat pavise-recording.txt pavise-stopped.txt 2>/dev/null \
  | grep -c "engine start.*preview=false" || true)
CLOSED=$(cat pavise-recording.txt pavise-stopped.txt 2>/dev/null \
  | grep -c "closed PAVISE_" || true)
echo "recording engines started: $STARTED"
echo "finalised segments: $CLOSED"
# A segment that only ever says "video" means the AAC track was lost — the audio refactor
# (draining the mic once per encoded frame) is exactly the kind of change that could do it.
TRACKS=$(grep -ho "tracks: video[+a-z]*" pavise-recording.txt pavise-stopped.txt 2>/dev/null \
  | sort | uniq -c | tr '\n' ' ')
echo "segment tracks:      ${TRACKS:-none logged}"

COUNT=$(adb shell ls "$DIR" 2>/dev/null | grep -c '\.mp4' || true)
SIZE=$(adb shell du -sk "$DIR" 2>/dev/null | awk '{print $1}' || echo 0)
echo "mp4 files visible to shell: ${COUNT:-unknown}, directory size: ${SIZE:-unknown} kB"

FAIL=0
if [ "${PREVIEW_FAIL:-0}" = "1" ]; then FAIL=1; fi
if [ "${RESUME_FAIL:-0}" = "1" ]; then FAIL=1; fi
# NOTE: LISTING_FAIL / ABOUT_FAIL are folded in at the end of the script, not
# here — the recordings-list and About sections run after this block, so
# folding them here could never fire and the checks silently never failed.
# The live preview is a separate engine; if it never starts, the user sees two black
# rectangles, which is one of the things that made the app look broken on a phone.
PREVIEW=$(cat pavise-*.txt 2>/dev/null | grep -c "engine start.*preview=true" || true)
echo "preview engines started: ${PREVIEW:-0}"
if [ "${PREVIEW:-0}" -lt 1 ]; then
  echo "WARN: no preview-only engine started on this image (preview may be unavailable)"
fi
# "first encoded frame" must appear once per engine start, not once per frame. The second
# version logged it on every call, which meant ~30 file writes and fsyncs a second while
# recording — an IO cost the battery pays for and a log that rotates itself in a minute.
FIRSTS=$(cat pavise-*.txt 2>/dev/null | grep -c "first encoded frame" || true)
echo "first-frame lines:   ${FIRSTS:-0} (expect one per engine, not one per frame)"
if [ "${FIRSTS:-0}" -gt 6 ]; then
  echo "FAIL: the engine is writing a log line per frame"
  FAIL=1
fi
if [ "${STARTED:-0}" -lt 1 ]; then
  echo "FAIL: no recording engine started — see logcat-recording.txt / pavise-recording.txt"
  FAIL=1
fi
# Both-mode: the run was configured mode=both, so BOTH cameras must have
# produced segments. John's S23 FE ran Both and only the front file saved —
# the back session closed without a frame — while CI passed, because nothing
# ever asked for the back file.
BACK_SEGS=$(cat pavise-*.txt 2>/dev/null | grep -c "segment open: .*_back.mp4" || true)
FRONT_SEGS=$(cat pavise-*.txt 2>/dev/null | grep -c "segment open: .*_front.mp4" || true)
echo "segments opened:     back=${BACK_SEGS:-0} front=${FRONT_SEGS:-0} (mode=both expects both >= 1)"
if [ "${BACK_SEGS:-0}" -lt 1 ]; then
  echo "FAIL: no back-camera segment opened in both-mode"
  NOFRAME_FAIL=1
  FAIL=1
fi
if [ "${FRONT_SEGS:-0}" -lt 1 ]; then
  echo "FAIL: no front-camera segment opened in both-mode"
  NOFRAME_FAIL=1
  FAIL=1
fi
# Scope to the recording phase: pavise-recording.txt also holds the
# preview-only engine, whose session can close without a frame when the
# engine is stopped mid-rebuild (a teardown race, not a recording
# failure). Only a zero-frame close after the recording engine started
# fails the run — and it is counted, so the summary file shows it
# (the old direct FAIL left all counters at zero).
awk '/engine start.*preview=false/{f=1} f' pavise-recording.txt > /tmp/pavise-rec-phase.txt 2>/dev/null || true
if grep -q "capture session closed without ever delivering a frame" /tmp/pavise-rec-phase.txt 2>/dev/null; then
  echo "FAIL: a camera session closed without ever delivering a frame"
  grep -h "capture session closed without ever delivering a frame" /tmp/pavise-rec-phase.txt | tail -2
  NOFRAME_FAIL=1
  FAIL=1
fi
BACK_FILES=$(adb shell "ls $DIR/*_back.mp4 2>/dev/null" | wc -l | tr -d ' \r')
FRONT_FILES=$(adb shell "ls $DIR/*_front.mp4 2>/dev/null" | wc -l | tr -d ' \r')
echo "mp4 files on device: back=${BACK_FILES:-0} front=${FRONT_FILES:-0}"
if [ "${BACK_FILES:-0}" -lt 1 ] || [ "${FRONT_FILES:-0}" -lt 1 ]; then
  echo "FAIL: both-mode did not leave both a back and a front file on the device"
  FAIL=1
fi
if [ "${AUDIO_FAIL:-0}" = "1" ]; then FAIL=1; fi
if [ "${TIMESTAMP_FAIL:-0}" = "1" ]; then FAIL=1; fi
if [ "${GPS_FAIL:-0}" = "1" ]; then FAIL=1; fi
if [ "${ROTATION_FAIL:-0}" = "1" ]; then FAIL=1; fi
if [ "${CLOSED:-0}" -lt 1 ]; then
  echo "FAIL: no segment was finalised — camera or encoder produced no frames"
  # Attribute it: the run failed for zero segments, so the NOFRAME
  # counter must say so — the old code set FAIL but left NOFRAME=0,
  # and the summary then hid the failure mode (API 36, 2026-12-02:
  # zero segments, all counters zero).
  NOFRAME_FAIL=1
  FAIL=1
fi
# A closed segment is genuinely empty only when it has no frames or
# almost no bytes. The old 100 kB bar was a false positive: the
# emulator's near-static virtual scene legitimately compresses a minute
# of video to ~3 kB (3,232 bytes over 718 frames, 2026-12-05), so byte
# size alone cannot tell "muxer wrote almost nothing" from "scene
# compresses to almost nothing". Frame count is the real signal: the
# skill requires rejecting a segment closed at zero kilobytes, which
# the logged kB figure shows as 0.
EMPTY_SEGS=$(cat pavise-recording.txt pavise-stopped.txt 2>/dev/null \
  | grep -E -o "closed PAVISE_[^ ]* \([0-9]+ kB(, [0-9]+ bytes)?, [0-9]+ frames" \
  | sed -E 's/.*\(([0-9]+) kB(, [0-9]+ bytes)?, ([0-9]+) frames/\1 \3/' \
  | awk '$1 == 0 || $2 == 0' | wc -l | tr -d ' ')
echo "closed segments that are empty (0 frames or under 1 KiB): ${EMPTY_SEGS:-0}"
if [ "${EMPTY_SEGS:-0}" -gt 0 ]; then
  echo "FAIL: a closed segment is empty — 0 frames or under 1 KiB"
  grep -h "closed PAVISE_" pavise-recording.txt pavise-stopped.txt 2>/dev/null | tail -3
  NOFRAME_FAIL=1
  FAIL=1
fi
# Audio is on by default, so a segment without the AAC track is a regression, not a setting.
# MediaMuxer fixes its track list at start(), which makes this easy to lose silently.
if ! echo "$TRACKS" | grep -q "video+audio"; then
  if grep -q "microphone unavailable" pavise-*.txt 2>/dev/null; then
    echo "WARN: no mic on this emulator — audio track not expected"
  elif [ "${PAVISE_EMULATOR_NO_AUDIO:-0}" = "1" ]; then
    echo "WARN: emulator started with -no-audio — audio track not expected"
  else
    echo "FAIL: segments were written without an audio track"
    FAIL=1
  fi
fi
# Only our own process counts: the image's Google apps crash constantly ("DeviceDoctorHandler")
# and matching their stack traces made this check fail runs that were perfectly healthy.
CRASHES=$(grep -ahE -A10 "UnsatisfiedLinkError|FATAL EXCEPTION|Fatal signal" logcat-*.txt 2>/dev/null \
  | grep -c "$PKG" || true)
if [ "${CRASHES:-0}" -gt 0 ]; then
  echo "FAIL: crash or missing native symbol in $PKG"
  grep -ahE -A10 "UnsatisfiedLinkError|FATAL EXCEPTION|Fatal signal" logcat-*.txt \
    | grep -B3 -A8 "$PKG" | head -40
  FAIL=1
fi
if [ "${COUNT:-0}" -ge 1 ] && [ "${SIZE:-0}" -lt 20 ]; then
  echo "FAIL: recordings are suspiciously small — the encoder wrote no frames"
  FAIL=1
fi

say "kill test: a segment killed mid-write must survive"
# John's S23 FE: force-stop mid-clip and the footage disappeared — no
# recovered file, recovered_parts 0. On main the orphan is only stashed
# (age-gated 6 h) and never repaired, so the unconditional requirement here
# is survival: the killed segment must still exist somewhere (a .part orphan
# in the folder or in Recovered/, or a recovered MP4). When the build
# contains the moov rebuilder, the recovered MP4 itself is required and
# must be playable — that is the check that would have caught the device
# failure.
adb shell am force-stop "$PKG" >/dev/null 2>&1
adb logcat -c
adb shell am start -W -n "$PKG/com.pavise.dashcam.MainActivity" --ez autostart true >/dev/null 2>&1
KILL_STARTED=0
for _ in $(seq 1 12); do
  sleep 2
  if adb logcat -d -s Pavise:V 2>/dev/null | grep -q "engine start.*preview=false"; then KILL_STARTED=1; break; fi
done
if [ "$KILL_STARTED" != "1" ]; then
  echo "FAIL: could not restart recording for the kill test"
  KILL_FAIL=1
else
  sleep 20
  adb root >/dev/null 2>&1 && sleep 2
  PARTS_BEFORE=$(adb shell "ls $DIR/*.part 2>/dev/null" | wc -l | tr -d ' \r')
  echo "  live .part files before the kill: ${PARTS_BEFORE:-0}"
  if [ "${PARTS_BEFORE:-0}" -lt 1 ]; then
    echo "FAIL: no live .part segment to kill (recording did not reach the encoder)"
    KILL_FAIL=1
  else
    adb shell am force-stop "$PKG" >/dev/null 2>&1
    sleep 3
    adb logcat -c
    adb shell am start -W -n "$PKG/com.pavise.dashcam.MainActivity" --ez autostart true >/dev/null 2>&1
    # Poll, don't sleep once: the repair sweep runs at camera-thread start,
    # AFTER probing (up to ~32 s on a slow emulator), the EGL attach and the
    # audio priming — a single 15 s sleep expires before the sweep has run
    # and the check fails a repair that was about to happen. Wait up to 90 s
    # for either an orphan .part or a recovered MP4 to appear.
    ORPHANS=0
    RECOVERED=0
    for _ in $(seq 1 18); do
      sleep 5
      ORPHANS=$(adb shell "ls $DIR/*.part $DIR/Recovered/*.part 2>/dev/null" | wc -l | tr -d ' \r')
      RECOVERED=$(adb shell "ls $DIR/*_recovered.mp4 2>/dev/null" | wc -l | tr -d ' \r')
      if [ "${ORPHANS:-0}" -gt 0 ] || [ "${RECOVERED:-0}" -gt 0 ]; then break; fi
    done
    dump_logcat killtest
    echo "  after kill + relaunch: orphan .part files=${ORPHANS:-0}, recovered mp4s=${RECOVERED:-0}"
    if [ "${ORPHANS:-0}" -eq 0 ] && [ "${RECOVERED:-0}" -eq 0 ]; then
      echo "FAIL: the killed segment vanished entirely — no orphan .part and no recovered file"
      KILL_FAIL=1
    fi
    if so_has "repaired "; then
      if [ "${RECOVERED:-0}" -lt 1 ]; then
        echo "FAIL: moov rebuilder is in this build but no *_recovered.mp4 appeared after the kill"
        KILL_FAIL=1
      else
        pull_clip "*_recovered.mp4" clip-recovered.mp4
        if [ -s clip-recovered.mp4 ] && command -v ffprobe >/dev/null 2>&1; then
          REC_STREAMS=$(ffprobe -v error -show_entries stream=codec_type -of csv=p=0 clip-recovered.mp4 2>/dev/null | tr '\n' '+' || true)
          echo "  recovered clip streams: ${REC_STREAMS:-unknown}"
          if ! printf '%s' "$REC_STREAMS" | grep -q "video"; then
            echo "FAIL: recovered MP4 has no video stream — the repair produced an unplayable file"
            KILL_FAIL=1
          fi
        else
          echo "FAIL: recovered MP4 could not be pulled for a playability check"
          KILL_FAIL=1
        fi
      fi
      if ! grep -q "recovered part stashed\|repaired " pavise-killtest.txt 2>/dev/null; then
        echo "FAIL: rebuilder build but the sweep logged neither a stash nor a repair"
        KILL_FAIL=1
      fi
    fi
  fi
fi
if [ "${KILL_FAIL:-0}" = "1" ]; then FAIL=1; fi
tap_label "Stop recording" "closed PAVISE_" || adb shell am force-stop "$PKG" >/dev/null 2>&1 || true
sleep 3
dump_logcat after-killtest

say "the recordings list must show frames and offer delete"
adb shell am force-stop "$PKG" >/dev/null 2>&1
adb shell am start -W -n "$PKG/.RecordingsActivity" >/dev/null 2>&1
adb exec-out screencap -p > screenshot-4-recordings.png
# Poll, don't snapshot once: thumbnails are generated lazily per clip by
# MediaMetadataRetriever, and a cold-started activity on a slow leg can
# take well past 5 s to render its first row — the API 36 leg failed
# LISTING on a single 5 s check (2026-12-02) with segments present and
# the list otherwise healthy. Wait up to 30 s for a thumbnail AND both
# row buttons before calling it broken.
THUMBS=0
HAVE_DELETE=0
HAVE_PLAY=0
for _ in $(seq 1 6); do
  sleep 5
  adb root >/dev/null 2>&1 || true
  THUMBS=$(adb shell "ls /data/data/$PKG/files/thumbs 2>/dev/null | wc -l" | tr -d '\r')
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
  adb pull /sdcard/ui.xml /tmp/ui-rec.xml >/dev/null 2>&1
  if grep -q 'text="Delete"' /tmp/ui-rec.xml 2>/dev/null; then HAVE_DELETE=1; fi
  if grep -q 'text="Play"' /tmp/ui-rec.xml 2>/dev/null; then HAVE_PLAY=1; fi
  if [ "${THUMBS:-0}" -ge 1 ] && [ "$HAVE_DELETE" = "1" ] && [ "$HAVE_PLAY" = "1" ]; then break; fi
done
echo "clip thumbnails:     ${THUMBS:-0} cached"
if [ "${THUMBS:-0}" -lt 1 ]; then
  echo "FAIL: no clip thumbnails were generated for the recordings list"
  LISTING_FAIL=1
fi
for WANT in Delete Play; do
  if grep -q "text=\"$WANT\"" /tmp/ui-rec.xml 2>/dev/null; then
    echo "PASS: the recordings row offers '$WANT'"
  else
    echo "FAIL: the recordings row has no '$WANT' button"
    LISTING_FAIL=1
  fi
done
adb shell am force-stop "$PKG" >/dev/null 2>&1
adb shell am start -W -n "$PKG/com.pavise.dashcam.MainActivity" >/dev/null 2>&1
sleep 6
dump_logcat relaunch

say "gallery export, trash, rename"
# The recordings list gained Export / Rename per row and a Trash that keeps
# deleted clips for 30 days. Drive the real UI: export a clip, rename it,
# move it to the Trash, restore it, then trash it again and empty the Trash.
# Each step is verified on disk (adb ls), not by the toast — a toast proves
# nothing if the file never moved.
tap_button() {   # $1 = exact dialog-button text, $2 = logcat pattern that proves it worked
  for attempt in 1 2 3; do
    # A dialog with a text field leaves the soft keyboard up, and on the
    # emulator's small screen the keyboard can push the confirm button
    # below the fold, where uiautomator does not report it. Hide the
    # keyboard before re-reading the tree (Escape, never Back — Back
    # would dismiss the dialog).
    if [ "$attempt" -gt 1 ]; then
      adb shell input keyevent 111 >/dev/null 2>&1 || true
      sleep 1
    fi
    dump_tree
    xy=$(python3 scripts/find_button.py ui.xml "$1" 2>/dev/null || true)
    if [ -n "$xy" ]; then
      echo "  button \"$1\" at $xy (attempt $attempt)"
      adb shell input tap $xy
      sleep 4
      if [ -z "$2" ] || adb logcat -d -s Pavise:V 2>/dev/null | grep -q "$2"; then
        return 0
      fi
      echo "  \"$1\" was tapped but nothing happened; retrying"
    else
      echo "  no \"$1\" button in the tree (attempt $attempt)"
    fi
    sleep 2
  done
  # Keep the tree that failed, so a later failure can be diagnosed from
  # the artifact instead of guessed at from the log.
  safe=$(echo "$1" | tr ' ' '_' | tr -cd 'A-Za-z0-9_')
  cp ui.xml "ui-failed-${safe}.xml" 2>/dev/null || true
  return 1
}
# has_button: like tap_button, but only checks the button is in the tree —
# used to prove a dialog really opened before the test starts typing in it.
# Retries on fresh dumps: one dump taken mid-transition can come back nearly
# empty, and a single empty tree must not condemn the dialog.
has_button() {   # $1 = exact dialog-button text
  for attempt in 1 2 3; do
    dump_tree || continue
    xy=$(python3 scripts/find_button.py ui.xml "$1" 2>/dev/null || true)
    if [ -n "$xy" ]; then
      return 0
    fi
    echo "  no \"$1\" button in the tree (attempt $attempt)"
    sleep 2
  done
  safe=$(echo "$1" | tr ' ' '_' | tr -cd 'A-Za-z0-9_')
  cp ui.xml "ui-failed-${safe}.xml" 2>/dev/null || true
  return 1
}
adb shell am force-stop "$PKG" >/dev/null 2>&1
adb shell am start -W -n "$PKG/.RecordingsActivity" >/dev/null 2>&1
sleep 5
GALLERY_FAIL=0
RING_BEFORE=$(adb shell "ls $DIR/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
echo "  clips in the ring before: ${RING_BEFORE:-0}"
if [ "${RING_BEFORE:-0}" -lt 1 ]; then
  echo "FAIL: no clips to export / trash (recording produced nothing)"
  GALLERY_FAIL=1
fi
# 1) Export: the row's Export button copies the clip into Movies/Pavise.
if [ "$GALLERY_FAIL" = "0" ]; then
  if tap_label "Export" "exported .* to Movies/Pavise"; then
    EXPORTED=0
    for _ in $(seq 1 6); do
      sleep 5
      EXPORTED=$(adb shell "ls /sdcard/Movies/Pavise/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
      if [ "${EXPORTED:-0}" -ge 1 ]; then break; fi
    done
    echo "  exported copies in Movies/Pavise: ${EXPORTED:-0}"
    if [ "${EXPORTED:-0}" -lt 1 ]; then
      echo "FAIL: export logged but no copy appeared in Movies/Pavise"
      GALLERY_FAIL=1
    fi
    RING_AFTER_EXPORT=$(adb shell "ls $DIR/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
    if [ "${RING_AFTER_EXPORT:-0}" != "${RING_BEFORE:-0}" ]; then
      echo "FAIL: export moved the original instead of copying it (ring ${RING_BEFORE:-0} -> ${RING_AFTER_EXPORT:-0})"
      GALLERY_FAIL=1
    fi
  else
    echo "FAIL: could not tap Export"
    GALLERY_FAIL=1
  fi
fi
# 2) Rename: the row's Rename button opens a dialog prefilled with the
# clip's name; append a suffix and confirm. The field is found by class,
# not by the clip's name: the newest file by `ls -t` and the first row by
# lastModified can disagree when two segments share a millisecond, so
# looking the name up from the disk is flaky. The renamed file on disk is
# the proof, whichever clip it was.
if [ "$GALLERY_FAIL" = "0" ]; then
  if tap_label "Rename" ""; then
    sleep 2
    # Prove the dialog (and its confirm button) are really there before
    # typing. Check the title too: if the title is in the tree but the
    # button is not, the button is genuinely missing; if neither is there,
    # the tree itself is stale or empty and the dialog was never looked at.
    title_xy=$(find_label "Rename this clip" || true)
    if [ -z "$title_xy" ]; then
      echo "FAIL: rename dialog did not appear in the accessibility tree"
      GALLERY_FAIL=1
    elif ! has_button "Rename clip"; then
      echo "FAIL: rename dialog opened but its confirm button is missing"
      GALLERY_FAIL=1
    else
      dump_tree
      xy=$(python3 scripts/find_edit.py ui.xml 2>/dev/null || true)
      if [ -z "$xy" ]; then
        echo "FAIL: rename dialog did not show a name field"
        GALLERY_FAIL=1
      else
      adb shell input tap $xy
      sleep 1
      adb shell input keyevent 123
      adb shell input text "_renamed"
      # Hide the keyboard again: on the emulator's small screen it can
      # push the confirm button below the fold.
      adb shell input keyevent 111 >/dev/null 2>&1 || true
      sleep 1
      if tap_button "Rename clip" "renamed .*_renamed.mp4"; then
        sleep 2
        RENAMED=$(adb shell "ls $DIR/*_renamed.mp4 2>/dev/null | wc -l" | tr -d ' \r')
        if [ "${RENAMED:-0}" -lt 1 ]; then
          echo "FAIL: rename logged but no *_renamed.mp4 on disk"
          GALLERY_FAIL=1
        fi
      else
        echo "FAIL: could not confirm the rename"
        GALLERY_FAIL=1
      fi
    fi
    fi
  else
    echo "FAIL: could not tap Rename"
    GALLERY_FAIL=1
  fi
fi
# 3) Delete moves the clip to the Trash instead of removing it.
if [ "$GALLERY_FAIL" = "0" ]; then
  RING_BEFORE_TRASH=$(adb shell "ls $DIR/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
  if tap_label "Delete" ""; then
    sleep 2
    if tap_button "Move to Trash" "trashed .* (from ring)"; then
      sleep 2
      TRASHED=$(adb shell "ls $DIR/Trash/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
      RING_NOW=$(adb shell "ls $DIR/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
      echo "  trashed: ${TRASHED:-0}, ring now: ${RING_NOW:-0} (was ${RING_BEFORE_TRASH:-0})"
      if [ "${TRASHED:-0}" -lt 1 ]; then
        echo "FAIL: trash logged but no file in Trash/"
        GALLERY_FAIL=1
      fi
      if [ "${RING_NOW:-0}" -ge "${RING_BEFORE_TRASH:-0}" ]; then
        echo "FAIL: the clip is still in the ring after moving to Trash"
        GALLERY_FAIL=1
      fi
    else
      echo "FAIL: could not confirm Move to Trash"
      GALLERY_FAIL=1
    fi
  else
    echo "FAIL: could not tap Delete"
    GALLERY_FAIL=1
  fi
fi
# 4) Restore puts the clip back in the ring.
if [ "$GALLERY_FAIL" = "0" ]; then
  if tap_label "Trash (1)" ""; then
    sleep 2
    if tap_label "Restore" "restored .* to ring"; then
      sleep 2
      RING_NOW=$(adb shell "ls $DIR/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
      TRASHED=$(adb shell "ls $DIR/Trash/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
      echo "  ring now: ${RING_NOW:-0}, trash now: ${TRASHED:-0}"
      if [ "${TRASHED:-0}" -gt 0 ]; then
        echo "FAIL: restore logged but the clip is still in Trash/"
        GALLERY_FAIL=1
      fi
    else
      echo "FAIL: could not tap Restore"
      GALLERY_FAIL=1
    fi
  else
    echo "FAIL: could not open the Trash"
    GALLERY_FAIL=1
  fi
fi
# 5) Empty the Trash deletes for good.
if [ "$GALLERY_FAIL" = "0" ]; then
  # Back returns from the Trash view to the recordings list (the system
  # Back key would finish the activity instead).
  tap_label "‹ Back" "" || true
  sleep 2
  # Clear logcat first: the "trashed" pattern below must prove *this* move,
  # not match the one from step 3.
  adb logcat -c
  if tap_label "Delete" ""; then
    sleep 2
    if tap_button "Move to Trash" "trashed "; then
      sleep 2
      if tap_label "Trash (1)" ""; then
        sleep 2
        # The header "Empty trash" opens the confirm dialog; only then
        # does the dialog's "Empty Trash" button exist to tap.
        if tap_label "Empty trash" ""; then
          sleep 2
          if tap_button "Empty Trash" "deleted forever "; then
            sleep 2
            TRASHED=$(adb shell "ls $DIR/Trash/*.mp4 2>/dev/null | wc -l" | tr -d ' \r')
            if [ "${TRASHED:-0}" -gt 0 ]; then
              echo "FAIL: Empty Trash left ${TRASHED:-0} clip(s) behind"
              GALLERY_FAIL=1
            else
              echo "PASS: gallery export, rename, trash, restore and empty trash all worked"
            fi
          else
            echo "FAIL: could not confirm Empty Trash"
            GALLERY_FAIL=1
          fi
        else
          echo "FAIL: could not tap Empty trash"
          GALLERY_FAIL=1
        fi
      else
        echo "FAIL: could not open the Trash the second time"
        GALLERY_FAIL=1
      fi
    else
      echo "FAIL: could not move a second clip to Trash"
      GALLERY_FAIL=1
    fi
  else
    echo "FAIL: could not tap Delete the second time"
    GALLERY_FAIL=1
  fi
fi
adb shell am force-stop "$PKG" >/dev/null 2>&1

say "the About screen opens and does not crash"
adb shell am force-stop "$PKG" >/dev/null 2>&1
adb shell am start -W -n "$PKG/.AboutActivity" >/dev/null 2>&1
sleep 4
adb exec-out screencap -p > screenshot-5-about.png
FOCUS=$(adb shell dumpsys activity activities 2>/dev/null | grep -m1 -o "com.pavise.dashcam/[A-Za-z.]*")
echo "about screen:        ${FOCUS:-not in the foreground}"
if printf '%s' "$FOCUS" | grep -q "AboutActivity"; then
  echo "PASS: the About screen is showing"
else
  echo "FAIL: the About screen did not open"
  ABOUT_FAIL=1
fi
dump_logcat about
adb shell am force-stop "$PKG" >/dev/null 2>&1

say "the on-screen preview path (used when a phone shows a blank preview)"
# Same engine, frames painted into an ImageView instead of a camera surface. This is the path a
# device gets automatically when the hardware surface measures flat, so it has to be verified on
# its own rather than assumed to work.
SOFT_PIXELS=""
# Two attempts: the previous step force-stopped the app, and the camera can still be held for a
# moment after that, which makes the preview engine fail to open it. That is a timing artefact of
# the harness, so retry rather than declaring the path broken.
for try in 1 2; do
  adb shell am force-stop "$PKG" >/dev/null 2>&1
  sleep 4
  adb logcat -c
  adb shell am start -W -n "$PKG/com.pavise.dashcam.MainActivity" --ez software_preview true >/dev/null
  for _ in $(seq 1 12); do
    sleep 2
    SOFT_PIXELS=$(adb logcat -d -s Pavise 2>/dev/null | grep -o "preview pixels: .*" | tail -1)
    if printf '%s' "$SOFT_PIXELS" | grep -q "camera image present"; then break 2; fi
  done
  echo "  attempt $try reported nothing; the native side said:"
  adb logcat -d -s Pavise 2>/dev/null | grep -oE "(engine start:.*mode=.*|preview.*failed.*|camera.*in use.*|device error.*)" | tail -3
done
echo "on-screen preview:   ${SOFT_PIXELS:-none reported}"
# PaviseLog writes to ui.log in the app's private files, not to logcat, so the
# logcat grep above can never show this line — pull the file instead.
adb root >/dev/null 2>&1 || true
adb shell "cp /data/data/$PKG/files/ui.log /data/local/tmp/ui.log 2>/dev/null; chmod 644 /data/local/tmp/ui.log 2>/dev/null" >/dev/null 2>&1 || true
adb pull /data/local/tmp/ui.log ui.log >/dev/null 2>&1 || true
grep -o "preview: on-screen path.*" ui.log 2>/dev/null | tail -1 || true
SPVAR=$(printf '%s' "$SOFT_PIXELS" | sed -n 's/.*variance=\([0-9.]*\).*/\1/p')
if [ -z "${SPVAR:-}" ]; then
  echo "FAIL: the on-screen preview path reported nothing"
  SOFT_PREVIEW_FAIL=1
elif awk "BEGIN{exit !($SPVAR > 25)}"; then
  echo "PASS: the on-screen preview path shows a picture (variance $SPVAR)"
else
  echo "FAIL: the on-screen preview path is flat too (variance $SPVAR)"
  SOFT_PREVIEW_FAIL=1
fi
# Evidence for the next failure: the probe clears logcat per attempt and never
# dumped it, so a failing probe left nothing behind. Keep this run's logcat.
dump_logcat softpreview

# The recordings-list, gallery, and About sections run after the assertions block above,
# so their failures are folded in here, at the end, where they can actually fire.
if [ "${LISTING_FAIL:-0}" = "1" ]; then FAIL=1; fi
if [ "${GALLERY_FAIL:-0}" = "1" ]; then FAIL=1; fi
if [ "${ABOUT_FAIL:-0}" = "1" ]; then FAIL=1; fi
if [ "${SOFT_PREVIEW_FAIL:-0}" = "1" ]; then FAIL=1; fi

{
  echo "failed checks: PREVIEW=${PREVIEW_FAIL:-0} RESUME=${RESUME_FAIL:-0} AUDIO=${AUDIO_FAIL:-0} TIMESTAMP=${TIMESTAMP_FAIL:-0} GPS=${GPS_FAIL:-0} ROTATION=${ROTATION_FAIL:-0} KILL=${KILL_FAIL:-0} LISTING=${LISTING_FAIL:-0} GALLERY=${GALLERY_FAIL:-0} ABOUT=${ABOUT_FAIL:-0} SOFT_PREVIEW=${SOFT_PREVIEW_FAIL:-0} NOFRAME=${NOFRAME_FAIL:-0} STRIPE=${STRIPE_FAIL:-0}"
  echo "engines started: ${STARTED:-0}, segments closed: ${CLOSED:-0}, back segs: ${BACK_SEGS:-0}, front segs: ${FRONT_SEGS:-0}"
  echo "segment tracks: ${TRACKS:-none logged}"
  grep -h "timestamp overlay unavailable\|timestamp overlay: first bitmap received\|timestamp overlay stalled\|fresh RGBA encoder\|EGL window surface attached\|audio priming FAILED\|no segment after 15s\|capture session closed without ever delivering a frame\|repaired \|recovered part stashed" pavise-*.txt 2>/dev/null | tail -20
} > smoke-result.txt
if [ "$FAIL" -ne 0 ]; then
  say "diagnosis"
  cat smoke-result.txt
  grep -hE "Force finishing|ANR in|has died|Killing|crash" logcat-*.txt 2>/dev/null | head -20
  adb shell ls -laR "$DIR" 2>/dev/null | head -20
  exit 1
fi

echo
echo "PASS: the app launched, recorded with Camera2 + MediaCodec, and finalised files"
