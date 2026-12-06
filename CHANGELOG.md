# Changelog

All notable changes to Pavise. Versioning is SemVer; `versionCode` increases by one per
release and never decreases.

## 0.15.6 — the preview corner, fixed at the cause

0.15.5's corner fix did not work on the phone: John found the picture still
347x195 dp inside its bigger box, top-left rounded only, identical to
0.15.4. This release fixes the actual cause instead of re-applying the
same fix.

**Fixed**

- **The preview picture still did not fill its box.** The transform that
  fits the picture to the box was computed when the view was smaller and
  never recomputed after the box reached its final size — and the
  re-asserts added in 0.15.5 never fired on the real resize path: the
  posted re-assert runs at an unreliable time relative to the layout
  pass, the 1-second tick never re-rendered, and the box width was
  computed from two sources that disagreed by 94 px. The row width now
  comes from the row's own measured width, the transform is re-applied
  whenever the preview box changes size and unconditionally every
  second, so a stale fit heals within a second whatever path created
  it. The rounding itself (uniform 16 dp) was never the problem. Only a
  test on the phone proves the corner now — the emulator cannot show it.

## 0.15.5 — the preview fills its box, the front preview stays on, and the audit fixes

Three fixes for things John reported against 0.15.4 on the Galaxy S23 FE, plus the
thirteen fixes from the Dec 5 thorough audit.

**Fixed**

- **The preview box was rounded on one corner only.** The picture sat top-left
  inside its box because the transform that fits it was computed when the view was
  smaller and never recomputed after the view grew. The transform is now
  re-applied on every size change, so the picture fills the box and all four
  corners show the same curve.
- **The front preview disappeared in both mode.** The on-screen preview path only
  served one camera (the back), so once it took over, the front box stayed black
  for the session while the back kept working. There is now one preview reader per
  camera, so the front keeps updating. Recording was never affected — the logs
  prove both cameras record fine; this was display only.
- **"0 batches · 0 MB" / "0 CLIPS" next to 3 RECENT thumbnails.** The tiles showed
  the live engine counters, which reset when the engine stops, while RECENT lists
  files on disk. The counts now come from the disk list when idle.
- **The retention sweep could delete the user's own files.** In a shared folder it
  pruned anything, not just Pavise clips. It now only prunes Pavise clips, and in
  both mode the kept window is the retention the user asked for, not half of it.
- **Restarting after the system killed the app lost the user's settings.** It
  resumed back-only with a 15-minute loop. It now falls back to the saved settings.
- **Recovered clips were never shown**, the GPS/timestamp switches went stale after
  a permission change, and an export could come out silent when the first batch
  was front-only. All three are fixed, along with the remaining audit fixes (the
  timestamp stamp thread can no longer die silently, Browse files no longer lists
  logs and live parts as recordings, and the smoke test now fails a genuinely
  empty segment).

**Testing**

- CI is green on main (build both flavours, emulator Record on Android 30/36 and
  Install Play on Android 30/36). What CI cannot prove, and this release does not
  claim: how the previews look or feel in the hand. Those fixes are for what John
  saw on his phone — they still need his eyes on the S23 FE.

## 0.15.4 — gallery export, Trash, and rename

**Added**

- **Gallery export.** Each clip now has an Export button in the recordings list and in
  the player, next to Share. It saves a copy into Movies/Pavise in shared storage, so
  the clip shows up in gallery apps and survives uninstalling Pavise. The loop keeps
  managing the original, and exporting never moves it. No storage permission is needed
  on Android 10 and newer; on older Android the system save picker asks where to put
  the copy.
- **Trash.** Delete now moves a clip to the Trash instead of removing it on the spot,
  where it stays restorable for 30 days and is then purged. The recordings list has a
  Trash view to restore clips or empty the Trash. Delete-all moves everything
  unprotected to the Trash, and the retention loop never touches Trash, Saved, or kept
  clips.
- **Rename.** Each clip now has a Rename button in the recordings list. Renaming keeps
  the .mp4 and the kept state, and the thumbnail follows the new name.

**Testing**

- CI is green on main (build both flavours, emulator Record on Android 30/36 and
  Install Play on Android 30/36). What CI cannot prove, and this release does not
  claim: how the export, trash, and rename feel in the hand. Those need eyes on the
  S23 FE.

## 0.15.3 — the timestamp stops jumping, the preview stops freezing, Start stays on screen

Three fixes for things John reported against 0.15.2 on the Galaxy S23 FE, all from
his log, not from the emulator.

**Fixed**

- **Turning the timestamp on made the preview change and freeze.** Two causes, both
  proven from the log. First, the presentation timestamps jumped about 107,339 s
  across the compositor switch: a black warm-up frame with no presentation time
  took the encoder's arrival-time clock (~109,598 s monotonic), while the composited
  frames carry the sensor timestamp (~216,938 s boottime) — the gap is the phone's
  suspend time. The first segment rotated after 2 frames and closed as a 53 kB
  stub. The segment now throws the young stub away and reopens on the jumping
  frame. Second, the preview's flat-sample check flipped to the on-screen path in
  the middle of the recording-start handover; it now waits the handover out
  instead of switching mid-start.
- **The previews still did not fit the screen.** In landscape the Start button was
  141–143dp below the fold. The preview height is now budgeted from the measured
  viewport with the insets included, so Start stays visible.
- **Playback ignored the phone's orientation.** Rotating while a clip is playing
  now enters fullscreen automatically; rotating back exits it.

**Testing**

- CI is green on main (build both flavours, emulator Record on Android 30/36 and
  Install Play on Android 30/36). What CI cannot prove, and this release does not
  claim: how the previews fit or how playback feels in the hand. Those fixes are
  layout math — they still need eyes on the S23 FE.

## 0.15.2 — the preview and the player show the whole picture

One fix for how the app looks, after John tested 0.15.1 on the Galaxy S23 FE and
said the preview and the video player both look bad.

**Fixed**

- **The preview was cropping away about 40% of the picture's width.** The preview
  boxes were near-square and the image was centre-cropped into them, so in both mode
  each camera lost a big slice of its sides. The boxes are now sized to the 16:9
  picture from the display metrics: in portrait, both-mode stacks the two previews
  full-width; in landscape, the single preview is narrowed and centred. Nothing about
  the recording or the timestamp changes — only what the preview boxes measure.
- **The video player showed the clip small.** The video box now sizes itself to the
  clip, and fullscreen asks for sensor-landscape so the video actually gets big
  instead of staying a small box. Long clip titles stay on one line with an
  ellipsis instead of wrapping.

**Testing**

- CI is green on main (build both flavours, emulator Record on Android 30/36 and
  Install Play on Android 30/36). What CI cannot prove, and this release does not
  claim: how the preview and the player actually look. That fix is layout math —
  no screenshots of the phone arrived — so it still needs eyes on the S23 FE.

## 0.15.1 — the preview stops freezing, the phone rotates, the seconds keep up

Three fixes for things John reported against 0.15.0 on the Galaxy S23 FE.

**Fixed**

- **The preview froze for a moment when recording started or stopped.** Two causes:
  the code sat 600 ms waiting for a camera callback Samsung never sends before every
  session build, and stopping the preview blocked its own restart after a short
  recording (the 4 s start throttle). The session now tries its repeating request
  straight away and a deliberate stop no longer counts as a failed start.
- **After stopping, the compositor kept drawing into a dead surface.** The teardown
  stopped the encoder before the GL render thread, so every new camera frame was one
  more `eglSwapBuffers` into a surface that no longer existed — error 0x300d, up to
  seven in a row, on both cameras, plus a stale GL error surfacing at the next
  overlay upload. The teardown is reordered: session close, detach and stop the
  compositor, then stop the encoder.
- **The timestamp's seconds froze for a couple of seconds, then jumped.** In both
  mode each camera rendered its own overlay bitmap on its own schedule, so the two
  stamps drifted and a stale one was shown. Both cameras now share one overlay slot,
  and the overlay renders to the wall-clock second boundary.
- **The release workflow itself** ran `build.sh` directly, and that file has no
  execute bit in git — the first v0.15.0 tag failed to build for that reason. The
  workflow now runs it via `bash`, and the same trap is fixed in the power workflow.

**Added**

- **Landscape support.** The app followed the phone's orientation instead of staying
  portrait-locked. Rotating no longer recreates the activity, so a recording keeps
  going straight through a rotation; the preview re-lays out as a centre crop.
- **A rebuilt video player.** Play/pause, a seek bar with current and total time,
  fullscreen, keep-screen-on, previous/next clip, and Share / Keep / Delete from the
  player. It resumes at the same position after a rotation and pauses when you leave
  it.

**Testing**

- CI is green on main (build both flavours, emulator Record on Android 30/36 and
  Install Play on Android 30/36). What CI cannot prove, and this release does not
  claim: the Samsung HAL paths — the freeze, the post-stop errors, and the seconds
  keeping up on a real camera image still need a phone to confirm.

## 0.15.0 — Play flavour, a stamp that actually burns in, and the S23 FE recording again

Everything since 0.14.1, in the order it landed.

**Added**

- **Google Play flavour.** A second package, `com.pavise.dashcam.play`, built from the
  same code with Play's rules applied: no update check and no Obtainium (the Play build
  makes no network calls at all), the battery exemption requested from the system
  settings list instead of a direct dialog, and `targetSdk 36`. Switching between the
  GitHub and Play builds is a reinstall — the packages are separate by design, so each
  keeps its own signing key. The Play build is published as a `.aab`, built in CI.
- **GPS speed stamp (GitHub version only, opt-in).** Settings → GPS speed stamp burns
  your speed and coordinates into the video next to the time, using GPS only while
  recording. The Play version never asks for location: the permission and the
  foreground-service location type are stripped from its build, and the build fails
  loudly if either survives.

**Fixed**

- **Recording on the Galaxy S23 FE was broken, and CI was green anyway.** On main at
  0.14.1+73ed9ac the rear camera was rejected six times per attempt and never recorded,
  the first segment of each run closed at 0 kB, no timestamp appeared, and a killed
  file could not be repaired — while the build and all four emulator legs passed. The
  emulator has no Samsung camera HAL, so it cannot see this class of failure. Four
  separate causes, all fixed:
  - A dead preview surface stayed attached to the recording session, so the HAL
    rejected it at validation.
  - The compositor switched the encoder surface's producer mid-stream (YUV probe frames,
    then RGBA), and Samsung's encoder latches its input format from the first buffers —
    every frame came out as horizontal stripes with no camera image and no stamp.
  - The 1 s UI tick released the preview every second and marked the recording session
    dirty even when nothing changed, so the session rebuilt every ~1.2 s and the preview
    froze on one frame.
  - A killed file's `mdat` header claims more bytes than are on disk, so the repair
    rejected it as corrupt instead of clamping it.
- **The timestamp setting did nothing.** The overlay was rendered by Java but
  `start()` was never called, so no bitmap ever reached the compositor. The stamp is
  now burned into the video by the EGL pass, and the smoke test requires white stamp
  pixels that change between frames instead of passing on the emulator's test pattern.
- **The app froze after a kill and relaunch.** Opening the cameras and waiting for
  their sessions ran on the UI thread, the preview stop was joined for up to 1.5 s on
  every tick, and thumbnails were decoded on the UI thread — the tap on Stop recording
  did nothing for 40 s and the system flagged the app as not responding. All three now
  run off the UI thread.

**Testing**

- CI is green on main (build both flavours, emulator Record on Android 30/36 and
  Install Play on Android 30/36). The GPS check passes on the emulator (a geo fix
  arrives and is logged). What CI cannot prove, and this release does not claim: the
  S23 FE paths — the stripe fix, the timestamp on a real camera image, and force-stop
  repair still need a phone to confirm.

## 0.14.1 — how to get it, and how to keep it

Obtainium was mentioned but never explained, which assumes everyone already has it.

**Added**

- **Settings → About → Install and update**, which states whether Obtainium is actually installed
  on this phone and then gives only the steps that apply:
  - Installed: **Add Pavise to Obtainium** — one tap, using Obtainium's own
    `obtainium://app/…` link with the repository config, so it opens its confirmation dialog
    instead of asking anyone to remember and paste a URL.
  - Not installed: numbered steps, buttons for F-Droid and for Obtainium's GitHub releases, and a
    redirect link (`apps.obtainium.imranr.dev/redirect`) that tries the app link and falls back to
    a "get Obtainium" prompt.
  - Either way: **Copy the repository address**, and **Download the latest APK** with a note that
    Android's "outside the Play Store" warning is expected and how to allow it once.
- **Check for updates offers the right APK.** When a newer release exists the dialog now has a
  *Download APK* button pointing at the asset matching this phone's ABI, so the app is usable
  without Obtainium at all.
- **README install section rewritten** around the three real paths: Obtainium, direct APK, and
  the reason Android's sideload warning appears.

## 0.14.0 — a screen worth opening, thumbnail clips, About and update checks

**Main screen, rebuilt.** Preview-forward: the live view is bigger (172 dp), the camera mode is
labelled, and there is one dominant control instead of a stack of cards. Under it: the two things
people actually do while driving ("Keep this clip", "Save last 5 min"), three tiles that answer
"how long, how many, how much space", and a strip of the newest clips as frames you can tap. The
setup card only appears when something is genuinely wrong.

**Recordings with frames and real delete.**

- Every clip shows a frame from its own video (pulled a third of the way in — the first frame is
  often black), cached as a small JPEG so scrolling costs nothing.
- **Delete is a visible button on every row**, plus **Delete all** in the header that skips
  protected clips and tells you how much space it freed.
- Play / Share / Delete are one tap each instead of buried in a menu.

**About and updates.**

- **Settings → About Pavise**: version and build number, the repository, the release page, the
  issue tracker, Obtainium instructions with a button that opens it, and the licence (GPL-3.0).
- **Settings → Check for updates**: asks the GitHub releases API what the latest tag is and
  compares it with what is installed. A button, never a background poll — a dashcam should not
  phone home on its own. Only `INTERNET` was added for this.

**Testing**

- CI opens the recordings list, pulls a screenshot, and asserts that thumbnails were generated and
  that the rows contain Delete and Play. The main screen is captured too, so a broken layout is
  visible in the artifacts instead of only on a phone.

## 0.13.0 — recording recovers by itself

From a Galaxy S23 FE on Android 16: ninety minutes of perfect one-minute segments, then

```
19585798 camera device disconnected
19585809 back camera: device lost, stopping
```

and the drive was unrecorded from that point on. A dashcam that gives up when another app
borrows the camera is not doing its job, and the old code made it worse: `isRunning` stayed
`true` on the Java side while the native engine was dead, so nothing ever noticed.

**Added**

- **A supervisor thread** that asks the engine, through `nativeStatus()`, whether it is really
  recording — every 2 seconds, for as long as the user still wants recording. If the engine is
  gone it restarts it with backoff (5 s, doubling to 60 s), says so in the notification
  ("Camera unavailable — retrying"), and logs the recovery to `ui.log` and logcat.
- **Stopping is still deliberate.** Pressing Stop, or the thermal guard shutting recording down,
  clears the intent — the supervisor only fights losses the user did not ask for.
- **`both` mode now says where the sound is.** One microphone means one audio track: the rear
  file carries it, the front file is video-only by design. That is now logged
  ("front camera: video only — one microphone, and the rear file carries the sound") and shown
  as a note in the app instead of looking like a broken file.

**Testing**

- CI stops the engine behind the service's back (test hook `com.pavise.dashcam.KILL_ENGINE`,
  which stops the engine without clearing the user's intent) and requires the supervisor to log
  `recording resumed`. Recovery is exercised on every run, not assumed.

## 0.12.0 — a preview that cannot fail to display

Reported again after 0.11.0: "live preview still does not show". This phone accepts the
camera session, delivers frames, and gives the driver a blank rectangle, so the camera-surface
route is not the only route worth having.

**Added**

- **An on-screen preview path.** `SoftPreview` reads the camera's YUV frames from an
  `ImageReader`, turns them into bitmaps and paints them into an `ImageView` at ~5 fps. No
  `SurfaceView` layer, no `SurfaceTexture`, nothing the HAL can decline — and it uses the same
  frame channel this phone has already proven it supports, which is how the engine counts
  frames at all.
- **Automatic fallback.** If the hardware preview measures flat three samples in a row, the app
  switches itself to the on-screen path and keeps a picture on screen without the user doing
  anything.
- **Settings → Live preview: Automatic / On-screen**, with a plain note that On-screen always
  shows but costs more CPU.
- **Diagnostics reports the active path** (`Preview : automatic` or `on-screen (compatibility)`).

**Testing**

- CI forces the on-screen path (`--ez software_preview true`) and asserts the pixels are not
  flat: **variance 1672 (API 30), 2217 (API 36)**, next to the hardware path's 1963 / 3238.
  A fallback that is never exercised is not a fallback.

## 0.11.0 — the live preview actually shows the camera

Reported twice: "previews do not function", then "live preview still does not show". Both
times the engine logged that it was running and my frame counter agreed, and both times the
user was staring at a flat rectangle.

**The cause**

`makePreview()` gave the `SurfaceView` a background of `0xFF15120F` — and that flat colour is
exactly what a screenshot measured while the log said `preview engine started`. A `SurfaceView`
lives in its own window layer; the camera was drawing into a buffer that never reached the
screen, and the view's own background is what the user saw. The "frames delivered" counter was
counting the camera's second output (an `AImageReader`), which proves the camera worked and
says nothing about the screen.

**Fixed**

- **`SurfaceView` → `TextureView`.** Composited inside the normal view hierarchy instead of
  its own layer, so it works inside the scroller and cannot be hidden behind the window. The
  placeholder colour moved to a frame behind it (`TextureView` refuses a background drawable —
  it threw `UnsupportedOperationException` and crashed the app until the wrapper went in).
- **The app now reads its own preview back.** 2 s after the preview starts it renders the view
  to a bitmap and measures the mean and variance of luminance. A flat rectangle has variance
  ~0; a camera image does not. The verdict goes to `logcat`, `ui.log` and Diagnostics, and if
  three samples in a row are flat the main screen says so instead of showing a silent blank
  rectangle.
- **Diagnostics shows `ui.log`**, the Java side of the story, next to the native `pavise.log`.
- **CI fails when the preview variance is ~0**, so a preview that only exists in the log cannot
  pass again. Current readings: **variance 2884 (API 30), 2515 (API 36)** — versus a flat view
  before.

## 0.10.3 — quiet logs, honest messages

The log from a real Galaxy S23 FE (Android 16) showed recording working — three segments,
25.7 MB, `1920x1080`, `tracks: video+audio` — and also three things worth fixing.

**Fixed**

- **"first encoded frame" was logged on every frame.** `saw_frame` is local to each pump call,
  so the "first frame" check fired ~30 times a second, and each line was written *and
  fsynced* to `pavise.log`. That is a file write per frame while recording, and the log
  rotated itself away within a minute — losing the history that makes it useful. It now logs
  once per run, and ordinary lines are buffered (warnings still flush).
- **"configure failed" was a false alarm on Samsung.** Its HAL never reports `onReady` while
  delivering frames perfectly, so every teardown claimed the session had failed to configure.
  A session that has delivered frames is now marked as working, and the warning only appears
  when a session genuinely produced nothing.
- **"encoder dequeue returned -10000" at stop.** `AMEDIA_ERROR_UNKNOWN` is what a stopped codec
  returns; the teardown drain is no longer reported as a problem.
- **1.5 s of dead time on every start.** The engine waited for a ready callback that this HAL
  never sends. The wait is 600 ms now, and the retry loop remains the safety net; the first
  frame arrives about a second sooner.

**Testing**

- The emulator job asserts that "first encoded frame" appears at most a handful of times per
  run, so a per-frame log line cannot come back unnoticed.

## 0.10.2 — a start failure can no longer hide

Reported from a Galaxy S23 FE on Android 16: every permission granted, battery exemption
granted, engine status all zeros and no `pavise.log` at all — which proves `nativeStart()`
was never reached, so the fault was in the Java start path. It was invisible because the
Activity wrapped the service start in `catch (Throwable ignored)`.

**Fixed**

- **Start failures are recorded and shown.** Every refusal is written to
  `start-errors.log` in the app's data directory, displayed on the main screen as
  "Recording could not start — …", and included in Diagnostics.
- **`startForeground` tries camera+microphone, then camera only, then the manifest default**,
  recording which one a device refuses instead of crashing the service.
- **A last-resort recording path.** If no foreground service will start, the Activity starts
  the engine in-process, so the camera still records; the UI says the recording ends if you
  leave the app. A working recorder beats a silent failure.
- **`DashcamService.onStartCommand` is wrapped**, so a platform refusal can no longer kill the
  service silently.

**Testing**

- The emulator job now runs a matrix of **API 30 and API 36** — 36 is what current Samsung
  phones run, and it is where the foreground-service camera/microphone rules bite. Testing
  only on API 30 is how a phone-only failure stayed invisible. API 36 passes: 3 segments,
  `video+audio`, 4 preview engines, no start failures recorded.
- The job prints `start-errors.log` from the device, so this class of failure shows up in CI
  rather than only on a phone.
- The clip content check now copies through `/data/local/tmp`, since `adb pull` cannot read
  app-private storage.

## 0.10.1 — the live preview actually shows the camera

Found by looking at a screenshot instead of trusting a log line: the app said the preview
engine had started, and the rectangle was a flat fill of the background colour.

**Fixed**

- **The preview now has a real second output.** A capture session whose only output is a
  SurfaceView does not configure on every HAL — the emulator closes it before it is ready —
  and the user gets a black rectangle with nothing in any log. The preview engine adds a
  small YUV `AImageReader`, drops its frames on arrival, and logs
  `preview: N frames delivered` every five seconds. That counter is the only honest way to
  say the preview is alive; it reads 150+ after a few seconds.
- **Configure failures are visible.** A session that closes before it is ever ready now logs
  `configure failed` instead of looking like a healthy session producing no frames, and a
  rejected preview target is reported rather than silently dropped.
- **The preview surface is aligned to a supported size** (`ANativeWindow_setBuffersGeometry`
  after asking the camera what it advertises).
- **Regression, fixed: recording produced no segments.** `stats.frames` was incremented
  inside the write path, so the frame probe — which runs with segment writing disabled —
  always saw zero frames. It then declared working pipelines dead, tore them down and spent
  32 s retrying sizes and templates. Frames are now counted on arrival, and the first
  candidate is accepted in about a second (`frames flowing at 1280x720 with TEMPLATE_RECORD`).
- **The microphone is opened with a fallback chain**: CAMCORDER with a deep buffer, then
  CAMCORDER alone, then VOICE_RECOGNITION, logging the AAudio error for each failure. A
  device that refuses one setting no longer records silent video.

**Testing**

- The emulator job now asserts the audio track (from the muxer's own track count), reports
  preview frames, and pulls the newest clip with `adb root` to print its streams and frame
  brightness — so a black recording cannot pass as a success.

## 0.10.0 — the app explains itself

Everything here came from using it on a phone, which is the only place some of these
failures appear.

**Fixed**

- **Changing the launcher icon no longer renames the app.** The three icon aliases each
  carried their own label (`Pavise`, `Pavise Line`, `Pavise Line Dark`), so picking an icon
  changed the name on the home screen. All three use the app name now.
- **Recording could fail entirely on a real phone.** `createCaptureSession` is asynchronous,
  and the code called `setRepeatingRequest` immediately afterwards. The emulator's HAL
  accepts that; a real one rejects it with INVALID_OPERATION, so nothing was recorded. The
  engine now waits for `onReady` and retries.
- **Stream sizes are checked against the camera first.** The engine reads
  `ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS` and picks the closest supported size,
  falling back to 720p then VGA. Demanding 1920x1080 from a HAL that does not advertise it
  fails at configure time and records nothing.
- **Sound on Android 14.** A foreground service that does not declare the microphone type
  has its microphone silenced, and this one declared only `camera`. It now asks for
  `camera|microphone` when sound is on and the permission exists, falls back to video-only
  if the platform refuses, and says so in the status line instead of recording silence.
- **Preview.** It no longer opens a camera before its view exists (that failure then sat
  behind the four-second throttle, leaving two black rectangles), and the requested stream
  size now matches the SurfaceView's buffers.
- Camera and session errors are logged with their codes and names rather than swallowed.

**Added**

- **Recordings browser** — every clip with its date, camera, size and duration; play in the
  app, share, or delete. Protected clips are badged. Served through the existing provider,
  so it needs no storage permission.
- **First-run setup** — camera, microphone and notification permissions shown with their
  real state on the main screen, one tap to fix, and a route to app settings when a
  permission was denied for good.
- **The battery exemption is requested on first launch**, with an explanation, instead of
  being buried in Settings.
- **Diagnostics** — permissions, battery state, quality profile, storage, engine status and
  the native log, shareable in one tap. The engine now mirrors its log to `pavise.log` in
  the recording folder, so "it doesn't work" is answerable without a cable.
- **Save the last 5 minutes** on the main screen; the snapshot function was only reachable
  from Settings.

**Changed**

- "Lock the current clip" is now **"Protect the current video"**, with a sentence explaining
  what it does: the loop deletes old footage, protecting keeps the video being recorded.

## 0.9.5 — the first segment carries sound

- **Fixed: every segment was written video-only.** The 8 s frame probe introduced in 0.9.3
  opened a segment on the first encoded frame — about half a second *before* the microphone
  had even opened — and `MediaMuxer` fixes its track list at `start()`. Since the track list is
  per-muxer, every later segment inherited it: silent recordings. The probe now counts frames
  without opening files; segments are created only by the recording loop, after the AAC format
  is primed.
- The emulator smoke test now **fails if a segment has no audio track** (unless the device
  reported no microphone), because this class of bug is invisible in a file count.

## 0.9.4 — sound in every segment

- **Fixed: segments could be written video-only.** `MediaMuxer` fixes its track list at
  `start()`, and the audio track is only added when the AAC encoder reports its output
  format. Reordering the capture loop in 0.9.3 (mic drained once per encoded frame instead of
  on the same 5 ms loop) turned a race that was normally won into one that was normally lost:
  the first video frame opened the segment before the audio format existed, so that segment —
  and every one after it, since the track list is per-muxer — had no sound.
- The engine now **primes the AAC encoder before the first segment opens** (up to 800 ms,
  discarding the packets it encodes meanwhile) and logs `audio format ready` or an explicit
  warning. Segments log their track count (`tracks: video+audio`) and the emulator smoke test
  reports it, so a silent regression cannot pass unnoticed again.

## 0.9.3 — leave the CPU alone

Measured with the new `scripts/power-probe.sh` + `power.yml` workflow (60 s of recording on an
Android 11 emulator, sampling `/proc/<pid>/stat` and per-thread context switches):

| | CPU (% of one core) | Context switches/s |
|---|---|---|
| 0.9.2 | 25.5 % | 2600 |
| 0.9.3 | 25.0 % | 1732 |

- **The recorder no longer spins.** The capture loop polled the looper every 5 ms and dequeued
  encoder output with a zero timeout, waking each camera thread ~200 times a second to find
  nothing — ~400 wakeups/s with both cameras. The dequeue now blocks up to 30 ms, which is
  where the thread sleeps; wakeups dropped by a third. CPU did not move on the emulator
  because its software H.264 encoder dominates there, so the win is expected on a phone's idle
  states rather than in this column.
- **Audio rides the video clock.** The mic is drained once per encoded frame instead of on the
  tight loop, into a 4096-frame (93 ms) buffer so that cadence cannot overrun it. Timestamps
  still come from the sample counter, so A/V sync is unchanged.
- **Idle preview polls every 50 ms** (was 10 ms) and, as before, only while the Activity is
  visible.
- **New Power and quality setting: Efficient / Balanced / Maximum** (720p24 @ 6 Mbit/s,
  1080p30 @ 16 Mbit/s, 1080p30 @ 24 Mbit/s). The encoder is the dominant consumer and it
  scales with pixels per second. Settings now says plainly that both cameras roughly double
  the draw. Honest caveat: the emulator pins the encoder at 720p regardless of the request, so
  this lever could not be measured here.
- Preview viewfinder renders at 720p instead of 1080p — smaller buffers, less GPU work while
  the app is merely being looked at.

## 0.9.2 — opening the app no longer kills the app

- **Fixed: `IconSwitcher.heal()` restarted the process on every launch.** It treated
  `COMPONENT_ENABLED_STATE_DEFAULT` as "the icon is wrong", so each start called
  `setComponentEnabledSetting()` — which makes ActivityManager kill and relaunch the
  package ("refused to die, but we need to launch", then `SIGKILL`). On a dashcam that is
  the worst possible bug: opening the UI to check on a recording terminated it, and any
  in-flight batch was lost. It now only touches component state when the stored variant is
  genuinely wrong (DISABLED, or a non-default variant still at DEFAULT).
- **Fixed: stopping the preview engine blocked the UI thread.** `nativeStopPreview()` joins
  the capture threads, and it was called directly from the tap handler and from `onPause`;
  a slow camera close there is an input-dispatch timeout. It now runs on a worker thread
  (with a bounded join on the Start path, where the camera has to be free before the
  service opens it).
- Both were found by the emulator smoke test, which is why the harness saves the full
  logcat and the resumed activity: the failure looked like "the tap missed the button"
  until the process-death record was read.

## 0.9.1 — Obtainium updates

- **Install and update through Obtainium.** README carries an Obtainium badge that opens
  the app's Add screen with Pavise pre-filled, and the repo/release layout is what
  Obtainium expects: one APK asset per release, `versionCode` strictly increasing.
- **`.github/workflows/release.yml`** builds and signs releases on tag push. It restores
  the project keystore from repository secrets and **refuses to publish if the APK's
  certificate is not the expected SHA-256**. A release signed with a different key would
  be rejected by Android as an update (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), so failing
  the build is the only safe behaviour.
- **`scripts/bump-version.sh`** keeps `versionName`, `versionCode`, the Cargo version and
  the Settings fallback in step, so an update is never missed for want of a bump.
- Badge art is self-hosted in `branding/` rather than hotlinked, which Obtainium's wiki
  asks for.

## 0.9.0 — first public release

Feature-complete pre-1.0. The camera path has not yet been confirmed on a physical
device, so this stays 0.x (see "Versioning" in the README).

### Added — file safety

- **Impact lock window.** A detected jolt now locks the clip being written *and the
  three finished clips before it*, by renaming them to `*_lock.mp4`. Previously only the
  segment open at the moment of impact was kept, which threw away the footage leading up
  to the event. Locked clips are skipped by ring eviction, by age-based auto-delete and
  by the Storage Access Framework prune pass — that last one used to delete locked clips
  in a user-picked folder, silently undoing the lock.
- **Manual clip lock.** A "Lock the current clip" button on the recording screen.
- **Keep the last N minutes.** One tap moves the newest loop segments into a `Saved/`
  subfolder of the output directory, where ring eviction and age-pruning never look, and
  the recording keeps running. The segments are chosen from the timestamp in the
  filename rather than `lastModified`, so the SAF copy and a filesystem that fudges
  timestamps cannot put the wrong clips in the saved set. Added `nativeSnapshot`,
  `util::file_secs` and `util::snapshot`, the last two host-tested.
- **Crash-safe segments.** Batches are written as `…mp4.part` and renamed only after the
  muxer writes its `moov` atom, so a killed process leaves an obviously incomplete file
  rather than a truncated MP4 that looks playable. Stale `.part` files are swept on the
  next start.
- **Low-storage guard.** Below 220 MB the ring is evicted aggressively; below 40 MB
  recording stops with an on-screen explanation instead of writing into a full disk.
  Surfaced as a warning in the status card and as `low_space` in the engine status.
- **Thermal guard.** Polls `PowerManager.getCurrentThermalStatus()` every 15 s and stops
  recording at SEVERE, whilst the file is still writable. Shown in Settings and in the
  recording status line.

### Added — access control and autonomy

- **PIN lock.** Salted SHA-256, constant-time comparison, 60 s grace window. The camera
  preview does not open behind the PIN prompt, and recording continues while locked.
- **Resume after reboot.** Opt-in. Falls back to a notification when Android blocks a
  background camera foreground-service start.

### Fixed

- **Double microphone in `both` mode.** Each camera thread opened its own AAudio input
  stream, so the second one either failed (surfacing a bogus "microphone unavailable"
  error) or recorded the same sound twice. The rear pipeline now owns the mic.
- **SAF retention window was wrong for any batch length other than 60 s.** The keep
  count ignored the configured segment length.
- **`pruneTree` deleted locked clips** in the SAF folder regardless of the lock.

### Changed

- **The camera pipeline now records on a real Android runtime.** The emulator smoke test
  installs the app, presses Start, and the engine writes and finalises MP4s (1.6 MB per
  60 s batch at 720p; three segments in the CI run). Fixes that got it there:
  - The Activity's scheduled preview-engine start could fire between the Start tap and the
    service coming up; two clients then opened the same camera and the HAL disconnected
    one, after which the recorder polled a dead device and wrote nothing. The service now
    calls `nativeStopPreview()` (which joins its threads) before opening the cameras, and
    the Activity refuses to start a preview while a recording start is in flight.
  - A lost camera is now an error the user sees ("taken over by another app or the
    system"), not silence — the device-state callbacks used to be empty no-ops.
  - The request template is a fallback axis, not a constant: `TEMPLATE_RECORD` first, then
    `TEMPLATE_PREVIEW` at the same size. Preview-only sessions use `TEMPLATE_PREVIEW`,
    which is what they should always have used.
  - After starting the session the engine probes for a frame for eight seconds and falls
    back to the next candidate (size, then template) if none arrives. The last candidate is
    kept running rather than giving up, so a slow start still records. The emulator needs
    this: it advertises 1080p and only streams 720p.
  - Pipeline instrumentation on logcat from native code: engine start (with
    `preview=false`), encoder format ready, first frame, segment open/close with sizes,
    per-code dequeue errors, camera error callbacks, and a 15 s stall warning.
- Versioning reset to a public 0.x series (`versionCode` 8 → 9, so it still upgrades
  over earlier local builds). Everything up to and including the last private build
  (1.7.0) was never published.
- Build script is portable: no absolute `/home/ubuntu` paths, `ABI=` selects
  arm64-v8a / x86_64 / armeabi-v7a, `VERSION=` overrides the manifest version, and
  `SIGN=0` skips signing for CI.
- `check_symbols.py` finds the NDK from the environment and takes a triple, so it works
  for x86_64 as well as arm64.
- Added `scripts/check_jni.py`: every `native` declaration in `NativeBridge.java` must
  have a matching exported JNI symbol.
- Launcher art: the outline variants previously drew six radial ticks inside two rings,
  which reads as a gear at launcher size. They now draw an inscribed hexagon with a
  filled pupil — an aperture. The transparent variant switched to dark strokes, because
  white line art on a transparent background disappears over a light wallpaper. Names:
  Classic / Outline / Outline tile.
- CI: `build.yml` (host tests, signed APK, symbol and JNI checks) and `emulator.yml`
  (records on an Android emulator with a virtual camera scene and asserts that finalised
  MP4s exist).
