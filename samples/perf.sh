#!/usr/bin/env bash
# Measures TerminalView's feed-to-frame cost on one attached device.
#
#   bash samples/perf.sh                  # install, run all three cases, print a table
#   bash samples/perf.sh --serial R58M... # choose a device when more than one is attached
#   bash samples/perf.sh --apk PATH        # use an APK built elsewhere
#   bash samples/perf.sh --build           # run samples/build.sh first
#   bash samples/perf.sh --check           # exit 4 when a case misses the budget
#
# The APK is native-terminal, the same sample the e2e suite runs. The measurement
# happens inside the app process (PerfActivity): 80x29 and 80x44 feed cases, then
# a fling through a full 3000-row scrollback. Results are pulled into
# samples/out/perf/perf.json (and perf.jsonl, one line per case). The script is
# safe to rerun: it reinstalls the APK, clears the app's data, deletes the old
# result and force-stops the activity at the end.
#
# No device is exit 3. A completed run is exit 0 even when the recorded numbers
# miss the budget; timing is reported, not asserted, because a hosted emulator
# is allowed to be slower than the phone. --check is the explicit opt-in.
set -Eeuo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
APP="io.github.mbanucu.samples.nativeterminal"
ACTIVITY="$APP/.PerfActivity"
FILES="/sdcard/Android/data/$APP/files"
ADB=${ADB:-adb}
APK="$ROOT/samples/out/native-terminal.apk"
OUT="$ROOT/samples/out/perf"
SERIAL_ARG=""
BUILD=0
INSTALL=1
CHECK=0
TIMEOUT=120

usage() {
    cat <<'EOF'
Usage: bash samples/perf.sh [options]

  --serial SERIAL   device to use (otherwise ANDROID_SERIAL or the only device)
  --apk PATH        native-terminal APK (default: samples/out/native-terminal.apk)
  --out DIR         where to pull the JSON (default: samples/out/perf)
  --build           run samples/build.sh native-terminal before installing
  --no-install      use the APK already installed on the device
  --check           exit 4 when a case missed its budget (off by default)
  --timeout SEC     seconds to wait for the result (default: 120)
  -h, --help        print this help

Exit status: 0 measurement recorded; 2 usage/multiple devices; 3 no device;
1 the measurement did not run; 4 --check found a budget miss.
EOF
}

log() {
    printf 'perf: %s\n' "$*" >&2
}

die() {
    local status=$1
    shift
    printf 'perf: %s\n' "$*" >&2
    exit "$status"
}

parse_args() {
    while (($#)); do
        case $1 in
            --serial)
                (($# >= 2)) || die 2 "--serial needs a value"
                SERIAL_ARG=$2
                shift
                ;;
            --serial=*) SERIAL_ARG=${1#*=} ;;
            --apk)
                (($# >= 2)) || die 2 "--apk needs a value"
                APK=$2
                shift
                ;;
            --apk=*) APK=${1#*=} ;;
            --out)
                (($# >= 2)) || die 2 "--out needs a value"
                OUT=$2
                shift
                ;;
            --out=*) OUT=${1#*=} ;;
            --build) BUILD=1 ;;
            --no-install) INSTALL=0 ;;
            --check) CHECK=1 ;;
            --timeout)
                (($# >= 2)) || die 2 "--timeout needs a value"
                TIMEOUT=$2
                shift
                ;;
            --timeout=*) TIMEOUT=${1#*=} ;;
            -h|--help) usage; exit 0 ;;
            *) die 2 "unknown argument: $1 (try --help)" ;;
        esac
        shift
    done
}

# The serial of the one usable device. A physical phone is accepted here: the
# script is how the XPLORE 2 numbers are taken, and it is not an emulator gate.
select_device() {
    command -v "$ADB" >/dev/null 2>&1 \
        || die 3 "no adb in PATH; there is no device to measure"

    local devices=() serial state
    if [ -n "$SERIAL_ARG" ]; then
        serial=$SERIAL_ARG
    elif [ -n "${ANDROID_SERIAL:-}" ]; then
        serial=$ANDROID_SERIAL
    else
        while read -r serial state; do
            [ "$state" = "device" ] && devices+=("$serial")
        done < <("$ADB" devices 2>/dev/null | awk 'NR > 1 && NF >= 2 {print $1, $2}')
        if [ ${#devices[@]} -eq 0 ]; then
            die 3 "no device in the adb device state"
        fi
        if [ ${#devices[@]} -gt 1 ]; then
            die 2 "more than one device is attached (${devices[*]}); use --serial"
        fi
        serial=${devices[0]}
    fi

    state=$("$ADB" -s "$serial" get-state 2>/dev/null || true)
    [ "$state" = "device" ] \
        || die 3 "device '$serial' is '${state:-not attached}', not ready"
    printf '%s\n' "$serial"
}

install_app() {
    local serial=$1 output
    if [ "$BUILD" = 1 ] || [ ! -s "$APK" ]; then
        log "building $APK"
        ( cd "$ROOT" && ADB_CONNECT=0 bash samples/build.sh native-terminal ) \
            || die 1 "the sample build failed"
    fi
    [ -s "$APK" ] || die 1 "missing $APK"
    log "installing $APK"
    if ! output=$("$ADB" -s "$serial" install -r "$APK" 2>&1); then
        # A signature change between checkouts is the one install failure a
        # diagnostic sample can repair without asking: this package owns no data
        # the user needs, and the measurement clears it anyway.
        log "$output"
        log "retrying after uninstalling the existing package"
        "$ADB" -s "$serial" uninstall "$APP" >/dev/null 2>&1 || true
        output=$("$ADB" -s "$serial" install "$APK" 2>&1) \
            || { log "$output"; die 1 "could not install $APK"; }
    fi
    printf '%s\n' "$output" | grep -q '^Success' \
        || { log "$output"; die 1 "adb install did not report Success"; }
}

run_measurement() {
    local serial=$1 attempt
    log "clearing the app and starting $ACTIVITY"
    "$ADB" -s "$serial" shell "am force-stop $APP; pm clear $APP >/dev/null" \
        >/dev/null 2>&1 || true
    # pm clear removes the directory on some builds; getExternalFilesDir recreates
    # it on launch, and the old result must not be mistaken for this run's.
    "$ADB" -s "$serial" shell "rm -f '$FILES/perf.json' '$FILES/perf.jsonl'" \
        >/dev/null 2>&1 || true
    "$ADB" -s "$serial" shell "am start -W -n $ACTIVITY" \
        > "$OUT/start.txt" 2>&1 \
        || { cat "$OUT/start.txt" >&2; die 1 "could not start $ACTIVITY"; }

    for ((attempt = 1; attempt <= TIMEOUT; attempt++)); do
        local state
        state=$("$ADB" -s "$serial" shell \
            "if [ -f '$FILES/perf.json' ]; then grep -o '\"complete\":[a-z]*' '$FILES/perf.json' | tail -n 1; fi" \
            2>/dev/null | tr -d '\r')
        case $state in
            *true*)
                log "measurement finished after ${attempt}s"
                return 0
                ;;
            *false*)
                log "the measurement stopped with an error after ${attempt}s"
                pull_result "$serial"
                print_table "$OUT/perf.json" || true
                die 1 "measurement failed; see $OUT/perf.json"
                ;;
        esac
        sleep 1
    done

    # Pull whatever the app managed to write before the host gives up. A
    # missing file and a file with three completed cases look the same to the
    # next person otherwise, and the service can still be running its last case.
    "$ADB" -s "$serial" pull "$FILES/perf.json" "$OUT/perf.json" >/dev/null 2>&1 || true
    "$ADB" -s "$serial" pull "$FILES/perf.jsonl" "$OUT/perf.jsonl" >/dev/null 2>&1 || true
    "$ADB" -s "$serial" logcat -d -s TerminalPerf:V > "$OUT/logcat.txt" 2>&1 || true
    "$ADB" -s "$serial" shell "am force-stop $APP" >/dev/null 2>&1 || true
    die 1 "no complete perf.json after ${TIMEOUT}s; see $OUT/logcat.txt"
}

pull_result() {
    local serial=$1
    mkdir -p "$OUT"
    "$ADB" -s "$serial" pull "$FILES/perf.json" "$OUT/perf.json" >/dev/null 2>&1 \
        || die 1 "could not pull $FILES/perf.json"
    "$ADB" -s "$serial" pull "$FILES/perf.jsonl" "$OUT/perf.jsonl" >/dev/null 2>&1 \
        || log "no perf.jsonl to pull"
    "$ADB" -s "$serial" logcat -d -s TerminalPerf:I > "$OUT/logcat.txt" 2>&1 || true
    "$ADB" -s "$serial" shell "am force-stop $APP" >/dev/null 2>&1 || true
}

print_table() {
    python3 - "$OUT/perf.json" <<'PY'
import json
import sys

path = sys.argv[1]
with open(path, encoding="utf-8") as handle:
    result = json.load(handle)
if result.get("error"):
    print(f"error: {result['error']}", file=sys.stderr)
    raise SystemExit(1)

device = result["device"]
budget = result["budget"]
print(f"device: {device['manufacturer']} {device['model']} "
      f"({device['device']}), API {device['api']}, "
      f"{device['widthPx']}x{device['heightPx']}@{device['densityDpi']} dpi, "
      f"{device['refreshHz']} Hz")
print(f"budget: p95 <= {budget['p95Ms']} ms, max <= {budget['maxMs']} ms "
      f"({budget['basis']})")
print()
print(f"{'case':32} {'grid':>7} {'samples':>7} "
      f"{'p50 ms':>8} {'p95 ms':>8} {'max ms':>8}  result")
failed = False
for case in result.get("cases", []):
    metrics = case["metrics"]
    stats = metrics.get("feedToFrameMs") or metrics.get("frameIntervalMs") or {}
    outcome = "PASS" if case.get("meetsBudget") and not case.get("error") else "MISS"
    if outcome == "MISS":
        failed = True
    name = case["case"]
    grid = f"{case['gridCols']}x{case['gridRows']}"
    print(f"{name:32} {grid:>7} {case.get('samples', 0):>7} "
          f"{stats.get('p50', 0):>8.2f} {stats.get('p95', 0):>8.2f} "
          f"{stats.get('max', 0):>8.2f}  {outcome}"
          + (f" ({case['error']})" if case.get("error") else ""))
print()
print(f"json: {path}")
if failed:
    print("note: a MISS is recorded, not a failure; --check makes it exit 4",
          file=sys.stderr)
PY
}

main() {
    parse_args "$@"
    mkdir -p "$OUT"
    local serial
    serial=$(select_device) || exit $?
    if [ "$INSTALL" = 1 ]; then
        install_app "$serial"
    fi
    run_measurement "$serial"
    pull_result "$serial"
    print_table "$OUT/perf.json"
    # One JSON line for a CI log, in addition to the file the artifact carries.
    python3 -c 'import json,sys; print("perf-json: " + json.dumps(json.load(open(sys.argv[1])), separators=(",", ":")))' \
        "$OUT/perf.json" || true
    if [ "$CHECK" = 1 ]; then
        python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); sys.exit(0 if all(c.get("meetsBudget") and not c.get("error") for c in d.get("cases", [])) else 4)' \
            "$OUT/perf.json" || exit 4
    fi
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    main "$@"
fi
