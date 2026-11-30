package io.github.mbanucu.terminal;

import static io.github.mbanucu.terminal.TestSupport.check;

/**
 * The clipboard payload contract: what {@code copySelection()} must write.
 *
 * <p>The view hands {@link Selection#text()} to the clipboard unchanged. These
 * checks pin that text down for the cases the old whole-screen copy handled
 * differently: hard breaks stay, a wrapped row does not gain one, the blank
 * cells after a line are not copied, and a wide glyph is copied once rather
 * than once per cell it occupies.
 */
public final class SelectionCopyTest {

    public static void main(String[] args) {
        keepsHardBreaks();
        joinsWrappedRows();
        hasNoTrailingNewline();
        dropsTrailingBlanks();
        copiesAWideGlyphOnce();
        crossesHistoryAndGrid();
        copiesNothingWhenEmpty();
        copiesTheSameTextAfterClamping();
        keepsCopiedRowsThatMoveIntoHistory();

        TestSupport.report("selection copy checks");
    }

    private static void keepsHardBreaks() {
        Screen screen = new Screen(10, 3);
        screen.feed("alpha\r\nbeta");
        Selection selection = new Selection(screen, new Viewport(screen));
        selection.begin(0, 2);
        selection.extendTo(1, 2);
        check("a hard break stays a newline", "pha\nbet", selection.text());
    }

    private static void joinsWrappedRows() {
        Screen screen = new Screen(5, 3);
        screen.feed("abcdef\r\ngh");
        Selection selection = new Selection(screen, new Viewport(screen));
        selection.begin(0, 0);
        selection.extendTo(2, 1);
        check("a wrapped row joins its continuation without a newline",
                "abcdef\ngh", selection.text());
    }

    private static void hasNoTrailingNewline() {
        Screen screen = new Screen(10, 3);
        screen.feed("a\r\nb");
        Selection selection = new Selection(screen, new Viewport(screen));
        selection.begin(0, 0);
        selection.extendTo(1, 0);
        check("the last row does not append a newline", "a\nb", selection.text());
    }

    private static void dropsTrailingBlanks() {
        Screen screen = new Screen(20, 2);
        screen.feed("hello");
        Selection selection = new Selection(screen, new Viewport(screen));
        selection.selectWordOrLineAt(0, 1);
        check("the blank cells after a line are not copied", "hello",
                selection.text());
    }

    private static void copiesAWideGlyphOnce() {
        Screen screen = new Screen(6, 2);
        screen.feed("\u754ca");
        Selection selection = new Selection(screen, new Viewport(screen));
        selection.begin(0, 0);
        selection.extendTo(0, 1);
        check("a wide glyph is copied once, not per cell", "\u754c",
                selection.text());
    }

    private static void crossesHistoryAndGrid() {
        Screen screen = new Screen(5, 2);
        screen.feed("aa\r\nbb\r\ncc\r\ndd");
        Viewport viewport = new Viewport(screen);
        viewport.scrollTo(1);
        Selection selection = new Selection(screen, viewport);
        selection.begin(0, 0);
        selection.extendTo(1, 1);
        check("a range can cross from history onto the live grid", "bb\ncc",
                selection.text());
    }

    private static void copiesNothingWhenEmpty() {
        Screen screen = new Screen(10, 2);
        screen.feed("text");
        Selection selection = new Selection(screen, new Viewport(screen));
        check("there is no payload without a selection", "", selection.text());
        selection.begin(0, 0);
        selection.clear();
        check("and none after clearing", "", selection.text());
    }

    private static void copiesTheSameTextAfterClamping() {
        Screen screen = new Screen(10, 3);
        screen.feed("one\r\ntwo\r\nthree");
        Selection selection = new Selection(screen, new Viewport(screen));
        selection.begin(1, 0);
        selection.extendTo(1, 2);
        screen.resize(5, 2);
        selection.clamp();
        check("a resize keeps the payload on its cells", "two", selection.text());
    }

    /**
     * #42: a shrink keeps the newest grid rows and moves the top rows into
     * history. A range that spanned them is still the same text in the same
     * order, and scrolling up to read the moved row does not change it.
     */
    private static void keepsCopiedRowsThatMoveIntoHistory() {
        Screen screen = new Screen(10, 3);
        screen.feed("ONE\r\nTWO\r\nTHREE");
        Viewport viewport = new Viewport(screen);
        Selection selection = new Selection(screen, viewport);
        selection.begin(0, 0);
        selection.extendTo(2, 4);
        check("the three-row range copies in order", "ONE\nTWO\nTHREE",
                selection.text());

        int dropped = screen.resize(5, 2);
        viewport.followOutput(dropped);
        viewport.clamp();
        selection.clamp();

        check("the moved row is in history", "ONE", screen.historyLine(0));
        check("the range still copies the same three rows", "ONE\nTWO\nTHREE",
                selection.text());
        viewport.scrollTo(1);
        check("reading the moved row in history does not change the payload",
                "ONE\nTWO\nTHREE", selection.text());
    }
}
