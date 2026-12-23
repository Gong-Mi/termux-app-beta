package com.termux.shared.shell.command.runner.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.system.Os;
import android.system.OsConstants;

import com.termux.shared.shell.command.ExecutionCommand;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Covers closing unused stdin before waiting and retaining the executing-state snapshot
 * before killIfExecuting marks the command failed. No Runtime.exec child process is launched;
 * executeInner and killIfExecuting are exercised with a controlled Process substitute.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, shadows = AppShellStdinAndKillTest.RecordingOs.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class AppShellStdinAndKillTest {

    @Implements(Os.class)
    public static class RecordingOs {
        static int killCalls;
        static int lastPid;
        static int lastSignal;

        static void reset() {
            killCalls = 0;
            lastPid = 0;
            lastSignal = 0;
        }

        @Implementation
        protected static void kill(int pid, int signal) {
            killCalls++;
            lastPid = pid;
            lastSignal = signal;
        }
    }

    private static final class CloseTrackingOutputStream extends ByteArrayOutputStream {
        boolean closed;

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class ControlledProcess extends Process {
        // ShellUtils.getPid reads this field reflectively. It is a synthetic PID and is never
        // passed to the host kernel; the Robolectric shadow records Os.kill instead.
        private final int pid;
        final CloseTrackingOutputStream stdin = new CloseTrackingOutputStream();
        boolean stdinWasClosedWhenWaitBegan;
        int destroyCalls;

        ControlledProcess(int pid) {
            this.pid = pid;
        }

        @Override public OutputStream getOutputStream() { return stdin; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }

        @Override
        public int waitFor() {
            stdinWasClosedWhenWaitBegan = stdin.closed;
            return 0;
        }

        @Override public int exitValue() { return 0; }
        @Override public void destroy() { destroyCalls++; }
    }

    private static final class NoPidProcess extends Process {
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return 0; }
        @Override public int exitValue() { return 0; }
        @Override public void destroy() { }
    }

    @Before
    public void resetOsRecorder() {
        RecordingOs.reset();
    }

    private static Context contextWithTestString() {
        Context base = RuntimeEnvironment.getApplication();
        Resources baseResources = base.getResources();
        Resources testResources = new Resources(baseResources.getAssets(), baseResources.getDisplayMetrics(),
            baseResources.getConfiguration()) {
            @Override
            public String getString(int resourceId) {
                return "test error message";
            }
        };
        return new ContextWrapper(base) {
            @Override
            public Resources getResources() {
                return testResources;
            }
        };
    }

    private static AppShell newAppShell(Process process, ExecutionCommand command) throws Exception {
        Constructor<AppShell> constructor = AppShell.class.getDeclaredConstructor(
            Process.class, ExecutionCommand.class, AppShell.AppShellClient.class);
        constructor.setAccessible(true);
        return constructor.newInstance(process, command, null);
    }

    @Test
    public void commandWithoutStdinClosesPipeBeforeWaitingForChild() throws Exception {
        ControlledProcess process = new ControlledProcess(73101);
        ExecutionCommand command = new ExecutionCommand();
        command.setState(ExecutionCommand.ExecutionState.EXECUTING);
        AppShell appShell = newAppShell(process, command);

        Method executeInner = AppShell.class.getDeclaredMethod("executeInner", Context.class);
        executeInner.setAccessible(true);
        executeInner.invoke(appShell, contextWithTestString());

        assertTrue("STDIN must be closed before waitFor can block on the child", process.stdinWasClosedWhenWaitBegan);
        assertEquals("the controlled child must be cleaned up", 1, process.destroyCalls);
    }

    @Test
    public void killIfExecutingUsesStateCapturedBeforeMarkingFailure() throws Exception {
        Context context = contextWithTestString();
        ControlledProcess executingProcess = new ControlledProcess(73102);
        ExecutionCommand executingCommand = new ExecutionCommand();
        executingCommand.setState(ExecutionCommand.ExecutionState.EXECUTING);

        newAppShell(executingProcess, executingCommand).killIfExecuting(context, false);

        assertTrue("killIfExecuting must mark the command failed", executingCommand.isStateFailed());
        assertEquals("a command that was executing must still receive SIGKILL after failure state is set",
            1, RecordingOs.killCalls);
        assertEquals("kill must target the controlled process PID", 73102, RecordingOs.lastPid);
        assertEquals("kill must use SIGKILL", OsConstants.SIGKILL, RecordingOs.lastSignal);

        int callsAfterExecutingCommand = RecordingOs.killCalls;
        ControlledProcess preExecutionProcess = new ControlledProcess(73103);
        ExecutionCommand preExecutionCommand = new ExecutionCommand();
        newAppShell(preExecutionProcess, preExecutionCommand).killIfExecuting(context, false);
        assertEquals("a command not previously executing must not be killed", callsAfterExecutingCommand,
            RecordingOs.killCalls);
    }

    @Test
    public void killDoesNotSignalWhenPidCannotBeRead() throws Exception {
        NoPidProcess process = new NoPidProcess();
        assertEquals("the controlled process must trigger the documented reflection fallback",
            -1, com.termux.shared.shell.ShellUtils.getPid(process));
        AppShell appShell = newAppShell(process, new ExecutionCommand());

        appShell.kill();

        assertEquals("PID lookup failure must not signal the process group or other processes",
            0, RecordingOs.killCalls);
    }
}
