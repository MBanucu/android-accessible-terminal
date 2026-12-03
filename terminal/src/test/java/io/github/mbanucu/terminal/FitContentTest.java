package io.github.mbanucu.terminal;

/**
 * Checks which grid row a read-only pane should shrink to.
 *
 * <p>A pane is only as tall as its content when the grid knows where that
 * content ends: blank rows after the last line do not count, but a row of
 * spaces a TUI painted or underlined does. A grid with nothing on it has no
 * content row at all.
 */
public final class FitContentTest {

    public static void main(String[] args) {
        emptyGridHasNoContentRow();
        trailingBlankRowsAreIgnored();
        aBackgroundOnlyRowCounts();
        anAttributeOnlyRowCounts();
        fittedHeightUsesTheCellHeight();

        TestSupport.report("fit-to-content checks");
    }

    private static void emptyGridHasNoContentRow() {
        Screen screen = new Screen(20, 6);
        TestSupport.check("an empty grid has no content row", "-1",
                String.valueOf(screen.lastContentRow()));

        screen.feed("\r\n\r\n");
        TestSupport.check("line feeds alone write no content", "-1",
                String.valueOf(screen.lastContentRow()));
    }

    private static void trailingBlankRowsAreIgnored() {
        Screen screen = new Screen(20, 6);
        screen.feed("one\r\ntwo");
        TestSupport.check("the last text row is the content row", "1",
                String.valueOf(screen.lastContentRow()));

        screen.feed("\r\n\r\n\r\n");
        TestSupport.check("blank rows after the text do not count", "1",
                String.valueOf(screen.lastContentRow()));
    }

    private static void aBackgroundOnlyRowCounts() {
        Screen screen = new Screen(20, 6);
        screen.feed("one\r\n");
        screen.feed("\u001b[44m   \u001b[0m");
        TestSupport.check("a background-only row holds no text", "",
                screen.line(1));
        TestSupport.check("a background-only row is content", "1",
                String.valueOf(screen.lastContentRow()));

        screen.feed("\r\n");
        TestSupport.check("a blank row below it does not count", "1",
                String.valueOf(screen.lastContentRow()));
    }

    private static void anAttributeOnlyRowCounts() {
        Screen screen = new Screen(20, 6);
        screen.feed("one\r\n");
        screen.feed("\u001b[4m   \u001b[0m");
        TestSupport.check("an attribute-only row holds no text", "",
                screen.line(1));
        TestSupport.check("an SGR attribute alone makes a row content", "1",
                String.valueOf(screen.lastContentRow()));
    }

    /**
     * A readable text size is a taller cell, and the fit has to use it.
     *
     * <p>The default 9sp cell and a 13sp read-only pane have the same four-row
     * minimum but different pixel heights; a fit that kept the old cell height
     * would leave blank rows again.
     */
    private static void fittedHeightUsesTheCellHeight() {
        TestSupport.check("four rows at the default cell height", "120",
                String.valueOf(TerminalLog.fittedHeight(3, 30f, 1000)));
        TestSupport.check("the same rows at a readable cell height", "180",
                String.valueOf(TerminalLog.fittedHeight(3, 45f, 1000)));
        TestSupport.check("the caller's maximum caps the content", "200",
                String.valueOf(TerminalLog.fittedHeight(10, 45f, 200)));
        TestSupport.check("a fractional cell height rounds up", "122",
                String.valueOf(TerminalLog.fittedHeight(4, 30.4f, 1000)));
    }
}
