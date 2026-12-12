package com.termux.terminal;

import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.File;
import java.io.FileDescriptor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;

/**
 * Device-side behavior probe for the Java<->native PTY boundary.
 *
 * Run under app_process against the real libtermux.so (see run.sh):
 *   CLASSPATH=runtime.jar LD_LIBRARY_PATH=. /system/bin/app_process /system/bin com.termux.terminal.JniBehaviorHarness
 *
 * Exercised behavior:
 *  - JNI.createSubprocess returns a live pty master and the child runs.
 *  - JNI.setPtyWindowSize changes the child's tty size (verified via `stty size`).
 *  - Os.read/Os.write over the master fd reach the child and back.
 *  - JNI.close + JNI.waitFor reap the child; repeated calls do not leak fds.
 */
public final class JniBehaviorHarness {

    private static int failures;

    public static void main(String[] args) throws Exception {
        HarnessReceipt.start("jni-behavior");
        int before = fdCount();

        // Every malformed input must fail before PTY allocation/fork; do not
        // dereference a missing result slot or a null element in a JNI vector.
        for (int i = 0; i < 3; i++) {
            int[] result = new int[i == 0 ? 0 : 1];
            boolean rejected = false;
            try {
                int fd = JNI.createSubprocess("/system/bin/true", "/",
                    i == 1 ? new String[]{"true", null} : new String[]{"true"},
                    i == 2 ? new String[]{"TEST=value", null} : new String[0],
                    result, 24, 80, 8, 16);
                if (fd >= 0) JNI.close(fd);
                if (result.length == 1 && result[0] > 0) JNI.waitFor(result[0]);
            } catch (RuntimeException expected) {
                rejected = (i == 0 ? "Missing process ID output" : "Null entry in PTY arguments or environment")
                    .equals(expected.getMessage());
            }
            check(rejected && (result.length == 0 || result[0] == 0), "pre-fork rejection case=" + i);
        }

        for (int i = 0; i < 10; i++) {
            String cwd = (i % 2 == 0) ? "/" : "/data/local/tmp";
            int[] pid = new int[1];
            int fd = JNI.createSubprocess(
                "/system/bin/sh", cwd,
                new String[]{"sh", "-c", "stty size; printf 'JNI_READY\\n'"},
                new String[]{"PATH=/system/bin:/system/xbin"},
                pid, 24, 80, 8, 16);
            check(fd >= 0, "createSubprocess returned fd=" + fd + " cwd=" + cwd);
            if (fd < 0) continue;

            JNI.setPtyWindowSize(fd, 30, 100, 10, 20);
            String out = readUntil(fd, "JNI_READY", 4000);
            check(out.contains("JNI_READY"), "child produced JNI_READY: " + out.replace("\r", "\\r").replace("\n", "\\n"));
            check(out.contains("30 100"), "pty size 30x100 visible to child: " + out.replace("\r", "\\r").replace("\n", "\\n"));

            int status = JNI.waitFor(pid[0]);
            check(status == 0, "waitFor status=" + status + " pid=" + pid[0]);
            JNI.close(fd);
        }

        // Exec failure path: child must exit non-zero, and closing the master must not throw.
        int[] badPid = new int[1];
        int badFd = JNI.createSubprocess(
            "/nonexistent-shell", "/",
            new String[]{"nonexistent-shell"},
            new String[]{"PATH=/system/bin"},
            badPid, 24, 80, 8, 16);
        check(badFd >= 0, "exec-failure createSubprocess fd=" + badFd);
        if (badFd >= 0) {
            readUntil(badFd, "JNI_READY", 500);
            int badStatus = JNI.waitFor(badPid[0]);
            check(badStatus != 0, "exec failure reported status=" + badStatus);
            JNI.close(badFd);
        }

        int after = fdCount();
        check(after - before <= 1, "fd leak: before=" + before + " after=" + after);

        System.out.println(failures == 0
            ? "JNI_BEHAVIOR_PASS"
            : "JNI_BEHAVIOR_FAIL failures=" + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(boolean condition, String message) {
        if (condition) {
            System.out.println("PASS " + message);
        } else {
            failures++;
            System.out.println("FAIL " + message);
        }
    }

    private static int fdCount() {
        String[] entries = new File("/proc/self/fd").list();
        return entries == null ? -1 : entries.length;
    }

    private static String readUntil(int fd, String token, long timeoutMs) {
        StringBuilder out = new StringBuilder();
        byte[] buffer = new byte[1024];
        long deadline = System.currentTimeMillis() + timeoutMs;
        FileDescriptor fdesc = fileDescriptorFor(fd);
        StructPollfd pollfd = new StructPollfd();
        pollfd.fd = fdesc;
        pollfd.events = (short) OsConstants.POLLIN;
        try {
            while (System.currentTimeMillis() < deadline) {
                pollfd.revents = 0;
                int ready = Os.poll(new StructPollfd[]{pollfd}, 200);
                if (ready <= 0) continue;
                int count = Os.read(fdesc, buffer, 0, buffer.length);
                if (count <= 0) break;
                out.append(new String(buffer, 0, count, StandardCharsets.UTF_8));
                if (out.indexOf(token) >= 0) break;
            }
        } catch (Exception e) {
            out.append("\n[read error: ").append(e).append(']');
        }
        return out.toString();
    }

    private static FileDescriptor fileDescriptorFor(int fd) {
        try {
            FileDescriptor descriptor = new FileDescriptor();
            Field field = FileDescriptor.class.getDeclaredField("descriptor");
            field.setAccessible(true);
            field.setInt(descriptor, fd);
            return descriptor;
        } catch (Exception e) {
            throw new IllegalStateException("cannot wrap fd " + fd, e);
        }
    }

    private JniBehaviorHarness() { }
}