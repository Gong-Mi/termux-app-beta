package com.termux.terminal;

import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Tiny DEX startup canary; success is a named file marker, not stdout or rc=0. */
public final class ArtCanary {
    private ArtCanary() { }

    public static void main(String[] args) {
        String receipt = null;
        for (String arg : args) {
            if (arg.startsWith("receipt=")) receipt = arg.substring("receipt=".length());
        }
        if (receipt == null || receipt.length() == 0) {
            System.err.println("ART_CANARY_ERROR missing receipt path");
            System.exit(21);
            return;
        }
        String body = "TERMUX_ART_CANARY_MAIN_OK\njava=" + System.getProperty("java.vm.name") + " "
            + System.getProperty("java.vm.version") + "\n";
        try (FileOutputStream out = new FileOutputStream(receipt)) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable t) {
            System.err.println("ART_CANARY_ERROR receipt write failed: " + t.getClass().getName() + ": " + t.getMessage());
            t.printStackTrace(System.err);
            System.exit(22);
        }
    }
}
