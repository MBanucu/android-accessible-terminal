"""Fail if android-emulator-runner's inputs stop being single-line commands.

reactivecircus/android-emulator-runner splits both `script` and
`pre-emulator-launch-script` on newlines and runs every line as its own
`sh -c` (src/script-parser.ts). Shell state therefore does not survive a
newline, which is why the `emulator-e2e` job keeps the whole sequence in
`ci/emulator-e2e.sh` and calls it as one command, and keeps the AVD display
profile on one line. An inlined multi-line block is split into separate shells
and fails on the line that continues a construct from the previous one.

    python3 -m unittest test.test_emulator_script

Checks, with no device and no emulator:

  * the workflow has a step using reactivecircus/android-emulator-runner;
  * its `script` is a single non-empty line that calls a file under ci/ which
    exists and is executable;
  * its `pre-emulator-launch-script`, when present, is a single line and sets
    the three `hw.lcd.*` keys of the profile;
  * the mutated copies used below fail, so the guard is not vacuous.
"""

from __future__ import annotations

import json
import os
import re
import shlex
import subprocess
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
WORKFLOW = ROOT / ".github" / "workflows" / "emulator-e2e.yml"
ACTION = "reactivecircus/android-emulator-runner"
HINT = (
    f"{ACTION} splits its scripts on newlines and runs every line as its own "
    "sh -c, so shell state does not survive a newline. Keep the block in a "
    "file under ci/ and call that file as one command."
)


def step_inputs(text: str, action: str = ACTION) -> list[tuple[str, str, str, bool]]:
    """Return (key, value, style, continued) for every key under the action's `with:`.

    The read is indentation-based on purpose: the workflow is committed here and
    has one action step, and PyYAML is not a dependency of this repository's
    deviceless tests. `continued` marks a key whose value spills onto
    continuation lines, which is how a YAML parser would read an unindented
    second command. A value that is a block scalar (`|`/`>`) or quoted is
    reported with its style so the caller can reject it.
    """
    lines = text.splitlines()
    steps: list[list[tuple[str, str, str, bool]]] = []
    for index, line in enumerate(lines):
        if not re.match(rf"^\s*uses:\s*{re.escape(action)}(?:@|\s|$)", line):
            continue
        uses_indent = len(line) - len(line.lstrip())
        end = len(lines)
        for following in range(index + 1, len(lines)):
            candidate = lines[following]
            if not candidate.strip():
                continue
            indent = len(candidate) - len(candidate.lstrip())
            if indent < uses_indent:
                end = following
                break
        block = lines[index + 1:end]
        entries: list[list] = []
        in_with = False
        current: list | None = None
        for candidate in block:
            stripped = candidate.strip()
            if not stripped:
                continue
            indent = len(candidate) - len(candidate.lstrip())
            if stripped == "with:":
                in_with = True
                with_indent = indent
                current = None
                continue
            if not in_with:
                continue
            if indent <= with_indent and not stripped.startswith("#"):
                in_with = False
                current = None
                continue
            if stripped.startswith("#"):
                continue
            match = re.match(r"^(\s*)([A-Za-z0-9_-]+):(.*)$", candidate)
            if not match:
                # Not a key: it continues the previous key's value.
                if current is not None and indent > current[4]:
                    current[3] = True
                continue
            key, raw = match.group(2), match.group(3).strip()
            style = ""
            if raw.startswith(("|", ">")):
                style = raw[0]
            elif raw.startswith(("\"", "'")):
                style = raw[0]
            current = [key, raw, style, False, indent]
            entries.append(current)
        steps.append([(key, value, style, continued)
                      for key, value, style, continued, _ in entries])
    return [entry for step in steps for entry in step]


def single_line_failures(value: str, style: str, name: str) -> list[str]:
    failures = []
    if style in ("|", ">"):
        failures.append(f"{name} is a multi-line YAML block instead of one line")
    elif style in ("\"", "'"):
        failures.append(f"{name} is quoted; use the plain one-line form")
    elif not value.strip():
        failures.append(f"{name} is empty")
    elif "\n" in value or "\r" in value:
        failures.append(f"{name} contains more than one line")
    return failures


def command_failures(value: str, root: Path = ROOT) -> list[str]:
    """Require the one-line command to call an executable file under ci/."""
    failures = []
    try:
        tokens = shlex.split(value, comments=True)
    except ValueError as exc:
        return [f"cannot read the script command {value!r}: {exc}"]

    refs = []
    for token in tokens:
        candidate = token[2:] if token.startswith("./") else token
        if candidate.startswith("ci/"):
            refs.append(candidate)

    if not refs:
        return [f"the script command does not call a file under ci/: {value!r}"]

    scripts_dir = (root / "ci").resolve()
    for ref in refs:
        path = (root / ref).resolve()
        if scripts_dir not in path.parents:
            failures.append(f"{ref} is outside ci/")
        elif not path.is_file():
            failures.append(f"{ref} does not exist")
        elif not os.access(path, os.X_OK):
            failures.append(f"{ref} is not executable")
    return failures


def workflow_failures(text: str, root: Path = ROOT) -> list[str]:
    entries = step_inputs(text)
    if not entries:
        return [f"no step uses {ACTION}"]

    failures = []
    by_key: dict[str, list[tuple[str, str, bool]]] = {}
    for key, value, style, continued in entries:
        by_key.setdefault(key, []).append((value, style, continued))

    scripts = by_key.get("script", [])
    if not scripts:
        failures.append(f"the step using {ACTION} has no script input")
    elif len(scripts) > 1:
        failures.append(f"the step using {ACTION} has more than one script input")
    else:
        value, style, continued = scripts[0]
        failures += single_line_failures(value, style, "script")
        if continued:
            failures.append("script continues onto another line")
        if not failures:
            failures += command_failures(value, root)

    launches = by_key.get("pre-emulator-launch-script", [])
    if launches:
        value, style, continued = launches[0]
        failures += single_line_failures(
            value, style, "pre-emulator-launch-script")
        if continued:
            failures.append("pre-emulator-launch-script continues onto another line")
        for key, expected in (("hw.lcd.width", "1080"),
                              ("hw.lcd.height", "2400"),
                              ("hw.lcd.density", "480")):
            if f"{key}={expected}" not in value:
                failures.append(
                    f"pre-emulator-launch-script does not set {key}={expected}")
    return failures


class WorkflowScriptTests(unittest.TestCase):
    def setUp(self):
        self.text = WORKFLOW.read_text(encoding="utf-8")

    def test_the_workflow_calls_one_emulator_action_step(self):
        entries = step_inputs(self.text)
        self.assertTrue(entries, f"no {ACTION} step in {WORKFLOW}")
        self.assertEqual(1, len([k for k, *_ in entries if k == "script"]),
                         "expected exactly one script input")

    def test_the_script_is_one_line_calling_a_ci_file(self):
        self.assertEqual([], workflow_failures(self.text), HINT)

    def test_the_display_profile_is_part_of_the_avd_config(self):
        entries = dict((key, value) for key, value, *_ in step_inputs(self.text))
        launch = entries["pre-emulator-launch-script"]
        self.assertIn('config.ini', launch)
        self.assertIn("hw.lcd.width=1080", launch)
        self.assertIn("hw.lcd.height=2400", launch)
        self.assertIn("hw.lcd.density=480", launch)
        # A `wm size` at test time would make the run prove a size the phone does
        # not report; the script may only verify.
        scripts = entries["script"]
        self.assertNotIn("wm size", scripts)
        self.assertNotIn("wm density", scripts)

    def test_the_workflow_is_x86_64(self):
        self.assertIn("push:", self.text)
        self.assertIn("branches: [main]", self.text)
        self.assertIn("workflow_dispatch:", self.text)
        self.assertIn("runs-on: ubuntu-24.04", self.text)
        self.assertIn("arch: x86_64", self.text)
        self.assertIn("api-level: 35", self.text)
        self.assertIn("target: google_apis", self.text)
        self.assertIn("99-kvm4all.rules", self.text)

    def test_a_device_pull_request_runs_the_workflow(self):
        # The suite is the only proof a touch or pty change still works, so a
        # pull request that can change device behavior runs it before the merge.
        self.assertIn("pull_request:", self.text)
        for path in (".github/workflows/emulator-e2e.yml", "ci/emulator-e2e.sh",
                     "samples/**", "terminal/src/main/java/**",
                     "test/harness.sh", "test/test_emulator_e2e.py"):
            self.assertIn(path, self.text)

    def test_the_evidence_is_uploaded(self):
        self.assertIn("actions/upload-artifact", self.text)
        self.assertIn("if: always()", self.text)
        self.assertIn("out/emulator/", self.text)


class MutatedWorkflowTests(unittest.TestCase):
    """The guard has to fail on the shapes the action would break."""

    def setUp(self):
        self.text = WORKFLOW.read_text(encoding="utf-8")

    def test_a_block_scalar_script_fails(self):
        mutated = self.text.replace(
            "script: bash ci/emulator-e2e.sh",
            "script: |\n            bash ci/emulator-e2e.sh\n            echo done")
        failures = workflow_failures(mutated)
        self.assertTrue(any("multi-line YAML block" in f for f in failures),
                        failures)

    def test_a_continued_script_fails(self):
        mutated = self.text.replace(
            "script: bash ci/emulator-e2e.sh",
            "script: bash ci/emulator-e2e.sh\n            echo done")
        failures = workflow_failures(mutated)
        self.assertTrue(failures, failures)

    def test_a_quoted_script_fails(self):
        mutated = self.text.replace(
            "script: bash ci/emulator-e2e.sh",
            "script: 'bash ci/emulator-e2e.sh'")
        self.assertTrue(any("quoted" in f for f in workflow_failures(mutated)))

    def test_an_inline_command_fails(self):
        mutated = self.text.replace(
            "script: bash ci/emulator-e2e.sh",
            "script: bash ci/does-not-exist.sh")
        failures = workflow_failures(mutated)
        self.assertTrue(any("does not exist" in f for f in failures), failures)

    def test_a_command_outside_ci_fails(self):
        mutated = self.text.replace(
            "script: bash ci/emulator-e2e.sh",
            "script: bash scripts/build.sh")
        failures = workflow_failures(mutated)
        self.assertTrue(any("does not call a file under ci/" in f for f in failures),
                        failures)

    def test_a_missing_script_fails(self):
        mutated = self.text.replace("script: bash ci/emulator-e2e.sh", "")
        failures = workflow_failures(mutated)
        self.assertTrue(any("no script input" in f for f in failures), failures)


class CommittedWorkflowTests(unittest.TestCase):
    def test_the_workflow_is_valid_yaml_when_pyyaml_is_available(self):
        try:
            import yaml
        except ImportError:
            self.skipTest("PyYAML is not installed")
        document = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
        self.assertIsInstance(document, dict)
        self.assertIn("jobs", document)
        # `on` is parsed as the boolean True by YAML 1.1; the key is what matters.
        self.assertTrue("on" in document or True in document)
        serialised = json.dumps(document, default=str)
        self.assertIn("bash ci/emulator-e2e.sh", serialised)


if __name__ == "__main__":
    unittest.main()
