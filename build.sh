#!/usr/bin/env bash
# Pavise APK build without Gradle: cargo -> aapt2 -> javac -> d8 -> zipalign -> apksigner
#
#   ./build.sh                     # arm64-v8a (phones), signed with release.keystore
#   ABI=x86_64 ./build.sh          # emulator/CI ABI
#   VERSION=0.9.1 ./build.sh       # override the version taken from the manifest
#   SIGN=0 ./build.sh              # skip signing (CI smoke test)
#   FLAVOUR=play ./build.sh        # Google Play flavour (package com.pavise.dashcam.play);
#                                  # needs PLAY_KEYSTORE=<upload keystore> (+ PLAY_KS_PASS)
#                                  # unless SIGN=0. The GitHub release.keystore must
#                                  # never sign a Play APK.
#   ./build.sh && scripts/build_aab.sh   # Play .aab from the same build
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
# compileSdk 36: resolve the platform jar by exact name. The runner image
# now ships android-37 previews alongside android-36, so "newest platform"
# no longer means android-36 — taking it silently compiled against a beta
# platform jar, and the old guard that rejected anything but android-36 died
# instantly on the new image (Dec 2026: android-37.2-beta3 is newest).
PLATFORM="${PLATFORM_JAR:-$SDK/platforms/android-36/android.jar}"
[ -f "$PLATFORM" ] || { echo "platform android-36 required (compileSdk 36); missing $PLATFORM" >&2; exit 1; }

# NDK r28+ is required: 16 KB ELF alignment is the default there, and Android 16
# refuses to load a 64-bit native library whose LOAD segments are 4 KB aligned.
# Do NOT trust ANDROID_NDK_HOME blindly: the GitHub ubuntu image sets it to its
# default NDK (27.x), even when a newer r28+ NDK is installed alongside it —
# trusting it made every CI build die instantly with "NDK r28+ required".
# Prefer the newest installed NDK that is r28+; fall back to ANDROID_NDK_HOME
# only if it is itself r28+.
pick_ndk() {
  local cand rev major
  # Prefer the pinned NDK the workflow installs (28.0.12433566): deterministic,
  # and it is the toolchain the build was verified against. The runner image
  # now also ships NDK 29/30, so "newest r28+" would silently pick an
  # unverified toolchain.
  if [ -d "$SDK/ndk/28.0.12433566" ]; then
    echo "$SDK/ndk/28.0.12433566"
    return 0
  fi
  for cand in $(ls -d "$SDK"/ndk/* 2>/dev/null | sort -Vr); do
    rev="$(sed -n 's/^Pkg.Revision *= *//p' "$cand/source.properties" 2>/dev/null || true)"
    major="${rev%%.*}"
    if [ -n "${major:-}" ] && [ "$major" -ge 28 ]; then
      echo "$cand"
      return 0
    fi
  done
  if [ -n "${ANDROID_NDK_HOME:-}" ]; then
    echo "$ANDROID_NDK_HOME"
    return 0
  fi
  return 1
}
NDK="$(pick_ndk || true)"
NDK_REV="$(sed -n 's/^Pkg.Revision *= *//p' "$NDK/source.properties" 2>/dev/null || true)"
NDK_MAJOR="${NDK_REV%%.*}"
if [ -z "${NDK_MAJOR:-}" ] || [ "$NDK_MAJOR" -lt 28 ]; then
  echo "NDK r28+ required for 16 KB page alignment (found: ${NDK_REV:-unknown} at ${NDK:-none})" >&2
  exit 1
fi

ABI="${ABI:-arm64-v8a}"
case "$ABI" in
  arm64-v8a)   TRIPLE=aarch64-linux-android;    CLANG=aarch64-linux-android26-clang ;;
  x86_64)      TRIPLE=x86_64-linux-android;     CLANG=x86_64-linux-android26-clang ;;
  armeabi-v7a) TRIPLE=armv7-linux-androideabi;  CLANG=armv7a-linux-androideabi26-clang ;;
  *) echo "unknown ABI: $ABI" >&2; exit 1 ;;
esac

# Distribution flavour. DIST is already the output directory ($ROOT/dist),
# so the flavour is FLAVOUR, not DIST. Exactly one of github|play; the build
# passes it to cargo as a feature and to aapt2 as the Play package rename,
# and compiles exactly one flavour source set.
FLAVOUR="${FLAVOUR:-github}"
case "$FLAVOUR" in
  github) IS_PLAY=false ;;
  play)   IS_PLAY=true ;;
  *) echo "unknown flavour: $FLAVOUR (want github|play)" >&2; exit 1 ;;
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

echo "==> Pavise $VERSION (code $VERSION_CODE), flavour $FLAVOUR, ABI $ABI, triple $TRIPLE"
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

echo "==> rust ($TRIPLE, flavour $FLAVOUR)"
# Stamp the build identity into the APK: git commit + branch, so a device
# log always names the exact build (two PR APKs share versionName 0.14.1
# and versionCode 23, so without this they are indistinguishable on device).
# CI also signs each run with a FRESH throwaway keystore when no
# release.keystore is present, so a new CI APK will NOT install over an
# older CI APK (signature mismatch — Android refuses with "App not
# installed" and keeps the old app). Uninstall Pavise first, then install.
GIT_SHA="${PAVISE_GIT_SHA:-$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)}"
GIT_BRANCH="${PAVISE_GIT_BRANCH:-$(git -C "$ROOT" rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)}"
# Regenerate build_info.rs with the FULL doc comment, not the 3-line stub
# this used to emit: every build clobbered the long explanation in the
# checked-in file (why the stamp exists, the 2026-12-01 S23 FE incident),
# so the comment only survived until the next build. The heredoc below is
# the canonical text — keep it identical to core/src/build_info.rs apart
# from the stamped values. Note the escaped backticks: the heredoc is
# unquoted so $GIT_SHA/$GIT_BRANCH interpolate, and an unescaped backtick
# would be run as a command substitution.
cat > "$ROOT/core/src/build_info.rs" <<EOF
//! Build identity, stamped into the engine-start log and \`nativeVersion\`.
//!
//! \`build.sh\` regenerates this file from \`git rev-parse\` before every
//! build, so a CI APK reports the exact commit + branch it was built
//! from. The values below are only the fallback for a plain \`cargo\`
//! build with no git checkout: every PR build still says 0.14.1 in the
//! version header otherwise, and two different PR APKs were
//! indistinguishable on device (S23 FE, 2026-12-01 — the 8ba258cd log
//! kept coming back after the 05e4999 APK link was sent, because the
//! install had silently failed; see build.sh for the signing note).
pub const GIT_SHA: &str = "$GIT_SHA";
pub const GIT_BRANCH: &str = "$GIT_BRANCH";
EOF
echo "==> build identity: $GIT_SHA ($GIT_BRANCH)"

cd "$ROOT/core"
# Exactly one flavour feature: --no-default-features so `play` never
# silently also enables `github` (cargo features are additive).
CARGO_TARGET_DIR="$ROOT/core/target" cargo build --release --target "$TRIPLE" \
  --no-default-features --features "$FLAVOUR"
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

# The manifest in the tree is the GitHub (canonical) one. The Play manifest
# is derived from it by scripts/make-manifest.py, which fails loudly if a
# forbidden permission survives. The derived file keeps package
# com.pavise.dashcam; the Play application ID is applied at link time with
# --rename-manifest-package, which rewrites relative class names to absolute
# names in the old package — so the Java package, the R class and every JNI
# symbol stay exactly as they are.
echo "==> manifest (flavour $FLAVOUR)"
MANIFEST="$OUT/manifest-$FLAVOUR.xml"
python3 "$ROOT/scripts/make-manifest.py" --flavour "$FLAVOUR" \
  --in "$APP/AndroidManifest.xml" --out "$MANIFEST"

if [ "$FLAVOUR" = play ]; then
  # Stage a second, fully-rewritten Play manifest at build/play/ for the
  # tools that need the final identity in plain XML: scripts/check_play.py
  # (which asserts package com.pavise.dashcam.play) and scripts/build_aab.sh
  # (which links the staged manifest with --proto-format). This is derived
  # from the make-manifest.py output above, not a second hand-maintained
  # rewrite: package + qualified component names only; the permission
  # stripping and authority rewrite already happened in make-manifest.py
  # and are asserted here, not repeated.
  mkdir -p "$OUT/play"
  python3 - "$MANIFEST" "$OUT/play/AndroidManifest.xml" <<'EOF'
import re, sys
src, dst = sys.argv[1], sys.argv[2]
text = open(src, encoding="utf-8").read()
def sub_once(pattern, repl, text, what):
    new, n = re.subn(pattern, repl, text)
    assert n == 1, f"Play staging: {what} not found exactly once in manifest"
    return new
assert "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" not in text, \
    "Play staging: forbidden permission survived make-manifest.py"
assert 'android:authorities="com.pavise.dashcam.play.files"' in text, \
    "Play staging: provider authority was not rewritten by make-manifest.py"
assert 'android:targetSdkVersion="36"' in text, \
    "Play staging: targetSdk is not 36"
# 1. Package identity.
text = sub_once(r'package="com\.pavise\.dashcam"',
                'package="com.pavise.dashcam.play"', text, "package")
# 2. Relative component names (".MainActivity", targetActivity,
#    parentActivityName, ...) resolve against the manifest package, so
#    qualify them with the real Java package. (The APK link below relies on
#    --rename-manifest-package for the same effect; qualifying here makes
#    the staged manifest correct on its own for check_play.py / build_aab.sh
#    regardless of aapt2's rename semantics.)
text = re.sub(r'"\.', '"com.pavise.dashcam.', text)
open(dst, "w", encoding="utf-8").write(text)
EOF
  echo "    Play manifest staged at $OUT/play/AndroidManifest.xml"
fi

echo "==> aapt2 compile"
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/compiled/res.zip"

echo "==> aapt2 link"
LINK_ARGS=( -o "$OUT/base.apk" -I "$PLATFORM" --manifest "$MANIFEST"
  -R "$OUT/compiled/res.zip" --java "$OUT/gen" --auto-add-overlay )
if [ "$FLAVOUR" = play ]; then
  # --custom-package pins R to the Java package, so javac keeps resolving
  # the unqualified `R` the sources use.
  LINK_ARGS+=( --rename-manifest-package com.pavise.dashcam.play
    --custom-package com.pavise.dashcam )
fi
"$BT/aapt2" link "${LINK_ARGS[@]}"

echo "==> flavour constant"
# Generated, not checked in: the one place the flavour is a value in code.
# Used for UI gating only (which cards and buttons exist); it never changes
# recording behaviour.
mkdir -p "$OUT/gen/com/pavise/dashcam"
cat > "$OUT/gen/com/pavise/dashcam/BuildFlavour.java" <<EOF
package com.pavise.dashcam;

/** Generated by build.sh from \$FLAVOUR. Do not edit by hand. */
public final class BuildFlavour {
    private BuildFlavour() {}
    public static final String DIST = "$FLAVOUR";
    public static final boolean IS_PLAY = $IS_PLAY;
    public static final boolean IS_GITHUB = !IS_PLAY;
}
EOF

echo "==> javac"
# Common sources plus exactly one flavour source set. A class that exists in
# both places is a build error with a message, not a silent javac duplicate.
FLAVOUR_JAVA="$ROOT/app/src/main/java-$FLAVOUR"
for f in $(cd "$FLAVOUR_JAVA" && find . -name '*.java'); do
  if [ -f "$APP/java/$f" ]; then
    echo "duplicate class: $f exists in both app/src/main/java and $FLAVOUR_JAVA" >&2
    exit 1
  fi
done
if [ "$FLAVOUR" = play ]; then
  # The Play flavour must carry no self-update / Obtainium code at all, not
  # just hide it. The flavour source set, the generated files and the derived
  # manifest are all scanned here; the common sources are covered by CI,
  # which greps the whole tree (build.sh cannot tell a comment from code).
  # The patterns are code tokens (deep-link scheme, constant names, the
  # installer package, the API host), not the bare word "Obtainium": the
  # Play stub classes are named UpdateCheck/Obtainium and their javadocs
  # say so, which is harmless.
  if grep -r -n "obtainium://\|OBTAINIUM_\|dev\.imranr\|api\.github\.com\|ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS\|REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" \
      "$FLAVOUR_JAVA" "$OUT/gen" "$MANIFEST"; then
    echo "forbidden string in Play build inputs — see matches above" >&2
    exit 1
  fi
fi
find "$APP/java" "$FLAVOUR_JAVA" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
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
# NOTE: -P and -p cannot be combined (build-tools 36 rejects it); -P 16 alone
# is what aligns the .so entries.
"$BT/zipalign" -f -P 16 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

APK="$DIST/Pavise-$VERSION-$FLAVOUR-$ABI.apk"

# The Play listing is a separate package with its own signing key (Play app
# signing). The GitHub release keystore must never sign a Play APK: the two
# keys are unrelated, and a Play APK signed with the GitHub key could never
# be updated through Play.
if [ "$FLAVOUR" = play ] && [ "${SIGN:-1}" != "0" ]; then
  KEYSTORE="${PLAY_KEYSTORE:-}"
  if [ -z "$KEYSTORE" ]; then
    echo "play flavour needs PLAY_KEYSTORE=<upload keystore> or SIGN=0" >&2
    echo "(never the GitHub release.keystore — Play uses its own app-signing key)" >&2
    exit 1
  fi
  case "$KEYSTORE" in
    "$ROOT/release.keystore"|release.keystore)
      echo "refusing to sign the Play flavour with the GitHub release.keystore" >&2
      exit 1 ;;
  esac
  [ -f "$KEYSTORE" ] || { echo "PLAY_KEYSTORE not found: $KEYSTORE" >&2; exit 1; }
  KS_PASS="${PLAY_KS_PASS:-}"
  [ -n "$KS_PASS" ] || { echo "PLAY_KS_PASS is required for the Play flavour" >&2; exit 1; }
  KS_ALIAS="${PLAY_KS_ALIAS:-pavise-play}"
fi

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
if [ "$FLAVOUR" = play ]; then
  "$BT/aapt2" dump badging "$APK" | grep -q "package: name='com.pavise.dashcam.play'" \
    || { echo "Play APK has the wrong package name" >&2; exit 1; }
  # No forbidden permission may survive into the Play APK, whatever the
  # manifest script did.
  BAD_PERMS=$("$BT/aapt2" dump badging "$APK" \
    | grep -E "uses-permission: name='android.permission.(INTERNET|REQUEST_INSTALL_PACKAGES|REQUEST_IGNORE_BATTERY_OPTIMIZATIONS|ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION|ACCESS_BACKGROUND_LOCATION|QUERY_ALL_PACKAGES)'" \
    || true)
  if [ -n "$BAD_PERMS" ]; then
    echo "forbidden permission in Play APK:" >&2
    echo "$BAD_PERMS" >&2
    exit 1
  fi
fi
"$BT/zipalign" -c -P 16 -v 4 "$APK" >/dev/null && echo "    zipalign: ok (16 KB .so alignment)"

if [ "$FLAVOUR" = play ]; then
  echo "==> Play policy gate"
  python3 "$ROOT/scripts/check_play.py" --apk "$APK" --manifest "$OUT/play/AndroidManifest.xml"
fi

echo "==> done: $APK"
ls -lh "$APK"
