# Pavise

Pavise is a background dashcam for Android. It records continuously from the
phone camera, keeps the last part of the drive in a loop, and protects the
clips that matter when something happens. No account, no cloud, no
subscription. Recordings stay on the phone.

Package `com.pavise.dashcam`, minSdk 26, targetSdk 34, arm64-v8a.
Current release: 0.14.1. See [Releases](https://github.com/hitduress67/pavise/releases)
for the latest APK.

The camera, encoder and retention engine are written in Rust (Camera2 NDK,
MediaCodec, MediaMuxer). A small Java shell owns the activity, the foreground
service and the permission flow. There is no Gradle, no CameraX and no Kotlin.

## Features

- Records in the background. Swiping the app out of recents does not stop it.
  After a reboot it can resume recording, or shows a notification to resume.
- Loop buffer. Clips are written in fixed-length batches and the ring keeps
  the last N minutes (1 to 1440, your choice), deleting oldest first.
- Both cameras at once. Front and rear record as two full-resolution files,
  not a picture-in-picture overlay. The rear camera can use the normal or the
  wide lens.
- Impact lock. A jolt from the accelerometer protects the clip being written
  and the three before it. Locked clips are never auto-deleted.
- Keep this clip. One tap protects the clip being recorded.
- Save last N minutes. One tap moves the recent window into a Saved folder
  that the ring buffer cannot touch, while recording keeps going.
- Crash-safe files. Segments are written as `.part` and renamed to `.mp4`
  only once complete, so a killed process leaves an obviously incomplete
  file instead of a truncated video that looks valid.
- Audio. Sound is recorded to AAC and muxed into the video. In dual-camera
  mode the rear file carries the sound.
- Low-storage and thermal guards. Recording slows the ring down when space
  gets low and stops before writing a file no player can open. It also stops
  cleanly if the phone gets too hot.
- PIN lock. Recording continues while the app is locked, and the preview
  does not open behind the PIN prompt.
- Storage choice. App storage (internal or SD card) or any folder picked
  with the system file picker.
- Recordings browser. Every clip with date, camera, size and duration.
  Play in the app, share, or delete. Protected clips carry a badge.
- Lossless export. Batches can be merged into one movie without
  re-encoding.
- Diagnostics. Permissions, storage, engine status and the native log on
  one shareable screen.

## Install

With [Obtainium](https://github.com/ImranR98/Obtainium), which watches
GitHub releases and installs updates in place:

1. Install Obtainium from [F-Droid](https://f-droid.org/packages/dev.imranr.obtainium/)
   or its [GitHub releases](https://github.com/ImranR98/Obtainium/releases).
2. In Pavise, open Settings, then About Pavise, and tap Add Pavise to
   Obtainium. Or add it by hand in Obtainium with
   `https://github.com/hitduress67/pavise`.

Without Obtainium, download the APK from the
[releases page](https://github.com/hitduress67/pavise/releases/latest) and
install it. Pick `arm64-v8a` for any phone made in the last several years.
Android will warn that the app comes from outside the Play Store. That is
expected for a sideloaded app; allow it once for the browser or file manager.

On first launch, Pavise asks for camera, microphone and notification
permission, and once for the battery-optimisation exemption. Without that
exemption, Android can still kill the loop overnight. Declining keeps a
reminder on the main screen; the same switch is in Settings, under
Background.

## Privacy

Recordings stay on the device. There is no analytics, no account, no cloud
upload and no background network. The only network call is Check for
updates, and only when you tap it. See [PRIVACY.md](PRIVACY.md).

## Build from source

No Gradle. Requires Rust with the `aarch64-linux-android` target, Android
SDK build-tools, platform 34 and NDK 27
(`sdkmanager --install "ndk;27.0.12077973"`).

```bash
rustup target add aarch64-linux-android
./build.sh                    # -> dist/Pavise-0.14.1-arm64-v8a.apk
ABI=x86_64 SIGN=0 ./build.sh  # emulator/CI ABI, unsigned
```

`build.sh` runs `cargo`, then `aapt2`, `javac`, `d8`, `zipalign` and
`apksigner`, using the SDK from `ANDROID_SDK_ROOT` or `ANDROID_NDK_HOME`.
Signing uses `release.keystore`; if it is missing, a throwaway key is
generated so the build still completes, which is what CI does.

See [CONTRIBUTING.md](CONTRIBUTING.md) for how to verify a change and how
releases are made.

## Contributing

Pavise is maintained by one person. Bug reports and pull requests are
welcome; start with [CONTRIBUTING.md](CONTRIBUTING.md) and the
[issue tracker](https://github.com/hitduress67/pavise/issues).

## Licence

GPL-3.0. See [LICENSE](LICENSE).

Thanks to Alibi and FadCam, whose work on background recording came first
and informed this project.
