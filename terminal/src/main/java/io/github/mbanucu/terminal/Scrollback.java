package io.github.mbanucu.terminal;

import java.util.ArrayList;
import java.util.List;

/**
 * The primary screen's scrollback: rows that have left the top of the grid,
 * oldest first, up to a fixed depth.
 *
 * <p>Kept apart from the grid so the parser only has to say "this row left",
 * and so the storage rule - drop the oldest when full, resize every row with
 * the view - lives in one named place.
 */
final class Scrollback {

    private final List<HistoryRow> rows = new ArrayList<>();
    private int limit;
    /**
     * Rows ever removed from the front, oldest first. A selection names a row by
     * an absolute buffer position, so a trim has to move the numbering with it;
     * otherwise a selected row would silently become the row that replaced it.
     */
    private long dropped;

    Scrollback(int limit) {
        this.limit = Math.max(0, limit);
    }

    /** Changes the cap, dropping the oldest rows when the new cap is smaller. */
    void setLimit(int limit) {
        this.limit = Math.max(0, limit);
        while (rows.size() > this.limit) {
            rows.remove(0);
            dropped++;
        }
    }

    void add(HistoryRow row) {
        if (limit == 0) {
            return;
        }
        rows.add(row);
        while (rows.size() > limit) {
            rows.remove(0);
            dropped++;
        }
    }

    void clear() {
        dropped += rows.size();
        rows.clear();
    }

    /** How many rows have been removed from the front of the scrollback. */
    long dropped() {
        return dropped;
    }

    void resize(int cols) {
        for (int i = 0; i < rows.size(); i++) {
            rows.set(i, rows.get(i).resize(cols));
        }
    }

    int size() {
        return rows.size();
    }

    /** One row, oldest first, without its trailing blanks. */
    String line(int row) {
        if (row < 0 || row >= rows.size()) {
            return "";
        }
        return rows.get(row).text();
    }

    int foreground(int row, int col) {
        if (row < 0 || row >= rows.size()) {
            return 0;
        }
        return rows.get(row).foreground(col);
    }

    int background(int row, int col) {
        if (row < 0 || row >= rows.size()) {
            return 0;
        }
        return rows.get(row).background(col);
    }

    String cell(int row, int col) {
        if (row < 0 || row >= rows.size()) {
            return Cell.BLANK;
        }
        return rows.get(row).cell(col);
    }

    int attribute(int row, int col) {
        if (row < 0 || row >= rows.size()) {
            return 0;
        }
        return rows.get(row).attribute(col);
    }

    boolean wrapped(int row) {
        return row >= 0 && row < rows.size() && rows.get(row).wrapped();
    }
}
