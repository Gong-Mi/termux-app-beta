package com.termux.terminal;

import android.os.Looper;
import android.os.Process;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real ART AOT(everything)+JIT probe for terminal-emulator intermediate states:
 * split multi-byte/overlong UTF-8, alt-buffer resize transitions, sink detach/reattach
 * with snapshot backpressure, and retained snapshot immutability under mutation.
 */
public final class StateMachineArtBehaviorProbe {
    private StateMachineArtBehaviorProbe() { }

    public static void main(String[] args) {
        HarnessReceipt.start("state-machine-art-behavior");
        int failures = 0;
        try {
            if (args.length != 1) throw new IllegalArgumentException("expected <scratch-cwd>");
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            File cwd = new File(args[0]);
            if (!cwd.isDirectory()) throw new IllegalArgumentException("cwd missing: " + cwd);

            boolean odexMapped = isOdexMapped("runtime.odex");
            System.out.println("META | uid=" + Process.myUid() + " pid=" + Process.myPid() +
                " aot_odex_mapped=" + odexMapped);
            if (!odexMapped) {
                failures++;
                System.out.println("FAIL | aot_odex_mapped | runtime.odex not mapped r-xp");
            }

            if (!testSplitUtf8AndOverlong()) failures++;
            if (!testAltBufferAndResizeTransitions(cwd)) failures++;

            System.out.println(failures == 0 ? "STATE_MACHINE_ART_BEHAVIOR_PASS" : "STATE_MACHINE_ART_BEHAVIOR_FAIL | failures=" + failures);
            System.out.flush();
            System.exit(failures == 0 ? 0 : 1);
        } catch (Throwable t) {
            System.out.println("FAIL | uncaught | " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(2);
        }
    }

    private static boolean testSplitUtf8AndOverlong() {
        NoopOutput out = new NoopOutput();
        TerminalEmulator emu = new TerminalEmulator(out, 40, 6, 10, 20, 200, new Client());
        // Split 3-byte CJK '中' (E4 B8 AD) and 4-byte emoji '🚀' (F0 9F 9A 80) byte-by-byte
        byte[] split = new byte[]{(byte) 0xE4, (byte) 0xB8, (byte) 0xAD, (byte) 0xF0, (byte) 0x9F, (byte) 0x9A, (byte) 0x80};
        for (byte b : split) {
            emu.append(new byte[]{b}, 1);
        }
        // Append overlong UTF-8 '/' (C0 AF) -> must be rejected as U+FFFD, never '/'
        emu.append(new byte[]{(byte) 0xC0, (byte) 0xAF}, 2);
        String line = emu.getScreen().getTranscriptText().trim();
        boolean hasChars = line.contains("中") && line.contains("🚀");
        boolean rejectedOverlong = !line.contains("/") && line.contains("\uFFFD");
        boolean ok = hasChars && rejectedOverlong;
        System.out.println((ok ? "PASS" : "FAIL") + " | split_utf8_overlong | hasChars=" + hasChars +
            " rejectedOverlong=" + rejectedOverlong);
        return ok;
    }

    private static boolean testAltBufferAndResizeTransitions(File cwd) throws Exception {
        Client client = new Client();
        TerminalSession session = new TerminalSession(
            "/system/bin/sh", cwd.getAbsolutePath(), new String[]{"sh"}, new String[0], 200, client);
        session.updateSize(80, 24, 10, 20);

        final AtomicReference<TerminalModelFrame> sink1Last = new AtomicReference<>();
        final AtomicBoolean sink1Detached = new AtomicBoolean(false);
        final AtomicInteger sink1AfterDetach = new AtomicInteger(0);
        final AtomicBoolean sink1AllowCapture = new AtomicBoolean(true);

        TerminalFrameSink sink1 = new TerminalFrameSink() {
            @Override public void publishFrame(TerminalModelFrame frame) {
                if (sink1Detached.get()) sink1AfterDetach.incrementAndGet();
                sink1Last.set(frame);
            }
            @Override public boolean shouldCaptureSnapshot() {
                return sink1AllowCapture.get();
            }
        };

        final AtomicReference<TerminalModelFrame> sink2Last = new AtomicReference<>();
        TerminalFrameSink sink2 = new TerminalFrameSink() {
            @Override public void publishFrame(TerminalModelFrame frame) {
                sink2Last.set(frame);
            }
        };

        try {
            session.setFrameSink(sink1);
            sendCmd(session, "echo MAIN_BUFFER_MARKER\n");
            boolean mainSeen = waitUntil(() -> {
                String t = session.getTranscriptText(true, false);
                return t != null && t.contains("MAIN_BUFFER_MARKER");
            }, 4_000L);

            // Switch to alternate buffer, resize mid-state, write alt marker, then switch back
            sendCmd(session, "printf '\\033[?1049hALT_BUFFER_MARKER'\n");
            boolean altActive = waitUntil(session::isAlternateBufferActive, 4_000L);
            session.updateSize(40, 12, 10, 20);
            session.updateSize(80, 24, 10, 20);
            boolean stillAlt = session.isAlternateBufferActive();

            sendCmd(session, "printf '\\033[?1049l'\n");
            boolean backToMain = waitUntil(() -> !session.isAlternateBufferActive(), 4_000L);
            String mainAfterAlt = session.getTranscriptText(true, false);
            boolean mainPreserved = mainAfterAlt != null && mainAfterAlt.contains("MAIN_BUFFER_MARKER");

            // Backpressure + detach + reattach handoff
            sink1AllowCapture.set(false);
            session.setFrameSink(null);
            sink1Detached.set(true);
            sendCmd(session, "echo HANDOFF_REATTACH_MARKER\n");
            waitUntil(() -> {
                String t = session.getTranscriptText(true, false);
                return t != null && t.contains("HANDOFF_REATTACH_MARKER");
            }, 4_000L);

            session.setFrameSink(sink2);
            boolean sink2GotFrame = waitUntil(() -> sink2Last.get() != null, 4_000L);
            TerminalModelFrame retained = sink2Last.get();
            String retainedBefore = retained != null ? retained.screen.getTranscriptText() : "";

            // Mutate live screen after retaining snapshot; retained snapshot must remain immutable
            sendCmd(session, "echo AFTER_SNAPSHOT_MUTATION\n");
            boolean mutatedLive = waitUntil(() -> {
                String t = session.getTranscriptText(true, false);
                return t != null && t.contains("AFTER_SNAPSHOT_MUTATION");
            }, 4_000L);
            String retainedAfter = retained != null ? retained.screen.getTranscriptText() : "";
            boolean immutableOk = retainedBefore.equals(retainedAfter) && !retainedAfter.contains("AFTER_SNAPSHOT_MUTATION");

            boolean ok = mainSeen && altActive && stillAlt && backToMain && mainPreserved
                && sink1AfterDetach.get() == 0 && sink2GotFrame && mutatedLive && immutableOk;
            System.out.println((ok ? "PASS" : "FAIL") + " | alt_resize_handoff_immutability | mainSeen=" + mainSeen +
                " altActive=" + altActive + " stillAlt=" + stillAlt + " backToMain=" + backToMain +
                " mainPreserved=" + mainPreserved + " sink1AfterDetach=" + sink1AfterDetach.get() +
                " sink2GotFrame=" + sink2GotFrame + " immutableOk=" + immutableOk);
            return ok;
        } finally {
            session.finishIfRunning();
            waitUntil(() -> client.finished.get() != null, 4_000L);
        }
    }

    private static void sendCmd(TerminalSession session, String cmd) {
        byte[] bytes = cmd.getBytes(StandardCharsets.UTF_8);
        session.write(bytes, 0, bytes.length);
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

    private static boolean isOdexMapped(String name) {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains(name) && line.contains("r-xp")) return true;
            }
        } catch (IOException ignored) { }
        return false;
    }

    private static final class NoopOutput extends TerminalOutput {
        @Override public void write(byte[] data, int offset, int count) { }
        @Override public void titleChanged(String oldTitle, String newTitle) { }
        @Override public void onCopyTextToClipboard(String text) { }
        @Override public void onPasteTextFromClipboard() { }
        @Override public void onBell() { }
        @Override public void onColorsChanged() { }
    }

    private static final class Client implements TerminalSessionClient {
        final AtomicReference<TerminalSession> finished = new AtomicReference<>();
        @Override public void onTextChanged(TerminalSession changedSession) { }
        @Override public void onTitleChanged(TerminalSession changedSession) { }
        @Override public void onSessionFinished(TerminalSession finishedSession) { finished.set(finishedSession); }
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
