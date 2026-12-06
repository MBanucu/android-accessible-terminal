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
  * a Termux without `python3` gets it installed before the suite, because the
    TUI checks run their programs there and a skip is not a pass;
  * the app's evidence file is required after a `pm clear` launch, and its
    absence fails before the suite and leaves the directory diagnostics;
  * exit 77 from the suite is a failure;
  * the current-focus/`dumpsys`, `wm size` and `wm density` parsers are pure
    functions over what the device prints;
  * every run logs `wm size`, `wm density` and the suite's grid, and only the
    AVD display profile (not the grid) can fail the run.
"""

from __future__ import annotations

import os
import re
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
    *"shell wm size"*) echo "Physical size: ${FAKE_ADB_SIZE:-1080x2400}"; exit 0 ;;
    *"shell wm density"*) echo "Physical density: ${FAKE_ADB_DENSITY:-480}"; exit 0 ;;
    *activity:created*) exit "${FAKE_EVIDENCE_EXIT:-1}" ;;
    *"shell dumpsys window"*)
        if [ -n "${FAKE_ADB_FOCUS+x}" ]; then
            printf '%s\n' "$FAKE_ADB_FOCUS"
        else
            echo "  mCurrentFocus=Window{1a2b u0 com.android.launcher3/com.android.launcher3.uioverrides.QuickstepLauncher}"
        fi
        exit 0 ;;
    *"shell pm list packages"*)
        if [ "${FAKE_TERMUX:-1}" = 1 ]; then
            echo "package:com.termux"
        fi
        exit 0 ;;
    *"shell pm list features"*)
        if [ "${FAKE_TOUCHSCREEN:-1}" = 1 ]; then
            echo "feature:android.hardware.touchscreen"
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


# A stand-in for samples/perf.sh: the wrapper's only contract with it is exit 0
# and a complete perf.json under --out. The real script starts PerfActivity.
FAKE_PERF = """#!/usr/bin/env bash
out=""
while (($#)); do
    case $1 in
        --out) out=$2; shift ;;
        --out=*) out=${1#*=} ;;
    esac
    shift
done
mkdir -p "${out:-.}"
cat > "${out:-.}/perf.json" <<'JSON'
{"schema":1,"complete":true,"device":{"manufacturer":"Fake","model":"Fake","device":"fake","api":35,"widthPx":1440,"heightPx":3200,"densityDpi":560,"refreshHz":60},"budget":{"p95Ms":33.33,"maxMs":66.67,"basis":"fake"},"cases":[]}
JSON
"""


def fake_env(directory: str, **settings: str) -> dict[str, str]:
    """A PATH with the fake adb, a fake KVM node and a writable cache."""
    bin_dir = Path(directory) / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    write_executable(bin_dir / "adb", FAKE_ADB)
    perf = Path(directory) / "perf.sh"
    write_executable(perf, FAKE_PERF)
    kvm = Path(directory) / "kvm"
    kvm.write_text("", encoding="utf-8")
    env = os.environ.copy()
    env["PATH"] = str(bin_dir) + os.pathsep + env.get("PATH", "")
    env["KVM_DEVICE"] = str(kvm)
    env["EMULATOR_E2E_CACHE"] = str(Path(directory) / "cache")
    env["EMULATOR_OUT"] = str(Path(directory) / "out")
    env["PERF_SCRIPT"] = str(perf)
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
            "Physical density: 640\nOverride density: 420\n")
        self.assertEqual("640", done.stdout.strip())

    def test_the_grid_parser_reads_the_suite_resize_line(self):
        done = run_helper(
            "parse_suite_grid",
            "ok   resize: the view's grid is 80x45 -> 80x28\n"
            "ok   resize: the pty reports 28 80, the grid the view has\n")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("80x45 -> 80x28", done.stdout.strip())

    def test_the_grid_parser_is_empty_when_the_suite_never_resized(self):
        done = run_helper("parse_suite_grid", "FAILURES after 12s\n")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("", done.stdout.strip())

    def test_the_display_profile_is_checked(self):
        done = run_helper("check_display_profile 1080x2400 480")
        self.assertEqual(0, done.returncode, done.stderr)

    def test_a_wrong_display_size_is_refused(self):
        done = run_helper("check_display_profile 1080x1920 640")
        self.assertNotEqual(0, done.returncode)
        self.assertIn("1080x1920", done.stderr)
        self.assertIn("hw.lcd.width", done.stderr)

    def test_a_wrong_density_is_refused(self):
        done = run_helper("check_display_profile 1080x2400 420")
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
            run = (Path(env["EMULATOR_OUT"]) / "run.log").read_text(encoding="utf-8")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("preflight ok: emulator-5554", done.stdout)
        self.assertIn("1080x2400 at 480 dpi", done.stdout)
        # wm size and wm density are the device's own answers, logged so a run
        # can be compared with the phone without guessing from the AVD config.
        self.assertIn("wm size: 1080x2400", run)
        self.assertIn("wm density: 480 dpi", run)

    def test_a_launcher_that_has_not_focused_yet_does_not_fail_the_preflight(self):
        # A headless AVD can spend a minute without focus; the app launch is
        # where focus becomes a gate, not the boot.
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_ADB_FOCUS="  mCurrentFocus=null",
                           FOCUS_TRIES="1")
            done = run_wrapper(["--preflight"], env)
            device = (Path(env["EMULATOR_OUT"]) / "device.txt").read_text(encoding="utf-8")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("preflight ok", done.stdout)
        self.assertIn("focus=none", device)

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
        self.assertIn("not 1080x2400", done.stderr)

    def test_a_wrong_density_does_not_pass(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_ADB_DENSITY="420")
            done = run_wrapper(["--preflight"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("not 480 dpi", done.stderr)

    def test_preflight_silences_system_error_dialogs(self):
        # A launcher ANR dialog took the focus the app gate waits for, while the
        # app was up and drawing behind it. There is nobody to press "Wait".
        text = SCRIPT.read_text(encoding="utf-8")
        self.assertIn("settings put global hide_error_dialogs 1", text)
        self.assertIn("android.intent.action.CLOSE_SYSTEM_DIALOGS", text)

    def test_preflight_records_whether_the_avd_can_receive_a_touch(self):
        # An image without a touchscreen drops accessibility gestures while the
        # service still reports completion. The suite's only touch check would
        # fail as if the app were broken, so the run has to say which it was.
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory)
            done = run_wrapper(["--preflight"], env)
            declared = (Path(env["EMULATOR_OUT"]) / "input.txt").read_text(encoding="utf-8")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("touchscreen=declared", declared)

        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_TOUCHSCREEN="0")
            done = run_wrapper(["--preflight"], env)
            missing = (Path(env["EMULATOR_OUT"]) / "input.txt").read_text(encoding="utf-8")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("touchscreen=missing", missing)


class GridLoggingTests(unittest.TestCase):
    """The suite's grid is logged on every run, and it never gates the run."""

    def run_suite(self, directory, status, report_grid=True):
        env = fake_env(directory)
        out = Path(env["EMULATOR_OUT"])
        out.mkdir(parents=True, exist_ok=True)
        suite = Path(directory) / "suite.sh"
        lines = ["#!/bin/sh"]
        if report_grid:
            lines.append('echo "ok   resize: the view\'s grid is 80x45 -> 80x28"')
        lines.append(f"exit {status}")
        suite.write_text("\n".join(lines) + "\n", encoding="utf-8")
        suite.chmod(0o755)
        env["E2E_SUITE"] = str(suite)
        done = subprocess.run(
            ["bash", "-c", f"source '{SCRIPT}'; SERIAL=emulator-5554; run_suite"],
            cwd=ROOT, env=env, capture_output=True, text=True, timeout=60)
        return done, (out / "run.log").read_text(encoding="utf-8")

    def test_a_passing_suite_logs_the_grid_and_stays_green(self):
        with tempfile.TemporaryDirectory() as directory:
            done, run = self.run_suite(directory, 0)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("grid: 80x45 -> 80x28 (samples/e2e.sh resize check)", run)

    def test_a_failing_suite_still_logs_the_grid(self):
        # The grid is evidence about which viewport failed, so it has to be in
        # the log before check_test_status exits.
        with tempfile.TemporaryDirectory() as directory:
            done, run = self.run_suite(directory, 1)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("grid: 80x45 -> 80x28", run)
        self.assertIn("failed (exit 1)", done.stderr)

    def test_a_suite_that_never_reached_the_resize_is_not_failed_on_the_grid(self):
        with tempfile.TemporaryDirectory() as directory:
            done, run = self.run_suite(directory, 0, report_grid=False)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("grid: not reported", run)


class EvidenceTests(unittest.TestCase):
    """The pre-suite proof that the app can write the file the suite reads."""

    def run_helper(self, env, source, timeout=30):
        return subprocess.run(
            ["bash", "-c", f"source '{SCRIPT}'; SERIAL=emulator-5554; {source}"],
            cwd=ROOT, env=env, capture_output=True, text=True, timeout=timeout)

    def test_missing_evidence_fails_and_leaves_diagnostics(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_EVIDENCE_EXIT="1")
            out = Path(env["EMULATOR_OUT"])
            out.mkdir(parents=True)
            done = self.run_helper(env, "require_evidence 1")
            self.assertNotEqual(0, done.returncode)
            self.assertIn("not writable", done.stdout + done.stderr)
            self.assertIn("the app's external files directory", done.stdout + done.stderr)
            report = (out / "evidence-dir.txt").read_text(encoding="utf-8")
            self.assertIn("/sdcard/Android/data/io.github.mbanucu.samples.nativeterminal/files/evidence.txt",
                          report)
            self.assertIn("== mounts", report)

    def test_present_evidence_passes_and_names_the_path(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory, FAKE_EVIDENCE_EXIT="0")
            Path(env["EMULATOR_OUT"]).mkdir(parents=True)
            done = self.run_helper(env, "require_evidence 1")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("the app wrote", done.stdout)
        self.assertIn("/sdcard/Android/data/io.github.mbanucu.samples.nativeterminal/files/evidence.txt",
                      done.stdout)

    def test_diagnostics_are_written_even_without_a_device_answer(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory)
            Path(env["EMULATOR_OUT"]).mkdir(parents=True)
            done = self.run_helper(env, "collect_evidence_diagnostics")
            report = (Path(env["EMULATOR_OUT"]) / "evidence-dir.txt").read_text(encoding="utf-8")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("== window and keyguard", report)
        self.assertIn("== package", report)


class SampleSourceTests(unittest.TestCase):
    """A guard for the sample change the emulator run needed.

    The app has no JVM test target, so this pins the two properties that made
    the failure invisible: a write error that was caught and dropped, and a
    path resolved once into a directory `pm clear` had deleted.
    """

    SOURCE = (ROOT / "samples" / "native-terminal" / "src" / "io" / "github" /
              "mbanucu" / "samples" / "nativeterminal" / "MainActivity.java")

    def test_a_write_failure_is_logged_instead_of_swallowed(self):
        text = self.SOURCE.read_text(encoding="utf-8")
        self.assertNotIn("new FileOutputStream(evidence, true)", text)
        self.assertIn('Log.e(TAG, "evidence write failed: " + file, failed)', text)

    def test_the_evidence_directory_is_recreated_per_write(self):
        text = self.SOURCE.read_text(encoding="utf-8")
        self.assertIn("directory.mkdirs()", text)
        self.assertIn("getFilesDir()", text)
        self.assertIn("private File evidenceFile()", text)

    def test_no_ime_does_not_ask_for_focus_that_raises_the_keyboard(self):
        # requestFocus() is what shows the IME; hiding it afterwards races the
        # animation on a slow device, and the selection check's touch landed on
        # the keyboard instead of the row it measured.
        text = self.SOURCE.read_text(encoding="utf-8")
        block = text[text.index("if (noIme) {"):text.index("\n        probeForeignPrograms();")]
        branch = block[:block.index("} else {")]
        self.assertNotIn("terminal.requestFocus()", branch)
        self.assertIn("terminal.requestFocus()", block)
        self.assertIn("SOFT_INPUT_STATE_ALWAYS_HIDDEN", branch)
        # An IME restored over the launch must not resize this page: the
        # window keeps its size and the inset listener does not pad for a
        # keyboard either.
        self.assertIn("SOFT_INPUT_ADJUST_NOTHING", branch)
        self.assertNotIn("SOFT_INPUT_ADJUST_RESIZE", branch)
        self.assertIn("if (!noIme) {", text)

    # Pages the checks only read what was drawn: printed once, or (background)
    # redrawn only when a key arrives, which the check never sends. The IME
    # must not resize any of them.
    ONE_SHOT = {
        "gridProbe", "opencodeEntry", "recordEntry", "replayTermux", "replay",
        "selection", "symbols", "modes", "colors", "cursor", "fake",
        "tabs", "scroll", "edit", "graphemes", "ptyFlags", "background",
        "log",
    }
    # Pages whose subject is typed input, so they keep the keyboard: the shell,
    # the interactive TUIs and the Termux sessions. `ptyRaw` is here because
    # its check types one byte and asserts it arrived; `ptyFlags` and the tty
    # demos only read their rows, so they are one-shot.
    INPUT_PAGES = {
        "shell", "termux", "opencode", "tui", "echo", "ptyRaw", "typing",
        "tuiTyping", "tuiTypingLoad", "width", "widthForeground",
        "symbolsForeground", "opencodeForeground",
    }

    def test_one_shot_pages_default_to_no_ime(self):
        # 46363304730 and 46364291868 failed on `colour`/`cursor` because those
        # one-shot pages were shrunk by an IME after they drew: #42 keeps the
        # newest rows, so the fixed rows the pixel band and the absolute-row
        # cursor demo read had moved. The guard is the launch default, not a
        # per-check flag, so the same class cannot come back through a new demo.
        #
        # Why the shrink itself is not asserted here: that is the JVM
        # resize/viewport tests and the diag/42-ime-interactive scratch run's
        # job. This is the device-free proof that the default exists and covers
        # every one-shot page while leaving the typed-into pages alone.
        text = self.SOURCE.read_text(encoding="utf-8")
        self.assertIn('getBooleanExtra("noIme", drawsOnce(getIntent()))', text)
        start = text.index("private static final String[] ONE_SHOT_PAGES")
        block = text[start:text.index("};", start)]
        listed = set(re.findall(r'"([A-Za-z]+)"', block))
        self.assertEqual(self.ONE_SHOT, listed)
        self.assertFalse(self.INPUT_PAGES & listed)
        # No one-shot check may opt back into the IME per launch, and the only
        # explicit flag left is the shell-based `rows` check, which is an input
        # page asking for a fixed grid.
        suite = (ROOT / "samples" / "e2e.sh").read_text(encoding="utf-8")
        explicit = [line.strip() for line in suite.splitlines()
                    if "--ez noIme" in line]
        self.assertEqual(["launch --ez shell true --ez noIme true"], explicit)
        # Every page the suite launches has been classified. A new demo cannot
        # slip in on the IME side without this failing until it is put in one
        # of the two sets above.
        launch_lines = [line for line in suite.splitlines()
                        if line.strip().startswith("launch ")]
        launched = set(re.findall(r"--ez\s+([A-Za-z][A-Za-z0-9]*)",
                                  "\n".join(launch_lines)))
        # These are layout/measurement modifiers, not pages: `parentScroll`
        # wraps the named page in a ScrollView for the drag-ownership check, and
        # `logWide` adds the long line the text-size check wraps.
        launched -= {"sizeProbes", "noIme", "parentScroll", "logWide"}
        self.assertLessEqual(launched, self.ONE_SHOT | self.INPUT_PAGES,
                             "unclassified launch: %s"
                             % sorted(launched - self.ONE_SHOT - self.INPUT_PAGES))

    def test_a_touch_is_evidence_and_a_failed_copy_names_its_focus(self):
        # A long press and a tap leave the same nodes. A run that selected
        # nothing needs to know whether the finger was injected, arrived at the
        # window, or reached the view, and a copy that put nothing on the
        # clipboard needs to know whether the window was focused.
        text = self.SOURCE.read_text(encoding="utf-8")
        self.assertIn('"touch:" + where + ":"', text)
        self.assertIn("public boolean dispatchTouchEvent(MotionEvent event)", text)
        self.assertIn("public void onWindowFocusChanged(boolean focused)", text)
        self.assertIn('writeEvidence("window:focus " + focused)', text)
        self.assertIn("hasWindowFocus()", text)
        self.assertIn('writeEvidence("selection:focus window="', text)

    def test_the_selection_demo_outgrows_a_tall_grid(self):
        # The fling check needs scrollback. Forty history rows fit on the
        # eighty-row grid of the API 35 emulator, so there was nothing to
        # scroll there even though a phone's twenty-four rows scrolled.
        text = self.SOURCE.read_text(encoding="utf-8")
        demo = text[text.index("private void startSelectionDemo"):]
        demo = demo[:demo.index("private static String base64")]
        self.assertIn("Math.max(60, gridRows + 20)", demo)
        self.assertIn("selection:drawn rows=", demo)


class TerminalSourceTests(unittest.TestCase):
    """The view-side rules the emulator run pins down."""

    SOURCE = (ROOT / "terminal" / "src" / "main" / "java" / "io" / "github" /
              "mbanucu" / "terminal" / "TerminalView.java")

    def test_shrinking_for_the_floor_gives_exactly_the_floor(self):
        # Re-measuring the shrunken glyph and flooring width / advance made the
        # API 35 emulator an 81-column grid: the graphemes program writes at
        # column 80 and expects it to be the last one.
        text = self.SOURCE.read_text(encoding="utf-8")
        block = text[text.index("protected void onSizeChanged"):]
        block = block[:block.index("int rows =")]
        self.assertIn("cellWidth = Math.max(1f, width / (float) MIN_COLUMNS);", block)
        self.assertIn("cols = MIN_COLUMNS;", block)

    def test_a_press_held_past_the_timeout_selects_even_if_the_timer_starved(self):
        # DOWN posts the timer on this thread; a frame longer than the timeout
        # leaves DOWN and UP queued together and UP removes the callback first.
        text = self.SOURCE.read_text(encoding="utf-8")
        up = text[text.index("private boolean onScrollTouch"):]
        up = up[:up.index("case MotionEvent.ACTION_CANCEL:")]
        self.assertIn("event.getEventTime() - event.getDownTime()", up)
        self.assertIn("selection.selectWordOrLineAt", up)


class ProbeSourceTests(unittest.TestCase):
    """The action log is evidence a suite reads after the fact."""

    SOURCE = (ROOT / "a11y-probe" / "src" / "io" / "github" / "mbanucu" /
              "a11yprobe" / "ProbeService.java")

    def test_an_action_names_the_package_of_the_node_it_acted_on(self):
        # samples/e2e.sh's session check greps actions.txt for
        # "package=<app>", which could never match a label without it.
        text = self.SOURCE.read_text(encoding="utf-8")
        label = text[text.index("private static String nodeLabel"):]
        label = label[:label.index("}")]
        self.assertIn('"package=" + node.getPackageName()', label)

    def test_a_gesture_records_the_window_it_was_sent_to(self):
        # A gesture goes to the focused window, which is not necessarily the one
        # the dump found; a selection that touched nothing has to say which.
        text = self.SOURCE.read_text(encoding="utf-8")
        swipe = text[text.index("static ProbeReply swipe"):]
        swipe = swipe[:swipe.index("private static int[] point")]
        self.assertIn("focusOwner(instance)", swipe)
        self.assertIn("getRootInActiveWindow()", text)


class TermuxPythonTests(unittest.TestCase):
    """The TUI checks run python3 in Termux; the bootstrap does not ship it."""

    FAKE = """#!/bin/sh
case "$*" in
    *"command -v python3"*) exit ${FAKE_PYTHON_PRESENT:-1} ;;
    *"apt install -y python"*) echo "Setting up python (3.12.0) ..."; exit 0 ;;
    *"import curses"*) exit 0 ;;
    *"python3 -V"*) echo "Python 3.12.0"; exit 0 ;;
    *) echo "unexpected adb call: $*" >&2; exit 1 ;;
esac
"""

    def run_ensure(self, directory: str, **settings: str) -> subprocess.CompletedProcess:
        bin_dir = Path(directory) / "bin"
        bin_dir.mkdir(parents=True, exist_ok=True)
        write_executable(bin_dir / "adb", self.FAKE)
        out = Path(directory) / "out"
        out.mkdir(parents=True, exist_ok=True)
        env = os.environ.copy()
        env.update(settings)
        env["PATH"] = str(bin_dir) + os.pathsep + env.get("PATH", "")
        return subprocess.run(
            ["bash", "-c",
             f"source '{SCRIPT}'; OUT='{out}'; SERIAL=emulator-5554; ensure_termux_python"],
            env=env, capture_output=True, text=True, timeout=30)

    def test_a_fresh_bootstrap_gets_python_before_the_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            done = self.run_ensure(directory)
            log = (Path(directory) / "out" / "termux-python.txt").read_text(encoding="utf-8")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("installing python3 into Termux", done.stdout)
        self.assertIn("Setting up python", log)
        self.assertIn("Python 3.12.0 with curses", done.stdout)

    def test_a_termux_that_already_has_python_is_not_installed_again(self):
        with tempfile.TemporaryDirectory() as directory:
            done = self.run_ensure(directory, FAKE_PYTHON_PRESENT="0")
            log = Path(directory) / "out" / "termux-python.txt"
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("Termux already has python3", done.stdout)
        self.assertFalse(log.exists())

    def test_a_failed_install_names_its_log_instead_of_running_the_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            bin_dir = Path(directory) / "bin"
            bin_dir.mkdir(parents=True, exist_ok=True)
            write_executable(bin_dir / "adb",
                             "#!/bin/sh\n"
                             "case \"$*\" in\n"
                             "  *'command -v python3'*) exit 1 ;;\n"
                             "  *) echo 'E: could not resolve the mirror' >&2; exit 100 ;;\n"
                             "esac\n")
            out = Path(directory) / "out"
            out.mkdir(parents=True, exist_ok=True)
            env = os.environ.copy()
            env["PATH"] = str(bin_dir) + os.pathsep + env.get("PATH", "")
            done = subprocess.run(
                ["bash", "-c",
                 f"source '{SCRIPT}'; OUT='{out}'; SERIAL=emulator-5554; ensure_termux_python"],
                env=env, capture_output=True, text=True, timeout=30)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("could not install python3", done.stderr)
        self.assertIn("E: could not resolve the mirror", done.stderr)


class SuiteSourceTests(unittest.TestCase):
    """The suite and wrapper keep a failed check's own account."""

    def test_a_failed_check_keeps_its_evidence_past_the_next_pm_clear(self):
        # Every launch clears the app's external files directory, so the only
        # surviving evidence of a failure was the last launch's. The selection
        # check failed five times on evidence nobody could read afterwards.
        text = (ROOT / "samples" / "e2e.sh").read_text(encoding="utf-8")
        self.assertIn("KEPT_EVIDENCE=/sdcard/e2e-evidence.txt", text)
        self.assertIn("cat '$FILES/evidence.txt' >> '$KEPT_EVIDENCE'", text)

    def test_the_wrapper_pulls_the_kept_evidence(self):
        text = SCRIPT.read_text(encoding="utf-8")
        self.assertIn("/sdcard/e2e-evidence.txt", text)
        self.assertIn("failed-evidence.txt", text)

    def test_an_evidence_line_is_parsed_with_its_block_prefix(self):
        # writeEvidence prefixes every line with "### ", but the selection
        # checks grepped '^selection:state' - which matches nothing. The app had
        # selected "first" and copied it, and every answer parsed as ''; five
        # checks failed while the app was right.
        text = (ROOT / "samples" / "e2e.sh").read_text(encoding="utf-8")
        self.assertNotIn("grep -a '^selection:", text)
        self.assertIn("grep -a '^### selection:state'", text)
        self.assertIn("grep -a '^### selection:copy '", text)
        self.assertIn("grep -a '^### selection:copy-all '", text)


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
                'echo "suite $* run=$E2E_RUN_DIR adb=$ADB"'
                ' serial=$ANDROID_SERIAL; exit 0')
            env = fake_env(directory, E2E_SUITE=suite)
            done = run_wrapper(["--no-build", "--no-provision"], env)
        self.assertEqual(0, done.returncode, done.stderr)
        # Recorded by default, and the run directory is under the artifact root.
        self.assertIn("suite  run=", done.stdout)
        self.assertIn("/out/run ", done.stdout)
        # A single-word ADB: samples/e2e.sh runs `timeout "$ADB" shell ...`, and
        # "adb -s emulator-5554" is not a program `timeout` can execute.
        self.assertIn("adb=adb ", done.stdout)
        self.assertIn("serial=emulator-5554", done.stdout)
        self.assertIn("ok: samples/e2e.sh passed", done.stdout)
        # The measurement is recorded and printed before the suite; timing is
        # not an assertion, but the JSON must be complete.
        self.assertIn("perf-json:", done.stdout)
        self.assertLess(done.stdout.index("perf-json:"),
                        done.stdout.index("suite  run="))

    def test_a_failing_perf_measurement_stops_before_the_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            suite = self.suite(directory, 'echo "suite ran"; exit 0')
            perf = Path(directory) / "perf-fail.sh"
            write_executable(perf, "#!/bin/sh\n echo 'no device' >&2; exit 3\n")
            env = fake_env(directory, E2E_SUITE=suite, PERF_SCRIPT=str(perf))
            done = run_wrapper(["--no-build", "--no-provision"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("perf.sh failed (exit 3)", done.stderr)
        self.assertNotIn("suite ran", done.stdout)

    def test_an_incomplete_perf_result_fails_the_wrapper(self):
        with tempfile.TemporaryDirectory() as directory:
            suite = self.suite(directory, 'echo "suite ran"; exit 0')
            perf = Path(directory) / "perf-incomplete.sh"
            write_executable(
                perf,
                "#!/bin/sh\n"
                "out=\n"
                "while [ $# -gt 0 ]; do\n"
                "  case $1 in --out) out=$2; shift ;; --out=*) out=${1#*=} ;; esac\n"
                "  shift\n"
                "done\n"
                "mkdir -p \"$out\"\n"
                "printf '%s\\n' '{\"schema\":1,\"complete\":false,\"cases\":[]}'"
                " > \"$out/perf.json\"\n")
            env = fake_env(directory, E2E_SUITE=suite, PERF_SCRIPT=str(perf))
            done = run_wrapper(["--no-build", "--no-provision"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("not complete", done.stderr)
        self.assertNotIn("suite ran", done.stdout)

    def test_only_is_passed_through_to_the_suite(self):
        with tempfile.TemporaryDirectory() as directory:
            suite = self.suite(directory, 'echo "suite $*"; exit 0')
            env = fake_env(directory, E2E_SUITE=suite)
            done = run_wrapper(
                ["--no-build", "--no-provision", "--only", "cursor,pty"], env)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("suite --only cursor,pty", done.stdout)

    def test_an_unknown_argument_is_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            env = fake_env(directory)
            done = run_wrapper(["--nope"], env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("unknown argument", done.stderr)


if __name__ == "__main__":
    unittest.main()
