package com.termux.shared.jni.models;

/** Minimal JNI ABI fixture: field names and 4-argument constructor match production JniResult. */
public final class JniResult {
    public int retval;
    public int errno;
    public String errmsg;
    public int intData;

    public JniResult(int retval, int errno, String errmsg, int intData) {
        this.retval = retval;
        this.errno = errno;
        this.errmsg = errmsg;
        this.intData = intData;
    }
}
