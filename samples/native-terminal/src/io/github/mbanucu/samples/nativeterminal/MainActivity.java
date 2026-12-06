package io.github.mbanucu.samples.nativeterminal;

import io.github.mbanucu.terminal.TerminalView;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.util.TypedValue;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.view.MotionEvent;
import android.view.inputmethod.InputMethodManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A real shell in an app-owned pty, shown in a view an accessibility service can
 * read and type into - no Termux, no script(1), no socket, no WebView.
 *
 * <p>On start it asks the shell to say what it is connected to ({@code tty},
 * {@code stty size}, {@code [ -t 1 ]}) and to announce SIGWINCH. Two seconds
 * later it resizes the pty from the app with ioctl(TIOCSWINSZ); the traps'
 * answers, and everything the shell prints afterwards, are written to
 * {@code evidence.txt} in this app's external files directory so the run can be
 * read back from adb instead of from a screenshot.
 */
public final class MainActivity extends Activity {

    private static final String TAG = "PtySample";

    /**
     * Shortens the terminal view under a running command, carrying a
     * {@code resize_fraction} extra.
     *
     * <p>A view change is the half of a resize this sample demonstrates, and the
     * pty follows it. The e2e suite used to make the same change with
     * {@code wm size}, which is the phone owner's display setting: a run that died
     * before its trap left the screen at that size. A broadcast to the app is
     * undone by the next launch. Exported because the sender is {@code adb shell},
     * a different uid; this is a diagnostic sample, not a shipped app.
     */
    public static final String ACTION_RESIZE =
            "io.github.mbanucu.samples.nativeterminal.action.RESIZE";

    /**
     * Writes a snapshot of the screen now, instead of at the next periodic one.
     *
     * <p>The snapshot cadence is 1.5 s, so a test that types and then reads the
     * screen used to sleep two seconds and hope the next snapshot had landed.
     * Asking for one costs a single round trip and reads the frame the typing
     * just caused. Exported for the same reason as {@link #ACTION_RESIZE}.
     */
    public static final String ACTION_DUMP =
            "io.github.mbanucu.samples.nativeterminal.action.DUMP";

    /**
     * Reports or copies the selection, for the touch check.
     *
     * <p>{@code --es selectionAction state} writes the selected text without
     * touching the clipboard; {@code copy} copies it through
     * {@link TerminalView#copySelection()} and writes what the clipboard then
     * holds; {@code copy-all} copies {@code screenText()} instead, so the
     * separate whole-screen action is exercised beside the selection one.
     *
     * <p>The text is base64 in the evidence so a newline stays one field.
     * Exported for the same diagnostic reason as {@link #ACTION_RESIZE}.
     */
    public static final String ACTION_SELECTION =
            "io.github.mbanucu.samples.nativeterminal.action.SELECTION";

    /**
     * Drives the read-only log page.
     *
     * <p>{@code --es logAction pause|resume|append|scrollBottom|state|clear|textSize|fit}
     * stops the timer, starts it again, appends a batch, returns to the bottom,
     * writes the scroll/follow state, clears the pane, applies a text size, or
     * fits the pane to its content. {@code --ef logTextSp} names the size for
     * {@code textSize}; {@code --ei logMaxHeight} caps {@code fit}. The log
     * appends on its own otherwise, so a check can watch it grow and scroll it
     * under the reader. Exported for the same diagnostic reason as
     * {@link #ACTION_RESIZE}.
     */
    public static final String ACTION_LOG =
            "io.github.mbanucu.samples.nativeterminal.action.LOG";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder transcript = new StringBuilder();
    private TerminalView terminal;
    private LinearLayout root;
    private TextView status;
    private volatile int master = -1;
    private LiveStream live;
    private volatile boolean termuxMode;
    /** Whether the session is asked for its size after the first answer. */
    private boolean sizeProbes = true;
    /** The last grid the view reported; the selection demo outgrows it. */
    private volatile int gridRows = 24;
    private volatile int gridCols = 80;
    /** Whether touches are recorded; only the selection check needs them. */
    private volatile boolean touchEvidence;
    /** The read-only log page: its line counter, timer and pause flag. */
    private volatile boolean logMode;
    private int logLine;
    private int logTicks;
    private boolean logPaused;
    /** The page around the log for the parent-scroll touch check. */
    private ScrollView parentScrollView;
    /** Whether the session has produced any output yet, which is its prompt. */
    private volatile boolean sawOutput;
    private volatile boolean evidenceLogged;
    private volatile boolean evidenceFallbackLogged;
    /** Evidence not yet on disk; a failed write keeps it for the next attempt. */
    private final StringBuilder pendingEvidence = new StringBuilder();
    private int evidenceRetries;

    /**
     * Extras for pages that draw once and do not redraw when the grid changes.
     *
     * <p>These are measured, not typed into. With the IME out of the way the
     * view's grid is the display's, not a function of whether the keyboard
     * happened to dock, float or not appear at all. That matters after #42:
     * shrinking keeps the newest rows and moves the ones above into history, so
     * a keyboard opening after the page drew would move the fixed rows their
     * checks read - the colour band, the cursor demo's absolute addresses, the
     * entry page's top rows. Every other launch (the shell, the interactive
     * TUIs and the Termux sessions) is typed into and keeps the IME.
     *
     * <p>An explicit {@code --ez noIme true/false} still wins over this default,
     * which is how the shell-based {@code rows} check asks for a fixed grid.
     */
    private static final String[] ONE_SHOT_PAGES = {
            "gridProbe", "opencodeEntry", "recordEntry", "replayTermux", "replay",
            "selection", "symbols", "modes", "colors", "cursor", "fake",
            // These print their rows once and their checks only read them.
            // Each waits for a q, but the harness reads the grid and moves on:
            // that q is not a prompt a visible keyboard has to be up for.
            "tabs", "scroll", "edit", "graphemes", "ptyFlags",
            // The box TUI redraws only when a key reaches its getch, and its
            // check never sends one: the fills stay where the first draw put
            // them, so the IME would only crop them.
            "background",
            // A read-only pane asks for no keyboard at all.
            "log",
    };

    /** Whether {@code intent} launches a one-shot page from {@link #ONE_SHOT_PAGES}. */
    private static boolean drawsOnce(Intent intent) {
        if (intent == null) {
            return false;
        }
        for (String page : ONE_SHOT_PAGES) {
            if (intent.getBooleanExtra(page, false)) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // A page that draws once is resized by nothing, so its rows stay where
        // the demo put them; the input pages default to the IME instead.
        boolean noIme = getIntent() != null
                && getIntent().getBooleanExtra("noIme", drawsOnce(getIntent()));
        boolean parentScroll = getIntent() != null
                && getIntent().getBooleanExtra("parentScroll", false);
        IntentFilter resizes = new IntentFilter(ACTION_RESIZE);
        IntentFilter dumps = new IntentFilter(ACTION_DUMP);
        IntentFilter selections = new IntentFilter(ACTION_SELECTION);
        IntentFilter logs = new IntentFilter(ACTION_LOG);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(resizeReceiver, resizes, Context.RECEIVER_EXPORTED);
            registerReceiver(dumpReceiver, dumps, Context.RECEIVER_EXPORTED);
            registerReceiver(selectionReceiver, selections, Context.RECEIVER_EXPORTED);
            registerReceiver(logReceiver, logs, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(resizeReceiver, resizes);
            registerReceiver(dumpReceiver, dumps);
            registerReceiver(selectionReceiver, selections);
            registerReceiver(logReceiver, logs);
        }
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // No page margin: the grid and the key strip run to the edges the way
        // Termux draws them. The insets listener below still keeps them out
        // from under the status bar and the keyboard.
        int pad = 0;
        root.setPadding(0, 0, 0, 0);

        // Android 15 draws every app edge to edge, so without this the status bar
        // sits on top of the first terminal row and the status line collides with
        // the clock. Padding by the insets is what the window used to do for us.
        //
        // The IME is the other half of that: edge-to-edge means the window is not
        // resized for the keyboard any more, so without its inset the terminal
        // runs on behind the keyboard, the row the user is typing into is drawn
        // underneath it, and the only cursor in sight is the shell's own - which
        // reads as a cursor that goes up instead of down.
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left = pad;
            int top = pad;
            int right = pad;
            int bottom = pad;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                // The larger of the two: the keyboard covers the navigation bar.
                // A noIme page leaves the IME type out: padding by its inset
                // shrinks the terminal exactly like the window resize that page
                // asks not to happen, and an IME restored by the app in front
                // (Termux restores its keyboard over a launch) did that here.
                int types = android.view.WindowInsets.Type.systemBars();
                if (!noIme) {
                    types |= android.view.WindowInsets.Type.ime();
                }
                android.graphics.Insets bars = insets.getInsets(types);
                left += bars.left;
                top += bars.top;
                right += bars.right;
                bottom += bars.bottom;
            } else {
                left += insets.getSystemWindowInsetLeft();
                top += insets.getSystemWindowInsetTop();
                right += insets.getSystemWindowInsetRight();
                bottom += insets.getSystemWindowInsetBottom();
            }
            view.setPadding(left, top, right, bottom);
            return insets;
        });

        // The diagnostic status line ("termux session, 65 chars") is kept for
        // evidence, not shown: a terminal page is the grid, not a header.
        status = new TextView(this);
        status.setText("starting");
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        status.setTextIsSelectable(true);

        terminal = new TerminalView(this);
        // The id is what a consumer names the pane by: the host publishes it to
        // accessibility, so By.res() and findAccessibilityNodeInfosByViewId()
        // reach the terminal instead of falling back to its class.
        terminal.setId(R.id.output_log);
        // A clipboard image becomes a file in shared storage and its path is
        // pasted, because the program runs in Termux and cannot read this
        // app's cache.
        terminal.setImageStore(new PastedImages(this));
        root.addView(terminal, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        // Touch is the one path the accessibility tree cannot describe: a tap
        // and a long press leave the same nodes until one of them runs, and a
        // run where neither ran has to say whether the finger reached the view.
        // A listener that returns false changes nothing; it only records.
        terminal.setOnTouchListener((touched, event) -> {
            int action = event.getActionMasked();
            if (touchEvidence
                    && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP)) {
                noteTouch("view", event);
            }
            return false;
        });

        if (parentScroll) {
            // The regression check for a terminal inside a scrolling host needs
            // both sides to have somewhere to move: a fixed-height terminal with
            // history, and a page taller than the window. The log demo scrolls
            // the page down a little, so an intercepted downward drag has room
            // to pull it back and the page offset can prove who took the drag.
            int terminalHeight = Math.round(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 360, getResources().getDisplayMetrics()));
            terminal.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, terminalHeight));
            TextView filler = new TextView(this);
            filler.setText("PARENT-SCROLL-FILLER");
            int fillerHeight = Math.round(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 1200, getResources().getDisplayMetrics()));
            root.addView(filler, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, fillerHeight));
            parentScrollView = new ScrollView(this);
            parentScrollView.setFillViewport(true);
            parentScrollView.addView(root, new ScrollView.LayoutParams(
                    ScrollView.LayoutParams.MATCH_PARENT,
                    ScrollView.LayoutParams.WRAP_CONTENT));
            setContentView(parentScrollView);
        } else {
            setContentView(root);
        }

        terminal.setListener(line -> {
            writeEvidence("submitted:" + line);
            submit(line);
        });
        // Keys go to the program as they are pressed; the same path carries the
        // keyboard and the extra-keys strip, so an armed Ctrl or Alt applies to
        // either.
        terminal.setRawInput(this::typedInput);
        // The view's grid changes when the window does, which is what a keyboard
        // opening looks like from here; the pty has to be told so the program
        // redraws to the rows that are actually visible.
        terminal.setSizeListener(this::onGridResized);

        if (noIme) {
            // No requestFocus below: that is what asks the IME up, and hiding
            // it afterwards is a race a slow device loses. The first post-merge
            // emulator run is where it lost: the IME's show animation was still
            // running ten seconds after the launch, its window covered the rows
            // the selection check presses, and dispatchGesture delivered the
            // long press to the keyboard instead of the terminal. State always
            // hidden keeps the window from asking, and no focus keeps the
            // focus path from asking.
            //
            // ADJUST_NOTHING, not ADJUST_RESIZE: an IME restored by the app
            // that was foreground before this one (Termux restores its keyboard
            // over the launch) still shrinks a window that asks to resize, even
            // though this window never requested focus and is asking to hide
            // it. That is only half the shrink: the inset listener above pads
            // for the IME as well, so it leaves the IME inset out for this
            // page. An 81-row grid became 48 rows and the TerminalView kept
            // only those top rows, so the newest rows - the demo - were gone
            // before the selection check could read them. This page is a
            // display, not an input: a keyboard that is not ours must not
            // change its grid.
            terminal.setFocusable(false);
            terminal.setFocusableInTouchMode(false);
            getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                            | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
            ui.postDelayed(this::hideIme, 400);
            ui.postDelayed(this::hideIme, 1200);
        } else {
            // A terminal is the thing with the cursor: focused, so the IME and
            // `adb shell input text` land in its InputConnection without a tap.
            terminal.requestFocus();
        }

        probeForeignPrograms();

        boolean fake = getIntent() != null && getIntent().getBooleanExtra("fake", false);
        // The main screen is a Termux session; this extra asks for the app-owned
        // /system/bin/sh pty the pty checks measure instead.
        boolean shell = getIntent() != null && getIntent().getBooleanExtra("shell", false);
        boolean termux = getIntent() != null && getIntent().getBooleanExtra("termux", false);
        boolean opencode = getIntent() != null && getIntent().getBooleanExtra("opencode", false);
        boolean cursor = getIntent() != null && getIntent().getBooleanExtra("cursor", false);
        boolean colours = getIntent() != null && getIntent().getBooleanExtra("colors", false);
        boolean tui = getIntent() != null && getIntent().getBooleanExtra("tui", false);
        boolean echo = getIntent() != null && getIntent().getBooleanExtra("echo", false);
        boolean ptyFlags = getIntent() != null
                && getIntent().getBooleanExtra("ptyFlags", false);
        boolean ptyRaw = getIntent() != null
                && getIntent().getBooleanExtra("ptyRaw", false);
        boolean tabs = getIntent() != null
                && getIntent().getBooleanExtra("tabs", false);
        boolean scroll = getIntent() != null
                && getIntent().getBooleanExtra("scroll", false);
        boolean edit = getIntent() != null
                && getIntent().getBooleanExtra("edit", false);
        boolean graphemes = getIntent() != null
                && getIntent().getBooleanExtra("graphemes", false);
        boolean selectionDemo = getIntent() != null
                && getIntent().getBooleanExtra("selection", false);
        boolean log = getIntent() != null
                && getIntent().getBooleanExtra("log", false);
        // The touch log is for the check that presses a word, and a screen
        // snapshot per finger is not what typing under load should pay for.
        touchEvidence = selectionDemo;
        boolean typing = getIntent() != null
                && getIntent().getBooleanExtra("typing", false);
        boolean tuiTyping = getIntent() != null
                && getIntent().getBooleanExtra("tuiTyping", false);
        boolean tuiTypingLoad = getIntent() != null
                && getIntent().getBooleanExtra("tuiTypingLoad", false);
        boolean background = getIntent() != null
                && getIntent().getBooleanExtra("background", false);
        boolean symbols = getIntent() != null
                && getIntent().getBooleanExtra("symbols", false);
        boolean modes = getIntent() != null
                && getIntent().getBooleanExtra("modes", false);
        boolean symbolsForeground = getIntent() != null
                && getIntent().getBooleanExtra("symbolsForeground", false);
        boolean opencodeForeground = getIntent() != null
                && getIntent().getBooleanExtra("opencodeForeground", false);
        boolean recordEntry = getIntent() != null
                && getIntent().getBooleanExtra("recordEntry", false);
        boolean replayTermux = getIntent() != null
                && getIntent().getBooleanExtra("replayTermux", false);
        boolean replay = getIntent() != null
                && getIntent().getBooleanExtra("replay", false);
        boolean gridProbe = getIntent() != null
                && getIntent().getBooleanExtra("gridProbe", false);
        boolean opencodeEntry = getIntent() != null
                && getIntent().getBooleanExtra("opencodeEntry", false);
        boolean width = getIntent() != null
                && getIntent().getBooleanExtra("width", false);
        boolean widthForeground = getIntent() != null
                && getIntent().getBooleanExtra("widthForeground", false);
        sizeProbes = getIntent() == null || getIntent().getBooleanExtra("sizeProbes", true);
        if (gridProbe) {
            startGridProbe();
        } else if (opencodeEntry) {
            startOpencodeEntryHere();
        } else if (recordEntry) {
            recordEntryPage();
        } else if (replayTermux) {
            replayEntryPageInTermux();
        } else if (replay) {
            replayEntryPageHere();
        } else if (widthForeground) {
            startTuiInTermux("tui-width.py", "width test in Termux");
        } else if (width) {
            startTui("tui-width.py", "width-tui");
        } else if (ptyFlags) {
            startTui("pty-flags.py", "pty-flags");
        } else if (ptyRaw) {
            startTui("pty-raw.py", "pty-raw");
        } else if (tabs) {
            startTui("tty-tabs.py", "tty-tabs");
        } else if (scroll) {
            startTui("tty-scroll.py", "tty-scroll");
        } else if (edit) {
            startTui("tty-edit.py", "tty-edit");
        } else if (graphemes) {
            startTui("tty-graphemes.py", "tty-graphemes");
        } else if (selectionDemo) {
            startSelectionDemo();
        } else if (log) {
            startLogDemo();
        } else if (typing) {
            startTui("tty-typing.py", "tty-typing");
        } else if (tuiTypingLoad) {
            startTui("tui-typing-load.py", "tui-typing-load");
        } else if (tuiTyping) {
            startTui("tui-typing.py", "tui-typing");
        } else if (echo) {
            startTui("tui-echo.py", "echo-tui");
        } else if (background) {
            startTui("tui-bg.py", "bg-tui");
        } else if (symbols) {
            startTui("tui-symbols.py", "symbols-tui");
        } else if (symbolsForeground) {
            startSymbolsInTermux();
        } else if (opencodeForeground) {
            startOpencodeInTermux();
        } else if (modes) {
            startTui("tui-modes.py", "modes-tui");
        } else if (tui) {
            startTui("tui.py", "tui");
        } else if (colours) {
            startColourDemo();
        } else if (cursor) {
            startCursorDemo();
        } else if (fake) {
            startFake();
        } else if (opencode) {
            startTermuxSession("opencode", "opencode in a sample view", true);
        } else if (termux) {
            startTermuxSession(null, null, false);
        } else if (shell) {
            startShell();
        } else {
            // The keys a phone keyboard cannot type belong to the interactive
            // page, not to the demos whose rows are measured.
            addKeyStrip();
            startTermux();
        }
        writeEvidence("activity:created");
    }

    /** The bytes the extra-keys strip sends, as a terminal expects them. */
    private static final String KEY_ESC = "\u001b";
    private static final String KEY_TAB = "\t";
    private static final String KEY_UP = "\u001b[A";
    private static final String KEY_DOWN = "\u001b[B";
    private static final String KEY_RIGHT = "\u001b[C";
    private static final String KEY_LEFT = "\u001b[D";
    private static final String KEY_HOME = "\u001b[H";
    private static final String KEY_END = "\u001b[F";
    private static final String KEY_PG_UP = "\u001b[5~";
    private static final String KEY_PG_DOWN = "\u001b[6~";

    /** Whether the interactive page's extra-keys strip has been added. */
    private boolean keyStripAdded;
    private Button ctrlKey;
    private Button altKey;
    /** Ctrl or Alt, armed for exactly the next key. */
    private volatile boolean ctrlArmed;
    private volatile boolean altArmed;

    /**
     * The strip of keys a phone keyboard does not have.
     *
     * <p>The same set Termux's extra keys and the setup app's terminal page
     * offer: Escape, Tab and the arrows navigate a TUI, Home/End/PgUp/PgDn
     * scroll it, and Ctrl/Alt apply to the next key. Only the default
     * interactive page shows it; the demo pages' rows are measured, and a strip
     * would take rows from them.
     */
    private void addKeyStrip() {
        if (keyStripAdded || root == null) {
            return;
        }
        keyStripAdded = true;
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = keyRow();
        top.addView(terminalKey("ESC", () -> sendKey(KEY_ESC)));
        top.addView(terminalKey("/", () -> sendKey("/")));
        top.addView(terminalKey("⎘", this::pasteClipboard));
        top.addView(terminalKey("HOME", () -> sendKey(KEY_HOME)));
        top.addView(terminalKey("↑", () -> sendKey(KEY_UP)));
        top.addView(terminalKey("END", () -> sendKey(KEY_END)));
        top.addView(terminalKey("PGUP", () -> sendKey(KEY_PG_UP)));
        // The eighth key pairs with the keyboard key below, so the two rows
        // stay a grid: an equal count with equal weights aligns the columns.
        top.addView(terminalKey("⧉", this::copyScreen));

        LinearLayout bottom = keyRow();
        bottom.addView(terminalKey("↹", () -> sendKey(KEY_TAB)));
        ctrlKey = terminalKey("CTRL", () -> setCtrlArmed(!ctrlArmed));
        bottom.addView(ctrlKey);
        altKey = terminalKey("ALT", () -> setAltArmed(!altArmed));
        bottom.addView(altKey);
        bottom.addView(terminalKey("←", () -> sendKey(KEY_LEFT)));
        bottom.addView(terminalKey("↓", () -> sendKey(KEY_DOWN)));
        bottom.addView(terminalKey("→", () -> sendKey(KEY_RIGHT)));
        bottom.addView(terminalKey("PGDN", () -> sendKey(KEY_PG_DOWN)));
        bottom.addView(terminalKey("⌨", this::toggleKeyboard));

        strip.addView(top, keyRowParams());
        strip.addView(bottom, keyRowParams());
        root.addView(strip);
    }

    /** One footer key: flat, monospace and as wide as its share of the row. */
    private Button terminalKey(String label, Runnable action) {
        Button view = button(label, v -> action.run());
        view.setAllCaps(false);
        view.setTypeface(android.graphics.Typeface.MONOSPACE);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        view.setTextColor(0xFFDCDCDC);
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setMinHeight(0);
        view.setMinimumHeight(0);
        view.setPadding(0, 0, 0, 0);
        view.setBackground(keyShape(false));
        // A tap is for the terminal: taking focus here would close the IME.
        view.setFocusable(false);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        int gap = Math.max(1, dp(2));
        params.setMargins(gap, gap, gap, gap);
        view.setLayoutParams(params);
        return view;
    }

    private LinearLayout keyRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout.LayoutParams keyRowParams() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(34));
    }

    /** The fill of a key, accent-filled while a modifier waits for one key. */
    private android.graphics.drawable.GradientDrawable keyShape(boolean armed) {
        android.graphics.drawable.GradientDrawable shape =
                new android.graphics.drawable.GradientDrawable();
        shape.setColor(armed ? 0xFF2F6FB2 : 0xFF1A2028);
        shape.setCornerRadius(dp(3));
        shape.setStroke(Math.max(1, dp(1)), armed ? 0xFF5A9BD8 : 0xFF2C343D);
        return shape;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }

    private void setCtrlArmed(boolean armed) {
        ctrlArmed = armed;
        showArmed(ctrlKey, armed);
    }

    private void setAltArmed(boolean armed) {
        altArmed = armed;
        showArmed(altKey, armed);
    }

    private void showArmed(Button key, boolean armed) {
        if (key != null) {
            key.setBackground(keyShape(armed));
            key.setTextColor(armed ? 0xFFFFFFFF : 0xFFDCDCDC);
        }
    }

    /** Sends one footer key through the modifier path. */
    private void sendKey(String key) {
        if (!key.isEmpty()) {
            typedInput(key);
        }
    }

    /**
     * Sends whatever was typed, with an armed Ctrl or Alt applied to that one
     * key.
     *
     * <p>This is the path both the keyboard and the extra-keys strip use, so
     * Ctrl followed by a letter from the keyboard is the control code a normal
     * terminal sends - the thing the footer cannot do with symbols alone.
     */
    private void typedInput(String typed) {
        if (typed.isEmpty()) {
            return;
        }
        boolean ctrl = ctrlArmed;
        boolean alt = altArmed;
        if (ctrl) {
            setCtrlArmed(false);
        }
        if (alt) {
            setAltArmed(false);
        }
        String sent = typed;
        if (ctrl) {
            int code = controlCode(typed.charAt(0));
            if (code >= 0) {
                sent = (char) code + typed.substring(1);
            }
        }
        if (alt) {
            sent = KEY_ESC + sent;
        }
        typeRaw(sent);
    }

    /** The byte Ctrl turns a character into, or -1 when it leaves it alone. */
    private static int controlCode(char typed) {
        if (typed >= 'a' && typed <= 'z') {
            return typed - 'a' + 1;
        }
        if (typed >= 'A' && typed <= 'Z') {
            return typed - 'A' + 1;
        }
        switch (typed) {
            case ' ':
            case '@':
                return 0;
            case '[':
                return 27;
            case '\\':
                return 28;
            case ']':
                return 29;
            case '^':
                return 30;
            case '_':
                return 31;
            case '?':
                return 127;
            default:
                return -1;
        }
    }

    /** Copies the screen's text, the way the terminal's copy-all action does. */
    private void copyScreen() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard == null || terminal == null) {
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("terminal screen",
                terminal.screenText()));
    }

    /**
     * Pastes the clipboard through the view.
     *
     * <p>An image is saved to shared storage and its path is pasted, which is
     * how Freebuff and opencode attach a screenshot copied on the phone. Text
     * goes through {@link TerminalView#paste(String)}, so a program that asked
     * for bracketed paste receives one block instead of keystrokes.
     */
    private void pasteClipboard() {
        if (terminal != null) {
            terminal.pasteFromClipboard();
        }
    }

    /** Shows or hides the keyboard, which covers rows a full-screen program draws on. */
    private void toggleKeyboard() {
        InputMethodManager ime = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (ime == null || terminal == null) {
            return;
        }
        if (terminal.hasFocus()) {
            ime.hideSoftInputFromWindow(terminal.getWindowToken(), 0);
            terminal.clearFocus();
        } else {
            terminal.requestFocus();
            ime.showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    /** Takes focus away from the terminal and hides the IME, for a measured grid. */
    private void hideIme() {
        if (terminal == null) {
            return;
        }
        terminal.clearFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(terminal.getWindowToken(), 0);
        }
    }

    /**
     * Records a touch that reached the window or the view, in the evidence and
     * in logcat. The two lines are what tell a run that selected nothing
     * whether the finger was never injected, was delivered to another window,
     * or was delivered and then lost inside this one.
     */
    private void noteTouch(String where, MotionEvent event) {
        boolean down = event.getActionMasked() == MotionEvent.ACTION_DOWN;
        String line = "touch:" + where + ":" + (down ? "down" : "up")
                + " x=" + Math.round(event.getX())
                + " y=" + Math.round(event.getY())
                + " held=" + (event.getEventTime() - event.getDownTime())
                + " window=" + hasWindowFocus()
                + " view=" + (terminal != null && terminal.hasFocus());
        writeEvidence(line);
        Log.i(TAG, line);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (touchEvidence
                && (event.getActionMasked() == MotionEvent.ACTION_DOWN
                || event.getActionMasked() == MotionEvent.ACTION_UP)) {
            noteTouch("window", event);
        }
        return super.dispatchTouchEvent(event);
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (touchEvidence) {
            writeEvidence("window:focus " + focused);
            Log.i(TAG, "window:focus " + focused);
        }
    }

    /** Resizes the terminal to a fraction of the window, the way the keyboard does. */
    private final BroadcastReceiver resizeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context from, Intent intent) {
            float fraction = intent == null ? 0f : intent.getFloatExtra("resize_fraction", 0f);
            if (fraction <= 0f) {
                return;
            }
            writeEvidence("resize:" + fraction);
            pinTerminalHeight(fraction);
        }
    };

    /** Writes the snapshot a check asked for, with the cursor where it is. */
    private final BroadcastReceiver dumpReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context from, Intent intent) {
            writeEvidence("dump cursor=" + (terminal == null ? "?" : terminal.cursor()));
        }
    };

    /**
     * The read-only log page: a growing transcript with no prompt and no IME.
     *
     * <p>It appends one line at a time so the lines are whole from the first
     * frame, starts a history deep enough for a fling, and keeps appending so a
     * check can scroll up and watch output arrive under the reader. The timer is
     * pausable so the copy check is not racing it.
     */
    private void startLogDemo() {
        logMode = true;
        status.setText("read-only log");
        terminal.setReadOnly(true);
        float textSizeSp = getIntent() == null ? 0f
                : getIntent().getFloatExtra("logTextSp", 0f);
        if (textSizeSp > 0f) {
            // The default stays 9sp for a live terminal; a read-only pane may
            // ask for the size of the page's other text instead.
            terminal.setTextSizeSp(textSizeSp);
        }
        terminal.setHistoryLimit(400);
        terminal.clear();
        ui.postDelayed(() -> {
            if (parentScrollView != null) {
                // Start the page away from its top so a downward drag has room
                // to move it; the regression is that the terminal must not let
                // it. The layout has settled by the time the demo draws.
                int offset = Math.round(TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP, 100,
                        getResources().getDisplayMetrics()));
                parentScrollView.scrollTo(0, offset);
            }
            for (int i = 0; i < 120; i++) {
                appendLogLine();
            }
            if (getIntent() != null && getIntent().getBooleanExtra("logWide", false)) {
                appendLogWideLine();
            }
            writeEvidence("log:drawn lines=" + logLine
                    + " readOnly=" + terminal.isReadOnly());
            logPaused = false;
            ui.removeCallbacks(logTick);
            ui.postDelayed(logTick, 300);
        }, 400);
    }

    /** One line of the demo log: a stable word, then a status, every tenth green. */
    private void appendLogLine() {
        logLine++;
        String line = "LOG-" + String.format(java.util.Locale.US, "%06d", logLine)
                + " tick status=ok";
        if (logLine % 10 == 0) {
            terminal.appendLine("\u001b[32m" + line + "\u001b[0m");
        } else {
            terminal.appendLine(line);
        }
    }

    /**
     * Appends a line that fits the default 80-column grid but not a readable
     * 13sp one, so the text-size check can see it wrap at the new width.
     */
    private void appendLogWideLine() {
        StringBuilder line = new StringBuilder("WIDE-");
        for (int i = 0; i < 66; i++) {
            line.append('W');
        }
        terminal.appendLine(line);
        writeEvidence("log:wide length=" + line.length());
    }

    /** The log's growth timer; a write of its state every fifth line. */
    private final Runnable logTick = new Runnable() {
        @Override
        public void run() {
            if (!logMode || logPaused) {
                return;
            }
            appendLogLine();
            logTicks++;
            if (logTicks % 5 == 0) {
                writeEvidence("log:appended " + logFields());
            }
            ui.postDelayed(this, 300);
        }
    };

    /** The fields a log check reads: scroll, follow, read-only, IME and page answers. */
    private String logFields() {
        boolean connection = terminal.onCreateInputConnection(
                new android.view.inputmethod.EditorInfo()) != null;
        return "line=" + logLine
                + " scroll=" + terminal.scrollOffset()
                + " following=" + terminal.isFollowingOutput()
                + " readOnly=" + terminal.isReadOnly()
                + " textEditor=" + terminal.onCheckIsTextEditor()
                + " inputConnection=" + connection
                + " grid=" + gridCols + "x" + gridRows
                + " height=" + terminal.getHeight()
                + " parentY=" + (parentScrollView == null ? 0 : parentScrollView.getScrollY());
    }

    /**
     * Reports a fitted log pane after the parent has applied the new height.
     *
     * <p>A layout is a frame away, so the report waits for the view to reach the
     * height {@link TerminalView#fitContentHeight(int)} asked for and then
     * re-feeds the rows the shrink dropped, as the API's callers do.
     */
    private void finishLogFit(String text, boolean changed, int wanted, int max, int tries) {
        if (changed && terminal.getHeight() != wanted && tries > 0) {
            terminal.postDelayed(
                    () -> finishLogFit(text, true, wanted, max, tries - 1), 50);
            return;
        }
        if (changed) {
            terminal.clear();
            if (!text.isEmpty()) {
                terminal.append(text);
            }
        }
        writeEvidence("log:fit changed=" + changed + " max=" + max + " " + logFields());
    }

    /** Drives the log page from adb; see {@link #ACTION_LOG}. */
    private final BroadcastReceiver logReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context from, Intent intent) {
            if (terminal == null || intent == null) {
                return;
            }
            String action = intent.getStringExtra("logAction");
            if ("pause".equals(action)) {
                logPaused = true;
                ui.removeCallbacks(logTick);
                writeEvidence("log:paused " + logFields());
            } else if ("resume".equals(action)) {
                logPaused = false;
                ui.removeCallbacks(logTick);
                ui.postDelayed(logTick, 300);
                writeEvidence("log:resumed " + logFields());
            } else if ("append".equals(action)) {
                int count = Math.max(1, intent.getIntExtra("logCount", 10));
                for (int i = 0; i < count; i++) {
                    appendLogLine();
                }
                writeEvidence("log:appended-now " + logFields());
            } else if ("scrollBottom".equals(action)) {
                terminal.scrollToBottom();
                writeEvidence("log:scroll-bottom " + logFields());
            } else if ("clear".equals(action)) {
                terminal.clear();
                logLine = 0;
                writeEvidence("log:cleared " + logFields());
            } else if ("textSize".equals(action)) {
                float sp = intent.getFloatExtra("logTextSp", 13f);
                terminal.setTextSizeSp(sp);
                writeEvidence("log:text-size sp=" + sp
                        + " chars=" + terminal.screenText().length()
                        + " " + logFields());
            } else if ("fit".equals(action)) {
                int max = intent.getIntExtra("logMaxHeight", 0);
                if (max <= 0) {
                    max = getResources().getDisplayMetrics().heightPixels;
                }
                // A weighted child is measured back to the leftover space, so
                // a fixed height only takes effect once the weight is gone.
                LinearLayout.LayoutParams params =
                        (LinearLayout.LayoutParams) terminal.getLayoutParams();
                params.weight = 0f;
                terminal.setLayoutParams(params);
                // The shrink drops the rows above the new grid into history;
                // feed them again once the view has its fitted height, as the
                // API's callers do, so the visible pane still holds the log.
                String text = terminal.screenText();
                boolean changed = terminal.fitContentHeight(max);
                finishLogFit(text, changed, params.height, max, 20);
            } else {
                writeEvidence("log:state " + logFields());
            }
        }
    };

    /** Reports or copies what the touch selection chose. */
    private final BroadcastReceiver selectionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context from, Intent intent) {
            if (terminal == null || intent == null) {
                return;
            }
            String action = intent.getStringExtra("selectionAction");
            // A copy is only readable by the app the system considers focused,
            // so an empty clipboard can mean no focus rather than no text.
            writeEvidence("selection:focus window=" + hasWindowFocus()
                    + " view=" + terminal.hasFocus());
            if ("copy".equals(action)) {
                boolean copied = terminal.copySelection();
                writeEvidence("selection:copy scroll=" + terminal.scrollOffset()
                        + " copied=" + copied
                        + " selected=" + base64(terminal.selectedText())
                        + " clipboard=" + base64(readClipboard()));
            } else if ("copy-all".equals(action)) {
                String all = terminal.screenText();
                ClipboardManager clipboard = (ClipboardManager) getSystemService(
                        CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("terminal screen", all));
                }
                writeEvidence("selection:copy-all scroll=" + terminal.scrollOffset()
                        + " clipboard=" + base64(readClipboard()));
            } else {
                writeEvidence("selection:state scroll=" + terminal.scrollOffset()
                        + " has=" + terminal.hasSelection()
                        + " selected=" + base64(terminal.selectedText()));
            }
        }
    };

    /**
     * Shortens the terminal view, and leaves every other window alone.
     *
     * <p>The grid follows the view and the pty follows the grid, which is the
     * whole resize path; the display's own size is never part of it.
     */
    private void pinTerminalHeight(float fraction) {
        if (terminal == null) {
            return;
        }
        int window = root != null && root.getHeight() > 0
                ? root.getHeight()
                : getResources().getDisplayMetrics().heightPixels;
        LinearLayout.LayoutParams params =
                (LinearLayout.LayoutParams) terminal.getLayoutParams();
        // A weighted view is given whatever space is left, so a height on its own
        // would be measured and then ignored; take the weight away first.
        params.weight = 0f;
        params.height = Math.max(1, Math.round(window * fraction));
        terminal.setLayoutParams(params);
        terminal.requestLayout();
    }

    private Button button(String label, android.view.View.OnClickListener click) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        button.setOnClickListener(click);
        return button;
    }

    /**
     * Starts a program in a pty this app owns and pumps it into the view.
     *
     * <p>{@code onFirstOutput} runs on the UI thread once, with the first bytes
     * the program printed: the shell has a reader and has shown it is alive,
     * which is the moment a probe written into the pty can no longer sit in the
     * input buffer.
     *
     * <p>False when {@code forkpty} failed, so a caller can say why rather than
     * showing an empty screen.
     */
    private boolean startPty(String[] argv, String[] environment, String home,
            int cols, int rows, Runnable onFirstOutput) {
        int[] pid = new int[1];
        int fd = Pty.start(argv, environment, home, cols, rows, pid);
        if (fd < 0) {
            status.setText("forkpty failed: " + fd);
            writeEvidence("forkpty:failed:" + fd);
            return false;
        }
        master = fd;
        writeEvidence("pty:master-fd:" + fd + " pid:" + pid[0]);
        AtomicBoolean first = new AtomicBoolean(true);
        Thread reader = new Thread(() -> {
            byte[] buffer = new byte[8192];
            int count;
            while (master >= 0 && (count = Pty.read(master, buffer)) > 0) {
                Log.i(TAG, "read " + count + " bytes");
                String chunk = new String(buffer, 0, count, StandardCharsets.UTF_8);
                if (chunk.isEmpty()) {
                    break;
                }
                boolean ready = first.getAndSet(false);
                ui.post(() -> {
                    transcript.append(chunk);
                    terminal.feed(chunk);
                    status.setText("pty open, " + transcript.length() + " chars");
                    if (ready && onFirstOutput != null) {
                        onFirstOutput.run();
                    }
                });
            }
            ui.post(() -> status.setText("pty closed"));
            writeEvidence("pty:closed");
        }, "pty-reader");
        reader.setDaemon(true);
        reader.start();
        return true;
    }

    /**
     * Runs an interactive curses TUI in the Termux session.
     *
     * <p>Python and curses are in Termux, not in /system/bin, so the program runs
     * in the session rather than in an app-owned pty - and the view is fed the
     * same bytes opencode produces. Its source arrives as base64 on the session's
     * own input, because an app cannot write into Termux's home. Keys are the
     * one-character lines a service submits: `n`, `p`, `t`, `q` for the box TUI,
     * a word and Enter for the echo TUI.
     *
     * @param asset the program's source in this app's assets
     * @param tag   the evidence prefix, so a test can wait for the TUI it started
     */
    private void startTui(String asset, String tag) {
        String script = readAsset(asset);
        if (script == null) {
            startFake();
            return;
        }
        String launch = "python3 -c \"import base64;exec(base64.b64decode('"
                + Base64.encodeToString(script.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP)
                + "'))\"";
        termuxMode = true;
        sawOutput = false;
        live = new LiveStream();
        int port = live.open(chunk -> {
            sawOutput = true;
            ui.post(() -> {
                transcript.append(chunk);
                terminal.feed(chunk);
                status.setText("curses tui, " + transcript.length() + " chars");
            });
        });
        int control = live.openControl();
        writeEvidence("termux:port:" + port + " control:" + control);
        if (port == 0) {
            status.setText("no loopback port");
            return;
        }
        writeEvidence("termux:command:" + TermuxSession.wrap(port, control, "bash -i"));
        try {
            TermuxSession.start(this, port, control, "bash -i", "curses TUI");
        } catch (RuntimeException refused) {
            writeEvidence("termux:start-failed:" + refused);
            status.setText("Termux refused: " + refused.getMessage());
        }
        Thread driver = new Thread(() -> {
            for (int i = 0; i < 80 && !live.connected(); i++) {
                sleep(100);
            }
            writeEvidence("termux:connected:" + live.connected());
            if (!live.connected()) {
                return;
            }
            awaitFirstOutput();
            submit(launch);
            writeEvidence(tag + ":started");
            for (int i = 0; i < 30; i++) {
                sleep(1500);
                writeEvidence("dump cursor=" + terminal.cursor());
            }
        }, "tui-driver");
        driver.setDaemon(true);
        driver.start();
    }

    /**
     * Waits until the view's screen holds `needle`, up to `millis`.
     *
     * <p>The session's own answer is the signal, so the demo's next line follows
     * the one it depends on instead of a guessed delay. The delays this replaces
     * were 1.5 s, 1.2 s and 4.5 s of the session checks' time, and the last of
     * them was still guessing: three ticks arrive in about three seconds.
     */
    private boolean awaitScreenText(String needle, long millis) {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            if (terminal != null && terminal.screenText().contains(needle)) {
                return true;
            }
            sleep(100);
        }
        return false;
    }

    /**
     * Waits for the session's first output, up to two seconds.
     *
     * <p>This is what the fixed 1.5 s stood in for: an interactive shell prints
     * its prompt when it is ready to read, which is the moment a submit is safe,
     * and it is usually a few hundred milliseconds after the socket connects.
     */
    private void awaitFirstOutput() {
        for (int i = 0; i < 20 && !sawOutput; i++) {
            sleep(100);
        }
        writeEvidence("termux:first-output:" + sawOutput);
    }

    /**
     * Runs the entry-page TUI in a foreground Termux session, not in this view.
     *
     * <p>It is the same script the `symbols` extra feeds to this view, executed
     * by Termux's own emulator: a screenshot of it is what a Termux user sees,
     * so the miniature and opencode can be compared in one renderer.
     */
    private void startSymbolsInTermux() {
        startTuiInTermux("tui-symbols.py", "symbols in Termux");
    }

    /** Runs one of this sample's TUI assets in a foreground Termux session. */
    private void startTuiInTermux(String asset, String label) {
        String script = readAsset(asset);
        if (script == null) {
            startFake();
            return;
        }
        String command = "python3 -c \"import base64;exec(base64.b64decode('"
                + Base64.encodeToString(script.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP)
                + "'))\"";
        startTermuxForeground(command, label);
    }

    /**
     * opencode itself, in a foreground Termux session.
     *
     * <p>A fresh home keeps the real one's session list out of the picture: the
     * entry page is what is being looked at, not whatever was open last.
     */
    private void startOpencodeInTermux() {
        String dir = "/data/data/com.termux/files/home/.opencode-page";
        startTermuxForeground("clear; mkdir -p " + dir
                + " && HOME=" + dir + " XDG_CONFIG_HOME=" + dir + "/config"
                + " XDG_DATA_HOME=" + dir + "/data opencode", "opencode entry page");
    }

    /** Termux's own external files dir: both Termux and adb can read it. */
    private static final String TERMUX_FILES =
            "/sdcard/Android/data/com.termux/files";
    /** A fresh home, so opencode shows its entry page, not a session list. */
    private static final String ENTRY_HOME =
            "/data/data/com.termux/files/home/.opencode-page";

    /**
     * Records opencode's entry page as the bytes its pty produced.
     *
     * <p>{@code script} puts opencode on a pty of its own while Termux draws the
     * same bytes it forwards, and it writes them to a typescript. The size is
     * taken from the pty at the same moment, so a replay can be given the grid
     * the page was drawn for. A fresh home makes the page what is drawn, not the
     * window's last session.
     */
    private void recordEntryPage() {
        String home = "/data/data/com.termux/files/home/.opencode-page80";
        // Its own managed-service port: a second opencode on the port the
        // running session owns exits before it draws anything.
        String env = "env HOME=" + home + " XDG_CONFIG_HOME=" + home
                + "/config XDG_DATA_HOME=" + home + "/data";
        String command = "sleep 5; mkdir -p " + home + " " + TERMUX_FILES
                + "; stty size > " + TERMUX_FILES + "/opencode-grid.txt"
                + "; " + env + " opencode service set port 53112 >/dev/null 2>&1"
                + "; script -q -f -c \"" + env + " opencode\" "
                + TERMUX_FILES + "/opencode-typescript.bin; sleep 600";
        startTermuxForeground(command, "record opencode entry page");
    }

    /**
     * Publishes the pty's grid every two seconds, for measuring a `wm size`
     * change: the pty's answer is the grid the renderer actually has.
     */
    private void startGridProbe() {
        String command = "sleep 3; stty -echo; for i in $(seq 1 90); do stty size > "
                + TERMUX_FILES + "/probe-grid.txt; sleep 2; done";
        startTermuxForeground(command, "grid probe");
    }

    /**
     * opencode's entry page, live, drawn by {@link TerminalView} at the grid the
     * view reports. A fresh home and a managed-service port of its own keep the
     * running session out of both the picture and the port.
     */
    private void startOpencodeEntryHere() {
        String home = "/data/data/com.termux/files/home/.opencode-page-live80";
        String env = "env HOME=" + home + " XDG_CONFIG_HOME=" + home
                + "/config XDG_DATA_HOME=" + home + "/data";
        String command = "mkdir -p " + home + "; " + env
                + " opencode service set port 53114 >/dev/null 2>&1; " + env + " opencode";
        startTermuxSession(command, "opencode entry in sample view", true);
    }

    /**
     * Replays the recorded bytes in Termux, after a pause that lets the keyboard
     * be dismissed: a resize after the replay would move rows the bytes placed.
     */
    private void replayEntryPageInTermux() {
        // Echo off before the bytes: the stream asks the terminal questions
        // (DA, cursor position, OSC colours) and a live terminal answers; with
        // echo on, the pty draws those answers as text over the page it is
        // replaying, which is an artifact of the replay, not of the page.
        String command = "sleep 5; stty -echo; stty size > " + TERMUX_FILES
                + "/replay-grid.txt; cat " + TERMUX_FILES
                + "/opencode-stream.bin; sleep 600";
        startTermuxForeground(command, "replay opencode entry page");
    }

    /** The same recorded bytes, fed to {@link TerminalView} instead of Termux. */
    private void replayEntryPageHere() {
        File file = new File(getExternalFilesDir(null), "opencode-stream.bin");
        if (!file.isFile()) {
            writeEvidence("replay:missing:" + file);
            status.setText("no recorded stream");
            return;
        }
        String stream;
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            stream = out.toString(StandardCharsets.UTF_8.name());
        } catch (IOException failed) {
            writeEvidence("replay:failed:" + failed);
            return;
        }
        status.setText("replaying " + stream.length() + " chars");
        final String bytes = stream;
        // After layout: the view fits its grid in onSizeChanged, and a feed
        // before that would be copied into a smaller one.
        ui.postDelayed(() -> {
            terminal.feed(bytes);
            writeEvidence("replay:drawn " + bytes.length() + " chars");
        }, 1200);
    }

    private void startTermuxForeground(String command, String label) {
        writeEvidence("termux:foreground:" + command);
        status.setText("opening a Termux session");
        try {
            TermuxSession.startForeground(this, command, label);
        } catch (RuntimeException refused) {
            writeEvidence("termux:start-failed:" + refused);
            status.setText("Termux refused: " + refused.getMessage());
        }
    }

    /** Reads an asset as text; null when it is not in the APK. */
    private String readAsset(String name) {
        try (java.io.InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (IOException failed) {
            writeEvidence("asset:failed:" + name + ":" + failed);
            return null;
        }
    }

    private void startShell() {
        // A real terminal: the shell echoes typing at its own cursor.
        terminal.setDirectInput(true);
        String home = getFilesDir().getAbsolutePath();
        // `/system/bin/sh` (mksh) sources /system/etc/mkshrc, which sets a prompt
        // that carries the working directory, so the PS1 put in the environment is
        // overwritten and the `$` ends up at the end of a long path instead of at
        // the start of the line. ENV replaces that rc for an interactive shell.
        String rc = writeShellRc(home);
        String[] environment = {
                "TERM=xterm-256color",
                "HOME=" + home,
                "PATH=/system/bin:/system/xbin:/vendor/bin",
                "ENV=" + rc,
                "PS1=$ ",
        };
        if (!startPty(new String[] { "/system/bin/sh" }, environment, home, 80, 24,
                this::startShellProbes)) {
            startFake();
            return;
        }

        // Snapshots, not only at events: the shell's answers to the probes above
        // arrive between them, and a log that only records events is a log the
        // tests cannot read the pty's state from.
        for (int i = 0; i < 8; i++) {
            ui.postDelayed(() -> writeEvidence("dump cursor=" + terminal.cursor()),
                    1500 + i * 3000L);
        }
    }

    /**
     * Types the shell probes, starting from the shell's own first output.
     *
     * <p>The first write used to be 700 ms after {@code forkpty}, a bet that a
     * cold emulator's mksh would be at its prompt by then. When it was not, the
     * four lines were written together and the shell echoed all of them before
     * running any: the evidence held `stdin-is-tty` from the echo while
     * {@code tty}'s answer was still one read away. The clock starts when the
     * shell has printed something instead, and the gaps are the ones the probes
     * always had.
     */
    private void startShellProbes() {
        // Each line fits the 80 columns the pty is told it has. mksh's line
        // editor does not wrap a long input: it repaints the row scrolled, with a
        // `<` marker at the right margin, which leaves the command half missing
        // and a stray `<` in the grid. The probes used to be one 160-character
        // line, and every reader of that screen saw exactly that.
        type("tty");
        ui.postDelayed(() -> type("[ -t 0 ] && echo stdin-is-tty"), 200);
        ui.postDelayed(() -> type("[ -t 1 ] && echo stdout-is-tty"), 400);
        ui.postDelayed(() -> type("echo size-now=$(stty size)"), 600);
        ui.postDelayed(() -> type("trap 'echo SIGWINCH-arrived; "
                + "echo size-after=$(stty size)' WINCH"), 800);
        ui.postDelayed(() -> type("echo still-alive; stty size"), 2800);
        // `--ez sizeProbes false` leaves the size questions to the caller: a
        // service typing its own at the same moment interleaves on the pty, and
        // a fixed number of timed probes runs out while a test is still resizing.
        if (sizeProbes) {
            for (int i = 0; i < 6; i++) {
                ui.postDelayed(() -> type("echo size-now=$(stty size)"),
                        5000 + i * 3000L);
            }
        }
    }

    /**
     * Records whether this app can run programs it does not own: Termux's shell,
     * a system binary, and a copy of a binary inside this app's own data dir.
     *
     * <p>The last one is the interesting one for "inline pty": Android 10 stopped
     * apps targeting 29 or later from executing files in their writable home
     * directory, which is why Termux still ships with targetSdk 28.
     */
    private void probeForeignPrograms() {
        record("/data/data/com.termux/files/usr/bin/bash");
        record("/system/bin/sh");
        File copy = new File(getFilesDir(), "sh-copy");
        try (java.io.InputStream in = new java.io.FileInputStream("/system/bin/sh")) {
            try (FileOutputStream out = new FileOutputStream(copy)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) > 0) {
                    out.write(buffer, 0, count);
                }
            }
            copy.setExecutable(true, true);
        } catch (IOException e) {
            writeEvidence("copy:failed:" + e.getMessage());
        }
        record(copy.getAbsolutePath());
    }

    private void record(String path) {
        int[] result = Pty.probeExec(path);
        writeEvidence("exec:" + path + " access=" + errnoName(result[0])
                + " stat=" + errnoName(result[1]) + " exec=" + errnoName(result[2]));
    }

    private static String errnoName(int code) {
        switch (code) {
            case 0:
                return "ok(0)";
            case 1:
                return "EPERM(1)";
            case 2:
                return "ENOENT(2)";
            case 13:
                return "EACCES(13)";
            default:
                return "errno-" + code;
        }
    }

    /**
     * A real Termux session, driven through Termux's external-command service
     * and a loopback socket.
     *
     * <p>Termux owns the pty - this app cannot have it - so the terminal here is
     * fed by the same bytes the WebView page receives today, and this view is
     * what turns them into accessibility nodes and announcements.
     */
    private void startTermuxSession(String command, String label, boolean tui) {
        startTermuxSession(command, label, tui, true);
    }

    /**
     * The main screen: a fresh interactive Termux session in this view.
     *
     * <p>No demo driver types into it, so the screen is the shell's prompt and
     * whatever the user runs. A device without Termux, or without the
     * RUN_COMMAND grant, falls back to the app-owned pty so the sample still
     * starts instead of showing a dead window.
     */
    private void startTermux() {
        status.setText("opening a Termux session");
        if (!startTermuxSession(null, "inline terminal sample", false, false)) {
            writeEvidence("termux:fallback:app-owned-pty");
            startShell();
        }
    }

    /**
     * The same session, with the scripted driver optional.
     *
     * <p>The driver is what makes {@code --ez termux true} a measured demo -
     * probes, ticks and snapshots. The default page points the view at a shell
     * instead, so it asks for the session without one.
     *
     * @return false when no port could be opened or Termux refused the command
     */
    private boolean startTermuxSession(String command, String label, boolean tui,
            boolean drive) {
        // A real terminal: the program echoes typing at its own cursor.
        terminal.setDirectInput(true);
        termuxMode = true;
        sawOutput = false;
        live = new LiveStream();
        int port = live.open(chunk -> {
            sawOutput = true;
            ui.post(() -> {
                transcript.append(chunk);
                terminal.feed(chunk);
                status.setText("termux session, " + transcript.length() + " chars");
            });
        });
        int control = live.openControl();
        writeEvidence("termux:port:" + port + " control:" + control);
        if (port == 0) {
            status.setText("no loopback port");
            return false;
        }
        // Recorded before it is sent: when a session never connects back, the
        // wrapper is the only thing worth looking at, and it has to be checked
        // outside the app (`bash -n` on this line).
        writeEvidence("termux:command:" + TermuxSession.wrap(port, control,
                command == null ? "bash -i" : command));
        try {
            if (command == null) {
                TermuxSession.start(this, port, control, "bash -i", label == null
                        ? "inline terminal sample" : label);
            } else {
                TermuxSession.start(this, port, control, command, label);
            }
        } catch (RuntimeException refused) {
            // Termux's run-command service is guarded by its own permission, so
            // a missing grant throws here rather than in Termux.
            writeEvidence("termux:start-failed:" + refused);
            status.setText("Termux refused: " + refused.getMessage());
            return false;
        }
        if (!drive) {
            return true;
        }

        Thread driver = new Thread(() -> {
            for (int i = 0; i < 80 && !live.connected(); i++) {
                sleep(100);
            }
            writeEvidence("termux:connected:" + live.connected());
            if (!live.connected()) {
                return;
            }
            if (tui) {
                // A TUI draws when it is ready and keeps redrawing; give it time,
                // then record the screen as the view has it. Nothing is typed:
                // opencode's composer is not a shell prompt.
                sleep(14_000);
                writeEvidence("opencode:drawn");
                sleep(6_000);
                writeEvidence("opencode:still-drawn");
                return;
            }
            awaitFirstOutput();
            // What the session thinks it is, answered by the session itself.
            submit("tty; [ -t 0 ] && echo session-stdin-is-tty; "
                    + "[ -t 1 ] && echo session-stdout-is-tty; echo size=$(stty size)");
            awaitScreenText("session-stdout-is-tty", 5000);
            submit("echo TERMUX-SESSION-OK");
            awaitScreenText("TERMUX-SESSION-OK", 5000);
            // Output arriving with nobody typing: the case a screen reader has
            // to hear about while the user sits still.
            submit("for i in 1 2 3; do echo TICK-$i; sleep 1; done");
            awaitScreenText("TICK-3", 8000);
            writeEvidence("termux:after-ticks");
            // Keeps asking the session what size it has, so a resize from the
            // app side is visible in the evidence as a changed answer - and keeps
            // taking snapshots either way, because output the service types in
            // only reaches the evidence through one.
            //
            // `--ez sizeProbes false` stops the questions, not the snapshots: a
            // submit from the app at the same moment as a submit from the service
            // interleaves on the socket, and the shell runs one mangled line
            // instead of two.
            for (int i = 0; i < 8; i++) {
                sleep(3000);
                if (sizeProbes) {
                    submit("echo size-now=$(stty size)");
                    sleep(600);
                }
                writeEvidence("termux:snapshot");
            }
        }, "termux-driver");
        driver.setDaemon(true);
        driver.start();
        return true;
    }

    /**
     * The view has a new grid: give the same size to whatever owns the pty.
     *
     * <p>Two mechanisms, one cause. An app-owned pty takes `ioctl(TIOCSWINSZ)` on
     * the master; a Termux-owned one takes `stty` from inside Termux, over the
     * control port. Both end with the program getting SIGWINCH and redrawing.
     */
    private void onGridResized(int cols, int rows) {
        gridCols = cols;
        gridRows = rows;
        writeEvidence("grid:" + cols + "x" + rows);
        if (termuxMode) {
            LiveStream stream = live;
            if (stream != null) {
                stream.sendControl(cols + " " + rows);
            }
            return;
        }
        int fd = master;
        if (fd >= 0) {
            int result = Pty.resize(fd, cols, rows);
            writeEvidence("pty:grid-resize:" + result + " " + cols + "x" + rows);
        }
    }

    /** Keys for a full-screen program: the same terminal, without the newline. */
    private void typeRaw(String text) {
        if (text.isEmpty()) {
            return;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (termuxMode) {
            LiveStream stream = live;
            if (stream != null) {
                stream.send(bytes);
            }
            return;
        }
        int fd = master;
        if (fd >= 0) {
            Pty.write(fd, bytes, bytes.length);
        }
    }

    /** One submitted line, to whichever terminal this activity is running. */
    private void submit(String line) {
        if (termuxMode) {
            LiveStream stream = live;
            if (stream != null) {
                stream.send((line + "\r").getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        type(line);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException done) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The rc an interactive {@code /system/bin/sh} sources in place of its own.
     *
     * <p>Without it the prompt is the shell's default, which begins with the
     * current directory: `/data/data/.../files $ `. A one-character prompt is
     * shorter to read, and it is what the synthetic prompt row in the view already
     * looks like.
     */
    private String writeShellRc(String home) {
        File rc = new File(home, ".shrc");
        try (FileOutputStream out = new FileOutputStream(rc)) {
            out.write("PS1='$ '\nPS2='> '\n".getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // An unwritable home only means the shell's default prompt.
        }
        return rc.getAbsolutePath();
    }

    /**
     * Feeds SGR sequences with their text, at addresses a test can find again.
     *
     * <p>The picture is the evidence here: the rows say the escapes were
     * consumed, and a screenshot says which colours reached the pixels.
     */
    private void startColourDemo() {
        status.setText("colour demo");
        ui.postDelayed(() -> {
            terminal.feed("\u001b[2J");
            terminal.feed("\u001b[3;3H\u001b[31mRED-TEXT\u001b[0m");
            terminal.feed("\u001b[3;20H\u001b[32mGREEN-TEXT\u001b[0m");
            terminal.feed("\u001b[4;3H\u001b[1;34mBRIGHT-BLUE\u001b[0m");
            terminal.feed("\u001b[5;3H\u001b[38;5;208mORANGE-256\u001b[0m");
            terminal.feed("\u001b[6;3Hplain-after-reset");
            writeEvidence("cursor:colors cursor=" + terminal.cursor());
        }, 700);
    }

    /**
     * Fills the scrollback with known rows, and ends on the two rows the touch
     * check long-presses and drags between.
     *
     * <p>Fed through {@link TerminalView#feed} like a pty's bytes, so the check
     * exercises the same wrap, history and selection path without a program's
     * timing in between. The last two lines are deliberately ordinary words on
     * adjacent rows: a word press has a visible start, and a handle drag has a
     * neighbour to extend to.
     */
    private void startSelectionDemo() {
        status.setText("selection demo");
        ui.postDelayed(() -> {
            terminal.feed("\u001b[2J");
            // More rows than the view can show, so the fling has scrollback to
            // move: the demo used to write forty, which fit on the eighty-row
            // grid of a tall emulator and made "the fling scrolled" impossible
            // there while it passed on a phone's twenty-four rows.
            int history = Math.max(60, gridRows + 20);
            for (int i = 1; i <= history; i++) {
                terminal.feed("SELECTION-HISTORY-" + i + " filler\r\n");
            }
            terminal.feed("COPY-ONE first second\r\n");
            terminal.feed("COPY-TWO third fourth\r\n");
            terminal.feed("SELECTION-BOTTOM end\r\n");
            writeEvidence("selection:drawn rows=" + gridRows + " history=" + history);
        }, 500);
    }

    private static String base64(String text) {
        return Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP);
    }

    /** What the clipboard holds, for the evidence beside what was copied. */
    private String readClipboard() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip()) {
            return "";
        }
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            return "";
        }
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        return text == null ? "" : text.toString();
    }

    /**
     * Feeds the escape sequences a program uses to move the cursor, one step at a
     * time, and records the grid and the cursor after each.
     *
     * <p>Same path as the pty: bytes into {@link TerminalView#feed}. The order is
     * known here, so a test can assert where every jump landed without a program's
     * timing in the way.
     */
    private void startCursorDemo() {
        status.setText("cursor demo");
        ui.postDelayed(() -> step("absolute",
                "\u001b[2J\u001b[3;3HAA\u001b[5;7HBB\u001b[1;1HCC"), 500);
        ui.postDelayed(() -> step("relative",
                "\u001b[3;3H\u001b[2A\u001b[4CDD"), 1300);
        ui.postDelayed(() -> step("column-row",
                "\u001b[4d\u001b[10GEE"), 2100);
        ui.postDelayed(() -> step("save-restore",
                "\u001b[s\u001b[6;2HX\u001b[uFF"), 2900);
        ui.postDelayed(() -> step("judge", ""), 3500);
        ui.postDelayed(() -> step("alternate",
                "\u001b[?1049h\u001b[2;5HTUI"), 4300);
        ui.postDelayed(() -> step("main-again", "\u001b[?1049l"), 5100);
    }

    private void step(String name, String escapes) {
        if (!escapes.isEmpty()) {
            terminal.feed(escapes);
        }
        writeEvidence("cursor:" + name + " cursor=" + terminal.cursor());
    }

    private void startFake() {
        terminal.feed("fake mode: no pty, only the view\r\n");
        status.setText("fake mode");
    }

    private void type(String line) {
        byte[] bytes = (line + "\r").getBytes(StandardCharsets.UTF_8);
        int fd = master;
        if (fd < 0) {
            Log.w(TAG, "no pty for " + line);
            return;
        }
        int written = Pty.write(fd, bytes, bytes.length);
        Log.i(TAG, "wrote " + written + " of " + bytes.length + " to " + fd);
    }

    /**
     * Where the evidence file goes, resolved per write.
     *
     * <p>Resolving it once in {@code onCreate} is not enough. {@code pm clear}
     * deletes the app's external files directory before a check's launch, and
     * the framework's own recreation of it can still be settling while this
     * activity starts. A path that was resolved then points into a directory
     * that no longer exists, and {@link FileOutputStream} does not create its
     * parents, so the write fails with ENOENT - which used to be swallowed and
     * made every later check look like "the app did not start". {@code mkdirs}
     * here recreates the directory; the retries cover
     * {@link #getExternalFilesDir} itself returning null while the volume is
     * busy.
     *
     * <p>If the external directory cannot be had at all, the line is kept in
     * internal storage and logged. The suite reads the external file, so this
     * is still a failed run, but it is a run that says why instead of one that
     * silently loses its evidence.
     */
    private File evidenceFile() {
        for (int attempt = 0; attempt < 5; attempt++) {
            File directory = getExternalFilesDir(null);
            if (directory != null
                    && (directory.isDirectory() || directory.mkdirs()
                            || directory.isDirectory())) {
                return new File(directory, "evidence.txt");
            }
            if (attempt < 4) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        File internal = getFilesDir();
        if (internal != null
                && (internal.isDirectory() || internal.mkdirs()
                        || internal.isDirectory())) {
            if (!evidenceFallbackLogged) {
                evidenceFallbackLogged = true;
                Log.e(TAG, "evidence: external files dir is null or not writable; "
                        + "falling back to " + internal + ", which the suite cannot read");
            }
            return new File(internal, "evidence.txt");
        }
        return null;
    }

    /**
     * Appends one line of evidence with the screen as the view has it.
     *
     * <p>Appended, not overwritten: the first attempts at this sample wrote a
     * fresh file each time and the pty's start line - the one that proves a pty
     * exists at all - was gone by the time the file was read.
     *
     * <p>Serialized and retried because a missing directory after `pm clear`
     * must not cost the line that proves the launch: the text is kept until a
     * write succeeds, and a failure schedules one more attempt instead of
     * dropping it.
     */
    private synchronized void writeEvidence(String what) {
        String screen = terminal == null ? "" : terminal.screenText();
        pendingEvidence.append("### ").append(what)
                .append("\n--- screen ---\n").append(screen)
                .append("--- transcript ---\n").append(transcript)
                .append("\n=== end ===\n");
        flushEvidence();
    }

    /** Writes whatever is pending; the caller holds this object's monitor. */
    private void flushEvidence() {
        if (pendingEvidence.length() == 0) {
            return;
        }
        File file = evidenceFile();
        if (file == null) {
            retryEvidence();
            return;
        }
        String body = pendingEvidence.toString();
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
            pendingEvidence.delete(0, body.length());
            evidenceRetries = 0;
            if (!evidenceLogged) {
                evidenceLogged = true;
                Log.i(TAG, "evidence: " + file);
            }
        } catch (IOException failed) {
            Log.e(TAG, "evidence write failed: " + file, failed);
            retryEvidence();
        }
    }

    /** One more attempt in half a second, for a directory that is still settling. */
    private void retryEvidence() {
        if (isFinishing() || isDestroyed() || evidenceRetries >= 20) {
            if (evidenceRetries >= 20) {
                Log.e(TAG, "evidence: giving up; " + pendingEvidence.length()
                        + " characters were never written");
            }
            return;
        }
        evidenceRetries++;
        ui.postDelayed(this::flushLater, 500);
    }

    /** Retries under the lock, off the thread that failed. */
    private synchronized void flushLater() {
        flushEvidence();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(resizeReceiver);
        unregisterReceiver(dumpReceiver);
        unregisterReceiver(selectionReceiver);
        unregisterReceiver(logReceiver);
        ui.removeCallbacks(logTick);
        int fd = master;
        master = -1;
        if (fd >= 0) {
            Pty.close(fd);
        }
        LiveStream stream = live;
        live = null;
        if (stream != null) {
            stream.close();
        }
        super.onDestroy();
    }
}
