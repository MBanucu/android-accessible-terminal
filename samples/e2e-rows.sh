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

# The row nodes of the app's own tree: the TextView nodes a tree check counts
# as rows. Counting the whole dump would count the window walk and the active
# root twice, and would let another window's nodes stand in for the app's.
dump_app_row_nodes() { # dump
    app_tree "$1" | grep -acE 'android.widget.TextView editable=false'
}

# Waits for one dump whose app tree shows at least `minimum` row nodes and every
# `wanted` row, for at most `tries` reads. A launch or a resize makes the
# service re-walk the view, and for a moment it can answer with the tree from
# before it or with no window at all; rows that are still on the screen must not
# be reported missing because the read landed in that gap. All of it has to come
# from the same dump: a check that takes its coordinates or its pixels from rows
# read in different frames would describe a screen that never existed.
#
# The wait is bounded and the caller still fails when the rows never arrive:
# this is for a tree that lags, not for rows that are gone.
#
# Sets ROW_TREE (the matching tree, else the last one), ROW_DUMPS (how many
# reads), ROW_NODES (the last tree's row nodes), ROW_FIRST, ROW_LAST,
# ROW_SECONDS and ROW_MISSING (the first wanted row the last tree did not show).
# Returns 1 unless the row count and every row were found.
await_dump_rows_core() { # minimum name tries wanted...
    local minimum=$1 name=$2 tries=$3 wanted rows nodes started i found
    shift 3
    started=$SECONDS
    ROW_DUMPS=0
    ROW_NODES=0
    ROW_FIRST=""
    ROW_LAST=""
    ROW_TREE=""
    ROW_MISSING=""
    [ "$#" -gt 0 ] || return 1
    for ((i = 1; i <= tries; i++)); do
        ROW_TREE=$(dump "$name")
        ROW_DUMPS=$i
        [ "$i" -eq 1 ] && ROW_FIRST=$ROW_TREE
        ROW_LAST=$ROW_TREE
        # A row is a node in the app's own tree, not the same words in another
        # window and not the event log's copy of them.
        rows=$(dump_app_row_texts "$ROW_TREE")
        nodes=$(dump_app_row_nodes "$ROW_TREE")
        ROW_NODES=${nodes:-0}
        found=1
        for wanted in "$@"; do
            if ! printf '%s\n' "$rows" | grep -aF -- "$wanted" >/dev/null; then
                ROW_MISSING=$wanted
                found=0
                break
            fi
        done
        [ "$ROW_NODES" -ge "$minimum" ] || found=0
        if [ "$found" -eq 1 ]; then
            ROW_SECONDS=$((SECONDS - started))
            ROW_MISSING=""
            return 0
        fi
        [ "$i" -lt "$tries" ] && sleep "${ROW_WAIT_STEP:-0.5}"
    done
    ROW_SECONDS=$((SECONDS - started))
    return 1
}

# The rows-only form used by the selection checks.
await_dump_rows() { # name tries wanted...
    local name=$1 tries=$2
    shift 2
    await_dump_rows_core 0 "$name" "$tries" "$@"
}

# The form for a tree that must also hold at least `minimum` row nodes, such as
# the box TUI's launch read.
await_dump_rows_at_least() { # name tries minimum wanted...
    local name=$1 tries=$2 minimum=$3
    shift 3
    await_dump_rows_core "$minimum" "$name" "$tries" "$@"
}

# The single-row form used by the post-resize check.
await_dump_row() { # name wanted [tries]
    await_dump_rows "$1" "${3:-8}" "$2"
}
