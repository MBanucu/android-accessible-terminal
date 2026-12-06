# android-accessible-terminal

![The sample app's terminal on a phone: the row reading "pty open, 570 chars" inside a green focus rectangle, shell rows below it, and an empty $ prompt with the cursor at the bottom](docs/images/terminal-focus.png)

A native Android `View` that draws a terminal grid and publishes it to
accessibility services as rows, plus an editable prompt node. This is what lets a
screen reader read and type into a terminal that is not an `EditText`.

It was extracted from
[`opencode-termux-setup`](https://github.com/MBanucu/opencode-termux-setup), where
it was measured on a device: hundreds of row nodes in one dump, `ACTION_SET_TEXT`
reaching a Termux shell, `TYPE_ANNOUNCEMENT` as output arrives. The write-up,
including the comparison with xterm.js in a WebView, is
[`docs/tty-accessibility-research.md`](https://github.com/MBanucu/opencode-termux-setup/blob/main/docs/tty-accessibility-research.md).
The plan for replacing that app's xterm page with this view is in
[`docs/terminal-module-roadmap.md`](https://github.com/MBanucu/opencode-termux-setup/blob/main/docs/terminal-module-roadmap.md).

`TerminalView` is transport-agnostic: the caller feeds it bytes from a PTY and is
told when to resize the PTY or when a line was submitted.

## Install

Releases are published to Maven Central, so `mavenCentral()` is the only
repository needed:

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("io.github.mbanucu:android-accessible-terminal:0.5.0")
}
```

[JitPack](https://jitpack.io) also serves tags that have not been released to
Central, including the Apache-labelled 0.1.0:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

// app/build.gradle.kts
dependencies {
    implementation("com.github.MBanucu:android-accessible-terminal:0.5.0")
}
```

How a release is cut — the Central Portal namespace, the signing key and the CI
secrets — is in [`RELEASING.md`](RELEASING.md).

Requirements: `minSdk 24`, Java 17 bytecode. The AAR has no dependencies of its
own; it uses only `android.*`. Every published file is PGP-signed.

The AAR ships `terminal-mono.ttf` — the DejaVu Sans Mono the samples use — as
its own asset, so a Gradle consumer gets it in the app's `assets/` and the view
renders with it by default. A host that ships a `terminal-mono.ttf` of its own
overrides it, and a build that does not merge the asset falls back to the system
monospace. The sample's copy is in
[`samples/native-terminal/assets/`](samples/native-terminal/assets), which is
what the Gradle-free sample builds use.

## The accessibility probe

[samples/e2e.sh](samples/e2e.sh) drives the view with an `AccessibilityService`
rather than a coordinate tap or `input text`. That service is published on its
own, so a device suite in another repository can use it without copying this
repository or building its samples:

- app id `io.github.mbanucu.a11yprobe`, versioned in its manifest;
- version `1.0.0` of the APK, with a `.sha256` beside it, on every GitHub
  release;
- a synchronous `content call` surface at
  `content://io.github.mbanucu.a11yprobe.control`, with actions and assertions
  (`scroll`, `key`, `long_click`, `clear`, `swipe`, `expect`, `wait_idle`) for a
  general e2e suite;
- the one-release broadcast action `io.github.mbanucu.a11yprobe.COMMAND`;
- [`probe.sh`](probe.sh), which saves and restores the accessibility setting.

Download the APK and the wrapper from a release tag (replace `<tag>` with the
release, for example `0.3.0`):

```bash
tag=0.3.0
gh release download "$tag" --pattern 'a11y-probe-*'
curl -LO "https://raw.githubusercontent.com/MBanucu/android-accessible-terminal/$tag/probe.sh"

sha256sum -c a11y-probe-1.0.0.apk.sha256
adb install -r a11y-probe-1.0.0.apk
# or, since probe.sh looks in the directory it is run from:
bash probe.sh install

bash probe.sh enable
bash probe.sh status           # package, version, version-match, enabled
```

`probe.sh` reads the version from the APK's filename when it is run outside a
checkout, so the three downloaded files are enough. Set `PROBE_VERSION=1.0.0`
if the APK was renamed.

The same files with `curl` instead of `gh`:

```bash
curl -LO "https://github.com/MBanucu/android-accessible-terminal/releases/download/$tag/a11y-probe-1.0.0.apk"
curl -LO "https://github.com/MBanucu/android-accessible-terminal/releases/download/$tag/a11y-probe-1.0.0.apk.sha256"
sha256sum -c a11y-probe-1.0.0.apk.sha256
adb install -r a11y-probe-1.0.0.apk
```

With the service enabled, a `content call` performs one command and answers in
the call. It can still write its file, but the caller no longer has to poll one:

```bash
CONTROL=content://io.github.mbanucu.a11yprobe.control

# The tree in data=, and still in files/tree.txt.
adb shell content call --uri $CONTROL --method dump --arg tree

# find + click + wait for an event in one call, one result line each.
adb shell "content call --uri $CONTROL --method batch --arg 'find OK
click OK
wait done timeout=3000'"

# The JSON form, in data= and files/tree.json (which json.loads reads).
adb shell content call --uri $CONTROL --method dump --arg tree --extra json:z:true

# Version, service state, target and event/window counts.
adb shell content call --uri $CONTROL --method status
```

A rejection answers `code=400` with a sentence and does not stop the probe; a
`wait` blocks for at most 9 seconds and needs `--extra id:s:<uuid>` plus
`--extra async:z:true` with `--method result` to wait longer. `scroll` can stop
at a `until` selector, and `expect` returns `0`/`400` with the matched node or
the closest candidates, so a shell check does not grep a dump. The reply and JSON
schemas, selectors, assertions, the batch grammar, the fixture screen and the
request-id form are in
[`a11y-probe/README.md`](a11y-probe/README.md#synchronous-commands-content-call).

The one-release broadcast still works:

```bash
adb shell am broadcast -a io.github.mbanucu.a11yprobe.COMMAND --es dump tree
adb shell cat /sdcard/Android/data/io.github.mbanucu.a11yprobe/files/tree.txt

# The version the installed app reports, for a harness that pins it.
adb shell am broadcast -a io.github.mbanucu.a11yprobe.COMMAND --es version true
adb shell cat /sdcard/Android/data/io.github.mbanucu.a11yprobe/files/version.txt
bash probe.sh version          # exits 1 when installed and expected differ
```

`probe.sh disable` restores `enabled_accessibility_services` (and
`accessibility_enabled`) to the exact value it found, including `none` or an
unset (`null`) setting. The saved value is kept on disk, so `bash probe.sh
restore` repairs a run that was killed before its cleanup.

The one-release compatibility names are still there: the new APK accepts
`io.github.mbanucu.samples.a11yprobe.COMMAND`, and
`out/a11y-probe-1.0.0-legacy.apk` (also attached to the release) keeps the old
`io.github.mbanucu.samples.a11yprobe` app id and `.ProbeService` component for a
phone that still has a harness pinned to it. Use `bash probe.sh --legacy install`
and `bash probe.sh --legacy enable` to drive that APK.

> **Security boundary.** An accessibility service can read every window on the
> phone and perform actions on its nodes. The probe is a test tool, not a screen
> reader to leave on: use a test device, expect it to write only under its own
> external files directory
> (`/sdcard/Android/data/io.github.mbanucu.a11yprobe/files`), and disable it when
> the run is over. `probe.sh enable` adds the probe to the list rather than
> replacing a screen reader the owner already uses, and `probe.sh disable` puts
> the list back. The `content call` provider is exported with no permission, the
> same boundary as the broadcast receiver: while the accessibility service is
> enabled, any app on the device can call it. Uninstall the probe when it is not
> needed.

## Building from source

`bash terminal/test.sh` runs the JVM suites with nothing but a `javac` — no SDK,
no Gradle, no device. `bash a11y-probe/test.sh` runs the probe's protocol tests
the same way: the selectors, the assertions, the JSON dump, the batch grammar and
the reply codes. `bash a11y-probe/probe-test.sh` is the device-only half: it
drives every action against the probe's own fixture screen.

`bash samples/build.sh all` builds both demo apps with the SDK's tools and no
Gradle (the steps are the pinned `third_party/termux-apkbuild`; see
[docs/termux-build.md](docs/termux-build.md)), and `bash samples/e2e.sh` drives
them on a connected device. The first
sample build needs the network once: the screen stream and its control surface,
and the sample's Termux intent contract, are dependencies taken from Maven
Central (`io.github.mbanucu:screenstream` and
`io.github.mbanucu:android-control-surface`, pinned by `SCREENSTREAM_VERSION`;
`io.github.mbanucu:termux-run-command` and its `termux-result` dependency,
pinned by `TERMUX_CMD_VERSION`/`TERMUX_RESULT_VERSION` and by
`gradle/libs.versions.toml`) and cached under `samples/out/m2`, not a directory
in this repository.

The Gradle build needs JDK 17 or newer and an Android SDK; CI runs it on Temurin
21, and the published AAR still targets Java 17. On Termux, one
command resolves `$HOME/android-sdk`, points AGP at Termux's bionic `aapt2` and
builds the AAR:

```bash
bash scripts/termux-build.sh
```

That runs `checkBuildEnv` first, so a missing SDK, platform or `aapt2` fails with
one actionable message instead of AGP's generic "SDK location not found". To set
the environment yourself:

```bash
export ANDROID_HOME=$HOME/android-sdk
./gradlew -Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2 assembleRelease
```

Or put `android.aapt2FromMavenOverride=$PREFIX/bin/aapt2` in
`~/.gradle/gradle.properties` once and drop the flag. A CI machine is x86_64 and
needs neither. `local.properties.example` is the template for a checkout that
finds the SDK neither way; the real `local.properties` is ignored by git.
Versions (AGP 9.5.2, Nmcp, the project version and SDK levels) live in
`gradle/libs.versions.toml`, and the wrapper pins Gradle 9.9.2 and its
distribution SHA-256.

`assembleRelease` writes the unsigned AAR to `build/outputs/aar/`;
`nmcpZipAggregation` writes the release bundle (with `.asc` signatures when
`SIGNING_KEY` is set, so a local build needs no secrets). The full Termux
environment, cache measurements and publishing smoke test are in
[`docs/termux-build.md`](docs/termux-build.md).

The terminal view has no release, so the samples still compile its sources
directly, which also works on an aarch64 host where Gradle's `aapt2` has no build:

```kotlin
android {
    sourceSets.main.java.srcDirs += "$rootDir/terminal/src/main/java"
}
```

## Emulator coverage

`.github/workflows/emulator-e2e.yml` runs the recording `samples/e2e.sh` on
every push to `main` and on `workflow_dispatch`, inside a fresh API 35
`google_apis` x86_64 AVD. The AVD's config sets `hw.lcd.width=1080`,
`hw.lcd.height=2400` and `hw.lcd.density=480` before the emulator starts: that
is the phone's 360×800 dp layout at 0.75 scale, and the script verifies it
instead of resizing at test time. The native `1440x3200` at `640` dpi profile is
what the self-hosted exact-device job uses; the AVD's software AVC encoder
refuses to configure at 1440x3200, so a run on it could not record. Every run
logs the device's `wm size`, its `wm density` and the grid the suite measured.
The grid is recorded, not asserted: after the resize it is `80x28`, the phone's
number (the dp width is the same), while the rows before the resize depend on
whether the IME's layout has arrived yet (`80x47` when it has, `80x81` when it
has not; the phone's run was `80x45 -> 80x28`). `samples/e2e.sh` has no dpi
assertion of its own, on purpose: it runs on the phone too, and a density
belongs to the device the AVD emulates, not to the suite.
[ci/emulator-e2e.sh](ci/emulator-e2e.sh) fails on a missing emulator, missing
KVM, a non-x86_64 runtime, a different display profile, a missing Termux and an
exit 77 from the suite; a skip is never green. It installs the pinned
debuggable Termux universal APK, writes
`allow-external-apps=true` through `run-as`, installs `python3` and `curses`
into Termux (a fresh bootstrap has neither and every `tui-*`/`tty-*` check runs
its program with `python3`), builds `libnative_terminal.so` for `arm64-v8a` and
`x86_64`, installs the app and the probe, checks that the x86_64 library loads,
and launches the app once the way a suite check does (`pm clear` included) to
require its `evidence.txt` before the suite starts.

Before the suite, the same job runs `samples/perf.sh` with a 300 s host bound and
prints the result as one `perf-json:` line; the `out/emulator/` artifact carries
`perf.json` and `perf.jsonl`. The measurement runs before the accessibility
probe is enabled, so the probe's tree walks do not add clock time to the frames;
the suite itself still runs with the probe on. Timing is printed, not asserted:
a miss is recorded, and `--check` is the explicit opt-in that makes it exit 4.

This job is **API 35 x86_64 compatibility coverage, not a Blackview XPLORE 2**.
It cannot reproduce the Dimensity 8300, DokeOS 4.2, the MediaTek encoder, the
camera, Wi-Fi 6E, NFC, IR or 120 Hz. A pull request that touches the terminal,
the samples, the harness or the workflow runs it before the merge; the job is not
a required check, so its flakiness cannot block a merge, and every push to `main`
still runs it as the post-merge proof. The release gate remains the
self-hosted `android-device` job on the exact phone (arm64, real Termux), where
arm64 and the device suite stay verified. The x86_64 library uses the same
`forkpty` path, not a stub, so a green run is about the same code.

The targets come from `NATIVE_ABIS`, which defaults to `arm64-v8a` (the phone)
and is opt-in for more than one (`NATIVE_ABIS='arm64-v8a x86_64'`, or
`NATIVE_ABIS=x86_64` for the emulator alone). A single ABI is still the tool's
`--jni` path, so the arm64 APK is built the way it always was. To run the
wrapper by hand against an attached emulator:

```bash
bash ci/emulator-e2e.sh --preflight   # the fail-closed device checks only
bash ci/emulator-e2e.sh               # Termux, both APKs, then samples/e2e.sh
```

The emulator run is recorded like the phone run: the embedded screenstream
capture writes the MP4, its frame sidecar, the UI recording and `run.json` into
`out/emulator/run`, which the workflow uploads. `--no-record` remains the
explicit fast path when the recording itself is not wanted.

### Exact-device run

The phone lane is the release gate: a real XPLORE 2, arm64, Termux and the
DokeOS build that esbuild cannot reproduce. It is two calls, not a checklist:

```bash
bash ci/device.sh                      # preflight, suite, restore
bash ci/device.sh --serial 192.168.77.232:5555
bash ci/device.sh -- --only tui-echo   # suite arguments after --
```

`ci/device.sh` runs `phone-prepare --json --stay-on` first and **stops** on any
non-zero exit from it, so the suite never starts on a locked or ambiguous
phone:

| `phone-prepare` exit | meaning | wrapper |
|---|---|---|
| 0 | prepared | the suite runs |
| 1 | still locked after the attempts | exit 1, no suite |
| 2 | usage / unreadable stay-on record | exit 2, no suite |
| 3 | no single phone to work on | **exit 3 (skip, never green)** |
| 4 | lockout | exit 4, no suite |
| 5 | no usable PIN source | exit 5, no suite |

The wrapper exports the serial `phone-prepare` chose as `ANDROID_SERIAL` (pass
`--serial` when two transports of the same phone are attached), runs the
recording `bash samples/e2e.sh`, and restores the previous
`stay_on_while_plugged_in` on the way out, including after a failed suite or
`Ctrl-C`. The PIN is never named here or on any command line: `phone-prepare`
reads `$PHONE_SECRETS`, whose readable copy is linked at
`~/.config/phone-tools/phone-socks-secrets`.

### Unlocking the screen

`ci/device.sh` unlocks the phone itself. To unlock it for a manual run or a
screenshot, use `phone-unlock`, which wakes the screen and enters the PIN:

```bash
set -a; . ~/.config/phone-tools/phone-socks-secrets; set +a
phone-unlock
```

`phone-unlock` reads `PHONE_PIN` or `/etc/nixos/phone-socks-secrets`; the
`source` above supplies the readable copy this checkout links. While working by
hand, `adb shell svc power stayon true` keeps the screen from sleeping, and
`adb shell svc power stayon false` restores the setting afterwards.

Install the toolkit with `pip install phone-tools` (or `nix run
github:MBanucu/phone-tools`); it is not vendored in this repository.

## Use

```java
TerminalView terminal = new TerminalView(context);
terminal.setListener(line -> sendToTheProgram(line + "\r"));   // a submitted line
terminal.setSizeListener((cols, rows) -> resizeThePty(cols, rows));
terminal.feed(chunkFromThePty);        // often; a partial escape is buffered
terminal.setRawInput(text -> writeToTheProgram(text));  // keys, mouse, paste
terminal.paste(textFromTheClipboard);  // wrapped when the program asks for it
terminal.pasteFromClipboard();         // text, or an image's file path
terminal.copySelection();              // exactly the selected cells

// The keys a phone keyboard lacks. Labels are the host's strings, so each
// language keeps its own; the listener is the same write path as raw input.
TerminalKeyStrip keys = new TerminalKeyStrip(context);
keys.setListener(bytes -> writeToTheProgram(bytes));
keys.addKey("ESC", "\u001b");
keys.addKey("TAB", "\t");
keys.addKey("↑", "\u001b[A");
keys.addAction("PASTE", "Paste text or an image path", terminal::pasteFromClipboard);
keys.addAction("⌨", "Show the keyboard", this::showKeyboard);

// Or the default two rows, with Ctrl/Alt armed for exactly the next key.
TerminalExtraKeys extra = new TerminalExtraKeys(context);
extra.setListener(bytes -> writeToTheProgram(bytes));
extra.setPasteAction(null, terminal::pasteFromClipboard);
extra.setCopyAction(null, () -> copyText(terminal.screenText()));
extra.setKeyboardAction(null, this::toggleKeyboard);
terminal.setRawInput(text -> writeToTheProgram(extra.applyModifiers(text)));

// Or the two as one view, the page both sample apps show.
TerminalWithExtraKeys pane = new TerminalWithExtraKeys(context);
TerminalView terminal = pane.getTerminal();
pane.getKeys().setListener(bytes -> writeToTheProgram(bytes));
addView(pane, weightedMatchParent);
```

`TerminalKeyStrip` is a `HorizontalScrollView`, so a narrow phone shows the
first keys and scrolls to the rest; add the keys used most first. It takes no
focus on a key press, so the IME stays open. The host adds it below its
`TerminalView` like any other view.

`TerminalExtraKeys` is the ready-made alternative: two rows of eight equal-width
keys - ESC, /, paste, HOME, up, END, PGUP and copy; then Tab, CTRL, ALT, left,
down, right, PGDN and the keyboard toggle. Ctrl and Alt fill with the accent
colour while armed and apply to exactly the next key, whether it comes from the
grid or the keyboard, which is why typed input goes through `applyModifiers`.
Paste, copy and the keyboard toggle are host actions; a key left without an
action does nothing.

`TerminalWithExtraKeys` is the terminal and that grid as one view, which is how
the sample and Freebuff show them: the grid attached to the bottom, both edge to
edge, and the grid's panel colour behind the terminal's last strip. Use it
instead of stacking the two views yourself; `getTerminal()` and `getKeys()`
return the parts for the host's hooks, and a page that does not want the grid
hides it. Window insets stay the host's: the view does not decide whether the
keyboard may shrink the terminal.

`feed` takes whole chunks and does not care where they split: an escape sequence
cut in half is held until it is complete. `screenText()` returns the primary
screen's history above the visible grid; on the alternate screen it returns only
that screen, because a full-screen program owns the display.

A row the terminal wrapped itself is marked as continuing on the next row, and
`text()`/`screenText()` join the two instead of inserting a newline the program
never wrote; the flag follows the row into history and survives a resize.

Dragging the view scrolls back through the primary screen's history, and a fling
carries on at finger speed. While scrolled back, output that pushes rows into
history keeps the row being read in place rather than sliding it away; a view at
the bottom follows new output, and typing returns it to the bottom. A drag that
starts in the view is the view's even when it is inside a scrolling parent: it
asks the parent to stop intercepting until the gesture ends, so a `ScrollView`
cannot take the drag and leave the history unreachable.

A long press selects the word under the finger, or the line when the press lands
on a blank cell. Two blue handles appear at the ends of the range, distinct from
the caret's block; dragging one extends the selection across rows, and past the
edge of the view into history. `selectedText()` is exactly `Selection.text()`:
hard line breaks are kept and a row the terminal wrapped is joined to its
continuation. `copySelection()` puts that text on the clipboard and returns
false when there is no selection; `clearSelection()` drops it. The selection
names absolute buffer rows, so scrolling does not move it, a resize clamps it to
the new grid, and a full scrollback clamps it when the row it named is dropped.

Selection copy is separate from the whole-screen copy the host app already has:
that action still reads `screenText()`, which includes history and the line being
typed, and is unaffected by a selection. There is no link handling in either
path.

The selection is not touch-only. The view's accessibility node publishes custom
actions for "Select word at cursor" and "Select cursor row", "Move selection
start" and "Move selection end" in all four directions, "Copy selection" and
"Clear selection"; each non-blank row node offers "Select this row" as well. The
host node's content description becomes the selected range's text and extent
while a range exists, so a service can say what is selected before the reader
acts on it. These are the same `Selection` methods the finger path uses, not a
second range type.

On the alternate screen the caret is the view's to draw: a block at the grid's
cursor, hidden while the program says DEC mode 25 is off, and blinking when it
asks for a blinking style (`DECSCUSR 1` or DEC mode 12). A full-screen program
positions the caret and leaves drawing it to the terminal, so without that a TUI
has no visible caret at all.

### Touch, the mouse and paste

Touch follows the program. With mouse reporting on (DEC modes 1000/1002/1003) one
finger is the left button: a tap sends a press and a release, and a drag sends a
press, the motion 1002/1003 asked for, and a release. A second finger turns the
gesture into wheel ticks, one row per tick, so a TUI can still be scrolled;
fingers moving down are wheel up, the direction the content moves. A real wheel
or trackpad sends the same wheel buttons. The press waits until the gesture is
known to be a click or drag, so starting a two-finger scroll does not leave a
click behind.

With reporting off, one finger drags the primary screen's history, a fling
carries on at finger speed, and a tap focuses the prompt: the same path as before
mouse support, and no bytes are sent to the program. A press that stays still
becomes the selection long press instead; moving before the timeout is still a
scroll, so drag and fling coexist with it. A press on a handle drags the range;
elsewhere a drag scrolls with the range still on its cells, and a tap clears it.
Mouse reporting is also ignored when no raw-input listener is attached, so a
view with no transport still scrolls. Reports use SGR (1006), urxvt (1015), or
xterm's three-byte default when
a program enables tracking without either encoding; the wheel is a press with
the button codes 64-67 and has no release.

`paste(text)` sends the text to a program on the alternate screen, wrapped in
`ESC[200~` / `ESC[201~` when it enabled bracketed-paste mode (2004) and unchanged
when it did not; an end marker that came in with the text is removed so a paste
cannot close its own bracket. On the primary screen the text joins the prompt
line, because the view owns that line and submits it later. The prompt node's
`ACTION_PASTE` and the IME's paste action read the clipboard through the same
method.

`pasteFromClipboard()` handles images too. A terminal program cannot read
Android's clipboard, so an image clip is saved as a file and its absolute path is
pasted; Freebuff, opencode and most CLI tools attach an image when a single-line
path to an existing image file arrives. The default store writes under the app's
cache, which is enough when the program shares the app's files; a host whose
program runs in another app sets an `ImageStore` that returns a path that
process can open. The native-terminal sample publishes the image to
`Download/native-terminal/` through MediaStore, so its Termux session can read
it without a storage permission. An image tapped in the keyboard's own clipboard
panel arrives through `InputConnection.commitContent` and takes the same path;
the editor advertises the image types it accepts so the keyboard offers it. PNG,
JPEG, GIF, WebP, BMP, HEIC and HEIF are recognised; an unsupported type is pasted
as text rather than saved under a misleading extension.

`setDirectInput(true)` turns the local prompt line off for an interactive shell.
Typed text, IME composing-text deltas, backspace, Enter and paste go to the
program as they arrive, so its own echo is the prompt and characters appear at
its cursor the way a normal terminal draws them. The reserved bottom row is
reclaimed, and the accessibility prompt node stays: `ACTION_SET_TEXT` sends its
line and trailing newline through the same raw-input path. `isDirectInput()`
reports the mode; it is off by default, so a host that wants the editable prompt
line keeps it.

### Read-only log panes

A view that only shows output can skip the editor half entirely. `setReadOnly(true)`
removes the `InputConnection`, the caret and the prompt, so no keyboard can open;
touch scrolling, a fling, long-press selection, the handles and copy keep working.
`appendLine` is the method a log calls, and `append` takes text that may already
hold several lines:

```java
TerminalView log = new TerminalView(context);
log.setReadOnly(true);
log.setTextSizeSp(13f);               // page-sized text; 9sp is the live default
log.setHistoryLimit(5000);            // rows kept above the grid
log.appendLine("12:00:01 started");   // bare \n is normalised, not staircased
log.append("12:00:02 ready\n");       // ANSI colour is parsed as feed() parses it
log.clear();
```

A read-only pane has no prompt, so its grid uses the full height instead of
holding a row back for the line being typed. `fitContentHeight(maxHeightPx)`
shrinks the pane to the rows its content uses, at least the grid's four, capped
at the caller's maximum; it returns whether the height changed, and the caller
should feed its text again after the next layout because a shrink moves the rows
that no longer fit into history.

`setTextSizeSp(float)` changes the type size and lays the grid out again. The
default is 9sp, which keeps the 80-column minimum that a live terminal's pty
expects; an explicit size is used as given, so a read-only pane can match the
12–13sp around it and wrap at the narrower column count. The view re-feeds a
read-only pane's text at the new width, so a row that used to extend past the
last column wraps instead of disappearing, and `fitContentHeight` then fits the
result with the new cell height. Set the size before feeding a log when its SGR
colours matter: the re-feed carries the text, not per-cell attributes.

New output follows the bottom by default. A touch scroll pauses following so the
row being read stays put, and `scrollToBottom()` (or `setFollowOutput(true)`)
returns to the live end and resumes; `isFollowingOutput()` says which it is. The
view reuses the same `Viewport` offset as the editor, so there is no second scroll
position to keep in step. `appendLine` and `append` run through the same parser as
`feed`, which is why an escape sequence in a log colours its line instead of
appearing as text, and why a bare `\n` gets the carriage return a terminal needs.

In the accessibility tree a read-only pane has the row nodes and the selection
and copy actions but no editable prompt node; `ACTION_SET_TEXT` is refused rather
than applied. Read-only log panes first ship in **0.3.0**.

## What is here

| type | role |
|---|---|
| `TerminalView` | the view: grid, rendering, `AccessibilityNodeProvider`, `InputConnection`, announcements |
| `TerminalKeyStrip` | the extra-keys strip: layout, key shape and click wiring for the keys a phone keyboard lacks |
| `TerminalExtraKeys` | the default two-row key grid: the standard key set, Ctrl/Alt arming and host hooks for paste, copy and the keyboard |
| `TerminalWithExtraKeys` | the terminal and its grid as one page view: the arrangement, the panel colour behind the terminal's last strip, and access to both parts |
| `Screen` | the grid: the ECMA-48 subset a TUI uses — alternate screen, cursor addressing, erases, insert/delete, scroll regions, SGR colour and attributes. Package-private; not part of the API |
| `HistoryRow` | one row of primary-screen scrollback, with the colours and SGR attributes of its cells. Package-private |
| `AnsiPalette` | the 16-colour palette, the 256-colour cube and bold brightening. Package-private |
| `CellAttributes` | the per-cell SGR bits the view draws differently: underline, reverse, dim, italic, strikethrough, hidden. Package-private |
| `Width` | the display width of a character in cells: 2 for CJK/fullwidth, 1 otherwise. Package-private |
| `Viewport` | the window over the history and the live grid: scroll offset, clamping, follow-at-bottom. Package-private |
| `TerminalLog` | the read-only pane's model: append and line normalisation, history limit, follow-or-hold state. Package-private |
| `Selection` | an inclusive cell range over the primary buffer or alternate screen, its word/line start, its clamped ends, the text it copies with hard breaks kept and wrapped rows joined, and the spoken name of the range. Package-private |
| `KeyEncoder` | the bytes a hardware key sends, normal or application-cursor mode. Package-private |
| `MouseEncoder` | the bytes a mouse press, release, motion or wheel sends in tracking modes 1000/1002/1003 and encodings 1006/1015. Package-private |
| `PasteEncoder` | the bytes a paste sends, with the `ESC[200~` / `ESC[201~` bracket when mode 2004 is on. Package-private |
| `ReplySink` | the caller's write path for the answers a screen owes a querying program |
| `TerminalAccessibility` | the row and prompt nodes, the selection actions, their events, and the announcement timer. Package-private |

A program on the alternate screen receives hardware keys as terminal bytes:
arrows, Home/End, Page up/down, Insert/Delete, Esc, Tab, Backspace and F1-F12,
with DECCKM switching arrows and Home/End to the `ESC O` forms. Ctrl, Alt and
Shift modify a typed character or a cursor key: Alt+Left sends `ESC[1;3D`.
Bracketed-paste mode (2004), focus reporting (1004/2031) and mouse modes
1000/1002/1003 with 1006/1015 encodings are tracked. Paste is wrapped when 2004
is on, mouse reports follow the tracking mode, and focus events stay on the
raw-input path the view already used.

Queries are answered through a `ReplySink`: DA1/DA2, DSR and CPR, XTVERSION,
the kitty keyboard query and OSC 10/11 colours. Point it at the pty's write path;
with no sink the screen stays quiet.

## The accessibility contract

![A host terminal running nodes.py over a real uiautomator dump: five TextView rows with their bounds and text, then the EditText prompt node](docs/images/uiautomator-rows.png)

The rows and the prompt are real accessibility nodes, not pixels: this is the
same screen's dump, cut to the first five rows and the editable node.

- one virtual child per non-blank row, id fixed by row position, class
  `android.widget.TextView`, with text, bounds, accessibility-focus actions and
  a "Select this row" action that starts a selection on that row;
- the host node names a live selection in its content description and publishes
  `ACTION_COPY` plus the custom "Copy selection", "Clear selection", "Select word
  at cursor", "Select cursor row" and eight "Move selection start/end …" actions,
  so long press, handles and copy all work without a coordinate;
- one editable node (class `android.widget.EditText`, `isEditable`, `ACTION_SET_TEXT`,
  `ACTION_PASTE`, `ACTION_FOCUS`) that also accepts the IME's `InputConnection`;
  `ACTION_PASTE` reads the clipboard and sends it through `paste(text)`, so a
  program that enabled 2004 gets the wrapped form; a read-only view publishes no
  such node, and refuses `ACTION_SET_TEXT` if a stale one is asked, while its rows,
  selection actions and copy announcements are unchanged;
- `ACTION_SET_TEXT` text ending in a newline submits the line, because a service has
  no other way to press Enter on a view that is not an `EditText`;
- `TYPE_WINDOW_CONTENT_CHANGED` per feed, and `TYPE_ANNOUNCEMENT` coalesced to at most
  one per 400 ms of quiet, so a repainting TUI does not speak a syllable stream;
- every event is guarded by `AccessibilityManager.isEnabled()`. Without that check,
  `requestSendAccessibilityEvent` throws `IllegalStateException: Accessibility off`,
  which is a normal phone's state.

## Tests

`bash terminal/test.sh` compiles the grid, its history rows and colour tables,
and the viewport with `src/test`, then runs them on the JVM. It discovers the
sources and every `*Test.java` instead of naming them, and needs no device, no
Gradle, no Android SDK and no test framework — only a `javac`. Twenty-one suites
(680 checks) cover cursor addressing, erases, insert/delete, scroll regions,
scrollback, the read-only log pane's line normalisation and follow state,
selection and its copy payload, SGR colour and attributes, the caret, wide
characters, combining marks and emoji cells, key encoding, mouse encoding,
paste wrapping, input modes and query replies.

`TerminalView`, `TerminalAccessibility`, `TerminalKeyStrip`,
`TerminalExtraKeys` and `TerminalWithExtraKeys` import `android.*` and need
`android.jar`; the views are covered on a device by the sample suite.

The demo app under `samples/` and the probe module are built without Gradle:

```bash
bash a11y-probe/build.sh             # -> out/a11y-probe-1.0.0.apk and .sha256
bash a11y-probe/test.sh              # the probe's protocol tests, on the JVM
bash samples/build.sh all            # native-terminal, and the probe via its build.sh
bash samples/e2e.sh                  # the fast checks, APK already installed
bash samples/e2e.sh --opencode       # also drive opencode's TUI (slow)
```

`samples/native-terminal` opens a Termux `RUN_COMMAND` shell by default (or an
app-owned `forkpty` PTY with `--ez shell true`), typing straight into it with
`setDirectInput(true)` so the shell's echo is the prompt; [`a11y-probe/`](a11y-probe) is the
`AccessibilityService` the suite drives the apps with, and `samples/e2e.sh` lists
its checks with `--list`, runs one with `--only <name>`, and puts the
accessibility settings back afterwards.

## Performance

Feed-to-frame is measured from just before `TerminalView.feed(chunk)` on the UI
thread to the first `Choreographer` frame callback after it. `samples/perf.sh`
installs the `native-terminal` sample, runs `PerfActivity`, pulls
`samples/out/perf/perf.json` and prints a table. The two feed cases run 30
warm-up chunks and 120 measured chunks at 80x29 and 80x44; a chunk is four rows
of 79 columns with one SGR colour and a newline, so it scrolls the grid. The
scroll case feeds 3100 lines into a full 3000-row history, then flings once and
records the frame intervals.

The budget is p95 at most two display periods and max at most four, derived from
the device's own refresh rate. One period is the floor for new content, two is
the last delay that still reads as tied to the output, and four is visible as a
dropped frame. On a 60 Hz display that is 33.33 ms p95 and 66.67 ms max; on the
120 Hz phone it is 16.67 ms and 33.33 ms. `samples/perf.sh` reports a miss and
exits 0; `--check` makes a miss exit 4. CI prints the numbers and does not assert
them.

Baseline: emulator run
[46538748659](https://github.com/MBanucu/android-accessible-terminal/actions/runs/46538748659),
commit `e017c50`, on the hosted API 35 `google_apis` x86_64 AVD
(`sdk_gphone64_x86_64`, Android 15, 1080x2400 at 480 dpi, 360x800 dp, 60 Hz,
SwiftShader):

| case | samples | p50 | p95 | max |
|---|---:|---:|---:|---:|
| feed 80x29 | 120 | 22.70 ms | 37.45 ms | 48.30 ms |
| feed 80x44 | 120 | 25.31 ms | 40.39 ms | 55.43 ms |
| scroll 3000 rows (80x44) | 42 | 33.33 ms | 50.00 ms | 50.00 ms |

The AVD misses the 33.33 ms p95 budget on all three cases. That is the software
renderer and the 60 Hz emulated display, and it is recorded rather than
asserted.

Phone baseline: XPLORE 2 on the attached device, 2026-12-01, commit `8b5ca2e`,
arm64, Android 15 / API 35, 1440x3200 at 640 dpi, 60 Hz:

| case | samples | p50 | p95 | max |
|---|---:|---:|---:|---:|
| feed 80x29 | 120 | 16.19 ms | 16.26 ms | 16.28 ms |
| feed 80x44 | 120 | 16.25 ms | 16.28 ms | 16.33 ms |
| scroll 3000 rows (80x44) | 74 | 16.61 ms | 16.68 ms | 16.79 ms |

The phone meets the budget on all three cases at one display period (16.67 ms)
and does not drop a frame; the scroll case moved 172 rows over 74 intervals. At
120 Hz the budget is 16.67 ms p95 and 33.33 ms max: the feed cases would still
pass and the scroll p95 would be 0.01 ms over, which is measurement noise, not a
separate frame. Take the measurement on the attached phone with:

```bash
bash samples/perf.sh
```

The result is `samples/out/perf/perf.json`, one line per case in
`samples/out/perf/perf.jsonl`, and the same JSON in the `perf-json:` log line.
Any optimisation lands as a separate commit with before/after numbers.

`feed()` itself is not the cost: its p95 was 0.94 ms at 80x29 and 1.11 ms at
80x44 on the AVD and 0.40 ms and 0.25 ms on the phone, so the latency is the
frame's draw and the display. The AVD scroll run moved 177 rows and recorded 42
frame intervals (43 callbacks); the phone moved 172 rows over 74 intervals.

## What it is not

- **Not a VT emulator.** `SGR` colour is drawn — 16, 256 and truecolor, with
  `1` brightening a palette foreground — and so are underline, reverse, dim,
  italic, strikethrough and hidden. It keeps a primary-screen scrollback (the
  alternate screen is the program's own), a long-press word/line selection with
  drag handles that copies hard breaks and wrapped rows correctly, and mouse and
  paste input for a program that asks. A cell holds a base code point and its
  combining marks, so `e` + U+0301 is
  one cell and copies as the original two code points; a wide or emoji glyph
  takes the two cells the width table gives it and wraps whole at the right
  edge. ZWJ emoji sequences and variation selectors are not joined into one
  cluster yet. Enough to draw a TUI and read it; not enough to be someone's daily
  terminal without more work.
- **Not a transport.** An app-owned `forkpty` pty and Termux's `RUN_COMMAND`
  session are both in the sample, and both are the caller's business. The size
  callback is the whole contract between the view and the program.
- **Not verified against TalkBack**, only against an `AccessibilityService`
  probe, on one phone (Android 15, API 35) and, for API 35 x86_64 compatibility
  only, on the hosted emulator described above. Passes there are not a TalkBack
  pass and not a Blackview XPLORE 2 pass.
- **Not free of Android's process accounting.** A session started through
  `RUN_COMMAND` outlives `am force-stop`, and a Termux app is killed wholesale
  when it crosses 32 phantom processes. The design compensates on both sides;
  [docs/platform-limits.md](docs/platform-limits.md) records what was observed,
  what the code does about it, and which part only adb can change.

## Changelog

What changed in each release is in [`CHANGELOG.md`](CHANGELOG.md).

## License

GNU General Public License, version 3 or later. SPDX: `GPL-3.0-or-later`. The
full text is in [`LICENSE`](LICENSE).

This is a copyleft license: an app that links the library must itself be
distributed under GPL-3.0-or-later (or a compatible license). The repository this
was extracted from, [opencode-termux-setup](https://github.com/MBanucu/opencode-termux-setup),
is GPL-3.0 as well.

The license has been GPL-3.0-or-later since the extraction. The POM of the 0.1.0
JitPack artifact declared Apache-2.0 instead; that metadata was wrong, and 0.2.0
is the first release whose POM matches the license. The bundled DejaVu Sans Mono
font keeps its own
[DejaVu fonts license](https://dejavu-fonts.github.io/License.html).
