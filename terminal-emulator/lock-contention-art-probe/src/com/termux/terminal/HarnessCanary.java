package com.termux.terminal;

import android.os.Process;

/** Confirms that app_process loaded the packaged DEX and entered Java main. */
public final class HarnessCanary {
    private HarnessCanary() { }
    public static void main(String[] args) {
        String name = args.length == 0 ? "unknown" : args[0];
        HarnessReceipt.start("canary");
        System.out.println("HARNESS_CANARY_MAIN_REACHED | harness=" + name + " | uid=" + Process.myUid());
        System.exit(0);
    }
}
