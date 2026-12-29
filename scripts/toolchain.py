"""Resolve an exact Android build environment before running the Gradle Wrapper."""

import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tomllib


ROOT = Path(__file__).resolve().parents[1]
REQUIRED = {"jdk", "compileSdk", "buildTools", "gradle", "agp", "kotlin"}
OPTIONAL = {"ndk", "cmake"}


def version(tool, value):
    pattern = r"[1-9][0-9]*"
    if tool not in {"jdk", "compileSdk"}:
        pattern += r"(?:\.(?:0|[1-9][0-9]*)){2}"
    if not isinstance(value, str) or not re.fullmatch(pattern, value):
        raise ValueError(f"{tool}: expected a stable numeric version, got {value!r}")
    return tuple(map(int, value.split(".")))


def wrapper_version(properties):
    urls = re.findall(r"^distributionUrl=(.*)$", properties, re.MULTILINE)
    if len(urls) != 1:
        raise ValueError("Expected one Gradle Wrapper distributionUrl")
    match = re.fullmatch(
        r"https://services\.gradle\.org/distributions/gradle-([0-9.]+)-(bin|all)\.zip",
        urls[0].replace(r"\:", ":"),
    )
    if not match:
        raise ValueError("Expected a versioned Gradle distribution from services.gradle.org")
    if not re.search(r"^distributionSha256Sum=[0-9a-fA-F]{64}$", properties, re.MULTILINE):
        raise ValueError("Missing or invalid Gradle Wrapper distributionSha256Sum")
    return match.group(1)


def resolve(root=ROOT):
    gradle = root / "gradle"
    versions = tomllib.loads((gradle / "libs.versions.toml").read_text("utf-8"))["versions"]
    floors = tomllib.loads((gradle / "toolchain-policy.toml").read_text("utf-8"))["versions"]
    if "gradle" in versions:
        raise ValueError("Declare Gradle only in gradle/wrapper/gradle-wrapper.properties")
    versions["gradle"] = wrapper_version(
        (gradle / "wrapper/gradle-wrapper.properties").read_text("utf-8")
    )
    unknown = floors.keys() - REQUIRED - OPTIONAL
    if unknown:
        raise ValueError(f"Unknown toolchain policy keys: {sorted(unknown)}")

    chosen = {}
    for tool in sorted(REQUIRED | (OPTIONAL & versions.keys())):
        if tool not in floors or tool not in versions:
            raise ValueError(f"{tool}: both a version and a minimum are required")
        value, floor = versions[tool], floors[tool]
        if version(tool, value) < version(tool, floor):
            raise ValueError(f"{tool} {value} is below the supported minimum {floor}")
        chosen[tool] = value
    return chosen


def sdk_packages(tools, available):
    platform = "platforms;android-" + tools["compileSdk"]
    # SDK Manager may publish the base API as N.0. Never pick a different API or minor.
    if platform not in available and platform + ".0" in available:
        platform += ".0"
    packages = ["platform-tools", platform, "build-tools;" + tools["buildTools"]]
    packages.extend(f"{name};{tools[name]}" for name in sorted(OPTIONAL) if name in tools)
    return packages


def installed(home, package):
    kind, *path = package.split(";")
    directory = home.joinpath(kind, *path)
    windows = os.name == "nt"
    files = {
        "platform-tools": ["adb.exe" if windows else "adb"],
        "platforms": ["android.jar"],
        "build-tools": ["aapt.exe", "apksigner.bat"] if windows else ["aapt", "apksigner"],
        "ndk": ["source.properties"],
        "cmake": ["bin/cmake.exe" if windows else "bin/cmake"],
    }
    return all((directory / name).is_file() for name in files[kind])


def install_sdk(tools, home):
    platform = "platforms;android-" + tools["compileSdk"]
    base_names = (platform, platform + ".0")
    local = {name for name in base_names if installed(home, name)}
    wanted = sdk_packages(tools, local)
    pending = [name for name in wanted if not installed(home, name)]
    if pending:
        manager = shutil.which("sdkmanager")
        if not manager:
            raise ValueError(f"Need {pending}. Add Android SDK cmdline-tools to PATH.")
        command = [manager, f"--sdk_root={home}"]
        if not local:
            listing = subprocess.run(
                [*command, "--list"], check=True, stdout=subprocess.PIPE, text=True, errors="replace"
            )
            available = set(re.findall(r"platforms;android-[0-9.]+", listing.stdout))
            wanted = sdk_packages(tools, available)
            pending = [name for name in wanted if not installed(home, name)]
        print("Installing SDK packages:", *pending, flush=True)
        subprocess.run([*command, "--install", *pending], check=True)
        missing = [name for name in wanted if not installed(home, name)]
        if missing:
            raise ValueError(f"After installation, {home} still lacks {missing}. Check SDK Manager access.")
    print("SDK ready:", *wanted)


def main(root=ROOT):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--github-output", type=Path, help="Append validated versions to this step output")
    parser.add_argument("--install-sdk", action="store_true", help="Install missing SDK packages")
    args = parser.parse_args()
    tools = resolve(root)
    report = "".join(f"{name}={value}\n" for name, value in tools.items())
    print(report, end="", flush=True)
    if args.install_sdk:
        home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        if not home:
            raise ValueError("Set ANDROID_HOME to the Android SDK root")
        install_sdk(tools, Path(home))
    if args.github_output:
        with args.github_output.open("a", encoding="utf-8") as output:
            output.write(report)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        sys.exit(f"Toolchain error: {error}")
