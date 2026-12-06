package com.termux.terminal;

/** Regression: copyInterval must snapshot source styles like it snapshots text.
 *  Same-row overlapping copies previously read styles live from the row being
 *  overwritten, smearing the first source style across the destination
 *  (observable via ICH/DECIC in a real terminal). */
public class RowCopyIntervalStyleTest extends TerminalTestCase {

    public void testSameRowOverlapCopyPropagatesSourceStyles() {
        TerminalRow row = new TerminalRow(3, 0L);
        row.setChar(0, 'A', 0x10L);
        row.setChar(1, 'B', 0x20L);
        row.setChar(2, 'C', 0x30L);
        row.copyInterval(row, 0, 2, 1);
        assertEquals("text: AAB expected", "AAB", new String(row.mText, 0, 3));
        assertEquals("style col0 preserved", 0x10L, row.getStyle(0));
        assertEquals("style col1 must be snapshot of source col0", 0x10L, row.getStyle(1));
        assertEquals("style col2 must be snapshot of source col1", 0x20L, row.getStyle(2));
    }

    public void testDistinctRowCopyPropagatesStyles() {
        TerminalRow src = new TerminalRow(3, 0L);
        src.setChar(0, 'A', 0x10L);
        src.setChar(1, 'B', 0x20L);
        src.setChar(2, 'C', 0x30L);
        TerminalRow dst = new TerminalRow(3, 0L);
        dst.copyInterval(src, 0, 3, 0);
        assertEquals(0x10L, dst.getStyle(0));
        assertEquals(0x20L, dst.getStyle(1));
        assertEquals(0x30L, dst.getStyle(2));
    }

    public void testIchDoesNotSmearStyles() {
        withTerminalSized(10, 2).enterString("\033[31mA\033[32mB\033[33mC\033[34mD\033[35mE\033[0m");
        enterString("\033[1;2H\033[2@"); // insert 2 chars at col 1: A _ _ B C D E
        long[] expectedFg = {0x100L, 0x10000L, 0x10000L, 0x200L, 0x300L, 0x400L, 0x500L};
        for (int c = 0; c < expectedFg.length; c++) {
            long fg = (getStyleAt(0, c) >> 32) & 0xFFFFFFFFL;
            assertEquals("col " + c + " fg", expectedFg[c], fg);
        }
        assertEquals("A  BCDE", mTerminal.getScreen().getSelectedText(0, 0, 6, 0).trim());
    }
}
