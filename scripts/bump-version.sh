#!/usr/bin/env bash
# Bump the app version in the one place it is stored.
#
#   ./scripts/bump-version.sh 0.9.2      set an explicit version
#   ./scripts/bump-version.sh patch      versionName +1 patch, versionCode +1
#   ./scripts/bump-version.sh minor      versionName +1 minor, versionCode +1
#
# Obtainium (and Android's package manager) compare versionCode, so it must strictly
# increase on every published release; versionName is what the user reads.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MANIFEST="$ROOT/app/src/main/AndroidManifest.xml"
CARGO="$ROOT/core/Cargo.toml"

current_name=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$MANIFEST")
current_code=$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$MANIFEST")
[ -n "$current_name" ] && [ -n "$current_code" ] || { echo "cannot read the version from $MANIFEST" >&2; exit 1; }

bump=$1
IFS=. read -r major minor patch <<< "$current_name"
case "$bump" in
  patch) new_name="$major.$minor.$((patch + 1))" ;;
  minor) new_name="$major.$((minor + 1)).0" ;;
  major) new_name="$((major + 1)).0.0" ;;
  *)     new_name="$bump" ;;
esac

if ! [[ "$new_name" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  echo "not a semantic version: $new_name" >&2
  exit 1
fi

new_code=$((current_code + 1))

sed -i "s/android:versionCode=\"$current_code\"/android:versionCode=\"$new_code\"/" "$MANIFEST"
sed -i "s/android:versionName=\"$current_name\"/android:versionName=\"$new_name\"/" "$MANIFEST"
sed -i "s/^version = \".*\"/version = \"$new_name\"/" "$CARGO"
sed -i "s/return \"[0-9][0-9.]*\";/return \"$new_name\";/" \
  "$ROOT/app/src/main/java/com/pavise/dashcam/SettingsActivity.java"

echo "versionName $current_name -> $new_name"
echo "versionCode $current_code -> $new_code"
echo
echo "next:"
echo "  git commit -am \"Release $new_name\" && git tag -a v$new_name -m \"Pavise $new_name\" && git push origin main --follow-tags"
echo "  (the release workflow builds, signs with the project key and attaches the APK)"
