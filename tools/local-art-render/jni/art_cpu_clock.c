/*
 * Minimal JNI helper: process CPU time via clock_gettime(CLOCK_PROCESS_CPUTIME_ID).
 *
 * Built by tools/local-art-render/run.py with:
 *   clang -shared -fPIC -O2 -I$JAVA_HOME/include -I$JAVA_HOME/include/linux \
 *         art_cpu_clock.c -o libartcpuclock.so
 * Loaded by the harness with System.load(<absolute path>).
 */
#include <jni.h>
#include <time.h>

JNIEXPORT jlong JNICALL
Java_com_termux_terminal_ProcCpu_processCpuNanosNative(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    struct timespec ts;
    if (clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &ts) != 0) {
        return -1L;
    }
    return (jlong) ts.tv_sec * 1000000000LL + (jlong) ts.tv_nsec;
}
