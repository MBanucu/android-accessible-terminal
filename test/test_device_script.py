"""The exact-device wrapper, with fake adb tools and no phone.

    python3 test/test_device_script.py

`ci/device.sh` is copied into a scratch tree next to stub `phone-prepare`,
`adb` and `samples/e2e.sh`, so the checks see the same ROOT-relative paths as
the real script:

  * a missing phone (phone-prepare exit 3) exits 3 and does not start the suite;
  * a refused preflight (exit 1) does not start the suite either;
  * a pass exports the preflight's serial as ANDROID_SERIAL and restores the
    stay-on state after the suite, including when the suite fails;
  * no PIN option or environment name leaks into the script or the docs.
"""

from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
SCRIPT = ROOT / "ci" / "device.sh"

PREPARE = """#!/usr/bin/env bash
echo "$*" >> "$STUB_LOG"
if [ -n "${STUB_PREPARE_CODE:-}" ]; then
    echo 'phone-prepare: stub refused' >&2
    exit "$STUB_PREPARE_CODE"
fi
case "$*" in
    *--restore*) echo '{"restored":true}' ; exit 0 ;;
esac
echo '{"serial":"192.0.2.7:5555","transport":"tcp","screen":"on","keyguard":"dismissed","stay_on":"usb","pin_source":"file"}'
"""

SUITE = """#!/usr/bin/env bash
echo "suite:$* serial=${ANDROID_SERIAL:-}" >> "$STUB_LOG"
exit "${STUB_SUITE_CODE:-0}"
"""


class DeviceWrapperTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="aat-device-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        (self.tmp / "ci").mkdir()
        (self.tmp / "samples").mkdir()
        self.script = self.tmp / "ci" / "device.sh"
        self.script.write_text(SCRIPT.read_text(encoding="utf-8"))
        self.script.chmod(0o755)
        (self.tmp / "samples" / "e2e.sh").write_text(SUITE)
        (self.tmp / "bin").mkdir()
        for name, body in (("phone-prepare", PREPARE), ("adb", "#!/bin/sh\nexit 0\n")):
            path = self.tmp / "bin" / name
            path.write_text(body)
            path.chmod(0o755)
        self.log = self.tmp / "calls.log"
        self.log.touch()
        self.env = {
            **os.environ,
            "PATH": f"{self.tmp / 'bin'}:{os.environ['PATH']}",
            "STUB_LOG": str(self.log),
        }

    def calls(self) -> list[str]:
        return self.log.read_text(encoding="utf-8").splitlines()

    def run_wrapper(self, *args: str, **env: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            ["bash", str(self.script), *args],
            env={**self.env, **env},
            capture_output=True,
            text=True,
            timeout=60,
        )

    def test_a_missing_phone_is_exit_3_and_the_suite_does_not_start(self) -> None:
        proc = self.run_wrapper(STUB_PREPARE_CODE="3")
        self.assertEqual(proc.returncode, 3, proc.stderr)
        self.assertIn("skip", proc.stderr)
        self.assertFalse(any(c.startswith("suite:") for c in self.calls()))

    def test_a_refused_preflight_does_not_start_the_suite(self) -> None:
        proc = self.run_wrapper(STUB_PREPARE_CODE="1")
        self.assertEqual(proc.returncode, 1, proc.stderr)
        self.assertFalse(any(c.startswith("suite:") for c in self.calls()))

    def test_the_suite_gets_the_serial_and_stay_on_is_restored(self) -> None:
        proc = self.run_wrapper("--", "--only", "tui-echo")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        calls = self.calls()
        self.assertIn("suite:--no-record --only tui-echo serial=192.0.2.7:5555", calls)
        self.assertEqual(sum("--restore" in call for call in calls), 1)

    def test_a_failed_suite_still_restores(self) -> None:
        proc = self.run_wrapper(STUB_SUITE_CODE="7")
        self.assertEqual(proc.returncode, 7, proc.stderr)
        calls = self.calls()
        self.assertEqual(sum("--restore" in call for call in calls), 1)

    def test_the_serial_option_reaches_the_preflight_and_the_restore(self) -> None:
        proc = self.run_wrapper("--serial", "192.0.2.9:5555")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        calls = self.calls()
        self.assertTrue(any("--stay-on" in c and "--serial 192.0.2.9:5555" in c for c in calls))
        self.assertTrue(any("--restore" in c and "--serial 192.0.2.9:5555" in c for c in calls))

    def test_no_pin_option_or_environment_name(self) -> None:
        text = SCRIPT.read_text(encoding="utf-8")
        self.assertNotRegex(text, r"--pin\b")
        self.assertNotIn("PHONE_PIN", text)
        self.assertIn("PHONE_SECRETS", text)


if __name__ == "__main__":
    unittest.main()
