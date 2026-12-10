#pragma once

enum { ANDROID_LOG_ERROR = 3, ANDROID_LOG_WARN = 4, ANDROID_LOG_INFO = 4 };
static inline int __android_log_write(int priority, const char *tag, const char *message) {
    (void) priority;
    (void) tag;
    (void) message;
    return 0;
}
