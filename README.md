# Pavise

**A background dashcam for Android whose camera, encoder and retention engine are
written in Rust.** No Gradle, no CameraX, no Kotlin: a Rust `cdylib` talks to the
Platform's Camera2 NDK, MediaCodec and MediaMuxer directly, and a small Java shell
owns only the Activity, the foreground service and the permission flow.

*A pavise is the shield a crossbowman planted in front of himself. That is what this
app is for: a record of what happened, kept where the loop cannot overwrite it.*

```
com.pavise.dashcam · v0.9.0 · minSdk 26 · targetSdk 34 · arm64-v8a · GPL-3.0
```

[<img src="branding/badge_obtainium.png" alt="Get it on Obtainium" height="48">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22com.pavise.dashcam%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fhitduress67%2Fpavise%22%2C%22author%22%3A%22hitduress67%22%2C%22name%22%3A%22Pavise%22%7D)

![Icon sheet](branding/icon-sheet.png)

## What it does

| Feature | How |
|---|---|
| **Records in the background** | A `foregroundServiceType="camera"` service plus a partial wake lock. Swiping the app out of recents does not stop it (`stopWithTask="false"`, `START_STICKY`). |
| **Loop buffer** | Fixed-length MP4 batches (5 s – 15 min) written continuously; the ring keeps the last *N* minutes (1 – 1440, your choice) and deletes oldest-first. |
| **Both cameras at once** | `back` / `front` / `both`. In `both` mode the two cameras run as independent pipelines on separate threads, each with its own encoder and muxer, producing two full-resolution files — `…_back.mp4` and `…_front.mp4`. Not a picture-in-picture overlay: neither angle is downscaled, neither covers the other, and a corrupt file only costs one of the two. |
| **Normal or wide lens** | The rear camera is chosen by metadata, not by name: `normal` = the sensor with the largest pixel array (the main sensor), `wide` = the smallest focal length (the ultra-wide). Works on Samsung, Pixel and other multi-sensor phones without per-device tables. |
| **Audio** | AAudio `CAMCORDER` input preset (no AGC, no denoise — it should hear what you heard) encoded to AAC-LC and muxed as a second track. One mic per device: in `both` mode the rear file carries the sound. |
| **Impact lock** | Accelerometer watchdog at three sensitivities. A jolt locks the clip being written **and the three before it** — the footage that led up to the event is the footage you need — and locked clips are invisible to the ring buffer and to auto-delete. |
| **Manual protect** | One tap keeps the video being recorded — for the times the phone saw something the accelerometer did not. The button says what it does rather than "lock the clip", because a ring buffer is not obvious. |
| **Keep the last N minutes** | One tap moves the last *N* minutes of the loop into a `Saved/` folder that neither the ring buffer nor auto-delete can reach, and the recording keeps rolling. The Alibi move: evidence in hand without stopping the dashcam. |
| **Crash-safe files** | Segments are written as `…mp4.part` and renamed to `.mp4` only once the muxer has written its `moov` atom. A process kill leaves an obviously incomplete `.part` file instead of a truncated MP4 that looks valid, and stale `.part` files are swept on the next start. |
| **Low-storage guard** | Below 220 MB free the ring is evicted aggressively; below 40 MB recording stops with an explanation instead of writing a file no player can open. |
| **Thermal guard** | Reads `PowerManager.getCurrentThermalStatus()` every 15 s. At SEVERE it stops recording while the clip is still writable — two 1080p encoders is the heaviest sustained load a phone takes. |
| **PIN lock** | Salted SHA-256 PIN, constant-time compare, 60 s grace window. Recording continues while the app is locked; the camera preview does not open behind the prompt. |
| **Save anywhere** | App storage (internal or SD card, no permission) or any folder via the Storage Access Framework picker, with the retention window mirrored into that folder. A failed copy keeps the staged file — a recording is never lost to a storage error. |
| **Watch, share, export** | In-app playback and share through a restricted `ContentProvider` (no androidx needed), and a lossless merge of all batches into one movie via `AMediaExtractor` + `AMediaMuxer` — no re-encode. |
| **Resume after reboot** | Optional. If Android refuses the background camera start, the app posts a notification instead of failing silently. |
| **Recordings browser** | Every clip with its date, camera, size and duration. Tap to play in the app, share, or delete; protected clips carry a badge. Files go through the same restricted provider as sharing, so no storage permission is involved. |
| **First-run setup** | Camera, microphone and notification permissions are listed on the main screen with their real state and a one-tap fix, plus a route into app settings when a permission was denied for good. The battery-optimisation exemption is requested on first launch, with the reason. |
| **Diagnostics** | Permissions, battery exemption, quality profile, storage, engine status and the native log in one shareable screen. The engine mirrors its log to `pavise.log` in the recording folder, so a failure on someone else's phone can be diagnosed without a cable. |

## Install

**With [Obtainium](https://github.com/ImranR98/Obtainium) — and with updates.** Obtainium is a
small free app store that watches GitHub releases; it is how Pavise updates itself without the
Play Store.

1. Install Obtainium — from [F-Droid](https://f-droid.org/packages/dev.imranr.obtainium/) or from
   [its GitHub releases](https://github.com/ImranR98/Obtainium/releases).
2. In Pavise, open **Settings → About Pavise** and tap **Add Pavise to Obtainium**. That hands
   Obtainium a `obtainium://app/…` link containing the repository address; it shows its own
   confirmation and adds the app in one tap. If you would rather do it by hand: Obtainium →
   *Add App* → paste `https://github.com/hitduress67/pavise`.

From then on Obtainium compares each release's `versionCode` with what is installed and installs
new versions in place, picking the APK that matches your phone's ABI. Pavise can also check on
demand: **Settings → Check for updates**, which asks the GitHub releases API and offers the
matching APK.

That works because the signing key never changes: every release is signed with the same
certificate (SHA-256 `4e51d9be…4416ca`, checked automatically by
`.github/workflows/release.yml` before publishing). A release signed with a different key
would be rejected by Android as an update — the workflow fails rather than ship it.

**No Obtainium?** Download the APK from the [releases page](https://github.com/hitduress67/pavise/releases/latest)
and install it. Pick `arm64-v8a` for any phone made in the last several years. Android will warn
that the app comes from outside the Play Store — that is expected for a sideloaded app, and you
only have to allow it for your browser or file manager once. The cost is that you have to repeat
the download for each new version.

```bash
adb install -r Pavise-0.14.0-arm64-v8a.apk     # from Releases
```

Android will ask for camera, microphone and notification permission on first launch. Pavise
then asks once for the battery-optimisation exemption, with the reason: a wake lock keeps the
CPU awake but does not defeat Doze, so without that exemption a Samsung or Pixel can still kill
the loop overnight. Decline it and the main screen keeps a reminder; Settings → Background has
the same switch.

## Release process

```bash
./scripts/bump-version.sh patch    # versionName 0.9.0 -> 0.9.1, versionCode +1
git commit -am "Release 0.9.1" && git tag -a v0.9.1 -m "Pavise 0.9.1"
git push origin main --follow-tags
```

The tag triggers `release.yml`, which builds for arm64, signs with the project key from
repository secrets, refuses to publish if the certificate is not the expected one, and
attaches the APK to the release. `versionCode` must strictly increase for Obtainium to
see an update.

## Build

No Gradle. Requires Rust with the `aarch64-linux-android` target, Android SDK
build-tools, platform 34 and NDK 27 (`sdkmanager --install "ndk;27.0.12077973"`).

```bash
rustup target add aarch64-linux-android
./build.sh                    # -> dist/Pavise-0.9.0-arm64-v8a.apk
ABI=x86_64 SIGN=0 ./build.sh  # emulator/CI ABI, unsigned
```

`build.sh` runs `cargo` → `aapt2` → `javac` → `d8` → `zipalign` → `apksigner`, using
whatever SDK the environment points at (`ANDROID_SDK_ROOT` / `ANDROID_NDK_HOME`).
Signing uses `release.keystore`; if it is missing a throwaway key is generated so the
build still completes, which is what CI does.

## Verify

Everything below runs without a phone except the last item.

```bash
cd core && cargo test --release     # 10 host tests: timestamps, ring eviction, locking, .part sweep, snapshot
python3 check_symbols.py            # every UND symbol resolves against NEEDED libs
python3 scripts/check_jni.py        # every Java native has a JNI export
```

`check_symbols.py` catches the failure mode that a compile cannot: Rust links shared
libraries lazily, so an `.so` that calls `ACameraManager_*` without linking
`libcamera2ndk` builds cleanly and dies at `System.loadLibrary` on the device.

CI runs three jobs: the host tests + signed APK (`build.yml`), and a **runtime smoke
test** on an Android 11 emulator (`emulator.yml`) that installs the app, presses the real
Start button through `adb input tap`, records for ~110 s and fails unless the engine's own
logcat reports finalised segments. Screenshots, full logcat and the engine log are
uploaded as artifacts on every run, pass or fail.

### Verification status

| Check | State |
|---|---|
| Rust compiles for arm64-v8a and x86_64 | verified |
| Undefined symbols resolve (147/147) | verified |
| JNI exports match the Java natives (12/12) | verified |
| Host unit tests | verified (10/10) |
| Signed APK, v2 + v3, zip-aligned | verified |
| **Camera2 → MediaCodec → MediaMuxer records real files** | **verified on an Android 11 emulator: 3 MP4s finalised (1.6 MB per 60 s batch at 720p)** |
| Segment rotation, `.part` → `.mp4` finalisation, retention sweep | exercised in that same run |
| Two cameras at once on a phone that supports concurrency | **not verified on hardware** |
| Impact lock / keep-last-N-minutes on hardware | **not verified on hardware** |
| Background survival overnight (Doze, OEM killers) | **not verified on hardware** |
| Thermal guard on a real phone | **not verified on hardware** |

The camera pipeline has run for real, but only on an emulator: the virtual camera is not
a phone sensor, concurrency is not exercised, and no hardware encoder or thermal
behaviour is involved. It stays 0.x until a physical device has recorded both cameras
through a full loop.

## Battery

A dashcam records for hours, so the engine is built to leave the CPU alone:

- **The recorder sleeps in the encoder.** `AMediaCodec_dequeueOutputBuffer` blocks for up to
  30 ms waiting for a frame instead of being polled with a zero timeout in a 5 ms loop:
  one design wakes the thread ~30 times a second, the other ~200. Two cameras meant ~400
  wakeups/s around the clock.
- **Audio rides the video clock.** The mic is drained once per encoded frame rather than on
  the tight loop, with a 4096-frame (93 ms) buffer so that cadence cannot overrun it.
  Timestamps come from the sample counter, so A/V sync is unaffected.
- **Idle preview polls every 50 ms**, not every 10, and stops entirely when the Activity is
  not visible — no camera, no GL, no work with the screen off.
- **The UI stops polling when paused.** The 1 Hz status loop is removed in `onPause`.
- **The wake lock is held only while recording** and released on stop, so an idle install
  costs nothing.
- **Power and quality setting.** Efficient (720p / 24 fps / 6 Mbit/s), Balanced
  (1080p / 30 / 16 Mbit/s, default) and Maximum (1080p / 30 / 24 Mbit/s). The encoder is the
  dominant consumer, and it scales with pixels per second — this is the lever that actually
  moves the battery number, and Settings says so when both cameras are on (which roughly
  doubles the draw).

Measured with `scripts/power-probe.sh` — a 60 s recording on an Android 11 emulator, sampling
`/proc/<pid>/stat` and the per-thread context switches:

| Build | CPU (% of one core) | Context switches/s |
|---|---|---|
| 0.9.2 — 5 ms poll, non-blocking dequeue | 25.5 % | 2600 |
| 0.9.3 — blocking dequeue, audio on the frame clock | 25.0 % | 1732 |
| 0.9.3 built with the Efficient profile as default | 26.9 % | 1743 |

What that does and does not show:

- **Wakeups fell by a third** (2600 → 1732 per second). That is the signal that matters on a
  phone: fewer wakeups means the CPU can sit in a deeper idle state between frames.
- **CPU did not move**, and the third row is not an error: this emulator encodes H.264 in
  software *and* pins the encoder at 720p whatever size is requested, so the profile makes no
  measurable difference there and the software encoder swamps everything else. The profile's
  benefit is by construction (fewer pixels and frames per second is less encoder work), not
  measured here.
- Depth of CPU idle and real milliamp draw need a physical phone. Until someone measures it
  with a battery monitor, treat the battery section as "designed for, wakeups verified,
  drain unmeasured".

## Versioning

SemVer, and 0.x is deliberate:

- **0.x** — the app is feature-complete and the file-safety behaviour is in place, but
  the camera path has not been confirmed on hardware. Pre-1.0 means "use it, expect
  rough edges, tell me what breaks".
- **1.0.0** ships when a physical device has recorded both cameras for a full loop, an
  impact lock has survived the ring buffer, and background recording has survived a
  night with the screen off.

`versionCode` increases by 1 per release and never goes backwards — Android refuses to
install an update signed with the same or lower code.

## Architecture

```
app/src/main/java/com/pavise/dashcam/     Java shell
  MainActivity.java      preview, one button, protect, status, setup card
  RecordingsActivity.java clip list: play, share, delete
  PlayerActivity.java    in-app playback
  SettingsActivity.java  every setting, storage picker, file browser, export, diagnostics
  DashcamService.java    foreground service, wake lock, SAF migration, thermal guard
  Setup.java             permissions, first-run battery exemption, what is missing
  AppLock.java           PIN gate (SHA-256, constant-time)
  Storage.java           app volume vs SAF folder
  RecordingProvider.java content:// access for play/share
  ImpactMonitor.java     accelerometer watchdog
  Thermal.java           platform thermal status
  BootReceiver.java      optional resume after reboot
  IconSwitcher.java      three launcher icons, switchable at runtime
  NativeBridge.java      11 JNI entry points

core/src/                                Rust cdylib -> libpavise.so
  lib.rs        JNI surface, engine lifecycle, status JSON
  cams.rs       camera enumeration, focal/pixel metadata, lens choice
  rec.rs        per-camera thread: Camera2 -> MediaCodec -> segmenting muxer
  export.rs     AMediaExtractor + AMediaMuxer concatenation
  util.rs       timestamps, ring sweep, locking, free space (host-tested)
```

### Capture graph

```
ACameraDevice
  -> ACaptureSessionOutput(encoderSurface)   declares the stream to the session
  -> ACameraOutputTarget(encoderSurface)     names the buffer the request writes to
  -> ACaptureRequest_addTarget(target)
  -> AMediaCodec (H.264)  ->  AMediaMuxer (one per batch)
```

The NDK splits the Java API's `addTarget()` into two objects. Creating only
`ACaptureSessionOutput` and skipping `ACameraOutputTarget` makes
`setRepeatingRequest` fail with "no targets" — which is exactly what v1.0 of this
codebase did, and what the error strings now name explicitly.

## Licence

GPL-3.0-or-later. The code is original — a different language and a different pipeline
from [Alibi](https://github.com/Myzel394/Alibi) (Kotlin/CameraX) and
[FadCam](https://github.com/anonfaded/FadCam) (Java/GL compositing) — but both are GPL-3
projects whose behaviour and hard-won edge cases shaped this one, and staying under the
same licence keeps any future code sharing legal.

Prior art worth reading if you are building something similar: Alibi for the
save-the-last-30-minutes model, FadCam for dual-camera concurrency and the
`getConcurrentCameraIds()` caveat, and the Android NDK camera samples for the
session/output/target split.
