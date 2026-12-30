"""Compile developer-owned DEX fixtures with SDK build tools. Only the test DEX is tracked."""
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PROBE = ROOT / "app/src/androidTest/assets/browse-probe.dex"


def main():
    sdk = Path(os.environ["ANDROID_HOME"])
    d8 = sdk / "build-tools/36.0.0/lib/d8.jar"
    with tempfile.TemporaryDirectory() as folder:
        work = Path(folder)

        def compile_type(name, text):
            (work / (name + ".java")).write_text("package dev.probe; " + text, encoding="utf-8")
            subprocess.run(["javac", "-encoding", "UTF-8", "--release", "11", "-d", ".", name + ".java"],
                           cwd=work, check=True)
            subprocess.run(["java", "-cp", d8, "com.android.tools.r8.D8", "--min-api", "26",
                            "--lib", sdk / "platforms/android-36/android.jar", "dev/probe/" + name + ".class"],
                           cwd=work, check=True)
            return (work / "classes.dex").read_bytes()

        primary = compile_type("Palette", """public class Palette implements Runnable {
            public static final String LABEL = "山海🌊";
            private int shade;
            public void run() { shade++; }
            public int tone(int value) { return value + shade; }
            public String tone(String value) { return LABEL + value; }
        }""")
        PROBE.parent.mkdir(parents=True, exist_ok=True)
        PROBE.write_bytes(primary)
        sample = ROOT / ".gradle/export-probe.apk"
        if sample.is_file():
            second = compile_type("Label", "public class Label { public boolean ready() { return true; } }")
            out = ROOT / ".gradle/dex-browser.apk"
            with zipfile.ZipFile(sample) as base, zipfile.ZipFile(out, "w") as apk:
                for item in base.namelist():
                    if item != "classes.dex":
                        apk.writestr(item, base.read(item))
                apk.writestr("classes.dex", primary)
                apk.writestr("classes2.dex", second, compress_type=zipfile.ZIP_DEFLATED)
                apk.writestr("assets/truncated.dex", primary[:115])
            print(out)


if __name__ == "__main__":
    main()
