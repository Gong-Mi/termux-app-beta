package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Typeface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.security.MessageDigest;

/**
 * Cross-fork render bench: feeds the byte-identical pixel-loop-style full-flood
 * workload (same generator as tools/local-art-render) into each fork's own
 * TerminalEmulator + legacy TerminalRenderer, and times full redraws with the
 * process CPU clock. Gate: repeated passes of the same fork must be pixel
 * deterministic; input bytes must match the lab's full workload SHA.
 */
public final class ForkRenderBench {
    static int COLUMNS = 80;
    static int ROWS = 24;
    static final int TEXT_SIZE = 24;
    static final long SEED = 0x5EED20261031L;
    static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789#@%&*+=<>?/";
    static final String LAB_FULL_SHA256 = "61f1d347615ae52158fe6dcc8e7bb1d0ff095af3d7e6a38d3414a31c00bc633b";

    static long mix(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    static String generateFrame(int frameIndex) {
        StringBuilder sb = new StringBuilder(96 * 1024);
        for (int row = 0; row < ROWS; row++) {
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

    static String sha256(byte[] b) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder out = new StringBuilder();
        for (byte x : d) out.append(String.format("%02x", x & 0xff));
        return out.toString();
    }

    static TerminalEmulator newEmulator(TerminalOutput output) throws Exception {
        for (Constructor<?> c : TerminalEmulator.class.getConstructors()) {
            Class<?>[] pt = c.getParameterTypes();
            if (pt.length == 7 && pt[0] == TerminalOutput.class) {
                return (TerminalEmulator) c.newInstance(output(), COLUMNS, ROWS, 8, 16, Integer.valueOf(48), null);
            }
            if (pt.length == 5 && pt[0] == TerminalOutput.class) {
                return (TerminalEmulator) c.newInstance(output(), COLUMNS, ROWS, Integer.valueOf(48), null);
            }
        }
        throw new AssertionError("no supported TerminalEmulator constructor");
    }

    static TerminalOutput output() {
        return new MockOutput();
    }

    static Method findRender(Class<?> cls) {
        // Our fork's frame API first: render(TerminalRenderFrame, Canvas).
        for (Method m : cls.getMethods()) {
            if (!m.getName().equals("render")) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 2 && pt[0].getSimpleName().equals("TerminalRenderFrame") && pt[1] == Canvas.class)
                return m;
        }
        Method best = null;
        for (Method m : cls.getMethods()) {
            if (!m.getName().equals("render")) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length < 3 || pt[0] != TerminalEmulator.class || pt[1] != Canvas.class || pt[2] != int.class)
                continue;
            boolean ok = true;
            for (int i = 3; i < pt.length; i++) {
                if (!(pt[i] == int.class || pt[i] == float.class || pt[i] == boolean.class
                    || pt[i] == android.graphics.Rect.class)) ok = false;
            }
            if (ok && (best == null || pt.length < best.getParameterTypes().length)) best = m;
        }
        if (best == null) throw new AssertionError("no legacy render(emulator, canvas, topRow, ...) method");
        return best;
    }

    static Object[] renderArgs(Method render, TerminalEmulator emulator, Canvas canvas, int width) {
        Class<?>[] pt = render.getParameterTypes();
        Object[] args = new Object[pt.length];
        args[0] = emulator; args[1] = canvas; args[2] = 0;
        boolean seenFloat = false;
        for (int i = 3; i < pt.length; i++) {
            if (pt[i] == int.class) args[i] = seenFloat ? width : -1;
            else if (pt[i] == float.class) { args[i] = 0f; seenFloat = true; }
            else if (pt[i] == boolean.class) args[i] = false;
            else args[i] = null;
        }
        return args;
    }

    static final class OursFrameApi {
        Class<?> modelCls, renderFrameCls, snapshotCls;
        java.lang.reflect.Constructor<?> modelCtor, renderFrameCtor;
        Method dirtyCount, dirtyBits;
        java.lang.reflect.Field screenField;
        void init(Class<?> rendererCls) throws Exception {
            modelCls = Class.forName("com.termux.terminal.TerminalModelFrame");
            renderFrameCls = Class.forName("com.termux.view.TerminalRenderFrame");
            snapshotCls = Class.forName("com.termux.terminal.TerminalScreenSnapshot");
            modelCtor = modelCls.getConstructor(TerminalEmulator.class, int.class, long[].class, int.class, snapshotCls);
            renderFrameCtor = renderFrameCls.getConstructor(modelCls, int.class, int.class, int.class, int.class);
            dirtyCount = TerminalBuffer.class.getDeclaredMethod("getDirtyMutationCount");
            dirtyBits = TerminalBuffer.class.getDeclaredMethod("getAndClearDirtyRowBits");
            dirtyCount.setAccessible(true); dirtyBits.setAccessible(true);
            screenField = modelCls.getField("screen");
        }
        Object[] buildFrame(TerminalEmulator emulator, Object prevScreen) throws Exception {
            TerminalBuffer screen = emulator.getScreen();
            int dc = (Integer) dirtyCount.invoke(screen);
            long[] bits = dc == 0 ? null : (long[]) dirtyBits.invoke(screen);
            Object model = modelCtor.newInstance(emulator, 0, bits, dc, prevScreen);
            Object frame = renderFrameCtor.newInstance(model, -1, -1, -1, -1);
            return new Object[]{frame, screenField.get(model)};
        }
    }

    public static void main(String[] args) throws Exception {
        int frames = 48, passes = 3;
        String cpuLib = null, font = "/system/fonts/Roboto-Regular.ttf";
        boolean checkLabSha = true;
        for (int i = 0; i + 1 < args.length; i++) {
            if ("--frames".equals(args[i])) frames = Integer.parseInt(args[++i]);
            else if ("--passes".equals(args[i])) passes = Integer.parseInt(args[++i]);
            else if ("--cpu-lib".equals(args[i])) cpuLib = args[++i];
            else if ("--font".equals(args[i])) font = args[++i];
            else if ("--cols".equals(args[i])) COLUMNS = Integer.parseInt(args[++i]);
            else if ("--rows".equals(args[i])) ROWS = Integer.parseInt(args[++i]);
            else throw new IllegalArgumentException(args[i]);
        }
        checkLabSha = (COLUMNS == 80 && ROWS == 24);
        ProcCpu.loadNative(cpuLib);

        StringBuilder all = new StringBuilder(frames * 100 * 1024);
        for (int f = 0; f < frames; f++) all.append(generateFrame(f));
        byte[] workload = all.toString().getBytes("UTF-8");
        String workloadSha = sha256(workload);
        System.out.println("WORKLOAD frames=" + frames + " bytes=" + workload.length + " sha256=" + workloadSha);
        if (checkLabSha && frames == 48 && !LAB_FULL_SHA256.equals(workloadSha)) {
            System.out.println("RESULT input-identity FAIL");
            System.exit(3);
        }

        Typeface typeface = Typeface.createFromFile(font);
        Class<?> rendererCls = Class.forName("com.termux.view.TerminalRenderer");
        Method getFontWidth = rendererCls.getMethod("getFontWidth");
        Method getFontLineSpacing = rendererCls.getMethod("getFontLineSpacing");
        Method render = findRender(rendererCls);
        OursFrameApi oursApi = null;
        if (render.getParameterTypes()[0].getSimpleName().equals("TerminalRenderFrame")) {
            oursApi = new OursFrameApi();
            oursApi.init(rendererCls);
        }

        String[][] frameHashes = new String[passes][frames];
        long[] passCpu = new long[passes];
        long[] passRenderOnly = new long[passes];
        int width = 0, height = 0;
        float fontWidth = 0;
        int lineSpacing = 0;

        for (int p = 0; p < passes; p++) {
            TerminalEmulator emulator = newEmulator(output());
            Object renderer = rendererCls.getConstructor(int.class, Typeface.class).newInstance(TEXT_SIZE, typeface);
            fontWidth = (Float) getFontWidth.invoke(renderer);
            lineSpacing = (Integer) getFontLineSpacing.invoke(renderer);
            width = (int) Math.ceil(COLUMNS * fontWidth);
            height = ROWS * lineSpacing + 8;
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(0xFF000000);
            Canvas canvas = new Canvas(bitmap);
            int[] pixels = new int[width * height];
            Object[] renderArgs = oursApi == null ? renderArgs(render, emulator, canvas, width) : null;
            int off = 0;
            long passStart = ProcCpu.processCpuNanos();
            Object prevScreen = null;
            for (int f = 0; f < frames; f++) {
                byte[] fb = generateFrame(f).getBytes("UTF-8");
                emulator.append(fb, fb.length);
                Object[] callArgs;
                if (oursApi != null) {
                    Object[] built;
                    synchronized (emulator) { built = oursApi.buildFrame(emulator, prevScreen); }
                    prevScreen = built[1];
                    callArgs = new Object[]{built[0], canvas};
                } else {
                    renderArgs[0] = emulator;
                    callArgs = renderArgs;
                }
                long c0 = ProcCpu.processCpuNanos();
                render.invoke(renderer, callArgs);
                long c1 = ProcCpu.processCpuNanos();
                passRenderOnly[p] += (c1 - c0);
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
                byte[] pb = new byte[pixels.length * 4];
                for (int i = 0; i < pixels.length; i++) {
                    int v = pixels[i];
                    pb[i * 4] = (byte) v; pb[i * 4 + 1] = (byte) (v >> 8);
                    pb[i * 4 + 2] = (byte) (v >> 16); pb[i * 4 + 3] = (byte) (v >> 24);
                }
                frameHashes[p][f] = sha256(pb);
            }
            passCpu[p] = ProcCpu.processCpuNanos() - passStart;
            System.out.println("PASS p=" + p + " render_cpu_nanos=" + passCpu[p]
                + " render_only_nanos=" + passRenderOnly[p]
                + " per_frame_mean_ns=" + (passCpu[p] / frames)
                + " render_only_per_frame_ns=" + (passRenderOnly[p] / frames));
        }

        boolean deterministic = true;
        for (int f = 0; f < frames; f++) {
            for (int p = 1; p < passes; p++) {
                if (!frameHashes[0][f].equals(frameHashes[p][f])) deterministic = false;
            }
        }
        java.util.Arrays.sort(passCpu);
        long medTotal = passCpu[passes / 2];
        java.util.Arrays.sort(passRenderOnly);
        long medRenderOnly = passRenderOnly[passes / 2];
        System.out.println("OBS font=" + font + " fontWidth=" + fontWidth + " lineSpacing=" + lineSpacing
            + " bitmap=" + width + "x" + height);
        System.out.println("OBS render_method=" + render);
        System.out.println("OBS median_pass_cpu_nanos=" + medTotal
            + " median_per_frame_ns=" + (medTotal / frames)
            + " median_render_only_nanos=" + medRenderOnly
            + " median_render_only_per_frame_ns=" + (medRenderOnly / frames));
        System.out.println("GATE determinism=" + (deterministic ? "PASS" : "FAIL") + " passes=" + passes);
        System.out.println("RESULT fork-render " + (deterministic ? "PASS" : "FAIL"));
        System.out.println("SUMMARY total=1 pass=" + (deterministic ? 1 : 0) + " fail=" + (deterministic ? 0 : 1));
        System.exit(deterministic ? 0 : 3);
    }
}
