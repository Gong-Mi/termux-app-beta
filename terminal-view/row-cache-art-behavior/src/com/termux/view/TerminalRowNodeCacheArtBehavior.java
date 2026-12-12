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

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Runs TerminalRenderer and its package-private RenderNode cache in Android ART. */
public final class TerminalRowNodeCacheArtBehavior {

    private static final int INITIAL_COLUMNS = 8;
    private static final int INITIAL_ROWS = 4;
    private static final int INITIAL_CANVAS_WIDTH = 640;
    private static final int RESIZED_CANVAS_WIDTH = 701;
    private static final int CELL_WIDTH = 13;
    private static final int CELL_HEIGHT = 15;
    private static final int OUTER_HEIGHT = 512;

    private TerminalRowNodeCacheArtBehavior() { }

    public static void main(String[] args) {
        HarnessReceipt.start("row-cache-art-behavior");
        try {
            Context context = bootstrapAndroidRuntime();
            System.out.println("RUNTIME=Android " + Build.VERSION.RELEASE
                + " sdk=" + Build.VERSION.SDK_INT
                + " uid=" + Process.myUid()
                + " pid=" + Process.myPid()
                + " context=" + context.getPackageName()
                + " backend=RenderNode.beginRecording/RecordingCanvas");
            System.out.flush();

            if (args.length > 0 && "--negative-control".equals(args[0])) {
                runNegativeControl();
                throw new AssertionError("negative control unexpectedly passed");
            }
            runPositiveSuite();
            System.out.println("TERMINAL_ROW_NODE_CACHE_ART_PASS");
            System.out.flush();
        } catch (Throwable failure) {
            System.out.println("TERMINAL_ROW_NODE_CACHE_ART_FAIL | " + failure);
            failure.printStackTrace(System.out);
            System.out.flush();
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

    private static void runPositiveSuite() {
        int[] cursorStyle = new int[]{TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK};
        TerminalEmulator emulator = newEmulator(INITIAL_COLUMNS, INITIAL_ROWS, cursorStyle);
        append(emulator, "ROW00000\r\nROW11111\r\nROW22222\r\nROW33333\033[?25l");

        TerminalRenderer renderer = new TerminalRenderer(20, Typeface.MONOSPACE);
        assertRendererFontMetrics(renderer);
        TerminalRenderFrame previous = capture(emulator, null, -1, -1, -1, -1);
        RenderResult result = render(renderer, previous, INITIAL_CANVAS_WIDTH);
        assertFull("first invocation", renderer, previous, result);
        printPass("first invocation", result, "all 4 rows recorded; child RenderNodes have display lists");

        TerminalRenderFrame current = capture(emulator, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertReuse("unchanged identity and projection", renderer, previous, current, result);
        printPass("unchanged identity and projection", result, "row identity=4/4; cursor/selection projection unchanged");
        previous = current;

        // A viewport scroll reuses the same immutable row objects at shifted indices.
        // The per-row cache must shift with the viewport instead of re-recording all
        // visible rows; only the newly exposed row is recorded.
        append(emulator, "ROW44444\r\n");
        append(emulator, "ROW55555\r\n");
        append(emulator, "ROW66666\r\n");
        append(emulator, "ROW77777\r\n");
        append(emulator, "ROW88888\r\n");
        append(emulator, "ROW99999\r\n");
        current = capture(emulator, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertFull("scroll baseline", renderer, current, result);
        printRenderTiming("scroll baseline", result);
        previous = current;

        current = captureAt(emulator, -1, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertScroll("scroll back one row", renderer, previous, current, result, 1);
        printPass("scroll back one row", result, "recordedRows=[new transcript row]; other 3 rows reused");
        previous = current;

        current = captureAt(emulator, 0, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertScroll("scroll forward one row", renderer, previous, current, result, 1);
        printPass("scroll forward one row", result, "recordedRows=[new bottom row]; other 3 rows reused");
        previous = current;

        current = captureAt(emulator, -2, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertScroll("scroll two rows back", renderer, previous, current, result, 2);
        printPass("scroll two rows back", result, "two newly exposed top rows recorded; two rows reused");
        previous = current;

        current = captureAt(emulator, 0, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertScroll("scroll two rows forward", renderer, previous, current, result, 2);
        printPass("scroll two rows forward", result, "two newly exposed bottom rows recorded; two rows reused");
        previous = current;

        current = captureAt(emulator, -5, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertScroll("non-contiguous viewport jump", renderer, previous, current, result, 4);
        printPass("non-contiguous viewport jump", result, "delta >= rowCount clears the cache and records all rows");
        previous = current;

        current = capture(emulator, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertFull("jump reset baseline", renderer, current, result);
        previous = current;

        // Selection is a view projection: it must split/re-record only its rows,
        // and must survive a viewport shift without invalidating untouched rows.
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertPartial("selection baseline", renderer, previous, current, result, new int[]{1, 2});
        printPass("selection baseline", result, "selection rows 1..2 recorded");
        previous = current;

        current = captureAt(emulator, -1, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertScroll("selection scroll back one row", renderer, previous, current, result, 1);
        printPass("selection scroll back one row", result, "new top row recorded; selected rows reused");
        previous = current;

        current = captureAt(emulator, -1, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertPartial("selection cleared", renderer, previous, current, result, new int[]{1, 2});
        printPass("selection cleared", result, "only previously selected rows recorded");
        previous = current;

        current = capture(emulator, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertScroll("selection reset to live viewport", renderer, previous, current, result, 1);
        printPass("selection reset to live viewport", result, "new bottom row recorded; live viewport restored");
        previous = current;

        // Change only screen row 1 through the real emulator parser. Snapshot capture
        // receives the dirty journal and reuses the other immutable TerminalRenderRows.
        append(emulator, "\033[2;1HZ");
        current = capture(emulator, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertPartial("changed row identity", renderer, previous, current, result, new int[]{1});
        printPass("changed row identity", result, "recordedRows=[1]; untouched rows reused by object identity");
        previous = current;

        // Cursor visibility is a projection-only change on the current cursor row.
        append(emulator, "\033[?25h");
        current = capture(emulator, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertPartial("cursor row projection", renderer, previous, current, result, new int[]{1});
        printPass("cursor row projection", result, "recordedRows=[1]; terminal row identities unchanged");
        previous = current;

        // Moving the visible cursor changes its old and new rows, but no other row.
        append(emulator, "\033[4;3H");
        current = capture(emulator, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertPartial("cursor move old/new rows", renderer, previous, current, result, new int[]{1, 3});
        printPass("cursor move old/new rows", result, "recordedRows=[1,3]; other rows reused");
        previous = current;

        append(emulator, "\033[?25l");
        current = capture(emulator, previous.screen, -1, -1, -1, -1);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertPartial("cursor hidden", renderer, previous, current, result, new int[]{3});
        printPass("cursor hidden", result, "recordedRows=[3]; other rows reused");
        previous = current;

        // A selection spanning rows 1 and 2 re-records exactly those two rows.
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertPartial("selection rows", renderer, previous, current, result, new int[]{1, 2});
        printPass("selection rows", result, "recordedRows=[1,2]; row identities unchanged");
        previous = current;

        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertReuse("unchanged selection projection", renderer, previous, current, result);
        printPass("unchanged selection projection", result, "row identity and selection coordinates unchanged");
        previous = current;

        // Exercise visible row-count growth and shrink on the same TerminalEmulator.
        emulator.resize(INITIAL_COLUMNS, 5, CELL_WIDTH, CELL_HEIGHT);
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertFull("row count 4 to 5", renderer, current, result);
        printPass("row count 4 to 5", result, "5/5 visible rows recorded");
        previous = current;

        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertReuse("five-row steady frame", renderer, previous, current, result);
        printPass("five-row steady frame", result, "all 5 row display lists reused");
        previous = current;

        emulator.resize(INITIAL_COLUMNS, INITIAL_ROWS, CELL_WIDTH, CELL_HEIGHT);
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, INITIAL_CANVAS_WIDTH);
        assertFull("row count 5 to 4", renderer, current, result);
        assertCacheTailCleared(renderer, 4, "row count 5 to 4");
        printPass("row count 5 to 4", result, "4/4 visible rows recorded without array growth");
        previous = current;

        // Canvas width is a cache-wide key, independent of the row identities.
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, RESIZED_CANVAS_WIDTH);
        assertFull("canvas width", renderer, current, result);
        printPass("canvas width", result, "width 640->701 forced full re-record");
        previous = current;

        // Resize the actual emulator grid; the frame gets its columns from its model.
        emulator.resize(9, INITIAL_ROWS, CELL_WIDTH, CELL_HEIGHT);
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        require(current.columns == 9, "column resize did not reach TerminalRenderFrame");
        result = render(renderer, current, RESIZED_CANVAS_WIDTH);
        assertFull("column count 8 to 9", renderer, current, result);
        printPass("column count 8 to 9", result, "columns=9; full re-record");
        previous = current;

        emulator.resize(INITIAL_COLUMNS, INITIAL_ROWS, CELL_WIDTH, CELL_HEIGHT);
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        result = render(renderer, current, RESIZED_CANVAS_WIDTH);
        assertFull("column count 9 to 8", renderer, current, result);
        printPass("column count 9 to 8", result, "columns=8; full re-record");
        previous = current;

        // Reverse video is a full-frame key even when every row object is shared.
        append(emulator, "\033[?5h");
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        assertSameRowIdentities(previous, current, "reverse-video frame should reuse model rows");
        result = render(renderer, current, RESIZED_CANVAS_WIDTH);
        assertFull("reverse video", renderer, current, result);
        printPass("reverse video", result, "reverseVideo=false->true forced full re-record");
        previous = current;

        // The terminal client owns the cursor style; update through the public emulator API.
        cursorStyle[0] = TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE;
        emulator.setCursorStyle();
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        require(previous.cursorStyle != current.cursorStyle, "cursor style did not change in frame");
        assertSameRowIdentities(previous, current, "cursor-style frame should reuse model rows");
        result = render(renderer, current, RESIZED_CANVAS_WIDTH);
        assertFull("cursor style", renderer, current, result);
        printPass("cursor style", result, "block->underline forced full re-record");
        previous = current;

        // OSC 4 changes a palette entry through TerminalEmulator's real parser.
        int oldPaletteColor = previous.copyPalette()[1];
        append(emulator, "\033]4;1;#123456\007");
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        require(oldPaletteColor != current.copyPalette()[1], "OSC 4 did not change palette entry 1");
        assertSameRowIdentities(previous, current, "palette frame should reuse model rows");
        result = render(renderer, current, RESIZED_CANVAS_WIDTH);
        assertFull("palette entry change", renderer, current, result);
        printPass("palette entry change", result, "OSC 4 palette mutation forced full re-record");
        previous = current;

        // OSC 12 changes the cursor palette slot, separately exercising cursorColor.
        int oldCursorColor = previous.copyPalette()[TextStyle.COLOR_INDEX_CURSOR];
        append(emulator, "\033]12;#abcdef\007");
        current = capture(emulator, previous.screen, 1, 1, 5, 2);
        require(oldCursorColor != current.copyPalette()[TextStyle.COLOR_INDEX_CURSOR],
            "OSC 12 did not change the cursor palette slot");
        assertSameRowIdentities(previous, current, "cursor-color frame should reuse model rows");
        result = render(renderer, current, RESIZED_CANVAS_WIDTH);
        assertFull("cursor color", renderer, current, result);
        printPass("cursor color", result, "OSC 12 cursor-color mutation forced full re-record");

        System.out.println("PASS | display-list witness | real outer RenderNode and every visible row RenderNode report hasDisplayList=true");
        System.out.flush();
    }

    private static void runNegativeControl() {
        int[] cursorStyle = new int[]{TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK};
        TerminalEmulator emulator = newEmulator(INITIAL_COLUMNS, INITIAL_ROWS, cursorStyle);
        append(emulator, "NEGCTRL0\r\nNEGCTRL1\r\nNEGCTRL2\r\nNEGCTRL3\033[?25l");
        TerminalRenderer renderer = new TerminalRenderer(20, Typeface.MONOSPACE);
        assertRendererFontMetrics(renderer);

        TerminalRenderFrame first = capture(emulator, null, -1, -1, -1, -1);
        RenderResult firstResult = render(renderer, first, INITIAL_CANVAS_WIDTH);
        assertFull("negative-control setup", renderer, first, firstResult);
        printRenderTiming("negative-control setup", firstResult);

        // Deliberately wrong arm: the palette is byte-for-byte unchanged, but run
        // the same assertion used for a real palette mutation.
        TerminalRenderFrame unchanged = capture(emulator, first.screen, -1, -1, -1, -1);
        require(Arrays.equals(first.copyPalette(), unchanged.copyPalette()),
            "negative control must use an unchanged palette");
        RenderResult unchangedResult = render(renderer, unchanged, INITIAL_CANVAS_WIDTH);
        printRenderTiming("negative-control unchanged palette", unchangedResult);
        try {
            assertFull("palette change must force full re-record", renderer, unchanged, unchangedResult);
        } catch (AssertionError expectedFailure) {
            System.out.println("NEGATIVE_CONTROL_ASSERTION_CAUGHT | paletteEqual=true | " + expectedFailure.getMessage());
            System.out.flush();
            System.exit(23);
            return;
        }
        throw new AssertionError("negative control unexpectedly passed: unchanged palette was treated as changed");
    }

    private static TerminalEmulator newEmulator(int columns, int rows, final int[] cursorStyle) {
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
                if ("getTerminalCursorStyle".equals(method.getName())) return Integer.valueOf(cursorStyle[0]);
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
            TerminalSessionClient.class.getClassLoader(),
            new Class<?>[]{TerminalSessionClient.class}, handler);
        TerminalEmulator emulator = new TerminalEmulator(output, columns, rows,
            CELL_WIDTH, CELL_HEIGHT, null, client);
        emulator.setCursorBlinkingEnabled(false);
        return emulator;
    }

    private static TerminalRenderFrame capture(TerminalEmulator emulator, TerminalScreenSnapshot previousScreen,
                                               int selectionX1, int selectionY1,
                                               int selectionX2, int selectionY2) {
        return captureAt(emulator, 0, previousScreen, selectionX1, selectionY1, selectionX2, selectionY2);
    }

    private static TerminalRenderFrame captureAt(TerminalEmulator emulator, int topRow,
                                                 TerminalScreenSnapshot previousScreen,
                                                 int selectionX1, int selectionY1,
                                                 int selectionX2, int selectionY2) {
        TerminalBuffer screen = emulator.getScreen();
        long[] dirtyRows = screen.getAndClearDirtyRowBits();
        TerminalModelFrame model = new TerminalModelFrame(emulator, topRow, dirtyRows, 0, previousScreen);
        return new TerminalRenderFrame(model, selectionX1, selectionY1, selectionX2, selectionY2);
    }

    private static void append(TerminalEmulator emulator, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);
    }

    private static RenderResult render(TerminalRenderer renderer, TerminalRenderFrame frame, int width) {
        RenderNode outer = new RenderNode("TerminalRowCacheArtOuter");
        outer.setPosition(0, 0, width, OUTER_HEIGHT);
        RecordingCanvas recordingCanvas = outer.beginRecording(width, OUTER_HEIGHT);
        require(recordingCanvas.isHardwareAccelerated(), "RenderNode RecordingCanvas is not hardware accelerated");
        require(recordingCanvas.getWidth() == width,
            "RecordingCanvas width=" + recordingCanvas.getWidth() + " expected=" + width);
        long renderStartNanos = System.nanoTime();
        long renderNanos;
        try {
            renderer.render(frame, recordingCanvas);
        } finally {
            renderNanos = System.nanoTime() - renderStartNanos;
            outer.endRecording();
        }
        require(outer.hasDisplayList(), "outer RenderNode has no recorded display list");
        TerminalRenderStepMetrics.Snapshot metrics = renderer.getAndResetRenderStepDelta();
        return new RenderResult(outer, metrics, renderNanos, countDisplayLists(renderer, frame));
    }

    private static void assertFull(String name, TerminalRenderer renderer,
                                   TerminalRenderFrame frame, RenderResult result) {
        int rowCount = frame.endRow - frame.topRow;
        require(result.metrics.visitedRows == rowCount && result.metrics.skippedRows == 0,
            name + ": expected full row recording visited=" + rowCount + " skipped=0, observed visited="
                + result.metrics.visitedRows + " skipped=" + result.metrics.skippedRows
                + " lastSkipped=" + renderer.getLastSkippedRowCount());
        assertCacheMatchesFrame(renderer, frame, result, name);
    }

    private static void assertReuse(String name, TerminalRenderer renderer,
                                    TerminalRenderFrame previous, TerminalRenderFrame current,
                                    RenderResult result) {
        int rowCount = current.endRow - current.topRow;
        require(previous != null, name + ": previous frame missing");
        require(Arrays.equals(changedRows(previous, current), new int[0]),
            name + ": row identity or cursor/selection projection changed");
        require(result.metrics.visitedRows == 0 && result.metrics.skippedRows == rowCount,
            name + ": expected row reuse visited=0 skipped=" + rowCount + ", observed visited="
                + result.metrics.visitedRows + " skipped=" + result.metrics.skippedRows);
        assertCacheMatchesFrame(renderer, current, result, name);
    }

    private static void assertPartial(String name, TerminalRenderer renderer,
                                     TerminalRenderFrame previous, TerminalRenderFrame current,
                                     RenderResult result, int[] expectedRecordedRows) {
        int rowCount = current.endRow - current.topRow;
        require(Arrays.equals(changedRows(previous, current), expectedRecordedRows),
            name + ": fixture row identity/projection delta did not equal " + Arrays.toString(expectedRecordedRows)
                + ", actual=" + Arrays.toString(changedRows(previous, current)));
        require(result.metrics.visitedRows == expectedRecordedRows.length
                && result.metrics.skippedRows == rowCount - expectedRecordedRows.length,
            name + ": expected recorded=" + Arrays.toString(expectedRecordedRows) + " visited="
                + expectedRecordedRows.length + " skipped=" + (rowCount - expectedRecordedRows.length)
                + ", observed visited=" + result.metrics.visitedRows + " skipped=" + result.metrics.skippedRows);
        assertCacheMatchesFrame(renderer, current, result, name);
    }

    private static void assertScroll(String name, TerminalRenderer renderer,
                                     TerminalRenderFrame previous, TerminalRenderFrame current,
                                     RenderResult result, int expectedRecordedRows) {
        int rowCount = current.endRow - current.topRow;
        require(previous != null && previous.topRow != current.topRow,
            name + ": viewport did not move");
        require(result.metrics.visitedRows == expectedRecordedRows
                && result.metrics.skippedRows == rowCount - expectedRecordedRows,
            name + ": expected recorded=" + expectedRecordedRows + " skipped="
                + (rowCount - expectedRecordedRows) + ", observed visited="
                + result.metrics.visitedRows + " skipped=" + result.metrics.skippedRows);
        assertCacheMatchesFrame(renderer, current, result, name);
    }

    private static void assertSameRowIdentities(TerminalRenderFrame previous, TerminalRenderFrame current,
                                               String message) {
        require(previous.topRow == current.topRow && previous.endRow == current.endRow,
            message + ": viewport row range changed");
        for (int row = current.topRow; row < current.endRow; row++) {
            require(previous.screen.rowAtExternal(row) == current.screen.rowAtExternal(row),
                message + ": row identity changed at " + row);
        }
    }

    private static int[] changedRows(TerminalRenderFrame previous, TerminalRenderFrame current) {
        List<Integer> changed = new ArrayList<Integer>();
        int first = Math.max(previous.topRow, current.topRow);
        int end = Math.min(previous.endRow, current.endRow);
        for (int row = first; row < end; row++) {
            if (previous.screen.rowAtExternal(row) != current.screen.rowAtExternal(row)
                    || cursorColumn(previous, row) != cursorColumn(current, row)
                    || selectionX1(previous, row) != selectionX1(current, row)
                    || selectionX2(previous, row) != selectionX2(current, row)) {
                changed.add(Integer.valueOf(row));
            }
        }
        int[] result = new int[changed.size()];
        for (int i = 0; i < result.length; i++) result[i] = changed.get(i).intValue();
        return result;
    }

    private static int cursorColumn(TerminalRenderFrame frame, int row) {
        return frame.cursorVisible && row == frame.cursorRow ? frame.cursorCol : -1;
    }

    private static int selectionX1(TerminalRenderFrame frame, int row) {
        if (row < frame.selectionY1 || row > frame.selectionY2) return -1;
        return row == frame.selectionY1 ? frame.selectionX1 : -1;
    }

    private static int selectionX2(TerminalRenderFrame frame, int row) {
        if (row < frame.selectionY1 || row > frame.selectionY2) return -1;
        return row == frame.selectionY2 ? frame.selectionX2 : frame.columns;
    }

    private static void assertCacheMatchesFrame(TerminalRenderer renderer, TerminalRenderFrame frame,
                                                RenderResult result, String name) {
        require(result.outer.hasDisplayList(), name + ": outer RenderNode display list disappeared");
        Object cache = readField(renderer, "mRowNodeCache");
        require(cache != null, name + ": TerminalRenderer did not create TerminalRowNodeCache");
        RenderNode[] nodes = (RenderNode[]) readField(cache, "mNodes");
        TerminalRenderRow[] rows = (TerminalRenderRow[]) readField(cache, "mRows");
        int[] cursorCols = (int[]) readField(cache, "mCursorCols");
        int[] selX1s = (int[]) readField(cache, "mSelX1s");
        int[] selX2s = (int[]) readField(cache, "mSelX2s");
        int rowCount = frame.endRow - frame.topRow;
        require(nodes.length >= rowCount, name + ": cache has only " + nodes.length + " nodes for " + rowCount + " rows");
        for (int index = 0; index < rowCount; index++) {
            int row = frame.topRow + index;
            require(nodes[index] != null && nodes[index].hasDisplayList(),
                name + ": row " + row + " RenderNode has no display list");
            require(rows[index] == frame.screen.rowAtExternal(row),
                name + ": cached row identity mismatch at row " + row);
            require(cursorCols[index] == cursorColumn(frame, row),
                name + ": cached cursor projection mismatch at row " + row);
            require(selX1s[index] == selectionX1(frame, row) && selX2s[index] == selectionX2(frame, row),
                name + ": cached selection projection mismatch at row " + row);
        }
    }

    private static void assertCacheTailCleared(TerminalRenderer renderer, int rowCount, String name) {
        Object cache = readField(renderer, "mRowNodeCache");
        require(cache != null, name + ": TerminalRenderer did not create TerminalRowNodeCache");
        RenderNode[] nodes = (RenderNode[]) readField(cache, "mNodes");
        TerminalRenderRow[] rows = (TerminalRenderRow[]) readField(cache, "mRows");
        require(rows.length >= rowCount && nodes.length >= rowCount,
            name + ": cache arrays shorter than rowCount");
        for (int index = rowCount; index < rows.length; index++) {
            require(rows[index] == null,
                name + ": stale row retained in cache tail at index " + index);
        }
        for (int index = rowCount; index < nodes.length; index++) {
            require(nodes[index] == null,
                name + ": stale RenderNode retained in cache tail at index " + index);
        }
    }

    private static Object readField(Object target, String fieldName) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(target);
        } catch (Exception e) {
            throw new AssertionError("cannot read " + target.getClass().getName() + "." + fieldName, e);
        }
    }

    private static void assertRendererFontMetrics(TerminalRenderer renderer) {
        float width = renderer.mFontWidth;
        int lineHeight = renderer.mFontLineSpacing;
        System.out.println("FONT_METRICS | char_width=" + width + " line_height=" + lineHeight);
        require(width > 0f && lineHeight > 0,
            "system-font initialization did not produce positive TerminalRenderer metrics: width="
                + width + " lineHeight=" + lineHeight);
        System.out.println("PASS | renderer font metrics | char_width=" + width + " line_height=" + lineHeight);
    }

    private static void printRenderTiming(String scenario, RenderResult result) {
        System.out.printf(Locale.US,
            "RENDER_TIMING | scenario=%s | render_ms=%.3f | visitedRows=%d | skippedRows=%d | displayLists=%d%n",
            scenario.replace(' ', '_'), result.renderNanos / 1_000_000.0,
            result.metrics.visitedRows, result.metrics.skippedRows, result.displayLists);
        System.out.flush();
    }

    private static void printPass(String name, RenderResult result, String witness) {
        printRenderTiming(name, result);
        System.out.println("PASS | " + name + " | visitedRows=" + result.metrics.visitedRows
            + " skippedRows=" + result.metrics.skippedRows
            + " displayLists=" + result.displayLists + " | " + witness);
        System.out.flush();
    }

    private static int countDisplayLists(TerminalRenderer renderer, TerminalRenderFrame frame) {
        Object cache = readField(renderer, "mRowNodeCache");
        if (cache == null) return 0;
        RenderNode[] nodes = (RenderNode[]) readField(cache, "mNodes");
        int count = 0;
        int rowCount = frame.endRow - frame.topRow;
        for (int index = 0; index < rowCount && index < nodes.length; index++) {
            if (nodes[index] != null && nodes[index].hasDisplayList()) count++;
        }
        return count;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class RenderResult {
        final RenderNode outer;
        final TerminalRenderStepMetrics.Snapshot metrics;
        final long renderNanos;
        final int displayLists;

        RenderResult(RenderNode outer, TerminalRenderStepMetrics.Snapshot metrics,
                     long renderNanos, int displayLists) {
            this.outer = outer;
            this.metrics = metrics;
            this.renderNanos = renderNanos;
            this.displayLists = displayLists;
        }
    }
}
