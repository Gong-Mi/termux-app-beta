package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Typeface;

import com.termux.view.TerminalRenderFrame;
import com.termux.view.TerminalRenderer;
import com.termux.view.TerminalRendererCand;
import com.termux.view.TerminalRendererCandBroken;
import com.termux.view.TerminalRenderStepMetrics;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Paint-state differential candidate (leg C) against the frozen baseline (leg A).
 *
 * <p>Both classes come from the same dex: {@code TerminalRenderer} is the
 * frozen production class and {@code TerminalRendererCand} is an isolated copy
 * of the same source with the five unconditional Paint setters in
 * {@code drawTextRun} replaced by value-differential helpers. The copy is
 * renamed inside the same package, so the two implementations are distinct
 * classes in one process — the pixel gate compares two different code paths,
 * not a class against itself.</p>
 *
 * <p>Modes:</p>
 * <ul>
 *   <li>{@code equiv}: render every frame with A and C into two retained
 *       bitmaps, compare the full pixel readback with {@link Arrays#equals}
 *       frame by frame. With {@code --mutation broken-bold-guard} leg C is the
 *       targeted negative control (bold changes without a setter call), which
 *       must be reported as MISMATCH wherever bold actually changes.</li>
 *   <li>{@code abba}: A,C,C,A blocks, process CPU around every render call.</li>
 *   <li>{@code paired}: per-frame back-to-back A/C (alternating order) with
 *       per-pass pixel comparison — the drift-resistant cross-check.</li>
 * </ul>
 *
 * <p>Both legs are full redraws ({@code render(frame, canvas)}); the candidate
 * change is inside {@code drawTextRun} and independent of the clean-row skip
 * path. CPU numbers are software-Bitmap rasterization, not GPU/RenderThread.</p>
 */
public final class PaintLegs {

    static final String TEXT_RENDERER = "com.termux.view.TerminalRenderer";
    static final String CAND_RENDERER = "com.termux.view.TerminalRendererCand";
    static final String BROKEN_RENDERER = "com.termux.view.TerminalRendererCandBroken";

    static String WORKLOAD = "unset";

    // -------------------------------------------------------------- leg model

    interface Leg {
        String label();

        String className();

        void render(TerminalRenderFrame frame, Canvas canvas);

        float fontWidth();

        int lineSpacing();

        TerminalRenderStepMetrics.Snapshot drainMetrics();

        default void resetPaintCounters() { }

        default Map<String, Long> paintCounters() { return Collections.emptyMap(); }

        /** Loader identity of the implementation class (proof the legs are distinct). */
        default String implLoader() { return String.valueOf(getClass().getClassLoader()); }
    }

    static final class BaselineLeg implements Leg {
        final TerminalRenderer renderer;

        BaselineLeg(TerminalRenderer renderer) { this.renderer = renderer; }

        public String label() { return "A"; }

        public String className() { return renderer.getClass().getName(); }

        public void render(TerminalRenderFrame frame, Canvas canvas) { renderer.render(frame, canvas); }

        public float fontWidth() { return renderer.getFontWidth(); }

        public int lineSpacing() { return renderer.getFontLineSpacing(); }

        public TerminalRenderStepMetrics.Snapshot drainMetrics() { return renderer.getAndResetRenderStepDelta(); }
    }

    static final class CandidateLeg implements Leg {
        final TerminalRendererCand renderer;

        CandidateLeg(TerminalRendererCand renderer) { this.renderer = renderer; }

        public String label() { return "C"; }

        public String className() { return renderer.getClass().getName(); }

        public void render(TerminalRenderFrame frame, Canvas canvas) { renderer.render(frame, canvas); }

        public float fontWidth() { return renderer.getFontWidth(); }

        public int lineSpacing() { return renderer.getFontLineSpacing(); }

        public TerminalRenderStepMetrics.Snapshot drainMetrics() {
            return renderer.getAndResetRenderStepDelta();
        }

        @Override public void resetPaintCounters() { renderer.labPaintReset(); }

        @Override public Map<String, Long> paintCounters() { return parse(renderer.labPaintReport()); }
    }

    static final class BrokenLeg implements Leg {
        final TerminalRendererCandBroken renderer;

        BrokenLeg(TerminalRendererCandBroken renderer) { this.renderer = renderer; }

        public String label() { return "X"; }

        public String className() { return renderer.getClass().getName(); }

        public void render(TerminalRenderFrame frame, Canvas canvas) { renderer.render(frame, canvas); }

        public float fontWidth() { return renderer.getFontWidth(); }

        public int lineSpacing() { return renderer.getFontLineSpacing(); }

        public TerminalRenderStepMetrics.Snapshot drainMetrics() {
            return renderer.getAndResetRenderStepDelta();
        }

        @Override public void resetPaintCounters() { renderer.labPaintReset(); }

        @Override public Map<String, Long> paintCounters() { return parse(renderer.labPaintReport()); }
    }

    // ------------------------------------------------------------------- main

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
        if (!"full".equals(workload) && !"mixed".equals(workload) && !"full-attrs".equals(workload))
            throw new IllegalArgumentException("workload must be full|mixed|full-attrs");
        if (!"equiv".equals(mode) && !"abba".equals(mode) && !"paired".equals(mode))
            throw new IllegalArgumentException("mode must be equiv|abba|paired");
        if (!"none".equals(mutation) && !"broken-bold-guard".equals(mutation))
            throw new IllegalArgumentException("mutation must be none|broken-bold-guard");
        WORKLOAD = workload;

        ProcCpu.loadNative(cpuLib);
        System.out.println("RUNTIME\tjava_vm=" + System.getProperty("java.vm.name")
            + "\tjava_vm_version=" + System.getProperty("java.vm.version")
            + "\tandroid_release=" + android.os.Build.VERSION.RELEASE
            + "\tandroid_sdk=" + android.os.Build.VERSION.SDK_INT
            + "\tabi=" + android.os.Build.SUPPORTED_ABIS[0]
            + "\tfingerprint=" + android.os.Build.FINGERPRINT
            + "\tcpu_source=" + ProcCpu.source()
            + "\tmax_memory=" + Runtime.getRuntime().maxMemory()
            + "\tprocessors=" + Runtime.getRuntime().availableProcessors());
        System.out.println("PAINT_HARNESS\tmode=" + mode + "\tworkload=" + workload
            + "\tframes=" + frames + "\trounds=" + rounds + "\tpasses=" + passes
            + "\tmutation=" + mutation);

        Typeface typeface = Typeface.createFromFile(fontPath);
        BaselineLeg legA = new BaselineLeg(new TerminalRenderer(LocalArtRender.TEXT_SIZE, typeface));
        Leg legC = "broken-bold-guard".equals(mutation)
            ? new BrokenLeg(new TerminalRendererCandBroken(LocalArtRender.TEXT_SIZE, typeface))
            : new CandidateLeg(new TerminalRendererCand(LocalArtRender.TEXT_SIZE, typeface));

        // The gate is only meaningful if the two legs are different classes from
        // the same dex, configured with identical metrics.
        System.out.println("PAINT_CLASSES\tsame_class="
            + (legA.className().equals(legC.className()) ? "1" : "0")
            + "\tclass_a=" + legA.className() + "\tclass_c=" + legC.className()
            + "\tloader_a=" + legA.implLoader() + "\tloader_c=" + legC.implLoader());
        if (legA.className().equals(legC.className())) {
            System.out.println("PAINT_ERROR\treason=legs-resolved-to-the-same-class");
            System.out.flush();
            System.exit(4);
        }

        int width = (int) Math.ceil(LocalArtRender.COLUMNS * legA.fontWidth());
        int height = LocalArtRender.ROWS * legA.lineSpacing() + 8;
        System.out.println("PAINT_GEOMETRY\tcolumns=" + LocalArtRender.COLUMNS
            + "\trows=" + LocalArtRender.ROWS + "\ttext_size=" + LocalArtRender.TEXT_SIZE
            + "\tfont_a=" + String.format(Locale.ROOT, "%.6f", legA.fontWidth())
            + "\tfont_c=" + String.format(Locale.ROOT, "%.6f", legC.fontWidth())
            + "\tline_spacing_a=" + legA.lineSpacing() + "\tline_spacing_c=" + legC.lineSpacing()
            + "\tbitmap=" + width + "x" + height + "\tfont=" + fontPath);
        if (legA.fontWidth() != legC.fontWidth() || legA.lineSpacing() != legC.lineSpacing()) {
            System.out.println("PAINT_ERROR\treason=geometry-differs-between-legs");
            System.out.flush();
            System.exit(4);
        }

        TerminalEmulator emulator = new TerminalEmulator(new LocalArtRender.NullOutput(),
            LocalArtRender.COLUMNS, LocalArtRender.ROWS, (int) legA.fontWidth(), legA.lineSpacing(),
            2000, new LocalArtRender.NullClient());
        LocalArtRender.FrameSet set = LocalArtRender.buildFrames(emulator, workload, frames);
        System.out.println("WORKLOAD\tname=" + workload + "\tframes=" + set.frames.length
            + "\tbytes=" + set.totalBytes + "\tsha256=" + set.sha256
            + "\tbuild_wall_nanos=" + set.buildWallNanos);

        int rc;
        if ("equiv".equals(mode)) rc = runEquiv(set, legA, legC, width, height, mutation);
        else if ("abba".equals(mode)) rc = runAbba(set, legA, legC, width, height, rounds);
        else rc = runPaired(set, legA, legC, width, height, passes);
        System.out.flush();
        System.exit(rc);
    }

    // ------------------------------------------------------------ equivalence

    /**
     * Per-frame full readback comparison. {@code mutation} flips the expected
     * outcome: a negative control that is *not* detected is the failure.
     */
    static int runEquiv(LocalArtRender.FrameSet set, Leg a, Leg c, int width, int height,
                        String mutation) {
        Bitmap bitmapA = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap bitmapC = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvasA = new Canvas(bitmapA);
        Canvas canvasC = new Canvas(bitmapC);
        bitmapA.eraseColor(0xFF000000);
        bitmapC.eraseColor(0xFF000000);
        int[] pixelsA = new int[width * height];
        int[] pixelsC = new int[width * height];

        c.resetPaintCounters();
        a.drainMetrics();
        c.drainMetrics();

        int differingFrames = 0;
        int firstFrame = -1;
        int firstPixel = -1;
        long firstDiffCount = -1;
        long totalDiffPixels = 0;

        for (int i = 0; i < set.frames.length; i++) {
            TerminalRenderFrame frame = set.frames[i];
            a.render(frame, canvasA);
            c.render(frame, canvasC);
            bitmapA.getPixels(pixelsA, 0, width, 0, 0, width, height);
            bitmapC.getPixels(pixelsC, 0, width, 0, 0, width, height);
            if (!Arrays.equals(pixelsA, pixelsC)) {
                long diff = 0;
                int first = -1;
                for (int p = 0; p < pixelsA.length; p++) {
                    if (pixelsA[p] != pixelsC[p]) {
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
        }

        TerminalRenderStepMetrics.Snapshot metricsC = c.drainMetrics();
        Map<String, Long> counters = new LinkedHashMap<String, Long>(c.paintCounters());
        boolean mismatched = differingFrames > 0;
        boolean mutationMode = !"none".equals(mutation);
        String result;
        int rc;
        if (mutationMode) {
            result = mismatched ? "MISMATCH" : "NO_MISMATCH";
            rc = mismatched ? 0 : 3;
        } else {
            result = mismatched ? "MISMATCH" : "OK";
            rc = mismatched ? 3 : 0;
        }
        System.out.println("PAINT_EQUIV\tworkload=" + WORKLOAD + "\tframes=" + set.frames.length
            + "\tleg_a=" + a.className() + "\tleg_c=" + c.className()
            + "\tresult=" + result
            + "\tdiffering_frames=" + differingFrames
            + "\tfirst_frame=" + firstFrame + "\tfirst_pixel=" + firstPixel
            + "\tfirst_diff_pixels=" + firstDiffCount + "\ttotal_diff_pixels=" + totalDiffPixels
            + "\tfinal_pixel_hash=" + LocalArtRender.pixelHash(pixelsA)
            + "\tmutation=" + mutation);
        StringBuilder sb = new StringBuilder();
        sb.append("PAINT_COUNTS\tworkload=").append(WORKLOAD)
          .append("\tframes=").append(set.frames.length)
          .append("\tleg_c=").append(c.className());
        for (Map.Entry<String, Long> e : counters.entrySet())
            sb.append('\t').append(e.getKey()).append('=').append(e.getValue());
        sb.append("\tdraw_text_runs=").append(metricsC.drawTextRunCalls)
          .append("\tdraw_rects=").append(metricsC.drawRectCalls)
          .append("\tvisited_cells=").append(metricsC.visitedCells);
        System.out.println(sb);
        return rc;
    }

    // ------------------------------------------------------------------ ABBA

    /**
     * A,C,C,A per round on one shared retained bitmap. Process CPU wraps every
     * individual render call, so the per-round ratio uses the same protocol as
     * the A/B lab. Paint setter counters are drained per C block.
     */
    static int runAbba(LocalArtRender.FrameSet set, Leg a, Leg c, int width, int height, int rounds) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        int[] pixels = new int[width * height];

        // Warm both paths (JIT, font cache, CPU ramp); nothing is recorded.
        for (int w = 0; w < 4; w++) {
            for (Leg leg : new Leg[]{a, c}) {
                bitmap.eraseColor(0xFF000000);
                for (TerminalRenderFrame frame : set.frames) leg.render(frame, canvas);
                leg.drainMetrics();
            }
        }

        String[] order = {"A", "C", "C", "A"};
        int index = 0;
        int badHashes = 0;
        String firstHash = null;
        for (int round = 1; round <= rounds; round++) {
            for (String which : order) {
                Leg leg = "A".equals(which) ? a : c;
                bitmap.eraseColor(0xFF000000);
                leg.resetPaintCounters();
                leg.drainMetrics();
                long cpuStart = ProcCpu.processCpuNanos();
                long wallStart = System.nanoTime();
                long renderCpu = 0;
                for (TerminalRenderFrame frame : set.frames) {
                    long t0 = ProcCpu.processCpuNanos();
                    leg.render(frame, canvas);
                    renderCpu += ProcCpu.processCpuNanos() - t0;
                }
                long wallEnd = System.nanoTime();
                long cpuEnd = ProcCpu.processCpuNanos();
                TerminalRenderStepMetrics.Snapshot metrics = leg.drainMetrics();
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
                String hash = LocalArtRender.pixelHash(pixels);
                if (firstHash == null) firstHash = hash;
                else if (!firstHash.equals(hash)) badHashes++;
                index++;
                StringBuilder sb = new StringBuilder();
                sb.append("PAINT_BLOCK\tworkload=").append(WORKLOAD)
                  .append("\tround=").append(round)
                  .append("\tleg=").append(which)
                  .append("\tindex=").append(index)
                  .append("\tframes=").append(set.frames.length)
                  .append("\trender_cpu_nanos=").append(renderCpu)
                  .append("\tblock_cpu_nanos=").append(cpuEnd - cpuStart)
                  .append("\twall_nanos=").append(wallEnd - wallStart)
                  .append("\tvisited_cells=").append(metrics.visitedCells)
                  .append("\tdraw_text_runs=").append(metrics.drawTextRunCalls)
                  .append("\tdraw_rects=").append(metrics.drawRectCalls)
                  .append("\tskipped_rows=").append(metrics.skippedRows)
                  .append("\tfinal_pixel_hash=").append(hash);
                for (Map.Entry<String, Long> e : leg.paintCounters().entrySet())
                    sb.append('\t').append(e.getKey()).append('=').append(e.getValue());
                System.out.println(sb);
            }
        }
        System.out.println("PAINT_ABBA\tworkload=" + WORKLOAD + "\tblocks=" + index
            + "\trounds=" + rounds + "\tframes=" + set.frames.length
            + "\tdistinct_hash_mismatches=" + badHashes
            + "\tfinal_pixel_hash=" + firstHash);
        return badHashes == 0 ? 0 : 3;
    }

    // ---------------------------------------------------------------- paired

    /**
     * Frame-interleaved A vs C: both legs render the same frame back to back on
     * their own retained bitmap, alternating which goes first, with the process
     * CPU clock wrapped around each individual render. Used to cross-check the
     * ABBA ratio against frequency/thermal drift, and to prove the two legs end
     * every pass with identical pixels.
     */
    static int runPaired(LocalArtRender.FrameSet set, Leg a, Leg c, int width, int height,
                         int passes) {
        Bitmap bitmapA = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Bitmap bitmapC = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvasA = new Canvas(bitmapA);
        Canvas canvasC = new Canvas(bitmapC);
        int[] pixelsA = new int[width * height];
        int[] pixelsC = new int[width * height];

        // Warm-up, unrecorded.
        for (int w = 0; w < 4; w++) {
            bitmapA.eraseColor(0xFF000000);
            bitmapC.eraseColor(0xFF000000);
            for (TerminalRenderFrame frame : set.frames) {
                a.render(frame, canvasA);
                c.render(frame, canvasC);
            }
            a.drainMetrics();
            c.drainMetrics();
        }

        long cpuA = 0;
        long cpuC = 0;
        boolean pixelMatch = true;
        c.resetPaintCounters();

        for (int pass = 1; pass <= passes; pass++) {
            bitmapA.eraseColor(0xFF000000);
            bitmapC.eraseColor(0xFF000000);
            for (int i = 0; i < set.frames.length; i++) {
                TerminalRenderFrame frame = set.frames[i];
                if ((i & 1) == 0) {
                    cpuA += timeRender(a, frame, canvasA);
                    cpuC += timeRender(c, frame, canvasC);
                } else {
                    cpuC += timeRender(c, frame, canvasC);
                    cpuA += timeRender(a, frame, canvasA);
                }
            }
            bitmapA.getPixels(pixelsA, 0, width, 0, 0, width, height);
            bitmapC.getPixels(pixelsC, 0, width, 0, 0, width, height);
            if (!Arrays.equals(pixelsA, pixelsC)) pixelMatch = false;
            System.out.println("PAINT_PAIRED_PASS\tworkload=" + WORKLOAD + "\tpass=" + pass
                + "\tframes=" + set.frames.length
                + "\tcpu_a_nanos=" + cpuA + "\tcpu_c_nanos=" + cpuC
                + "\tratio_so_far=" + String.format(Locale.ROOT, "%.6f", cpuA > 0 ? (double) cpuC / cpuA : Double.NaN)
                + "\tpixel_match=" + (pixelMatch ? "1" : "0"));
        }
        System.out.println("PAINT_PAIRED\tworkload=" + WORKLOAD + "\tframes=" + set.frames.length
            + "\tpasses=" + passes
            + "\tcpu_a_nanos=" + cpuA + "\tcpu_c_nanos=" + cpuC
            + "\tratio_c_over_a=" + String.format(Locale.ROOT, "%.6f", cpuA > 0 ? (double) cpuC / cpuA : Double.NaN)
            + "\tpixel_match=" + (pixelMatch ? "1" : "0")
            + "\tfinal_pixel_hash=" + LocalArtRender.pixelHash(pixelsA));
        return pixelMatch ? 0 : 3;
    }

    static long timeRender(Leg leg, TerminalRenderFrame frame, Canvas canvas) {
        long t0 = ProcCpu.processCpuNanos();
        leg.render(frame, canvas);
        return ProcCpu.processCpuNanos() - t0;
    }

    // ---------------------------------------------------------------- helpers

    /** Parse a tab-separated k=v report into an ordered map (digits only). */
    static Map<String, Long> parse(String report) {
        Map<String, Long> out = new LinkedHashMap<String, Long>();
        if (report == null) return out;
        for (String token : report.split("\t")) {
            int eq = token.indexOf('=');
            if (eq <= 0) continue;
            try {
                out.put(token.substring(0, eq), Long.parseLong(token.substring(eq + 1)));
            } catch (NumberFormatException ignored) {
                // non-numeric field: not a counter
            }
        }
        return out;
    }
}
