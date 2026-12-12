package com.termux.terminal;

/** Drive real parser operations and compare incremental captures with uncached live rows. */
public class TerminalSnapshotBoundaryTest extends TerminalTestCase {
    private static final String CSI = "\033[";

    private TerminalScreenSnapshot capture(TerminalScreenSnapshot previous) {
        TerminalBuffer b = mTerminal.getScreen();
        long[] bits = b.getDirtyMutationCount() == 0 ? null : b.getAndClearDirtyRowBits();
        TerminalScreenSnapshot actual = TerminalScreenSnapshot.capture(b, 0, b.mScreenRows, b.mColumns, previous, bits);
        TerminalScreenSnapshot fresh = TerminalScreenSnapshot.capture(b, 0, b.mScreenRows, b.mColumns);
        for (int y = 0; y < b.mScreenRows; y++) {
            TerminalRenderRow expected = fresh.rowAtExternal(y), got = actual.rowAtExternal(y);
            assertEquals("text at row " + y, new String(expected.copyText(), 0, expected.getSpaceUsed()),
                new String(got.copyText(), 0, got.getSpaceUsed()));
            assertEquals(expected.isLineWrapped(), got.isLineWrapped());
            for (int x = 0; x < b.mColumns; x++) assertEquals(expected.getStyle(x), got.getStyle(x));
        }
        return actual;
    }

    public void testRestoreMainAfterSeparateAlternatePublish() {
        for (int mode : new int[]{47, 1047, 1049}) {
            withTerminalSized(12, 4).enterString("MAIN");
            TerminalScreenSnapshot main = capture(null);
            enterString(CSI + "?" + mode + "h" + CSI + "HALT");
            TerminalScreenSnapshot alt = capture(main);
            enterString(CSI + "?" + mode + "l");
            assertFalse(mTerminal.isAlternateBufferActive());
            TerminalScreenSnapshot restored = capture(alt);
            assertTrue(restored.getTranscriptText().startsWith("MAIN"));
            assertNotSame(alt.rowAtExternal(0), restored.rowAtExternal(0));
            assertSame("same buffer still reuses", restored.rowAtExternal(0), capture(restored).rowAtExternal(0));
        }
    }

    public void testOverlappingCopyAcrossRingEndInBothDirections() {
        for (String op : new String[]{"L", "M", "T"}) {
            for (int start = 0; start < 6; start++) {
                for (int count = 1; count < 6; count++) {
                    withTerminalSized(8, 6).enterString(CSI + "?1049h");
                    if (start > 0) enterString(CSI + start + "S");
                    assertEquals(start, mTerminal.getScreen().externalToInternalRow(0));
                    enterString("A\r\nB\r\nC\r\nD\r\nE\r\nF" + CSI + "H");
                    TerminalScreenSnapshot before = capture(null);
                    enterString(CSI + count + op);
                    capture(before);
                }
            }
        }
    }

    public void testFullHeightOperationsClearWithNoHistory() {
        for (String op : new String[]{"L", "M", "T"}) {
            for (String prefix : new String[]{"", CSI + "?1049h"}) {
                withTerminalSized(8, 4).enterString(prefix + "old" + CSI + "H");
                assertEquals(0, mTerminal.getScreen().getActiveTranscriptRows());
                enterString(CSI + "4" + op);
                assertEquals("", mTerminal.getScreen().getTranscriptText());
                enterString("next");
                assertEquals("next", mTerminal.getScreen().getTranscriptText());
            }
        }
    }

    public void testEmptyCopyDoesNotTouchJournal() {
        TerminalBuffer b = new TerminalBuffer(8, 4, 4);
        b.getAndClearDirtyRowBits();
        b.blockCopy(0, 0, 8, 0, 0, 4);
        b.blockCopy(0, 4, 8, 0, 0, 0);
        b.blockCopy(0, 0, 0, 4, 0, 0);
        assertEquals(0, b.getDirtyMutationCount());
    }
}
