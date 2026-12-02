package com.termux.terminal;

import junit.framework.TestCase;

import java.io.FileDescriptor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Regression contracts for the PTY duplex lock protocol.
 *
 * <p>The bug these tests guard against: the reader and writer shared one
 * monitor, so a reader sitting in a 50 ms poll blocked interactive writes for
 * the remainder of that poll (measured as ~230 ms stalls on device). If the two
 * direction monitors are ever collapsed into one again, or close stops
 * publishing the request before waiting, these tests fail.</p>
 */
public class PtyStreamGateTest extends TestCase {

    private static final long WAIT_MS = 5_000;

    /** Reader holding its direction monitor must not block a pending writer. */
    public void testIdleReaderMonitorDoesNotBlockWriter() throws Exception {
        PtyStreamGate gate = new PtyStreamGate();
        CountDownLatch readerHoldsInput = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        CountDownLatch writerEntered = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicLong writerElapsedMs = new java.util.concurrent.atomic.AtomicLong(-1);
        Thread reader = new Thread(() -> {
            synchronized (gate.inputMonitor()) {
                readerHoldsInput.countDown();
                await(releaseReader);
            }
        }, "pty-test-reader");
        Thread writer = new Thread(() -> {
            long start = System.nanoTime();
            synchronized (gate.outputMonitor()) {
                // Writer enters its critical section while the reader still polls.
            }
            writerElapsedMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            writerEntered.countDown();
        }, "pty-test-writer");
        reader.start();
        assertTrue(readerHoldsInput.await(WAIT_MS, TimeUnit.MILLISECONDS));
        writer.start();

        boolean enteredWhileReaderHeld = writerEntered.await(100, TimeUnit.MILLISECONDS);
        releaseReader.countDown();
        reader.join(WAIT_MS);
        writer.join(WAIT_MS);

        assertTrue("writer blocked behind the idle reader (elapsed=" +
                writerElapsedMs.get() + " ms)", enteredWhileReaderHeld);
        assertTrue("writer waited " + writerElapsedMs.get() + " ms behind the idle reader",
            writerElapsedMs.get() < 100);
    }

    /** Close publishes the request before it waits for the direction monitors. */
    public void testCloseRequestIsVisibleBeforeMonitorWait() throws Exception {
        PtyStreamGate gate = new PtyStreamGate();
        gate.register(new FileDescriptor(), new FileDescriptor());

        CountDownLatch readerHoldsInput = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        CountDownLatch closerStarted = new CountDownLatch(1);
        AtomicReference<PtyStreamGate.Fds> detached = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            synchronized (gate.inputMonitor()) {
                readerHoldsInput.countDown();
                await(releaseReader);
            }
        }, "pty-test-reader");
        Thread closer = new Thread(() -> {
            closerStarted.countDown();
            detached.set(gate.requestClose());
        }, "pty-test-closer");
        reader.start();
        assertTrue(readerHoldsInput.await(WAIT_MS, TimeUnit.MILLISECONDS));
        closer.start();
        assertTrue(closerStarted.await(WAIT_MS, TimeUnit.MILLISECONDS));

        // Give the closer time to publish the flag and block on the input monitor.
        long deadline = System.currentTimeMillis() + 2_000;
        while (!gate.isCloseRequested() && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertTrue("close request not visible while closer waits", gate.isCloseRequested());
        assertTrue("closer must still be waiting for the reader", closer.isAlive());

        releaseReader.countDown();
        closer.join(WAIT_MS);
        assertFalse(closer.isAlive());
        assertNotNull("close must return the installed pair", detached.get());
        assertNotNull(detached.get().input);
        assertNotNull(detached.get().output);
    }

    /** Close detaches the pair exactly once; a second close returns nothing. */
    public void testCloseDetachesPairExactlyOnce() {
        PtyStreamGate gate = new PtyStreamGate();
        FileDescriptor input = new FileDescriptor();
        FileDescriptor output = new FileDescriptor();
        gate.register(input, output);

        PtyStreamGate.Fds first = gate.requestClose();
        assertNotNull(first);
        assertSame(input, first.input);
        assertSame(output, first.output);
        assertNull("second close must not reclaim descriptors", gate.requestClose());
    }

    /** Close waits for a writer that already holds its monitor. */
    public void testCloseWaitsForWriterMonitor() throws Exception {
        PtyStreamGate gate = new PtyStreamGate();
        gate.register(new FileDescriptor(), new FileDescriptor());

        CountDownLatch writerHoldsOutput = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        AtomicReference<PtyStreamGate.Fds> detached = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            synchronized (gate.outputMonitor()) {
                writerHoldsOutput.countDown();
                await(releaseWriter);
            }
        }, "pty-test-writer");
        Thread closer = new Thread(() -> detached.set(gate.requestClose()), "pty-test-closer");
        writer.start();
        assertTrue(writerHoldsOutput.await(WAIT_MS, TimeUnit.MILLISECONDS));
        closer.start();

        Thread.sleep(50);
        assertTrue("close must wait for the writer monitor", closer.isAlive());
        releaseWriter.countDown();
        closer.join(WAIT_MS);
        assertFalse(closer.isAlive());
        assertNotNull(detached.get());
    }

    /** A reopened gate accepts a new pair and reports close requests again. */
    public void testReopenInstallsNewPairAfterClose() {
        PtyStreamGate gate = new PtyStreamGate();
        gate.register(new FileDescriptor(), new FileDescriptor());
        assertNotNull(gate.requestClose());
        assertTrue(gate.isCloseRequested());

        gate.reopen();
        assertFalse(gate.isCloseRequested());
        FileDescriptor input = new FileDescriptor();
        FileDescriptor output = new FileDescriptor();
        gate.register(input, output);

        PtyStreamGate.Fds fds = gate.requestClose();
        assertNotNull(fds);
        assertSame(input, fds.input);
        assertSame(output, fds.output);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}