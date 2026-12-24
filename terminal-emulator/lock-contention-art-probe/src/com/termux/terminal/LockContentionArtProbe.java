package com.termux.terminal;

import android.os.Looper;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Measures UI-thread blocking latency on synchronized(mEmulator) under AOT(everything)+JIT
 * while TerminalParserWorker is actively parsing high-throughput PTY output.
 */
public final class LockContentionArtProbe {
    private static final int COLUMNS = 80;
    private static final int ROWS = 24;
    private static final int TRANSCRIPT_ROWS = 2000;
    private static final int CELL_WIDTH = 10;
    private static final int CELL_HEIGHT = 20;
    private static final int IDLE_SAMPLES = 200;
    private static final int MAX_FLOOD_SAMPLES = 8000;
    private static final long FLOOD_TIMEOUT_MS = 25_000L;

    private LockContentionArtProbe() { }

    public static void main(String[] args) {
        HarnessReceipt.start("lock-contention-art-probe");
        int exitCode = 2;
        try {
            if (args.length != 1) throw new IllegalArgumentException("expected <scratch-cwd>");
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            File cwd = new File(args[0]);
            if (!cwd.isDirectory()) throw new IllegalArgumentException("PTY cwd is not a directory: " + cwd);

            boolean odexMapped = isRuntimeOdexMapped();
            int ptmxBefore = countPtMxDescriptors();
            Client client = new Client();
            TerminalSession session = new TerminalSession(
                "/system/bin/sh", cwd.getAbsolutePath(), new String[]{"sh"}, new String[0], TRANSCRIPT_ROWS, client);
            session.updateSize(COLUMNS, ROWS, CELL_WIDTH, CELL_HEIGHT);

            final int shellPid = session.getPid();
            System.out.println("META | uid=" + Process.myUid() + " pid=" + Process.myPid() +
                " shell_pid=" + shellPid + " aot_odex_mapped=" + odexMapped + " ptmx_before=" + ptmxBefore);

            final AtomicInteger failureCount = new AtomicInteger(0);
            if (!odexMapped) {
                failureCount.incrementAndGet();
                System.out.println("FAIL | aot_odex_mapped | runtime.odex not mapped r-xp in /proc/self/maps");
            }
            if (shellPid <= 0) {
                failureCount.incrementAndGet();
                System.out.println("FAIL | shell_start | shellPid=" + shellPid);
            }

            Thread coordinator = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        runContentionProbe(session, client, ptmxBefore, failureCount);
                    } catch (Throwable t) {
                        failureCount.incrementAndGet();
                        System.out.println("FAIL | probe_exception | " + t.getClass().getName() + ": " + t.getMessage());
                    } finally {
                        if (session.isRunning()) {
                            session.finishIfRunning();
                            waitUntil(() -> client.finishedSession.get() != null, 5_000L);
                        }
                        int rc = failureCount.get() == 0 ? 0 : 1;
                        if (rc == 0) {
                            System.out.println("LOCK_CONTENTION_ART_PROBE_PASS");
                        } else {
                            System.out.println("LOCK_CONTENTION_ART_PROBE_FAIL | failures=" + failureCount.get());
                        }
                        System.out.flush();
                        System.exit(rc);
                    }
                }
            }, "lock-probe-coordinator");
            coordinator.start();
            Looper.loop();
        } catch (Throwable t) {
            System.out.println("FAIL | startup | " + t.getClass().getName() + ": " + t.getMessage());
            System.out.flush();
            System.exit(exitCode);
        }
    }

    private static void runContentionProbe(TerminalSession session, Client client,
                                           int ptmxBefore, AtomicInteger failureCount) throws Exception {
        // Wait for shell ready
        sendCmd(session, "echo __RE\"\"ADY__\n");
        if (!waitForScreen(session, "__READY__", 5_000L)) {
            failureCount.incrementAndGet();
            System.out.println("FAIL | shell_ready | shell did not echo __READY__");
            return;
        }

        // Phase 1: Idle baseline latency on synchronized(mEmulator) UI getters
        long[] idleWordNs = new long[IDLE_SAMPLES];
        long[] idleTranscriptNs = new long[IDLE_SAMPLES];
        for (int i = 0; i < IDLE_SAMPLES; i++) {
            long t0 = System.nanoTime();
            session.getWordAtLocation(5, 0);
            idleWordNs[i] = System.nanoTime() - t0;

            long t1 = System.nanoTime();
            session.getTranscriptText(true, false);
            idleTranscriptNs[i] = System.nanoTime() - t1;
        }
        reportLatency("IDLE_GET_WORD", idleWordNs, IDLE_SAMPLES);
        reportLatency("IDLE_GET_TRANSCRIPT", idleTranscriptNs, IDLE_SAMPLES);

        // Phase 2: High-throughput PTY output flood (~500 KB of mixed ANSI + UTF-8)
        final long[] floodWordNs = new long[MAX_FLOOD_SAMPLES];
        final long[] floodTranscriptNs = new long[MAX_FLOOD_SAMPLES];
        final AtomicInteger wordCount = new AtomicInteger(0);
        final AtomicInteger transcriptCount = new AtomicInteger(0);
        final AtomicBoolean stopProbing = new AtomicBoolean(false);

        Thread uiProbe = new Thread(new Runnable() {
            @Override public void run() {
                while (!stopProbing.get()) {
                    int wi = wordCount.get();
                    if (wi < MAX_FLOOD_SAMPLES) {
                        long t0 = System.nanoTime();
                        session.getWordAtLocation(10, 10);
                        floodWordNs[wi] = System.nanoTime() - t0;
                        wordCount.incrementAndGet();
                    }
                    int ti = transcriptCount.get();
                    if (ti < MAX_FLOOD_SAMPLES) {
                        long t1 = System.nanoTime();
                        session.getTranscriptText(true, false);
                        floodTranscriptNs[ti] = System.nanoTime() - t1;
                        transcriptCount.incrementAndGet();
                    }
                    try {
                        Thread.sleep(0, 200_000); // 0.2 ms cadence
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        }, "ui-lock-probe");

        long floodStartNs = System.nanoTime();
        uiProbe.start();
        // 12000 lines * ~68 bytes = ~816 KB real PTY output through sh builtin echo + ANSI SGR + UTF-8.
        // Split the sentinel token with "" so PTY input echo does not match before the loop finishes.
        sendCmd(session,
            "i=0; while [ $i -lt 12000 ]; do " +
            "echo \"\\033[32m[$i]\\033[0m lock_contention_probe_0123456789_abcdef_中文测试\"; " +
            "i=$((i+1)); done; echo __FLOOD_\"\"DONE__\n");

        boolean floodDone = waitForScreen(session, "__FLOOD_DONE__", FLOOD_TIMEOUT_MS);
        long floodElapsedMs = (System.nanoTime() - floodStartNs) / 1_000_000L;
        stopProbing.set(true);
        uiProbe.join(2_000L);

        if (!floodDone) {
            failureCount.incrementAndGet();
            System.out.println("FAIL | flood_complete | __FLOOD_DONE__ not observed within " + FLOOD_TIMEOUT_MS + "ms");
        } else {
            System.out.println("PASS | flood_complete | elapsed_ms=" + floodElapsedMs +
                " word_samples=" + wordCount.get() + " transcript_samples=" + transcriptCount.get());
        }

        reportLatency("FLOOD_GET_WORD", floodWordNs, wordCount.get());
        reportLatency("FLOOD_GET_TRANSCRIPT", floodTranscriptNs, transcriptCount.get());

        // Phase 3: Clean exit + ptmx descriptor stability
        sendCmd(session, "exit 0\n");
        boolean exited = waitUntil(() -> client.finishedSession.get() != null, 5_000L);
        int exitStatus = session.getExitStatus();
        int ptmxAfter = countPtMxDescriptors();
        boolean ok = exited && exitStatus == 0 && ptmxAfter == ptmxBefore;
        if (!ok) failureCount.incrementAndGet();
        System.out.println((ok ? "PASS" : "FAIL") + " | exit_and_fd | exited=" + exited +
            " exit_status=" + exitStatus + " ptmx_before=" + ptmxBefore + " ptmx_after=" + ptmxAfter);
    }

    private static void reportLatency(String label, long[] samples, int count) {
        if (count <= 0) {
            System.out.println("METRIC | " + label + " | count=0");
            return;
        }
        long[] copy = Arrays.copyOf(samples, count);
        Arrays.sort(copy);
        long p50 = copy[(int) ((count - 1) * 0.50)];
        long p95 = copy[(int) ((count - 1) * 0.95)];
        long p99 = copy[(int) ((count - 1) * 0.99)];
        long max = copy[count - 1];
        int over1ms = 0, over8ms = 0, over16ms = 0;
        for (long v : copy) {
            if (v >= 1_000_000L) over1ms++;
            if (v >= 8_000_000L) over8ms++;
            if (v >= 16_000_000L) over16ms++;
        }
        System.out.println(String.format(java.util.Locale.US,
            "METRIC | %s | n=%d p50_us=%.1f p95_us=%.1f p99_us=%.1f max_us=%.1f over_1ms=%d over_8ms=%d over_16ms=%d",
            label, count, p50 / 1000.0, p95 / 1000.0, p99 / 1000.0, max / 1000.0, over1ms, over8ms, over16ms));
    }

    private static void sendCmd(TerminalSession session, String cmd) {
        byte[] bytes = cmd.getBytes(StandardCharsets.UTF_8);
        session.write(bytes, 0, bytes.length);
    }

    private static boolean waitForScreen(TerminalSession session, String needle, long timeoutMs) {
        return waitUntil(() -> {
            String text = session.getTranscriptText(true, false);
            return text != null && text.contains(needle);
        }, timeoutMs);
    }

    private interface Condition { boolean test(); }

    private static boolean waitUntil(Condition cond, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.test()) return true;
            try { Thread.sleep(10); } catch (InterruptedException e) { return false; }
        }
        return cond.test();
    }

    private static boolean isRuntimeOdexMapped() {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains("runtime.odex") && line.contains("r-xp")) return true;
            }
        } catch (IOException ignored) { }
        return false;
    }

    private static int countPtMxDescriptors() {
        int count = 0;
        File[] fds = new File("/proc/self/fd").listFiles();
        if (fds == null) return -1;
        for (File fd : fds) {
            try {
                String target = Os.readlink(fd.getAbsolutePath());
                if ("/dev/ptmx".equals(target) || target.startsWith("/dev/pts/")) count++;
            } catch (ErrnoException ignored) { }
        }
        return count;
    }

    private static final class Client implements TerminalSessionClient {
        final AtomicReference<TerminalSession> finishedSession = new AtomicReference<>();
        @Override public void onTextChanged(TerminalSession changedSession) { }
        @Override public void onTitleChanged(TerminalSession changedSession) { }
        @Override public void onSessionFinished(TerminalSession finished) { finishedSession.set(finished); }
        @Override public void onCopyTextToClipboard(TerminalSession session, String text) { }
        @Override public void onPasteTextFromClipboard(TerminalSession session) { }
        @Override public void onBell(TerminalSession session) { }
        @Override public void onColorsChanged(TerminalSession session) { }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public void setTerminalShellPid(TerminalSession session, int pid) { }
        @Override public Integer getTerminalCursorStyle() { return 0; }
        @Override public void logError(String tag, String message) { }
        @Override public void logWarn(String tag, String message) { }
        @Override public void logInfo(String tag, String message) { }
        @Override public void logDebug(String tag, String message) { }
        @Override public void logVerbose(String tag, String message) { }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { }
        @Override public void logStackTrace(String tag, Exception e) { }
    }
}
