#!/usr/bin/env bash
# Fetches the published artifacts the Gradle-free samples compile against.
#
# Sourced, not run. samples/build.sh sets `here` (the samples directory) and
# sources this file; a11y-probe/build.sh sets PUBLISHED_M2 to its own out/m2.
# PUBLISHED_M2 is the only state a caller has to supply.
#
# A shared CI egress IP gets 429 from Maven Central often enough that a single
# download is not reliable. The same immutable artifact is tried on three host
# names (repo1, Apache's canonical host, and Google's mirror last), with a
# growing delay between attempts. The total wait for the two canonical hosts is
# about a minute; a throttling window longer than that is a real outage and
# fails. A mirror that answers 404 is skipped at once instead of spending the
# budget: the Google mirror does not carry these artifacts. The sha1 always
# comes from the repository that served the bytes.
#
# The delays and timeouts are overridable so the device-free tests can exercise
# the policy without waiting. Production uses the defaults below.

: "${PUBLISHED_RETRY_DELAYS:=2 4 8 16}"
: "${PUBLISHED_CONNECT_TIMEOUT:=15}"
: "${PUBLISHED_MAX_TIME:=20}"

# samples/build.sh's out/m2 unless the caller names another root.
if [ -z "${PUBLISHED_M2:-}" ]; then
    PUBLISHED_M2=${here:?samples/published.sh needs here or PUBLISHED_M2}/out/m2
fi

# Download one URL, retrying transients with growing delays. Returns non-zero
# once the delays are spent, or immediately for a mirror that does not carry the
# artifact. The HTTP status is what tells those apart; curl's --fail alone
# cannot, because it exits 22 for both 404 and 429.
published_get() { # url destination
    local url=$1 dest=$2
    local -a delays
    read -r -a delays <<<"$PUBLISHED_RETRY_DELAYS"
    local attempt=0 code=''
    while :; do
        if code=$(curl --fail --silent --show-error --location \
                --connect-timeout "$PUBLISHED_CONNECT_TIMEOUT" \
                --max-time "$PUBLISHED_MAX_TIME" \
                --output "$dest" --write-out '%{http_code}' "$url"); then
            return 0
        fi
        # 404/410 is the wrong mirror, not a throttle: retrying it would spend
        # the budget on a host that will never serve this artifact.
        case $code in
            404|410) return 1 ;;
        esac
        [ "$attempt" -lt "${#delays[@]}" ] || return 1
        sleep "${delays[$attempt]}"
        attempt=$((attempt + 1))
    done
}

fetch_published() { # group artifact version extension destination
    local group=$1 artifact=$2 version=$3 extension=$4 dest=$5
    local dir
    dir=$(dirname "$dest")
    # The Apache host is a different host name from repo1, which is what
    # matters when a shared egress IP is throttled. Google's mirror is last
    # because it is known to 404 these artifacts.
    local bases=(
        https://repo1.maven.org/maven2
        https://repo.maven.apache.org/maven2
        https://maven-central.storage-download.googleapis.com/maven2
    )
    local base='' ok=''
    echo "== $artifact $version: Maven Central ==" >&2
    mkdir -p "$dir"
    # Every step is checked rather than trusted to `set -e`: a command
    # substitution runs with errexit cleared, so inside one a failed download
    # would fall through and leave this function returning a path to nothing.
    for base in "${bases[@]}"; do
        if published_get \
                "$base/${group//.//}/$artifact/$version/$artifact-$version.$extension" \
                "$dest"; then
            ok=1
            break
        fi
        echo "$artifact $version is not at $base" >&2
    done
    if [ -z "$ok" ]; then
        rm -f "$dest"
        rmdir "$dir" 2>/dev/null || true
        return 1
    fi
    local sha1=$dest.sha1 want got
    if ! published_get \
            "$base/${group//.//}/$artifact/$version/$artifact-$version.$extension.sha1" \
            "$sha1"; then
        echo "$artifact-$version.$extension: the repository publishes no sha1" >&2
        rm -f "$dest" "$sha1"
        return 1
    fi
    want=$(cat "$sha1")
    rm -f "$sha1"
    got=$(sha1sum "$dest" | cut -d' ' -f1)
    if [ "$want" != "$got" ]; then
        echo "$artifact-$version.$extension: sha1 $got, repository says $want" >&2
        rm -f "$dest"
        return 1
    fi
}

fetch_aar() {
    local group=$1 artifact=$2 version=$3
    local dir=$PUBLISHED_M2/${group//.//}/$artifact/$version
    local aar=$dir/$artifact-$version.aar
    local jar=$dir/$artifact-$version-classes.jar
    if [ ! -f "$jar" ]; then
        fetch_published "$group" "$artifact" "$version" aar "$aar" || return 1
        if ! python3 - "$aar" "$jar" <<'EOF'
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

fetch_jar() {
    local group=$1 artifact=$2 version=$3
    local dir=$PUBLISHED_M2/${group//.//}/$artifact/$version
    local jar=$dir/$artifact-$version.jar
    if [ ! -f "$jar" ]; then
        fetch_published "$group" "$artifact" "$version" jar "$jar" || return 1
    fi
    printf '%s' "$jar"
}
