package com.termux.terminal;

import java.io.FileDescriptor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coordinates the fallible stages of starting a PTY session. The child waiter is
 * deliberately launched before subprocess creation so a later thread-start
 * failure can always terminate and reap a child without blocking the caller.
 */
final class PtyStartupTransaction {

    static class ThreadLauncher {
        Thread create(String name, Runnable task) {
            return new Thread(task, name);
        }

        void start(Thread thread) {
            thread.start();
        }
    }

    interface Operations {
        void startParser();
        int createSubprocess(int[] processId);
        void recordChild(int processId, int masterFd);
        void notifyChildStarted(int processId);
        FileDescriptor wrapMaster(int masterFd);
        FileDescriptor duplicate(FileDescriptor fd);
        void configureNonblocking(FileDescriptor fd);
        void registerStreams(FileDescriptor input, FileDescriptor output);
        Runnable inputReader(FileDescriptor input, int processId);
        Runnable outputWriter(FileDescriptor output, int processId);
        void closeUnregistered(FileDescriptor fd);
        void closeMaster(int masterFd);
        int waitForExit(int processId);
        void processExitObserved(int processId, int status);
        int waitFor(int processId);
        void processReaped(int processId, int status);
        void waitFailed(int processId, Throwable error);
        void startupFailed(Throwable error, int processId);
    }

    private PtyStartupTransaction() { }

    static void start(Operations operations, ThreadLauncher threads) {
        final CountDownLatch childReady = new CountDownLatch(1);
        final AtomicInteger childPid = new AtomicInteger();
        final int[] processId = new int[1];
        int masterFd = -1;
        FileDescriptor input = null;
        FileDescriptor output = null;
        boolean childRecorded = false;
        boolean streamsRegistered = false;

        try {
            // Fail before process creation if either pre-existing worker cannot start.
            operations.startParser();
            Thread waiter = threads.create("TermSessionWaiter[pid=pending]",
                () -> waitForChild(childReady, childPid, operations));
            threads.start(waiter);

            try {
                masterFd = operations.createSubprocess(processId);
            } finally {
                // Native creation may publish the PID before returning/throwing.
                childPid.set(processId[0]);
            }

            int pid = childPid.get();
            if (pid > 0) {
                operations.recordChild(pid, masterFd);
                childRecorded = true;
                waiter.setName("TermSessionWaiter[pid=" + pid + "]");
                // Preserve the existing callback for every reported child PID,
                // even if the master descriptor is invalid and startup must fail.
                operations.notifyChildStarted(pid);
            }
            if (pid <= 0 || masterFd < 0) {
                throw new IllegalStateException("PTY subprocess creation returned invalid process or descriptor");
            }

            FileDescriptor wrappedMaster = operations.wrapMaster(masterFd);
            input = operations.duplicate(wrappedMaster);
            output = operations.duplicate(wrappedMaster);
            operations.configureNonblocking(input);
            operations.configureNonblocking(output);

            // Transfer the pair to the close gate before either worker can enter I/O.
            operations.registerStreams(input, output);
            streamsRegistered = true;

            Thread reader = threads.create("TermSessionInputReader[pid=" + pid + "]",
                operations.inputReader(input, pid));
            threads.start(reader);
            Thread writer = threads.create("TermSessionOutputWriter[pid=" + pid + "]",
                operations.outputWriter(output, pid));
            threads.start(writer);
        } catch (Throwable failure) {
            int pid = childPid.get();
            if (pid <= 0) pid = processId[0];

            // A native spawn can fail after it has assigned a PID. Preserve that
            // ownership even if the master descriptor was not returned.
            if (pid > 0 && !childRecorded) {
                try {
                    operations.recordChild(pid, masterFd);
                    childRecorded = true;
                } catch (Throwable cleanupError) {
                    addSuppressed(failure, cleanupError);
                }
            }

            if (!streamsRegistered) {
                closeUnregistered(operations, input, failure);
                closeUnregistered(operations, output, failure);
            }
            if (masterFd >= 0 && !childRecorded) {
                try {
                    operations.closeMaster(masterFd);
                } catch (Throwable cleanupError) {
                    addSuppressed(failure, cleanupError);
                }
            }

            childPid.set(pid);
            // Publish failure and request termination before the waiter can publish
            // an immediate exit as a normal completion. The waiter itself remains
            // independent and is never joined or waited for on this caller.
            try {
                operations.startupFailed(failure, pid);
            } catch (Throwable cleanupError) {
                addSuppressed(failure, cleanupError);
            } finally {
                childReady.countDown();
            }
            rethrow(failure);
        } finally {
            // A no-child startup failure lets the waiting thread exit; a real child
            // is waited/reaped exactly once by the same background owner.
            childReady.countDown();
        }
    }

    private static void closeUnregistered(Operations operations, FileDescriptor fd, Throwable failure) {
        if (fd == null) return;
        try {
            operations.closeUnregistered(fd);
        } catch (Throwable cleanupError) {
            addSuppressed(failure, cleanupError);
        }
    }

    private static void waitForChild(CountDownLatch childReady, AtomicInteger childPid, Operations operations) {
        boolean interrupted = false;
        while (true) {
            try {
                childReady.await();
                break;
            } catch (InterruptedException ignored) {
                // Do not let interruption abandon a child that this thread owns.
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();

        int pid = childPid.get();
        if (pid <= 0) return;

        final int observedStatus;
        try {
            observedStatus = operations.waitForExit(pid);
        } catch (Throwable waitError) {
            operations.waitFailed(pid, waitError);
            return;
        }

        Throwable callbackError = null;
        try {
            operations.processExitObserved(pid, observedStatus);
        } catch (Throwable error) {
            callbackError = error;
        }

        final int reapedStatus;
        try {
            // Always perform the sole reap after a successful observation, even if
            // publishing the observation callback itself failed.
            reapedStatus = operations.waitFor(pid);
        } catch (Throwable waitError) {
            if (callbackError != null) addSuppressed(waitError, callbackError);
            operations.waitFailed(pid, waitError);
            return;
        }

        try {
            operations.processReaped(pid, reapedStatus);
        } catch (Throwable error) {
            if (callbackError == null) callbackError = error;
            else addSuppressed(callbackError, error);
        }
        if (callbackError != null) operations.waitFailed(pid, callbackError);
    }

    private static void addSuppressed(Throwable primary, Throwable secondary) {
        if (primary != secondary) {
            try {
                primary.addSuppressed(secondary);
            } catch (Throwable ignored) {
                // Preserve the first startup fault even if diagnostics cannot be retained.
            }
        }
    }

    private static void rethrow(Throwable failure) {
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        if (failure instanceof Error) throw (Error) failure;
        throw new IllegalStateException("Failed to initialize terminal PTY", failure);
    }
}
