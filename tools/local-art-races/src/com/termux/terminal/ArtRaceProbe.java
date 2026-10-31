package com.termux.terminal;

import com.termux.view.RaceGate;
import com.termux.view.RenderFrameMetrics;
import com.termux.view.TerminalRenderMailbox;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Real-ART concurrency probe for the Termux beta parser-worker / frame-sink /
 * lifecycle path.  It compiles the production classes unmodified and drives
 * them with explicit latches; no Thread.sleep is used to "make a race appear".
 *
 * Every case prints OBS lines, then exactly one RESULT line.  Failures are
 * recorded, never retried into green.
 */
public final class ArtRaceProbe {

    private static final int COLS = 80;
    private static final int ROWS = 24;
    private static final long LATCH_MS = 8000;

    private static int sPassed;
    private static int sFailed;
    private static String sCase = "none";

    public static void main(String[] args) throws Exception {
        System.out.println("RUNTIME vm.name=" + System.getProperty("java.vm.name")
            + " vm.version=" + System.getProperty("java.vm.version")
            + " runtime.name=" + System.getProperty("java.runtime.name")
            + " uid=" + readUid());
        String only = args.length > 0 ? args[0] : "all";
        run("append-coalesce-last-bytes", only, new Case() { public boolean run() throws Exception { return cAppendCoalesce(); } });
        run("finish-backpressured-final-frame", only, new Case() { public boolean run() throws Exception { return cFinishBackpressure(); } });
        run("stop-duplicate-join", only, new Case() { public boolean run() throws Exception { return cStopDuplicate(); } });
        run("viewport-merge-resize-clamp", only, new Case() { public boolean run() throws Exception { return cViewportMerge(); } });
        run("sink-swap-generation-handoff", only, new Case() { public boolean run() throws Exception { return cSinkHandoff(); } });
        run("paste-backpressure-head-of-line", only, new Case() { public boolean run() throws Exception { return cPasteStall(); } });
        run("paste-writer-exit-without-close", only, new Case() { public boolean run() throws Exception { return cPasteWriterLoss(); } });
        run("queue-close-single-notify-two-producers", only, new Case() { public boolean run() throws Exception { return cQueueCloseNotify(); } });
        run("reader-worker-writer-three-way-wedge", only, new Case() { public boolean run() throws Exception { return cThreeWayWedge(); } });
        run("stop-before-finish-drops-finish", only, new Case() { public boolean run() throws Exception { return cStopDropsFinish(); } });
        run("finish-then-stop-clean-exit", only, new Case() { public boolean run() throws Exception { return cFinishThenStop(); } });
        run("client-handoff-post-handoff-delivery", only, new Case() { public boolean run() throws Exception { return cClientHandoff(); } });
        run("republish-carries-dirty-after-consume", only, new Case() { public boolean run() throws Exception { return cRepublishCarriesDirty(); } });
        System.out.println("SUMMARY total=" + (sPassed + sFailed) + " pass=" + sPassed + " fail=" + sFailed);
        // A failing contract is still a completed probe run: exit 0 only if every case passed.
        System.exit(sFailed == 0 ? 0 : 1);
    }

    private interface Case { boolean run() throws Exception; }

    private static void run(String name, String only, Case body) {
        if (!"all".equals(only) && !name.equals(only)) return;
        sCase = name;
        System.out.println("CASE " + name + " START");
        boolean ok;
        try {
            ok = body.run();
        } catch (Throwable t) {
            obs("exception", t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
            ok = false;
        }
        if (ok) {
            sPassed++;
            System.out.println("RESULT " + name + " PASS");
        } else {
            sFailed++;
            System.out.println("RESULT " + name + " FAIL");
        }
    }

    // ---------------------------------------------------------------- cases

    /**
     * The last PTY bytes arrive while the worker is publishing the first
     * (32 KiB budget) batch; requestAppend() collapses against the still-set
     * mAppendScheduled flag.  Only processAppend()'s finally-block re-check can
     * re-arm the append.  Contract: all 40960 bytes parsed, tail visible.
     */
    private static boolean cAppendCoalesce() throws Exception {
        Client client = new Client();
        RecordingOutput output = new RecordingOutput();
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, 200, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        BlockingSink sink = new BlockingSink();
        TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        byte[] payload = payloadWithTail(40960, "\r\nTAIL-END!");
        worker.start();
        try {
            sink.armed = true;
            input.write(payload, 0, 39936);
            worker.requestAppend();
            if (!sink.entered.await(LATCH_MS, TimeUnit.MILLISECONDS)) {
                obs("first_publish", "timeout");
                return false;
            }
            obs("input_bytes_at_publish_block", worker.getMetricsSnapshot().inputBytes);
            // The critical interleaving: producer finishes and notifies while
            // mAppendScheduled is still true (processAppend is inside publish).
            input.write(payload, 39936, 1024);
            worker.requestAppend();
            obs("append_commands_while_scheduled", worker.getMetricsSnapshot().appendCommands);
            sink.armed = false;
            sink.release.countDown();

            boolean drained = awaitTrue(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().inputBytes == 40960L; }
            }, LATCH_MS);
            // The metrics counters are updated before sink.publishFrame(), so wait
            // for the actual second frame, not just for inputBytes.
            boolean secondFrame = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() {
                    TerminalModelFrame f = sink.lastFrame;
                    return sink.publishCalls.get() >= 2 && f != null
                        && new String(f.screen.getTranscriptText()).contains("TAIL-END!");
                }
            }, 3000);
            TerminalModelFrame beforeFinish = sink.lastFrame;
            String beforeText = beforeFinish == null ? "" : new String(beforeFinish.screen.getTranscriptText());
            obs("second_append_frame_before_finish", secondFrame);
            obs("input_bytes_before_finish", worker.getMetricsSnapshot().inputBytes);
            obs("append_commands_before_finish", worker.getMetricsSnapshot().appendCommands);
            obs("published_frames_before_finish", worker.getMetricsSnapshot().publishedFrames);
            obs("sink_publish_calls_before_finish", sink.publishCalls.get());
            obs("frame_has_tail_before_finish", beforeText.contains("TAIL-END!"));
            // Producer-completion handshake done (all bytes parsed); now FINISH.
            worker.requestFinish(0);
            boolean finished = client.finished.await(3000, TimeUnit.MILLISECONDS);
            boolean stopped = worker.awaitStopped(3000);
            obs("finished_callback", finished);
            obs("stopped", stopped);
            obs("finish_commands", worker.getMetricsSnapshot().finishCommands);
            obs("stop_commands", worker.getMetricsSnapshot().stopCommands);
            String screen = screenText(emulator);
            String finalFrameText = sink.lastFrame == null ? "" : new String(sink.lastFrame.screen.getTranscriptText());
            obs("final_input_bytes", worker.getMetricsSnapshot().inputBytes);
            obs("screen_has_tail", screen.contains("TAIL-END!"));
            obs("final_frame_has_tail", finalFrameText.contains("TAIL-END!"));
            obs("cursor_col", emulator.getCursorCol());
            obs("cursor_row", emulator.getCursorRow());
            return drained && worker.getMetricsSnapshot().inputBytes == 40960L
                && worker.getMetricsSnapshot().appendCommands == 2
                && finished && stopped && worker.getMetricsSnapshot().finishCommands == 1
                && worker.getMetricsSnapshot().stopCommands == 0
                && secondFrame && beforeText.contains("TAIL-END!")
                && screen.contains("TAIL-END!") && finalFrameText.contains("TAIL-END!");
        } finally {
            teardown(worker, sink, output);
        }
    }

    /**
     * Latest-only sink refuses capture while its slot is occupied.  FINISH must
     * force a terminal snapshot, drain the accepted bytes and deliver exactly one
     * completion callback even under that backpressure.
     */
    private static boolean cFinishBackpressure() throws Exception {
        Client client = new Client();
        RecordingOutput output = new RecordingOutput();
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, 200, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        LatestSink sink = new LatestSink(new RenderFrameMetrics());
        TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        worker.start();
        try {
            write(input, "HELLO");
            worker.requestAppend();
            boolean first = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().publishedFrames == 1; }
            }, LATCH_MS);
            if (!first || sink.slot.get() == null) {
                obs("first_frame", first ? "missing" : "timeout");
                return false;
            }
            write(input, "WORLD");
            worker.requestAppend();
            boolean parsedSecond = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().inputBytes == 10; }
            }, LATCH_MS);
            obs("second_batch_parsed", parsedSecond);
            obs("published_while_slot_occupied", worker.getMetricsSnapshot().publishedFrames);
            obs("sink_publishes_while_occupied", sink.publishCalls.get());

            write(input, "FINAL");
            worker.requestFinish(7);
            boolean finished = client.finished.await(LATCH_MS, TimeUnit.MILLISECONDS);
            boolean stopped = worker.awaitStopped(3000);
            TerminalModelFrame last = sink.lastFrame;
            String text = last == null ? "" : new String(last.screen.getTranscriptText());
            obs("finished_callback", finished);
            obs("finished_arg_null", client.finishedWithNull.get());
            obs("stopped", stopped);
            obs("finish_commands", worker.getMetricsSnapshot().finishCommands);
            obs("published_frames", worker.getMetricsSnapshot().publishedFrames);
            obs("sink_publish_calls", sink.publishCalls.get());
            obs("sink_drop_calls", sink.metrics.getDroppedFrameCount());
            obs("final_input_bytes", worker.getMetricsSnapshot().inputBytes);
            obs("final_has_hello", text.contains("HELLO"));
            obs("final_has_world", text.contains("WORLD"));
            obs("final_has_final", text.contains("FINAL"));
            obs("final_has_banner", text.contains("Process completed"));
            return finished && stopped && worker.getMetricsSnapshot().finishCommands == 1
                && client.finishedCount.get() == 1
                && text.contains("HELLO") && text.contains("WORLD") && text.contains("FINAL")
                && text.contains("Process completed");
        } finally {
            teardown(worker, null, output);
        }
    }

    /**
     * stop() before the sentinel is queued is a lost wake-up; enqueueing before
     * publishing stopped state is the fix.  Also: duplicate concurrent stop()
     * must produce one sentinel, one command count and a real join.
     */
    private static boolean cStopDuplicate() throws Exception {
        int rounds = 25;
        int badRounds = 0;
        long maxJoinNanos = 0;
        long totalStopCommands = 0;
        for (int round = 0; round < rounds; round++) {
            Client client = new Client();
            RecordingOutput output = new RecordingOutput();
            TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, null, client);
            ByteQueue input = new ByteQueue(4096);
            CountingSink sink = new CountingSink();
            final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 4096, 1024);
            worker.start();
            try {
                worker.requestReset();
                if (!waitFor(new BooleanSupplier() {
                    public boolean getAsBoolean() { return worker.getMetricsSnapshot().publishedFrames >= 1; }
                }, 3000)) {
                    obs("round_" + round, "worker did not start");
                    badRounds++;
                    continue;
                }
                final CyclicBarrier barrier = new CyclicBarrier(3);
                Thread t1 = new Thread(new Runnable() { public void run() { stopAtBarrier(worker, barrier); } }, "stop-a");
                Thread t2 = new Thread(new Runnable() { public void run() { stopAtBarrier(worker, barrier); } }, "stop-b");
                t1.start();
                t2.start();
                long start = System.nanoTime();
                try {
                    barrier.await(LATCH_MS, TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    // main barrier trip is best effort; worker stop still observed below
                }
                worker.stop();
                t1.join(3000);
                t2.join(3000);
                long elapsed = System.nanoTime() - start;
                if (elapsed > maxJoinNanos) maxJoinNanos = elapsed;
                boolean stopped = worker.awaitStopped(3000);
                long stops = worker.getMetricsSnapshot().stopCommands;
                totalStopCommands += stops;
                obs("round_" + round + "_stopped", stopped);
                obs("round_" + round + "_stop_commands", stops);
                obs("round_" + round + "_join_ms", elapsed / 1000000L);
                if (!stopped || stops != 1 || t1.isAlive() || t2.isAlive()) badRounds++;
            } finally {
                worker.stop();
                worker.awaitStopped(1000);
            }
        }
        obs("rounds", rounds);
        obs("bad_rounds", badRounds);
        obs("max_join_ms", maxJoinNanos / 1000000L);
        obs("total_stop_commands", totalStopCommands);
        return badRounds == 0 && totalStopCommands == rounds;
    }

    /**
     * Concurrent viewport requests collapse to one queued command; the worker
     * applies only the latest pending row, clamped to the current transcript.
     * After a shrink, a stale large negative request must be clamped again at
     * publish time.
     */
    private static boolean cViewportMerge() throws Exception {
        Client client = new Client();
        RecordingOutput output = new RecordingOutput();
        final TerminalEmulator emulator = new TerminalEmulator(output, COLS, 10, 8, 16, 100, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        final BlockingSink sink = new BlockingSink();
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        worker.start();
        try {
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < 60; i++) lines.append("line ").append(i).append("\r\n");
            byte[] bytes = lines.toString().getBytes("UTF-8");
            input.write(bytes, 0, bytes.length);
            worker.requestAppend();
            if (!waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().publishedFrames >= 1; }
            }, LATCH_MS)) {
                obs("append_publish", "timeout");
                return false;
            }
            int active = sink.lastFrame == null ? -1 : sink.lastFrame.activeTranscriptRows;
            obs("active_transcript_rows", active);

            // Park the worker inside a publish so every viewport request merges
            // into the single mViewportCommandScheduled slot.
            sink.armed = true;
            worker.requestReset();
            if (!sink.entered.await(LATCH_MS, TimeUnit.MILLISECONDS)) {
                obs("park_publish", "timeout");
                return false;
            }
            final int finalTop = -7;
            final CyclicBarrier barrier = new CyclicBarrier(9);
            final CyclicBarrier requested = new CyclicBarrier(9);
            List<Thread> threads = new ArrayList<Thread>();
            for (int i = 0; i < 8; i++) {
                final int value = -1 - i;
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        try { barrier.await(LATCH_MS, TimeUnit.MILLISECONDS); } catch (Exception ignored) { }
                        worker.requestViewport(value);
                        try { requested.await(LATCH_MS, TimeUnit.MILLISECONDS); } catch (Exception ignored) { }
                    }
                }, "viewport-" + i);
                threads.add(t);
                t.start();
            }
            try {
                barrier.await(LATCH_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) { }
            try {
                requested.await(LATCH_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) { }
            // All eight racing writers are done; this is the deterministic last
            // pending row that the single merged command must apply.
            worker.requestViewport(finalTop);
            long pendingControl = worker.getMetricsSnapshot().controlCommands;
            sink.armed = false;
            sink.release.countDown();
            for (Thread t : threads) t.join(3000);
            boolean gotViewport = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return sink.countTopRow(finalTop) >= 1; }
            }, LATCH_MS);
            obs("control_commands_before_release", pendingControl);
            boolean oneViewportFrame = sink.countTopRow(finalTop) == 1;
            obs("frames_with_final_top", sink.countTopRow(finalTop));
            obs("distinct_tops", sink.topRowsSeen());
            obs("all_frames_clamped", sink.allClamped());

            // Shrink the screen; any later viewport must clamp against the new
            // active transcript, including the publish-time re-clamp.
            worker.requestResize(COLS, 4, 8, 16);
            boolean resizedSeen = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return sink.countRows(4) >= 1; }
            }, LATCH_MS);
            final TerminalModelFrame resizeFrame = sink.lastFrame;
            worker.requestViewport(-1000);
            boolean clampedSeen = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() {
                    TerminalModelFrame f = sink.lastFrame;
                    return f != resizeFrame && f != null && f.rows == 4
                        && f.topRow >= -f.activeTranscriptRows && f.topRow <= 0;
                }
            }, LATCH_MS);
            TerminalModelFrame last = sink.lastFrame;
            obs("resize_frame_seen", resizedSeen);
            obs("clamped_frame_seen", clampedSeen);
            obs("last_top_row", last == null ? "null" : String.valueOf(last.topRow));
            obs("last_active_transcript_rows", last == null ? "null" : String.valueOf(last.activeTranscriptRows));
            obs("last_rows", last == null ? "null" : String.valueOf(last.rows));
            obs("frames_total", sink.publishCalls.get());
            boolean condGot = gotViewport;
            boolean condOne = oneViewportFrame;
            boolean condClamped = sink.allClamped();
            boolean condLast = last != null && last.rows == 4
                && last.topRow >= -last.activeTranscriptRows && last.topRow <= 0;
            obs("cond_got", condGot);
            obs("cond_one", condOne);
            obs("cond_clamped", condClamped);
            obs("cond_resized", resizedSeen);
            obs("cond_clamped_seen", clampedSeen);
            obs("cond_last", condLast);
            return condGot && condOne && condClamped && resizedSeen && clampedSeen && condLast;
        } finally {
            teardown(worker, sink, output);
        }
    }

    /**
     * A frame captured under the old sink route is published after a view swap.
     * The production view gates delivery by generation; this contract exercises
     * the real worker + real TerminalRenderSessionGate + real mailbox and
     * requires the stale route to be rejected while the new route resumes.
     * Re-attach after a capture-refusing detached sink must republish once a
     * trigger command arrives (attach itself issues updateSize()).
     */
    private static boolean cSinkHandoff() throws Exception {
        Client client = new Client();
        RecordingOutput output = new RecordingOutput();
        final TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, 200, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        final RaceGate gate = new RaceGate();
        final long gen1 = gate.advance();
        GateSink sinkA = new GateSink(gate, gen1, new RenderFrameMetrics());
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sinkA, client, null, 64 * 1024, 32 * 1024);
        worker.start();
        try {
            write(input, "OLD");
            worker.requestAppend();
            if (!waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return sinkA.accepted.size() == 1; }
            }, LATCH_MS)) {
                obs("sink_a_first_frame", "timeout");
                return false;
            }
            // Park the worker after it has passed the old sink's generation check,
            // but before publishFrame() reaches the old delegate.
            sinkA.hookEntered = new CountDownLatch(1);
            sinkA.hookRelease = new CountDownLatch(1);
            worker.requestReset();
            if (!sinkA.hookEntered.await(LATCH_MS, TimeUnit.MILLISECONDS)) {
                obs("old_route_park", "timeout");
                return false;
            }
            long gen2 = gate.advance();
            GateSink sinkB = new GateSink(gate, gen2, new RenderFrameMetrics());
            worker.setFrameSink(sinkB);
            obs("route_swapped_while_parked", true);
            sinkA.hookRelease.countDown();

            sinkA.consume(); // simulate onDraw draining the first frame before the swap
            boolean staleRejected = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return sinkA.rejected.get() >= 1; }
            }, LATCH_MS);
            obs("old_route_rejected_frames", sinkA.rejected.get());
            obs("old_route_accepted_total", sinkA.accepted.size());

            write(input, "AFTER-SWAP");
            worker.requestAppend();
            boolean newRoute = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return sinkB.accepted.size() >= 1; }
            }, LATCH_MS);
            TerminalModelFrame b = sinkB.lastAccepted;
            String bText = b == null ? "" : new String(b.screen.getTranscriptText());
            obs("new_route_accepted", newRoute);
            obs("new_route_has_after_swap", bText.contains("AFTER-SWAP"));
            obs("new_route_has_old", bText.contains("OLD"));

            int acceptedOnOldRoute = sinkA.accepted.size();
            // Detach: sink refuses capture, worker marks dirty without publishing.
            NoCaptureSink noCapture = new NoCaptureSink();
            worker.setFrameSink(noCapture);
            write(input, "DETACHED");
            worker.requestAppend();
            boolean parsedWhileDetached = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().inputBytes == 21; }
            }, LATCH_MS);
            obs("parsed_while_detached", parsedWhileDetached);
            obs("no_capture_publish_calls", noCapture.publishes.get());
            obs("old_route_accepted_before_detach", acceptedOnOldRoute);

            long gen3 = gate.advance();
            GateSink sinkC = new GateSink(gate, gen3, new RenderFrameMetrics());
            worker.setFrameSink(sinkC);
            obs("reattach_immediate_publishes", sinkC.publishCalls.get());
            // Attach path in production calls updateSize() -> requestResize, which
            // is the trigger that flushes the pending dirty state.
            worker.requestResize(COLS, ROWS, 8, 16);
            boolean reattached = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return sinkC.accepted.size() >= 1; }
            }, LATCH_MS);
            TerminalModelFrame c = sinkC.lastAccepted;
            String cText = c == null ? "" : new String(c.screen.getTranscriptText());
            obs("reattach_flushed", reattached);
            obs("reattach_has_detached", cText.contains("DETACHED"));
            obs("reattach_immediate_publishes_after", sinkC.publishCalls.get());
            return staleRejected && sinkA.accepted.size() == acceptedOnOldRoute && newRoute
                && bText.contains("AFTER-SWAP") && parsedWhileDetached
                && noCapture.publishes.get() == 0 && reattached && cText.contains("DETACHED");
        } finally {
            if (sinkA.hookRelease != null) sinkA.hookRelease.countDown();
            teardown(worker, null, output);
        }
    }

    /**
     * Paste is executed on the parser worker while it owns the emulator monitor,
     * and writes into the real 4 KiB outbound ByteQueue.  A getter and FINISH
     * queue behind it.  This case reproduces the lock coupling and the recovery
     * when the queue is closed.
     */
    private static boolean cPasteStall() throws Exception {
        Client client = new Client();
        final BoundedOutput output = new BoundedOutput(4096);
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, 200, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        CountingSink sink = new CountingSink();
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        worker.start();
        Thread getter = null;
        try {
            worker.requestPaste(repeat('x', 8192));
            if (!output.writeEntered.await(LATCH_MS, TimeUnit.MILLISECONDS)) {
                obs("paste_write", "never entered");
                return false;
            }
            boolean full = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return stored(output.queue) == 4096; }
            }, LATCH_MS);
            Thread parser = workerThread(worker);
            obs("outbound_stored", stored(output.queue));
            obs("parser_state_after_full", parser.getState().name());
            final CountDownLatch getterEntered = new CountDownLatch(1);
            final CountDownLatch getterDone = new CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicReference<Thread> getterRef =
                new java.util.concurrent.atomic.AtomicReference<Thread>();
            getter = new Thread(new Runnable() {
                public void run() {
                    getterEntered.countDown();
                    synchronized (emulator) { emulator.getCursorRow(); }
                    getterDone.countDown();
                }
            }, "ui-getter");
            getterRef.set(getter);
            getter.start();
            if (!getterEntered.await(LATCH_MS, TimeUnit.MILLISECONDS)) {
                obs("getter", "not started");
                return false;
            }
            boolean getterBlocked = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return getterRef.get().getState() == Thread.State.BLOCKED; }
            }, 2000);
            obs("getter_blocked_on_emulator", getterBlocked);
            worker.requestFinish(0);
            boolean finishBypassed = client.finished.await(200, TimeUnit.MILLISECONDS);
            obs("finish_bypassed_stalled_paste", finishBypassed);
            obs("finish_commands_before_release", worker.getMetricsSnapshot().finishCommands);
            // Diagnostic recovery only.
            output.queue.close();
            boolean finished = client.finished.await(LATCH_MS, TimeUnit.MILLISECONDS);
            boolean getterReleased = getterDone.await(LATCH_MS, TimeUnit.MILLISECONDS);
            boolean stopped = worker.awaitStopped(3000);
            obs("finished_after_close", finished);
            obs("getter_released_after_close", getterReleased);
            obs("stopped_after_close", stopped);
            obs("finish_commands_after_release", worker.getMetricsSnapshot().finishCommands);
            return full && getterBlocked && !finishBypassed && finished && getterReleased && stopped;
        } finally {
            output.queue.close();
            teardown(worker, null, output);
            if (getter != null) {
                try { getter.join(2000); } catch (InterruptedException ignored) { }
            }
        }
    }

    /**
     * The production writer thread (TerminalSession lines 357-388) exits on
     * IOException and its finally block closes the stream, NOT
     * mTerminalToProcessIOQueue.  cleanupResources(), the only queue close, is
     * itself executed by the parser worker inside FINISH - which is stuck behind
     * paste.  Fixture models exactly that writer exit; contract: FINISH must
     * still complete (or be bounded).  Observed: it is stranded forever.
     */
    private static boolean cPasteWriterLoss() throws Exception {
        Client client = new Client();
        final BoundedOutput output = new BoundedOutput(4096);
        final DyingWriter writer = new DyingWriter(output.queue);
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, 200, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        CountingSink sink = new CountingSink();
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        writer.start();
        worker.start();
        try {
            worker.requestPaste(repeat('y', 16384));
            if (!output.writeEntered.await(LATCH_MS, TimeUnit.MILLISECONDS)) {
                obs("paste_write", "never entered");
                return false;
            }
            boolean firstFull = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return stored(output.queue) == 4096; }
            }, LATCH_MS);
            obs("first_full", firstFull);
            writer.allowRead.countDown();
            boolean writerExited = writer.done.await(LATCH_MS, TimeUnit.MILLISECONDS);
            obs("writer_exited_without_close", writerExited);
            obs("writer_bytes_read", writer.bytesRead);
            boolean secondFull = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return stored(output.queue) == 4096; }
            }, LATCH_MS);
            obs("queue_refilled_after_writer_exit", secondFull);
            Thread parser = workerThread(worker);
            obs("parser_state_after_writer_exit", parser.getState().name());
            obs("paste_write_returned", output.writeReturned.getCount() == 0);

            worker.requestFinish(0);
            boolean finished = client.finished.await(1200, TimeUnit.MILLISECONDS);
            obs("finished_within_1200ms", finished);
            obs("finish_commands", worker.getMetricsSnapshot().finishCommands);
            obs("stop_commands", worker.getMetricsSnapshot().stopCommands);
            obs("worker_alive", parser.isAlive());
            obs("parser_state_final", parser.getState().name());
            boolean contract = finished || !parser.isAlive();
            // Recovery for the probe process; not part of the verdict.
            output.queue.close();
            worker.requestFinish(0);
            boolean recovered = client.finished.await(LATCH_MS, TimeUnit.MILLISECONDS);
            obs("recovered_after_diagnostic_close", recovered);
            obs("finish_commands_after_close", worker.getMetricsSnapshot().finishCommands);
            return contract;
        } finally {
            output.queue.close();
            writer.allowRead.countDown();
            teardown(worker, null, output);
            writer.join(1000);
        }
    }

    // ------------------------------------------------------------- fixtures

    /**
     * ByteQueue.close() uses notify() (single waiter). With two producers parked
     * on a full queue, one is released and the other stays parked forever.
     * Contract: close must release every blocked producer. Expected: violated.
     */
    private static boolean cQueueCloseNotify() throws Exception {
        final ByteQueue queue = new ByteQueue(4096);
        write(queue, repeat('x', 4096));
        obs("queue_stored_before", stored(queue));
        CountDownLatch e1 = new CountDownLatch(1);
        CountDownLatch e2 = new CountDownLatch(1);
        AtomicBoolean r1 = new AtomicBoolean();
        AtomicBoolean r2 = new AtomicBoolean();
        Thread p1 = queueProducer(queue, e1, r1, "queue-producer-1");
        Thread p2 = queueProducer(queue, e2, r2, "queue-producer-2");
        p1.start();
        e1.await(LATCH_MS, TimeUnit.MILLISECONDS);
        boolean p1Waiting = waitForState(p1, Thread.State.WAITING, LATCH_MS);
        p2.start();
        e2.await(LATCH_MS, TimeUnit.MILLISECONDS);
        boolean p2Waiting = waitForState(p2, Thread.State.WAITING, LATCH_MS);
        obs("p1_waiting_on_full_queue", p1Waiting);
        obs("p2_waiting_on_full_queue", p2Waiting);
        queue.close();
        p1.join(1500);
        p2.join(1500);
        obs("p1_exited_after_close", !p1.isAlive());
        obs("p2_exited_after_close", !p2.isAlive());
        obs("p1_write_returned", r1.get());
        obs("p2_write_returned", r2.get());
        return p1Waiting && p2Waiting && !p1.isAlive() && !p2.isAlive();
    }

    /**
     * Upstream leg of the paste wedge: writer exits without closing the outbound
     * queue, the worker wedges inside paste holding the emulator monitor, the
     * production-shaped reader then blocks in the 64 KiB inbound queue write, and
     * FINISH starves behind paste.  The reader-timeout path (stop flag + stream
     * close) does NOT close the input queue and the stop flag is only checked
     * between iterations, so the reader cannot converge.  Only closing the
     * queues recovers.  Contract: the session must converge after writer loss.
     * Expected: violated.
     */
    private static boolean cThreeWayWedge() throws Exception {
        Client client = new Client();
        final BoundedOutput output = new BoundedOutput(4096);
        final DyingWriter writer = new DyingWriter(output.queue);
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, 200, client);
        final ByteQueue input = new ByteQueue(64 * 1024);
        CountingSink sink = new CountingSink();
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        writer.start();
        worker.start();
        final AtomicBoolean readerStop = new AtomicBoolean(false); // mirrors mProcessReaderStopRequested
        final AtomicInteger readerWritten = new AtomicInteger();
        final AtomicBoolean readerExited = new AtomicBoolean();
        Thread reader = new Thread(new Runnable() {
            public void run() {
                byte[] chunk = new byte[4096];
                try {
                    while (true) {
                        if (readerStop.get()) return;          // TerminalSession.java:332/335
                        if (!input.write(chunk, 0, chunk.length)) return; // :336
                        readerWritten.addAndGet(4096);
                    }
                } finally {
                    readerExited.set(true);
                }
            }
        }, "reader-fixture");
        reader.setDaemon(true);
        try {
            worker.requestPaste(repeat('y', 16384));
            if (!output.writeEntered.await(LATCH_MS, TimeUnit.MILLISECONDS)) {
                obs("paste_write", "never entered");
                return false;
            }
            boolean firstFull = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return stored(output.queue) == 4096; }
            }, LATCH_MS);
            obs("outbound_first_full", firstFull);
            writer.allowRead.countDown();
            obs("writer_exited_without_close", writer.done.await(LATCH_MS, TimeUnit.MILLISECONDS));
            boolean wedged = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return stored(output.queue) == 4096; }
            }, LATCH_MS);
            obs("worker_wedged_in_paste", wedged);
            reader.start();
            boolean readerBlocked = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() {
                    return readerWritten.get() == 65536 && reader.getState() == Thread.State.WAITING;
                }
            }, LATCH_MS);
            obs("reader_bytes_before_block", readerWritten.get());
            obs("reader_blocked_in_input_queue_write", readerBlocked);
            // Production reader-timeout path equivalent: stop flag + stream close.
            // The input queue is NOT closed by that path (only cleanupResources closes it,
            // and cleanupResources runs on the wedged worker behind FINISH).
            readerStop.set(true);
            Thread.sleep(200); // bounded observation window
            obs("reader_exited_after_timeout_path", readerExited.get());
            worker.requestFinish(0);
            boolean finished = client.finished.await(1200, TimeUnit.MILLISECONDS);
            obs("finished_within_1200ms", finished);
            obs("finish_commands", worker.getMetricsSnapshot().finishCommands);
            Thread parser = workerThread(worker);
            obs("parser_state_final", parser.getState().name());
            obs("reader_state_final", reader.getState().name());
            boolean contract = finished && readerExited.get();
            // Recovery: production cleanupResources closes both queues.
            input.close();
            output.queue.close();
            boolean recovered = client.finished.await(LATCH_MS, TimeUnit.MILLISECONDS);
            boolean readerRecovered = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return readerExited.get(); }
            }, 2000);
            obs("recovered_after_queue_close", recovered);
            obs("reader_recovered_after_queue_close", readerRecovered);
            return contract;
        } finally {
            readerStop.set(true);
            input.close();
            output.queue.close();
            teardown(worker, null, output);
            writer.allowRead.countDown();
            writer.join(1000);
            reader.join(2000);
        }
    }

    /**
     * stop() before requestFinish(): the FINISH command is dropped at admission
     * (enqueueControl returns once mStopRequested is set), so no cleanup, no
     * banner, no completion callback.  Contract: FINISH after STOP must still
     * complete.  Expected: violated (latent lifecycle gap).
     */
    private static boolean cStopDropsFinish() throws Exception {
        Client client = new Client();
        RecordingOutput output = new RecordingOutput();
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, null, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        CountingSink sink = new CountingSink();
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        worker.start();
        try {
            write(input, "ALIVE");
            worker.requestAppend();
            boolean alive = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().publishedFrames >= 1; }
            }, LATCH_MS);
            obs("worker_running", alive);
            worker.stop();
            worker.requestFinish(0);
            boolean stopped = worker.awaitStopped(3000);
            boolean finished = client.finished.await(1000, TimeUnit.MILLISECONDS);
            obs("stopped", stopped);
            obs("stop_commands", worker.getMetricsSnapshot().stopCommands);
            obs("finish_commands", worker.getMetricsSnapshot().finishCommands);
            obs("finished_callback", finished);
            obs("final_frame_has_banner", sink.lastFrame != null
                && new String(sink.lastFrame.screen.getTranscriptText()).contains("Process completed"));
            return alive && stopped && finished && worker.getMetricsSnapshot().finishCommands == 1;
        } finally {
            teardown(worker, null, output);
        }
    }

    /** Control: FINISH then STOP is the clean direction — finish wins once. */
    private static boolean cFinishThenStop() throws Exception {
        Client client = new Client();
        RecordingOutput output = new RecordingOutput();
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, null, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        CountingSink sink = new CountingSink();
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        worker.start();
        try {
            write(input, "BYE");
            worker.requestAppend();
            boolean alive = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().publishedFrames >= 1; }
            }, LATCH_MS);
            worker.requestFinish(5);
            boolean finished = client.finished.await(LATCH_MS, TimeUnit.MILLISECONDS);
            worker.stop(); // after finish: enqueues a sentinel the dead loop never consumes
            boolean stopped = worker.awaitStopped(3000);
            obs("worker_running", alive);
            obs("finished_callback", finished);
            obs("stopped", stopped);
            obs("finish_commands", worker.getMetricsSnapshot().finishCommands);
            obs("stop_commands", worker.getMetricsSnapshot().stopCommands);
            obs("finished_count", client.finishedCount.get());
            obs("final_frame_has_banner", sink.lastFrame != null
                && new String(sink.lastFrame.screen.getTranscriptText()).contains("Process completed"));
            return alive && finished && stopped
                && worker.getMetricsSnapshot().finishCommands == 1
                && client.finishedCount.get() == 1;
        } finally {
            teardown(worker, null, output);
        }
    }

    /**
     * Activity bind/unbind client handoff: TerminalSession.updateTerminalSessionClient
     * swaps the worker client via volatile setClient while the worker is wedged
     * mid-paste.  Post-handoff text/finish events must reach only the new client.
     * Contract: old client receives nothing after the swap; new client gets both.
     */
    private static boolean cClientHandoff() throws Exception {
        final Client rawA = new Client();
        final Client rawB = new Client();
        ManualDispatcher dispA = new ManualDispatcher();
        ManualDispatcher dispB = new ManualDispatcher();
        TerminalSessionClient clientA = new TerminalSessionClientMainThreadWrapper(rawA, dispA);
        TerminalSessionClient clientB = new TerminalSessionClientMainThreadWrapper(rawB, dispB);
        final BoundedOutput output = new BoundedOutput(4096);
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, 200, clientA);
        ByteQueue input = new ByteQueue(64 * 1024);
        CountingSink sink = new CountingSink();
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, clientA, null, 64 * 1024, 32 * 1024);
        worker.start();
        try {
            worker.requestPaste(repeat('q', 16384));
            if (!output.writeEntered.await(LATCH_MS, TimeUnit.MILLISECONDS)) {
                obs("paste_write", "never entered");
                return false;
            }
            boolean wedged = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return stored(output.queue) == 4096; }
            }, LATCH_MS);
            obs("worker_wedged_in_paste", wedged);
            Thread parser = workerThread(worker);
            obs("parser_state_at_handoff", parser.getState().name());
            // Mirrors TerminalSession.updateTerminalSessionClient -> mParserWorker.setClient.
            worker.setClient(clientB);
            output.queue.close(); // release the wedge (cleanup path)
            worker.requestFinish(0);
            boolean stopped = worker.awaitStopped(LATCH_MS);
            obs("worker_stopped", stopped);
            int drainedA = dispA.drain();
            int drainedB = dispB.drain();
            obs("events_delivered_to_old_client", drainedA);
            obs("old_client_finished", rawA.finishedCount.get());
            obs("old_client_text", rawA.textChanged.get());
            obs("events_delivered_to_new_client", drainedB);
            obs("new_client_finished", rawB.finishedCount.get());
            obs("new_client_text", rawB.textChanged.get());
            return wedged && stopped
                && rawA.finishedCount.get() == 0 && rawA.textChanged.get() == 0
                && rawB.finishedCount.get() == 1 && rawB.textChanged.get() >= 1;
        } finally {
            output.queue.close();
            teardown(worker, null, output);
        }
    }

    /**
     * Backpressure recovery: while the latest-only slot is occupied, an append
     * marks mDirty without a snapshot; when the consumer reports the old frame
     * consumed, the worker must republish a frame carrying the skipped content.
     */
    private static boolean cRepublishCarriesDirty() throws Exception {
        Client client = new Client();
        RecordingOutput output = new RecordingOutput();
        TerminalEmulator emulator = new TerminalEmulator(output, COLS, ROWS, 8, 16, 200, client);
        ByteQueue input = new ByteQueue(64 * 1024);
        final LatestSink sink = new LatestSink(new RenderFrameMetrics());
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, input, sink, client, null, 64 * 1024, 32 * 1024);
        worker.start();
        try {
            write(input, "FIRST");
            worker.requestAppend();
            boolean first = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().publishedFrames == 1; }
            }, LATCH_MS);
            obs("first_frame_published", first);
            write(input, "-SECOND");
            worker.requestAppend();
            boolean parsed = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return worker.getMetricsSnapshot().inputBytes == 12; }
            }, LATCH_MS);
            Thread.sleep(200); // let any (incorrect) eager publish settle
            long publishedWhileOccupied = worker.getMetricsSnapshot().publishedFrames;
            obs("second_batch_parsed", parsed);
            obs("published_while_slot_occupied", publishedWhileOccupied);
            // Consumer draws frame 1, reports consumption -> dirty republish.
            TerminalModelFrame consumed = sink.slot.getAndSet(null);
            obs("consumed_frame_present", consumed != null);
            worker.onFrameConsumed(consumed);
            boolean republished = waitFor(new BooleanSupplier() {
                public boolean getAsBoolean() { return sink.publishCalls.get() >= 2; }
            }, LATCH_MS);
            String text = sink.lastFrame == null ? "" : new String(sink.lastFrame.screen.getTranscriptText());
            obs("republished", republished);
            obs("republish_has_first", text.contains("FIRST"));
            obs("republish_has_second", text.contains("SECOND"));
            return first && parsed && publishedWhileOccupied == 1 && republished
                && text.contains("FIRST") && text.contains("SECOND");
        } finally {
            teardown(worker, null, output);
        }
    }

    // ------------------------------------------------------------- fixtures

    private static final class Client implements TerminalSessionClient {
        final AtomicInteger textChanged = new AtomicInteger();
        final AtomicInteger finishedCount = new AtomicInteger();
        final AtomicBoolean finishedWithNull = new AtomicBoolean();
        final CountDownLatch finished = new CountDownLatch(1);

        public void onTextChanged(TerminalSession s) { textChanged.incrementAndGet(); }
        public void onTitleChanged(TerminalSession s) { }
        public void onSessionFinished(TerminalSession s) {
            if (s == null) finishedWithNull.set(true);
            finishedCount.incrementAndGet();
            finished.countDown();
        }
        public void onCopyTextToClipboard(TerminalSession s, String t) { }
        public void onPasteTextFromClipboard(TerminalSession s) { }
        public void onBell(TerminalSession s) { }
        public void onColorsChanged(TerminalSession s) { }
        public void onTerminalCursorStateChange(boolean state) { }
        public void setTerminalShellPid(TerminalSession s, int pid) { }
        public Integer getTerminalCursorStyle() { return 2; }
        public void logError(String tag, String msg) { }
        public void logWarn(String tag, String msg) { }
        public void logInfo(String tag, String msg) { }
        public void logDebug(String tag, String msg) { }
        public void logVerbose(String tag, String msg) { }
        public void logStackTraceWithMessage(String tag, String msg, Exception e) { }
        public void logStackTrace(String tag, Exception e) { }
    }

    private static class RecordingOutput extends TerminalOutput {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final CountDownLatch firstWrite = new CountDownLatch(1);
        public void write(byte[] data, int offset, int count) {
            synchronized (this) { written.write(data, offset, count); }
            firstWrite.countDown();
        }
        public void titleChanged(String oldTitle, String newTitle) { }
        public void onCopyTextToClipboard(String text) { }
        public void onPasteTextFromClipboard() { }
        public void onBell() { }
        public void onColorsChanged() { }
    }

    /** Real bounded ByteQueue plus the writer-lifecycle knobs under test. */
    private static final class BoundedOutput extends RecordingOutput {
        final ByteQueue queue;
        final CountDownLatch writeEntered = new CountDownLatch(1);
        final CountDownLatch writeReturned = new CountDownLatch(1);
        BoundedOutput(int capacity) { queue = new ByteQueue(capacity); }
        public void write(byte[] data, int offset, int count) {
            writeEntered.countDown();
            queue.write(data, offset, count);
            writeReturned.countDown();
        }
    }

    /** Models TerminalSession's writer: one successful read, then IOException exit with no queue close. */
    private static final class DyingWriter extends Thread {
        final ByteQueue queue;
        final CountDownLatch allowRead = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        volatile int bytesRead = -1;
        DyingWriter(ByteQueue queue) { super("dying-writer"); this.queue = queue; }
        public void run() {
            try {
                allowRead.await();
                byte[] buffer = new byte[4096];
                bytesRead = queue.read(buffer, true);
            } catch (InterruptedException ignored) {
            } finally {
                // Production writer finally only closes the FileOutputStream; the
                // session's ByteQueue stays open (TerminalSession.java:373-386).
                done.countDown();
            }
        }
    }

    private static class CountingSink implements TerminalFrameSink {
        final AtomicInteger publishCalls = new AtomicInteger();
        volatile TerminalModelFrame lastFrame;
        public void publishFrame(TerminalModelFrame frame) {
            publishCalls.incrementAndGet();
            lastFrame = frame;
        }
    }

    private static final class NoCaptureSink implements TerminalFrameSink {
        final AtomicInteger publishes = new AtomicInteger();
        public void publishFrame(TerminalModelFrame frame) { publishes.incrementAndGet(); }
        public boolean shouldCaptureSnapshot() { return false; }
    }

    private static class BlockingSink implements TerminalFrameSink {
        final AtomicInteger publishCalls = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final List<TerminalModelFrame> frames = Collections.synchronizedList(new ArrayList<TerminalModelFrame>());
        volatile boolean armed;
        volatile TerminalModelFrame lastFrame;
        public void publishFrame(TerminalModelFrame frame) {
            publishCalls.incrementAndGet();
            lastFrame = frame;
            frames.add(frame);
            if (armed) {
                entered.countDown();
                try { release.await(LATCH_MS, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
            }
        }
        int countTopRow(int topRow) {
            int n = 0;
            synchronized (frames) { for (TerminalModelFrame f : frames) if (f.topRow == topRow) n++; }
            return n;
        }
        int countRows(int rows) {
            int n = 0;
            synchronized (frames) { for (TerminalModelFrame f : frames) if (f.rows == rows) n++; }
            return n;
        }
        String topRowsSeen() {
            List<Integer> seen = new ArrayList<Integer>();
            synchronized (frames) {
                for (TerminalModelFrame f : frames) if (!seen.contains(f.topRow)) seen.add(f.topRow);
            }
            return seen.toString();
        }
        boolean allClamped() {
            synchronized (frames) {
                for (TerminalModelFrame f : frames) {
                    if (f.topRow > 0 || f.topRow < -f.activeTranscriptRows) return false;
                }
            }
            return true;
        }
    }

    /** Latest-only slot mirroring TerminalView's mailbox backpressure checks. */
    private static final class LatestSink implements TerminalFrameSink {
        final java.util.concurrent.atomic.AtomicReference<TerminalModelFrame> slot =
            new java.util.concurrent.atomic.AtomicReference<TerminalModelFrame>();
        final AtomicInteger publishCalls = new AtomicInteger();
        final RenderFrameMetrics metrics;
        volatile TerminalModelFrame lastFrame;
        LatestSink(RenderFrameMetrics metrics) { this.metrics = metrics; }
        public void publishFrame(TerminalModelFrame frame) {
            publishCalls.incrementAndGet();
            lastFrame = frame;
            TerminalModelFrame previous = slot.getAndSet(frame);
            if (previous != null) metrics.drop();
            metrics.publish(frame.getScreenRevision());
        }
        public boolean shouldCaptureSnapshot() { return slot.get() == null; }
    }

    /** Mirrors TerminalView's generation-checked sink over the real mailbox. */
    private static final class GateSink implements TerminalFrameSink {
        final RaceGate gate;
        final long generation;
        final TerminalRenderMailbox<TerminalModelFrame> mailbox;
        final List<TerminalModelFrame> accepted = Collections.synchronizedList(new ArrayList<TerminalModelFrame>());
        final AtomicInteger rejected = new AtomicInteger();
        final AtomicInteger publishCalls = new AtomicInteger();
        volatile CountDownLatch hookEntered;
        volatile CountDownLatch hookRelease;
        volatile TerminalModelFrame lastAccepted;
        volatile boolean slotFull;
        GateSink(RaceGate gate, long generation, RenderFrameMetrics metrics) {
            this.gate = gate;
            this.generation = generation;
            this.mailbox = new TerminalRenderMailbox<TerminalModelFrame>(metrics);
        }
        public void publishFrame(TerminalModelFrame frame) {
            publishCalls.incrementAndGet();
            if (!gate.isCurrent(generation)) { rejected.incrementAndGet(); return; }
            accepted.add(frame);
            lastAccepted = frame;
            slotFull = true;
            mailbox.publish(frame);
        }

        /** Simulates the render thread's acquireLatest() at the start of onDraw. */
        void consume() { slotFull = false; }
        public boolean shouldCaptureSnapshot() {
            if (!gate.isCurrent(generation)) return false;
            CountDownLatch entered = hookEntered;
            CountDownLatch release = hookRelease;
            if (entered != null && release != null && entered.getCount() > 0) {
                entered.countDown();
                try { release.await(LATCH_MS, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
            }
            return !slotFull;
        }
    }

    // ------------------------------------------------------------- helpers

    /** Manual dispatcher driving the real wrapper's package-private test hook. */
    private static final class ManualDispatcher implements TerminalSessionClientMainThreadWrapper.Dispatcher {
        final List<Runnable> pending = new ArrayList<Runnable>();
        public boolean isCurrentThread() { return false; }
        public boolean post(Runnable runnable) { pending.add(runnable); return true; }
        int drain() {
            List<Runnable> batch = new ArrayList<Runnable>(pending);
            pending.clear();
            for (Runnable r : batch) r.run();
            return batch.size();
        }
    }

    private static Thread queueProducer(final ByteQueue queue, final CountDownLatch entered,
                                        final AtomicBoolean returned, String name) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                entered.countDown();
                queue.write(new byte[]{0x51}, 0, 1);
                returned.set(true);
            }
        }, name);
        t.setDaemon(true);
        return t;
    }

    private static boolean waitForState(final Thread thread, final Thread.State state,
                                        long timeoutMs) throws InterruptedException {
        return waitFor(new BooleanSupplier() {
            public boolean getAsBoolean() { return thread.getState() == state; }
        }, timeoutMs);
    }

    private static void stopAtBarrier(TerminalParserWorker worker, CyclicBarrier barrier) {
        try { barrier.await(LATCH_MS, TimeUnit.MILLISECONDS); } catch (Exception ignored) { }
        worker.stop();
    }

    private static void write(ByteQueue queue, String text) throws Exception {
        byte[] bytes = text.getBytes("UTF-8");
        queue.write(bytes, 0, bytes.length);
    }

    private static byte[] payloadWithTail(int total, String tail) throws Exception {
        byte[] bytes = new byte[total];
        byte[] tailBytes = tail.getBytes("UTF-8");
        int body = total - tailBytes.length;
        for (int i = 0; i < body; i++) bytes[i] = (byte) ('a' + (i % 26));
        System.arraycopy(tailBytes, 0, bytes, body, tailBytes.length);
        return bytes;
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        for (int i = 0; i < count; i++) chars[i] = c;
        return new String(chars);
    }

    private static String screenText(TerminalEmulator emulator) {
        TerminalBuffer screen = emulator.getScreen();
        return TerminalScreenSnapshot.capture(screen, -screen.getActiveTranscriptRows(), emulator.mRows,
            emulator.mColumns).getTranscriptText();
    }

    private static boolean awaitTrue(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        return waitFor(condition, timeoutMs);
    }

    private static boolean waitFor(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(1);
        }
        return condition.getAsBoolean();
    }

    private static Thread workerThread(TerminalParserWorker worker) throws Exception {
        Field field = TerminalParserWorker.class.getDeclaredField("mThread");
        field.setAccessible(true);
        return (Thread) field.get(worker);
    }

    private static int stored(ByteQueue queue) {
        try {
            Field field = ByteQueue.class.getDeclaredField("mStoredBytes");
            field.setAccessible(true);
            synchronized (queue) { return field.getInt(queue); }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String readUid() {
        try {
            java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.FileReader("/proc/self/status"));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("Uid:")) { reader.close(); return line.substring(4).trim().split("\\s+")[0]; }
            }
            reader.close();
        } catch (Exception ignored) { }
        return "unknown";
    }

    private static void obs(String key, Object value) {
        System.out.println("OBS " + sCase + " " + key + "=" + value);
    }

    private static void teardown(TerminalParserWorker worker, BlockingSink sink, RecordingOutput output) {
        if (sink != null) {
            sink.armed = false;
            sink.release.countDown();
        }
        if (worker != null) {
            worker.stop();
            try { worker.awaitStopped(2000); } catch (InterruptedException ignored) { }
        }
    }
}
