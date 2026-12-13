#include <jni.h>

extern jbyte blob[];
extern int blob_size;

JNIEXPORT jbyteArray JNICALL Java_com_termux_app_TermuxInstaller_getZip(JNIEnv *env, __attribute__((__unused__)) jobject This)
{
    if (blob_size < 0) return NULL;
    jbyteArray ret = (*env)->NewByteArray(env, blob_size);
    if (ret == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, ret, 0, blob_size, blob);
    return ret;
}
