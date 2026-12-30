"""Rebuild the non-executable resource fixture with Android SDK 36 and AAPT2."""
import os
from pathlib import Path
import struct
import sys
import subprocess
import tempfile
import zipfile
import zlib

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "app/src/androidTest/assets/resource-probe.apk"
NS = 'xmlns:android="http://schemas.android.com/apk/res/android"'
IDS = {"drawable/mark": "0x7f010000", "drawable/linked": "0x7f010001",
       "drawable/shortcut": "0x7f010002", "mipmap/mark": "0x7f020000"}


def swatch(rgb):
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))
    header = struct.pack(">2I5B", 24, 24, 8, 2, 0, 0, 0)
    rows = (b"\0" + bytes.fromhex(rgb) * 24) * 24
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header)
            + chunk(b"IDAT", zlib.compress(rows, 9)) + chunk(b"IEND", b""))


def main():
    editing = "--edit" in sys.argv
    output = APK.with_name("edit-probe.apk") if editing else APK
    sdk = Path(os.environ["ANDROID_HOME"])
    tool = sdk / "build-tools/36.0.0" / ("aapt2.exe" if os.name == "nt" else "aapt2")
    filters = """<intent-filter><action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/></intent-filter>"""
    manifest = f"""<manifest {NS} package="dev.probe.icons" android:versionCode="8" android:versionName="1.2">
        <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
        <application android:label="Icon Probe" android:icon="@drawable/mark" android:hasCode="false">
          <activity android:name=".Main" android:exported="true" android:icon="@drawable/mark">{filters}</activity>
          <activity-alias android:name=".Alternate" android:targetActivity=".Main"
              android:exported="true" android:icon="@mipmap/mark">{filters}</activity-alias>
          <activity-alias android:name=".Shortcut" android:targetActivity=".Main"
              android:exported="true" android:icon="@drawable/shortcut">{filters}</activity-alias>
        </application></manifest>"""
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)

        def put(name, value):
            path = work / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(value if isinstance(value, bytes) else value.encode("utf-8"))

        put("AndroidManifest.xml", manifest)
        put("ids.txt", "".join(f"dev.probe.icons:{name} = {rid}\n" for name, rid in IDS.items()))
        put("res/drawable/linked.xml", f'<bitmap {NS} android:src="@drawable/mark"/>')
        put("res/values/alias.xml", '<resources><item type="drawable" name="shortcut">@drawable/linked</item></resources>')
        if editing:
            put("res/values/edits.xml", """<resources>
                <dimen name="notification_action_icon_size">32dp</dimen>
                <color name="accent">#FF113355</color>
                </resources>""")
            for name in ("first", "second"):
                put(f"res/layout/{name}.xml", f"""<ImageView {NS}
                    android:layout_width="@dimen/notification_action_icon_size"
                    android:layout_height="@dimen/notification_action_icon_size"
                    android:padding="4dp"
                    android:src="@drawable/mark"/>""")
        for kind in ("drawable", "mipmap"):
            for density, color in (("mdpi", "2686de"), ("xhdpi", "18a478")):
                put(f"res/{kind}-{density}/mark.png", swatch(color))
        subprocess.run([tool, "compile", "--dir", "res", "-o", "compiled.zip"], cwd=work, check=True)
        subprocess.run([tool, "link", "--manifest", "AndroidManifest.xml", "--stable-ids", "ids.txt",
                        "-I", sdk / "platforms/android-36/android.jar", "compiled.zip", "-o", "linked.apk"],
                       cwd=work, check=True)
        with zipfile.ZipFile(work / "linked.apk") as package:
            files = {name: package.read(name) for name in package.namelist()}
        table = files.pop("resources.arsc")
        # Redirect both names to the same extensionless entry. Keep all pool offsets fixed.
        for path in list(files):
            if not path.endswith(".png"):
                continue
            dest = "res/green" if "-xhdpi" in path else "res/blue"
            old = bytes([len(path)] * 2) + path.encode() + b"\0"
            new = bytes([len(dest)] * 2) + dest.encode() + b"\0"
            if table.count(old) != 1:
                raise ValueError(path)
            table = table.replace(old, new.ljust(len(old), b"\0"))
            files[dest] = files.pop(path)
        files["resources.arsc"] = table
        APK.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(output, "w") as out:
            for path, data in sorted(files.items()):
                out.writestr(zipfile.ZipInfo(path), data)
    subprocess.run([tool, "dump", "resources", output], check=True)


if __name__ == "__main__":
    main()
