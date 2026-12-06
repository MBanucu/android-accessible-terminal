package io.github.mbanucu.terminal;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;

/**
 * The default two rows of extra keys a phone keyboard does not have.
 *
 * <p>{@link TerminalKeyStrip} leaves the key set to the host. This view is the
 * ready-made set a terminal page usually wants: Escape, slash, paste, Home, up,
 * End and Page up on the first row; Tab, Ctrl, Alt, the remaining arrows, Page
 * down and the keyboard toggle on the second. It is the same set the
 * native-terminal sample shows, and it draws as a grid: two rows of eight keys
 * with equal widths, so the columns line up.
 *
 * <pre>{@code
 * TerminalExtraKeys keys = new TerminalExtraKeys(context);
 * keys.setListener(bytes -> session.write(bytes));   // after Ctrl/Alt
 * keys.setPasteAction(null, terminal::pasteFromClipboard);
 * keys.setCopyAction(null, () -> copyText(terminal.screenText()));
 * keys.setKeyboardAction(null, this::toggleKeyboard);
 * }</pre>
 *
 * <p>Ctrl and Alt arm for exactly the next key, whether that key comes from
 * this view or from the keyboard: route typed input through
 * {@link #applyModifiers(String)} before sending it. An armed modifier is
 * filled with the accent colour until it is used.
 *
 * <p>Every key is a real {@link Button} and takes no focus, so a screen reader
 * reaches it and tapping one does not close the IME the terminal is using.
 */
public final class TerminalExtraKeys extends LinearLayout {

    /** Receives a key's bytes after the armed modifiers have been applied. */
    public interface Listener {
        /** Sends {@code bytes} to the session. */
        void onKey(String bytes);
    }

    private static final String KEY_ESC = "\u001b";
    private static final String KEY_TAB = "\t";
    private static final String KEY_UP = "\u001b[A";
    private static final String KEY_DOWN = "\u001b[B";
    private static final String KEY_RIGHT = "\u001b[C";
    private static final String KEY_LEFT = "\u001b[D";
    private static final String KEY_HOME = "\u001b[H";
    private static final String KEY_END = "\u001b[F";
    private static final String KEY_PG_UP = "\u001b[5~";
    private static final String KEY_PG_DOWN = "\u001b[6~";

    /** The page's colour behind the keys. */
    private static final int BACKGROUND = 0xFF171C21;
    /** A key's fill, just above the page. */
    private static final int KEY_BACKGROUND = 0xFF1A2028;
    /** A key's outline, visible without competing with the terminal grid. */
    private static final int KEY_STROKE = 0xFF2C343D;
    /** The fill of a modifier that is waiting for its one key. */
    private static final int ARMED_BACKGROUND = 0xFF2F6FB2;
    /** The outline of an armed modifier. */
    private static final int ARMED_STROKE = 0xFF5A9BD8;
    /** Key labels, dimmer than the terminal's own text. */
    private static final int KEY_TEXT = 0xFFDCDCDC;

    private final Button ctrlKey;
    private final Button altKey;
    private Button pasteKey;
    private Button copyKey;
    private Button keyboardKey;
    private Listener listener;
    private boolean ctrlArmed;
    private boolean altArmed;

    public TerminalExtraKeys(Context context) {
        this(context, null);
    }

    public TerminalExtraKeys(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public TerminalExtraKeys(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setOrientation(VERTICAL);
        setBackgroundColor(BACKGROUND);

        LinearLayout top = row();
        top.addView(key("ESC", "Escape", KEY_ESC));
        top.addView(key("/", "Slash", "/"));
        pasteKey = key("⎘", "Paste", null);
        top.addView(pasteKey);
        top.addView(key("HOME", "Home", KEY_HOME));
        top.addView(key("↑", "Up", KEY_UP));
        top.addView(key("END", "End", KEY_END));
        top.addView(key("PGUP", "Page up", KEY_PG_UP));
        // The eighth key pairs with the keyboard key below, so the two rows
        // stay a grid: an equal count with equal weights aligns the columns.
        copyKey = key("⧉", "Copy the screen", null);
        top.addView(copyKey);

        LinearLayout bottom = row();
        bottom.addView(key("↹", "Tab", KEY_TAB));
        ctrlKey = key("CTRL", "Control", null);
        ctrlKey.setOnClickListener(view -> setCtrlArmed(!ctrlArmed));
        bottom.addView(ctrlKey);
        altKey = key("ALT", "Alt", null);
        altKey.setOnClickListener(view -> setAltArmed(!altArmed));
        bottom.addView(altKey);
        bottom.addView(key("←", "Left", KEY_LEFT));
        bottom.addView(key("↓", "Down", KEY_DOWN));
        bottom.addView(key("→", "Right", KEY_RIGHT));
        bottom.addView(key("PGDN", "Page down", KEY_PG_DOWN));
        keyboardKey = key("⌨", "Show or hide the keyboard", null);
        bottom.addView(keyboardKey);

        addView(top, rowParams());
        addView(bottom, rowParams());
    }

    /** Sets where a key's bytes go; null makes the byte keys do nothing. */
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /**
     * Sets what the paste key does, for example
     * {@code terminal::pasteFromClipboard}.
     *
     * @param description its spoken name, or null to keep "Paste"
     */
    public void setPasteAction(CharSequence description, Runnable action) {
        setAction(pasteKey, description, action);
    }

    /**
     * Sets what the copy key does, for example copying
     * {@code terminal.screenText()}.
     *
     * @param description its spoken name, or null to keep "Copy the screen"
     */
    public void setCopyAction(CharSequence description, Runnable action) {
        setAction(copyKey, description, action);
    }

    /**
     * Sets what the keyboard key does, for example showing or hiding the IME.
     *
     * @param description its spoken name, or null to keep the current one
     */
    public void setKeyboardAction(CharSequence description, Runnable action) {
        setAction(keyboardKey, description, action);
    }

    /**
     * Applies an armed Ctrl or Alt to {@code typed}, then disarms it.
     *
     * <p>Ctrl turns the first character into its control code, letters included
     * ({@code "c"} becomes 3); Alt prefixes an escape. A character Ctrl leaves
     * alone is sent unchanged. Call this for keyboard input too, so a modifier
     * pressed on this view also applies to the next character typed.
     */
    public String applyModifiers(String typed) {
        if (typed == null || typed.isEmpty()) {
            return typed;
        }
        boolean ctrl = ctrlArmed;
        boolean alt = altArmed;
        if (ctrl) {
            setCtrlArmed(false);
        }
        if (alt) {
            setAltArmed(false);
        }
        String sent = typed;
        if (ctrl) {
            int code = controlCode(typed.charAt(0));
            if (code >= 0) {
                sent = (char) code + typed.substring(1);
            }
        }
        if (alt) {
            sent = KEY_ESC + sent;
        }
        return sent;
    }

    /** Disarms both modifiers without sending anything. */
    public void resetModifiers() {
        setCtrlArmed(false);
        setAltArmed(false);
    }

    /** Whether Ctrl is armed for the next key. */
    public boolean isCtrlArmed() {
        return ctrlArmed;
    }

    /** Whether Alt is armed for the next key. */
    public boolean isAltArmed() {
        return altArmed;
    }

    private void setCtrlArmed(boolean armed) {
        ctrlArmed = armed;
        showArmed(ctrlKey, armed);
    }

    private void setAltArmed(boolean armed) {
        altArmed = armed;
        showArmed(altKey, armed);
    }

    private void showArmed(Button key, boolean armed) {
        key.setBackground(keyShape(armed));
        key.setTextColor(armed ? 0xFFFFFFFF : KEY_TEXT);
        key.setSelected(armed);
    }

    private void setAction(Button key, CharSequence description, Runnable action) {
        if (description != null && description.length() > 0) {
            key.setContentDescription(description);
        }
        key.setOnClickListener(action == null ? null : view -> action.run());
    }

    /** One key that sends {@code bytes}; null bytes leave it for an action. */
    private Button key(CharSequence label, CharSequence contentDescription, String bytes) {
        Button button = new Button(getContext());
        button.setText(label);
        button.setContentDescription(contentDescription);
        button.setAllCaps(false);
        button.setTypeface(Typeface.MONOSPACE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        button.setTextColor(KEY_TEXT);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(0, 0, 0, 0);
        button.setBackground(keyShape(false));
        // A tap is for the terminal: taking focus here would close the IME.
        button.setFocusable(false);
        if (bytes != null) {
            button.setOnClickListener(view -> send(bytes));
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, LayoutParams.MATCH_PARENT, 1f);
        int gap = Math.max(1, dp(2));
        params.setMargins(gap, gap, gap, gap);
        button.setLayoutParams(params);
        return button;
    }

    /** Sends one key through the modifier path. */
    private void send(String bytes) {
        if (listener != null) {
            listener.onKey(applyModifiers(bytes));
        }
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout.LayoutParams rowParams() {
        return new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, dp(34));
    }

    /** The fill of a key, accent-filled while a modifier waits for one key. */
    private GradientDrawable keyShape(boolean armed) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(armed ? ARMED_BACKGROUND : KEY_BACKGROUND);
        shape.setCornerRadius(dp(3));
        shape.setStroke(Math.max(1, dp(1)), armed ? ARMED_STROKE : KEY_STROKE);
        return shape;
    }

    /** The byte Ctrl turns a character into, or -1 when it leaves it alone. */
    private static int controlCode(char typed) {
        if (typed >= 'a' && typed <= 'z') {
            return typed - 'a' + 1;
        }
        if (typed >= 'A' && typed <= 'Z') {
            return typed - 'A' + 1;
        }
        switch (typed) {
            case ' ':
            case '@':
                return 0;
            case '[':
                return 27;
            case '\\':
                return 28;
            case ']':
                return 29;
            case '^':
                return 30;
            case '_':
                return 31;
            case '?':
                return 127;
            default:
                return -1;
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }
}
