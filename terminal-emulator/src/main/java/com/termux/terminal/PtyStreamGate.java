package com.termux.terminal;

import java.io.FileDescriptor;

/**
 * Owns the duplicated PTY descriptors and the direction-scoped monitors used by
 * the reader and writer loops.
 *
 * <p>Each direction takes only its own monitor while polling, so an idle
 * {@code POLLIN} wait on the reader can never delay a pending interactive
 * write. Operations that touch the descriptor pair ({@link #register} and
 * {@link #requestClose}) take both monitors in input-then-output order, so the
 * lock order is globally consistent and no worker can observe a half-detached
 * pair.</p>
 *
 * <p>{@link #requestClose()} publishes the close request before waiting for
 * either monitor: a worker already inside a syscall may finish it, but no
 * worker can enter another I/O iteration once close is waiting.</p>
 */
final class PtyStreamGate {

    /** Descriptors detached by close; either field may be null if never installed. */
    static final class Fds {
        final FileDescriptor input;
        final FileDescriptor output;

        Fds(FileDescriptor input, FileDescriptor output) {
            this.input = input;
            this.output = output;
        }
    }

    private final Object mInputMonitor = new Object();
    private final Object mOutputMonitor = new Object();
    private volatile boolean mCloseRequested;
    private FileDescriptor mInputFd;
    private FileDescriptor mOutputFd;

    Object inputMonitor() {
        return mInputMonitor;
    }

    Object outputMonitor() {
        return mOutputMonitor;
    }

    boolean isCloseRequested() {
        return mCloseRequested;
    }

    /** Clear a previous close request before installing a new descriptor pair. */
    void reopen() {
        mCloseRequested = false;
    }

    /** Install the duplicated descriptors as one pair. */
    void register(FileDescriptor input, FileDescriptor output) {
        synchronized (mInputMonitor) {
            synchronized (mOutputMonitor) {
                mInputFd = input;
                mOutputFd = output;
            }
        }
    }

    /**
     * Publish the close request, then take both descriptors. At most one caller
     * receives a non-null result; later callers get null and must not close again.
     */
    Fds requestClose() {
        mCloseRequested = true;
        synchronized (mInputMonitor) {
            synchronized (mOutputMonitor) {
                FileDescriptor input = mInputFd;
                FileDescriptor output = mOutputFd;
                mInputFd = null;
                mOutputFd = null;
                if (input == null && output == null) return null;
                return new Fds(input, output);
            }
        }
    }
}