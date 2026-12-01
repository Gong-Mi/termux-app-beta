package com.termux.view;

import static org.junit.Assert.assertEquals;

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
 * Proves the structural cost claims behind the pixel-loop device attribution
 * (RenderThread ~80%, main thread ~49% under a per-cell truecolor flood):
 *
 * <ol>
 *   <li>Run coalescing exists but is style-keyed: when every cell carries its own
 *       truecolor SGR pair (the pixel-loop producer's format), one row of N cells
 *       produces N text runs and N background rects — 2 Canvas ops per cell.</li>
 *   <li>The same renderer coalesces a uniform-style row into a single text run and
 *       a single background rect, so the degeneracy is caused by per-cell styles,
 *       not by a missing batching mechanism.</li>
 *   <li>Every run performs the full Paint state setup (setColor for background and
 *       foreground plus setFakeBoldText/setUnderlineText/setTextSkewX/
 *       setStrikeThruText), unconditionally, even when the flags are false.</li>
 * </ol>
 *
 * <p>What this test cannot prove: how expensive one Canvas op is (Skia is stubbed
 * on the JVM) and glyph-measure caching (Android's Paint.measureText returns 0 in
 * unit tests, so the production BMP cache never reports a hit here). Those need an
 * emulator/device measurement. The op/state counts below are the part that is
 * deterministic and JVM-checkable.</p>
 */
public class TerminalRendererPixelLoopCostTest {

    private static final int COLUMNS = 8;
    private static final int ROWS = 4;
    private static final int CELLS = COLUMNS * ROWS;

    private static final class CountingCanvas extends Canvas {
        int textRuns;
        int rects;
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

    private static TerminalRenderFrame frameFor(String text) {
        TerminalEmulator emulator = emulator();
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);
        return new TerminalRenderFrame(emulator, 0, null, 0, 0, 0, -1, -1);
    }

    @Test
    public void perCellTruecolorDefeatsRunBatching() {
        TerminalRenderer renderer = new TerminalRenderer(21, Typeface.MONOSPACE);
        CountingCanvas canvas = new CountingCanvas();

        renderer.render(frameFor(pixelLoopFrame()), canvas);
        TerminalRenderStepMetrics.Snapshot metrics = renderer.getAndResetRenderStepDelta();

        assertEquals("visited rows", ROWS, metrics.visitedRows);
        assertEquals("visited cells", CELLS, metrics.visitedCells);
        assertEquals("wcwidth lookups are per cell", CELLS, metrics.wcWidthCalls);
        assertEquals("one text run per cell: style-keyed batching degenerates", CELLS, metrics.drawTextRunCalls);
        assertEquals("one background rect per cell", CELLS, metrics.drawRectCalls);
        assertEquals("canvas saw one text run per cell", CELLS, canvas.textRuns);
        assertEquals("canvas saw one rect per cell", CELLS, canvas.rects);
    }

    @Test
    public void uniformStyleCoalescesToOneRunPerRow() {
        TerminalRenderer renderer = new TerminalRenderer(21, Typeface.MONOSPACE);
        CountingCanvas canvas = new CountingCanvas();

        renderer.render(frameFor(uniformStyleFrame()), canvas);
        TerminalRenderStepMetrics.Snapshot metrics = renderer.getAndResetRenderStepDelta();

        assertEquals("visited cells", CELLS, metrics.visitedCells);
        assertEquals("one text run per row when the style is uniform", ROWS, metrics.drawTextRunCalls);
        assertEquals("one background rect per row when the style is uniform", ROWS, metrics.drawRectCalls);
        assertEquals(ROWS, canvas.textRuns);
        assertEquals(ROWS, canvas.rects);
    }

    @Test
    public void paintStateIsResetOnEveryRun() throws Exception {
        TerminalRenderer renderer = new TerminalRenderer(21, Typeface.MONOSPACE);
        CountingPaint paint = new CountingPaint();
        Field field = TerminalRenderer.class.getDeclaredField("mTextPaint");
        field.setAccessible(true);
        try {
            field.set(renderer, paint);
        } catch (IllegalAccessException e) {
            Assume.assumeNoException("JVM refuses final-field injection", e);
        }

        renderer.render(frameFor(pixelLoopFrame()), new CountingCanvas());

        // Per run: setColor(background) + setColor(foreground); the four text flags
        // are written unconditionally even though all of them are false here.
        assertEquals("background + foreground color writes per run", 2 * CELLS, paint.color);
        assertEquals("setFakeBoldText per run", CELLS, paint.fakeBold);
        assertEquals("setUnderlineText per run", CELLS, paint.underline);
        assertEquals("setTextSkewX per run", CELLS, paint.skew);
        assertEquals("setStrikeThruText per run", CELLS, paint.strike);
    }
}
