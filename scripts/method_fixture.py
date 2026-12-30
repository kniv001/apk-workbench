"""Create a developer-owned runnable multi-DEX APK. No runtime permissions or signing material."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
TARGET = ROOT / "app/src/androidTest/assets/method-probe.apk"
PACKAGE = "dev.kniv001.workbench.methodprobe"


def main():
    sdk = Path(os.environ["ANDROID_HOME"])
    tools = sdk / "build-tools/36.0.0"
    android = sdk / "platforms/android-36/android.jar"
    aapt = tools / ("aapt2.exe" if os.name == "nt" else "aapt2")
    with tempfile.TemporaryDirectory() as folder:
        work = Path(folder)

        def run(*args):
            subprocess.run(args, cwd=work, check=True)

        (work / "AndroidManifest.xml").write_text(f"""<manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="{PACKAGE}" android:versionCode="1">
            <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
            <application android:label="Method Probe" android:allowBackup="false"
                android:theme="@android:style/Theme.Material.NoActionBar">
                <activity android:name=".Main" android:exported="true">
                    <intent-filter><action android:name="android.intent.action.MAIN"/>
                        <category android:name="android.intent.category.LAUNCHER"/></intent-filter>
                </activity>
            </application></manifest>""", encoding="utf-8")
        run(aapt, "link", "--manifest", "AndroidManifest.xml", "-I", android, "-o", "sample.apk")
        (work / "Main.java").write_text(f"package {PACKAGE};" + """
import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
public class Main extends Activity {
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        TextView label = new TextView(this);
        label.setGravity(17);
        label.setTextSize(24);
        label.setText(Calculator.title() + "\\n\\nscore(6) = " + Calculator.score(6)
            + "\\nscore() = " + Calculator.score());
        setContentView(label);
    }
}""", encoding="utf-8")
        (work / "Calculator.java").write_text(f"package {PACKAGE};" + """
public class Calculator {
    public static int score(int n) { return n + 2; }
    public static int score() { return 42; }
    public static String title() { return "Method Probe"; }
    public static int choose(int n) { return n < 0 ? 0 : n; }
    public static native int external();
}""", encoding="utf-8")
        run("javac", "--release", "11", "-classpath", android, "-d", ".", "Main.java", "Calculator.java")
        with zipfile.ZipFile(work / "sample.apk", "a") as archive:
            for cls, dex in (("Main", "classes.dex"), ("Calculator", "classes2.dex")):
                run("java", "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--min-api", "26",
                    "--lib", android, PACKAGE.replace(".", "/") + "/" + cls + ".class")
                archive.write(work / "classes.dex", dex, compress_type=zipfile.ZIP_DEFLATED)
        TARGET.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(work / "sample.apk", TARGET)
        print(TARGET)


if __name__ == "__main__":
    main()
