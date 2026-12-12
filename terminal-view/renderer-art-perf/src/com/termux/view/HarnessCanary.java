package com.termux.view;

import android.os.Process;

/** Confirms that app_process loaded this read-only DEX and entered Java main. */
public final class HarnessCanary {
    private HarnessCanary() { }
    public static void main(String[] args) {
        String name = args.length == 0 ? "unknown" : args[0];
        HarnessReceipt.start("canary");
        System.out.println("HARNESS_CANARY_MAIN_REACHED | harness=" + name + " | uid=" + Process.myUid());
        System.out.flush();
        System.exit(0);
    }
}
