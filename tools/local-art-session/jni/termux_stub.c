/*
 * Harness-only native shim for com.termux.terminal.JNI.
 *
 * The production Java classes (TerminalSession.cleanupResources) call JNI.close()
 * and the JNI class static-initializes with System.loadLibrary("termux"). No PTY
 * is created by this laboratory, so the four entry points are inert no-ops. This
 * substitutes ONLY the native symbols, never a Java production class.
 */
#include <jni.h>

JNIEXPORT jint JNICALL
Java_com_termux_terminal_JNI_createSubprocess(JNIEnv *env, jclass clazz,
        jstring cmd, jstring cwd, jobjectArray args, jobjectArray envVars,
        jintArray processId, jint rows, jint columns, jint cellWidth, jint cellHeight) {
    (void) env; (void) clazz; (void) cmd; (void) cwd; (void) args; (void) envVars;
    (void) processId; (void) rows; (void) columns; (void) cellWidth; (void) cellHeight;
    return -1;
}

JNIEXPORT void JNICALL
Java_com_termux_terminal_JNI_setPtyWindowSize(JNIEnv *env, jclass clazz,
        jint fd, jint rows, jint cols, jint cellWidth, jint cellHeight) {
    (void) env; (void) clazz; (void) fd; (void) rows; (void) cols;
    (void) cellWidth; (void) cellHeight;
}

JNIEXPORT jint JNICALL
Java_com_termux_terminal_JNI_waitFor(JNIEnv *env, jclass clazz, jint processId) {
    (void) env; (void) clazz; (void) processId;
    return -1;
}

JNIEXPORT void JNICALL
Java_com_termux_terminal_JNI_close(JNIEnv *env, jclass clazz, jint fileDescriptor) {
    (void) env; (void) clazz; (void) fileDescriptor;
}
