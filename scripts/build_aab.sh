#!/usr/bin/env bash
# Pavise Play .aab prototype (no Gradle): aapt2 --proto-format -> bundletool.
#
#   bash scripts/build_aab.sh               # arm64-v8a, signs with PLAY_KEYSTORE
#   ABI=x86_64 bash scripts/build_aab.sh    # emulator ABI (do NOT upload: Play
#                                           # needs the arm64-v8a bundle for phones)
#   SIGN=0 bash scripts/build_aab.sh       # unsigned .aab (validate + manual sign)
#
# (The scripts are mode 100644 in git, so run them via bash — see build.sh
# for why the exec bit is not relied on.)
#
# Required env for signing (never commit these):
#   PLAY_KEYSTORE   path to the Play UPLOAD keystore (NOT release.keystore)
#   PLAY_KS_PASS    keystore password
#   PLAY_KS_ALIAS   key alias (default: pavise-play)
#   PLAY_KEY_PASS   key password (default: $PLAY_KS_PASS)
#
# Required tools: java, bundletool.jar (BUNDLETOOL=path, default
# $ROOT/bundletool.jar — download from github.com/google/bundletool/releases),
# Android SDK build-tools >= 36 (aapt2 --proto-format; zipalign -P 16) and
# platform android-36. The SDK's aapt2 lists --proto-format (verified on
# 2.19 / build-tools 34.0.0); the Android docs recommend the AAPT2 from
# Google Maven instead — if --proto-format misbehaves, try that one.
#
# Output: dist/Pavise-play-<version>.aab (unsigned if SIGN=0).
# The .aab is a MANUAL UPLOAD artifact: never auto-publish to Play.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP="$ROOT/app/src/main"
OUT="$ROOT/build"
DIST="$ROOT/dist"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
BT="${BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)}"
# Pin android-36 exactly, like build.sh: the runner image also ships
# android-37 previews, and "newest platform" would silently pick a beta
# platform jar the script then refuses (see the case check below).
PLATFORM="${PLATFORM_JAR:-$SDK/platforms/android-36/android.jar}"

ABI="${ABI:-arm64-v8a}"
BUNDLETOOL="${BUNDLETOOL:-$ROOT/bundletool.jar}"

command -v java >/dev/null || { echo "java not found (bundletool needs it)" >&2; exit 1; }
[ -f "$BUNDLETOOL" ] || { echo "bundletool not found at $BUNDLETOOL — download the .jar from github.com/google/bundletool/releases" >&2; exit 1; }
for t in aapt2; do
  [ -x "$BT/$t" ] || { echo "missing build-tool: $BT/$t" >&2; exit 1; }
done
case "$PLATFORM" in
  *android-36*) ;;
  *) echo "Play .aab needs platform android-36 (targetSdk 36); found $PLATFORM" >&2; exit 1 ;;
esac

echo "==> Play APK build (FLAVOUR=play, unsigned — the .aab is signed later)"
# build.sh is mode 100644 in git (exec bit lost to snapshot-push), so invoke
# it via bash — executing it directly fails with "Permission denied".
FLAVOUR=play SIGN=0 bash "$ROOT/build.sh"

VERSION="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml")"
MANIFEST="$OUT/play/AndroidManifest.xml"
[ -f "$MANIFEST" ] || { echo "staged Play manifest missing at $MANIFEST" >&2; exit 1; }

echo "==> aapt2 link --proto-format"
rm -rf "$OUT/play/proto" "$OUT/play/module"
mkdir -p "$OUT/play/proto" "$OUT/play/module"
"$BT/aapt2" link --proto-format \
  -o "$OUT/play/base-proto.apk" \
  -I "$PLATFORM" \
  --manifest "$MANIFEST" \
  -R "$OUT/compiled/res.zip" \
  --java "$OUT/gen" \
  --custom-package com.pavise.dashcam \
  --auto-add-overlay

echo "==> unpack proto APK"
( cd "$OUT/play/proto" && unzip -q -o "$OUT/play/base-proto.apk" )
[ -f "$OUT/play/proto/resources.pb" ] || { echo "resources.pb missing — is this aapt2 new enough for --proto-format?" >&2; exit 1; }

echo "==> assemble base.zip (bundletool module layout)"
mkdir -p "$OUT/play/module/manifest" "$OUT/play/module/dex" "$OUT/play/module/lib/$ABI"
cp "$OUT/play/proto/AndroidManifest.xml" "$OUT/play/module/manifest/AndroidManifest.xml"
cp "$OUT/play/proto/resources.pb" "$OUT/play/module/resources.pb"
cp -r "$OUT/play/proto/res" "$OUT/play/module/res"
cp "$OUT/dex/classes.dex" "$OUT/play/module/dex/classes.dex"
cp "$OUT/stage/lib/$ABI/libpavise.so" "$OUT/play/module/lib/$ABI/libpavise.so"
if [ -d "$APP/assets" ]; then
  cp -r "$APP/assets" "$OUT/play/module/assets"
fi
ASSETS_ENTRY=""
[ -d "$OUT/play/module/assets" ] && ASSETS_ENTRY="assets"
( cd "$OUT/play/module" && zip -q -r -0 ../base.zip manifest resources.pb res dex lib $ASSETS_ENTRY )
# NOTE: -0 stores everything uncompressed here; bundletool applies its own
# compression policy when generating APKs (native libs stay uncompressed on
# API 23+). Do not hand-compress the .so entries.

AAB="$DIST/Pavise-play-$VERSION.aab"
# bundletool build-bundle refuses to overwrite an existing output file, so
# a second run of this script would die here. Remove any stale bundle first.
rm -f "$AAB"
echo "==> bundletool build-bundle"
java -jar "$BUNDLETOOL" build-bundle \
  --modules="$OUT/play/base.zip" \
  --config="$ROOT/scripts/BundleConfig.json" \
  --output="$AAB"

echo "==> bundletool validate"
java -jar "$BUNDLETOOL" validate --bundle="$AAB"

if [ "${SIGN:-1}" = "0" ]; then
  echo "==> unsigned .aab: $AAB (sign it with jarsigner before upload)"
else
  KEYSTORE="${PLAY_KEYSTORE:-}"
  KS_PASS="${PLAY_KS_PASS:-}"
  KS_ALIAS="${PLAY_KS_ALIAS:-pavise-play}"
  KEY_PASS="${PLAY_KEY_PASS:-$KS_PASS}"
  [ -n "$KEYSTORE" ] && [ -f "$KEYSTORE" ] || { echo "Play signing needs PLAY_KEYSTORE (upload keystore) — refusing to sign with the GitHub key" >&2; exit 1; }
  [ -n "$KS_PASS" ] || { echo "PLAY_KS_PASS is required" >&2; exit 1; }
  echo "==> jarsigner (AABs are signed with jarsigner, not apksigner)"
  jarsigner -keystore "$KEYSTORE" -storepass "$KS_PASS" \
    -keypass "$KEY_PASS" "$AAB" "$KS_ALIAS"
  jarsigner -verify "$AAB" | tail -2
fi

echo "==> Play policy gate"
python3 "$ROOT/scripts/check_play.py" --aab "$AAB" --manifest "$MANIFEST"

echo "==> done: $AAB"
ls -lh "$AAB"
echo "    Next: validate locally (see scripts/aab-NOTES.md), then upload MANUALLY in"
echo "    Play Console. Never wire this script to auto-publish."
