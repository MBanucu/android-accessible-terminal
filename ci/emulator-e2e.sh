#!/usr/bin/env bash
# Post-merge end-to-end run of samples/e2e.sh on a hosted emulator.
#
# The `emulator-e2e` workflow runs this inside a fresh API 35 google_apis x86_64
# AVD with the Blackview's logical display (1440x3200 at 560 dpi, i.e. 411x914
# dp). It is also a plain shell script, so the same sequence can be run by hand
# against an attached emulator:
#
#   bash ci/emulator-e2e.sh --preflight   # only the fail-closed device checks
#   bash ci/emulator-e2e.sh               # full run (installs Termux + both APKs)
#   bash ci/emulator-e2e.sh --no-record   # accepted for symmetry; recording is off
#
# This is x86_64 compatibility coverage, not the verified target: the release
# gate stays the self-hosted aarch64 device run. The SoC, DokeOS, camera, Wi-Fi
# 6E, NFC, IR and 120 Hz are not reproducible here. A missing emulator, no KVM,
# a non-x86_64 ABI, the wrong display profile, a missing Termux or exit 77 from
# samples/e2e.sh fails the run; a skip is never green.
#
# Artifacts (logs, the suite's output, a screenshot and logcat on failure) are
# written under $EMULATOR_OUT (default: out/emulator) and uploaded by the
# workflow. The AVD itself is disposable, so nothing here repairs the host.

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
PROBE="io.github.mbanucu.a11yprobe"
APP_APK_DEFAULT="$ROOT/samples/out/native-terminal.apk"

API_LEVEL="35"
DEVICE_ABI="x86_64"
# The hosted job cannot match the phone's SoC, DokeOS or 120 Hz, but it can match
# the logical display: 1440x3200 at 560 dpi is 411x914 dp, the XPLORE 2's size.
# The profile is set in the AVD config before the emulator starts; this script
# verifies it instead of changing it, because a display override at test time
# would make the run pass on a profile the phone does not have.
DISPLAY_SIZE="1440x3200"
DISPLAY_DENSITY="560"
KVM_DEVICE="${KVM_DEVICE:-/dev/kvm}"

# The suite is samples/e2e.sh; the override exists for the deviceless tests,
# which need an exit-77 skip without an emulator.
SUITE="${E2E_SUITE:-$ROOT/samples/e2e.sh}"

MODE=run
SERIAL_ARG=""
BUILD=1
PROVISION=1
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
  -h, --help         print this help

Environment:
  EMULATOR_OUT             artifact directory (--out wins)
  EMULATOR_E2E_CACHE       where the pinned Termux APK is cached
  KVM_DEVICE               defaults to /dev/kvm
  ANDROID_NDK / CC         the compiler for the x86_64 JNI library
  E2E_SUITE                the suite to run (default: samples/e2e.sh)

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
# it and the phone's logical display. Each of these is read from adb output by a
# pure function, so test/test_emulator_e2e.py can check the refusal without an
# emulator: sourcing this file defines the functions and does nothing else.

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

    # A fresh AVD boots with the swipe keyguard. The suite drives the app through
    # the accessibility service, but an app behind the keyguard is not the
    # focused window, so the native-load check would time out on a healthy
    # build. `wm dismiss-keyguard` is the API for this, not a synthesized swipe.
    adb -s "$SERIAL" shell wm dismiss-keyguard >/dev/null 2>&1 || true

    # A window manager with no focus is a boot that never finished; the suite
    # would then fail every check with "no window" instead of saying why.
    focus=""
    for ((attempt = 1; attempt <= 30; attempt++)); do
        focus=$(adb -s "$SERIAL" shell dumpsys window | current_focus) || true
        [ -n "$focus" ] && break
        sleep 2
    done
    [ -n "$focus" ] \
        || die "the emulator reports no focused window after 60 s; the boot did not finish"

    {
        printf 'serial=%s\napi=%s\nabi=%s\n' "$SERIAL" "$API" "$ABI"
        printf 'display=%s@%sdpi\n' "$size" "$density"
        printf 'focus=%s\n' "$focus"
        adb -s "$SERIAL" shell getprop ro.product.model | tr -d '\r' | sed 's/^/model=/'
    } > "$OUT/device.txt" 2>&1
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
    adb -s "$SERIAL" shell "am force-stop $APP; am start -W -n $APP_ACTIVITY" \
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
    adb -s "$SERIAL" shell am force-stop "$APP" >/dev/null 2>&1 || true
    log "the app started and its native library loaded"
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

    log "enabling the accessibility probe"
    ANDROID_SERIAL="$SERIAL" bash "$ROOT/probe.sh" enable 2>&1 | tee "$OUT/probe-enable.txt"
}

# --- the suite ------------------------------------------------------------------

run_suite() {
    local -a cmd=(bash "$SUITE" --no-record)
    [ -n "$ONLY" ] && cmd+=(--only "$ONLY")

    # The suite installs what changed, enables the probe and puts the
    # accessibility settings back in its EXIT trap. ADB carries -s: the suite
    # uses `$ADB "$@"` unquoted, so the serial reaches every call even when the
    # runner leaves more than one device attached. STREAM and VIDEO are pinned
    # off: `--no-record` already drops the video, and the hosted AVD has no
    # proven screen-capture app-op or encoder.
    log "running $SUITE --no-record"
    local status
    set +e
    ADB="adb -s $SERIAL" STREAM=0 VIDEO=0 "${cmd[@]}" 2>&1 | tee "$OUT/e2e.txt"
    status=${PIPESTATUS[0]}
    set -e
    check_test_status "$status"
}

finish() {
    local status=$?
    if [ -n "${SERIAL:-}" ] && [ -d "${OUT:-}" ]; then
        adb devices > "$OUT/adb-devices.txt" 2>&1 || true
        if command -v timeout >/dev/null 2>&1; then
            timeout 20 adb -s "$SERIAL" logcat -d > "$OUT/logcat.txt" 2>&1 || true
        else
            adb -s "$SERIAL" logcat -d > "$OUT/logcat.txt" 2>&1 || true
        fi
        if [ "$status" -ne 0 ]; then
            # The suite's pixel checks read the device's own screenshots, so this
            # is the one picture of a failure that is kept as an artifact.
            if command -v timeout >/dev/null 2>&1; then
                timeout 20 adb -s "$SERIAL" exec-out screencap -p > "$OUT/screenshot.png" 2>/dev/null || true
            else
                adb -s "$SERIAL" exec-out screencap -p > "$OUT/screenshot.png" 2>/dev/null || true
            fi
        fi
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
            --no-record) ;; # recording is off by default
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

    run_suite
    log "ok: samples/e2e.sh passed on API $API $ABI"
}

# Sourcing the script must not run it: the deviceless tests call select_emulator,
# current_focus, the wm parsers and check_test_status directly.
if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    main "$@"
fi
