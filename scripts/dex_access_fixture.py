"""Combine two local, developer-owned D8 fixtures for read-only random access tests."""
import argparse
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

ROOT = Path(__file__).resolve().parents[1] / ".gradle" / "large-dex"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mixed", action="store_true", help="Use the larger arithmetic and string sample")
    mixed = parser.parse_args().mixed
    profile = "mixed" if mixed else "code"
    suffix = "-mixed" if mixed else ""
    # Keep the payload identical between variants, including the DEX table layout.
    with ZipFile(ROOT / f"probe-1336-{profile}-compressed.apk") as code, \
            ZipFile(ROOT / "probe-1049-annotations-compressed.apk") as annotations:
        for mode, method in (("stored", ZIP_STORED), ("compressed", ZIP_DEFLATED)):
            target = ROOT / f"access-{mode}{suffix}.apk"
            with ZipFile(target, "w", compression=method) as archive:
                for name in ("AndroidManifest.xml", "classes.dex", "classes2.dex"):
                    archive.writestr(name, code.read(name))
                archive.writestr("classes3.dex", annotations.read("classes2.dex"))
            print(target, target.stat().st_size)


if __name__ == "__main__":
    main()
