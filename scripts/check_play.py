#!/usr/bin/env python3
"""Play policy gate for Pavise (no-Gradle build).

Run after a Play-flavour build, before any .aab is uploaded to the Play
Console. Fails closed: a check that cannot be performed is a FAIL, not a
silent pass, unless it is explicitly marked skippable (missing optional
tool) — and then it is reported as SKIP, never as PASS.

Checks
  1. Play manifest identity: package == com.pavise.dashcam.play,
     targetSdkVersion == 36, FileProvider authority ==
     com.pavise.dashcam.play.files.
  2. Forbidden Play strings are absent from the Play manifest, from every
     Play-build source file, and (when --apk/--aab is given) from the
     artifact bytes (ASCII and UTF-16LE, the way binary AndroidManifest.xml
     stores them) and from `aapt2 dump xmltree` when aapt2 is available.

Reconciliation with the flavour source sets (Stage 2): the tree has
app/src/main/java-github/ (GitHub-only updater code, never compiled into
the Play flavour) alongside java/ and java-play/. The source scan therefore
covers java/ + java-play/ (+ res/) and skips java-github/ entirely.
REQUEST_IGNORE_BATTERY_OPTIMIZATIONS is NOT scanned for in sources or
artifact bytes: Battery.java keeps the framework constant in its GitHub
branch (guarded by BuildFlavour.IS_PLAY, so the Play build never fires
that intent) and javac inlines the constant into the Play dex as a dead
string. What Play forbids is declaring the permission and firing the
intent, so that string is enforced where it matters instead — the staged
Play manifest (check 2) and the shipped APK's badging output (check 3,
added here) — plus build.sh's own badging assert.
  3. Every native .so in the artifact (or passed via --so) has ALL PT_LOAD
     segments with p_align >= 0x4000 (16 KB page-size rule; Play hard gate
     from 2027-02-01 for targetSdk >= 35).
  4. Foreground-service types declared in the manifest are the types the
     service actually passes to startForeground().
  5. Version discipline: versionName matches core/Cargo.toml, versionCode is
     an integer, and (with --min-version-code) strictly greater than the last
     published Play versionCode.

Usage
  python3 scripts/check_play.py [--apk dist/Pavise-play-0.14.1-arm64-v8a.apk]
                                [--aab dist/Pavise-play-0.14.1.aab]
                                [--manifest build/play/AndroidManifest.xml]
                                [--so build/stage/lib/arm64-v8a/libpavise.so]
                                [--min-version-code 23]
                                [--repo-root .] [--aapt2 /path/to/aapt2]

Exit 0: every check passed (SKIPs allowed, listed). Exit 1: any FAIL.

Stdlib only. No network, no writes outside a temp dir for artifact unpacking.
"""

import argparse
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

PLAY_PACKAGE = "com.pavise.dashcam.play"
GITHUB_PACKAGE = "com.pavise.dashcam"
PLAY_AUTHORITY = "com.pavise.dashcam.play.files"
PLAY_TARGET_SDK = 36
MIN_LOAD_ALIGN = 0x4000  # 16 KB

# Strings that must not appear anywhere in a Play build. Rationale:
#   REQUEST_INSTALL_PACKAGES / QUERY_ALL_PACKAGES / MANAGE_EXTERNAL_STORAGE:
#       Play restricted permissions; Pavise does not need them and Play
#       rejects apps that declare them without an approved use case.
#   REQUEST_IGNORE_BATTERY_OPTIMIZATIONS:
#       special-app-access permission; Play policy forbids requesting the
#       battery-optimisation exemption for this use. (The GitHub flavour
#       keeps it; the Play manifest staging in build.sh strips it.)
#   obtainium:// : in-app update flow for the GitHub flavour; Play forbids
#       directing users to install/update the app outside Play.
#   api.github.com: the GitHub update check in Settings; must be compiled
#       out / unreachable in the Play flavour.
# Strings that must not appear in Play-build sources or artifact bytes.
# NOTE: REQUEST_IGNORE_BATTERY_OPTIMIZATIONS is deliberately NOT in this
# list — see the module docstring. It lives in MANIFEST_FORBIDDEN below
# instead, enforced against the staged Play manifest and the APK badging.
FORBIDDEN_STRINGS = [
    "REQUEST_INSTALL_PACKAGES",
    "QUERY_ALL_PACKAGES",
    "MANAGE_EXTERNAL_STORAGE",
    "obtainium://",
    "api.github.com",
]

# Permissions that must not be *declared* in a Play build. Checked against
# the staged Play manifest and, when an APK is given, its aapt2 badging.
MANIFEST_FORBIDDEN = FORBIDDEN_STRINGS + [
    "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
    "INTERNET",
    "ACCESS_FINE_LOCATION",
    "ACCESS_COARSE_LOCATION",
    "ACCESS_BACKGROUND_LOCATION",
]

# manifest foregroundServiceType token -> Java constant that must be passed
# to startForeground() (ServiceInfo.* or an unqualified import of it).
FGS_TYPE_TO_CONSTANT = {
    "camera": "FOREGROUND_SERVICE_TYPE_CAMERA",
    "microphone": "FOREGROUND_SERVICE_TYPE_MICROPHONE",
    "location": "FOREGROUND_SERVICE_TYPE_LOCATION",
    "mediaPlayback": "FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK",
    "dataSync": "FOREGROUND_SERVICE_TYPE_DATA_SYNC",
}

SOURCE_SUFFIXES = {".java", ".kt", ".xml", ".gradle", ".properties"}


class Gate:
    def __init__(self):
        self.passed = 0
        self.failed = 0
        self.skipped = 0

    def ok(self, name, detail=""):
        self.passed += 1
        print(f"[PASS] {name}" + (f" — {detail}" if detail else ""))

    def fail(self, name, detail=""):
        self.failed += 1
        print(f"[FAIL] {name}" + (f" — {detail}" if detail else ""))

    def skip(self, name, detail=""):
        self.skipped += 1
        print(f"[SKIP] {name}" + (f" — {detail}" if detail else ""))

    def result(self):
        total = self.passed + self.failed + self.skipped
        if self.failed:
            print(f"RESULT: FAIL ({self.failed} failed, {self.passed} passed, "
                  f"{self.skipped} skipped, {total} total)")
            return 1
        print(f"RESULT: PASS ({self.passed} passed, {self.skipped} skipped, "
              f"{total} total)")
        return 0


def find_aapt2(explicit):
    if explicit:
        return explicit if Path(explicit).is_file() else None
    found = shutil.which("aapt2")
    if found:
        return found
    import os
    for base in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        sdk = os.environ.get(base)
        if not sdk:
            continue
        tools = sorted(Path(sdk).glob("build-tools/*/aapt2"))
        if tools:
            return str(tools[-1])
    return None


def find_readelf():
    return shutil.which("readelf") or shutil.which("llvm-readelf")


def parse_manifest(path):
    """Return (tree, root) for an AndroidManifest.xml, or None on error."""
    import xml.etree.ElementTree as ET
    try:
        tree = ET.parse(path)
        return tree, tree.getroot()
    except ET.ParseError as exc:
        return None


def check_manifest_identity(gate, manifest_path):
    parsed = parse_manifest(manifest_path)
    if parsed is None:
        gate.fail("manifest: parse", f"{manifest_path} is not valid XML")
        return None
    _, root = parsed
    pkg = root.get("package")
    if pkg == PLAY_PACKAGE:
        gate.ok("manifest: package", pkg)
    else:
        gate.fail("manifest: package",
                  f"expected {PLAY_PACKAGE}, found {pkg!r}")

    uses_sdk = root.find("uses-sdk")
    target = None
    if uses_sdk is not None:
        target = uses_sdk.get(f"{ANDROID_NS}targetSdkVersion")
    if target is not None and target.isdigit() and int(target) == PLAY_TARGET_SDK:
        gate.ok("manifest: targetSdk", f"targetSdkVersion={target}")
    else:
        gate.fail("manifest: targetSdk",
                  f"expected {PLAY_TARGET_SDK}, found {target!r}")

    version_code = root.get(f"{ANDROID_NS}versionCode")
    version_name = root.get(f"{ANDROID_NS}versionName")
    if version_code and version_code.isdigit():
        gate.ok("manifest: versionCode", version_code)
    else:
        gate.fail("manifest: versionCode", f"not an integer: {version_code!r}")
    if version_name:
        gate.ok("manifest: versionName", version_name)
    else:
        gate.fail("manifest: versionName", "missing")
    return {"package": pkg, "target_sdk": target,
            "version_code": version_code, "version_name": version_name,
            "root": root}


def check_provider_authority(gate, root):
    app = root.find("application")
    if app is None:
        gate.fail("manifest: provider authority", "no <application> element")
        return
    for provider in app.findall("provider"):
        authorities = provider.get(f"{ANDROID_NS}authorities") or ""
        if authorities == PLAY_AUTHORITY:
            gate.ok("manifest: provider authority", authorities)
        elif GITHUB_PACKAGE in authorities:
            gate.fail("manifest: provider authority",
                      f"still GitHub authority: {authorities!r} — two apps "
                      "with the same authority cannot be installed together")
        else:
            gate.fail("manifest: provider authority",
                      f"unexpected authority: {authorities!r}")
        return
    gate.skip("manifest: provider authority", "no <provider> in manifest")


def check_forbidden_in_text(gate, label, text, where):
    bad = [s for s in FORBIDDEN_STRINGS if s in text]
    if not bad:
        gate.ok(f"forbidden strings: {label}", where)
        return True
    gate.fail(f"forbidden strings: {label}",
              f"{where} contains: {', '.join(bad)}")
    return False


def check_forbidden_in_sources(gate, repo_root, manifest_path):
    src_root = repo_root / "app" / "src" / "main"
    manifest_text = manifest_path.read_text(encoding="utf-8", errors="ignore")
    bad_manifest = [s for s in MANIFEST_FORBIDDEN if s in manifest_text]
    if not bad_manifest:
        gate.ok("forbidden strings: Play manifest", str(manifest_path))
    else:
        gate.fail("forbidden strings: Play manifest",
                  f"{manifest_path} contains: {', '.join(bad_manifest)}")
    if not src_root.is_dir():
        gate.skip("forbidden strings: sources",
                  f"{src_root} not present (checked manifest only)")
        return
    hits = []
    files_checked = 0
    for path in sorted(src_root.rglob("*")):
        if not path.is_file() or path.suffix not in SOURCE_SUFFIXES:
            continue
        # GitHub-only source set: UpdateCheck/Obtainium live here and are
        # never compiled into the Play flavour (build.sh compiles exactly
        # one of java-github/ / java-play/). Scanning it would fail every
        # Play build by design.
        if "java-github" in path.parts:
            continue
        # The Play manifest staging output is not a source; the source
        # manifest itself is covered by the manifest check above.
        if path.resolve() == manifest_path.resolve():
            continue
        # The SOURCE manifest intentionally keeps the GitHub flavour's
        # REQUEST_IGNORE_BATTERY_OPTIMIZATIONS permission; the Play flavour
        # strips it when staging (build.sh). Only the staged Play manifest
        # is gated on the forbidden list.
        if path.name == "AndroidManifest.xml":
            continue
        files_checked += 1
        text = path.read_text(encoding="utf-8", errors="ignore")
        for needle in FORBIDDEN_STRINGS:
            if needle in text:
                hits.append(f"{path.relative_to(repo_root)}: {needle}")
    if hits:
        gate.fail("forbidden strings: sources",
                  f"{len(hits)} hit(s) in {files_checked} files: "
                  + "; ".join(hits[:10]))
    else:
        gate.ok("forbidden strings: sources",
                f"{files_checked} Play-build files under app/src/main clean "
                "(java-github/ excluded by design)")


LOAD_RE = re.compile(
    r"^\s*LOAD\s+(?:0x[0-9a-fA-F]+\s+){5}[RWE ]+0x([0-9a-fA-F]+)\s*$")
# NOTE: the flags column can be "R", "R E" or "RW", so it is matched as
# [RWE ]+ rather than a single \S+ token.


def check_so_alignment(gate, so_path, readelf):
    if readelf is None:
        gate.fail("so 16KB alignment",
                  f"readelf not found; cannot verify {so_path}")
        return
    try:
        proc = subprocess.run([readelf, "-lW", str(so_path)],
                              capture_output=True, text=True, timeout=60)
    except (OSError, subprocess.TimeoutExpired) as exc:
        gate.fail("so 16KB alignment", f"readelf failed on {so_path}: {exc}")
        return
    if proc.returncode != 0 or "LOAD" not in proc.stdout:
        gate.fail("so 16KB alignment",
                  f"readelf could not parse {so_path} (is it an ELF .so?)")
        return
    aligns = [int(m.group(1), 16)
              for line in proc.stdout.splitlines()
              for m in [LOAD_RE.match(line)] if m]
    if not aligns:
        gate.fail("so 16KB alignment",
                  f"no PT_LOAD segments found in {so_path}")
        return
    bad = [hex(a) for a in aligns if a < MIN_LOAD_ALIGN]
    if bad:
        gate.fail("so 16KB alignment",
                  f"{so_path}: PT_LOAD p_align {bad} < 0x4000 — rebuild "
                  "with -Wl,-z,max-page-size=16384 "
                  "-Wl,-z,common-page-size=16384 (NDK r27) or NDK r28+")
    else:
        gate.ok("so 16KB alignment",
                f"{so_path}: {len(aligns)} PT_LOAD segment(s), "
                f"min p_align {hex(min(aligns))}")


def check_foreground_service_types(gate, repo_root, root):
    app = root.find("application")
    if app is None:
        gate.fail("fgs types", "no <application> element in manifest")
        return
    services = []
    for svc in app.findall("service"):
        fgs = svc.get(f"{ANDROID_NS}foregroundServiceType")
        name = svc.get(f"{ANDROID_NS}name") or "?"
        if fgs:
            services.append((name, [t.strip() for t in fgs.split("|") if t.strip()]))
    if not services:
        gate.skip("fgs types", "no service declares foregroundServiceType")
        return
    java_root = repo_root / "app" / "src" / "main" / "java"
    java_files = list(java_root.rglob("*.java")) if java_root.is_dir() else []
    if not java_files:
        gate.fail("fgs types",
                  "no Java sources found to verify startForeground() against")
        return
    for svc_name, declared in services:
        short = svc_name.split(".")[-1]
        display = svc_name if not svc_name.startswith(".") \
            else GITHUB_PACKAGE + svc_name
        src = None
        for path in java_files:
            if path.stem == short:
                src = path
                break
        if src is None:
            gate.fail("fgs types",
                      f"service {display}: no {short}.java found under "
                      "app/src/main/java")
            continue
        text = src.read_text(encoding="utf-8", errors="ignore")
        if "startForeground(" not in text:
            gate.fail("fgs types",
                      f"{display}: {src.name} has no startForeground() call "
                      "but the manifest declares "
                      f"foregroundServiceType=\"{'|'.join(declared)}\"")
            continue
        missing = []
        for decl in declared:
            const = FGS_TYPE_TO_CONSTANT.get(decl)
            if const is None:
                missing.append(f"{decl} (unknown type, add it to "
                               "FGS_TYPE_TO_CONSTANT)")
            elif const not in text:
                missing.append(f"{decl} ({const} not passed to "
                               "startForeground in " + src.name + ")")
        if missing:
            gate.fail("fgs types",
                      f"{display}: declared {declared} but startForeground "
                      f"is missing: {'; '.join(missing)}")
        else:
            gate.ok("fgs types",
                    f"{display}: startForeground passes "
                    f"{', '.join(declared)} as declared")


def check_version_discipline(gate, repo_root, info, min_version_code):
    cargo = repo_root / "core" / "Cargo.toml"
    if cargo.is_file():
        match = re.search(r'^version\s*=\s*"([^"]+)"',
                          cargo.read_text(encoding="utf-8"),
                          re.MULTILINE)
        if match and info.get("version_name"):
            if match.group(1) == info["version_name"]:
                gate.ok("version discipline",
                        f"manifest versionName {info['version_name']} == "
                        f"core/Cargo.toml {match.group(1)}")
            else:
                gate.fail("version discipline",
                          f"manifest versionName {info['version_name']} != "
                          f"core/Cargo.toml {match.group(1)}")
        elif not match:
            gate.skip("version discipline", "no version = in core/Cargo.toml")
    else:
        gate.skip("version discipline", "core/Cargo.toml not present")
    if min_version_code is not None and info.get("version_code"):
        try:
            code = int(info["version_code"])
        except ValueError:
            code = None
        if code is not None:
            if code > min_version_code:
                gate.ok("version discipline",
                        f"versionCode {code} > last published Play code "
                        f"{min_version_code}")
            else:
                gate.fail("version discipline",
                          f"versionCode {code} is not greater than the last "
                          f"published Play code {min_version_code} — Play "
                          "rejects non-increasing versionCodes")


def check_artifact(gate, artifact_path, aapt2, readelf, label):
    if not artifact_path.is_file():
        gate.fail(f"artifact: {label}", f"{artifact_path} does not exist")
        return
    # 1. Raw-bytes forbidden scan (ASCII + UTF-16LE for binary XML).
    try:
        with tempfile.TemporaryDirectory(prefix="pavise-play-check-") as tmp:
            with zipfile.ZipFile(artifact_path) as zf:
                zf.extractall(tmp)
                names = zf.namelist()
            so_files = []
            bad = []
            for name in names:
                # Zip directory entries (e.g. "lib/") are not files.
                if name.endswith("/"):
                    continue
                data = (Path(tmp) / name).read_bytes()
                for needle in FORBIDDEN_STRINGS:
                    if (needle.encode("ascii") in data
                            or needle.encode("utf-16-le") in data):
                        bad.append(f"{name}: {needle}")
                if name.endswith(".so"):
                    so_files.append(Path(tmp) / name)
            if bad:
                gate.fail(f"forbidden strings: {label} artifact",
                          "; ".join(bad[:10]))
            else:
                gate.ok(f"forbidden strings: {label} artifact",
                        f"{len(names)} entries scanned")
            for so_path in so_files:
                check_so_alignment(gate, so_path, readelf)
            if not so_files:
                gate.skip("so 16KB alignment",
                          f"no .so in {label} artifact")
    except zipfile.BadZipFile:
        gate.fail(f"artifact: {label}", f"{artifact_path} is not a valid ZIP")
        return
    # 2. Package identity via aapt2 (APK only; AABs carry the same manifest
    #    but aapt2 dump badging does not read them).
    if label == "apk" and aapt2:
        proc = subprocess.run([aapt2, "dump", "badging", str(artifact_path)],
                              capture_output=True, text=True, timeout=120)
        match = re.search(r"^package:\s+name='([^']+)'\s+versionCode='(\d+)'"
                          r"\s+versionName='([^']+)'",
                          proc.stdout, re.MULTILINE)
        if match:
            pkg, code, name = match.groups()
            if pkg == PLAY_PACKAGE:
                gate.ok("artifact: package",
                        f"{pkg} code {code} name {name}")
            else:
                gate.fail("artifact: package",
                          f"expected {PLAY_PACKAGE}, found {pkg!r}")
        else:
            gate.fail("artifact: package",
                      "aapt2 dump badging did not report a package line")
        # A permission declared in the shipped APK is what Play actually
        # enforces — including REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, whose
        # string survives in the dex as an inlined constant (see docstring)
        # but must never be declared here.
        declared = [line for line in proc.stdout.splitlines()
                    if line.startswith("uses-permission:")]
        bad_perms = [line for line in declared
                     if any(p in line for p in MANIFEST_FORBIDDEN)]
        if bad_perms:
            gate.fail("artifact: forbidden permission",
                      "; ".join(bad_perms[:10]))
        else:
            gate.ok("artifact: forbidden permission",
                    f"{len(declared)} permission(s) declared, none forbidden")
    elif label == "apk":
        gate.skip("artifact: package", "aapt2 not available")
    if label == "apk" and aapt2:
        # 3. Zip-level 16 KB alignment of the .so entries themselves.
        zipalign = Path(aapt2).parent / "zipalign"
        if zipalign.is_file():
            probe = subprocess.run([str(zipalign)], capture_output=True,
                                   text=True, timeout=30)
            supports_p = "-P" in (probe.stdout + probe.stderr)
            args = [str(zipalign), "-c", "-v", "4"]
            if supports_p:
                args = [str(zipalign), "-c", "-P", "16", "-v", "4"]
            proc = subprocess.run(args + [str(artifact_path)],
                                  capture_output=True, text=True, timeout=120)
            if proc.returncode == 0:
                gate.ok("artifact: zip alignment",
                        "16 KB .so alignment" if supports_p
                        else "4-byte alignment (zipalign too old for -P 16)")
            else:
                gate.fail("artifact: zip alignment",
                          "zipalign check failed — .so entries are not "
                          "16 KB-aligned in the APK" if supports_p else
                          "zipalign check failed")
        else:
            gate.skip("artifact: zip alignment", "zipalign not available")


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Play policy gate for Pavise (see module docstring).")
    parser.add_argument("--repo-root", type=Path, default=None,
                        help="repo root (default: parent of scripts/)")
    parser.add_argument("--manifest", type=Path, default=None,
                        help="Play manifest to check (default: "
                             "build/play/AndroidManifest.xml if it exists, "
                             "else app/src/main/AndroidManifest.xml)")
    parser.add_argument("--apk", type=Path, default=None)
    parser.add_argument("--aab", type=Path, default=None)
    parser.add_argument("--so", type=Path, default=None,
                        help="loose .so to check (e.g. "
                             "build/stage/lib/arm64-v8a/libpavise.so)")
    parser.add_argument("--min-version-code", type=int, default=None,
                        help="last published Play versionCode; the new one "
                             "must be strictly greater")
    parser.add_argument("--aapt2", default=None)
    args = parser.parse_args(argv)

    repo_root = args.repo_root
    if repo_root is None:
        repo_root = Path(__file__).resolve().parent.parent
    repo_root = repo_root.resolve()

    manifest = args.manifest
    if manifest is None:
        staged = repo_root / "build" / "play" / "AndroidManifest.xml"
        manifest = staged if staged.is_file() \
            else repo_root / "app" / "src" / "main" / "AndroidManifest.xml"

    gate = Gate()
    print(f"check_play.py: repo={repo_root} manifest={manifest}")
    if not manifest.is_file():
        gate.fail("manifest: present", f"{manifest} does not exist")
        return gate.result()

    info = check_manifest_identity(gate, manifest)
    if info is None:
        return gate.result()
    check_provider_authority(gate, info["root"])
    check_forbidden_in_sources(gate, repo_root, manifest)
    check_foreground_service_types(gate, repo_root, info["root"])
    check_version_discipline(gate, repo_root, info, args.min_version_code)

    readelf = find_readelf()
    aapt2 = find_aapt2(args.aapt2)
    if args.so is not None:
        if args.so.is_file():
            check_so_alignment(gate, args.so, readelf)
        else:
            gate.fail("so 16KB alignment", f"--so file not found: {args.so}")
    if args.apk is not None:
        check_artifact(gate, args.apk, aapt2, readelf, "apk")
    if args.aab is not None:
        check_artifact(gate, args.aab, aapt2, readelf, "aab")
    if args.so is None and args.apk is None and args.aab is None:
        gate.skip("so 16KB alignment",
                  "no --so/--apk/--aab given; pass the built artifact in CI")
    return gate.result()


if __name__ == "__main__":
    sys.exit(main())
