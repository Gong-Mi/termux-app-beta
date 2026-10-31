package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Typeface;

import com.termux.view.TerminalRenderFrame;
import com.termux.view.TerminalRenderer;
import com.termux.view.TerminalRenderStepMetrics;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

/**
 * Headless (bare ART via app_process64) Canvas/Bitmap differential lab for the
 * real terminal-view {@link TerminalRenderer}.
 *
 * <p>Two legs render the identical pre-built frame sequence onto the identical
 * bitmap geometry:</p>
 * <ul>
 *   <li>A: {@code render(frame, canvas)} — full redraw.</li>
 *   <li>B: {@code render(frame, canvas, true, previousFrame)} — clean-row skip.</li>
 * </ul>
 *
 * <p>Modes:</p>
 * <ul>
 *   <li>{@code equiv} renders A and B frame by frame into two retained bitmaps
 *       and compares the full pixel readback with {@link Arrays#equals}. Exact
 *       per-pixel equality is the gate; a hash never substitutes for it here.</li>
 *   <li>{@code measure} runs ABBA blocks (A,B,B,A per round) and reports
 *       process CPU (CLOCK_PROCESS_CPUTIME_ID) around render calls plus whole
 *       block CPU/wall.</li>
 * </ul>
 *
 * This harness only drives production classes frozen from a pinned git blob;
 * it does not change them. It is a CPU raster measurement on software Bitmap,
 * not GPU/RenderThread/real-view evidence.
 */
public final class LocalArtRender {

    static final int COLUMNS = 80;
    static final int ROWS = 24;
    static final int TEXT_SIZE = 24;
    static final long SEED = 0x5EED20261031L;
    static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789#@%&*+=<>?/";

    /** Workload label of this process, used in every emitted record. */
    static String WORKLOAD = "unset";

    public static void main(String[] args) throws Exception {
        String mode = "equiv";
        String workload = "full";
        int frames = 48;
        int rounds = 4;
        int passes = 3;
        String mutation = "none";
        String cpuLib = null;
        String fontPath = "/system/fonts/Roboto-Regular.ttf";
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("--mode".equals(a)) mode = args[++i];
            else if ("--workload".equals(a)) workload = args[++i];
            else if ("--frames".equals(a)) frames = Integer.parseInt(args[++i]);
            else if ("--rounds".equals(a)) rounds = Integer.parseInt(args[++i]);
            else if ("--passes".equals(a)) passes = Integer.parseInt(args[++i]);
            else if ("--mutation".equals(a)) mutation = args[++i];
            else if ("--cpu-lib".equals(a)) cpuLib = args[++i];
            else if ("--font".equals(a)) fontPath = args[++i];
            else throw new IllegalArgumentException("unknown arg " + a);
        }
        if (!"full".equals(workload) && !"mixed".equals(workload))
            throw new IllegalArgumentException("workload must be full|mixed");
        if (!"equiv".equals(mode) && !"measure".equals(mode) && !"paired".equals(mode))
            throw new IllegalArgumentException("mode must be equiv|measure|paired");
        WORKLOAD = workload;

        ProcCpu.loadNative(cpuLib);
        System.out.println("RUNTIME\tjava_vm=" + System.getProperty("java.vm.name")
            + "\tjava_vm_version=" + System.getProperty("java.vm.version")
            + "\tjava_vm_vendor=" + System.getProperty("java.vm.vendor")
            + "\tandroid_release=" + android.os.Build.VERSION.RELEASE
            + "\tandroid_sdk=" + android.os.Build.VERSION.SDK_INT
            + "\tabi=" + android.os.Build.SUPPORTED_ABIS[0]
            + "\tfingerprint=" + android.os.Build.FINGERPRINT
            + "\tcpu_source=" + ProcCpu.source()
            + "\tmax_memory=" + Runtime.getRuntime().maxMemory()
            + "\tprocessors=" + Runtime.getRuntime().availableProcessors());
        System.out.println("HARNESS\tmode=" + mode + "\tworkload=" + workload
            + "\tframes=" + frames + "\trounds=" + rounds + "\tpasses=" + passes
            + "\tmutation=" + mutation);

        Typeface typeface = Typeface.createFromFile(fontPath);
        TerminalRenderer renderer = new TerminalRenderer(TEXT_SIZE, typeface);
        int width = (int) Math.ceil(COLUMNS * renderer.getFontWidth());
        int height = ROWS * renderer.getFontLineSpacing() + 8;
        System.out.println("GEOMETRY\tcolumns=" + COLUMNS + "\trows=" + ROWS
            + "\ttext_size=" + TEXT_SIZE
            + "\tfont_width=" + String.format(Locale.ROOT, "%.6f", renderer.getFontWidth())
            + "\tline_spacing=" + renderer.getFontLineSpacing()
            + "\tbitmap=" + width + "x" + height
            + "\tfont=" + fontPath);

        TerminalEmulator emulator = new TerminalEmulator(new NullOutput(), COLUMNS, ROWS,
            (int) renderer.getFontWidth(), renderer.getFontLineSpacing(), 2000, new NullClient());
        FrameSet set = buildFrames(emulator, workload, frames);
        System.out.println("WORKLOAD\tname=" + workload + "\tframes=" + set.frames.length
            + "\tbytes=" + set.totalBytes + "\tsha256=" + set.sha256
            + "\tbuild_wall_nanos=" + set.buildWallNanos);

        TerminalRenderer rendererA = new TerminalRenderer(TEXT_SIZE, typeface);
        TerminalRenderer rendererB = new TerminalRenderer(TEXT_SIZE, typeface);
        if ("equiv".equals(mode)) {
            runEquiv(set, rendererA, rendererB, width, height, mutation);
        } else if ("measure".equals(mode)) {
            runMeasure(set, rendererA, rendererB, width, height, rounds);
        } else {
            runPaired(set, rendererA, rendererB, width, height, passes);
        }
    }

    // ------------------------------------------------------------------ frames

    static final class FrameSet {
        TerminalRenderFrame[] frames;
        long totalBytes;
        String sha256;
        long buildWallNanos;
    }

    static FrameSet buildFrames(TerminalEmulator emulator, String workload, int frameCount) throws Exception {
        long wall0 = System.nanoTime();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        TerminalRenderFrame[] frames = new TerminalRenderFrame[frameCount];
        TerminalScreenSnapshot previousScreen = null;
        long totalBytes = 0;
        for (int i = 0; i < frameCount; i++) {
            String text = generateFrame(i, workload);
            byte[] bytes = text.getBytes("US-ASCII");
            totalBytes += bytes.length;
            digest.update(bytes);
            synchronized (emulator) {
                emulator.append(bytes, bytes.length);
                TerminalBuffer screen = emulator.getScreen();
                int dirtyCount = screen.getDirtyMutationCount();
                long[] dirtyBits = dirtyCount == 0 ? null : screen.getAndClearDirtyRowBits();
                TerminalModelFrame model = new TerminalModelFrame(emulator, 0, dirtyBits, dirtyCount, previousScreen);
                previousScreen = model.screen;
                frames[i] = new TerminalRenderFrame(model, -1, -1, -1, -1);
            }
        }
        FrameSet set = new FrameSet();
        set.frames = frames;
        set.totalBytes = totalBytes;
        set.sha256 = hex(digest.digest());
        set.buildWallNanos = System.nanoTime() - wall0;
        return set;
    }

    /**
     * Deterministic truecolor payload: per cell two SGR sequences (fg + bg, the
     * exact forms the production parser fast-paths) followed by one visible
     * ASCII cell. full rewrites all 24 rows every frame; mixed writes all rows
     * on frame 0 and only rows [4,20) afterwards, leaving 8 rows provably clean.
     */
    static String generateFrame(int frameIndex, String workload) {
        boolean partial = "mixed".equals(workload) && frameIndex > 0;
        int firstRow = partial ? 4 : 0;
        int lastRow = partial ? 20 : ROWS;
        StringBuilder sb = new StringBuilder(96 * 1024);
        for (int row = firstRow; row < lastRow; row++) {
            sb.append("\033[").append(row + 1).append(";1H");
            for (int col = 0; col < COLUMNS; col++) {
                long h = mix(SEED ^ (frameIndex * 0x9E3779B97F4A7C15L)
                    ^ ((long) (row * COLUMNS + col) * 0xD6E8FEB86659FD93L));
                int fr = (int) ((h >>> 16) & 0xFF);
                int fg = (int) ((h >>> 8) & 0xFF);
                int fb = (int) (h & 0xFF);
                int br = 1 + (int) ((h >>> 40) & 0xFF) % 254;
                int bg = 1 + (int) ((h >>> 32) & 0xFF) % 254;
                int bb = 1 + (int) ((h >>> 24) & 0xFF) % 254;
                sb.append("\033[38;2;").append(fr).append(';').append(fg).append(';').append(fb).append('m');
                sb.append("\033[48;2;").append(br).append(';').append(bg).append(';').append(bb).append('m');
                sb.append(CHARS.charAt((int) ((h >>> 48) % CHARS.length())));
            }
        }
        return sb.toString();
    }

    static long mix(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    // -------------------------------------------------------------- equivalence

    static void runEquiv(FrameSet set, TerminalRenderer rendererA, TerminalRenderer rendererB,
                         int width, int height, String mutation) {
        Bitmap bitmapA = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap bitmapB = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvasA = new Canvas(bitmapA);
        Canvas canvasB = new Canvas(bitmapB);
        bitmapA.eraseColor(0xFF000000);
        bitmapB.eraseColor(0xFF000000);
        int[] pixelsA = new int[width * height];
        int[] pixelsB = new int[width * height];

        int differingFrames = 0;
        int firstFrame = -1;
        int firstPixel = -1;
        long firstDiffCount = -1;
        long totalDiffPixels = 0;
        long skippedTotal = 0;
        long visitedCellsTotal = 0;
        long visitedRowsTotal = 0;
        long drawRectTotal = 0;
        long drawTextTotal = 0;
        TerminalRenderFrame previous = null;

        for (int i = 0; i < set.frames.length; i++) {
            TerminalRenderFrame frame = set.frames[i];
            rendererA.render(frame, canvasA);
            if (previous == null) rendererB.render(frame, canvasB);
            else rendererB.render(frame, canvasB, true, previous);
            skippedTotal += rendererB.getLastSkippedRowCount();
            TerminalRenderStepMetrics.Snapshot metrics = rendererB.getAndResetRenderStepDelta();
            visitedCellsTotal += metrics.visitedCells;
            visitedRowsTotal += metrics.visitedRows;
            drawRectTotal += metrics.drawRectCalls;
            drawTextTotal += metrics.drawTextRunCalls;

            bitmapA.getPixels(pixelsA, 0, width, 0, 0, width, height);
            bitmapB.getPixels(pixelsB, 0, width, 0, 0, width, height);
            if (!Arrays.equals(pixelsA, pixelsB)) {
                long diff = 0;
                int first = -1;
                for (int p = 0; p < pixelsA.length; p++) {
                    if (pixelsA[p] != pixelsB[p]) {
                        diff++;
                        if (first < 0) first = p;
                    }
                }
                differingFrames++;
                totalDiffPixels += diff;
                if (firstFrame < 0) {
                    firstFrame = i;
                    firstPixel = first;
                    firstDiffCount = diff;
                }
            }
            previous = frame;
        }

        String finalHash = pixelHash(pixelsA);
        boolean mutationMode = !"none".equals(mutation);
        boolean mismatched = differingFrames > 0;
        String result;
        int rc;
        if (mutationMode) {
            result = mismatched ? "MISMATCH" : "NO_MISMATCH";
            rc = mismatched ? 0 : 3;
        } else {
            result = mismatched ? "MISMATCH" : "OK";
            rc = mismatched ? 3 : 0;
        }
        System.out.println("EQUIV\tworkload=" + WORKLOAD + "\tframes=" + set.frames.length
            + "\tresult=" + result
            + "\tdiffering_frames=" + differingFrames
            + "\tfirst_frame=" + firstFrame
            + "\tfirst_pixel=" + firstPixel
            + "\tfirst_diff_pixels=" + firstDiffCount
            + "\ttotal_diff_pixels=" + totalDiffPixels
            + "\tskipped_rows=" + skippedTotal
            + "\tvisited_rows=" + visitedRowsTotal
            + "\tvisited_cells=" + visitedCellsTotal
            + "\tdraw_rects=" + drawRectTotal
            + "\tdraw_text_runs=" + drawTextTotal
            + "\tfinal_pixel_hash=" + finalHash
            + "\tmutation=" + mutation);
        System.out.flush();
        System.exit(rc);
    }

    // ------------------------------------------------------------------ measure

    static void runMeasure(FrameSet set, TerminalRenderer rendererA, TerminalRenderer rendererB,
                           int width, int height, int rounds) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        int[] pixels = new int[width * height];

        // Warm both paths four times; numbers are not recorded. JIT/font-cache
        // and CPU-frequency ramp effects otherwise contaminate the first block.
        for (int w = 0; w < 4; w++) {
            warm(rendererA, set.frames, canvas, bitmap);
            warm(rendererB, set.frames, canvas, bitmap);
        }

        String workload = WORKLOAD;
        int block = 0;
        for (int round = 1; round <= rounds; round++) {
            String[] order = {"A", "B", "B", "A"};
            for (String leg : order) {
                TerminalRenderer renderer = "A".equals(leg) ? rendererA : rendererB;
                bitmap.eraseColor(0xFF000000);
                TerminalRenderFrame previous = null;
                long cpuStart = ProcCpu.processCpuNanos();
                long wallStart = System.nanoTime();
                long renderCpu = 0;
                for (int i = 0; i < set.frames.length; i++) {
                    TerminalRenderFrame frame = set.frames[i];
                    long t0 = ProcCpu.processCpuNanos();
                    if ("A".equals(leg) || previous == null) renderer.render(frame, canvas);
                    else renderer.render(frame, canvas, true, previous);
                    long t1 = ProcCpu.processCpuNanos();
                    renderCpu += t1 - t0;
                    previous = frame;
                }
                long wallEnd = System.nanoTime();
                long cpuEnd = ProcCpu.processCpuNanos();
                TerminalRenderStepMetrics.Snapshot metrics = renderer.getAndResetRenderStepDelta();
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
                block++;
                System.out.println("BLOCK\tworkload=" + workload + "\tround=" + round
                    + "\tleg=" + leg + "\tindex=" + block
                    + "\tframes=" + set.frames.length
                    + "\trender_cpu_nanos=" + renderCpu
                    + "\tblock_cpu_nanos=" + (cpuEnd - cpuStart)
                    + "\twall_nanos=" + (wallEnd - wallStart)
                    + "\tskipped_rows=" + metrics.skippedRows
                    + "\tvisited_rows=" + metrics.visitedRows
                    + "\tvisited_cells=" + metrics.visitedCells
                    + "\tdraw_rects=" + metrics.drawRectCalls
                    + "\tdraw_text_runs=" + metrics.drawTextRunCalls
                    + "\tpaint_setup_nanos=" + metrics.paintSetupNanos
                    + "\tdraw_rect_nanos=" + metrics.drawRectNanos
                    + "\tdraw_text_nanos=" + metrics.drawTextNanos
                    + "\tfinal_pixel_hash=" + pixelHash(pixels));
            }
        }
        System.out.println("MEASURE_DONE\tworkload=" + workload + "\tblocks=" + block
            + "\tframes=" + set.frames.length + "\trounds=" + rounds);
        System.out.flush();
    }

    // ------------------------------------------------------------------- paired

    /**
     * Frame-interleaved differential: for every frame both legs render the same
     * frame back-to-back on separate retained bitmaps, alternating which leg
     * goes first. The process CPU clock wraps each individual render, so the
     * comparison shares the same thermal/frequency state instead of comparing
     * blocks seconds apart. This is the robustness cross-check for the ABBA
     * block numbers on a noisy phone.
     */
    static void runPaired(FrameSet set, TerminalRenderer rendererA, TerminalRenderer rendererB,
                          int width, int height, int passes) {
        Bitmap bitmapA = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap bitmapB = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvasA = new Canvas(bitmapA);
        Canvas canvasB = new Canvas(bitmapB);
        int[] pixelsA = new int[width * height];
        int[] pixelsB = new int[width * height];
        long cpuA = 0;
        long cpuB = 0;
        long skippedRows = 0;
        long cellsA = 0;
        long cellsB = 0;
        long rectsA = 0;
        long rectsB = 0;
        long textA = 0;
        long textB = 0;
        boolean pixelMatch = true;

        for (int pass = 1; pass <= passes; pass++) {
            bitmapA.eraseColor(0xFF000000);
            bitmapB.eraseColor(0xFF000000);
            TerminalRenderFrame previous = null;
            for (int i = 0; i < set.frames.length; i++) {
                TerminalRenderFrame frame = set.frames[i];
                if ((i & 1) == 0) {
                    cpuA += timeFull(rendererA, frame, canvasA);
                    cpuB += timeSkip(rendererB, frame, canvasB, previous);
                } else {
                    cpuB += timeSkip(rendererB, frame, canvasB, previous);
                    cpuA += timeFull(rendererA, frame, canvasA);
                }
                skippedRows += rendererB.getLastSkippedRowCount();
                previous = frame;
            }
            bitmapA.getPixels(pixelsA, 0, width, 0, 0, width, height);
            bitmapB.getPixels(pixelsB, 0, width, 0, 0, width, height);
            if (!Arrays.equals(pixelsA, pixelsB)) pixelMatch = false;

            TerminalRenderStepMetrics.Snapshot ma = rendererA.getAndResetRenderStepDelta();
            TerminalRenderStepMetrics.Snapshot mb = rendererB.getAndResetRenderStepDelta();
            cellsA += ma.visitedCells;
            cellsB += mb.visitedCells;
            rectsA += ma.drawRectCalls;
            rectsB += mb.drawRectCalls;
            textA += ma.drawTextRunCalls;
            textB += mb.drawTextRunCalls;
            System.out.println("PAIRED_PASS\tworkload=" + WORKLOAD + "\tpass=" + pass
                + "\tframes=" + set.frames.length
                + "\tcpu_a_nanos=" + cpuA + "\tcpu_b_nanos=" + cpuB
                + "\tratio_so_far=" + (cpuA > 0 ? String.format(Locale.ROOT, "%.6f", (double) cpuB / cpuA) : "nan")
                + "\tpixel_match=" + (pixelMatch ? "1" : "0"));
        }
        double ratio = cpuA > 0 ? (double) cpuB / cpuA : Double.NaN;
        System.out.println("PAIRED\tworkload=" + WORKLOAD + "\tframes=" + set.frames.length
            + "\tpasses=" + passes
            + "\tcpu_a_nanos=" + cpuA + "\tcpu_b_nanos=" + cpuB
            + "\tratio_b_over_a=" + String.format(Locale.ROOT, "%.6f", ratio)
            + "\tskipped_rows=" + skippedRows
            + "\tvisited_cells_a=" + cellsA + "\tvisited_cells_b=" + cellsB
            + "\tdraw_rects_a=" + rectsA + "\tdraw_rects_b=" + rectsB
            + "\tdraw_text_a=" + textA + "\tdraw_text_b=" + textB
            + "\tpixel_match=" + (pixelMatch ? "1" : "0")
            + "\tfinal_pixel_hash=" + pixelHash(pixelsA));
        System.out.flush();
        System.exit(pixelMatch ? 0 : 3);
    }

    static long timeFull(TerminalRenderer renderer, TerminalRenderFrame frame, Canvas canvas) {
        long t0 = ProcCpu.processCpuNanos();
        renderer.render(frame, canvas);
        return ProcCpu.processCpuNanos() - t0;
    }

    static long timeSkip(TerminalRenderer renderer, TerminalRenderFrame frame, Canvas canvas,
                         TerminalRenderFrame previous) {
        long t0 = ProcCpu.processCpuNanos();
        if (previous == null) renderer.render(frame, canvas);
        else renderer.render(frame, canvas, true, previous);
        return ProcCpu.processCpuNanos() - t0;
    }

    static void warm(TerminalRenderer renderer, TerminalRenderFrame[] frames, Canvas canvas, Bitmap bitmap) {
        bitmap.eraseColor(0xFF000000);
        TerminalRenderFrame previous = null;
        for (TerminalRenderFrame frame : frames) {
            if (previous == null) renderer.render(frame, canvas);
            else renderer.render(frame, canvas, true, previous);
            previous = frame;
        }
        renderer.getAndResetRenderStepDelta();
    }

    // ------------------------------------------------------------------ helpers

    static String pixelHash(int[] pixels) {
        long h1 = 0xCBF29CE484222325L;
        long h2 = 0x84222325CBF29CE4L;
        for (int value : pixels) {
            h1 ^= value;
            h1 *= 0x100000001B3L;
            h2 ^= Integer.rotateLeft(value, 13) ^ 0x9E3779B9;
            h2 *= 0x100000001B3L;
        }
        return String.format(Locale.ROOT, "%016x%016x", h1, h2);
    }

    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }

    // ------------------------------------------------------------------- stubs

    static final class NullOutput extends TerminalOutput {
        @Override public void write(byte[] data, int offset, int count) { }
        @Override public void titleChanged(String oldTitle, String newTitle) { }
        @Override public void onCopyTextToClipboard(String text) { }
        @Override public void onPasteTextFromClipboard() { }
        @Override public void onBell() { }
        @Override public void onColorsChanged() { }
    }

    static final class NullClient implements TerminalSessionClient {
        @Override public void onTextChanged(TerminalSession changedSession) { }
        @Override public void onTitleChanged(TerminalSession changedSession) { }
        @Override public void onSessionFinished(TerminalSession finishedSession) { }
        @Override public void onCopyTextToClipboard(TerminalSession session, String text) { }
        @Override public void onPasteTextFromClipboard(TerminalSession session) { }
        @Override public void onBell(TerminalSession session) { }
        @Override public void onColorsChanged(TerminalSession session) { }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public void setTerminalShellPid(TerminalSession session, int pid) { }
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) { }
        @Override public void logWarn(String tag, String message) { }
        @Override public void logInfo(String tag, String message) { }
        @Override public void logDebug(String tag, String message) { }
        @Override public void logVerbose(String tag, String message) { }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { }
        @Override public void logStackTrace(String tag, Exception e) { }
    }
}
