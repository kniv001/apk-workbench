"""Create a developer-owned runnable multi-DEX APK. No runtime permissions or signing material."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/androidTest/assets"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--flow", action="store_true", help="Build the branch and invoke sample")
    mode.add_argument("--dispatch", action="store_true", help="Build the three-DEX switch and catch sample")
    mode.add_argument("--large", type=int, metavar="CLASSES", help="Add 1..5000 payload classes to classes2.dex")
    parser.add_argument("--stored", action="store_true", help="Store the generated DEX without compression")
    args = parser.parse_args()
    if args.large is not None and not 1 <= args.large <= 5000:
        parser.error("--large expects 1..5000")
    if args.stored and not args.large:
        parser.error("--stored requires --large")
    flow = args.flow
    prefix = "large" if args.large else "dispatch" if args.dispatch else "flow" if flow else "method"
    package = f"dev.kniv001.workbench.{prefix}probe"
    target = ASSETS / f"{prefix}-probe.apk"
    if args.large:
        suffix = "stored" if args.stored else "compressed"
        target = ROOT / ".gradle" / "large-dex" / f"probe-{args.large}-{suffix}.apk"
    sdk = Path(os.environ["ANDROID_HOME"])
    tools = sdk / "build-tools/36.0.0"
    android = sdk / "platforms/android-36/android.jar"
    aapt = tools / ("aapt2.exe" if os.name == "nt" else "aapt2")
    with tempfile.TemporaryDirectory() as folder:
        work = Path(folder)

        def run(*args):
            subprocess.run(args, cwd=work, check=True)

        (work / "AndroidManifest.xml").write_text(f"""<manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="{package}" android:versionCode="1">
            <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
            <application android:label="{prefix.title()} Probe" android:allowBackup="false"
                android:theme="@android:style/Theme.Material.NoActionBar">
                <activity android:name=".Main" android:exported="true">
                    <intent-filter><action android:name="android.intent.action.MAIN"/>
                        <category android:name="android.intent.category.LAUNCHER"/></intent-filter>
                </activity>
            </application></manifest>""", encoding="utf-8")
        run(aapt, "link", "--manifest", "AndroidManifest.xml", "-I", android, "-o", "sample.apk")
        display = r"""Calculator.title() + "\n\nchoose(6) = " + Calculator.choose(6)
            + "\nchoose(0) = " + Calculator.choose(0)
            + "\nchoose(-3) = " + Calculator.choose(-3)
            + "\nscore() = " + Calculator.score()""" if flow else r"""Calculator.title() + "\n\nscore(6) = " + Calculator.score(6)
            + "\nscore() = " + Calculator.score()"""
        if args.dispatch:
            display = r'''"Dispatch Probe\n"''' + "".join(
                rf' + "\nroute({n}) = " + Calculator.route({n})' for n in (0, 1, 2, -3, 99, 9))
            display += r' + "\nscore() = " + Calculator.score()'
        (work / "Main.java").write_text(f"package {package};" + """
import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
public class Main extends Activity {
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        TextView label = new TextView(this);
        label.setGravity(17);
        label.setTextSize(24);
        label.setText(""" + display + """);
        setContentView(label);
    }
}""", encoding="utf-8")
        methods = """
    public static int choose(int n) { return n < 0 ? 0 : score(n); }
    public static int twice(int n) { return 2 * n; }
    public static String echo(String s) { return s; }
    public static void noop() {}
    public int next(int n) { return n + 1; }
    private int prior(int n) { return n - 1; }
    public int both(int n) { return next(prior(n)); }
""" if flow else "    public static int choose(int n) { return n < 0 ? 0 : n; }"
        classes = ["Main", "Calculator"]
        if args.dispatch:
            classes.append("Worker")
            (work / "Worker.java").write_text(f"package {package};" + """
public class Worker {
    public static long scale(long x) { return x * 2; }
    public static double scale(double x) { return x * 1.5; }
    public static long split(long x) { return 84L / x; }
    static long local(long x) { return x; }
    public static long combine(long a, double b, long c) { return a + (long)b + c; }
}""", encoding="utf-8")
            methods = """
    public static long route(int n) { return (long)n; }
    public static long legacy(int n) {
        try { return Worker.split(n); }
        catch (ArithmeticException e) { return -8L; }
    }
    public static int keys(int n) {
        switch(n) { case -1: return 3; case 40: return 2; case 91: return 0; default: return 1; }
    }
    public static long copy(long n) { return n; }
    public static double ratio(double n) { return n; }
"""
        (work / "Calculator.java").write_text(f"package {package};" + """
public class Calculator {
    public static int score(int n) { return n + 2; }
    public static int score() { return 42; }
    public static String title() { return "Method Probe"; }
""" + methods + """
    public static native int external();
}""", encoding="utf-8")
        run("javac", "--release", "11", "-classpath", android, "-d", ".", *(cls + ".java" for cls in classes))
        if args.large:
            # Real, distinct classes and referenced constants. No trailing padding or fake DEX headers.
            with (work / "Payload.java").open("w", encoding="utf-8") as payload:
                print(f"package {package};", file=payload)
                for i in range(args.large):
                    value = hashlib.shake_256(str(i).encode("ascii")).hexdigest(960)
                    print(f'class Payload{i:04d} {{ static String text() {{ return "{value}"; }} }}', file=payload)
            run("javac", "--release", "11", "-g:none", "-d", ".", "Payload.java")
            with zipfile.ZipFile(work / "secondary.jar", "w") as jar:
                folder = work / package.replace(".", "/")
                for item in sorted(folder.glob("*.class")):
                    if item.name != "Main.class":
                        jar.write(item, item.relative_to(work))
        with zipfile.ZipFile(work / "sample.apk", "a") as archive:
            for number, cls in enumerate(classes, 1):
                dex = "classes.dex" if number == 1 else f"classes{number}.dex"
                run("java", "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--min-api", "26",
                    "--lib", android, "secondary.jar" if args.large and number == 2 else
                    package.replace(".", "/") + "/" + cls + ".class")
                archive.write(work / "classes.dex", dex, compress_type=zipfile.ZIP_STORED if args.stored else zipfile.ZIP_DEFLATED)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(work / "sample.apk", target)
        print(target)


if __name__ == "__main__":
    main()
