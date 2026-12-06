package com.termux.terminal;

/** Regression: a single-column row must be able to hold a supplementary-plane
 *  zero-width code point (e.g. U+1D167). The old growth step
 *  (text.length + mColumns) left a 1-column row with capacity 2 while the
 *  column needs 3 UTF-16 units, so the arraycopy in the shift-right path
 *  threw ArrayIndexOutOfBoundsException. */
public class RowSupplementaryCombiningTest extends TerminalTestCase {

    public void testSingleColumnSupplementaryCombiningChar() {
        TerminalRow row = new TerminalRow(1, 0L);
        try {
            row.setChar(0, 0x1D167, 0L); // musical symbol combining stem, zero width, 2 UTF-16 units
        } catch (ArrayIndexOutOfBoundsException e) {
            fail("single-column row cannot hold supplementary combining char: " + e);
        }
        // The combining char modifies the column contents: text length grows
        // from 1 (space) to 3 (space + surrogate pair).
        assertEquals(3, row.getSpaceUsed());
        assertEquals(' ', row.mText[0]);
    }

    public void testSingleColumnBmpCombiningStillWorks() {
        TerminalRow row = new TerminalRow(1, 0L);
        row.setChar(0, 0x0308, 0L); // BMP combining diaeresis
        assertEquals(2, row.getSpaceUsed());
    }
}
