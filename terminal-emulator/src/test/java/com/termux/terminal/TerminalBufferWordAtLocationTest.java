package com.termux.terminal;

/** Regression tests for display-column lookup across wide characters and wrapped rows. */
public class TerminalBufferWordAtLocationTest extends TerminalTestCase {

    public void testWideCharacterColumnTable() {
        withTerminalSized(40, 3).enterString("中中 https://x.test");
        TerminalBuffer screen = mTerminal.getScreen();

        int[] columns = {0, 1, 2, 3, 4, 5, 17, 18, 19, 39};
        String[] expected = {
                "中中", "中中", "中中", "中中", "", "https://x.test", "https://x.test",
                "https://x.test", "", ""
        };
        for (int i = 0; i < columns.length; i++) {
            assertEquals("display column " + columns[i], expected[i], screen.getWordAtLocation(columns[i], 0));
        }
    }

    public void testAsciiWordsSpacesAndRightEdge() {
        withTerminalSized(20, 3).enterString("hello world");
        TerminalBuffer screen = mTerminal.getScreen();

        int[] columns = {0, 4, 5, 6, 10, 11, 19};
        String[] expected = {"hello", "hello", "", "world", "world", "", ""};
        for (int i = 0; i < columns.length; i++) {
            assertEquals("display column " + columns[i], expected[i], screen.getWordAtLocation(columns[i], 0));
        }
    }

    public void testWideCharacterOffsetOnLaterWrappedRow() {
        withTerminalSized(10, 3).enterString("ABCD中EFGHIJKLM N");
        TerminalBuffer screen = mTerminal.getScreen();
        assertTrue("first physical row should wrap", screen.getLineWrap(0));

        assertEquals("ABCD中EFGHIJKLM", screen.getWordAtLocation(0, 1));
        assertEquals("ABCD中EFGHIJKLM", screen.getWordAtLocation(4, 1));
        assertEquals("", screen.getWordAtLocation(5, 1));
        assertEquals("N", screen.getWordAtLocation(6, 1));
        assertEquals("", screen.getWordAtLocation(9, 1));
    }

    public void testWrappedWordContinuesIntoScrollback() {
        withTerminalSized(10, 3).enterString("ABCDEFGHIJKLMNO\r\n\r\n");
        TerminalBuffer screen = mTerminal.getScreen();
        assertTrue("fixture should have a scrollback row", screen.getActiveTranscriptRows() > 0);
        assertTrue("scrollback row should wrap into the visible row", screen.getLineWrap(-1));

        assertEquals("ABCDEFGHIJKLMNO", screen.getWordAtLocation(0, 0));
    }

    public void testWideWrappedWordContinuesIntoScrollback() {
        withTerminalSized(10, 3).enterString("ABCD中EFGHIJKLM\r\n\r\n");
        TerminalBuffer screen = mTerminal.getScreen();
        assertTrue("fixture should have a scrollback row", screen.getActiveTranscriptRows() > 0);
        assertTrue("scrollback row should wrap into the visible row", screen.getLineWrap(-1));

        assertEquals("ABCD中EFGHIJKLM", screen.getWordAtLocation(0, 0));
    }
}
