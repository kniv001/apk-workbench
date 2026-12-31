"""Build a local static-analysis fixture. Run dex_access_fixture.py --mixed first."""
from pathlib import Path
from shutil import copyfileobj
from zipfile import ZIP_DEFLATED, ZipFile

ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "app/src/androidTest/assets"
LARGE = ROOT / ".gradle/large-dex"


def main():
    target = LARGE / "impact-probe.apk"
    with (ZipFile(LARGE / "access-compressed-mixed.apk") as heavy,
          ZipFile(ASSETS / "edit-probe.apk") as resources,
          ZipFile(ASSETS / "links-probe.apk") as code,
          ZipFile(target, "w", compression=ZIP_DEFLATED) as out):
        for name in resources.namelist():
            out.writestr(name, resources.read(name))
        # The calculator and the worker sort into different DEX segments.
        for name in ("classes.dex", "classes2.dex", "classes3.dex"):
            out.writestr(name, code.read(name))
        out.write(ASSETS / "browse-probe.dex", "classes4.dex")
        out.write(ASSETS / "jni-probe.dex", "classes5.dex")
        with ZipFile(ASSETS / "method-probe.apk") as filler:
            out.writestr("classes6.dex", filler.read("classes2.dex"))
        for i in (2, 3):
            with heavy.open(f"classes{i}.dex") as source, out.open(f"classes{i + 5}.dex", "w") as sink:
                copyfileobj(source, sink)
        # Positive fixtures follow layout -> configuration -> first.xml -> dimension.
        # Two occurrences in a file must still yield only one impacted object.
        for i in range(720):
            ref = "0x7f050000" if i < 600 else "0x7f030000"
            out.writestr(f"res/xml/row{i}.xml", f'<item a="@{ref}" b="@{ref}" />')
    with ZipFile(target) as apk:
        print(target.name, "archive", target.stat().st_size,
              "uncompressed", sum(f.file_size for f in apk.infolist()))


if __name__ == "__main__":
    main()
