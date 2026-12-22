package com.termux.terminal;

import junit.framework.TestCase;

public class TerminalRowClearWrapTest extends TestCase {
    public void testClearResetsLineWrapBeforeRowReuse() {
        TerminalRow row = new TerminalRow(4, 0);
        row.mLineWrap = true;
        row.clear(0);
        assertFalse("clear() must reset the soft-wrap marker when a TerminalRow is recycled", row.mLineWrap);
    }
}
