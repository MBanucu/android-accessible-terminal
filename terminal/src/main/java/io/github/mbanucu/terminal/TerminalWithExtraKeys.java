package io.github.mbanucu.terminal;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.LinearLayout;

/**
 * A terminal and its extra-keys grid as one view.
 *
 * <p>This is the arrangement the native-terminal sample and Freebuff both show:
 * the grid attached to the bottom of the terminal, both running to the edges,
 * with the grid's panel colour behind the terminal's last strip. A host adds
 * this view where it would otherwise stack a {@link TerminalView} and a
 * {@link TerminalExtraKeys} itself, which is how the two pages drifted apart.
 *
 * <p>The terminal keeps the reserved row a local prompt needs, so its last
 * strip is unpainted; the panel colour makes that strip read as the top of the
 * key block instead of a gap. Give the view the height the terminal may have and
 * it takes care of the rest:
 *
 * <pre>{@code
 * TerminalWithExtraKeys pane = new TerminalWithExtraKeys(context);
 * TerminalView terminal = pane.getTerminal();
 * TerminalExtraKeys keys = pane.getKeys();
 * keys.setListener(bytes -> session.write(bytes));
 * container.addView(pane, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f));
 * }</pre>
 *
 * <p>The window insets stay the host's business: it is the host that knows
 * whether the terminal is edge to edge and whether the keyboard may shrink it.
 */
public final class TerminalWithExtraKeys extends LinearLayout {

    /** The grid's panel colour, repeated so the terminal's strip can share it. */
    private static final int PANEL = 0xFF171C21;

    private final TerminalView terminal;
    private final TerminalExtraKeys keys;

    public TerminalWithExtraKeys(Context context) {
        this(context, null);
    }

    public TerminalWithExtraKeys(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
        setBackgroundColor(PANEL);
        terminal = new TerminalView(context);
        // The view paints its own window background, which otherwise shows in
        // the strip it keeps back and reads as a gap above the keys.
        terminal.setBackgroundColor(PANEL);
        addView(terminal, new LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
        keys = new TerminalExtraKeys(context);
        addView(keys, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
    }

    /** The terminal, for the host's feed, paste, image store and size hooks. */
    public TerminalView getTerminal() {
        return terminal;
    }

    /** The grid, for the host's key, paste, copy and keyboard actions. */
    public TerminalExtraKeys getKeys() {
        return keys;
    }
}
