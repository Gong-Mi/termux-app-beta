package com.termux.shared.shell;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Regression coverage for interrupt handling in suspended StreamGobbler waits (audit L4-08). */
public class StreamGobblerInterruptTest {

    @Test(timeout = 5000)
    public void interruptWhileSuspendedRestoresFlagAndContinuesReading() throws Exception {
        PipedInputStream input = new PipedInputStream();
        PipedOutputStream output = new PipedOutputStream(input);
        AtomicReference<StreamGobbler> gobblerRef = new AtomicReference<>();
        CountDownLatch firstLineRead = new CountDownLatch(1);
        CountDownLatch secondLineRead = new CountDownLatch(1);
        AtomicBoolean interruptSetAtSecondLine = new AtomicBoolean();
        StreamGobbler gobbler = new StreamGobbler("interrupt-test", input,
            (StreamGobbler.OnLineListener) line -> {
                if ("first".equals(line)) {
                    gobblerRef.get().suspendGobbling();
                    firstLineRead.countDown();
                } else if ("second".equals(line)) {
                    interruptSetAtSecondLine.set(Thread.currentThread().isInterrupted());
                    secondLineRead.countDown();
                }
            }, null, null);
        gobblerRef.set(gobbler);

        try {
            gobbler.start();
            output.write("first\n".getBytes(StandardCharsets.UTF_8));
            output.flush();
            assertTrue("reader did not reach the suspended state", firstLineRead.await(1, TimeUnit.SECONDS));

            output.write("second\n".getBytes(StandardCharsets.UTF_8));
            output.flush();
            gobbler.interrupt();
            assertTrue("interrupted reader remained stuck in the suspended wait",
                secondLineRead.await(1, TimeUnit.SECONDS));

            output.close();
            gobbler.join(1000);
            assertFalse("gobbler did not finish after the pipe reached EOF", gobbler.isAlive());
            assertTrue("the interrupt bit must be visible while processing the next line",
                interruptSetAtSecondLine.get());
            // Note: do not assert gobbler.isInterrupted() after join(); whether the flag
            // survives thread termination depends on where the interrupt landed (blocked
            // read vs. sleep/wait). The observable contract is the flag seen while
            // processing the next line (above), which is deterministic.
        } finally {
            gobbler.resumeGobbling();
            output.close();
            input.close();
            if (gobbler.isAlive()) gobbler.join(1000);
        }
    }

    @Test(timeout = 5000)
    public void interruptedWaitForSuspendRestoresFlagAndReturns() throws Exception {
        PipedInputStream input = new PipedInputStream();
        PipedOutputStream output = new PipedOutputStream(input);
        StreamGobbler gobbler = new StreamGobbler("wait-for-suspend-test", input,
            (StreamGobbler.OnLineListener) null, null, null);
        CountDownLatch waiterStarted = new CountDownLatch(1);
        AtomicBoolean interruptPreserved = new AtomicBoolean();
        Thread waiter = new Thread(() -> {
            waiterStarted.countDown();
            gobbler.waitForSuspend();
            interruptPreserved.set(Thread.currentThread().isInterrupted());
        }, "wait-for-suspend-test-waiter");

        try {
            gobbler.start();
            waiter.start();
            assertTrue(waiterStarted.await(1, TimeUnit.SECONDS));
            assertTrue("waiter did not enter the timed wait", awaitTimedWaiting(waiter));

            waiter.interrupt();
            waiter.join(1000);
            assertFalse("interrupted waitForSuspend did not return", waiter.isAlive());
            assertTrue("waitForSuspend must restore the interrupt flag", interruptPreserved.get());
        } finally {
            gobbler.suspendGobbling();
            waiter.interrupt();
            output.close();
            input.close();
            if (waiter.isAlive()) waiter.join(1000);
            if (gobbler.isAlive()) gobbler.join(1000);
        }
    }

    private static boolean awaitTimedWaiting(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.TIMED_WAITING) return true;
            Thread.yield();
        }
        return false;
    }
}
