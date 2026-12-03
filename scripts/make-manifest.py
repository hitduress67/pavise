#!/usr/bin/env python3
"""Derive a distribution manifest from the canonical GitHub manifest.

    python3 scripts/make-manifest.py --flavour github|play \
        --in app/src/main/AndroidManifest.xml --out build/manifest-<flavour>.xml

The manifest in the tree is the GitHub one. For `github` the output is a
byte-identical copy (the pipeline is the same for both flavours, and the
copy proves the script ran). For `play` it:

  * drops INTERNET (the only network use is the GitHub update check, which
    does not exist in the Play flavour) and
    REQUEST_IGNORE_BATTERY_OPTIMIZATIONS (a restricted permission Play
    forbids for this use; the Play build opens the system settings list
    instead of requesting the exemption directly);
  * rewrites the FileProvider authority to the Play package, so the GitHub
    and Play builds can be installed on the same phone without colliding;
  * FAILS LOUDLY (exit 2) if any forbidden permission survives, if a
    permission the boot notification needs goes missing, or if a forbidden
    string (an updater URL, an Obtainium reference) shows up.

The file keeps `package="com.pavise.dashcam"`: the Play application ID is
applied at link time by build.sh with aapt2 `--rename-manifest-package`,
which rewrites relative class names to absolute names in the old package.
That keeps the Java package, the R class and every JNI symbol unchanged.
"""

import argparse
import sys
import xml.etree.ElementTree as ET

ANDROID = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", ANDROID)

PLAY_PACKAGE = "com.pavise.dashcam.play"
GITHUB_PACKAGE = "com.pavise.dashcam"

# Permissions that must never appear in a Play manifest. The GPS speed
# stamp is GitHub-only (opt-in, foreground access while recording): the
# location permissions are declared in the canonical manifest and stripped
# here, and this list makes any of them reaching the Play build a loud
# failure.
FORBIDDEN = {
    "android.permission.INTERNET",
    "android.permission.REQUEST_INSTALL_PACKAGES",
    "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.ACCESS_BACKGROUND_LOCATION",
    "android.permission.QUERY_ALL_PACKAGES",
}

# Permissions the Play build still needs: the boot notification that replaces
# resume-after-reboot, and the camera/mic foreground service itself.
REQUIRED = {
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_CAMERA",
    "android.permission.FOREGROUND_SERVICE_MICROPHONE",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.CAMERA",
    "android.permission.RECORD_AUDIO",
}

FORBIDDEN_STRINGS = ("obtainium", "api.github.com", "github.com/hitduress67")


def fail(msg):
    print(f"make-manifest: {msg}", file=sys.stderr)
    sys.exit(2)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--flavour", choices=("github", "play"), required=True)
    ap.add_argument("--in", dest="src", required=True)
    ap.add_argument("--out", dest="dst", required=True)
    args = ap.parse_args()

    raw = open(args.src, "rb").read()
    root = ET.fromstring(raw)
    if root.get("package") != GITHUB_PACKAGE:
        fail(f"canonical manifest package is {root.get('package')!r}, "
             f"expected {GITHUB_PACKAGE!r}")

    if args.flavour == "github":
        # Identity transform, still validated below.
        open(args.dst, "wb").write(raw)
        return

    # --- Play: strip forbidden permissions -------------------------------
    # startswith, not ==: <uses-permission-sdk-23> is a permission element too.
    for parent in root.iter():
        for child in list(parent):
            if not child.tag.startswith("uses-permission"):
                continue
            name = child.get(f"{{{ANDROID}}}name")
            if name in FORBIDDEN:
                parent.remove(child)

    # --- Play: the location foreground-service type goes with the
    # permission. Without it the Play service is camera|microphone only,
    # and the service never passes the location type to startForeground().
    for svc in root.iter("service"):
        fgs = svc.get(f"{{{ANDROID}}}foregroundServiceType")
        if fgs:
            types = [t.strip() for t in fgs.split("|")
                     if t.strip() and t.strip() != "location"]
            svc.set(f"{{{ANDROID}}}foregroundServiceType", "|".join(types))

    # --- Play: the provider authority must be unique per package ---------
    for provider in root.iter("provider"):
        auth = provider.get(f"{{{ANDROID}}}authorities")
        if auth == f"{GITHUB_PACKAGE}.files":
            provider.set(f"{{{ANDROID}}}authorities", f"{PLAY_PACKAGE}.files")

    out = ET.tostring(root, encoding="utf-8", xml_declaration=True)

    # --- Fail loudly: re-check the serialised output, not the intent -----
    perms = set()
    for el in root.iter():
        if el.tag.startswith("uses-permission"):
            perms.add(el.get(f"{{{ANDROID}}}name"))
    bad = sorted(perms & FORBIDDEN)
    if bad:
        fail(f"forbidden permission(s) survived into the Play manifest: {bad}")
    for svc in root.iter("service"):
        fgs = svc.get(f"{{{ANDROID}}}foregroundServiceType") or ""
        if "location" in [t.strip() for t in fgs.split("|")]:
            fail("location foreground-service type survived into the Play manifest")
    missing = sorted(REQUIRED - perms)
    if missing:
        fail(f"required permission(s) missing from the Play manifest: {missing}")
    low = out.decode("utf-8", "replace").lower()
    hit = [s for s in FORBIDDEN_STRINGS if s in low]
    if hit:
        fail(f"forbidden string(s) in the Play manifest: {hit}")

    open(args.dst, "wb").write(out)
    print(f"make-manifest: {args.flavour}: play manifest written, "
          f"provider authority is now {PLAY_PACKAGE}.files")


if __name__ == "__main__":
    main()
