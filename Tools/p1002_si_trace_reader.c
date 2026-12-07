/* Read at most one bounded diagnostic snapshot from the local SI socket. */
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

int main(void)
{
    struct sockaddr_un address;
    memset(&address, 0, sizeof(address));
    address.sun_family = AF_UNIX;
    strcpy(address.sun_path, "/tmp/mhi2q_si_control.sock");
    struct timeval timeout = {2, 0};
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) { perror("socket"); return 1; }
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) ||
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) ||
        connect(fd, (struct sockaddr *)&address, sizeof(address)) ||
        send(fd, "TRACE\n", 6, 0) != 6) {
        perror("SI trace request");
        close(fd);
        return 1;
    }
    char output[64u * 80u + 65u];
    size_t used = 0;
    while (used < sizeof(output)) {
        ssize_t received = recv(fd, output + used, sizeof(output) - used, 0);
        if (received < 0 && errno == EINTR) continue;
        if (received < 0) { perror("SI trace reply"); close(fd); return 1; }
        if (received == 0) break;
        used += (size_t)received;
    }
    close(fd);
    static const char header[] = "P1002_SI_TRACE_V1\n";
    if (used < sizeof(header) - 1 || used >= sizeof(output) ||
        memcmp(output, header, sizeof(header) - 1) || output[used - 1] != '\n') {
        fputs("SI trace response is missing or invalid\n", stderr);
        return 1;
    }
    return fwrite(output, 1, used, stdout) != used || fflush(stdout) != 0;
}
