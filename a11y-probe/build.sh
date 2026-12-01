#!/usr/bin/env bash
# Builds the accessibility probe without Gradle.
#
#   bash a11y-probe/build.sh
#
# Writes out/a11y-probe-<version>.apk and its .sha256. Also writes
# out/a11y-probe-<version>-legacy.apk, the same code under the old
# io.github.mbanucu.samples.a11yprobe package, for one release: an existing
# harness can keep installing and enabling that app id while it moves over.
#
# The pipeline is the shared, pinned third_party/termux-apkbuild; what stays here
# is what is the probe's: two manifests built from one source set, and the
# screenstream dependency. The screen stream and its control surface are
# published AARs, taken from Maven Central and checked against the .sha1 the
# repository serves, the same way samples/build.sh takes them.
# SCREENSTREAM_VERSION pins both.
#
# The version is in AndroidManifest.xml and is the APK's version: the release
# workflow uploads the file whose name carries it, and `probe.sh version` asks
# the installed app so a harness can refuse a probe it does not know.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/.." && pwd)
apkbuild=$root/third_party/termux-apkbuild/bin/apkbuild
[ -x "$apkbuild" ] || {
    echo "missing $apkbuild; restore the vendored tool from third_party/termux-apkbuild/VERSION" >&2
    exit 1
}
"$apkbuild" version >/dev/null

manifest=$here/AndroidManifest.xml
out=$root/out

version=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$manifest" | head -n 1)
code=$(sed -n 's/.*android:versionCode="\([0-9][0-9]*\)".*/\1/p' "$manifest" | head -n 1)
[ -n "$version" ] || { echo "no android:versionName in $manifest" >&2; exit 1; }
[ -n "$code" ] || { echo "no android:versionCode in $manifest" >&2; exit 1; }
canonical=a11y-probe-$version.apk
legacy=a11y-probe-$version-legacy.apk

for tool in python3 curl sha1sum sha256sum; do
    command -v "$tool" >/dev/null || { echo "missing $tool" >&2; exit 1; }
done

# --- published dependency ------------------------------------------------------
# An AAR is a zip with classes.jar inside. The sha1 check is not ceremony: this
# build takes code from the network, so it verifies it got what it asked for.
# The fetch is shared with samples/build.sh; PUBLISHED_M2 keeps the probe's
# existing out/m2 location and its retry/mirror policy applies here too.
PUBLISHED_M2=$out/m2
# shellcheck source=../samples/published.sh
. "$root/samples/published.sh"

# The tool's dex command takes one input and one classpath file, so related jars
# are merged into the one the tool is given. d8 still runs inside the tool; this
# is packaging, not a build step of our own. META-INF is skipped so a
# dependency's index does not stand in for the probe's. This is the same helper
# samples/build.sh uses for its related jars.
merge_jars() { # out classes-dir include...
    local out=$1 classes=$2
    shift 2
    python3 - "$out" "$classes" "$@" <<'EOF'
import os, sys, zipfile
out, classes, jars = sys.argv[1], sys.argv[2], sys.argv[3:]
seen = set()
with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as dest:
    for base, _, files in os.walk(classes):
        for name in sorted(files):
            path = os.path.join(base, name)
            arc = os.path.relpath(path, classes)
            if arc in seen:
                continue
            seen.add(arc)
            dest.write(path, arc)
    for jar in jars:
        with zipfile.ZipFile(jar) as src:
            for item in src.infolist():
                if item.is_dir() or item.filename.startswith('META-INF/'):
                    continue
                if item.filename in seen:
                    continue
                seen.add(item.filename)
                dest.writestr(item, src.read(item.filename))
EOF
}

# 0.5.1 was the first release whose control surface and UI service are used
# here; 0.6.2 is the current pin. The suite records the run, writes the UI
# recording and dispatches selection gestures through the embedded copy. The
# control surface is a separate published AAR, and the screenstream classes reference it, so both
# jars are merged into the one the tool is given: apkbuild also forwards its
# classpath to d8, and d8 does not accept a colon-separated path there.
stream_version=${SCREENSTREAM_VERSION:-0.6.2}
if ! stream=$(fetch_aar io.github.mbanucu screenstream "$stream_version"); then
    echo "could not get screenstream $stream_version from Maven Central" >&2
    exit 1
fi
if ! control=$(fetch_aar io.github.mbanucu android-control-surface "$stream_version"); then
    echo "could not get android-control-surface $stream_version from Maven Central" >&2
    exit 1
fi

mkdir -p "$out"

# The one jar for both compile names and dex: the two published AARs' classes.
# Cached beside the fetched artifacts, because both builds (canonical and legacy)
# take it and it only changes when SCREENSTREAM_VERSION does.
deps_dir=$out/m2/io/github/mbanucu/screenstream/$stream_version
deps=$deps_dir/screenstream-$stream_version-deps.jar
if [ ! -f "$deps" ]; then
    mkdir -p "$deps_dir"
    empty=$(mktemp -d "${TMPDIR:-/tmp}/a11y-probe-deps.XXXXXX")
    merge_jars "$deps.tmp" "$empty" "$control" "$stream"
    rm -rf "$empty"
    mv "$deps.tmp" "$deps"
fi

# The same manifest with the old application id and the old component names.
# aapt2 resolves a relative name such as .ProbeService when it links, so the
# legacy manifest is generated rather than linked with --rename-manifest-package:
# the alias classes in src/io/github/mbanucu/samples/a11yprobe must be the
# components, or io.github.mbanucu.samples.a11yprobe/.ProbeService names a class
# the manifest never declared. This one file is the compatibility artifact.
legacy_manifest=$out/a11y-probe/AndroidManifest-legacy.xml
mkdir -p "$(dirname "$legacy_manifest")"
sed -e 's/package="io\.github\.mbanucu\.a11yprobe"/package="io.github.mbanucu.samples.a11yprobe"/' \
    -e 's/android:name="\./android:name="io.github.mbanucu.samples.a11yprobe./g' \
    -e 's/io\.github\.mbanucu\.a11yprobe\.control/io.github.mbanucu.samples.a11yprobe.control/g' \
    -e 's/io\.github\.mbanucu\.a11yprobe\.screenstream/io.github.mbanucu.samples.a11yprobe.screenstream/g' \
    "$manifest" > "$legacy_manifest"

build_apk() { # manifest name
    local manifest=$1 name=$2
    echo "== a11y-probe: build $name =="
    "$apkbuild" apk \
        --manifest "$manifest" \
        --sources "$here/src" \
        --res "$here/res" \
        --classpath "$deps" --include "$deps" \
        --release 17 --min-sdk 24 --target-sdk 35 \
        --out "$out/$name"
    (cd "$out" && sha256sum "$name" > "$name.sha256")
    echo "built $out/$name ($(wc -c < "$out/$name") bytes)"
    echo "      $out/$name.sha256"
}

build_apk "$manifest" "$canonical"
build_apk "$legacy_manifest" "$legacy"

# --- adb ----------------------------------------------------------------------
# A build is usually followed by an install. Look up the wireless-debugging port
# rather than letting the next adb command fail with "no devices"; ADB_CONNECT=0
# skips this for an offline or CI build.
if [ "${ADB_CONNECT:-1}" != 0 ] && command -v adb >/dev/null; then
    watcher=$root/test/harness.sh
    if [ -x "$watcher" ] && ! bash "$watcher" watch --status >/dev/null 2>&1; then
        echo "== a11y-probe: starting the adb port watcher"
        setsid nohup bash "$watcher" watch >/dev/null 2>&1 < /dev/null &
    fi
    if adb devices 2>/dev/null | awk 'NR > 1 && $2 == "device" { found = 1 } END { exit !found }'; then
        echo "== a11y-probe: adb device already connected"
    else
        echo "== a11y-probe: looking up the wireless-debugging port"
        bash "$watcher" connect --timeout 4 2>&1 | sed 's/^/   /' || true
    fi
fi
