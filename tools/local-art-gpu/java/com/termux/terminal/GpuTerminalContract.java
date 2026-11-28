package com.termux.terminal;

import android.graphics.Canvas;
import android.graphics.HardwareRenderer;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.view.Surface;

import com.termux.view.TerminalRenderFrame;
import com.termux.view.TerminalRenderer;
import com.termux.view.TerminalRenderStepMetrics;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Offscreen HardwareRenderer -> ImageReader GPU contract for the real Termux
 * TerminalRenderer.
 *
 * <p>Nothing is shown on screen: an {@link ImageReader} (RGBA_8888) supplies the
 * producer {@link Surface}, {@link HardwareRenderer#syncAndDraw()} submits the
 * real {@code TerminalRenderer.render(frame, RecordingCanvas)} display list, and
 * the consumer side of the buffer queue is read back with the ImageReader stride
 * honoured. No Activity, no ViewRootImpl, no SurfaceControl, no APK install, no
 * root, and no interaction with a running com.termux process.</p>
 *
 * <p>Gates: (1) the production renderer really ran (step counters + ink);
 * (2) the same frame redrawn is pixel-identical; (3) an acquired snapshot image
 * does not change while a later frame is drawn; (4) selection and cursor
 * overlays change only their own cells; (5) a size change and a surface
 * replacement are observable; (6) ImageReader row stride is honoured;
 * (7) negative controls (no glyphs / wrong frame) are rejected by content
 * assertions, not by crashing.</p>
 */
public final class GpuTerminalContract {

    static final int TEXT_SIZE = 24;
    static final String FONT = "/system/fonts/DroidSansMono.ttf";
    static final long SEED = 0x5EED20261031L;
    static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789#@%&*+=<>?/";

    static int failures = 0;
    static int blockedAt = 0;
    static final StringBuilder gateLog = new StringBuilder();

    public static void main(String[] args) throws Exception {
        // Bare app_process has no zygote font preload; on HyperOS (Android 17) every Typeface use
        // throws "not fully initialized" via a MIUI hook until the system font map is loaded.
        java.lang.reflect.Method loadFonts = Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap");
        loadFonts.setAccessible(true);
        loadFonts.invoke(null);
        int frameCount = 3;
        for (int i = 0; i < args.length; i++) {
            if ("--frames".equals(args[i])) frameCount = Integer.parseInt(args[++i]);
        }

        Typeface typeface = Typeface.createFromFile(FONT);
        TerminalRenderer baseRenderer = new TerminalRenderer(TEXT_SIZE, typeface);

        printRuntime();
        printIdentity();
        printFont(typeface, baseRenderer);

        final int width = (int) Math.ceil(80 * baseRenderer.getFontWidth());
        final int height = 24 * baseRenderer.getFontLineSpacing() + 8;
        System.out.println("GEOMETRY\tcolumns=80\trows=24\ttext_size=" + TEXT_SIZE
            + "\tfont_width=" + fmt(baseRenderer.getFontWidth())
            + "\tline_spacing=" + baseRenderer.getFontLineSpacing()
            + "\tsurface=" + width + "x" + height + "\tfont=" + FONT);

        // ---- phase A: production frames at the natural terminal size ----
        TerminalEmulator emu = new TerminalEmulator(new NullOutput(), 80, 24,
            (int) baseRenderer.getFontWidth(), baseRenderer.getFontLineSpacing(), 2000, new NullClient());
        TerminalRenderFrame[] frames = buildFrames(emu, 80, 24, frameCount);
        System.out.println("WORKLOAD\tframes=" + frames.length
            + "\tcols=80\trows=24\tmode=full-truecolor");

        TerminalRenderFrame cursorOn = null, cursorOff = null;
        {
            // Cursor variant pair from the same content: move the cursor into the
            // middle of the screen, then capture the model with the blink state on
            // and off. Only cursorVisible differs between the two frames.
            synchronized (emu) {
                byte[] move = "\033[5;10H".getBytes("US-ASCII");
                emu.append(move, move.length);
                emu.setCursorBlinkingEnabled(true);
                emu.setCursorBlinkState(true);
                cursorOn = new TerminalRenderFrame(new TerminalModelFrame(emu, 0, null, 0), -1, -1, -1, -1);
                emu.setCursorBlinkState(false);
                cursorOff = new TerminalRenderFrame(new TerminalModelFrame(emu, 0, null, 0), -1, -1, -1, -1);
                emu.setCursorBlinkState(true);
            }
            System.out.println("CURSOR\tvisible=" + cursorOn.cursorVisible
                + "\thidden=" + cursorOff.cursorVisible
                + "\trow=" + cursorOn.cursorRow + "\tcol=" + cursorOn.cursorCol);
        }
        // Same emulator state as the cursor pair, so the only difference from
        // plainCurrent is the selection rectangle itself.
        TerminalRenderFrame plainCurrent = new TerminalRenderFrame(
            new TerminalModelFrame(emu, 0, null, 0), -1, -1, -1, -1);
        TerminalRenderFrame selectionFrame = new TerminalRenderFrame(
            new TerminalModelFrame(emu, 0, null, 0), 0, 0, 9, 2);

        // Blank screen, cursor hidden: the "wrong frame / no glyphs" control.
        TerminalEmulator blankEmu = new TerminalEmulator(new NullOutput(), 80, 24,
            (int) baseRenderer.getFontWidth(), baseRenderer.getFontLineSpacing(), 2000, new NullClient());
        TerminalRenderFrame blankFrame;
        synchronized (blankEmu) {
            blankEmu.setCursorBlinkingEnabled(true);
            blankEmu.setCursorBlinkState(false);
            blankFrame = new TerminalRenderFrame(new TerminalModelFrame(blankEmu, 0, null, 0), -1, -1, -1, -1);
        }

        int bg = frames[0].colorAt(TextStyle.COLOR_INDEX_BACKGROUND);
        int fg = frames[0].colorAt(TextStyle.COLOR_INDEX_FOREGROUND);
        System.out.println("PALETTE\tbg=#" + Integer.toHexString(bg) + "\tfg=#" + Integer.toHexString(fg));

        Rig rigA = null;
        try {
            rigA = new Rig(baseRenderer, width, height, 4, 0xFF000000);
        } catch (Throwable t) {
            blocked("rig-create-80x24", t);
            return;
        }
        Readback rbA = null, rbA2 = null, rbB = null;
        try {
            // ---- G1: production renderer ran on the hardware surface ----
            DrawResult d0 = rigA.drawFrame(frames[0]);
            rbA = rigA.awaitAndRead(4000);
            gate("hw_surface_available", rbA != null, "surface=" + width + "x" + height
                + " image=" + (rbA == null ? "none" : rbA.w + "x" + rbA.h));
            if (rbA == null) { blocked("readback-first-frame", null); return; }

            boolean statusOk = d0.status == HardwareRenderer.SYNC_OK;
            boolean countersOk = d0.steps != null && d0.steps.visitedCells == 80L * 24L
                && d0.steps.visitedRows == 24 && d0.steps.drawTextRunCalls >= 1900
                && d0.steps.drawRectCalls >= 1900;
            gate("recording_canvas_hardware", d0.canvasHw,
                "RecordingCanvas.isHardwareAccelerated=" + d0.canvasHw);
            gate("sync_and_draw_ok", statusOk,
                "status=" + statusName(d0.status) + " draw_ms=" + d0.ms + " image_wait_ms=" + d0.waitMs);
            gate("production_renderer_executed", countersOk,
                "visited_rows=" + d0.steps.visitedRows + " visited_cells=" + d0.steps.visitedCells
                + " draw_text_runs=" + d0.steps.drawTextRunCalls + " draw_rects=" + d0.steps.drawRectCalls
                + " glyph_measures=" + d0.steps.glyphMeasureCalls);
            gate("production_ink_present", rbA.ink > 500 && rbA.distinct > 50,
                "ink=" + rbA.ink + " distinct_colors=" + rbA.distinct + " hash=" + rbA.hashHex());
            System.out.println("REC\tframe0\t" + rbA + "\tstride_padded=" + (rbA.rowStride != rbA.w * 4));

            // A uniform-black production frame makes missing GLYPHS observable;
            // random colored backgrounds alone cannot certify text rasterization.
            int markerBand = 2 * baseRenderer.getFontLineSpacing() + 8;
            TerminalEmulator markerEmu = new TerminalEmulator(new NullOutput(), 80, 24,
                (int) baseRenderer.getFontWidth(), baseRenderer.getFontLineSpacing(), 2000, new NullClient());
            byte[] markerBytes = "\033[?25l\033[0m\033[HART GPU GLYPH 0123456789".getBytes("US-ASCII");
            markerEmu.append(markerBytes, markerBytes.length);
            TerminalRenderFrame markerFrame = new TerminalRenderFrame(new TerminalModelFrame(markerEmu, 0, null, 0), -1, -1, -1, -1);
            rigA.drawFrame(markerFrame);
            Readback markerImage = rigA.awaitAndRead(4000);
            gate("production_glyph_marker", glyphMarkerValid(markerImage, markerBand),
                "uniform_black_background marker_ink=" + (markerImage == null ? -1 : markerImage.ink));
            rigA.drawFrame(blankFrame);
            Readback markerBlank = rigA.awaitAndRead(4000);
            gate("negctl_production_glyph_absence", markerBlank != null && !glyphMarkerValid(markerBlank, markerBand),
                "blank_production_frame_rejected=" + (markerBlank != null && !glyphMarkerValid(markerBlank, markerBand)));
            Readback oracleFixture = new Readback();
            oracleFixture.w = 80; oracleFixture.h = 80; oracleFixture.pixels = new int[80 * 80];
            Arrays.fill(oracleFixture.pixels, 0xff000000);
            boolean rejectBlank = !glyphMarkerValid(oracleFixture, 24);
            Arrays.fill(oracleFixture.pixels, 0, 80 * 24, 0xffffffff);
            boolean rejectFill = !glyphMarkerValid(oracleFixture, 24);
            Arrays.fill(oracleFixture.pixels, 0xff000000);
            for (int y = 2; y < 16; ++y) for (int x = 2; x < 31; ++x)
                if (x % 3 != 0) oracleFixture.pixels[y * 80 + x] = 0xffffffff;
            boolean acceptGlyphLike = glyphMarkerValid(oracleFixture, 24);
            oracleFixture.pixels[60 * 80 + 3] = 0xffffffff;
            boolean rejectLeak = !glyphMarkerValid(oracleFixture, 24);
            gate("glyph_oracle_selftest", rejectBlank && rejectFill && acceptGlyphLike && rejectLeak,
                "reject_blank=" + rejectBlank + " reject_fill=" + rejectFill + " accept_structure=" + acceptGlyphLike + " reject_leak=" + rejectLeak);

            // ---- G2: same frame redrawn must be bit-identical ----
            DrawResult d1 = rigA.drawFrame(frames[0]);
            rbA2 = rigA.awaitAndRead(4000);
            gate("redraw_same_frame_identical", rbA2 != null && Arrays.equals(rbA.pixels, rbA2.pixels),
                "draw1=" + (rbA2 == null ? "no-image" : rbA2.hashHex())
                + " draw0=" + rbA.hashHex()
                + " diff_pixels=" + (rbA2 == null ? -1 : countDiff(rbA.pixels, rbA2.pixels))
                + " status=" + statusName(d1.status));

            // ---- G3: an acquired snapshot must not change under a later draw ----
            int[] heldSnapshot = rbA.pixels.clone();
            String heldHash = rbA.hashHex();
            Image held = rigA.lastImage;
            rigA.lastImage = null; // detach: a following acquire must not close the held snapshot
            DrawResult d2 = rigA.drawFrame(frames[1]);
            rbB = rigA.awaitAndRead(4000);
            Readback heldReread = Rig.readExisting(held, bg);
            boolean heldStable = heldReread != null && Arrays.equals(heldSnapshot, heldReread.pixels);
            gate("held_snapshot_immutable", heldStable && rbB != null && !rbB.hashHex().equals(heldHash),
                "held_hash_before=" + heldHash + " held_hash_after=" + (heldReread == null ? "gone" : heldReread.hashHex())
                + " next_frame_hash=" + (rbB == null ? "no-image" : rbB.hashHex())
                + " next_frame_changed=" + (rbB != null && !rbB.hashHex().equals(heldHash))
                + " status=" + statusName(d2.status));
            if (held != null) { held.close(); rigA.lastImage = null; }

            // ---- G4: selection overlay confined to the selection rectangle ----
            DrawResult dp = rigA.drawFrame(plainCurrent);
            Readback rbPlain = rigA.awaitAndRead(4000);
            DrawResult ds = rigA.drawFrame(selectionFrame);
            Readback rbSel = rigA.awaitAndRead(4000);
            long selDiff = (rbSel == null || rbPlain == null) ? -1 : countDiff(rbPlain.pixels, rbSel.pixels);
            int fontAscent = (int) Math.ceil(paintAscent(baseRenderer));
            int lineSpacing = baseRenderer.getFontLineSpacing();
            int topOffset = lineSpacing + fontAscent;
            int fx0 = (int) Math.floor(0 * baseRenderer.getFontWidth()) - 2;
            int fx1 = (int) Math.ceil(10 * baseRenderer.getFontWidth()) + 2;
            int fy0 = topOffset + 0 * lineSpacing - 2;
            int fy1 = topOffset + 3 * lineSpacing + 2;
            // A terminal selection covers row Y1..Y2: rows strictly inside the
            // range are selected to end-of-line, only the last row stops at X2.
            long outside = (rbSel == null || rbPlain == null) ? -1
                : countDiffOutsideSelection(rbPlain.pixels, rbSel.pixels, width,
                    topOffset, lineSpacing, fx1);
            StringBuilder probe = new StringBuilder();
            if (rbSel != null) {
                int[] pts = {10, 10, 400, 200, 700, 400, 1100, 690};
                for (int i = 0; i < pts.length; i += 2) {
                    int idx = pts[i + 1] * width + pts[i];
                    probe.append(" p(").append(pts[i]).append(',').append(pts[i + 1]).append(")=")
                        .append(String.format(Locale.ROOT, "%08x/%08x", rbPlain.pixels[idx], rbSel.pixels[idx]));
                }
            }
            gate("selection_overlay_scoped", selDiff > 0 && outside == 0,
                "diff_pixels=" + selDiff + " diff_outside_selection=" + outside
                + " bounds_px=[" + fx0 + "," + fy0 + "," + fx1 + "," + fy1 + "]"
                + " selection_cells=[0,0,9,2] status=" + statusName(ds.status) + probe);

            // ---- G5: cursor overlay confined to the cursor cell ----
            Readback rbCurOn = null, rbCurOff = null;
            DrawResult dc1 = rigA.drawFrame(cursorOn);
            rbCurOn = rigA.awaitAndRead(4000);
            DrawResult dc2 = rigA.drawFrame(cursorOff);
            rbCurOff = rigA.awaitAndRead(4000);
            long curDiff = (rbCurOn == null || rbCurOff == null) ? -1
                : countDiff(rbCurOn.pixels, rbCurOff.pixels);
            int cx0 = (int) Math.floor(cursorOn.cursorCol * baseRenderer.getFontWidth()) - 2;
            int cx1 = (int) Math.ceil((cursorOn.cursorCol + 1) * baseRenderer.getFontWidth()) + 2;
            int cy0 = topOffset + (cursorOn.cursorRow - cursorOn.topRow) * lineSpacing - 2;
            int cy1 = topOffset + (cursorOn.cursorRow - cursorOn.topRow + 1) * lineSpacing + 2;
            long curOutside = (rbCurOn == null || rbCurOff == null) ? -1
                : countDiffOutside(rbCurOn.pixels, rbCurOff.pixels, width, cx0, cy0, cx1, cy1);
            gate("cursor_overlay_scoped", rbCurOn != null && rbCurOff != null
                    && !rbCurOn.hashHex().equals(rbCurOff.hashHex()) && curDiff > 0 && curOutside == 0,
                "diff_pixels=" + curDiff + " diff_outside_cursor_cell=" + curOutside
                + " cell=" + cursorOn.cursorRow + ":" + cursorOn.cursorCol
                + " status=" + statusName(dc1.status) + "/" + statusName(dc2.status));

            // ---- G6: negative control on the production-size surface ----
            DrawResult dBlank = rigA.drawFrame(blankFrame);
            Readback rbBlank = rigA.awaitAndRead(4000);
            boolean rejected = rbBlank != null && rbBlank.ink == 0
                && !rbBlank.hashHex().equals(rbA.hashHex());
            gate("negctl_blank_frame_rejected", rejected,
                "expected=REJECT-by-content observed=" + (rejected ? "REJECT" : "ACCEPT")
                + " ink=" + (rbBlank == null ? -1 : rbBlank.ink)
                + " blank_hash=" + (rbBlank == null ? "no-image" : rbBlank.hashHex())
                + " content_hash=" + rbA.hashHex() + " status=" + statusName(dBlank.status));

            System.out.println("THREADS_AFTER_DRAW\t" + threadSummary());
            System.out.println("MAPS_AFTER_DRAW\t" + mapsSummary());
        } finally {
            if (rigA != null) rigA.close();
        }

        // ---- phase B: tiny rect+glyph pilot and the empty-node control ----
        TerminalRenderer pilotRenderer = new TerminalRenderer(TEXT_SIZE, typeface);
        Rig pilot = null;
        try {
            pilot = new Rig(pilotRenderer, 200, 64, 3, 0xFF000000);
        } catch (Throwable t) {
            blocked("rig-create-pilot", t);
            return;
        }
        try {
            final Typeface tf = typeface;
            DrawResult dg = pilot.draw(new Rig.Painter() {
                public void paint(Canvas c) {
                    Paint p = new Paint();
                    p.setTypeface(tf);
                    p.setTextSize(32f);
                    p.setAntiAlias(true);
                    p.setColor(0xFFF0DC3C);
                    char[] glyphs = "HWUI".toCharArray();
                    c.drawText(glyphs, 0, glyphs.length, 4, 56, p);
                }
            });
            Readback rbGlyph = pilot.awaitAndRead(4000);
            gate("pilot_glyph_ink", rbGlyph != null && rbGlyph.ink > 20,
                "ink=" + (rbGlyph == null ? -1 : rbGlyph.ink)
                + " distinct=" + (rbGlyph == null ? -1 : rbGlyph.distinct)
                + " canvas_hw=" + dg.canvasHw + " status=" + statusName(dg.status));

            DrawResult de = pilot.draw(new Rig.Painter() {
                public void paint(Canvas c) { }
            });
            Readback rbEmpty = pilot.awaitAndRead(4000);
            boolean emptyRejected = rbEmpty != null && rbEmpty.ink == 0;
            gate("negctl_no_draw_rejected", emptyRejected,
                "expected=REJECT-by-content observed=" + (emptyRejected ? "REJECT" : "ACCEPT")
                + " ink=" + (rbEmpty == null ? -1 : rbEmpty.ink)
                + " status=" + statusName(de.status));
        } finally {
            pilot.close();
        }

        // ---- phase C: size change + surface replacement ----
        TerminalRenderer bigRenderer = new TerminalRenderer(TEXT_SIZE, typeface);
        int w2 = (int) Math.ceil(100 * bigRenderer.getFontWidth());
        int h2 = 30 * bigRenderer.getFontLineSpacing() + 8;
        TerminalEmulator bigEmu = new TerminalEmulator(new NullOutput(), 100, 30,
            (int) bigRenderer.getFontWidth(), bigRenderer.getFontLineSpacing(), 2000, new NullClient());
        TerminalRenderFrame[] bigFrames = buildFrames(bigEmu, 100, 30, 2);
        System.out.println("GEOMETRY2\tcolumns=100\trows=30\tsurface=" + w2 + "x" + h2);

        Rig rigC = null;
        try {
            rigC = new Rig(bigRenderer, w2, h2, 3, 0xFF000000);
        } catch (Throwable t) {
            blocked("rig-create-100x30", t);
            return;
        }
        try {
            DrawResult db = rigC.drawFrame(bigFrames[0]);
            Readback rbBig = rigC.awaitAndRead(4000);
            gate("size_change_100x30", rbBig != null && rbBig.w == w2 && rbBig.h == h2
                    && rbBig.ink > 500 && !rbBig.hashHex().equals(rbA.hashHex()),
                "surface=" + w2 + "x" + h2 + " image=" + (rbBig == null ? "none" : rbBig.w + "x" + rbBig.h)
                + " ink=" + (rbBig == null ? -1 : rbBig.ink) + " status=" + statusName(db.status));

            // Surface replacement: same HardwareRenderer, new ImageReader surface.
            ImageReader oldReader = rigC.reader;
            Surface oldSurface = rigC.surface;
            ImageReader newReader = ImageReader.newInstance(w2, h2, PixelFormat.RGBA_8888, 3);
            System.out.println("SURFACE_SWITCH\tstep=begin\told_queued=" + drain(oldReader)
                + "\tnew_reader=" + newReader.getWidth() + "x" + newReader.getHeight());
            rigC.hr.setSurface(newReader.getSurface());
            System.out.println("SURFACE_SWITCH\tstep=setSurface\tnew_valid=" + newReader.getSurface().isValid());
            DrawResult dsw = rigC.drawFrame(bigFrames[1]);
            Readback rbNew = rigC.awaitFrom(newReader, 4000);
            long oldAfter = oldReader.acquireNextImage() == null ? 0 : 1;
            System.out.println("SURFACE_SWITCH\tstep=after_draw\tnew_image="
                + (rbNew == null ? "none" : rbNew.hashHex())
                + "\told_reader_new_images=" + oldAfter
                + "\told_surface_valid=" + oldSurface.isValid());
            gate("surface_replacement", rbNew != null && oldAfter == 0,
                "new_reader_image=" + (rbNew == null ? "none" : "yes(" + rbNew.w + "x" + rbNew.h + ")")
                + " old_reader_new_images_after_switch=" + oldAfter
                + " status=" + statusName(dsw.status));

            // Second draw on the replaced surface must still work.
            DrawResult dsw2 = rigC.drawFrame(bigFrames[0]);
            Readback rbNew2 = rigC.awaitFrom(newReader, 4000);
            gate("post_switch_redraw", rbNew2 != null,
                "hash=" + (rbNew2 == null ? "no-image" : rbNew2.hashHex())
                + " status=" + statusName(dsw2.status));

            // Old consumer is closed only after the switch completed, and that must not disturb the new one.
            oldReader.close();
            DrawResult dsw3 = rigC.drawFrame(bigFrames[1]);
            Readback rbNew3 = rigC.awaitFrom(newReader, 4000);
            gate("old_reader_close_isolated", rbNew3 != null,
                "hash=" + (rbNew3 == null ? "no-image" : rbNew3.hashHex())
                + " status=" + statusName(dsw3.status));
            newReader.close();
            rigC.reader = null;
        } finally {
            rigC.close();
        }

        // ---- phase D: ImageReader stride contract ----
        TerminalRenderer smallRenderer = new TerminalRenderer(TEXT_SIZE, typeface);
        Rig strideRig = null;
        try {
            strideRig = new Rig(smallRenderer, 641, 97, 3, 0xFF000000);
        } catch (Throwable t) {
            blocked("rig-create-stride", t);
            return;
        }
        try {
            DrawResult dq = strideRig.draw(new Rig.Painter() {
                public void paint(Canvas c) {
                    Paint p = new Paint();
                    p.setColor(0xFFFF0000); c.drawRect(0, 0, 320, 48, p);
                    p.setColor(0xFF00FF00); c.drawRect(321, 0, 641, 48, p);
                    p.setColor(0xFF0000FF); c.drawRect(0, 49, 320, 97, p);
                    p.setColor(0xFFFFFFFF); c.drawRect(321, 49, 641, 97, p);
                }
            });
            Readback rbQ = strideRig.awaitAndRead(4000);
            boolean quadrants = rbQ != null
                && rbQ.pixel(160, 24) == 0xFFFF0000
                && rbQ.pixel(480, 24) == 0xFF00FF00
                && rbQ.pixel(160, 72) == 0xFF0000FF
                && rbQ.pixel(480, 72) == 0xFFFFFFFF;
            long naiveHash = rbQ == null ? 0 : rbQ.naiveHash;
            boolean padded = rbQ != null && rbQ.rowStride != rbQ.w * 4;
            gate("imagereader_stride", quadrants,
                "size=" + (rbQ == null ? "none" : rbQ.w + "x" + rbQ.h)
                + " rowStride=" + (rbQ == null ? -1 : rbQ.rowStride)
                + " pixelStride=" + (rbQ == null ? -1 : rbQ.pixelStride)
                + " stride_padded=" + padded
                + " quadrants_ok=" + quadrants
                + " stride_hash=" + (rbQ == null ? "none" : rbQ.hashHex())
                + " naive_stride_hash=" + String.format(Locale.ROOT, "%016x", naiveHash)
                + " naive_differs=" + (rbQ != null && naiveHash != rbQ.hash)
                + " status=" + statusName(dq.status));
        } finally {
            strideRig.close();
        }

        System.out.println("MAPS_FINAL\t" + mapsSummary());
        System.out.println("GATES\tfailures=" + failures);
        System.out.println("RESULT\t" + (failures == 0 ? "PASS" : "FAIL"));
        System.out.flush();
        System.exit(failures == 0 ? 0 : 3);
    }

    // ------------------------------------------------------------------ printer

    static void gate(String name, boolean ok, String detail) {
        System.out.println("GATE\tname=" + name + "\tresult=" + (ok ? "PASS" : "FAIL") + "\t" + detail);
        gateLog.append(name).append(ok ? ":PASS " : ":FAIL ");
        if (!ok) failures++;
    }

    static void blocked(String stage, Throwable t) {
        blockedAt = 1;
        System.out.println("BLOCKED\tstage=" + stage + (t == null ? "" : "\treason=" + t));
        if (t != null) t.printStackTrace(System.out);
        System.out.println("RESULT\tBLOCKED");
        System.out.flush();
        System.exit(5);
    }

    static String statusName(int s) {
        switch (s) {
            case HardwareRenderer.SYNC_OK: return "SYNC_OK";
            case HardwareRenderer.SYNC_REDRAW_REQUESTED: return "SYNC_REDRAW_REQUESTED";
            case HardwareRenderer.SYNC_LOST_SURFACE_REWARD_IF_FOUND: return "SYNC_LOST_SURFACE";
            case HardwareRenderer.SYNC_CONTEXT_IS_STOPPED: return "SYNC_CONTEXT_IS_STOPPED";
            case HardwareRenderer.SYNC_FRAME_DROPPED: return "SYNC_FRAME_DROPPED";
            default: return "status(" + s + ")";
        }
    }

    static String fmt(float f) {
        return String.format(Locale.ROOT, "%.6f", f);
    }

    static void printRuntime() {
        System.out.println("RUNTIME\tpid=" + android.os.Process.myPid()
            + "\tuid=" + android.os.Process.myUid()
            + "\tvm=" + System.getProperty("java.vm.name")
            + "\tvm_version=" + System.getProperty("java.vm.version")
            + "\tsdk=" + Build.VERSION.SDK_INT
            + "\trelease=" + Build.VERSION.RELEASE
            + "\tabi=" + Build.SUPPORTED_ABIS[0]
            + "\tproduct=" + Build.PRODUCT + "\tdevice=" + Build.DEVICE
            + "\tfingerprint=" + Build.FINGERPRINT
            + "\tmax_memory=" + Runtime.getRuntime().maxMemory()
            + "\tprocessors=" + Runtime.getRuntime().availableProcessors()
            + "\thw_drawing_enabled=" + HardwareRenderer.isDrawingEnabled());
    }

    static void printIdentity() {
        System.out.println("IDENTITY\tselinux=" + readFirstLine("/proc/self/attr/current")
            + "\tcmdline=" + readFirstLine("/proc/self/cmdline").replace('\0', ' ')
            + "\texe=" + readLink("/proc/self/exe")
            + "\tcomm=" + readFirstLine("/proc/self/comm"));
        System.out.println("PROPS\tdebug.hwui.renderer=" + prop("debug.hwui.renderer")
            + "\tro.hardware.egl=" + prop("ro.hardware.egl")
            + "\tro.opengles.version=" + prop("ro.opengles.version")
            + "\tro.board.platform=" + prop("ro.board.platform")
            + "\tro.soc.model=" + prop("ro.soc.model"));
        System.out.println("MAPS_BEFORE\t" + mapsSummary());
    }

    static void printFont(Typeface tf, TerminalRenderer r) {
        Paint p = new Paint();
        p.setTypeface(tf);
        p.setAntiAlias(true);
        p.setTextSize(TEXT_SIZE);
        int matching = 0;
        for (int i = 0; i < CHARS.length(); i++) {
            float adv = p.measureText(CHARS.substring(i, i + 1));
            if (Math.abs(adv / r.getFontWidth() - 1f) <= 0.01f) matching++;
        }
        System.out.println("FONT\tpath=" + FONT + "\tchars=" + CHARS.length()
            + "\tchars_matching_cell=" + matching
            + "\tmonospace=" + (matching == CHARS.length())
            + "\tfont_ascent=" + (int) Math.ceil(p.ascent()));
    }

    static float paintAscent(TerminalRenderer r) {
        Paint p = new Paint();
        p.setTypeface(Typeface.createFromFile(FONT));
        p.setAntiAlias(true);
        p.setTextSize(TEXT_SIZE);
        return p.ascent();
    }

    static String readFirstLine(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String s = br.readLine();
            return s == null ? "" : s.trim();
        } catch (Exception e) {
            return "ERR:" + e.getClass().getSimpleName();
        }
    }

    static String readLink(String path) {
        try {
            return new File(path).getCanonicalPath();
        } catch (Exception e) {
            return "ERR:" + e.getClass().getSimpleName();
        }
    }

    static String prop(String name) {
        try {
            Process pp = Runtime.getRuntime().exec(new String[]{"getprop", name});
            BufferedReader br = new BufferedReader(new InputStreamReader(pp.getInputStream()));
            String line = br.readLine();
            pp.waitFor();
            return line == null ? "" : line.trim();
        } catch (Exception e) {
            return "ERR";
        }
    }

    static String mapsSummary() {
        int total = 0, hwui = 0, mali = 0, egl = 0, gles = 0, vulkan = 0;
        StringBuilder firstMali = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                total++;
                String low = line.toLowerCase(Locale.ROOT);
                if (low.contains("hwui")) hwui++;
                if (low.contains("/dev/mali") || low.contains("libmali")) {
                    mali++;
                    if (firstMali.length() < 200) firstMali.append(line.substring(line.indexOf('/'))).append("; ");
                }
                if (low.contains("libegl")) egl++;
                if (low.contains("libgles")) gles++;
                if (low.contains("vulkan")) vulkan++;
            }
        } catch (Exception e) {
            return "ERR:" + e;
        }
        return "total=" + total + " hwui=" + hwui + " mali=" + mali + " egl=" + egl
            + " gles=" + gles + " vulkan=" + vulkan + " first_mali=" + firstMali;
    }

    static String threadSummary() {
        List<String> names = new ArrayList<>();
        File taskDir = new File("/proc/self/task");
        File[] tasks = taskDir.listFiles();
        int total = tasks == null ? 0 : tasks.length;
        if (tasks != null) {
            for (File t : tasks) {
                String c = readFirstLine(t.getPath() + "/comm");
                if (c.contains("Render") || c.contains("hwui") || c.contains("Hwui")
                    || c.contains("GL") || c.contains("gpu")) names.add(c);
            }
        }
        return "threads=" + total + " gpu_like=" + names;
    }

    // ------------------------------------------------------------------- frames

    static TerminalRenderFrame[] buildFrames(TerminalEmulator emu, int cols, int rows, int count)
            throws Exception {
        TerminalRenderFrame[] out = new TerminalRenderFrame[count];
        TerminalScreenSnapshot previous = null;
        long totalBytes = 0;
        for (int i = 0; i < count; i++) {
            byte[] bytes = generateFrame(i, cols, rows).getBytes("US-ASCII");
            totalBytes += bytes.length;
            synchronized (emu) {
                emu.append(bytes, bytes.length);
                TerminalBuffer screen = emu.getScreen();
                int dirtyCount = screen.getDirtyMutationCount();
                long[] dirtyBits = dirtyCount == 0 ? null : screen.getAndClearDirtyRowBits();
                TerminalModelFrame model = new TerminalModelFrame(emu, 0, dirtyBits, dirtyCount, previous);
                previous = model.screen;
                out[i] = new TerminalRenderFrame(model, -1, -1, -1, -1);
            }
        }
        System.out.println("FRAMEBUILD\tcols=" + cols + "\trows=" + rows + "\tbytes=" + totalBytes);
        return out;
    }

    static String generateFrame(int frameIndex, int cols, int rows) {
        StringBuilder sb = new StringBuilder(cols * rows * 24);
        for (int row = 0; row < rows; row++) {
            sb.append("\033[").append(row + 1).append(";1H");
            for (int col = 0; col < cols; col++) {
                long h = mix(SEED ^ (frameIndex * 0x9E3779B97F4A7C15L)
                    ^ ((long) (row * cols + col) * 0xD6E8FEB86659FD93L));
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

    // ------------------------------------------------------------- pixel utils

    static boolean glyphMarkerValid(Readback image, int bandHeight) {
        if (image == null || image.pixels == null || image.w <= 0 || image.h <= 0) return false;
        int rows = Math.min(bandHeight, image.h);
        long bright = 0, leaked = 0;
        for (int y = 0; y < image.h; ++y) for (int x = 0; x < image.w; ++x) {
            int p = image.pixels[y * image.w + x];
            boolean foreground = ((p >>> 24) & 255) > 200 && ((p >>> 16) & 255) > 200
                && ((p >>> 8) & 255) > 200 && (p & 255) > 200;
            if (foreground) { if (y < rows) ++bright; else ++leaked; }
        }
        return bright > 40 && bright < ((long)image.w * rows) / 4 && leaked == 0;
    }

    static long countDiff(int[] a, int[] b) {
        if (a.length != b.length) return -1;
        long n = 0;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) n++;
        return n;
    }

    /**
     * Outside-region count for the selection overlay: rows 0..1 are selected to
     * end-of-line (terminal selection semantics), row 2 stops at x=xLastCol.
     */
    static long countDiffOutsideSelection(int[] a, int[] b, int w, int topOffset,
                                          int lineSpacing, int xLastCol) {
        if (a.length != b.length) return -1;
        long n = 0;
        int h = a.length / w;
        for (int i = 0; i < a.length; i++) {
            if (a[i] == b[i]) continue;
            int x = i % w, y = i / w;
            int row = Math.floorDiv(y - topOffset, lineSpacing);
            boolean allowed;
            if (row < 0 || row > 2 || y < topOffset - 2 || y > topOffset + 3 * lineSpacing + 2) {
                allowed = false;
            } else if (row <= 1) {
                allowed = true;
            } else {
                allowed = x <= xLastCol;
            }
            if (!allowed) n++;
        }
        return n;
    }

    static long countDiffOutside(int[] a, int[] b, int w, int x0, int y0, int x1, int y1) {
        if (a.length != b.length) return -1;
        long n = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] == b[i]) continue;
            int x = i % w, y = i / w;
            if (x < x0 || x > x1 || y < y0 || y > y1) n++;
        }
        return n;
    }

    static int drain(ImageReader r) {
        int n = 0;
        Image i;
        while ((i = r.acquireNextImage()) != null) { n++; i.close(); }
        return n;
    }

    // -------------------------------------------------------------------- rig

    static final class DrawResult {
        int status;
        long ms;
        long waitMs;
        boolean canvasHw;
        TerminalRenderStepMetrics.Snapshot steps;
    }

    static final class Readback {
        int w, h, rowStride, pixelStride;
        int[] pixels;
        int bg;
        long ink;
        int distinct;
        long hash;
        long naiveHash;

        int pixel(int x, int y) { return pixels[y * w + x]; }

        long hashLong() { return hash; }

        String hashHex() { return String.format(Locale.ROOT, "%016x", hash); }

        public String toString() {
            return "size=" + w + "x" + h + " rowStride=" + rowStride + " pixelStride=" + pixelStride
                + " ink=" + ink + " distinct=" + distinct + " hash=" + hashHex();
        }
    }

    static final class Rig implements AutoCloseable {
        interface Painter { void paint(Canvas c); }

        final int w, h, clearColor;
        final TerminalRenderer renderer;
        ImageReader reader;
        Surface surface;
        final HardwareRenderer hr;
        final RenderNode node;
        Image lastImage;
        int drawCount;

        Rig(TerminalRenderer renderer, int w, int h, int maxImages, int clearColor) {
            this.renderer = renderer;
            this.w = w;
            this.h = h;
            this.clearColor = clearColor;
            this.reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, maxImages);
            this.surface = reader.getSurface();
            this.hr = new HardwareRenderer();
            hr.setName("termux-gpu-contract-" + w + "x" + h);
            hr.setOpaque(true);
            hr.setSurface(surface);
            this.node = new RenderNode("termux-terminal-root");
            node.setPosition(0, 0, w, h);
        }

        DrawResult draw(Painter painter) {
            DrawResult r = new DrawResult();
            RecordingCanvas c = node.beginRecording(w, h);
            r.canvasHw = c.isHardwareAccelerated();
            c.drawColor(clearColor, PorterDuff.Mode.SRC);
            painter.paint(c);
            node.endRecording();
            hr.setContentRoot(node);
            HardwareRenderer.FrameRenderRequest req = hr.createRenderRequest();
            req.setWaitForPresent(false);
            long t0 = System.nanoTime();
            r.status = req.syncAndDraw();
            r.ms = (System.nanoTime() - t0) / 1000000L;
            drawCount++;
            return r;
        }

        DrawResult drawFrame(final TerminalRenderFrame frame) {
            final int bg = frame.colorAt(TextStyle.COLOR_INDEX_BACKGROUND);
            DrawResult r;
            RecordingCanvas c = node.beginRecording(w, h);
            r = new DrawResult();
            r.canvasHw = c.isHardwareAccelerated();
            c.drawColor(bg, PorterDuff.Mode.SRC);
            renderer.render(frame, c);
            r.steps = renderer.getAndResetRenderStepDelta();
            node.endRecording();
            hr.setContentRoot(node);
            HardwareRenderer.FrameRenderRequest req = hr.createRenderRequest();
            req.setWaitForPresent(false);
            long t0 = System.nanoTime();
            r.status = req.syncAndDraw();
            r.ms = (System.nanoTime() - t0) / 1000000L;
            System.out.println("DRAW\t" + w + "x" + h + "\tstatus=" + statusName(r.status)
                + "\tms=" + r.ms + "\tcanvas_hw=" + r.canvasHw
                + "\tvisited_cells=" + (r.steps == null ? -1 : r.steps.visitedCells)
                + "\tdraw_text_runs=" + (r.steps == null ? -1 : r.steps.drawTextRunCalls)
                + "\tdraw_rects=" + (r.steps == null ? -1 : r.steps.drawRectCalls));
            return r;
        }

        Readback awaitAndRead(long timeoutMs) {
            return awaitFrom(reader, timeoutMs);
        }

        Readback awaitFrom(ImageReader r, long timeoutMs) {
            long t0 = System.currentTimeMillis();
            Image img = null;
            while (System.currentTimeMillis() - t0 < timeoutMs) {
                img = r.acquireNextImage();
                if (img != null) break;
                try { Thread.sleep(2); } catch (InterruptedException ignored) { }
            }
            long wait = System.currentTimeMillis() - t0;
            if (img == null) {
                System.out.println("IMG\tNONE\tafter_ms=" + wait);
                return null;
            }
            if (lastImage != null) { lastImage.close(); lastImage = null; }
            lastImage = img;
            Readback rb = readExisting(img, clearColor);
            if (rb != null) {
                System.out.println("IMG\t" + rb + "\twait_ms=" + wait + "\tts=" + img.getTimestamp());
            }
            return rb;
        }

        static Readback readExisting(Image img, int bg) {
            if (img == null) return null;
            try {
                Image.Plane[] planes = img.getPlanes();
                if (planes.length < 1) return null;
                Image.Plane p = planes[0];
                ByteBuffer buf = p.getBuffer();
                Readback rb = new Readback();
                rb.w = img.getWidth();
                rb.h = img.getHeight();
                rb.rowStride = p.getRowStride();
                rb.pixelStride = p.getPixelStride();
                rb.bg = bg;
                rb.pixels = new int[rb.w * rb.h];
                int base = buf.position();
                int limit = buf.limit();
                HashSet<Integer> colors = new HashSet<>();
                long ink = 0;
                long hash = 0xCBF29CE484222325L;
                for (int y = 0; y < rb.h; y++) {
                    int row = base + y * rb.rowStride;
                    for (int x = 0; x < rb.w; x++) {
                        int off = row + x * rb.pixelStride;
                        if (off + 3 >= limit) {
                            rb.pixels[y * rb.w + x] = 0;
                            continue;
                        }
                        int r = buf.get(off) & 0xff;
                        int g = buf.get(off + 1) & 0xff;
                        int b = buf.get(off + 2) & 0xff;
                        int a = buf.get(off + 3) & 0xff;
                        int argb = (a << 24) | (r << 16) | (g << 8) | b;
                        rb.pixels[y * rb.w + x] = argb;
                        if (argb != bg) ink++;
                        if (colors.size() < 8192) colors.add(argb);
                        hash ^= argb & 0xffffffffL;
                        hash *= 0x100000001B3L;
                    }
                }
                rb.ink = ink;
                rb.distinct = colors.size();
                rb.hash = hash;
                // What a caller that ignores rowStride would read: rows packed at 4*w.
                long nh = 0xCBF29CE484222325L;
                int packedRow = rb.w * 4;
                for (int y = 0; y < rb.h; y++) {
                    int row = base + y * packedRow;
                    for (int x = 0; x < rb.w; x++) {
                        int off = row + x * 4;
                        int argb = 0;
                        if (off + 3 < limit) {
                            argb = ((buf.get(off + 3) & 0xff) << 24) | ((buf.get(off) & 0xff) << 16)
                                | ((buf.get(off + 1) & 0xff) << 8) | (buf.get(off + 2) & 0xff);
                        }
                        nh ^= argb & 0xffffffffL;
                        nh *= 0x100000001B3L;
                    }
                }
                rb.naiveHash = nh;
                return rb;
            } catch (Exception e) {
                System.out.println("READBACK_ERR\t" + e);
                return null;
            }
        }

        @Override
        public void close() {
            try {
                if (lastImage != null) { lastImage.close(); lastImage = null; }
            } catch (Throwable ignored) { }
            try { hr.destroy(); } catch (Throwable t) { System.out.println("CLOSE_WARN\thr.destroy=" + t); }
            try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
            try { node.discardDisplayList(); } catch (Throwable ignored) { }
            System.out.println("RIG_CLOSED\t" + w + "x" + h + "\tdraws=" + drawCount);
        }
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
