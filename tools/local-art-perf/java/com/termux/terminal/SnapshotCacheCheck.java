package com.termux.terminal;

import java.util.ArrayList;
import java.util.List;

/**
 * Layer C: controlled comparison of the two production snapshot strategies on
 * the same buffer state:
 *
 * <ul>
 *   <li>full copy: {@code TerminalScreenSnapshot.capture(buf, first, end, cols)} (previous = null)</li>
 *   <li>row reuse: {@code capture(buf, first, end, cols, previous, dirtyRowBits)} fed by
 *       {@link TerminalBuffer#getDirtyMutationCount()} /
 *       {@link TerminalBuffer#getAndClearDirtyRowBits()} exactly like
 *       {@link TerminalParserWorker#publishFrame()} does</li>
 * </ul>
 *
 * <p>Counts are structural, derived from the actual arrays the production
 * constructor copies: every new row copies {@code source.mText.length} UTF-16
 * chars, {@code columns} style longs and builds a {@code columns+1} int
 * column-start table from {@code source.getSpaceUsed()} chars. Reused rows copy
 * nothing. No heap measurement is claimed.</p>
 *
 * <p>Reused rows are identified by object identity against the previous
 * snapshot ({@code rowAtExternal} returns the same {@link TerminalRenderRow}
 * reference); no synthetic hit counter is added to production code.</p>
 */
final class SnapshotCacheCheck {

    private static final long STYLE = TextStyle.NORMAL;

    static final class Capture {
        String name;
        int firstExternal;
        int endExternal;
        TerminalScreenSnapshot snapshot;
        int reusedRows;
        int newRows;
        long copiedUtf16Chars;
        long scannedCharsForColumnStarts;
        long reuseNanosWall;
        long freshNanosWall;
        boolean contentMatchesFresh;
        boolean expectOk;
        int expectedNewRows;
        String digestAtCapture;
        String digestAtEnd;
    }

    static String runJson(int columns, int rows, int transcriptRows, String label) throws Exception {
        TerminalBuffer buffer = new TerminalBuffer(columns, transcriptRows, rows);
        fill(buffer, columns, rows);

        List<Capture> captures = new ArrayList<Capture>();

        // Baseline: no previous snapshot, so every row is a fresh copy.
        Capture baseline = capture(buffer, 0, rows, columns, null, "baseline-full-copy", rows);
        captures.add(baseline);

        Capture prev = baseline;

        // 1. idle / nochange: no mutation between frames.
        prev = capture(buffer, 0, rows, columns, prev.snapshot, "idle-nochange", 0);
        captures.add(prev);

        // 2. sparse: one row changes (one dirty bit).
        buffer.setChar(5, 10, 'X', STYLE);
        prev = capture(buffer, 0, rows, columns, prev.snapshot, "sparse-single-row", 1);
        captures.add(prev);

        // 3. full-fill: every visible cell rewritten.
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < columns; c++) {
                buffer.setChar(c, r, (char) ('A' + ((r * 13 + c) % 26)), STYLE);
            }
        }
        prev = capture(buffer, 0, rows, columns, prev.snapshot, "full-fill", rows);
        captures.add(prev);

        // 4. scroll: internal ring rotation remaps every external row.
        buffer.scrollDownOneLine(0, rows, STYLE);
        prev = capture(buffer, 0, rows, columns, prev.snapshot, "scroll-rotate", rows);
        captures.add(prev);

        // 5. viewport pan: same buffer rows, shifted external window (row reuse).
        prev = capture(buffer, -1, rows - 1, columns, prev.snapshot, "viewport-pan-up", 1);
        captures.add(prev);
        prev = capture(buffer, 0, rows, columns, prev.snapshot, "viewport-pan-back", 1);
        captures.add(prev);

        // 6. blockCopy: a real TerminalBuffer mutation entry point that dirties only
        //    the destination rows (3 rows here) -> partial reuse.
        buffer.blockCopy(4, 5, 10, 3, 40, 5);
        prev = capture(buffer, 0, rows, columns, prev.snapshot, "block-copy-3-rows", 3);
        captures.add(prev);

        // 7. resize: TerminalBuffer.resize() dirties every row -> full recopy.
        buffer.resize(columns, rows, transcriptRows, new int[]{0, 0}, STYLE, false);
        prev = capture(buffer, 0, rows, columns, prev.snapshot, "resize-full-dirty", rows);
        captures.add(prev);

        // Old snapshots must be unaffected by all later mutations.
        int mismatches = 0;
        for (Capture c : captures) {
            c.digestAtEnd = digest(c.snapshot);
            if (!c.digestAtEnd.equals(c.digestAtCapture)) mismatches++;
        }

        long totalReused = 0, totalNew = 0, totalUtf16 = 0, totalScanned = 0;
        boolean allContentMatch = true, allExpectOk = true;
        for (Capture c : captures) {
            totalReused += c.reusedRows;
            totalNew += c.newRows;
            totalUtf16 += c.copiedUtf16Chars;
            totalScanned += c.scannedCharsForColumnStarts;
            allContentMatch &= c.contentMatchesFresh;
            allExpectOk &= c.expectOk;
        }

        StringBuilder b = new StringBuilder(2048);
        b.append("RESULT_JSON\t{");
        b.append("\"kind\":\"cache_check\",\"label\":\"").append(escape(label)).append("\",");
        b.append("\"columns\":").append(columns).append(',');
        b.append("\"rows\":").append(rows).append(',');
        b.append("\"transcript_rows\":").append(transcriptRows).append(',');
        b.append("\"scenarios\":[");
        for (int i = 0; i < captures.size(); i++) {
            Capture c = captures.get(i);
            if (i > 0) b.append(',');
            b.append('{');
            b.append("\"name\":\"").append(c.name).append("\",");
            b.append("\"first_external\":").append(c.firstExternal).append(',');
            b.append("\"end_external\":").append(c.endExternal).append(',');
            b.append("\"reused_rows\":").append(c.reusedRows).append(',');
            b.append("\"new_rows\":").append(c.newRows).append(',');
            b.append("\"expected_new_rows\":").append(c.expectedNewRows).append(',');
            b.append("\"expect_ok\":").append(c.expectOk).append(',');
            b.append("\"copied_utf16_chars\":").append(c.copiedUtf16Chars).append(',');
            b.append("\"copied_text_bytes\":").append(c.copiedUtf16Chars * 2).append(',');
            b.append("\"copied_style_bytes\":").append((long) c.newRows * columns * 8).append(',');
            b.append("\"copied_column_starts_bytes\":").append((long) c.newRows * (columns + 1) * 4).append(',');
            b.append("\"scanned_chars_for_column_starts\":").append(c.scannedCharsForColumnStarts).append(',');
            b.append("\"reuse_capture_nanos_wall\":").append(c.reuseNanosWall).append(',');
            b.append("\"fresh_copy_nanos_wall\":").append(c.freshNanosWall).append(',');
            b.append("\"content_matches_fresh_copy\":").append(c.contentMatchesFresh).append(',');
            b.append("\"snapshot_stable_after_later_mutations\":").append(c.digestAtEnd.equals(c.digestAtCapture));
            b.append('}');
        }
        b.append("],");
        b.append("\"total_reused_rows\":").append(totalReused).append(',');
        b.append("\"total_new_rows\":").append(totalNew).append(',');
        b.append("\"total_copied_utf16_chars\":").append(totalUtf16).append(',');
        b.append("\"total_copied_bytes\":").append(totalUtf16 * 2 + totalNew * columns * 8 + totalNew * (columns + 1) * 4).append(',');
        b.append("\"all_content_matches_fresh_copy\":").append(allContentMatch).append(',');
        b.append("\"all_expectations_ok\":").append(allExpectOk).append(',');
        b.append("\"immutability_mismatches\":").append(mismatches).append(',');
        b.append("\"count_kind\":\"structural (array copy sizes), not heap measurement\"");
        b.append('}');
        return b.toString();
    }

    private static Capture capture(TerminalBuffer buffer, int firstExternal, int endExternal, int columns,
                                   TerminalScreenSnapshot previous, String name, int expectedNewRows) {
        Capture c = new Capture();
        c.name = name;
        c.firstExternal = firstExternal;
        c.endExternal = endExternal;
        c.expectedNewRows = expectedNewRows;

        // Mirrors TerminalParserWorker.publishFrame(): null bits when nothing was dirtied.
        int dirtyCount = buffer.getDirtyMutationCount();
        long[] dirtyBits = dirtyCount == 0 ? null : buffer.getAndClearDirtyRowBits();

        long t0 = System.nanoTime();
        c.snapshot = TerminalScreenSnapshot.capture(buffer, firstExternal, endExternal, columns, previous, dirtyBits);
        c.reuseNanosWall = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        TerminalScreenSnapshot fresh = TerminalScreenSnapshot.capture(buffer, firstExternal, endExternal, columns);
        c.freshNanosWall = System.nanoTime() - t1;

        c.contentMatchesFresh = contentEquals(c.snapshot, fresh, firstExternal, endExternal, columns);

        for (int ext = firstExternal; ext < endExternal; ext++) {
            TerminalRenderRow row = c.snapshot.rowAtExternal(ext);
            boolean reused = previous != null
                && ext >= previous.firstExternalRow() && ext < previous.endExternalRow()
                && row == previous.rowAtExternal(ext);
            if (reused) {
                c.reusedRows++;
            } else {
                c.newRows++;
                TerminalRow source = buffer.allocateFullLineIfNecessary(c.snapshot.internalRowAtExternal(ext));
                // TerminalRenderRow copies the whole backing array; buildColumnStarts scans getSpaceUsed() chars.
                c.copiedUtf16Chars += source.mText.length;
                c.scannedCharsForColumnStarts += source.getSpaceUsed();
            }
        }
        c.expectOk = c.newRows == expectedNewRows;
        c.digestAtCapture = digest(c.snapshot);
        return c;
    }

    private static boolean contentEquals(TerminalScreenSnapshot a, TerminalScreenSnapshot b,
                                         int firstExternal, int endExternal, int columns) {
        if (a.columns() != b.columns()) return false;
        for (int ext = firstExternal; ext < endExternal; ext++) {
            TerminalRenderRow ra = a.rowAtExternal(ext);
            TerminalRenderRow rb = b.rowAtExternal(ext);
            if (ra.getSpaceUsed() != rb.getSpaceUsed()) return false;
            if (ra.isLineWrapped() != rb.isLineWrapped()) return false;
            char[] ta = ra.textForRenderer();
            char[] tb = rb.textForRenderer();
            if (ta.length != tb.length) return false;
            for (int i = 0; i < ta.length; i++) {
                if (ta[i] != tb[i]) return false;
            }
            for (int col = 0; col < columns; col++) {
                if (ra.getStyle(col) != rb.getStyle(col)) return false;
            }
            for (int col = 0; col <= columns; col++) {
                if (ra.findStartOfColumn(col) != rb.findStartOfColumn(col)) return false;
            }
        }
        return true;
    }

    private static String digest(TerminalScreenSnapshot snapshot) {
        Sha256 md = new Sha256();
        for (int ext = snapshot.firstExternalRow(); ext < snapshot.endExternalRow(); ext++) {
            TerminalRenderRow row = snapshot.rowAtExternal(ext);
            md.updateLong(row.getSpaceUsed());
            md.updateLong(row.isLineWrapped() ? 1 : 0);
            char[] text = row.textForRenderer();
            md.updateLong(text.length);
            for (char ch : text) md.updateLong(ch);
            for (int col = 0; col < snapshot.columns(); col++) md.updateLong(row.getStyle(col));
            for (int col = 0; col <= snapshot.columns(); col++) md.updateLong(row.findStartOfColumn(col));
        }
        return md.digestHex();
    }

    private static void fill(TerminalBuffer buffer, int columns, int rows) {
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < columns; c++) {
                buffer.setChar(c, r, (char) ('!' + ((r * 7 + c) % 90)), STYLE);
            }
        }
        // A few wide (CJK) cells exercise the char-index != column path in columnStarts.
        for (int i = 0; i < 8 && i * 2 + 1 < columns; i++) {
            buffer.setChar(i * 2, 3, 0x4E00 + i, STYLE);
        }
    }

    private static String escape(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '"' || ch == '\\') sb.append('\\');
            if (ch >= 0x20) sb.append(ch);
        }
        return sb.toString();
    }
}
