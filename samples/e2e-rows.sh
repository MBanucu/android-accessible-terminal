#!/usr/bin/env bash
# Row helpers for samples/e2e.sh's accessibility-tree checks.
#
# The file is sourced, not executed, and mentions no device: a dump is a string
# the suite already read from the probe, which is what lets the deviceless tests
# in test/test_e2e_rows.py exercise these helpers without an emulator.

# The distinct rows a dump holds: every node line's text=, one per line, in tree
# order. The dump walks the window and the active root, so the same row can
# appear twice, and its event log also carries text= values that are not rows;
# a node line is the one with bounds=, and the caller wants each row once.
dump_row_texts() { # tree
    printf '%s\n' "$1" \
        | grep -aF 'bounds=' \
        | sed -n 's/.* text=\(.*\) desc=.*/\1/p' \
        | awk '!seen[$0]++'
}
