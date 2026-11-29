"""The sample consumes the published Termux RUN_COMMAND contract, not a copy.

``io.github.mbanucu:termux-run-command`` owns the action, the explicit service and
every extra key. The sample may keep its own wrapper, ports, directory and runner
choice, but re-typing any part of the intent contract in ``samples/`` is what
this check fails on. It also keeps the published versions in the catalog and in
the Gradle-free ``samples/build.sh`` from drifting apart.

No device, no SDK and no network: the files on disk are the whole input.
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SAMPLES = ROOT / "samples"
CATALOG = ROOT / "gradle" / "libs.versions.toml"
SAMPLE_BUILD = SAMPLES / "build.sh"

# The action and the extra prefix, the explicit service name, and any extra key
# even if it is written without the package prefix. The permission
# (com.termux.permission.RUN_COMMAND) is not part of this contract: the manifest
# declares it, and the library's own manifest cannot merge into the Gradle-free
# sample build.
CONTRACT_LITERAL = re.compile(
    r"com\.termux\.RUN_COMMAND|com\.termux\.app\.RunCommandService|RUN_COMMAND_[A-Z]"
)

PINS = (
    ("TERMUX_CMD_VERSION", "termuxRunCommand"),
    ("TERMUX_RESULT_VERSION", "termuxResult"),
)


def sample_files() -> list[Path]:
    files = []
    for path in sorted(SAMPLES.rglob("*")):
        relative = path.relative_to(SAMPLES)
        # Build output, including the fetched Maven tree, is not source. It is
        # also where a dependency's own copy of these strings is allowed.
        if "out" in relative.parts or not path.is_file():
            continue
        files.append(path)
    return files


class PublishedContractTests(unittest.TestCase):
    def test_no_run_command_literal_is_retyped_in_samples(self):
        violations = []
        for path in sample_files():
            try:
                text = path.read_text(encoding="utf-8")
            except UnicodeDecodeError:
                # Assets and fonts are not Java or shell sources.
                continue
            for number, line in enumerate(text.splitlines(), 1):
                if CONTRACT_LITERAL.search(line):
                    violations.append(
                        f"{path.relative_to(ROOT)}:{number}: {line.strip()}")
        self.assertEqual(
            [], violations,
            "the Termux intent contract belongs to io.github.mbanucu:termux-run-command:\n"
            + "\n".join(violations))

    def test_the_sample_builds_through_the_published_coordinates(self):
        build = SAMPLE_BUILD.read_text(encoding="utf-8")
        self.assertIn(
            'fetch_aar io.github.mbanucu termux-run-command "$TERMUX_CMD_VERSION"',
            build)
        self.assertIn(
            'fetch_jar io.github.mbanucu termux-result "$TERMUX_RESULT_VERSION"',
            build)
        # Both are dexed into the APK behind one jar, not merely put on the
        # compile classpath: termux-run-command and termux-result are merged,
        # because the tool takes one classpath file and one dex input.
        self.assertIn(
            'merge_jars "$contract.tmp" "$empty" "$run_command" "$termux_result"',
            build)
        self.assertIn('dependency+=(--classpath "$contract" --include "$contract")',
                      build)

    def test_the_catalog_and_the_gradle_free_build_name_the_same_versions(self):
        catalog = CATALOG.read_text(encoding="utf-8")
        build = SAMPLE_BUILD.read_text(encoding="utf-8")
        for variable, key in PINS:
            with self.subTest(variable=variable):
                pinned = re.search(rf'(?m)^{key}\s*=\s*"([^"]+)"', catalog)
                self.assertIsNotNone(pinned, f"{key} is not pinned in the catalog")
                default = re.search(
                    rf"(?m)^{variable}=\$\{{{variable}:-([^}}]+)\}}$", build)
                self.assertIsNotNone(
                    default, f"{variable} has no default in samples/build.sh")
                self.assertEqual(
                    pinned.group(1), default.group(1),
                    f"{variable} disagrees with the catalog's {key}")

    def test_the_catalog_names_the_published_modules(self):
        catalog = CATALOG.read_text(encoding="utf-8")
        for coordinate in (
            "io.github.mbanucu:termux-run-command",
            "io.github.mbanucu:termux-result",
        ):
            with self.subTest(coordinate=coordinate):
                self.assertIn(f'module = "{coordinate}"', catalog)


if __name__ == "__main__":
    unittest.main()
