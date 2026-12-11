/* JNI helpers for process CPU clock, per-thread user instruction counters and rusage. */
#include <jni.h>
#include <errno.h>
#include <dirent.h>
#include <fcntl.h>
#include <linux/perf_event.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#if !defined(__NR_perf_event_open)
#error "perf_event_open syscall number is not available for this target"
#endif

typedef struct {
    int *fds;
    size_t count;
} perf_session;

typedef struct { uint32_t magic, op; } perf_request;
typedef struct {
    int64_t value;
    int32_t error, count;
    uint64_t affinity_checks, affinity_failures;
} perf_response;

#define PERF_REQ_MAGIC 0x54585046u
#define PERF_REQ_BEGIN 1
#define PERF_REQ_END 2

static jlongArray make_longs(JNIEnv *env, const jlong *values, jsize count);

static int fd_write_full(int fd, const void *buf, size_t n) {
    const char *p = (const char *)buf;
    while (n) {
        ssize_t k = write(fd, p, n);
        if (k < 0 && errno == EINTR) continue;
        if (k <= 0) return -1;
        p += k;
        n -= (size_t)k;
    }
    return 0;
}

static int fd_read_full(int fd, void *buf, size_t n) {
    char *p = (char *)buf;
    while (n) {
        ssize_t k = read(fd, p, n);
        if (k < 0 && errno == EINTR) continue;
        if (k <= 0) return -1;
        p += k;
        n -= (size_t)k;
    }
    return 0;
}

static int supervisor_fds(int *request_fd, int *response_fd) {
    const char *request = getenv("TERMUX_PERF_REQUEST_FD");
    const char *response = getenv("TERMUX_PERF_RESPONSE_FD");
    if (request == NULL && response == NULL) return 0;
    if (request == NULL || response == NULL) return -1;
    char *end = NULL;
    long req = strtol(request, &end, 10);
    if (end == request || *end != '\0' || req < 0 || req > 1024) return -1;
    end = NULL;
    long resp = strtol(response, &end, 10);
    if (end == response || *end != '\0' || resp < 0 || resp > 1024 || resp == req) return -1;
    *request_fd = (int)req;
    *response_fd = (int)resp;
    return 1;
}

static jlongArray supervised_call(JNIEnv *env, uint32_t op, jboolean beginning) {
    int request_fd = -1, response_fd = -1;
    if (supervisor_fds(&request_fd, &response_fd) != 1) {
        jlong values[4] = {0, EBADF, 0, 1};
        return make_longs(env, values, 4);
    }
    perf_request request = {PERF_REQ_MAGIC, op};
    perf_response response;
    memset(&response, 0, sizeof(response));
    int failure = 0;
    if (fd_write_full(request_fd, &request, sizeof(request)) != 0) failure = errno;
    if (failure == 0 && fd_read_full(response_fd, &response, sizeof(response)) != 0) failure = errno;
    if (failure != 0) {
        jlong values[6] = {0, failure, 0, 1, 0, 0};
        return make_longs(env, values, 6);
    }
    jlong values[6] = {(jlong) response.value, response.error, response.count, 1,
                       (jlong) response.affinity_checks, (jlong) response.affinity_failures};
    return make_longs(env, values, beginning ? 4 : 6);
}

static long syscall_perf_event_open(struct perf_event_attr *attr, pid_t tid) {
    return syscall(__NR_perf_event_open, attr, tid, -1, -1, 0);
}

static jlongArray make_longs(JNIEnv *env, const jlong *values, jsize count) {
    jlongArray out = (*env)->NewLongArray(env, count);
    if (out != NULL) (*env)->SetLongArrayRegion(env, out, 0, count, values);
    return out;
}

JNIEXPORT jlong JNICALL
Java_com_termux_terminal_ProcCpu_processCpuNanosNative(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    struct timespec ts;
    if (clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &ts) != 0) return -1L;
    return (jlong) ts.tv_sec * 1000000000LL + (jlong) ts.tv_nsec;
}

JNIEXPORT jlongArray JNICALL
Java_com_termux_terminal_ProcCpu_processCpuSplitNative(JNIEnv *env, jclass clazz) {
    (void) clazz;
    struct rusage usage;
    if (getrusage(RUSAGE_SELF, &usage) != 0) {
        jlong values[3] = {-1, -1, errno};
        return make_longs(env, values, 3);
    }
    jlong user = (jlong) usage.ru_utime.tv_sec * 1000000000LL
               + (jlong) usage.ru_utime.tv_usec * 1000LL;
    jlong system = (jlong) usage.ru_stime.tv_sec * 1000000000LL
                 + (jlong) usage.ru_stime.tv_usec * 1000LL;
    jlong values[3] = {user, system, 0};
    return make_longs(env, values, 3);
}

JNIEXPORT jlongArray JNICALL
Java_com_termux_terminal_RunMetrics_beginInstructionsNative(JNIEnv *env, jclass clazz) {
    (void) clazz;
    int request_fd = -1, response_fd = -1;
    if (supervisor_fds(&request_fd, &response_fd) != 0) {
        return supervised_call(env, PERF_REQ_BEGIN, JNI_TRUE);
    }
    DIR *dir = opendir("/proc/self/task");
    if (dir == NULL) {
        jlong values[3] = {0, errno, 0};
        return make_longs(env, values, 3);
    }

    size_t capacity = 16;
    size_t count = 0;
    int *fds = (int *) calloc(capacity, sizeof(int));
    if (fds == NULL) {
        int saved = errno == 0 ? ENOMEM : errno;
        closedir(dir);
        jlong values[3] = {0, saved, 0};
        return make_longs(env, values, 3);
    }

    struct dirent *entry;
    int failure = 0;
    errno = 0;
    while ((entry = readdir(dir)) != NULL) {
        char *end = NULL;
        long parsed = strtol(entry->d_name, &end, 10);
        if (entry->d_name[0] == '\0' || end == entry->d_name || *end != '\0' || parsed <= 0) continue;
        if (count == capacity) {
            size_t next = capacity * 2;
            int *grown = (int *) realloc(fds, next * sizeof(int));
            if (grown == NULL) {
                failure = errno == 0 ? ENOMEM : errno;
                break;
            }
            fds = grown;
            capacity = next;
        }

        struct perf_event_attr attr;
        memset(&attr, 0, sizeof(attr));
        attr.size = sizeof(attr);
        attr.type = PERF_TYPE_HARDWARE;
        attr.config = PERF_COUNT_HW_INSTRUCTIONS;
        attr.disabled = 0;
        attr.exclude_kernel = 1;
        attr.exclude_hv = 1;
        attr.inherit = 0;
        long fd = syscall_perf_event_open(&attr, (pid_t) parsed);
        if (fd < 0) {
            int saved = errno;
            /* A thread can disappear between readdir() and perf_event_open(). */
            if (saved == ESRCH) continue;
            failure = saved;
            break;
        }
        fds[count++] = (int) fd;
    }
    int close_errno = errno;
    closedir(dir);
    if (failure == 0 && count == 0) failure = close_errno != 0 ? close_errno : ESRCH;

    if (failure != 0) {
        for (size_t i = 0; i < count; i++) close(fds[i]);
        free(fds);
        jlong values[3] = {0, failure, (jlong) count};
        return make_longs(env, values, 3);
    }

    perf_session *session = (perf_session *) calloc(1, sizeof(perf_session));
    if (session == NULL) {
        int saved = errno == 0 ? ENOMEM : errno;
        for (size_t i = 0; i < count; i++) close(fds[i]);
        free(fds);
        jlong values[3] = {0, saved, (jlong) count};
        return make_longs(env, values, 3);
    }
    session->fds = fds;
    session->count = count;
    jlong values[3] = {(jlong) (intptr_t) session, 0, (jlong) count};
    return make_longs(env, values, 3);
}

JNIEXPORT jlongArray JNICALL
Java_com_termux_terminal_RunMetrics_endInstructionsNative(JNIEnv *env, jclass clazz, jlong handle) {
    (void) clazz;
    int request_fd = -1, response_fd = -1;
    if (supervisor_fds(&request_fd, &response_fd) != 0) {
        return supervised_call(env, PERF_REQ_END, JNI_FALSE);
    }
    perf_session *session = (perf_session *) (intptr_t) handle;
    if (session == NULL) {
        jlong values[3] = {-1, EINVAL, 0};
        return make_longs(env, values, 3);
    }
    long long total = 0;
    int failure = 0;
    for (size_t i = 0; i < session->count; i++) {
        uint64_t value = 0;
        if (ioctl(session->fds[i], PERF_EVENT_IOC_DISABLE, 0) != 0 && failure == 0) failure = errno;
        ssize_t n = read(session->fds[i], &value, sizeof(value));
        if (n != (ssize_t) sizeof(value)) {
            if (failure == 0) failure = n < 0 ? errno : EIO;
        } else {
            total += (long long) value;
        }
        close(session->fds[i]);
    }
    size_t count = session->count;
    free(session->fds);
    free(session);
    jlong values[3] = {failure == 0 ? (jlong) total : -1, failure, (jlong) count};
    return make_longs(env, values, 3);
}

JNIEXPORT jlongArray JNICALL
Java_com_termux_terminal_RunMetrics_resourceUsageNative(JNIEnv *env, jclass clazz) {
    (void) clazz;
    struct rusage usage;
    if (getrusage(RUSAGE_SELF, &usage) != 0) {
        jlong values[3] = {-1, -1, errno};
        return make_longs(env, values, 3);
    }
    jlong values[3] = {(jlong) usage.ru_minflt, (jlong) usage.ru_majflt, 0};
    return make_longs(env, values, 3);
}

JNIEXPORT jlong JNICALL
Java_com_termux_terminal_RunMetrics_uidNative(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jlong) getuid();
}
