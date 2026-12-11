package com.termux.terminal;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;

/** Per-interval process counters for the local bare-ART harness. */
final class RunMetrics {
    private static final long UNAVAILABLE = Long.MIN_VALUE;

    private RunMetrics() { }

    private static native long[] beginInstructionsNative();
    private static native long[] endInstructionsNative(long handle);
    private static native long[] resourceUsageNative();
    private static native long uidNative();

    static final class Snapshot {
        long handle;
        boolean instructionsAvailable;
        long instructions = -1;
        long instructionsOpenErrno;
        long instructionsReadErrno;
        long instructionsThreads;
        String instructionsBackend = "direct";
        long instructionsAffinityChecks;
        long instructionsAffinityFailures;
        long perfEventParanoid = UNAVAILABLE;
        long minorStart = -1;
        long majorStart = -1;
        long minorFaults = -1;
        long majorFaults = -1;
        boolean pageFaultsAvailable;
        long vmhwmStartKb = -1;
        long vmhwmKb = -1;
        boolean vmhwmAvailable;
        boolean vmhwmReset;
        long heapAllocatedStart = -1;
        long gcCountStart = -1;
        long heapAllocatedBytes = -1;
        long gcCount = -1;
        boolean heapStatsAvailable;
        String heapStatsError = "";
        long uid = -1;
        long userCpuStartNanos = -1;
        long systemCpuStartNanos = -1;
        long userCpuNanos = -1;
        long systemCpuNanos = -1;
        boolean cpuSplitAvailable;
    }

    static Snapshot begin(long perfEventParanoid) {
        Snapshot s = new Snapshot();
        s.uid = ProcCpu.nativeAvailable() ? uidNative() : -1;
        s.perfEventParanoid = perfEventParanoid == UNAVAILABLE
            ? readLongFile("/proc/sys/kernel/perf_event_paranoid") : perfEventParanoid;
        long[] cpuSplit = ProcCpu.nativeAvailable() ? ProcCpu.processCpuSplitNanos() : null;
        if (cpuSplit != null) {
            s.userCpuStartNanos = cpuSplit[0];
            s.systemCpuStartNanos = cpuSplit[1];
            s.cpuSplitAvailable = true;
        }
        long[] usage = ProcCpu.nativeAvailable() ? resourceUsageNative() : null;
        if (usage != null && usage.length >= 3 && usage[0] >= 0 && usage[1] >= 0) {
            s.minorStart = usage[0];
            s.majorStart = usage[1];
            s.pageFaultsAvailable = true;
        }
        long[] heap = runtimeStats();
        if (heap != null) {
            s.heapAllocatedStart = heap[0];
            s.gcCountStart = heap[1];
            s.heapStatsAvailable = true;
        } else {
            s.heapStatsError = lastHeapError;
        }
        s.vmhwmReset = resetHighWaterMark();
        s.vmhwmStartKb = readVmHwmKb();
        if (ProcCpu.nativeAvailable()) {
            long[] perf = beginInstructionsNative();
            if (perf != null && perf.length >= 3) {
                s.handle = perf[0];
                s.instructionsOpenErrno = perf[1];
                s.instructionsThreads = perf[2];
                if (perf.length >= 4 && perf[3] == 1) s.instructionsBackend = "root-supervisor";
                s.instructionsAvailable = s.handle != 0 && s.instructionsOpenErrno == 0;
            } else {
                s.instructionsOpenErrno = -1;
            }
        } else {
            s.instructionsOpenErrno = -1;
        }
        return s;
    }

    static void finish(Snapshot s) {
        if (s.handle != 0) {
            long[] perf = endInstructionsNative(s.handle);
            if (perf != null && perf.length >= 3) {
                s.instructions = perf[0];
                s.instructionsReadErrno = perf[1];
                s.instructionsThreads = perf[2];
                if (perf.length >= 6) {
                    s.instructionsAffinityChecks = perf[4];
                    s.instructionsAffinityFailures = perf[5];
                }
                s.instructionsAvailable = s.instructions >= 0 && s.instructionsReadErrno == 0;
            } else {
                s.instructionsAvailable = false;
                s.instructionsReadErrno = -1;
            }
        }
        long[] usage = ProcCpu.nativeAvailable() ? resourceUsageNative() : null;
        if (s.pageFaultsAvailable && usage != null && usage.length >= 3 &&
                usage[0] >= s.minorStart && usage[1] >= s.majorStart) {
            s.minorFaults = usage[0] - s.minorStart;
            s.majorFaults = usage[1] - s.majorStart;
        } else {
            s.pageFaultsAvailable = false;
        }
        s.vmhwmKb = readVmHwmKb();
        s.vmhwmAvailable = s.vmhwmStartKb > 0 && s.vmhwmKb >= s.vmhwmStartKb;
        if (s.heapStatsAvailable) {
            long[] heap = runtimeStats();
            if (heap != null && heap[0] >= s.heapAllocatedStart && heap[1] >= s.gcCountStart) {
                s.heapAllocatedBytes = heap[0] - s.heapAllocatedStart;
                s.gcCount = heap[1] - s.gcCountStart;
            } else {
                s.heapStatsAvailable = false;
                s.heapStatsError = lastHeapError.length() == 0 ? "runtime_stat_counter_decreased" : lastHeapError;
            }
        }
        if (s.cpuSplitAvailable) {
            long[] split = ProcCpu.processCpuSplitNanos();
            if (split != null && split[0] >= s.userCpuStartNanos && split[1] >= s.systemCpuStartNanos) {
                s.userCpuNanos = split[0] - s.userCpuStartNanos;
                s.systemCpuNanos = split[1] - s.systemCpuStartNanos;
            } else {
                s.cpuSplitAvailable = false;
            }
        }
    }

    static String appendJson(String json, Snapshot s) {
        int end = json.lastIndexOf('}');
        if (end < 0) throw new IllegalArgumentException("result JSON has no closing brace");
        StringBuilder b = new StringBuilder(json.length() + 512);
        b.append(json, 0, end).append(',');
        string(b, "art_runtime", System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version")).append(',');
        appendFields(b, s);
        b.append('}');
        return b.toString();
    }

    static void appendFields(StringBuilder b, Snapshot s) {
        number(b, "uid", s.uid).append(',');
        b.append("\"perf_event_paranoid\":");
        if (s.perfEventParanoid == UNAVAILABLE) b.append("null"); else b.append(s.perfEventParanoid);
        b.append(',');
        string(b, "instructions_status", s.instructionsAvailable ? "available" : "unavailable").append(',');
        nullableNumber(b, "instructions_count", s.instructionsAvailable ? s.instructions : -1).append(',');
        number(b, "instructions_open_errno", s.instructionsOpenErrno).append(',');
        number(b, "instructions_read_errno", s.instructionsReadErrno).append(',');
        number(b, "instructions_thread_count", s.instructionsThreads).append(',');
        string(b, "instructions_backend", s.instructionsBackend).append(',');
        number(b, "instructions_affinity_checks", s.instructionsAffinityChecks).append(',');
        number(b, "instructions_affinity_failures", s.instructionsAffinityFailures).append(',');
        string(b, "page_faults_status", s.pageFaultsAvailable ? "available" : "unavailable").append(',');
        string(b, "cpu_split_status", s.cpuSplitAvailable ? "available" : "unavailable").append(',');
        nullableNumber(b, "process_user_cpu_nanos", s.cpuSplitAvailable ? s.userCpuNanos : -1).append(',');
        nullableNumber(b, "process_system_cpu_nanos", s.cpuSplitAvailable ? s.systemCpuNanos : -1).append(',');
        nullableNumber(b, "minor_page_faults", s.pageFaultsAvailable ? s.minorFaults : -1).append(',');
        nullableNumber(b, "major_page_faults", s.pageFaultsAvailable ? s.majorFaults : -1).append(',');
        string(b, "vmhwm_status", s.vmhwmAvailable ? "available" : "unavailable").append(',');
        nullableNumber(b, "vmhwm_kb", s.vmhwmAvailable ? s.vmhwmKb : -1).append(',');
        nullableNumber(b, "vmhwm_start_kb", s.vmhwmStartKb).append(',');
        b.append("\"vmhwm_reset\":").append(s.vmhwmReset).append(',');
        string(b, "java_heap_status", s.heapStatsAvailable ? "available" : "unavailable").append(',');
        nullableNumber(b, "java_heap_allocated_bytes", s.heapStatsAvailable ? s.heapAllocatedBytes : -1).append(',');
        nullableNumber(b, "java_gc_count", s.heapStatsAvailable ? s.gcCount : -1).append(',');
        string(b, "java_heap_error", s.heapStatsError);
    }

    private static String lastHeapError = "";

    private static long[] runtimeStats() {
        lastHeapError = "";
        try {
            Class<?> c = Class.forName("dalvik.system.VMDebug");
            Method m = c.getDeclaredMethod("getRuntimeStat", String.class);
            m.setAccessible(true);
            long allocated = Long.parseLong((String) m.invoke(null, "art.gc.bytes-allocated"));
            long gc = Long.parseLong((String) m.invoke(null, "art.gc.gc-count"));
            if (allocated < 0 || gc < 0) throw new NumberFormatException("negative runtime statistic");
            return new long[]{allocated, gc};
        } catch (Throwable t) {
            lastHeapError = t.getClass().getName() + ":" + String.valueOf(t.getMessage());
            return null;
        }
    }

    private static long readLongFile(String path) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(path);
            byte[] bytes = new byte[64];
            int n = in.read(bytes);
            if (n <= 0) return UNAVAILABLE;
            return Long.parseLong(new String(bytes, 0, n, "US-ASCII").trim());
        } catch (Throwable t) {
            return UNAVAILABLE;
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) { }
        }
    }

    private static long readVmHwmKb() {
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/self/status");
            byte[] bytes = new byte[8192];
            int n = in.read(bytes);
            if (n <= 0) return -1;
            String text = new String(bytes, 0, n, "US-ASCII");
            for (String line : text.split("\\n")) {
                if (line.startsWith("VmHWM:")) {
                    String[] fields = line.substring(6).trim().split("\\s+");
                    return Long.parseLong(fields[0]);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) { }
        }
        return -1;
    }

    private static boolean resetHighWaterMark() {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream("/proc/self/clear_refs");
            out.write("5\n".getBytes("US-ASCII"));
            out.flush();
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (out != null) try { out.close(); } catch (IOException ignored) { }
        }
    }

    private static StringBuilder number(StringBuilder b, String name, long value) {
        return b.append('"').append(name).append("\":").append(value);
    }

    private static StringBuilder nullableNumber(StringBuilder b, String name, long value) {
        b.append('"').append(name).append("\":");
        if (value == UNAVAILABLE || value < 0) b.append("null");
        else b.append(value);
        return b;
    }

    private static StringBuilder string(StringBuilder b, String name, String value) {
        b.append('"').append(name).append("\":\"");
        String text = value == null ? "" : value;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '"' || ch == '\\') b.append('\\');
            if (ch >= 0x20) b.append(ch);
        }
        return b.append('"');
    }
}
