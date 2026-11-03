package com.termux.terminal;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import junit.framework.TestCase;

/**
 * Android-standard compliance probe for the parser-worker thread separation.
 * Each test maps to one Android threading standard; a FAIL means a pinned
 * violation of that standard in the current production wiring, not a harness
 * failure. Run on real ART via ArtJUnitMain (main Looper prepared).
 */
public class ThreadingStandardProbeTest extends TestCase {

    static final class RecordingClient implements TerminalSessionClient {
        final List<String> events = new ArrayList<>();
        synchronized void rec(String what) {
            events.add(what + "@" + Thread.currentThread().getName());
        }
        public void onTextChanged(TerminalSession s) { rec("text"); }
        public void onSessionFinished(TerminalSession s) { rec("finished"); }
        public void onTitleChanged(TerminalSession s) { rec("title"); }
        public void onCopyTextToClipboard(TerminalSession s, String t) { rec("copy"); }
        public void onPasteTextFromClipboard(TerminalSession s) { rec("paste"); }
        public void onBell(TerminalSession s) { rec("bell"); }
        public void onColorsChanged(TerminalSession s) { rec("colors"); }
        public void onTerminalCursorStateChange(boolean state) { rec("cursor"); }
        public void setTerminalShellPid(TerminalSession s, int pid) { rec("pid"); }
        public Integer getTerminalCursorStyle() { return null; }
        public void logError(String t, String m) { }
        public void logWarn(String t, String m) { }
        public void logInfo(String t, String m) { }
        public void logDebug(String t, String m) { }
        public void logVerbose(String t, String m) { }
        public void logStackTraceWithMessage(String t, String m, Exception e) { }
        public void logStackTrace(String t, Exception e) { }
        synchronized List<String> snapshot() { return new ArrayList<>(events); }
    }

    private TerminalSession newSession(RecordingClient client) {
        return new TerminalSession("/system/bin/sh", "/", new String[]{"sh"},
            new String[]{"PATH=/system/bin"}, 48, client);
    }

    /** Contract: every UI-facing callback must land on the main thread.
     *  Production wiring: worker calls session.titleChanged/onBell/... which call
     *  the RAW mClient. Feed OSC title + BEL + color query from a worker thread
     *  and record where the raw client observes them. */
    public void testRawOutputCallbacksLandOnMainThread() throws Exception {
        RecordingClient client = new RecordingClient();
        TerminalSession session = newSession(client);
        TerminalEmulator emulator = new TerminalEmulator(session, 80, 24, 8, 16, 48, client);
        Thread worker = new Thread(() -> {
            String seq = "\033]0;probe-title\007"      // OSC title
                + "\007"                              // BEL
                + "\033]4;1;?\007";                   // OSC 4 color query -> colors/write path
            byte[] b = seq.getBytes();
            emulator.append(b, b.length);
        }, "probe-worker");
        worker.start(); worker.join(5000);
        List<String> events = client.snapshot();
        assertFalse("no callbacks observed at all", events.isEmpty());
        List<String> offMain = new ArrayList<>();
        for (String e : events) if (!e.endsWith("@main")) offMain.add(e);
        assertTrue("callbacks off main thread (Android UI contract violation): " + offMain,
            offMain.isEmpty());
    }

    /** Contract: the wrapper must deliver callbacks on the dispatcher thread
     *  even when invoked from a worker. This leg is the working half of B04. */
    public void testWrapperDeliversOnDispatcherThread() throws Exception {
        RecordingClient client = new RecordingClient();
        android.os.HandlerThread ht = new android.os.HandlerThread("dispatch-target");
        ht.start();
        Handler dispatcherHandler = new Handler(ht.getLooper());
        TerminalSessionClientMainThreadWrapper.Dispatcher dispatcher =
            new TerminalSessionClientMainThreadWrapper.Dispatcher() {
                public boolean isCurrentThread() { return ht.getLooper() == Looper.myLooper(); }
                public boolean post(Runnable r) { return dispatcherHandler.post(r); }
            };
        TerminalSessionClient wrapped = new TerminalSessionClientMainThreadWrapper(client, dispatcher);
        CountDownLatch latch = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            wrapped.onTitleChanged(null);
            latch.countDown();
        }, "probe-worker");
        worker.start();
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline && client.snapshot().isEmpty()) Thread.sleep(10);
        ht.quitSafely();
        List<String> events = client.snapshot();
        assertFalse("wrapper never delivered", events.isEmpty());
        assertTrue(events.toString(), events.get(0).endsWith("@dispatch-target"));
    }

    /** Contract: snapshot getters must serve the latest frame without taking the
     *  emulator monitor, so a busy worker never blocks the main thread. */
    public void testSnapshotGettersDoNotBlockOnBusyEmulator() throws Exception {
        RecordingClient client = new RecordingClient();
        TerminalSession session = newSession(client);
        TerminalEmulator emulator = new TerminalEmulator(session, 80, 24, 8, 16, 48, client);
        // Publish one real frame so mLatestFrame is set.
        java.lang.reflect.Field f = TerminalSession.class.getDeclaredField("mLatestFrame");
        f.setAccessible(true);
        f.set(session, new TerminalModelFrame(emulator, 0, null, 0, null));
        Thread holder = new Thread(() -> {
            synchronized (emulator) {
                try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
            }
        }, "monitor-holder");
        holder.start();
        Thread.sleep(100); // let holder take the monitor
        long start = System.nanoTime();
        session.getCursorRow(); session.getCursorCol(); session.getScreenActiveRows();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        holder.join(5000);
        assertTrue("getter blocked " + elapsedMs + "ms on busy emulator monitor", elapsedMs < 500);
    }

    /** Contract: input written before the shell exists must neither crash nor
     *  synchronously mutate the emulator (official write() guard is pid>0). */
    public void testInputBeforeShellStartIsInert() {
        RecordingClient client = new RecordingClient();
        TerminalSession session = newSession(client);
        TerminalEmulator emulator = new TerminalEmulator(session, 80, 24, 8, 16, 48, client);
        int before = emulator.getScreen().getActiveTranscriptRows();
        int eventsBeforeWrite = client.snapshot().size(); // constructor side effects are baseline
        session.write("echo hi\n".getBytes(), 0, 8);
        assertEquals(before, emulator.getScreen().getActiveTranscriptRows());
        assertEquals("write before shell start fired callbacks", eventsBeforeWrite, client.snapshot().size());
    }

    /** Contract: worker thread must be named, joinable and fully terminate on stop. */
    public void testWorkerLifecycleTerminatesCleanly() throws Exception {
        RecordingClient client = new RecordingClient();
        TerminalSession session = newSession(client);
        TerminalEmulator emulator = new TerminalEmulator(session, 80, 24, 8, 16, 48, client);
        ByteQueue queue = new ByteQueue(64 * 1024);
        TerminalParserWorker worker = new TerminalParserWorker(emulator, queue, null, client, null, 64 * 1024, 32 * 1024);
        worker.start();
        byte[] data = "hello worker\r\n".getBytes();
        queue.write(data, 0, data.length);
        worker.requestAppend();
        Thread.sleep(300);
        worker.stop();
        assertTrue("worker did not stop within 10s", worker.awaitStopped(10_000));
    }
}
