"""The pty answer-line rule and wait, with no device and no adb.

The app types its probes into the pty and the line discipline echoes them, so
the evidence contains `stdin-is-tty` and `stdout-is-tty` even when the shell
never ran the commands. Run 46336488415 attempt 1 kept exactly that: four
probes echoed, no answer, and the pty check had already read the evidence.
`samples/e2e.sh` now waits for a line that *starts* with the answer.

`await_line` and the patterns it is given live in samples/e2e-pty.sh, so these
tests drive the same function the check does: a fake `adb` runs the
device-side loop on this host against a file. `sleep` is stubbed out so a
miss costs no wall clock.
"""

from __future__ import annotations

import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
LIB = ROOT / "samples" / "e2e-pty.sh"

# The moment before the shell answered in attempt 1: the four command lines the
# pty echoed, and no output of their own.
ECHO_ONLY = """$ tty
[ -t 0 ] && echo stdin-is-tty
[ -t 1 ] && echo stdout-is-tty
echo size-now=$(stty size)
"""

HEALTHY = """$ tty
/dev/pts/92
$ [ -t 0 ] && echo stdin-is-tty
stdin-is-tty
$ [ -t 1 ] && echo stdout-is-tty
stdout-is-tty
$ echo size-now=$(stty size)
size-now=24 80
"""

NOT_A_TTY = """$ tty
not a tty
"""


class AnswerLineTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        base = Path(self.tmp.name)
        self.files = base / "files"
        self.files.mkdir()
        adb = base / "adb"
        adb.write_text("#!/bin/sh\n"
                       "test \"$1\" = shell || exit 2\n"
                       "shift\n"
                       "exec sh -c \"$1\"\n")
        adb.chmod(adb.stat().st_mode | stat.S_IEXEC)
        sleep = base / "sleep"
        sleep.write_text("#!/bin/sh\nexit 0\n")
        sleep.chmod(sleep.stat().st_mode | stat.S_IEXEC)
        self.adb = adb
        self.path = f"{base}:{os.environ.get('PATH', '')}"

    def tearDown(self):
        self.tmp.cleanup()

    def await_line(self, pattern: str, evidence: str) -> int:
        (self.files / "evidence.txt").write_text(evidence)
        done = subprocess.run(
            ["bash", "-c",
             f"source '{LIB}'; await_line '{pattern}' 2"],
            capture_output=True, text=True, timeout=30,
            env={**os.environ, "PATH": self.path,
                 "ADB": str(self.adb), "FILES": str(self.files)})
        return done.returncode

    def test_the_echoed_command_is_not_the_stdin_answer(self):
        # The old wait's bare match is why the flake happened: the string is in
        # the echoed line. The line-start match must not accept that.
        self.assertIn("stdin-is-tty", ECHO_ONLY.splitlines()[1])
        self.assertNotEqual(0, self.await_line("stdin-is-tty", ECHO_ONLY))

    def test_the_echoed_command_is_not_the_stdout_answer(self):
        self.assertNotEqual(0, self.await_line("stdout-is-tty", ECHO_ONLY))

    def test_the_shells_own_lines_are_the_answers(self):
        self.assertEqual(0, self.await_line("stdin-is-tty", HEALTHY))
        self.assertEqual(0, self.await_line("stdout-is-tty", HEALTHY))

    def test_the_device_name_is_output_only(self):
        self.assertEqual(0, self.await_line("/dev/pts/[0-9]+", HEALTHY))
        # `tty` on a shell that is not on a pty answers `not a tty`; the check
        # must keep failing that, so the device pattern must not match.
        self.assertNotEqual(0, self.await_line("/dev/pts/[0-9]+", NOT_A_TTY))
        self.assertNotEqual(0, self.await_line("/dev/pts/[0-9]+", ECHO_ONLY))


if __name__ == "__main__":
    unittest.main()
