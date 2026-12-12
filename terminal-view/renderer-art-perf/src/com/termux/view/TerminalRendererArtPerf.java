package com.termux.view;

import android.content.Context;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Looper;
import android.os.Process;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalModelFrame;
import com.termux.terminal.TerminalOutput;
import com.termux.terminal.TerminalRenderRow;
import com.termux.terminal.TerminalScreenSnapshot;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TextStyle;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** Measures TerminalRenderer's CPU-side display-list recording calls on real Android ART. */
public final class TerminalRendererArtPerf {
    private static final String HARNESS_NAME = "renderer-art-perf";
    private static final int COLUMNS = 80;
    private static final int ROWS = 24;
    private static final int TEXT_SIZE = 20;
    private static final int CELL_WIDTH = 12;
    private static final int CELL_HEIGHT = 20;
    private static final int CANVAS_WIDTH = 1280;
    private static final int CANVAS_HEIGHT = 720;
    private static final int SEL_X1 = 8;
    private static final int SEL_Y1 = 4;
    private static final int SEL_X2 = 42;
    private static final int SEL_Y2 = 8;
    private static final int CURSOR_ROW = 10;
    private static final int CURSOR_COL = 33;
    private static final String[] SCENARIOS = new String[] {
        "plain_ascii", "block_runs", "block_cursor", "non_bmp", "wide_combining",
        "blank_and_space_rows", "mixed_styles", "selection_and_cursor"
    };

    private TerminalRendererArtPerf() { }

    public static void main(String[] args) {
        HarnessReceipt.start(HARNESS_NAME);
        try {
            int repeats = args.length > 0 ? parseCount(args[0], "repeats") : 24;
            int warmups = args.length > 1 ? parseCount(args[1], "warmups") : 6;
            if (args.length > 2) throw new IllegalArgumentException("usage: [repeats [warmups]]");
            if (repeats < 5 || repeats > 100) throw new IllegalArgumentException("repeats must be in [5,100]");
            if (warmups < 1 || warmups > 50) throw new IllegalArgumentException("warmups must be in [1,50]");

            Context context = bootstrapAndroidRuntime();
            if (Build.VERSION.SDK_INT < 29) {
                throw new AssertionError("RenderNode row-recording path requires API 29+; sdk=" + Build.VERSION.SDK_INT);
            }
            // Enables TerminalRenderer's internal paint/draw phase nanoTime counters in the debug compile.
            TerminalFrameDiagnostics.setEnabled(true);
            System.out.println("RUNTIME=Android " + Build.VERSION.RELEASE
                + " sdk=" + Build.VERSION.SDK_INT
                + " uid=" + Process.myUid()
                + " pid=" + Process.myPid()
                + " context=" + context.getPackageName()
                + " backend=RenderNode.beginRecording/RecordingCanvas");
            System.out.println("CONFIG | columns=" + COLUMNS + " rows=" + ROWS + " textSize=" + TEXT_SIZE
                + " canvas=" + CANVAS_WIDTH + "x" + CANVAS_HEIGHT
                + " warmups=" + warmups + " repeats=" + repeats
                + " timing=System.nanoTime around TerminalRenderer.render only");
            System.out.println("SCOPE | CPU-side ART/framework display-list recording only; no GPU submission or presentation");
            System.out.flush();

            for (String scenario : SCENARIOS) runScenario(scenario, warmups, repeats);
            System.out.println("TERMINAL_RENDERER_ART_PERF_PASS | scenarios=" + SCENARIOS.length
                + " | repeatsPerScenario=" + repeats + " | warmupsPerScenario=" + warmups);
            System.out.flush();
            System.err.flush();
            System.exit(0);
        } catch (Throwable failure) {
            System.out.println("TERMINAL_RENDERER_ART_PERF_FAIL | " + failure);
            failure.printStackTrace(System.out);
            System.out.flush();
            System.err.flush();
            System.exit(1);
        }
    }

    private static Context bootstrapAndroidRuntime() throws Exception {
        if (Looper.getMainLooper() == null) {
            if (Looper.myLooper() != null) {
                throw new AssertionError("main Looper is absent but this thread already has a non-main Looper");
            }
            Looper.prepareMainLooper();
        }
        if (Looper.myLooper() == null || Looper.myLooper() != Looper.getMainLooper()) {
            throw new AssertionError("app_process entry is not running with the main Looper");
        }

        Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
        Method systemMain = activityThreadClass.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object activityThread = systemMain.invoke(null);
        Method getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        Context context = (Context) getSystemContext.invoke(activityThread);
        if (context == null) throw new AssertionError("ActivityThread.systemMain returned no system Context");

        // app_process does not necessarily have Zygote's preloaded system-font map.
        Method loadSystemFonts = Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap");
        loadSystemFonts.setAccessible(true);
        loadSystemFonts.invoke(null);
        return context;
    }

    private static void runScenario(String scenario, int warmups, int repeats) {
        TerminalRenderFrame frameA = buildFrame(scenario);
        TerminalRenderFrame frameB = buildFrame(scenario);
        assertDistinctRows(frameA, frameB, scenario);
        verifyFixture(scenario, frameA);

        TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, Typeface.MONOSPACE);
        require(renderer.mFontWidth > 0f && renderer.mFontLineSpacing > 0,
            scenario + ": invalid system-font metrics width=" + renderer.mFontWidth
                + " lineHeight=" + renderer.mFontLineSpacing);
        System.out.printf(Locale.US, "SCENARIO | name=%s | rows=%d | columns=%d | fontWidth=%.3f | lineHeight=%d\n",
            scenario, frameA.endRow - frameA.topRow, frameA.columns, renderer.mFontWidth, renderer.mFontLineSpacing);

        RenderNode root = new RenderNode("RendererArtPerf_" + scenario);
        root.setPosition(0, 0, CANVAS_WIDTH, CANVAS_HEIGHT);
        long[] renderSamples = new long[repeats];
        long[] envelopeSamples = new long[repeats];
        TerminalRenderStepMetrics.Snapshot summaryMetrics = null;
        int total = warmups + repeats;
        for (int iteration = 0; iteration < total; iteration++) {
            TerminalRenderFrame frame = (iteration & 1) == 0 ? frameA : frameB;
            long envelopeStart = System.nanoTime();
            RecordingCanvas canvas = root.beginRecording(CANVAS_WIDTH, CANVAS_HEIGHT);
            require(canvas.isHardwareAccelerated(), scenario + ": RecordingCanvas is not hardware accelerated");
            require(canvas.getWidth() == CANVAS_WIDTH, scenario + ": RecordingCanvas width mismatch");

            long renderStart = System.nanoTime();
            long renderNs = -1;
            try {
                renderer.render(frame, canvas);
                renderNs = System.nanoTime() - renderStart;
            } finally {
                root.endRecording();
            }
            long envelopeNs = System.nanoTime() - envelopeStart;
            require(root.hasDisplayList(), scenario + ": outer RenderNode has no display list after endRecording");
            TerminalRenderStepMetrics.Snapshot metrics = renderer.getAndResetRenderStepDelta();
            assertFullVisit(scenario, frame, metrics);
            assertScenarioCounters(scenario, metrics);

            if (iteration < warmups) {
                System.out.printf(Locale.US, "RENDER_WARMUP | scenario=%s | iteration=%d | renderNs=%d\n",
                    scenario, iteration, renderNs);
                continue;
            }

            int sampleIndex = iteration - warmups;
            renderSamples[sampleIndex] = renderNs;
            envelopeSamples[sampleIndex] = envelopeNs;
            summaryMetrics = metrics;
            System.out.printf(Locale.US,
                "RENDER_TIMING | scenario=%s | iteration=%d | renderWallNs=%d | recordingEnvelopeWallNs=%d"
                    + " | visitedRows=%d | skippedRows=%d | visitedCells=%d | wcWidthCalls=%d"
                    + " | glyphMeasureCalls=%d | drawTextRunCalls=%d | drawRectCalls=%d"
                    + " | paintSetupNanos=%d | drawRectNanos=%d | drawTextNanos=%d\n",
                scenario, sampleIndex, renderNs, envelopeNs,
                metrics.visitedRows, metrics.skippedRows, metrics.visitedCells, metrics.wcWidthCalls,
                metrics.glyphMeasureCalls, metrics.drawTextRunCalls, metrics.drawRectCalls,
                metrics.paintSetupNanos, metrics.drawRectNanos, metrics.drawTextNanos);
            System.out.flush();
        }
        require(summaryMetrics != null, scenario + ": no timed samples emitted");
        printSummary(scenario, renderSamples, envelopeSamples, summaryMetrics);
    }

    private static TerminalRenderFrame buildFrame(String scenario) {
        final int[] cursorStyle = new int[] { TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK };
        TerminalOutput output = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) { }
            @Override public void titleChanged(String oldTitle, String newTitle) { }
            @Override public void onCopyTextToClipboard(String text) { }
            @Override public void onPasteTextFromClipboard() { }
            @Override public void onBell() { }
            @Override public void onColorsChanged() { }
        };
        InvocationHandler handler = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                if ("getTerminalCursorStyle".equals(method.getName())) {
                    return Integer.valueOf(cursorStyle[0]);
                }
                Class<?> type = method.getReturnType();
                if (!type.isPrimitive()) return null;
                if (type == Boolean.TYPE) return Boolean.FALSE;
                if (type == Character.TYPE) return Character.valueOf('\0');
                if (type == Long.TYPE) return Long.valueOf(0L);
                if (type == Float.TYPE) return Float.valueOf(0f);
                if (type == Double.TYPE) return Double.valueOf(0d);
                if (type == Byte.TYPE) return Byte.valueOf((byte) 0);
                if (type == Short.TYPE) return Short.valueOf((short) 0);
                return Integer.valueOf(0);
            }
        };
        TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[] { TerminalSessionClient.class }, handler);
        TerminalEmulator emulator = new TerminalEmulator(output, COLUMNS, ROWS,
            CELL_WIDTH, CELL_HEIGHT, null, client);
        emulator.setCursorBlinkingEnabled(false);

        StringBuilder input = new StringBuilder(ROWS * (COLUMNS + 32));
        input.append("\033[?25l");
        for (int row = 0; row < ROWS; row++) {
            input.append("\033[0m\033[").append(row + 1).append(";1H");
            if (!("blank_and_space_rows".equals(scenario) && row < ROWS / 2)) {
                input.append(lineFor(scenario, row));
            }
        }
        input.append("\033[0m");
        if ("selection_and_cursor".equals(scenario) || "block_cursor".equals(scenario)) {
            input.append("\033[?25h\033[").append(CURSOR_ROW + 1).append(';').append(CURSOR_COL + 1).append('H');
        } else {
            input.append("\033[?25l");
        }
        byte[] bytes = input.toString().getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);

        TerminalBuffer screen = emulator.getScreen();
        long[] dirtyRows = screen.getAndClearDirtyRowBits();
        TerminalModelFrame modelFrame = new TerminalModelFrame(emulator, 0, dirtyRows, 0);
        int selectionX1 = "selection_and_cursor".equals(scenario) ? SEL_X1 : -1;
        int selectionY1 = "selection_and_cursor".equals(scenario) ? SEL_Y1 : -1;
        int selectionX2 = "selection_and_cursor".equals(scenario) ? SEL_X2 : -1;
        int selectionY2 = "selection_and_cursor".equals(scenario) ? SEL_Y2 : -1;
        return new TerminalRenderFrame(modelFrame, selectionX1, selectionY1, selectionX2, selectionY2);
    }

    private static String lineFor(String scenario, int row) {
        if ("plain_ascii".equals(scenario)) {
            return repeatToColumns("ASCII " + twoDigits(row) + " | Termux renderer ART 0123456789 abcdefghijklmnopqrstuvwxyz ", COLUMNS, row);
        }
        if ("block_runs".equals(scenario) || "block_cursor".equals(scenario)) {
            char block = row < ROWS / 3 ? '\u2580' : row < (ROWS * 2) / 3 ? '\u2584' : '\u2588';
            return repeat(block, COLUMNS);
        }
        if ("non_bmp".equals(scenario)) {
            return repeat("\uD83D\uDE00", COLUMNS / 2);
        }
        if ("wide_combining".equals(scenario)) {
            return repeat("中", 20) + repeat("e\u0301", 20) + repeat(" ", 20);
        }
        if ("blank_and_space_rows".equals(scenario)) {
            return repeat(' ', COLUMNS);
        }
        if ("mixed_styles".equals(scenario)) {
            StringBuilder styled = new StringBuilder(COLUMNS + 64);
            styled.append(repeatToColumns("plain " + twoDigits(row) + " ", 20, row));
            styled.append("\033[1;31;44m").append(repeatToColumns("bold red on blue " + twoDigits(row) + " ", 20, row));
            styled.append("\033[4;32;45m").append(repeatToColumns("under green on magenta " + twoDigits(row) + " ", 20, row));
            styled.append("\033[1;4;33;46m").append(repeatToColumns("bold under yellow cyan " + twoDigits(row) + " ", 20, row));
            styled.append("\033[0m");
            return styled.toString();
        }
        if ("selection_and_cursor".equals(scenario)) {
            return repeatToColumns("SELECT CURSOR " + twoDigits(row) + " | terminal text selection and block cursor ", COLUMNS, row);
        }
        throw new IllegalArgumentException("unknown scenario=" + scenario);
    }

    private static String repeatToColumns(String seed, int columns, int offset) {
        StringBuilder result = new StringBuilder(columns);
        for (int i = 0; i < columns; i++) result.append(seed.charAt((i + offset) % seed.length()));
        return result.toString();
    }

    private static String repeat(char value, int count) {
        char[] data = new char[count];
        Arrays.fill(data, value);
        return new String(data);
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int i = 0; i < count; i++) result.append(value);
        return result.toString();
    }

    private static String twoDigits(int value) {
        return value < 10 ? "0" + value : Integer.toString(value);
    }

    private static void verifyFixture(String scenario, TerminalRenderFrame frame) {
        require(frame.columns == COLUMNS && frame.endRow - frame.topRow == ROWS,
            scenario + ": frame geometry mismatch");
        if ("plain_ascii".equals(scenario)) {
            for (int row = 0; row < ROWS; row++) {
                char[] text = frame.screen.rowAtExternal(row).textForRenderer();
                for (int col = 0; col < COLUMNS; col++) require(text[col] < 0x80, "plain_ascii contains non-ASCII data");
            }
        } else if ("block_runs".equals(scenario) || "block_cursor".equals(scenario)) {
            int upper = 0, lower = 0, full = 0;
            for (int row = 0; row < ROWS; row++) {
                char[] text = frame.screen.rowAtExternal(row).textForRenderer();
                for (int col = 0; col < COLUMNS; col++) {
                    if (text[col] == '\u2580') upper++;
                    if (text[col] == '\u2584') lower++;
                    if (text[col] == '\u2588') full++;
                }
            }
            require(upper > 0 && lower > 0 && full > 0,
                "block_runs fixture lacks U+2580/U+2584/U+2588: " + upper + "/" + lower + "/" + full);
            System.out.println("FIXTURE | block_runs | U+2580=" + upper + " U+2584=" + lower + " U+2588=" + full);
        } else if ("blank_and_space_rows".equals(scenario)) {
            require(allSpaces(frame.screen.rowAtExternal(0).textForRenderer(), COLUMNS), "untouched blank row is not spaces");
            require(allSpaces(frame.screen.rowAtExternal(ROWS / 2).textForRenderer(), COLUMNS), "explicit-space row is not spaces");
            System.out.println("FIXTURE | blank_and_space_rows | inputBlankRows=" + (ROWS / 2)
                + " inputExplicitSpaceRows=" + (ROWS / 2));
        } else if ("mixed_styles".equals(scenario)) {
            TerminalRenderRow line = frame.screen.rowAtExternal(0);
            long boldRedBlue = line.getStyle(21);
            long underlineGreenMagenta = line.getStyle(41);
            long boldUnderlineYellowCyan = line.getStyle(61);
            require((TextStyle.decodeEffect(boldRedBlue) & TextStyle.CHARACTER_ATTRIBUTE_BOLD) != 0,
                "mixed_styles bold SGR not applied");
            require(TextStyle.decodeForeColor(boldRedBlue) == 1 && TextStyle.decodeBackColor(boldRedBlue) == 4,
                "mixed_styles red/blue SGR not applied");
            require((TextStyle.decodeEffect(underlineGreenMagenta) & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0,
                "mixed_styles underline SGR not applied");
            require(TextStyle.decodeForeColor(underlineGreenMagenta) == 2
                    && TextStyle.decodeBackColor(underlineGreenMagenta) == 5,
                "mixed_styles green/magenta SGR not applied");
            require((TextStyle.decodeEffect(boldUnderlineYellowCyan)
                    & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE))
                    == (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE),
                "mixed_styles bold+underline SGR not applied");
            System.out.println("FIXTURE | mixed_styles | bold=true underline=true indexedForeground/background=true");
        } else if ("selection_and_cursor".equals(scenario)) {
            require(frame.cursorVisible && frame.cursorRow == CURSOR_ROW && frame.cursorCol == CURSOR_COL,
                "selection_and_cursor cursor projection mismatch");
            require(frame.selectionX1 == SEL_X1 && frame.selectionY1 == SEL_Y1
                    && frame.selectionX2 == SEL_X2 && frame.selectionY2 == SEL_Y2,
                "selection_and_cursor selection projection mismatch");
            System.out.println("FIXTURE | selection_and_cursor | cursor=" + frame.cursorRow + "," + frame.cursorCol
                + " selection=" + frame.selectionX1 + "," + frame.selectionY1
                + ".." + frame.selectionX2 + "," + frame.selectionY2);
        }
    }

    private static boolean allSpaces(char[] text, int count) {
        for (int i = 0; i < count; i++) if (text[i] != ' ') return false;
        return true;
    }

    private static void assertDistinctRows(TerminalRenderFrame a, TerminalRenderFrame b, String scenario) {
        for (int row = 0; row < ROWS; row++) {
            require(a.screen.rowAtExternal(row) != b.screen.rowAtExternal(row),
                scenario + ": alternating model frames unexpectedly share row identity at " + row);
        }
    }

    private static void assertFullVisit(String scenario, TerminalRenderFrame frame,
                                        TerminalRenderStepMetrics.Snapshot metrics) {
        long expectedRows = frame.endRow - frame.topRow;
        require(metrics.visitedRows == expectedRows && metrics.skippedRows == 0,
            scenario + ": expected full row recording visited=" + expectedRows + " skipped=0, observed visited="
                + metrics.visitedRows + " skipped=" + metrics.skippedRows);
        long expectedCells = (long) COLUMNS * ROWS;
        if ("non_bmp".equals(scenario)) {
            // Each emoji is one scanned code point covering two terminal cells.
            expectedCells = (long) (COLUMNS / 2) * ROWS;
        } else if ("wide_combining".equals(scenario)) {
            // 20 wide CJK + 20 base letters with combining marks + 20 spaces.
            expectedCells = 60L * ROWS;
        }
        require(metrics.visitedCells == expectedCells,
            scenario + ": expected every terminal cell scanned; expected=" + expectedCells
                + " observed=" + metrics.visitedCells);
    }

    private static void assertScenarioCounters(String scenario, TerminalRenderStepMetrics.Snapshot metrics) {
        if ("block_runs".equals(scenario)) {
            // Uniform block rows must take the rect fast path: no glyph
            // measurement, no WcWidth lookup, and at most one upper/lower pair
            // per visible row instead of one rect per cell.
            require(metrics.drawTextRunCalls == 0 && metrics.wcWidthCalls == 0
                    && metrics.glyphMeasureCalls == 0 && metrics.drawRectCalls <= ROWS * 2,
                scenario + ": block rows were split into text/glyph runs; textRun=" + metrics.drawTextRunCalls
                    + " wcWidth=" + metrics.wcWidthCalls + " measure=" + metrics.glyphMeasureCalls
                    + " rect=" + metrics.drawRectCalls);
        } else if ("block_cursor".equals(scenario)) {
            // The cursor run must leave the rect fast path and still produce a
            // text draw; the rest of the block rows remain rects.
            require(metrics.drawTextRunCalls > 0 && metrics.drawRectCalls > 0,
                scenario + ": cursor block run did not fall back to text; textRun="
                    + metrics.drawTextRunCalls + " rect=" + metrics.drawRectCalls);
        } else if ("non_bmp".equals(scenario)) {
            require(metrics.wcWidthCalls > 0 && metrics.glyphMeasureCalls > 0
                    && metrics.drawTextRunCalls > 0,
                scenario + ": supplementary code points were not measured/drawn; wcWidth="
                    + metrics.wcWidthCalls + " measure=" + metrics.glyphMeasureCalls
                    + " textRun=" + metrics.drawTextRunCalls);
        } else if ("wide_combining".equals(scenario)) {
            require(metrics.wcWidthCalls > 0 && metrics.drawTextRunCalls > 0,
                scenario + ": wide/combining path was not exercised; wcWidth="
                    + metrics.wcWidthCalls + " textRun=" + metrics.drawTextRunCalls);
        } else if ("plain_ascii".equals(scenario)) {
            require(metrics.drawTextRunCalls == ROWS && metrics.drawRectCalls == 0,
                scenario + ": expected one text run per row; textRun=" + metrics.drawTextRunCalls
                    + " rect=" + metrics.drawRectCalls);
        } else if ("blank_and_space_rows".equals(scenario)) {
            require(metrics.drawTextRunCalls == 0 && metrics.drawRectCalls == 0,
                scenario + ": blank rows must not emit text or rect draws; textRun="
                    + metrics.drawTextRunCalls + " rect=" + metrics.drawRectCalls);
        }
    }

    private static void printSummary(String scenario, long[] renderNs, long[] envelopeNs,
                                     TerminalRenderStepMetrics.Snapshot metrics) {
        long[] sortedRender = Arrays.copyOf(renderNs, renderNs.length);
        long[] sortedEnvelope = Arrays.copyOf(envelopeNs, envelopeNs.length);
        Arrays.sort(sortedRender);
        Arrays.sort(sortedEnvelope);
        System.out.printf(Locale.US,
            "RENDER_SUMMARY | scenario=%s | n=%d | minNs=%d | medianNs=%d | p90Ns=%d"
                + " | recordingEnvelopeMinNs=%d | recordingEnvelopeMedianNs=%d | recordingEnvelopeP90Ns=%d"
                + " | visitedRows=%d | skippedRows=%d | visitedCells=%d | wcWidthCalls=%d"
                + " | glyphMeasureCalls=%d | drawTextRunCalls=%d | drawRectCalls=%d"
                + " | paintSetupNanos=%d | drawRectNanos=%d | drawTextNanos=%d\n",
            scenario, sortedRender.length, percentile(sortedRender, 0.0), median(sortedRender), percentile(sortedRender, 0.90),
            percentile(sortedEnvelope, 0.0), median(sortedEnvelope), percentile(sortedEnvelope, 0.90),
            metrics.visitedRows, metrics.skippedRows, metrics.visitedCells, metrics.wcWidthCalls,
            metrics.glyphMeasureCalls, metrics.drawTextRunCalls, metrics.drawRectCalls,
            metrics.paintSetupNanos, metrics.drawRectNanos, metrics.drawTextNanos);
        System.out.flush();
    }

    private static long median(long[] sorted) {
        int middle = sorted.length / 2;
        if ((sorted.length & 1) != 0) return sorted[middle];
        return (sorted[middle - 1] / 2) + (sorted[middle] / 2)
            + ((sorted[middle - 1] & 1) + (sorted[middle] & 1)) / 2;
    }

    private static long percentile(long[] sorted, double percentile) {
        if (percentile <= 0.0) return sorted[0];
        int index = (int) Math.ceil(percentile * sorted.length) - 1;
        if (index < 0) index = 0;
        if (index >= sorted.length) index = sorted.length - 1;
        return sorted[index];
    }

    private static int parseCount(String value, String name) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(name + " is not an integer: " + value, failure);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
