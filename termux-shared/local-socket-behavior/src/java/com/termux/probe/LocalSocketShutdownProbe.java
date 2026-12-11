package com.termux.probe;

import com.termux.shared.jni.models.JniResult;
import com.termux.shared.net.socket.local.LocalSocketManager;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bare-ART probe of a liblocal-socket.so built from the selected source revision.
 * RED closes only; GREEN calls shutdownSocketNative before close.
 */
public final class LocalSocketShutdownProbe {
    private LocalSocketShutdownProbe() {}

    public static void main(String[] args) {
        HarnessReceipt.start("local-socket-behavior");
        if (args.length != 2) {
            System.out.println("PROBE_FAIL: expected <absolute-lib-path> <red|green>");
            System.exit(2);
        }
        final String mode = args[1];
        try {
            System.load(args[0]);
            byte[] abstractName = abstractSocketName(mode);
            JniResult created = LocalSocketManager.createServerSocketNative(
                    "local-socket-behavior", abstractName, 4);
            if (created == null || created.retval != 0 || created.intData < 0) {
                System.out.println("PROBE_FAIL: create retval=" +
                        (created == null ? "null" : created.retval + " errno=" + created.errno));
                System.exit(1);
                return;
            }
            final int fd = created.intData;
            final AtomicReference<JniResult> acceptResult = new AtomicReference<JniResult>();
            Thread blockedAccept = new Thread(new Runnable() {
                @Override public void run() {
                    acceptResult.set(LocalSocketManager.acceptNative("local-socket-behavior", fd));
                }
            }, "blocked-local-socket-accept");
            blockedAccept.setDaemon(true);
            blockedAccept.start();
            Thread.sleep(300L);

            if ("red".equals(mode)) {
                JniResult closed = LocalSocketManager.closeSocketNative("local-socket-behavior", fd);
                if (closed == null || closed.retval != 0) {
                    System.out.println("PROBE_FAIL: close retval=" +
                            (closed == null ? "null" : closed.retval + " errno=" + closed.errno));
                    System.exit(1);
                    return;
                }
                Thread.sleep(700L);
                boolean stayedBlocked = acceptResult.get() == null;
                System.out.println(stayedBlocked
                        ? "ART_RED_WITNESS: accept STILL BLOCKED after close-only"
                        : "ART_RED_MISMATCH: accept returned after close-only");
                System.out.flush();
                System.exit(stayedBlocked ? 0 : 1);
                return;
            }

            if (!"green".equals(mode)) {
                System.out.println("PROBE_FAIL: unknown mode=" + mode);
                System.exit(2);
                return;
            }
            JniResult shutdown = LocalSocketManager.shutdownSocketNative("local-socket-behavior", fd);
            if (shutdown == null || shutdown.retval != 0) {
                System.out.println("PROBE_FAIL: shutdown retval=" +
                        (shutdown == null ? "null" : shutdown.retval + " errno=" + shutdown.errno));
                System.exit(1);
                return;
            }
            blockedAccept.join(5000L);
            JniResult woke = acceptResult.get();
            if (woke == null) {
                System.out.println("ART_GREEN_FAIL: blocked accept did not return within 5s");
                System.exit(1);
                return;
            }
            System.out.println("blocked accept returned: retval=" + woke.retval + " errno=" + woke.errno);
            JniResult repeated = LocalSocketManager.acceptNative("local-socket-behavior", fd);
            System.out.println("repeat accept: retval=" + repeated.retval + " errno=" + repeated.errno);
            JniResult closed = LocalSocketManager.closeSocketNative("local-socket-behavior", fd);
            boolean ok = woke.retval == -1 && woke.errno == 22 &&
                    repeated.retval == -1 && repeated.errno == 22 && closed != null && closed.retval == 0;
            System.out.println(ok
                    ? "ART_GREEN_WITNESS: shutdown woke accept with EINVAL; repeated accept also exits"
                    : "ART_GREEN_FAIL: unexpected native result");
            System.out.flush();
            System.exit(ok ? 0 : 1);
        } catch (Throwable error) {
            System.out.println("PROBE_ERROR=" + error);
            error.printStackTrace(System.out);
            System.out.flush();
            System.exit(2);
        }
    }

    private static byte[] abstractSocketName(String mode) {
        byte[] suffix = ("local-socket-behavior-" + mode + "-" +
                androidPidlessUnique()).getBytes(StandardCharsets.US_ASCII);
        byte[] name = new byte[suffix.length + 1];
        name[0] = 0;
        System.arraycopy(suffix, 0, name, 1, suffix.length);
        return name;
    }

    private static String androidPidlessUnique() {
        return Long.toHexString(System.nanoTime());
    }
}
