"""Build a local unsigned Android UI sample for independent export tests. No runtime permissions."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

PACKAGE = "dev.kniv001.workbench.exportprobe"
NS = 'xmlns:android="http://schemas.android.com/apk/res/android"'
OUTPUT = Path(__file__).resolve().parents[1] / ".gradle" / "export-probe.apk"


def main():
    sdk = Path(os.environ["ANDROID_HOME"])
    tools = sdk / "build-tools/36.0.0"
    android = sdk / "platforms/android-36/android.jar"
    aapt = tools / ("aapt2.exe" if os.name == "nt" else "aapt2")
    d8 = tools / "lib/d8.jar"
    package_path = PACKAGE.replace(".", "/")
    with tempfile.TemporaryDirectory() as folder:
        work = Path(folder)

        def put(name, value):
            path = work / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(value, encoding="utf-8")

        def run(*args):
            subprocess.run(args, cwd=work, check=True)

        put("AndroidManifest.xml", f"""<manifest {NS} package="{PACKAGE}" android:versionCode="1">
            <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
            <application android:label="Workbench Probe" android:allowBackup="false"
                    android:theme="@android:style/Theme.Material.NoActionBar">
                <activity android:name=".Main" android:exported="true">
                    <intent-filter><action android:name="android.intent.action.MAIN"/>
                        <category android:name="android.intent.category.LAUNCHER"/></intent-filter>
                </activity>
            </application></manifest>""")
        put("res/values/size.xml", '<resources><dimen name="tile_size">32dp</dimen></resources>')
        put("res/drawable/tile.xml", f"""<shape {NS} android:shape="rectangle">
            <solid android:color="#77E0BF"/><corners android:radius="9dp"/></shape>""")
        put("res/layout/main.xml", f"""<LinearLayout {NS} android:layout_width="match_parent"
            android:layout_height="match_parent" android:background="#11161B" android:gravity="center"
            android:orientation="vertical" android:padding="24dp">
            <TextView android:layout_width="wrap_content" android:layout_height="wrap_content"
                android:text="WORKBENCH   /   APK" android:letterSpacing="0.16" android:textColor="#77E0BF"
                android:textSize="12sp" android:textStyle="bold" android:layout_marginBottom="18dp"/>
            <TextView android:layout_width="wrap_content" android:layout_height="wrap_content"
                android:text="资源预览" android:textColor="#F9FAFB" android:textSize="30sp"
                android:textStyle="bold" android:layout_marginBottom="34dp"/>
            <View android:id="@+id/tile" android:layout_width="@dimen/tile_size"
                android:layout_height="@dimen/tile_size" android:background="@drawable/tile"/>
            <TextView android:id="@+id/size" android:layout_width="wrap_content"
                android:layout_height="wrap_content" android:layout_marginTop="20dp"
                android:textColor="#ECEFF2" android:textSize="22sp"/>
            <Button android:id="@+id/tap" android:layout_width="wrap_content" android:layout_height="wrap_content"
                android:paddingHorizontal="22dp" android:layout_marginTop="32dp" android:textColor="#11161B"
                android:backgroundTint="#77E0BF" android:text="点按测试"/>
        </LinearLayout>""")
        put("Main.java", """package dev.kniv001.workbench.exportprobe;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

public class Main extends Activity {
    int clicks;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.main);
        final View tile = findViewById(R.id.tile);
        final TextView text = findViewById(R.id.size);
        final TextView button = findViewById(R.id.tap);
        final float density = getResources().getDisplayMetrics().density;
        tile.post(new Runnable() {
            public void run() {
                text.setText(Math.round(tile.getWidth() / density) + " × " +
                        Math.round(tile.getHeight() / density) + " dp");
            }
        });
        button.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                button.setText("已响应 " + (++clicks) + " 次");
            }
        });
    }
}""")
        run(aapt, "compile", "--dir", "res", "-o", "res.zip")
        run(aapt, "link", "--manifest", "AndroidManifest.xml", "-I", android, "--java", ".",
            "res.zip", "-o", "sample.apk")
        run("javac", "-encoding", "UTF-8", "--release", "11", "-classpath", android, "-d", ".",
            "Main.java", package_path + "/R.java")
        run("java", "-cp", d8, "com.android.tools.r8.D8", "--min-api", "26", "--lib", android,
            *sorted((work / package_path).glob("*.class")))
        with zipfile.ZipFile(work / "sample.apk", "a") as archive:
            archive.write(work / "classes.dex", "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
        OUTPUT.parent.mkdir(exist_ok=True)
        shutil.copyfile(work / "sample.apk", OUTPUT)
        print(OUTPUT)


if __name__ == "__main__":
    main()
