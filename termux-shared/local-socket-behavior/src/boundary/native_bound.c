#include <stdio.h>
#include <sys/un.h>
#include <sys/socket.h>

#define EXPLICIT_BOUNDARY 108

int main(void) {
    long sun_path_size = (long) sizeof(((struct sockaddr_un *) 0)->sun_path);
    long sockaddr_size = (long) sizeof(struct sockaddr_un);
    long family_size = (long) sizeof(sa_family_t);
    int native_limit = (int) (sockaddr_size - family_size);
    int effective_boundary = EXPLICIT_BOUNDARY < native_limit
            ? EXPLICIT_BOUNDARY : native_limit;

    printf("sizeof(sun_path)=%ld sizeof(sockaddr_un)=%ld sa_family_t=%ld\n",
           sun_path_size, sockaddr_size, family_size);
    for (int chars = 106; chars <= 109; ++chars) {
        int rejected = chars >= EXPLICIT_BOUNDARY || chars >= native_limit;
        printf("chars=%d nativeRejects=%d\n", chars, rejected);
    }
    printf("NATIVE_BOUNDARY: effective reject at chars>=%d\n", effective_boundary);
    return 0;
}
