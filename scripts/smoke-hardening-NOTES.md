# Emulator smoke hardening — why these checks exist

CI passed while John's S23 FE failed. Each new check maps to one device failure:

1. **Audio duration, not stream presence** (`check_audio_clip` in
   `scripts/emulator-smoke.sh`): the mic-start bug shipped an audio track
   with zero packets; the old grep for `tracks: video+audio` could not see
   it. Now every pulled clip must have audio packets > 0 and audio duration
   within 1 s of video, back-only and both-mode, both files. Skipped with a
   WARN only when the emulator reports `microphone unavailable`.
2. **Timestamp burn-in** (same script): when the built APK contains the EGL
   path (detected from the .so strings), the log must show
   `EGL window surface attached` and never `timestamp overlay unavailable`,
   and the stamp region of a pulled frame must contain white text pixels
   that change between frames. On Stage 1 builds (no EGL path) this warns
   only — the setting is inert there by design.
3. **Both-mode**: the run now sets `mode=both` + `timestamp_overlay=true`
   in the prefs file before launch, and asserts both front and back
   segments opened, both files exist on device, and no camera reported
   `capture session closed without ever delivering a frame`.
4. **Kill/repair**: a fresh recording is killed mid-segment with a
   force-stop, the app is relaunched, and the killed segment must survive
   (orphan .part or recovered MP4). When the build contains the moov
   rebuilder, a playable `*_recovered.mp4` is required.

## Workflow change (NOT in this branch — App lacks `workflows` permission)

`scripts/emulator-workflow-change.patch` removes `-no-audio` from the
emulator options (with it, the emulator has no mic input and check 1 can
only WARN-skip) and uploads the pulled clips as evidence. Apply it from a
route with push access to `.github/workflows/`; until then the audio
check runs in WARN-skip mode on this branch's CI.
