#!/usr/bin/env bash
# Run the sample suite on the exact phone, with the shared phone-tools
# preflight and a state restore on the way out.
#
#   bash ci/device.sh                      # preflight, suite, restore
#   bash ci/device.sh --serial R58M...     # pick the transport explicitly
#   bash ci/device.sh -- --only tui-echo   # suite arguments after --
#
# Exit codes:
#   0   the suite passed
#   3   no usable phone (no device, ambiguous transports, lockout, no PIN):
#       a skip, never a pass; the suite does not start
#   1   `phone-prepare` refused (still locked) or the suite failed
#   *   anything else is passed through
#
# The PIN is never named here: `phone-prepare` reads it from $PHONE_SECRETS (or
# its documented fallbacks). `stay_on_while_plugged_in` is restored even when
# the suite fails or the run is interrupted.
set -Eeuo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

die() {
    echo "device: $*" >&2
    exit 1
}

serial=""
while [ $# -gt 0 ]; do
    case "$1" in
        --serial)
            (($# >= 2)) || die "--serial needs a value"
            serial=$2
            shift 2
            ;;
        --)
            shift
            break
            ;;
        -h|--help)
            sed -n '2,18p' "$0" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        *)
            die "unknown option: $1 (suite arguments go after --)"
            ;;
    esac
done

command -v phone-prepare >/dev/null 2>&1 ||
    die "phone-prepare is not on PATH; install phone-tools (pip install phone-tools)"
command -v adb >/dev/null 2>&1 || { echo "device: no adb on PATH (skip)" >&2; exit 3; }

preflight=(phone-prepare --json --stay-on)
restore=(phone-prepare --restore --json)
if [ -n "$serial" ]; then
    preflight+=(--serial "$serial")
    restore+=(--serial "$serial")
fi

prepare_out=$("${preflight[@]}") || code=$?
code=${code:-0}
case $code in
    0) ;;
    3)
        # No single phone to work on: missing, ambiguous transports or locked
        # without a PIN. A skip is never green.
        printf '%s\n' "$prepare_out" >&2
        echo "device: phone-prepare could not choose a usable phone (skip)" >&2
        exit 3
        ;;
    *)
        printf '%s\n' "$prepare_out" >&2
        die "phone-prepare exited $code; the suite did not start"
        ;;
esac

# The suite's adb calls take the transport from ANDROID_SERIAL; the preflight's
# chosen serial is the one it may use.
android_serial=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["serial"])' <<<"$prepare_out")
[ -n "$android_serial" ] || die "phone-prepare printed no serial"
export ANDROID_SERIAL=$android_serial
echo "device: using $android_serial" >&2

restored=0
restore_state() {
    local code=$?
    trap - EXIT INT TERM
    if [ "$restored" -eq 0 ]; then
        "${restore[@]}" >&2 || echo "device: could not restore stay-on" >&2
        restored=1
    fi
    exit "$code"
}
trap restore_state EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Recorded by default: the run directory under samples/out/ is the artifact the
# exact-device job uploads. A caller can still pass --no-record after `--`.
bash samples/e2e.sh "$@"
