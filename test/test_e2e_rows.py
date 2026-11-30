"""The row helpers samples/e2e.sh uses, with no device and no adb.

The selection check asks whether a row the app still holds is in the tree the
probe dumped after a resize. The helpers that read that tree are sourced from
samples/e2e-rows.sh, so these tests feed them fixtures: a real dump walks the
window and the active root (the same row twice) and carries an event log whose
lines also have text= values that are not rows. A selection toolbar's text
preview is another window, and its node can hold the copied range's words.
"""

from __future__ import annotations

import shlex
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
LIB = ROOT / "samples" / "e2e-rows.sh"

APP = "io.github.mbanucu.samples.nativeterminal"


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
ACTIVE_ROOT = f"-- active root {APP}"
EVENT = "  package CONTENT_CHANGED android.widget.TextView text=[{text}] desc=null"


def rows(*texts: str) -> str:
    return "\n".join(
        NODE.format(bounds=f"0,{i * 10},10,{(i + 1) * 10}", text=text)
        for i, text in enumerate(texts)
    )


def tree(*texts: str, preview: str = "") -> str:
    """A dump: the event log, the windows, then the active root's tree."""
    walk = rows(*texts)
    parts = [EVENT.format(text="an announcement"), "windows=2"]
    if preview:
        parts.append("-- window type=3 active=false focused=false")
        parts.append(rows(preview))
    parts += [WINDOW_HEADER, walk, ACTIVE_ROOT, walk]
    return "\n".join(parts)


class DumpRowTests(unittest.TestCase):
    def test_rows_are_the_node_text_values_in_tree_order(self):
        done = run_helper("dump_row_texts \"$(cat)\"",
                          tree("SELECTION-HISTORY-25 filler",
                               "SELECTION-HISTORY-26 filler"))
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual(
            "SELECTION-HISTORY-25 filler\nSELECTION-HISTORY-26 filler\n",
            done.stdout)

    def test_the_active_root_walk_does_not_double_a_row(self):
        tree_text = "\n".join([
            WINDOW_HEADER,
            rows("SELECTION-HISTORY-25 filler"),
            ACTIVE_ROOT,
            rows("SELECTION-HISTORY-25 filler"),
        ])
        done = run_helper("dump_row_texts \"$(cat)\"", tree_text)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("SELECTION-HISTORY-25 filler\n", done.stdout)

    def test_the_event_log_text_is_not_a_row(self):
        tree_text = "\n".join([
            EVENT.format(text="an announcement"),
            WINDOW_HEADER,
            rows("the one row"),
        ])
        done = run_helper("dump_row_texts \"$(cat)\"", tree_text)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("the one row\n", done.stdout)

    def test_an_empty_dump_has_no_rows(self):
        done = run_helper("dump_row_texts \"$(cat)\"; echo end", "")
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("end\n", done.stdout)


class AppTreeTests(unittest.TestCase):
    def test_the_app_rows_are_the_active_root_section_only(self):
        # The selection toolbar's preview window is in the dump before the
        # active root and carries the copied range, newlines and all. It is
        # not a row of the app.
        preview = "SELECTION-HISTORY-1 filler\\nSELECTION-HISTORY-2 filler"
        dump = tree("SELECTION-HISTORY-21 filler", preview=preview)
        done = run_helper("dump_app_row_texts \"$(cat)\"", dump)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("SELECTION-HISTORY-21 filler\n", done.stdout)

    def test_a_dump_without_an_active_root_has_no_app_rows(self):
        dump = "\n".join([WINDOW_HEADER, rows("SELECTION-HISTORY-21 filler")])
        done = run_helper("dump_app_row_texts \"$(cat)\"; echo end", dump)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("end\n", done.stdout)


class AwaitDumpRowTests(unittest.TestCase):
    """The bounded wait, with a fake dump that answers from a list of trees."""

    def run_wait(self, trees: list[str], wanted: str, tries: int = 3):
        with tempfile.TemporaryDirectory() as directory:
            for number, body in enumerate(trees, 1):
                Path(directory, f"{number}.txt").write_text(body)
            Path(directory, "last.txt").write_text(trees[-1])
            script = "\n".join([
                "ROW_WAIT_STEP=0",
                "dump() {",
                # The helper reads a dump in a command substitution, so a shell
                # variable would not survive between reads; a counter file does.
                f'    n=$(cat "{directory}/n" 2>/dev/null || echo 0)',
                "    n=$((n + 1))",
                f'    echo "$n" > "{directory}/n"',
                f'    if [ -f "{directory}/$n.txt" ]; then cat "{directory}/$n.txt";',
                f'    else cat "{directory}/last.txt"; fi',
                "}",
                f"await_dump_row probe '{wanted}' {tries}",
                "status=$?",
                'printf "status=%s\\n" "$status"',
                'printf "dumps=%s\\n" "$ROW_DUMPS"',
                'printf "seconds=%s\\n" "$ROW_SECONDS"',
                'printf "first=%s\\n" "$(dump_app_row_texts "$ROW_FIRST" | paste -sd, -)"',
                'printf "last=%s\\n" "$(dump_app_row_texts "$ROW_LAST" | paste -sd, -)"',
            ])
            return run_helper(script)

    def parse(self, done: subprocess.CompletedProcess) -> dict[str, str]:
        self.assertEqual(0, done.returncode, done.stderr)
        values = {}
        for line in done.stdout.splitlines():
            key, _, value = line.partition("=")
            values[key] = value
        return values

    def test_a_row_in_the_first_dump_is_a_match(self):
        values = self.parse(self.run_wait(
            [tree("ROW-1 filler", "ROW-2 filler")], "ROW-2 filler"))
        self.assertEqual("0", values["status"])
        self.assertEqual("1", values["dumps"])
        self.assertEqual("ROW-2 filler", values["last"].split(",")[-1])

    def test_a_row_that_appears_on_the_third_dump_is_a_match(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler"),
            tree("ROW-1 filler"),
            tree("ROW-1 filler", "ROW-2 filler"),
        ], "ROW-2 filler"))
        self.assertEqual("0", values["status"])
        self.assertEqual("3", values["dumps"])
        self.assertEqual("ROW-1 filler", values["first"])
        self.assertIn("ROW-2 filler", values["last"])

    def test_a_row_that_never_appears_fails(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler"),
            tree("ROW-1 filler"),
        ], "ROW-2 filler"))
        self.assertEqual("1", values["status"])
        self.assertEqual("3", values["dumps"])
        self.assertEqual("ROW-1 filler", values["last"])

    def test_an_empty_answer_never_passes(self):
        values = self.parse(self.run_wait(["", ""], "ROW-2 filler"))
        self.assertEqual("1", values["status"])
        self.assertEqual("3", values["dumps"])
        self.assertEqual("", values["last"])

    def test_the_toolbars_preview_of_the_row_is_not_a_row(self):
        # The same words in the selection toolbar's window must not satisfy
        # the wait: the app's own tree still has to show the row.
        preview = "ROW-2 filler\\nROW-1 filler"
        values = self.parse(self.run_wait(
            [tree("ROW-1 filler", preview=preview),
             tree("ROW-1 filler", preview=preview)],
            "ROW-2 filler"))
        self.assertEqual("1", values["status"])
        self.assertEqual("3", values["dumps"])
        self.assertEqual("ROW-1 filler", values["last"])

    def test_an_announcement_of_the_row_is_not_a_visible_row(self):
        # The dump's event log can say the same words; only a node the app
        # drew is a row on the screen.
        announcement = EVENT.format(text="ROW-2 filler")
        values = self.parse(self.run_wait(
            [announcement, announcement], "ROW-2 filler"))
        self.assertEqual("1", values["status"])
        self.assertEqual("3", values["dumps"])
        self.assertEqual("", values["last"])

    def test_the_first_miss_and_the_last_tree_are_kept_for_the_message(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler"),
            tree("ROW-9 filler"),
        ], "ROW-2 filler"))
        self.assertEqual("1", values["status"])
        self.assertEqual("ROW-1 filler", values["first"])
        self.assertEqual("ROW-9 filler", values["last"])


class AwaitDumpRowsTests(unittest.TestCase):
    """The bounded wait for several rows in one dump, with a fake dump."""

    def run_wait(self, trees: list[str], wanted: list[str], tries: int = 3):
        with tempfile.TemporaryDirectory() as directory:
            for number, body in enumerate(trees, 1):
                Path(directory, f"{number}.txt").write_text(body)
            Path(directory, "last.txt").write_text(trees[-1])
            arguments = " ".join(shlex.quote(row) for row in wanted)
            script = "\n".join([
                "ROW_WAIT_STEP=0",
                "dump() {",
                # The helper reads a dump in a command substitution, so a shell
                # variable would not survive between reads; a counter file does.
                f'    n=$(cat "{directory}/n" 2>/dev/null || echo 0)',
                "    n=$((n + 1))",
                f'    echo "$n" > "{directory}/n"',
                f'    if [ -f "{directory}/$n.txt" ]; then cat "{directory}/$n.txt";',
                f'    else cat "{directory}/last.txt"; fi',
                "}",
                f"await_dump_rows probe {tries}{' ' + arguments if arguments else ''}",
                "status=$?",
                'printf "status=%s\\n" "$status"',
                'printf "dumps=%s\\n" "$ROW_DUMPS"',
                'printf "missing=%s\\n" "$ROW_MISSING"',
                'printf "last=%s\\n" "$(dump_app_row_texts "$ROW_LAST" | paste -sd, -)"',
            ])
            return run_helper(script)

    def parse(self, done: subprocess.CompletedProcess) -> dict[str, str]:
        self.assertEqual(0, done.returncode, done.stderr)
        values = {}
        for line in done.stdout.splitlines():
            key, _, value = line.partition("=")
            values[key] = value
        return values

    def test_every_row_in_the_first_dump_is_a_match(self):
        values = self.parse(self.run_wait(
            [tree("ROW-1 filler", "ROW-2 filler", "ROW-3 filler")],
            ["ROW-1 filler", "ROW-2 filler", "ROW-3 filler"]))
        self.assertEqual("0", values["status"])
        self.assertEqual("1", values["dumps"])
        self.assertEqual("", values["missing"])

    def test_rows_that_appear_together_on_the_third_dump_are_a_match(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler"),
            tree("ROW-1 filler"),
            tree("ROW-1 filler", "ROW-2 filler", "ROW-3 filler"),
        ], ["ROW-1 filler", "ROW-2 filler", "ROW-3 filler"]))
        self.assertEqual("0", values["status"])
        self.assertEqual("3", values["dumps"])

    def test_a_row_that_never_appears_fails_and_is_named(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler", "ROW-2 filler"),
            tree("ROW-1 filler", "ROW-2 filler"),
        ], ["ROW-1 filler", "ROW-3 filler"], tries=4))
        self.assertEqual("1", values["status"])
        self.assertEqual("4", values["dumps"])
        self.assertEqual("ROW-3 filler", values["missing"])

    def test_rows_split_across_dumps_do_not_pass(self):
        # Coordinates from two frames would describe a screen that never
        # existed, so a row that appears only after an earlier one left is not
        # a match.
        values = self.parse(self.run_wait([
            tree("ROW-1 filler"),
            tree("ROW-2 filler"),
            tree("ROW-2 filler"),
        ], ["ROW-1 filler", "ROW-2 filler"]))
        self.assertEqual("1", values["status"])
        self.assertEqual("ROW-1 filler", values["missing"])

    def test_no_wanted_rows_never_passes(self):
        values = self.parse(self.run_wait([tree("ROW-1 filler")], []))
        self.assertEqual("1", values["status"])
        self.assertEqual("0", values["dumps"])

    def test_another_windows_row_does_not_satisfy_the_wait(self):
        preview = "ROW-2 filler\\nROW-3 filler"
        values = self.parse(self.run_wait([
            tree("ROW-1 filler", preview=preview),
            tree("ROW-1 filler", preview=preview),
        ], ["ROW-1 filler", "ROW-2 filler"]))
        self.assertEqual("1", values["status"])
        self.assertEqual("ROW-2 filler", values["missing"])


class AppRowNodeTests(unittest.TestCase):
    """The row nodes a tree check counts, read from the app's own tree only."""

    def test_the_window_walk_and_the_preview_do_not_double_the_rows(self):
        # The dump walks the app's window and then its active root, and the
        # selection toolbar's preview is another window with its own nodes.
        # Neither is another row of the app.
        dump = tree("ROW-1 filler", "ROW-2 filler",
                    preview="ROW-3 filler\\nROW-4 filler")
        done = run_helper("dump_app_row_nodes \"$(cat)\"", dump)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("2\n", done.stdout)

    def test_a_dump_without_an_active_root_has_no_row_nodes(self):
        dump = "\n".join([WINDOW_HEADER, rows("ROW-1 filler")])
        done = run_helper("dump_app_row_nodes \"$(cat)\"; echo end", dump)
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual("0\nend\n", done.stdout)


class AwaitDumpRowsAtLeastTests(unittest.TestCase):
    """The bounded wait for a row count *and* named rows in one dump."""

    def run_wait(self, trees: list[str], wanted: str, minimum: int,
                 tries: int = 3):
        with tempfile.TemporaryDirectory() as directory:
            for number, body in enumerate(trees, 1):
                Path(directory, f"{number}.txt").write_text(body)
            Path(directory, "last.txt").write_text(trees[-1])
            script = "\n".join([
                "ROW_WAIT_STEP=0",
                "dump() {",
                f'    n=$(cat "{directory}/n" 2>/dev/null || echo 0)',
                "    n=$((n + 1))",
                f'    echo "$n" > "{directory}/n"',
                f'    if [ -f "{directory}/$n.txt" ]; then cat "{directory}/$n.txt";',
                f'    else cat "{directory}/last.txt"; fi',
                "}",
                f"await_dump_rows_at_least probe {tries} {minimum} "
                f"{shlex.quote(wanted)}",
                "status=$?",
                'printf "status=%s\\n" "$status"',
                'printf "dumps=%s\\n" "$ROW_DUMPS"',
                'printf "nodes=%s\\n" "$ROW_NODES"',
                'printf "missing=%s\\n" "$ROW_MISSING"',
                'printf "first=%s\\n" "$(dump_app_row_texts "$ROW_FIRST" | paste -sd, -)"',
                'printf "last=%s\\n" "$(dump_app_row_texts "$ROW_LAST" | paste -sd, -)"',
            ])
            return run_helper(script)

    def parse(self, done: subprocess.CompletedProcess) -> dict[str, str]:
        self.assertEqual(0, done.returncode, done.stderr)
        values = {}
        for line in done.stdout.splitlines():
            key, _, value = line.partition("=")
            values[key] = value
        return values

    MENU = "[File] [Edit] [View] [Help]"

    def eight_rows(self) -> list[str]:
        return [f"ROW-{n} filler" for n in range(1, 8)] + [self.MENU]

    def test_the_count_and_the_menu_in_the_first_dump_are_a_match(self):
        values = self.parse(self.run_wait(
            [tree(*self.eight_rows())], self.MENU, 8))
        self.assertEqual("0", values["status"])
        self.assertEqual("1", values["dumps"])
        self.assertEqual("8", values["nodes"])
        self.assertEqual("", values["missing"])

    def test_a_short_tree_then_eight_rows_and_the_menu_on_the_third_dump(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler", "ROW-2 filler", self.MENU),
            tree("ROW-1 filler", "ROW-2 filler", self.MENU),
            tree(*self.eight_rows()),
        ], self.MENU, 8))
        self.assertEqual("0", values["status"])
        self.assertEqual("3", values["dumps"])
        self.assertEqual("8", values["nodes"])

    def test_seven_rows_are_not_enough(self):
        values = self.parse(self.run_wait(
            [tree("ROW-1 filler", "ROW-2 filler", "ROW-3 filler",
                  "ROW-4 filler", "ROW-5 filler", "ROW-6 filler",
                  self.MENU)],
            self.MENU, 8))
        self.assertEqual("1", values["status"])
        self.assertEqual("7", values["nodes"])
        self.assertEqual("", values["missing"])

    def test_eight_rows_without_the_menu_never_pass_and_name_the_row(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler", "ROW-2 filler", "ROW-3 filler",
                 "ROW-4 filler", "ROW-5 filler", "ROW-6 filler",
                 "ROW-7 filler", "ROW-8 filler"),
            tree("ROW-1 filler", "ROW-2 filler", "ROW-3 filler",
                 "ROW-4 filler", "ROW-5 filler", "ROW-6 filler",
                 "ROW-7 filler", "ROW-8 filler"),
        ], self.MENU, 8))
        self.assertEqual("1", values["status"])
        self.assertEqual("3", values["dumps"])
        self.assertEqual("8", values["nodes"])
        self.assertEqual(self.MENU, values["missing"])

    def test_a_count_split_across_dumps_does_not_pass(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler", "ROW-2 filler", "ROW-3 filler",
                 "ROW-4 filler", self.MENU),
            tree("ROW-5 filler", "ROW-6 filler", "ROW-7 filler",
                 "ROW-8 filler", self.MENU),
        ], self.MENU, 8))
        self.assertEqual("1", values["status"])
        self.assertEqual("3", values["dumps"])
        self.assertEqual("5", values["nodes"])

    def test_another_window_does_not_supply_the_missing_rows(self):
        preview = "\\n".join(f"ROW-{n} filler" for n in range(3, 9))
        values = self.parse(self.run_wait([
            tree("ROW-1 filler", "ROW-2 filler", self.MENU, preview=preview),
            tree("ROW-1 filler", "ROW-2 filler", self.MENU, preview=preview),
        ], self.MENU, 8))
        self.assertEqual("1", values["status"])
        self.assertEqual("3", values["nodes"])
        self.assertIn(self.MENU, values["last"])

    def test_the_failure_keeps_the_first_and_last_trees_for_the_message(self):
        values = self.parse(self.run_wait([
            tree("ROW-1 filler"),
            tree("ROW-2 filler", "ROW-3 filler"),
        ], self.MENU, 8))
        self.assertEqual("1", values["status"])
        self.assertEqual("ROW-1 filler", values["first"])
        self.assertEqual("ROW-2 filler,ROW-3 filler", values["last"])


if __name__ == "__main__":
    unittest.main()
