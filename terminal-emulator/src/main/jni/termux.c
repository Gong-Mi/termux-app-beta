#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define TERMUX_UNUSED(x) x __attribute__((__unused__))
#ifdef __APPLE__
# define LACKS_PTSNAME_R
#endif

static int throw_runtime_exception(JNIEnv* env, char const* message)
{
    jclass exClass = (*env)->FindClass(env, "java/lang/RuntimeException");
    (*env)->ThrowNew(env, exClass, message);
    return -1;
}

static int create_subprocess(JNIEnv* env,
        char const* cmd,
        char const* cwd,
        char* const argv[],
        char** envp,
        int* pProcessId,
        jint rows,
        jint columns,
        jint cell_width,
        jint cell_height)
{
    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) return throw_runtime_exception(env, "Cannot open /dev/ptmx");

#ifdef LACKS_PTSNAME_R
    char* devname;
#else
    char devname[64];
#endif
    if (grantpt(ptm) || unlockpt(ptm) ||
#ifdef LACKS_PTSNAME_R
            (devname = ptsname(ptm)) == NULL
#else
            ptsname_r(ptm, devname, sizeof(devname))
#endif
       ) {
        close(ptm);
        return throw_runtime_exception(env, "Cannot grantpt()/unlockpt()/ptsname_r() on /dev/ptmx");
    }

    // Enable UTF-8 mode and disable flow control to prevent Ctrl+S from locking up the display.
    struct termios tios;
    tcgetattr(ptm, &tios);
    tios.c_iflag |= IUTF8;
    tios.c_iflag &= ~(IXON | IXOFF);
    tcsetattr(ptm, TCSANOW, &tios);

    /** Set initial winsize. */
    struct winsize sz = { .ws_row = (unsigned short) rows, .ws_col = (unsigned short) columns, .ws_xpixel = (unsigned short) (columns * cell_width), .ws_ypixel = (unsigned short) (rows * cell_height)};
    ioctl(ptm, TIOCSWINSZ, &sz);

    pid_t pid = fork();
    if (pid < 0) {
        close(ptm);
        return throw_runtime_exception(env, "Fork failed");
    } else if (pid > 0) {
        *pProcessId = (int) pid;
        return ptm;
    } else {
        // Clear signals which the Android java process may have blocked:
        sigset_t signals_to_unblock;
        sigfillset(&signals_to_unblock);
        sigprocmask(SIG_UNBLOCK, &signals_to_unblock, 0);

        close(ptm);
        setsid();

        int pts = open(devname, O_RDWR);
        if (pts < 0) exit(-1);

        dup2(pts, 0);
        dup2(pts, 1);
        dup2(pts, 2);

        DIR* self_dir = opendir("/proc/self/fd");
        if (self_dir != NULL) {
            int self_dir_fd = dirfd(self_dir);
            struct dirent* entry;
            while ((entry = readdir(self_dir)) != NULL) {
                int fd = atoi(entry->d_name);
                if (fd > 2 && fd != self_dir_fd) close(fd);
            }
            closedir(self_dir);
        }

        clearenv();
        if (envp) for (; *envp; ++envp) putenv(*envp);

        if (chdir(cwd) != 0) {
            char* error_message;
            // No need to free asprintf()-allocated memory since doing execvp() or exit() below.
            if (asprintf(&error_message, "chdir(\"%s\")", cwd) == -1) error_message = "chdir()";
            perror(error_message);
            fflush(stderr);
        }
        execvp(cmd, argv);
        // Show terminal output about failing exec() call:
        char* error_message;
        if (asprintf(&error_message, "exec(\"%s\")", cmd) == -1) error_message = "exec()";
        perror(error_message);
        _exit(1);
    }
}

static void free_strings(char** strings) {
    if (!strings) return;
    for (char** p = strings; *p; ++p) free(*p);
    free(strings);
}

// Make the partial vector safe to unwind even on allocation/conversion failure.
static int copy_strings(JNIEnv* env, jobjectArray source, char*** out) {
    jsize count = source ? (*env)->GetArrayLength(env, source) : 0;
    if (!count) return 0;
    char** strings = calloc((size_t) count + 1, sizeof(*strings));
    if (!strings) return throw_runtime_exception(env, "Cannot allocate PTY argument vector");
    *out = strings;
    for (jsize i = 0; i < count; ++i) {
        jstring value = (jstring) (*env)->GetObjectArrayElement(env, source, i);
        if (!value) {
            if ((*env)->ExceptionCheck(env)) return -1;
            return throw_runtime_exception(env, "Null entry in PTY arguments or environment");
        }
        const char* bytes = (*env)->GetStringUTFChars(env, value, NULL);
        if (!bytes) return -1;
        strings[i] = strdup(bytes);
        (*env)->ReleaseStringUTFChars(env, value, bytes);
        (*env)->DeleteLocalRef(env, value);
        if (!strings[i]) return throw_runtime_exception(env, "Cannot copy PTY argument");
    }
    return 0;
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_createSubprocess(
        JNIEnv* env,
        jclass TERMUX_UNUSED(clazz),
        jstring cmd,
        jstring cwd,
        jobjectArray args,
        jobjectArray envVars,
        jintArray processIdArray,
        jint rows,
        jint columns,
        jint cell_width,
        jint cell_height)
{
    // Reserve the PID result before opening a PTY. Once fork succeeds there must
    // be no fallible allocation between it and the Java waiter's handoff.
    if (!processIdArray || (*env)->GetArrayLength(env, processIdArray) < 1)
        return throw_runtime_exception(env, "Missing process ID output");
    if (!cmd || !cwd) return throw_runtime_exception(env, "Missing command or cwd");
    char** argv = NULL;
    char** envp = NULL;
    if (copy_strings(env, args, &argv) || copy_strings(env, envVars, &envp)) {
        free_strings(argv);
        free_strings(envp);
        return -1;
    }

    int procId = 0, ptm = -1;
    char const* cmd_cwd = (*env)->GetStringUTFChars(env, cwd, NULL);
    char const* cmd_utf8 = cmd_cwd ? (*env)->GetStringUTFChars(env, cmd, NULL) : NULL;
    // Unlike GetPrimitiveArrayCritical, ordinary array elements may be held
    // across a blocking call and a JNI exception on the pre-fork error path.
    jint* result = cmd_utf8 ? (*env)->GetIntArrayElements(env, processIdArray, NULL) : NULL;
    if (result) {
        ptm = create_subprocess(env, cmd_utf8, cmd_cwd, argv, envp, &procId, rows, columns, cell_width, cell_height);
        result[0] = procId;
        (*env)->ReleaseIntArrayElements(env, processIdArray, result, 0);
    }
    if (cmd_utf8) (*env)->ReleaseStringUTFChars(env, cmd, cmd_utf8);
    if (cmd_cwd) (*env)->ReleaseStringUTFChars(env, cwd, cmd_cwd);

    free_strings(argv);
    free_strings(envp);

    return ptm;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyWindowSize(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd, jint rows, jint cols, jint cell_width, jint cell_height)
{
    struct winsize sz = { .ws_row = (unsigned short) rows, .ws_col = (unsigned short) cols, .ws_xpixel = (unsigned short) (cols * cell_width), .ws_ypixel = (unsigned short) (rows * cell_height) };
    ioctl(fd, TIOCSWINSZ, &sz);
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyUTF8Mode(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fd)
{
    struct termios tios;
    tcgetattr(fd, &tios);
    if ((tios.c_iflag & IUTF8) == 0) {
        tios.c_iflag |= IUTF8;
        tcsetattr(fd, TCSANOW, &tios);
    }
}

/* Observe exit without releasing the child's PID. Java revokes signal authority
 * while the kernel still holds this zombie, before waitFor() is allowed to reap. */
JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_waitForExit(JNIEnv* env, jclass TERMUX_UNUSED(clazz), jint pid)
{
    siginfo_t info;
    int result;
    do {
        memset(&info, 0, sizeof(info));
        result = waitid(P_PID, (id_t) pid, &info, WEXITED | WNOWAIT);
    } while (result < 0 && errno == EINTR);
    if (result < 0) {
        char message[128];
        snprintf(message, sizeof(message), "waitid(%d) failed: %s", pid, strerror(errno));
        return throw_runtime_exception(env, message);
    }
    if (info.si_pid != pid) return throw_runtime_exception(env, "waitid returned an unexpected child");
    if (info.si_code == CLD_EXITED) return info.si_status;
    if (info.si_code == CLD_KILLED || info.si_code == CLD_DUMPED) return -info.si_status;
    return throw_runtime_exception(env, "waitid returned a non-terminal child state");
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_waitFor(JNIEnv* env, jclass TERMUX_UNUSED(clazz), jint pid)
{
    int status;
    pid_t result;
    do {
        result = waitpid(pid, &status, 0);
    } while (result < 0 && errno == EINTR);
    if (result != pid) {
        char message[128];
        snprintf(message, sizeof(message), "waitpid(%d) failed: %s", pid, strerror(errno));
        return throw_runtime_exception(env, message);
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return -WTERMSIG(status);
    return throw_runtime_exception(env, "waitpid returned a non-terminal child state");
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_close(JNIEnv* TERMUX_UNUSED(env), jclass TERMUX_UNUSED(clazz), jint fileDescriptor)
{
    close(fileDescriptor);
}
