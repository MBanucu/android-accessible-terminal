# Working in this repository

Notes for whoever — person or agent — is changing this checkout.

## Releases are an agent decision

When a change needs a tag before consumers can use it, decide and do it in the
same piece of work: bump the version, make sure CI is green, tag `vX.Y.Z`,
publish, then verify the published coordinate resolves (the registry URL, the
release asset, or the package's `--version`) and record the result in the
release notes or changelog. Do not stop to ask.

The gates that still apply are the mechanical ones: green CI before the tag,
one issue per pull request, Conventional Commits, no secret in the artifact,
and no rebuild or restart of this machine's NixOS units (or of the phone's
services) without a reason.

## Device work

Run `phone-unlock` before touching a phone and stop on a non-zero exit code;
do not hand-drive the keyguard. Source the `phone-tools` profile first
(`~/.config/phone-tools/env`); `phone-unlock` exits non-zero if the phone
stays locked. The PIN is in
`$PHONE_SECRETS` — a readable copy is linked at
`~/.config/phone-tools/phone-socks-secrets` — and never goes on a command line,
in a log, or in an issue. Two adb transports to the same phone are normal; use
the serial `phone-state` prints.

The exact-device suite is wrapped: `bash ci/device.sh` runs the preflight, the
suite and the stay-on restore, passes `--serial` through, exports the chosen
serial as `ANDROID_SERIAL`, and exits 3 (skip) when no phone is usable. Suite
arguments go after `--`, for example `bash ci/device.sh -- --only tui-echo`.
It records every run with the embedded screenstream into a run directory under
`samples/out/`; pass `--no-record` after `--` only when the recording itself is
what is being debugged. Do not start the suite by hand instead; if the wrapper is
missing something, fix the wrapper.

## Commits

Conventional Commits, one change per commit. Author and committer
`MBanucu <michael.banucu@googlemail.com>`.
