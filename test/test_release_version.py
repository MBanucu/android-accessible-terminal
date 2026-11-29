"""The release version comes from the ref, and a dispatch input may only agree.

Publishing to Maven Central is AUTOMATIC and Central never replaces a version, so
a run that checked out one tag and published it under another number would be
permanent before anyone saw it. ``tools/release-version.sh`` is the one place
that decides the version; the release workflow runs it in a guard job before the
release tree is checked out. These tests pin the cases that make the guard worth
having, without a tag, a runner or a publish.
"""

from __future__ import annotations

import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "tools" / "release-version.sh"
WORKFLOW = ROOT / ".github" / "workflows" / "release.yml"


def resolve(ref: str, *version: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["bash", str(SCRIPT), ref, *version],
        capture_output=True,
        text=True,
        check=False,
    )


class VersionFromRefTests(unittest.TestCase):
    def assert_rejects(self, result: subprocess.CompletedProcess[str],
                       message: str) -> None:
        self.assertNotEqual(0, result.returncode,
                            "a rejected run must not exit 0")
        self.assertEqual("", result.stdout,
                         "a rejected run must not print a version")
        self.assertIn(message, result.stderr)

    def test_the_tag_is_the_version(self):
        result = resolve("refs/tags/0.3.0", "0.3.0")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("0.3.0\n", result.stdout)

    def test_a_release_event_has_no_version_input(self):
        # `release` triggers this workflow with no inputs at all.
        result = resolve("refs/tags/0.2.0")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("0.2.0\n", result.stdout)

    def test_a_v_prefix_is_accepted_on_the_tag_and_the_input(self):
        result = resolve("refs/tags/v0.3.0", "v0.3.0")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("0.3.0\n", result.stdout,
                         "the published version is the bare semver")

    def test_an_empty_input_is_not_a_disagreement(self):
        result = resolve("refs/tags/0.2.0", "")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("0.2.0\n", result.stdout)

    def test_a_mismatched_input_fails_without_printing_a_version(self):
        result = resolve("refs/tags/0.2.0", "0.3.0")
        self.assert_rejects(result, "does not match")
        self.assertIn("0.3.0", result.stderr)
        self.assertIn("0.2.0", result.stderr)

    def test_a_v_prefixed_input_must_still_agree(self):
        result = resolve("refs/tags/0.2.0", "v0.3.0")
        self.assert_rejects(result, "does not match")

    def test_a_branch_ref_cannot_publish(self):
        result = resolve("refs/heads/main", "0.3.0")
        self.assert_rejects(result, "is a branch")
        self.assertIn("--ref <version>", result.stderr)

    def test_a_non_tag_ref_cannot_publish(self):
        result = resolve("refs/pull/23/merge", "0.3.0")
        self.assert_rejects(result, "is not a tag ref")

    def test_a_tag_that_is_not_a_version_fails(self):
        for ref in (
            "refs/tags/latest",
            "refs/tags/release-0.2.0",
            "refs/tags/0.2",
            "refs/tags/0.2.0.1",
            "refs/tags/v0.2.0-",  # an empty pre-release identifier
        ):
            with self.subTest(ref=ref):
                result = resolve(ref)
                self.assert_rejects(result, "is not a version")
                name = ref.removeprefix("refs/tags/").removeprefix("v")
                self.assertIn(name, result.stderr)

    def test_missing_arguments_are_usage_errors(self):
        result = subprocess.run(
            ["bash", str(SCRIPT)], capture_output=True, text=True, check=False)
        self.assertEqual(2, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("usage:", result.stderr)


class ReleaseWorkflowTests(unittest.TestCase):
    """The guard has to stay in front of the jobs that build and upload."""

    @classmethod
    def setUpClass(cls) -> None:
        cls.text = WORKFLOW.read_text(encoding="utf-8")

    def test_the_guard_runs_the_script(self):
        self.assertIn("tools/release-version.sh", self.text)

    def test_the_guard_checks_out_only_the_script_before_the_release_tree(self):
        # The invocation, not the comments that mention the script by name.
        guard = self.text.index("version=$(tools/release-version.sh")
        self.assertIn("sparse-checkout: tools", self.text)
        self.assertIn("ref: ${{ github.workflow_sha }}", self.text)
        self.assertLess(self.text.index("ref: ${{ github.workflow_sha }}"),
                        guard)
        # The release tree is only checked out after the version is decided, and
        # both jobs check out the same guarded ref.
        self.assertLess(guard, self.text.index("ref: ${{ github.ref }}"))
        self.assertEqual(2, self.text.count("ref: ${{ github.ref }}"))

    def test_every_building_job_needs_the_guard(self):
        self.assertEqual(
            2, len(re.findall(r"(?m)^    needs: guard$", self.text)),
            "maven-central and a11y-probe must both wait for the guard")

    def test_the_guard_precedes_every_build_and_upload(self):
        guard = self.text.index("version=$(tools/release-version.sh")
        for command in (
            "./gradlew",
            "bash a11y-probe/build.sh",
            "actions/upload-artifact",
            "gh release upload",
        ):
            with self.subTest(command=command):
                self.assertLess(guard, self.text.index(command),
                                f"{command} is reachable before the guard")

    def test_signing_password_is_optional(self):
        start = self.text.index("Check the release secrets are present")
        step = self.text[start:self.text.index("- name:", start + 1)]
        # It is still passed to the build for a protected key...
        self.assertIn("SIGNING_PASSWORD", step)
        # ...but it must never be in the list that fails the run when unset.
        self.assertNotIn('missing+=("SIGNING_PASSWORD"', step)
        self.assertNotRegex(step,
                            r"for name in[^\n]*\bSIGNING_PASSWORD\b")


if __name__ == "__main__":
    unittest.main()
