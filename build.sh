#!/usr/bin/env bash
# Pavise APK build without Gradle: cargo -> aapt2 -> javac -> d8 -> zipalign -> apksigner
#
#   ./build.sh                     # arm64-v8a (phones), signed with release.keystore
#   ABI=x86_64 ./build.sh          # emulator/CI ABI
#   VERSION=0.9.1 ./build.sh       # override the version taken from the manifest
#   SIGN=0 ./build.sh              # skip signing (CI smoke test)
#
# Requires: SDK platform android-36, build-tools 35+ (zipalign -P 16), NDK r28+
# (16 KB page alignment is the default there). The script also passes
# -Wl,-z,max-page-size=16384 explicitly and fails the build if any LOAD segment
# in libpavise.so is aligned below 16 KB.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP="$ROOT/app/src/main"
OUT="$ROOT/build"
DIST="$ROOT/dist"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
BT="${BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)}"
PLATFORM="${PLATFORM_JAR:-$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)/android.jar}"

# compileSdk 36: pin the platform jar instead of silently taking whatever is newest.
case "$PLATFORM" in
  */platforms/android-36/android.jar) ;;
  *) echo "platform android-36 required (compileSdk 36); PLATFORM_JAR=$PLATFORM" >&2; exit 1 ;;
esac
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)}"

# NDK r28+ is required: 16 KB ELF alignment is the default there, and Android 16
# refuses to load a 64-bit native library whose LOAD segments are 4 KB aligned.
NDK_REV="$(sed -n 's/^Pkg.Revision *= *//p' "$NDK/source.properties" 2>/dev/null || true)"
NDK_MAJOR="${NDK_REV%%.*}"
if [ -z "${NDK_MAJOR:-}" ] || [ "$NDK_MAJOR" -lt 28 ]; then
  echo "NDK r28+ required for 16 KB page alignment (found: ${NDK_REV:-unknown} at $NDK)" >&2
  exit 1
fi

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
# 16 KB pages (Android 15+ / Play targetSdk 35+): belt-and-braces next to the NDK r28
# default, using the flag pair the Android docs prescribe for pre-r28 toolchains.
# Per-target RUSTFLAGS so host build scripts are unaffected.
export "CARGO_TARGET_${TRIPLE_ENV}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"

echo "==> Pavise $VERSION (code $VERSION_CODE), ABI $ABI, triple $TRIPLE"
echo "    SDK=$SDK"
echo "    NDK=$NDK"

command -v cargo >/dev/null || { echo "cargo not found" >&2; exit 1; }
for t in aapt2 d8 zipalign apksigner; do
  [ -x "$BT/$t" ] || { echo "missing build-tool: $BT/$t" >&2; exit 1; }
done
[ -f "$PLATFORM" ] || { echo "missing platform jar: $PLATFORM" >&2; exit 1; }

# zipalign -P 16 (below) needs build-tools 35+.
BT_VER="$(basename "$BT")"
BT_MAJOR="${BT_VER%%.*}"
if [ -z "${BT_MAJOR:-}" ] || [ "$BT_MAJOR" -lt 35 ]; then
  echo "build-tools 35+ required (found: ${BT_VER:-unknown} at $BT)" >&2
  exit 1
fi

echo "==> cleaning"
rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/stage/lib/$ABI" "$DIST"

echo "==> rust ($TRIPLE)"
cd "$ROOT/core"
CARGO_TARGET_DIR="$ROOT/core/target" cargo build --release --target "$TRIPLE"
cp "$ROOT/core/target/$TRIPLE/release/libpavise.so" "$OUT/stage/lib/$ABI/"
ls -lh "$OUT/stage/lib/$ABI/libpavise.so"

echo "==> verify 16 KB page alignment"
misaligned=0
while read -r align; do
  [ "$((align))" -ge 16384 ] || misaligned=1
done < <("$TOOLCHAIN/llvm-readelf" -lW "$OUT/stage/lib/$ABI/libpavise.so" \
  | awk '$1 == "LOAD" {print $NF}')
if [ "$misaligned" -ne 0 ]; then
  echo "libpavise.so has a LOAD segment aligned below 16 KB — it will not load on 16 KB devices" >&2
  "$TOOLCHAIN/llvm-readelf" -lW "$OUT/stage/lib/$ABI/libpavise.so" | grep LOAD >&2
  exit 1
fi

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
# -P 16 aligns stored .so files to 16 KB inside the APK so the loader can mmap them
# directly on 16 KB-page devices; without it the system extracts the library at
# install time instead of loading it straight from the APK.
"$BT/zipalign" -f -p -P 16 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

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
"$BT/zipalign" -c -P 16 -v 4 "$APK" >/dev/null && echo "    zipalign: ok (16 KB .so alignment)"

echo "==> done: $APK"
ls -lh "$APK"
