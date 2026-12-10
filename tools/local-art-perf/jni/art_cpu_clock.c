/*
 * Minimal JNI helper: process CPU time via clock_gettime(CLOCK_PROCESS_CPUTIME_ID).
 *
 * Built by tools/local-art-perf/run.py with:
 *   clang -shared -fPIC -o libartcpuclock.so art_cpu_clock.c
 * and loaded by the harness with System.load(<absolute path>). No other library
 * is loaded by this harness.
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
