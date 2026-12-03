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
}
