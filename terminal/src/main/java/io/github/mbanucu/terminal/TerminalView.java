package io.github.mbanucu.terminal;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputContentInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Scroller;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/**
 * A terminal drawn by this app, with the shape a screen reader needs.
 *
 * <p>A terminal emulator normally draws glyphs and exposes one opaque view to
 * accessibility: nothing to move between, nothing to type into, no text to read.
 * This one publishes each non-blank row of its grid as a virtual child of the
 * view ({@link AccessibilityNodeProvider}) and the prompt as an editable node
 * that accepts {@code ACTION_SET_TEXT} and an {@link InputConnection}, which is
 * what TalkBack, Voice Access, switch access and braille keyboards use.
 *
 * <p>The screen is a {@link Screen} grid, so a full-screen program's cursor
 * addressing and erases are applied rather than printed, and what a reader gets
 * is the rows as they are on screen rather than a transcript of what was written.
 */
public final class TerminalView extends View {

    /** What a submitted line is handed to: the pty, or a Termux session. */
    public interface Listener {
        void onLine(String line);
    }

    /**
     * Text for a running full-screen program, as it is typed.
     *
     * <p>On the alternate screen the program draws its own input, so a key has to
     * reach it when it is pressed: the view's prompt row is not drawn there, and a
     * line held back until Enter is a line the user never sees.
     */
    public interface RawInput {
        void onInput(String text);
    }

    /** The grid the view can show now, so the program can be told to redraw into it. */
    public interface SizeListener {
        void onGridSize(int cols, int rows);
    }

    /**
     * Where a clipboard image is written before its path is pasted.
     *
     * <p>A terminal program cannot read Android's clipboard, so an image is
     * saved as a file and the file's path is pasted; Freebuff, opencode and
     * most other CLI tools attach an image when a path to it arrives. The
     * default store writes into the app's cache, which is enough for a pty the
     * app owns. A host whose program runs in another app - a Termux session,
     * say - must save somewhere that process can read, and returns the path it
     * will paste.
     */
    public interface ImageStore {
        /**
         * Saves one clipboard item and returns the absolute path to paste.
         *
         * @param item the clipboard item whose URI names the image
         * @param mimeType its MIME type, for example {@code image/png}
         * @return the path a program can open, or null to leave the paste alone
         */
        String store(ClipData.Item item, String mimeType) throws IOException;
    }

    /**
     * The narrowest grid worth giving a program.
     *
     * <p>The font adapts to the width so this many columns always fit; without a
     * floor, a large phone font produced 62 columns, and opencode wraps its footer
     * mid-word below about 70 - "tab agents c" on one row and "commands" on the
     * next, its version split across two rows. Rows as accessibility nodes looked
     * right; the picture did not.
     */
    private static final int MIN_COLUMNS = 80;
    /** The size a live terminal uses, so its grid keeps matching the pty. */
    private static final float DEFAULT_TEXT_SIZE_SP = 9f;
    /** What uncoloured text is drawn in. */
    private static final int TEXT_COLOR = 0xFFDCDCDC;
    /** The page's own colour, behind every cell. */
    private static final int WINDOW_BACKGROUND = 0xFF101418;
    /** The wash behind selected cells; translucent so the glyphs stay legible. */
    private static final int SELECTION_COLOR = 0x805E9BD8;
    /** The colour of the two handles, deliberately not the caret's green. */
    private static final int HANDLE_COLOR = 0xFF4A90D9;
    private static final int HANDLE_NONE = 0;
    private static final int HANDLE_START = 1;
    private static final int HANDLE_END = 2;

    private final Screen screen = new Screen(80, 24);
    private final Viewport viewport = new Viewport(screen);
    private final TerminalLog log = new TerminalLog(screen, viewport);
    private final Selection selection = new Selection(screen, viewport);
    private final SpannableStringBuilder input = new SpannableStringBuilder();
    /**
     * Sends typing straight to the program on the primary screen too.
     *
     * <p>Off, the view owns a prompt line on the reserved bottom row and submits
     * it on Enter. On, the program's own echo is the prompt: characters are
     * handed over as they are typed and the reserved row is not kept back.
     */
    private boolean directInput;
    private final TerminalAccessibility accessibility =
            new TerminalAccessibility(this, screen, viewport, input);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** The bundled monospace face, or the system one when the host has no asset. */
    private final Typeface typeface;
    /** The italic face, made once; the bundled font has no italic file. */
    private Typeface italicTypeface;
    private float cellHeight = 1;
    private float cellWidth = 1;
    /** The requested text size; the 9sp default until a caller sets one. */
    private float textSizeSp = DEFAULT_TEXT_SIZE_SP;
    /** True once a caller chose a size, which opts out of the width's font shrink. */
    private boolean textSizeSet;
    /** Read-only text held for the first layout after a size set; null when none. */
    private String reflowOnLayout;
    private Listener listener;
    private RawInput rawInput;
    private SizeListener sizeListener;
    /** Saves clipboard images; null writes them into the app's cache. */
    private ImageStore imageStore;
    /** A caret blinks about twice a second, as terminals have always done. */
    private static final long BLINK_MS = 530;
    /** The caret's on/off phase while the program asked for a blinking one. */
    private boolean blinkOn = true;
    /** True while the blink timer is posted. */
    private boolean blinking;
    /** True once a fling has moved the viewport and its rows are unpublished. */
    private boolean flingMoved;
    /** The finger's last row and the pixels not yet worth a whole row. */
    private float touchLastY;
    private float touchRemainder;
    private boolean touchDragging;
    private VelocityTracker touchVelocity;
    /** A press that has not moved yet, and may become a selection. */
    private float touchDownX;
    private float touchDownY;
    private boolean longPressPending;
    /** True once the long press selected a word or line. */
    private boolean longPressSelected;
    /** A drag on one of the selection's handles, not a scroll. */
    private boolean handleDragging;
    /** The stored endpoint the handle drag moves; the other stays put. */
    private boolean handleAnchor;
    /** The distance a finger may move before a press is a drag instead. */
    private final int touchSlop;
    /** The button a mouse gesture reports, and where it went down. */
    private int mouseButton = MouseEncoder.LEFT;
    private float mouseDownX;
    private float mouseDownY;
    private int mouseDownCol;
    private int mouseDownRow;
    private int mouseLastCol;
    private int mouseLastRow;
    /** True once the press for this gesture reached the program. */
    private boolean mousePressSent;
    /** True once the finger moved far enough that this is a drag, not a tap. */
    private boolean mouseDragged;
    /** A second finger turns the gesture into wheel ticks. */
    private boolean wheelGesture;
    private float wheelLastY;
    private float wheelRemainder;
    /** Carries a drag on after the finger lifts. */
    private final Scroller flinger = new Scroller(getContext());

    /**
     * Flips the caret while the program wants it blinking.
     *
     * <p>Terminals blink the caret themselves; a program that asks for a
     * blinking block (DECSCUSR 1) sends nothing per blink. The timer stops as
     * soon as the program wants a steady caret or leaves the alternate screen,
     * and leaves the caret on for whoever asks next.
     */
    private final Runnable blinker = new Runnable() {
        @Override
        public void run() {
            if (!blinkWanted()) {
                blinking = false;
                blinkOn = true;
                return;
            }
            blinkOn = !blinkOn;
            invalidate();
            postDelayed(this, BLINK_MS);
        }
    };

    /**
     * A press that stayed still long enough to mean a selection instead of a
     * scroll. The word under the finger is selected; a blank cell selects its
     * line, which is what a long press on a terminal's empty right side should
     * do.
     */
    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            if (!longPressPending) {
                return;
            }
            longPressPending = false;
            longPressSelected = true;
            touchDragging = false;
            selection.selectWordOrLineAt(rowAt(touchDownY), columnAt(touchDownX));
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            selectionChanged();
        }
    };

    public TerminalView(Context context) {
        super(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setFocusable(true);
        setFocusableInTouchMode(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        typeface = loadTypeface();
        paint.setTypeface(typeface);
        paint.setTextSize(getResources().getDisplayMetrics().scaledDensity * textSizeSp);
        cellWidth = Math.max(1f, paint.measureText("M"));
        paint.setColor(TEXT_COLOR);
        setBackgroundColor(WINDOW_BACKGROUND);
    }

    /**
     * The font the WebView page and this view share.
     *
     * <p>The page has always rendered with the bundled DejaVu Sans Mono, while
     * this view asked for the system "monospace": block and box glyphs came from
     * a fallback whose ink was not the cell width, so bars and borders drifted by
     * a few pixels. Loading the same face gives every glyph the same advance as
     * the cell; a host that does not ship the asset keeps the system fallback.
     */
    private Typeface loadTypeface() {
        try {
            return Typeface.createFromAsset(getContext().getAssets(), "terminal-mono.ttf");
        } catch (RuntimeException missing) {
            return Typeface.MONOSPACE;
        }
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setRawInput(RawInput rawInput) {
        this.rawInput = rawInput;
    }

    public void setSizeListener(SizeListener listener) {
        this.sizeListener = listener;
    }

    /**
     * Sets where clipboard images are saved before their path is pasted.
     *
     * <p>The host returns the path, so it owns the choice of directory: the app
     * cache works when the program shares the app's files, while a Termux
     * session needs shared storage. Passing null restores the cache.
     */
    public void setImageStore(ImageStore store) {
        imageStore = store;
    }

    /** Where answers to a program's device queries go: the pty, usually. */
    public void setReplySink(ReplySink sink) {
        screen.setReplySink(sink);
    }

    public void setAnnounceOutput(boolean announceOutput) {
        accessibility.setAnnounceOutput(announceOutput);
    }

    /**
     * Sets the terminal text size in sp and lays the grid out for it.
     *
     * <p>The default is 9sp, and at that default a narrow view shrinks the type
     * so the program still gets {@link #MIN_COLUMNS} columns. A size set through
     * this method is used as given: a read-only pane can ask for the 12-13sp of
     * the text around it and wrap at the resulting, smaller grid, while a live
     * terminal should keep the default that matches its pty.
     *
     * <p>The cell width and height, the columns and the rows are recomputed at
     * once. A live terminal is told the new grid through its {@link SizeListener}
     * and redraws. A read-only pane re-feeds its text, so rows that were one line
     * wrap at the new width instead of losing the cells past the last column.
     *
     * @param textSizeSp a positive, finite size in sp
     * @throws IllegalArgumentException when {@code textSizeSp} is not positive
     *         or not finite
     */
    public void setTextSizeSp(float textSizeSp) {
        if (!(textSizeSp > 0f) || Float.isInfinite(textSizeSp)) {
            throw new IllegalArgumentException(
                    "text size must be a positive number of sp: " + textSizeSp);
        }
        if (textSizeSet && this.textSizeSp == textSizeSp) {
            return;
        }
        this.textSizeSp = textSizeSp;
        textSizeSet = true;
        String content = log.isReadOnly() && !screen.isAlternate()
                ? screen.textWithHistory() : null;
        if (getWidth() <= 0 || getHeight() <= 0) {
            // The first layout applies the size through onSizeChanged(), which
            // re-feeds this text once there is a width to wrap it at.
            reflowOnLayout = content;
            requestLayout();
            return;
        }
        layOutGrid(getWidth(), getHeight());
        reflow(content);
        invalidate();
    }

    /**
     * Re-feeds captured read-only text after a resize cut it at the new width.
     *
     * <p>A live terminal's program redraws after a resize, so this is only for
     * a read-only pane: the caller's log is the only copy of its text.
     */
    private void reflow(String content) {
        if (content == null) {
            return;
        }
        clear();
        if (!content.isEmpty()) {
            append(content);
        }
    }

    // --- read-only log pane ----------------------------------------------------

    /**
     * Makes the view a log pane: no IME, no prompt node, no keys or paste.
     *
     * <p>Touch scroll and fling, long-press selection, the handles and copy keep
     * working. The caret and the shell's prompt line are not drawn; the grid is
     * filled by {@link #appendLine(CharSequence)} or {@link #feed(String)}.
     */
    public void setReadOnly(boolean readOnly) {
        if (log.isReadOnly() == readOnly) {
            return;
        }
        reflowOnLayout = null;
        log.setReadOnly(readOnly);
        if (readOnly) {
            input.clear();
            removeCallbacks(blinker);
            blinking = false;
            blinkOn = true;
            setFocusable(false);
            setFocusableInTouchMode(false);
            clearFocus();
            InputMethodManager imm = getContext().getSystemService(
                    InputMethodManager.class);
            if (imm != null && getWindowToken() != null) {
                imm.hideSoftInputFromWindow(getWindowToken(), 0);
            }
        } else {
            setFocusable(true);
            setFocusableInTouchMode(true);
            startBlinking();
        }
        // The grid keeps a row back for the prompt only while this is an
        // editor, so leaving or entering read-only changes how the height
        // becomes rows.
        requestLayout();
        invalidate();
        accessibility.contentChanged();
    }

    public boolean isReadOnly() {
        return log.isReadOnly();
    }

    /**
     * Shrinks a read-only pane to the rows its content uses, capped at
     * {@code maxHeightPx}.
     *
     * <p>Rows after the last one with text, an SGR attribute or a background
     * are inert, and a log pane sized to a maximum leaves them as blank height
     * below its output. At least four rows are kept, the grid's minimum.
     *
     * <p>A shrink moves the rows that no longer fit into history, so the
     * caller must feed its text again after the next layout: only then is the
     * grid settled, and re-feeding is what puts the whole log back on the
     * smaller grid. Returns whether the height changed; false when the pane is
     * not read-only, the cell height is not known yet, or the height is
     * already right.
     */
    public boolean fitContentHeight(int maxHeightPx) {
        if (!log.isReadOnly() || cellHeight <= 0) {
            return false;
        }
        int rows = Math.max(4, screen.lastContentRow() + 1);
        int desired = TerminalLog.fittedHeight(rows, cellHeight, maxHeightPx);
        ViewGroup.LayoutParams params = getLayoutParams();
        if (params == null || params.height == desired) {
            return false;
        }
        params.height = desired;
        setLayoutParams(params);
        return true;
    }

    /**
     * Appends text exactly as given, with a bare {@code \n} turned into CR LF.
     *
     * <p>The escapes are the ones {@link #feed(String)} applies, so an ANSI
     * coloured log stays coloured and plain text stays plain. Use
     * {@link #appendLine(CharSequence)} for one line from a log.
     */
    public void append(CharSequence text) {
        feed(TerminalLog.normalize(text));
    }

    /**
     * Appends one line: the text, normalised, then CR LF unless it already ends
     * in a line break. This is the method a log pane usually calls.
     */
    public void appendLine(CharSequence line) {
        feed(TerminalLog.lineText(line));
    }

    /** Default true: at the bottom, new output keeps the newest row in view. */
    public void setFollowOutput(boolean followOutput) {
        int before = viewport.offset();
        log.setFollowOutput(followOutput);
        if (viewport.offset() != before) {
            invalidate();
            accessibility.contentChanged();
        }
    }

    /** True while new output is keeping the bottom in view. */
    public boolean isFollowingOutput() {
        return log.isFollowingOutput();
    }

    /** Returns to the live output and resumes following new lines. */
    public void scrollToBottom() {
        log.scrollToBottom();
        invalidate();
        accessibility.contentChanged();
    }

    /** Drops the grid, the history and the typed line. */
    public void clear() {
        reflowOnLayout = null;
        log.clear();
        input.clear();
        selection.clear();
        accessibility.resetRows();
        invalidate();
        accessibility.contentChanged();
    }

    /** Bounds the scrollback rows kept above the grid; the newest are kept. */
    public void setHistoryLimit(int lines) {
        log.setHistoryLimit(lines);
        selection.clamp();
        invalidate();
        accessibility.contentChanged();
    }

    // --- screen ----------------------------------------------------------------

    /** Appends output: escapes that place text are applied, text is drawn into the grid. */
    public void feed(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        // A later feed is the truth: a size set before layout must not restore
        // the text this feed replaced.
        reflowOnLayout = null;
        boolean wasAlternate = screen.isAlternate();
        log.feed(chunk);
        if (screen.isAlternate() != wasAlternate) {
            // The primary screen's rows are not the program's; a range on one
            // cannot name cells on the other.
            selection.clear();
        }
        // A full scrollback drops old rows, and those rows shift the numbering
        // the selection uses. The viewport already followed (or held) its place
        // in TerminalLog.feed.
        selection.clamp();
        invalidate();
        startBlinking();
        accessibility.contentChanged();
        accessibility.announceSettledRows();
    }

    /**
     * Pastes text, wrapped when the program asked for bracketed paste (2004).
     *
     * <p>On the alternate screen the text goes to the program immediately, as
     * one paste block or unchanged. On the primary screen the view owns the
     * prompt line, so the text joins that line and is submitted later like
     * typed text; the shell's own paste bracket has nothing to wrap yet.
     */
    public void paste(String text) {
        if (!log.acceptsInput() || text == null || text.isEmpty()) {
            return;
        }
        if (forwardsRawInput()) {
            rawInput.onInput(PasteEncoder.encode(text, screen.bracketedPaste()));
            return;
        }
        input.append(text);
        inputChanged();
    }

    /**
     * Reads the clipboard and pastes it; true when there was something to paste.
     *
     * <p>An image is saved as a file and its path is pasted, which is how a CLI
     * program that attaches images by path - Freebuff and opencode both do -
     * receives a screenshot copied on the phone. Anything else is pasted as
     * text, as before. The image wins over text in the same clip: a copied
     * screenshot can carry a label as well, and the picture is what was meant.
     */
    public boolean pasteFromClipboard() {
        if (!log.acceptsInput()) {
            return false;
        }
        ClipboardManager clipboard = clipboard();
        if (clipboard == null || !clipboard.hasPrimaryClip()) {
            return false;
        }
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            return false;
        }
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            String mimeType = imageMimeType(clip, item, i);
            if (ClipboardImage.extension(mimeType) == null) {
                continue;
            }
            String path = storeImage(item, mimeType);
            if (path != null) {
                paste(path);
                return true;
            }
        }
        CharSequence text = clip.getItemAt(0).coerceToText(getContext());
        if (text == null || text.length() == 0) {
            return false;
        }
        paste(text.toString());
        return true;
    }

    /** The item's image MIME type, from the clip or from its content URI. */
    private String imageMimeType(ClipData clip, ClipData.Item item, int index) {
        String mimeType = clip.getDescription().getMimeType(index);
        if (ClipboardImage.extension(mimeType) != null || item.getUri() == null) {
            return mimeType;
        }
        try {
            return getContext().getContentResolver().getType(item.getUri());
        } catch (RuntimeException unavailable) {
            return mimeType;
        }
    }

    /** Writes one image item and returns the path to paste, or null if it failed. */
    private String storeImage(ClipData.Item item, String mimeType) {
        try {
            if (imageStore != null) {
                return imageStore.store(item, mimeType);
            }
            Uri uri = item.getUri();
            if (uri == null) {
                return null;
            }
            File directory = new File(getContext().getCacheDir(), "pasted-images");
            try (InputStream in = getContext().getContentResolver().openInputStream(uri)) {
                if (in == null) {
                    return null;
                }
                return ClipboardImage.save(in, directory, mimeType,
                        System.currentTimeMillis()).getAbsolutePath();
            }
        } catch (IOException | RuntimeException failed) {
            return null;
        }
    }

    /** The grid's cursor as {@code row,col}: what the sample logs, and what a test can assert. */
    public String cursor() {
        return screen.cursorRow() + "," + screen.cursorCol();
    }

    /** The screen as text, newest line last: what a service reads out of the tree. */
    public String screenText() {
        // History first: copy, the live-output snapshot and a reader should keep
        // what scrolled off the top, not only the rows currently on screen.
        StringBuilder all = new StringBuilder(screen.textWithHistory());
        if (input.length() > 0) {
            all.append("$ ").append(input).append('\n');
        }
        return all.toString();
    }

    /** True when a long press or a handle has a range on screen. */
    public boolean hasSelection() {
        return !selection.isEmpty();
    }

    /**
     * Exactly the selected cells, as {@link Selection} joins them: hard breaks
     * are kept and rows the terminal wrapped are one logical line.
     */
    public String selectedText() {
        return selection.text();
    }

    /** Drops the selection without touching the clipboard. */
    public void clearSelection() {
        if (selection.isEmpty()) {
            return;
        }
        selection.clear();
        selectionChanged();
    }

    /**
     * Selects the word at the view's cursor, or its line on a blank cell.
     *
     * <p>This is the long press without a finger: the accessibility actions call
     * it so a reader who cannot touch a coordinate still has a starting point
     * for a range. A blank cell selects its line, the same rule the touch path
     * uses, so there is one selection convention rather than two.
     */
    boolean selectWordAtCursor() {
        selection.selectWordOrLineAt(screen.cursorRow(), screen.cursorCol());
        selectionChanged();
        return true;
    }

    /** Selects one visible row, for the action on a row node. */
    void selectRow(int row) {
        selection.selectLineAt(row);
        selectionChanged();
    }

    /** Moves the range's first cell by one step, for a service with no handle. */
    boolean moveSelectionStart(int rowDelta, int colDelta) {
        if (selection.isEmpty()) {
            return false;
        }
        selection.moveStart(rowDelta, colDelta);
        selectionChanged();
        return true;
    }

    /** Moves the range's last cell by one step, for a service with no handle. */
    boolean moveSelectionEnd(int rowDelta, int colDelta) {
        if (selection.isEmpty()) {
            return false;
        }
        selection.moveEnd(rowDelta, colDelta);
        selectionChanged();
        return true;
    }

    /** Names the selected range for a content description; empty with no selection. */
    String selectionDescription() {
        return selection.describe();
    }

    private void selectionChanged() {
        invalidate();
        accessibility.contentChanged();
    }

    /**
     * Puts the selection on the clipboard and returns true when there was one.
     *
     * <p>This is the selection copy only. The whole-screen copy the host app
     * already offers is separate and keeps reading {@link #screenText()}; a
     * selection never changes what that action copies.
     */
    public boolean copySelection() {
        if (selection.isEmpty()) {
            return false;
        }
        ClipboardManager clipboard = clipboard();
        if (clipboard == null) {
            return false;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("terminal selection",
                selection.text()));
        return true;
    }

    /** How many history rows are above the top of the view; 0 at the bottom. */
    public int scrollOffset() {
        return viewport.offset();
    }

    private ClipboardManager clipboard() {
        return (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
    }

    /**
     * Turns the view's pixels into a grid, and says so when the grid changes.
     *
     * <p>This is the half of a resize that belongs to the view: the keyboard
     * opening, a rotation or a smaller window all arrive here as a new height, and
     * the program can only redraw to fit once it has been told the new size. The
     * other half is the caller's - `ioctl(TIOCSWINSZ)` for a pty this app owns,
     * `stty` for the one Termux owns.
     */
    /**
     * Turns the local prompt row off: typing goes to the program as it arrives.
     *
     * <p>This is what a terminal normally does. The program echoes the
     * characters at its own cursor, so there is no second prompt row and no
     * line held back until Enter. The accessibility prompt node stays; its
     * {@code ACTION_SET_TEXT} sends the line and its newline through the same
     * raw-input path.
     */
    public void setDirectInput(boolean direct) {
        if (directInput == direct) {
            return;
        }
        directInput = direct;
        input.clear();
        if (getWidth() > 0 && getHeight() > 0) {
            layOutGrid(getWidth(), getHeight());
        }
        invalidate();
        accessibility.contentChanged();
    }

    public boolean isDirectInput() {
        return directInput;
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        layOutGrid(width, height);
        if (reflowOnLayout != null) {
            String content = reflowOnLayout;
            reflowOnLayout = null;
            reflow(content);
        }
        invalidate();
    }

    /**
     * Fits the paint, the cells and the grid to the view at {@link #textSizeSp}.
     *
     * <p>Until a caller sets a size, the type shrinks to fit
     * {@link #MIN_COLUMNS} columns on a narrow view. An explicit size is kept
     * as given, so a read-only pane wraps at the narrower grid instead of
     * becoming small again.
     */
    private void layOutGrid(int width, int height) {
        // Fit MIN_COLUMNS across the view by default, shrinking the type rather
        // than the grid: a program's layout assumes its columns, and a reader
        // wants the rows it drew, not the ones that happen to be legible.
        paint.setTypeface(typeface);
        float base = getResources().getDisplayMetrics().scaledDensity * textSizeSp;
        // Fit MIN_COLUMNS using this face's own advance, not a nominal 0.6 em:
        // DejaVu Sans Mono is 0.602 em wide, and the old constant would let an
        // 80th column hang past the view.
        paint.setTextSize(base);
        float cellAtBase = Math.max(1f, paint.measureText("M"));
        int cols;
        if (!textSizeSet && width < MIN_COLUMNS * cellAtBase) {
            // The base size does not fit the floor: give the program exactly
            // MIN_COLUMNS cells and let each one have its share of the width.
            // Re-measuring the shrunken glyph and flooring width / advance gave
            // 81 on the API 35 emulator, whose hinted advance is a percent
            // narrower than the linear estimate: the 81st cell was empty, and
            // the pty was told it had a column no row ever used.
            cellWidth = Math.max(1f, width / (float) MIN_COLUMNS);
            paint.setTextSize(Math.max(1f, base * cellWidth / cellAtBase));
            float advance = Math.max(1f, paint.measureText("M"));
            if (advance > cellWidth) {
                // Keep the estimate honest for a face that does not scale
                // exactly linearly: the glyph must fit the cell it is drawn in.
                paint.setTextSize(paint.getTextSize() * cellWidth / advance);
            }
            cols = MIN_COLUMNS;
        } else {
            cellWidth = Math.max(1f, cellAtBase);
            // An explicit size is the caller's choice, so it gets the columns
            // that fit instead of being shrunk back to the default floor.
            int minimum = textSizeSet ? 2 : MIN_COLUMNS;
            cols = Math.max(minimum, (int) (width / cellWidth));
        }
        cellHeight = Math.max(1f, paint.getFontSpacing());
        // One row is kept back for the line being typed: the grid used to fill the
        // view exactly, so that line was drawn below the last visible row and a
        // reader saw only its cursor - a green block in the bottom-left corner.
        // A read-only pane has no prompt and never draws that row, so it gets the
        // whole height; fitContentHeight() then trims the unused rows below its
        // content. Direct input likewise lets the program echo on the grid, so
        // there is no line to keep back.
        int rows = Math.max(4, (int) (height / cellHeight)
                - ((log.isReadOnly() || directInput) ? 0 : 1));
        if (cols != screen.cols() || rows != screen.rows()) {
            // A shrink appends the primary screen's old top rows to history.
            // At the bottom the view follows the new bottom; scrolled back, the
            // offset moves with those rows so the reader keeps the same content.
            int dropped = screen.resize(cols, rows);
            log.afterOutput(dropped);
            selection.clamp();
            accessibility.resetRows();
            if (sizeListener != null) {
                sizeListener.onGridSize(cols, rows);
            }
            accessibility.contentChanged();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        for (int row = 0; row < screen.rows(); row++) {
            float baseline = row * cellHeight - paint.ascent();
            // A background is a filled cell whether or not there is a glyph in
            // it: a TUI's box is spaces with a colour behind them, and `line()`
            // has already trimmed those spaces away. Reverse swaps it with the
            // text colour.
            for (int col = 0; col < screen.cols(); col++) {
                int attributes = viewport.attribute(row, col);
                int fill = fillColour(attributes, viewport.foreground(row, col),
                        viewport.background(row, col));
                if (fill != 0) {
                    paint.setColor(fill);
                    canvas.drawRect(col * cellWidth, row * cellHeight,
                            (col + 1) * cellWidth, (row + 1) * cellHeight, paint);
                }
                // Drawn with the backgrounds, before the glyphs, so the text
                // stays on top of the wash and remains readable.
                if (selection.contains(row, col)) {
                    paint.setColor(SELECTION_COLOR);
                    canvas.drawRect(col * cellWidth, row * cellHeight,
                            (col + 1) * cellWidth, (row + 1) * cellHeight, paint);
                }
            }
            for (int col = 0; col < screen.cols(); col++) {
                String glyph = viewport.cell(row, col);
                if (Cell.isContinuation(glyph) || Cell.isBlank(glyph)) {
                    continue;
                }
                int attributes = viewport.attribute(row, col);
                if (CellAttributes.has(attributes, CellAttributes.HIDDEN)) {
                    continue;
                }
                // SGR carries the foreground and its attributes per cell; 0 means
                // the default.
                int colour = textColour(attributes, viewport.foreground(row, col),
                        viewport.background(row, col));
                int width = Cell.width(glyph);
                float drawnWidth = width * cellWidth;
                String text = glyph;
                paint.setColor(colour);
                paint.setTypeface(CellAttributes.has(attributes, CellAttributes.ITALIC)
                        ? italicTypeface() : typeface);
                float advance = paint.measureText(text);
                paint.setTextScaleX(advance > 0 ? drawnWidth / advance : 1f);
                canvas.drawText(text, col * cellWidth, baseline, paint);
                paint.setTextScaleX(1f);
                if (CellAttributes.has(attributes, CellAttributes.UNDERLINE)) {
                    paint.setColor(colour);
                    canvas.drawRect(col * cellWidth, baseline + 1,
                            col * cellWidth + drawnWidth, baseline + 2, paint);
                }
                if (CellAttributes.has(attributes, CellAttributes.STRIKETHROUGH)) {
                    float y = row * cellHeight + cellHeight / 2;
                    paint.setColor(colour);
                    canvas.drawRect(col * cellWidth, y, col * cellWidth + drawnWidth,
                            y + 1, paint);
                }
            }
        }
        drawSelectionHandles(canvas);
        paint.setTypeface(typeface);
        paint.setColor(TEXT_COLOR);
        // A log pane has no cursor to place and no line being typed: the
        // selection is the only thing drawn over the grid.
        if (log.isReadOnly()) {
            return;
        }
        // A full-screen program leaves the caret to the terminal: it says whether
        // to show one with DEC mode 25, and the view draws it where the program
        // put the cursor. Nothing else is added on that screen - the program owns
        // the prompt there.
        if (screen.isAlternate()) {
            if (screen.cursorVisible() && (!screen.cursorBlink() || blinkOn)) {
                drawCursor(canvas, TEXT_COLOR);
            }
            return;
        }
        // Scrolled back, the cursor's row is below the view: drawing it would
        // put a block on a history row.
        if (!viewport.atBottom()) {
            return;
        }
        // The shell's own cursor, at the position the program put it, inverted.
        drawCursor(canvas, Color.rgb(0x98, 0xC3, 0x79));
        // Direct input has no local line: the program echoed the characters on
        // the grid itself, at its own cursor.
        if (directInput) {
            return;
        }
        // The line being typed lives on the row kept back above, and only exists
        // once there is something in it: an empty prompt with a cursor on it was
        // the other half of the stray-block bug.
        if (input.length() == 0) {
            return;
        }
        Paint typing = new Paint(paint);
        typing.setColor(Color.rgb(0x98, 0xC3, 0x79));
        float baseline = screen.rows() * cellHeight - typing.ascent();
        canvas.drawText("$ " + input, 0, baseline, typing);
        int cursorX = (int) typing.measureText("$ " + input);
        canvas.drawRect(cursorX, baseline + typing.ascent(), cursorX + cellWidth,
                baseline + typing.descent(), typing);
    }

    /**
     * A block at the grid's cursor, with the cell's glyph redrawn inside it.
     *
     * <p>The cell is measured from the row's baseline, not from the row's top:
     * ascent is negative and already accounted for in that baseline, so adding it
     * to {@code row * cellHeight} drew every cursor one ascent above its own line
     * - which reads as a block that climbs instead of a line that moves down.
     */
    private void drawCursor(Canvas canvas, int colour) {
        int row = screen.cursorRow();
        int col = screen.cursorCol();
        float rowBaseline = row * cellHeight - paint.ascent();
        Paint block = new Paint(paint);
        block.setColor(colour);
        canvas.drawRect(col * cellWidth, rowBaseline + paint.ascent(),
                (col + 1) * cellWidth, rowBaseline + paint.descent(), block);
        String under = viewport.cell(row, col);
        if (!Cell.isContinuation(under) && !Cell.isBlank(under)) {
            Paint glyph = new Paint(paint);
            glyph.setColor(WINDOW_BACKGROUND);
            canvas.drawText(under, col * cellWidth, rowBaseline, glyph);
        }
    }

    /**
     * The two handles: a dot at the start cell's left edge and one at the end
     * cell's right edge, both on the row's middle so they do not look like the
     * block caret. Only a handle whose row is visible is drawn.
     */
    private void drawSelectionHandles(Canvas canvas) {
        if (selection.isEmpty()) {
            return;
        }
        int startRow = selection.startRow();
        int endRow = selection.endRow();
        Paint handle = new Paint(paint);
        handle.setColor(HANDLE_COLOR);
        handle.setStyle(Paint.Style.FILL);
        float radius = handleRadius();
        if (startRow >= 0 && startRow < screen.rows()) {
            canvas.drawCircle(selection.startCol() * cellWidth,
                    (startRow + 0.5f) * cellHeight, radius, handle);
        }
        if (endRow >= 0 && endRow < screen.rows()) {
            canvas.drawCircle((selection.endCol() + 1) * cellWidth,
                    (endRow + 0.5f) * cellHeight, radius, handle);
        }
    }

    /** The drawn radius of a handle, small enough not to hide the word under it. */
    private float handleRadius() {
        return Math.max(4f, Math.min(cellWidth, cellHeight) * 0.45f);
    }

    /** The colour a cell's background is filled with, after reverse. */
    private int fillColour(int attributes, int fg, int bg) {
        if (CellAttributes.has(attributes, CellAttributes.REVERSE)) {
            return fg == 0 ? TEXT_COLOR : 0xFF000000 | fg;
        }
        return bg == 0 ? 0 : 0xFF000000 | bg;
    }

    /** The colour a cell's glyph is drawn with, after reverse and dim. */
    private int textColour(int attributes, int fg, int bg) {
        int behind = bg == 0 ? WINDOW_BACKGROUND : 0xFF000000 | bg;
        int colour;
        if (CellAttributes.has(attributes, CellAttributes.REVERSE)) {
            colour = behind;
            behind = fg == 0 ? TEXT_COLOR : 0xFF000000 | fg;
        } else {
            colour = fg == 0 ? TEXT_COLOR : 0xFF000000 | fg;
        }
        return CellAttributes.has(attributes, CellAttributes.DIM) ? dim(colour, behind) : colour;
    }

    /** Half way from a glyph to what is behind it. */
    private static int dim(int colour, int behind) {
        return Color.rgb((Color.red(colour) + Color.red(behind)) / 2,
                (Color.green(colour) + Color.green(behind)) / 2,
                (Color.blue(colour) + Color.blue(behind)) / 2);
    }

    /** The italic face, made on first use. */
    private Typeface italicTypeface() {
        if (italicTypeface == null) {
            italicTypeface = Typeface.create(typeface, Typeface.ITALIC);
        }
        return italicTypeface;
    }

    /** True while a blinking caret is what the program asked for. */
    private boolean blinkWanted() {
        return screen.isAlternate() && screen.cursorVisible() && screen.cursorBlink();
    }

    /** Starts the blink timer; a no-op while it is already running or read-only. */
    private void startBlinking() {
        if (log.isReadOnly() || blinking || !blinkWanted()) {
            return;
        }
        blinking = true;
        postDelayed(blinker, BLINK_MS);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(blinker);
        removeCallbacks(longPress);
        longPressPending = false;
        blinking = false;
        super.onDetachedFromWindow();
    }

    // --- typing ----------------------------------------------------------------

    @Override
    public boolean onCheckIsTextEditor() {
        return log.isTextEditor();
    }

    /**
     * The IME's way in: committed text and key events arrive here, which is how a
     * soft keyboard, a braille keyboard or a voice keyboard types into a terminal
     * that is not an EditText.
     */
    @Override
    public InputConnection onCreateInputConnection(EditorInfo out) {
        if (!log.isTextEditor()) {
            return null;
        }
        out.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        out.imeOptions = EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        // An IME's own clipboard panel delivers an image through commitContent,
        // and only offers it when the editor says which types it accepts.
        out.contentMimeTypes = ClipboardImage.mimeTypes();
        out.initialSelStart = input.length();
        out.initialSelEnd = input.length();
        return new BaseInputConnection(this, false) {
            /** What the IME has sent as composing text, and the pty already has. */
            private final StringBuilder composing = new StringBuilder();

            @Override
            public Editable getEditable() {
                return input;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                if (!log.acceptsInput()) {
                    // A connection handed out before setReadOnly(true) is stale;
                    // it must not write the line the pane no longer shows.
                    return true;
                }
                if (forwardsRawInput()) {
                    if (directInput) {
                        // A keyboard commits what it was composing. That text is
                        // already on the pty, so only the difference is sent;
                        // a commit that is not an extension replaces it.
                        String sent = composing.toString();
                        String committed = text.toString();
                        if (!committed.equals(sent)) {
                            if (committed.startsWith(sent)) {
                                rawInput.onInput(committed.substring(sent.length()));
                            } else {
                                for (int i = 0; i < sent.length(); i++) {
                                    rawInput.onInput("\u007f");
                                }
                                rawInput.onInput(committed);
                            }
                        }
                        composing.setLength(0);
                        return true;
                    }
                    rawInput.onInput(text.toString());
                    return true;
                }
                input.append(text);
                inputChanged();
                return true;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                if (directInput && forwardsRawInput()) {
                    // The IME sends the whole word on every keystroke. Forward
                    // only what is new, and undo a character the IME removed, so
                    // the program echoes each keystroke at its own cursor once.
                    String previous = composing.toString();
                    String next = text.toString();
                    if (next.startsWith(previous)) {
                        rawInput.onInput(next.substring(previous.length()));
                    } else if (previous.startsWith(next)) {
                        for (int i = 0; i < previous.length() - next.length(); i++) {
                            rawInput.onInput("\u007f");
                        }
                    } else {
                        for (int i = 0; i < previous.length(); i++) {
                            rawInput.onInput("\u007f");
                        }
                        rawInput.onInput(next);
                    }
                    composing.setLength(0);
                    composing.append(next);
                    return true;
                }
                // Composing text stays out of the pty until it is committed;
                // showing it in the prompt would make it look sent.
                return true;
            }

            @Override
            public boolean finishComposingText() {
                composing.setLength(0);
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                if (!log.acceptsInput()) {
                    return true;
                }
                if (forwardsRawInput()) {
                    for (int i = 0; i < beforeLength; i++) {
                        // The character was already forwarded as composing text,
                        // so drop it from that record as well as from the pty.
                        if (directInput && composing.length() > 0) {
                            composing.deleteCharAt(composing.length() - 1);
                        }
                        rawInput.onInput("\u007f");
                    }
                    return true;
                }
                int from = Math.max(0, input.length() - beforeLength);
                input.delete(from, input.length());
                inputChanged();
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (event.getAction() != KeyEvent.ACTION_DOWN) {
                    return true;
                }
                return handleKey(event);
            }

            @Override
            public boolean performContextMenuAction(int id) {
                if (id == android.R.id.paste) {
                    return pasteFromClipboard();
                }
                return super.performContextMenuAction(id);
            }

            @Override
            public boolean performEditorAction(int actionCode) {
                if (forwardsRawInput()) {
                    composing.setLength(0);
                    rawInput.onInput("\r");
                    return true;
                }
                submit();
                return true;
            }

            /**
             * An image pasted from the keyboard's clipboard panel.
             *
             * <p>Gboard's clipboard holds images as content URIs and hands them
             * over here, not through the system clipboard this app can read.
             * The image is saved like one from an ACTION_PASTE and its path is
             * pasted, so the same program-side handling applies.
             */
            @Override
            public boolean commitContent(InputContentInfo info, int flags, Bundle opts) {
                if (!log.acceptsInput() || info == null) {
                    return false;
                }
                Uri uri = info.getContentUri();
                String mimeType = info.getDescription().getMimeType(0);
                if (ClipboardImage.extension(mimeType) == null && uri != null) {
                    try {
                        mimeType = getContext().getContentResolver().getType(uri);
                    } catch (RuntimeException unavailable) {
                        return false;
                    }
                }
                if (uri == null || ClipboardImage.extension(mimeType) == null) {
                    return false;
                }
                boolean granted = (flags
                        & InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0;
                if (granted) {
                    try {
                        info.requestPermission();
                    } catch (Exception denied) {
                        return false;
                    }
                }
                try {
                    String path = storeImage(new ClipData.Item(uri), mimeType);
                    if (path == null) {
                        return false;
                    }
                    paste(path);
                    return true;
                } finally {
                    if (granted) {
                        try {
                            info.releasePermission();
                        } catch (Exception alreadyGone) {
                            // Nothing was borrowed that needs returning.
                        }
                    }
                }
            }
        };
    }

    /**
     * A physical keyboard, and {@code adb shell input text}, arrive as key
     * events rather than through the {@link InputConnection}.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return handleKey(event) || super.onKeyDown(keyCode, event);
    }

    private boolean handleKey(KeyEvent event) {
        if (!log.acceptsInput()) {
            return false;
        }
        boolean raw = forwardsRawInput();
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (raw) {
                    rawInput.onInput("\r");
                } else {
                    submit();
                }
                return true;
            case KeyEvent.KEYCODE_DEL:
                if (raw) {
                    rawInput.onInput("\u007f");
                } else if (input.length() > 0) {
                    input.delete(input.length() - 1, input.length());
                    inputChanged();
                }
                return true;
            default:
                int named = encodedKey(event.getKeyCode());
                if (named != 0) {
                    if (raw) {
                        rawInput.onInput(KeyEncoder.encode(named, event.isCtrlPressed(),
                                event.isAltPressed(), event.isShiftPressed(),
                                screen.applicationCursorKeys()));
                    }
                    return true;
                }
                int unicode = event.getUnicodeChar();
                if (unicode >= 0x20) {
                    if (raw) {
                        rawInput.onInput(KeyEncoder.encodeCharacter((char) unicode,
                                event.isCtrlPressed(), event.isAltPressed()));
                    } else {
                        input.append((char) unicode);
                        inputChanged();
                    }
                    return true;
                }
                return false;
        }
    }

    /** The module's key id for an Android key code, or 0 for a text key. */
    private static int encodedKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
                return KeyEncoder.UP;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return KeyEncoder.DOWN;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return KeyEncoder.RIGHT;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return KeyEncoder.LEFT;
            case KeyEvent.KEYCODE_MOVE_HOME:
                return KeyEncoder.HOME;
            case KeyEvent.KEYCODE_MOVE_END:
                return KeyEncoder.END;
            case KeyEvent.KEYCODE_PAGE_UP:
                return KeyEncoder.PAGE_UP;
            case KeyEvent.KEYCODE_PAGE_DOWN:
                return KeyEncoder.PAGE_DOWN;
            case KeyEvent.KEYCODE_INSERT:
                return KeyEncoder.INSERT;
            case KeyEvent.KEYCODE_FORWARD_DEL:
                return KeyEncoder.DELETE;
            case KeyEvent.KEYCODE_ESCAPE:
                return KeyEncoder.ESCAPE;
            case KeyEvent.KEYCODE_TAB:
                return KeyEncoder.TAB;
            case KeyEvent.KEYCODE_F1:
                return KeyEncoder.F1;
            case KeyEvent.KEYCODE_F2:
                return KeyEncoder.F2;
            case KeyEvent.KEYCODE_F3:
                return KeyEncoder.F3;
            case KeyEvent.KEYCODE_F4:
                return KeyEncoder.F4;
            case KeyEvent.KEYCODE_F5:
                return KeyEncoder.F5;
            case KeyEvent.KEYCODE_F6:
                return KeyEncoder.F6;
            case KeyEvent.KEYCODE_F7:
                return KeyEncoder.F7;
            case KeyEvent.KEYCODE_F8:
                return KeyEncoder.F8;
            case KeyEvent.KEYCODE_F9:
                return KeyEncoder.F9;
            case KeyEvent.KEYCODE_F10:
                return KeyEncoder.F10;
            case KeyEvent.KEYCODE_F11:
                return KeyEncoder.F11;
            case KeyEvent.KEYCODE_F12:
                return KeyEncoder.F12;
            default:
                return 0;
        }
    }

    /**
     * True while a program owns the screen: it draws the text, so keys go to it
     * now rather than into a prompt this view does not draw on the alternate
     * screen.
     */
    boolean forwardsRawInput() {
        return log.acceptsInput() && rawInput != null
                && (directInput || screen.isAlternate());
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocused) {
        super.onFocusChanged(gainFocus, direction, previouslyFocused);
        reportFocus(gainFocus);
        if (!gainFocus || log.isReadOnly()) {
            return;
        }
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.restartInput(this);
        }
    }

    /**
     * Tells a program that asked for focus events (DEC modes 1004/2031) when
     * the view comes and goes, as xterm does with CSI I and CSI O.
     */
    private void reportFocus(boolean hasFocus) {
        if (rawInput == null || !screen.focusReporting()) {
            return;
        }
        rawInput.onInput(hasFocus ? "\u001b[I" : "\u001b[O");
    }

    /**
     * Touch is either the reader's scroll or the program's mouse.
     *
     * <p>While a program has mouse tracking on, one finger is a mouse: a tap
     * presses and releases, a drag presses, moves and releases. A second
     * finger turns the gesture into wheel ticks, so a TUI can still be
     * scrolled. With tracking off the view keeps its own scrolling, fling and
     * tap-to-type behaviour and sends no mouse bytes.
     */
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        // A gesture that starts here belongs to the terminal, not to a
        // scrolling ancestor. Without this an embedding ScrollView intercepts
        // the drag after touch slop, sends ACTION_CANCEL, and the history
        // cannot be reached; the same is true for a program's mouse drag.
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                disallowParentIntercept(true);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                disallowParentIntercept(false);
                break;
            default:
                break;
        }
        if (mouseReporting()) {
            return onMouseTouch(event);
        }
        return onScrollTouch(event);
    }

    /** Keeps a parent ScrollView from taking a gesture the view owns. */
    private void disallowParentIntercept(boolean disallow) {
        ViewParent parent = getParent();
        if (parent != null) {
            parent.requestDisallowInterceptTouchEvent(disallow);
        }
    }

    /** True when a program's tracking mode has somewhere to send its reports. */
    private boolean mouseReporting() {
        return rawInput != null && screen.mouseMode() != 0;
    }

    /**
     * A touch that is the program's mouse: press/drag/release, or the wheel
     * from two fingers.
     */
    private boolean onMouseTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                flinger.forceFinished(true);
                beginMouseGesture(event);
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                // A second finger means the wheel. A press that already
                // reached the program is released first so it cannot stay held
                // while the view scrolls.
                if (mousePressSent) {
                    sendMouse(MouseEncoder.RELEASE, mouseButton,
                            mouseLastCol, mouseLastRow, event);
                    mousePressSent = false;
                }
                wheelGesture = true;
                wheelLastY = pointerY(event);
                wheelRemainder = 0;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (wheelGesture) {
                    wheel(event);
                } else {
                    dragMouse(event);
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                // Stay in the wheel gesture until the last finger lifts, so
                // the remaining finger does not become a click.
                return true;
            case MotionEvent.ACTION_UP:
                if (wheelGesture) {
                    wheelGesture = false;
                    recycleVelocity();
                    return true;
                }
                finishMouseGesture(event);
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (mousePressSent) {
                    sendMouse(MouseEncoder.RELEASE, mouseButton,
                            mouseLastCol, mouseLastRow, event);
                    mousePressSent = false;
                }
                wheelGesture = false;
                recycleVelocity();
                return true;
            default:
                return true;
        }
    }

    private void beginMouseGesture(MotionEvent event) {
        mouseButton = MouseEncoder.LEFT;
        mouseDownX = event.getX();
        mouseDownY = event.getY();
        mouseDownCol = columnAt(mouseDownX);
        mouseDownRow = rowAt(mouseDownY);
        mouseLastCol = mouseDownCol;
        mouseLastRow = mouseDownRow;
        mousePressSent = false;
        mouseDragged = false;
        wheelGesture = false;
        wheelRemainder = 0;
    }

    /**
     * A one-finger move: the press waits until the gesture is known to be a
     * drag, so a second finger can start a wheel without leaving a click.
     */
    private void dragMouse(MotionEvent event) {
        if (!mousePressSent) {
            if (!pastTapSlop(event)) {
                return;
            }
            // The press belongs where the finger went down, then the motion
            // that showed the gesture is a drag.
            if (!sendMouse(MouseEncoder.PRESS, mouseButton,
                    mouseDownCol, mouseDownRow, event)) {
                return;
            }
            mousePressSent = true;
            mouseDragged = true;
        }
        int col = columnAt(event.getX());
        int row = rowAt(event.getY());
        if (col == mouseLastCol && row == mouseLastRow) {
            return;
        }
        sendMouse(MouseEncoder.MOTION, mouseButton, col, row, event);
        mouseLastCol = col;
        mouseLastRow = row;
    }

    /** A tap sends its press and release together; a drag already sent both ends. */
    private void finishMouseGesture(MotionEvent event) {
        int col = columnAt(event.getX());
        int row = rowAt(event.getY());
        if (!mousePressSent) {
            mousePressSent = sendMouse(MouseEncoder.PRESS, mouseButton,
                    mouseDownCol, mouseDownRow, event);
        }
        if (mousePressSent) {
            sendMouse(MouseEncoder.RELEASE, mouseButton, col, row, event);
        }
        if (!mouseDragged && log.acceptsInput()) {
            accessibility.focusForTyping();
        }
        mousePressSent = false;
        recycleVelocity();
    }

    /**
     * Two fingers scroll the program with wheel ticks.
     *
     * <p>Fingers moving down pull older content into view, which is wheel up,
     * the same direction the reader's drag uses. One tick is one row.
     */
    private void wheel(MotionEvent event) {
        float y = pointerY(event);
        wheelRemainder += y - wheelLastY;
        wheelLastY = y;
        int ticks = (int) (wheelRemainder / Math.max(1f, cellHeight));
        if (ticks == 0) {
            return;
        }
        wheelRemainder -= ticks * cellHeight;
        int col = columnAt(pointerX(event));
        int row = rowAt(y);
        int button = ticks > 0 ? MouseEncoder.WHEEL_UP : MouseEncoder.WHEEL_DOWN;
        for (int i = 0; i < Math.abs(ticks); i++) {
            sendMouse(MouseEncoder.WHEEL, button, col, row, event);
        }
        mouseLastCol = col;
        mouseLastRow = row;
    }

    private boolean pastTapSlop(MotionEvent event) {
        return Math.abs(event.getX() - mouseDownX) >= Math.max(1f, cellWidth / 2)
                || Math.abs(event.getY() - mouseDownY) >= Math.max(1f, cellHeight / 2);
    }

    /** The cell a coordinate lands in, clamped to the grid. */
    private int columnAt(float x) {
        return Math.max(0, Math.min(screen.cols() - 1,
                (int) (x / Math.max(1f, cellWidth))));
    }

    private int rowAt(float y) {
        return Math.max(0, Math.min(screen.rows() - 1,
                (int) (y / Math.max(1f, cellHeight))));
    }

    private static float pointerX(MotionEvent event) {
        float sum = 0;
        for (int i = 0; i < event.getPointerCount(); i++) {
            sum += event.getX(i);
        }
        return sum / event.getPointerCount();
    }

    private static float pointerY(MotionEvent event) {
        float sum = 0;
        for (int i = 0; i < event.getPointerCount(); i++) {
            sum += event.getY(i);
        }
        return sum / event.getPointerCount();
    }

    /** Sends one report, or nothing when the mode does not want it. */
    private boolean sendMouse(int event, int button, int col, int row,
            MotionEvent source) {
        if (rawInput == null) {
            return false;
        }
        String bytes = MouseEncoder.encode(screen.mouseMode(), screen.mouseEncoding(),
                event, button, col, row,
                (source.getMetaState() & KeyEvent.META_SHIFT_ON) != 0,
                (source.getMetaState() & KeyEvent.META_ALT_ON) != 0,
                (source.getMetaState() & KeyEvent.META_CTRL_ON) != 0);
        if (bytes.isEmpty()) {
            return false;
        }
        rawInput.onInput(bytes);
        return true;
    }

    /**
     * A real wheel, from a mouse or a trackpad, becomes the same wheel buttons
     * the two-finger gesture sends.
     */
    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (!mouseReporting() || event.getActionMasked() != MotionEvent.ACTION_SCROLL) {
            return super.onGenericMotionEvent(event);
        }
        float vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        float horizontal = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
        int button = 0;
        if (vertical > 0) {
            button = MouseEncoder.WHEEL_UP;
        } else if (vertical < 0) {
            button = MouseEncoder.WHEEL_DOWN;
        } else if (horizontal > 0) {
            button = MouseEncoder.WHEEL_RIGHT;
        } else if (horizontal < 0) {
            button = MouseEncoder.WHEEL_LEFT;
        }
        if (button == 0) {
            return super.onGenericMotionEvent(event);
        }
        sendMouse(MouseEncoder.WHEEL, button,
                columnAt(event.getX()), rowAt(event.getY()), event);
        return true;
    }

    /**
     * Dragging scrolls the log; a tap still asks for the keyboard.
     *
     * <p>Dragging down pulls older rows into view, the direction the content
     * moves under the finger. The remainder is kept in pixels between events so
     * a slow drag accumulates to a row instead of being rounded away each time.
     */
    private boolean onScrollTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                flinger.forceFinished(true);
                publishFlingRows();
                removeCallbacks(longPress);
                longPressPending = false;
                longPressSelected = false;
                handleDragging = false;
                // A touch on a handle continues the selection. Anywhere else
                // may become a scroll, which leaves the range on its cells, or
                // a tap, which drops it at UP.
                int handle = handleAt(event.getX(), event.getY());
                if (handle != HANDLE_NONE) {
                    handleDragging = true;
                    handleAnchor = handle == HANDLE_START
                            ? selection.anchorIsFirst()
                            : !selection.anchorIsFirst();
                    touchDragging = false;
                    return true;
                }
                touchDownX = event.getX();
                touchDownY = event.getY();
                longPressPending = true;
                postDelayed(longPress,
                        ViewConfiguration.get(getContext()).getLongPressTimeout());
                touchLastY = event.getY();
                touchRemainder = 0;
                touchDragging = false;
                if (touchVelocity == null) {
                    touchVelocity = VelocityTracker.obtain();
                } else {
                    touchVelocity.clear();
                }
                touchVelocity.addMovement(event);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (handleDragging) {
                    dragHandle(event);
                    return true;
                }
                touchVelocity.addMovement(event);
                if (longPressSelected) {
                    // The long press already chose a word; moving now would be
                    // a scroll, and the handles are how this range grows.
                    return true;
                }
                if (longPressPending) {
                    if (Math.abs(event.getX() - touchDownX) <= touchSlop
                            && Math.abs(event.getY() - touchDownY) <= touchSlop) {
                        return true;
                    }
                    // The finger moved before the long press came due, so this
                    // gesture is the reader's scroll, not a selection.
                    longPressPending = false;
                    removeCallbacks(longPress);
                }
                touchRemainder += event.getY() - touchLastY;
                touchLastY = event.getY();
                if (Math.abs(touchRemainder) >= cellHeight / 2) {
                    touchDragging = true;
                }
                int lines = (int) (touchRemainder / cellHeight);
                if (lines != 0) {
                    int before = viewport.offset();
                    log.scrollBy(lines);
                    touchRemainder -= lines * cellHeight;
                    invalidate();
                    if (viewport.offset() != before) {
                        // A reader who scrolls gets different rows; a service
                        // that cached the old ones must be told.
                        accessibility.contentChanged();
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                if (handleDragging) {
                    handleDragging = false;
                    recycleVelocity();
                    selectionChanged();
                    return true;
                }
                if (longPressSelected) {
                    longPressSelected = false;
                    recycleVelocity();
                    return true;
                }
                if (longPressPending) {
                    longPressPending = false;
                    recycleVelocity();
                    // The timer runs on this thread. A frame that outlives the
                    // timeout leaves the whole gesture queued, so UP can be
                    // handled before the callback that DOWN posted. The finger
                    // was still held for the timeout: that is a long press, not
                    // a tap, and the API 35 emulator's first draw of forty-three
                    // rows is long enough to starve it.
                    if (event.getEventTime() - event.getDownTime()
                            >= ViewConfiguration.get(getContext()).getLongPressTimeout()) {
                        selection.selectWordOrLineAt(rowAt(touchDownY),
                                columnAt(touchDownX));
                        selectionChanged();
                        return true;
                    }
                    clearSelection();
                    if (log.acceptsInput()) {
                        accessibility.focusForTyping();
                    }
                    return true;
                }
                touchVelocity.addMovement(event);
                touchVelocity.computeCurrentVelocity(1000);
                if (touchDragging) {
                    // A scroll keeps the selection: it names buffer rows, so
                    // the range is still on its text after the viewport moves.
                    fling((int) touchVelocity.getYVelocity());
                } else {
                    clearSelection();
                    if (log.acceptsInput()) {
                        accessibility.focusForTyping();
                    }
                }
                recycleVelocity();
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                longPressPending = false;
                longPressSelected = false;
                handleDragging = false;
                recycleVelocity();
                return true;
            default:
                return true;
        }
    }

    /**
     * The handle under a point, if any: nearest wins when a one-cell selection
     * puts the two handles a column apart.
     */
    private int handleAt(float x, float y) {
        if (selection.isEmpty()) {
            return HANDLE_NONE;
        }
        float radius = Math.max(24f, Math.min(cellWidth, cellHeight));
        int startRow = selection.startRow();
        int endRow = selection.endRow();
        float startX = selection.startCol() * cellWidth;
        float startY = (startRow + 0.5f) * cellHeight;
        float endX = (selection.endCol() + 1) * cellWidth;
        float endY = (endRow + 0.5f) * cellHeight;
        boolean startVisible = startRow >= 0 && startRow < screen.rows();
        boolean endVisible = endRow >= 0 && endRow < screen.rows();
        float startDistance = startVisible
                ? distance(x, y, startX, startY) : Float.MAX_VALUE;
        float endDistance = endVisible
                ? distance(x, y, endX, endY) : Float.MAX_VALUE;
        if (startDistance > radius && endDistance > radius) {
            return HANDLE_NONE;
        }
        return startDistance <= endDistance ? HANDLE_START : HANDLE_END;
    }

    private static float distance(float x, float y, float toX, float toY) {
        float dx = x - toX;
        float dy = y - toY;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    /**
     * Moves the dragged handle to the finger, and scrolls the viewport when the
     * finger leaves it so a range can cross from the live grid into history.
     */
    private void dragHandle(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();
        float edge = Math.max(1f, cellHeight);
        int row;
        int before = viewport.offset();
        if (y < edge && viewport.offset() < viewport.maxOffset()) {
            // Held at the top: pull an older history row in and keep the handle
            // on the edge, so a drag can walk back through the scrollback.
            log.scrollBy(1);
            row = 0;
        } else if (y > getHeight() - edge && viewport.offset() > 0) {
            log.scrollBy(-1);
            row = screen.rows() - 1;
        } else {
            row = rowAt(y);
        }
        if (viewport.offset() != before) {
            accessibility.contentChanged();
        }
        int col = columnAt(x);
        if (handleAnchor) {
            selection.setAnchor(row, col);
        } else {
            selection.setFocus(row, col);
        }
        invalidate();
    }

    private void recycleVelocity() {
        if (touchVelocity != null) {
            touchVelocity.recycle();
            touchVelocity = null;
        }
    }

    /** Carries the drag on at finger speed, bounded by the stored history. */
    private void fling(int velocityY) {
        int max = viewport.maxOffset();
        if (max == 0 || Math.abs(velocityY) < 200) {
            return;
        }
        int row = Math.max(1, Math.round(cellHeight));
        flinger.fling(0, viewport.offset() * row, 0, velocityY, 0, 0,
                0, max * row);
        postInvalidateOnAnimation();
    }

    /** A fling's frames: the offset follows the scroller until it settles. */
    @Override
    public void computeScroll() {
        if (!flinger.computeScrollOffset()) {
            publishFlingRows();
            return;
        }
        if (screen.isAlternate()) {
            flinger.forceFinished(true);
            publishFlingRows();
            return;
        }
        int before = viewport.offset();
        log.scrollTo(Math.round((float) flinger.getCurrY() / cellHeight));
        if (viewport.offset() != before) {
            flingMoved = true;
        }
        if (flinger.isFinished()) {
            publishFlingRows();
        }
        postInvalidateOnAnimation();
    }

    /**
     * Publishes the rows a fling left in view, once.
     *
     * <p>A fling is many frames, and an event per frame is a stream of content
     * changes no service can use. The rows are published when the scroller
     * settles, or when a new touch stops it early.
     */
    private void publishFlingRows() {
        if (!flingMoved) {
            return;
        }
        flingMoved = false;
        accessibility.contentChanged();
    }

    void submit() {
        if (!log.acceptsInput()) {
            return;
        }
        String line = input.toString();
        input.clear();
        inputChanged();
        accessibility.submitted(line);
        if (listener != null) {
            listener.onLine(line);
        }
    }

    void inputChanged() {
        if (!log.acceptsInput()) {
            return;
        }
        // Typing is for the live prompt, so it brings a scrolled-back view home.
        int before = viewport.offset();
        log.scrollToBottom();
        invalidate();
        accessibility.textChanged();
        if (viewport.offset() != before) {
            accessibility.contentChanged();
        }
    }

    // --- accessibility ---------------------------------------------------------

    @Override
    public AccessibilityNodeProvider getAccessibilityNodeProvider() {
        return accessibility.provider();
    }

    @Override
    public CharSequence getAccessibilityClassName() {
        return TerminalView.class.getName();
    }

    /** The same subtree, for a framework that asks the view rather than the provider. */
    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName(TerminalView.class.getName());
        accessibility.addRowsTo(info);
        accessibility.addSelectionTo(info);
    }

    /**
     * Runs the selection actions for a framework that dispatches them to the
     * view rather than the node provider. The provider's host node routes the
     * same action ids through {@link TerminalAccessibility}, so a service sees
     * one action list and either path works.
     */
    @Override
    public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (accessibility.performHostAction(action, arguments)) {
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    /** The row height the accessibility bounds are measured with. */
    float cellHeight() {
        return cellHeight;
    }

    /** Hands text to the running program, if one owns the screen. */
    void programInput(String text) {
        if (log.acceptsInput() && rawInput != null) {
            rawInput.onInput(text);
        }
    }
}
