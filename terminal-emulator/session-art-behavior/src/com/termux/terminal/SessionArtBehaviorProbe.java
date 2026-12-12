package com.termux.terminal;

import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Real Android app_process probe for the production TerminalSession -> PTY -> parser -> screen path. */
public final class SessionArtBehaviorProbe {
    private static final int COLUMNS = 48;
    private static final int ROWS = 8;
    private static final int CELL_WIDTH = 8;
    private static final int CELL_HEIGHT = 16;
    private static final long OUTPUT_TIMEOUT_MS = 20_000L;
    private static final long EXIT_TIMEOUT_MS = 20_000L;

    private SessionArtBehaviorProbe() { }

    public static void main(String[] args) {
        HarnessReceipt.start("session-art-behavior");
        int exitCode = 2;
        try {
            if (args.length != 2) throw new IllegalArgumentException("expected <scratch-cwd> <negative-control-0-or-1>");
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            final Looper mainLooper = Looper.getMainLooper();
            if (mainLooper == null) throw new IllegalStateException("app_process has no main Looper");
            final File cwd = new File(args[0]);
            if (!cwd.isDirectory()) throw new IllegalArgumentException("PTY cwd is not a directory: " + cwd);
            String[] cwdEntries = cwd.list();
            if (cwdEntries == null || cwdEntries.length != 0) throw new IllegalArgumentException("PTY cwd must start empty: " + cwd);
            final boolean negativeControl = "1".equals(args[1]);
            if (!negativeControl && !"0".equals(args[1])) throw new IllegalArgumentException("negative-control argument must be 0 or 1");

            final Results results = new Results();
            final Client client = new Client();
            final int ptmxBefore = countPtMxDescriptors();
            final TerminalSession session = new TerminalSession(
                "/system/bin/sh", cwd.getAbsolutePath(), new String[]{"sh"}, new String[0], 32, client);
            session.updateSize(COLUMNS, ROWS, CELL_WIDTH, CELL_HEIGHT);
            final int shellPid = session.getPid();
            System.out.println("ART_RUNTIME=" + System.getProperty("java.vm.name") +
                " java_library_path=" + System.getProperty("java.library.path") +
                " uid=" + Process.myUid() + " pid=" + Process.myPid() + " shell_pid=" + shellPid +
                " shell=/system/bin/sh env_entries=0 cwd_empty=true ptmx_before=" + ptmxBefore);
            if (shellPid <= 0) {
                results.proof("PTY and nonblocking read path", false, "TerminalSession did not create a shell; pid=" + shellPid);
            }

            Thread coordinator = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        runProbe(session, client, results, ptmxBefore, negativeControl);
                        probeStartupRollback(cwd, results, ptmxBefore);
                    } catch (Throwable failure) {
                        results.proof("probe coordinator", false, failure.getClass().getName() + ": " + safeMessage(failure));
                    } finally {
                        try {
                            if (session.isRunning()) {
                                System.out.println("CLEANUP=finishIfRunning pid=" + session.getPid());
                                session.finishIfRunning();
                                waitUntil(new Condition() {
                                    @Override public boolean test() { return client.finishedSession.get() != null; }
                                }, 5_000L);
                            }
                        } catch (Throwable cleanupFailure) {
                            results.proof("session cleanup", false, cleanupFailure.getClass().getName() + ": " + safeMessage(cleanupFailure));
                        }
                        int finalExitCode = results.failureCount == 0 ? 0 : 1;
                        if (finalExitCode == 0) {
                            System.out.println("SESSION_ART_BEHAVIOR_PASS proofs=" + results.proofCount + " failures=0");
                        } else {
                            System.out.println("SESSION_ART_BEHAVIOR_FAIL proofs=" + results.proofCount + " failures=" + results.failureCount);
                        }
                        System.out.println("PROBE_EXIT_CODE=" + finalExitCode);
                        System.out.flush();
                        System.err.flush();
                        // Android's main Looper is non-quittable; terminate only after all witnesses and cleanup.
                        Runtime.getRuntime().halt(finalExitCode);
                    }
                }
            }, "session-art-behavior-coordinator");
            coordinator.start();
            Looper.loop();
            System.out.println("PROBE_FATAL=Android main Looper returned unexpectedly");
            System.out.flush();
            Runtime.getRuntime().halt(2);
        } catch (Throwable failure) {
            System.out.println("PROBE_FATAL=" + failure.getClass().getName() + ": " + safeMessage(failure));
            failure.printStackTrace(System.out);
            System.out.flush();
            Runtime.getRuntime().halt(exitCode);
        }
    }

    /** Fault after native fork, before dup. Only the probe's own timed child is used. */
    private static void probeStartupRollback(File cwd, Results results, int before) throws Exception {
        Client client = new Client();
        client.startupFault = new IllegalStateException("deliberate PID callback fault");
        AtomicReference<TerminalSession> created = new AtomicReference<>();
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                TerminalSession failed = new TerminalSession("/system/bin/sh", cwd.getAbsolutePath(),
                    new String[]{"sh", "-c", "read -t 3 unused; exit 17"}, new String[0], 32, client);
                created.set(failed);
                failed.updateSize(COLUMNS, ROWS, CELL_WIDTH, CELL_HEIGHT);
            } catch (Throwable error) {
                thrown.set(error);
            } finally {
                started.countDown();
            }
        });
        if (!started.await(5, java.util.concurrent.TimeUnit.SECONDS) || created.get() == null)
            throw new AssertionError("startup coordinator did not return", thrown.get());
        TerminalSession failed = created.get();
        boolean completed = waitUntil(() -> client.finishedCallbackCount.get() > 0, 5000);
        Field parser = TerminalSession.class.getDeclaredField("mParserWorker");
        parser.setAccessible(true);
        boolean stopped = ((TerminalParserWorker) parser.get(failed)).awaitStopped(3000);
        int pid = client.shellPid.get();
        boolean gone = pid > 0 && !new File("/proc/" + pid).exists();
        int after = countPtMxDescriptors();
        boolean reaped = failed.getProcessExitStatus() != null && failed.getPid() == -1 && gone;
        results.proof("startup rollback after native fork", completed && stopped && reaped &&
            failed.getFailureCause() == client.startupFault && thrown.get() == client.startupFault &&
            client.finishedCallbackCount.get() == 1 && client.finishedSession.get() == failed &&
            after == before && terminalMasterFd(failed) == -1,
            "child=" + pid + " exit=" + failed.getProcessExitStatus() + " gone=" + gone +
            " callbacks=" + client.finishedCallbackCount.get() + " stopped=" + stopped + " ptmx=" + after);
    }

    private static void runProbe(final TerminalSession session, final Client client, Results results,
                                 final int ptmxBefore, final boolean negativeControl) throws Exception {
        boolean opened = waitUntil(new Condition() {
            @Override public boolean test() {
                return session.isRunning() && countPtMxDescriptors() >= ptmxBefore + 3;
            }
        }, 5_000L);

        int ptmxLive = countPtMxDescriptors();
        int rawFd = terminalMasterFd(session);
        String rawTarget = rawFd >= 0 ? readLink("/proc/self/fd/" + rawFd) : "missing";
        String fdFlags = rawFd >= 0 ? readFdFlags(rawFd) : "missing";
        boolean nonblocking = hasNonblockingFlag(fdFlags);
        results.proof("PTY and nonblocking read path", opened && rawFd >= 0 && rawTarget.contains("ptmx") && nonblocking,
            "shell_pid=" + session.getPid() + " ptmx_before=" + ptmxBefore + " ptmx_live=" + ptmxLive +
                " live_delta=" + (ptmxLive - ptmxBefore) + " master_fd=" + rawFd + " target=" + rawTarget +
                " fd_flags=" + fdFlags + " O_NONBLOCK=" + nonblocking);

        String command = "/system/bin/stty -echo 2>/dev/null; printf '\\033[2J\\033[H'; " +
            (negativeControl ? "" : "echo 'ASCII_OK|中文'; ") +
            "printf '\\033[2;1H\\033[31mR\\033[7mI\\033[0m'; " +
            "printf '\\033[3;6H'; printf 'C'; printf '\\033[2C'; read -r _\n";
        char[] oversized = new char[350000];
        java.util.Arrays.fill(oversized, '中');
        int pidBeforePaste = session.getPid();
        session.paste(new String(oversized));
        session.write(command.getBytes(StandardCharsets.UTF_8), 0, command.getBytes(StandardCharsets.UTF_8).length);

        boolean screenReady = waitUntil(new Condition() {
            @Override public boolean test() {
                TerminalParserMetrics.Snapshot metrics = session.getParserMetricsSnapshot();
                Observation state = observe(session);
                boolean parsed = metrics.inputBytes > 0 && metrics.appendCommands > 0 &&
                    metrics.stepEscapeBytes > 0 && metrics.stepCsiBytes > 0 && metrics.stepSgrSequences > 0;
                boolean cursor = state.cursorRow == 2 && state.cursorCol == 8 && state.cursorCell == 'C';
                boolean styled = state.redCell == 'R' && state.inverseCell == 'I' &&
                    TextStyle.decodeForeColor(state.redStyle) == 1 &&
                    (TextStyle.decodeEffect(state.inverseStyle) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0;
                return parsed && cursor && styled && (negativeControl || state.hasAsciiAndCjk());
            }
        }, OUTPUT_TIMEOUT_MS);

        TerminalParserMetrics.Snapshot metrics = session.getParserMetricsSnapshot();
        Observation screen = observe(session);
        boolean notified = waitUntil(() -> client.rejections.get() == 1, 3000);
        results.proof("oversize CJK rejected, subsequent input accepted", notified && screenReady &&
            session.isRunning() && session.getPid() == pidBeforePaste && session.getFailureCause() == null &&
            client.rejectedPaste.get() == 1, "chars=" + oversized.length + " pid=" + session.getPid() +
            " warnings=" + client.rejectedPaste.get() + " main_callbacks=" + client.rejections.get());
        boolean pipeline = screenReady && metrics.inputBytes > 0 && metrics.appendCommands > 0 &&
            metrics.stepEscapeBytes > 0 && metrics.stepCsiBytes > 0 && metrics.stepSgrSequences > 0;
        results.proof("PTY reader, parser worker, and emulator", pipeline,
            "screen_ready=" + screenReady + " input_bytes=" + metrics.inputBytes +
                " append_commands=" + metrics.appendCommands + " escape_bytes=" + metrics.stepEscapeBytes +
                " csi_bytes=" + metrics.stepCsiBytes + " sgr_sequences=" + metrics.stepSgrSequences);

        boolean text = screen.hasAsciiAndCjk();
        String textWitness = negativeControl
            ? "negative control omitted the shell echo; ASCII cell=" + printable(screen.asciiCell) +
                " CJK cell=" + printable(screen.chineseCell)
            : "ASCII_OK| at columns 0..8; 中 at column 9 width=" + screen.chineseWidth +
                "; 文 at column 11 (cells=" + printable(screen.asciiCell) + "," + printable(screen.chineseCell) + "," + printable(screen.wenCell) + ")";
        results.proof("screen ASCII+CJK cell positions", text, textWitness);

        boolean style = screen.redCell == 'R' && screen.inverseCell == 'I' &&
            TextStyle.decodeForeColor(screen.redStyle) == 1 &&
            TextStyle.decodeForeColor(screen.inverseStyle) == 1 &&
            (TextStyle.decodeEffect(screen.inverseStyle) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0;
        results.proof("SGR foreground and inverse cell style", style,
            "R@row1,col0 foreground=" + TextStyle.decodeForeColor(screen.redStyle) +
                "; I@row1,col1 foreground=" + TextStyle.decodeForeColor(screen.inverseStyle) +
                " inverse=" + ((TextStyle.decodeEffect(screen.inverseStyle) & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0));

        boolean cursor = screen.cursorCell == 'C' && screen.cursorRow == 2 && screen.cursorCol == 8;
        results.proof("CSI cursor movement", cursor,
            "C@row2,col5 cursor=row" + screen.cursorRow + ",col" + screen.cursorCol);

        if (session.isRunning()) {
            byte[] releaseAndExit = "probe-go\nexit 3\n".getBytes(StandardCharsets.UTF_8);
            session.write(releaseAndExit, 0, releaseAndExit.length);
        }
        boolean callback = waitUntil(new Condition() {
            @Override public boolean test() { return client.finishedSession.get() != null; }
        }, EXIT_TIMEOUT_MS);
        if (!callback && session.isRunning()) {
            System.out.println("EXIT_TIMEOUT=forcing only this session's child to stop");
            session.finishIfRunning();
            callback = waitUntil(new Condition() {
                @Override public boolean test() { return client.finishedSession.get() != null; }
            }, 5_000L);
        }

        Integer processExitStatus = session.getProcessExitStatus();
        boolean actualExit3 = callback && processExitStatus != null && processExitStatus == 3 &&
            session.getExitStatus() == 3 && client.finishedCallbackCount.get() == 1 &&
            client.finishedSession.get() == session && session.getFailureCause() == null;
        results.proof("exit status and finish callback", actualExit3,
            "callback=" + callback + " callbacks=" + client.finishedCallbackCount.get() +
                " process_exit=" + processExitStatus + " session_exit=" + session.getExitStatus() +
                " failure=" + (session.getFailureCause() == null ? "none" : session.getFailureCause().getClass().getName()));

        TerminalEmulator emulator = session.getEmulator();
        int columnsBefore = emulator == null ? -1 : emulator.mColumns;
        int rowsBefore = emulator == null ? -1 : emulator.mRows;
        boolean resizeThrew = false;
        String resizeError = "none";
        try {
            session.updateSize(COLUMNS + 1, ROWS + 1, CELL_WIDTH, CELL_HEIGHT);
        } catch (Throwable failure) {
            resizeThrew = true;
            resizeError = failure.getClass().getName() + ": " + safeMessage(failure);
        }
        int columnsAfter = emulator == null ? -1 : emulator.mColumns;
        int rowsAfter = emulator == null ? -1 : emulator.mRows;
        boolean postExitResizeSafe = callback && !resizeThrew && columnsBefore == COLUMNS && rowsBefore == ROWS &&
            columnsAfter == columnsBefore && rowsAfter == rowsBefore;
        results.proof("updateSize after session end", postExitResizeSafe,
            "threw=" + resizeThrew + " error=" + resizeError + " unchanged geometry=" +
                columnsBefore + "x" + rowsBefore + "->" + columnsAfter + "x" + rowsAfter);

        boolean descriptorsClosed = waitUntil(new Condition() {
            @Override public boolean test() { return countPtMxDescriptors() == ptmxBefore; }
        }, 10_000L);
        int ptmxAfter = countPtMxDescriptors();
        results.proof("PTMX descriptor baseline", opened && descriptorsClosed && ptmxAfter == ptmxBefore,
            "before=" + ptmxBefore + " live=" + ptmxLive + " after=" + ptmxAfter +
                " baseline_restored=" + (ptmxAfter == ptmxBefore));

        System.out.println("CHILD_PID_CALLBACK=" + client.shellPid.get() +
            " FINISH_CALLBACKS=" + client.finishedCallbackCount.get() +
            " SCREEN=" + session.getScreenTranscriptText().toString().replace('\n', '|'));
    }

    private static Observation observe(TerminalSession session) {
        TerminalEmulator emulator = session.getEmulator();
        if (emulator == null) return new Observation();
        synchronized (emulator) {
            TerminalBuffer screen = emulator.getScreen();
            Observation observation = new Observation();
            TerminalRow row0 = rowAt(screen, 0);
            TerminalRow row1 = rowAt(screen, 1);
            TerminalRow row2 = rowAt(screen, 2);
            observation.asciiCell = cellAt(row0, 0);
            observation.ascii = new StringBuilder();
            for (int col = 0; col < 9; col++) observation.ascii.append(cellAt(row0, col));
            observation.chineseCell = cellAt(row0, 9);
            observation.chineseWidth = widthAt(row0, 9);
            observation.wenCell = cellAt(row0, 11);
            observation.redCell = cellAt(row1, 0);
            observation.inverseCell = cellAt(row1, 1);
            observation.redStyle = screen.getStyleAt(1, 0);
            observation.inverseStyle = screen.getStyleAt(1, 1);
            observation.cursorCell = cellAt(row2, 5);
            observation.cursorRow = emulator.getCursorRow();
            observation.cursorCol = emulator.getCursorCol();
            return observation;
        }
    }

    private static TerminalRow rowAt(TerminalBuffer screen, int row) {
        if (row < 0 || row >= screen.mScreenRows) return null;
        return screen.mLines[screen.externalToInternalRow(row)];
    }

    private static char cellAt(TerminalRow row, int column) {
        if (row == null || column < 0) return '\0';
        int index = row.findStartOfColumn(column);
        return index >= 0 && index < row.mText.length ? row.mText[index] : '\0';
    }

    private static int widthAt(TerminalRow row, int column) {
        if (row == null || column < 0) return 0;
        int index = row.findStartOfColumn(column);
        return index >= 0 && index < row.mText.length ? WcWidth.width(row.mText, index) : 0;
    }

    private static int terminalMasterFd(TerminalSession session) throws Exception {
        Field descriptor = TerminalSession.class.getDeclaredField("mTerminalFileDescriptor");
        descriptor.setAccessible(true);
        return descriptor.getInt(session);
    }

    private static String readFdFlags(int fd) throws IOException {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/fdinfo/" + fd))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("flags:")) return line.substring("flags:".length()).trim();
            }
        }
        throw new IOException("flags field missing from /proc/self/fdinfo/" + fd);
    }

    private static boolean hasNonblockingFlag(String octalFlags) {
        try {
            long flags = Long.parseLong(octalFlags, 8);
            return (flags & OsConstants.O_NONBLOCK) != 0;
        } catch (NumberFormatException failure) {
            return false;
        }
    }

    private static int countPtMxDescriptors() {
        File directory = new File("/proc/self/fd");
        String[] names = directory.list();
        if (names == null) throw new IllegalStateException("cannot list /proc/self/fd");
        int count = 0;
        for (String name : names) {
            try {
                if (Os.readlink(directory.getAbsolutePath() + "/" + name).toLowerCase().contains("ptmx")) count++;
            } catch (ErrnoException ignored) {
                // A descriptor may close between listing /proc/self/fd and readlink().
            }
        }
        return count;
    }

    private static String readLink(String path) {
        try {
            return Os.readlink(path);
        } catch (ErrnoException failure) {
            return "readlink-error:" + failure.errno;
        }
    }

    private static boolean waitUntil(Condition condition, long timeoutMillis) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            try {
                if (condition.test()) return true;
            } catch (Throwable ignored) {
                // Continue within the bounded polling window; report the final observation below.
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        try {
            return condition.test();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String printable(char value) {
        if (value == '\0') return "<NUL>";
        if (value == ' ') return "<space>";
        return Character.toString(value);
    }

    private static String safeMessage(Throwable failure) {
        return failure.getMessage() == null ? "no detail" : failure.getMessage().replace('\n', ' ');
    }

    private interface Condition { boolean test() throws Exception; }

    private static final class Observation {
        StringBuilder ascii = new StringBuilder();
        char asciiCell;
        char chineseCell;
        char wenCell;
        int chineseWidth;
        char redCell;
        char inverseCell;
        long redStyle;
        long inverseStyle;
        char cursorCell;
        int cursorRow = -1;
        int cursorCol = -1;

        boolean hasAsciiAndCjk() {
            return "ASCII_OK|".equals(ascii.toString()) && chineseCell == '中' && chineseWidth == 2 && wenCell == '文';
        }
    }

    private static final class Results {
        int proofCount;
        int failureCount;

        void proof(String name, boolean passed, String witness) {
            proofCount++;
            if (!passed) failureCount++;
            System.out.println((passed ? "PASS" : "FAIL") + " | " + name + " | " + witness);
        }
    }

    private static final class Client implements TerminalSessionClient {
        final AtomicInteger shellPid = new AtomicInteger(-1);
        volatile RuntimeException startupFault;
        final AtomicInteger rejections = new AtomicInteger(), rejectedPaste = new AtomicInteger();
        final AtomicInteger finishedCallbackCount = new AtomicInteger();
        final AtomicReference<TerminalSession> finishedSession = new AtomicReference<>();
        final AtomicReference<String> firstError = new AtomicReference<>();

        @Override public void onTextChanged(TerminalSession changedSession) { }
        @Override public void onTitleChanged(TerminalSession changedSession) { }
        @Override public void onSessionFinished(TerminalSession session) {
            finishedSession.set(session);
            finishedCallbackCount.incrementAndGet();
        }
        @Override public void onCopyTextToClipboard(TerminalSession session, String text) { }
        @Override public void onPasteTextFromClipboard(TerminalSession session) { }
        @Override public void onBell(TerminalSession session) { }
        @Override public void onColorsChanged(TerminalSession session) { }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public void setTerminalShellPid(TerminalSession session, int pid) {
            shellPid.set(pid);
            if (startupFault != null) throw startupFault;
        }
        @Override public void onInputRejected(TerminalSession session) {
            if (Looper.myLooper() == Looper.getMainLooper()) rejections.incrementAndGet();
        }
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) { firstError.compareAndSet(null, tag + ": " + message); }
        @Override public void logWarn(String tag, String message) {
            if (message.contains("paste") && message.contains("OVERLOADED")) rejectedPaste.incrementAndGet();
        }
        @Override public void logInfo(String tag, String message) { }
        @Override public void logDebug(String tag, String message) { }
        @Override public void logVerbose(String tag, String message) { }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception exception) {
            firstError.compareAndSet(null, tag + ": " + message + " " + exception);
        }
        @Override public void logStackTrace(String tag, Exception exception) {
            firstError.compareAndSet(null, tag + ": " + exception);
        }
    }
}
