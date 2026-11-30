package io.github.mbanucu.samples.nativeterminal;

import io.github.mbanucu.terminal.TerminalView;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Measures what {@link TerminalView} costs between a feed and the frame that
 * shows it, and writes the figures as JSON.
 *
 * <p>Three cases, in this order: an 80-column grid at 29 rows (opencode's page),
 * the same at 44 rows, and a fast fling through a full 3000-row scrollback at
 * 80x44. The terminal is the real view: no pty, no Termux and no accessibility
 * service in the way, so the number is the drawing path the app pays for. The
 * feed is on the UI thread, the way {@code MainActivity} delivers pty bytes.
 *
 * <p>Feed latency is the time from just before {@link TerminalView#feed} to the
 * first {@link Choreographer} frame callback after it, in milliseconds. Each
 * measured chunk is four 79-column rows (a few hundred bytes) with an SGR colour
 * change, so the view has a real row to draw and the screen scrolls once it is
 * full. Thirty chunks warm the view up; the next 120 are recorded. The scroll
 * case fills 3100 rows, flings the view with a synthetic downward drag and
 * records the intervals between 60 Hz-or-faster frame callbacks while the fling
 * runs.
 *
 * <p>Budget: p95 at most two display periods and max at most four, derived from
 * {@link Display#getRefreshRate()} on the device that ran it. One frame is the
 * floor for any new content, two is the last delay that still reads as tied to
 * the output, and four is where a stall is visible as a dropped frame. The
 * JSON says whether the case met it; this sample never fails on timing jitter.
 * The figures are a record, not a device-free assertion.
 *
 * <p>The file is {@code perf.json} in the app's external files directory, plus
 * one JSON line per case in {@code perf.jsonl}. {@code samples/perf.sh} installs
 * the app, launches this activity, pulls both and prints the table.
 */
public final class PerfActivity extends Activity {

    private static final String TAG = "TerminalPerf";
    private static final int TARGET_COLS = 80;
    private static final int FEED_WARMUP = 30;
    private static final int FEED_SAMPLES = 120;
    private static final int SCROLL_FRAMES = 90;
    private static final int SCROLL_STABLE_FRAMES = 8;
    private static final int MAX_SIZE_ATTEMPTS = 20;
    /** How long a phase may make no progress before it is called a stall. */
    private static final long STALL_MS = 30000;
    /** How many rows the scroll case puts into the 3000-row scrollback. */
    private static final int HISTORY_LINES = 3100;

    private static final int KIND_FEED = 0;
    private static final int KIND_SCROLL = 1;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final JSONArray cases = new JSONArray();
    private FrameLayout frame;
    private TerminalView terminal;
    private int generation;
    private int targetRows;
    private int kind;
    private int sizeAttempts;
    private boolean sizing;
    private volatile boolean finished;
    private volatile int progress;
    private int lastCols;
    private int lastRows;
    private int watchdog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Log.i(TAG, "onCreate");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                        | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        frame = new FrameLayout(this);
        frame.setBackgroundColor(0xFF101418);
        setContentView(frame);
        deleteResult("perf.json");
        deleteResult("perf.jsonl");
        Log.i(TAG, "create " + Build.MANUFACTURER + " " + Build.MODEL + " API "
                + Build.VERSION.SDK_INT + " display "
                + getWindowManager().getDefaultDisplay().getMode().getPhysicalWidth()
                + "x"
                + getWindowManager().getDefaultDisplay().getMode().getPhysicalHeight());
        Thread watcher = new Thread(this::watchMainThread, "perf-main-watchdog");
        watcher.setDaemon(true);
        watcher.start();
        startCase(KIND_FEED, 29);
    }

    // --- the three cases -------------------------------------------------------

    private void startCase(int nextKind, int rows) {
        if (finished) {
            return;
        }
        generation++;
        final int current = generation;
        kind = nextKind;
        targetRows = rows;
        sizeAttempts = 0;
        sizing = true;
        progress++;
        Log.i(TAG, "case " + (nextKind == KIND_FEED ? "feed" : "scroll") + " target "
                + TARGET_COLS + "x" + rows);
        armWatchdog(current, "sizing the " + (nextKind == KIND_FEED ? "feed" : "scroll")
                + " view to " + TARGET_COLS + "x" + rows);
        if (terminal != null) {
            frame.removeView(terminal);
        }
        terminal = new TerminalView(this);
        terminal.setFocusable(false);
        terminal.setFocusableInTouchMode(false);
        terminal.setAnnounceOutput(false);
        terminal.setSizeListener((cols, actualRows) -> onGrid(current, cols, actualRows));

        // A first guess from the 9 sp font the view uses; the size listener
        // corrects it one layout at a time until both dimensions are exact.
        float text = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f,
                getResources().getDisplayMetrics());
        int height = Math.max(64, Math.round((rows + 1.5f) * text * 1.2f));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, height);
        params.gravity = Gravity.TOP;
        frame.addView(terminal, params);
        terminal.requestLayout();
    }

    /**
     * The view reports its real grid after layout. Keep changing its pixels
     * until it is exactly 80xrows, then start the case. The report is the only
     * thing trusted here: the font's spacing is hinted differently on the
     * emulator, so a height computed from pixels alone was one row off before.
     */
    private void onGrid(int current, int cols, int rows) {
        if (current != generation || !sizing) {
            return;
        }
        lastCols = cols;
        lastRows = rows;
        progress++;
        Log.i(TAG, "grid " + cols + "x" + rows + " attempt " + sizeAttempts + " target "
                + TARGET_COLS + "x" + targetRows + " view " + terminal.getWidth() + "x"
                + terminal.getHeight());
        if (sizeAttempts++ >= MAX_SIZE_ATTEMPTS) {
            fail("could not make the grid " + TARGET_COLS + "x" + targetRows
                    + "; the view last reported " + cols + "x" + rows);
            return;
        }
        FrameLayout.LayoutParams params =
                (FrameLayout.LayoutParams) terminal.getLayoutParams();
        if (cols != TARGET_COLS) {
            float cell = terminal.getWidth() / (float) cols;
            int width = Math.max(1, Math.round(TARGET_COLS * cell));
            if (frame.getWidth() > 0) {
                width = Math.min(width, frame.getWidth());
            }
            resize(current, width, params.height);
            return;
        }
        if (rows != targetRows) {
            float cell = terminal.getHeight() / (rows + 1.5f);
            int height = Math.max(4, Math.round((targetRows + 1.5f) * cell));
            if (height == terminal.getHeight()) {
                height += targetRows > rows ? 1 : -1;
            }
            resize(current, params.width, height);
            return;
        }
        sizing = false;
        progress++;
        Log.i(TAG, "sized " + cols + "x" + rows);
        if (kind == KIND_FEED) {
            ui.postDelayed(() -> measureFeed(current), 250);
        } else {
            ui.postDelayed(() -> measureScroll(current), 250);
        }
    }

    /**
     * Applies a corrected size after the current traversal. A requestLayout
     * issued from onSizeChanged is dropped while the layout pass is already
     * handling the views that asked to be laid out again, which left the first
     * hosted run stuck at 80x36; posting the resize starts a fresh traversal.
     */
    private void resize(int current, int width, int height) {
        ui.post(() -> {
            if (current != generation || !sizing || finished) {
                return;
            }
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, height);
            params.gravity = Gravity.TOP;
            terminal.setLayoutParams(params);
        });
    }

    // --- feed-to-frame ---------------------------------------------------------

    private void measureFeed(int current) {
        if (current != generation || finished) {
            return;
        }
        progress++;
        Log.i(TAG, "feed " + TARGET_COLS + "x" + targetRows + " warm-up "
                + FEED_WARMUP + " measured " + FEED_SAMPLES);
        armWatchdog(current, "the " + FEED_SAMPLES + "-sample feed measurement at "
                + TARGET_COLS + "x" + targetRows);
        List<Double> latencies = new ArrayList<>(FEED_SAMPLES);
        List<Double> feeds = new ArrayList<>(FEED_SAMPLES);
        terminal.feed("\u001b[2J\u001b[H");
        waitFrames(2, () -> warmFeed(current, FEED_WARMUP,
                () -> runFeed(current, 0, latencies, feeds)));
    }

    private void warmFeed(int current, int left, Runnable done) {
        if (current != generation || finished) {
            return;
        }
        progress++;
        if (left <= 0) {
            Log.i(TAG, "feed warm-up done");
            done.run();
            return;
        }
        terminal.feed(chunk(FEED_WARMUP - left));
        Choreographer.getInstance().postFrameCallback(
                frameTime -> warmFeed(current, left - 1, done));
    }

    private void runFeed(int current, int index, List<Double> latencies,
            List<Double> feeds) {
        if (current != generation || finished) {
            return;
        }
        if (index >= FEED_SAMPLES) {
            finishFeed(latencies, feeds);
            return;
        }
        progress++;
        if (index % 20 == 0) {
            Log.i(TAG, "feed samples " + index + "/" + FEED_SAMPLES);
        }
        String chunk = chunk(index);
        long started = System.nanoTime();
        terminal.feed(chunk);
        long returned = System.nanoTime();
        feeds.add((returned - started) / 1e6);
        Choreographer.getInstance().postFrameCallback(frameTime -> {
            if (current != generation || finished) {
                return;
            }
            latencies.add((frameTime - started) / 1e6);
            runFeed(current, index + 1, latencies, feeds);
        });
    }

    private void finishFeed(List<Double> latencies, List<Double> feeds) {
        try {
            JSONObject feedToFrame = stats(latencies);
            Log.i(TAG, "feed done " + feedToFrame);
            JSONObject metrics = new JSONObject()
                    .put("feedToFrameMs", feedToFrame)
                    .put("feedMs", stats(feeds));
            JSONObject result = caseResult("feed-" + TARGET_COLS + "x" + targetRows, "feed",
                    metrics);
            result.put("chunkBytes", (int) Math.round(average(chunkBytes())));
            result.put("warmup", FEED_WARMUP);
            result.put("samples", latencies.size());
            record(result);
        } catch (JSONException failed) {
            fail("could not write the feed result: " + failed);
            return;
        }
        nextCase();
    }

    private int[] chunkBytes() {
        int[] bytes = new int[FEED_WARMUP + FEED_SAMPLES];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = chunk(i).getBytes(StandardCharsets.UTF_8).length;
        }
        return bytes;
    }

    /**
     * Four rows of 79 columns with one SGR colour, newline-terminated. Every
     * chunk changes every row and scrolls the grid, so the draw is the one a
     * burst of pty output causes rather than an idle repaint.
     */
    private static String chunk(int sequence) {
        StringBuilder text = new StringBuilder(400);
        for (int line = 0; line < 4; line++) {
            text.append("\u001b[").append(30 + (sequence % 8)).append('m');
            String head = String.format(Locale.US, "PERF %05d.%d ", sequence, line);
            text.append(head);
            for (int col = head.length(); col < 79; col++) {
                text.append((char) ('a' + ((sequence + line + col) % 26)));
            }
            text.append("\u001b[0m\r\n");
        }
        return text.toString();
    }

    // --- scroll ----------------------------------------------------------------

    private void measureScroll(int current) {
        if (current != generation || finished) {
            return;
        }
        Log.i(TAG, "scroll history " + HISTORY_LINES + " lines into "
                + TARGET_COLS + "x" + targetRows);
        progress++;
        armWatchdog(current, "filling the 3000-row scrollback");
        terminal.feed(history());
        waitFrames(2, () -> {
            if (current != generation || finished) {
                return;
            }
            int before = terminal.scrollOffset();
            Log.i(TAG, "scroll start offset " + before);
            armWatchdog(current, "the fling frame measurement");
            fling();
            collectScrollFrames(current, before);
        });
    }

    /** 3100 rows, so the 3000-row scrollback is full and ten rows were dropped. */
    private static String history() {
        StringBuilder text = new StringBuilder(HISTORY_LINES * 84);
        for (int row = 0; row < HISTORY_LINES; row++) {
            String head = String.format(Locale.US, "HISTORY %04d ", row);
            text.append(head);
            for (int col = head.length(); col < 79; col++) {
                text.append((char) ('a' + ((row + col) % 26)));
            }
            text.append("\r\n");
        }
        return text.toString();
    }

    /**
     * A quick downward drag, then UP. A downward finger pulls older rows in and
     * leaves the velocity tracker with a positive fling; the view's own
     * {@link android.widget.Scroller} carries it on.
     */
    private void fling() {
        int width = Math.max(1, terminal.getWidth());
        int height = Math.max(1, terminal.getHeight());
        long downTime = SystemClock.uptimeMillis();
        float x = width / 2f;
        float from = height * 0.15f;
        float to = height * 0.75f;
        dispatch(downTime, downTime, MotionEvent.ACTION_DOWN, x, from);
        int moves = 10;
        for (int i = 1; i <= moves; i++) {
            float y = from + (to - from) * i / moves;
            dispatch(downTime, downTime + i * 8L, MotionEvent.ACTION_MOVE, x, y);
        }
        dispatch(downTime, downTime + (moves + 1) * 8L, MotionEvent.ACTION_UP, x, to);
    }

    private void dispatch(long downTime, long eventTime, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0);
        try {
            terminal.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private void collectScrollFrames(int current, int before) {
        List<Long> frames = new ArrayList<>(SCROLL_FRAMES);
        int[] highest = {before};
        int[] last = {before};
        int[] stable = {0};
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                if (current != generation || finished) {
                    return;
                }
                frames.add(frameTimeNanos);
                progress++;
                int offset = terminal.scrollOffset();
                highest[0] = Math.max(highest[0], offset);
                if (offset == last[0]) {
                    stable[0]++;
                } else {
                    stable[0] = 0;
                    last[0] = offset;
                }
                if (frames.size() == 1 || frames.size() % 20 == 0) {
                    Log.i(TAG, "scroll frames " + frames.size() + " offset " + offset
                            + " peak " + highest[0]);
                }
                if (frames.size() >= SCROLL_FRAMES
                        || (frames.size() >= 20 && stable[0] >= SCROLL_STABLE_FRAMES)) {
                    finishScroll(frames, before, highest[0]);
                } else {
                    Choreographer.getInstance().postFrameCallback(this);
                }
            }
        });
    }

    private void finishScroll(List<Long> frames, int before, int highest) {
        List<Double> intervals = new ArrayList<>(Math.max(0, frames.size() - 1));
        for (int i = 1; i < frames.size(); i++) {
            intervals.add((frames.get(i) - frames.get(i - 1)) / 1e6);
        }
        try {
            JSONObject stats = stats(intervals);
            Log.i(TAG, "scroll done " + stats + " rows " + (highest - before));
            JSONObject metrics = new JSONObject()
                    .put("frameIntervalMs", stats)
                    .put("scrollRows", highest - before)
                    .put("startOffset", before)
                    .put("peakOffset", highest);
            JSONObject result = caseResult("scroll-" + HISTORY_LINES + "-rows-"
                    + TARGET_COLS + "x" + targetRows, "scroll", metrics);
            result.put("historyLines", HISTORY_LINES);
            result.put("samples", intervals.size());
            if (highest - before <= 0) {
                result.put("error", "the synthetic fling did not move the viewport");
            }
            record(result);
        } catch (JSONException failed) {
            fail("could not write the scroll result: " + failed);
        }
        nextCase();
    }

    // --- results ---------------------------------------------------------------

    private JSONObject caseResult(String name, String type, JSONObject metrics)
            throws JSONException {
        JSONObject budget = budget();
        JSONObject stats = metrics.getJSONObject(
                "feed".equals(type) ? "feedToFrameMs" : "frameIntervalMs");
        boolean meets = stats.getDouble("p95") <= budget.getDouble("p95Ms")
                && stats.getDouble("max") <= budget.getDouble("maxMs");
        return new JSONObject()
                .put("case", name)
                .put("kind", type)
                .put("gridCols", TARGET_COLS)
                .put("gridRows", targetRows)
                .put("budget", budget)
                .put("metrics", metrics)
                .put("meetsBudget", meets);
    }

    private void record(JSONObject result) throws JSONException {
        progress++;
        cases.put(result);
        appendLine(result);
        Log.i(TAG, "PERF " + result);
        // perf.json is written only when the run finishes or fails. A partial
        // summary with complete:false would be indistinguishable from a failed
        // one to the polling script, which then stops the next case.
    }

    private void nextCase() {
        if (finished) {
            return;
        }
        if (kind == KIND_FEED && targetRows == 29) {
            ui.postDelayed(() -> startCase(KIND_FEED, 44), 300);
        } else if (kind == KIND_FEED && targetRows == 44) {
            ui.postDelayed(() -> startCase(KIND_SCROLL, 44), 300);
        } else {
            finished = true;
            try {
                writeSummary(true);
            } catch (JSONException failed) {
                Log.e(TAG, "could not write the final summary", failed);
            }
            Log.i(TAG, "PERF_DONE " + resultFile());
        }
    }

    /**
     * Fails when a phase stops making progress, not after a fixed duration: a
     * hosted software renderer is allowed to be slow as long as each frame
     * arrives. The check runs on the UI thread; {@link #watchMainThread()}
     * covers the case where that thread itself is blocked.
     *
     * <p>The token makes only the newest arm valid: the sizing watchdog from
     * one case must not fire during the next.
     */
    private void armWatchdog(int current, String what) {
        final int token = ++watchdog;
        final int[] seen = {progress};
        final long[] changedAt = {SystemClock.elapsedRealtime()};
        final Runnable[] check = new Runnable[1];
        check[0] = () -> {
            if (current != generation || finished || token != watchdog) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (progress != seen[0]) {
                seen[0] = progress;
                changedAt[0] = now;
            }
            if (now - changedAt[0] >= STALL_MS) {
                fail("no progress for " + (now - changedAt[0]) + " ms while " + what
                        + " (last grid " + lastCols + "x" + lastRows + ", target "
                        + TARGET_COLS + "x" + targetRows + ")");
                return;
            }
            ui.postDelayed(check[0], 1000);
        };
        ui.postDelayed(check[0], 1000);
    }

    /**
     * Logs the main thread's stack when it stops making progress. A phase
     * watchdog that runs on that thread cannot fire while it is blocked in
     * {@code feed}, a draw or a lock, which is exactly the failure this sample
     * has to be able to name.
     */
    private void watchMainThread() {
        Thread main = Looper.getMainLooper().getThread();
        int seen = progress;
        long changedAt = SystemClock.elapsedRealtime();
        long lastDump = 0;
        while (!finished) {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException stopped) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (progress != seen) {
                seen = progress;
                changedAt = now;
                continue;
            }
            if (now - changedAt >= STALL_MS && now - lastDump >= STALL_MS) {
                lastDump = now;
                Log.e(TAG, "main thread stalled for " + (now - changedAt)
                        + " ms with no progress; stack:");
                for (StackTraceElement line : main.getStackTrace()) {
                    Log.e(TAG, "  at " + line);
                }
            }
        }
    }

    private void fail(String message) {
        if (finished) {
            return;
        }
        finished = true;
        watchdog++;
        Log.e(TAG, message);
        try {
            writeSummary(false, message);
        } catch (JSONException failed) {
            Log.e(TAG, "could not write the failure", failed);
        }
        Log.i(TAG, "PERF_DONE " + resultFile());
    }

    private JSONObject device() throws JSONException {
        Display display = getWindowManager().getDefaultDisplay();
        Display.Mode mode = display.getMode();
        return new JSONObject()
                .put("model", Build.MODEL)
                .put("manufacturer", Build.MANUFACTURER)
                .put("device", Build.DEVICE)
                .put("api", Build.VERSION.SDK_INT)
                .put("release", Build.VERSION.RELEASE)
                .put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "")
                .put("widthPx", mode.getPhysicalWidth())
                .put("heightPx", mode.getPhysicalHeight())
                .put("densityDpi", getResources().getDisplayMetrics().densityDpi)
                .put("refreshHz", round(display.getRefreshRate()));
    }

    private JSONObject budget() throws JSONException {
        double refresh = Math.max(1.0, getWindowManager().getDefaultDisplay().getRefreshRate());
        double frame = 1000.0 / refresh;
        return new JSONObject()
                .put("refreshHz", round(refresh))
                .put("p95Ms", round(frame * 2))
                .put("maxMs", round(frame * 4))
                .put("basis", "p95 <= 2 display periods; max <= 4 display periods");
    }

    private void writeSummary(boolean complete) throws JSONException {
        writeSummary(complete, null);
    }

    private void writeSummary(boolean complete, String error) throws JSONException {
        JSONObject summary = new JSONObject()
                .put("schema", 1)
                .put("generatedAt", now())
                .put("method", "UI-thread feed(chunk) to the first Choreographer frame "
                        + "callback after it; 4 rows x 79 columns per chunk; "
                        + FEED_WARMUP + " warm-up chunks, " + FEED_SAMPLES + " measured")
                .put("device", device())
                .put("budget", budget())
                .put("cases", cases)
                .put("complete", complete);
        if (error != null) {
            summary.put("error", error);
        }
        File file = resultFile();
        File temp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temp, false)) {
            out.write(summary.toString().getBytes(StandardCharsets.UTF_8));
            out.write('\n');
        } catch (IOException failed) {
            Log.e(TAG, "could not write " + temp, failed);
            return;
        }
        if (!temp.renameTo(file)) {
            Log.e(TAG, "could not move " + temp + " to " + file);
        }
    }

    private void appendLine(JSONObject result) {
        File file = new File(files(), "perf.jsonl");
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write((result.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException failed) {
            Log.e(TAG, "could not append " + file, failed);
        }
    }

    private File resultFile() {
        return new File(files(), "perf.json");
    }

    private void deleteResult(String name) {
        File file = new File(files(), name);
        if (file.isFile() && !file.delete()) {
            Log.w(TAG, "could not delete " + file);
        }
    }

    private File files() {
        File dir = getExternalFilesDir(null);
        if (dir == null) {
            dir = getFilesDir();
        }
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.e(TAG, "could not create " + dir);
        }
        return dir;
    }

    private static String now() {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    // --- statistics ------------------------------------------------------------

    private static JSONObject stats(List<Double> values) throws JSONException {
        double[] sorted = new double[values.size()];
        for (int i = 0; i < sorted.length; i++) {
            sorted[i] = values.get(i);
        }
        Arrays.sort(sorted);
        return new JSONObject()
                .put("p50", round(percentile(sorted, 50)))
                .put("p95", round(percentile(sorted, 95)))
                .put("max", round(sorted.length == 0 ? 0 : sorted[sorted.length - 1]))
                .put("mean", round(average(sorted)))
                .put("samples", sorted.length);
    }

    /** Nearest-rank percentile: the value at or below which p% of samples fall. */
    private static double percentile(double[] sorted, double percent) {
        if (sorted.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(percent / 100.0 * sorted.length);
        int index = Math.max(0, Math.min(sorted.length - 1, rank - 1));
        return sorted[index];
    }

    private static double average(double[] values) {
        if (values.length == 0) {
            return 0;
        }
        double total = 0;
        for (double value : values) {
            total += value;
        }
        return total / values.length;
    }

    private static double average(int[] values) {
        if (values.length == 0) {
            return 0;
        }
        double total = 0;
        for (int value : values) {
            total += value;
        }
        return total / values.length;
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private void waitFrames(int remaining, Runnable next) {
        if (remaining <= 0) {
            next.run();
            return;
        }
        Choreographer.getInstance().postFrameCallback(
                frameTime -> waitFrames(remaining - 1, next));
    }
}
