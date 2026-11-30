"""Verify every undefined symbol in libpavise.so is provided by one of its NEEDED libs.

Catches the class of bug where the .so builds fine but dlopen() fails on the device
with "undefined symbol: ...".

    python3 check_symbols.py [path/to/libpavise.so]
"""
import glob
import os
import subprocess
import sys

TRIPLE = os.environ.get("TRIPLE", "aarch64-linux-android")
API = os.environ.get("API_LEVEL", "34")

SDK = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME") \
    or os.path.expanduser("~/android-sdk")
NDK = os.environ.get("ANDROID_NDK_HOME") or (sorted(glob.glob(os.path.join(SDK, "ndk", "*"))) or [""])[-1]

if not NDK:
    sys.exit("cannot locate the NDK: set ANDROID_NDK_HOME or ANDROID_SDK_ROOT")

HOST = "linux-x86_64"
READELF = os.path.join(NDK, "toolchains/llvm/prebuilt", HOST, "bin/llvm-readelf")
SYSROOT_LIBS = os.path.join(NDK, "toolchains/llvm/prebuilt", HOST,
                            "sysroot/usr/lib", TRIPLE, API)

SO = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
    os.path.dirname(os.path.abspath(__file__)),
    "core", "target", TRIPLE, "release", "libpavise.so")


def dynsyms(path):
    out = subprocess.run([READELF, "-sW", "--dyn-syms", path],
                         capture_output=True, text=True).stdout
    defined, undefined = set(), set()
    for line in out.splitlines():
        parts = line.split()
        if len(parts) < 8 or not parts[0].endswith(":"):
            continue
        # Num: Value Size Type Bind Vis Ndx Name
        try:
            ndx, name = parts[6], parts[7]
        except IndexError:
            continue
        name = name.split("@")[0]
        if ndx == "UND":
            undefined.add(name)
        else:
            defined.add(name)
    return defined, undefined


def needed(path):
    out = subprocess.run([READELF, "-d", path], capture_output=True, text=True).stdout
    libs = []
    for line in out.splitlines():
        if "NEEDED" in line and "[" in line:
            libs.append(line.split("[")[1].split("]")[0])
    return libs


if not os.path.isfile(SO):
    sys.exit(f"no such file: {SO}")

_, undef = dynsyms(SO)
deps = needed(SO)
print(os.path.basename(SO))
print("  NEEDED: " + ", ".join(deps))
print(f"  undefined symbols: {len(undef)}")

provided = set()
missing_libs = []
for dep in deps:
    cands = glob.glob(os.path.join(SYSROOT_LIBS, dep)) + \
        glob.glob(os.path.join(SYSROOT_LIBS, "**", dep), recursive=True)
    if not cands:
        missing_libs.append(dep)
        continue
    d, _ = dynsyms(cands[0])
    provided |= d

unresolved = sorted(undef - provided)
print(f"  resolved by NEEDED libs: {len(undef) - len(unresolved)}")
if missing_libs:
    print(f"  WARNING: could not locate {missing_libs} in sysroot")
if unresolved:
    print(f"\n  FAIL: {len(unresolved)} unresolved symbol(s):")
    for s in unresolved[:40]:
        print("   ", s)
    sys.exit(1)
print("\n  PASS: every undefined symbol resolves against a declared dependency")
