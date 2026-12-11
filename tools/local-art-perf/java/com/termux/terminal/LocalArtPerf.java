package com.termux.terminal;

import com.termux.view.RenderFrameMetrics;
import com.termux.view.TerminalRenderMailbox;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Local bare-ART cache/throughput harness for the Termux beta terminal
 * pipeline. All measured classes are the production sources frozen at the
 * baseline commit; this file only drives them. An optional root-only native
 * supervisor brokers instruction counters while ART runs as the app UID.
 *
 * <p>Layers:
 * <ul>
 *   <li>A: {@link TerminalEmulator#append(byte[], int)} only (parser + model mutation).</li>
 *   <li>B: producer -&gt; real {@link ByteQueue} -&gt; real {@link TerminalParserWorker}
 *       -&gt; real {@link TerminalModelFrame} -&gt; real
 *       {@code com.termux.view.TerminalRenderMailbox} consumer.</li>
 *   <li>C: {@link TerminalScreenSnapshot} full-copy vs dirty-journal row reuse
 *       under identical controlled loads (see {@link SnapshotCacheCheck}).</li>
 * </ul>
 *
 * <p>Timing labels: {@code process_cpu_nanos} is process-wide CPU from
 * CLOCK_PROCESS_CPUTIME_ID (or /proc/self/stat ticks, labelled). Every
 * {@code *_nanos_wall} field is a System.nanoTime() wall-clock delta, including
 * the numbers copied out of {@link TerminalParserMetrics} (production code
 * times with System.nanoTime()).
 */
public final class LocalArtPerf {

    static final class Config {
        String mode = "C";
        String label = "unlabelled";
        String workloadPath;
        String warmupPath;
        String cpuLibPath;
        String receiptPath;
        int selfCheckIterations = 1_000_000;
        long perfEventParanoid = Long.MIN_VALUE;
        int frameBytes = 4096;
        int columns = 80;
        int rows = 24;
        int transcriptRows = 2000;
        boolean jit = false;
    }

    static final class Stats {
        long workloadBytes;
        long processCpuNanos = -1;
        long wallNanos;
        long appendCommands;
        long publishedFrames = -1;
        long metricsInputBytes = -1;
        long readNanosWall = -1;
        long appendNanosWall = -1;
        long snapshotNanosWall = -1;
        long publishNanosWall = -1;
        long framesConsumed = -1;
        long framesDropped = -1;
        long screenRevision = -1;
        int cursorCol = -1;
        int cursorRow = -1;
        String transcriptSha256 = "";
        RunMetrics.Snapshot runMetrics;
    }

    public static void main(String[] args) throws Exception {
        Config c = parse(args);
        ProcCpu.loadNative(c.cpuLibPath);
        System.out.println("HARNESS\tmode=" + c.mode + "\tlabel=" + c.label
            + "\tjava=" + System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version")
            + "\tcpu_source=" + ProcCpu.source());
        if ("S".equals(c.mode)) {
            emitResult(runInstructionSelfCheck(c), c);
            return;
        }
        if ("C".equals(c.mode)) {
            RunMetrics.Snapshot metrics = RunMetrics.begin(c.perfEventParanoid);
            String cache = SnapshotCacheCheck.runJson(c.columns, c.rows, c.transcriptRows, c.label);
            RunMetrics.finish(metrics);
            emitResult(RunMetrics.appendJson(cache, metrics), c);
            return;
        }
        if (!"A".equals(c.mode) && !"B".equals(c.mode)) {
            throw new IllegalArgumentException("unknown mode " + c.mode + " (A|B|C)");
        }
        byte[] data = readFile(c.workloadPath);
        byte[] warm = c.warmupPath == null ? new byte[0] : readFile(c.warmupPath);
        String sha = sha256Hex(data);
        System.out.println("WORKLOAD\tbytes=" + data.length + "\tsha256=" + sha
            + "\tframe_bytes=" + c.frameBytes + "\tframes=" + countFrames(data.length, c.frameBytes)
            + "\twarmup_bytes=" + warm.length);

        byte[][] frames = split(data, c.frameBytes);
        byte[][] warmFrames = split(warm, c.frameBytes);
        if (totalLength(frames) != data.length) {
            throw new IllegalStateException("frame split lost bytes: " + totalLength(frames) + "/" + data.length);
        }
        Sha256 frameDigest = new Sha256();
        for (byte[] frame : frames) frameDigest.update(frame, 0, frame.length);
        String appendedSha = frameDigest.digestHex();
        if (!appendedSha.equals(sha)) {
            throw new IllegalStateException("appended bytes sha " + appendedSha + " != file sha " + sha);
        }
        System.out.println("WORKLOAD_APPENDED\tsha256=" + appendedSha + "\tbytes=" + totalLength(frames));
        Stats stats;
        if ("A".equals(c.mode)) {
            runA(warmFrames, c); // warm classes/allocations, discarded
            stats = runA(frames, c);
        } else {
            runB(warmFrames, c, false); // warm full pipeline, discarded
            stats = runB(frames, c, true);
        }
        stats.workloadBytes = data.length;
        emitResult(toJson(c, stats, sha), c);
    }

    private static volatile long selfCheckSink;

    private static String runInstructionSelfCheck(Config c) {
        if (c.selfCheckIterations <= 0) throw new IllegalArgumentException("self-check iterations must be positive");
        runKnownLoop(Math.max(10_000, c.selfCheckIterations / 5));
        RunMetrics.Snapshot metrics = RunMetrics.begin(c.perfEventParanoid);
        long cpu0 = ProcCpu.processCpuNanos();
        long wall0 = System.nanoTime();
        long checksum = runKnownLoop(c.selfCheckIterations);
        long wall = System.nanoTime() - wall0;
        long cpu1 = ProcCpu.processCpuNanos();
        long cpu = cpu0 < 0 || cpu1 < cpu0 ? -1 : cpu1 - cpu0;
        RunMetrics.finish(metrics);
        StringBuilder b = new StringBuilder(512);
        b.append("RESULT_JSON").append((char) 9).append('{');
        field(b, "kind", "instruction_self_check").append(',');
        field(b, "layer", "S").append(',');
        field(b, "art_runtime", System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version")).append(',');
        field(b, "cpu_source", ProcCpu.source()).append(',');
        num(b, "iterations", c.selfCheckIterations).append(',');
        num(b, "checksum", checksum).append(',');
        num(b, "cpu_nanos", cpu).append(',');
        num(b, "wall_nanos", wall).append(',');
        RunMetrics.appendFields(b, metrics);
        b.append('}');
        return b.toString();
    }

    private static long runKnownLoop(int iterations) {
        long value = 0x13579BDFL;
        for (int i = 0; i < iterations; i++) {
            value = (value * 1664525L + i + 1013904223L) & 0xffffffffL;
        }
        selfCheckSink = value;
        return value;
    }

    private static void emitResult(String result, Config c) throws IOException {
        if (c.receiptPath == null || c.receiptPath.length() == 0) {
            throw new IllegalArgumentException("missing receipt= path; result is not considered complete");
        }
        FileOutputStream out = new FileOutputStream(c.receiptPath);
        try {
            out.write((result + String.valueOf((char) 10)).getBytes(StandardCharsets.UTF_8));
            out.flush();
        } finally {
            out.close();
        }
        System.out.println(result);
    }

    // ---------------------------------------------------------------- layer A

    private static Stats runA(byte[][] frames, Config c) {
        HarnessOutput output = new HarnessOutput();
        TerminalEmulator emulator = new TerminalEmulator(output, c.columns, c.rows, 1, 1,
            c.transcriptRows, new HarnessClient());
        Stats s = new Stats();
        s.runMetrics = RunMetrics.begin(c.perfEventParanoid);
        long cpu0 = ProcCpu.processCpuNanos();
        long w0 = System.nanoTime();
        for (int i = 0; i < frames.length; i++) {
            emulator.append(frames[i], frames[i].length);
        }
        s.wallNanos = System.nanoTime() - w0;
        long cpu1 = ProcCpu.processCpuNanos();
        s.processCpuNanos = (cpu0 < 0 || cpu1 < 0) ? -1 : (cpu1 - cpu0);
        RunMetrics.finish(s.runMetrics);
        s.appendCommands = frames.length;
        fillEmulatorState(s, emulator);
        return s;
    }

    // ---------------------------------------------------------------- layer B

    private static Stats runB(byte[][] frames, Config c, boolean measure) throws Exception {
        final TerminalEmulator emulator = new TerminalEmulator(new HarnessOutput(), c.columns, c.rows, 1, 1,
            c.transcriptRows, new HarnessClient());
        final int totalBytes = totalLength(frames);
        // Match TerminalSession.initializeEmulator's production capacities.
        final ByteQueue queue = new ByteQueue(64 * 1024);
        final RenderFrameMetrics frameMetrics = new RenderFrameMetrics();
        final TerminalRenderMailbox<TerminalModelFrame> mailbox = new TerminalRenderMailbox<>(frameMetrics);
        final TerminalParserWorker worker = new TerminalParserWorker(emulator, queue,
            new com.termux.view.PerfMailboxSink(mailbox), new HarnessClient(), null, 64 * 1024, 32 * 1024);
        final AtomicBoolean runConsumer = new AtomicBoolean(true);
        final AtomicLong consumed = new AtomicLong();
        final AtomicLong consumedRevision = new AtomicLong(-1);
        Thread consumer = new Thread(new Runnable() {
            @Override public void run() {
                while (runConsumer.get()) {
                    TerminalModelFrame frame = mailbox.acquireLatest();
                    if (frame != null) {
                        frameMetrics.ack(frame.getScreenRevision());
                        worker.onFrameConsumed(frame);
                        consumedRevision.set(frame.getScreenRevision());
                        consumed.incrementAndGet();
                    } else {
                        LockSupport.parkNanos(200_000L);
                    }
                }
            }
        }, "local-art-perf-consumer");
        consumer.setDaemon(true);
        worker.start();
        consumer.start();
        Stats s = new Stats();
        s.runMetrics = RunMetrics.begin(c.perfEventParanoid);
        long cpu0 = ProcCpu.processCpuNanos();
        long w0 = System.nanoTime();
        try {
            for (byte[] frame : frames) {
                if (!queue.write(frame, 0, frame.length)) throw new IllegalStateException("input queue closed");
                worker.requestAppend();
            }
            // A byte counter alone can become visible before snapshot publication.
            // Require the actual consumer to observe the final model revision.
            boolean complete = false;
            long deadline = System.nanoTime() + 20_000_000_000L;
            while (System.nanoTime() < deadline) {
                TerminalParserMetrics.Snapshot snap = worker.getMetricsSnapshot();
                if (snap.inputBytes == totalBytes && !queue.hasData()) {
                    long revision;
                    synchronized (emulator) { revision = emulator.getScreenRevision(); }
                    if (consumedRevision.get() >= revision) { complete = true; break; }
                }
                Thread.sleep(1);
            }
            if (!complete) throw new IllegalStateException("final model frame not consumed before deadline");
            worker.stop();
            if (!worker.awaitStopped(3000)) throw new IllegalStateException("parser worker did not join");
            runConsumer.set(false);
            consumer.join(2000);
            if (consumer.isAlive()) throw new IllegalStateException("consumer did not join");
            s.wallNanos = System.nanoTime() - w0;
            long cpu1 = ProcCpu.processCpuNanos();
            s.processCpuNanos = (cpu0 < 0 || cpu1 < 0) ? -1 : cpu1-cpu0;
            RunMetrics.finish(s.runMetrics);
            TerminalParserMetrics.Snapshot snap = worker.getMetricsSnapshot();
            s.appendCommands = snap.appendCommands;
            s.publishedFrames = snap.publishedFrames;
            s.metricsInputBytes = snap.inputBytes;
            s.readNanosWall = snap.readNanos;
            s.appendNanosWall = snap.appendNanos;
            s.snapshotNanosWall = snap.snapshotNanos;
            s.publishNanosWall = snap.publishNanos;
            s.framesConsumed = consumed.get();
            s.framesDropped = frameMetrics.getDroppedFrameCount();
            synchronized (emulator) { fillEmulatorState(s, emulator); }
            if (s.metricsInputBytes != totalBytes) throw new IllegalStateException("worker byte loss");
            return s;
        } finally {
            runConsumer.set(false);
            queue.close();
            worker.stop();
            worker.awaitStopped(3000);
            consumer.join(2000);
        }
    }

    private static void fillEmulatorState(Stats s, TerminalEmulator emulator) {
        s.transcriptSha256 = sha256Hex(emulator.getScreen().getTranscriptText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        s.screenRevision = emulator.getScreenRevision();
        s.cursorCol = emulator.getCursorCol();
        s.cursorRow = emulator.getCursorRow();
    }

    // ------------------------------------------------------------------ utils

    private static byte[][] split(byte[] data, int frameBytes) {
        int count = countFrames(data.length, frameBytes);
        byte[][] frames = new byte[count][];
        int off = 0;
        for (int i = 0; i < count; i++) {
            int len = Math.min(frameBytes, data.length - off);
            byte[] frame = new byte[len];
            System.arraycopy(data, off, frame, 0, len);
            frames[i] = frame;
            off += len;
        }
        return frames;
    }

    private static int countFrames(int total, int frameBytes) {
        return total == 0 ? 0 : (total + frameBytes - 1) / frameBytes;
    }

    private static int totalLength(byte[][] frames) {
        int total = 0;
        for (byte[] f : frames) total += f.length;
        return total;
    }

    static byte[] readFile(String path) throws IOException {
        File file = new File(path);
        byte[] data = new byte[(int) file.length()];
        FileInputStream in = new FileInputStream(file);
        try {
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off != data.length) throw new IOException("short read on " + path + ": " + off + "/" + data.length);
        } finally {
            in.close();
        }
        return data;
    }

    static String sha256Hex(byte[] data) {
        Sha256 sha = new Sha256();
        sha.update(data, 0, data.length);
        return sha.digestHex();
    }

    private static long selfPid() {
        try {
            byte[] buf = new byte[64];
            java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/stat");
            try {
                int n = in.read(buf);
                if (n <= 0) return -1;
                String line = new String(buf, 0, n, "US-ASCII");
                int space = line.indexOf(' ');
                return space > 0 ? Long.parseLong(line.substring(0, space)) : -1;
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return -1;
        }
    }

    private static Config parse(String[] args) {
        Config c = new Config();
        for (String arg : args) {
            int eq = arg.indexOf('=');
            if (eq < 0) throw new IllegalArgumentException("expected key=value, got " + arg);
            String key = arg.substring(0, eq);
            String value = arg.substring(eq + 1);
            if ("mode".equals(key)) c.mode = value;
            else if ("label".equals(key)) c.label = value;
            else if ("workload".equals(key)) c.workloadPath = value;
            else if ("warmup".equals(key)) c.warmupPath = value;
            else if ("cpuLib".equals(key)) c.cpuLibPath = value;
            else if ("receipt".equals(key)) c.receiptPath = value;
            else if ("iterations".equals(key)) c.selfCheckIterations = Integer.parseInt(value);
            else if ("perfParanoid".equals(key)) c.perfEventParanoid = Long.parseLong(value);
            else if ("frameBytes".equals(key)) c.frameBytes = Integer.parseInt(value);
            else if ("columns".equals(key)) c.columns = Integer.parseInt(value);
            else if ("rows".equals(key)) c.rows = Integer.parseInt(value);
            else if ("transcriptRows".equals(key)) c.transcriptRows = Integer.parseInt(value);
            else if ("jit".equals(key)) c.jit = Boolean.parseBoolean(value);
            else throw new IllegalArgumentException("unknown key " + key);
        }
        return c;
    }

    private static String toJson(Config c, Stats s, String workloadSha) {
        StringBuilder b = new StringBuilder(1024);
        b.append("RESULT_JSON\t{");
        field(b, "kind", "bench").append(',');
        field(b, "layer", c.mode).append(',');
        field(b, "label", c.label).append(',');
        num(b, "columns", c.columns).append(',');
        num(b, "rows", c.rows).append(',');
        num(b, "transcript_rows", c.transcriptRows).append(',');
        field(b, "workload_sha256", workloadSha).append(',');
        num(b, "workload_bytes", s.workloadBytes).append(',');
        num(b, "frame_bytes", c.frameBytes).append(',');
        num(b, "frames", s.appendCommands).append(',');
        field(b, "jit_enabled", c.jit ? "true" : "false").append(',');
        num(b, "art_pid", selfPid()).append(',');
        field(b, "art_runtime", System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version")).append(',');
        field(b, "cpu_source", ProcCpu.source()).append(',');
        num(b, "process_cpu_nanos", s.processCpuNanos).append(',');
        num(b, "wall_nanos", s.wallNanos).append(',');
        num(b, "process_cpu_ms", s.processCpuNanos < 0 ? -1 : s.processCpuNanos / 1_000_000L).append(',');
        num(b, "wall_ms", s.wallNanos / 1_000_000L).append(',');
        b.append("\"cpu_utilization\":");
        appendDouble(b, s.processCpuNanos <= 0 || s.wallNanos <= 0 ? -1 : (double) s.processCpuNanos / s.wallNanos);
        b.append(',');
        b.append("\"bytes_per_cpu_second\":");
        appendDouble(b, s.processCpuNanos <= 0 ? -1 : s.workloadBytes * 1e9 / s.processCpuNanos);
        b.append(',');
        b.append("\"bytes_per_wall_second\":");
        appendDouble(b, s.wallNanos <= 0 ? -1 : s.workloadBytes * 1e9 / s.wallNanos);
        b.append(',');
        num(b, "append_commands", s.appendCommands).append(',');
        num(b, "published_frames", s.publishedFrames).append(',');
        num(b, "metrics_input_bytes", s.metricsInputBytes).append(',');
        num(b, "metrics_read_nanos_wall", s.readNanosWall).append(',');
        num(b, "metrics_append_nanos_wall", s.appendNanosWall).append(',');
        num(b, "metrics_snapshot_nanos_wall", s.snapshotNanosWall).append(',');
        num(b, "metrics_publish_nanos_wall", s.publishNanosWall).append(',');
        num(b, "frames_consumed", s.framesConsumed).append(',');
        num(b, "frames_dropped", s.framesDropped).append(',');
        field(b, "transcript_sha256", s.transcriptSha256).append(',');
        num(b, "screen_revision", s.screenRevision).append(',');
        num(b, "cursor_col", s.cursorCol).append(',');
        num(b, "cursor_row", s.cursorRow).append(',');
        RunMetrics.appendFields(b, s.runMetrics);
        b.append('}');
        return b.toString();
    }

    private static StringBuilder field(StringBuilder b, String name, String value) {
        b.append('"').append(name).append("\":\"");
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '"' || ch == '\\') b.append('\\');
            if (ch >= 0x20) b.append(ch);
        }
        return b.append('"');
    }

    private static StringBuilder num(StringBuilder b, String name, long value) {
        return b.append('"').append(name).append("\":").append(value);
    }

    private static void appendDouble(StringBuilder b, double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            b.append(-1);
        } else {
            b.append(String.format(java.util.Locale.US, "%.6f", value));
        }
    }

    // ------------------------------------------------------- minimal fixtures

    /** TerminalOutput double: discards device replies; these are not measured. */
    static final class HarnessOutput extends TerminalOutput {
        long writtenBytes;

        @Override public void write(byte[] data, int offset, int count) {
            writtenBytes += count;
        }
        @Override public void titleChanged(String oldTitle, String newTitle) { }
        @Override public void onCopyTextToClipboard(String text) { }
        @Override public void onPasteTextFromClipboard() { }
        @Override public void onBell() { }
        @Override public void onColorsChanged() { }
    }

    /** TerminalSessionClient double; no session callbacks influence the measured path. */
    static final class HarnessClient implements TerminalSessionClient {
        @Override public void onTextChanged(TerminalSession changedSession) { }
        @Override public void onTitleChanged(TerminalSession changedSession) { }
        @Override public void onSessionFinished(TerminalSession finishedSession) { }
        @Override public void onCopyTextToClipboard(TerminalSession session, String text) { }
        @Override public void onPasteTextFromClipboard(TerminalSession session) { }
        @Override public void onBell(TerminalSession session) { }
        @Override public void onColorsChanged(TerminalSession session) { }
        @Override public void onTerminalCursorStateChange(boolean state) { }
        @Override public void setTerminalShellPid(TerminalSession session, int pid) { }
        @Override public Integer getTerminalCursorStyle() { return null; }
        @Override public void logError(String tag, String message) { }
        @Override public void logWarn(String tag, String message) { }
        @Override public void logInfo(String tag, String message) { }
        @Override public void logDebug(String tag, String message) { }
        @Override public void logVerbose(String tag, String message) { }
        @Override public void logStackTraceWithMessage(String tag, String message, Exception e) { }
        @Override public void logStackTrace(String tag, Exception e) { }
    }
}
