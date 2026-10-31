package com.termux.terminal;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Random;

/**
 * Local differential probe for the TerminalRow boundary-cache + BMP-write
 * optimization.
 *
 * <p>The probe is compiled twice, once against the ORACLE TerminalRow (git ref
 * 48926c2932e54ee76d72dc825e871843227df275, pre-cache / pre-BMP-write) and once
 * against the CANDIDATE TerminalRow (current worktree). Both builds run on a
 * plain JVM and the two stdout streams must be byte identical for the same JVM.
 *
 * <p>Contract (fixed with the ART harness):
 * <pre>
 *   java com.termux.terminal.LocalDiffProbe          # run all 9 cases
 *   java com.termux.terminal.LocalDiffProbe --list   # case ids, one per line
 *
 *   RUNTIME\tjvm-name\tjvm-version
 *   CASE\t&lt;id&gt;\tPASS\t&lt;64 lowercase hex sha256&gt;
 *   CASE\t&lt;id&gt;\tFAIL\t&lt;base64 utf8 detail&gt;
 *   CHECKS\t&lt;column checks&gt;\t&lt;observations&gt;
 *   SUMMARY\t9\t&lt;failures&gt;
 * </pre>
 *
 * <p>Each PASS digest is computed from what the probe actually consumed from the
 * row: space used, the exact UTF-16 code units of the used text, per-column
 * styles, findStartOfColumn() for every column 0..columns, the
 * wideDisplayCharacterStartingAt() result for every column, the row's own
 * mColumns / mHasNonOneWidthOrSurrogateChars, and the success/exception outcome
 * of every mutation. It is not a hash of the input script.
 *
 * <p>After every mutation every column is compared against an independent
 * from-scratch model rebuilt from the raw char array (single pass building
 * per-column ownership, not a re-run of the row's own scan loop). Fixed cases
 * additionally carry hard-coded expected text / styles / starts / wide flags.
 *
 * <p>This program itself is NOT an ART test. It only proves JVM-level
 * behavioural equivalence of the two source variants; the ART harness is run by
 * the parent workline.
 */
public final class LocalDiffProbe {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /** Fixed roster, order is part of the contract. */
    private static final String[] CASES = {
        "row-ascii",
        "row-unicode",
        "row-overwrite",
        "row-copy-clear",
        "row-random-8",
        "row-random-13",
        "row-random-24",
        "row-random-40",
        "row-random-80",
    };

    private static final int[] RANDOM_WIDTHS = {8, 13, 24, 40, 80};
    private static final long[] RANDOM_SEEDS = {0x51E5D0A1L, 0x20260820L, 0xC0FFEE11L};
    private static final int RANDOM_OPS = 600;

    private static final Method WIDE_METHOD;
    private static final Field COLUMNS_FIELD;
    private static final Field HAS_NON_ONE_FIELD;

    static {
        try {
            WIDE_METHOD = TerminalRow.class.getDeclaredMethod("wideDisplayCharacterStartingAt", int.class);
            WIDE_METHOD.setAccessible(true);
            COLUMNS_FIELD = TerminalRow.class.getDeclaredField("mColumns");
            COLUMNS_FIELD.setAccessible(true);
            HAS_NON_ONE_FIELD = TerminalRow.class.getDeclaredField("mHasNonOneWidthOrSurrogateChars");
            HAS_NON_ONE_FIELD.setAccessible(true);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private LocalDiffProbe() {
    }

    // ------------------------------------------------------------------
    // Per-case state
    // ------------------------------------------------------------------

    static final class Case {
        final String id;
        final MessageDigest md;
        long checks;
        long observations;

        Case(String id) {
            this.id = id;
            try {
                this.md = MessageDigest.getInstance("SHA-256");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    public static void main(String[] args) {
        if (args.length == 1 && "--list".equals(args[0])) {
            for (int i = 0; i < CASES.length; i++) System.out.println(CASES[i]);
            System.out.flush();
            return;
        }
        if (args.length != 0) {
            System.err.println("usage: LocalDiffProbe [--list]");
            System.exit(2);
            return;
        }

        System.out.println("RUNTIME\t" + System.getProperty("java.vm.name") + "\t"
            + System.getProperty("java.vm.version"));

        int failures = 0;
        long totalChecks = 0;
        long totalObs = 0;
        for (int i = 0; i < CASES.length; i++) {
            Case k = new Case(CASES[i]);
            String failure = null;
            try {
                runCase(k);
            } catch (Throwable t) {
                failure = describe(t);
            }
            if (failure == null) {
                System.out.println("CASE\t" + k.id + "\tPASS\t" + toHex(k.md.digest()));
            } else {
                failures++;
                System.out.println("CASE\t" + k.id + "\tFAIL\t"
                    + Base64.getEncoder().encodeToString(failure.getBytes(UTF8)));
            }
            totalChecks += k.checks;
            totalObs += k.observations;
        }
        System.out.println("CHECKS\t" + totalChecks + "\t" + totalObs);
        System.out.println("SUMMARY\t" + CASES.length + "\t" + failures);
        System.out.flush();
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void runCase(Case k) {
        if ("row-ascii".equals(k.id)) {
            caseRowAscii(k);
        } else if ("row-unicode".equals(k.id)) {
            caseRowUnicode(k);
        } else if ("row-overwrite".equals(k.id)) {
            caseRowOverwrite(k);
        } else if ("row-copy-clear".equals(k.id)) {
            caseRowCopyClear(k);
        } else if (k.id.startsWith("row-random-")) {
            int columns = Integer.parseInt(k.id.substring("row-random-".length()));
            caseRowRandom(k, columns);
        } else {
            throw new AssertionError("unknown case " + k.id);
        }
    }

    // ------------------------------------------------------------------
    // Fixed cases
    // ------------------------------------------------------------------

    private static void caseRowAscii(Case k) {
        final int columns = 20;
        TerminalRow row = new TerminalRow(columns, 0);
        verify(k, row, "ascii/blank", true);
        expectText(k, row, repeat(' ', columns), "ascii/blank");
        expectStyles(k, row, new long[columns], "ascii/blank");
        expectStarts(k, row, identityStarts(columns), "ascii/blank");
        expectWide(k, row, new int[0], "ascii/blank");
        observe(k, "ascii/blank", row);

        String text = "Hello, World!";
        long[] styles = new long[columns];
        for (int i = 0; i < text.length(); i++) {
            styles[i] = i + 1;
            row.setChar(i, text.charAt(i), styles[i]);
        }
        verify(k, row, "ascii/write", true);
        expectText(k, row, text + repeat(' ', columns - text.length()), "ascii/write");
        expectStyles(k, row, styles, "ascii/write");
        expectStarts(k, row, identityStarts(columns), "ascii/write");
        expectWide(k, row, new int[0], "ascii/write");
        observe(k, "ascii/write", row);

        String upper = "HELLO";
        for (int i = 0; i < upper.length(); i++) {
            styles[i] = 100 + i;
            row.setChar(i, upper.charAt(i), styles[i]);
        }
        verify(k, row, "ascii/overwrite", true);
        expectText(k, row, "HELLO, World!" + repeat(' ', columns - 13), "ascii/overwrite");
        expectStyles(k, row, styles, "ascii/overwrite");
        expectStarts(k, row, identityStarts(columns), "ascii/overwrite");
        expectWide(k, row, new int[0], "ascii/overwrite");
        observe(k, "ascii/overwrite", row);

        row.clear(0x7FL);
        long[] cleared = new long[columns];
        Arrays.fill(cleared, 0x7FL);
        verify(k, row, "ascii/clear", true);
        expectText(k, row, repeat(' ', columns), "ascii/clear");
        expectStyles(k, row, cleared, "ascii/clear");
        expectStarts(k, row, identityStarts(columns), "ascii/clear");
        expectWide(k, row, new int[0], "ascii/clear");
        observe(k, "ascii/clear", row);
    }

    private static void caseRowUnicode(Case k) {
        final int columns = 12;
        String emoji = new String(Character.toChars(0x1F600));
        String cjk = "\u4F60\u597D\u4E16\u754C"; // ni hao shi jie, all BMP width 2

        TerminalRow row = new TerminalRow(columns, 0);
        verify(k, row, "unicode/blank", true);

        row.setChar(0, cjk.charAt(0), 1);
        row.setChar(2, cjk.charAt(1), 2);
        row.setChar(4, cjk.charAt(2), 3);
        row.setChar(6, cjk.charAt(3), 4);
        long[] s1 = {1, 0, 2, 0, 3, 0, 4, 0, 0, 0, 0, 0};
        verify(k, row, "unicode/cjk", true);
        expectText(k, row, cjk + repeat(' ', 4), "unicode/cjk");
        expectStyles(k, row, s1, "unicode/cjk");
        expectStarts(k, row, new int[]{0, 0, 1, 1, 2, 2, 3, 3, 4, 5, 6, 7, 8}, "unicode/cjk");
        expectWide(k, row, new int[]{0, 2, 4, 6}, "unicode/cjk");
        observe(k, "unicode/cjk", row);

        row.setChar(8, 0x1F600, 9);
        long[] s2 = {1, 0, 2, 0, 3, 0, 4, 0, 9, 0, 0, 0};
        verify(k, row, "unicode/emoji", true);
        expectText(k, row, cjk + emoji + repeat(' ', 2), "unicode/emoji");
        expectStyles(k, row, s2, "unicode/emoji");
        expectStarts(k, row, new int[]{0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 6, 7, 8}, "unicode/emoji");
        expectWide(k, row, new int[]{0, 2, 4, 6, 8}, "unicode/emoji");
        observe(k, "unicode/emoji", row);

        row.setChar(0, 0x0301, 13); // combining acute on the first CJK cell
        long[] s3 = {13, 0, 2, 0, 3, 0, 4, 0, 9, 0, 0, 0};
        verify(k, row, "unicode/combining", true);
        expectText(k, row, "\u4F60\u0301" + "\u597D\u4E16\u754C" + emoji + repeat(' ', 2), "unicode/combining");
        expectStyles(k, row, s3, "unicode/combining");
        expectStarts(k, row, new int[]{0, 0, 2, 2, 3, 3, 4, 4, 5, 5, 7, 8, 9}, "unicode/combining");
        expectWide(k, row, new int[]{0, 2, 4, 6, 8}, "unicode/combining");
        observe(k, "unicode/combining", row);

        row.setChar(0, 'Z', 5); // narrow over the wide+combining cell
        long[] s4 = {5, 0, 2, 0, 3, 0, 4, 0, 9, 0, 0, 0};
        verify(k, row, "unicode/narrow-over-wide", true);
        expectText(k, row, "Z " + "\u597D\u4E16\u754C" + emoji + repeat(' ', 2), "unicode/narrow-over-wide");
        expectStyles(k, row, s4, "unicode/narrow-over-wide");
        expectStarts(k, row, new int[]{0, 1, 2, 2, 3, 3, 4, 4, 5, 5, 7, 8, 9}, "unicode/narrow-over-wide");
        expectWide(k, row, new int[]{2, 4, 6, 8}, "unicode/narrow-over-wide");
        observe(k, "unicode/narrow-over-wide", row);
    }

    private static void caseRowOverwrite(Case k) {
        final int columns = 10;
        TerminalRow row = new TerminalRow(columns, 0);
        verify(k, row, "overwrite/blank", true);

        row.setChar(0, 0x4E2D, 1); // wide over narrow
        verify(k, row, "overwrite/wide", true);
        expectText(k, row, "\u4E2D" + repeat(' ', 8), "overwrite/wide");
        expectStyles(k, row, new long[]{1, 0, 0, 0, 0, 0, 0, 0, 0, 0}, "overwrite/wide");
        expectStarts(k, row, new int[]{0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, "overwrite/wide");
        expectWide(k, row, new int[]{0}, "overwrite/wide");
        observe(k, "overwrite/wide", row);

        row.setChar(1, 'x', 2); // narrow over second half of wide
        verify(k, row, "overwrite/second-half", true);
        expectText(k, row, " x" + repeat(' ', 8), "overwrite/second-half");
        expectStyles(k, row, new long[]{2, 2, 0, 0, 0, 0, 0, 0, 0, 0}, "overwrite/second-half");
        expectStarts(k, row, identityStarts(columns), "overwrite/second-half");
        expectWide(k, row, new int[0], "overwrite/second-half");
        observe(k, "overwrite/second-half", row);

        row.setChar(8, 0x6587, 3); // wide in the second-to-last column truncates the row
        verify(k, row, "overwrite/wide-tail", true);
        expectText(k, row, " x" + repeat(' ', 6) + "\u6587", "overwrite/wide-tail");
        expectStyles(k, row, new long[]{2, 2, 0, 0, 0, 0, 0, 0, 3, 0}, "overwrite/wide-tail");
        expectStarts(k, row, new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 8, 9}, "overwrite/wide-tail");
        expectWide(k, row, new int[]{8}, "overwrite/wide-tail");
        observe(k, "overwrite/wide-tail", row);

        row.setChar(8, 'y', 4); // narrow over first half of the tail wide char
        verify(k, row, "overwrite/narrow-tail", true);
        expectText(k, row, " x" + repeat(' ', 6) + "y ", "overwrite/narrow-tail");
        expectStyles(k, row, new long[]{2, 2, 0, 0, 0, 0, 0, 0, 4, 0}, "overwrite/narrow-tail");
        expectStarts(k, row, identityStarts(columns), "overwrite/narrow-tail");
        expectWide(k, row, new int[0], "overwrite/narrow-tail");
        observe(k, "overwrite/narrow-tail", row);

        // Wide char in the last column is rejected by design. The original
        // mutates the row before throwing (it stores the BMP char at the last
        // index and only then rejects), so pin the documented partial state and
        // then discard the row; it is never reused.
        String thrown = null;
        try {
            row.setChar(9, 0x4E2D, 5);
        } catch (IllegalArgumentException e) {
            thrown = e.getClass().getName() + ":" + e.getMessage();
        }
        verify(k, row, "overwrite/last-column-wide-rejected", true);
        if (thrown == null) throw new AssertionError("expected IllegalArgumentException for wide char in last column");
        if (!"java.lang.IllegalArgumentException:Cannot put wide character in last column".equals(thrown)) {
            throw new AssertionError("unexpected rejection: " + thrown);
        }
        expectText(k, row, " x" + repeat(' ', 6) + "y\u4E2D", "overwrite/last-column-wide-rejected");
        expectStyles(k, row, new long[]{2, 2, 0, 0, 0, 0, 0, 0, 4, 5}, "overwrite/last-column-wide-rejected");
        expectStarts(k, row, identityStarts(columns), "overwrite/last-column-wide-rejected");
        expectWide(k, row, new int[]{9}, "overwrite/last-column-wide-rejected");
        observe(k, "overwrite/last-column-wide-rejected(EX)", row);
    }

    private static void caseRowCopyClear(Case k) {
        final int columns = 8;

        TerminalRow src = new TerminalRow(columns, 0);
        for (int i = 0; i < columns; i++) src.setChar(i, 'a' + i, i + 1);
        verify(k, src, "copy/src", true);
        expectText(k, src, "abcdefgh", "copy/src");
        observe(k, "copy/src", src);

        TerminalRow dst = new TerminalRow(columns, 0);
        dst.copyInterval(src, 2, 5, 3);
        verify(k, dst, "copy/plain", true);
        expectText(k, dst, "   cde  ", "copy/plain");
        expectStyles(k, dst, new long[]{0, 0, 0, 3, 4, 5, 0, 0}, "copy/plain");
        expectStarts(k, dst, identityStarts(columns), "copy/plain");
        expectWide(k, dst, new int[0], "copy/plain");
        observe(k, "copy/plain", dst);

        dst.copyInterval(dst, 1, 6, 3); // self copy with overlap
        verify(k, dst, "copy/self-overlap", true);
        expectText(k, dst, "     cde", "copy/self-overlap");
        // Self copy reads styles live from the row being written: the first
        // write already zeroes getStyle(1..2), then getStyle(3..5) sees the
        // zeroes it just wrote, so the whole row ends up style 0. This is a
        // real quirk of the original, pinned here on purpose.
        expectStyles(k, dst, new long[]{0, 0, 0, 0, 0, 0, 0, 0}, "copy/self-overlap");
        expectStarts(k, dst, identityStarts(columns), "copy/self-overlap");
        expectWide(k, dst, new int[0], "copy/self-overlap");
        observe(k, "copy/self-overlap", dst);

        dst.clear(9);
        verify(k, dst, "copy/clear", true);
        expectText(k, dst, repeat(' ', columns), "copy/clear");
        expectStyles(k, dst, new long[]{9, 9, 9, 9, 9, 9, 9, 9}, "copy/clear");
        expectStarts(k, dst, identityStarts(columns), "copy/clear");
        expectWide(k, dst, new int[0], "copy/clear");
        observe(k, "copy/clear", dst);

        TerminalRow s2 = new TerminalRow(columns, 0);
        s2.setChar(0, 0x4E2D, 21);
        s2.setChar(2, 0x6587, 22);
        s2.setChar(4, 'x', 23);
        verify(k, s2, "copy/wide-src", true);
        expectText(k, s2, "\u4E2D\u6587x" + repeat(' ', 3), "copy/wide-src");

        TerminalRow d2 = new TerminalRow(columns, 0);
        d2.copyInterval(s2, 1, 5, 0); // starts at second half of a wide char
        verify(k, d2, "copy/wide-interval", true);
        expectText(k, d2, " \u6587x" + repeat(' ', 4), "copy/wide-interval");
        expectStyles(k, d2, new long[]{0, 22, 0, 23, 0, 0, 0, 0}, "copy/wide-interval");
        expectStarts(k, d2, new int[]{0, 1, 1, 2, 3, 4, 5, 6, 7}, "copy/wide-interval");
        expectWide(k, d2, new int[]{1}, "copy/wide-interval");
        observe(k, "copy/wide-interval", d2);

        TerminalRow s3 = new TerminalRow(columns, 0);
        s3.setChar(0, 0x4E2D, 30);
        s3.setChar(2, 'a', 32);
        s3.setChar(3, 'b', 33);
        verify(k, s3, "copy/style-src", true);
        TerminalRow d3 = new TerminalRow(columns, 0);
        d3.copyInterval(s3, 1, 4, 0); // second-half start + the original style drift
        verify(k, d3, "copy/style-drift", true);
        expectText(k, d3, " ab     ", "copy/style-drift");
        expectStyles(k, d3, new long[]{0, 32, 33, 0, 0, 0, 0, 0}, "copy/style-drift");
        expectStarts(k, d3, new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8}, "copy/style-drift");
        expectWide(k, d3, new int[0], "copy/style-drift");
        observe(k, "copy/style-drift", d3);

        // Same-width CJK overwrite keeps the scan cache warm with char indices
        // that are not column-aligned; clear() must drop those boundaries. A
        // direct high-column query right after clear is the shortest way to
        // expose a missing invalidation (an ascending scan would repair the
        // cache before ever consulting the stale high slots).
        TerminalRow warm = new TerminalRow(columns, 0);
        warm.setChar(0, 0x4E2D, 1);
        warm.setChar(2, 0x6587, 2);
        verify(k, warm, "copy/warm-cache", true);
        warm.setChar(2, 0x4E16, 3); // same width: no chars move, cache stays valid
        verify(k, warm, "copy/warm-cache-same-width", true);
        warm.clear(6);
        k.checks++;
        int directStart = warm.findStartOfColumn(6);
        if (directStart != 6) {
            throw new AssertionError("clear() left a stale scan boundary: findStartOfColumn(6)="
                + directStart + " " + dump(warm));
        }
        expectText(k, warm, repeat(' ', columns), "copy/warm-cache-clear");
        observe(k, "copy/warm-cache-clear", warm);
    }

    // ------------------------------------------------------------------
    // Random cases
    // ------------------------------------------------------------------

    private static void caseRowRandom(Case k, int columns) {
        for (int s = 0; s < RANDOM_SEEDS.length; s++) {
            long seed = RANDOM_SEEDS[s] + columns * 1000003L;
            runRandomSeed(k, columns, seed, RANDOM_OPS);
        }
    }

    private static void runRandomSeed(Case k, int columns, long seed, int ops) {
        Random rnd = new Random(seed);
        TerminalRow a = new TerminalRow(columns, 0);
        TerminalRow b = new TerminalRow(columns, 0);

        // Valid equivalence domain only:
        //  - no lone surrogates: the UTF-8 decoder cannot produce them and the
        //    original from-scratch scans overrun mSpaceUsed on such rows;
        //  - no width-2 write into the last column: that is the rejected
        //    domain and the original leaves the row mutated by design.
        int[] pool = {
            ' ', 'a', 'Z', '0', '~',
            0x2500,                       // box drawing, width 1
            0x4E2D, 0x6587, 0xFF21,       // CJK / fullwidth, width 2
            0x1F600, 0x1F680,             // supplementary wide (surrogate pair)
            0x0300, 0x0301, 0x0308, 0x20D0, // combining, width 0
            0x200B,                       // zero width space
        };

        verify(k, a, "random/" + columns + "/" + seed + "/init-a", true);
        verify(k, b, "random/" + columns + "/" + seed + "/init-b", true);
        observe(k, "random/" + columns + "/" + seed + "/init-a", a);
        observe(k, "random/" + columns + "/" + seed + "/init-b", b);

        for (int op = 0; op < ops; op++) {
            TerminalRow target = (rnd.nextInt(4) == 0) ? b : a;
            TerminalRow other = (target == a) ? b : a;
            int roll = rnd.nextInt(100);
            String label;

            if (roll < 6) {
                long style = (long) rnd.nextInt(1 << 12);
                target.clear(style);
                label = "clear(" + style + ")";
            } else if (roll < 20) {
                int maxLen = Math.max(1, columns / 2);
                int len = 1 + rnd.nextInt(maxLen);
                if (len > columns - 2) len = columns - 2;
                int x1 = rnd.nextInt(columns - len + 1);
                int x2 = x1 + len;
                int maxDst = columns - len - 1; // keep the last destination column free
                if (maxDst < 0) maxDst = 0;
                boolean self = rnd.nextInt(3) == 0;
                int dst;
                if (self) {
                    int lo = Math.max(0, x1 - 3);
                    int hi = Math.min(maxDst, x2 + 3);
                    if (hi < lo) hi = lo;
                    dst = lo + rnd.nextInt(hi - lo + 1);
                } else {
                    dst = rnd.nextInt(maxDst + 1);
                }
                TerminalRow sourceRow = self ? target : other;
                target.copyInterval(sourceRow, x1, x2, dst);
                label = "copy(" + (self ? "self" : "other") + "," + x1 + "," + x2 + "," + dst + ")";
            } else {
                int codePoint = pool[rnd.nextInt(pool.length)];
                int cpWidth = WcWidth.width(codePoint);
                int column;
                do {
                    column = rnd.nextInt(columns);
                } while (cpWidth == 2 && column == columns - 1);

                // Same query order the production setChar sequence relies on,
                // plus a far-end probe, then the mutation itself.
                if (column > 0) wide(target, column - 1);
                if (column + 1 < columns) wide(target, column + 1);
                target.findStartOfColumn(column);
                if (column + 2 <= columns) target.findStartOfColumn(column + 2);

                long style = rnd.nextInt(8);
                try {
                    target.setChar(column, codePoint, style);
                } catch (IllegalArgumentException e) {
                    throw new AssertionError("unexpected setChar rejection cp=U+" + hex4(codePoint)
                        + " column=" + column + " columns=" + columns + " seed=" + seed
                        + " op=" + op + " text=" + dump(target));
                }
                label = "set(" + column + ",U+" + hex4(codePoint) + ",s" + style + ")";
            }

            boolean deep = (op % 4) == 0;
            verify(k, a, "random/" + columns + "/" + seed + "/op" + op + " " + label + " A", deep);
            verify(k, b, "random/" + columns + "/" + seed + "/op" + op + " " + label + " B",
                deep && (op % 8) == 0);
            observe(k, "random/" + columns + "/" + seed + "/op" + op + " " + label + " A", a);
            observe(k, "random/" + columns + "/" + seed + "/op" + op + " " + label + " B", b);
        }
    }

    // ------------------------------------------------------------------
    // Independent from-scratch verification model
    // ------------------------------------------------------------------

    /**
     * Rebuilds the column -> char-index mapping from the raw char array in one
     * pass, then answers findStartOfColumn()/wideDisplayCharacterStartingAt()
     * queries from that mapping. This is deliberately a different algorithm
     * from the row's scan loop (which restarts at column 0 and walks on every
     * query); it never calls into TerminalRow.
     */
    static final class Model {
        final char[] text;
        final int used;
        final int columns;
        final int[] start;
        final int[] cover;
        final int[] widths;

        Model(char[] text, int used, int columns) {
            this.text = text;
            this.used = used;
            this.columns = columns;
            this.start = new int[columns];
            this.cover = new int[columns];
            this.widths = new int[columns];
            Arrays.fill(start, -1);
            Arrays.fill(cover, -1);

            int col = 0;
            int i = 0;
            while (i < used) {
                int idx = i;
                char c = text[i++];
                int codePoint;
                if (Character.isHighSurrogate(c)) {
                    if (i >= used) throw new AssertionError("model: dangling high surrogate at " + idx);
                    codePoint = Character.toCodePoint(c, text[i++]);
                } else if (Character.isLowSurrogate(c)) {
                    throw new AssertionError("model: lone low surrogate at " + idx);
                } else {
                    codePoint = c;
                }
                int w = WcWidth.width(codePoint);
                if (w <= 0) continue; // combining char, owned by the previous column
                for (int k = 0; k < w && col + k < columns; k++) cover[col + k] = idx;
                if (col < columns) {
                    start[col] = idx;
                    widths[col] = w;
                }
                col += w;
            }
        }

        int startOf(int column) {
            if (column == columns) return used;
            if (column < 0 || column > columns) {
                throw new AssertionError("model: column " + column + " out of range 0.." + columns);
            }
            // The char index where this column's cell begins. For the second
            // half of a wide char there is no separate char, so the owner's
            // index is returned (the original scan does the same on the
            // "wide column going past end" branch). Combining chars belong to
            // the preceding base char and are therefore skipped naturally by
            // the single construction pass, which only records width>0 chars.
            int s = start[column];
            if (s >= 0) return s;
            int owner = cover[column];
            return owner >= 0 ? owner : used;
        }

        boolean wideAt(int column) {
            return start[column] >= 0 && widths[column] == 2;
        }
    }

    private static void verify(Case k, TerminalRow row, String label, boolean deep) {
        int columns = columnsOf(row);
        if (columns <= 0) throw new AssertionError("bad mColumns=" + columns + " [" + label + "]");
        int used = row.getSpaceUsed();
        if (used < 0 || used > row.mText.length) {
            throw new AssertionError("used=" + used + " text.length=" + row.mText.length + " [" + label + "]");
        }
        Model model = new Model(row.mText, used, columns);

        for (int c = 0; c <= columns; c++) {
            int expected = model.startOf(c);
            int actual = row.findStartOfColumn(c);
            k.checks++;
            if (expected != actual) {
                throw new AssertionError("findStartOfColumn(" + c + ") model=" + expected + " row=" + actual
                    + " [" + label + "] " + dump(row));
            }
        }
        for (int c = 0; c < columns; c++) {
            boolean expected = model.wideAt(c);
            boolean actual = wide(row, c);
            k.checks++;
            if (expected != actual) {
                throw new AssertionError("wideDisplayCharacterStartingAt(" + c + ") model=" + expected
                    + " row=" + actual + " [" + label + "] " + dump(row));
            }
        }

        if (deep) {
            // Reverse query order: the warm start for column c is then the
            // cached boundary of a higher column from the previous pass, which
            // is exactly the case a stale cache entry would have to survive.
            for (int c = columns; c >= 0; c--) {
                int expected = model.startOf(c);
                int actual = row.findStartOfColumn(c);
                k.checks++;
                if (expected != actual) {
                    throw new AssertionError("findStartOfColumn(" + c + ") [reverse] model=" + expected
                        + " row=" + actual + " [" + label + "] " + dump(row));
                }
            }
            for (int c = columns - 1; c >= 0; c--) {
                boolean expected = model.wideAt(c);
                boolean actual = wide(row, c);
                k.checks++;
                if (expected != actual) {
                    throw new AssertionError("wideDisplayCharacterStartingAt(" + c + ") [reverse] model="
                        + expected + " row=" + actual + " [" + label + "] " + dump(row));
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Observation digest
    // ------------------------------------------------------------------

    /**
     * Feeds a full observable snapshot of the row into the case digest: used
     * length, exact UTF-16 units, per-column styles, findStartOfColumn() and
     * wideDisplayCharacterStartingAt() for every column, plus the row's own
     * columns / non-one-width flag. This is consumption, not input.
     */
    private static void observe(Case k, String tag, TerminalRow row) {
        int columns = columnsOf(row);
        int used = row.getSpaceUsed();
        StringBuilder sb = new StringBuilder(64 + used * 4 + columns * 28 + columns * 4);
        sb.append(tag).append("|u=").append(used).append("|c=").append(columns).append("|t=");
        char[] text = row.mText;
        for (int i = 0; i < used; i++) appendHex4(sb, text[i]);
        sb.append("|s=");
        for (int c = 0; c < columns; c++) sb.append(Long.toHexString(row.getStyle(c))).append('.');
        sb.append("|f=");
        for (int c = 0; c <= columns; c++) sb.append(row.findStartOfColumn(c)).append('.');
        sb.append("|w=");
        for (int c = 0; c < columns; c++) sb.append(wide(row, c) ? '1' : '0');
        sb.append("|h=").append(hasNonOneWidth(row) ? '1' : '0');
        k.md.update(sb.toString().getBytes(UTF8));
        k.md.update((byte) '\n');
        k.observations++;
    }

    // ------------------------------------------------------------------
    // Expected-value assertions (independent literals)
    // ------------------------------------------------------------------

    private static void expectText(Case k, TerminalRow row, String expected, String label) {
        int used = row.getSpaceUsed();
        if (used != expected.length()) {
            throw new AssertionError(label + ": used=" + used + " expected=" + expected.length()
                + " text=" + dump(row));
        }
        for (int i = 0; i < used; i++) {
            char e = expected.charAt(i);
            char a = row.mText[i];
            if (e != a) {
                throw new AssertionError(label + ": text[" + i + "]=U+" + hex4(a) + " expected U+" + hex4(e)
                    + " text=" + dump(row));
            }
            k.checks++;
        }
    }

    private static void expectStyles(Case k, TerminalRow row, long[] expected, String label) {
        int columns = columnsOf(row);
        if (expected.length != columns) {
            throw new AssertionError(label + ": expected styles length " + expected.length + " != " + columns);
        }
        for (int c = 0; c < columns; c++) {
            long actual = row.getStyle(c);
            if (actual != expected[c]) {
                throw new AssertionError(label + ": style[" + c + "]=" + actual + " expected " + expected[c]);
            }
            k.checks++;
        }
    }

    private static void expectStarts(Case k, TerminalRow row, int[] expected, String label) {
        int columns = columnsOf(row);
        if (expected.length != columns + 1) {
            throw new AssertionError(label + ": expected starts length " + expected.length + " != " + (columns + 1));
        }
        for (int c = 0; c <= columns; c++) {
            int actual = row.findStartOfColumn(c);
            if (actual != expected[c]) {
                throw new AssertionError(label + ": findStartOfColumn(" + c + ")=" + actual + " expected "
                    + expected[c] + " text=" + dump(row));
            }
            k.checks++;
        }
    }

    private static void expectWide(Case k, TerminalRow row, int[] trueColumns, String label) {
        int columns = columnsOf(row);
        boolean[] want = new boolean[columns];
        for (int i = 0; i < trueColumns.length; i++) {
            if (trueColumns[i] < 0 || trueColumns[i] >= columns) {
                throw new AssertionError(label + ": wide column " + trueColumns[i] + " out of range");
            }
            want[trueColumns[i]] = true;
        }
        for (int c = 0; c < columns; c++) {
            boolean actual = wide(row, c);
            if (actual != want[c]) {
                throw new AssertionError(label + ": wide(" + c + ")=" + actual + " expected " + want[c]
                    + " text=" + dump(row));
            }
            k.checks++;
        }
    }

    // ------------------------------------------------------------------
    // Small utilities
    // ------------------------------------------------------------------

    private static int columnsOf(TerminalRow row) {
        try {
            return COLUMNS_FIELD.getInt(row);
        } catch (Exception e) {
            throw new RuntimeException("cannot read mColumns", e);
        }
    }

    private static boolean hasNonOneWidth(TerminalRow row) {
        try {
            return HAS_NON_ONE_FIELD.getBoolean(row);
        } catch (Exception e) {
            throw new RuntimeException("cannot read mHasNonOneWidthOrSurrogateChars", e);
        }
    }

    private static boolean wide(TerminalRow row, int column) {
        try {
            return ((Boolean) WIDE_METHOD.invoke(row, Integer.valueOf(column))).booleanValue();
        } catch (Exception e) {
            throw new RuntimeException("wideDisplayCharacterStartingAt(" + column + ") failed", e);
        }
    }

    private static int[] identityStarts(int columns) {
        int[] starts = new int[columns + 1];
        for (int c = 0; c <= columns; c++) starts[c] = c;
        return starts;
    }

    private static String repeat(char c, int count) {
        if (count <= 0) return "";
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static void appendHex4(StringBuilder sb, char c) {
        int v = c;
        sb.append(HEX[(v >> 12) & 0xF]).append(HEX[(v >> 8) & 0xF])
            .append(HEX[(v >> 4) & 0xF]).append(HEX[v & 0xF]);
    }

    private static String hex4(int v) {
        char[] out = new char[4];
        out[0] = HEX[(v >> 12) & 0xF];
        out[1] = HEX[(v >> 8) & 0xF];
        out[2] = HEX[(v >> 4) & 0xF];
        out[3] = HEX[v & 0xF];
        return new String(out);
    }

    private static String dump(TerminalRow row) {
        int used = row.getSpaceUsed();
        StringBuilder sb = new StringBuilder("used=" + used + " text=");
        char[] text = row.mText;
        for (int i = 0; i < used; i++) {
            appendHex4(sb, text[i]);
            sb.append(' ');
        }
        return sb.toString();
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            out[i * 2] = HEX[(bytes[i] >> 4) & 0xF];
            out[i * 2 + 1] = HEX[bytes[i] & 0xF];
        }
        return new String(out);
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder();
        sb.append(t.getClass().getName()).append(": ").append(t.getMessage());
        StackTraceElement[] frames = t.getStackTrace();
        for (int i = 0; i < frames.length && i < 6; i++) {
            sb.append(" | at ").append(frames[i].toString());
        }
        String s = sb.toString();
        if (s.length() > 3000) s = s.substring(0, 3000);
        return s;
    }
}
