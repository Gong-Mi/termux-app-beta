package com.termux.terminal;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Process CPU clock for the local app_process64 Canvas harness.
 *
 * <p>Primary source: a JNI helper calling
 * {@code clock_gettime(CLOCK_PROCESS_CPUTIME_ID)}, covering all threads of this
 * process. Fallback: utime+stime from {@code /proc/self/stat}, quantized to the
 * kernel USER_HZ tick (assumed 100 Hz, labelled "assumed"). Fallback records
 * are never mixed silently into JNI-timed numbers: the harness prints the
 * source in its RUNTIME line.</p>
 */
public final class ProcCpu {

    public static final long FALLBACK_ASSUMED_TICK_HZ = 100L;

    private static boolean sNativeLoaded;
    private static String sSource = "uninitialized";

    private ProcCpu() {
    }

    private static native long processCpuNanosNative();

    public static void loadNative(String absolutePath) {
        if (absolutePath == null || absolutePath.length() == 0) {
            sSource = "proc-stat(no-native-lib)";
            return;
        }
        try {
            System.load(absolutePath);
            sNativeLoaded = true;
            sSource = "jni:clock_gettime(CLOCK_PROCESS_CPUTIME_ID)";
        } catch (Throwable t) {
            sNativeLoaded = false;
            sSource = "proc-stat(native-load-failed:" + t.getClass().getSimpleName() + ")";
        }
    }

    public static String source() {
        return sSource;
    }

    public static boolean nativeAvailable() {
        return sNativeLoaded;
    }

    public static long processCpuNanos() {
        if (sNativeLoaded) return processCpuNanosNative();
        long ticks = procStatTicks();
        if (ticks < 0) return -1L;
        return ticks * (1_000_000_000L / FALLBACK_ASSUMED_TICK_HZ);
    }

    public static long procStatTicks() {
        InputStream in = null;
        try {
            in = new FileInputStream("/proc/self/stat");
            byte[] buf = new byte[1024];
            int n = in.read(buf);
            if (n <= 0) return -1L;
            String line = new String(buf, 0, n, "US-ASCII");
            int close = line.lastIndexOf(')');
            if (close < 0 || close + 2 >= line.length()) return -1L;
            String[] fields = line.substring(close + 2).trim().split("\\s+");
            if (fields.length < 13) return -1L;
            return Long.parseLong(fields[11]) + Long.parseLong(fields[12]);
        } catch (IOException e) {
            return -1L;
        } catch (RuntimeException e) {
            return -1L;
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) { }
        }
    }
}
