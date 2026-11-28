package com.termux.terminal;

import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Real production Session + native termux.c + an owned actual PTY peer. */
public final class PtySessionContracts {
    interface Check { boolean ok() throws Exception; }
    static Handler main;
    static TerminalSession session;
    static TerminalParserWorker worker;
    static Client client;
    static final AtomicReference<TerminalModelFrame> frame = new AtomicReference<>();
    static final AtomicInteger frames = new AtomicInteger();
    static String caseName;
    static File control;
    static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
    static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(o);
    }
    static void obs(String key, Object value) {
        System.out.println("OBS " + caseName + " " + key + "=" + value);
        System.out.flush();
    }
    static boolean until(Check c, long ms) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        do { if (c.ok()) return true; Thread.sleep(5); } while (System.nanoTime() < end);
        return c.ok();
    }
    static void ui(Runnable r) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        require(main.post(() -> { try { r.run(); } catch (Throwable t) { error.set(t); } finally { done.countDown(); } }), "main post refused");
        require(done.await(5, TimeUnit.SECONDS), "main Looper stalled");
        if (error.get() != null) throw new AssertionError("main action", error.get());
    }
    static int ptyFds() {
        File[] fs = new File("/proc/self/fd").listFiles();
        if (fs == null) return -1;
        int n = 0;
        for (File f : fs) try {
            String link = Os.readlink(f.getAbsolutePath());
            if (link.contains("/dev/pts/") || link.equals("/dev/ptmx")) ++n;
        } catch (Exception ignored) {}
        return n;
    }
    static Thread thread(String prefix) {
        for (Thread t : Thread.getAllStackTraces().keySet())
            if (t.isAlive() && t.getName().startsWith(prefix)) return t;
        return null;
    }
    static String stack(Thread t) {
        return t == null ? "absent" : t.getState() + ":" + Arrays.toString(t.getStackTrace());
    }
    static void releaseChild() throws Exception {
        try (FileOutputStream out = new FileOutputStream(new File(control, "release"))) { out.write(1); }
    }
    static void start(String executable, String mode) throws Exception {
        ui(() -> {
            client = new Client();
            session = new TerminalSession(executable, control.getAbsolutePath(),
                new String[]{executable, mode, control.getAbsolutePath()},
                new String[]{"PATH=/system/bin", "LANG=C.UTF-8", "TMPDIR=" + control.getAbsolutePath()},
                2000, client);
            session.setFrameSink(new TerminalFrameSink() {
                public void publishFrame(TerminalModelFrame f) { frame.set(f); frames.incrementAndGet(); }
                public boolean shouldCaptureSnapshot() { return true; }
            });
            session.updateSize(80, 24, 10, 20);
        });
        worker = (TerminalParserWorker) field(session, "mParserWorker");
        obs("shell_pid", session.getPid());
        require(until(() -> frame.get() != null && (mode.equals("tail") || frame.get().screen.getTranscriptText().contains("PTY-READY")), 4000), "actual child readiness not parsed");
        obs("ready", true);
    }
    static boolean tail(String executable) throws Exception {
        int fd0 = ptyFds(); obs("pty_fds_before", fd0);
        start(executable, "tail");
        require(client.finished.await(5, TimeUnit.SECONDS), "normal actual PTY finish callback missing");
        require(worker.awaitStopped(3000), "normal worker not joined");
        String transcript = session.getTranscriptText(false, false);
        int rows = 0;
        for (int i = 0; i < 192; ++i)
            if (transcript.contains(String.format(java.util.Locale.ROOT, "ROW-%03d abcdefghijklmnopqrstuvwxyz0123456789", i))) ++rows;
        int finalRows = rows;
        boolean joined = until(() -> thread("TermSessionInputReader") == null && thread("TermSessionOutputWriter") == null && thread("TermSessionWaiter") == null, 2500);
        int fd1 = ptyFds();
        obs("tail_rows", finalRows); obs("has_tail_end", transcript.contains("TAIL-END"));
        obs("has_completion_banner", transcript.contains("[Process completed (code 23) - press Enter]"));
        obs("finished_callbacks", client.finishes.get()); obs("callbacks_main_thread", client.allMain);
        obs("worker_joined", true); obs("io_threads_joined", joined); obs("pty_fds_after", fd1);
        return finalRows == 192 && transcript.contains("TAIL-END") && transcript.contains("[Process completed (code 23) - press Enter]")
            && client.finishes.get() == 1 && client.allMain && joined && fd0 >= 0 && fd1 == fd0 && session.getExitStatus() == 23;
    }
    static boolean blocked(String executable, boolean draining, boolean injectWriterError) throws Exception {
        int fd0 = ptyFds(); obs("pty_fds_before", fd0);
        start(executable, draining ? "resume" : "blocked");
        Thread parser = (Thread)field(worker, "mThread");
        char[] text = new char[1024 * 1024]; Arrays.fill(text, 'P');
        ui(() -> session.paste(new String(text)));
        require(until(() -> parser.getState() == Thread.State.WAITING && stack(parser).contains("ByteQueue.write"), 5000), "no real PTY backpressure reached");
        Thread writer = thread("TermSessionOutputWriter");
        require(writer != null, "writer missing before child exit");
        obs("parser_before_exit", stack(parser)); obs("writer_before_exit", stack(writer));
        AtomicReference<String> getter = new AtomicReference<>();
        Thread reader = new Thread(() -> { getter.set(session.getTranscriptText(false, false)); }, "owned-UI-getter");
        reader.start();
        try {
            require(until(() -> reader.getState() == Thread.State.BLOCKED, 1000), "getter did not contend on emulator lock");
            obs("getter_blocked_before_exit", true);
            if (injectWriterError) {
                // Explicit transport-fault leg, distinct from natural slave closure.
                java.io.FileDescriptor fd = (java.io.FileDescriptor)field(session, "mPtyOutputFd");
                java.lang.reflect.Method close = Class.forName("libcore.io.IoBridge")
                    .getDeclaredMethod("closeAndSignalBlockedThreads", java.io.FileDescriptor.class);
                close.setAccessible(true); close.invoke(null, fd);
                require(until(() -> !writer.isAlive(), 2000), "injected native writer fault did not terminate actual writer");
                obs("injected_transport_failure", "closeAndSignalBlockedThreads(outputDescriptor)");
                obs("writer_exited_before_child_release", true);
            }
            releaseChild();
            require(until(() -> Boolean.TRUE.equals(field(session, "mProcessExited")), 4000), "waitpid did not report real child exit");
            boolean writerExited = until(() -> !writer.isAlive(), 1000);
            obs("child_reaped", true); obs("writer_exited", writerExited);
            obs("writer_after_child_exit", stack(writer));
            // The main Looper must remain alive while FINISH is queued behind paste.
            ui(() -> obs("main_looper_heartbeat", true));
            boolean completed = client.finished.await(2600, TimeUnit.MILLISECONDS);
            obs("completion_before_diagnostic_close", completed);
            obs("parser_after_exit", stack(parser));
            obs("getter_after_exit", reader.getState());
            obs("finish_commands_before_diagnostic_close", worker.getMetricsSnapshot().finishCommands);
            obs("output_queue_open_before_diagnostic_close", field(session.mTerminalToProcessIOQueue, "mOpen"));
            obs("output_queue_bytes_before_diagnostic_close", field(session.mTerminalToProcessIOQueue, "mStoredBytes"));
            if (draining) {
                boolean exact = completed && session.getExitStatus() == 23
                    && session.getTranscriptText(false, false).contains("PASTE-DRAINED-EXACT");
                obs("peer_validated_exact_paste", exact);
                return exact;
            }
            return completed;
        } finally {
            // Diagnostic recovery is separately logged; it is NOT the tested path.
            // Raw Os.close does not necessarily signal a thread in a blocking write.
            java.io.FileDescriptor output = (java.io.FileDescriptor)field(session, "mPtyOutputFd");
            if (output != null && writer.isAlive()) {
                try {
                    java.lang.reflect.Method close = Class.forName("libcore.io.IoBridge")
                        .getDeclaredMethod("closeAndSignalBlockedThreads", java.io.FileDescriptor.class);
                    close.setAccessible(true);
                    close.invoke(null, output);
                    obs("diagnostic_async_close_sent", true);
                } catch (Throwable t) {
                    obs("diagnostic_async_close_error", t.toString());
                }
            }
            session.mTerminalToProcessIOQueue.close();
            releaseChild();
            boolean done = client.finished.await(4, TimeUnit.SECONDS);
            boolean stopped = worker.awaitStopped(3000);
            reader.join(2000);
            boolean ioGone = until(() -> thread("TermSessionInputReader") == null && thread("TermSessionOutputWriter") == null && thread("TermSessionWaiter") == null, 2000);
            obs("diagnostic_close_recovery", done); obs("worker_joined_after_cleanup", stopped);
            obs("getter_joined_after_cleanup", !reader.isAlive()); obs("finished_callbacks_after_cleanup", client.finishes.get());
            obs("io_threads_joined_after_cleanup", ioGone); obs("pty_fds_after", ptyFds());
            require(done && stopped && !reader.isAlive() && ioGone && client.finishes.get() == 1 && ptyFds() == fd0, "owned fixture failed to clean up");
        }
    }
    static boolean descriptorOwnership() throws Exception {
        java.io.FileDescriptor input = Os.open("/dev/null", android.system.OsConstants.O_RDWR, 0);
        boolean inputStillOpen;
        try {
            new java.io.FileInputStream(input).close();
            try { Os.fstat(input); inputStillOpen = true; }
            catch (android.system.ErrnoException ex) { inputStillOpen = false; }
            obs("explicit_fd_input_stream_close_keeps_fd", inputStillOpen);
        } finally {
            if (input.valid()) Os.close(input);
        }
        java.io.FileDescriptor output = Os.open("/dev/null", android.system.OsConstants.O_RDWR, 0);
        boolean outputStillOpen;
        try {
            new java.io.FileOutputStream(output).close();
            try { Os.fstat(output); outputStillOpen = true; }
            catch (android.system.ErrnoException ex) { outputStillOpen = false; }
            obs("explicit_fd_output_stream_close_keeps_fd", outputStillOpen);
        } finally {
            if (output.valid()) Os.close(output);
        }
        return inputStillOpen && outputStillOpen;
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("case child control-dir");
        caseName = args[0]; control = new File(args[2]);
        System.out.println("RUNTIME vm.name=" + System.getProperty("java.vm.name") + " runtime.name=" + System.getProperty("java.runtime.name") + " uid=" + Os.getuid() + " pid=" + Os.getpid());
        Looper.prepareMainLooper(); main = new Handler(Looper.getMainLooper());
        System.out.println("CASE " + caseName); System.out.flush();
        new Thread(() -> {
            int rc = 2;
            try {
                boolean pass;
                if (caseName.equals("descriptor-ownership")) pass = descriptorOwnership();
                else if (caseName.equals("normal-pty-tail-close")) pass = tail(args[1]);
                else if (caseName.equals("real-pty-writer-exit-paste")) pass = blocked(args[1], false, false);
                else if (caseName.equals("real-pty-backpressure-resume")) pass = blocked(args[1], true, false);
                else if (caseName.equals("injected-writer-error-then-exit")) pass = blocked(args[1], false, true);
                else throw new IllegalArgumentException("unknown case " + caseName);
                System.out.println("RESULT " + caseName + " " + (pass ? "PASS" : "FAIL"));
                System.out.println("SUMMARY total=1 pass=" + (pass ? 1 : 0) + " fail=" + (pass ? 0 : 1));
                rc = pass ? 0 : 1;
            } catch (Throwable t) {
                t.printStackTrace(System.err); System.out.println("INFRA_ERROR " + t); rc = 2;
            } finally {
                try { releaseChild(); } catch (Exception ignored) {}
                System.out.flush(); System.err.flush(); System.exit(rc);
            }
        }, "owned-PTY-controller").start();
        Looper.loop();
    }
    static final class Client implements TerminalSessionClient {
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicInteger finishes = new AtomicInteger();
        volatile boolean allMain = true;
        void mark() { if (Looper.myLooper() != Looper.getMainLooper()) allMain = false; }
        public void onTextChanged(TerminalSession s) { mark(); }
        public void onTitleChanged(TerminalSession s) { mark(); }
        public void onSessionFinished(TerminalSession s) { mark(); finishes.incrementAndGet(); finished.countDown(); }
        public void onCopyTextToClipboard(TerminalSession s, String x) { mark(); }
        public void onPasteTextFromClipboard(TerminalSession s) { mark(); }
        public void onBell(TerminalSession s) { mark(); }
        public void onColorsChanged(TerminalSession s) { mark(); }
        public void onTerminalCursorStateChange(boolean state) { mark(); }
        public void setTerminalShellPid(TerminalSession s, int pid) { mark(); }
        public Integer getTerminalCursorStyle() { return null; }
        public void logError(String t, String m) { System.out.println("LOG E " + t + " " + m); }
        public void logWarn(String t, String m) { System.out.println("LOG W " + t + " " + m); }
        public void logInfo(String t, String m) { System.out.println("LOG I " + t + " " + m); }
        public void logDebug(String t, String m) {}
        public void logVerbose(String t, String m) {}
        public void logStackTraceWithMessage(String t, String m, Exception e) { e.printStackTrace(System.err); }
        public void logStackTrace(String t, Exception e) { e.printStackTrace(System.err); }
    }
}