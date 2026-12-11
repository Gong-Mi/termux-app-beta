#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/perf_event.h>
#include <linux/seccomp.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define REQ_BEGIN 1
#define REQ_END 2
#define REQ_MAGIC 0x54585046u
#define MAX_EVENTS 256
#define MAX_ENV 32

struct request { uint32_t magic, op; };
struct response {
    int64_t value;
    int32_t error, count;
    uint64_t affinity_checks, affinity_failures;
};
struct ready { int32_t uid, gid, nnp; };
struct session {
    int fds[MAX_EVENTS];
    pid_t tids[MAX_EVENTS];
    size_t count;
    uint64_t checks, failures;
};
struct identity {
    int uid, gid, nnp;
    uint64_t cap_eff;
    long starttime;
    char context[128];
};

static int write_full(int fd, const void *buf, size_t n) {
    const char *p = buf;
    while (n) {
        ssize_t k = write(fd, p, n);
        if (k < 0 && errno == EINTR) continue;
        if (k <= 0) return -1;
        p += k; n -= (size_t)k;
    }
    return 0;
}
static int read_full(int fd, void *buf, size_t n) {
    char *p = buf;
    while (n) {
        ssize_t k = read(fd, p, n);
        if (k < 0 && errno == EINTR) continue;
        if (k <= 0) return -1;
        p += k; n -= (size_t)k;
    }
    return 0;
}
static int64_t mono_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) return -1;
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}
static int parse_long(const char *s, long min, long max, long *out) {
    char *end = NULL;
    errno = 0;
    long v = strtol(s, &end, 10);
    if (errno || !end || *end || v < min || v > max) return -1;
    *out = v;
    return 0;
}
static int pin_cpu(int cpu) {
    cpu_set_t set;
    CPU_ZERO(&set); CPU_SET(cpu, &set);
    if (sched_setaffinity(0, sizeof(set), &set)) return errno;
    return sched_getcpu() == cpu ? 0 : EBUSY;
}
static void close_session(struct session *s) {
    for (size_t i = 0; i < s->count; i++) close(s->fds[i]);
    memset(s, 0, sizeof(*s));
}
static void kill_owned(pid_t child) {
    kill(-child, SIGKILL);
    kill(child, SIGKILL);
    while (waitpid(child, NULL, 0) < 0 && errno == EINTR) {}
}
static void close_child_fds(int ready, int go, int req, int reply) {
    DIR *d = opendir("/proc/self/fd");
    if (!d) return;
    int own = dirfd(d);
    struct dirent *e;
    while ((e = readdir(d))) {
        char *end = NULL;
        long fd = strtol(e->d_name, &end, 10);
        if (!end || *end || fd < 0 || fd > INT32_MAX) continue;
        if (fd <= 2 || fd == own || fd == ready || fd == go || fd == req || fd == reply) continue;
        close((int)fd);
    }
    closedir(d);
}
static int read_identity(pid_t child, struct identity *out) {
    char path[128];
    snprintf(path, sizeof(path), "/proc/%d/status", child);
    FILE *f = fopen(path, "re");
    if (!f) return errno;
    char line[512];
    int have_uid = 0, have_gid = 0, have_cap = 0, have_nnp = 0;
    while (fgets(line, sizeof(line), f)) {
        unsigned u;
        if (sscanf(line, "Uid:\t%u", &u) == 1) { out->uid = (int)u; have_uid = 1; }
        else if (sscanf(line, "Gid:\t%u", &u) == 1) { out->gid = (int)u; have_gid = 1; }
        else if (strncmp(line, "CapEff:", 7) == 0) {
            char *p = line + 7; while (isspace(*p)) p++;
            out->cap_eff = strtoull(p, NULL, 16); have_cap = 1;
        } else if (strncmp(line, "NoNewPrivs:", 11) == 0) {
            out->nnp = atoi(line + 11); have_nnp = 1;
        }
    }
    int saved = ferror(f) ? EIO : 0;
    fclose(f);
    if (saved) return saved;
    snprintf(path, sizeof(path), "/proc/%d/stat", child);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return errno;
    char statbuf[1024];
    ssize_t n = read(fd, statbuf, sizeof(statbuf)-1);
    int read_errno = errno;
    close(fd);
    if (n <= 0) return n < 0 ? read_errno : EIO;
    statbuf[n] = 0;
    char *end = strrchr(statbuf, ')');
    if (!end || end[1] != ' ') return EIO;
    char *fields = end + 2;
    int field = 3;
    char *save = NULL;
    out->starttime = -1;
    for (char *tok = strtok_r(fields, " ", &save); tok; tok = strtok_r(NULL, " ", &save), field++) {
        if (field == 22) { out->starttime = strtol(tok, NULL, 10); break; }
    }
    snprintf(path, sizeof(path), "/proc/%d/attr/current", child);
    fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        n = read(fd, out->context, sizeof(out->context)-1);
        close(fd);
        if (n > 0) out->context[n] = 0; else out->context[0] = 0;
    } else out->context[0] = 0;
    size_t len = strlen(out->context);
    if (len && out->context[len-1] == '\n') out->context[len-1] = 0;
    return have_uid && have_gid && have_cap && have_nnp && out->starttime > 0 ? 0 : EIO;
}
static int check_tid_cpu(pid_t tid, int cpu, struct session *s) {
    cpu_set_t set;
    if (sched_getaffinity(tid, sizeof(set), &set)) {
        if (errno == ESRCH) return 0;
        s->failures++;
        return errno;
    }
    s->checks++;
    if (CPU_COUNT(&set) != 1 || !CPU_ISSET(cpu, &set)) {
        s->failures++;
        return EBUSY;
    }
    return 0;
}
static int begin_session(pid_t child, int cpu, struct session *s) {
    memset(s, 0, sizeof(*s));
    char path[128];
    snprintf(path, sizeof(path), "/proc/%d/task", child);
    DIR *d = opendir(path);
    if (!d) return errno;
    struct dirent *e;
    int failure = 0;
    while (!failure && (e = readdir(d))) {
        char *end = NULL;
        long tid = strtol(e->d_name, &end, 10);
        if (!end || *end || tid <= 0 || tid > INT32_MAX) continue;
        failure = check_tid_cpu((pid_t)tid, cpu, s);
        if (failure) break;
        if (s->count == MAX_EVENTS) { failure = E2BIG; break; }
        struct perf_event_attr attr;
        memset(&attr, 0, sizeof(attr));
        attr.size = sizeof(attr);
        attr.type = PERF_TYPE_HARDWARE;
        attr.config = PERF_COUNT_HW_INSTRUCTIONS;
        attr.disabled = 1;
        attr.exclude_kernel = 1;
        attr.exclude_hv = 1;
        int fd = (int)syscall(__NR_perf_event_open, &attr, (pid_t)tid, -1, -1, 0);
        if (fd < 0) {
            if (errno == ESRCH) continue;
            failure = errno; break;
        }
        if (ioctl(fd, PERF_EVENT_IOC_RESET, 0) || ioctl(fd, PERF_EVENT_IOC_ENABLE, 0)) {
            failure = errno; close(fd); break;
        }
        s->fds[s->count] = fd;
        s->tids[s->count] = (pid_t)tid;
        s->count++;
    }
    closedir(d);
    if (!failure && !s->count) failure = ESRCH;
    if (failure) close_session(s);
    return failure;
}
static struct response end_session(struct session *s, int cpu) {
    struct response r = {.value = -1, .error = 0, .count = (int)s->count};
    uint64_t total = 0;
    for (size_t i = 0; i < s->count; i++) {
        int e = check_tid_cpu(s->tids[i], cpu, s);
        if (e && !r.error) r.error = e;
        if (ioctl(s->fds[i], PERF_EVENT_IOC_DISABLE, 0) && !r.error) r.error = errno;
        uint64_t value = 0;
        ssize_t n = read(s->fds[i], &value, sizeof(value));
        if (n != (ssize_t)sizeof(value)) {
            if (!r.error) r.error = n < 0 ? errno : EIO;
        } else total += value;
    }
    r.affinity_checks = s->checks;
    r.affinity_failures = s->failures;
    if (s->failures && !r.error) r.error = EBUSY;
    if (!total && !r.error) r.error = ENODATA;
    if (!r.error) r.value = (int64_t)total;
    close_session(s);
    return r;
}
static int send_response(int fd, int64_t value, int error, int count, struct session *s) {
    struct response r = {.value = value, .error = error, .count = count,
                         .affinity_checks = s ? s->checks : 0,
                         .affinity_failures = s ? s->failures : 0};
    return write_full(fd, &r, sizeof(r));
}
static int lock_affinity_syscall(void) {
    struct sock_filter code[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_sched_setaffinity, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | (EPERM & SECCOMP_RET_DATA)),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = {.len = (unsigned short)(sizeof(code)/sizeof(code[0])), .filter = code};
    return prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog, 0, 0);
}

static int allowed_env_name(const char *s, size_t n) {
    static const char *names[] = {"ANDROID_DATA", "ANDROID_ROOT", "ANDROID_ART_ROOT",
        "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "TMPDIR", "HOME"};
    for (size_t i = 0; i < sizeof(names)/sizeof(names[0]); i++)
        if (strlen(names[i]) == n && !memcmp(names[i], s, n)) return 1;
    return 0;
}

int main(int argc, char **argv) {
    long uid = -1, cpu = -1, timeout = 60;
    char *envs[MAX_ENV]; int envc = 0;
    int i = 1;
    for (; i < argc; i++) {
        if (!strcmp(argv[i], "--")) { i++; break; }
        if (i + 1 >= argc) return 64;
        if (!strcmp(argv[i], "--uid")) { if (parse_long(argv[++i], 1, 65535, &uid)) return 64; }
        else if (!strcmp(argv[i], "--cpu")) { if (parse_long(argv[++i], 0, CPU_SETSIZE-1, &cpu)) return 64; }
        else if (!strcmp(argv[i], "--timeout")) { if (parse_long(argv[++i], 2, 600, &timeout)) return 64; }
        else if (!strcmp(argv[i], "--env")) {
            char *v = argv[++i], *eq = strchr(v, '=');
            if (!eq || eq == v || !allowed_env_name(v, (size_t)(eq-v)) || envc == MAX_ENV) return 64;
            envs[envc++] = v;
        } else return 64;
    }
    if (getuid() != 0 || uid <= 0 || cpu < 0 || i >= argc || argv[i][0] != '/') return 64;
    int pin_error = pin_cpu((int)cpu);
    if (pin_error) { fprintf(stderr, "CPU_PIN_FAIL errno=%d\n", pin_error); return 65; }
    if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0)) return 65;
    int ready[2], go[2], req[2], reply[2];
    if (pipe(ready) || pipe(go) || pipe(req) || pipe(reply)) return 70;
    pid_t child = fork();
    if (child < 0) return 70;
    if (child == 0) {
        setpgid(0, 0);
        close(ready[0]); close(go[1]); close(req[0]); close(reply[1]);
        close_child_fds(ready[1], go[0], req[1], reply[0]);
        if (prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0) || setgroups(0, NULL) ||
                setresgid((uid_t)uid, (uid_t)uid, (uid_t)uid) ||
                setresuid((uid_t)uid, (uid_t)uid, (uid_t)uid) ||
                prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) ||
                lock_affinity_syscall()) _exit(71);
        struct ready rd = {(int)getuid(), (int)getgid(), prctl(PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0)};
        if (write_full(ready[1], &rd, sizeof(rd))) _exit(72);
        char byte;
        if (read_full(go[0], &byte, 1) || byte != 'G') _exit(73);
        clearenv();
        setenv("PATH", "/system/bin", 1);
        for (int j = 0; j < envc; j++) {
            char *eq = strchr(envs[j], '='); *eq = 0;
            if (setenv(envs[j], eq+1, 1)) _exit(74);
        }
        char req_text[32], reply_text[32];
        snprintf(req_text, sizeof(req_text), "%d", req[1]);
        snprintf(reply_text, sizeof(reply_text), "%d", reply[0]);
        setenv("TERMUX_PERF_REQUEST_FD", req_text, 1);
        setenv("TERMUX_PERF_RESPONSE_FD", reply_text, 1);
        execv(argv[i], &argv[i]);
        _exit(127);
    }
    close(ready[1]); close(go[0]); close(req[1]); close(reply[0]);
    setpgid(child, child);
    struct ready rd;
    if (read_full(ready[0], &rd, sizeof(rd)) || rd.uid != uid || rd.gid != uid || rd.nnp != 1) {
        kill_owned(child); return 75;
    }
    struct identity id; memset(&id, 0, sizeof(id));
    int identity_error = read_identity(child, &id);
    if (identity_error || id.uid != uid || id.gid != uid || id.nnp != 1 || id.cap_eff != 0) {
        kill_owned(child); return 76;
    }
    if (write_full(go[1], "G", 1)) { kill_owned(child); return 77; }
    close(go[1]); close(ready[0]);
    int64_t deadline = mono_ms() + timeout * 1000;
    struct session s; memset(&s, 0, sizeof(s));
    int active = 0, child_done = 0, status = 0, timed_out = 0, protocol_error = 0;
    while (!child_done) {
        int64_t left = deadline - mono_ms();
        if (left <= 0) { timed_out = 1; kill_owned(child); child_done = 1; status = 0; break; }
        pid_t w = waitpid(child, &status, WNOHANG);
        if (w == child) { child_done = 1; break; }
        if (w < 0 && errno != EINTR) { protocol_error = errno; break; }
        struct pollfd p = {.fd = req[0], .events = POLLIN};
        int wait = left > 20 ? 20 : (int)left;
        int pr = poll(&p, 1, wait);
        if (pr < 0 && errno == EINTR) continue;
        if (pr < 0) { protocol_error = errno; break; }
        if (active) {
            for (size_t j = 0; j < s.count; j++) check_tid_cpu(s.tids[j], (int)cpu, &s);
        }
        if (pr == 0) continue;
        if (p.revents & (POLLERR | POLLNVAL)) { protocol_error = EIO; break; }
        if (p.revents & POLLHUP) {
            w = waitpid(child, &status, 0);
            if (w == child) child_done = 1; else protocol_error = errno;
            break;
        }
        if (!(p.revents & POLLIN)) continue;
        struct request q;
        if (read_full(req[0], &q, sizeof(q))) {
            w = waitpid(child, &status, 0);
            if (w == child) child_done = 1; else protocol_error = errno;
            break;
        }
        if (q.magic != REQ_MAGIC) { protocol_error = EBADMSG; break; }
        if (q.op == REQ_BEGIN && !active) {
            int e = begin_session(child, (int)cpu, &s);
            active = e == 0;
            if (send_response(reply[1], active ? 1 : 0, e, (int)s.count, &s)) protocol_error = EPIPE;
        } else if (q.op == REQ_END && active) {
            struct response r = end_session(&s, (int)cpu);
            active = 0;
            if (write_full(reply[1], &r, sizeof(r))) protocol_error = EPIPE;
        } else {
            if (send_response(reply[1], 0, EINVAL, 0, &s)) protocol_error = EPIPE;
        }
        if (protocol_error) break;
    }
    if (active) close_session(&s);
    if (protocol_error && !child_done) { kill_owned(child); child_done = 1; status = 0; }
    close(req[0]); close(reply[1]);
    int exit_code = -1;
    if (child_done && !timed_out && !protocol_error) {
        if (WIFEXITED(status)) exit_code = WEXITSTATUS(status);
        else if (WIFSIGNALED(status)) exit_code = 128 + WTERMSIG(status);
    }
    printf("ROOT_PERF_SUPERVISOR\t{\"child_uid\":%d,\"child_gid\":%d,\"no_new_privs\":%d,"
           "\"cap_eff\":%llu,\"cpu\":%ld,\"affinity_locked\":true,\"pid\":%d,\"starttime\":%ld,\"selinux_context\":\"%s\","
           "\"timed_out\":%s,\"protocol_error\":%d,\"child_exit\":%d}\n",
           id.uid, id.gid, id.nnp, (unsigned long long)id.cap_eff, cpu, child, id.starttime,
           id.context[0] ? id.context : "UNREADABLE", timed_out ? "true" : "false",
           protocol_error, exit_code);
    fflush(stdout);
    if (timed_out) return 124;
    if (protocol_error) return 78;
    return exit_code < 0 ? 79 : exit_code;
}
