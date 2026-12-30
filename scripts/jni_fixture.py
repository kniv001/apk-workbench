"""Rebuild the test-only JNI declaration/export fixtures with SDK 36, JDK 17 and NDK r29."""
from pathlib import Path
import argparse
import os
import subprocess
import sys
import tempfile

OUT = Path(__file__).resolve().parents[1] / "app/src/androidTest/assets"
JAVA = """package dev.probe;
public class Bridge {
    public static native int tone(int color);
    public native String tone(String label);
    public native void reset_all(byte[] bytes);
    public native int blend(int x);
    public native int blend(long x);
    public native boolean registered();
    public native int dataOnly();
    public int local() { return 1; }
}
"""
# The short, ambiguous blend name and the data symbol are intentional negative controls.
# These files supply metadata only. No native code is installed or called.
C = b"""
int Java_dev_probe_Bridge_tone__I(void *env, void *type, int i) { return i; }
void *Java_dev_probe_Bridge_tone__Ljava_lang_String_2(void *env, void *self, void *s) { return s; }
void Java_dev_probe_Bridge_reset_1all___3B(void *env, void *self, void *bytes) {}
int Java_dev_probe_Bridge_blend(void) { return 0; }
int Java_dev_probe_Bridge_dataOnly = 1;
void Java_dev_probe_Other_unpaired(void) {}
"""


def build(ndk):
    sdk = Path(os.environ["ANDROID_HOME"])
    host = {"win32": "windows", "darwin": "darwin", "linux": "linux"}[sys.platform]
    clang = ndk / "toolchains/llvm/prebuilt" / (host + "-x86_64") / "bin/clang"
    OUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp:
        (Path(tmp) / "Bridge.java").write_text(JAVA, encoding="utf-8")
        subprocess.run(["javac", "--release", "11", "-d", ".", "Bridge.java"], cwd=tmp, check=True)
        subprocess.run(["java", "-cp", sdk / "build-tools/36.0.0/lib/d8.jar", "com.android.tools.r8.D8",
                        "--min-api", "26", "--lib", sdk / "platforms/android-36/android.jar",
                        "dev/probe/Bridge.class"], cwd=tmp, check=True)
        (OUT / "jni-probe.dex").write_bytes((Path(tmp) / "classes.dex").read_bytes())
    for bits, target in [(32, "armv7a-linux-androideabi26"), (64, "aarch64-linux-android26")]:
        subprocess.run([str(clang), "--target=" + target, "-x", "c", "-", "-shared", "-fPIC",
                        "-O2", "-nostdlib", "-fno-ident", "-Wl,--build-id=none,--strip-all",
                        "-Wl,-soname,libbridge.so", "-o", str(OUT / f"jni{bits}.elf")], input=C, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ndk", type=Path)
    build(parser.parse_args().ndk)
