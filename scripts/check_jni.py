"""Check that every `native` declaration in NativeBridge.java has a matching
exported JNI symbol in libpavise.so, and vice versa.

A missing export is an UnsatisfiedLinkError at class-init time on the device — the
kind of failure that only shows up when the APK is actually run.

    python3 scripts/check_jni.py path/to/libpavise.so
"""
import glob
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.path.join(ROOT, "app/src/main/java/com/pavise/dashcam/NativeBridge.java")
# JNI mangles the class name with underscores, not slashes.
CLASS = "com_pavise_dashcam_NativeBridge"

SDK = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME") \
    or os.path.expanduser("~/android-sdk")
NDK = os.environ.get("ANDROID_NDK_HOME") or (sorted(glob.glob(os.path.join(SDK, "ndk", "*"))) or [""])[-1]
READELF = os.path.join(NDK, "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf")

SO = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
    ROOT, "core/target/aarch64-linux-android/release/libpavise.so")

source = open(JAVA, encoding="utf-8").read()
declared = set(re.findall(r"\bnative\s+[\w.<>\[\]]+\s+(native\w+)\s*\(", source))
expected = {f"Java_{CLASS}_{n}" for n in declared}

out = subprocess.run([READELF, "--dyn-syms", SO], capture_output=True, text=True).stdout
exported = set(re.findall(r"Java_com_pavise_dashcam_\w+", out))

print(f"declared in Java: {len(declared)}")
for n in sorted(declared):
    print("  ", n)
print(f"exported by {os.path.basename(SO)}: {len(exported)}")

missing = sorted(expected - exported)
extra = sorted(exported - expected)

for s in missing:
    print(f"  MISSING export: {s}")

if extra:
    print("  note — exported but not declared (dead code or a stale name):")
    for s in extra:
        print("   ", s)

if missing:
    sys.exit(f"\nFAIL: {len(missing)} native method(s) have no JNI export")

print("\nPASS: every Java native method has an exported JNI symbol")
