package com.termux.shared.view;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Diagnostic probe for IME overlap issue.
 * Writes structured state logs to the app-private files directory with a 1GB circular buffer.
 *
 * Log format: [timestamp] [event] key=value key=value ...
 * Events: LAYOUT, MEASURE, INSETS, LIFECYCLE, KEYBOARD, MARGIN
 */
public final class ImeProbeLogger {

    private static final String TAG = "ImeProbe";
    private static final String LOG_FILE = "ime_probe.log";
    private static final long MAX_LOG_SIZE = 1L * 1024 * 1024 * 1024; // 1GB, including header
    private static final int HEADER_SIZE = 16; // Magic + version + head position

    private static final byte[] MAGIC = {(byte) 0x49, (byte) 0x4D, (byte) 0x45, (byte) 0x50}; // "IMEP"
    private static final int VERSION = 1;

    private static volatile ImeProbeLogger sInstance;
    private final Object mLock = new Object();
    private RandomAccessFile mFile;
    private long mWritePos;
    private volatile boolean mEnabled;
    private final SimpleDateFormat mTimeFormat;

    private ImeProbeLogger() {
        mTimeFormat = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
        mEnabled = false;
    }

    public static ImeProbeLogger getInstance() {
        if (sInstance == null) {
            synchronized (ImeProbeLogger.class) {
                if (sInstance == null) {
                    sInstance = new ImeProbeLogger();
                }
            }
        }
        return sInstance;
    }

    /**
     * Initialize the log file under the calling application's private files directory.
     */
    public void init(Context context) {
        synchronized (mLock) {
            if (mFile != null && mEnabled) return;

            // A failed prior attempt must never pin an unusable handle and block a retry.
            closeFileLocked();
            mEnabled = false;
            if (context == null) {
                Log.w(TAG, "Cannot initialize probe log without a Context");
                return;
            }

            RandomAccessFile file = null;
            try {
                File dir = context.getFilesDir();
                if (dir == null || (!dir.exists() && !dir.mkdirs()) || !dir.isDirectory()) {
                    Log.w(TAG, "Cannot access app-private log directory: " + dir);
                    return;
                }

                File logFile = new File(dir, LOG_FILE);
                file = new RandomAccessFile(logFile, "rw");
                initializeFile(file);

                mFile = file;
                file = null;
                mEnabled = true;
                log("PROBE", "initialized", "file=" + logFile.getAbsolutePath(), "pos=" + mWritePos);
            } catch (IOException | SecurityException e) {
                closeQuietly(file);
                disableLocked();
                Log.e(TAG, "Failed to init probe log", e);
            }
        }
    }

    private void initializeFile(RandomAccessFile file) throws IOException {
        long fileLength = file.length();
        if (fileLength == 0) {
            resetFile(file);
            return;
        }
        if (fileLength < HEADER_SIZE || fileLength > MAX_LOG_SIZE) {
            throw new IOException("Invalid probe log length " + fileLength + "; preserving existing file");
        }

        file.seek(0);
        byte[] magic = new byte[MAGIC.length];
        file.readFully(magic);
        int version = file.readInt();
        long savedWritePos = file.readLong();
        if (!Arrays.equals(magic, MAGIC) || version != VERSION
            || savedWritePos < HEADER_SIZE || savedWritePos > MAX_LOG_SIZE || savedWritePos > fileLength) {
            throw new IOException("Invalid probe log header; preserving existing file");
        }

        mWritePos = savedWritePos;
        file.seek(mWritePos);
    }

    private void resetFile(RandomAccessFile file) throws IOException {
        file.setLength(0);
        file.seek(0);
        file.write(MAGIC);
        file.writeInt(VERSION);
        file.writeLong(HEADER_SIZE);
        mWritePos = HEADER_SIZE;
    }

    /**
     * Log a probe event with key-value pairs.
     */
    public void log(String event, String... kvs) {
        if (!mEnabled) return;
        synchronized (mLock) {
            if (!mEnabled || mFile == null) return;
            try {
                StringBuilder sb = new StringBuilder(256);
                sb.append('[').append(mTimeFormat.format(new Date())).append(']');
                sb.append(' ').append(event);
                for (String kv : kvs) {
                    sb.append(' ').append(kv);
                }
                sb.append('\n');

                byte[] data = sb.toString().getBytes(StandardCharsets.UTF_8);
                long maxRecordSize = MAX_LOG_SIZE - HEADER_SIZE;
                if (data.length > maxRecordSize) {
                    Log.w(TAG, "Skipping oversized probe record: bytes=" + data.length);
                    return;
                }

                long writePos = mWritePos;
                if (writePos < HEADER_SIZE || writePos > MAX_LOG_SIZE
                    || data.length > MAX_LOG_SIZE - writePos) {
                    // Normal writes already start at mWritePos; seek only when wrapping or repairing.
                    writePos = HEADER_SIZE;
                    mFile.seek(writePos);
                }

                mFile.write(data);
                long newWritePos = writePos + data.length;

                // The header update temporarily moves the file pointer into the header. Restore the
                // append head before publishing it so the next caller cannot overwrite old records.
                mFile.seek(MAGIC.length + 4);
                mFile.writeLong(newWritePos);
                mFile.seek(newWritePos);
                mWritePos = newWritePos;
            } catch (IOException e) {
                Log.e(TAG, "Failed to write probe log; disabling until reinitialized", e);
                disableLocked();
            }
        }
    }

    private void disableLocked() {
        mEnabled = false;
        closeFileLocked();
    }

    private void closeFileLocked() {
        RandomAccessFile file = mFile;
        mFile = null;
        if (file != null) closeQuietly(file);
    }

    private void closeQuietly(RandomAccessFile file) {
        if (file == null) return;
        try {
            file.close();
        } catch (IOException e) {
            Log.w(TAG, "Failed to close probe log", e);
        }
    }

    /**
     * Log layout state from onGlobalLayout.
     */
    public void logLayout(int windowBottom, int viewBottom, int margin, int pxHidden,
                          boolean visible, boolean visibleByMargin, boolean visibleByExtra) {
        log("LAYOUT",
            "winBot=" + windowBottom,
            "viewBot=" + viewBottom,
            "margin=" + margin,
            "pxHidden=" + pxHidden,
            "vis=" + (visible ? 1 : 0),
            "visMargin=" + (visibleByMargin ? 1 : 0),
            "visExtra=" + (visibleByExtra ? 1 : 0));
    }

    /**
     * Log measure event.
     */
    public void logMeasure(int width, int height, Integer marginToSet) {
        log("MEASURE",
            "w=" + width,
            "h=" + height,
            "marginSet=" + (marginToSet != null ? marginToSet : "null"));
    }

    /**
     * Log window insets.
     */
    public void logInsets(int statusBarHeight, int imeBottom, int navBarBottom) {
        log("INSETS",
            "statusBar=" + statusBarHeight,
            "imeBot=" + imeBottom,
            "navBot=" + navBarBottom,
            "uptime=" + SystemClock.uptimeMillis());
    }

    /**
     * Log lifecycle event.
     */
    public void logLifecycle(String event, String... extra) {
        String[] all = new String[extra.length + 1];
        all[0] = "t=" + SystemClock.uptimeMillis();
        System.arraycopy(extra, 0, all, 1, extra.length);
        log("LIFE_" + event, all);
    }

    /**
     * Log keyboard state change.
     */
    public void logKeyboard(String action, int softInputMode, int imeHeight) {
        log("KEYBOARD",
            "act=" + action,
            "mode=0x" + Integer.toHexString(softInputMode),
            "imeH=" + imeHeight);
    }

    /**
     * Log margin change decision.
     */
    public void logMargin(String reason, int oldMargin, int newMargin, long timeSinceLast) {
        log("MARGIN",
            "reason=" + reason,
            "old=" + oldMargin,
            "new=" + newMargin,
            "dt=" + timeSinceLast);
    }

    public void shutdown() {
        synchronized (mLock) {
            disableLocked();
        }
    }

    public boolean isEnabled() {
        return mEnabled;
    }
}
