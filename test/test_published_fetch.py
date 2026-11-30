"""The published-artifact fetch survives a throttling host and gives up loudly.

No network, no SDK and no device: a stub ``curl`` answers from local files and
records every URL it was asked for. The real fetch helper is sourced straight
from ``samples/published.sh``, so the retry budget, the base order and the
give-up path are the build's, not a copy.
"""

from __future__ import annotations

import os
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PUBLISHED = ROOT / "samples" / "published.sh"

GOOGLE = "maven-central.storage-download.googleapis.com"
APACHE = "repo.maven.apache.org"
REPO1 = "repo1.maven.org"


# A curl that is a plan, not a network. It understands the flags the helper
# uses, writes the body for a 200 and records the URL for every attempt. A 404
# or 429 exits 22 like curl --fail, and prints the status --write-out would.
FAKE_CURL = """#!/usr/bin/env python3
import hashlib
import os
import pathlib
import sys

url = None
out = None
write_out = None
args = sys.argv[1:]
i = 0
while i < len(args):
    arg = args[i]
    if arg in ("-o", "--output"):
        out = args[i + 1]
        i += 2
    elif arg.startswith("--output="):
        out = arg.split("=", 1)[1]
        i += 1
    elif arg in ("-w", "--write-out"):
        write_out = args[i + 1]
        i += 2
    elif arg.startswith("--write-out="):
        write_out = arg.split("=", 1)[1]
        i += 1
    elif arg in ("--connect-timeout", "--max-time"):
        i += 2
    elif arg.startswith("-"):
        i += 1
    else:
        url = arg
        i += 1

if not url:
    sys.exit(2)

log = os.environ.get("FAKE_CURL_LOG")
if log:
    with open(log, "a", encoding="utf-8") as handle:
        handle.write(url + "\\n")


def hits(name):
    tokens = os.environ.get(name, "")
    return any(token and token in url for token in tokens.split(","))


if hits("FAKE_CURL_404"):
    status = 404
elif hits("FAKE_CURL_429"):
    status = 429
else:
    status = 200

if status == 200:
    body_dir = pathlib.Path(os.environ["FAKE_CURL_BODY"])
    name = url.rsplit("/", 1)[-1]
    body = body_dir / name
    if body.is_file():
        data = body.read_bytes()
    elif name.endswith(".sha1") and (body_dir / name[:-5]).is_file():
        digest = hashlib.sha1((body_dir / name[:-5]).read_bytes()).hexdigest()
        data = (digest + "\\n").encode()
    else:
        status = 404
        data = b""
    if status == 200 and out:
        pathlib.Path(out).write_bytes(data)

if write_out:
    sys.stdout.write(str(status))
sys.exit(0 if status == 200 else 22)
"""


def write_executable(path: Path, text: str) -> None:
    path.write_text(text, encoding="utf-8")
    path.chmod(0o755)


def stub(directory: str, **settings: str):
    """A PATH with the fake curl, a body directory and a call log."""
    base = Path(directory)
    bin_dir = base / "bin"
    bin_dir.mkdir(parents=True)
    write_executable(bin_dir / "curl", FAKE_CURL)
    body = base / "body"
    body.mkdir()
    log = base / "curl.log"
    env = os.environ.copy()
    env["PATH"] = str(bin_dir) + os.pathsep + env.get("PATH", "")
    env["PUBLISHED_M2"] = str(base / "m2")
    # The policy, with the waits removed: the production delays are 2/4/8/16.
    env["PUBLISHED_RETRY_DELAYS"] = "0 0 0 0"
    env["PUBLISHED_CONNECT_TIMEOUT"] = "1"
    env["PUBLISHED_MAX_TIME"] = "2"
    env["FAKE_CURL_LOG"] = str(log)
    env["FAKE_CURL_BODY"] = str(body)
    env["FAKE_CURL_404"] = GOOGLE
    env["FAKE_CURL_429"] = ""
    env.update(settings)
    return env, body, log


def fetch(env: dict[str, str], source: str):
    return subprocess.run(
        ["bash", "-c", f"set -euo pipefail; source '{PUBLISHED}'; {source}"],
        env=env, capture_output=True, text=True, timeout=30)


def hosts(log: Path) -> list[str]:
    return [line.split("/")[2] for line in log.read_text(encoding="utf-8").splitlines()]


ARTIFACT = "io.github.mbanucu termux-result 0.1.0 jar"


def destination(env: dict[str, str]) -> Path:
    return (Path(env["PUBLISHED_M2"]) / "io" / "github" / "mbanucu" /
            "termux-result" / "0.1.0" / "termux-result-0.1.0.jar")


class FetchHelperTests(unittest.TestCase):
    def test_a_429_on_the_first_base_falls_through_to_the_next(self):
        with tempfile.TemporaryDirectory() as directory:
            env, body, log = stub(directory, FAKE_CURL_429=REPO1)
            (body / "termux-result-0.1.0.jar").write_bytes(b"jar bytes")
            done = fetch(
                env, f'fetch_published {ARTIFACT} "$PUBLISHED_M2/'
                'io/github/mbanucu/termux-result/0.1.0/termux-result-0.1.0.jar"')
            dest = destination(env)
            seen = hosts(log)
            content = dest.read_bytes()
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual(b"jar bytes", content)
        self.assertEqual(REPO1, seen[0])
        self.assertIn(APACHE, seen)
        # Every repo1 attempt was throttled before the Apache host answered.
        self.assertEqual(5, seen.count(REPO1))
        self.assertNotIn(GOOGLE, seen)
        self.assertIn("== termux-result 0.1.0: Maven Central ==", done.stderr)

    def test_a_404_is_not_retried(self):
        # A mirror without the artifact must cost one request, not the budget.
        with tempfile.TemporaryDirectory() as directory:
            env, body, log = stub(directory, FAKE_CURL_404=f"{REPO1},{GOOGLE}")
            (body / "termux-result-0.1.0.jar").write_bytes(b"jar bytes")
            done = fetch(
                env, f'fetch_published {ARTIFACT} "$PUBLISHED_M2/'
                'io/github/mbanucu/termux-result/0.1.0/termux-result-0.1.0.jar"')
            seen = hosts(log)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual(1, seen.count(REPO1))
        self.assertIn(APACHE, seen)

    def test_the_known_404_mirror_is_tried_last(self):
        # Both canonical hosts throttle, so only Google can answer. It must be
        # the last base, after the two that carry the artifact.
        with tempfile.TemporaryDirectory() as directory:
            env, body, log = stub(
                directory, FAKE_CURL_429=f"{REPO1},{APACHE}", FAKE_CURL_404="")
            (body / "termux-result-0.1.0.jar").write_bytes(b"jar bytes")
            done = fetch(
                env, f'fetch_published {ARTIFACT} "$PUBLISHED_M2/'
                'io/github/mbanucu/termux-result/0.1.0/termux-result-0.1.0.jar"')
            seen = hosts(log)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual(GOOGLE, seen[-1])
        self.assertLess(max(i for i, host in enumerate(seen) if host == APACHE),
                        min(i for i, host in enumerate(seen) if host == GOOGLE))

    def test_every_base_exhausted_fails_loudly(self):
        # No base answers: the caller's message must be reached, and no empty
        # file may be left behind as if the fetch had worked.
        with tempfile.TemporaryDirectory() as directory:
            env, _, log = stub(
                directory, FAKE_CURL_429=f"{REPO1},{APACHE}", FAKE_CURL_404=GOOGLE)
            done = fetch(
                env, 'if ! fetch_published ' + ARTIFACT + ' "$PUBLISHED_M2/'
                'io/github/mbanucu/termux-result/0.1.0/termux-result-0.1.0.jar"; '
                'then echo "could not get termux-result 0.1.0 from Maven Central" >&2; '
                'exit 1; fi')
            dest = destination(env)
            seen = hosts(log)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("could not get termux-result 0.1.0 from Maven Central", done.stderr)
        self.assertIn(f"is not at https://{REPO1}/maven2", done.stderr)
        self.assertIn(f"is not at https://{APACHE}/maven2", done.stderr)
        self.assertIn(f"is not at https://{GOOGLE}/maven2", done.stderr)
        self.assertEqual(1, seen.count(GOOGLE))
        self.assertFalse(dest.exists())

    def test_a_sha1_mismatch_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            env, body, _ = stub(directory)
            (body / "termux-result-0.1.0.jar").write_bytes(b"jar bytes")
            (body / "termux-result-0.1.0.jar.sha1").write_bytes(b"0" * 40 + b"\n")
            done = fetch(
                env, f'fetch_published {ARTIFACT} "$PUBLISHED_M2/'
                'io/github/mbanucu/termux-result/0.1.0/termux-result-0.1.0.jar"')
            dest = destination(env)
        self.assertNotEqual(0, done.returncode)
        self.assertIn("sha1", done.stderr)
        self.assertIn("repository says", done.stderr)
        self.assertFalse(dest.exists())

    def test_a_warm_m2_makes_no_request(self):
        with tempfile.TemporaryDirectory() as directory:
            env, _, log = stub(directory)
            jar = destination(env)
            jar.parent.mkdir(parents=True)
            jar.write_bytes(b"already checked")
            done = fetch(env, f"fetch_jar {ARTIFACT}")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual(str(jar), done.stdout.strip())
        self.assertFalse(log.exists(), "a warm out/m2 must not call curl")


class SourceTests(unittest.TestCase):
    def test_the_helper_is_its_own_sourced_file(self):
        build = (ROOT / "samples" / "build.sh").read_text(encoding="utf-8")
        self.assertIn('. "$here/published.sh"', build)
        self.assertNotIn("fetch_published() {", build)
        self.assertTrue(PUBLISHED.is_file())

    def test_the_helper_has_no_syntax_errors(self):
        done = subprocess.run(["bash", "-n", str(PUBLISHED)],
                              capture_output=True, text=True)
        self.assertEqual(0, done.returncode, done.stderr)


if __name__ == "__main__":
    unittest.main()
