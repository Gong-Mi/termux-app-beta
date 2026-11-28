package com.termux.terminal;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Cross-fork contract: invoke the frozen production ByteQueue, never a copy. */
public final class CrossForkQueueContract {
    interface Test { boolean run() throws Exception; }
    static int pass, fail;
    static boolean waiting(Thread t) { return t.getState() == Thread.State.WAITING; }
    static boolean waitForWaiters(Thread[] ts) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        do {
            boolean all = true;
            for (Thread t : ts) all &= waiting(t);
            if (all) return true;
            Thread.sleep(2);
        } while (System.nanoTime() < end);
        return false;
    }
    static boolean closing(int count, String id) throws Exception {
        final ByteQueue q = new ByteQueue(4096);
        if (!q.write(new byte[4096], 0, 4096)) throw new AssertionError("initial queue write failed");
        final boolean[] returned = new boolean[count];
        final Thread[] ts = new Thread[count];
        try {
            for (int i = 0; i < count; ++i) {
                final int n = i;
                ts[i] = new Thread(() -> { boolean accepted = q.write(new byte[]{'x'}, 0, 1); returned[n] = !accepted; }, "owned-producer-" + i);
                ts[i].start();
            }
            if (!waitForWaiters(ts)) throw new AssertionError("fixture did not establish all blocked producers");
            System.out.println("OBS " + id + " blocked_producers=" + count);
            q.close();
            for (Thread t : ts) t.join(350);
            int alive = 0, closed = 0;
            for (int i = 0; i < count; ++i) { if (ts[i].isAlive()) ++alive; else if (returned[i]) ++closed; }
            System.out.println("OBS " + id + " alive_after_close=" + alive);
            System.out.println("OBS " + id + " rejected_after_close=" + closed);
            return alive == 0 && closed == count;
        } finally {
            // Recovery is explicit and never contributes to the tested verdict.
            synchronized (q) { q.notifyAll(); }
            for (Thread t : ts) if (t != null) {
                t.join(2000);
                if (t.isAlive()) throw new AssertionError("fixture could not release its owned producer");
            }
        }
    }
    static void one(String id, Test test) throws Exception {
        System.out.println("CASE " + id);
        boolean ok = test.run();
        System.out.println("RESULT " + id + " " + (ok ? "PASS" : "FAIL"));
        if (ok) ++pass; else ++fail;
    }
    public static void main(String[] args) throws Exception {
        System.out.println("RUNTIME vm.name=" + System.getProperty("java.vm.name") + " runtime.name=" + System.getProperty("java.runtime.name"));
        one("single-producer-close", () -> closing(1, "single-producer-close"));
        one("multi-producer-close", () -> closing(2, "multi-producer-close"));
        System.out.println("SUMMARY total=" + (pass + fail) + " pass=" + pass + " fail=" + fail);
        System.exit(fail == 0 ? 0 : 1);
    }
}