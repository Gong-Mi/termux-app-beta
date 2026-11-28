
package com.termux.terminal;

import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Direct-ART contracts for TerminalSession frame-sink routes and TerminalSessionClient handoff.
 *
 * <p>Real production classes only: the frozen TerminalSession/TerminalEmulator/TerminalParserWorker
 * and TerminalSessionClientMainThreadWrapper from REV. The only synthetic objects are the two
 * probe-owned clients and sinks. The emulator and worker are injected into the real session after
 * construction because initializeEmulator() would create a PTY; no PTY is created here.</p>
 *
 * <p>The probe runs on /system/bin/app_process64 with a real main Looper. TerminalSession's
 * constructor creates its own Handler(), so it must be constructed on the looper thread.</p>
 */
public final class SessionContractProbe {

    static final String REV = "4e29b7f90c5405dca05afa4212e81396d93ba610";
    static final int COLS = 80, ROWS = 24, CW = 13, CH = 15;
    static final long WAIT_MS = 6000;

    static Thread sMainThread;
    static Handler sMainHandler;
    static final AtomicBoolean sDone = new AtomicBoolean(false);
    static volatile String sCase = "";

    public static void main(String[] args) {
        startNanos();
        sCase = args.length > 0 ? args[0] : "none";
        System.out.println("RUNTIME\tvm=" + System.getProperty("java.vm.name")
            + "\tversion=" + System.getProperty("java.vm.version")
            + "\tuid=" + android.os.Process.myUid()
            + "\trev=" + REV + "\tcase=" + sCase);
        System.out.println("BOOT\tstep=before_prepare_main_looper\tthread=" + Thread.currentThread().getName());
        System.out.flush();

        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(45000); } catch (InterruptedException ignored) { return; }
                if (sDone.get()) return;
                System.out.println("TIMEOUT\tcase=" + sCase + "\twaited_ms=45000");
                for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                    System.out.println("TIMEOUT_THREAD\tname=" + e.getKey().getName()
                        + "\tstate=" + e.getKey().getState());
                    for (StackTraceElement el : e.getValue()) {
                        System.out.println("TIMEOUT_STACK\t" + el);
                    }
                }
                System.out.flush();
                Runtime.getRuntime().halt(3);
            }
        }, "probe-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        try {
            Looper.prepareMainLooper();
            sMainThread = Thread.currentThread();
            sMainHandler = new Handler(Looper.getMainLooper());
            System.out.println("BOOT\tstep=after_prepare_main_looper\tmain=" + sMainThread.getName());
            System.out.flush();

            final CaseResult result = new CaseResult(sCase);
            final Fixture[] fx = new Fixture[1];
            Thread driver = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        final CountDownLatch created = new CountDownLatch(1);
                        final Throwable[] createError = new Throwable[1];
                        sMainHandler.post(() -> {
                            try { fx[0] = new Fixture(); }
                            catch (Throwable t) { createError[0] = t; }
                            finally { created.countDown(); }
                        });
                        if (!created.await(WAIT_MS, TimeUnit.MILLISECONDS))
                            throw new IllegalStateException("main fixture construction timeout");
                        if (createError[0] != null) throw new IllegalStateException("main fixture", createError[0]);
                        runCase(sCase, fx[0], result);
                    } catch (Throwable t) {
                        result.block("probe_exception", t);
                    } finally {
                        if (fx[0] != null) {
                            fx[0].cleanup();
                            try { result.check("owned_worker_joined", fx[0].worker.awaitStopped(2000), "owned worker exited"); }
                            catch (Throwable t) { result.block("cleanup", t); }
                        }
                        sDone.set(true);
                        sMainHandler.post(new Runnable() {
                            @Override public void run() {
                                result.print();
                                System.exit(result.exitCode());
                            }
                        });
                    }
                }
            }, "probe-driver");
            driver.start();
            Looper.loop();
            driver.join(5000);
            Runtime.getRuntime().halt(result.exitCode());
        } catch (Throwable t) {
            System.out.println("CASE\tname=" + sCase + "\tverdict=BLOCKED\treason=bootstrap:"
                + t.getClass().getName() + ":" + t.getMessage());
            t.printStackTrace(System.out);
            System.out.flush();
            Runtime.getRuntime().halt(2);
        }
    }

    static void startNanos() { }

    // ------------------------------------------------------------------ fixture

    static final class Fixture {
        final RecordingClient a = new RecordingClient("A");
        RecordingClient b;
        final TerminalSession session;
        final TerminalEmulator emulator;
        final TerminalParserWorker worker;
        final RecordingSink sink1 = new RecordingSink("S1");
        final RecordingSink sink2 = new RecordingSink("S2");
        final TerminalFrameSink firstRoute;

        Fixture() throws Exception {
            session = new TerminalSession("/unused", "/unused", new String[0], new String[0], null, a);
            TerminalSessionClient emuClient = (TerminalSessionClient) readField(session, "mEmulatorClient");
            if (emuClient == null) throw new IllegalStateException("session mEmulatorClient is null");
            a.attachEmulatorRef(null);
            emulator = new TerminalEmulator(session, COLS, ROWS, CW, CH, null, emuClient);
            a.attachEmulatorRef(emulator);
            worker = new TerminalParserWorker(emulator, session.mProcessToTerminalIOQueue,
                null, emuClient, session, 64 * 1024, 32 * 1024);
            writeField(session, "mEmulator", emulator);
            writeField(session, "mParserWorker", worker);
            session.setFrameSink(sink1);
            firstRoute = (TerminalFrameSink) readField(session, "mFrameSink");
            // Constructor initialization can emit a colors callback on main.
            // Grade only callbacks caused by the later parser payload.
            a.events.clear();
            a.seq.set(0);
            worker.start();
        }

        void append(String text) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (!session.mProcessToTerminalIOQueue.write(bytes, 0, bytes.length)) {
                throw new IllegalStateException("input queue rejected " + bytes.length + " bytes");
            }
            worker.requestAppend();
        }

        String transcript() {
            synchronized (emulator) {
                return emulator.getScreen().getTranscriptText();
            }
        }

        RecordingClient switchClientToB() {
            b = new RecordingClient("B");
            b.attachEmulatorRef(emulator);
            a.updateReturned = true;
            b.updateReturned = true;
            session.updateTerminalSessionClient(b);
            return b;
        }

        void cleanup() {
            try { worker.stop(); } catch (Throwable ignored) { }
            try { worker.awaitStopped(2000); } catch (Throwable ignored) { }
            try { session.mProcessToTerminalIOQueue.close(); } catch (Throwable ignored) { }
            try { session.mTerminalToProcessIOQueue.close(); } catch (Throwable ignored) { }
        }
    }

    // ------------------------------------------------------------------ clients/sinks

    static final class Event {
        final String type;
        final String thread;
        final boolean main;
        final boolean holdsEmulatorLock;
        final int seq;
        final long nanos;
        final boolean afterUpdate;
        final String payload;

        Event(String type, String thread, boolean main, boolean holdsEmulatorLock, int seq,
              long nanos, boolean afterUpdate, String payload) {
            this.type = type; this.thread = thread; this.main = main;
            this.holdsEmulatorLock = holdsEmulatorLock; this.seq = seq; this.nanos = nanos;
            this.afterUpdate = afterUpdate; this.payload = payload;
        }
    }

    static final class RecordingClient implements TerminalSessionClient {
        final String name;
        final List<Event> events = Collections.synchronizedList(new ArrayList<Event>());
        final AtomicInteger seq = new AtomicInteger();
        volatile TerminalEmulator emulator;
        volatile boolean updateReturned;
        volatile String lastCallbackThread;

        RecordingClient(String name) { this.name = name; }
        void attachEmulatorRef(TerminalEmulator e) { emulator = e; }

        void record(String type, String payload) {
            TerminalEmulator e = emulator;
            boolean holds = e != null && Thread.holdsLock(e);
            Event ev = new Event(type, Thread.currentThread().getName(),
                Thread.currentThread() == sMainThread, holds, seq.incrementAndGet(), System.nanoTime(),
                updateReturned, payload);
            events.add(ev);
            lastCallbackThread = ev.thread;
        }

        int count(String type) {
            int n = 0;
            synchronized (events) { for (Event e : events) if (e.type.equals(type)) n++; }
            return n;
        }

        Event first(String type) {
            synchronized (events) { for (Event e : events) if (e.type.equals(type)) return e; }
            return null;
        }

        Event last(String type) {
            Event found = null;
            synchronized (events) { for (Event e : events) if (e.type.equals(type)) found = e; }
            return found;
        }

        boolean waitCount(String type, int want) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
            while (System.nanoTime() < deadline) {
                if (count(type) >= want) return true;
                Thread.sleep(5);
            }
            return count(type) >= want;
        }

        @Override public void onTextChanged(TerminalSession s) { record("text", null); }
        @Override public void onTitleChanged(TerminalSession s) { record("title", null); }
        @Override public void onSessionFinished(TerminalSession s) { record("finish", null); }
        @Override public void onCopyTextToClipboard(TerminalSession s, String text) { record("copy", text); }
        @Override public void onPasteTextFromClipboard(TerminalSession s) { record("paste", null); }
        @Override public void onBell(TerminalSession s) { record("bell", null); }
        @Override public void onColorsChanged(TerminalSession s) { record("colors", null); }
        @Override public void onTerminalCursorStateChange(boolean state) { record("cursor", String.valueOf(state)); }
        @Override public void setTerminalShellPid(TerminalSession s, int pid) { record("pid", String.valueOf(pid)); }
        @Override public Integer getTerminalCursorStyle() { return Integer.valueOf(0); }
        @Override public void logError(String tag, String msg) { }
        @Override public void logWarn(String tag, String msg) { }
        @Override public void logInfo(String tag, String msg) { }
        @Override public void logDebug(String tag, String msg) { }
        @Override public void logVerbose(String tag, String msg) { }
        @Override public void logStackTraceWithMessage(String tag, String msg, Exception e) { }
        @Override public void logStackTrace(String tag, Exception e) { }
    }

    static final class RecordingSink implements TerminalFrameSink {
        final String name;
        final List<TerminalModelFrame> frames = Collections.synchronizedList(new ArrayList<TerminalModelFrame>());
        final AtomicInteger captureChecks = new AtomicInteger();
        volatile boolean accept = true;

        RecordingSink(String name) { this.name = name; }

        @Override public void publishFrame(TerminalModelFrame frame) { frames.add(frame); }
        @Override public boolean shouldCaptureSnapshot() {
            captureChecks.incrementAndGet();
            return accept;
        }

        int size() { return frames.size(); }
        TerminalModelFrame last() {
            synchronized (frames) { return frames.isEmpty() ? null : frames.get(frames.size() - 1); }
        }
        TerminalModelFrame waitFrameContaining(String needle, int fromIndex) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
            while (System.nanoTime() < deadline) {
                synchronized (frames) {
                    for (int i = fromIndex; i < frames.size(); i++) {
                        TerminalModelFrame f = frames.get(i);
                        if (f.screen.getTranscriptText().contains(needle)) return f;
                    }
                }
                Thread.sleep(5);
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ cases

    static void runCase(String name, Fixture f, CaseResult r) throws Exception {
        if ("session-terminaloutput-bypasses-main-wrapper".equals(name)) {
            caseCallbackThread(f, r);
        } else if ("detach-reattach-frame-handoff".equals(name)) {
            caseDetachReattach(f, r);
        } else if ("client-handoff-queued-text-vs-finish".equals(name)) {
            caseClientHandoff(f, r);
        } else {
            r.block("unknown_case", new IllegalArgumentException(name));
        }
    }

    /** FAIL on the frozen tree: title/BEL/colors/OSC52 reach the raw client on the parser thread. */
    static void caseCallbackThread(Fixture f, CaseResult r) throws Exception {
        RecordingClient a = f.a;
        f.append("HELLO\007\033]0;FIRST-TITLE\007\033]10;rgb:ffff/0000/0000\007\033]52;c;SGk=\007\033[?25l");
        if (!a.waitCount("text", 1) || !a.waitCount("title", 1) || !a.waitCount("bell", 1)
            || !a.waitCount("colors", 1) || !a.waitCount("copy", 1) || !a.waitCount("cursor", 1)) {
            r.fail("callback_timeout", "A counts text=" + a.count("text") + " title=" + a.count("title")
                + " bell=" + a.count("bell") + " colors=" + a.count("colors")
                + " copy=" + a.count("copy") + " cursor=" + a.count("cursor"));
            return;
        }
        for (String type : new String[] { "title", "bell", "colors", "copy", "text", "cursor" }) {
            r.obs("callback_a_" + type, a.first(type));
        }
        r.check("a_title_main", a.first("title").main, "title on main");
        r.check("a_bell_main", a.first("bell").main, "bell on main");
        r.check("a_colors_main", a.first("colors").main, "colors on main");
        r.check("a_copy_main", a.first("copy").main, "OSC52 copy on main");
        r.check("a_text_main", a.first("text").main, "text change on main");
        r.check("a_cursor_main", a.first("cursor").main, "cursor state on main");
        r.check("a_title_does_not_hold_emulator_lock", !a.first("title").holdsEmulatorLock,
            "main callback must not execute under the parser's emulator monitor");

        final CountDownLatch switched = new CountDownLatch(1);
        final Throwable[] err = new Throwable[1];
        sMainHandler.post(new Runnable() {
            @Override public void run() {
                try { f.switchClientToB(); } catch (Throwable t) { err[0] = t; }
                finally { switched.countDown(); }
            }
        });
        if (!switched.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
            r.fail("switch_timeout", "main did not run updateTerminalSessionClient");
            return;
        }
        if (err[0] != null) { r.block("switch_exception", err[0]); return; }
        RecordingClient b = f.b;
        f.append("\007\033]0;SECOND-TITLE\007\033]52;c;SGk=\007");
        if (!b.waitCount("title", 1) || !b.waitCount("bell", 1) || !b.waitCount("copy", 1)
            || !b.waitCount("text", 1)) {
            r.fail("handoff_callback_timeout", "B counts title=" + b.count("title")
                + " bell=" + b.count("bell") + " copy=" + b.count("copy")
                + " text=" + b.count("text"));
            return;
        }
        r.obs("callback_b_title", b.first("title"));
        r.obs("callback_b_text", b.first("text"));
        r.check("a_title_not_duplicated", a.count("title") == 1, "old client saw only batch 1 title");
        r.check("b_title_main", b.first("title").main, "title on main after handoff");
        r.check("b_bell_main", b.first("bell").main, "bell on main after handoff");
        r.check("b_copy_main", b.first("copy").main, "OSC52 copy on main after handoff");
        r.check("b_text_main", b.first("text").main, "text change on main after handoff");
        r.finalizeVerdict("raw TerminalOutput callbacks bypass mEmulatorClient; expected main-thread delivery");
    }

    /** Baseline contract: detach suppresses frames; the next publish trigger carries detached output. */
    static void caseDetachReattach(Fixture f, CaseResult r) throws Exception {
        f.append("FIRST");
        TerminalModelFrame first = f.sink1.waitFrameContaining("FIRST", 0);
        if (first == null) { r.fail("first_frame_missing", "S1 frames=" + f.sink1.size()); return; }
        r.obs("attached_first_frame", summary(first));
        r.check("cache_is_attached_frame", readField(f.session, "mLatestFrame") == first,
            "mLatestFrame is the frame published through the attached route");

        final CountDownLatch detached = new CountDownLatch(1);
        sMainHandler.post(new Runnable() {
            @Override public void run() {
                try { f.session.detachFrameSink(); } finally { detached.countDown(); }
            }
        });
        if (!detached.await(WAIT_MS, TimeUnit.MILLISECONDS)) { r.fail("detach_timeout", "main blocked"); return; }
        int detachedFrom = f.sink1.size();
        r.check("detach_clears_cache", readField(f.session, "mLatestFrame") == null,
            "detach clears mLatestFrame");
        TerminalFrameSink current = (TerminalFrameSink) readField(f.session, "mFrameSink");
        r.check("detached_refuses_capture", !current.shouldCaptureSnapshot(),
            "detached route must refuse snapshot capture");

        f.append("SECOND");
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (!f.transcript().contains("FIRSTSECOND") && System.nanoTime() < deadline) Thread.sleep(5);
        r.check("detached_output_parsed", f.transcript().contains("FIRSTSECOND"),
            "worker keeps parsing while detached");
        Thread.sleep(300);
        r.check("no_frames_while_detached", f.sink1.size() == detachedFrom,
            "S1 frames while detached=" + (f.sink1.size() - detachedFrom));
        r.check("detached_getter_reads_live_emulator",
            f.session.getScreenTranscriptText().toString().contains("SECOND"),
            "snapshot getter falls back to live emulator");

        sMainHandler.post(new Runnable() {
            @Override public void run() {
                try { f.session.setFrameSink(f.sink2); } catch (Throwable ignored) { }
            }
        });
        Thread.sleep(500); // bounded observation, not a pass criterion
        int beforeTrigger = f.sink2.size();
        r.note("frames_before_publish_trigger", String.valueOf(beforeTrigger));

        f.worker.requestResize(COLS, ROWS, CW, CH);
        TerminalModelFrame reattached = f.sink2.waitFrameContaining("FIRSTSECOND", 0);
        if (reattached == null) {
            r.fail("reattach_frame_missing", "S2 frames=" + f.sink2.size()
                + " before_trigger=" + beforeTrigger);
            return;
        }
        r.obs("reattach_frame", summary(reattached));
        r.check("reattach_frame_has_detached_output",
            reattached.screen.getTranscriptText().contains("DETACHED") == false
                && reattached.screen.getTranscriptText().contains("FIRSTSECOND"),
            "reattached frame carries both appends");
        r.check("reattach_cache_is_current_route_frame",
            readField(f.session, "mLatestFrame") == f.sink2.last(),
            "mLatestFrame is the newest frame through the reattached route");

        TerminalModelFrame stale = new TerminalModelFrame(f.emulator, 0, null, 0);
        int sink2Before = f.sink2.size();
        Object cacheBefore = readField(f.session, "mLatestFrame");
        f.firstRoute.publishFrame(stale);
        Thread.sleep(200);
        r.check("retired_route_cannot_publish", f.sink2.size() == sink2Before,
            "retired route delivered to the reattached sink");
        r.check("retired_route_cannot_rewrite_cache", readField(f.session, "mLatestFrame") == cacheBefore,
            "retired route rewrote mLatestFrame");
        r.finalizeVerdict("detach/reattach frame routing contract");
    }

    /** Real Handler queue: text queued before handoff stays with the old wrapper; finish uses B. */
    static void caseClientHandoff(Fixture f, CaseResult r) throws Exception {
        final RecordingClient a = f.a;
        final CountDownLatch blockerEntered = new CountDownLatch(1);
        final CountDownLatch releaseBlocker = new CountDownLatch(1);
        final CountDownLatch updateDone = new CountDownLatch(1);
        final Throwable[] updateError = new Throwable[1];

        sMainHandler.post(new Runnable() {
            @Override public void run() {
                blockerEntered.countDown();
                try { releaseBlocker.await(WAIT_MS, TimeUnit.MILLISECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                try { f.switchClientToB(); }
                catch (Throwable t) { updateError[0] = t; }
                finally { updateDone.countDown(); }
            }
        });
        if (!blockerEntered.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
            r.block("blocker_not_run", new IllegalStateException("main looper did not start blocker"));
            return;
        }

        f.append("ONE");
        if (f.sink1.waitFrameContaining("ONE", 0) == null) {
            r.fail("first_publish_missing", "S1 frames=" + f.sink1.size());
            return;
        }
        f.worker.requestResize(COLS, ROWS, CW, CH);
        if (f.sink1.waitFrameContaining("ONE", 1) == null) {
            r.fail("barrier_publish_missing", "second frame after append not observed");
            return;
        }
        releaseBlocker.countDown();
        if (!updateDone.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
            r.fail("handoff_timeout", "updateTerminalSessionClient did not return");
            return;
        }
        if (updateError[0] != null) { r.block("handoff_exception", updateError[0]); return; }
        if (!a.waitCount("text", 1)) { r.fail("queued_text_lost", "A text=" + a.count("text")); return; }
        Event queuedText = a.first("text");
        r.obs("queued_text_old_client", queuedText);
        r.check("queued_text_delivered_after_handoff_update", queuedText.afterUpdate,
            "queued text ran after updateTerminalSessionClient returned");
        r.check("queued_text_on_main", queuedText.main, "queued text on main");
        r.check("old_client_has_no_finish_yet", a.count("finish") == 0, "A finish before finish request");

        RecordingClient b = f.b;
        f.append("TWO");
        if (f.sink1.waitFrameContaining("TWO", 2) == null) {
            r.fail("second_publish_missing", "S1 frames=" + f.sink1.size());
            return;
        }
        if (!b.waitCount("text", 1)) { r.fail("new_client_text_missing", "B text=" + b.count("text")); return; }
        r.obs("new_client_text", b.first("text"));
        r.check("new_client_text_on_main", b.first("text").main, "B text on main");

        boolean jni;
        try { Class.forName("com.termux.terminal.JNI"); jni = true; }
        catch (Throwable t) { jni = false; }
        if (!jni) {
            r.note("finish_subcheck", "BLOCKED: libtermux shim not loadable; text handoff observed only");
            r.block("jni_shim_unavailable", new IllegalStateException("System.loadLibrary(termux) failed"));
            return;
        }
        f.worker.requestFinish(0);
        if (!b.waitCount("finish", 1)) {
            r.fail("finish_missing", "B finish=" + b.count("finish") + " A finish=" + a.count("finish"));
            return;
        }
        r.obs("finish_new_client", b.first("finish"));
        r.check("finish_on_new_client", b.count("finish") == 1, "B finish count");
        r.check("finish_on_main", b.first("finish").main, "finish on main");
        r.check("finish_after_handoff", b.first("finish").afterUpdate, "finish after handoff");
        r.check("old_client_no_finish", a.count("finish") == 0, "old client got finish");
        r.check("queued_text_before_finish", queuedText.nanos < b.first("finish").nanos,
            "queued text precedes finish in callback time order");
        r.check("session_exit_status", f.session.getExitStatus() == 0, "session exit status");
        r.finalizeVerdict("client handoff with a real Handler queue");
    }

    static String summary(TerminalModelFrame f) {
        return "rev=" + f.screenRevision + " dirty=" + f.dirtyMutationCount
            + " rows=" + f.rows + " text=" + f.screen.getTranscriptText().replace("\n", "\\n");
    }

    // ------------------------------------------------------------------ result plumbing

    static final class CaseResult {
        final String name;
        final Map<String, String> obs = new TreeMap<String, String>();
        final List<String> failures = new ArrayList<String>();
        String blockReason;

        CaseResult(String name) { this.name = name; }

        void note(String k, String v) { obs.put(k, v); }
        void obs(String k, Event e) {
            if (e == null) { obs.put(k, "null"); return; }
            obs.put(k, "thread=" + e.thread + " main=" + e.main + " holds_lock=" + e.holdsEmulatorLock
                + " seq=" + e.seq + " after_update=" + e.afterUpdate
                + (e.payload == null ? "" : " payload=" + e.payload));
        }
        void obs(String k, String v) { obs.put(k, v); }
        void check(String id, boolean ok, String what) {
            obs.put("check_" + id, ok ? "ok" : "FAILED");
            if (!ok) failures.add(id + ": " + what);
        }
        void fail(String id, String detail) {
            obs.put("check_" + id, "FAILED");
            failures.add(id + ": " + detail);
        }
        void block(String id, Throwable t) {
            blockReason = id + ":" + t.getClass().getName() + ":" + t.getMessage();
            obs.put("blocked", blockReason);
        }
        void finalizeVerdict(String contract) {
            obs.put("contract", contract);
        }
        String verdict() {
            if (blockReason != null) return "BLOCKED";
            return failures.isEmpty() ? "PASS" : "FAIL";
        }
        int exitCode() {
            String v = verdict();
            return v.equals("PASS") ? 0 : v.equals("FAIL") ? 1 : 2;
        }
        void print() {
            for (Map.Entry<String, String> e : obs.entrySet()) {
                System.out.println("OBS\tcase=" + name + "\tkey=" + e.getKey() + "\tvalue=" + e.getValue());
            }
            System.out.println("CASE\tname=" + name + "\tverdict=" + verdict()
                + "\tfailures=" + failures.size()
                + (blockReason == null ? "" : "\treason=" + blockReason));
            for (String f : failures) System.out.println("FAILURE\tcase=" + name + "\t" + f);
            System.out.flush();
        }
    }

    // ------------------------------------------------------------------ reflection helpers

    static Object readField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    static void writeField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
