# AGENTS.md — working on Pavise

This file is the briefing for anyone — human or AI agent — asked to change Pavise. It is written
to be read cold. Follow it or the app will regress in ways that are hard to see from a desk.

## What Pavise is

Pavise is an Android dashcam. It records continuously from the phone's camera into one-minute MP4
segments on a ring buffer, keeps the last N minutes (15 by default) and deletes everything older.
When something happens the driver keeps the footage — either the clip being written ("Keep this
clip") or the whole recent window ("Save last 5 min") — and those files are never auto-deleted.

It is aimed at people who want a dashcam without a subscription, an account, or a cloud: a
phone in a mount, a folder of files, and nothing leaving the device. Distributed as an APK on
GitHub releases, updated in place through Obtainium, GPL-3.0.

- Repository: `https://github.com/hitduress67/pavise`
- Package: `com.pavise.dashcam`, current release **0.14.1** (versionCode 23)
- Signing certificate (never changes): SHA-256 `4e51d9bec90065bc27c952318795f58f67f438ddd2b0f15bc7993845924416ca`
- ~690 KB APK, no AndroidX, no third-party runtime dependencies

## What it is built out of

Java for everything Android-facing, Rust for the media pipeline, joined by JNI.

| Path | Responsibility |
| --- | --- |
| `core/src/rec.rs` | The engine: Camera2 NDK + MediaCodec H.264/AAC + MediaMuxer, one thread per camera, segment rolling, retention, preview engine, `nativeStatus` JSON |
| `core/src/cams.rs` | Camera enumeration, capability parsing (`ACAMERA_SCALER_STREAM_CONFIGS`), supported-size selection |
| `core/src/export.rs` | Remuxing batches into one MP4 without re-encoding (snapshots) |
| `core/src/log.rs` | Native log → `pavise.log` on the device (256 KB cap, buffered writes, warnings flush) |
| `core/src/lib.rs` | JNI entry points; `check_jni.py` verifies every Java native has an export |
| `DashcamService.java` | Foreground service, engine lifecycle, **supervisor that recovers a dead engine**, thermal guard, storage migration |
| `MainActivity.java` | Main screen: preview (TextureView + on-screen fallback), state, one primary control, tiles, recent clips |
| `RecordingsActivity.java` / `PlayerActivity.java` / `RecordingProvider.java` | Browse (with thumbnails), play, share, delete; no storage permissions via a content provider |
| `SettingsActivity.java` | Recording, storage, background/battery, security (app lock), icons, preview mode, about, updates, diagnostics |
| `AboutActivity.java` | Version, repository, install/update instructions, licence |
| `SoftPreview.java` / `Thumbs.java` | YUV→bitmap preview for devices whose camera surface shows nothing; clip thumbnails |
| `StartFailure.java` / `PaviseLog.java` | Why a start failed, and what the Java side saw — both surfaced in Diagnostics |
| `build.sh` | The whole build. There is no Gradle. |
| `scripts/emulator-smoke.sh` | The real test: boots an emulator, records, measures the pixels, kills the engine, checks recovery |

## Non-negotiables

1. **No Gradle.** The build is `./build.sh` (javac + d8 + aapt2 + cargo NDK). Do not add Gradle,
   AGP, or a plugin system. It exists so the app builds from a shell with no daemon.
2. **No dependency creep.** No AndroidX, no Kotlin, no image/network libraries. Plain framework
   views, `HttpURLConnection`, `org.json`. The APK is under a megabyte and stays that way.
3. **The signing key never changes.** A new key breaks in-place updates for every user. Releases
   are signed by `build.sh` with the existing keystore; CI refuses a mismatched certificate.
4. **No background network.** The only network call is the update check, and only when the user
   taps it. A dashcam that phones home is a dashcam nobody should install.
5. **Nothing leaves the device.** No analytics, no crash reporting, no uploads.

## The evidence rule (the most important thing in this file)

**A change is not done because the code looks right, or because a counter says the feature ran.**
This project has shipped three "fixed" claims that were false, all for the same reason: a
measurement that proved something adjacent to what the user experienced.

- *Recording "fixed"*: the log said `engine started`; no keyframe ever reached the muxer.
- *Preview "fixed"*: the frame counter went up — it was counting the camera's second output, not
  the screen. The user was looking at the view's own background colour the whole time.
- *Preview "fixed" again*: a `SurfaceView` was drawing into a window layer that never reached the
  display, which is why `preview pixels: variance ≈ 0` is now measured by reading the view back.

So: measure the thing the user sees or hears.

- Pixels: the app renders its preview to a bitmap and reports mean/variance (`preview pixels:`
  in `ui.log` and logcat). A flat rectangle is variance ≈ 0; a camera image is thousands.
- Files: pull the clip out of the app and inspect it (`ffprobe` streams, `signalstats` YAVG).
- State: assert on a named log line that only that code path writes, not on a boolean.

If you cannot measure it, say so plainly. "Unverified" is an acceptable answer; a false "fixed" is
not.

## Build and verify

```bash
./build.sh                                   # arm64 release APK into dist/
ABI=x86_64 SIGN=0 ./build.sh                 # x86_64, unsigned (emulator)
(cd core && cargo test --release)            # 10 unit tests
python3 scripts/check_jni.py                 # every Java native has a JNI export
python3 check_symbols.py                     # exported symbols present in the APK
./scripts/bump-version.sh patch|minor        # versionName + versionCode together
```

CI (`.github/workflows/`):

- `build.yml` — arm64 + x86_64 builds, unit tests, JNI check.
- `emulator.yml` — **the real gate**, matrix **API 30 and API 36**. Boots an emulator, records,
  asserts: engine started, a segment was finalised, the segment carries `video+audio`, the clip
  has picture (`YAVG`), the preview view is not flat, the on-screen preview path is not flat, the
  recordings list has thumbnails and Delete/Play, the About screen opens, and the supervisor
  restarts an engine that is killed behind the service's back. Superseded runs are cancelled.
- `power.yml` — manual dispatch: CPU ticks and context switches before/after a change.
- `release.yml` — on a `v*` tag: build, verify the certificate, publish the APK.

Test hooks that exist only for automation (documented in code where they live):

- `adb shell am start -n com.pavise.dashcam/.MainActivity --ez software_preview true` — force the
  on-screen preview path.
- `--ez autostart true` — press Start through the same code path as the button.
- `touch <files>/kill-engine` (as root) — stop the engine while leaving the user's intent intact,
  so recovery can be tested. `adb shell` cannot start a foreground service on modern Android, so
  this is a file sentinel rather than an intent.

## State of the app (verified, 0.14.1)

Working and covered by CI: loop recording with retention; segment rolling at one file a minute
(measured on hardware: 88 files, 10.16 GB, 60.0 s cadence, ~15 Mbps at 1080p30); audio muxed into
the rear file; protect/save; dual-camera recording; supervisor recovery after `camera device
disconnected`; thumbnails; delete single/all; player; app lock; icons; profiles
efficient/balanced/maximum; battery exemption prompt; diagnostics with both logs; About and
update check; Obtainium deep-link add.

Known limitations, stated rather than hidden:

- **`both` mode records sound in the rear file only.** One microphone, one audio track; the front
  file is video-only by design and says so in the log and the UI.
- **The live preview has never been confirmed by the reporter** on their Galaxy S23 FE
  (Android 16, One UI) even though the app's own measurement says the view holds a real image
  (variance 2500+). The on-screen fallback path (Settings → Live preview → On-screen) exists for
  exactly this case. If it is still blank there, the next step is to ask what `ui.log` says, not
  to guess.
- **The preview stream is configured at the view's pixel size** (e.g. 478×371) rather than a
  camera-advertised size. Samsung accepts it; a stricter HAL may not. Untouched because it is
  currently the only confirmed-working path on that phone.
- **No burned-in timestamp** on the video. Filenames carry the time, the frame does not.
- **No GPS/speed, no night mode, no parking mode, no clip export to the gallery.**

## Roadmap

Ordered by what would hurt a user most if it stayed missing. Each item should ship with a check
in `emulator-smoke.sh` or a measurement in its PR description.

**Now — reliability of what exists**

1. **Preview on real hardware, closed out.** Ask for `ui.log`; decide between the hardware path,
   the on-screen path, and quantising the preview stream to an advertised size. Add a device
   report to the app (one button that writes the diagnostics to a share sheet) so this stops
   depending on copy-paste.
2. **Dual audio, or a decision not to.** Feed one AAudio capture stream into two AAC encoders so
   both files carry sound in `both` mode. Costs CPU and needs a measured before/after; if the
   cost is unacceptable, keep the current behaviour and stop calling it a gap.
3. **Crash-safe recovery of the in-flight `.part` file.** If the process dies mid-segment, the
   partial MP4 should be finalised on next start rather than discarded.
4. **Storage pressure behaviour.** Prove what happens at low space: oldest unprotected files go
   first, recording continues, the UI says so. Currently asserted only in passing.

**Next — the things a driver actually wants**

5. **Optional burned-in timestamp and speed.** Timestamp is cheap (draw the overlay into the
   encoder surface via a second GL pass or a bitmap overlay in `MediaCodec` input). Speed needs
   `ACCESS_FINE_LOCATION`, a new permission prompt, and a battery cost — treat as its own
   release.
6. **Motion-triggered protection.** The impact monitor (g-sensor) exists; wire it so a significant
   event protects the clip being written and the one before it.
7. **Parking mode.** Low frame rate or motion-only capture when the phone is stationary and
   charging, with the screen off, plus an honest battery measurement.
8. **Clip export.** Save a copy into `Movies/Pavise` visible to other apps and gallery, through
   `MediaStore` (no storage permission on API 29+).

**Later — bigger bets, only with measurements**

9. **Night/low-light tuning per profile** (exposure and ISO hints through `ACaptureRequest`).
10. **A downloadable UI report for support** — the Diagnostics text as a share intent, so a user
    can send one file instead of copying a wall of text.
11. **Device matrix**: run the emulator matrix on more API levels and, if hardware ever becomes
    available, a real-device farm. Today one Samsung behaves differently from every emulator,
    and that asymmetry is the main source of false confidence.

## How to change things without breaking them

- **The engine is load-bearing.** `rec.rs` failures are silent by nature: no frames, no files, no
  error. After any engine change run the emulator job on both API levels and read the assertions,
  not just the exit code.
- **Never abandon a pipeline quietly.** Every early exit logs a human-readable reason with the
  constant name, and sets `error` in `nativeStatus`.
- **`MediaMuxer` fixes its track list at `start()`.** A segment opened before the audio format is
  known is video-only for its whole life. That is why the AAC encoder is primed first.
- **Some HALs never report `onReady`.** Treat "frames observed" as configured; the retry loop
  around `setRepeatingRequest` is the safety net, and `mark_proved()` records the truth.
- **Do not spin.** The encode dequeue blocks; the preview poll is 50 ms. Battery work is measured
  with CPU ticks and context switches, and reported as what it is — the emulator's software
  encoder hides the real win.
- **Kill the app's preview before starting the engine.** Two camera clients make the HAL
  disconnect one of them, and the loser records silence.
- Keep user-facing wording in plain language. "Protect" beats "lock"; a card explains itself in
  one sentence or it does not ship.

## Communicating about it

Report what was run and what it returned. Numbers, file names, log lines, screenshots. When
something is unverified, say so in the same breath as the claim. The user reads the artifacts and
has been misled by optimistic summaries before; that is the failure mode to avoid.
