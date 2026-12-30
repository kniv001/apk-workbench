"""Recreate the two test-only ELF metadata fixtures with Android NDK r29."""
import argparse
from pathlib import Path
import subprocess
import sys

SOURCE = b"""
int Java_dev_probe_Palette_tone(void *env, void *owner, int color) { return color; }
int palette_version(void) { return 1; }
"""
OUT = Path(__file__).resolve().parents[1] / "app/src/androidTest/assets"


def build(ndk):
    host = {"win32": "windows", "darwin": "darwin", "linux": "linux"}[sys.platform]
    clang = ndk / "toolchains/llvm/prebuilt" / (host + "-x86_64") / "bin/clang"
    for arch, bits in [("armv7a", 32), ("aarch64", 64)]:
        target = "armv7a-linux-androideabi26" if bits == 32 else arch + "-linux-android26"
        subprocess.run([
            str(clang), "--target=" + target, "-x", "c", "-", "-shared", "-fPIC",
            "-O2", "-nostdlib", "-fno-ident", "-Wl,--build-id=none,--strip-all",
            "-Wl,-soname,libpalette.so,--no-as-needed", "-lm", "-lc",
            "-o", str(OUT / f"palette{bits}.elf"),
        ], input=SOURCE, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ndk", type=Path, help="NDK root directory")
    build(parser.parse_args().ndk)
