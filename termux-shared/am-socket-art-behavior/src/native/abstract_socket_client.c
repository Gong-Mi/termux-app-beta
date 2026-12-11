#include <jni.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

static void throw_io(JNIEnv *env, const char *operation, int saved_errno) {
    jclass exception_class = (*env)->FindClass(env, "java/io/IOException");
    if (exception_class == NULL) return;
    char message[256];
    snprintf(message, sizeof(message), "%s: %s (errno=%d)", operation,
             strerror(saved_errno), saved_errno);
    (*env)->ThrowNew(env, exception_class, message);
}

static int connect_abstract(JNIEnv *env, jstring socket_name) {
    if (socket_name == NULL) {
        throw_io(env, "abstract socket name is null", EINVAL);
        return -1;
    }
    const char *name = (*env)->GetStringUTFChars(env, socket_name, NULL);
    if (name == NULL) return -1;
    jsize name_length = (*env)->GetStringUTFLength(env, socket_name);
    if (name_length <= 0 || name_length >= (jsize) sizeof(((struct sockaddr_un *) 0)->sun_path)) {
        (*env)->ReleaseStringUTFChars(env, socket_name, name);
        throw_io(env, "abstract socket name length is invalid", ENAMETOOLONG);
        return -1;
    }

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd == -1) {
        int saved_errno = errno;
        (*env)->ReleaseStringUTFChars(env, socket_name, name);
        throw_io(env, "socket", saved_errno);
        return -1;
    }

    struct sockaddr_un address;
    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    address.sun_path[0] = '\0';
    memcpy(address.sun_path + 1, name, (size_t) name_length);
    (*env)->ReleaseStringUTFChars(env, socket_name, name);

    /* Match LocalSocketManager.createServerSocketNative's full-struct bind length. */
    if (connect(fd, (struct sockaddr *) &address, sizeof(address)) == -1) {
        int saved_errno = errno;
        close(fd);
        throw_io(env, "connect abstract socket", saved_errno);
        return -1;
    }
    return fd;
}

static int send_all(JNIEnv *env, int fd, jstring request) {
    if (request == NULL) {
        throw_io(env, "request is null", EINVAL);
        return -1;
    }
    const char *bytes = (*env)->GetStringUTFChars(env, request, NULL);
    if (bytes == NULL) return -1;
    jsize remaining = (*env)->GetStringUTFLength(env, request);
    const char *current = bytes;
    while (remaining > 0) {
        ssize_t sent = send(fd, current, (size_t) remaining, MSG_NOSIGNAL);
        if (sent == -1 && errno == EINTR) continue;
        if (sent <= 0) {
            int saved_errno = sent == 0 ? EIO : errno;
            (*env)->ReleaseStringUTFChars(env, request, bytes);
            throw_io(env, "send request", saved_errno);
            return -1;
        }
        current += sent;
        remaining -= (jsize) sent;
    }
    (*env)->ReleaseStringUTFChars(env, request, bytes);
    return 0;
}

JNIEXPORT jbyteArray JNICALL
Java_com_termux_probe_AmSocketArtProbe_nativeExchange(JNIEnv *env, jclass clazz,
                                                       jstring socket_name, jstring request) {
    (void) clazz;
    int fd = connect_abstract(env, socket_name);
    if (fd < 0) return NULL;

    struct timeval receive_timeout = {15, 0};
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &receive_timeout,
                   sizeof(receive_timeout)) == -1) {
        int saved_errno = errno;
        close(fd);
        throw_io(env, "setsockopt(SO_RCVTIMEO)", saved_errno);
        return NULL;
    }
    if (send_all(env, fd, request) == -1) {
        close(fd);
        return NULL;
    }
    if (shutdown(fd, SHUT_WR) == -1) {
        int saved_errno = errno;
        close(fd);
        throw_io(env, "shutdown(SHUT_WR)", saved_errno);
        return NULL;
    }

    size_t capacity = 1024;
    size_t length = 0;
    unsigned char *response = (unsigned char *) malloc(capacity);
    if (response == NULL) {
        close(fd);
        throw_io(env, "allocate response", ENOMEM);
        return NULL;
    }
    for (;;) {
        if (length == capacity) {
            if (capacity > (size_t) INT_MAX / 2) {
                free(response);
                close(fd);
                throw_io(env, "response exceeds Java array limit", EOVERFLOW);
                return NULL;
            }
            size_t next_capacity = capacity * 2;
            unsigned char *next_response = (unsigned char *) realloc(response, next_capacity);
            if (next_response == NULL) {
                free(response);
                close(fd);
                throw_io(env, "grow response buffer", ENOMEM);
                return NULL;
            }
            response = next_response;
            capacity = next_capacity;
        }
        ssize_t count = read(fd, response + length, capacity - length);
        if (count == 0) break;
        if (count == -1 && errno == EINTR) continue;
        if (count == -1) {
            int saved_errno = errno;
            free(response);
            close(fd);
            throw_io(env, "read response", saved_errno);
            return NULL;
        }
        length += (size_t) count;
    }
    close(fd);

    if (length > (size_t) INT_MAX) {
        free(response);
        throw_io(env, "response exceeds Java array limit", EOVERFLOW);
        return NULL;
    }
    jbyteArray result = (*env)->NewByteArray(env, (jsize) length);
    if (result != NULL && length != 0) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize) length, (const jbyte *) response);
    }
    free(response);
    return result;
}

JNIEXPORT void JNICALL
Java_com_termux_probe_AmSocketArtProbe_nativeSendThenClose(JNIEnv *env, jclass clazz,
                                                            jstring socket_name, jstring request) {
    (void) clazz;
    int fd = connect_abstract(env, socket_name);
    if (fd < 0) return;
    if (send_all(env, fd, request) == -1) {
        close(fd);
        return;
    }
    /* Closing the full-duplex peer after the request forces server EOF before its response write. */
    close(fd);
}
