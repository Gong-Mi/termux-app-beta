package com.termux.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalOutput;

import org.junit.Assume;
import org.junit.Test;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;

/**
 * Verifies the structural cost reductions in {@link TerminalRenderer}:
 *
 * <ol>
 *   <li>Half-block / full-block runs ({@code ▀}, {@code ▄}, {@code █}) without cursor or text
 *       decorations bypass {@code Canvas.drawTextRun} and render as pure cell rectangles using
 *       the dedicated background paint, avoiding Minikin shaping and glyph-atlas lookups.</li>
 *   <li>Uniform-style block rows coalesce to one upper+lower rect pair per row.</li>
 *   <li>Regular text runs cache {@link Paint} style state so unchanged flags (bold, underline,
 *       italic, strike-through) are not rewritten via JNI on every run, and background rects
 *       use a separate paint so {@code mTextPaint.setColor} is only called for foregrounds.</li>
 *   <li>Space-only runs without underline/strikethrough skip {@code Canvas.drawTextRun}.</li>
 *   <li>Printable ASCII skips {@code WcWidth.width} in the per-cell loop, and per-run
 *       {@code System.nanoTime()} timing stays off when diagnostics are disabled.</li>
 * </ol>
 */
public class TerminalRendererPixelLoopCostTest {

    private static final int COLUMNS = 8;
    private static final int ROWS = 4;
    private static final int CELLS = COLUMNS * ROWS;

    private static final class CountingCanvas extends Canvas {
        int textRuns;
        int rects;
        float rectHeight;
        int saves;
        int scales;
        int restores;

        @Override
        public void drawTextRun(char[] text, int index, int count, int contextIndex, int contextCount,
                                float x, float y, boolean isRtl, Paint paint) {
            textRuns++;
        }

        @Override
        public void drawRect(float left, float top, float right, float bottom, Paint paint) {
            rects++;
            rectHeight = bottom - top;
        }

        @Override
        public int save() {
            saves++;
            return 0;
        }

        @Override
        public void scale(float sx, float sy) {
            scales++;
        }

        @Override
        public void restore() {
            restores++;
        }
    }

    private static final class CountingPaint extends Paint {
        int fakeBold;
        int underline;
        int skew;
        int strike;
        int color;

        @Override
        public void setFakeBoldText(boolean b) {
            fakeBold++;
        }

        @Override
        public void setUnderlineText(boolean u) {
            underline++;
        }

        @Override
        public void setTextSkewX(float s) {
            skew++;
        }

        @Override
        public void setStrikeThruText(boolean s) {
            strike++;
        }

        @Override
        public void setColor(int c) {
            color++;
        }
    }

    private static TerminalEmulator emulator() {
        TerminalOutput output = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) { }
            @Override public void titleChanged(String oldTitle, String newTitle) { }
            @Override public void onCopyTextToClipboard(String text) { }
            @Override public void onPasteTextFromClipboard() { }
            @Override public void onBell() { }
            @Override public void onColorsChanged() { }
        };
        return new TerminalEmulator(output, COLUMNS, ROWS, 13, 15, 8, null);
    }

    /** Exactly the producer's per-cell format: `ESC[38;2;r;g;bm ESC[48;2;r;g;bm ▀`. */
    private static String pixelLoopFrame() {
        StringBuilder sb = new StringBuilder();
        sb.append("\u001b[?25l"); // hide the cursor: its extra rect/split is not part of this claim
        for (int row = 0; row < ROWS; row++) {
            for (int col = 0; col < COLUMNS; col++) {
                int idx = row * COLUMNS + col;
                sb.append("\u001b[38;2;").append(idx).append(';').append(idx + 1).append(';').append(idx + 2).append('m');
                sb.append("\u001b[48;2;").append(255 - idx).append(';').append(200 - idx).append(';').append(100 + idx).append('m');
                sb.append('\u2580');
            }
            if (row < ROWS - 1) sb.append("\r\n");
        }
        return sb.toString();
    }

    /** Same block glyph, but one SGR pair repeated for every cell. */
    private static String uniformStyleFrame() {
        String sgr = "\u001b[38;2;10;20;30m\u001b[48;2;200;180;120m";
        StringBuilder sb = new StringBuilder();
        sb.append("\u001b[?25l"); // hide the cursor so the row run is not split
        for (int row = 0; row < ROWS; row++) {
            for (int col = 0; col < COLUMNS; col++) sb.append(sgr).append('\u2580');
            if (row < ROWS - 1) sb.append("\r\n");
        }
        return sb.toString();
    }

    /** Per-cell truecolor ASCII letters to exercise the regular text-run path. */
    private static String perCellAsciiFrame() {
        StringBuilder sb = new StringBuilder();
        sb.append("\u001b[?25l");
        for (int row = 0; row < ROWS; row++) {
            for (int col = 0; col < COLUMNS; col++) {
                int idx = row * COLUMNS + col;
                sb.append("\u001b[38;2;").append(idx).append(';').append(idx + 1).append(';').append(idx + 2).append('m');
                sb.append("\u001b[48;2;").append(255 - idx).append(';').append(200 - idx).append(';').append(100 + idx).append('m');
                sb.append((char) ('A' + (idx % 26)));
            }
            if (row < ROWS - 1) sb.append("\r\n");
        }
        return sb.toString();
    }

    private static TerminalRenderFrame frameFor(String text) {
        TerminalEmulator emulator = emulator();
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);
        return new TerminalRenderFrame(emulator, 0, null, 0, 0, 0, -1, -1);
    }

    @Test
    public void concealedBlocksFillTheEntireBackground() throws Exception {
        TerminalRenderer renderer = new TerminalRenderer(21, Typeface.MONOSPACE);
        // Mockable android.jar reports zero font metrics. Fix the cell height for the geometry oracle.
        Field spacing = TerminalRenderer.class.getDeclaredField("mFontLineSpacing");
        spacing.setAccessible(true);
        spacing.setInt(renderer, 20);
        Field baseline = TerminalRenderer.class.getDeclaredField("mFontLineSpacingAndAscent");
        baseline.setAccessible(true);
        baseline.setInt(renderer, 20);
        for (char block : new char[]{'▀', '▄', '█'}) {
            CountingCanvas canvas = new CountingCanvas();
            String row = new String(new char[COLUMNS]).replace('\0', block);
            renderer.render(frameFor("\033[?25l\033[41;8m" + row), canvas);
            assertEquals(0, canvas.textRuns);
            assertEquals(1, canvas.rects);
            assertEquals("background height for " + block, 20f, canvas.rectHeight, 0f);
        }
    }

    @Test
    public void perCellTruecolorHalfBlockUsesPureRects() {
        TerminalRenderer renderer = new TerminalRenderer(21, Typeface.MONOSPACE);
        CountingCanvas canvas = new CountingCanvas();

        renderer.render(frameFor(pixelLoopFrame()), canvas);
        TerminalRenderStepMetrics.Snapshot metrics = renderer.getAndResetRenderStepDelta();

        assertEquals("visited rows", ROWS, metrics.visitedRows);
        assertEquals("visited cells", CELLS, metrics.visitedCells);
        assertEquals("half-block cells bypass drawTextRun", 0, metrics.drawTextRunCalls);
        assertEquals("two half-rects per cell (bg lower + fg upper)", 2 * CELLS, metrics.drawRectCalls);
        assertEquals("canvas saw zero text runs", 0, canvas.textRuns);
        assertEquals("canvas saw two rects per cell", 2 * CELLS, canvas.rects);
        assertEquals("timing disabled by default", 0L, metrics.paintSetupNanos);
        assertEquals("timing disabled by default", 0L, metrics.drawRectNanos);
        assertEquals("timing disabled by default", 0L, metrics.drawTextNanos);
    }

    @Test
    public void uniformStyleHalfBlockCoalescesToTwoRectsPerRow() {
        TerminalRenderer renderer = new TerminalRenderer(21, Typeface.MONOSPACE);
        CountingCanvas canvas = new CountingCanvas();

        renderer.render(frameFor(uniformStyleFrame()), canvas);
        TerminalRenderStepMetrics.Snapshot metrics = renderer.getAndResetRenderStepDelta();

        assertEquals("visited cells", CELLS, metrics.visitedCells);
        assertEquals("uniform half-block row bypasses drawTextRun", 0, metrics.drawTextRunCalls);
        assertEquals("one lower+upper rect pair per row", 2 * ROWS, metrics.drawRectCalls);
        assertEquals(0, canvas.textRuns);
        assertEquals(2 * ROWS, canvas.rects);
    }

    @Test
    public void paintStateIsCachedAcrossTextRunsAndAsciiSkipsWcWidth() throws Exception {
        TerminalRenderer renderer = new TerminalRenderer(21, Typeface.MONOSPACE);
        CountingPaint paint = new CountingPaint();
        Field field = TerminalRenderer.class.getDeclaredField("mTextPaint");
        field.setAccessible(true);
        try {
            field.set(renderer, paint);
        } catch (IllegalAccessException e) {
            Assume.assumeNoException("JVM refuses final-field injection", e);
        }

        CountingCanvas canvas = new CountingCanvas();
        renderer.render(frameFor(perCellAsciiFrame()), canvas);
        TerminalRenderStepMetrics.Snapshot metrics = renderer.getAndResetRenderStepDelta();

        assertEquals("printable ASCII skips WcWidth", 0, metrics.wcWidthCalls);
        assertEquals("one text run per styled ASCII cell", CELLS, canvas.textRuns);
        assertEquals("one background rect per styled cell", CELLS, canvas.rects);
        assertEquals("foreground-only color writes on mTextPaint", CELLS, paint.color);
        assertEquals("unchanged fakeBold not rewritten", 0, paint.fakeBold);
        assertEquals("unchanged underline not rewritten", 0, paint.underline);
        assertEquals("unchanged italic skew not rewritten", 0, paint.skew);
        assertEquals("unchanged strikeThrough not rewritten", 0, paint.strike);
    }

    @Test
    public void spaceOnlyRunsSkipDrawTextRunUnlessDecorated() {
        TerminalRenderer renderer = new TerminalRenderer(21, Typeface.MONOSPACE);
        CountingCanvas plainCanvas = new CountingCanvas();

        // Blank screen with cursor hidden: all cells are default spaces.
        renderer.render(frameFor("\u001b[?25l"), plainCanvas);
        assertEquals("blank screen emits zero drawTextRun calls", 0, plainCanvas.textRuns);
        assertEquals("blank screen emits zero background rects", 0, plainCanvas.rects);

        // Underlined spaces must still invoke drawTextRun so the underline renders.
        CountingCanvas underlineCanvas = new CountingCanvas();
        renderer.render(frameFor("\u001b[?25l\u001b[4m   \u001b[0m"), underlineCanvas);
        assertTrue("underlined spaces still draw text run", underlineCanvas.textRuns >= 1);
    }
}
