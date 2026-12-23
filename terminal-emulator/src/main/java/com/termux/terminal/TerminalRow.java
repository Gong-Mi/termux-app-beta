package com.termux.terminal;

import java.util.Arrays;

/**
 * A row in a terminal, composed of a fixed number of cells.
 * <p>
 * The text in the row is stored in a char[] array, {@link #mText}, for quick access during rendering.
 */
public final class TerminalRow {

    private static final float SPARE_CAPACITY_FACTOR = 1.5f;

    /**
     * Max combining characters that can exist in a column, that are separate from the base character
     * itself. Any additional combining characters will be ignored and not added to the column.
     *
     * There does not seem to be limit in unicode standard for max number of combination characters
     * that can be combined but such characters are primarily under 10.
     *
     * "Section 3.6 Combination" of unicode standard contains combining characters info.
     * - https://www.unicode.org/versions/Unicode15.0.0/ch03.pdf
     * - https://en.wikipedia.org/wiki/Combining_character#Unicode_ranges
     * - https://stackoverflow.com/questions/71237212/what-is-the-maximum-number-of-unicode-combined-characters-that-may-be-needed-to
     *
     * UAX15-D3 Stream-Safe Text Format limits to max 30 combining characters.
     * > The value of 30 is chosen to be significantly beyond what is required for any linguistic or technical usage.
     * > While it would have been feasible to chose a smaller number, this value provides a very wide margin,
     * > yet is well within the buffer size limits of practical implementations.
     * - https://unicode.org/reports/tr15/#Stream_Safe_Text_Format
     * - https://stackoverflow.com/a/11983435/14686958
     *
     * We choose the value 15 because it should be enough for terminal based applications and keep
     * the memory usage low for a terminal row, won't affect performance or cause terminal to
     * lag or hang, and will keep malicious applications from causing harm. The value can be
     * increased if ever needed for legitimate applications.
     */
    private static final int MAX_COMBINING_CHARACTERS_PER_COLUMN = 15;

    /** The number of columns in this terminal row. */
    private final int mColumns;
    /** The text filling this terminal row. */
    public char[] mText;
    /** The number of java chars used in {@link #mText}. */
    private short mSpaceUsed;
    /** If this row has been line wrapped due to text output at the end of line. */
    boolean mLineWrap;
    /** Character index through which a wrapped row contains actual text; -1 means use all current text. */
    private int mLineWrapTextEnd = -1;
    /** The style bits of each cell in the row. See {@link TextStyle}. */
    final long[] mStyle;
    /** If this row might contain chars with width != 1, used for deactivating fast path */
    boolean mHasNonOneWidthOrSurrogateChars;

    /**
     * Shared boundary cache for the column->char-index scans. Each entry is a
     * true column boundary (column, char index of that column's first char)
     * observed by a previous findStartOfColumn() or wideDisplayCharacterStartingAt()
     * scan. Queries warm-start from the largest cached boundary not past the
     * target column, which makes the per-setChar query sequence
     * (c-1, c+1, c, c+2) amortized O(1) for sequential full-line writes.
     * Four slots cover the whole per-cell query window; -1 means invalid
     * (the row mutated in a way that moved chars).
     */
    private int[] mCacheCols = new int[]{-1, -1, -1, -1};
    private int[] mCacheIdxs = new int[]{0, 0, 0, 0};
    private int mCacheRing;

    private void invalidateScanCaches() {
        mCacheCols[0] = -1;
        mCacheCols[1] = -1;
        mCacheCols[2] = -1;
        mCacheCols[3] = -1;
    }

    /** Record a true column boundary, keeping the most recent distinct columns. */
    private void recordBoundary(int column, int charIndex) {
        int[] cols = mCacheCols;
        for (int i = 0; i < 4; i++) {
            if (cols[i] == column) {
                mCacheIdxs[i] = charIndex;
                return;
            }
        }
        cols[mCacheRing] = column;
        mCacheIdxs[mCacheRing] = charIndex;
        mCacheRing = (mCacheRing + 1) & 3;
    }

    /** Largest cached boundary column at or before {@code target}, or -1. */
    private int bestCachedColumnFor(int target) {
        int[] cols = mCacheCols;
        int best = -1;
        if (cols[0] != -1 && cols[0] <= target && cols[0] > best) best = cols[0];
        if (cols[1] != -1 && cols[1] <= target && cols[1] > best) best = cols[1];
        if (cols[2] != -1 && cols[2] <= target && cols[2] > best) best = cols[2];
        if (cols[3] != -1 && cols[3] <= target && cols[3] > best) best = cols[3];
        return best;
    }

    private int cachedIndexFor(int column) {
        int[] cols = mCacheCols;
        if (cols[0] == column) return mCacheIdxs[0];
        if (cols[1] == column) return mCacheIdxs[1];
        if (cols[2] == column) return mCacheIdxs[2];
        return mCacheIdxs[3];
    }

    /** Construct a blank row (containing only whitespace, ' ') with a specified style. */
    public TerminalRow(int columns, long style) {
        mColumns = columns;
        mText = new char[(int) (SPARE_CAPACITY_FACTOR * columns)];
        mStyle = new long[columns];
        clear(style);
    }

    /** NOTE: The sourceX2 is exclusive. */
    public void copyInterval(TerminalRow line, int sourceX1, int sourceX2, int destinationX) {
        invalidateScanCaches();
        mHasNonOneWidthOrSurrogateChars |= line.mHasNonOneWidthOrSurrogateChars;
        final int x1 = line.findStartOfColumn(sourceX1);
        final int x2 = line.findStartOfColumn(sourceX2);
        boolean startingFromSecondHalfOfWideChar = (sourceX1 > 0 && line.wideDisplayCharacterStartingAt(sourceX1 - 1));
        final char[] sourceChars = (this == line) ? Arrays.copyOf(line.mText, line.mText.length) : line.mText;
        // Snapshot the source styles too: for a same-row overlapping copy, reading
        // line.getStyle() live would observe columns this loop has already
        // overwritten, smearing the first source style across the destination
        // (visible via ICH/DECIC in a real terminal).
        final long[] sourceStyles = (this == line) ? line.mStyle.clone() : line.mStyle;
        int latestNonCombiningWidth = 0;
        for (int i = x1; i < x2; i++) {
            char sourceChar = sourceChars[i];
            int codePoint = Character.isHighSurrogate(sourceChar) ? Character.toCodePoint(sourceChar, sourceChars[++i]) : sourceChar;
            if (startingFromSecondHalfOfWideChar) {
                // Just treat copying second half of wide char as copying whitespace.
                codePoint = ' ';
                startingFromSecondHalfOfWideChar = false;
            }
            int w = WcWidth.width(codePoint);
            if (w > 0) {
                destinationX += latestNonCombiningWidth;
                sourceX1 += latestNonCombiningWidth;
                latestNonCombiningWidth = w;
            }
            setChar(destinationX, codePoint, sourceStyles[sourceX1]);
        }
    }

    public int getSpaceUsed() {
        return mSpaceUsed;
    }

    int getLineWrapTextEnd() {
        return mLineWrapTextEnd < 0 ? getSpaceUsed() : Math.min(mLineWrapTextEnd, getSpaceUsed());
    }

    void setLineWrapTextEnd(int charIndex) {
        mLineWrapTextEnd = Math.max(0, Math.min(getSpaceUsed(), charIndex));
    }

    void setLineWrapTextEndColumn(int column) {
        if (column < 0 || column > mColumns) throw new IllegalArgumentException("column=" + column);
        setLineWrapTextEnd(findStartOfColumn(column));
    }

    /** Note that the column may end of second half of wide character. */
    public int findStartOfColumn(int column) {
        if (column == mColumns) return getSpaceUsed();

        // Warm start from the largest cached true boundary at or before the
        // target column; fall back to scanning from column 0. A boundary whose
        // char index sits at the end of the used text cannot be rescanned
        // (no char to read), so it warms nothing.
        int currentColumn = 0;
        int currentCharIndex = 0;
        int best = bestCachedColumnFor(column);
        if (best >= 0) {
            int bestIndex = cachedIndexFor(best);
            if (bestIndex < mSpaceUsed) {
                currentColumn = best;
                currentCharIndex = bestIndex;
            }
        }
        int lastBoundaryColumn = currentColumn;
        int lastBoundaryIndex = currentCharIndex;
        while (true) { // 0<2 1 < 2
            int newCharIndex = currentCharIndex;
            char c = mText[newCharIndex++]; // cci=1, cci=2
            boolean isHigh = Character.isHighSurrogate(c);
            int codePoint = isHigh ? Character.toCodePoint(c, mText[newCharIndex++]) : c;
            int wcwidth = WcWidth.width(codePoint); // 1, 2
            if (wcwidth > 0) {
                currentColumn += wcwidth;
                if (currentColumn == column) {
                    while (newCharIndex < mSpaceUsed) {
                        // Skip combining chars.
                        if (Character.isHighSurrogate(mText[newCharIndex])) {
                            if (WcWidth.width(Character.toCodePoint(mText[newCharIndex], mText[newCharIndex + 1])) <= 0) {
                                newCharIndex += 2;
                            } else {
                                break;
                            }
                        } else if (WcWidth.width(mText[newCharIndex]) <= 0) {
                            newCharIndex++;
                        } else {
                            break;
                        }
                    }
                    recordBoundary(currentColumn, newCharIndex);
                    return newCharIndex;
                } else if (currentColumn > column) {
                    // Wide column going past end. Cache the last true boundary
                    // (guaranteed <= column) so the next scan warm-starts there.
                    recordBoundary(lastBoundaryColumn, lastBoundaryIndex);
                    return currentCharIndex;
                }
                lastBoundaryColumn = currentColumn;
                lastBoundaryIndex = newCharIndex;
            }
            currentCharIndex = newCharIndex;
        }
    }

    boolean wideDisplayCharacterStartingAt(int column) {
        int currentColumn = 0;
        int currentCharIndex = 0;
        int best = bestCachedColumnFor(column);
        if (best >= 0) {
            int bestIndex = cachedIndexFor(best);
            if (bestIndex < mSpaceUsed) {
                currentColumn = best;
                currentCharIndex = bestIndex;
            }
        }
        int lastBoundaryColumn = currentColumn;
        int lastBoundaryIndex = currentCharIndex;
        for (; currentCharIndex < mSpaceUsed; ) {
            char c = mText[currentCharIndex++];
            boolean isHigh = Character.isHighSurrogate(c);
            int codePoint = isHigh ? Character.toCodePoint(c, mText[currentCharIndex++]) : c;
            int wcwidth = WcWidth.width(codePoint);
            if (wcwidth > 0) {
                if (currentColumn == column && wcwidth == 2) {
                    recordBoundary(currentColumn, currentCharIndex - (isHigh ? 2 : 1));
                    return true;
                }
                currentColumn += wcwidth;
                if (currentColumn > column) {
                    recordBoundary(lastBoundaryColumn, lastBoundaryIndex);
                    return false;
                }
                lastBoundaryColumn = currentColumn;
                lastBoundaryIndex = currentCharIndex;
            }
        }
        return false;
    }

    public void clear(long style) {
        Arrays.fill(mText, ' ');
        Arrays.fill(mStyle, style);
        mSpaceUsed = (short) mColumns;
        mHasNonOneWidthOrSurrogateChars = false;
        mLineWrap = false;
        mLineWrapTextEnd = -1;
        invalidateScanCaches();
    }

    // https://github.com/steven676/Android-Terminal-Emulator/commit/9a47042620bec87617f0b4f5d50568535668fe26
    public void setChar(int columnToSet, int codePoint, long style) {
        if (columnToSet  < 0 || columnToSet >= mStyle.length)
            throw new IllegalArgumentException("TerminalRow.setChar(): columnToSet=" + columnToSet + ", codePoint=" + codePoint + ", style=" + style);
        if (mLineWrap) mLineWrapTextEnd = -1;

        mStyle[columnToSet] = style;

        final int newCodePointDisplayWidth = WcWidth.width(codePoint);

        // Fast path when we don't have any chars with width != 1
        if (!mHasNonOneWidthOrSurrogateChars) {
            if (codePoint >= Character.MIN_SUPPLEMENTARY_CODE_POINT || newCodePointDisplayWidth != 1) {
                mHasNonOneWidthOrSurrogateChars = true;
            } else {
                boolean oldWasHighSurrogate = Character.isHighSurrogate(mText[columnToSet]);
                mText[columnToSet] = (char) codePoint;
                // A surrogate in or written to a column changes how the scan
                // consumes chars (high surrogates pair with the next char), so
                // cached column->char-index boundaries for later columns go stale.
                if (oldWasHighSurrogate
                        || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
                    invalidateScanCaches();
                }
                return;
            }
        }

        final boolean newIsCombining = newCodePointDisplayWidth <= 0;

        boolean wasExtraColForWideChar = (columnToSet > 0) && wideDisplayCharacterStartingAt(columnToSet - 1);

        if (newIsCombining) {
            // When standing at second half of wide character and inserting combining:
            if (wasExtraColForWideChar) columnToSet--;
        } else {
            // Check if we are overwriting the second half of a wide character starting at the previous column:
            if (wasExtraColForWideChar) setChar(columnToSet - 1, ' ', style);
            // Check if we are overwriting the first half of a wide character starting at the next column:
            boolean overwritingWideCharInNextColumn = newCodePointDisplayWidth == 2 && wideDisplayCharacterStartingAt(columnToSet + 1);
            if (overwritingWideCharInNextColumn) setChar(columnToSet + 1, ' ', style);
        }

        char[] text = mText;
        final int oldStartOfColumnIndex = findStartOfColumn(columnToSet);
        final int oldCodePointDisplayWidth = WcWidth.width(text, oldStartOfColumnIndex);

        // Get the number of elements in the mText array this column uses now
        int oldCharactersUsedForColumn;
        if (columnToSet + oldCodePointDisplayWidth < mColumns) {
            int oldEndOfColumnIndex = findStartOfColumn(columnToSet + oldCodePointDisplayWidth);
            oldCharactersUsedForColumn = oldEndOfColumnIndex - oldStartOfColumnIndex;
        } else {
            // Last character.
            oldCharactersUsedForColumn = mSpaceUsed - oldStartOfColumnIndex;
        }

        // If MAX_COMBINING_CHARACTERS_PER_COLUMN already exist in column, then ignore adding additional combining characters.
        if (newIsCombining) {
            int combiningCharsCount = WcWidth.zeroWidthCharsCount(mText, oldStartOfColumnIndex, oldStartOfColumnIndex + oldCharactersUsedForColumn);
            if (combiningCharsCount >= MAX_COMBINING_CHARACTERS_PER_COLUMN)
                return;
        }

        // Find how many chars this column will need
        int newCharactersUsedForColumn = Character.charCount(codePoint);
        if (newIsCombining) {
            // Combining characters are added to the contents of the column instead of overwriting them, so that they
            // modify the existing contents.
            // FIXME: Unassigned characters also get width=0.
            newCharactersUsedForColumn += oldCharactersUsedForColumn;
        }

        int oldNextColumnIndex = oldStartOfColumnIndex + oldCharactersUsedForColumn;
        int newNextColumnIndex = oldStartOfColumnIndex + newCharactersUsedForColumn;

        final int javaCharDifference = newCharactersUsedForColumn - oldCharactersUsedForColumn;
        if (javaCharDifference > 0) {
            // Shift the rest of the line right.
            int oldCharactersAfterColumn = mSpaceUsed - oldNextColumnIndex;
            if (mSpaceUsed + javaCharDifference > text.length) {
                // We need to grow the array. Grow by at least the shift demand
                // so a thin row (e.g. a single column whose column content is
                // 1 + 2 = 3 UTF-16 units) cannot stay smaller than the new
                // total, which used to overflow the tail copy below.
                int growTo = text.length + mColumns;
                int required = mSpaceUsed + javaCharDifference;
                char[] newText = new char[Math.max(growTo, required)];
                System.arraycopy(text, 0, newText, 0, oldNextColumnIndex);
                System.arraycopy(text, oldNextColumnIndex, newText, newNextColumnIndex, oldCharactersAfterColumn);
                mText = text = newText;
            } else {
                System.arraycopy(text, oldNextColumnIndex, text, newNextColumnIndex, oldCharactersAfterColumn);
            }
        } else if (javaCharDifference < 0) {
            // Shift the rest of the line left.
            System.arraycopy(text, oldNextColumnIndex, text, newNextColumnIndex, mSpaceUsed - oldNextColumnIndex);
        }
        mSpaceUsed += javaCharDifference;

        // Store char. A combining character is stored at the end of the existing contents so that it modifies them.
        final int storeIndex = oldStartOfColumnIndex + (newIsCombining ? oldCharactersUsedForColumn : 0);
        final boolean oldWasHighSurrogate = Character.isHighSurrogate(text[oldStartOfColumnIndex]);
        //noinspection ResultOfMethodCallIgnored - since we already now how many java chars is used.
        if (newCharactersUsedForColumn == 1) {
            // BMP code point (includes combining): single-char write, no
            // Character.toChars() dispatch overhead.
            text[storeIndex] = (char) codePoint;
        } else {
            Character.toChars(codePoint, text, storeIndex);
        }

        if (oldCodePointDisplayWidth == 2 && newCodePointDisplayWidth == 1) {
            // Replace second half of wide char with a space. Which mean that we actually add a ' ' java character.
            if (mSpaceUsed + 1 > text.length) {
                char[] newText = new char[text.length + mColumns];
                System.arraycopy(text, 0, newText, 0, newNextColumnIndex);
                System.arraycopy(text, newNextColumnIndex, newText, newNextColumnIndex + 1, mSpaceUsed - newNextColumnIndex);
                mText = text = newText;
            } else {
                System.arraycopy(text, newNextColumnIndex, text, newNextColumnIndex + 1, mSpaceUsed - newNextColumnIndex);
            }
            text[newNextColumnIndex] = ' ';

            ++mSpaceUsed;
        } else if (oldCodePointDisplayWidth == 1 && newCodePointDisplayWidth == 2) {
            if (columnToSet == mColumns - 1) {
                throw new IllegalArgumentException("Cannot put wide character in last column");
            } else if (columnToSet == mColumns - 2) {
                // Truncate the line to the second part of this wide char:
                mSpaceUsed = (short) newNextColumnIndex;
            } else {
                // Overwrite the contents of the next column, which mean we actually remove java characters. Due to the
                // check at the beginning of this method we know that we are not overwriting a wide char.
                int newNextNextColumnIndex = newNextColumnIndex + (Character.isHighSurrogate(mText[newNextColumnIndex]) ? 2 : 1);
                int nextLen = newNextNextColumnIndex - newNextColumnIndex;

                // Shift the array leftwards.
                System.arraycopy(text, newNextNextColumnIndex, text, newNextColumnIndex, mSpaceUsed - newNextNextColumnIndex);
                mSpaceUsed -= nextLen;
            }
        }

        // Any width change shifts the char array and therefore invalidates the
        // scan caches (a combining add is also a width change: 0 != base width).
        // Same-width replacement (e.g. a CJK char over another CJK char) does not
        // move any chars, so the caches survive and the next setChar warm-starts.
        // A surrogate write also invalidates: the scan pairs a high surrogate
        // with the next char, so the column->char-index mapping changes even
        // when the display width does not.
        if (javaCharDifference != 0 || oldCodePointDisplayWidth != newCodePointDisplayWidth
                || oldWasHighSurrogate
                || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
            invalidateScanCaches();
        }
    }

    boolean isBlank() {
        for (int charIndex = 0, charLen = getSpaceUsed(); charIndex < charLen; charIndex++)
            if (mText[charIndex] != ' ') return false;
        return true;
    }

    public final long getStyle(int column) {
        return mStyle[column];
    }

}
