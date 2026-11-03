package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

import com.termux.view.TerminalRenderFrame;
import com.termux.view.TerminalRenderer;
import com.termux.view.TerminalRenderStepMetrics;

import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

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
    static final String CJK_CHARS = "界中文混排测试终端渲染字符宽度表";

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
        if (!"full".equals(workload) && !"mixed".equals(workload)
                && !"full-uniform".equals(workload) && !"full-rowstyle".equals(workload)
                && !"full-attrs".equals(workload))
            throw new IllegalArgumentException(
                "workload must be full|mixed|full-uniform|full-rowstyle|full-attrs");
        if (!"equiv".equals(mode) && !"measure".equals(mode) && !"paired".equals(mode)
                && !"stages".equals(mode))
            throw new IllegalArgumentException("mode must be equiv|measure|paired|stages");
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

        // Glyph-advance uniformity of the pinned font: TerminalRenderer derives
        // mFontWidth from 'X' and rescales any run whose measured advance differs
        // by >1%. A proportional font therefore sends nearly every cell through
        // the canvas.scale() path; this line makes that visible in the evidence.
        Paint probePaint = new Paint();
        probePaint.setTypeface(typeface);
        probePaint.setAntiAlias(true);
        probePaint.setTextSize(TEXT_SIZE);
        int matchingChars = 0;
        StringBuilder matching = new StringBuilder();
        for (int i = 0; i < CHARS.length(); i++) {
            float advance = probePaint.measureText(CHARS.substring(i, i + 1));
            if (Math.abs(advance / renderer.getFontWidth() - 1f) <= 0.01f) {
                matchingChars++;
                if (matching.length() < 24) matching.append(CHARS.charAt(i));
            }
        }
        System.out.println("FONT_ADVANCES\tfont=" + fontPath
            + "\tworkload_chars=" + CHARS.length()
            + "\tchars_matching_cell_width=" + matchingChars
            + "\tmatching=\"" + matching + "\""
            + "\tmonospace=" + (matchingChars == CHARS.length() ? "1" : "0"));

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
        } else if ("stages".equals(mode)) {
            runStages(set, rendererA, new TerminalRenderer(TEXT_SIZE, typeface), width, height, passes);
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
        boolean uniformStyle = "full-uniform".equals(workload) || "full-rowstyle".equals(workload);
        // full-uniform also pins the glyph to 'X': mFontWidth is measureText("X"),
        // so its advance always matches one cell and the renderer's
        // fontWidthMismatch split never fires. full-rowstyle keeps the random
        // glyph mix and relies on a truly monospace face for the same effect.
        boolean sameGlyph = "full-uniform".equals(workload);
        boolean attrs = "full-attrs".equals(workload);
        int firstRow = partial ? 4 : 0;
        int lastRow = partial ? 20 : ROWS;
        StringBuilder sb = new StringBuilder(96 * 1024);
        for (int row = firstRow; row < lastRow; row++) {
            sb.append("\033[").append(row + 1).append(";1H");
            for (int col = 0; col < COLUMNS; col++) {
                long h = mix(SEED ^ (frameIndex * 0x9E3779B97F4A7C15L)
                    ^ ((long) (row * COLUMNS + col) * 0xD6E8FEB86659FD93L));
                // full-uniform: one style per row so the renderer emits one run for
                // the whole row (80 glyphs per drawTextRun) instead of one run per
                // cell. Group-count control for the per-call vs per-glyph question.
                long style = uniformStyle
                    ? mix(SEED ^ (frameIndex * 0x94D049BB133111EBL) ^ ((long) row * 0xBF58476D1CE4E5B9L))
                    : h;
                int fr = (int) ((style >>> 16) & 0xFF);
                int fg = (int) ((style >>> 8) & 0xFF);
                int fb = (int) (style & 0xFF);
                int br = 1 + (int) ((style >>> 40) & 0xFF) % 254;
                int bg = 1 + (int) ((style >>> 32) & 0xFF) % 254;
                int bb = 1 + (int) ((style >>> 24) & 0xFF) % 254;
                // full-attrs: reset + a deterministic attribute mix per cell, so the
                // renderer's text flags (bold/underline/italic/strike), its dim and
                // inverse color paths, and the INVISIBLE skip all churn every cell.
                if (attrs) appendAttrSgr(sb, h);
                sb.append("\033[38;2;").append(fr).append(';').append(fg).append(';').append(fb).append('m');
                sb.append("\033[48;2;").append(br).append(';').append(bg).append(';').append(bb).append('m');
                final String glyphChars = "cjk".equals(workload) ? CJK_CHARS : CHARS;
                sb.append(sameGlyph ? 'X' : glyphChars.charAt((int) ((h >>> 48) % glyphChars.length())));
            }
        }
        return sb.toString();
    }

    /**
     * Per-cell SGR attribute churn for the full-attrs workload.
     *
     * <p>Bit 0..5 of the cell hash select bold/dim/italic/underline/inverse/
     * strike-through; a 1-in-64 cell is INVISIBLE (conceal), which is the only
     * case where the renderer skips the whole glyph block and therefore never
     * applies the text Paint flags at all. Colors are still per-cell truecolor,
     * so this workload keeps the same 1,920 runs/frame as full.</p>
     */
    static void appendAttrSgr(StringBuilder sb, long hash) {
        sb.append("\033[0m");
        if ((hash & 0x01L) != 0) sb.append("\033[1m");
        if ((hash & 0x02L) != 0) sb.append("\033[2m");
        if ((hash & 0x04L) != 0) sb.append("\033[3m");
        if ((hash & 0x08L) != 0) sb.append("\033[4m");
        if ((hash & 0x10L) != 0) sb.append("\033[7m");
        if ((hash & 0x20L) != 0) sb.append("\033[9m");
        if (((hash >>> 40) & 0x3FL) == 0x3FL) sb.append("\033[8m");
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

    // ------------------------------------------------------------------- stages

    /**
     * Phase decomposition of a single {@code render()} call, measured on an
     * isolated instrumented copy of TerminalRenderer (the production source and
     * the frozen baseline copy are untouched). The instrumented class exposes
     * {@code labReset()} / {@code labReport()} (reflection, so these harness
     * sources still compile against the unmodified baseline tree). Both the
     * baseline and the instrumented renderer draw every frame onto their own
     * retained bitmap and the full pixel readback is compared per frame:
     * instrumentation must not change output. Process CPU wraps each render
     * (whole-call cost), while System.nanoTime deltas inside the instrumented
     * copy attribute that cost to phases. Clock-pair overhead is calibrated in
     * the same loop so sub-microsecond phases can be read honestly.
     */
    static void runStages(FrameSet set, TerminalRenderer rendererRef, TerminalRenderer rendererInst,
                          int width, int height, int passes) throws Exception {
        Method labReset;
        Method labReport;
        try {
            labReset = rendererInst.getClass().getMethod("labReset");
            labReport = rendererInst.getClass().getMethod("labReport");
        } catch (NoSuchMethodException e) {
            System.out.println("STAGES_ERROR\treason=instrumented-renderer-missing-lab-hooks\tclass="
                + rendererInst.getClass().getName());
            System.out.flush();
            System.exit(4);
            return;
        }

        Bitmap bitmapRef = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap bitmapInst = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvasRef = new Canvas(bitmapRef);
        Canvas canvasInst = new Canvas(bitmapInst);
        int[] pixelsRef = new int[width * height];
        int[] pixelsInst = new int[width * height];

        // Warm both legs (JIT, font cache, CPU ramp); nothing is recorded.
        for (int w = 0; w < 4; w++) {
            bitmapRef.eraseColor(0xFF000000);
            bitmapInst.eraseColor(0xFF000000);
            for (TerminalRenderFrame frame : set.frames) {
                rendererRef.render(frame, canvasRef);
                rendererInst.render(frame, canvasInst);
            }
            rendererRef.getAndResetRenderStepDelta();
            rendererInst.getAndResetRenderStepDelta();
        }

        // Cost of one System.nanoTime() pair in this exact process/JIT state.
        final int clockIterations = 50000;
        long clockStart = System.nanoTime();
        for (int i = 0; i < clockIterations; i++) {
            long a = System.nanoTime();
            long b = System.nanoTime();
            CLOCK_SINK += b - a;
        }
        double clockPairNanos = (System.nanoTime() - clockStart) / (double) clockIterations;

        Map<String, Long> totals = new LinkedHashMap<String, Long>();
        long cpuRef = 0;
        long cpuInst = 0;
        int pixelMismatchFrames = 0;

        for (int pass = 1; pass <= passes; pass++) {
            bitmapRef.eraseColor(0xFF000000);
            bitmapInst.eraseColor(0xFF000000);
            for (int i = 0; i < set.frames.length; i++) {
                TerminalRenderFrame frame = set.frames[i];
                long refNanos;
                long instNanos;
                String report;
                if ((i & 1) == 0) {
                    refNanos = timeRenderFull(rendererRef, frame, canvasRef);
                    labReset.invoke(rendererInst);
                    instNanos = timeRenderFull(rendererInst, frame, canvasInst);
                    report = (String) labReport.invoke(rendererInst);
                } else {
                    labReset.invoke(rendererInst);
                    instNanos = timeRenderFull(rendererInst, frame, canvasInst);
                    report = (String) labReport.invoke(rendererInst);
                    refNanos = timeRenderFull(rendererRef, frame, canvasRef);
                }
                cpuRef += refNanos;
                cpuInst += instNanos;
                accumulateReport(totals, report);

                bitmapRef.getPixels(pixelsRef, 0, width, 0, 0, width, height);
                bitmapInst.getPixels(pixelsInst, 0, width, 0, 0, width, height);
                boolean equal = Arrays.equals(pixelsRef, pixelsInst);
                if (!equal) pixelMismatchFrames++;
                System.out.println("STAGE_FRAME\tworkload=" + WORKLOAD + "\tpass=" + pass
                    + "\tframe=" + i + "\tcpu_ref_nanos=" + refNanos
                    + "\tcpu_inst_nanos=" + instNanos + "\tpixels_equal=" + (equal ? "1" : "0")
                    + "\t" + report);
            }
        }

        long drawCall = get(totals, "draw_call_nanos");
        long paint = get(totals, "paint_nanos");
        long paintFlags = get(totals, "paint_flags_nanos");
        long rectBg = get(totals, "rect_bg_nanos");
        long rectCursor = get(totals, "rect_cursor_nanos");
        long glyph = get(totals, "glyph_nanos");
        long rowBody = get(totals, "row_body_nanos");
        long policy = get(totals, "policy_nanos");
        long rowSetup = get(totals, "row_setup_nanos");
        long scan = rowBody - drawCall;
        long drawOther = drawCall - (paint + paintFlags + rectBg + rectCursor + glyph);
        long rowsVisited = get(totals, "rows_visited");
        long rowsSkipped = get(totals, "rows_skipped");
        long drawCalls = get(totals, "draw_calls");
        // Every System.nanoTime() pair costs ~100 ns in this process. The
        // instrumented copy takes 2 pairs per visited row (policy, row setup),
        // 1 per skipped row, 1 per cell (advance lookup) and 5 per draw call
        // (call site + paint flags + bg rect + cursor rect + glyph). Those pairs
        // sit inside the intervals they measure, so the raw buckets are inflated
        // by that amount; the estimate is printed and subtracted for a
        // corrected view.
        long cells = get(totals, "cells");
        long pairsEstimated = 2 * rowsVisited + rowsSkipped + cells + 5 * drawCalls;
        long overheadEst = (long) (clockPairNanos * pairsEstimated);
        long phaseSum = policy + rowSetup + rowBody;

        System.out.println("STAGES\tworkload=" + WORKLOAD + "\tpasses=" + passes
            + "\tframes=" + set.frames.length + "\tcpu_ref_nanos=" + cpuRef
            + "\tcpu_inst_nanos=" + cpuInst
            + "\tprobe_ratio=" + String.format(Locale.ROOT, "%.6f", cpuRef > 0 ? (double) cpuInst / cpuRef : Double.NaN)
            + "\tphase_sum_nanos=" + phaseSum
            + "\tphase_sum_corrected_nanos=" + (phaseSum - overheadEst)
            + "\tclock_overhead_est_nanos=" + overheadEst
            + "\tclock_pairs=" + pairsEstimated
            + "\tresidual_nanos=" + (cpuInst - phaseSum)
            + "\tclock_pair_nanos=" + String.format(Locale.ROOT, "%.3f", clockPairNanos)
            + "\tpixel_mismatch_frames=" + pixelMismatchFrames
            + "\tframes_total=" + (passes * set.frames.length));

        phaseLine("policy", policy, rowsVisited + rowsSkipped, cpuInst, rowsSkipped + " skipped rows");
        phaseLine("row_setup", rowSetup, rowsVisited, cpuInst, rowsVisited + " rows");
        phaseLine("scan_runs", scan, cells, cpuInst, cells + " cells");
        phaseLine("draw_call", drawCall, drawCalls, cpuInst, drawCalls + " calls");
        phaseLine("draw_paint_setup", paint, drawCalls, cpuInst, "palette+effects+scale");
        phaseLine("draw_paint_flags", paintFlags, drawCalls, cpuInst,
            "setFakeBold/Underline/Skew/Strike/Color");
        phaseLine("draw_rect_bg", rectBg, get(totals, "rect_bg_calls"), cpuInst,
            get(totals, "rect_bg_calls") + " drawRect");
        phaseLine("draw_rect_cursor", rectCursor, get(totals, "rect_cursor_calls"), cpuInst,
            get(totals, "rect_cursor_calls") + " drawRect");
        phaseLine("draw_glyph", glyph, drawCalls, cpuInst, get(totals, "glyph_chars") + " chars");
        phaseLine("draw_other", drawOther, drawCalls, cpuInst, "restore/misc inside drawTextRun");
        phaseLine("projection_runs", get(totals, "projection_nanos"),
            get(totals, "runs_cursor") + get(totals, "runs_selection"), cpuInst,
            get(totals, "runs_cursor") + " cursor runs + " + get(totals, "runs_selection") + " selection runs");

        System.out.println("STAGES_COUNTS\tworkload=" + WORKLOAD
            + "\trows_visited=" + get(totals, "rows_visited")
            + "\trows_skipped=" + get(totals, "rows_skipped")
            + "\tcells=" + get(totals, "cells")
            + "\tdraw_calls=" + get(totals, "draw_calls")
            + "\trect_bg_calls=" + get(totals, "rect_bg_calls")
            + "\trect_cursor_calls=" + get(totals, "rect_cursor_calls")
            + "\tglyph_chars=" + get(totals, "glyph_chars")
            + "\tglyph_columns=" + get(totals, "glyph_columns")
            + "\tmeasure_lookups=" + get(totals, "measure_lookups")
            + "\tmeasure_ascii=" + get(totals, "measure_ascii")
            + "\tmeasure_bmp_hits=" + get(totals, "measure_bmp_hits")
            + "\tmeasure_bmp_misses=" + get(totals, "measure_bmp_misses")
            + "\tmeasure_supp=" + get(totals, "measure_supp")
            + "\tsplits_style=" + get(totals, "splits_style")
            + "\tsplits_cursor=" + get(totals, "splits_cursor")
            + "\tsplits_selection=" + get(totals, "splits_selection")
            + "\tsplits_font_width=" + get(totals, "splits_font_width")
            + "\tselection_cells=" + get(totals, "selection_cells"));
        System.out.flush();
        System.exit(pixelMismatchFrames == 0 ? 0 : 3);
    }

    static volatile long CLOCK_SINK;

    static long timeRenderFull(TerminalRenderer renderer, TerminalRenderFrame frame, Canvas canvas) {
        long t0 = ProcCpu.processCpuNanos();
        renderer.render(frame, canvas);
        return ProcCpu.processCpuNanos() - t0;
    }

    static void phaseLine(String name, long nanos, long occurrences, long total, String count) {
        System.out.println("STAGES_PHASE\tname=" + name
            + "\tnanos=" + nanos
            + "\toccurrences=" + occurrences
            + "\tns_each=" + String.format(Locale.ROOT, "%.1f",
                occurrences > 0 ? (double) nanos / occurrences : Double.NaN)
            + "\tshare=" + String.format(Locale.ROOT, "%.6f", total > 0 ? (double) nanos / total : Double.NaN)
            + "\tcount=" + count);
    }

    static long get(Map<String, Long> map, String key) {
        Long value = map.get(key);
        return value == null ? 0L : value;
    }

    static void accumulateReport(Map<String, Long> totals, String report) {
        if (report == null) return;
        for (String token : report.split("\t")) {
            int eq = token.indexOf('=');
            if (eq <= 0) continue;
            String key = token.substring(0, eq);
            long value;
            try {
                value = Long.parseLong(token.substring(eq + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            Long old = totals.get(key);
            totals.put(key, old == null ? value : old + value);
        }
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
