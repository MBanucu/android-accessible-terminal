package io.github.mbanucu.terminal;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

/**
 * The strip of keys a phone keyboard does not have.
 *
 * <p>A terminal needs Escape, Tab, the arrows, paging and the host's own paste
 * and keyboard actions, and every host used to rebuild the same row of buttons.
 * This view owns that row: the layout, the dark key shape, the no-focus rule and
 * the click wiring. A host adds the keys it wants and points the strip at its
 * transport:
 *
 * <pre>{@code
 * TerminalKeyStrip keys = new TerminalKeyStrip(context);
 * keys.setListener(bytes -> session.write(bytes));
 * keys.addKey("ESC", escape);          // the literal terminal sequences
 * keys.addKey("↑", arrowUp);
 * keys.addAction("PASTE", "Paste text or an image path", this::paste);
 * keys.addAction("⌨", "Show the keyboard", this::showKeyboard);
 * }</pre>
 *
 * <p>Every key is a real {@link Button}, so a screen reader reaches it and a
 * switch or keyboard can activate it. The buttons themselves take no focus:
 * tapping one must not close the IME the terminal is using.
 *
 * <p>The strip is a {@link HorizontalScrollView}; add keys in the order they
 * should appear, with the ones a user needs first on the left.
 */
public final class TerminalKeyStrip extends HorizontalScrollView {

    /** Receives the literal bytes of a pressed key. */
    public interface Listener {
        /**
         * Sends {@code bytes} to the session.
         *
         * <p>The strip does not know whether that is a pty, a socket or a
         * Termux session; the host's listener does.
         */
        void onKey(String bytes);
    }

    /** The page's colour behind the strip. */
    private static final int BACKGROUND = 0xFF171C21;
    /** A key's fill, just above the page. */
    private static final int KEY_BACKGROUND = 0xFF1A2028;
    /** A key's outline, visible without competing with the terminal grid. */
    private static final int KEY_STROKE = 0xFF2C343D;
    /** Key labels, dimmer than the terminal's own text. */
    private static final int KEY_TEXT = 0xFFDCDCDC;

    private final LinearLayout keys;
    private Listener listener;

    public TerminalKeyStrip(Context context) {
        this(context, null);
    }

    public TerminalKeyStrip(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public TerminalKeyStrip(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setHorizontalScrollBarEnabled(false);
        setBackgroundColor(BACKGROUND);
        keys = new LinearLayout(context);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        keys.setGravity(Gravity.CENTER_VERTICAL);
        int padding = dp(2);
        keys.setPadding(padding, padding, padding, padding);
        // WRAP_CONTENT, or the row would be the viewport's width and the keys
        // past the first screenful would be clipped instead of scrollable.
        addView(keys, new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
    }

    /** Sets where a key's bytes go; null makes the keys do nothing. */
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /**
     * Adds a key that sends {@code bytes} and is labelled {@code label}.
     *
     * <p>The label is also the button's accessibility name. Use
     * {@link #addKey(CharSequence, CharSequence, String)} when a symbol needs a
     * spoken name, for example "⌨" with "Show the keyboard".
     *
     * @return the button, for a host that wants to keep a reference to it
     */
    public Button addKey(CharSequence label, String bytes) {
        return addKey(label, null, bytes);
    }

    /**
     * Adds a key that sends {@code bytes}, with an optional spoken name.
     *
     * @param contentDescription what a screen reader says, or null for the label
     * @return the button, for a host that wants to keep a reference to it
     */
    public Button addKey(CharSequence label, CharSequence contentDescription, String bytes) {
        if (bytes == null) {
            throw new IllegalArgumentException("bytes == null");
        }
        Button button = button(label, contentDescription);
        button.setOnClickListener(view -> {
            if (listener != null) {
                listener.onKey(bytes);
            }
        });
        keys.addView(button);
        return button;
    }

    /**
     * Adds a key that runs {@code action} in the host.
     *
     * <p>Paste, copy and the keyboard toggle are host actions rather than byte
     * sequences: they call into the activity or the terminal view.
     *
     * @param contentDescription what a screen reader says, or null for the label
     * @return the button, for a host that wants to keep a reference to it
     */
    public Button addAction(CharSequence label, CharSequence contentDescription, Runnable action) {
        if (action == null) {
            throw new IllegalArgumentException("action == null");
        }
        Button button = button(label, contentDescription);
        button.setOnClickListener(view -> action.run());
        keys.addView(button);
        return button;
    }

    /** One key's text, spoken name, shape and spacing. */
    private Button button(CharSequence label, CharSequence contentDescription) {
        Button button = new Button(getContext());
        button.setText(label);
        if (contentDescription != null && contentDescription.length() > 0) {
            button.setContentDescription(contentDescription);
        }
        button.setAllCaps(false);
        button.setTypeface(Typeface.MONOSPACE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        button.setTextColor(KEY_TEXT);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(dp(10), dp(4), dp(10), dp(4));
        button.setBackground(keyShape());
        // A tap is for the terminal: taking focus here would close the IME.
        button.setFocusable(false);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        int gap = dp(2);
        params.setMargins(gap, gap, gap, gap);
        button.setLayoutParams(params);
        return button;
    }

    /** The fill of a key: dark, rounded and outlined. */
    private GradientDrawable keyShape() {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(KEY_BACKGROUND);
        shape.setCornerRadius(dp(3));
        shape.setStroke(Math.max(1, dp(1)), KEY_STROKE);
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
