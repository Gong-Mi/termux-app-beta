// L4-05 RED fact probe: closing a listening fd from another thread must not
// be mistaken for a reliable wake-up of a thread blocked in accept().
// Uses an abstract UNIX socket so the probe creates no filesystem socket.
#include <stdatomic.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <pthread.h>
#include <unistd.h>
#include <errno.h>

static int listen_fd = -1;
static atomic_int accept_started = 0;
static atomic_int accept_done = 0;
static atomic_int accept_ret = -999;
static atomic_int accept_errno = 0;

static void *accept_thread(void *unused) {
    (void) unused;
    atomic_store(&accept_started, 1);
    int ret = accept(listen_fd, NULL, NULL);
    int saved_errno = ret == -1 ? errno : 0;
    atomic_store(&accept_ret, ret);
    atomic_store(&accept_errno, saved_errno);
    atomic_store(&accept_done, 1);
    return NULL;
}

static int bind_abstract_listener(void) {
    struct sockaddr_un address;
    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    address.sun_path[0] = '\0';
    snprintf(address.sun_path + 1, sizeof(address.sun_path) - 1,
             "ls-close-wake-%ld", (long) getpid());
    socklen_t length = (socklen_t) (offsetof(struct sockaddr_un, sun_path) +
                         1 + strlen(address.sun_path + 1));

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd == -1) return -1;
    if (bind(fd, (struct sockaddr *) &address, length) == -1 || listen(fd, 4) == -1) {
        int saved_errno = errno;
        close(fd);
        errno = saved_errno;
        return -1;
    }
    return fd;
}

int main(void) {
    listen_fd = bind_abstract_listener();
    if (listen_fd == -1) {
        perror("bind_abstract_listener");
        return 2;
    }

    pthread_t thread;
    if (pthread_create(&thread, NULL, accept_thread, NULL) != 0) {
        perror("pthread_create");
        close(listen_fd);
        return 2;
    }
    while (!atomic_load(&accept_started)) usleep(1000);
    usleep(200 * 1000);

    printf("phase1: accept blocked (no client)\n");
    printf("closing listen_fd=%d from main thread\n", listen_fd);
    fflush(stdout);
    close(listen_fd);

    for (int i = 0; i < 1000 && !atomic_load(&accept_done); ++i) usleep(1000);
    if (!atomic_load(&accept_done)) {
        printf("RESULT: accept STILL BLOCKED after close()\n");
        fflush(stdout);
        // Intentionally do not join: the blocked thread is the RED witness.
        // Returning from main terminates this disposable probe process.
        return 0;
    }

    printf("RESULT: accept woke after close(), ret=%d errno=%d\n",
           atomic_load(&accept_ret), atomic_load(&accept_errno));
    pthread_join(thread, NULL);
    return 0;
}
