<p align="center">
  <img src="branding/pavise-512.png" width="128" alt="Pavise logo — a rust-red shield">
</p>

<h1 align="center">Pavise</h1>

<p align="center">
  <b>A background video recorder and dashcam for Android.</b><br>
  It records while you drive — even with the screen off or another app open —
  and keeps the last stretch of your journey, so you always have the minutes that matter.
</p>

<p align="center">
  <a href="https://github.com/hitduress67/pavise/releases/latest">Download the latest release</a>
  ·
  <a href="#get-pavise">Get Pavise</a>
  ·
  <a href="#what-it-does">What it does</a>
  ·
  <a href="#privacy">Privacy</a>
  ·
  <a href="#screenshots">Screenshots</a>
</p>

---

## Why Pavise

A dashcam you already own: your phone. Mount it, tap **Start recording**, and
forget about it. Pavise keeps recording in the background while you navigate,
take a call, or lock the screen. It holds on to the last part of your drive
and quietly deletes the oldest footage as new footage comes in — so the phone
never fills up, and the clip you need is still there when you need it.

If something happens — a bump, a near miss, a moment worth keeping — the clip
is protected before you even reach for the phone.

Pavise is also a **background video recorder** for anything else: a bike ride,
a walk, a job site. Any time you want video running without staring at a
screen, start it and put the phone away.

**No account. No cloud. No subscription. No ads.** Your videos stay on your
phone, and Pavise never sends them anywhere.

## Get Pavise

**Google Play — coming soon.** The Play version is in preparation. It
installs from the Play Store as `com.pavise.dashcam.play` and updates
through Play — it has no in-app update check and no Obtainium support. It
is the same recorder; the only differences are the ones Play requires: the
battery-exemption step opens the system settings list instead of asking
directly, and there is no sideloaded-APK install path. The Play and GitHub
versions are separate apps, so switching between them means uninstalling
one and installing the other.

**Today, from GitHub:**

1. Download the APK from the
   [latest release](https://github.com/hitduress67/pavise/releases/latest).
   Pick `arm64-v8a` — that is any phone made in the last several years.
2. Tap the downloaded file to install it. Android will warn that the app
   comes from outside the Play Store. That is expected for an app installed
   this way — allow it once for your browser or file manager.
3. On first launch, Pavise asks for camera, microphone and notification
   permission, and once for a battery-optimisation exemption. Without that
   exemption Android can still stop the recording in the background, so it
   is worth allowing. If you decline, a reminder stays on the main screen.

**Keep it updated with [Obtainium](https://github.com/ImranR98/Obtainium)**
(a small, free app that watches GitHub releases and installs updates for you):

1. Install Obtainium from
   [F-Droid](https://f-droid.org/packages/dev.imranr.obtainium/) or its
   [GitHub releases](https://github.com/ImranR98/Obtainium/releases).
2. In Pavise, open Settings, then About Pavise, and tap **Add Pavise to
   Obtainium**. Or add it by hand in Obtainium with
   `https://github.com/hitduress67/pavise`.

## What it does

**Records in the background.** Swiping the app out of recents does not stop
it. It keeps going with the screen off, and after a reboot it shows a
notification to resume recording — Android will not let a rebooted phone
start a camera foreground service on its own.

**Keeps the last N minutes.** Your drive is saved as short clips in a loop —
15 minutes by default, up to a full day if you want. The oldest clips are
deleted automatically as new ones arrive.

**Front and rear cameras at once.** Both record as two full-resolution
videos, not a picture-in-picture overlay. The rear camera can use the normal
or the wide lens.

**Locks the clip when something happens.** A jolt from the phone's motion
sensor protects the clip being recorded and the three before it. Locked clips
are never auto-deleted.

**Keep this clip, save the last 5 minutes.** One tap protects the clip being
recorded. Another tap moves the last 5 minutes into a Saved folder the loop
can never touch — while recording keeps going.

**Date and time on the video.** Every recording is stamped with the date and
time it was taken, burned into the picture.

**Speed and location on the video, if you want them.** In the GitHub version
you can turn on the GPS stamp in Settings: your speed and coordinates are
burned into the video next to the time, using GPS only while recording. The
Play Store version never asks for location.

**Sound included.** Audio is recorded with the video. In dual-camera mode
you can also turn on dual audio in Settings, so the front video gets its own
sound track too.

**If the phone dies, the clip survives.** Recordings are written safely, so
a crash or a flat battery leaves a recoverable file instead of a lost one —
and Pavise recovers it for you next time it starts.

**Start it in a second.** A Quick Settings tile and home-screen shortcuts
start and stop recording without opening the app.

**Your recordings, in one place.** Every clip with its date, camera, size
and duration. Play it in the app, share it, save a copy to the gallery,
rename it, or move it to the Trash — deleted clips stay restorable for 30
days. Protected clips carry a badge. Whole drives can be merged into a
single movie without re-encoding.

**PIN lock.** Recording continues while the app is locked, and the preview
stays hidden behind the PIN.

**Your storage, your choice.** Internal storage, SD card, or any folder you
pick. Pavise slows down when space gets low and stops cleanly if the phone
gets too hot, instead of writing a file no player can open.

## Screenshots

<p float="left">
  <img src="docs/screenshots/main-screen.png" width="280" alt="Pavise main screen — Start recording, keep this clip, save the last 5 minutes">
  <img src="docs/screenshots/recordings.png" width="280" alt="Recordings screen — your clips with date, camera, size and duration">
</p>

The main screen, and your recordings. (The camera view in the first shot
shows a test pattern because it was taken on an emulator — on your phone it
shows the road.)

## Privacy

Recordings stay on the device. There is no analytics, no account, no cloud
upload and no background network. The only network call in the GitHub build
is **Check for updates**, and only when you tap it. The Play build makes no
network calls at all. See [PRIVACY.md](PRIVACY.md).

## For developers

Pavise is maintained by one person. Bug reports and pull requests are
welcome — start with [CONTRIBUTING.md](CONTRIBUTING.md) and the
[issue tracker](https://github.com/hitduress67/pavise/issues).

The camera, encoder and retention engine are written in Rust (Camera2 NDK,
MediaCodec, MediaMuxer). A small Java shell owns the activity, the
foreground service and the permission flow. There is no Gradle, no CameraX
and no Kotlin. Package `com.pavise.dashcam` (GitHub),
`com.pavise.dashcam.play` (Google Play), minSdk 26, targetSdk 36,
arm64-v8a. Current release: 0.15.4.

Build from source (needs Rust with the `aarch64-linux-android` target,
Android SDK build-tools 35+, platform 36 and NDK r28+
(`sdkmanager --install "ndk;28.2.13676358" "platforms;android-36" "build-tools;36.0.0"`)):

```bash
rustup target add aarch64-linux-android
./build.sh                    # -> dist/Pavise-0.15.4-github-arm64-v8a.apk
ABI=x86_64 SIGN=0 ./build.sh  # emulator/CI ABI, unsigned
FLAVOUR=play SIGN=0 ./build.sh  # Play flavour (package com.pavise.dashcam.play), unsigned
```

`build.sh` runs `cargo`, then `aapt2`, `javac`, `d8`, `zipalign` and
`apksigner`, using the SDK from `ANDROID_SDK_ROOT` or `ANDROID_NDK_HOME`.
Signing uses `release.keystore`; if it is missing, a throwaway key is
generated so the build still completes, which is what CI does. The Play
flavour never uses that keystore: it needs `PLAY_KEYSTORE` (the Play upload
key) or `SIGN=0`.

See [CONTRIBUTING.md](CONTRIBUTING.md) for how to verify a change and how
releases are made.

## Licence

GPL-3.0. See [LICENSE](LICENSE).

Thanks to Alibi and FadCam, whose work on background recording came first
and informed this project.