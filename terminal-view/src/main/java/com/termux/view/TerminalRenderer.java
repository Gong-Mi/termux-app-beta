package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.os.Build;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRenderRow;
import com.termux.terminal.TerminalScreenSnapshot;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

/**
 * Renderer of a {@link TerminalEmulator} into a {@link Canvas}.
 * <p/>
 * Saves font metrics, so needs to be recreated each time the typeface or font size changes.
 */
public final class TerminalRenderer {

    final int mTextSize;
    final Typeface mTypeface;
    private final Paint mTextPaint = new Paint();
    /** Dedicated non-AA paint for solid background, cursor, and block-element rectangles. */
    private final Paint mBgPaint = new Paint();

    // Cached Paint state to avoid redundant JNI setters across consecutive runs.
    private boolean mHasBgColor;
    private int mLastBgColor;
    private boolean mHasTextColor;
    private int mLastTextColor;
    private boolean mLastBold;
    private boolean mLastUnderline;
    private boolean mLastItalic;
    private boolean mLastStrikeThrough;

    /** The width of a single mono spaced character obtained by {@link Paint#measureText(String)} on a single 'X'. */
    final float mFontWidth;
    /** The {@link Paint#getFontSpacing()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    final int mFontLineSpacing;
    /** The {@link Paint#ascent()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    private final int mFontAscent;
    /** The {@link #mFontLineSpacing} + {@link #mFontAscent}. */
    final int mFontLineSpacingAndAscent;

    private final float[] asciiMeasures = new float[127];
    private final boolean[] asciiWidthMismatch = new boolean[127];
    /** Per-render step counters for diagnostics (no behavioral effect). */
    private final TerminalRenderStepMetrics mRenderSteps = new TerminalRenderStepMetrics();
    /** Lazy per-row RenderNode cache on API 29+ hardware-accelerated canvases. */
    private Object mRowNodeCache;

    /**
     * Lazily populated BMP (U+0000..U+FFFF) single-code-point advances.
     *
     * <p>Same invariant as {@link #asciiMeasures}: the advance of a single code point
     * does not depend on the paint style left over by the previous draw, only on the
     * typeface/size fixed at construction. TerminalView redraws the whole screen on
     * every invalidation, re-measuring the same non-ASCII code points (e.g. the
     * U+2580 upper-block used by half-block media renderers) over and over; the
     * per-frame measureText/setFlags call on those is the main-thread hot path.
     * 0.0f marks an uncached entry. Zero-width code points (combining marks) are
     * rare and simply re-measure; they are consumed separately by WcWidth.
     */
    private final float[] bmpMeasures = new float[0x10000];
    /** Number of rows skipped by the last render (diagnostics/observability only). */
    private int lastSkippedRowCount;

    /** Rows skipped by the most recent render; 0 when skipCleanRows was not enabled. */
    public int getLastSkippedRowCount() {
        return lastSkippedRowCount;
    }

    /** Drain per-render step counters accumulated since the last call. */
    public TerminalRenderStepMetrics.Snapshot getAndResetRenderStepDelta() {
        return mRenderSteps.getAndResetDelta();
    }

    /**
     * Measure a single code point, caching the result for the life of this renderer.
     * BMP code points hit {@link #bmpMeasures}; supplementary code points
     * (surrogate pairs) are measured directly since they cannot alias the table.
     */
    private float measureCodePoint(int codePoint, char[] line, int charIndex, int charsForCodePoint) {
        mRenderSteps.recordGlyphMeasureCall();
        if (codePoint < bmpMeasures.length) {
            float cached = bmpMeasures[codePoint];
            if (cached != 0f) return cached;
            float measured = mTextPaint.measureText(line, charIndex, 1);
            bmpMeasures[codePoint] = measured;
            return measured;
        }
        return mTextPaint.measureText(line, charIndex, charsForCodePoint);
    }

    public TerminalRenderer(int textSize, Typeface typeface) {
        mTextSize = textSize;
        mTypeface = typeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);
        mBgPaint.setAntiAlias(false);

        mFontLineSpacing = (int) Math.ceil(mTextPaint.getFontSpacing());
        mFontAscent = (int) Math.ceil(mTextPaint.ascent());
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        mFontWidth = mTextPaint.measureText("X");

        StringBuilder sb = new StringBuilder(" ");
        for (int i = 0; i < asciiMeasures.length; i++) {
            sb.setCharAt(0, (char) i);
            float measured = mTextPaint.measureText(sb, 0, 1);
            asciiMeasures[i] = measured;
            int wcWidth = (i >= 0x20) ? 1 : WcWidth.width(i);
            asciiWidthMismatch[i] = Math.abs(measured / mFontWidth - wcWidth) > 0.01;
        }
    }

    /** Render the terminal to a canvas with at a specified row scroll, and an optional rectangular selection. */
    public final void render(TerminalRenderFrame frame, Canvas canvas) {
        render(frame, canvas, false, null);
    }

    /**
     * Render the terminal to a canvas.
     *
     * @param skipCleanRows when true, rows whose content provably did not change
     *                      since the previous rendering of the same viewport are
     *                      skipped. The caller must only pass true when the view is
     *                      layered (hardware/software layer) so that skipped rows
     *                      retain their previous pixels, when
     *                      {@link TerminalRenderFrame#needsFullRedraw(TerminalRenderFrame)}
     *                      is false for the previous frame, and when that previous
     *                      frame is supplied as {@code previousRenderedFrame}.
     */
    public final void render(TerminalRenderFrame frame, Canvas canvas, boolean skipCleanRows, TerminalRenderFrame previousRenderedFrame) {
        final boolean reverseVideo = frame.reverseVideo;
        final int endRow = frame.endRow;
        final int columns = frame.columns;
        final int cursorCol = frame.cursorCol;
        final int cursorRow = frame.cursorRow;
        final boolean cursorVisible = frame.cursorVisible;
        final TerminalScreenSnapshot screen = frame.screen;
        final int[] palette = frame.paletteForRenderer();
        final int cursorShape = frame.cursorStyle;
        final int selectionX1 = frame.selectionX1;
        final int selectionY1 = frame.selectionY1;
        final int selectionX2 = frame.selectionX2;
        final int selectionY2 = frame.selectionY2;
        final int topRow = frame.topRow;
        final boolean timingEnabled = TerminalFrameDiagnostics.isEnabled();

        if (reverseVideo)
            canvas.drawColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], PorterDuff.Mode.SRC);

        final int rowCount = endRow - topRow;
        final boolean useRowNodeCache = !skipCleanRows
            && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            && canvas.isHardwareAccelerated()
            && rowCount > 0
            && mFontLineSpacing > 0
            && canvas.getWidth() > 0;
        TerminalRowNodeCache rowNodeCache = null;
        if (useRowNodeCache) {
            if (mRowNodeCache == null) mRowNodeCache = new TerminalRowNodeCache();
            rowNodeCache = (TerminalRowNodeCache) mRowNodeCache;
            rowNodeCache.prepareFrame(frame, palette, canvas.getWidth(), rowCount);
        }

        float heightOffset = mFontLineSpacingAndAscent;
        int skippedRows = 0;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mFontLineSpacing;

            if (TerminalRowSkipPolicy.maySkipRow(frame, previousRenderedFrame, skipCleanRows, row)) {
                // The layered canvas keeps the pixels produced by the previous frame
                // for this row; nothing changed in the buffer here, so skip measuring
                // and drawing it entirely. Cursor and selection rows are view
                // projections, not buffer content, so they always redraw - including
                // rows that held the cursor/selection in the previous frame.
                skippedRows++;
                mRenderSteps.recordSkippedRow();
                continue;
            }

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) selx1 = selectionX1;
                selx2 = (row == selectionY2) ? selectionX2 : columns;
            }

            final TerminalRenderRow lineObject = screen.rowAtExternal(row);
            if (useRowNodeCache) {
                final int rowIndex = row - topRow;
                final int rowTop = mFontLineSpacingAndAscent + rowIndex * mFontLineSpacing;
                if (rowNodeCache.tryDrawCachedRow(canvas, rowIndex, lineObject, rowTop, mFontLineSpacing, cursorX, selx1, selx2)) {
                    skippedRows++;
                    mRenderSteps.recordSkippedRow();
                    continue;
                }
                mRenderSteps.recordVisitedRow();
                Canvas rowCanvas = rowNodeCache.beginRowRecording(rowIndex, rowTop, mFontLineSpacing);
                boolean finished = false;
                try {
                    drawRow(rowCanvas, lineObject, columns, palette, mFontLineSpacing,
                        cursorX, cursorShape, selx1, selx2, reverseVideo, timingEnabled);
                    rowNodeCache.endRowRecording(canvas, rowIndex, lineObject, cursorX, selx1, selx2);
                    finished = true;
                } finally {
                    if (!finished) rowNodeCache.abortRowRecording(rowIndex);
                }
            } else {
                mRenderSteps.recordVisitedRow();
                drawRow(canvas, lineObject, columns, palette, heightOffset,
                    cursorX, cursorShape, selx1, selx2, reverseVideo, timingEnabled);
            }
        }
        lastSkippedRowCount = skippedRows;
    }

    private void drawRow(Canvas canvas, TerminalRenderRow lineObject, int columns, int[] palette,
                         float heightOffset, int cursorX, int cursorShape, int selx1, int selx2,
                         boolean reverseVideo, boolean timingEnabled) {
        // TerminalRenderRow is immutable; avoid copying the complete row on every draw.
        final char[] line = lineObject.textForRenderer();
        final int charsUsedInLine = lineObject.getSpaceUsed();

        long lastRunStyle = 0;
        boolean lastRunInsideCursor = false;
        boolean lastRunInsideSelection = false;
        int lastRunStartColumn = -1;
        int lastRunStartIndex = 0;
        boolean lastRunFontWidthMismatch = false;
        boolean lastRunHasNonSpace = false;
        int lastRunBlockChar = -1;
        int currentCharIndex = 0;
        float measuredWidthForRun = 0.f;

        for (int column = 0; column < columns; ) {
            mRenderSteps.recordVisitedCell();
            final char charAtIndex = line[currentCharIndex];
            final int charsForCodePoint;
            final int codePoint;
            final int codePointWcWidth;
            final float measuredCodePointWidth;
            final boolean fontWidthMismatch;

            if (charAtIndex >= 0x20 && charAtIndex < 127) {
                charsForCodePoint = 1;
                codePoint = charAtIndex;
                codePointWcWidth = 1;
                measuredCodePointWidth = asciiMeasures[charAtIndex];
                fontWidthMismatch = asciiWidthMismatch[charAtIndex];
            } else if (charAtIndex == 0x2580 || charAtIndex == 0x2584 || charAtIndex == 0x2588) {
                // Block elements are painted as cell rectangles by drawTextRun's
                // fast path, never as glyphs. Their advance must not be taken from
                // the font: a missing or non-matching block glyph otherwise makes
                // fontWidthMismatch split every cell into its own run. Treat them
                // as one cell with the renderer's fixed width so uniform block rows
                // coalesce into one rect pair.
                charsForCodePoint = 1;
                codePoint = charAtIndex;
                codePointWcWidth = 1;
                measuredCodePointWidth = mFontWidth;
                fontWidthMismatch = false;
            } else {
                final boolean charIsHighsurrogate = Character.isHighSurrogate(charAtIndex);
                charsForCodePoint = charIsHighsurrogate ? 2 : 1;
                codePoint = charIsHighsurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex;
                codePointWcWidth = WcWidth.width(codePoint);
                mRenderSteps.recordWcWidthCall();
                measuredCodePointWidth = (codePoint < asciiMeasures.length) ? asciiMeasures[codePoint] : measureCodePoint(codePoint, line,
                    currentCharIndex, charsForCodePoint);
                fontWidthMismatch = Math.abs(measuredCodePointWidth / mFontWidth - codePointWcWidth) > 0.01;
            }

            final boolean insideCursor = (cursorX == column || (codePointWcWidth == 2 && cursorX == column + 1));
            final boolean insideSelection = column >= selx1 && column <= selx2;
            final long style = lineObject.getStyle(column);

            if (style != lastRunStyle || insideCursor != lastRunInsideCursor || insideSelection != lastRunInsideSelection || fontWidthMismatch || lastRunFontWidthMismatch) {
                if (column == 0) {
                    // Skip first column as there is nothing to draw, just record the current style.
                } else {
                    final int columnWidthSinceLastRun = column - lastRunStartColumn;
                    final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                    int cursorColor = lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0;
                    boolean invertCursorTextColor = lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
                    drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                        lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                        cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection,
                        lastRunHasNonSpace, lastRunBlockChar, timingEnabled);
                }
                measuredWidthForRun = 0.f;
                lastRunStyle = style;
                lastRunInsideCursor = insideCursor;
                lastRunInsideSelection = insideSelection;
                lastRunStartColumn = column;
                lastRunStartIndex = currentCharIndex;
                lastRunFontWidthMismatch = fontWidthMismatch;
                lastRunHasNonSpace = false;
                lastRunBlockChar = -1;
            }

            if (codePoint != ' ') {
                lastRunHasNonSpace = true;
                if (codePoint == 0x2580 || codePoint == 0x2584 || codePoint == 0x2588) {
                    if (lastRunBlockChar == -1) lastRunBlockChar = codePoint;
                    else if (lastRunBlockChar != codePoint) lastRunBlockChar = 0;
                } else {
                    lastRunBlockChar = 0;
                }
            } else {
                lastRunBlockChar = 0;
            }

            measuredWidthForRun += measuredCodePointWidth;
            column += codePointWcWidth;
            currentCharIndex += charsForCodePoint;
            if (currentCharIndex < charsUsedInLine) {
                char nextChar = line[currentCharIndex];
                if (nextChar < 0x20 || nextChar >= 0x7f) {
                    while (currentCharIndex < charsUsedInLine && WcWidth.width(line, currentCharIndex) <= 0) {
                        // Eat combining chars so that they are treated as part of the last non-combining code point,
                        // instead of e.g. being considered inside the cursor in the next run.
                        lastRunHasNonSpace = true;
                        lastRunBlockChar = 0;
                        currentCharIndex += Character.isHighSurrogate(line[currentCharIndex]) ? 2 : 1;
                    }
                }
            }
        }

        final int columnWidthSinceLastRun = columns - lastRunStartColumn;
        final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
        int cursorColor = lastRunInsideCursor ? palette[TextStyle.COLOR_INDEX_CURSOR] : 0;
        boolean invertCursorTextColor = lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
        drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
            measuredWidthForRun, cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection,
            lastRunHasNonSpace, lastRunBlockChar, timingEnabled);
    }

    private void setBgColor(int color) {
        if (!mHasBgColor || mLastBgColor != color) {
            mBgPaint.setColor(color);
            mLastBgColor = color;
            mHasBgColor = true;
        }
    }

    private void applyTextPaintState(boolean bold, boolean underline, boolean italic, boolean strikeThrough, int foreColor) {
        if (bold != mLastBold) {
            mTextPaint.setFakeBoldText(bold);
            mLastBold = bold;
        }
        if (underline != mLastUnderline) {
            mTextPaint.setUnderlineText(underline);
            mLastUnderline = underline;
        }
        if (italic != mLastItalic) {
            mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
            mLastItalic = italic;
        }
        if (strikeThrough != mLastStrikeThrough) {
            mTextPaint.setStrikeThruText(strikeThrough);
            mLastStrikeThrough = strikeThrough;
        }
        if (!mHasTextColor || mLastTextColor != foreColor) {
            mTextPaint.setColor(foreColor);
            mLastTextColor = foreColor;
            mHasTextColor = true;
        }
    }

    private static int applyDim(int foreColor) {
        int red = (0xFF & (foreColor >> 16)) * 2 / 3;
        int green = (0xFF & (foreColor >> 8)) * 2 / 3;
        int blue = (0xFF & foreColor) * 2 / 3;
        return 0xFF000000 + (red << 16) + (green << 8) + blue;
    }

    private void drawTextRun(Canvas canvas, char[] text, int[] palette, float y, int startColumn, int runWidthColumns,
                             int startCharIndex, int runWidthChars, float mes, int cursor, int cursorStyle,
                             long textStyle, boolean reverseVideo, boolean runHasNonSpace, int runBlockChar,
                             boolean timingEnabled) {
        long t0 = timingEnabled ? System.nanoTime() : 0L;
        int foreColor = TextStyle.decodeForeColor(textStyle);
        final int effect = TextStyle.decodeEffect(textStyle);
        int backColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;
        final boolean invisible = (effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0;

        if ((foreColor & 0xff000000) != 0xff000000) {
            // Let bold have bright colors if applicable (one of the first 8):
            if (bold && foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }

        if ((backColor & 0xff000000) != 0xff000000) {
            backColor = palette[backColor];
        }

        // Reverse video here if _one and only one_ of the reverse flags are set:
        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }

        final float unscaledLeft = startColumn * mFontWidth;
        final float unscaledRight = unscaledLeft + runWidthColumns * mFontWidth;
        final float cellTop = y - mFontLineSpacingAndAscent + mFontAscent;
        final int defaultBg = palette[TextStyle.COLOR_INDEX_BACKGROUND];

        // Fast path: uniform block-element runs (▀, ▄, █) without cursor or text decorations
        // are drawn as exact cell rectangles, bypassing Minikin shaping and the glyph atlas.
        if (runBlockChar > 0 && cursor == 0 && !underline && !strikeThrough) {
            long t1 = timingEnabled ? System.nanoTime() : 0L;
            if (timingEnabled) mRenderSteps.recordPaintSetupNanos(t1 - t0);

            if (!invisible && dim) foreColor = applyDim(foreColor);
            if (runBlockChar == 0x2588) {
                if (!invisible) {
                    setBgColor(foreColor);
                    canvas.drawRect(unscaledLeft, cellTop, unscaledRight, y, mBgPaint);
                    mRenderSteps.recordDrawRectCall();
                } else if (backColor != defaultBg) {
                    setBgColor(backColor);
                    canvas.drawRect(unscaledLeft, cellTop, unscaledRight, y, mBgPaint);
                    mRenderSteps.recordDrawRectCall();
                }
            } else if (runBlockChar == 0x2580) {
                final float mid = cellTop + (y - cellTop) * 0.5f;
                if (backColor != defaultBg) {
                    setBgColor(backColor);
                    canvas.drawRect(unscaledLeft, mid, unscaledRight, y, mBgPaint);
                    mRenderSteps.recordDrawRectCall();
                }
                if (!invisible) {
                    setBgColor(foreColor);
                    canvas.drawRect(unscaledLeft, cellTop, unscaledRight, mid, mBgPaint);
                    mRenderSteps.recordDrawRectCall();
                }
            } else { // 0x2584
                final float mid = cellTop + (y - cellTop) * 0.5f;
                if (backColor != defaultBg) {
                    setBgColor(backColor);
                    canvas.drawRect(unscaledLeft, cellTop, unscaledRight, mid, mBgPaint);
                    mRenderSteps.recordDrawRectCall();
                }
                if (!invisible) {
                    setBgColor(foreColor);
                    canvas.drawRect(unscaledLeft, mid, unscaledRight, y, mBgPaint);
                    mRenderSteps.recordDrawRectCall();
                }
            }
            if (timingEnabled) mRenderSteps.recordDrawRectNanos(System.nanoTime() - t1);
            return;
        }

        // Phase 1: paint setup (foreColor/backColor/effect → now)
        long t1 = timingEnabled ? System.nanoTime() : 0L;
        if (timingEnabled) mRenderSteps.recordPaintSetupNanos(t1 - t0);

        if (backColor != defaultBg) {
            // Only draw non-default background.
            setBgColor(backColor);
            canvas.drawRect(unscaledLeft, cellTop, unscaledRight, y, mBgPaint);
            mRenderSteps.recordDrawRectCall();
        }

        if (cursor != 0) {
            setBgColor(cursor);
            float cursorHeight = mFontLineSpacingAndAscent - mFontAscent;
            float cursorRight = unscaledRight;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) cursorHeight /= 4.;
            else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) cursorRight -= ((cursorRight - unscaledLeft) * 3) / 4.;
            canvas.drawRect(unscaledLeft, y - cursorHeight, cursorRight, y, mBgPaint);
            mRenderSteps.recordDrawRectCall();
        }

        // Phase 2: drawRect calls complete
        long t2 = timingEnabled ? System.nanoTime() : 0L;
        if (timingEnabled) mRenderSteps.recordDrawRectNanos(t2 - t1);

        // Skip text shaping/drawing for invisible runs or pure-space runs with no line decorations.
        if (!invisible && (runHasNonSpace || underline || strikeThrough)) {
            if (dim) foreColor = applyDim(foreColor);

            float textLeft = unscaledLeft;
            mes = mes / mFontWidth;
            boolean savedMatrix = false;
            if (Math.abs(mes - runWidthColumns) > 0.01) {
                canvas.save();
                canvas.scale(runWidthColumns / mes, 1.f);
                textLeft *= mes / runWidthColumns;
                savedMatrix = true;
            }

            applyTextPaintState(bold, underline, italic, strikeThrough, foreColor);

            // The text alignment is the default Paint.Align.LEFT.
            mRenderSteps.recordDrawTextRunCall();
            canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars, textLeft, y - mFontLineSpacingAndAscent, false, mTextPaint);

            if (savedMatrix) canvas.restore();
        }

        if (timingEnabled) mRenderSteps.recordDrawTextNanos(System.nanoTime() - t2);
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }
}
