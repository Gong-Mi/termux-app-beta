package com.termux.terminal;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.HardwareRenderer;
import android.graphics.Paint;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.FileReader;
import java.nio.ByteBuffer;
import java.util.Locale;

/** Step 0/1: can a bare app_process64 process drive HardwareRenderer -> ImageReader? */
public final class GpuPilot {
    static final String FONT = "/system/fonts/DroidSansMono.ttf";

    public static void main(String[] args) throws Exception {
        // Bare app_process has no zygote font preload; on HyperOS (Android 17) every Typeface use
        // throws "not fully initialized" via a MIUI hook until the system font map is loaded.
        java.lang.reflect.Method loadFonts = Typeface.class.getDeclaredMethod("loadPreinstalledSystemFontMap");
        loadFonts.setAccessible(true);
        loadFonts.invoke(null);
        String mode = args.length > 0 ? args[0] : "pilot";
        int w = 128, h = 64;
        for (int i = 1; i < args.length; i++) {
            if ("--width".equals(args[i])) w = Integer.parseInt(args[++i]);
            if ("--height".equals(args[i])) h = Integer.parseInt(args[++i]);
        }
        System.out.println("RUNTIME\tmode=" + mode + "\tpid=" + android.os.Process.myPid()
            + "\tuid=" + android.os.Process.myUid()
            + "\tprocess=" + (Build.VERSION.SDK_INT >= 33 ? android.app.Application.getProcessName() : "?")
            + "\tvm=" + System.getProperty("java.vm.name")
            + "\tvmver=" + System.getProperty("java.vm.version")
            + "\tsdk=" + Build.VERSION.SDK_INT + "\trelease=" + Build.VERSION.RELEASE
            + "\tabi=" + Build.SUPPORTED_ABIS[0]
            + "\tproduct=" + Build.PRODUCT + "\tdevice=" + Build.DEVICE
            + "\tfingerprint=" + Build.FINGERPRINT
            + "\tmaxmem=" + Runtime.getRuntime().maxMemory()
            + "\tprocs=" + Runtime.getRuntime().availableProcessors()
            + "\tdrawingEnabled=" + HardwareRenderer.isDrawingEnabled());

        if ("runtime".equals(mode)) {
            dumpMaps();
            System.out.println("PROP\t" + "debug.hwui.renderer=" + prop("debug.hwui.renderer")
                + "\tro.hardware.egl=" + prop("ro.hardware.egl")
                + "\tro.opengles.version=" + prop("ro.opengles.version")
                + "\tdebug.egl.hw=" + prop("debug.egl.hw"));
            return;
        }
        if ("glinfo".equals(mode)) {
            EglProbe.run();
            return;
        }

        Typeface tf = Typeface.createFromFile(FONT);
        ImageReader reader = ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 3);
        Surface surface = reader.getSurface();
        System.out.println("SURFACE\t" + w + "x" + h + "\tvalid=" + surface.isValid()
            + "\tformat=" + android.graphics.PixelFormat.RGBA_8888);

        HardwareRenderer hr = new HardwareRenderer();
        hr.setName("gpu-contract-pilot");
        hr.setOpaque(true);
        hr.setSurface(surface);
        System.out.println("HR\tcreated\t" + hr);

        RenderNode node = new RenderNode("root");
        node.setPosition(0, 0, w, h);
        Canvas c = node.beginRecording(w, h);
        System.out.println("CANVAS\thwAccel=" + c.isHardwareAccelerated()
            + "\tclass=" + c.getClass().getName()
            + "\twidth=" + c.getWidth() + "\theight=" + c.getHeight());
        Paint bg = new Paint();
        bg.setColor(Color.rgb(16, 24, 32));
        c.drawRect(0, 0, w, h, bg);
        Paint p = new Paint();
        p.setTypeface(tf);
        p.setTextSize(32f);
        p.setAntiAlias(true);
        p.setColor(Color.rgb(240, 220, 60));
        c.drawRect(4, 4, 44, 28, p);
        char[] glyphs = "HWUI".toCharArray();
        c.drawText(glyphs, 0, glyphs.length, 4, 56, p);
        node.endRecording();
        System.out.println("NODE\thasDisplayList=" + node.hasDisplayList()
            + "\t" + node.getWidth() + "x" + node.getHeight()
            + "\tmem=" + node.computeApproximateMemoryUsage());

        hr.setContentRoot(node);
        HardwareRenderer.FrameRenderRequest req = hr.createRenderRequest();
        req.setWaitForPresent(false);
        long t0 = System.nanoTime();
        int status = req.syncAndDraw();
        long ms = (System.nanoTime() - t0) / 1000000L;
        System.out.println("DRAW\tstatus=" + status + "\tms=" + ms);

        Image img = null;
        long deadline = System.currentTimeMillis() + 4000;
        while (img == null && System.currentTimeMillis() < deadline) {
            img = reader.acquireLatestImage();
            if (img == null) Thread.sleep(10);
        }
        if (img == null) {
            System.out.println("READBACK\tNONE");
            hr.destroy();
            reader.close();
            throw new IllegalStateException("no image produced");
        }
        System.out.println("IMAGE\t" + img.getWidth() + "x" + img.getHeight()
            + "\tformat=" + img.getFormat() + "\tts=" + img.getTimestamp());
        Image.Plane[] planes = img.getPlanes();
        for (int i = 0; i < planes.length; i++) {
            System.out.println("PLANE\t" + i + "\trowStride=" + planes[i].getRowStride()
                + "\tpixelStride=" + planes[i].getPixelStride()
                + "\tbufRemaining=" + planes[i].getBuffer().remaining());
        }
        PixelStats st = PixelStats.of(img);
        System.out.println("STATS\t" + st);
        dumpMaps();

        img.close();
        hr.destroy();
        reader.close();
    }

    static String prop(String name) {
        try {
            Process pp = Runtime.getRuntime().exec(new String[]{"getprop", name});
            BufferedReader br = new BufferedReader(new java.io.InputStreamReader(pp.getInputStream()));
            String line = br.readLine();
            pp.waitFor();
            return line == null ? "" : line.trim();
        } catch (Exception e) {
            return "ERR:" + e;
        }
    }

    static void dumpMaps() {
        int total = 0, gpu = 0, hwui = 0;
        StringBuilder keep = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                total++;
                String low = line.toLowerCase(Locale.ROOT);
                boolean isGpu = low.contains("mali") || low.contains("libegl") || low.contains("libgles")
                    || low.contains("vulkan") || low.contains("/dev/mali") || low.contains("kgsl")
                    || low.contains("gpu");
                boolean isHwui = low.contains("hwui");
                if (isHwui) hwui++;
                if (isGpu) {
                    gpu++;
                    if (keep.length() < 3000) keep.append("MAP\t").append(line).append('\n');
                }
            }
        } catch (Exception e) {
            System.out.println("MAPS_ERR\t" + e);
        }
        System.out.print(keep);
        System.out.println("MAPS\ttotal=" + total + "\tgpu_like=" + gpu + "\thwui=" + hwui);
    }

    static final class PixelStats {
        int w, h, rowStride, pixelStride;
        long nonBg, inkish, transparent;
        long hash;
        int distinct;

        static PixelStats of(Image img) {
            Image.Plane p0 = img.getPlanes()[0];
            ByteBuffer buf = p0.getBuffer();
            PixelStats s = new PixelStats();
            s.w = img.getWidth();
            s.h = img.getHeight();
            s.rowStride = p0.getRowStride();
            s.pixelStride = p0.getPixelStride();
            long hash = 0xcbf29ce484222325L;
            int base = buf.position();
            java.util.HashSet<Integer> colors = new java.util.HashSet<>();
            for (int y = 0; y < s.h; y++) {
                int row = base + y * s.rowStride;
                for (int x = 0; x < s.w; x++) {
                    int off = row + x * s.pixelStride;
                    if (off + 3 >= buf.limit()) continue;
                    int r = buf.get(off) & 0xff;
                    int g = buf.get(off + 1) & 0xff;
                    int b = buf.get(off + 2) & 0xff;
                    int a = buf.get(off + 3) & 0xff;
                    hash ^= (r | (g << 8) | (b << 16) | (a << 24)) & 0xffffffffL;
                    hash *= 0x100000001b3L;
                    if (a < 250) s.transparent++;
                    if (r > 40 || g > 40 || b > 40) s.nonBg++;
                    if (r > 60 && g > 50 && b < 120) s.inkish++;
                    if (colors.size() < 4096) colors.add((r << 16) | (g << 8) | b);
                }
            }
            s.hash = hash;
            s.distinct = colors.size();
            return s;
        }

        public String toString() {
            return String.format(Locale.ROOT,
                "size=%dx%d rowStride=%d pixelStride=%d nonBg=%d inkish=%d transparent=%d distinct=%d hash=%016x",
                w, h, rowStride, pixelStride, nonBg, inkish, transparent, distinct, hash);
        }
    }

    static final class EglProbe {
        static void run() {
            try {
                android.opengl.EGLDisplay d = android.opengl.EGL14.eglGetDisplay(android.opengl.EGL14.EGL_DEFAULT_DISPLAY);
                int[] ver = new int[2];
                boolean ok = android.opengl.EGL14.eglInitialize(d, ver, 0, ver, 1);
                System.out.println("EGL\tinit=" + ok + "\tver=" + ver[0] + "." + ver[1]
                    + "\tvendor=" + android.opengl.EGL14.eglQueryString(d, android.opengl.EGL14.EGL_VENDOR)
                    + "\tversion=" + android.opengl.EGL14.eglQueryString(d, android.opengl.EGL14.EGL_VERSION));
                android.opengl.EGLConfig[] cfg = new android.opengl.EGLConfig[1];
                int[] n = new int[1];
                int[] attrs = {android.opengl.EGL14.EGL_RENDERABLE_TYPE, android.opengl.EGL14.EGL_OPENGL_ES2_BIT,
                    android.opengl.EGL14.EGL_SURFACE_TYPE, android.opengl.EGL14.EGL_PBUFFER_BIT,
                    android.opengl.EGL14.EGL_NONE};
                android.opengl.EGL14.eglChooseConfig(d, attrs, 0, cfg, 0, 1, n, 0);
                int[] pb = {android.opengl.EGL14.EGL_WIDTH, 16, android.opengl.EGL14.EGL_HEIGHT, 16,
                    android.opengl.EGL14.EGL_NONE};
                android.opengl.EGLSurface s = android.opengl.EGL14.eglCreatePbufferSurface(d, cfg[0], pb, 0);
                android.opengl.EGLContext ctx = android.opengl.EGL14.eglCreateContext(d, cfg[0],
                    android.opengl.EGL14.EGL_NO_CONTEXT,
                    new int[]{android.opengl.EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, android.opengl.EGL14.EGL_NONE}, 0);
                boolean cur = android.opengl.EGL14.eglMakeCurrent(d, s, s, ctx);
                System.out.println("EGL\tmakeCurrent=" + cur + "\terr=" + android.opengl.EGL14.eglGetError());
                System.out.println("GL\tgl_renderer=" + android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_RENDERER)
                    + "\tgl_vendor=" + android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_VENDOR)
                    + "\tgl_version=" + android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_VERSION)
                    + "\tglsl=" + android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_SHADING_LANGUAGE_VERSION));
                android.opengl.EGL14.eglMakeCurrent(d, android.opengl.EGL14.EGL_NO_SURFACE,
                    android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_CONTEXT);
                android.opengl.EGL14.eglDestroyContext(d, ctx);
                android.opengl.EGL14.eglDestroySurface(d, s);
                android.opengl.EGL14.eglTerminate(d);
            } catch (Throwable t) {
                System.out.println("EGL_ERR\t" + t);
                t.printStackTrace(System.out);
            }
        }
    }
}
