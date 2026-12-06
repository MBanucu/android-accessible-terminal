package io.github.mbanucu.terminal;

import static io.github.mbanucu.terminal.TestSupport.check;
import static io.github.mbanucu.terminal.TestSupport.cursor;
import static io.github.mbanucu.terminal.TestSupport.numberedRows;

/**
 * Checks scroll regions, scroll commands and resize.
 */
public final class ScrollTest {

    public static void main(String[] args) {
        scrollRegion();
        scrollCommands();
        resize();
        shrinkKeepsNewestRows();
        shrinkWithHistoryLimit();
        shrinkAtBottomAndScrolledBack();
        growAfterShrink();
        growKeepsTheTopRow();
        alternateShrink();

        TestSupport.report("scroll checks");
    }

    private static void scrollRegion() {
        Screen screen = numberedRows(6);
        screen.feed("\u001b[2;4r");
        check("DECSTBM moves the cursor to the region's top", "0,0", cursor(screen));
        screen.feed("\u001b[4;1H\r\n");
        check("a newline at the region's bottom scrolls only the region", "0", screen.line(0));
        check("the region's top line went away", "2", screen.line(1));
        check("the region's next line followed", "3", screen.line(2));
        check("the region's bottom is blank", "", screen.line(3));
        check("a line below the region is untouched", "4", screen.line(4));
        check("the last line is untouched", "5", screen.line(5));
        check("a partial scroll region does not add history", "0",
                String.valueOf(screen.historyRows()));

        Screen reset = numberedRows(6);
        reset.feed("\u001b[2;4r\u001b[r\u001b[6;1H\r\n");
        check("DECSTBM with no arguments resets the region", "1", reset.line(0));
    }

    private static void scrollCommands() {
        Screen up = numberedRows(4);
        up.feed("\u001b[1;1H\u001b[S");
        check("SU scrolls the region up", "1", up.line(0));
        check("SU blanks the last row", "", up.line(3));
        check("SU keeps the row it scrolls off", "0", up.historyLine(0));

        Screen down = numberedRows(4);
        down.feed("\u001b[1;1H\u001b[T");
        check("SD opens a blank line at the top", "", down.line(0));
        check("SD pushes the rest down", "0", down.line(1));
    }

    private static void resize() {
        Screen growth = new Screen(5, 3);
        growth.feed("abcde\r\nfg");
        growth.resize(8, 5);
        check("a wider grid keeps the rows", "abcde", growth.line(0));
        check("a taller grid keeps the other rows", "fg", growth.line(1));
        check("the grid reports its new size", "8x5",
                growth.cols() + "x" + growth.rows());

        // #42: a shrink keeps the newest rows at the bottom. The rows that no
        // longer fit move into history instead of disappearing from both the
        // grid and the scrollback.
        Screen shrink = new Screen(5, 3);
        shrink.feed("abcde\r\nfg\r\nhi");
        shrink.resize(2, 1);
        check("a smaller grid keeps the newest row", "hi", shrink.line(0));
        check("the oldest row it lost is in history", "ab", shrink.historyLine(0));
        check("the next row follows it in order", "fg", shrink.historyLine(1));
        check("the cursor moves with the kept row", "0,1", cursor(shrink));
        check("the grid reports its shrunken size", "2x1",
                shrink.cols() + "x" + shrink.rows());
    }

    /**
     * The issue's 20x5 to 20x3 example: the newest rows stay visible and the
     * older ones become history, in order.
     *
     * <p>Keeping the bottom three rows also keeps THIRD, which still fits; the
     * issue's proposed split ("OLDEST/SECOND/THIRD in history") would have
     * discarded a row that did not have to go.
     */
    private static void shrinkKeepsNewestRows() {
        Screen screen = new Screen(20, 5);
        screen.feed("OLDEST\r\nSECOND\r\nTHIRD\r\nFOURTH\r\nNEWEST");
        check("the example starts on its newest row", "4,6", cursor(screen));

        int dropped = screen.resize(20, 3);

        check("a row shrink reports the rows it moved", "2", String.valueOf(dropped));
        check("the grid kept its newest row", "NEWEST", screen.line(2));
        check("the row above it stayed too", "FOURTH", screen.line(1));
        check("the row before that still fits", "THIRD", screen.line(0));
        check("the cursor followed the kept row", "2,6", cursor(screen));
        check("history has the oldest row first", "OLDEST", screen.historyLine(0));
        check("then the next row in order", "SECOND", screen.historyLine(1));
        check("and only those two moved", "2",
                String.valueOf(screen.historyRows()));
        check("the whole log reads in order", "OLDEST\nSECOND\nTHIRD\nFOURTH\nNEWEST\n",
                screen.textWithHistory());
    }

    private static void shrinkWithHistoryLimit() {
        Screen screen = new Screen(20, 5, 2);
        screen.feed("OLDEST\r\nSECOND\r\nTHIRD\r\nFOURTH\r\nNEWEST");

        screen.resize(20, 4);
        check("the first shrink adds one history row", "1",
                String.valueOf(screen.historyRows()));
        screen.resize(20, 3);
        check("the second shrink fills the limit", "2",
                String.valueOf(screen.historyRows()));
        screen.resize(20, 2);
        check("the limit still stops the history growing", "2",
                String.valueOf(screen.historyRows()));
        check("the oldest row was dropped from the front", "SECOND",
                screen.historyLine(0));
        check("the newest history row is the one just pushed", "THIRD",
                screen.historyLine(1));
        check("the dropped count moves the selection's numbering", "1",
                String.valueOf(screen.historyDropped()));
        check("the grid is the bottom two rows", "FOURTH", screen.line(0));
        check("including the newest", "NEWEST", screen.line(1));
        check("the cursor is on the newest row", "1,6", cursor(screen));
    }

    private static void shrinkAtBottomAndScrolledBack() {
        Screen bottom = new Screen(20, 5);
        bottom.feed("OLDEST\r\nSECOND\r\nTHIRD\r\nFOURTH\r\nNEWEST");
        Viewport bottomView = new Viewport(bottom);
        int dropped = bottom.resize(20, 3);
        bottomView.followOutput(dropped);
        check("a shrink at the bottom leaves the view at the bottom", "true",
                String.valueOf(bottomView.atBottom()));
        check("the view shows the newest grid row at the bottom", "NEWEST",
                bottomView.line(2));
        check("and the row that moved off is above the live grid", "OLDEST",
                bottom.historyLine(0));

        Screen scrolled = new Screen(20, 5);
        scrolled.feed("r0\r\nr1\r\nr2\r\nr3\r\nr4\r\nr5\r\nr6");
        Viewport view = new Viewport(scrolled);
        view.scrollBy(1);
        String viewed = view.line(0);
        int before = view.offset();
        dropped = scrolled.resize(20, 4);
        view.followOutput(dropped);
        view.clamp();
        check("a shrink while scrolled back keeps the row being read", viewed,
                view.line(0));
        check("the offset follows the rows that moved above it", "2",
                String.valueOf(view.offset()));
        check("and the view is still not at the bottom", "false",
                String.valueOf(view.atBottom()));
        check("the offset moved by the rows that became history", "2",
                String.valueOf(before + dropped));
    }

    private static void growAfterShrink() {
        Screen screen = new Screen(20, 5);
        screen.feed("OLDEST\r\nSECOND\r\nTHIRD\r\nFOURTH\r\nNEWEST");
        screen.resize(20, 3);
        screen.resize(20, 5);

        check("growing back leaves the history rows in place", "2",
                String.valueOf(screen.historyRows()));
        check("the oldest history row is still first", "OLDEST", screen.historyLine(0));
        check("the next one is still there", "SECOND", screen.historyLine(1));
        check("the kept row stays on the first row", "THIRD", screen.line(0));
        check("the content does not walk down the screen", "NEWEST", screen.line(2));
        check("the new rows open below the kept ones", "", screen.line(3));
        check("and the last new row too", "", screen.line(4));
        check("and the cursor stayed with it", "2,6", cursor(screen));
        check("the kept rows were not duplicated into history", "2",
                String.valueOf(screen.historyRows()));

        // A second shrink cuts the two blank rows at the bottom, not the content.
        screen.resize(20, 3);
        check("a later shrink keeps the newest rows", "NEWEST", screen.line(2));
        check("the content is still in the grid", "THIRD", screen.line(0));
        check("history does not grow with blank rows", "2",
                String.valueOf(screen.historyRows()));
        check("without repeating the old rows", "OLDEST", screen.historyLine(0));
        check("or the kept ones", "SECOND", screen.historyLine(1));
    }

    private static void growKeepsTheTopRow() {
        Screen screen = new Screen(20, 5);
        screen.feed("~ $");

        // The keyboard opens: the grid shrinks while the cursor is on the first
        // row, so the rows above the cursor stay put and the bottom is cut.
        screen.resize(20, 2);
        check("a shrink leaves the top row where it is", "~ $", screen.line(0));
        check("and moves nothing into history", "0",
                String.valueOf(screen.historyRows()));

        // The keyboard closes: the grid grows again.
        screen.resize(20, 5);
        check("growing leaves the prompt on the first row", "~ $", screen.line(0));
        check("the cursor stays with it", "0,3", cursor(screen));
        check("and the new rows are blank", "", screen.line(1));
        check("down to the last one", "", screen.line(4));
    }

    private static void alternateShrink() {
        Screen screen = new Screen(20, 3);
        screen.feed("m1\r\nm2\r\nm3");
        screen.feed("\u001b[?1049h");
        screen.feed("a1\r\na2\r\na3\r\na4\r\na5");

        int dropped = screen.resize(20, 2);

        check("the alternate screen keeps its bottom rows", "a4", screen.line(0));
        check("including the newest", "a5", screen.line(1));
        check("the alternate screen is still the one drawn", "true",
                String.valueOf(screen.isAlternate()));
        check("its dropped rows are not history", "1",
                String.valueOf(screen.historyRows()));
        check("the hidden primary row was kept there instead", "m1",
                screen.historyLine(0));
        check("the primary shrink reports its row", "1", String.valueOf(dropped));

        screen.feed("\u001b[?1049l");
        check("the primary screen comes back with its newest rows", "m2", screen.line(0));
        check("and the rest below it", "m3", screen.line(1));
        check("with the cursor on the row it was saved on", "1,2", cursor(screen));
    }
}
