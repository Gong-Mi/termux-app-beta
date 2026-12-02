package com.termux.terminal;

import junit.framework.TestCase;

import java.nio.charset.StandardCharsets;

/** Verifies that lazy {@code columnStarts} in {@link TerminalRenderRow} matches column boundaries. */
public class TerminalRenderRowLazyColumnStartsTest extends TestCase {

    private static TerminalEmulator newEmulator(int cols, int rows) {
        TerminalOutput output = new TerminalOutput() {
            @Override public void write(byte[] data, int offset, int count) { }
            @Override public void titleChanged(String oldTitle, String newTitle) { }
            @Override public void onCopyTextToClipboard(String text) { }
            @Override public void onPasteTextFromClipboard() { }
            @Override public void onBell() { }
            @Override public void onColorsChanged() { }
        };
        return new TerminalEmulator(output, cols, rows, 8, 16, 10, null);
    }

    public void testFindStartOfColumnForAsciiWideAndCombining() {
        final int cols = 10;
        TerminalEmulator emulator = newEmulator(cols, 2);
        byte[] bytes = "ae\u0301中z".getBytes(StandardCharsets.UTF_8);
        emulator.append(bytes, bytes.length);

        TerminalScreenSnapshot snapshot = TerminalScreenSnapshot.capture(emulator.getScreen(), 0, 1, cols);
        TerminalRenderRow renderRow = snapshot.rowAtExternal(0);
        TerminalRow liveRow = emulator.getScreen().allocateFullLineIfNecessary(0);

        for (int col = 0; col < cols; col++) {
            assertEquals("col=" + col, liveRow.findStartOfColumn(col), renderRow.findStartOfColumn(col));
        }
        assertEquals("ae\u0301中z", snapshot.getSelectedText(0, 0, 4, 0));
    }
}
