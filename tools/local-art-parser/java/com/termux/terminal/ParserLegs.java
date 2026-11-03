package com.termux.terminal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Baseline TerminalEmulator vs TerminalEmulatorCand (bulk-ASCII fast path).
 * Gates: identical final transcript, cursor position, and full step-counter
 * snapshot per workload; then ABBA process-CPU comparison of append only.
 */
public final class ParserLegs {
    static final class MockOutput extends TerminalOutput {
        public void write(byte[] d, int o, int c) { }
        public void titleChanged(String a, String b) { }
        public void onCopyTextToClipboard(String t) { }
        public void onPasteTextFromClipboard() { }
        public void onBell() { }
        public void onColorsChanged() { }
    }

    static TerminalEmulator newBase() {
        return new TerminalEmulator(new MockOutput(), 80, 24, 8, 16, 48, null);
    }

    static TerminalEmulatorCand newCand() {
        return new TerminalEmulatorCand(new MockOutput(), 80, 24, 8, 16, 48, null);
    }

    static byte[] payload(String workload, int targetBytes) {
        StringBuilder sb = new StringBuilder(targetBytes + 1024);
        long seed = 0x51EED;
        int col = 0;
        while (sb.length() < targetBytes) {
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            long h = seed >>> 16;
            if (workload.equals("ascii")) {
                sb.append((char) ('a' + (int) (h % 26)));
                if (++col == 79) { sb.append("\r\n"); col = 0; }
            } else if (workload.equals("cjk")) {
                sb.append((h & 1) == 0 ? "中文混排" : "abc123");
                if (++col == 13) { sb.append("\r\n"); col = 0; }
            } else if (workload.equals("csi")) {
                sb.append("\033[38;2;").append((int) (h & 255)).append(';')
                  .append((int) (h >>> 8 & 255)).append(';').append((int) (h >>> 16 & 255)).append('m')
                  .append((char) ('A' + (int) (h >>> 24 % 26)));
            } else throw new IllegalArgumentException(workload);
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    static String sha256(byte[] b) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder out = new StringBuilder();
        for (byte x : d) out.append(String.format("%02x", x & 0xff));
        return out.toString();
    }

    static String stateOf(TerminalEmulator e) {
        return e.getScreen().getTranscriptText() + "|cursor=" + e.getCursorRow() + "," + e.getCursorCol();
    }

    static String stateOf(TerminalEmulatorCand e) {
        return e.getScreen().getTranscriptText() + "|cursor=" + e.getCursorRow() + "," + e.getCursorCol();
    }

    static String stepsOf(TerminalAppendStepMetrics.Snapshot s) {
        return s.codePointCalls + "," + s.plainEmitted + "," + s.setCharCalls + "," + s.scrollOperations
            + "," + s.sgrSequences + "," + s.utf8ContinuationBytes + "," + s.escapeBytes + "," + s.csiBytes
            + "," + s.oscOrDcsBytes + "," + s.controlBytes;
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String workload = args[1];
        int mb = Integer.parseInt(args[2]);
        int rounds = Integer.parseInt(args[3]);
        String cpuLib = args[4];
        ProcCpu.loadNative(cpuLib);
        byte[] bytes = payload(workload, mb * 1024 * 1024);
        System.out.println("WORKLOAD name=" + workload + " bytes=" + bytes.length + " sha256=" + sha256(bytes));

        if (mode.equals("equiv")) {
            TerminalEmulator base = newBase();
            TerminalEmulatorCand cand = newCand();
            base.append(bytes, bytes.length);
            cand.append(bytes, bytes.length);
            String sb = stateOf(base), sc = stateOf(cand);
            String stepsB = stepsOf(base.getAndResetAppendStepDelta());
            String stepsC = stepsOf(cand.getAndResetAppendStepDelta());
            boolean textEq = sb.equals(sc);
            boolean stepsEq = stepsB.equals(stepsC);
            System.out.println("OBS base_state_sha=" + sha256(sb.getBytes(StandardCharsets.UTF_8)));
            System.out.println("OBS cand_state_sha=" + sha256(sc.getBytes(StandardCharsets.UTF_8)));
            System.out.println("OBS base_steps=" + stepsB);
            System.out.println("OBS cand_steps=" + stepsC);
            boolean ok = textEq && stepsEq;
            System.out.println("GATE transcript=" + textEq + " steps=" + stepsEq);
            System.out.println("RESULT " + (ok ? "PASS" : "FAIL"));
            System.out.println("SUMMARY total=1 pass=" + (ok ? 1 : 0) + " fail=" + (ok ? 0 : 1));
            System.exit(ok ? 0 : 1);
        }

        if (mode.equals("measure")) {
            for (int round = 0; round < rounds; round++) {
                for (String leg : new String[]{"A", "C", "C", "A"}) {
                    long c0 = ProcCpu.processCpuNanos();
                    if (leg.equals("A")) {
                        TerminalEmulator e = newBase();
                        e.append(bytes, bytes.length);
                    } else {
                        TerminalEmulatorCand e = newCand();
                        e.append(bytes, bytes.length);
                    }
                    long cpu = ProcCpu.processCpuNanos() - c0;
                    System.out.println("BLOCK round=" + round + " leg=" + leg + " cpu_nanos=" + cpu);
                }
            }
            System.out.println("RESULT PASS");
            return;
        }
        throw new IllegalArgumentException(mode);
    }
}
