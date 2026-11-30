"""The row helpers samples/e2e.sh uses, with no device and no adb.

The selection check asks whether a row the app still holds is in the tree the
probe dumped after a resize. The helpers that read that tree are sourced from
samples/e2e-rows.sh, so these tests feed them fixtures: a real dump walks the
window and the active root (the same row twice) and carries an event log whose
lines also have text= values that are not rows.
"""

from __future__ import annotations

import subprocess
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
LIB = ROOT / "samples" / "e2e-rows.sh"


def run_helper(source: str, stdin: str = "") -> subprocess.CompletedProcess:
    return subprocess.run(
        ["bash", "-c", f"source '{LIB}'; {source}"],
        input=stdin, capture_output=True, text=True, timeout=30,
    )


NODE = (
    "    android.widget.TextView editable=false focusable=true focused=false "
    "clickable=false actions=CLICK bounds={bounds} id=null text={text} desc=-"
)
WINDOW_HEADER = "-- window type=1 active=true focused=true"
EVENT = "  package CONTENT_CHANGED android.widget.TextView text=[{text}] desc=null"


class DumpRowTests(unittest.TestCase):
    def test_rows_are_the_node_text_values_in_tree_order(self):
        tree = "\n".join([
            "windows=2",
            WINDOW_HEADER,
            NODE.format(bounds="0,0,10,10", text="SELECTION-HISTORY-25 filler"),
            NODE.format(bounds="0,10,10,20", text="SELECTION-HISTORY-26 filler"),
        ])
        done = run_helper("dump_row_texts \"$(cat)\"", tree)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual(
            "SELECTION-HISTORY-25 filler\nSELECTION-HISTORY-26 filler\n",
            done.stdout)

    def test_the_active_root_walk_does_not_double_a_row(self):
        tree = "\n".join([
            WINDOW_HEADER,
            NODE.format(bounds="0,0,10,10", text="SELECTION-HISTORY-25 filler"),
            "-- active root io.github.mbanucu.samples.nativeterminal",
            NODE.format(bounds="0,0,10,10", text="SELECTION-HISTORY-25 filler"),
        ])
        done = run_helper("dump_row_texts \"$(cat)\"", tree)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("SELECTION-HISTORY-25 filler\n", done.stdout)

    def test_the_event_log_text_is_not_a_row(self):
        tree = "\n".join([
            EVENT.format(text="an announcement"),
            WINDOW_HEADER,
            NODE.format(bounds="0,0,10,10", text="the one row"),
        ])
        done = run_helper("dump_row_texts \"$(cat)\"", tree)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("the one row\n", done.stdout)

    def test_an_empty_dump_has_no_rows(self):
        done = run_helper("dump_row_texts \"$(cat)\"; echo end", "")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("end\n", done.stdout)


if __name__ == "__main__":
    unittest.main()
