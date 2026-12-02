# Pavise Play .aab — validation and manual upload

The .aab is built by `bash scripts/build_aab.sh` (no Gradle): it builds the
Play flavour APK unsigned, links the staged Play manifest with
`aapt2 --proto-format`, and packs the bundle with bundletool. It is a
**manual-upload artifact — never auto-publish to Play**, and never wire this
script to any CI publish step.

## Build

```sh
# Unsigned bundle (validate + sign by hand):
BUNDLETOOL=/path/to/bundletool-all-1.18.0.jar SIGN=0 bash scripts/build_aab.sh
# Signed bundle (needs the Play UPLOAD keystore, not the GitHub one):
BUNDLETOOL=/path/to/bundletool-all-1.18.0.jar \
  PLAY_KEYSTORE=/path/to/play-upload.keystore PLAY_KS_PASS=... \
  bash scripts/build_aab.sh
```

Output: `dist/Pavise-play-<version>.aab`. `BUNDLETOOL` defaults to
`bundletool.jar` in the repo root — download it from
github.com/google/bundletool/releases if it is not there. `SIGN=0` skips
signing; a signed bundle uses `jarsigner` with `PLAY_KEYSTORE` (the upload
key John creates in Play Console). `build.sh` refuses the GitHub
`release.keystore` for the Play flavour, and so does this script.

## Validate (before any upload)

```sh
AAB=dist/Pavise-play-0.14.1.aab
java -jar "$BUNDLETOOL" validate --bundle="$AAB"
python3 scripts/check_play.py --aab "$AAB" --manifest build/play/AndroidManifest.xml
# What the generated APK looks like (package, version, targetSdk, alignment):
java -jar "$BUNDLETOOL" build-apks --bundle="$AAB" --output=/tmp/pavise.aab.apks --mode=universal
unzip -p /tmp/pavise.aab.apks universal.apk > /tmp/pavise-universal.apk
aapt2 dump badging /tmp/pavise-universal.apk | grep -E "^package|targetSdk"
zipalign -c -P 16 -v 4 /tmp/pavise-universal.apk   # 16 KB .so alignment (Play, 1 Feb 2027)
```

Expected: package `com.pavise.dashcam.play`, versionCode 23, versionName
0.14.1, targetSdk 36, `check_play.py` PASS, and every `libpavise.so`
`PT_LOAD` segment aligned to 0x4000 (16 KB — `build.sh` already enforces
this and fails the build otherwise).

## Upload

Upload the signed `.aab` manually in Play Console (new release). The Play
app, app-signing enrolment, upload key, FGS declarations, demo videos,
privacy-policy URL and Data Safety form are all steps only John can do in
the Console — none of them is automated here.
