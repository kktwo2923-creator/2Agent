/* Tiny foreground resolver: use Bionic getaddrinfo (Android netd), never
 * interpret network response bytes as code, never open a listening socket. */
#include <arpa/inet.h>
#include <netdb.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 2 || getuid() < 10000 || geteuid() != getuid()) return 64;
    size_t len = strlen(argv[1]);
    if (len == 0 || len > 254) return 64;
    struct addrinfo hints = { .ai_family = AF_UNSPEC, .ai_socktype = SOCK_STREAM };
    struct addrinfo *result = NULL;
    if (getaddrinfo(argv[1], NULL, &hints, &result)) return 68;
    int count = 0;
    for (struct addrinfo *p = result; p && count < 32; p = p->ai_next) {
        char ip[INET6_ADDRSTRLEN];
        const void *addr;
        if (p->ai_family == AF_INET)
            addr = &((struct sockaddr_in *)p->ai_addr)->sin_addr;
        else if (p->ai_family == AF_INET6)
            addr = &((struct sockaddr_in6 *)p->ai_addr)->sin6_addr;
        else continue;
        if (inet_ntop(p->ai_family, addr, ip, sizeof(ip))) {
            if (puts(ip) < 0) break;
            count++;
        }
    }
    freeaddrinfo(result);
    return count ? 0 : 68;
}
