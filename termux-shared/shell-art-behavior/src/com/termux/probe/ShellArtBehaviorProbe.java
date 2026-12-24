package com.termux.probe;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.os.Looper;
import android.os.Process;

import com.termux.shared.shell.StreamGobbler;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.IShellEnvironment;
import com.termux.shared.shell.command.runner.app.AppShell;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Real ART AOT(everything)+JIT probe for AppShell and StreamGobbler. */
public final class ShellArtBehaviorProbe {
    private ShellArtBehaviorProbe() { }

    public static void main(String[] args) {
        HarnessReceipt.start("shell-art-behavior");
        int failures = 0;
        try {
            if (args.length != 1) throw new IllegalArgumentException("expected <scratch-cwd>");
            if (Looper.myLooper() == null) Looper.prepareMainLooper();
            File cwd = new File(args[0]);
            if (!cwd.isDirectory()) throw new IllegalArgumentException("cwd missing: " + cwd);

            boolean odexMapped = isOdexMapped("classes.odex");
            int pipesBefore = countFdsByPrefix("pipe:");
            System.out.println("META | uid=" + Process.myUid() + " pid=" + Process.myPid() +
                " aot_odex_mapped=" + odexMapped + " pipes_before=" + pipesBefore);
            if (!odexMapped) {
                failures++;
                System.out.println("FAIL | aot_odex_mapped | classes.odex not mapped r-xp");
            }

            Context ctx = new StubContext();
            IShellEnvironment env = new StubShellEnv(cwd.getAbsolutePath());

            if (!testAppShellSync(ctx, env)) failures++;
            if (!testAppShellStdinAndExitCode(ctx, env)) failures++;
            if (!testAppShellAsyncKill(ctx, env)) failures++;
            if (!testStreamGobblerSuspendResume()) failures++;
            if (!testStreamGobblerInterruptWhileSuspended()) failures++;

            // Trigger GC/finalizers briefly in case ProcessImpl reaper/fds are awaiting finalization
            System.gc();
            Thread.sleep(100);
            int pipesAfter = countFdsByPrefix("pipe:");
            boolean fdOk = pipesAfter <= pipesBefore;
            if (!fdOk) {
                failures++;
            }
            System.out.println((fdOk ? "PASS" : "FAIL") + " | pipe_fd_stability | pipes_before=" + pipesBefore + " pipes_after=" + pipesAfter);

            if (failures == 0) {
                System.out.println("SHELL_ART_BEHAVIOR_PASS");
            } else {
                System.out.println("SHELL_ART_BEHAVIOR_FAIL | failures=" + failures);
            }
            System.out.flush();
            System.exit(failures == 0 ? 0 : 1);
        } catch (Throwable t) {
            System.out.println("FAIL | uncaught | " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(2);
        }
    }

    private static boolean testAppShellSync(Context ctx, IShellEnvironment env) {
        ExecutionCommand cmd = new ExecutionCommand(1, "/system/bin/sh",
            new String[]{"-c", "echo hello_art_shell; echo err_art >&2; exit 0"},
            null, env.getDefaultWorkingDirectoryPath(), ExecutionCommand.Runner.APP_SHELL.getName(), false);
        AppShell shell = AppShell.execute(ctx, cmd, null, env, null, true);
        boolean ok = shell != null
            && cmd.isSuccessful()
            && Integer.valueOf(0).equals(cmd.resultData.exitCode)
            && cmd.resultData.stdout.toString().contains("hello_art_shell")
            && cmd.resultData.stderr.toString().contains("err_art");
        System.out.println((ok ? "PASS" : "FAIL") + " | app_shell_sync | successful=" + cmd.isSuccessful() +
            " exit=" + cmd.resultData.exitCode + " stdout_len=" + cmd.resultData.stdout.length());
        return ok;
    }

    private static boolean testAppShellStdinAndExitCode(Context ctx, IShellEnvironment env) {
        ExecutionCommand cmd = new ExecutionCommand(2, "/system/bin/sh",
            new String[]{"-c", "cat; exit 7"},
            "stdin_payload_line1\nstdin_payload_line2\n",
            env.getDefaultWorkingDirectoryPath(), ExecutionCommand.Runner.APP_SHELL.getName(), false);
        AppShell shell = AppShell.execute(ctx, cmd, null, env, null, true);
        String out = cmd.resultData.stdout.toString();
        boolean ok = shell != null
            && Integer.valueOf(7).equals(cmd.resultData.exitCode)
            && out.contains("stdin_payload_line1")
            && out.contains("stdin_payload_line2");
        System.out.println((ok ? "PASS" : "FAIL") + " | app_shell_stdin_exit | exit=" + cmd.resultData.exitCode +
            " has_payload=" + (out.contains("stdin_payload_line1") && out.contains("stdin_payload_line2")));
        return ok;
    }

    private static boolean testAppShellAsyncKill(Context ctx, IShellEnvironment env) throws InterruptedException {
        CountDownLatch exited = new CountDownLatch(1);
        ExecutionCommand cmd = new ExecutionCommand(3, "/system/bin/sh",
            new String[]{"-c", "sleep 30"},
            null, env.getDefaultWorkingDirectoryPath(), ExecutionCommand.Runner.APP_SHELL.getName(), false);
        AppShell shell = AppShell.execute(ctx, cmd, new AppShell.AppShellClient() {
            @Override public void onAppShellExited(AppShell appShell) { exited.countDown(); }
        }, env, null, false);
        if (shell == null) {
            System.out.println("FAIL | app_shell_async_kill | execute returned null");
            return false;
        }
        Thread.sleep(100);
        long t0 = System.nanoTime();
        shell.killIfExecuting(ctx, true);
        boolean reaped = exited.await(4, TimeUnit.SECONDS);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        boolean ok = reaped && cmd.resultData.exitCode != null;
        System.out.println((ok ? "PASS" : "FAIL") + " | app_shell_async_kill | reaped=" + reaped +
            " elapsed_ms=" + ms + " exit=" + cmd.resultData.exitCode);
        return ok;
    }

    private static boolean testStreamGobblerSuspendResume() throws Exception {
        PipedOutputStream pos = new PipedOutputStream();
        PipedInputStream pis = new PipedInputStream(pos, 4096);
        List<String> lines = new ArrayList<>();
        CountDownLatch suspendedLatch = new CountDownLatch(1);
        CountDownLatch closedLatch = new CountDownLatch(1);
        AtomicInteger closeCount = new AtomicInteger(0);

        final StreamGobbler[] holder = new StreamGobbler[1];
        StreamGobbler gobbler = new StreamGobbler("test-pipe", pis, new StreamGobbler.OnLineListener() {
            @Override public void onLine(String line) {
                lines.add(line);
                if ("line1".equals(line)) {
                    holder[0].suspendGobbling();
                    suspendedLatch.countDown();
                }
            }
        }, new StreamGobbler.OnStreamClosedListener() {
            @Override public void onStreamClosed() {
                closeCount.incrementAndGet();
                closedLatch.countDown();
            }
        }, null);
        holder[0] = gobbler;
        gobbler.start();

        pos.write("line1\n".getBytes(StandardCharsets.UTF_8));
        pos.flush();
        boolean suspended = suspendedLatch.await(2, TimeUnit.SECONDS);
        gobbler.waitForSuspend();
        boolean isSusp = gobbler.isSuspended();

        // While suspended, line2 must NOT be consumed by gobbler
        pos.write("line2\n".getBytes(StandardCharsets.UTF_8));
        pos.flush();
        Thread.sleep(150);
        int linesWhileSuspended = lines.size();

        gobbler.resumeGobbling();
        pos.write("line3\n".getBytes(StandardCharsets.UTF_8));
        pos.close();

        boolean closed = closedLatch.await(2, TimeUnit.SECONDS);
        gobbler.join(2_000L);

        boolean ok = suspended && isSusp && linesWhileSuspended == 1
            && lines.size() == 3 && closed && closeCount.get() == 1;
        System.out.println((ok ? "PASS" : "FAIL") + " | gobbler_suspend_resume | suspended=" + suspended +
            " isSusp=" + isSusp + " whileSusp=" + linesWhileSuspended +
            " totalLines=" + lines.size() + " closed=" + closed + " closeCount=" + closeCount.get());
        return ok;
    }

    private static boolean testStreamGobblerInterruptWhileSuspended() throws Exception {
        PipedOutputStream pos = new PipedOutputStream();
        PipedInputStream pis = new PipedInputStream(pos, 4096);
        CountDownLatch suspendedLatch = new CountDownLatch(1);
        CountDownLatch closedLatch = new CountDownLatch(1);

        final StreamGobbler[] holder = new StreamGobbler[1];
        StreamGobbler gobbler = new StreamGobbler("test-intr", pis, new StreamGobbler.OnLineListener() {
            @Override public void onLine(String line) {
                holder[0].suspendGobbling();
                suspendedLatch.countDown();
            }
        }, new StreamGobbler.OnStreamClosedListener() {
            @Override public void onStreamClosed() {
                closedLatch.countDown();
            }
        }, null);
        holder[0] = gobbler;
        gobbler.start();

        pos.write("trigger\n".getBytes(StandardCharsets.UTF_8));
        pos.flush();
        boolean suspended = suspendedLatch.await(2, TimeUnit.SECONDS);
        gobbler.interrupt();
        pos.close();
        gobbler.join(2_000L);
        boolean aliveAfterJoin = gobbler.isAlive();
        boolean closed = closedLatch.await(1, TimeUnit.SECONDS);

        boolean ok = suspended && !aliveAfterJoin && closed;
        System.out.println((ok ? "PASS" : "FAIL") + " | gobbler_interrupt_suspended | suspended=" + suspended +
            " aliveAfterJoin=" + aliveAfterJoin + " closed=" + closed);
        return ok;
    }

    private static boolean isOdexMapped(String name) {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/maps"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains(name) && line.contains("r-xp")) return true;
            }
        } catch (IOException ignored) { }
        return false;
    }

    private static int countFdsByPrefix(String prefix) {
        File[] fds = new File("/proc/self/fd").listFiles();
        if (fds == null) return -1;
        int count = 0;
        for (File fd : fds) {
            try {
                if (android.system.Os.readlink(fd.getAbsolutePath()).startsWith(prefix)) count++;
            } catch (Exception ignored) { }
        }
        return count;
    }

    private static final class StubContext extends ContextWrapper {
        private final Resources mResources;
        @SuppressWarnings("deprecation")
        StubContext() {
            super(null);
            Resources sys = Resources.getSystem();
            mResources = new Resources(sys.getAssets(), sys.getDisplayMetrics(), sys.getConfiguration()) {
                @Override public String getString(int id) { return "res-" + id; }
                @Override public String getString(int id, Object... formatArgs) { return "res-" + id; }
            };
        }
        @Override public String getPackageName() { return "com.termux"; }
        @Override public Resources getResources() { return mResources; }
    }

    private static final class StubShellEnv implements IShellEnvironment {
        private final String mCwd;
        StubShellEnv(String cwd) { mCwd = cwd; }
        @Override public String getDefaultWorkingDirectoryPath() { return mCwd; }
        @Override public String getDefaultBinPath() { return "/system/bin"; }
        @Override public String[] setupShellCommandArguments(String executable, String[] arguments) {
            if (arguments == null) return new String[]{executable};
            String[] out = new String[arguments.length + 1];
            out[0] = executable;
            System.arraycopy(arguments, 0, out, 1, arguments.length);
            return out;
        }
        @Override public HashMap<String, String> setupShellCommandEnvironment(Context ctx, ExecutionCommand cmd) {
            HashMap<String, String> env = new HashMap<>();
            env.put("PATH", "/system/bin");
            env.put("HOME", mCwd);
            return env;
        }
    }
}
