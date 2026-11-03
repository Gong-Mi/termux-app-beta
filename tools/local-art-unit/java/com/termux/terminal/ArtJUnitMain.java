package com.termux.terminal;

import android.os.Looper;
import org.junit.runner.JUnitCore;

/** JUnitCore entry that prepares a main Looper first (bare app_process64 has none). */
public final class ArtJUnitMain {
    public static void main(String[] args) {
        if (Looper.getMainLooper() == null) {
            try { Looper.prepareMainLooper(); }
            catch (Throwable t) {
                try { Looper.prepare(); } catch (Throwable t2) { throw t; }
            }
        }
        JUnitCore.main(args);
    }
}
