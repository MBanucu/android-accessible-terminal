"""The Gradle-free builds are the shared tool, vendored and pinned.

Both ``samples/build.sh`` and ``a11y-probe/build.sh`` used to carry their own
aapt2/javac/d8/package/sign pipeline. That pipeline now lives in
termux-apkbuild, so this checks the two things a vendored copy makes easy to get
wrong: that the files are exactly the pinned release, and that no build step grew
back into a script.
"""

from __future__ import annotations

import hashlib
import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
VENDOR = ROOT / "third_party" / "termux-apkbuild"
SCRIPTS = {
    "samples/build.sh": ROOT / "samples" / "build.sh",
    "a11y-probe/build.sh": ROOT / "a11y-probe" / "build.sh",
}

# Command shapes, not words: the comments still say "aapt2 link" and "javac"
# when they explain what the tool does.
BUILD_STEPS = (
    "aapt2 link -o",
    "aapt2 compile --dir",
    "javac -nowarn",
    "javac -source",
    "d8 --lib",
    "zipalign -f 4",
    "apksigner sign",
    "keytool -genkeypair",
)


class VendoredToolTests(unittest.TestCase):
    def test_the_copy_reports_the_version_it_records(self):
        version = (VENDOR / "VERSION").read_text(encoding="utf-8").strip()
        self.assertTrue(version.startswith("termux-apkbuild "), version)
        reported = subprocess.run(
            [str(VENDOR / "bin" / "apkbuild"), "version"],
            capture_output=True, text=True, check=True).stdout.strip()
        # VERSION names the project and the tool names itself; the version number
        # is what both must agree on.
        self.assertEqual("apkbuild " + version.split()[-1], reported)

    def test_the_library_carries_the_same_version(self):
        version = (VENDOR / "VERSION").read_text(encoding="utf-8").strip()
        library = (VENDOR / "lib" / "apkbuild.sh").read_text(encoding="utf-8")
        match = re.search(r"(?m)^APKBUILD_VERSION=(\S+)$", library)
        self.assertIsNotNone(match, "APKBUILD_VERSION is gone from the library")
        self.assertEqual("termux-apkbuild " + match.group(1), version)

    def test_the_checksums_match_the_two_files(self):
        sums = (VENDOR / "SHA256SUMS").read_text(encoding="utf-8").splitlines()
        self.assertEqual(2, len(sums), sums)
        for line in sums:
            digest, name = line.split()
            path = VENDOR / name
            self.assertTrue(path.is_file(), f"{name} is missing")
            self.assertEqual(digest,
                             hashlib.sha256(path.read_bytes()).hexdigest(),
                             f"{name} does not match its checksum")

    def test_the_copy_is_the_tag_and_not_a_local_edit(self):
        present = sorted(path.relative_to(VENDOR).as_posix()
                         for path in VENDOR.rglob("*") if path.is_file())
        self.assertEqual(["SHA256SUMS", "VERSION", "bin/apkbuild",
                          "lib/apkbuild.sh"], present)


class BuildScriptTests(unittest.TestCase):
    def setUp(self):
        self.texts = {name: path.read_text(encoding="utf-8")
                      for name, path in SCRIPTS.items()}

    def test_both_scripts_call_the_vendored_tool(self):
        for name, text in self.texts.items():
            self.assertIn("third_party/termux-apkbuild/bin/apkbuild", text, name)
            self.assertIn('"$apkbuild" apk', text, name)
            self.assertIn('"$apkbuild" version', text, name)

    def test_no_build_step_of_its_own_came_back(self):
        for name, text in self.texts.items():
            for step in BUILD_STEPS:
                self.assertNotIn(step, text,
                                 f"{name} runs {step!r} again instead of the tool")

    def test_the_samples_keep_their_conventions(self):
        samples = self.texts["samples/build.sh"]
        # The dispatch cases are the command line the README and the e2e suite use.
        for case in ("all)", "a11y-probe)"):
            self.assertIn(case, samples)
        # 'test' used to exec test/local-build.sh, a script this repository does
        # not have; building them all is 'bash samples/build.sh all'.
        self.assertNotIn("local-build", samples)
        self.assertIn('--out "$here/out/$app.apk"', samples)
        # A native sample names its library after the app, not after jni/.
        self.assertIn('--jni-name "$app"', samples)
        # The published dependency is dexed into the APK, not just resolved.
        self.assertIn('--classpath "$stream" --include "$stream"', samples)
        # The AAR still comes from Maven Central with its checksum checked.
        self.assertIn("fetch_aar io.github.mbanucu screenstream", samples)
        self.assertIn("sha1sum", samples)

    def test_the_probe_builds_both_packages(self):
        probe = self.texts["a11y-probe/build.sh"]
        self.assertIn("AndroidManifest-legacy.xml", probe)
        self.assertIn('--out "$out/$name"', probe)
        # The probe's two published jars are merged into the one file apkbuild
        # gives both javac and d8; a classpath of two entries would be joined
        # with ':' and d8 would read that as one missing path.
        self.assertIn('--classpath "$deps" --include "$deps"', probe)
        self.assertIn('merge_jars "$deps.tmp" "$empty" "$control" "$stream"', probe)
        self.assertNotIn('--classpath "$control"', probe)
        self.assertNotIn('--include "$control"', probe)
        self.assertNotIn('--include "$stream"', probe)
        # The release workflow uploads the .sha256 next to each APK.
        self.assertIn('sha256sum "$name" > "$name.sha256"', probe)

    def test_ci_checks_the_pin_before_it_builds(self):
        for workflow in (".github/workflows/ci.yml",
                         ".github/workflows/release.yml"):
            text = (ROOT / workflow).read_text(encoding="utf-8")
            self.assertIn("sha256sum -c SHA256SUMS", text,
                          f"{workflow} does not check the vendored tool")
            self.assertLess(text.index("sha256sum -c SHA256SUMS"),
                            text.index("bash a11y-probe/build.sh"),
                            f"{workflow} builds before it checks the pin")


if __name__ == "__main__":
    unittest.main()
