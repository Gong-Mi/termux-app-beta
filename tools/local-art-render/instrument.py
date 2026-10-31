#!/usr/bin/env python3
"""Anchor-based phase instrumentation for an isolated copy of TerminalRenderer.

Never touches the worktree or the frozen baseline tree: ``run.py`` copies the
frozen source tree into ``<build>/inst-frozen`` and calls :func:`patch_renderer`
on that copy only. Every anchor must match exactly once; a silent miss would
produce a partially instrumented renderer, so mismatches are hard errors.

The injected code only adds ``System.nanoTime`` deltas and counters. It does not
reorder, remove, or otherwise change any drawing statement. ``run.py`` proves
that by rendering the same frames with the baseline and the instrumented class
in one process and comparing full pixel readbacks with ``Arrays.equals``.

Phase model (mutually exclusive buckets that sum to the render call):

* ``policy_nanos``           - TerminalRowSkipPolicy.maySkipRow + skip bookkeeping
* ``row_setup_nanos``        - cursor/selection column setup + row object/text fetch
* ``row_body_nanos``         - cell loop, run construction, row-close, draw calls
* ``draw_call_nanos``        - every drawTextRun() call, method total

Inside drawTextRun (subsets of ``draw_call``, reported as "of which"):

* ``paint_nanos``            - palette/effect decode, reverse video, save/scale
* ``paint_flags_nanos``      - setFakeBoldText/Underline/Skew/StrikeThrough/Color
* ``rect_bg_nanos``          - background canvas.drawRect
* ``rect_cursor_nanos``      - cursor canvas.drawRect
* ``glyph_nanos``            - canvas.drawTextRun (glyph rasterization request)
* ``draw_other``             - derived: save/restore + bookkeeping + call overhead

Projection attribution is reported separately, not summed into the buckets: the
draw time of runs that are inside the cursor or inside the selection, plus the
number of run breaks caused by a cursor/selection transition.
"""

FIELDS_ANCHOR = """    /** Number of rows skipped by the last render (diagnostics/observability only). */
    private int lastSkippedRowCount;
"""

FIELDS_INJECT = """    /** Number of rows skipped by the last render (diagnostics/observability only). */
    private int lastSkippedRowCount;

    // ---- LAB PHASE INSTRUMENTATION (isolated copy, never the worktree) ----
    long labPolicyNanos, labRowSetupNanos, labRowBodyNanos, labDrawCallNanos;
    long labPaintNanos, labPaintFlagsNanos, labRectBgNanos, labRectCursorNanos, labGlyphNanos;
    long labMeasureNanos, labProjectionNanos;
    long labCells, labDrawCalls, labRectsBg, labRectsCursor, labGlyphChars, labGlyphColumns;
    long labRowsVisited, labRowsSkipped;
    long labMeasureLookups, labMeasureAscii, labMeasureBmpHits, labMeasureBmpMisses, labMeasureSupp;
    long labSelectionCells, labRunsCursor, labRunsSelection;
    long labSplitsStyle, labSplitsCursor, labSplitsSelection, labSplitsFontWidth;

    public void labReset() {
        labPolicyNanos = labRowSetupNanos = labRowBodyNanos = labDrawCallNanos = 0;
        labPaintNanos = labPaintFlagsNanos = labRectBgNanos = labRectCursorNanos = labGlyphNanos = 0;
        labMeasureNanos = labProjectionNanos = 0;
        labCells = labDrawCalls = labRectsBg = labRectsCursor = labGlyphChars = labGlyphColumns = 0;
        labRowsVisited = labRowsSkipped = 0;
        labMeasureLookups = labMeasureAscii = labMeasureBmpHits = labMeasureBmpMisses = labMeasureSupp = 0;
        labSelectionCells = labRunsCursor = labRunsSelection = 0;
        labSplitsStyle = labSplitsCursor = labSplitsSelection = labSplitsFontWidth = 0;
    }

    public String labReport() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("policy_nanos=").append(labPolicyNanos)
          .append("\\trow_setup_nanos=").append(labRowSetupNanos)
          .append("\\trow_body_nanos=").append(labRowBodyNanos)
          .append("\\tdraw_call_nanos=").append(labDrawCallNanos)
          .append("\\tpaint_nanos=").append(labPaintNanos)
          .append("\\tpaint_flags_nanos=").append(labPaintFlagsNanos)
          .append("\\trect_bg_nanos=").append(labRectBgNanos)
          .append("\\trect_cursor_nanos=").append(labRectCursorNanos)
          .append("\\tglyph_nanos=").append(labGlyphNanos)
          .append("\\tmeasure_nanos=").append(labMeasureNanos)
          .append("\\tprojection_nanos=").append(labProjectionNanos)
          .append("\\trows_visited=").append(labRowsVisited)
          .append("\\trows_skipped=").append(labRowsSkipped)
          .append("\\tcells=").append(labCells)
          .append("\\tdraw_calls=").append(labDrawCalls)
          .append("\\trect_bg_calls=").append(labRectsBg)
          .append("\\trect_cursor_calls=").append(labRectsCursor)
          .append("\\tglyph_chars=").append(labGlyphChars)
          .append("\\tglyph_columns=").append(labGlyphColumns)
          .append("\\tmeasure_lookups=").append(labMeasureLookups)
          .append("\\tmeasure_ascii=").append(labMeasureAscii)
          .append("\\tmeasure_bmp_hits=").append(labMeasureBmpHits)
          .append("\\tmeasure_bmp_misses=").append(labMeasureBmpMisses)
          .append("\\tmeasure_supp=").append(labMeasureSupp)
          .append("\\tselection_cells=").append(labSelectionCells)
          .append("\\truns_cursor=").append(labRunsCursor)
          .append("\\truns_selection=").append(labRunsSelection)
          .append("\\tsplits_style=").append(labSplitsStyle)
          .append("\\tsplits_cursor=").append(labSplitsCursor)
          .append("\\tsplits_selection=").append(labSplitsSelection)
          .append("\\tsplits_font_width=").append(labSplitsFontWidth);
        return sb.toString();
    }
"""

ROW_LOOP_ANCHOR = """            heightOffset += mFontLineSpacing;

            if (TerminalRowSkipPolicy.maySkipRow(frame, previousRenderedFrame, skipCleanRows, row)) {
"""

ROW_LOOP_INJECT = """            heightOffset += mFontLineSpacing;
            final long labRowStart = System.nanoTime();

            if (TerminalRowSkipPolicy.maySkipRow(frame, previousRenderedFrame, skipCleanRows, row)) {
"""

SKIP_ANCHOR = """                skippedRows++;
                mRenderSteps.recordSkippedRow();
                continue;
            }
            mRenderSteps.recordVisitedRow();
"""

SKIP_INJECT = """                skippedRows++;
                mRenderSteps.recordSkippedRow();
                labPolicyNanos += System.nanoTime() - labRowStart;
                labRowsSkipped++;
                continue;
            }
            final long labAfterPolicy = System.nanoTime();
            labPolicyNanos += labAfterPolicy - labRowStart;
            labRowsVisited++;
            mRenderSteps.recordVisitedRow();
"""

ROW_FETCH_ANCHOR = """            final char[] line = lineObject.textForRenderer();
            final int charsUsedInLine = lineObject.getSpaceUsed();
"""

ROW_FETCH_INJECT = """            final char[] line = lineObject.textForRenderer();
            final int charsUsedInLine = lineObject.getSpaceUsed();
            final long labAfterSetup = System.nanoTime();
            labRowSetupNanos += labAfterSetup - labAfterPolicy;
"""

CELL_LOOP_ANCHOR = """            for (int column = 0; column < columns; ) {
                mRenderSteps.recordVisitedCell();
"""

CELL_LOOP_INJECT = """            for (int column = 0; column < columns; ) {
                labCells++;
                mRenderSteps.recordVisitedCell();
"""

MEASURE_ANCHOR = """                final float measuredCodePointWidth = (codePoint < asciiMeasures.length) ? asciiMeasures[codePoint] : measureCodePoint(codePoint, line,
                    currentCharIndex, charsForCodePoint);
"""

MEASURE_INJECT = """                final long labMeasureStart = System.nanoTime();
                final float measuredCodePointWidth = (codePoint < asciiMeasures.length) ? asciiMeasures[codePoint] : measureCodePoint(codePoint, line,
                    currentCharIndex, charsForCodePoint);
                labMeasureNanos += System.nanoTime() - labMeasureStart;
                labMeasureLookups++;
                if (codePoint < asciiMeasures.length) labMeasureAscii++;
                else if (codePoint < bmpMeasures.length) {
                    if (bmpMeasures[codePoint] != 0f) labMeasureBmpHits++; else labMeasureBmpMisses++;
                } else labMeasureSupp++;
"""

SELECTION_ANCHOR = """                final boolean insideSelection = column >= selx1 && column <= selx2;
"""

SELECTION_INJECT = """                final boolean insideSelection = column >= selx1 && column <= selx2;
                if (insideSelection) labSelectionCells++;
"""

SPLIT_ANCHOR = """                if (style != lastRunStyle || insideCursor != lastRunInsideCursor || insideSelection != lastRunInsideSelection || fontWidthMismatch || lastRunFontWidthMismatch) {
                    if (column == 0) {
"""

SPLIT_INJECT = """                if (style != lastRunStyle || insideCursor != lastRunInsideCursor || insideSelection != lastRunInsideSelection || fontWidthMismatch || lastRunFontWidthMismatch) {
                    if (style != lastRunStyle) labSplitsStyle++;
                    if (insideCursor != lastRunInsideCursor) labSplitsCursor++;
                    if (insideSelection != lastRunInsideSelection) labSplitsSelection++;
                    if (fontWidthMismatch || lastRunFontWidthMismatch) labSplitsFontWidth++;
                    if (column == 0) {
"""

INNER_DRAW_ANCHOR = """                        drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                            lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                            cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection);
"""

INNER_DRAW_INJECT = """                        final long labDrawStart = System.nanoTime();
                        drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                            lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                            cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection);
                        final long labDrawEnd = System.nanoTime();
                        labDrawCallNanos += labDrawEnd - labDrawStart;
                        labDrawCalls++;
                        labGlyphChars += charsSinceLastRun;
                        labGlyphColumns += columnWidthSinceLastRun;
                        if (lastRunInsideCursor) { labRunsCursor++; labProjectionNanos += labDrawEnd - labDrawStart; }
                        else if (lastRunInsideSelection) { labRunsSelection++; labProjectionNanos += labDrawEnd - labDrawStart; }
"""

FINAL_DRAW_ANCHOR = """            drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
                measuredWidthForRun, cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection);
        }
        lastSkippedRowCount = skippedRows;
"""

FINAL_DRAW_INJECT = """            final long labFinalDrawStart = System.nanoTime();
            drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
                measuredWidthForRun, cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection);
            final long labFinalDrawEnd = System.nanoTime();
            labDrawCallNanos += labFinalDrawEnd - labFinalDrawStart;
            labDrawCalls++;
            labGlyphChars += charsSinceLastRun;
            labGlyphColumns += columnWidthSinceLastRun;
            if (lastRunInsideCursor) { labRunsCursor++; labProjectionNanos += labFinalDrawEnd - labFinalDrawStart; }
            else if (lastRunInsideSelection) { labRunsSelection++; labProjectionNanos += labFinalDrawEnd - labFinalDrawStart; }
            labRowBodyNanos += labFinalDrawEnd - labAfterSetup;
        }
        lastSkippedRowCount = skippedRows;
"""

PAINT_SETUP_ANCHOR = """        long t1 = System.nanoTime();
        mRenderSteps.recordPaintSetupNanos(t1 - t0);
"""

PAINT_SETUP_INJECT = """        long t1 = System.nanoTime();
        mRenderSteps.recordPaintSetupNanos(t1 - t0);
        labPaintNanos += t1 - t0;
"""

RECT_BG_ANCHOR = """        if (backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND]) {
            // Only draw non-default background.
            mTextPaint.setColor(backColor);
            canvas.drawRect(left, y - mFontLineSpacingAndAscent + mFontAscent, right, y, mTextPaint);
            mRenderSteps.recordDrawRectCall();
        }
"""

RECT_BG_INJECT = """        if (backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND]) {
            // Only draw non-default background.
            mTextPaint.setColor(backColor);
            final long labRectBgStart = System.nanoTime();
            canvas.drawRect(left, y - mFontLineSpacingAndAscent + mFontAscent, right, y, mTextPaint);
            labRectBgNanos += System.nanoTime() - labRectBgStart;
            labRectsBg++;
            mRenderSteps.recordDrawRectCall();
        }
"""

RECT_CURSOR_ANCHOR = """            canvas.drawRect(left, y - cursorHeight, right, y, mTextPaint);
            mRenderSteps.recordDrawRectCall();
"""

RECT_CURSOR_INJECT = """            final long labRectCursorStart = System.nanoTime();
            canvas.drawRect(left, y - cursorHeight, right, y, mTextPaint);
            labRectCursorNanos += System.nanoTime() - labRectCursorStart;
            labRectsCursor++;
            mRenderSteps.recordDrawRectCall();
"""

PAINT_FLAGS_ANCHOR = """            mTextPaint.setFakeBoldText(bold);
            mTextPaint.setUnderlineText(underline);
            mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
            mTextPaint.setStrikeThruText(strikeThrough);
            mTextPaint.setColor(foreColor);
"""

PAINT_FLAGS_INJECT = """            final long labPaintFlagsStart = System.nanoTime();
            mTextPaint.setFakeBoldText(bold);
            mTextPaint.setUnderlineText(underline);
            mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
            mTextPaint.setStrikeThruText(strikeThrough);
            mTextPaint.setColor(foreColor);
            labPaintFlagsNanos += System.nanoTime() - labPaintFlagsStart;
"""

GLYPH_ANCHOR = """            canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars, left, y - mFontLineSpacingAndAscent, false, mTextPaint);
"""

GLYPH_INJECT = """            final long labGlyphStart = System.nanoTime();
            canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars, left, y - mFontLineSpacingAndAscent, false, mTextPaint);
            labGlyphNanos += System.nanoTime() - labGlyphStart;
"""

STEPS = [
    ("fields+report", FIELDS_ANCHOR, FIELDS_INJECT),
    ("row-loop-start", ROW_LOOP_ANCHOR, ROW_LOOP_INJECT),
    ("skip-branch", SKIP_ANCHOR, SKIP_INJECT),
    ("row-fetch", ROW_FETCH_ANCHOR, ROW_FETCH_INJECT),
    ("cell-loop", CELL_LOOP_ANCHOR, CELL_LOOP_INJECT),
    ("measure", MEASURE_ANCHOR, MEASURE_INJECT),
    ("selection-cells", SELECTION_ANCHOR, SELECTION_INJECT),
    ("run-splits", SPLIT_ANCHOR, SPLIT_INJECT),
    ("inner-draw", INNER_DRAW_ANCHOR, INNER_DRAW_INJECT),
    ("final-draw", FINAL_DRAW_ANCHOR, FINAL_DRAW_INJECT),
    ("paint-setup", PAINT_SETUP_ANCHOR, PAINT_SETUP_INJECT),
    ("rect-bg", RECT_BG_ANCHOR, RECT_BG_INJECT),
    ("rect-cursor", RECT_CURSOR_ANCHOR, RECT_CURSOR_INJECT),
    ("paint-flags", PAINT_FLAGS_ANCHOR, PAINT_FLAGS_INJECT),
    ("glyph", GLYPH_ANCHOR, GLYPH_INJECT),
]


class InstrumentError(Exception):
    pass


def patch_renderer(text):
    """Return the instrumented source. Raises if any anchor is not unique."""
    applied = []
    for label, old, new in STEPS:
        count = text.count(old)
        if count != 1:
            raise InstrumentError(
                "anchor %r matched %d times (expected exactly 1); refusing to emit a "
                "partially instrumented renderer" % (label, count))
        text = text.replace(old, new)
        applied.append(label)
    if "LAB PHASE INSTRUMENTATION" not in text or "labReport()" not in text:
        raise InstrumentError("instrumentation marker missing after patching")
    return text, applied
