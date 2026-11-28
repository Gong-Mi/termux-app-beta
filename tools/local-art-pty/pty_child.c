/* Owned deterministic PTY peer. Never touches another terminal or process. */
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

static long monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000L + ts.tv_nsec / 1000000;
}
static void emit(const char *s) {
    size_t n = strlen(s);
    while (n) {
        ssize_t r = write(STDOUT_FILENO, s, n);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) _exit(71);
        s += r;
        n -= (size_t)r;
    }
}
int main(int argc, char **argv) {
    if (argc != 3) return 64;
    struct termios t;
    if (tcgetattr(STDIN_FILENO, &t)) return 65;
    cfmakeraw(&t);
    if (tcsetattr(STDIN_FILENO, TCSANOW, &t)) return 66;
    char path[4096];
    if (snprintf(path, sizeof(path), "%s/child.pid", argv[2]) >= (int)sizeof(path)) return 67;
    FILE *f = fopen(path, "w");
    if (!f) return 68;
    fprintf(f, "%ld\n", (long)getpid());
    fclose(f);
    emit("PTY-READY\r\n");
    if (!strcmp(argv[1], "tail")) {
        emit("TAIL-BEGIN\r\n");
        for (unsigned i = 0; i < 192; ++i) {
            char row[128];
            snprintf(row, sizeof(row), "ROW-%03u abcdefghijklmnopqrstuvwxyz0123456789\r\n", i);
            emit(row);
        }
        emit("TAIL-END\r\n");
        return 23;
    }
    if (strcmp(argv[1], "blocked") && strcmp(argv[1], "resume")) return 69;
    if (snprintf(path, sizeof(path), "%s/release", argv[2]) >= (int)sizeof(path)) return 67;
    /* Do not consume stdin until the parent has observed real PTY backpressure. */
    long end = monotonic_ms() + 15000;
    while (access(path, F_OK) != 0 && monotonic_ms() < end) usleep(1000);
    if (access(path, F_OK) != 0) return 70;
    if (!strcmp(argv[1], "resume")) {
        size_t received = 0;
        while (received < 1024 * 1024 && monotonic_ms() < end) {
            struct pollfd p = {.fd=STDIN_FILENO, .events=POLLIN};
            int ready = poll(&p, 1, 100);
            if (ready < 0 && errno == EINTR) continue;
            if (ready <= 0) continue;
            char buf[4096];
            ssize_t n = read(STDIN_FILENO, buf, sizeof(buf));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) return 72;
            for (ssize_t i = 0; i < n; ++i) if (buf[i] != 'P') return 73;
            received += (size_t)n;
        }
        if (received != 1024 * 1024) return 74;
        emit("PASTE-DRAINED-EXACT\r\n");
    }
    return 23;
}