package com.termux.view;

import com.termux.terminal.FrameRevision;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Forced legal schedule of the production mailbox and metrics, no copied implementation. */
public final class MailboxRaceProbe {
    private static final class Frame implements FrameRevision {
        private final long revision;
        Frame(long revision) { this.revision = revision; }
        public long getScreenRevision() { return revision; }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("RUNTIME\t" + System.getProperty("java.vm.name")
            + "\t" + System.getProperty("java.vm.version"));
        final RenderFrameMetrics metrics = new RenderFrameMetrics();
        final TerminalRenderMailbox<Frame> mailbox = new TerminalRenderMailbox<>(metrics);
        final CountDownLatch entered = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Frame candidate = new Frame(7);
        Thread producer = new Thread(new Runnable() {
            public void run() {
                entered.countDown();
                try { mailbox.publish(candidate); }
                catch (Throwable t) { failure.set(t); }
            }
        }, "termux-mailbox-forced-producer");
        RenderFrameMetrics.Snapshot intermediate;
        boolean observedInconsistency;
        Frame acquired;
        try {
            synchronized (metrics) {
                producer.start();
                if (!entered.await(2, TimeUnit.SECONDS)) throw new AssertionError("producer not entered");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (producer.getState() != Thread.State.BLOCKED && producer.isAlive()
                        && System.nanoTime() < deadline) Thread.yield();
                if (producer.getState() != Thread.State.BLOCKED)
                    throw new AssertionError("did not reach metrics-monitor scheduling barrier: " + producer.getState());
                // The slot is acquired only via the real consumer API. The fixture's
                // held metrics monitor models publisher preemption after slot publication.
                acquired = mailbox.acquireLatest();
                if (acquired != candidate) throw new AssertionError("actual published frame not visible");
                metrics.ack(acquired.getScreenRevision());
                intermediate = metrics.snapshot();
                observedInconsistency = !metrics.isConsistent();
            }
        } finally {
            producer.join(4000);
        }
        if (producer.isAlive()) throw new AssertionError("producer did not join");
        if (failure.get() != null) throw new AssertionError("producer failed", failure.get());
        RenderFrameMetrics.Snapshot settled = metrics.snapshot();
        if (settled.publishedFrameCount != 1 || settled.drawnFrameCount != 1
                || settled.lastPublishedScreenRevision != 7 || settled.lastAckedScreenRevision != 7
                || !metrics.isConsistent()) throw new AssertionError("settled control is not healthy");
        System.out.println("OBSERVED\tintermediate\tpublished=" + intermediate.publishedFrameCount
            + "\tdrawn=" + intermediate.drawnFrameCount
            + "\tlastPublished=" + intermediate.lastPublishedScreenRevision
            + "\tlastAcked=" + intermediate.lastAckedScreenRevision
            + "\tconsistent=" + !observedInconsistency);
        System.out.println("CONTROL\tsettled\tpublished=" + settled.publishedFrameCount
            + "\tdrawn=" + settled.drawnFrameCount
            + "\tlastPublished=" + settled.lastPublishedScreenRevision
            + "\tlastAcked=" + settled.lastAckedScreenRevision
            + "\tconsistent=" + metrics.isConsistent());
        System.out.println("FINDING\tmailbox-slot-before-publish-metrics\t"
            + (observedInconsistency ? "REPRODUCED" : "NOT_REPRODUCED"));
        if (!observedInconsistency) System.exit(3);
    }
}
