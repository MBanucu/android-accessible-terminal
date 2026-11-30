#!/usr/bin/env bash
# The pty probe's answers, and the rule that tells an answer from the echo.
#
# The app types its probes into the pty, and the line discipline echoes each
# line back, so the evidence contains `[ -t 0 ] && echo stdin-is-tty` whether
# or not the shell ever ran it. The shell's *answer* is a line that starts with
# the string. `tty` has no such twin: the command is `tty` and only the answer
# names the device, so `/dev/pts/` is output-only.
#
# Sourced by samples/e2e.sh (with a device) and by test/test_e2e_pty.py (with a
# fake one), so the wait a check uses and the tests read the same patterns.
# The file mentions no device: `await_line` only names the `$ADB` and `$FILES`
# the caller sets.
PTY_STDIN_ANSWER=stdin-is-tty
PTY_STDOUT_ANSWER=stdout-is-tty
PTY_DEVICE_ANSWER=/dev/pts/[0-9]+

# A line the evidence has that *starts* with the pattern: output, rather than
# the shell echoing the command back (which contains the same text). Polled on
# the device for the same reason `await` is.
await_line() {
    local pattern=$1 seconds=${2:-15}
    timeout "$seconds" "$ADB" shell "i=0
        while [ \$i -lt $((seconds * 10)) ]; do
            grep -aqE -- '^$pattern' '$FILES/evidence.txt' 2>/dev/null && exit 0
            sleep 0.1
            i=\$((i + 1))
        done
        exit 1" >/dev/null 2>&1
}
