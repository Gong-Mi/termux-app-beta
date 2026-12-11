#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <termios.h>
#include <unistd.h>

static const char *selected_failure;
static int ptm_fd = -1;
static int fixture_error;
static int grantpt_calls;
static int unlockpt_calls;
static int ptsname_calls;
static int fork_calls;
static int injection_fired;
static int unexpected_fork_calls;
static int production_close_calls;
static int last_close_result = -99;
static int find_class_calls;
static int throw_new_calls;

/* Capture the real libc close before the production snippet is macro-wrapped. */
static int (*const system_close)(int) = close;

static int injected_open(const char *path, int flags) {
    int fd = openat(AT_FDCWD, path, flags);
    if (strcmp(path, "/dev/ptmx") == 0) {
        if (ptm_fd != -1) fixture_error = 1;
        ptm_fd = fd;
    }
    return fd;
}

static int injected_close(int fd) {
    if (fd == ptm_fd) {
        ++production_close_calls;
        last_close_result = system_close(fd);
        return last_close_result;
    }
    return system_close(fd);
}

static int injected_grantpt(int fd) {
    ++grantpt_calls;
    if (fd != ptm_fd) fixture_error = 1;
    if (strcmp(selected_failure, "grantpt") == 0) {
        ++injection_fired;
        errno = EIO;
        return -1;
    }
    return 0;
}

static int injected_unlockpt(int fd) {
    ++unlockpt_calls;
    if (fd != ptm_fd) fixture_error = 1;
    if (strcmp(selected_failure, "unlockpt") == 0) {
        ++injection_fired;
        errno = EIO;
        return -1;
    }
    return 0;
}

static int injected_ptsname_r(int fd, char *buffer, size_t size) {
    ++ptsname_calls;
    if (fd != ptm_fd) fixture_error = 1;
    if (strcmp(selected_failure, "ptsname_r") == 0) {
        ++injection_fired;
        return EIO;
    }
    int written = snprintf(buffer, size, "/dev/pts/fault-injection");
    if (written < 0 || (size_t) written >= size) return ERANGE;
    return 0;
}

static pid_t injected_fork(void) {
    ++fork_calls;
    if (strcmp(selected_failure, "fork") == 0) {
        ++injection_fired;
    } else {
        ++unexpected_fork_calls;
    }
    errno = EAGAIN;
    return -1;
}

static jclass JNICALL stub_find_class(JNIEnv *env, const char *name) {
    (void) env;
    if (name == NULL || strcmp(name, "java/lang/RuntimeException") != 0) fixture_error = 1;
    ++find_class_calls;
    return NULL;
}

static jint JNICALL stub_throw_new(JNIEnv *env, jclass clazz, const char *message) {
    (void) env;
    (void) clazz;
    if (message == NULL || message[0] == '\0') fixture_error = 1;
    ++throw_new_calls;
    return 0;
}

static const struct JNINativeInterface jni_functions = {
    .FindClass = stub_find_class,
    .ThrowNew = stub_throw_new,
};

#define open injected_open
#define close injected_close
#define grantpt injected_grantpt
#define unlockpt injected_unlockpt
#define ptsname_r injected_ptsname_r
#define fork injected_fork
#include "subprocess.inc"
#undef fork
#undef ptsname_r
#undef unlockpt
#undef grantpt
#undef close
#undef open

static int expected_dispatch(void) {
    int want_unlockpt = strcmp(selected_failure, "grantpt") != 0;
    int want_ptsname = strcmp(selected_failure, "grantpt") != 0 &&
                       strcmp(selected_failure, "unlockpt") != 0;
    int want_fork = strcmp(selected_failure, "fork") == 0;
    return grantpt_calls == 1 && unlockpt_calls == want_unlockpt &&
           ptsname_calls == want_ptsname && fork_calls == want_fork &&
           injection_fired == 1 && unexpected_fork_calls == 0 &&
           find_class_calls == 1 && throw_new_calls == 1;
}

int main(int argc, char **argv) {
    if (argc != 2 || (strcmp(argv[1], "grantpt") != 0 &&
                      strcmp(argv[1], "unlockpt") != 0 &&
                      strcmp(argv[1], "ptsname_r") != 0 &&
                      strcmp(argv[1], "fork") != 0)) {
        fprintf(stderr, "usage: %s {grantpt|unlockpt|ptsname_r|fork}\n", argv[0]);
        return 64;
    }
    selected_failure = argv[1];

    JNIEnv fake_env = &jni_functions;
    int process_id = 0;
    char *child_argv[] = { (char *) "/bin/true", NULL };
    int result = create_subprocess(&fake_env, "/bin/true", "/", child_argv,
                                  NULL, &process_id, 24, 80, 8, 16);

    errno = 0;
    int fd_status = ptm_fd >= 0 ? fcntl(ptm_fd, F_GETFD) : -1;
    int fd_errno = errno;
    int ptm_open = fd_status >= 0;
    int dispatch_ok = expected_dispatch();

    printf("WITNESS site=%s injection_fired=%d ptm_fd=%d ptm_open=%d ",
           selected_failure, injection_fired, ptm_fd, ptm_open);
    printf("close_calls=%d close_result=%d create_result=%d ",
           production_close_calls, last_close_result, result);
    printf("fd_errno=%d JNI_FindClass=%d JNI_ThrowNew=%d dispatch_ok=%d\n",
           fd_errno, find_class_calls, throw_new_calls, dispatch_ok);
    fflush(stdout);

    int valid = !fixture_error && ptm_fd >= 0 && dispatch_ok && result == -1 &&
                process_id == 0 && production_close_calls <= 1 &&
                (ptm_open ? production_close_calls == 0
                          : production_close_calls == 1 && last_close_result == 0 &&
                            fd_errno == EBADF);

    /* A RED descriptor is deliberately observed first, then cleaned up. */
    if (ptm_open) system_close(ptm_fd);
    ptm_fd = -1;

    if (!valid) {
        fprintf(stderr, "FIXTURE_ERROR site=%s open_failed_or_dispatch_mismatch\n",
                selected_failure);
        return 2;
    }
    return 0;
}
