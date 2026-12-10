// ASan fixture driving the real Java_..._readNative with a mocked JNIEnv.
// A short first read advances current by one; the second read supplies four
// bytes. RED asks read() for the original full length and crosses the ASan heap
// redzone. GREEN clamps the request to the three remaining destination bytes.
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <jni.h>
#include <pthread.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <stdint.h>

extern "C" JNIEXPORT jobject JNICALL
Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
    JNIEnv *env, jclass clazz, jstring logTitle, jint fd,
    jbyteArray dataArray, jlong deadline);

static jbyte *g_buf;
static jsize g_len = 4;
static jbyte *g_out;

static jbyteArray FAKE_ARRAY = (jbyteArray)(uintptr_t)0x9001;
static jclass FAKE_CLAZZ = (jclass)(uintptr_t)0x9002;
static jstring FAKE_TITLE = (jstring)(uintptr_t)0x9003;

static jbyte *myGetByteArrayElements(JNIEnv *, jbyteArray, jboolean *) { return g_out; }
static void myReleaseByteArrayElements(JNIEnv *, jbyteArray, jbyte *, jint) {}
static jsize myGetArrayLength(JNIEnv *, jarray) { return g_len; }
static jboolean myExceptionCheck(JNIEnv *) { return JNI_FALSE; }
static jthrowable myExceptionOccurred(JNIEnv *) { return NULL; }
static void myExceptionClear(JNIEnv *) {}
static jint myThrow(JNIEnv *, jthrowable) { return 0; }
static jclass myFindClass(JNIEnv *, const char *) { return FAKE_CLAZZ; }
static jmethodID myGetMethodID(JNIEnv *, jclass, const char *, const char *) {
    return (jmethodID)(uintptr_t)0x9005;
}
static jobject myNewObject(JNIEnv *, jclass, jmethodID, ...) {
    return (jobject)(uintptr_t)0x9006;
}
static jstring myNewStringUTF(JNIEnv *, const char *) { return FAKE_TITLE; }
static void mySetIntField(JNIEnv *, jobject, jfieldID, jint) {}
static void mySetObjectField(JNIEnv *, jobject, jfieldID, jobject) {}
static jfieldID myGetFieldID(JNIEnv *, jclass, const char *, const char *) {
    return (jfieldID)(uintptr_t)0x9007;
}
static jclass myGetObjectClass(JNIEnv *, jobject) { return FAKE_CLAZZ; }
static jobject myCallObjectMethod(JNIEnv *, jobject, jmethodID, ...) { return FAKE_ARRAY; }
static jobject myNewObjectV(JNIEnv *, jclass, jmethodID, va_list) {
    return (jobject)(uintptr_t)0x9006;
}
static jobject myNewObjectA(JNIEnv *, jclass, jmethodID, const jvalue *) {
    return (jobject)(uintptr_t)0x9006;
}
static jobject myCallObjectMethodV(JNIEnv *, jobject, jmethodID, va_list) { return FAKE_ARRAY; }
static jobject myCallObjectMethodA(JNIEnv *, jobject, jmethodID, const jvalue *) { return FAKE_ARRAY; }

static JNINativeInterface mkTable() {
    JNINativeInterface table;
    memset(&table, 0, sizeof(table));
    table.GetByteArrayElements = myGetByteArrayElements;
    table.ReleaseByteArrayElements = myReleaseByteArrayElements;
    table.GetArrayLength = myGetArrayLength;
    table.ExceptionCheck = myExceptionCheck;
    table.ExceptionOccurred = myExceptionOccurred;
    table.ExceptionClear = myExceptionClear;
    table.Throw = myThrow;
    table.FindClass = myFindClass;
    table.GetMethodID = myGetMethodID;
    table.NewObject = myNewObject;
    table.NewStringUTF = myNewStringUTF;
    table.SetIntField = mySetIntField;
    table.SetObjectField = mySetObjectField;
    table.GetFieldID = myGetFieldID;
    table.GetObjectClass = myGetObjectClass;
    table.CallObjectMethodA = myCallObjectMethodA;
    table.CallObjectMethodV = myCallObjectMethodV;
    table.NewObjectA = myNewObjectA;
    table.NewObjectV = myNewObjectV;
    table.CallObjectMethod = myCallObjectMethod;
    return table;
}

int main() {
    static JNINativeInterface table = mkTable();
    static void *envSlots[1];
    envSlots[0] = &table;
    JNIEnv *env = (JNIEnv *) envSlots;

    g_len = 4;
    g_buf = (jbyte *) malloc((size_t) g_len);
    if (!g_buf) return 2;
    memset(g_buf, 0xAA, (size_t) g_len);
    g_out = g_buf;

    int pipefd[2];
    if (pipe(pipefd) != 0) { perror("pipe"); return 2; }
    if (write(pipefd[1], "X", 1) != 1) { perror("write1"); return 2; }

    struct Delivery { int fd; };
    auto deliver = [](void *arg) -> void * {
        int write_fd = ((int *) arg)[1];
        usleep(80 * 1000);
        if (write(write_fd, "YABC", 4) != 4) perror("write4");
        return NULL;
    };
    pthread_t thread;
    if (pthread_create(&thread, NULL, deliver, (void *) pipefd) != 0) {
        perror("pthread_create");
        return 2;
    }

    printf("calling readNative with fd=%d len=%d\n", pipefd[0], (int) g_len);
    jobject result = Java_com_termux_shared_net_socket_local_LocalSocketManager_readNative(
        env, FAKE_CLAZZ, FAKE_TITLE, pipefd[0], FAKE_ARRAY, 0);
    pthread_join(thread, NULL);

    printf("readNative returned %p\n", (void *) result);
    printf("buffer bytes: %02X %02X %02X %02X\n",
           (unsigned char) g_buf[0], (unsigned char) g_buf[1],
           (unsigned char) g_buf[2], (unsigned char) g_buf[3]);
    printf("SURVIVED_OK\n");
    close(pipefd[0]);
    close(pipefd[1]);
    free(g_buf);
    return 0;
}
