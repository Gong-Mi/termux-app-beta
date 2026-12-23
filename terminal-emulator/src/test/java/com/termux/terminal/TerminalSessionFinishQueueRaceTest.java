package com.termux.terminal;

import junit.framework.TestCase;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Regression coverage for bytes racing the parser worker's final queue drain. */
public class TerminalSessionFinishQueueRaceTest extends TestCase {

    private static final class Fixture {
        final TerminalSessionClient client = (TerminalSessionClient) java.lang.reflect.Proxy.newProxyInstance(
            TerminalSessionClient.class.getClassLoader(), new Class<?>[] { TerminalSessionClient.class },
            (proxy, method, args) -> null);
        final TerminalSession session = new TerminalSession(
            "/unused", "/unused", new String[0], new String[0], null, client);
        final TerminalEmulator emulator = new TerminalEmulator(session, 40, 4, 8, 16, null, client);
        final ByteQueue inputQueue = session.mProcessToTerminalIOQueue;
        final TerminalParserWorker worker;

        Fixture() {
            session.mEmulator = emulator;
            worker = new TerminalParserWorker(emulator, inputQueue, null, client, session, 4096, 4096);
        }

        Thread workerThread() throws Exception {
            Field field = TerminalParserWorker.class.getDeclaredField("mThread");
            field.setAccessible(true);
            return (Thread) field.get(worker);
        }
    }

    /**
     * Hold the session monitor so FINISH cannot get past cleanupResources. Reaching
     * BLOCKED proves the worker completed its last queue drain and is at cleanup.
     * A producer write at this point must be rejected, not left behind a closed queue.
     */
    public void testFinishSealsQueueBeforeWaitingForSessionCleanup() throws Exception {
        Fixture f = new Fixture();
        byte[] queued = "queued-before-finish".getBytes(StandardCharsets.UTF_8);
        assertTrue(f.inputQueue.write(queued, 0, queued.length));
        Thread workerThread = f.workerThread();
        final boolean[] lateWriteAccepted = { true };
        boolean started = false;

        try {
            synchronized (f.session) {
                f.worker.requestFinish(0);
                f.worker.start();
                started = true;
                assertTrue("worker did not reach the cleanup boundary",
                    awaitState(workerThread, Thread.State.BLOCKED, 3000));
                byte[] late = "late".getBytes(StandardCharsets.UTF_8);
                lateWriteAccepted[0] = f.inputQueue.write(late, 0, late.length);
            }

            assertTrue("finish must stop the parser worker", f.worker.awaitStopped(3000));
            assertFalse("no writer may append after the final drain and before queue close",
                lateWriteAccepted[0]);
            assertFalse("queue must not retain bytes after finish", f.inputQueue.hasData());
            assertTrue("bytes queued before finish must be parsed",
                f.session.getScreenTranscriptText().toString().contains("queued-before-finish"));
        } finally {
            if (started) {
                f.worker.stop();
                assertTrue("parser worker leaked", f.worker.awaitStopped(3000));
            } else {
                f.worker.abort();
            }
            f.inputQueue.close();
            f.session.mTerminalToProcessIOQueue.close();
        }
    }

    public void testReaderTailPublishedDuringFinishWaitIsDrained() throws Exception {
        Fixture f = new Fixture();
        Thread reader = null;
        boolean started = false;
        try {
            f.worker.requestFinish(0);
            f.worker.start();
            started = true;
            assertTrue("finish did not enter its bounded reader-completion wait",
                awaitState(f.workerThread(), Thread.State.TIMED_WAITING, 3000));

            byte[] tail = "reader-tail".getBytes(StandardCharsets.UTF_8);
            final boolean[] writeAccepted = { false };
            reader = new Thread(() -> {
                writeAccepted[0] = f.inputQueue.write(tail, 0, tail.length);
                f.session.markProcessReaderFinished();
            }, "D013-controlled-pty-reader");
            reader.start();
            reader.join(3000);
            assertFalse("controlled reader leaked", reader.isAlive());
            assertTrue("reader tail must be admitted before reader-finished publication", writeAccepted[0]);

            assertTrue("finish did not complete after reader publication", f.worker.awaitStopped(3000));
            assertFalse("final drain and close must leave no queued tail", f.inputQueue.hasData());
            assertTrue("reader tail must be appended before the finish banner",
                f.session.getScreenTranscriptText().toString().contains("reader-tail"));
        } finally {
            if (reader != null && reader.isAlive()) {
                reader.interrupt();
                reader.join(1000);
            }
            if (started) {
                f.worker.stop();
                assertTrue("parser worker leaked", f.worker.awaitStopped(3000));
            } else {
                f.worker.abort();
            }
            f.inputQueue.close();
            if (reader != null) {
                reader.join(1000);
                assertFalse("reader thread leaked after queue close", reader.isAlive());
            }
            f.session.mTerminalToProcessIOQueue.close();
        }
    }

    public void testBlockedReaderWriterIsReleasedAndItsTailIsDrained() throws Exception {
        Fixture f = new Fixture();
        Thread reader = null;
        boolean started = false;
        try {
            Field bufferField = ByteQueue.class.getDeclaredField("mBuffer");
            bufferField.setAccessible(true);
            byte[] fullQueue = new byte[((byte[]) bufferField.get(f.inputQueue)).length];
            java.util.Arrays.fill(fullQueue, (byte) 'x');
            assertTrue("fixture must fill the real session input queue",
                f.inputQueue.write(fullQueue, 0, fullQueue.length));

            byte[] tail = "BACKPRESSURE-TAIL".getBytes(StandardCharsets.UTF_8);
            final boolean[] writeAccepted = { false };
            reader = new Thread(() -> {
                writeAccepted[0] = f.inputQueue.write(tail, 0, tail.length);
                f.session.markProcessReaderFinished();
            }, "D013-blocked-pty-reader");
            reader.start();
            assertTrue("reader was not blocked by the full input queue",
                awaitState(reader, Thread.State.WAITING, 3000));

            f.worker.requestFinish(0);
            f.worker.start();
            started = true;

            reader.join(3000);
            assertFalse("reader did not leave the full-queue write after drain", reader.isAlive());
            assertTrue("reader's pending PTY bytes must be admitted after space is freed", writeAccepted[0]);
            assertTrue("finish did not stop after the blocked reader completed", f.worker.awaitStopped(3000));
            assertFalse("no queue data may remain after finish", f.inputQueue.hasData());
            assertTrue("blocked reader tail must survive the final drain",
                f.session.getScreenTranscriptText().toString().contains("BACKPRESSURE-TAIL"));
        } finally {
            if (reader != null && reader.isAlive()) {
                reader.interrupt();
                reader.join(1000);
            }
            if (started) {
                f.worker.stop();
                assertTrue("parser worker leaked", f.worker.awaitStopped(3000));
            } else {
                f.worker.abort();
            }
            f.inputQueue.close();
            if (reader != null) {
                reader.join(1000);
                assertFalse("reader thread leaked after queue close", reader.isAlive());
            }
            f.session.mTerminalToProcessIOQueue.close();
        }
    }

    private static boolean awaitState(Thread thread, Thread.State expected, long timeoutMs)
        throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == expected) return true;
            if (thread.getState() == Thread.State.TERMINATED) return false;
            Thread.sleep(1);
        }
        return thread.getState() == expected;
    }
}
