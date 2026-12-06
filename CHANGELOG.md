# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.6.3] - 2026-12-06

### Added

- The AAR ships the DejaVu Sans Mono as `assets/terminal-mono.ttf`, so a
  Gradle consumer gets the view's default font and cell height without copying
  the file. A host that ships its own `terminal-mono.ttf` still overrides it,
  and a build that does not merge the asset keeps the system monospace fallback.

## [0.6.2] - 2026-12-06

### Fixed

- `Screen.resize` keeps the rows above the cursor where they are when the grid
  grows. A shrink now only moves rows into history while the cursor would
  otherwise fall outside the new grid, and takes the rest off the bottom, so
  closing the keyboard no longer walks the content down to the middle of the
  screen.

## [0.6.1] - 2026-12-06

### Fixed

- `TerminalWithExtraKeys` gives the terminal its panel colour. `TerminalView`
  paints its own window background, so the row it keeps back for the local
  typing line stayed the window colour and still read as a gap above the grid.

## [0.6.0] - 2026-12-06

### Added

- `TerminalWithExtraKeys` publishes the terminal-plus-grid page as one view: the
  terminal above the two-row grid, both edge to edge, with the grid's panel
  colour behind the terminal's last strip so there is no seam where the grid
  starts. `getTerminal()` and `getKeys()` return the parts for the host's feed,
  paste and key hooks, and a page without a grid hides it. The native-terminal
  sample now shows this view instead of stacking the two itself.

## [0.5.0] - 2026-12-06

### Added

- `TerminalExtraKeys` publishes the default two-row extra-keys setup the
  native-terminal sample used to build itself: ESC, /, paste, HOME, up, END,
  PGUP and copy on the first row; Tab, CTRL, ALT, left, down, right, PGDN and
  the keyboard toggle on the second. The grid owns the equal-width layout, the
  dark key shape, the no-focus rule and Ctrl/Alt arming; `setPasteAction`,
  `setCopyAction` and `setKeyboardAction` fill in the host actions, and
  `applyModifiers` applies an armed modifier to typed input. The sample now
  uses the view.

## [0.4.1] - 2026-12-06

### Added

- `TerminalKeyStrip` is the extra-keys strip as a library view. It owns the
  single-row layout, the dark rounded key shape, the no-focus rule and the click
  wiring; a host adds literal keys with `addKey(...)`, adds Paste/copy/keyboard
  actions with `addAction(...)`, and points `setListener(...)` at its transport.
  Every key is a real `Button`, so accessibility services reach it. The freebuff
  setup app no longer builds its own strip; opencode can adopt the same view.
- The native-terminal sample has a launcher icon: a dark terminal window with a
green prompt, an adaptive icon on Android 8.0+ and legacy PNGs for older
versions.

## [0.4.0] - 2026-12-06

### Added

- Clipboard images can be pasted. `pasteFromClipboard()` now saves an image
  clip as a file and pastes that file's path, which is how Freebuff, opencode and
  most CLI tools attach a screenshot copied on the phone; `setImageStore(...)`
  lets a host choose a directory the program can read, while the default writes
  to the app's cache. An image tapped in the keyboard's clipboard panel is
  accepted through `InputConnection.commitContent` and follows the same path;
  the editor advertises the image MIME types it saves. `copySelection()` is
  unchanged. The native-terminal sample installs a store that publishes the
  image to `Download/native-terminal/` and its paste key now goes through the
  view, so a Termux session can open it.

### Changed

- The native-terminal sample's paste key reads the clipboard through
  `TerminalView.pasteFromClipboard()` instead of typing the text itself, so
  bracketed-paste mode applies and an image becomes a path.

## [0.3.6] - 2026-12-06

### Added

- `TerminalView.setDirectInput(boolean)` turns off the local prompt row for an
  interactive shell. Typed text, IME composing-text deltas, backspace, Enter and
  paste go to the program as they arrive, so its own echo is the prompt and the
  reserved bottom row is reclaimed; `ACTION_SET_TEXT` still sends its line and
  newline through the raw-input path. Off by default.
- The native-terminal sample's main screen is an interactive Termux session,
  drawn by the view with a two-row grid of the extra keys a phone keyboard lacks
  (Esc, Tab, arrows, Home/End, PgUp/PgDn, Ctrl, Alt, paste, copy and the keyboard
  toggle). Ctrl and Alt apply to the next key from either the strip or the
  keyboard, so Ctrl then `c` is an interrupt.

### Changed

- The native-terminal sample drops the local prompt row, the status header, the
  page padding and the `tty`/`dump`/`probe` buttons from the interactive page.
  The app-owned pty stays reachable with `--ez shell true` for the checks that
  measure it.

## [0.3.5] - 2026-12-03

### Added

- `TerminalView.setTextSizeSp(float)` sets a readable text size for a
  read-only pane. The default stays 9sp, where the type shrinks to keep the
  80-column pty grid; an explicit size is used as given, the grid and cells are
  recomputed, a read-only pane's text is re-fed so it wraps at the new width,
  and `fitContentHeight` uses the taller cell.

## [0.3.4] - 2026-12-03

### Added

- `TerminalView.fitContentHeight(int)` shrinks a read-only pane to the rows its
  content uses, capped at the caller's maximum. It keeps at least four rows and
  returns whether the height changed; the caller feeds its text again after the
  next layout because a shrink moves the dropped rows into history.

### Fixed

- A read-only `TerminalView` no longer reserves a row for a prompt it cannot
  draw, so its grid fills the view. Together with the new fit API this removes
  the blank rows below a short result.

## [0.3.3] - 2026-12-02

### Changed

- The sample and accessibility probe pin screenstream 0.6.2. Its client grants
  `ACCESS_RESTRICTED_SETTINGS` before enabling the UI service on Android 13+,
  so a fresh sideload records instead of stopping with `ui=off`.

### Fixed

- A drag that starts in a `TerminalView` now keeps a scrolling parent from
  intercepting it until the gesture ends. Embedded in a `ScrollView`, the parent
  used to take the drag after touch slop, send `ACTION_CANCEL`, and leave the
  terminal's scrollback unreachable; the mouse-reporting path had the same
  problem. The view releases the parent on `ACTION_UP` and `ACTION_CANCEL`.

## [0.3.2] - 2026-12-01

### Changed

- The sample and accessibility probe pin screenstream 0.6.1. It installs the
  pinned APK without tripping Play Protect and sends `ui_sequence` as
  `content call --arg`; the recording contract is unchanged.

### Fixed

- A finger scroll, a fling and a selection handled dragged past the edge now
  publish a `TYPE_WINDOW_CONTENT_CHANGED` event for the rows that moved into
  view. Typing or `setFollowOutput(true)` that returns a scrolled-back view to
  the live end publishes one too. A service that cached the old rows kept
  reading text that was no longer on screen; UiAutomator did not find the row
  under the reader after a swipe, which is how the missing event surfaced in the
  freebuff log pane.

## [0.3.1] - 2026-12-01

### Added

- A repeatable feed-to-frame benchmark for `TerminalView`: `PerfActivity` in
  the `native-terminal` sample measures 80x29 and 80x44 feeds and a 3000-row
  scroll from the UI thread to the first `Choreographer` frame, with a p95/max
  budget derived from the display's refresh rate. `samples/perf.sh` installs,
  runs and pulls the JSON, and the emulator job prints it without asserting the
  timings.

### Changed

- The exact-device and emulator e2e suites record every run through the
  screenstream library embedded in the accessibility probe. One MediaProjection
  feeds the pixel checks, the MP4 and a `ui_record` stream; the run directory
  holds the MP4, its `frames.csv` sidecar, the UI index/events/actions,
  `run.json` and a `checks.csv` map from each check's `ui_marker` `device_ns` to
  the nearest recorded frame. A failed check's picture is extracted beside it.
  `--no-record` is now the only way to skip the recording, there is no
  `screenrecord` fallback, and the emulator job records and uploads the same
  directory. Selection gestures go through `ui_sequence` and are recorded in
  `actions.jsonl`.

### Fixed

- The virtual host node of a `TerminalView` now carries the view's resource id
  when it has one. `findAccessibilityNodeInfosByViewId` and UiAutomator
  `By.res("pkg:id/output_log")` found nothing before, even though the class and
  the virtual row children were in the tree; a consumer that named its pane by
  id had to fall back to the class name. The row and selection children are
  unchanged, and the id is copied without calling
  `onInitializeAccessibilityNodeInfo`, which would publish the rows twice.

## [0.3.0] - 2026-11-30

### Added

- Read-only log panes: `setReadOnly(true)`,
  `appendLine(CharSequence)`/`append(CharSequence)`, `setFollowOutput`,
  `scrollToBottom`, `isFollowingOutput`, `setHistoryLimit` and `clear()`. A
  read-only pane has no `InputConnection`, caret or editable accessibility node,
  refuses `ACTION_SET_TEXT`, and keeps touch scroll, selection, the handles and
  copy. `appendLine` turns a bare `\n` into CR LF and honours ANSI colour through
  the same parser as `feed`; history follows the bottom until a reader scrolls
  up.

### Fixed

- The native terminal sample recreates its evidence directory before every
  write and keeps the line if the write fails. `pm clear` deletes the app's
  external files directory, and a path resolved once in `onCreate` could point
  into a directory that no longer existed; `FileOutputStream` then threw ENOENT,
  which was caught and dropped. Every suite check reads that file, so the
  emulator run failed all 25 checks with "the app did not start" while the app
  was running and its pty worked. The write failure is now logged with the path,
  a write is retried instead of dropped, internal storage is the last resort,
  and `ci/emulator-e2e.sh` launches the app once with `pm clear` and requires
  `activity:created` in the file before it runs the suite, with the directory,
  mount, keyguard and package state written to `out/emulator/evidence-dir.txt`
  when it is missing.
- The emulator wrapper installs `python3` into Termux before the suite. A
  fresh Termux bootstrap has bash and apt, not python, while every `tui-*` and
  `tty-*` check runs its program with `python3`; the first run with the evidence
  file in place failed those 20 checks with "the program never drew". The
  install is checked with `import curses` and fails the run with its own log
  instead of letting the suite report the programs as broken.
- The sample's `noIme` mode no longer focuses the terminal and hides the IME
  with `SOFT_INPUT_STATE_ALWAYS_HIDDEN`. On the slow emulator the IME's show
  animation outlived both delayed hides, so the measured page was under the
  keyboard; with the window never asking for it the IME stays down (the run's
  ImeTracker shows no `onRequestShow` for the sample).
- The accessibility probe's action log names the package of the node an action
  was performed on. The suite's session check asserts `package=<app>` in
  `actions.txt`, which the label never contained.
- The terminal's grid is exactly 80 columns when the font has to shrink to fit
  them, and each cell gets an equal share of the width. Re-measuring the
  shrunken glyph and flooring `width / advance` produced 81 columns on the API
  35 emulator, whose hinted advance is a percent narrower than the linear
  estimate; the 81st cell was empty and the pty was told it had a column no row
  used. The graphemes check writes at column 80 and is the first one this broke.
- A press held for the long-press timeout selects its word on release even when
  the timer never ran. The timer is posted on the UI thread, so a frame longer
  than the timeout leaves DOWN and UP queued together and UP removes the
  callback first; the forty-three-row first draw on the emulator is long enough,
  and the check saw a tap that cleared the selection. A tap is still shorter
  than the timeout and still asks for the keyboard.
- A failed selection check leaves the facts the nodes cannot show: the sample
  records every touch that reaches the window, that reaches the view, and every
  window focus change in the evidence and in logcat, names the window focus on
  each selection action and whether a range exists, and the probe's gesture log
  says which window was active when the finger was injected. The suite keeps a
  failed check's evidence on the device before the next launch's `pm clear`
  deletes it, and the wrapper pulls it into `out/emulator/failed-evidence.txt`
  with the check's own window dump.
- The emulator wrapper hides system error dialogs and dismisses any already
  up. A launcher ANR dialog during the hosted run took the focus the app gate
  waits for while the app was up and drawing behind it, and there is nobody to
  press "Wait"; a real app ANR still fails a check and stays in logcat.
- The emulator wrapper records whether the AVD can receive a touch at all:
  `out/emulator/input.txt` says whether the image declares
  `android.hardware.touchscreen` and lists the touchscreen's axes and viewport.
  An image without one drops accessibility gestures while the service still
  reports completion, and the suite's only touch check would read as a broken
  app.
- The selection demo writes more history than the view can show, so the fling
  check has scrollback. Its forty rows fit on the eighty-row grid of the API 35
  emulator, so "the fling scrolled back" could never pass there while it passed
  on a phone's twenty-four rows; the demo now feeds `rows + 20` (at least 60).

### Added

- A native sample build is ABI-aware. `samples/build.sh` still builds
  `arm64-v8a` by default through the pinned tool's `--jni` path, so the phone APK
  is unchanged; `NATIVE_ABIS='arm64-v8a x86_64'` compiles each target with the
  NDK clang (`$CC` or `$ANDROID_NDK/.../clang`) and packages one `lib/<abi>/`
  per ABI with the tool's link/compile/dex/package/sign commands. A sample that
  needs both `--include` and several ABIs fails with a clear message instead of
  growing a d8 step of its own. `test/test_build_abis.py` pins the single-ABI
  default and the composed multi-ABI call order with a fake tool and compiler.

- A post-merge `emulator-e2e` workflow runs `bash samples/e2e.sh --no-record` on
  an API 35 `google_apis` x86_64 AVD with `hw.lcd.width=1440`,
  `hw.lcd.height=3200` and `hw.lcd.density=640` in the AVD config (360×800 dp).
  That is the profile the XPLORE 2 reports from `wm size` and `wm density` with
  no override; the earlier 560 dpi (411×914 dp) was not the phone's density, and
  the suite's resize check now reports the phone's `80x28` grid after the
  resize instead of `80x27`. Every run logs the device's `wm size`, its
  `wm density` and the grid the suite measured; the post-resize grid is stable
  while the pre-resize rows depend on when the IME's layout arrived (`80x47`
  before the resize check, `80x81` when it read the grid first), so the grid is
  recorded, not asserted. `ci/emulator-e2e.sh` is the sequence: the pinned
  debuggable Termux universal APK, `allow-external-apps=true` through `run-as`,
  the `RUN_COMMAND` grant, both ABIs, the app and the probe. A missing emulator,
  no KVM, a non-x86_64 runtime, another display profile, a missing Termux and an
  exit 77 all fail the run, and the x86_64 `libnative_terminal.so` must load
  before the suite starts. This is API 35 x86_64 compatibility coverage, not the
  Blackview XPLORE 2; the self-hosted `android-device` job stays the
  exact-device release gate, and arm64 is not weakened.

- `test/test_emulator_e2e.py` checks the wrapper with a fake `adb`, no emulator
  and no KVM: emulator selection, refusal of a physical serial, non-x86_64 and
  wrong-display refusal, missing Termux, exit 77 as a failure, and the
  `dumpsys`/`wm size`/`wm density` parsers as pure functions.
  `test/test_emulator_script.py` guards the action's one-line `script:` and the
  one-line AVD display edit, and fails on the multi-line shapes that
  `android-emulator-runner` would split into separate shells.

- Touch selection and copy. A long press selects the word under the finger, or
  the line when it lands on a blank cell; two blue handles at the range's ends
  extend it across the grid and, dragged past the edge, into history. The
  highlight is drawn behind the glyphs and is distinct from the caret. Rows are
  absolute primary-buffer positions, so scrolling leaves the range on its cells,
  a resize clamps its ends to the new grid, and a full scrollback clamps a range
  whose row was dropped instead of naming the row that replaced it.
  `TerminalView.selectedText()`, `hasSelection()`, `clearSelection()` and
  `copySelection()` are the host API; copy puts exactly `Selection.text()` on the
  clipboard. The whole-screen copy stays separate and still reads `screenText()`.
  `SelectionTest` grows from eighteen to sixty-five checks, including word/line
  starts, scrolling, a handle into history, handle moves without a finger,
  resize, a trimmed history and the spoken range description; `SelectionCopyTest`
  pins the clipboard payload; the device suite gains `selection`, a
  long-press/handle-drag/copy/fling/resize check through accessibility gestures,
  with a sample page for it.

- Selection without a touchscreen. The view's accessibility node publishes
  custom actions to select the word at the cursor or the cursor row, move either
  end of the range in all four directions, copy the range and clear it; every
  non-blank row node offers "Select this row". While a range is live the host
  node's content description names its rows, columns and text, and each action
  announces the new range. The actions call the same `Selection` used by the
  finger path, so a reader who cannot touch a coordinate still gets the same
  range and the same `Selection.text()` on the clipboard.

- A terminal cell holds a full code point plus its combining marks, not one
  `char`. `e` followed by U+0301 is one cell, copies and is announced as the
  original base-plus-mark sequence, and does not advance the cursor; astral
  characters such as emoji are decoded from their surrogate pair by
  `EscapeParser`, take the width `Width` assigns them, and are drawn once across
  both cells. `Cell` is the shared cell representation: `Screen`, `HistoryRow`,
  `Selection`, `Viewport`, the accessibility row text and `TerminalView` all read
  it, so wrapping, history, resize, erase, insert/delete and selection treat a
  cluster as one cell. A wide glyph that no longer fits at the right edge or
  after a narrowing resize is never split. `GraphemeTest` adds sixty JVM checks
  for accents, emoji, split surrogate feeds, cursors, erase, wrapping, history,
  resize and copied text, and the device suite gains `tty-graphemes` with a
  sample page for the same cells.

- Mouse input and bracketed paste reach a program. `MouseEncoder` sends press,
  release, motion and wheel reports for DEC tracking modes 1000/1002/1003 in SGR
  (1006) and urxvt (1015), with xterm's three-byte form as the default when a
  program enables tracking without an encoding. Touch follows the mode: with
  tracking on, one finger is the left button and a second finger is the wheel;
  with it off, drag-to-scroll and tap-to-type are unchanged and no mouse bytes
  are sent. `PasteEncoder` wraps pasted text in `ESC[200~` / `ESC[201~` when
  bracketed-paste mode (2004) is on, and `TerminalView.paste(String)`, the
  prompt's `ACTION_PASTE` and the IME paste action read the clipboard through it.
  Focus reports stay on the existing raw-input path. Two JVM suites cover every
  event kind, both extended encodings and the paste bracket; the touch gesture
  itself still needs the device check.

- The accessibility probe is a first-class module, `a11y-probe/`, with package
  `io.github.mbanucu.a11yprobe`, version `1.0.0` in its manifest, action
  `io.github.mbanucu.a11yprobe.COMMAND`, and its own `build.sh`. The build writes
  `out/a11y-probe-1.0.0.apk` and its `.sha256`; the release workflow attaches both
  to the GitHub release and names the version in the notes. `probe.sh` installs,
  enables, disables, reports status/version, and restores the previous
  `enabled_accessibility_services` byte for byte. The old
  `io.github.mbanucu.samples.a11yprobe` package is kept as a one-release legacy
  APK, and the old action is still accepted by the new one.
- The probe has a synchronous, scriptable surface at
  `content://io.github.mbanucu.a11yprobe.control`: `content call` methods `dump`,
  `find`, `set_text`, `click`, `wait`, `inspect`, `status`, `result` and `batch`
  answer `code=0|400` with a `data=` payload in the call. `wait` returns the
  matched event or a timeout (up to 9 s), request ids keep concurrent waits
  apart, a batch runs several commands in one call with one result line each, and
  `json:z:true` returns one JSON object per node. The broadcast action and the old
  file names still work for one release. `bash a11y-probe/test.sh` runs the
  protocol tests on the JVM.
- The probe can drive a general e2e suite: `scroll` with an optional `until`
  selector, `key` (`back`, `home`, `enter`), `long_click`, `clear`, `swipe`,
  `expect` (`exists`, `absent`, `text_is`, `text_contains`) and `wait_idle`,
  with `text=`, `desc=`, `id=` and `index=` selectors. A failed selector names
  the selector and lists the closest nodes, a failed `expect` is `code=400`, and
  the dump prints the resource id and content description. The APK also carries
  a built-in fixture activity (a lazy list, a text field and a dialog), and
  `a11y-probe/probe-test.sh` exercises every action against it on a device; the
  offline suite now covers the selector parser, the assertion verdicts and the
  node encodings.
- `screenstream` is published to Maven Central as `io.github.mbanucu:screenstream`,
  signed, through the repository's own `publish.sh` (build, sign, checksum, bundle,
  upload, and `--status`/`--publish` for the deployment). 0.1.0 came from
  `build.sh` and its POM carries no Gradle module metadata, so a Gradle consumer
  needs `@aar` on that coordinate; 0.2.0 is the same library published from the
  Gradle layout instead, so the bundle also carries the `.module` and
  `implementation("io.github.mbanucu:screenstream:0.2.0")` resolves the AAR as it
  is. The samples build against 0.2.0 (`SCREENSTREAM_VERSION`).
- A raw screen stream from the phone itself, in its own repository:
  [`screenstream`](https://github.com/MBanucu/screenstream). It ships as an app
  (`bash build.sh apk`) and as a library
  (AAR, jar, sources and POM, for an app or a test framework to depend on).
  `ScreenStreamActivity` asks for the display once and `ScreenStream` serves it as
  RGBA_8888 frames straight from an `ImageReader` - no encoder, no container - on
  `127.0.0.1:7100`, which apps reach directly and adb reaches through
  `adb forward`. Each frame is a 36-byte header (`RAW1`, size, stride, format,
  frame number, device timestamp) and its pixels. It is VFR the way the recording
  is: only frames whose pixels changed are numbered and sent, so a still screen
  sends nothing and the gaps are idle time. Consent can come from
  `adb shell appops set <pkg> PROJECT_MEDIA allow`, which starts the capture with
  no dialog at all, or from an accessibility service clicking the system dialog as
  a screen reader would (`ScreenStream.setDialogClicker`).
  The library's `client/stream.py` attaches, prints the shape of the stream and
  keeps frames when asked; a frame taken this way matched `screencap` pixel for
  pixel.
- `VIDEO=1 STREAM=1 bash samples/e2e.sh` (`--video`) records the run from the
  stream's own frames instead of `screenrecord`, and checks the file against what
  the phone wrote and what the checks were shown: the phone's recorded frame count
  must be the one `ffprobe` reads, and the file must reach the frame the last
  check passed on. The status file gained `recording_from_ns`, the file's zero on
  the stream's clock, because the recording's frame numbers are not the stream's
  — it starts mid-capture and drops frames the encoder was busy for — while its
  timestamps are the stream's own. Measured on a full run: 390 frames over 137 s,
  out of 1248 changed frames the compositor offered.
- `STREAM=1 bash samples/e2e.sh` makes the pixel checks read that stream: the
  probe's watch subscribes to the changed frames in-process through the module's
  `subscribe` instead of taking a screenshot every 333 ms, so it judges every change the screen made, and the
  frame number and device time in its answer are the stream's own. It judges the
  screen it starts on once as well, from a screenshot numbered as the source's
  last frame, because a stream says what changed and a check may start while the
  app is already drawn. A tap shares the same pooled frame as the socket
  consumers, so both can read at once. The default run is unchanged and needs no
  screen-capture consent.

- The pixel checks watch the screen on the phone: the probe service takes its own
  screenshots through the accessibility screenshot API, numbers only the frames
  where the screen changed, counts their pixels there, and answers with the frame
  number and the device time of the first frame that held what was asked for. No
  PNG crosses adb any more, a frame caught mid-repaint is simply not the frame
  that passes, and the blink check now fails a caret that is only ever on or off
  instead of counting samples. A pass is marked with its frame's device time, the
  clock the recording's frames already use, so `capture.py frames
  --event pixel:colour:pass` is that exact frame out of the video.

- Six sample checks for the pty and the terminal itself: the line discipline's
  flags, `ttyname`, `isatty` and `TIOCGWINSZ`; raw mode reading a key without
  Enter; eight-column tab stops; a `DECSTBM` region that scrolls without moving
  the rows outside it; `IL`/`DL`/`ICH`/`DCH`;  and two long lines typed back to back, checked for order, duplicates and
  complete contents.
- A curses fast-typing check: three lines submitted back to back into a curses
  form, asserted on order, duplicates, every character and the number of keys
  the program consumed.
- The same three lines into a curses form that repaints ten times a second, so
  fast typing is checked while output is arriving rather than only into a
  program sitting in `getch`.
- The e2e suite records itself: one video for the whole run, an event per check
  beside it, and frames pulled out of the video on request instead of screenshots
  taken while the checks run. The mapping is per frame, not guessed: `screenrecord`
  writes each frame's presentation time into a metadata track, so an event is the
  last frame presented at or before it. `test/capture.py` records, lists the
  events (`show`) and extracts frames (`frames --event`/`--at`/`--all`); a failed
  check's frames are extracted when the run ends. This costs about 13 s on a
  121 s suite, so `--no-record` runs without it.
- A regression gate at the end of a full run: every check has to finish within
  20% and two seconds of the median of its last five runs, and a check with a
  median under three seconds is not judged. `bash test/timings.sh check` does the
  comparing; the suite exits 1 and names the check, its time and the allowance
  it broke. The CI workflow grows an `e2e` job for it on a self-hosted
  `android-device` runner, off unless the repository sets `E2E_DEVICE=true`,
  because no hosted runner has a phone, an accessibility service and Termux.
- A progress and ETA line after every check: how many checks are done, what the
  run has spent, what is left and when it should finish, from
  `test/timings.sh eta`. The estimate now counts the run's wall clock (so the
  install it already paid for is included) and takes the median of each
  check's last few runs, so it follows a suite that got faster.

### Changed

- The Gradle build starts clean on Termux. AGP 9.5.2 and Gradle 9.9.2 match the
  sibling projects; `gradle/libs.versions.toml` owns the plugin and SDK versions;
  `scripts/termux-build.sh` resolves `$HOME/android-sdk` and Termux's bionic
  `aapt2`; `checkBuildEnv`, `scripts/termux-env.sh` and a settings-level check
  fail with one actionable message when the SDK is missing. The wrapper pins its
  distribution SHA-256 and CI validates the wrapper JAR. `assembleRelease`,
  `publishToMavenLocal` and `nmcpZipAggregation` all run with the configuration
  cache. See [`docs/termux-build.md`](docs/termux-build.md).

- The tools that drive the device — `adb-connect` (the mDNS lookup for the
  wireless-debugging port), `adb-watch` (the loop that reconnects) and `capture`
  (the recording and the frame for an event) — are their own project,
  [`adb-harness`](https://github.com/MBanucu/adb-harness), published to PyPI as
  `adb-harness`, so a project that tests something else on a phone can
  `pip install` them without taking this suite along. `test/harness.sh` installs
  the pinned release into `test/.deps/venv` the first time it is needed and runs
  its commands from then on, as `capture`, `connect` or `watch`
  (`HARNESS_VERSION` pins the version, `HARNESS_SRC` runs a checkout instead), so
  this suite uses the package the way any other project does. The watcher's pid
  and log stay in `test/out/` through `ADB_WATCH_OUT`, and `kill "$(cat
  test/out/adb-watch.pid)"` now actually stops it — the old script's signal
  handler removed the pidfile and kept looping, which is fixed in 0.2.1. The
  names call sites use are one step longer — `bash test/harness.sh capture show`
  rather than `python3 test/capture.py show`. A full recorded run passes through
  the installed package, mapping all 52 of its events to frames.
- `adb-harness` ships `python-zeroconf` as the `mdns` extra rather than a
  dependency: only `adb-connect` needs it, and `capture` and the watcher work
  without it. This suite installs `adb-harness[mdns]` because it needs all three.
- The timing store — the ETA line, the per-check history and the regression gate —
  is its own project, `MBanucu/test-timings`, published to PyPI as
  `test-timings`, so a suite that is not this one can `pip install` it.
  `test/timings.sh` installs the pinned release into `test/.deps/venv` the first
  time it is needed and runs its `test-timings` command from then on
  (`TIMINGS_VERSION` pins the version, `TEST_TIMINGS_TOOL` runs a checkout
  instead), so this suite uses the package the way any other project does and a
  tool change has to be released before the suite can use it. The tool's own 22
  unit tests cover what this suite had no test for. Its estimate now counts a
  check the history has not seen when the run passes `--order`, which the copy
  kept here dropped from both the done count and the time left.
- The samples now depend on the published `screenstream` instead of compiling its
  submodule sources: `samples/build.sh` fetches `io.github.mbanucu:screenstream`'s
  AAR from Maven Central (`SCREENSTREAM_VERSION` pins the version), checks it
  against the `.sha1` the repository serves, and puts its `classes.jar` on the
  javac classpath and through `d8`. So a sample builds against what a real consumer
  gets, and a library change has to be published before a sample can use it. The
  e2e subset passes against the released 0.1.0.
- `screenstream` also has a Gradle build (`gradle :assembleRelease`) that works on
  this device with Gradle 9.9.2 and AGP 9.5.2; `build.sh` remains the build with
  no downloads.

- The e2e suite takes about a third less time: 194 s down to 121 s for the 23
  checks. The startup gate reads the probe's window count instead of dumping
  every window tree (32 s of the run), a launch is one adb call instead of
  four, a check asks for a screen snapshot instead of sleeping until the next
  periodic one, and a TUI is started as soon as its shell prompt arrives
  rather than after a fixed 1.5 s.
- What is left of the fixed waits is spent on answers rather than seconds. The
  app's Termux demo no longer sleeps 1.5 s, 1.2 s and 4.5 s between its lines:
  each line waits for the session's own answer to the one before. The session
  checks type once the demo's last line is answered, instead of racing it and
  retrying. The 4 s before a program's escapes is a wait for the app's last
  probe, and the grid settle polls at 0.25 s. Sleep time per run: 9.6 s to
  4.1 s; the run itself 123 s to 121 s, because the replaced seconds were
  waiting for events that arrive when they arrive.

### Removed

- The `screenstream` submodule. Its sources were what the samples compiled before
  they took the published AAR; after that it was a second pin that could disagree
  with the version actually being compiled, it made `git status` dirty whenever the
  checkout had work, and it required `git submodule update --init` for something no
  build read. The library stays its own repository; a checkout beside this one is
  what the client examples in `samples/README.md` refer to (`../screenstream`).

- The `opencode` check, which needed opencode installed and tested that program
  rather than the view. The miniature pages check the same bytes.

### Fixed

- A curses page counted the resize ncurses delivers as a key (`KEY_RESIZE`,
  410), so a typing check could report one key more than was typed depending on
  whether the view resized before or after the program's first frame. Resizes
  are skipped, and the check now asserts the program starts with no key
  waiting.
- The sample's live stream wrote each send from its own thread, so a line and
  its Enter could reach the pty in either order. One writer now drains a queue,
  keeping typed bytes and their Enter in the order they were typed.
- A sample's Termux session ends when the app does: the wrapper hangs up the
  pty once its control socket closes, instead of leaving the pty helper, a
  shell and the program behind. Android counts those against a 32-process
  limit and kills every process the terminal owns when it is reached.
- The e2e suite reaps any session leftovers after each check, including the
  ones a failed launch leaves with no control socket to report to.

### Changed

- Releases publish automatically once the Central Portal validates the bundle
  (`publishingType = AUTOMATIC`). 0.2.0 was released by hand to prove the path.

## [0.2.0] - 2026-11-22

The first release on Maven Central, as
`io.github.mbanucu:android-accessible-terminal`. Terminal behaviour is unchanged:
the sources under `terminal/src` are identical to 0.1.0.

### Added

- Publishing through the Central Portal API (Nmcp): one signed bundle with the
  AAR, sources jar, javadoc jar, Gradle module metadata and POM.
- A release workflow that builds the tag it was started from and publishes it;
  `--ref <tag>` retries a failed run without another tag.
- CI builds the bundle (`nmcpZipAggregation`) on every push, so a missing
  sources or javadoc jar is caught before a release is cut.

### Changed

- The Maven group is `io.github.mbanucu`, the namespace verified in the Central
  Portal. The JitPack coordinate stays
  `com.github.MBanucu:android-accessible-terminal`.

### Fixed

- The POM declares `GPL-3.0-or-later`, matching the `LICENSE` file, which has
  been GPL-3.0 since the extraction. The 0.1.0 POM said Apache-2.0 by mistake.
- CI installed the Android SDK with an action that runs `sdkmanager tools`, which
  current cmdline-tools no longer provide; the platform is installed directly now.

## [0.1.0] - 2026-11-22

Extracted from
[opencode-termux-setup](https://github.com/MBanucu/opencode-termux-setup) into
its own repository. The first standalone version of the library.

### Added

- `TerminalView`, a `View` that draws a character grid and publishes it to
  accessibility services: one node per non-blank row, an editable prompt node,
  `ACTION_SET_TEXT`, `InputConnection`, and announcements coalesced to one per
  400 ms of quiet.
- `Screen`, the ECMA-48 subset a TUI uses: alternate screen, cursor addressing,
  erases, insert/delete, scroll regions, and SGR colour (16, 256 and truecolor)
  with underline, reverse, dim, italic, strikethrough and hidden.
- A 3000-row primary-screen scrollback with per-cell colour and attributes, a
  cell-range selection model that joins wrapped rows, and touch drag/fling
  scrolling.
- Key encoding for hardware keys, DECCKM application-cursor mode, the Ctrl/Alt
  character forms and xterm's modifier parameters, plus bracketed-paste, focus
  and mouse-mode tracking.
- Query replies through a `ReplySink`: DA1/DA2, DSR/CPR, XTVERSION, the kitty
  keyboard query and OSC 10/11 colours.
- Width-2 handling for CJK and fullwidth glyphs, with whole-glyph wrapping at the
  right edge.
- Fifteen JVM suites, 330 checks, run by `bash terminal/test.sh` with no device,
  Gradle or test framework.
- The `samples/native-terminal` and `samples/a11y-probe` apps, with
  `samples/e2e.sh` driving the view on a device through an `AccessibilityService`.
- A Gradle `com.android.library` build producing the AAR, published to JitPack.
- GPL-3.0-or-later licensing, carried over from the repository it was extracted
  from.

[Unreleased]: https://github.com/MBanucu/android-accessible-terminal/compare/0.4.0...HEAD
[0.4.0]: https://github.com/MBanucu/android-accessible-terminal/compare/0.3.6...0.4.0
[0.3.6]: https://github.com/MBanucu/android-accessible-terminal/compare/0.3.5...0.3.6
[0.3.5]: https://github.com/MBanucu/android-accessible-terminal/compare/0.3.4...0.3.5
[0.3.4]: https://github.com/MBanucu/android-accessible-terminal/compare/0.3.3...0.3.4
[0.3.3]: https://github.com/MBanucu/android-accessible-terminal/compare/0.3.2...0.3.3
[0.3.2]: https://github.com/MBanucu/android-accessible-terminal/compare/0.3.1...0.3.2
[0.3.1]: https://github.com/MBanucu/android-accessible-terminal/compare/0.3.0...0.3.1
[0.3.0]: https://github.com/MBanucu/android-accessible-terminal/compare/0.2.0...0.3.0
[0.2.0]: https://github.com/MBanucu/android-accessible-terminal/compare/0.1.0...0.2.0
[0.1.0]: https://github.com/MBanucu/android-accessible-terminal/releases/tag/0.1.0
