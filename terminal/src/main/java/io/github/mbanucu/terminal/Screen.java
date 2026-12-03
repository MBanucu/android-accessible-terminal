package io.github.mbanucu.terminal;

import java.util.Arrays;

/**
 * A character grid: the part of a terminal that makes a full-screen program
 * visible.
 *
 * <p>opencode draws its interface by moving the cursor around the alternate
 * screen and erasing regions, so a view that only splits output on newlines ends
 * up showing the leftovers between escape sequences. This keeps cells, applies
 * the escapes that place, erase and scroll text, and keeps the foreground and
 * background each cell was drawn with — a row of cells is a row of text, and a
 * TUI's box is usually the background behind spaces.
 *
 * <p>Enough of ECMA-48 for a TUI, not an emulator: no scrolling regions across
 * buffers, no fonts, no mouse reports of its own (the view encodes those), no
 * replies to device queries of its own (a {@link ReplySink} carries them).
 */
final class Screen implements EscapeParser.Handler {

    /** The xterm page's scrollback depth, so the native view starts at parity. */
    static final int DEFAULT_HISTORY_LINES = 3000;

    private final EscapeParser parser = new EscapeParser(this);
    /** Where answers to a program's queries go; null means stay quiet. */
    private ReplySink replySink;
    private final CsiCommands commands = new CsiCommands(this);
    private final Modes modes = new Modes();
    private String[][] main;
    private String[][] alt;
    /** Whether each row of the primary buffer continues on the next row. */
    private boolean[] mainWrapped;
    private boolean[] altWrapped;
    /** Whether each row of the buffer being drawn into continues below. */
    private boolean[] wrapped;
    /** Foreground per cell as 0xRRGGBB, or 0 for the view's default. */
    private int[][] mainFg;
    private int[][] altFg;
    /** Background per cell as 0xRRGGBB, or 0 for the view's default. */
    private int[][] mainBg;
    private int[][] altBg;
    /** SGR attributes per cell, as {@link CellAttributes} bits. */
    private int[][] mainAttr;
    private int[][] altAttr;
    /** The buffer being drawn into: {@link #main} or {@link #alt}. */
    private String[][] cells;
    /** The foregrounds of the buffer being drawn into. */
    private int[][] colours;
    /** The backgrounds of the buffer being drawn into. */
    private int[][] backgrounds;
    /** The SGR attributes of the buffer being drawn into. */
    private int[][] attributes;
    private final Sgr sgr = new Sgr();
    /**
     * The last base character written, for REP: a run of spaces is one REP.
     * Combining marks do not replace it - they are not graphic characters.
     */
    private String lastCell = Cell.BLANK;
    private int cols;
    private int rows;
    private int cursorRow;
    private int cursorCol;
    private boolean wrapPending;
    private boolean alternate;
    private int savedRow;
    private int savedCol;
    private int scrollTop;
    private int scrollBottom;
    /**
     * Whether a row shrink has put the grid's bottom at the bottom of the view.
     *
     * <p>Once that has happened, growing adds rows at the top so the rows the
     * shell left at the bottom stay there. Before the first shrink there is no
     * such anchor, and growth keeps the old top-down layout the tests and a
     * fresh screen expect.
     */
    private boolean bottomAnchored;
    /** Rows scrolled off the top of the primary screen, oldest first. */
    private final Scrollback scrollback;

    Screen(int cols, int rows) {
        this(cols, rows, DEFAULT_HISTORY_LINES);
    }

    Screen(int cols, int rows, int historyLines) {
        this.cols = cols;
        this.rows = rows;
        this.scrollback = new Scrollback(historyLines);
        main = blank();
        alt = blank();
        mainFg = blankColours();
        altFg = blankColours();
        mainBg = blankColours();
        altBg = blankColours();
        mainAttr = blankColours();
        altAttr = blankColours();
        mainWrapped = new boolean[rows];
        altWrapped = new boolean[rows];
        cells = main;
        colours = mainFg;
        backgrounds = mainBg;
        attributes = mainAttr;
        wrapped = mainWrapped;
        scrollBottom = rows - 1;
    }

    int cols() {
        return cols;
    }

    /**
     * Changes the grid when the view does, keeping the newest rows.
     *
     * <p>A program is told about this separately - `ioctl(TIOCSWINSZ)` on a pty
     * this app owns, `stty` for one Termux owns - and redraws to the new size.
     * That redraw is enough for the alternate screen, whose program owns the
     * whole window, but not for a shell: it only writes new output and cannot
     * redraw the history above it.
     *
     * <p>Rows are therefore anchored to the bottom. A shrink keeps the bottom
     * {@code newRows} rows and appends the primary buffer's top rows to
     * {@link #scrollback} in order, so nothing that was visible disappears from
     * both the grid and the history. The alternate buffer has no history, so its
     * top rows are dropped; a full-screen program redraws them. The cursor and
     * the saved cursor move with the rows they were on.
     *
     * <p>Growing after a shrink adds the new rows at the top, which keeps the
     * bottom - the shell's prompt - where it was and means a later shrink does
     * not push the same rows into history twice. Before the first shrink, growth
     * keeps the existing top-down layout.
     *
     * @return how many primary rows moved into history
     */
    int resize(int newCols, int newRows) {
        if (newCols < 2 || newRows < 1 || (newCols == cols && newRows == rows)) {
            return 0;
        }
        int dropped = Math.max(0, rows - newRows);
        int added = Math.max(0, newRows - rows);
        int shift;
        if (dropped > 0) {
            // Copy the rows before scrollback.resize trims them to the new
            // width, so a narrow shrink cuts them exactly as it did before.
            for (int row = 0; row < dropped; row++) {
                scrollback.add(new HistoryRow(main[row].clone(), mainFg[row].clone(),
                        mainBg[row].clone(), mainAttr[row].clone(), mainWrapped[row]));
            }
            bottomAnchored = true;
            shift = -dropped;
        } else if (added > 0 && bottomAnchored) {
            shift = added;
        } else {
            shift = 0;
        }
        scrollback.resize(newCols);
        main = copy(main, cols, rows, newCols, newRows, shift);
        alt = copy(alt, cols, rows, newCols, newRows, shift);
        mainFg = copyColours(mainFg, cols, rows, newCols, newRows, shift);
        altFg = copyColours(altFg, cols, rows, newCols, newRows, shift);
        mainBg = copyColours(mainBg, cols, rows, newCols, newRows, shift);
        altBg = copyColours(altBg, cols, rows, newCols, newRows, shift);
        mainAttr = copyColours(mainAttr, cols, rows, newCols, newRows, shift);
        altAttr = copyColours(altAttr, cols, rows, newCols, newRows, shift);
        mainWrapped = copyFlags(mainWrapped, rows, newRows, shift);
        altWrapped = copyFlags(altWrapped, rows, newRows, shift);
        cells = alternate ? alt : main;
        colours = alternate ? altFg : mainFg;
        backgrounds = alternate ? altBg : mainBg;
        attributes = alternate ? altAttr : mainAttr;
        wrapped = alternate ? altWrapped : mainWrapped;
        cols = newCols;
        rows = newRows;
        scrollTop = 0;
        scrollBottom = rows - 1;
        cursorRow = Math.max(0, Math.min(rows - 1, cursorRow + shift));
        cursorCol = Math.min(cursorCol, cols - 1);
        savedRow = Math.max(0, Math.min(rows - 1, savedRow + shift));
        wrapPending = false;
        return dropped;
    }

    /**
     * Drops the history and the grid, homes the cursor and clears SGR.
     *
     * <p>This is the view's {@code clear()} for a read-only log: it is not a
     * program's ED 2 + ED 3, which leave the cursor and the attributes where the
     * program put them. The alternate buffer keeps its contents when it is not
     * the one being drawn into; a program that owns it will repaint.
     */
    void clear() {
        scrollback.clear();
        for (int row = 0; row < rows; row++) {
            Arrays.fill(main[row], Cell.BLANK);
            Arrays.fill(alt[row], Cell.BLANK);
            Arrays.fill(mainFg[row], 0);
            Arrays.fill(altFg[row], 0);
            Arrays.fill(mainBg[row], 0);
            Arrays.fill(altBg[row], 0);
            Arrays.fill(mainAttr[row], 0);
            Arrays.fill(altAttr[row], 0);
        }
        Arrays.fill(mainWrapped, false);
        Arrays.fill(altWrapped, false);
        cursorRow = 0;
        cursorCol = 0;
        savedRow = 0;
        savedCol = 0;
        wrapPending = false;
        lastCell = Cell.BLANK;
        scrollTop = 0;
        scrollBottom = rows - 1;
        bottomAnchored = false;
        sgr.reset();
    }

    /** Bounds the scrollback, keeping the newest rows; 0 keeps no history. */
    void setHistoryLimit(int lines) {
        scrollback.setLimit(lines);
    }

    private static String[][] copy(String[][] from, int fromCols, int fromRows, int toCols,
            int toRows, int shift) {
        String[][] to = new String[toRows][toCols];
        for (String[] row : to) {
            Arrays.fill(row, Cell.BLANK);
        }
        int keepCols = Math.min(fromCols, toCols);
        for (int fromRow = 0; fromRow < fromRows; fromRow++) {
            int toRow = fromRow + shift;
            if (toRow < 0 || toRow >= toRows) {
                continue;
            }
            System.arraycopy(from[fromRow], 0, to[toRow], 0, keepCols);
            // Narrowing can cut a wide glyph in half. Its base cannot fill the
            // column after it, so drop it rather than draw over the edge.
            if (keepCols == toCols && toCols < fromCols
                    && Cell.width(to[toRow][toCols - 1]) == 2) {
                to[toRow][toCols - 1] = Cell.BLANK;
            }
        }
        return to;
    }

    private static int[][] copyColours(int[][] from, int fromCols, int fromRows,
            int toCols, int toRows, int shift) {
        int[][] to = new int[toRows][toCols];
        int keepCols = Math.min(fromCols, toCols);
        for (int fromRow = 0; fromRow < fromRows; fromRow++) {
            int toRow = fromRow + shift;
            if (toRow < 0 || toRow >= toRows) {
                continue;
            }
            System.arraycopy(from[fromRow], 0, to[toRow], 0, keepCols);
        }
        return to;
    }

    private static boolean[] copyFlags(boolean[] from, int fromRows, int toRows, int shift) {
        boolean[] to = new boolean[toRows];
        for (int fromRow = 0; fromRow < fromRows; fromRow++) {
            int toRow = fromRow + shift;
            if (toRow >= 0 && toRow < toRows) {
                to[toRow] = from[fromRow];
            }
        }
        return to;
    }

    int rows() {
        return rows;
    }

    int cursorRow() {
        return Math.max(0, Math.min(rows - 1, cursorRow));
    }

    int cursorCol() {
        return Math.max(0, Math.min(cols - 1, cursorCol));
    }

    /** One row, without the blank cells on its right. */
    String line(int row) {
        if (row < 0 || row >= rows) {
            return "";
        }
        String[] rowCells = cells[row];
        int end = cols;
        while (end > 0 && Cell.isBlank(rowCells[end - 1])) {
            end--;
        }
        StringBuilder text = new StringBuilder(end);
        for (int col = 0; col < end; col++) {
            // A continuation cell is half of a wide glyph, not a character.
            if (!Cell.isContinuation(rowCells[col])) {
                text.append(rowCells[col]);
            }
        }
        return text.toString();
    }

    /**
     * The last row of the grid that holds content, or {@code -1} when it has none.
     *
     * <p>Text counts, and so does a row of spaces a TUI painted with a
     * background or drew with an SGR attribute: {@link #line(int)} trims those
     * spaces, so the cell arrays decide. Trailing rows without content are
     * inert, and a log pane sized to the grid leaves them as blank height below
     * the last line.
     */
    int lastContentRow() {
        for (int row = rows - 1; row >= 0; row--) {
            if (!line(row).isEmpty()) {
                return row;
            }
            for (int col = 0; col < cols; col++) {
                if (attributes[row][col] != 0 || backgrounds[row][col] != 0) {
                    return row;
                }
            }
        }
        return -1;
    }

    /** One cell's text: a base code point and its marks, or the continuation sentinel. */
    String cell(int row, int col) {
        if (row < 0 || row >= rows || col < 0 || col >= cols) {
            return Cell.BLANK;
        }
        return cells[row][col];
    }

    /** The background of one cell: 0xRRGGBB, or 0 for the view's default. */
    int background(int row, int col) {
        if (row < 0 || row >= rows || col < 0 || col >= cols) {
            return 0;
        }
        return backgrounds[row][col];
    }

    /** The foreground of one cell: 0xRRGGBB, or 0 for the view's default. */
    int foreground(int row, int col) {
        if (row < 0 || row >= rows || col < 0 || col >= cols) {
            return 0;
        }
        return colours[row][col];
    }

    /** One history cell's text: a cluster, or the continuation sentinel. */
    String historyCell(int row, int col) {
        return scrollback.cell(row, col);
    }

    /** The SGR attributes one cell was drawn with, as {@link CellAttributes} bits. */
    int attribute(int row, int col) {
        if (row < 0 || row >= rows || col < 0 || col >= cols) {
            return 0;
        }
        return attributes[row][col];
    }

    /** The SGR attributes one history cell was drawn with. */
    int historyAttribute(int row, int col) {
        return scrollback.attribute(row, col);
    }

    /** The whole screen, blank rows dropped from the end. */
    String text() {
        StringBuilder all = new StringBuilder();
        int last = rows - 1;
        while (last >= 0 && line(last).isEmpty()) {
            last--;
        }
        for (int row = 0; row <= last; row++) {
            all.append(line(row));
            // A wrapped row is one logical line cut by the width, so it gets no
            // newline the program never wrote.
            if (!wrapped(row)) {
                all.append('\n');
            }
        }
        return all.toString();
    }

    /** The whole screen with the primary screen's history above it. */
    String textWithHistory() {
        // The alternate screen replaced the program only: its snapshot is the
        // TUI, not the shell history the program covered.
        if (alternate) {
            return text();
        }
        StringBuilder all = new StringBuilder();
        for (int row = 0; row < scrollback.size(); row++) {
            all.append(scrollback.line(row));
            if (!scrollback.wrapped(row)) {
                all.append('\n');
            }
        }
        all.append(text());
        return all.toString();
    }

    /** How many rows have scrolled off the top of the primary screen. */
    int historyRows() {
        return scrollback.size();
    }

    /**
     * How many history rows have been dropped from the front, ever.
     *
     * <p>A selection uses this to name a row by its absolute position in the
     * primary buffer: when the 3000-row scrollback is full, the oldest row is
     * removed and every remaining row's index falls by one. Without this the
     * selection would stay on the same index and quietly copy a different row.
     */
    long historyDropped() {
        return scrollback.dropped();
    }

    /** One history row, oldest first, without its trailing blanks. */
    String historyLine(int row) {
        return scrollback.line(row);
    }

    /** The foreground of one history cell: 0xRRGGBB, or 0 for the default. */
    int historyForeground(int row, int col) {
        return scrollback.foreground(row, col);
    }

    /** The background of one history cell: 0xRRGGBB, or 0 for the default. */
    int historyBackground(int row, int col) {
        return scrollback.background(row, col);
    }

    /** True when the row continues on the next one because it filled the width. */
    boolean wrapped(int row) {
        return row >= 0 && row < rows && wrapped[row];
    }

    /** True when a history row continued on the next one. */
    boolean historyWrapped(int row) {
        return scrollback.wrapped(row);
    }

    /** True while the program is on the alternate screen, i.e. a full-screen app. */
    boolean isAlternate() {
        return alternate;
    }

    /** True while the program has left the caret on, as DEC mode 25 says. */
    boolean cursorVisible() {
        return modes.cursorVisible();
    }

    /** True while the program asked for a blinking caret (mode 12 or DECSCUSR). */
    boolean cursorBlink() {
        return modes.cursorBlink();
    }

    /** True while DECCKM is on and cursor keys should use the SS3 forms. */
    boolean applicationCursorKeys() {
        return modes.applicationCursors();
    }

    /** True between ?2004h and ?2004l, when a paste should be bracketed. */
    boolean bracketedPaste() {
        return modes.bracketedPaste();
    }

    /** The mouse-reporting mode in force (1000, 1002, 1003), or 0. */
    int mouseMode() {
        return modes.mouseMode();
    }

    /** The mouse coordinate encoding in force (1006 or 1015), or 0. */
    int mouseEncoding() {
        return modes.mouseEncoding();
    }

    /** True while the program asked for focus in/out reports (1004/2031). */
    boolean focusReporting() {
        return modes.focusReporting();
    }

    // --- input -----------------------------------------------------------------

    void feed(String chunk) {
        parser.feed(chunk);
    }

    @Override
    public void text(int codePoint) {
        put(codePoint);
    }

    @Override
    public void carriageReturn() {
        cursorCol = 0;
        wrapPending = false;
    }

    @Override
    public void lineFeed() {
        newline();
    }

    @Override
    public void backspace() {
        if (cursorCol > 0) {
            cursorCol--;
        }
        wrapPending = false;
    }

    @Override
    public void tab() {
        cursorCol = Math.min(cols - 1, (cursorCol / 8 + 1) * 8);
        wrapPending = false;
    }

    @Override
    public void controlSequence(String raw, char last) {
        csi(raw, last);
    }

    /** Sets the pty's write path, or null to answer nothing. */
    void setReplySink(ReplySink sink) {
        replySink = sink;
    }

    private void reply(String bytes) {
        if (replySink != null) {
            replySink.send(bytes);
        }
    }

    @Override
    public void operatingSystemCommand(String payload) {
        if (payload.equals("10;?")) {
            reply(Replies.FOREGROUND_COLOUR);
        } else if (payload.equals("11;?")) {
            reply(Replies.BACKGROUND_COLOUR);
        }
    }

    private void csi(String raw, char last) {
        boolean privateMode = raw.startsWith("?");
        String body = privateMode ? raw.substring(1) : raw;
        String[] parts = body.isEmpty() ? new String[0] : body.split(";", -1);
        if (privateMode) {
            if (last == 'h' || last == 'l') {
                applyModes(parts, last == 'h');
            } else if (last == 'u' && body.isEmpty()) {
                // The kitty keyboard query: no enhanced flags are supported.
                reply(Replies.KEYBOARD_FLAGS);
            }
            return;
        }
        if (reportIdentity(body, last)) {
            return;
        }
        commands.dispatch(parts, last);
        wrapPending = false;
    }

    /** DA1, DA2 and XTVERSION: the queries whose answer never changes. */
    private boolean reportIdentity(String body, char last) {
        if (last == 'c') {
            if (body.isEmpty()) {
                reply(Replies.PRIMARY_DEVICE_ATTRIBUTES);
            } else if (body.equals(">")) {
                reply(Replies.SECONDARY_DEVICE_ATTRIBUTES);
            }
            return true;
        }
        if (last == 'q' && body.startsWith(">")) {
            reply(Replies.VERSION);
            return true;
        }
        return false;
    }

    /**
     * The private modes this app understands. The caret, DECCKM and the
     * synchronized update are state that outlives one sequence, so they live in
     * {@link Modes}; the alternate screen swaps buffers, so the screen keeps it.
     */
    private void applyModes(String[] parts, boolean set) {
        for (String part : parts) {
            int mode = number(part, 0);
            if (modes.apply(mode, set)) {
                continue;
            }
            if (mode == 47 || mode == 1047 || mode == 1049) {
                setAlternate(set);
            }
        }
    }



    /** DSR 5 is "are you OK"; DSR 6 is the cursor position report. */
    void deviceStatus(String[] parts) {
        int request = number(parts, 0, 0);
        if (request == 5) {
            reply(Replies.STATUS_OK);
        } else if (request == 6) {
            reply(Replies.cursorPosition(cursorRow(), cursorCol()));
        }
    }

    /**
     * DECSCUSR ({@code CSI Ps SP q}): 1/3/5 blink, 2/4/6 are steady, and 0 goes
     * back to the view's steady default.
     */
    private void cursorStyle(String[] parts) {
        int style = 0;
        if (parts.length > 0) {
            try {
                style = Integer.parseInt(parts[0].trim());
            } catch (NumberFormatException notANumber) {
                return;
            }
        }
        modes.setCursorStyle(style);
    }

    private static int number(String[] parts, int index, int fallback) {
        if (index >= parts.length || parts[index].isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(parts[index]);
        } catch (NumberFormatException notANumber) {
            return fallback;
        }
    }

    private static int number(String part, int fallback) {
        if (part.isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(part);
        } catch (NumberFormatException notANumber) {
            return fallback;
        }
    }

    // --- drawing ---------------------------------------------------------------

    private String[][] blank() {
        String[][] fresh = new String[rows][cols];
        for (String[] row : fresh) {
            Arrays.fill(row, Cell.BLANK);
        }
        return fresh;
    }

    private int[][] blankColours() {
        return new int[rows][cols];
    }

    void moveTo(int row, int col) {
        cursorRow = Math.max(0, Math.min(rows - 1, row - 1));
        cursorCol = Math.max(0, Math.min(cols - 1, col - 1));
        wrapPending = false;
    }

    void moveUp(int lines) {
        cursorRow -= Math.max(1, lines);
        clamp();
    }

    void moveDown(int lines) {
        cursorRow += Math.max(1, lines);
        clamp();
    }

    void moveRight(int columns) {
        cursorCol += Math.max(1, columns);
        clamp();
    }

    void moveLeft(int columns) {
        cursorCol -= Math.max(1, columns);
        clamp();
    }

    void nextLine(int lines) {
        cursorRow += Math.max(1, lines);
        cursorCol = 0;
        clamp();
    }

    void previousLine(int lines) {
        cursorRow -= Math.max(1, lines);
        cursorCol = 0;
        clamp();
    }

    void setColumn(int column) {
        cursorCol = Math.max(1, column) - 1;
        clamp();
    }

    void setRow(int row) {
        cursorRow = Math.max(1, row) - 1;
        clamp();
    }

    void setScrollRegion(int top, int bottom) {
        scrollTop = Math.max(0, top - 1);
        scrollBottom = Math.min(rows - 1, bottom - 1);
        moveTo(1, 1);
    }

    void saveCursor() {
        savedRow = cursorRow;
        savedCol = cursorCol;
    }

    void restoreCursor() {
        cursorRow = savedRow;
        cursorCol = savedCol;
        clamp();
    }

    void applySgr(String[] parts) {
        sgr.apply(parts);
    }

    void applyCursorStyle(String[] parts) {
        cursorStyle(parts);
    }

    private void clamp() {
        cursorRow = Math.max(0, Math.min(rows - 1, cursorRow));
        cursorCol = Math.max(0, Math.min(cols - 1, cursorCol));
        wrapPending = false;
    }

    private void put(int codePoint) {
        if (Cell.isCombining(codePoint)) {
            // A mark belongs to the cell before it, whichever half of a wide
            // glyph the cursor happens to sit on. It takes no column.
            attachMark(codePoint);
            return;
        }
        if (wrapPending) {
            // The row is full and the next glyph continues it: remember that so
            // copy joins the two halves instead of inventing a line break.
            wrapped[cursorRow] = true;
            cursorCol = 0;
            newline();
            wrapPending = false;
        }
        int width = Width.of(codePoint);
        if (width == 2 && cursorCol == cols - 1) {
            // A wide glyph cannot straddle the edge: it moves to the next row
            // whole, and the row it leaves is a wrapped one.
            wrapped[cursorRow] = true;
            cursorCol = 0;
            newline();
        }
        writeCell(cursorRow, cursorCol, Cell.of(codePoint), width);
        lastCell = cells[cursorRow][cursorCol];
        if (cursorCol + width >= cols) {
            wrapPending = true;
        } else {
            cursorCol += width;
        }
    }

    /** Writes one cell and, for a wide glyph, its continuation half. */
    private void writeCell(int row, int col, String text, int width) {
        cells[row][col] = text;
        // Bold is applied here, not when the code is read: SGR 22 turns it off
        // for what follows and leaves what is already on screen bright.
        colours[row][col] = sgr.drawnForeground();
        backgrounds[row][col] = sgr.background();
        attributes[row][col] = sgr.attributes();
        if (width == 2 && col + 1 < cols) {
            // The second cell is a continuation marker, not text; it keeps the
            // same look so a background fills both cells.
            cells[row][col + 1] = Cell.CONTINUATION;
            colours[row][col + 1] = sgr.drawnForeground();
            backgrounds[row][col + 1] = sgr.background();
            attributes[row][col + 1] = sgr.attributes();
        }
    }

    /**
     * Appends a combining mark to the cell before the cursor.
     *
     * <p>At the start of a wrapped row the cell before the cursor is the last
     * cell of the row above, so a mark that arrives after a wrap still finds its
     * base. A mark with nothing before it gets a cell of its own rather than
     * disappearing; that is the one case where a mark advances the cursor.
     */
    private void attachMark(int mark) {
        int row = cursorRow;
        // After a glyph filled the last column the cursor waits on that column
        // instead of moving past it, so the cell just written is the cursor's
        // own cell; otherwise it is the one before.
        int col = wrapPending ? cursorCol : cursorCol - 1;
        if (col < 0 && row > 0 && wrapped[row - 1]) {
            row--;
            col = cols - 1;
        }
        if (col >= 0 && Cell.isContinuation(cells[row][col])) {
            col--;
        }
        if (col >= 0 && !Cell.isContinuation(cells[row][col])) {
            cells[row][col] = Cell.withMark(cells[row][col], mark);
            return;
        }
        writeCell(cursorRow, cursorCol, Cell.of(mark), 1);
        lastCell = cells[cursorRow][cursorCol];
        if (cursorCol + 1 >= cols) {
            wrapPending = true;
        } else {
            cursorCol++;
        }
    }

    /**
     * REP ({@code CSI n b}): the preceding character, n times.
     *
     * <p>Not an optimisation to skip: a terminal is told to fill a cell with a
     * background by writing a space in that background, and xterm-256color
     * advertises REP, so ncurses writes a box's fill as one space and a REP.
     * The base character repeats; combining marks attached to it do not.
     */
    void repeat(int count) {
        int base = Cell.codePoint(lastCell);
        for (int i = 0; i < count; i++) {
            put(base);
        }
    }

    private void newline() {
        wrapPending = false;
        if (cursorRow == scrollBottom) {
            scrollUp(1);
        } else if (cursorRow < rows - 1) {
            cursorRow++;
        }
    }

    void scrollUp(int count) {
        for (int i = 0; i < count; i++) {
            // Only a full-screen scroll of the primary buffer is scrollback: a
            // program scrolling a region owns those rows, and the alternate
            // screen is a full-screen program's own grid, not a log.
            if (!alternate && scrollTop == 0 && scrollBottom == rows - 1) {
                rememberTopRow();
            }
            for (int row = scrollTop; row < scrollBottom; row++) {
                System.arraycopy(cells[row + 1], 0, cells[row], 0, cols);
                System.arraycopy(colours[row + 1], 0, colours[row], 0, cols);
                System.arraycopy(backgrounds[row + 1], 0, backgrounds[row], 0, cols);
                System.arraycopy(attributes[row + 1], 0, attributes[row], 0, cols);
                wrapped[row] = wrapped[row + 1];
            }
            Arrays.fill(cells[scrollBottom], Cell.BLANK);
            Arrays.fill(colours[scrollBottom], 0);
            Arrays.fill(backgrounds[scrollBottom], sgr.background());
            Arrays.fill(attributes[scrollBottom], 0);
            wrapped[scrollBottom] = false;
        }
    }

    /** Copies the top row into history before a full-screen scroll consumes it. */
    private void rememberTopRow() {
        scrollback.add(new HistoryRow(cells[scrollTop].clone(), colours[scrollTop].clone(),
                backgrounds[scrollTop].clone(), attributes[scrollTop].clone(), wrapped[scrollTop]));
    }

    void scrollDown(int count) {
        for (int i = 0; i < count; i++) {
            for (int row = scrollBottom; row > scrollTop; row--) {
                System.arraycopy(cells[row - 1], 0, cells[row], 0, cols);
                System.arraycopy(colours[row - 1], 0, colours[row], 0, cols);
                System.arraycopy(backgrounds[row - 1], 0, backgrounds[row], 0, cols);
                System.arraycopy(attributes[row - 1], 0, attributes[row], 0, cols);
                wrapped[row] = wrapped[row - 1];
            }
            Arrays.fill(cells[scrollTop], Cell.BLANK);
            Arrays.fill(colours[scrollTop], 0);
            Arrays.fill(backgrounds[scrollTop], sgr.background());
            Arrays.fill(attributes[scrollTop], 0);
            wrapped[scrollTop] = false;
        }
    }

    /**
     * Erased cells take the background in force (xterm's "background color
     * erase"), which is what ncurses relies on: a box's fill is written as one
     * space and an ECH to the end of the line, not as a run of spaces.
     */
    void eraseScreen(int mode) {
        if (mode == 3) {
            // ED 3 is xterm's "clear scrollback", not "clear screen": the
            // visible grid stays, which is what a program that clears its
            // scrollback without redrawing relies on.
            scrollback.clear();
            return;
        }
        if (mode == 2) {
            for (String[] row : cells) {
                Arrays.fill(row, Cell.BLANK);
            }
            for (int[] row : colours) {
                Arrays.fill(row, 0);
            }
            for (int[] row : backgrounds) {
                Arrays.fill(row, sgr.background());
            }
            for (int[] row : attributes) {
                Arrays.fill(row, 0);
            }
            Arrays.fill(wrapped, false);
            return;
        }
        if (mode == 1) {
            for (int row = 0; row < cursorRow; row++) {
                Arrays.fill(cells[row], Cell.BLANK);
                Arrays.fill(colours[row], 0);
                Arrays.fill(backgrounds[row], sgr.background());
                Arrays.fill(attributes[row], 0);
                wrapped[row] = false;
            }
            Arrays.fill(cells[cursorRow], 0, Math.min(cols, cursorCol + 1), Cell.BLANK);
            Arrays.fill(colours[cursorRow], 0, Math.min(cols, cursorCol + 1), 0);
            Arrays.fill(backgrounds[cursorRow], 0, Math.min(cols, cursorCol + 1), sgr.background());
            Arrays.fill(attributes[cursorRow], 0, Math.min(cols, cursorCol + 1), 0);
            // The boundary can fall between a wide glyph's halves.
            normalizeRow(cursorRow);
            return;
        }
        Arrays.fill(cells[cursorRow], cursorCol, cols, Cell.BLANK);
        Arrays.fill(colours[cursorRow], cursorCol, cols, 0);
        Arrays.fill(backgrounds[cursorRow], cursorCol, cols, sgr.background());
        Arrays.fill(attributes[cursorRow], cursorCol, cols, 0);
        for (int row = cursorRow + 1; row < rows; row++) {
            Arrays.fill(cells[row], Cell.BLANK);
            Arrays.fill(colours[row], 0);
            Arrays.fill(backgrounds[row], sgr.background());
            Arrays.fill(attributes[row], 0);
            wrapped[row] = false;
        }
        // ED 0 starts at the cursor, which may be the second half of a wide glyph.
        normalizeRow(cursorRow);
    }

    void eraseLine(int mode) {
        if (mode == 2) {
            Arrays.fill(cells[cursorRow], Cell.BLANK);
            Arrays.fill(colours[cursorRow], 0);
            Arrays.fill(backgrounds[cursorRow], sgr.background());
            Arrays.fill(attributes[cursorRow], 0);
            wrapped[cursorRow] = false;
        } else if (mode == 1) {
            Arrays.fill(cells[cursorRow], 0, Math.min(cols, cursorCol + 1), Cell.BLANK);
            Arrays.fill(colours[cursorRow], 0, Math.min(cols, cursorCol + 1), 0);
            Arrays.fill(backgrounds[cursorRow], 0, Math.min(cols, cursorCol + 1), sgr.background());
            Arrays.fill(attributes[cursorRow], 0, Math.min(cols, cursorCol + 1), 0);
        } else {
            Arrays.fill(cells[cursorRow], cursorCol, cols, Cell.BLANK);
            Arrays.fill(colours[cursorRow], cursorCol, cols, 0);
            Arrays.fill(backgrounds[cursorRow], cursorCol, cols, sgr.background());
            Arrays.fill(attributes[cursorRow], cursorCol, cols, 0);
        }
        // EL 0 and EL 1 can start or end on a wide glyph's continuation.
        normalizeRow(cursorRow);
    }

    void eraseChars(int count) {
        int end = Math.min(cols, cursorCol + count);
        Arrays.fill(cells[cursorRow], cursorCol, end, Cell.BLANK);
        Arrays.fill(colours[cursorRow], cursorCol, end, 0);
        Arrays.fill(backgrounds[cursorRow], cursorCol, end, sgr.background());
        Arrays.fill(attributes[cursorRow], cursorCol, end, 0);
        normalizeRow(cursorRow);
    }

    /**
     * Drops half a wide glyph left by an erase or a shift.
     *
     * <p>A cell is one grapheme, but a wide glyph is two cells. An operation
     * that names a column can land between the halves; the pair is then no
     * longer a glyph, so both halves become blank instead of one being drawn
     * across the cell after it.
     */
    private void normalizeRow(int row) {
        String[] line = cells[row];
        for (int col = 0; col < cols; col++) {
            if (Cell.isContinuation(line[col])) {
                if (col == 0 || Cell.width(line[col - 1]) != 2) {
                    line[col] = Cell.BLANK;
                    colours[row][col] = 0;
                    backgrounds[row][col] = sgr.background();
                    attributes[row][col] = 0;
                }
            } else if (Cell.width(line[col]) == 2) {
                if (col + 1 < cols && Cell.isContinuation(line[col + 1])) {
                    col++;
                } else {
                    line[col] = Cell.BLANK;
                    colours[row][col] = 0;
                    backgrounds[row][col] = sgr.background();
                    attributes[row][col] = 0;
                }
            }
        }
    }

    void deleteChars(int count) {
        String[] row = cells[cursorRow];
        int end = Math.min(cols, cursorCol + count);
        System.arraycopy(row, end, row, cursorCol, cols - end);
        System.arraycopy(colours[cursorRow], end, colours[cursorRow], cursorCol, cols - end);
        System.arraycopy(backgrounds[cursorRow], end, backgrounds[cursorRow], cursorCol, cols - end);
        System.arraycopy(attributes[cursorRow], end, attributes[cursorRow], cursorCol, cols - end);
        Arrays.fill(row, cols - Math.min(count, cols - cursorCol), cols, Cell.BLANK);
        Arrays.fill(colours[cursorRow], cols - Math.min(count, cols - cursorCol), cols, 0);
        Arrays.fill(backgrounds[cursorRow], cols - Math.min(count, cols - cursorCol), cols,
                sgr.background());
        Arrays.fill(attributes[cursorRow], cols - Math.min(count, cols - cursorCol), cols,
                0);
        normalizeRow(cursorRow);
    }

    void insertChars(int count) {
        String[] row = cells[cursorRow];
        int shift = Math.min(count, cols - cursorCol);
        System.arraycopy(row, cursorCol, row, cursorCol + shift, cols - cursorCol - shift);
        System.arraycopy(colours[cursorRow], cursorCol, colours[cursorRow],
                cursorCol + shift, cols - cursorCol - shift);
        System.arraycopy(backgrounds[cursorRow], cursorCol, backgrounds[cursorRow],
                cursorCol + shift, cols - cursorCol - shift);
        System.arraycopy(attributes[cursorRow], cursorCol, attributes[cursorRow],
                cursorCol + shift, cols - cursorCol - shift);
        Arrays.fill(row, cursorCol, cursorCol + shift, Cell.BLANK);
        Arrays.fill(colours[cursorRow], cursorCol, cursorCol + shift, 0);
        Arrays.fill(backgrounds[cursorRow], cursorCol, cursorCol + shift, sgr.background());
        Arrays.fill(attributes[cursorRow], cursorCol, cursorCol + shift, 0);
        normalizeRow(cursorRow);
    }

    void insertLines(int count) {
        for (int i = 0; i < count; i++) {
            for (int row = scrollBottom; row > cursorRow; row--) {
                System.arraycopy(cells[row - 1], 0, cells[row], 0, cols);
                System.arraycopy(colours[row - 1], 0, colours[row], 0, cols);
                System.arraycopy(backgrounds[row - 1], 0, backgrounds[row], 0, cols);
                System.arraycopy(attributes[row - 1], 0, attributes[row], 0, cols);
                wrapped[row] = wrapped[row - 1];
            }
            Arrays.fill(cells[cursorRow], Cell.BLANK);
            Arrays.fill(colours[cursorRow], 0);
            Arrays.fill(backgrounds[cursorRow], sgr.background());
            Arrays.fill(attributes[cursorRow], 0);
            wrapped[cursorRow] = false;
        }
    }

    void deleteLines(int count) {
        for (int i = 0; i < count; i++) {
            for (int row = cursorRow; row < scrollBottom; row++) {
                System.arraycopy(cells[row + 1], 0, cells[row], 0, cols);
                System.arraycopy(colours[row + 1], 0, colours[row], 0, cols);
                System.arraycopy(backgrounds[row + 1], 0, backgrounds[row], 0, cols);
                System.arraycopy(attributes[row + 1], 0, attributes[row], 0, cols);
                wrapped[row] = wrapped[row + 1];
            }
            Arrays.fill(cells[scrollBottom], Cell.BLANK);
            Arrays.fill(colours[scrollBottom], 0);
            Arrays.fill(backgrounds[scrollBottom], sgr.background());
            Arrays.fill(attributes[scrollBottom], 0);
            wrapped[scrollBottom] = false;
        }
    }

    private void setAlternate(boolean on) {
        if (on == alternate) {
            return;
        }
        // A program that leaves mid-update must not leave the caret deferred.
        modes.endUpdate();
        if (on) {
            savedRow = cursorRow;
            savedCol = cursorCol;
            alternate = true;
            cells = alt;
            colours = altFg;
            backgrounds = altBg;
            attributes = altAttr;
            wrapped = altWrapped;
            for (String[] row : alt) {
                Arrays.fill(row, Cell.BLANK);
            }
            for (int[] row : altFg) {
                Arrays.fill(row, 0);
            }
            for (int[] row : altBg) {
                Arrays.fill(row, 0);
            }
            for (int[] row : altAttr) {
                Arrays.fill(row, 0);
            }
            Arrays.fill(altWrapped, false);
            cursorRow = 0;
            cursorCol = 0;
        } else {
            alternate = false;
            cells = main;
            colours = mainFg;
            backgrounds = mainBg;
            attributes = mainAttr;
            wrapped = mainWrapped;
            cursorRow = savedRow;
            cursorCol = savedCol;
            clamp();
        }
    }
}
