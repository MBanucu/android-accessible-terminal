package io.github.mbanucu.terminal;

/**
 * The read-only log pane's model: line appends, history and follow state.
 *
 * <p>{@link TerminalView} feeds a program's bytes into the grid. A log pane has
 * no program: it appends finished lines, and the interesting decisions are how
 * a bare {@code \n} becomes a full line and whether new output follows the
 * bottom or leaves a reader where they scrolled to. Both live here, apart from
 * {@code android.*}, so the JVM suite can check them without a view.
 *
 * <p>Following reuses {@link Viewport}'s offset: there is no second scroll
 * position. At the bottom, output keeps the bottom in view; scrolled back, or
 * paused with {@link #setFollowOutput(boolean)}, output moves the offset by the
 * rows it pushed into history so the row being read stays where it is.
 */
final class TerminalLog {

    private final Screen screen;
    private final Viewport viewport;
    private boolean readOnly;
    private boolean followOutput = true;

    TerminalLog(Screen screen, Viewport viewport) {
        this.screen = screen;
        this.viewport = viewport;
    }

    /**
     * Turns a log's bare line feeds into the CR LF a terminal needs.
     *
     * <p>A terminal's line feed only moves down; the carriage return is what
     * puts the next line at column zero. A log written with {@code \n} alone
     * therefore staircases. Existing CR LF pairs are left alone, and a lone CR
     * is left as the carriage return it is (a progress line).
     */
    static String normalize(CharSequence text) {
        if (text == null || text.length() == 0) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length() + 8);
        char previous = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' && previous != '\r') {
                out.append('\r');
            }
            out.append(c);
            previous = c;
        }
        return out.toString();
    }

    /**
     * One line: the text, normalised, then a CR LF unless it already ends in a
     * line break. An empty argument writes a blank line.
     */
    static String lineText(CharSequence text) {
        String normalized = normalize(text);
        if (normalized.endsWith("\n") || normalized.endsWith("\r")) {
            return normalized;
        }
        return normalized + "\r\n";
    }

    void setReadOnly(boolean readOnly) {
        this.readOnly = readOnly;
    }

    boolean isReadOnly() {
        return readOnly;
    }

    /** True while the view may accept keys, committed text and paste. */
    boolean acceptsInput() {
        return !readOnly;
    }

    /** The answer {@code onCheckIsTextEditor} gives: false in a log pane. */
    boolean isTextEditor() {
        return !readOnly;
    }

    /**
     * Sets following, and returns to the live output when it is turned on.
     *
     * <p>Asking to follow while scrolled back is the host saying "show the
     * newest line"; leaving the offset where it was would answer
     * {@link #isFollowingOutput()} with false and keep the reader where they
     * were. Off only pauses: a reader keeps the row they are on.
     */
    void setFollowOutput(boolean followOutput) {
        this.followOutput = followOutput;
        if (followOutput) {
            viewport.scrollToBottom();
        }
    }

    /** True while output is keeping the bottom in view. */
    boolean isFollowingOutput() {
        return followOutput && viewport.atBottom();
    }

    /** A reader's scroll; reaching the bottom resumes following. */
    void scrollBy(int lines) {
        viewport.scrollBy(lines);
        followOutput = viewport.atBottom();
    }

    /** A fling's frame; the same rule as a finger's scroll. */
    void scrollTo(int lines) {
        viewport.scrollTo(lines);
        followOutput = viewport.atBottom();
    }

    /** An explicit return to the live output, which also resumes following. */
    void scrollToBottom() {
        viewport.scrollToBottom();
        followOutput = true;
    }

    void feed(String chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        int before = screen.historyRows();
        screen.feed(chunk);
        afterOutput(screen.historyRows() - before);
    }

    /** Appends text as given, with bare line feeds normalised. */
    void append(CharSequence text) {
        feed(normalize(text));
    }

    /** Appends one line, adding the CR LF when the text does not end in one. */
    void appendLine(CharSequence text) {
        feed(lineText(text));
    }

    /**
     * Keeps the reader's row still, or keeps the bottom in view.
     *
     * <p>At the bottom with following on, nothing has to move. Otherwise every
     * row that entered history moves the offset by one: the same arithmetic
     * {@link Viewport#followOutput(int)} does, including the paused-at-bottom
     * case where the flag is off and there is no reader scroll to preserve.
     */
    void afterOutput(int historyAdded) {
        if (screen.isAlternate()) {
            viewport.scrollToBottom();
            return;
        }
        if (followOutput && viewport.atBottom()) {
            viewport.scrollToBottom();
        } else if (historyAdded > 0) {
            viewport.scrollBy(historyAdded);
        }
        viewport.clamp();
    }

    /** Drops the content and returns to a live, empty pane at the bottom. */
    void clear() {
        screen.clear();
        viewport.scrollToBottom();
        followOutput = true;
    }

    /**
     * The pixel height a pane with {@code contentRows} rows asks for.
     *
     * <p>{@link TerminalView#fitContentHeight(int)} passes the view's current
     * cell height, so a pane that set a readable text size gets the height of
     * its taller rows rather than the default 9sp ones. At least four rows are
     * kept, and the caller's maximum wins over the content.
     */
    static int fittedHeight(int contentRows, float cellHeight, int maxHeightPx) {
        int rows = Math.max(4, contentRows);
        return Math.min(maxHeightPx, (int) Math.ceil(rows * cellHeight));
    }

    void setHistoryLimit(int lines) {
        screen.setHistoryLimit(lines);
        viewport.clamp();
    }
}
