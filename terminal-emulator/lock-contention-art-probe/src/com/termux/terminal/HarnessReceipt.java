package com.termux.terminal;

import android.os.Build;
import android.os.Process;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/** Mirrors probe output into a per-run file because app_process stdout is not reliable. */
public final class HarnessReceipt {
    private HarnessReceipt() { }

    public static void start(String name) {
        String path = System.getProperty("termux.harness.receipt");
        if (path == null || path.length() == 0) throw new IllegalStateException("receipt property missing");
        try {
            FileOutputStream receipt = new FileOutputStream(path, false);
            String preload = System.getenv("LD_PRELOAD");
            String header = "ART_RECEIPT_BEGIN | name=" + name + " | uid=" + Process.myUid()
                + " | android_version=" + Build.VERSION.RELEASE + " | sdk=" + Build.VERSION.SDK_INT
                + " | ANDROID_DATA=" + System.getenv("ANDROID_DATA")
                + " | dalvik-cache=" + System.getenv("ANDROID_DATA") + "/dalvik-cache"
                + " | TMPDIR=" + System.getenv("TMPDIR")
                + " | java.io.tmpdir=" + System.getProperty("java.io.tmpdir")
                + " | LD_PRELOAD=" + (preload == null ? "<unset>" : "PRESENT");
            receipt.write((header + "\n").getBytes(StandardCharsets.UTF_8));
            receipt.flush();
            System.setOut(new PrintStream(new TeeOutputStream(System.out, receipt), true, "UTF-8"));
            System.setErr(new PrintStream(new TeeOutputStream(System.err, receipt), true, "UTF-8"));
        } catch (IOException failure) {
            throw new IllegalStateException("cannot open ART receipt " + path, failure);
        }
    }

    private static final class TeeOutputStream extends OutputStream {
        private final OutputStream console;
        private final OutputStream receipt;
        TeeOutputStream(OutputStream console, OutputStream receipt) {
            this.console = console;
            this.receipt = receipt;
        }
        @Override public synchronized void write(int value) throws IOException {
            console.write(value);
            receipt.write(value);
        }
        @Override public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
            console.write(bytes, offset, length);
            receipt.write(bytes, offset, length);
        }
        @Override public synchronized void flush() throws IOException {
            console.flush();
            receipt.flush();
        }
    }
}
