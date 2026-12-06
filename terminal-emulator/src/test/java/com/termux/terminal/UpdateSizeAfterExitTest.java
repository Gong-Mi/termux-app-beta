package com.termux.terminal;

import junit.framework.TestCase;

import java.lang.reflect.Field;

/** Regression: updateSize() must not touch the PTY once the process has exited / fd is gone. */
public class UpdateSizeAfterExitTest extends TestCase {

    private static final class Output extends TerminalOutput {
        public void write(byte[] d, int o, int n) { }
        public void titleChanged(String a, String b) { }
        public void onCopyTextToClipboard(String t) { }
        public void onPasteTextFromClipboard() { }
        public void onBell() { }
        public void onColorsChanged() { }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = TerminalSession.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    public void testUpdateSizeAfterProcessExitDoesNotTouchFd() throws Exception {
        // Unsafe allocation keeps the session away from native process startup; the guard
        // under test only reads mEmulator / mProcessExited / mTerminalFileDescriptor.
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeType.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        TerminalSession session = (TerminalSession) unsafeType.getMethod("allocateInstance", Class.class)
            .invoke(unsafe, TerminalSession.class);

        set(session, "mEmulator", new TerminalEmulator(new Output(), 80, 24, 8, 16, 100, null));
        set(session, "mProcessExited", true);
        set(session, "mTerminalFileDescriptor", -1);

        // Pre-fix this called JNI.setPtyWindowSize(-1, ...) unconditionally, which either
        // throws (no native lib on the JVM) or would ioctl a closed/reused fd on device.
        session.updateSize(80, 24, 8, 16);
    }
}