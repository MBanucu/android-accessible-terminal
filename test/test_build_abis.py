"""Deviceless checks for the ABI-aware native sample build.

The build itself needs an Android SDK and an NDK, so these tests replace the
pinned tool and the compiler with scripts that record their arguments and write
the files the build would write. That is enough to pin the contract the
emulator job relies on:

  * the default is still one ABI through the tool's `apk --jni` path, which is
    the phone build, and `--abi arm64-v8a` is what the tool defaults to;
  * `NATIVE_ABIS=x86_64` stays on that same path with a different `--abi`;
  * two ABIs compile each target and compose the tool's
    link/compile/dex/package/sign with both `lib/<abi>/` directories present;
  * an unknown or empty ABI list fails before anything is built;
  * the multi-ABI path merges an `--include` dependency into the one jar the
    tool's `dex` takes, rather than growing a d8 step of its own.

    python3 -m unittest discover -s test -p 'test_*.py'

No device, no SDK, no NDK, no network.
"""

from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BUILD = ROOT / "samples" / "build.sh"

# The tool records every call. `version` is what build.sh runs to prove the tool
# exists; `package` also records the lib/ tree it is handed, because the build's
# temp directory is gone by the time the test looks.
FAKE_TOOL = """#!/usr/bin/env bash
set -euo pipefail
command=${1:-}
printf 'tool %s\\n' "$*" >> "$CALLS"
if [ "$command" = version ]; then
    echo 'apkbuild 1.2.1'
    exit 0
fi
out=""
lib=""
prev=""
for arg in "$@"; do
    [ "$prev" = --out ] && out=$arg
    [ "$prev" = --lib ] && lib=$arg
    prev=$arg
done
if [ "$command" = compile ] && [ -n "$out" ]; then
    mkdir -p "$out"
elif [ -n "$out" ]; then
    mkdir -p "$(dirname "$out")"
    printf 'fake' > "$out"
fi
if [ "$command" = package ] && [ -n "$lib" ]; then
    find "$lib" -type f | sed 's/^/lib /' >> "$CALLS"
fi
exit 0
"""

FAKE_CC = """#!/usr/bin/env bash
set -euo pipefail
printf 'cc %s\\n' "$*" >> "$CALLS"
out=""
prev=""
for arg in "$@"; do
    [ "$prev" = -o ] && out=$arg
    prev=$arg
done
mkdir -p "$(dirname "$out")"
printf 'so' > "$out"
"""


def write_executable(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    path.chmod(0o755)


def make_tree(directory: str, app: str = "native-terminal",
              jni: bool = True, source: str = "class A {}") -> Path:
    """A minimal repository: build.sh, the pinned tool, and one sample."""
    root = Path(directory)
    (root / "samples").mkdir(parents=True)
    shutil.copy2(BUILD, root / "samples" / "build.sh")
    shutil.copy2(BUILD.parent / "published.sh",
                 root / "samples" / "published.sh")
    write_executable(root / "third_party" / "termux-apkbuild" / "bin" / "apkbuild",
                     FAKE_TOOL)
    write_executable(root / "clang", FAKE_CC)
    app_dir = root / "samples" / app
    (app_dir / "src").mkdir(parents=True)
    (app_dir / "AndroidManifest.xml").write_text(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
        f'package="io.github.mbanucu.samples.{app.replace("-", "")}" />',
        encoding="utf-8")
    (app_dir / "src" / "A.java").write_text(source, encoding="utf-8")
    if jni:
        (app_dir / "jni").mkdir()
        (app_dir / "jni" / "pty.c").write_text("int pty;\n", encoding="utf-8")
    (root / "calls.txt").write_text("", encoding="utf-8")
    return root


def run_build(root: Path, **settings: str):
    calls = root / "calls.txt"
    calls.write_text("", encoding="utf-8")
    env = os.environ.copy()
    env["ADB_CONNECT"] = "0"
    env["CALLS"] = str(calls)
    env["CC"] = str(root / "clang")
    env.pop("NATIVE_ABIS", None)
    for key, value in settings.items():
        if value is None:
            env.pop(key, None)
        else:
            env[key] = value
    done = subprocess.run(["bash", "samples/build.sh", "native-terminal"],
                          cwd=root, env=env, capture_output=True, text=True,
                          timeout=60)
    return done, calls.read_text(encoding="utf-8")


class SingleAbiTests(unittest.TestCase):
    def test_the_default_is_the_phone_build_through_the_tool(self):
        with tempfile.TemporaryDirectory() as directory:
            root = make_tree(directory)
            done, calls = run_build(root)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("tool apk ", calls)
        self.assertIn("--abi arm64-v8a", calls)
        self.assertIn("--jni ", calls)
        self.assertIn("--jni-name native-terminal", calls)
        self.assertIn("--out ", calls)
        # One subcommand: no composed link/compile/dex/package/sign.
        self.assertNotIn("tool link ", calls)
        self.assertNotIn("tool dex ", calls)
        self.assertNotIn("cc ", calls)

    def test_one_explicit_abi_stays_on_the_tool_path(self):
        with tempfile.TemporaryDirectory() as directory:
            root = make_tree(directory)
            done, calls = run_build(root, NATIVE_ABIS="x86_64")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("tool apk ", calls)
        self.assertIn("--abi x86_64", calls)
        self.assertNotIn("--abi arm64-v8a", calls)
        self.assertNotIn("tool link ", calls)


class MultiAbiTests(unittest.TestCase):
    def test_two_abis_compile_both_and_package_both_libraries(self):
        with tempfile.TemporaryDirectory() as directory:
            root = make_tree(directory)
            done, calls = run_build(root, NATIVE_ABIS="arm64-v8a,x86_64")
            apk = root / "samples" / "out" / "native-terminal.apk"
            self.assertTrue(apk.is_file(), "the composed build wrote no APK")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("cc --target=arm64-v8a-linux-android24", calls)
        self.assertIn("cc --target=x86_64-linux-android24", calls)
        self.assertIn("lib/arm64-v8a/libnative_terminal.so", calls)
        self.assertIn("lib/x86_64/libnative_terminal.so", calls)
        for step in ("tool link ", "tool compile ", "tool dex ",
                     "tool package ", "tool sign "):
            self.assertIn(step, calls)
        order = [calls.index(step) for step in
                 ("tool link ", "tool compile ", "tool dex ",
                  "tool package ", "tool sign ")]
        self.assertEqual(sorted(order), order)
        self.assertNotIn("tool apk ", calls)

    def test_a_committed_space_list_is_read_too(self):
        with tempfile.TemporaryDirectory() as directory:
            root = make_tree(directory)
            done, calls = run_build(root, NATIVE_ABIS="arm64-v8a x86_64")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertIn("cc --target=arm64-v8a-linux-android24", calls)
        self.assertIn("cc --target=x86_64-linux-android24", calls)

    def test_an_unknown_abi_fails_before_building(self):
        with tempfile.TemporaryDirectory() as directory:
            root = make_tree(directory)
            done, calls = run_build(root, NATIVE_ABIS="mips")
        self.assertEqual(1, done.returncode)
        self.assertIn("unknown ABI 'mips'", done.stderr)
        self.assertNotIn("tool link ", calls)
        self.assertNotIn("tool apk ", calls)

    def test_an_empty_abi_list_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            root = make_tree(directory)
            done, _ = run_build(root, NATIVE_ABIS=" ")
        self.assertEqual(1, done.returncode)
        self.assertIn("NATIVE_ABIS names no ABI", done.stderr)

    def test_a_multi_abi_sample_merges_an_include_into_the_dex_input(self):
        with tempfile.TemporaryDirectory() as directory:
            root = make_tree(
                directory,
                source="class A { io.github.mbanucu.screenstream.Client c; }")
            # fetch_aar returns an existing classes.jar without the network, so a
            # download is not what the test depends on.
            jar = (root / "samples" / "out" / "m2" / "io" / "github" /
                   "mbanucu" / "screenstream" / "0.6.1" /
                   "screenstream-0.6.1-classes.jar")
            jar.parent.mkdir(parents=True)
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("io/github/mbanucu/screenstream/Client.class",
                                 b"class")
            done, calls = run_build(root, NATIVE_ABIS="arm64-v8a x86_64")
            apk = root / "samples" / "out" / "native-terminal.apk"
            self.assertTrue(apk.is_file(), "the composed build wrote no APK")
        self.assertEqual(0, done.returncode, done.stderr)
        # The tool still does the dexing. Its one input is the merged jar, and
        # nothing on its command line is an option it does not have.
        dex = [line for line in calls.splitlines() if line.startswith("tool dex ")]
        self.assertEqual(1, len(dex), calls)
        self.assertIn("dex-input.jar", dex[0])
        self.assertNotIn("--include", dex[0])
        # javac resolves the dependency's names from the same jar's classpath.
        compile_line = [line for line in calls.splitlines()
                        if line.startswith("tool compile ")][0]
        self.assertIn("--classpath", compile_line)
        self.assertIn("screenstream-0.6.1-classes.jar", compile_line)


if __name__ == "__main__":
    unittest.main()
