# Contributing

Pavise is maintained by one person, in spare time. Bug reports and pull
requests are welcome. This file is the whole process: build, verify,
release, and the rules that do not bend.

## Build

No Gradle. The build is `./build.sh` (`cargo`, then `aapt2`, `javac`, `d8`,
`zipalign`, `apksigner`). Prerequisites are in the README: Rust with the
`aarch64-linux-android` target, Android SDK build-tools, platform 34 and
NDK 27.

```bash
./build.sh                    # arm64 release APK into dist/
ABI=x86_64 SIGN=0 ./build.sh  # x86_64, unsigned (emulator/CI)
```

## Verify

Run the checks before opening a pull request:

```bash
(cd core && cargo test --release)   # host unit tests
python3 check_symbols.py            # every undefined symbol resolves
python3 scripts/check_jni.py        # every Java native has a JNI export
```

CI runs the same checks, plus a runtime smoke test on an Android emulator
that installs the app, records, and asserts that segments were finalised,
the clip has picture and sound, the preview is not a flat rectangle, and
the supervisor restarts an engine killed behind the service. Read the
assertions in `.github/workflows/emulator.yml` and
`scripts/emulator-smoke.sh` before changing engine code.

A fix is verified by something measured, not by a log line that says it
started. For a recording fix, pull the clip out of the app and inspect it
(for example with `ffprobe`). For a preview fix, report the pixel variance
the app measures from the view. For a state fix, point at the named log
line that only that code path writes. If a change cannot be measured,
say so in the pull request. "Unverified" is an acceptable answer; a
claim of "fixed" without a measurement is not.

## Rules

- No Gradle, no AndroidX, no Kotlin, no new runtime dependencies. The APK
  stays small and the build stays a shell script.
- The signing key never changes. A release signed with a different key
  cannot update existing installs.
- No background network. The only network call is the update check, and
  only when the user taps it.
- Nothing leaves the device. No analytics, no crash reporting, no uploads.
- Keep user-facing wording plain. One sentence per card, no jargon.
- One idea per commit, short imperative subject (72 characters or less).
  A body only when the reason is not obvious from the diff.

## Releases

```bash
./scripts/bump-version.sh patch    # versionName and versionCode together
git commit -am "Release 0.14.2" && git tag -a v0.14.2 -m "Pavise 0.14.2"
git push origin main --follow-tags
```

The tag triggers `.github/workflows/release.yml`, which builds for arm64,
checks the signing certificate, and attaches the APK to the release.
`versionCode` must strictly increase, or Obtainium will not offer the
update. Release notes go in the GitHub release, not in the commit body.
Update `CHANGELOG.md` with short bullets per release.

## Reporting a bug

Use the bug report template in the issue tracker. Include the Pavise
version, Android version, phone model, steps to reproduce, and the
engine log (`pavise.log` in the recording folder) if it relates to
recording. Do not include recordings of other people, PINs, or
account details in a public issue.

## Pull requests

Keep the change small and focused. Explain what changed, how it was
verified (see above), and what is still unverified. If a change touches
the engine in `core/src/rec.rs`, run the emulator job and read its
assertions, not just its exit code. I review pull requests as time
allows; a small, well-tested change is reviewed first.
