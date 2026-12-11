package com.termux.probe;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Process;

import com.termux.shared.errors.Error;
import com.termux.shared.logger.Logger;
import com.termux.shared.net.socket.local.LocalClientSocket;
import com.termux.shared.net.socket.local.LocalServerSocket;
import com.termux.shared.net.socket.local.LocalSocketManager;
import com.termux.shared.shell.am.AmSocketServerRunConfig;
import com.termux.shared.termux.shell.am.TermuxAmSocketServer;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Executes the production Java am/local-socket path in Android's ART runtime. */
public final class AmSocketArtProbe {
    private static final String COMMAND = "to-intent-uri -a android.intent.action.VIEW";
    private static final long WAIT_MILLIS = 15000L;
    private static final AtomicInteger ACCEPTED = new AtomicInteger();
    private static final AtomicInteger COMPLETED = new AtomicInteger();
    private static final AtomicReference<Throwable> UNCAUGHT = new AtomicReference<>();
    private static final List<String> CALLBACK_ERRORS = Collections.synchronizedList(new ArrayList<String>());
    private static String socketName;

    private AmSocketArtProbe() {}

    public static void main(String[] args) {
        HarnessReceipt.start("am-socket-art-behavior");
        int exit = 1;
        try {
            require(args.length == 2, "usage: AmSocketArtProbe <absolute-liblocal-socket.so> <absolute-libam-socket-client.so>");
            System.load(args[0]);
            System.load(args[1]);
            Field loaded = LocalSocketManager.class.getDeclaredField("localSocketLibraryLoaded");
            loaded.setAccessible(true);
            loaded.setBoolean(null, true);
            System.out.println("NATIVE_LIBRARIES_LOADED_BY_ABSOLUTE_PATH=true");
            runProbe();
            exit = 0;
        } catch (Throwable t) {
            System.err.println("PROBE_EXCEPTION: " + t);
            t.printStackTrace(System.err);
            System.out.println("PROBE_FAIL: " + t.getMessage());
        }
        System.out.flush();
        System.err.flush();
        // app_process can start binder threads after main returns. Exit explicitly after the receipt.
        Runtime.getRuntime().halt(exit);
    }

    private static void runProbe() throws Exception {
        Logger.setLogLevel(null, Logger.LOG_LEVEL_OFF);
        Intent directIntent = new Intent();
        directIntent.setAction("android.intent.action.VIEW");
        System.out.println("DIRECT_INTENT_URI=" + directIntent.toUri(Intent.URI_INTENT_SCHEME));
        final int baseline = socketDescriptorTargets().size();
        final ProbeApplication context = new ProbeApplication();
        final RecordingTermuxAmClient callback = new RecordingTermuxAmClient();
        socketName = "termux-am-art-" + Process.myPid() + "-" + System.nanoTime();
        AmSocketServerRunConfig config = new AmSocketServerRunConfig(
            "AmSocketArtProbe", "\0" + socketName, callback);
        config.setCheckDisplayOverAppsPermission(false);
        config.setReceiveTimeout(5000);
        config.setSendTimeout(5000);
        config.setDeadline(12000L);
        config.setBacklog(4);

        require(config.isAbstractNamespaceSocket(), "RunConfig did not select abstract namespace");
        require(config.getPath().charAt(0) == '\0', "abstract socket path is missing its leading NUL");
        require(context.getApplicationInfo().uid == Process.myUid(), "Context uid does not match app_process uid");
        System.out.println("RUNTIME=app_process64 uid=" + Process.myUid());
        System.out.println("SOCKET_NAMESPACE=ABSTRACT name=" + socketName +
            " connector=JNI-full-sockaddr-un-length; request-response=JNI; server-processing=Java");
        System.out.println("SOCKET_FD_BASELINE=" + baseline + " targets=" + socketDescriptorTargets());

        final LocalSocketManager manager = new LocalSocketManager(context, config);
        System.out.println("CLIENT_PATH=production LocalSocketManager + AmSocketServer; test_adapter=none");
        Error startError = manager.start();
        if (startError != null) {
            throw new IllegalStateException("LocalSocketManager.start failed: " + startError.getMinimalErrorString());
        }
        boolean managerStarted = true;
        try {
            awaitSocketCount(baseline + 1, "server abstract listener open");
            System.out.println("SERVER_STARTED=true server_fd=" + config.getFD() +
                " listener_alive=" + listenerThread(manager).isAlive());

            byte[] firstWire = transactAndRead(COMMAND);
            awaitCompleted(1);
            System.out.println("FIRST_RESPONSE_BYTES=" + firstWire.length + " callback_errors=" + CALLBACK_ERRORS);
            if (firstWire.length == 0) {
                require(CALLBACK_ERRORS.toString().contains("Error Code**: `208`"),
                    "empty response did not include the expected nested error code 208: " + CALLBACK_ERRORS);
                System.out.println("RED | complete am response | error_code=208 response_bytes=0 callback_errors=" + CALLBACK_ERRORS);
                throw new IllegalStateException("complete am response proof failed: error_code=208 response_bytes=0");
            }
            Response first = Response.parse(firstWire);
            require(first.exitCode.equals("0"), "am exit code was " + first.exitCode + "; response=" + first.describe());
            require(first.stdout.contains("intent:"), "am stdout missing intent URI: " + first.describe());
            require(first.stderr.isEmpty(), "am stderr was not empty: " + first.describe());
            awaitCompleted(1);
            awaitSocketCount(baseline + 1, "first client closed; listener is the only probe socket");
            requireNoUncaught();
            System.out.println("PASS | complete am response | exit_code=" + first.exitCode +
                " stdout=\"" + escape(first.stdout) + "\" stderr=\"" + escape(first.stderr) +
                "\" bytes=" + firstWire.length + " eof=true");
            System.out.println("FD_AFTER_ROUND_1=" + socketDescriptorTargets());

            sendThenClose(COMMAND);
            awaitCompleted(2);
            awaitWriteFailure();
            require(listenerThread(manager).isAlive(), "listener thread exited after peer closed before response");
            requireNoUncaught();
            awaitSocketCount(baseline + 1, "early-close client descriptors released");
            System.out.println("PASS | early-close write failure | callback returned; listener_alive=true; write_error=\"" +
                escape(findWriteFailure()) + "\"");
            System.out.println("FD_AFTER_ROUND_2=" + socketDescriptorTargets());

            byte[] thirdWire = transactAndRead(COMMAND);
            Response third = Response.parse(thirdWire);
            require(third.exitCode.equals("0") && third.stdout.contains("intent:") && third.stderr.isEmpty(),
                "post-failure am response was incomplete: " + third.describe());
            awaitCompleted(3);
            awaitSocketCount(baseline + 1, "third client closed; listener remains open");
            require(listenerThread(manager).isAlive(), "listener thread exited before third client completed");
            requireNoUncaught();
            System.out.println("PASS | next client after early close | exit_code=" + third.exitCode +
                " stdout=\"" + escape(third.stdout) + "\" bytes=" + thirdWire.length);
            System.out.println("FD_AFTER_ROUND_3=" + socketDescriptorTargets());
        } finally {
            if (managerStarted) {
                Error stopError = manager.stop();
                if (stopError != null) {
                    throw new IllegalStateException("LocalSocketManager.stop failed: " + stopError.getMinimalErrorString());
                }
            }
        }

        awaitSocketCount(baseline, "server stopped and listener fd released");
        requireNoUncaught();
        System.out.println("PASS | socket descriptors return to baseline | baseline=" + baseline +
            " final=" + socketDescriptorTargets().size() + " targets=" + socketDescriptorTargets());
        System.out.println("AM_SOCKET_ART_BEHAVIOR_PASS");
    }

    private static byte[] transactAndRead(String command) throws IOException {
        return nativeExchange(socketName, command);
    }

    private static void sendThenClose(String command) throws IOException {
        nativeSendThenClose(socketName, command);
    }

    private static native byte[] nativeExchange(String name, String request) throws IOException;
    private static native void nativeSendThenClose(String name, String request) throws IOException;

    private static void awaitCompleted(final int expected) throws Exception {
        await(new Condition() {
            @Override public boolean ready() { return COMPLETED.get() >= expected; }
        }, "accepted-client callback completion count >= " + expected);
    }

    private static void awaitWriteFailure() throws Exception {
        await(new Condition() {
            @Override public boolean ready() { return findWriteFailure() != null; }
        }, "send-error callback after early peer close");
    }

    private static void awaitSocketCount(final int expected, String label) throws Exception {
        await(new Condition() {
            @Override public boolean ready() throws Exception {
                return socketDescriptorTargets().size() == expected;
            }
        }, label + " (expected socket fds=" + expected + ")");
    }

    private static void await(Condition condition, String label) throws Exception {
        long deadline = System.nanoTime() + WAIT_MILLIS * 1000000L;
        while (System.nanoTime() < deadline) {
            if (condition.ready()) return;
            if (UNCAUGHT.get() != null) {
                throw new IllegalStateException("uncaught server/callback exception while waiting for " + label, UNCAUGHT.get());
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for " + label, e);
            }
        }
        throw new IllegalStateException("timed out waiting for " + label + "; completed=" + COMPLETED.get() +
            "; socket_fds=" + socketDescriptorTargets() + "; errors=" + CALLBACK_ERRORS);
    }

    private static List<String> socketDescriptorTargets() throws IOException {
        File fdDirectory = new File("/proc/self/fd");
        String[] descriptors = fdDirectory.list();
        if (descriptors == null) throw new IOException("cannot list /proc/self/fd");
        List<String> sockets = new ArrayList<>();
        for (String descriptor : descriptors) {
            Path path = Paths.get("/proc/self/fd", descriptor);
            try {
                String target = Files.readSymbolicLink(path).toString();
                if (target.startsWith("socket:[")) sockets.add(descriptor + "=" + target);
            } catch (IOException ignored) {
                // A descriptor can close between list() and readlink(); the next poll re-reads it.
            }
        }
        Collections.sort(sockets);
        return sockets;
    }

    private static Thread listenerThread(LocalSocketManager manager) throws Exception {
        Field field = LocalServerSocket.class.getDeclaredField("mClientSocketListener");
        field.setAccessible(true);
        return (Thread) field.get(manager.getServerSocket());
    }

    private static String findWriteFailure() {
        synchronized (CALLBACK_ERRORS) {
            for (String message : CALLBACK_ERRORS) {
                if (message != null && message.contains("Send data to") &&
                    message.contains("socket output stream failed")) return message;
            }
        }
        return null;
    }

    private static void requireNoUncaught() {
        Throwable uncaught = UNCAUGHT.get();
        if (uncaught != null) throw new IllegalStateException("server/callback thread threw", uncaught);
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\0", "\\0")
            .replace("\r", "\\r").replace("\n", "\\n");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private interface Condition {
        boolean ready() throws Exception;
    }

    private static final class Response {
        final String exitCode;
        final String stdout;
        final String stderr;

        Response(String exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        static Response parse(byte[] bytes) {
            String wire = new String(bytes, StandardCharsets.UTF_8);
            int first = wire.indexOf('\0');
            int second = first < 0 ? -1 : wire.indexOf('\0', first + 1);
            if (first <= 0 || second < 0 || wire.indexOf('\0', second + 1) >= 0) {
                throw new IllegalStateException("invalid am response framing; wire=\"" + escape(wire) + "\"");
            }
            return new Response(wire.substring(0, first), wire.substring(first + 1, second),
                wire.substring(second + 1));
        }

        String describe() {
            return "exit_code=\"" + escape(exitCode) + "\" stdout=\"" + escape(stdout) +
                "\" stderr=\"" + escape(stderr) + "\"";
        }
    }

    private static final class ProbeApplication extends Application {
        private final ApplicationInfo applicationInfo = new ApplicationInfo();
        private final PackageManager packageManager = new ProbePackageManager();

        ProbeApplication() {
            applicationInfo.uid = Process.myUid();
            applicationInfo.packageName = "com.termux";
        }

        @Override public Context getApplicationContext() { return this; }
        @Override public ApplicationInfo getApplicationInfo() { return applicationInfo; }
        @Override public PackageManager getPackageManager() { return packageManager; }
        @Override public Object getSystemService(String name) { return null; }
        @Override public String getPackageName() { return "com.termux"; }
    }

    private static final class RecordingTermuxAmClient extends TermuxAmSocketServer.TermuxAmSocketServerClient {
        @Override
        public Thread.UncaughtExceptionHandler getLocalSocketManagerClientThreadUEH(LocalSocketManager manager) {
            return new Thread.UncaughtExceptionHandler() {
                @Override public void uncaughtException(Thread thread, Throwable error) {
                    UNCAUGHT.compareAndSet(null, error);
                    System.out.println("UNCAUGHT_THREAD_EXCEPTION: " + thread.getName() + ": " + error);
                }
            };
        }

        @Override
        public void onClientAccepted(LocalSocketManager manager, LocalClientSocket clientSocket) {
            ACCEPTED.incrementAndGet();
            try {
                // The production Termux client delegates to AmSocketServerClient, which reads the
                // command, runs termux-am-library's Am implementation, writes the framed response,
                // and closes the production LocalClientSocket.
                super.onClientAccepted(manager, clientSocket);
            } catch (RuntimeException e) {
                UNCAUGHT.compareAndSet(null, e);
                throw e;
            } catch (java.lang.Error e) {
                UNCAUGHT.compareAndSet(null, e);
                throw e;
            } finally {
                COMPLETED.incrementAndGet();
            }
        }

        @Override
        public void onError(LocalSocketManager manager, LocalClientSocket clientSocket, Error error) {
            CALLBACK_ERRORS.add(error == null ? null : "code=" + error.getCode() + " " + error.getMessage());
        }
    }
}
