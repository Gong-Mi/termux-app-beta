package com.termux.view;

import android.graphics.Canvas;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.os.Build;

import androidx.annotation.RequiresApi;

import com.termux.terminal.TerminalRenderRow;
import com.termux.terminal.TextStyle;

import java.util.Arrays;

/**
 * Per-row {@link RenderNode} cache for hardware-accelerated canvases on API 29+.
 *
 * <p>On Android HWUI, {@link android.view.View#invalidate()} re-records the View's
 * DisplayList from scratch, so skipping clean rows directly on the outer canvas is
 * unsafe under {@link android.view.View#LAYER_TYPE_NONE}. Caching one {@link RenderNode}
 * per viewport row keyed by the immutable {@link TerminalRenderRow} identity plus
 * per-row projection state (cursor/selection) lets untouched rows replay via a single
 * {@link Canvas#drawRenderNode(RenderNode)} call without re-measuring or re-shaping text.</p>
 */
@RequiresApi(Build.VERSION_CODES.Q)
final class TerminalRowNodeCache {

    private RenderNode[] mNodes = new RenderNode[0];
    private TerminalRenderRow[] mRows = new TerminalRenderRow[0];
    private int[] mCursorCols = new int[0];
    private int[] mSelX1s = new int[0];
    private int[] mSelX2s = new int[0];

    private int[] mPalette;
    private boolean mReverseVideo;
    private int mColumns;
    private int mCursorStyle;
    private int mCursorColor;
    private int mCanvasWidth;
    private int mRowCount;
    /** External row at cache index 0; shifts let a scrolled viewport reuse row nodes. */
    private int mTopRow = Integer.MIN_VALUE;

    void prepareFrame(TerminalRenderFrame frame, int[] palette, int canvasWidth, int rowCount) {
        final int cursorColor = palette[TextStyle.COLOR_INDEX_CURSOR];
        boolean frameInvalidated = mRowCount != rowCount
            || mCanvasWidth != canvasWidth
            || mColumns != frame.columns
            || mReverseVideo != frame.reverseVideo
            || mCursorStyle != frame.cursorStyle
            || mCursorColor != cursorColor
            || mPalette == null
            || !Arrays.equals(mPalette, palette);

        if (mNodes.length < rowCount) {
            mNodes = Arrays.copyOf(mNodes, rowCount);
            mRows = new TerminalRenderRow[rowCount];
            mCursorCols = new int[rowCount];
            mSelX1s = new int[rowCount];
            mSelX2s = new int[rowCount];
            frameInvalidated = true;
        }

        if (frameInvalidated) {
            if (mRowCount > rowCount) {
                // Shrinking the viewport must not retain rows or RenderNodes from
                // the previous larger frame; otherwise the cache keeps the peak
                // row-object/display-list footprint until the view grows again.
                Arrays.fill(mRows, rowCount, mRows.length, null);
                Arrays.fill(mNodes, rowCount, mNodes.length, null);
                Arrays.fill(mCursorCols, rowCount, mCursorCols.length, 0);
                Arrays.fill(mSelX1s, rowCount, mSelX1s.length, 0);
                Arrays.fill(mSelX2s, rowCount, mSelX2s.length, 0);
            }
            Arrays.fill(mRows, 0, rowCount, null);
            mPalette = Arrays.copyOf(palette, palette.length);
            mReverseVideo = frame.reverseVideo;
            mColumns = frame.columns;
            mCursorStyle = frame.cursorStyle;
            mCursorColor = cursorColor;
            mCanvasWidth = canvasWidth;
            mRowCount = rowCount;
            mTopRow = frame.topRow;
        } else if (frame.topRow != mTopRow) {
            // A viewport scroll moves the same immutable row objects to new indices.
            // Shift the per-index cache instead of invalidating every visible row;
            // tryDrawCachedRow still checks the row identity and cursor/selection
            // projection, so a shifted entry is only reused when it is really the
            // same row at the same projection.
            final int delta = frame.topRow - mTopRow;
            if (Math.abs(delta) >= rowCount) {
                Arrays.fill(mRows, 0, rowCount, null);
            } else {
                shiftRows(delta, rowCount);
                shiftNodes(delta, rowCount);
                shiftInts(mCursorCols, delta, rowCount);
                shiftInts(mSelX1s, delta, rowCount);
                shiftInts(mSelX2s, delta, rowCount);
            }
            mTopRow = frame.topRow;
        }
    }

    private void shiftRows(int delta, int rowCount) {
        if (delta > 0) {
            System.arraycopy(mRows, delta, mRows, 0, rowCount - delta);
            Arrays.fill(mRows, rowCount - delta, rowCount, null);
        } else {
            int shift = -delta;
            System.arraycopy(mRows, 0, mRows, shift, rowCount - shift);
            Arrays.fill(mRows, 0, shift, null);
        }
    }

    private void shiftNodes(int delta, int rowCount) {
        if (delta > 0) {
            System.arraycopy(mNodes, delta, mNodes, 0, rowCount - delta);
            Arrays.fill(mNodes, rowCount - delta, rowCount, null);
        } else {
            int shift = -delta;
            System.arraycopy(mNodes, 0, mNodes, shift, rowCount - shift);
            Arrays.fill(mNodes, 0, shift, null);
        }
    }

    private static void shiftInts(int[] values, int delta, int rowCount) {
        if (delta > 0) {
            System.arraycopy(values, delta, values, 0, rowCount - delta);
            Arrays.fill(values, rowCount - delta, rowCount, 0);
        } else {
            int shift = -delta;
            System.arraycopy(values, 0, values, shift, rowCount - shift);
            Arrays.fill(values, 0, shift, 0);
        }
    }

    boolean tryDrawCachedRow(Canvas canvas, int rowIndex, TerminalRenderRow lineObject,
                             int rowTop, int fontLineSpacing, int cursorX, int selx1, int selx2) {
        RenderNode node = mNodes[rowIndex];
        if (node == null || !node.hasDisplayList()) return false;
        if (mRows[rowIndex] != lineObject) return false;
        if (mCursorCols[rowIndex] != cursorX) return false;
        if (mSelX1s[rowIndex] != selx1 || mSelX2s[rowIndex] != selx2) return false;

        node.setPosition(0, rowTop, mCanvasWidth, rowTop + fontLineSpacing);
        canvas.drawRenderNode(node);
        return true;
    }

    RecordingCanvas beginRowRecording(int rowIndex, int rowTop, int fontLineSpacing) {
        RenderNode node = mNodes[rowIndex];
        if (node == null) {
            node = new RenderNode("TermuxRow");
            node.setClipToBounds(false);
            mNodes[rowIndex] = node;
        }
        node.setPosition(0, rowTop, mCanvasWidth, rowTop + fontLineSpacing);
        return node.beginRecording(mCanvasWidth, fontLineSpacing);
    }

    void endRowRecording(Canvas outerCanvas, int rowIndex, TerminalRenderRow lineObject,
                         int cursorX, int selx1, int selx2) {
        RenderNode node = mNodes[rowIndex];
        node.endRecording();
        mRows[rowIndex] = lineObject;
        mCursorCols[rowIndex] = cursorX;
        mSelX1s[rowIndex] = selx1;
        mSelX2s[rowIndex] = selx2;
        outerCanvas.drawRenderNode(node);
    }

    void abortRowRecording(int rowIndex) {
        RenderNode node = mNodes[rowIndex];
        if (node != null) {
            node.endRecording();
            mRows[rowIndex] = null;
        }
    }
}
