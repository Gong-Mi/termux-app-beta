package com.termux.terminal;

import java.nio.charset.StandardCharsets;

/** Regression coverage for wide-character reflow, styled trailing cells, and UTF-8 bounds. */
public class ReflowUnicodeRegressionTest extends TerminalTestCase {

    public void testNarrowReflowDoesNotTurnUnusedWideCharacterColumnIntoSpace() {
        String logicalText = "A\u0301\u4e2d\u0301\ud83d\ude00B";

        withTerminalSized(10, 6).enterString(logicalText);
        assertEquals(logicalText, mTerminal.getScreen().getTranscriptText());
        resize(4, 6);
        assertEquals(logicalText, mTerminal.getScreen().getTranscriptText());

        TerminalScreenSnapshot snapshot = TerminalScreenSnapshot.capture(
            mTerminal.getScreen(), 0, 2, mTerminal.getScreen().mColumns);
        assertEquals(logicalText, snapshot.getSelectedText(0, 0, 3, 1, true, false));

        // At five columns, the wide character exactly fills the row; reflow must stay unchanged.
        withTerminalSized(10, 6).enterString(logicalText);
        resize(5, 6);
        assertEquals(logicalText, mTerminal.getScreen().getTranscriptText());

        // Explicit spaces before a wide character are real input and must survive the wrap.
        String withTrailingSpacesBeforeWide = "A  \u4e2dB";
        withTerminalSized(10, 6).enterString(withTrailingSpacesBeforeWide);
        resize(4, 6);
        assertEquals(withTrailingSpacesBeforeWide, mTerminal.getScreen().getTranscriptText());
    }

    public void testHorizontalReflowPreservesStyledTrailingSpaces() {
        withTerminalSized(12, 6).enterString("A\u001b[48;5;196m  \u001b[0m\r\nB");
        TerminalBuffer before = mTerminal.getScreen();
        assertEquals(196, TextStyle.decodeBackColor(before.getStyleAt(0, 1)));
        assertEquals(196, TextStyle.decodeBackColor(before.getStyleAt(0, 2)));

        resize(11, 6);

        TerminalBuffer after = mTerminal.getScreen();
        assertEquals(196, TextStyle.decodeBackColor(after.getStyleAt(0, 1)));
        assertEquals(196, TextStyle.decodeBackColor(after.getStyleAt(0, 2)));

        // A combining character shifts UTF-16 indices without advancing the display column.
        withTerminalSized(12, 6).enterString("A\u0301\u001b[48;5;196m  \u001b[0m\r\nB");
        resize(11, 6);
        after = mTerminal.getScreen();
        assertEquals(196, TextStyle.decodeBackColor(after.getStyleAt(0, 1)));
        assertEquals(196, TextStyle.decodeBackColor(after.getStyleAt(0, 2)));
    }

    public void testThreeByteOverlongUtf8AtU07ffIsReplacedWithoutConsumingFollowingAscii() {
        withTerminalSized(10, 2);
        byte[] input = {(byte) 0xe0, (byte) 0x9f, (byte) 0xbf, 'Z'};
        mTerminal.append(input, input.length);

        assertEquals("\ufffdZ", mTerminal.getScreen().getTranscriptText());
    }
}
