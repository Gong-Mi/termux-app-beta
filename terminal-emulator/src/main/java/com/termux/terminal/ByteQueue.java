package com.termux.terminal;

/** A circular byte buffer allowing one producer and one consumer thread. */
final class ByteQueue {

    private final byte[] mBuffer;
    private int mHead;
    private int mStoredBytes;
    private boolean mOpen = true;

    public ByteQueue(int size) {
        mBuffer = new byte[size];
    }

    public synchronized void close() {
        mOpen = false;
        // close() is the terminal wakeup: every thread blocked in read() or write() must observe
        // the closed queue. A single notify() leaves extra waiters parked forever; terminal
        // reverse input can have both UI and parser producers waiting on the same queue.
        notifyAll();
    }

    /**
     * Atomically take all currently queued bytes and seal the queue. Any producer that
     * was waiting for space is woken and must observe the closed state rather than append
     * data after the consumer's final drain.
     */
    synchronized byte[] drainAndClose() {
        byte[] drained = new byte[mStoredBytes];
        int firstRun = Math.min(mStoredBytes, mBuffer.length - mHead);
        if (firstRun > 0) System.arraycopy(mBuffer, mHead, drained, 0, firstRun);
        int secondRun = mStoredBytes - firstRun;
        if (secondRun > 0) System.arraycopy(mBuffer, 0, drained, firstRun, secondRun);
        mHead = 0;
        mStoredBytes = 0;
        mOpen = false;
        notifyAll();
        return drained;
    }

    public synchronized boolean hasData() {
        return mStoredBytes > 0;
    }

    public int read(byte[] buffer, boolean block) {
        return read(buffer, 0, buffer.length, block);
    }

    public synchronized int read(byte[] buffer, int offset, int length, boolean block) {
        if (offset < 0 || length < 0 || offset + length > buffer.length) {
            throw new IllegalArgumentException("offset/length outside buffer");
        }
        if (length == 0) return 0;

        while (mStoredBytes == 0 && mOpen) {
            if (block) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    // Ignore.
                }
            } else {
                return 0;
            }
        }
        if (!mOpen) return -1;

        int totalRead = 0;
        int bufferLength = mBuffer.length;
        boolean wasFull = bufferLength == mStoredBytes;
        while (length > 0 && mStoredBytes > 0) {
            int oneRun = Math.min(bufferLength - mHead, mStoredBytes);
            int bytesToCopy = Math.min(length, oneRun);
            System.arraycopy(mBuffer, mHead, buffer, offset, bytesToCopy);
            mHead += bytesToCopy;
            if (mHead >= bufferLength) mHead = 0;
            mStoredBytes -= bytesToCopy;
            length -= bytesToCopy;
            offset += bytesToCopy;
            totalRead += bytesToCopy;
        }
        // Wake every producer blocked on a full queue: a single producer may consume only part of
        // the freed space, so notifying just one can leave the others asleep with capacity free.
        if (wasFull) notifyAll();
        return totalRead;
    }

    /**
     * Attempt to write the specified portion of the provided buffer to the queue.
     * <p/>
     * Returns whether the output was totally written, false if it was closed before.
     */
    public boolean write(byte[] buffer, int offset, int lengthToWrite) {
        if (lengthToWrite + offset > buffer.length) {
            throw new IllegalArgumentException("length + offset > buffer.length");
        } else if (lengthToWrite <= 0) {
            throw new IllegalArgumentException("length <= 0");
        }

        final int bufferLength = mBuffer.length;

        synchronized (this) {
            while (lengthToWrite > 0) {
                while (bufferLength == mStoredBytes && mOpen) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        // Ignore.
                    }
                }
                if (!mOpen) return false;
                final boolean wasEmpty = mStoredBytes == 0;
                int bytesToWriteBeforeWaiting = Math.min(lengthToWrite, bufferLength - mStoredBytes);
                lengthToWrite -= bytesToWriteBeforeWaiting;

                while (bytesToWriteBeforeWaiting > 0) {
                    int tail = mHead + mStoredBytes;
                    int oneRun;
                    if (tail >= bufferLength) {
                        // Buffer: [.............]
                        // ________________H_______T
                        // =>
                        // Buffer: [.............]
                        // ___________T____H
                        // onRun= _____----_
                        tail = tail - bufferLength;
                        oneRun = mHead - tail;
                    } else {
                        oneRun = bufferLength - tail;
                    }
                    int bytesToCopy = Math.min(oneRun, bytesToWriteBeforeWaiting);
                    System.arraycopy(buffer, offset, mBuffer, tail, bytesToCopy);
                    offset += bytesToCopy;
                    bytesToWriteBeforeWaiting -= bytesToCopy;
                    mStoredBytes += bytesToCopy;
                }
                // Wake every consumer blocked on an empty queue; more than one reader may wait on
                // the same queue, and each must re-check the now non-empty condition.
                if (wasEmpty) notifyAll();
            }
        }
        return true;
    }
}
