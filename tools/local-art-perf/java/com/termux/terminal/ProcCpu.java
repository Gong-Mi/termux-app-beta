package com.termux.terminal;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Process CPU clock for the local ART harness.
 *
 * <p>Primary source: a 30-line JNI helper that calls
 * {@code clock_gettime(CLOCK_PROCESS_CPUTIME_ID)}. Fallback: utime+stime from
 * {@code /proc/self/stat}, which is quantized to the kernel USER_HZ tick (assumed
 * 100 Hz on Android; labelled as assumed in every emitted record).</p>
 *
 * <p>The JNI helper also reports {@code getrusage(RUSAGE_SELF)} user and system
 * time separately. The total clock is user+system; instruction counters are
 * user-only, so the split is what makes the two comparable.</p>
 *
 * <p>This measures the whole process (all harness threads: producer, parser
 * worker, consumer). It is not per-thread CPU.</p>
 */
public final class ProcCpu {

    /** Assumed USER_HZ when only /proc/self/stat is available. Never used on the JNI path. */
    public static final long FALLBACK_ASSUMED_TICK_HZ = 100L;

    private static boolean sNativeLoaded;
    private static String sSource = "uninitialized";

    private ProcCpu() {
    }

    private static native long processCpuNanosNative();
    private static native long[] processCpuSplitNative();

    /** Load the locally built helper (absolute path). Never loads any other library. */
    public static void loadNative(String absolutePath) {
        if (absolutePath == null || absolutePath.length() == 0) {
            throw new IllegalStateException("JNI_HELPER_LOAD_FAILED: missing absolute helper-library path");
        }
        try {
            System.load(absolutePath);
            sNativeLoaded = true;
            sSource = "jni:clock_gettime(CLOCK_PROCESS_CPUTIME_ID)";
        } catch (Throwable t) {
            sNativeLoaded = false;
            sSource = "jni-load-failed:" + t.getClass().getSimpleName();
            throw new IllegalStateException("JNI_HELPER_LOAD_FAILED: System.load(" + absolutePath + ") threw "
                + t.getClass().getName() + ": " + t.getMessage(), t);
        }
    }

    public static String source() {
        return sSource;
    }

    public static boolean nativeAvailable() {
        return sNativeLoaded;
    }

    public static long processCpuNanos() {
        if (sNativeLoaded) {
            return processCpuNanosNative();
        }
        long ticks = procStatTicks();
        if (ticks < 0) return -1L;
        return ticks * (1_000_000_000L / FALLBACK_ASSUMED_TICK_HZ);
    }

    /**
     * User and system CPU nanoseconds for the whole process, or null when the
     * JNI helper is unavailable. The two values come from one getrusage call,
     * so their sum is directly comparable with {@link #processCpuNanos()}.
     */
    public static long[] processCpuSplitNanos() {
        if (!sNativeLoaded) return null;
        long[] values = processCpuSplitNative();
        if (values == null || values.length < 3 || values[2] != 0) return null;
        if (values[0] < 0 || values[1] < 0) return null;
        return new long[]{values[0], values[1]};
    }

    /** Raw utime+stime ticks from /proc/self/stat, or -1. */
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
            // fields[0] is stat field 3 (state); utime is stat field 14 -> index 11, stime -> 12.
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
