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

# The app's own tree from a dump. The probe walks every window and then the
# active root, and that last section is the app the check is driving. Another
# window can carry the same words - the selection toolbar's text preview shows
# the copied range - and a node in it is not a row the app drew.
app_tree() { # dump
    printf '%s\n' "$1" | sed -n '/^-- active root /,$p'
}

# The rows of the app's own tree.
dump_app_row_texts() { # dump
    dump_row_texts "$(app_tree "$1")"
}

# Waits for a dump whose app tree shows `wanted`, for at most `tries` reads. A
# resize makes the service re-walk the view, and for a moment it can answer
# with the tree from before it or with no window at all; a row that is still on
# the screen must not be reported missing because the first read landed in that
# gap.
#
# The wait is bounded and the caller still fails when the row never appears:
# this is for a tree that lags, not for a row that is gone.
#
# Sets ROW_TREE (the matching tree, else the last one), ROW_DUMPS (how many
# reads), ROW_FIRST, ROW_LAST and ROW_SECONDS. Returns 1 when none matched.
await_dump_row() { # name wanted [tries]
    local name=$1 wanted=$2 tries=${3:-8} started i
    started=$SECONDS
    ROW_DUMPS=0
    ROW_FIRST=""
    ROW_LAST=""
    ROW_TREE=""
    for ((i = 1; i <= tries; i++)); do
        ROW_TREE=$(dump "$name")
        ROW_DUMPS=$i
        [ "$i" -eq 1 ] && ROW_FIRST=$ROW_TREE
        ROW_LAST=$ROW_TREE
        # A row is a node in the app's own tree, not the same words in another
        # window and not the event log's copy of them.
        if dump_app_row_texts "$ROW_TREE" | grep -aF -- "$wanted" >/dev/null; then
            ROW_SECONDS=$((SECONDS - started))
            return 0
        fi
        [ "$i" -lt "$tries" ] && sleep "${ROW_WAIT_STEP:-0.5}"
    done
    ROW_SECONDS=$((SECONDS - started))
    return 1
}
