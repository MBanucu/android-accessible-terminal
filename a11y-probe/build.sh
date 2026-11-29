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
# screenstream dependency. The screen stream is a published AAR, taken from Maven
# Central and checked against the .sha1 the repository serves, the same way
# samples/build.sh takes it. SCREENSTREAM_VERSION pins it.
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
fetch_aar() {
    local group=$1 artifact=$2 aar_version=$3
    local dir=$out/m2/${group//.//}/$artifact/$aar_version
    local jar=$dir/$artifact-$aar_version-classes.jar
    if [ ! -f "$jar" ]; then
        # A shared CI egress IP gets 429 from repo1 often enough that a single
        # download is not reliable. Try Google's Maven Central mirror first, then
        # the canonical host; each URL is retried and the checksum is still from
        # the same repository that served the AAR.
        local bases=(
            https://maven-central.storage-download.googleapis.com/maven2
            https://repo1.maven.org/maven2
        )
        local base='' ok=''
        echo "== $artifact $aar_version: Maven Central ==" >&2
        mkdir -p "$dir"
        for base in "${bases[@]}"; do
            if curl --fail --silent --show-error --location \
                    --retry 4 --retry-delay 2 --retry-max-time 60 \
                    -o "$dir/$artifact-$aar_version.aar" \
                    "$base/${group//.//}/$artifact/$aar_version/$artifact-$aar_version.aar"; then
                ok=1
                break
            fi
            echo "$artifact $aar_version is not at $base" >&2
        done
        if [ -z "$ok" ]; then
            rmdir "$dir" 2>/dev/null
            return 1
        fi
        local want got
        if ! want=$(curl --fail --silent --show-error --location \
                --retry 4 --retry-delay 2 --retry-max-time 60 \
                "$base/${group//.//}/$artifact/$aar_version/$artifact-$aar_version.aar.sha1"); then
            echo "$artifact-$aar_version.aar: the repository publishes no sha1" >&2
            return 1
        fi
        got=$(sha1sum "$dir/$artifact-$aar_version.aar" | cut -d' ' -f1)
        if [ "$want" != "$got" ]; then
            echo "$artifact-$aar_version.aar: sha1 $got, repository says $want" >&2
            rm -f "$dir/$artifact-$aar_version.aar"
            return 1
        fi
        if ! python3 - "$dir/$artifact-$aar_version.aar" "$jar" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as aar, open(sys.argv[2], 'wb') as jar:
    jar.write(aar.read('classes.jar'))
EOF
        then
            echo "$artifact-$aar_version.aar: no classes.jar inside" >&2
            rm -f "$jar"
            return 1
        fi
    fi
    printf '%s' "$jar"
}

stream_version=${SCREENSTREAM_VERSION:-0.2.0}
if ! stream=$(fetch_aar io.github.mbanucu screenstream "$stream_version"); then
    echo "could not get screenstream $stream_version from Maven Central" >&2
    exit 1
fi

mkdir -p "$out"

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
    "$manifest" > "$legacy_manifest"

build_apk() { # manifest name
    local manifest=$1 name=$2
    echo "== a11y-probe: build $name =="
    "$apkbuild" apk \
        --manifest "$manifest" \
        --sources "$here/src" \
        --res "$here/res" \
        --classpath "$stream" --include "$stream" \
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
