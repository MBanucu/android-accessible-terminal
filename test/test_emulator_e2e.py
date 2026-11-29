"""Deviceless checks for the emulator e2e wrapper.

No emulator, no adb and no KVM: a fake adb supplies the device table, the
getprop answers, the display profile, the window focus and the Termux package,
and a fake suite is what `samples/e2e.sh` would be. A real hosted run still
needs the AVD; these tests keep the fail-closed parts honest:

  * an attached emulator is selected, a physical serial or an offline emulator
    is not;
  * a non-x86_64 runtime, a wrong display profile and no KVM are refused before
    anything is installed;
  * a missing Termux fails the run instead of skipping it;
  * exit 77 from the suite is a failure;
  * the current-focus/`dumpsys`, `wm size` and `wm density` parsers are pure
    functions over what the device prints.
"""

from __future__ import annotations

import os
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
SCRIPT = ROOT / "ci" / "emulator-e2e.sh"

# The fake device prints what the wrapper asks for and nothing else. `$*` lets
# one case per command shape; the real adb is never on PATH.
FAKE_ADB = """#!/bin/sh
if [ "$1" = "devices" ]; then
    printf 'List of devices attached\\n'
    printf '%s\\n' "${FAKE_ADB_DEVICES-emulator-5554\tdevice}"
    exit 0
fi
case "$*" in
    *"getprop ro.build.version.sdk"*) echo "${FAKE_ADB_API:-35}"; exit 0 ;;
    *"getprop ro.product.cpu.abi"*) echo "${FAKE_ADB_ABI:-x86_64}"; exit 0 ;;
    *"getprop ro.product.model"*) echo Fake_API_35; exit 0 ;;
    *"shell wm size"*) echo "Physical size: ${FAKE_ADB_SIZE:-1440x3200}"; exit 0 ;;
    *"shell wm density"*) echo "Physical density: ${FAKE_ADB_DENSITY:-560}"; exit 0 ;;
    *"shell dumpsys window"*) echo "  mCurrentFocus=Window{1a2b u0 com.android.launcher3/com.android.launcher3.uioverrides.QuickstepLauncher}"; exit 0 ;;
    *"shell pm list packages"*)
        if [ "${FAKE_TERMUX:-1}" = 1 ]; then
            echo "package:com.termux"
        fi
        exit 0 ;;
    *"shell pm path"*) echo "package:/data/app/~~x/base.apk"; exit 0 ;;
    *"install"*) echo "Success"; exit 0 ;;
    *"logcat"*) exit 0 ;;
    *) exit 0 ;;
esac
"""


def write_executable(path: Path, text: str) -> None:
    path.write_text(text, encoding="utf-8")
    path.chmod(0o755)


def fake_env(directory: str, **settings: str) -> dict[str, str]:
    """A PATH with the fake adb, a fake KVM node and a writable cache."""
    bin_dir = Path(directory) / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    write_executable(bin_dir / "adb", FAKE_ADB)
    kvm = Path(directory) / "kvm"
    kvm.write_text("", encoding="utf-8")
    env = os.environ.copy()
    env["PATH"] = str(bin_dir) + os.pathsep + env.get("PATH", "")
    env["KVM_DEVICE"] = str(kvm)
    env["EMULATOR_E2E_CACHE"] = str(Path(directory) / "cache")
    env["EMULATOR_OUT"] = str(Path(directory) / "out")
    for key, value in settings.items():
        if value is None:
            env.pop(key, None)
        else:
            env[key] = value
    return env


def run_wrapper(args: list[str], env: dict[str, str], timeout: int = 90):
    return subprocess.run(["bash", str(SCRIPT), *args], cwd=ROOT, env=env,
                          capture_output=True, text=True, timeout=timeout)


def run_helper(source: str, stdin: str = "") -> subprocess.CompletedProcess:
    """Source the wrapper and call one helper; main() must not run."""
    return subprocess.run(
        ["bash", "-c", f"source '{SCRIPT}'; {source}"],
        input=stdin, capture_output=True, text=True, timeout=30,
    )


class HelperTests(unittest.TestCase):
    def test_an_attached_emulator_is_selected(self):
        done = run_helper(
            "select_emulator",
            "List of devices attached\n"
            "0123456789ABCDEF\tdevice\n"
            "emulator-5554\tdevice\n")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("emulator-5554", done.stdout.strip())

    def test_a_physical_serial_does_not_satisfy_the_gate(self):
        done = run_helper("select_emulator",
                          "List of devices attached\n0123456789ABCDEF\tdevice\n")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("no attached emulator", done.stderr)

    def test_an_offline_emulator_is_not_attached(self):
        done = run_helper("select_emulator",
                          "List of devices attached\nemulator-5554\toffline\n")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("no attached emulator", done.stderr)

    def test_an_explicit_serial_must_be_an_emulator(self):
        done = run_helper("select_emulator 0123456789ABCDEF",
                          "List of devices attached\n0123456789ABCDEF\tdevice\n")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("not an emulator-* serial", done.stderr)

    def test_an_explicit_emulator_that_is_not_attached_is_refused(self):
        done = run_helper("select_emulator emulator-5556",
                          "List of devices attached\nemulator-5554\tdevice\n")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("not attached in the device state", done.stderr)

    def test_the_current_focus_is_the_focused_window(self):
        dump = (
            "WINDOW MANAGER WINDOWS (dumpsys window windows)\n"
            "  Display: mDisplayId=0\n"
            "  mCurrentFocus=Window{1a2b3c u0 io.github.mbanucu.samples.nativeterminal/io.github.mbanucu.samples.nativeterminal.MainActivity}\n"
            "  mFocusedApp=ActivityRecord{4d5e6f u0 com.android.launcher3/.uioverrides.QuickstepLauncher t42}\n"
        )
        done = run_helper("current_focus", dump)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual(
            "io.github.mbanucu.samples.nativeterminal/io.github.mbanucu.samples.nativeterminal.MainActivity",
            done.stdout.strip())

    def test_a_null_current_focus_is_empty_not_the_focused_app(self):
        dump = ("  mCurrentFocus=null\n"
                "  mFocusedApp=ActivityRecord{4d5e6f u0 com.android.launcher3/.Launcher t42}\n")
        done = run_helper("current_focus", dump)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("", done.stdout.strip())

    def test_the_focused_app_is_the_fallback(self):
        dump = ("  mFocusedApp=ActivityRecord{4d5e6f u0 io.github.mbanucu.a11yprobe/.MainActivity t7}\n")
        done = run_helper("current_focus", dump)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("io.github.mbanucu.a11yprobe/.MainActivity",
                         done.stdout.strip())

    def test_a_dump_without_focus_yields_nothing(self):
        done = run_helper("current_focus", "WINDOW MANAGER WINDOWS (dumpsys window windows)\n")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("", done.stdout)

    def test_the_wm_size_parser_reads_the_physical_size(self):
        done = run_helper(
            "parse_wm_size",
            "Physical size: 1440x3200\nOverride size: 1080x1920\n")
        self.assertEqual("1440x3200", done.stdout.strip())

    def test_the_wm_density_parser_reads_the_physical_density(self):
        done = run_helper(
            "parse_wm_density",
            "Physical density: 560\nOverride density: 420\n")
        self.assertEqual("560", done.stdout.strip())

    def test_the_display_profile_is_checked(self):
        done = run_helper("check_display_profile 1440x3200 560")
        self.assertEqual(0, done.returncode, done.stderr)

    def test_a_wrong_display_size_is_refused(self):
        done = run_helper("check_display_profile 1080x1920 560")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("1080x1920", done.stderr)
        self.assertIn("hw.lcd.width", done.stderr)

    def test_a_wrong_density_is_refused(self):
        done = run_helper("check_display_profile 1440x3200 420")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("420", done.stderr)
        self.assertIn("hw.lcd.density", done.stderr)

    def test_check_test_status_passes_zero(self):
        done = run_helper("check_test_status 0")
        self.assertEqual(0, done.returncode, done.stderr)

    def test_check_test_status_turns_77_into_a_failure(self):
        done = run_helper("check_test_status 77")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("exit 77", done.stderr)
        self.assertIn("skip is a failure", done.stderr)

    def test_check_test_status_turns_any_failure_into_a_failure(self):
        done = run_helper("check_test_status 1")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("failed (exit 1)", done.stderr)


class PreflightTests(unittest.TestCase):
    def test_syntax(self):
        done = subprocess.run(["bash", "-n", str(SCRIPT)],
                              capture_output=True, text=True)
        self.assertEqual(0, done.returncode, done.stderr)

    def test_the_script_is_executable(self):
        self.assertTrue(os.access(SCRIPT, os.X_OK))

    def test_no_attached_emulator_fails_the_preflight(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_ADB_DEVICES="0123456789ABCDEF\tdevice")
            done = run_wrapper(["--preflight"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("no attached emulator", done.stderr)
        self.assertNotIn("preflight ok", done.stdout)

    def test_an_attached_emulator_passes_the_preflight(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory)
            done = run_wrapper(["--preflight"], env)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("preflight ok: emulator-5554", done.stdout)
        self.assertIn("1440x3200 at 560 dpi", done.stdout)

    def test_a_non_x86_64_emulator_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_ADB_ABI="arm64-v8a")
            done = run_wrapper(["--preflight"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("x86_64 compatibility coverage", done.stderr)

    def test_an_unexpected_api_level_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_ADB_API="34")
            done = run_wrapper(["--preflight"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("not API 35", done.stderr)

    def test_a_missing_kvm_fails_the_preflight(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory)
            env["KVM_DEVICE"] = str(Path(directory) / "no-kvm")
            done = run_wrapper(["--preflight"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("needs KVM", done.stderr)

    def test_a_display_override_at_test_time_does_not_pass(self):
        # The profile is the AVD's; a run on a 1080x1920 AVD must not look green
        # because the display was resized later.
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_ADB_SIZE="1080x1920")
            done = run_wrapper(["--preflight"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("not 1440x3200", done.stderr)

    def test_a_wrong_density_does_not_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_ADB_DENSITY="420")
            done = run_wrapper(["--preflight"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("not 560 dpi", done.stderr)


class SuiteTests(unittest.TestCase):
    def suite(self, directory: str, body: str) -> str:
        path = Path(directory) / "suite.sh"
        write_executable(path, "#!/usr/bin/env bash\n" + body + "\n")
        return str(path)

    def test_a_77_from_the_suite_fails_the_wrapper(self):
        with tempfile.TemporaryDirectory() as directory:
            suite = self.suite(directory, "echo 'SKIP: no device'; exit 77")
            env = fake_env(directory, E2E_SUITE=suite)
            done = run_wrapper(["--no-build", "--no-provision"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("exit 77", done.stderr)
        self.assertIn("skip is a failure", done.stderr)

    def test_a_missing_termux_fails_the_wrapper(self):
        with tempfile.TemporaryDirectory() as directory:
            suite = self.suite(directory, "exit 0")
            env = fake_env(directory, E2E_SUITE=suite, FAKE_TERMUX="0")
            done = run_wrapper(["--no-build", "--no-provision"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("Termux is not installed", done.stderr)
        self.assertNotIn("samples/e2e.sh passed", done.stdout)

    def test_a_passing_suite_passes_the_wrapper(self):
        with tempfile.TemporaryDirectory() as directory:
            suite = self.suite(
                directory,
                'echo "suite $* stream=$STREAM video=$VIDEO adb=$ADB"; exit 0')
            env = fake_env(directory, E2E_SUITE=suite)
            done = run_wrapper(["--no-build", "--no-provision"], env)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("suite --no-record", done.stdout)
        self.assertIn("stream=0", done.stdout)
        self.assertIn("video=0", done.stdout)
        self.assertIn("adb=adb -s emulator-5554", done.stdout)
        self.assertIn("ok: samples/e2e.sh passed", done.stdout)

    def test_only_is_passed_through_to_the_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            suite = self.suite(directory, 'echo "suite $*"; exit 0')
            env = fake_env(directory, E2E_SUITE=suite)
            done = run_wrapper(
                ["--no-build", "--no-provision", "--only", "cursor,pty"], env)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("suite --no-record --only cursor,pty", done.stdout)

    def test_an_unknown_argument_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory)
            done = run_wrapper(["--nope"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("unknown argument", done.stderr)


if __name__ == "__main__":
    unittest.main()
