package com.termux.terminal;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

/**
 * JVM mirror of the accepted ART snapshot-cache contract table (80 x 24).
 * This does not cover alternate screen, partial scroll regions, cursor and
 * selection state, column-count changes, or history expansion.
 */
@RunWith(Parameterized.class)
public class TerminalScreenSnapshotReuseContractTest {

    private static final int COLUMNS = 80;
    private static final int ROWS = 24;
    private static final int TOTAL_ROWS = 64;
    private static final long STYLE = TextStyle.NORMAL;

    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> scenarios() {
        return Arrays.asList(new Object[][] {
            {"first capture", 0, 24},
            {"idle/nochange", 24, 0},
            {"sparse single-row change", 23, 1},
            {"full-fill", 0, 24},
            {"scroll ring mapping change", 0, 24},
            {"viewport pan up", 23, 1},
            {"viewport pan back", 23, 1},
            {"blockCopy three rows", 21, 3},
            {"resize fully dirty", 0, 24}
        });
    }

    private final String scenarioName;
    private final int expectedReusedRows;
    private final int expectedNewRows;

    public TerminalScreenSnapshotReuseContractTest(String scenarioName, int expectedReusedRows,
                                                    int expectedNewRows) {
        this.scenarioName = scenarioName;
        this.expectedReusedRows = expectedReusedRows;
        this.expectedNewRows = expectedNewRows;
    }

    @Test
    public void snapshotRowsMatchReuseCountsFreshCopiesAndRemainImmutable() {
        List<Capture> captures = exerciseAcceptedScenarios();
        Capture selected = null;
        for (Capture capture : captures) {
            if (scenarioName.equals(capture.name)) {
                selected = capture;
                break;
            }
        }
        assertTrue("scenario was captured: " + scenarioName, selected != null);
        assertEquals(scenarioName + " reused rows", expectedReusedRows, selected.reusedRows);
        assertEquals(scenarioName + " newly copied rows", expectedNewRows, selected.newRows);

        // A later live-buffer mutation must not alter any captured snapshot row.
        TerminalBuffer buffer = captures.get(captures.size() - 1).buffer;
        buffer.setChar(0, 0, 'Z', STYLE);
        for (Capture capture : captures) {
            assertSnapshotUnchanged(capture);
        }
    }

    private static List<Capture> exerciseAcceptedScenarios() {
        TerminalBuffer buffer = new TerminalBuffer(COLUMNS, TOTAL_ROWS, ROWS);
        fill(buffer);
        List<Capture> captures = new ArrayList<Capture>();

        Capture previous = capture(buffer, 0, ROWS, null, "first capture");
        captures.add(previous);

        previous = capture(buffer, 0, ROWS, previous, "idle/nochange");
        captures.add(previous);

        buffer.setChar(10, 5, 'X', STYLE);
        previous = capture(buffer, 0, ROWS, previous, "sparse single-row change");
        captures.add(previous);

        for (int row = 0; row < ROWS; row++) {
            for (int column = 0; column < COLUMNS; column++) {
                buffer.setChar(column, row, (char) ('A' + ((row * 13 + column) % 26)), STYLE);
            }
        }
        previous = capture(buffer, 0, ROWS, previous, "full-fill");
        captures.add(previous);

        buffer.scrollDownOneLine(0, ROWS, STYLE);
        previous = capture(buffer, 0, ROWS, previous, "scroll ring mapping change");
        captures.add(previous);

        previous = capture(buffer, -1, ROWS - 1, previous, "viewport pan up");
        captures.add(previous);

        previous = capture(buffer, 0, ROWS, previous, "viewport pan back");
        captures.add(previous);

        buffer.blockCopy(4, 5, 10, 3, 40, 5);
        previous = capture(buffer, 0, ROWS, previous, "blockCopy three rows");
        captures.add(previous);

        buffer.resize(COLUMNS, ROWS, TOTAL_ROWS, new int[] {0, 0}, STYLE, false);
        previous = capture(buffer, 0, ROWS, previous, "resize fully dirty");
        captures.add(previous);

        return captures;
    }

    private static Capture capture(TerminalBuffer buffer, int firstExternalRow, int endExternalRow,
                                   Capture previous, String name) {
        int dirtyMutationCount = buffer.getDirtyMutationCount();
        long[] dirtyRowBits = dirtyMutationCount == 0 ? null : buffer.getAndClearDirtyRowBits();
        TerminalScreenSnapshot previousSnapshot = previous == null ? null : previous.snapshot;
        TerminalScreenSnapshot snapshot = TerminalScreenSnapshot.capture(buffer, firstExternalRow,
            endExternalRow, COLUMNS, previousSnapshot, dirtyRowBits);
        TerminalScreenSnapshot freshCopy = TerminalScreenSnapshot.capture(buffer, firstExternalRow,
            endExternalRow, COLUMNS);

        assertSnapshotsEqual(name + " vs fresh-copy", snapshot, freshCopy);

        int reusedRows = 0;
        if (previousSnapshot != null) {
            for (int externalRow = firstExternalRow; externalRow < endExternalRow; externalRow++) {
                TerminalRenderRow row = snapshot.rowAtExternal(externalRow);
                if (externalRow >= previousSnapshot.firstExternalRow()
                    && externalRow < previousSnapshot.endExternalRow()
                    && row == previousSnapshot.rowAtExternal(externalRow)) {
                    reusedRows++;
                }
            }
        }
        int newRows = endExternalRow - firstExternalRow - reusedRows;
        return new Capture(buffer, name, snapshot, reusedRows, newRows, freeze(snapshot));
    }

    private static void assertSnapshotsEqual(String message, TerminalScreenSnapshot actual,
                                             TerminalScreenSnapshot expected) {
        assertEquals(message + " first external row", expected.firstExternalRow(), actual.firstExternalRow());
        assertEquals(message + " end external row", expected.endExternalRow(), actual.endExternalRow());
        assertEquals(message + " columns", expected.columns(), actual.columns());
        for (int externalRow = actual.firstExternalRow(); externalRow < actual.endExternalRow(); externalRow++) {
            TerminalRenderRow actualRow = actual.rowAtExternal(externalRow);
            TerminalRenderRow expectedRow = expected.rowAtExternal(externalRow);
            String rowMessage = message + " external row " + externalRow;
            assertEquals(rowMessage + " used text length", expectedRow.getSpaceUsed(), actualRow.getSpaceUsed());
            assertArrayEquals(rowMessage + " text", expectedRow.textForRenderer(), actualRow.textForRenderer());
            assertEquals(rowMessage + " wrapped", expectedRow.isLineWrapped(), actualRow.isLineWrapped());
            for (int column = 0; column < actual.columns(); column++) {
                assertEquals(rowMessage + " style column " + column,
                    expectedRow.getStyle(column), actualRow.getStyle(column));
            }
            for (int column = 0; column <= actual.columns(); column++) {
                assertEquals(rowMessage + " column start " + column,
                    expectedRow.findStartOfColumn(column), actualRow.findStartOfColumn(column));
            }
        }
    }

    private static List<RowContents> freeze(TerminalScreenSnapshot snapshot) {
        List<RowContents> rows = new ArrayList<RowContents>();
        for (int externalRow = snapshot.firstExternalRow(); externalRow < snapshot.endExternalRow(); externalRow++) {
            TerminalRenderRow row = snapshot.rowAtExternal(externalRow);
            long[] styles = new long[snapshot.columns()];
            int[] columnStarts = new int[snapshot.columns() + 1];
            for (int column = 0; column < snapshot.columns(); column++) {
                styles[column] = row.getStyle(column);
            }
            for (int column = 0; column <= snapshot.columns(); column++) {
                columnStarts[column] = row.findStartOfColumn(column);
            }
            rows.add(new RowContents(externalRow, row.getSpaceUsed(), row.textForRenderer().clone(), styles,
                columnStarts, row.isLineWrapped()));
        }
        return rows;
    }

    private static void assertSnapshotUnchanged(Capture capture) {
        TerminalScreenSnapshot snapshot = capture.snapshot;
        assertEquals(capture.name + " first external row", capture.frozenRows.get(0).externalRow,
            snapshot.firstExternalRow());
        assertEquals(capture.name + " row count", capture.frozenRows.size(),
            snapshot.endExternalRow() - snapshot.firstExternalRow());
        for (RowContents frozen : capture.frozenRows) {
            TerminalRenderRow row = snapshot.rowAtExternal(frozen.externalRow);
            String message = capture.name + " old snapshot row " + frozen.externalRow;
            assertEquals(message + " used text length", frozen.spaceUsed, row.getSpaceUsed());
            assertArrayEquals(message + " text", frozen.text, row.textForRenderer());
            assertEquals(message + " wrapped", frozen.wrapped, row.isLineWrapped());
            for (int column = 0; column < frozen.styles.length; column++) {
                assertEquals(message + " style column " + column, frozen.styles[column], row.getStyle(column));
            }
            for (int column = 0; column < frozen.columnStarts.length; column++) {
                assertEquals(message + " column start " + column,
                    frozen.columnStarts[column], row.findStartOfColumn(column));
            }
        }
    }

    private static void fill(TerminalBuffer buffer) {
        for (int row = 0; row < ROWS; row++) {
            for (int column = 0; column < COLUMNS; column++) {
                buffer.setChar(column, row, '!' + ((row * 7 + column) % 90), STYLE);
            }
        }
        for (int i = 0; i < 8 && i * 2 + 1 < COLUMNS; i++) {
            buffer.setChar(i * 2, 3, 0x4E00 + i, STYLE);
        }
    }

    private static final class Capture {
        final TerminalBuffer buffer;
        final String name;
        final TerminalScreenSnapshot snapshot;
        final int reusedRows;
        final int newRows;
        final List<RowContents> frozenRows;

        Capture(TerminalBuffer buffer, String name, TerminalScreenSnapshot snapshot, int reusedRows, int newRows,
                List<RowContents> frozenRows) {
            this.buffer = buffer;
            this.name = name;
            this.snapshot = snapshot;
            this.reusedRows = reusedRows;
            this.newRows = newRows;
            this.frozenRows = frozenRows;
        }
    }

    private static final class RowContents {
        final int externalRow;
        final int spaceUsed;
        final char[] text;
        final long[] styles;
        final int[] columnStarts;
        final boolean wrapped;

        RowContents(int externalRow, int spaceUsed, char[] text, long[] styles, int[] columnStarts,
                    boolean wrapped) {
            this.externalRow = externalRow;
            this.spaceUsed = spaceUsed;
            this.text = text;
            this.styles = styles;
            this.columnStarts = columnStarts;
            this.wrapped = wrapped;
        }
    }
}
