from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest import mock

import toolchain


class EnvironmentTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(mock.patch("builtins.print"))
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        gradle = self.root / "gradle"
        (gradle / "wrapper").mkdir(parents=True)
        self.catalog = gradle / "libs.versions.toml"
        self.policy = gradle / "toolchain-policy.toml"
        self.wrapper = gradle / "wrapper/gradle-wrapper.properties"
        self.wrapper.write_text(
            "distributionUrl=https\\://services.gradle.org/distributions/gradle-9.5.0-bin.zip\n"
            + "distributionSha256Sum=" + "a" * 64 + "\n", encoding="utf-8"
        )
        self.versions = dict(jdk="17", compileSdk="36", buildTools="36.0.0",
                             agp="9.3.1", kotlin="2.3.20")
        self.floors = dict(self.versions, gradle="9.5.0")

    def resolve(self):
        for path, data in ((self.catalog, self.versions), (self.policy, self.floors)):
            path.write_text("[versions]\n" + "".join(
                f'{key} = "{value}"\n' for key, value in data.items()
            ), encoding="utf-8")
        return toolchain.resolve(self.root)

    def test_equal_and_newer_are_accepted_without_changing_policy(self):
        self.floors["buildTools"] = self.versions["buildTools"] = "36.0.9"
        self.assertEqual(self.resolve(), self.floors)
        self.versions.update(jdk="21", compileSdk="37", buildTools="36.0.10")
        chosen = self.resolve()
        self.assertEqual(chosen["jdk"], "21")
        self.assertEqual(toolchain.sdk_packages(chosen, {"platforms;android-37.0"}),
                         ["platform-tools", "platforms;android-37.0", "build-tools;36.0.10"])

    def test_github_outputs_track_the_selected_versions(self):
        self.versions.update(jdk="21", buildTools="37.0.0")
        self.resolve()
        output = self.root / "github-output"
        with mock.patch.object(sys, "argv", ["toolchain.py", "--github-output", str(output)]):
            toolchain.main(self.root)
        values = dict(line.split("=") for line in output.read_text().splitlines())
        self.assertEqual(values, dict(self.versions, gradle="9.5.0"))

    def test_reject_each_old_tool_including_wrapper(self):
        for tool in self.floors:
            with self.subTest(tool=tool):
                with mock.patch.dict(self.floors, {tool: "90" if tool in ("jdk", "compileSdk") else "90.0.0"}):
                    with self.assertRaisesRegex(ValueError, f"{tool} .*below"):
                        self.resolve()

    def test_invalid_or_missing_declarations(self):
        for bad in ("latest", "17.0", "017", "17-beta", "17;foo", "17\\nother=21"):
            with self.subTest(value=bad), mock.patch.dict(self.versions, jdk=bad):
                with self.assertRaisesRegex(ValueError, "jdk"):
                    self.resolve()
        del self.floors["buildTools"]
        with self.assertRaisesRegex(ValueError, "buildTools"):
            self.resolve()
        del self.versions["agp"]
        with self.assertRaisesRegex(ValueError, "agp"):
            self.resolve()

    def test_wrapper_must_be_pinned(self):
        self.wrapper.write_text("distributionUrl=https://services.gradle.org/distributions/gradle-9.5.0-bin.zip\n")
        with self.assertRaisesRegex(ValueError, "distributionSha256Sum"):
            self.resolve()

    def test_native_components_are_opt_in_and_require_floors(self):
        self.versions.update(cmake="3.31.6", ndk="29.0.14206865")
        with self.assertRaisesRegex(ValueError, "cmake"):
            self.resolve()
        self.floors.update(cmake="3.31.5", ndk="29.0.14206865")
        self.assertEqual(toolchain.sdk_packages(self.resolve(), set())[-2:],
                         ["cmake;3.31.6", "ndk;29.0.14206865"])
        self.versions["cmake"] = "3.31.4"
        with self.assertRaisesRegex(ValueError, "cmake .*below"):
            self.resolve()

    def provide(self, *files):
        for name in files:
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()

    @mock.patch("toolchain.shutil.which", return_value="sdkmanager")
    @mock.patch("toolchain.subprocess.run")
    def test_install_missing_only_then_reuse_offline(self, run, which):
        self.provide("platform-tools/adb", "platform-tools/adb.exe", "platforms/android-36/android.jar")
        self.versions.update(compileSdk="37", buildTools="37.0.0")

        def manager(args, **kwargs):
            if "--list" in args:
                return subprocess.CompletedProcess(args, 0, stdout="platforms;android-37.0 | 1 | Android\n")
            self.provide("platforms/android-37.0/android.jar", "build-tools/37.0.0/aapt",
                         "build-tools/37.0.0/aapt.exe", "build-tools/37.0.0/apksigner",
                         "build-tools/37.0.0/apksigner.bat")

        run.side_effect = manager
        toolchain.install_sdk(self.resolve(), self.root)
        run.assert_called_with(
            ["sdkmanager", f"--sdk_root={self.root}", "--install",
             "platforms;android-37.0", "build-tools;37.0.0"], check=True
        )
        run.reset_mock()
        toolchain.install_sdk(self.resolve(), self.root)
        run.assert_not_called()

    @mock.patch("toolchain.shutil.which", return_value="sdkmanager")
    @mock.patch("toolchain.subprocess.run")
    def test_unavailable_version_cannot_silently_fall_back(self, run, which):
        self.provide("platforms/android-35/android.jar")
        run.return_value.stdout = "platforms;android-35 | 1 | Android\n"
        with self.assertRaisesRegex(ValueError, "platforms;android-36"):
            toolchain.install_sdk(self.resolve(), self.root)


if __name__ == "__main__":
    unittest.main()
