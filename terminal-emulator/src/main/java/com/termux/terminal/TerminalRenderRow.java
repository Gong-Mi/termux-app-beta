package com.termux.terminal;

import java.util.Arrays;

/** Immutable row data owned by a {@link TerminalScreenSnapshot}. */
public final class TerminalRenderRow {
    private final char[] text;
    private final int spaceUsed;
    private final int columns;
    private final long[] styles;
    private final boolean lineWrap;
    private final int lineWrapTextEnd;
    /** Lazily built on first selection query: columnStarts[c] = char index of first char in column c. */
    private volatile int[] columnStarts;

    TerminalRenderRow(TerminalRow source, int columns) {
        this.text = Arrays.copyOf(source.mText, source.mText.length);
        this.spaceUsed = source.getSpaceUsed();
        this.columns = columns;
        this.styles = new long[columns];
        for (int column = 0; column < columns; column++) {
            this.styles[column] = source.getStyle(column);
        }
        this.lineWrap = source.mLineWrap;
        this.lineWrapTextEnd = source.getLineWrapTextEnd();
    }

    private int[] getOrBuildColumnStarts() {
        int[] starts = this.columnStarts;
        if (starts == null) {
            starts = buildColumnStarts(this.columns);
            this.columnStarts = starts;
        }
        return starts;
    }

    private int[] buildColumnStarts(int columns) {
        int[] starts = new int[columns + 1];
        starts[0] = 0;
        int currentColumn = 0;
        int currentCharIndex = 0;
        while (currentCharIndex < spaceUsed && currentColumn < columns) {
            int charStart = currentCharIndex;
            char c = text[currentCharIndex++];
            int codePoint = Character.isHighSurrogate(c)
                ? Character.toCodePoint(c, text[currentCharIndex++])
                : c;
            int width = WcWidth.width(codePoint);
            if (width > 0) {
                if (width == 2 && currentColumn + 1 < columns) {
                    starts[currentColumn + 1] = charStart;
                }
                currentColumn += width;
                if (currentColumn <= columns) {
                    starts[currentColumn] = currentCharIndex;
                }
            } else if (currentColumn <= columns) {
                starts[currentColumn] = currentCharIndex;
            }
        }
        starts[columns] = spaceUsed;
        return starts;
    }

    /** Construct the same blank row that TerminalBuffer allocates for an unmaterialized row. */
    static TerminalRenderRow blank(int columns) {
        TerminalRenderRow row = new TerminalRenderRow(new TerminalRow(columns, 0), columns);
        return row;
    }

    public char[] copyText() {
        return Arrays.copyOf(text, text.length);
    }

    /**
     * Return the immutable snapshot storage for the renderer hot path.
     *
     * The returned array must be treated as read-only. This is safe for renderer use because
     * TerminalRenderRow is immutable after construction and the snapshot is never mutated.
     */
    public char[] textForRenderer() {
        return text;
    }

    public int getSpaceUsed() {
        return spaceUsed;
    }

    public long getStyle(int column) {
        return styles[column];
    }

    public boolean isLineWrapped() {
        return lineWrap;
    }

    /** Character index after the actual text retained before this row's soft wrap. */
    public int getLineWrapTextEnd() {
        return lineWrapTextEnd;
    }

    /**
     * Return the char index of the first character belonging to the given display column.
     * This mirrors {@link com.termux.terminal.TerminalRow#findStartOfColumn(int)} without
     * the mutation caches, since render rows are immutable.
     */
    public int findStartOfColumn(int column) {
        if (column < 0) column = 0;
        int[] starts = getOrBuildColumnStarts();
        if (column >= starts.length) return spaceUsed;
        return starts[column];
    }
}
