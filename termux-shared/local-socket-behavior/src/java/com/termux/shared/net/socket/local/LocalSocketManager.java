package com.termux.shared.net.socket.local;

import com.termux.shared.jni.models.JniResult;

/** Minimal JNI surface fixture with the production class name and native signatures. */
public final class LocalSocketManager {
    private LocalSocketManager() {}

    public static native JniResult createServerSocketNative(String title, byte[] path, int backlog);
    public static native JniResult closeSocketNative(String title, int fd);
    public static native JniResult acceptNative(String title, int fd);
    public static native JniResult shutdownSocketNative(String title, int fd);
}
