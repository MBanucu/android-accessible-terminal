#!/usr/bin/env bash
# Builds one sample app into samples/out/<app>.apk without Gradle.
#
#   bash samples/build.sh native-terminal
#   bash samples/build.sh all            # native-terminal and the probe
#   bash samples/build.sh a11y-probe     # compatibility: ../a11y-probe/build.sh
#   NATIVE_ABIS=x86_64 bash samples/build.sh native-terminal
#   NATIVE_ABIS='arm64-v8a x86_64' bash samples/build.sh native-terminal
#
# NATIVE_ABIS is the list of ABIs a native sample is built for (default
# arm64-v8a, the phone). The hosted emulator needs x86_64 in the same APK.
#
# The point of these samples is to be readable and runnable on the device this
# repository was written on, where Gradle's aapt2 has no aarch64 build. The build
# itself is not this repository's: it is the shared, pinned
# third_party/termux-apkbuild (aapt2 link, javac, d8, zip, zipalign, apksigner).
# What stays here is what is a sample's: the directory conventions, the
# screenstream dependency, the terminal sources, and the last adb lookup.
#
# Conventions, so each app stays a directory of files and no build config:
#   AndroidManifest.xml   the manifest
#   res/                  optional resources
#   src/                  Java sources
#   assets/               optional assets (xterm-a11y copies the app's copy in)
#   jni/*.c               optional native sources, built into one library named
#                         after the app directory (native-terminal ->
#                         libnative_terminal.so, so System.loadLibrary("native_terminal"))
#
# A dependency that is published is taken from Maven Central, the way a Gradle app
# would take it: the screenstream AAR, fetched once into samples/out/m2 and checked
# against the .sha1 the repository serves. SCREENSTREAM_VERSION pins which version;
# a change to the library has to be published before a sample can build against it.
# The terminal module has no release, so its sources are still compiled in.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/.." && pwd)
apkbuild=$root/third_party/termux-apkbuild/bin/apkbuild
[ -x "$apkbuild" ] || {
    echo "missing $apkbuild; restore the vendored tool from third_party/termux-apkbuild/VERSION" >&2
    exit 1
}
"$apkbuild" version >/dev/null

api=35
for tool in python3 curl sha1sum; do
    command -v "$tool" >/dev/null || { echo "missing $tool" >&2; exit 1; }
done

# --- published dependencies ----------------------------------------------------
# An AAR is a zip with classes.jar inside; without Gradle the two steps it would
# do are: put classes.jar on the compile classpath, and hand it to d8 as a jar to
# dex (the tool's --classpath and --include). The sha1 check is not ceremony: the
# build is taking code from the network instead of from this checkout, so it
# verifies it got the artifact the repository advertises.
fetch_aar() {
    local group=$1 artifact=$2 version=$3
    local dir=$here/out/m2/${group//.//}/$artifact/$version
    local jar=$dir/$artifact-$version-classes.jar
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
        echo "== $artifact $version: Maven Central ==" >&2
        mkdir -p "$dir"
        # Every step is checked rather than trusted to `set -e`: a command
        # substitution runs with errexit cleared, so inside one a failed download
        # would fall through and leave this function returning a path to nothing.
        for base in "${bases[@]}"; do
            if curl --fail --silent --show-error --location \
                    --retry 4 --retry-delay 2 --retry-max-time 60 \
                    -o "$dir/$artifact-$version.aar" \
                    "$base/${group//.//}/$artifact/$version/$artifact-$version.aar"; then
                ok=1
                break
            fi
            echo "$artifact $version is not at $base" >&2
        done
        if [ -z "$ok" ]; then
            rmdir "$dir" 2>/dev/null
            return 1
        fi
        local want got
        if ! want=$(curl --fail --silent --show-error --location \
                --retry 4 --retry-delay 2 --retry-max-time 60 \
                "$base/${group//.//}/$artifact/$version/$artifact-$version.aar.sha1"); then
            echo "$artifact-$version.aar: the repository publishes no sha1" >&2
            return 1
        fi
        got=$(sha1sum "$dir/$artifact-$version.aar" | cut -d' ' -f1)
        if [ "$want" != "$got" ]; then
            echo "$artifact-$version.aar: sha1 $got, repository says $want" >&2
            rm -f "$dir/$artifact-$version.aar"
            return 1
        fi
        if ! python3 - "$dir/$artifact-$version.aar" "$jar" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as aar, open(sys.argv[2], 'wb') as jar:
    jar.write(aar.read('classes.jar'))
EOF
        then
            echo "$artifact-$version.aar: no classes.jar inside" >&2
            rm -f "$jar"
            return 1
        fi
    fi
    printf '%s' "$jar"
}

app=${1:-}
case "$app" in
    all)
        shift
        bash "$here/build.sh" native-terminal
        exec bash "$root/a11y-probe/build.sh" "$@"
        ;;
    a11y-probe)
        # Promoted to a first-class module with its own version and release
        # artifact. This path stays so the old command keeps working.
        shift
        exec bash "$root/a11y-probe/build.sh" "$@"
        ;;
esac
app=${1:?usage: build.sh <app directory>}
dir=$here/$app
[ -f "$dir/AndroidManifest.xml" ] || { echo "no $dir/AndroidManifest.xml" >&2; exit 1; }

# --- java ----------------------------------------------------------------------
# The whole app directory is searched, manifest included, so an app that is only a
# manifest picks up the dependency its components come from. The terminal module is
# still a source set because it has no release; the screen stream is an artifact.
sources=("--sources" "$dir/src")
if grep -rq 'io\.github\.mbanucu\.terminal' "$dir" 2>/dev/null; then
    sources+=("--sources" "$root/terminal/src/main/java")
fi
dependency=()
classpath=()
if grep -rq 'io\.github\.mbanucu\.screenstream' "$dir" 2>/dev/null; then
    # A fetch that fails must stop the build here: without this the tool goes on
    # to javac with the dependency missing and reports its symbols as errors.
    if ! stream=$(fetch_aar io.github.mbanucu screenstream "${SCREENSTREAM_VERSION:-0.2.0}"); then
        echo "could not get screenstream ${SCREENSTREAM_VERSION:-0.2.0} from Maven Central" >&2
        exit 1
    fi
    # Resolve the names, and dex the library into the APK: a Gradle app would get
    # both from one `implementation` line.
    dependency=(--classpath "$stream" --include "$stream")
    classpath=("$stream")
fi

# --- native ABIs ---------------------------------------------------------------
# A sample's jni/*.c used to be compiled for one target, arm64-v8a, which is the
# phone. The hosted emulator is x86_64, and System.loadLibrary("native_terminal")
# fails there on an arm64-only lib/ directory, so the suite reported an ABI
# mismatch as a pty failure. NATIVE_ABIS names the targets to build:
#
#   bash samples/build.sh native-terminal                           # arm64-v8a, the phone
#   NATIVE_ABIS=x86_64 bash samples/build.sh native-terminal        # one ABI
#   NATIVE_ABIS='arm64-v8a x86_64' bash samples/build.sh native-terminal  # both
#
# One ABI stays the tool's --jni path and is the build the phone has always had.
# Several ABIs are composed from the same tool's link/compile/dex/package/sign
# commands: termux-apkbuild 1.2.1 builds one --abi per run, and its package
# command is what puts every lib/<abi>/ into one APK.
min_sdk=24
version_code=1
version_name=1.0
native_abis=${NATIVE_ABIS:-arm64-v8a}
# A comma is how a shell user usually writes a list; spaces are how the loop reads it.
native_abis=${native_abis//,/ }
read -r -a abis <<<"$native_abis"
[ ${#abis[@]} -gt 0 ] || { echo "NATIVE_ABIS names no ABI" >&2; exit 1; }
for abi in "${abis[@]}"; do
    case $abi in
        armeabi-v7a|arm64-v8a|x86|x86_64) ;;
        *) echo "unknown ABI '$abi' in NATIVE_ABIS (armeabi-v7a, arm64-v8a, x86, x86_64)" >&2
           exit 1 ;;
    esac
done

# The compiler for a multi-ABI build. CC wins. Otherwise an explicit NDK is used,
# which is what makes an x86_64 host build possible - the host's own clang has no
# Android sysroot - and a Termux clang, which does, is the fallback.
native_cc() {
    local ndk host
    if [ -n "${CC:-}" ]; then
        printf '%s\n' "$CC"
        return 0
    fi
    ndk=${ANDROID_NDK:-${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}}
    if [ -n "$ndk" ]; then
        host=linux-x86_64
        [ "$(uname -s)" = Darwin ] && host=darwin-x86_64
        if [ -x "$ndk/toolchains/llvm/prebuilt/$host/bin/clang" ]; then
            printf '%s\n' "$ndk/toolchains/llvm/prebuilt/$host/bin/clang"
            return 0
        fi
        echo "ANDROID_NDK=$ndk has no toolchains/llvm/prebuilt/$host/bin/clang" >&2
        return 1
    fi
    if command -v clang >/dev/null 2>&1; then
        printf 'clang\n'
        return 0
    fi
    echo "no CC, no ANDROID_NDK and no clang in PATH; a native sample needs one" >&2
    return 1
}

# The same flags the tool's --jni path uses, so the arm64 library is built the
# same way; only the compiler is chosen here. Termux keeps jni.h in its prefix,
# while an NDK clang brings its own sysroot, so the include is Termux's only.
build_native() { # abi output
    local abi=$1 out=$2 cc
    local -a include=()
    cc=$(native_cc) || exit 1
    mkdir -p "$(dirname "$out")"
    echo "== $app: clang $abi -> $out" >&2
    [ -n "${PREFIX:-}" ] && include=(-I "$PREFIX/include")
    "$cc" --target="${abi}-linux-android${min_sdk}" -fPIC -shared -O2 \
        ${include[@]+"${include[@]}"} -o "$out" "$dir"/jni/*.c
    # Termux's clang adds a runpath into the Termux prefix; it does not exist in
    # an app's mount namespace, so the loader skips it. Nothing here links against
    # a library an app cannot load: bionic's libc carries openpty.
    if command -v patchelf >/dev/null 2>&1; then
        patchelf --remove-rpath "$out" || true
    fi
}

mkdir -p "$here/out"
if [ -d "$dir/jni" ] && [ ${#abis[@]} -gt 1 ]; then
    # The tool's dex command takes one input and no includes, so a sample that
    # needs both an --include jar and several ABIs has to wait for a release of
    # the tool. Nothing in this repository does today.
    if [ ${#dependency[@]} -gt 0 ]; then
        echo "$app uses --include, which the multi-ABI path cannot dex yet;" \
            "build one ABI with NATIVE_ABIS instead" >&2
        exit 1
    fi
    work=$(mktemp -d "${TMPDIR:-/tmp}/$app.XXXXXX")
    trap 'rm -rf "$work"' EXIT
    mkdir -p "$work/gen" "$work/lib"
    jni_name=$(printf '%s' "$app" | tr '-' '_')
    for abi in "${abis[@]}"; do
        build_native "$abi" "$work/lib/$abi/lib$jni_name.so"
    done

    echo "== $app: aapt2 link, javac, d8 and package for ${abis[*]}" >&2
    link_extra=()
    [ -d "$dir/res" ] && link_extra+=(--res "$dir/res")
    [ -d "$dir/assets" ] && link_extra+=(--assets "$dir/assets")
    "$apkbuild" link \
        --manifest "$dir/AndroidManifest.xml" \
        ${link_extra[@]+"${link_extra[@]}"} \
        --java "$work/gen" \
        --min-sdk "$min_sdk" --target-sdk "$api" \
        --version-code "$version_code" --version-name "$version_name" \
        --out "$work/base.apk"
    "$apkbuild" compile \
        "${sources[@]}" --sources "$work/gen" \
        ${classpath[@]+--classpath "${classpath[@]}"} \
        --release 17 --out "$work/classes"
    "$apkbuild" dex --in "$work/classes" --min-sdk "$min_sdk" \
        ${classpath[@]+--classpath "${classpath[@]}"} \
        --out "$work/dex"
    "$apkbuild" package --base "$work/base.apk" --dex "$work/dex" \
        --lib "$work/lib" --out "$work/unaligned.apk"
    "$apkbuild" sign --in "$work/unaligned.apk" --out "$here/out/$app.apk"
else
    extra=()
    [ -d "$dir/res" ] && extra+=(--res "$dir/res")
    [ -d "$dir/assets" ] && extra+=(--assets "$dir/assets")
    if [ -d "$dir/jni" ]; then
        extra+=(--jni "$dir/jni" --jni-name "$app" --abi "${abis[0]}")
    fi
    "$apkbuild" apk \
        --manifest "$dir/AndroidManifest.xml" \
        "${sources[@]}" "${dependency[@]}" "${extra[@]}" \
        --release 17 --min-sdk "$min_sdk" --target-sdk "$api" \
        --version-code "$version_code" --version-name "$version_name" \
        --out "$here/out/$app.apk"
fi

# --- adb ----------------------------------------------------------------------
# A build is usually followed by an install, and the wireless-debugging port
# changes between sessions. Look it up here rather than letting the next adb
# command fail with "no devices"; this never fails the build, and ADB_CONNECT=0
# skips it for an offline build.
if [ "${ADB_CONNECT:-1}" != 0 ] && command -v adb >/dev/null; then
    watcher=$root/test/harness.sh
    if [ -x "$watcher" ] && ! bash "$watcher" watch --status >/dev/null 2>&1; then
        echo "== $app: starting the adb port watcher"
        setsid nohup bash "$watcher" watch >/dev/null 2>&1 < /dev/null &
    fi
    if adb devices 2>/dev/null | awk 'NR > 1 && $2 == "device" { found = 1 } END { exit !found }'; then
        echo "== $app: adb device already connected"
    else
        echo "== $app: looking up the wireless-debugging port"
        bash "$root/test/harness.sh" connect --timeout 4 2>&1 | sed 's/^/   /' || true
    fi
fi
