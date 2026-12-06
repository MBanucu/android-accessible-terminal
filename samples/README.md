# Sample apps

The native-terminal app, and the accessibility probe the checks drive it with.
The probe is a first-class module now — [`../a11y-probe`](../a11y-probe) — with
its own version and release artifact; this directory keeps the sample app and the
suite. The sample app is deliberately not a Gradle module: on the device this
repository was extracted on, Gradle's `aapt2` has no aarch64 build, and a sample
should be a directory of files you can read. `build.sh` does what Gradle would do
— `aapt2 link`, `javac`, `d8`, zip in the dex and the native library,
`zipalign`, `apksigner` — and needs only an Android SDK.

```bash
bash samples/build.sh all            # native-terminal and the probe
bash samples/build.sh native-terminal
bash samples/build.sh a11y-probe     # compatibility: runs ../a11y-probe/build.sh
bash a11y-probe/build.sh             # -> out/a11y-probe-<version>.apk
```

A sample with `jni/*.c` is built for `arm64-v8a` by default, which is the phone.
`NATIVE_ABIS` adds targets; the hosted emulator needs `x86_64` in the same APK:

```bash
NATIVE_ABIS=x86_64 bash samples/build.sh native-terminal
NATIVE_ABIS='arm64-v8a x86_64' bash samples/build.sh all
```

One ABI stays the pinned tool's `--jni` path. Two or more are compiled by the
NDK clang (`$ANDROID_NDK/toolchains/llvm/prebuilt/*/bin/clang`, or `CC`) and
packaged by the tool's link/compile/dex/package/sign commands into one APK with
`lib/<abi>/`. The x86_64 build is for API 35 compatibility checks in
[`ci/emulator-e2e.sh`](../ci/emulator-e2e.sh); it is not the phone and not the
release gate.

Conventions the script relies on, so no build file is needed:

| path | meaning |
|---|---|
| `AndroidManifest.xml` | the manifest |
| `res/` | resources, if any |
| `src/` | Java sources |
| `assets/` | assets |
| `jni/*.c` | native sources, built into `lib<app dir with _>.so` (so `native-terminal` produces `libnative_terminal.so`) |

`build.sh` compiles `../terminal/src/main/java` into any sample that imports
`io.github.mbanucu.terminal`, which is the same source a Gradle library module
would hold.

## native-terminal — an app-owned PTY, and a screen reader can use it

*Proves: `forkpty()` works from an app (no Termux, no root), the app can resize
its own pty with `ioctl(TIOCSWINSZ)`, and a `View` with an
`AccessibilityNodeProvider` gives a screen reader rows to read and text to type.*

`jni/pty.c` is the whole PTY: `forkpty`, `execvp`, `read`, `write`,
`ioctl(TIOCSWINSZ)`, `waitpid` — about 180 lines, linked only against libc.
`TerminalView` draws lines and publishes them as virtual nodes (one per visible
line, plus an editable prompt node) and accepts `ACTION_SET_TEXT` as well as IME
text and raw key events.

With `--ez shell true` it asks the shell what it is connected to, then resizes
the pty from Java two seconds later. (A plain launch is a Termux session, below.) `files/evidence.txt` in the app's external directory
holds the transcript:

```
### pty:master-fd:136 pid:30653
/dev/pts/4
stdin-is-tty
stdout-is-tty
size-now=24 80
### resize:40x12 from app
### resize:result:0 cols:40 rows:12
SIGWINCH-arrived
size-after=12 40
```

`resize:result:0` is the `ioctl` returning success; `SIGWINCH-arrived` and
`size-after=12 40` are the kernel telling the foreground program.

`probe` (recorded on every launch) asks whether this app can run programs it
does not own — the question behind "start Termux's shell in my own pty":

```
exec:/data/data/com.termux/files/usr/bin/bash access=ENOENT(2) stat=ENOENT(2) exec=ENOENT(2)
exec:/system/bin/sh                     access=ok(0) stat=ok(0) exec=ok(0)
exec:/data/user/0/.../files/sh-copy     access=ok(0) stat=ok(0) exec=EACCES(13)
```

Termux's directory is 0700 and belongs to another uid, so the path does not even
resolve; and a binary copied into this app's own `files/` cannot be executed on a
target SDK of 29 or later, which is why Termux still ships with 28. An app-owned
pty can run system binaries, not Termux.

### The main screen: a real Termux session, drawn by the same view

The app cannot start Termux's shell, so it asks Termux for a session and hands it
a loopback socket for stdin and stdout. A plain launch opens one: the screen is
an interactive `bash` in Termux, with no demo output typed into it. Below the
terminal is a two-row grid of the keys a phone keyboard lacks — Esc, Tab,
arrows, Home/End, PgUp/PgDn, Ctrl, Alt, paste, copy and the keyboard toggle —
each column aligned between the rows. Typing is forwarded to the shell as it
arrives, so the shell's own echo at its cursor is what you see; there is no
separate prompt row and no status header above the grid. Ctrl and Alt arm for the
next key whether it comes from the strip or from the keyboard, so Ctrl then `c`
sends the interrupt a normal terminal does.

```bash
adb shell pm grant io.github.mbanucu.samples.nativeterminal \
    com.termux.permission.RUN_COMMAND      # after install or pm clear: clearing revokes it
adb shell am start -n io.github.mbanucu.samples.nativeterminal/.MainActivity
```

`--ez termux true` runs the scripted session check instead: it types `tty` and
`stty size`, prints `TERMUX-SESSION-OK` and `TICK-1..3`, and takes snapshots.
`--ez shell true` keeps the app-owned `/system/bin/sh` pty the pty and resize
checks measure. Without Termux, or without the `RUN_COMMAND` grant, the default
page falls back to that pty so the app still starts.

The intent is built through the published
[`termux-run-command`](https://github.com/MBanucu/termux-adb-bridge) library
(`io.github.mbanucu:termux-run-command` and its `termux-result` dependency,
pinned in the version catalog). `samples/build.sh` fetches both from Maven
Central, checks their published `.sha1`, and dexes them into the APK. The AAR
declares `minSdk 21`, below the sample's 24, so consuming it does not raise the
sample's floor. The sample keeps what is its own: the wrapper, the loopback and
control ports, and the background-versus-foreground choice.

The session answers what it is — `/dev/pts/4`, `session-stdin-is-tty`,
`session-stdout-is-tty`, `size=24 80` — then prints `TERMUX-SESSION-OK` and
`TICK-1..3` on a timer with nobody typing, and all of it appears as rows the
probe can read.

Two things bite: `script`'s pty starts at `0x0`, so a size has to be set from
inside it, and a service acts on the *focused* window — Termux's own toolbar field
is the first editable in a naive tree, so the probe needs `--es pkg`.

### Resizing

The view's grid is the source of truth. A window change — the keyboard opening, a
rotation, `wm size` — resizes the grid, and the app then tells whoever owns the
pty: `ioctl(TIOCSWINSZ)` for its own `forkpty` pty, a `cols rows` line on the
control port (and `stty -F` inside Termux) for a session. Measured: a grid going
62x68 → 33x22 makes the program answer `size-now=22 33` in both modes.

The activity sets `configChanges` so a window change reaches `onSizeChanged`
instead of recreating the activity and dropping the session, and `adjustResize` so
the keyboard shrinks the window rather than panning it.

### opencode mode: the TUI, drawn by the same view

opencode paints with cursor addressing on the alternate screen, so the view draws
a `Screen` grid instead of splitting output on newlines. `--ez opencode true`
starts opencode in the Termux session:

```bash
adb shell am start -n io.github.mbanucu.samples.nativeterminal/.MainActivity \
    --ez opencode true
```

At 80x24 — above the 60-column floor opencode drops its footer below — the view
shows the logo, the composer border and `2.3.2`, and the probe reads the same
lines as row nodes. The caret in the composer is drawn where opencode puts it,
because the view follows DEC mode 25.

The suite no longer drives this mode — opencode's composer is not a shell prompt,
and the scripts below check the same bytes it sends without needing opencode
installed. Manually, keys do reach it: once a program owns the alternate screen
the view hands committed text and key events to the pty as they arrive. The
session ends with the app: force-stopping closes the socket, the wrapper hangs
up the pty, and the program inside it exits. opencode still keeps a session
record (`opencode session list`).

### The scripted modes

Each takes an extra on the launch intent:

| extra | what it feeds |
|---|---|
| `--ez cursor true` | `CUP`, `CUU`/`CUF`, `VPA`/`CHA`, `CSI s`/`CSI u` and the alternate screen, one step at a time, recording `cursor=row,col` in `files/evidence.txt` |
| `--ez colors true` | `\e[31m`, `\e[32m`, `\e[1;34m` and `\e[38;5;208m`; the probe also counts red, green and blue pixels on the device, because rows alone pass even in default grey |
| `--ez tui true` | a curses box, menu and status line, driven with `n`, `p`, `t`, `q`; also a blinking block caret the suite samples in two frames |
| `--ez echo true` | an input box and the last three submitted lines above it, one character at a time from the service |
| `--ez background true` | a blue box (SGR 44) with a yellow one (SGR 43) below it, checked by counting pixels |
| `--ez symbols true` | the seven non-ASCII glyphs opencode draws, with truecolor fills |
| `--ez modes true` | the modes and queries opencode sends, then one sentinel row |
| `--ez ptyFlags true` | `ttyname`, `isatty` on all three descriptors, the line discipline's flags and `TIOCGWINSZ` |
| `--ez ptyRaw true` | `tty.setraw`, the flags it cleared, then one byte read without Enter |
| `--ez tabs true` | `A\tB` and `ab\tcd`, so a dropped `HT` shows up as a wrong column |
| `--ez scroll true` | rows 2–3 as a `DECSTBM` region, scrolled once; rows 1 and 4 stay put |
| `--ez edit true` | `IL`, `DL`, `ICH` and `DCH`, with all four results on screen together |
| `--ez graphemes true` | `e` + U+0301 and U+1F600 at fixed columns, so each cluster's cell width shows in the row text |
| `--ez selection true` | forty history rows and two known `COPY-*` lines, for the long-press, handle-drag, copy, fling and resize check; the exported `SELECTION` broadcast reports or copies the selection |
| `--ez log true` | a read-only pane that keeps appending `LOG-nnnnnn tick status=ok` lines, for the check that it never opens an IME, keeps a scrolled reader in place and copies a line; `--ef logTextSp 13` applies `TerminalView.setTextSizeSp` (the default stays 9sp), `--ez logWide true` adds a 71-cell line for the wrap check, and the exported `LOG` broadcast pauses, appends, clears, returns to the bottom, fits the content or reports the pane's state; add `--ez parentScroll true` to put it in a `ScrollView` with filler below, for the parent-drag check |
| `--ez typing true` | every line it reads, numbered and measured, for the fast-typing check |
| `--ez tuiTyping true` | a curses form that logs each submitted line with its length and counts every key it consumed |
| `--ez tuiTypingLoad true` | the same form, repainting ten times a second, for typing that overlaps output |

### The feed-to-frame benchmark

`PerfActivity` measures what a burst of output costs the view, and is the
measurement behind the budget in the [module README](../README.md#performance).

```bash
bash samples/perf.sh                  # build/install if needed, measure, print the table
bash samples/perf.sh --apk PATH       # use an APK built elsewhere
bash samples/perf.sh --serial SERIAL  # choose a device when more than one is attached
bash samples/perf.sh --check          # exit 4 when a case misses the budget
```

The script installs `samples/out/native-terminal.apk`, clears the app, starts
`io.github.mbanucu.samples.nativeterminal/.PerfActivity`, waits for the result,
pulls `perf.json` and `perf.jsonl` into `samples/out/perf/`, and prints one row
per case. It is safe to rerun: it reinstalls the APK, deletes the old result and
force-stops the activity at the end. No device is exit 3; a completed
measurement is exit 0 even when it misses the budget, and `--check` turns a miss
into exit 4.

The activity measures from just before `TerminalView.feed(chunk)` on the UI
thread to the first `Choreographer` frame callback after it. Each feed case runs
30 warm-up chunks and 120 measured chunks; a chunk is four rows of 79 columns
with one SGR colour and a newline, so every chunk scrolls the grid. The scroll
case feeds 3100 lines into the 3000-row history (the oldest 100 rows are
dropped), waits two frames, then dispatches a synthetic downward drag from 15%
to 75% of the view height over 80 ms and releases it; it records the frame
intervals until 90 frames or 8 stable frames after the first 20. The JSON carries
p50, p95, max and mean for each case, the grid, the sample count and the device's
refresh rate; `feedMs` separately shows the time spent inside `feed()`.

The budget is p95 at most two display periods and max at most four, computed
from the measuring device's own refresh rate: one period is the floor for new
content, two is the last delay that still reads as tied to the output, and four
is visible as a dropped frame. On a 60 Hz display that is 33.33 ms p95 and
66.67 ms max; on a 120 Hz phone it is 16.67 ms and 33.33 ms. The script records
a miss, it does not fail the run; CI prints the same JSON line and never asserts
the timings.

The committed baseline is the hosted emulator in the main README. The XPLORE 2
(Android 15 / API 35, 120 Hz) numbers are taken on the phone with
`bash samples/perf.sh` and are still pending.

## a11y-probe — the service the suite acts with

The probe lives in [`../a11y-probe`](../a11y-probe) now, as package
`io.github.mbanucu.a11yprobe` with version `1.0.0` in its manifest. It is
published on its own: the release workflow attaches `a11y-probe-<version>.apk`
and its `.sha256`, and [`../probe.sh`](../probe.sh) installs, enables and
disables it. `samples/e2e.sh` uses the versioned APK from `out/`.

`ProbeService` is an `AccessibilityService` that dumps the tree of a target
package and performs actions on its nodes. `ProbeCommand` reads a command file
and writes the answer; `MainActivity` is only the settings screen to enable the
service by hand. Every check in `e2e.sh` — `ACTION_SET_TEXT`, a focus, a scroll,
a node dump — goes through this app, so nothing taps a coordinate or types with
`input text`.

The old `io.github.mbanucu.samples.a11yprobe` app id is kept for one release:
`out/a11y-probe-<version>-legacy.apk` is the same code under that package, with
its old `.ProbeService` component, and the new APK still accepts the old
`.COMMAND` action. The transition is documented in the
[main README](../README.md#the-accessibility-probe).

It also takes the screenshots the pixel checks assert on (`PixelWatch`): the
service declares `canTakeScreenshot`, and a `--es pixels` command starts a watch
that answers in its own file. The platform allows one screenshot every 333 ms,
so a watch paces itself just above that, drops every frame that changed nothing,
and stops the moment a frame holds what was asked for. With the screen stream
running, a watch skips the screenshots and subscribes to the stream's changed
frames instead, which is every change rather than three a second; see below.

### The screen stream

The stream is not part of this app: it is its own repository,
[`screenstream`](https://github.com/MBanucu/screenstream), released to Maven
Central and taken from there. `a11y-probe/build.sh` fetches the published
`screenstream` and `android-control-surface` AARs — `SCREENSTREAM_VERSION` pins
both versions, their `classes.jar` files go on the classpath and to `d8`, and each
download is checked against the `.sha1` the repository serves. So a sample builds
against what a dependency would actually get, and a change to the library has to
be published before a sample can use it.
(The repository used to be checked in here as a submodule; once the build took the
artifact, that second copy was a pin that could disagree with the version being
compiled, so it is gone.) The library's `ScreenStreamActivity` asks the system for
the display once, and its
`ScreenStream` service serves it as a raw stream with no encoder and no container
in the way: RGBA_8888 frames straight from an `ImageReader`, numbered, timed on the
device, and sent only when the screen changes. Anything on the phone attaches to
`127.0.0.1:7100`; adb reaches the same port through a forward.

```bash
# Consent. The app-op is the quiet way and needs no screen reader:
adb shell appops set --uid io.github.mbanucu.a11yprobe PROJECT_MEDIA allow
adb shell am start -n io.github.mbanucu.a11yprobe/io.github.mbanucu.screenstream.ScreenStreamActivity
# Or let the probe accept the system dialog itself, as a screen reader would:
# with the probe enabled, start the same activity and it clicks "Start".

adb forward tcp:7100 tcp:7100                 # for anything on the other end
# The client is the library's own reference consumer, in its repository:
python3 ../screenstream/client/stream.py --seconds 5          # frames, their shape
python3 ../screenstream/client/stream.py --frames 3 --png samples/out/stream
```

A frame is a 36-byte big-endian header — `RAW1`, width, height, row stride,
format, frame number, timestamp in nanoseconds — then `stride * height` bytes of
RGBA. The timestamp is the compositor's presentation time on the device's elapsed
clock, the clock the recording's per-frame metadata uses, so a frame here and a
frame in the video are comparable without an offset; on this phone the frames
matched `screencap` pixel for pixel (4,608,000 of them, none different).

The stream is VFR in the same sense the recording is: the compositor offers
frames at the display's rate either way, and only frames whose pixels changed are
numbered and sent. A still screen sends nothing, a blinking caret sends two
frames, and the gaps between frame numbers are idle time rather than lost frames.
Motion is around ten frames a second here, with gaps from 50 to 170 ms.

It is raw, so it is big: 18.4 MB a frame at native resolution (1440x3200).
`--ei scale 2` hands the frames over at half size instead (720x1600, 4.6 MB),
composited at that size rather than downscaled afterwards. A consumer that falls
behind gets the newest frame and older ones are dropped — `frames_skipped` in
`files/screenstream.txt` counts them — and a consumer that stops reading is
disconnected after two seconds. That is the trade a raw stream makes: the screen
never waits for a slow reader, and memory stays in a pool of three frames.

An app in this process can attach without a socket: the pixel watch does. In a
recorded run it judges every changed frame instead of a screenshot every 333 ms,
and the frame number and time in its answer are the source's — the same numbers a
consumer on the socket sees, and the same device clock the recording's sidecar
uses. It also judges the screen it starts on, once, from a screenshot: a stream
says what changed, and a check that begins while the app is already drawn (a caret
that does not blink) would otherwise have nothing to look at. That first frame
carries the number of the last frame the source sent, which is still what the
display shows. A tap holds the same frame as the sockets (the buffer goes back to
the pool when the last holder lets go), so a watch and a consumer can read at
once; `taps` in `files/screenstream.txt` counts them.

The suite owns the one capture: it sets the `PROJECT_MEDIA` app-op, starts
`ScreenStreamActivity`, and then records the MP4 and the UI stream through the
embedded control provider. A refusal to start is a failed run, not a quiet fall
back to another recorder. `--no-record` is the explicit opt-in to skip the whole
path and let the pixel checks use screenshots again.

## The end-to-end suite

```bash
bash samples/e2e.sh                  # every check; APKs already installed
bash samples/e2e.sh --list           # the check names
bash samples/e2e.sh --only tui-echo  # one check
bash samples/e2e.sh --quiet          # failures and the summary only
bash samples/e2e.sh --no-record      # no recording: the fast path
bash samples/e2e.sh --restore        # put back what a dead run left changed
```

The suite enables the probe service for the run and restores the accessibility
settings afterwards, even when a check fails. It never changes the display size:
a window is resized through the app itself. A dropped wireless-debugging session
is not a failing check — `bash test/harness.sh connect` asks mDNS for the current
port.

### The recording

A run is recorded once, from the first check to the last, into one directory:
`E2E_RUN_DIR`, default `samples/out/run-<UTC>`. It holds:

| file | what it is |
|---|---|
| `screen.mp4` | the MP4 the embedded screenstream recorded |
| `screen.frames.csv` | one row per written frame: number, pts_ms, device_ns |
| `ui/index.csv`, `ui/events.ndjson`, `ui/actions.jsonl` | the UI recording and the gestures `ui_sequence` dispatched |
| `ui/ui-NNNNN.json` | the snapshot written for each row |
| `marks.tsv` | every check mark and pixel pass with its `device_ns` |
| `run.json` | `source=screenstream`, its version, the serial, the file and the checks |
| `checks.csv` | check, start/end `device_ns`, nearest recorded frame, outcome |
| `frames/<check>.png` | the picture of each failed check, extracted with ffmpeg |

```bash
python3 samples/e2e-run.py show  --dir samples/out/run-20260101T120000Z
python3 samples/e2e-run.py frame --dir samples/out/run-... --check tui-blink
python3 samples/e2e-run.py frame --dir samples/out/run-... --at 1234567890123
```

The mapping is a lookup rather than an approximation. Every check mark is a
`ui_marker` control call: it reads the screen now and answers `device_ns`, so the
mark is on the device's clock and the same call writes a CLOCK row into the UI
index. A pixel pass is the screenstream frame's `ts_ns`, which is that same
clock. The MP4's sidecar carries the device time of every written frame, so the
nearest row is the picture that was on screen; nothing samples an offset between
this machine's clock and the phone's. A recording that ends before a pixel pass
is a failed run: a check passed on a frame the file does not contain. A failed
check's picture is extracted into `frames/` at the end of the run, because a
failure is when a picture is worth having.

The pixel checks do not read this video, and no pixels cross adb to make them
pass. The probe subscribes to the same stream the recorder copies, numbers only
the frames where the screen changed, counts their pixels on the phone, and
answers with the frame number and device time of the first frame that held what
the check asked for. What crosses the wire is the answer, a few lines of text,
not a 1440x3200 PNG. A watch only evaluates frames of the app under test, so a
colour left on screen by the previous check cannot pass the next one. A recorded
run that passes a pixel check on the screenshot path is a failure, so the stream
cannot silently be skipped.

`stop` ends the UI recording and the capture, waits for the MP4's last fragment
and its sidecar, and only then pulls everything into the run directory.
`--no-record` is the fast path for a run that only needs the verdict.

### What a run prints

A full run prints a progress line with an estimate after every check:

```
  eta: 7/23 done, 1m02s spent, 2m05s left, 3m07s total, now tui-bg, finish 14:32:05
```

and ends with the regression gate: every check has to finish within 20% and two
seconds of the median of its last five runs (`bash test/timings.sh check`). A
shorter median than three seconds is not judged, because a two-second check on a
phone moves by more than 20% on its own. The gate is why a run can fail with
every `ok` line in place — that is a slowdown, not a broken check, and the line
names the check, its time and the allowance it broke.
