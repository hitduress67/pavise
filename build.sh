#!/usr/bin/env bash
# Pavise APK build without Gradle: cargo -> aapt2 -> javac -> d8 -> zipalign -> apksigner
#
#   ./build.sh                     # arm64-v8a (phones), signed with release.keystore
#   ABI=x86_64 ./build.sh          # emulator/CI ABI
#   VERSION=0.9.1 ./build.sh       # override the version taken from the manifest
#   SIGN=0 ./build.sh              # skip signing (CI smoke test)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP="$ROOT/app/src/main"
OUT="$ROOT/build"
DIST="$ROOT/dist"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
BT="${BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)}"
PLATFORM="${PLATFORM_JAR:-$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)/android.jar}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)}"

ABI="${ABI:-arm64-v8a}"
case "$ABI" in
  arm64-v8a)   TRIPLE=aarch64-linux-android;    CLANG=aarch64-linux-android26-clang ;;
  x86_64)      TRIPLE=x86_64-linux-android;     CLANG=x86_64-linux-android26-clang ;;
  armeabi-v7a) TRIPLE=armv7-linux-androideabi;  CLANG=armv7a-linux-androideabi26-clang ;;
  *) echo "unknown ABI: $ABI" >&2; exit 1 ;;
esac

VERSION="${VERSION:-$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml")}"
VERSION_CODE="${VERSION_CODE:-$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$APP/AndroidManifest.xml")}"

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
TRIPLE_ENV="$(echo "$TRIPLE" | tr 'a-z' 'A-Z' | tr '-' '_')"
export "CARGO_TARGET_${TRIPLE_ENV}_LINKER=$TOOLCHAIN/$CLANG"
export "CARGO_TARGET_${TRIPLE_ENV}_AR=$TOOLCHAIN/llvm-ar"

echo "==> Pavise $VERSION (code $VERSION_CODE), ABI $ABI, triple $TRIPLE"
echo "    SDK=$SDK"
echo "    NDK=$NDK"

command -v cargo >/dev/null || { echo "cargo not found" >&2; exit 1; }
for t in aapt2 d8 zipalign apksigner; do
  [ -x "$BT/$t" ] || { echo "missing build-tool: $BT/$t" >&2; exit 1; }
done
[ -f "$PLATFORM" ] || { echo "missing platform jar: $PLATFORM" >&2; exit 1; }

echo "==> cleaning"
rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/stage/lib/$ABI" "$DIST"

echo "==> rust ($TRIPLE)"
cd "$ROOT/core"
CARGO_TARGET_DIR="$ROOT/core/target" cargo build --release --target "$TRIPLE"
cp "$ROOT/core/target/$TRIPLE/release/libpavise.so" "$OUT/stage/lib/$ABI/"
ls -lh "$OUT/stage/lib/$ABI/libpavise.so"

echo "==> aapt2 compile"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/compiled/res.zip"

echo "==> aapt2 link"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  -R "$OUT/compiled/res.zip" \
  --java "$OUT/gen" \
  --auto-add-overlay

echo "==> javac"
find "$APP/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac -source 11 -target 11 -nowarn \
  -classpath "$PLATFORM" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt"

echo "==> d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BT/d8" --release --min-api 26 --lib "$PLATFORM" --output "$OUT/dex" @"$OUT/classes.txt"

echo "==> package"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
( cd "$OUT/stage" && zip -q -r -0 "$OUT/unsigned.apk" lib )
( cd "$OUT/dex" && zip -q -0 "$OUT/unsigned.apk" classes.dex )

echo "==> zipalign"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

APK="$DIST/Pavise-$VERSION-$ABI.apk"

if [ "${SIGN:-1}" = "0" ]; then
  cp "$OUT/aligned.apk" "$APK"
  echo "==> unsigned APK: $APK"
else
  KEYSTORE="${KEYSTORE:-$ROOT/release.keystore}"
  KS_PASS="${KS_PASS:-Pavise-Keystore-2026}"
  KS_ALIAS="${KS_ALIAS:-pavise}"
  if [ ! -f "$KEYSTORE" ]; then
    echo "==> no keystore at $KEYSTORE — generating a throwaway one (do not publish with it)"
    KEYSTORE="$OUT/ci.keystore"
    keytool -genkeypair -keystore "$KEYSTORE" -alias "$KS_ALIAS" \
      -keyalg RSA -keysize 2048 -validity 365 \
      -storepass "$KS_PASS" -keypass "$KS_PASS" \
      -dname "CN=Pavise CI, OU=Build, O=Pavise, C=US" 2>&1 | tail -1
  fi
  echo "==> apksigner"
  "$BT/apksigner" sign \
    --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" --ks-key-alias "$KS_ALIAS" \
    --key-pass "pass:$KS_PASS" \
    --out "$APK" \
    "$OUT/aligned.apk"
  "$BT/apksigner" verify --verbose "$APK" | head -6
fi

echo "==> verify manifest"
"$BT/aapt2" dump badging "$APK" | grep -E "^package|launchable-activity" | head -3
"$BT/zipalign" -c -v 4 "$APK" >/dev/null && echo "    zipalign: ok"

echo "==> done: $APK"
ls -lh "$APK"
