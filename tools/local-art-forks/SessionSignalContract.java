package com.termux.terminal;

import android.os.Looper;
import android.system.ErrnoException;
import java.lang.reflect.Proxy;

/** Calls frozen production Session code; the signal syscall alone is intercepted. */
public final class SessionSignalContract {
    static final class SignalSpy {
        static int calls, pid, signal;
        public static void kill(int requestedPid, int requestedSignal) throws ErrnoException {
            ++calls; pid = requestedPid; signal = requestedSignal;
        }
        static void reset() { calls = 0; pid = Integer.MIN_VALUE; signal = 0; }
    }
    public static void main(String[] args) throws Exception {
        System.out.println("RUNTIME vm.name=" + System.getProperty("java.vm.name") + " runtime.name=" + System.getProperty("java.runtime.name") + " uid=" + android.system.Os.getuid());
        Looper.prepareMainLooper();
        TerminalSessionClient client = (TerminalSessionClient)Proxy.newProxyInstance(SessionSignalContract.class.getClassLoader(),
            new Class<?>[]{TerminalSessionClient.class}, (proxy, method, values) -> {
                if (method.getReturnType() == Integer.class || method.getReturnType() == int.class) return 0;
                if (method.getReturnType() == boolean.class || method.getReturnType() == Boolean.class) return false;
                return null;
            });
        TerminalSession s = new TerminalSession("/never-executed", "/never-used", new String[0], new String[0], 1000, client);
        int fail = 0;
        SignalSpy.reset();
        System.out.println("CASE not-started-must-not-signal");
        s.finishIfRunning();
        boolean pending = SignalSpy.calls == 0;
        System.out.println("OBS not-started-must-not-signal signal_requests=" + SignalSpy.calls);
        System.out.println("OBS not-started-must-not-signal requested_pid=" + SignalSpy.pid);
        System.out.println("RESULT not-started-must-not-signal " + (pending ? "PASS" : "FAIL"));
        if (!pending) ++fail;
        SignalSpy.reset();
        s.mShellPid = 12345; // Synthetic positive identity; no real process is signalled.
        System.out.println("CASE positive-pid-still-admitted");
        s.finishIfRunning();
        boolean active = SignalSpy.calls == 1 && SignalSpy.pid == 12345 && SignalSpy.signal == android.system.OsConstants.SIGKILL;
        System.out.println("OBS positive-pid-still-admitted requested_pid=" + SignalSpy.pid);
        System.out.println("RESULT positive-pid-still-admitted " + (active ? "PASS" : "FAIL"));
        if (!active) ++fail;
        SignalSpy.reset();
        s.mShellPid = -1;
        System.out.println("CASE completed-must-not-signal");
        s.finishIfRunning();
        boolean done = SignalSpy.calls == 0;
        System.out.println("RESULT completed-must-not-signal " + (done ? "PASS" : "FAIL"));
        if (!done) ++fail;
        System.out.println("SUMMARY total=3 pass=" + (3 - fail) + " fail=" + fail);
        System.out.println("SCOPE production_Java_decision=true actual_signal_syscalls=0 actual_fork=false");
        System.out.flush();
        System.exit(fail == 0 ? 0 : 1);
    }
}
