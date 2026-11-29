#!/usr/bin/env bash
# Prints the version a release publishes, taken from the ref and never from a
# dispatch input.
#
#   tools/release-version.sh <ref> [input-version]
#
# <ref> is the fully formed ref of the run: refs/tags/<version> for a release or
# a dispatch from that tag, refs/heads/<branch> for a dispatch from a branch.
# Only a tag may publish. Central publishing is AUTOMATIC and never replaces a
# version, so a run from a branch could publish whatever the branch points at
# under a version that is already spoken for - or create one nobody reviewed.
#
# On a dispatch the version input is allowed to agree with the tag and is
# ignored otherwise, so a mismatch stops the run instead of publishing the tag's
# tree under the input's number. The check is here rather than in the workflow so
# it can be tested without a runner, a tag or a publish.
#
# The version alone goes to stdout, so a caller can capture it:
#
#   version=$(tools/release-version.sh "$GITHUB_REF" "$INPUT_VERSION")
#
# A rejected ref prints nothing on stdout and exits non-zero. Bad usage exits 2.
set -euo pipefail

usage() {
    echo "usage: tools/release-version.sh <ref> [input-version]" >&2
    exit 2
}

die() {
    echo "release-version: $*" >&2
    exit 1
}

[ $# -le 2 ] || usage
ref=${1:-}
input=${2:-}
[ -n "$ref" ] || usage

case $ref in
    refs/heads/*)
        # A branch has no version of its own; the input cannot make one.
        die "$ref is a branch, and only a tag can publish; start the run from the tag with --ref <version>"
        ;;
    refs/tags/*)
        tag=${ref#refs/tags/}
        ;;
    *)
        die "$ref is not a tag ref; a release must run from refs/tags/<version>"
        ;;
esac

# Tags in this repository are bare 0.2.0; a v prefix is still accepted so a tag
# written the way screenstream writes them does not need a rename. The published
# version is the bare form.
tag=${tag#v}
input=${input#v}

# SemVer, because that is what the tags are and what Central accepts as a
# version. Four components, a missing patch and a word tag are all rejected.
is_version() {
    [[ $1 =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?(\+[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$ ]]
}

is_version "$tag" \
    || die "tag '$tag' is not a version this project publishes (expected major.minor.patch)"

if [ -n "$input" ] && [ "$input" != "$tag" ]; then
    die "input version '$input' does not match the ref tag '$tag'; re-run with --ref $tag -f version=$tag"
fi

printf '%s\n' "$tag"
