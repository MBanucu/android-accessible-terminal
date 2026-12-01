#!/usr/bin/env bash
# Post-merge end-to-end run of samples/e2e.sh on a hosted emulator.
#
# The `emulator-e2e` workflow runs this inside a fresh API 35 google_apis x86_64
# AVD with the display the phone reports (1440x3200 at 640 dpi, i.e. 360x800 dp;
# `wm size` and `wm density` have no override on the phone). It is also a plain
# shell script, so the same sequence can be run by hand against an attached
# emulator:
#
#   bash ci/emulator-e2e.sh --preflight   # only the fail-closed device checks
#   bash ci/emulator-e2e.sh               # Termux, both APKs, the measurement, the suite
#   bash ci/emulator-e2e.sh --no-record   # explicit fast path, no video or UI files
#
# This is x86_64 compatibility coverage, not the verified target: the release
# gate stays the self-hosted aarch64 device run. The SoC, DokeOS, camera, Wi-Fi
# 6E, NFC, IR and 120 Hz are not reproducible here. A missing emulator, no KVM,
# a non-x86_64 ABI, the wrong display profile, a missing Termux or exit 77 from
# samples/e2e.sh fails the run; a skip is never green.
#
# Artifacts (logs, the suite's output, logcat, the feed-to-frame JSON, and the
# run directory with the MP4, UI recording and check-to-frame map) are written
# under $EMULATOR_OUT (default: out/emulator) and uploaded by the workflow. The
# AVD itself is disposable, so nothing here repairs the host.

set -Eeuo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${EMULATOR_OUT:-$ROOT/out/emulator}"
CACHE="${EMULATOR_E2E_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/aat-emulator-e2e}"

# The pinned Termux build. run-as needs a debuggable package, and only the
# universal APK carries the x86_64 bootstrap this AVD needs; the official
# release build is not debuggable. The sha256 is of the release asset:
#
#   termux-app_v0.118.3+github-debug_universal.apk
#   https://github.com/termux/termux-app/releases/tag/v0.118.3
TERMUX_VERSION="v0.118.3"
TERMUX_APK_NAME="termux-app_${TERMUX_VERSION}+github-debug_universal.apk"
TERMUX_APK_URL="https://github.com/termux/termux-app/releases/download/${TERMUX_VERSION}/${TERMUX_APK_NAME}"
TERMUX_APK_SHA256="7600078440c3c34ef050bc009b00fc3215cb87ec4a449e01a696f74cf4249db2"
TERMUX_APK="$CACHE/$TERMUX_APK_NAME"

TERMUX_PACKAGE="com.termux"
TERMUX_PREFIX="/data/data/com.termux/files/usr"
TERMUX_HOME="/data/data/com.termux/files/home"
PERMISSION="com.termux.permission.RUN_COMMAND"

APP="io.github.mbanucu.samples.nativeterminal"
APP_ACTIVITY="$APP/.MainActivity"
# samples/e2e.sh reads every answer from this file. It has to be the path the
# app writes through getExternalFilesDir(); the wrapper proves that it appears
# before the suite starts, so a write failure is named here rather than showing
# up as 25 "the app did not start" failures.
FILES="/sdcard/Android/data/$APP/files"
EVIDENCE="$FILES/evidence.txt"
PROBE="io.github.mbanucu.a11yprobe"
APP_APK_DEFAULT="$ROOT/samples/out/native-terminal.apk"

API_LEVEL="35"
DEVICE_ABI="x86_64"
# The hosted job cannot match the phone's SoC, DokeOS or 120 Hz, but it can match
# the phone's 360x800 dp layout: 1080x2400 at 480 dpi is that layout at 0.75
# scale. The AVD's software AVC encoder refuses 1440x3200, so the run would not
# record at native resolution; the self-hosted exact-device job keeps 1440x3200
# at 640 dpi. The profile is set in the AVD config before the emulator starts;
# this script verifies it instead of changing it, because a display override at
# test time would make the run pass on a profile the phone does not have. The
# grid is logged afterwards, not checked: its pre-resize rows depend on whether
# the IME's layout has arrived, while the density is a property of the AVD.
DISPLAY_SIZE="1080x2400"
DISPLAY_DENSITY="480"
KVM_DEVICE="${KVM_DEVICE:-/dev/kvm}"

# The suite is samples/e2e.sh; the override exists for the deviceless tests,
# which need an exit-77 skip without an emulator.
SUITE="${E2E_SUITE:-$ROOT/samples/e2e.sh}"

# The feed-to-frame measurement; the override is for the deviceless tests, which
# provide a fake that writes a result instead of starting an activity.
PERF="${PERF_SCRIPT:-$ROOT/samples/perf.sh}"

MODE=run
SERIAL_ARG=""
BUILD=1
PROVISION=1
RECORD=1
ONLY=""
APP_APK="$APP_APK_DEFAULT"
PROBE_APK=""

SERIAL=""
API=""
ABI=""

usage() {
    cat <<'EOF'
Usage: bash ci/emulator-e2e.sh [options]

  --preflight        check the emulator, KVM, ABI and display profile, then exit
  --serial SERIAL    use this emulator instead of the first one
  --out DIR          artifact directory (default: out/emulator)
  --only LIST        pass --only LIST to samples/e2e.sh (comma separated)
  --apk PATH         app APK (default: samples/out/native-terminal.apk)
  --no-build         use the APKs already on disk
  --no-provision     do not install Termux, the app or the probe
  --no-record        skip the run directory (MP4, UI files, check map)
  -h, --help         print this help

Environment:
  EMULATOR_OUT             artifact directory (--out wins)
  EMULATOR_E2E_CACHE       where the pinned Termux APK is cached
  KVM_DEVICE               defaults to /dev/kvm
  ANDROID_NDK / CC         the compiler for the x86_64 JNI library
  E2E_SUITE                the suite to run (default: samples/e2e.sh)
  PERF_SCRIPT              the measurement script (default: samples/perf.sh)

Exit status: 0 only when the suite passes. A skip (exit 77) is a failure.
EOF
}

die() {
    printf 'emulator e2e: %s\n' "$*" >&2
    exit 1
}

log() {
    printf 'emulator e2e: %s\n' "$*" | tee -a "$OUT/run.log"
}

need() {
    command -v "$1" >/dev/null 2>&1 || die "$1 is not in PATH${2:+; $2}"
}

# --- the fail-closed pieces the deviceless tests call ---------------------------
#
# The suite needs exactly one attached emulator, an x86_64 runtime, KVM behind
# it and the display profile the phone reports. Each of these is read from adb
# output by a pure function, so test/test_emulator_e2e.py can check the refusal
# without an emulator: sourcing this file defines the functions and does nothing
# else.

# The serial of the emulator to use, from `adb devices` on stdin. A physical
# serial is never accepted: the phone lane is the self-hosted job, and a run
# that silently used a phone would claim the emulator tier passed.
select_emulator() { # [serial]
    local wanted=${1:-} devices serial state found=""
    devices=$(cat)
    if [ -n "$wanted" ]; then
        case $wanted in
            emulator-*) ;;
            *) die "serial '$wanted' is not an emulator-* serial" ;;
        esac
        while read -r serial state; do
            [ "$serial" = "$wanted" ] || continue
            [ "$state" = "device" ] \
                || die "emulator $wanted is '$state', not attached in the device state"
            found=1
            break
        done <<<"$devices"
        [ -n "$found" ] || die "emulator $wanted is not attached in the device state"
        printf '%s\n' "$wanted"
        return 0
    fi
    while read -r serial state; do
        case $serial in
            emulator-*) ;;
            *) continue ;;
        esac
        if [ "$state" = "device" ]; then
            printf '%s\n' "$serial"
            return 0
        fi
    done <<<"$devices"
    die "no attached emulator-* in the adb device state; a missing emulator fails the run"
}

# The current window focus from a `dumpsys window` dump on stdin, as
# pkg/component, or empty when the dump says null. mCurrentFocus is preferred;
# mFocusedApp is the fallback on builds that omit the first line.
current_focus() {
    awk '
        /mCurrentFocus=/ { focus = $0; have_focus = 1; next }
        !have_focus && /mFocusedApp=/ { app = $0 }
        END {
            line = have_focus ? focus : app
            if (line ~ /mCurrentFocus=null/ || line ~ /mFocusedApp=null/) {
                exit
            }
            if (match(line, /[A-Za-z0-9_.]+\/[A-Za-z0-9_.$]+/)) {
                print substr(line, RSTART, RLENGTH)
            }
        }'
}

# The physical size from `wm size` on stdin, as WxH, or empty.
parse_wm_size() {
    sed -n 's/^[[:space:]]*Physical size:[[:space:]]*\([0-9][0-9]*x[0-9][0-9]*\).*/\1/p' \
        | head -n 1
}

# The physical density from `wm density` on stdin, in dpi, or empty.
parse_wm_density() {
    sed -n 's/^[[:space:]]*Physical density:[[:space:]]*\([0-9][0-9]*\).*/\1/p' \
        | head -n 1
}

# The grid the suite's resize check measured, as "before -> after", from its
# own line `ok   resize: the view's grid is 80x45 -> 80x28`. Empty when the
# suite did not get that far. Recorded in every run log, never asserted: the
# grid follows the window and the IME, while only the AVD profile is a gate.
parse_suite_grid() {
    sed -n "s/.*resize: the view.s grid is \([0-9][0-9]*x[0-9][0-9]*\) -> \([0-9][0-9]*x[0-9][0-9]*\).*/\1 -> \2/p" \
        | tail -n 1
}

check_display_profile() { # size density
    local size=${1:-} density=${2:-}
    [ "$size" = "$DISPLAY_SIZE" ] \
        || die "the emulator display is '${size:-unknown}', not $DISPLAY_SIZE; set hw.lcd.width and hw.lcd.height in the AVD config"
    [ "$density" = "$DISPLAY_DENSITY" ] \
        || die "the emulator density is '${density:-unknown}', not $DISPLAY_DENSITY dpi; set hw.lcd.density in the AVD config"
}

# samples/e2e.sh has no skip path today, but a future one must not turn the
# post-merge tier green: exit 77 is treated exactly like a failure.
check_test_status() { # exit status from samples/e2e.sh
    local status=$1
    case $status in
        0) ;;
        77) die "samples/e2e.sh skipped (exit 77); in post-merge CI a skip is a failure" ;;
        *) die "samples/e2e.sh failed (exit $status)" ;;
    esac
}

# Everything that explains why the app's evidence file is absent, for the
# failure message and the artifact. It is a snapshot on purpose: the emulator
# is disposable and this is read after the run.
collect_evidence_diagnostics() {
    {
        printf '== %s\n' "$EVIDENCE"
        adb -s "$SERIAL" shell "ls -la '$FILES' 2>&1; ls -la '${FILES%/files}' 2>&1"
        printf '\n== mounts\n'
        adb -s "$SERIAL" shell 'dumpsys mount' 2>&1 \
            | grep -iE 'emulated|/storage/emulated|mounted' | head -n 20
        printf '\n== window and keyguard\n'
        adb -s "$SERIAL" shell 'dumpsys window' 2>&1 \
            | grep -E 'mCurrentFocus|mDreamingLockscreen|mKeyguardShowing' | head -n 10
        printf '\n== package\n'
        adb -s "$SERIAL" shell "dumpsys package $APP" 2>&1 \
            | grep -iE 'dataDir|flags=|storage' | head -n 20
    } > "$OUT/evidence-dir.txt" 2>&1 || true
    adb -s "$SERIAL" logcat -d > "$OUT/app-logcat.txt" 2>&1 || true
    {
        printf '\n== the app on evidence\n'
        grep -aE 'PtySample.*evidence|evidence write failed' "$OUT/app-logcat.txt" \
            | tail -n 20
    } 2>/dev/null || true
}

# The suite answers every question by grepping $EVIDENCE, so the file must exist
# after the first launch - the same launch samples/e2e.sh makes, including its
# `pm clear`. Waiting here fails on the cause ("the app cannot write its evidence
# file") instead of letting 25 checks each report the symptom ("the app did not
# start"). The optional argument is the number of seconds, for the deviceless
# tests; a real run waits 15.
require_evidence() { # [seconds]
    local seconds=${1:-15} attempt
    for ((attempt = 1; attempt <= seconds; attempt++)); do
        if adb -s "$SERIAL" shell "grep -aqF -- 'activity:created' '$EVIDENCE'" \
                >/dev/null 2>&1; then
            log "the app wrote $EVIDENCE"
            return 0
        fi
        sleep 1
    done
    collect_evidence_diagnostics
    log "no '$EVIDENCE' after ${seconds}s; the app's external files directory is not writable"
    return 1
}

# --- checksum and download ------------------------------------------------------

sha256_file() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" | awk '{print $1}'
    else
        python3 - "$1" <<'PY'
import hashlib
import sys

digest = hashlib.sha256()
with open(sys.argv[1], "rb") as handle:
    for chunk in iter(lambda: handle.read(1 << 20), b""):
        digest.update(chunk)
print(digest.hexdigest())
PY
    fi
}

fetch() { # url destination sha256
    local url=$1 dest=$2 want=$3 got
    mkdir -p "${dest%/*}"
    if [ -s "$dest" ]; then
        if [ "$(sha256_file "$dest")" = "$want" ]; then
            log "using cached ${dest##*/}"
            return 0
        fi
        log "discarding a cached ${dest##*/} whose sha256 does not match"
        rm -f "$dest"
    fi
    log "downloading $url"
    if ! curl -fL --retry 3 --connect-timeout 20 -o "$dest.part" "$url"; then
        log "download failed: $url"
        rm -f "$dest.part"
        return 1
    fi
    mv "$dest.part" "$dest"
    got=$(sha256_file "$dest") || { rm -f "$dest"; return 1; }
    if [ "$got" != "$want" ]; then
        log "sha256 mismatch for $url (expected $want, got $got)"
        rm -f "$dest"
        return 1
    fi
}

# --- the emulator ---------------------------------------------------------------

preflight() {
    need adb

    local devices focus attempt
    devices=$(adb devices) || die "adb devices failed"
    printf '%s\n' "$devices" > "$OUT/adb-devices.txt"
    SERIAL=$(printf '%s\n' "$devices" | select_emulator "$SERIAL_ARG") \
        || exit 1
    log "attached $SERIAL"
    export ANDROID_SERIAL="$SERIAL"

    API=$(adb -s "$SERIAL" shell getprop ro.build.version.sdk | tr -d '\r') \
        || die "could not read the emulator's API level"
    ABI=$(adb -s "$SERIAL" shell getprop ro.product.cpu.abi | tr -d '\r') \
        || die "could not read the emulator's CPU ABI"
    [ "$API" = "$API_LEVEL" ] \
        || die "emulator is API '${API:-unknown}', not API $API_LEVEL"
    [ "$ABI" = "$DEVICE_ABI" ] \
        || die "emulator is '${ABI:-unknown}', not $DEVICE_ABI; this job is x86_64 compatibility coverage"

    [ -r "$KVM_DEVICE" ] \
        || die "no readable $KVM_DEVICE; the AVD needs KVM (and the 99-kvm4all udev rule on GitHub's runners)"

    local size density
    size=$(adb -s "$SERIAL" shell wm size | tr -d '\r' | parse_wm_size) \
        || die "could not read the emulator's display size"
    density=$(adb -s "$SERIAL" shell wm density | tr -d '\r' | parse_wm_density) \
        || die "could not read the emulator's density"
    check_display_profile "$size" "$density"
    # The profile and the grid are the two numbers a reader needs to compare a
    # run with the phone: the phone reports 1440x3200 at 640 dpi and its own
    # grid, the AVD reports what its config says. Both reads below are the
    # device's answers, not the config's, and both are logged before anything
    # is installed so a failed run still says which display it failed on.
    log "wm size: $size"
    log "wm density: $density dpi"

    # A fresh AVD boots with the swipe keyguard. The suite drives the app through
    # the accessibility service, but an app behind the keyguard is not the
    # focused window, so the native-load check would time out on a healthy
    # build. `wm dismiss-keyguard` is the API for this, not a synthesized swipe.
    adb -s "$SERIAL" shell wm dismiss-keyguard >/dev/null 2>&1 || true

    # A window manager with no focus is usually a boot that has not handed over
    # to the launcher yet, and FallbackHome is the window Android shows in the
    # meantime: the first post-merge run recorded FallbackHome here. Prefer a
    # real window for device.txt, but do not fail on the launcher's timing - a
    # headless AVD can stay without focus for a minute, and the suite's launch
    # focuses the app itself. check_native_load is where focus becomes a gate.
    # FOCUS_TRIES is for the deviceless tests; a real run waits a minute.
    local focus_tries=${FOCUS_TRIES:-30}
    focus=""
    for ((attempt = 1; attempt <= focus_tries; attempt++)); do
        focus=$(adb -s "$SERIAL" shell dumpsys window | current_focus) || true
        if [ -n "$focus" ]; then
            case $focus in
                *FallbackHome*) ;;
                *) break ;;
            esac
        fi
        sleep 2
    done
    focus=${focus:-none}

    {
        printf 'serial=%s\napi=%s\nabi=%s\n' "$SERIAL" "$API" "$ABI"
        printf 'display=%s@%sdpi\n' "$size" "$density"
        printf 'focus=%s\n' "$focus"
        adb -s "$SERIAL" shell getprop ro.product.model | tr -d '\r' | sed 's/^/model=/'
    } > "$OUT/device.txt" 2>&1

    # Whether this AVD can receive an injected touch at all. An accessibility
    # gesture is delivered through the input stack, and an image that declares
    # no touchscreen (a TV or a container build) drops it: the service still
    # reports completion while no app sees a finger. The suite's selection check
    # is the only caller, and this is the difference between a broken app and an
    # emulator that cannot exercise it.
    {
        if adb -s "$SERIAL" shell pm list features 2>/dev/null \
                | grep -q 'feature:android.hardware.touchscreen'; then
            printf 'touchscreen=declared\n'
        else
            printf 'touchscreen=missing\n'
        fi
        adb -s "$SERIAL" shell getevent -pl 2>/dev/null \
            | grep -E 'add device|name:|ABS_MT_POSITION_X|ABS_MT_POSITION_Y' \
            | head -n 30
        adb -s "$SERIAL" shell dumpsys input 2>/dev/null \
            | grep -E 'Viewport|X range|Y range' | head -n 20
    } > "$OUT/input.txt" 2>&1 || true

    # There is nobody to press "Wait" on a hosted runner. The launcher can ANR
    # during the first boot and its dialog takes the focus the app gate waits
    # for, so a run whose app is up and drawing fails on a system dialog. Hide
    # the dialogs; an app that really cannot respond still shows up as a failed
    # check and in logcat, which is where the suite reads it anyway.
    adb -s "$SERIAL" shell settings put global hide_error_dialogs 1 \
        >/dev/null 2>&1 || log "could not disable system error dialogs"
    adb -s "$SERIAL" shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS \
        >/dev/null 2>&1 || true
}

# --- builds ---------------------------------------------------------------------

build_apks() {
    log "building native-terminal for every ABI and the accessibility probe"
    local status
    set +e
    # One APK, one .so per ABI. ANDROID_API pins the android.jar the tool
    # compiles against even if the runner image adds a newer platform, and
    # ADB_CONNECT=0 keeps the build from starting the phone's wireless-debugging
    # watcher.
    ( cd "$ROOT" && ANDROID_API="$API_LEVEL" ADB_CONNECT=0 \
        NATIVE_ABIS='arm64-v8a x86_64' \
        bash samples/build.sh all ) 2>&1 | tee "$OUT/build.txt"
    status=${PIPESTATUS[0]}
    set -e
    [ "$status" -eq 0 ] || die "the sample build failed (exit $status); see $OUT/build.txt"
    PROBE_APK=$(probe_apk_path)
}

# The probe APK's own version, from the manifest the build reads. A directory of
# `ls | grep -v legacy` would pick a stray older APK on a reused machine; the
# version makes it the file the suite names too.
probe_apk_path() {
    local version apk
    version=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' \
        "$ROOT/a11y-probe/AndroidManifest.xml" 2>/dev/null | head -n 1)
    if [ -n "$version" ] && [ -s "$ROOT/out/a11y-probe-$version.apk" ]; then
        printf '%s\n' "$ROOT/out/a11y-probe-$version.apk"
        return 0
    fi
    for apk in "$ROOT"/out/a11y-probe-*.apk; do
        [ -s "$apk" ] || continue
        case $apk in
            *-legacy.apk) continue ;;
        esac
        printf '%s\n' "$apk"
        return 0
    done
}

verify_apks() {
    [ -s "$APP_APK" ] || die "missing $APP_APK (build it or pass --apk)"
    if [ -z "$PROBE_APK" ]; then
        PROBE_APK=$(probe_apk_path)
    fi
    if [ -z "$PROBE_APK" ] || [ ! -s "$PROBE_APK" ]; then
        die "missing out/a11y-probe-<version>.apk; build it with bash a11y-probe/build.sh"
    fi
}

# The APK must carry the library for the runtime's own ABI, and it must load.
# This is the failure the issue recorded: an arm64-only lib/ directory installs
# on x86_64 and then every pty check fails with a native-library error. Checking
# here names the cause once, before the suite spends four minutes on symptoms.
apk_libs() { # apk
    python3 - "$1" <<'PY'
import sys
import zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    for name in sorted(apk.namelist()):
        if name.startswith("lib/") and name.endswith(".so"):
            print(name)
PY
}

check_native_load() {
    log "checking that the APK carries lib/$DEVICE_ABI and that it loads"
    need python3 "it reads the APK's lib/ entries"
    apk_libs "$APP_APK" > "$OUT/apk-libs.txt" 2>&1 \
        || { cat "$OUT/apk-libs.txt" >&2; die "could not list $APP_APK's native libraries"; }
    grep -qx "lib/$DEVICE_ABI/libnative_terminal.so" "$OUT/apk-libs.txt" \
        || die "$APP_APK has no lib/$DEVICE_ABI/libnative_terminal.so; build it with NATIVE_ABIS='arm64-v8a x86_64'"

    adb -s "$SERIAL" logcat -c >/dev/null 2>&1 || true
    # The launch is samples/e2e.sh's own launch: pm clear first, because that is
    # what deletes the external files directory and is what exposed the silent
    # evidence failure. A launch without it would pass here and fail 25 times in
    # the suite.
    adb -s "$SERIAL" shell wm dismiss-keyguard >/dev/null 2>&1 || true
    adb -s "$SERIAL" shell "am force-stop $APP; pm clear $APP >/dev/null; \
        pm grant $APP $PERMISSION; am start -W -n $APP_ACTIVITY" \
        > "$OUT/app-start.txt" 2>&1 \
        || { cat "$OUT/app-start.txt" >&2; die "could not start $APP_ACTIVITY"; }

    local attempt focus="" fatal=""
    for ((attempt = 1; attempt <= 30; attempt++)); do
        focus=$(adb -s "$SERIAL" shell dumpsys window | current_focus) || true
        case $focus in
            "$APP"/*) break ;;
        esac
        focus=""
        # A load failure crashes onCreate, so the window never takes focus and
        # the loop would end on "never became focused" - the symptom, not the
        # cause. Read logcat while waiting so the ABI answer comes first.
        adb -s "$SERIAL" logcat -d > "$OUT/app-logcat.txt" 2>&1 || true
        if grep -aqE 'UnsatisfiedLinkError|dlopen failed:.*native_terminal' "$OUT/app-logcat.txt"; then
            fatal=1
            break
        fi
        sleep 1
    done
    adb -s "$SERIAL" logcat -d > "$OUT/app-logcat.txt" 2>&1 || true
    if [ -n "$fatal" ] \
            || grep -aqE 'UnsatisfiedLinkError|dlopen failed:.*native_terminal' "$OUT/app-logcat.txt"; then
        grep -aE 'UnsatisfiedLinkError|dlopen failed' "$OUT/app-logcat.txt" >&2 || true
        die "System.loadLibrary(\"native_terminal\") failed on $DEVICE_ABI; the APK's lib/ has no usable $DEVICE_ABI library"
    fi
    [ -n "$focus" ] \
        || die "$APP never became the focused window (last: ${focus:-none}); see $OUT/app-start.txt"

    # The native library loading is not the same question as the app being able
    # to answer the suite. Both have to be true before samples/e2e.sh starts.
    require_evidence 15 \
        || die "$EVIDENCE did not appear after a pm clear and a launch; every suite check would fail with 'the app did not start'. See $OUT/evidence-dir.txt and $OUT/app-logcat.txt"

    adb -s "$SERIAL" shell am force-stop "$APP" >/dev/null 2>&1 || true
    log "the app started, its native library loaded and it wrote its evidence"
}

# --- Termux ---------------------------------------------------------------------

termux_component() {
    local component
    component=$(adb -s "$SERIAL" shell cmd package resolve-activity --brief \
        "$TERMUX_PACKAGE" | tr -d '\r' | tail -n 1) \
        || die "could not ask the emulator for Termux's launcher activity"
    case $component in
        */*) printf '%s\n' "$component" ;;
        *) die "could not resolve Termux's launcher activity (got '${component:-nothing}')" ;;
    esac
}

wait_for_termux() {
    local attempt
    for ((attempt = 1; attempt <= 120; attempt++)); do
        if adb -s "$SERIAL" shell \
                "run-as $TERMUX_PACKAGE sh -c 'test -x $TERMUX_PREFIX/bin/bash'" \
                >/dev/null 2>&1; then
            log "the Termux bootstrap is ready"
            return 0
        fi
        sleep 2
    done
    die "Termux did not finish its bootstrap within 240 s"
}

push_termux_file() { # local remote
    local local_file=$1 remote=$2 expected actual raw staging
    staging="/data/local/tmp/emulator-e2e-$(basename "$remote")"
    expected=$(sha256_file "$local_file") || die "cannot hash $local_file"

    # `adb shell` joins its argv into one command string for the device shell, so
    # a `>` in `sh -c "cat > $remote"` is consumed by the shell user and the file
    # is never created. Push the bytes with the sync service, then let
    # `run-as ... cp` place them with the app's uid; no shell metacharacters.
    adb -s "$SERIAL" push "$local_file" "$staging" >/dev/null 2>&1 \
        || die "could not push $local_file to $staging"
    adb -s "$SERIAL" shell chmod 644 "$staging" \
        || die "could not make $staging readable"
    adb -s "$SERIAL" shell run-as "$TERMUX_PACKAGE" mkdir -p "$(dirname "$remote")" \
        || { adb -s "$SERIAL" shell rm -f "$staging" >/dev/null 2>&1 || true
             die "could not create $(dirname "$remote")"; }
    adb -s "$SERIAL" shell run-as "$TERMUX_PACKAGE" cp "$staging" "$remote" \
        || { adb -s "$SERIAL" shell rm -f "$staging" >/dev/null 2>&1 || true
             die "could not copy $local_file to Termux:$remote"; }
    adb -s "$SERIAL" shell rm -f "$staging" >/dev/null 2>&1 || true

    raw=$(adb -s "$SERIAL" shell run-as "$TERMUX_PACKAGE" \
            /system/bin/env "LD_LIBRARY_PATH=$TERMUX_PREFIX/lib" \
            "$TERMUX_PREFIX/bin/sha256sum" "$remote") \
        || die "could not hash Termux:$remote"
    actual=$(printf '%s\n' "$raw" | awk '{print $1}' | tr -d '\r')
    [ "$actual" = "$expected" ] \
        || die "Termux:$remote sha256 is '${actual:-missing}', expected $expected"
}

# Runs one line as Termux's uid. `run-as` is the only way adb reaches Termux's
# prefix, and it is the same uid Termux itself runs as; the environment is
# explicit because run-as never sources Termux's profile. The line must not
# contain a single quote, which is what holds it together for the device shell.
termux_sh() { # script
    timeout 900 adb -s "$SERIAL" shell \
        "run-as $TERMUX_PACKAGE /system/bin/env -i HOME=$TERMUX_HOME PREFIX=$TERMUX_PREFIX TMPDIR=$TERMUX_PREFIX/tmp PATH=$TERMUX_PREFIX/bin:/system/bin LD_LIBRARY_PATH=$TERMUX_PREFIX/lib DEBIAN_FRONTEND=noninteractive $TERMUX_PREFIX/bin/bash -c '$1'"
}

# A fresh Termux bootstrap has bash and apt, not python. The phone's Termux has
# it because the suite was written there; the TUI checks run every `tui-*.py`
# and `tty-*.py` program with `python3`, so a run without it fails 20 checks on
# "the program never drew". Install it instead of skipping: a skip is not a pass.
ensure_termux_python() {
    if termux_sh 'command -v python3 >/dev/null 2>&1' >/dev/null 2>&1; then
        log "Termux already has python3"
    else
        log "installing python3 into Termux (the TUI checks run their programs there)"
        termux_sh 'apt update -y && apt install -y python' \
            > "$OUT/termux-python.txt" 2>&1 \
            || { tail -n 40 "$OUT/termux-python.txt" >&2
                 die "could not install python3 in Termux; see $OUT/termux-python.txt"; }
    fi
    termux_sh 'python3 -c "import curses"' > "$OUT/termux-python-import.txt" 2>&1 \
        || { cat "$OUT/termux-python-import.txt" >&2
             die "Termux python3 cannot import curses, which the TUI checks need"; }
    local version
    version=$(termux_sh 'python3 -V' 2>&1 | tr -d '\r') || version=""
    log "Termux: ${version:-python3} with curses"
}

require_termux() {
    local packages
    packages=$(adb -s "$SERIAL" shell pm list packages "$TERMUX_PACKAGE" | tr -d '\r') \
        || die "could not list packages on $SERIAL"
    printf '%s\n' "$packages" | grep -qx "package:$TERMUX_PACKAGE" \
        || die "Termux is not installed on $SERIAL; the suite needs $TERMUX_PACKAGE and a skip is not a pass"
}

provision_termux() {
    need curl
    fetch "$TERMUX_APK_URL" "$TERMUX_APK" "$TERMUX_APK_SHA256" \
        || die "could not fetch the debuggable Termux APK"

    # A dirty emulator can carry an older Termux with another signature. The
    # suite needs a first run anyway, so remove it and start clean.
    adb -s "$SERIAL" uninstall "$TERMUX_PACKAGE" >/dev/null 2>&1 || true

    log "installing the debuggable Termux universal APK"
    adb -s "$SERIAL" install "$TERMUX_APK" > "$OUT/termux-install.txt" 2>&1 \
        || { cat "$OUT/termux-install.txt" >&2; die "adb install of Termux failed"; }
    grep -q '^Success' "$OUT/termux-install.txt" \
        || { cat "$OUT/termux-install.txt" >&2; die "adb install of Termux did not report Success"; }

    adb -s "$SERIAL" shell "run-as $TERMUX_PACKAGE sh -c true" >/dev/null 2>&1 \
        || die "Termux is not debuggable (run-as failed); the github-debug universal APK is required"

    local component
    component=$(termux_component)
    log "starting Termux ($component) to install its bootstrap"
    adb -s "$SERIAL" shell am start -W -n "$component" > "$OUT/termux-start.txt" 2>&1 \
        || { cat "$OUT/termux-start.txt" >&2; die "could not start Termux"; }
    wait_for_termux

    log "enabling allow-external-apps in Termux"
    printf 'allow-external-apps=true\n' > "$OUT/termux.properties"
    push_termux_file "$OUT/termux.properties" \
        "$TERMUX_HOME/.termux/termux.properties" \
        || die "could not write Termux's termux.properties"
    adb -s "$SERIAL" shell run-as "$TERMUX_PACKAGE" cat \
        "$TERMUX_HOME/.termux/termux.properties" \
        | tr -d '\r' > "$OUT/termux-properties.txt" 2>&1 \
        || die "could not read Termux's termux.properties"
    grep -qx 'allow-external-apps=true' "$OUT/termux-properties.txt" \
        || die "Termux's termux.properties does not contain allow-external-apps=true"

    # Termux reads its properties at startup; restart it after writing them.
    adb -s "$SERIAL" shell am force-stop "$TERMUX_PACKAGE" >/dev/null 2>&1 || true
    sleep 1
    adb -s "$SERIAL" shell am start -W -n "$component" >/dev/null 2>&1 \
        || die "could not restart Termux after writing termux.properties"

    ensure_termux_python
}

# --- the app and the probe ------------------------------------------------------

install_apps() {
    log "installing the native-terminal app and the accessibility probe"
    adb -s "$SERIAL" uninstall "$APP" >/dev/null 2>&1 || true
    adb -s "$SERIAL" uninstall "$PROBE" >/dev/null 2>&1 || true
    adb -s "$SERIAL" install -r "$APP_APK" > "$OUT/app-install.txt" 2>&1 \
        || { cat "$OUT/app-install.txt" >&2; die "adb install of the app APK failed"; }
    adb -s "$SERIAL" install -r "$PROBE_APK" >> "$OUT/app-install.txt" 2>&1 \
        || { tail -n 20 "$OUT/app-install.txt" >&2; die "adb install of the probe APK failed"; }
    [ "$(grep -c '^Success' "$OUT/app-install.txt")" -eq 2 ] \
        || { tail -n 20 "$OUT/app-install.txt" >&2; die "both installs must report Success"; }

    # The sample asks Termux to run a command; the permission is granted by the
    # suite after each pm clear too, and granting it here fails earlier and with
    # the install log beside it when the package is wrong.
    adb -s "$SERIAL" shell pm grant "$APP" "$PERMISSION" > "$OUT/pm-grant.txt" 2>&1 \
        || { cat "$OUT/pm-grant.txt" >&2; die "pm grant $PERMISSION failed"; }
}

# The accessibility service is enabled after the measurement, not before it.
# The frame time is the terminal view's; an automation service walking the tree
# and receiving a content-changed event per feed is a separate consumer, and on
# a hosted AVD it is also a source of timing noise. The suite still runs with it
# on, which is the configuration its checks are written for.
enable_probe() {
    log "enabling the accessibility probe"
    ANDROID_SERIAL="$SERIAL" bash "$ROOT/probe.sh" enable 2>&1 | tee "$OUT/probe-enable.txt"
}

# --- the suite ------------------------------------------------------------------

# The feed-to-frame record runs before the suite, not after: the suite's last
# evidence.txt is the artifact finish() collects, and this measurement clears the
# app. It records numbers and never fails on jitter; only a missing or malformed
# JSON fails the job, because that means the harness broke rather than the phone.
run_perf() {
    log "measuring feed-to-frame latency (80x29, 80x44, 3000-row scroll)"
    local status
    # The phone default is 120 s. A hosted software renderer is allowed to be
    # slower; PerfActivity fails a phase that stops making progress, so this is
    # only the outer bound for a run that is still advancing.
    set +e
    ADB=adb ANDROID_SERIAL="$SERIAL" \
        bash "$PERF" --apk "$APP_APK" --out "$OUT" --timeout "${PERF_TIMEOUT:-300}" \
        2>&1 | tee "$OUT/perf.txt"
    status=${PIPESTATUS[0]}
    set -e
    [ "$status" -eq 0 ] \
        || die "samples/perf.sh failed (exit $status); see $OUT/perf.txt"
    python3 - "$OUT/perf.json" <<'PY' | tee -a "$OUT/perf.txt"
import json
import sys

with open(sys.argv[1], encoding="utf-8") as handle:
    result = json.load(handle)
print("perf-json: " + json.dumps(result, separators=(",", ":")))
PY
    grep -q '"complete":true' "$OUT/perf.json" \
        || die "$OUT/perf.json is not complete"
}

run_suite() {
    local -a cmd=(bash "$SUITE")
    [ "$RECORD" = 1 ] || cmd+=(--no-record)
    [ -n "$ONLY" ] && cmd+=(--only "$ONLY")

    # samples/e2e.sh uses `"$ADB"` as a single word under `timeout` (and `$ADB`
    # unquoted elsewhere). A serial belongs in ANDROID_SERIAL, which adb honours;
    # "adb -s emulator-5554" here would make `timeout` look for a program of that
    # name, and every await would fail in milliseconds with its error redirected
    # away. E2E_RUN_DIR puts the one run directory under the artifact root: the
    # MP4, its sidecar, the UI recording, run.json and checks.csv. The suite's
    # capture is the embedded screenstream one, so this is also the emulator's
    # proof that the projection, encoder and UI service work on the AVD.
    log "running $SUITE$([ "$RECORD" = 1 ] && printf ' (recorded)' || printf ' --no-record')"
    local status grid
    set +e
    ADB=adb ANDROID_SERIAL="$SERIAL" E2E_RUN_DIR="$OUT/run" \
        "${cmd[@]}" 2>&1 | tee "$OUT/e2e.txt"
    status=${PIPESTATUS[0]}
    set -e
    # The grid belongs in the log whether the suite passed or not: the row reads,
    # the selection resize and the shrink work all depend on the viewport height,
    # so a run that cannot say which grid it exercised cannot be compared with
    # the phone's. It is recorded, not checked; the profile check above is the
    # only display gate.
    grid=$(parse_suite_grid < "$OUT/e2e.txt") || grid=""
    log "grid: ${grid:-not reported} (samples/e2e.sh resize check)"
    check_test_status "$status"
}

finish() {
    local status=$?
    if [ -n "${SERIAL:-}" ] && [ -d "${OUT:-}" ]; then
        adb devices > "$OUT/adb-devices.txt" 2>&1 || true
        # Every check reads the app's evidence file. Keep it with the logs: a
        # failed check used to be a sentence about a file nobody could see, and
        # the file is what says whether the app wrote, skipped or failed.
        adb -s "$SERIAL" shell "cat $EVIDENCE" > "$OUT/evidence.txt" 2>&1 || true
        # The last grid the app itself wrote, beside the suite's resize line.
        # Same rule: it is evidence in the log, not a pass/fail input.
        if [ -s "$OUT/evidence.txt" ]; then
            local final_grid
            final_grid=$(grep -a '^### grid:' "$OUT/evidence.txt" \
                | tail -n 1 | sed 's/.*grid://')
            log "grid at the end of the run: ${final_grid:-not reported} (the app's evidence.txt)"
        fi
        # The evidence of every failed check, which a later launch's `pm clear`
        # would otherwise delete: the last launch's file above only covers one.
        adb -s "$SERIAL" shell "cat /sdcard/e2e-evidence.txt 2>/dev/null" \
            > "$OUT/failed-evidence.txt" 2>&1 || true
        adb -s "$SERIAL" shell "cat /sdcard/Android/data/$PROBE/files/actions.txt" \
            > "$OUT/probe-actions.txt" 2>&1 || true
        # The service flags it connected with: a gesture is dropped for reasons
        # the app cannot see, and this is the one line that says how the service
        # asked the framework to treat its input.
        adb -s "$SERIAL" shell "cat /sdcard/Android/data/$PROBE/files/status.txt 2>/dev/null" \
            > "$OUT/probe-status.txt" 2>&1 || true
        # The dumps the selection check took, with every window and its focused
        # flag: a gesture goes to the focused window, and the resized dump is
        # what says whether a row the app still had was missing from the tree
        # after the window shrank.
        local dump
        for dump in e2e-selection e2e-selection-scrolled e2e-selection-resized tree; do
            adb -s "$SERIAL" shell \
                "cat /sdcard/Android/data/$PROBE/files/$dump.txt 2>/dev/null" \
                > "$OUT/probe-$dump.txt" 2>&1 || true
        done
        if command -v timeout >/dev/null 2>&1; then
            timeout 20 adb -s "$SERIAL" logcat -d > "$OUT/logcat.txt" 2>&1 || true
        else
            adb -s "$SERIAL" logcat -d > "$OUT/logcat.txt" 2>&1 || true
        fi
        # No separate screenshot: the run directory already carries each failed
        # check's picture, extracted from the screenstream MP4 by e2e-run.py.
    fi
    if [ "$status" -ne 0 ]; then
        printf 'emulator e2e: failed (exit %s); artifacts are in %s\n' \
            "$status" "$OUT" >&2
    fi
    exit "$status"
}

parse_args() {
    while (($#)); do
        case $1 in
            --preflight) MODE=preflight ;;
            --serial)
                (($# >= 2)) || die "--serial needs a value"
                SERIAL_ARG=$2
                shift
                ;;
            --serial=*) SERIAL_ARG=${1#*=} ;;
            --out)
                (($# >= 2)) || die "--out needs a value"
                OUT=$2
                shift
                ;;
            --out=*) OUT=${1#*=} ;;
            --only)
                (($# >= 2)) || die "--only needs a value"
                ONLY=$2
                shift
                ;;
            --only=*) ONLY=${1#*=} ;;
            --apk)
                (($# >= 2)) || die "--apk needs a value"
                APP_APK=$2
                shift
                ;;
            --apk=*) APP_APK=${1#*=} ;;
            --no-build) BUILD=0 ;;
            --no-provision) PROVISION=0 ;;
            --no-record) RECORD=0 ;;
            -h|--help) usage; exit 0 ;;
            *) die "unknown argument: $1 (try --help)" ;;
        esac
        shift
    done
}

main() {
    parse_args "$@"
    mkdir -p "$OUT" "$CACHE"
    : > "$OUT/run.log"
    trap finish EXIT
    # samples/e2e.sh names the sample APK relative to the repository root.
    cd "$ROOT"

    log "samples/e2e.sh on a hosted API $API_LEVEL $DEVICE_ABI emulator (compatibility coverage)"
    preflight

    if [ "$MODE" = preflight ]; then
        log "preflight ok: $SERIAL (API $API, $ABI, $DISPLAY_SIZE at $DISPLAY_DENSITY dpi)"
        return 0
    fi

    if [ "$BUILD" -eq 1 ]; then
        build_apks
    fi

    if [ "$PROVISION" -eq 1 ]; then
        verify_apks
        provision_termux
    fi
    # The suite needs Termux whatever else is skipped; a run on an emulator
    # without it would fail every session check for the same avoidable reason.
    require_termux

    if [ "$PROVISION" -eq 1 ]; then
        install_apps
        check_native_load
    fi

    run_perf
    if [ "$PROVISION" -eq 1 ]; then
        enable_probe
    fi
    run_suite
    log "ok: samples/e2e.sh passed on API $API $ABI"
}

# Sourcing the script must not run it: the deviceless tests call select_emulator,
# current_focus, the wm parsers and check_test_status directly.
if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    main "$@"
fi
