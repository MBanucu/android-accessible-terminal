package io.github.mbanucu.terminal;

/**
 * Checks the read-only log pane's model without an Android view.
 *
 * <p>A log line is written with {@code \n}; a terminal's line feed only moves
 * down, so the view has to add the carriage return or the text staircases.
 * Appending while the reader is scrolled back must keep that row in place, and
 * a paused log must stay paused. {@link TerminalView}'s Android overrides are
 * covered on a device by {@code samples/e2e.sh}.
 */
public final class LogPaneTest {

    public static void main(String[] args) {
        normalizesBareLineFeeds();
        appendsLinesWithoutStaircasing();
        splitsMultiLineText();
        keepsAnsiColours();
        boundsTheHistory();
        clearingDropsTheGridAndTheHistory();
        followsTheBottom();
        scrollingUpKeepsTheReadersRow();
        aPausedLogStaysWhereItIs();
        readOnlyRefusesInputButStillAppends();

        TestSupport.report("log pane checks");
    }

    private static void normalizesBareLineFeeds() {
        TestSupport.check("a bare LF gains a CR", "a\r\nb",
                TerminalLog.normalize("a\nb"));
        TestSupport.check("an existing CR LF is not doubled", "a\r\nb",
                TerminalLog.normalize("a\r\nb"));
        TestSupport.check("a lone CR is left as a carriage return", "a\rb",
                TerminalLog.normalize("a\rb"));
        TestSupport.check("a line without a break gains one", "one\r\n",
                TerminalLog.lineText("one"));
        TestSupport.check("a line already ended is not blank-lined", "one\r\n",
                TerminalLog.lineText("one\r\n"));
        TestSupport.check("multi-line text ends after its last line",
                "one\r\ntwo\r\n", TerminalLog.lineText("one\ntwo"));
        TestSupport.check("an empty line is a blank row", "\r\n",
                TerminalLog.lineText(""));
    }

    private static void appendsLinesWithoutStaircasing() {
        Screen screen = new Screen(20, 6);
        TerminalLog log = new TerminalLog(screen, new Viewport(screen));
        for (int i = 1; i <= 20; i++) {
            log.appendLine("log-" + i);
        }
        TestSupport.check("the history holds the rows that scrolled off", "log-1",
                screen.historyLine(0));
        TestSupport.check("the newest history row is the one above the grid", "log-14",
                screen.historyLine(13));
        TestSupport.check("the live grid starts where the history ends", "log-16",
                screen.line(0));
        TestSupport.check("the newest line is on the last text row", "log-20",
                screen.line(4));
        TestSupport.check("the row after it is the empty line being written", "",
                screen.line(5));
        String all = screen.textWithHistory();
        TestSupport.check("every log line starts at column zero", "20",
                String.valueOf(all.lines().filter(line -> line.startsWith("log-")).count()));
        TestSupport.check("no line was indented by a missing carriage return", "false",
                String.valueOf(all.lines().anyMatch(line -> line.startsWith(" "))));
    }

    private static void splitsMultiLineText() {
        Screen screen = new Screen(10, 3);
        TerminalLog log = new TerminalLog(screen, new Viewport(screen));
        log.append("alpha\nbeta\ngamma");
        TestSupport.check("a multi-line append fills the first row", "alpha", screen.line(0));
        TestSupport.check("a multi-line append fills the second row", "beta", screen.line(1));
        TestSupport.check("a multi-line append leaves the last line as it is", "gamma",
                screen.line(2));

        log.appendLine("");
        log.appendLine("delta");
        TestSupport.check("appendLine moves the next line to a new row", "delta",
                screen.line(1));
    }

    private static void keepsAnsiColours() {
        Screen screen = new Screen(20, 2);
        TerminalLog log = new TerminalLog(screen, new Viewport(screen));
        log.appendLine("\u001b[31mred\u001b[0m plain");
        TestSupport.check("an ANSI line is drawn without its escape", "red plain",
                screen.line(0));
        TestSupport.check("its SGR colour is kept", "0xcc0000",
                TestSupport.hex(screen.foreground(0, 0)));
    }

    private static void boundsTheHistory() {
        Screen screen = new Screen(10, 3);
        TerminalLog log = new TerminalLog(screen, new Viewport(screen));
        log.setHistoryLimit(5);
        for (int i = 1; i <= 20; i++) {
            log.appendLine("h-" + i);
        }
        TestSupport.check("the history stops at the configured limit", "5",
                String.valueOf(screen.historyRows()));
        TestSupport.check("the oldest rows were dropped", "h-14", screen.historyLine(0));
        TestSupport.check("the newest history row is kept", "h-18", screen.historyLine(4));
        TestSupport.check("the newest line is still on the grid", "h-20", screen.line(1));

        log.setHistoryLimit(0);
        TestSupport.check("a zero limit keeps no history", "0",
                String.valueOf(screen.historyRows()));
    }

    private static void clearingDropsTheGridAndTheHistory() {
        Screen screen = new Screen(20, 4);
        Viewport viewport = new Viewport(screen);
        TerminalLog log = new TerminalLog(screen, viewport);
        for (int i = 1; i <= 10; i++) {
            log.appendLine("row-" + i);
        }
        log.scrollBy(2);
        log.clear();

        TestSupport.check("clear drops the history", "0",
                String.valueOf(screen.historyRows()));
        TestSupport.check("clear drops the visible grid", "",
                screen.text());
        TestSupport.check("clear returns to the top of an empty grid", "0,0",
                TestSupport.cursor(screen));
        TestSupport.check("clear returns the viewport to the bottom", "0",
                String.valueOf(viewport.offset()));

        log.appendLine("after");
        TestSupport.check("the pane appends after a clear", "after", screen.line(0));

        // A paused pane that is cleared is a fresh pane: the next line follows.
        log.setFollowOutput(false);
        log.clear();
        TestSupport.check("clear resumes following", "true",
                String.valueOf(log.isFollowingOutput()));
        log.appendLine("live");
        TestSupport.check("the line after a clear is at the top of the empty grid",
                "live", viewport.line(0));
    }

    private static void followsTheBottom() {
        Screen screen = new Screen(20, 4);
        Viewport viewport = new Viewport(screen);
        TerminalLog log = new TerminalLog(screen, viewport);
        for (int i = 1; i <= 10; i++) {
            log.appendLine("row-" + i);
        }
        TestSupport.check("a new log starts at the bottom", "true",
                String.valueOf(log.isFollowingOutput()));
        TestSupport.check("the newest row is visible", "row-10", viewport.line(2));

        log.appendLine("row-11");
        TestSupport.check("an append at the bottom stays at the bottom", "0",
                String.valueOf(viewport.offset()));
        TestSupport.check("the appended row is visible", "row-11", viewport.line(2));
    }

    private static void scrollingUpKeepsTheReadersRow() {
        Screen screen = new Screen(20, 4);
        Viewport viewport = new Viewport(screen);
        TerminalLog log = new TerminalLog(screen, viewport);
        for (int i = 1; i <= 10; i++) {
            log.appendLine("row-" + i);
        }
        log.scrollBy(3);
        String reading = viewport.line(0);
        int before = viewport.offset();
        TestSupport.check("a scroll up pauses following", "false",
                String.valueOf(log.isFollowingOutput()));
        TestSupport.check("the reader is not at the bottom", "false",
                String.valueOf(viewport.atBottom()));

        log.appendLine("row-11");
        TestSupport.check("output does not move the row being read", reading,
                viewport.line(0));
        TestSupport.check("the offset follows the row into history",
                String.valueOf(before + 1), String.valueOf(viewport.offset()));
        TestSupport.check("the pane is still paused", "false",
                String.valueOf(log.isFollowingOutput()));

        log.scrollToBottom();
        TestSupport.check("scrollToBottom resumes following", "true",
                String.valueOf(log.isFollowingOutput()));
        log.appendLine("row-12");
        TestSupport.check("a resumed pane keeps the newest row in view", "row-12",
                viewport.line(2));
        TestSupport.check("and the offset is zero", "0",
                String.valueOf(viewport.offset()));
    }

    private static void aPausedLogStaysWhereItIs() {
        Screen screen = new Screen(20, 4);
        Viewport viewport = new Viewport(screen);
        TerminalLog log = new TerminalLog(screen, viewport);
        for (int i = 1; i <= 10; i++) {
            log.appendLine("row-" + i);
        }
        String reading = viewport.line(0);
        log.setFollowOutput(false);
        TestSupport.check("setFollowOutput(false) pauses at the bottom", "false",
                String.valueOf(log.isFollowingOutput()));

        log.appendLine("row-11");
        TestSupport.check("a paused log does not jump to the bottom", reading,
                viewport.line(0));
        TestSupport.check("a paused log moves its offset instead", "1",
                String.valueOf(viewport.offset()));

        log.scrollToBottom();
        TestSupport.check("an explicit scroll resumes a paused log", "true",
                String.valueOf(log.isFollowingOutput()));

        log.scrollBy(2);
        log.setFollowOutput(true);
        TestSupport.check("turning following on returns to the bottom", "0",
                String.valueOf(viewport.offset()));
        TestSupport.check("turning following on reports following", "true",
                String.valueOf(log.isFollowingOutput()));
    }

    private static void readOnlyRefusesInputButStillAppends() {
        Screen screen = new Screen(20, 4);
        TerminalLog log = new TerminalLog(screen, new Viewport(screen));
        TestSupport.check("a new view is an editor", "true",
                String.valueOf(log.isTextEditor()));

        log.setReadOnly(true);
        TestSupport.check("a log pane is read-only", "true",
                String.valueOf(log.isReadOnly()));
        TestSupport.check("a log pane is not a text editor", "false",
                String.valueOf(log.isTextEditor()));
        TestSupport.check("a log pane refuses keys and paste", "false",
                String.valueOf(log.acceptsInput()));

        log.appendLine("still writes");
        TestSupport.check("a read-only pane still appends output", "still writes",
                screen.line(0));

        log.setReadOnly(false);
        TestSupport.check("leaving read-only restores the editor", "true",
                String.valueOf(log.isTextEditor()));
        TestSupport.check("leaving read-only restores input", "true",
                String.valueOf(log.acceptsInput()));
    }
}
