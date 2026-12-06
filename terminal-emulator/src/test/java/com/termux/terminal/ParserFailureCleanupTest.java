package com.termux.terminal;

import junit.framework.TestCase;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Failure containment must terminate resources/state, not merely count a callback. */
public class ParserFailureCleanupTest extends TestCase {
    private static final class Output extends TerminalOutput {
        public void write(byte[] d, int o, int n) { }
        public void titleChanged(String a, String b) { }
        public void onCopyTextToClipboard(String t) { }
        public void onPasteTextFromClipboard() { }
        public void onBell() { }
        public void onColorsChanged() { }
    }
    private static final class Fixture implements AutoCloseable {
        final AtomicInteger finished = new AtomicInteger();
        final AtomicInteger textChanged = new AtomicInteger();
        final AtomicReference<Throwable> escaped = new AtomicReference<>();
        final TerminalSession session;
        final TerminalParserWorker worker;
        Fixture(Throwable fault, boolean throwingLogger) throws Exception {
            TerminalSessionClient client = (TerminalSessionClient) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{TerminalSessionClient.class}, (p, m, a) -> {
                    if (m.getName().equals("onSessionFinished")) finished.incrementAndGet();
                    if (m.getName().equals("onTextChanged")) textChanged.incrementAndGet();
                    if (throwingLogger && m.getName().equals("logError"))
                        throw new IllegalStateException("secondary logger failure");
                    return null;
                });
            session = new TerminalSession("/unused", "/", new String[0], new String[0], 100, client);
            TerminalEmulator emulator = new TerminalEmulator(new Output(), 80, 24, 8, 16, 100, client);
            session.mEmulator = emulator;
            TerminalFrameSink failingSink = frame -> {
                if (fault instanceof Error) throw (Error) fault;
                throw (RuntimeException) fault;
            };
            worker = new TerminalParserWorker(emulator, session.mProcessToTerminalIOQueue,
                failingSink, client, session, 65536, 32768);
            Field wf = TerminalSession.class.getDeclaredField("mParserWorker"); wf.setAccessible(true); wf.set(session, worker);
            // Match the production Session route, including the failed-session publication.
            session.setFrameSink(failingSink);
            Field tf = TerminalParserWorker.class.getDeclaredField("mThread"); tf.setAccessible(true);
            ((Thread) tf.get(worker)).setUncaughtExceptionHandler((t, e) -> escaped.set(e));
        }
        void fail() throws Exception {
            // Fill the queue before starting the worker: start() can immediately fail on
            // the broken sink and close the queues, which made this write racy.
            byte[] text = new byte[]{'x'};
            assertTrue(session.mProcessToTerminalIOQueue.write(text, 0, text.length));
            worker.start();
            worker.requestAppend();
            assertTrue("worker failed to exit", worker.awaitStopped(10000));
        }
        public void close() throws Exception {
            session.mProcessToTerminalIOQueue.close(); session.mTerminalToProcessIOQueue.close();
            worker.stop(); assertTrue("owned worker leaked", worker.awaitStopped(10000));
        }
    }
    public void testSinkFailureClosesQueuesAndRecordsFailureBeforeOneFinish() throws Exception {
        try (Fixture f = new Fixture(new IllegalStateException("sink failure"), false)) {
            f.fail();
            assertNull("ordinary failure escaped", f.escaped.get());
            assertEquals(1, f.finished.get());
            assertEquals("broken final sink must not suppress terminal-state notification", 1, f.textChanged.get());
            assertFalse(f.session.isRunning());
            assertNotNull("logical session failure was not recorded", f.session.getFailureCause());
            assertNull("unstarted fixture has no child exit status", f.session.getProcessExitStatus());
            assertFalse("inbound remains writable after worker death", f.session.mProcessToTerminalIOQueue.write(new byte[]{1}, 0, 1));
            assertFalse("outbound remains writable after worker death", f.session.mTerminalToProcessIOQueue.write(new byte[]{1}, 0, 1));
            f.worker.requestFinish(0);
            f.worker.requestAppend();
            assertEquals("late finish duplicated completion", 1, f.finished.get());
        }
    }
    public void testSecondaryLoggingFailureCannotEscapeOrSkipCleanup() throws Exception {
        try (Fixture f = new Fixture(new IllegalStateException("sink failure"), true)) {
            f.fail();
            assertNull("logging failure escaped containment", f.escaped.get());
            assertFalse(f.session.mProcessToTerminalIOQueue.write(new byte[]{1}, 0, 1));
            assertEquals(1, f.finished.get());
        }
    }
    public void testVirtualMachineErrorIsNotMisrepresentedAsRecoveredSession() throws Exception {
        try (Fixture f = new Fixture(new OutOfMemoryError("synthetic fatal VM error; no real memory pressure"), false)) {
            f.fail();
            assertTrue("fatal VM error was swallowed", f.escaped.get() instanceof VirtualMachineError);
            assertEquals("fatal VM error falsely reported as isolated recovery", 0, f.finished.get());
        }
    }
}
