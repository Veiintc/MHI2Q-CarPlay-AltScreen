/* Fault-injected transport regression; the production queue implementation is
 * included so short writes/EINTR/EAGAIN are deterministic. */
#include <assert.h>
#include <errno.h>
#include <netinet/in.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
static unsigned char transmitted[4096];
static size_t transmitted_count;
static int scripted, attempt, blocked;

/* Record sends with optional transport faults. Parameters match POSIX send.
 * Returns bytes accepted, or -1 with injected errno; never touches the socket. */
static ssize_t fault_send(int fd, const void *data, size_t bytes, int flags) {
    (void)fd;
    (void)flags;
    if (blocked) {
        errno = EAGAIN;
        return -1;
    }
    if (scripted) {
        ++attempt;
        if (attempt == 1)
            bytes = 7;
        if (attempt == 2) {
            errno = EINTR;
            return -1;
        }
        if (attempt == 3)
            bytes = 13;
        if (attempt == 4) {
            errno = EAGAIN;
            return -1;
        }
    }
    assert(transmitted_count + bytes <= sizeof(transmitted));
    memcpy(transmitted + transmitted_count, data, bytes);
    transmitted_count += bytes;
    return (ssize_t)bytes;
}
#define send fault_send
#include "server.c"
#undef send

/* Check packet identity, zero header padding and the complete layout payload.
 * Parameters: packet index, event and optional layout. Returns nothing. */
static void packet(unsigned index, unsigned event, const uint8_t *layout) {
    const uint8_t *p = transmitted + index * CR_PKT_SIZE;
    assert(transmitted_count >= (index + 1) * CR_PKT_SIZE);
    assert(p[0] == event && p[1] == 0);
    if (layout)
        assert(!memcmp(p + 2, layout, 46));
}

/* Exercise ordered events, fault recovery, partial commands, reconnect replay
 * and overflow fail-closed. No parameters. Returns zero on all assertions. */
int main(void) {
    int pair[2], listener, accepted;
    struct sockaddr_in addr;
    socklen_t length = sizeof(addr);
    uint8_t layout[46], commands[96];
    cr_cmd_t command;
    for (unsigned i = 0; i < 46; ++i)
        layout[i] = (uint8_t)(i * 3);
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
    g_server_fd = pair[0];
    set_nonblocking(pair[0]);
    cr_server_set_rgi_layout(layout);
    assert(!transmitted_count); /* layout waits for READY */
    scripted = 1;
    cr_server_mark_ready();
    /* The following layout enqueue flushes and resumes the partial READY. */
    cr_server_mark_frame_ready();
    cr_server_mark_frame_cleared();
    flush_event_queue();
    assert(transmitted_count == 4 * CR_PKT_SIZE && !g_event_count && !g_event_offset);
    packet(0, EVT_READY, NULL);
    packet(1, EVT_RGI_LAYOUT, layout);
    packet(2, EVT_FRAME_READY, NULL);
    packet(3, EVT_FRAME_CLEARED, NULL);
    memset(commands, 0x55, sizeof(commands));
    commands[0] = CMD_CLEAR;
    commands[48] = CMD_RGI_FIELDS;
    assert(write(pair[1], commands, 17) == 17);
    cr_server_poll();
    assert(!cr_server_read_cmd(&command));
    assert(write(pair[1], commands + 17, 79) == 79);
    cr_server_poll();
    assert(cr_server_read_cmd(&command) && command.cmd == CMD_CLEAR);
    assert(cr_server_read_cmd(&command) && command.cmd == CMD_RGI_FIELDS);
    assert(!cr_server_read_cmd(&command));
    close(pair[1]);
    cr_server_poll();
    assert(cr_server_peer_closed() && !g_frame_ready_sent && !g_event_count);
    cr_server_clear_peer_closed();
    listener = socket(AF_INET, SOCK_STREAM, 0);
    assert(listener >= 0);
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    assert(!bind(listener, (struct sockaddr *)&addr, sizeof(addr)));
    assert(!getsockname(listener, (struct sockaddr *)&addr, &length));
    assert(!listen(listener, 1));
    g_target_port = ntohs(addr.sin_port);
    g_last_retry.tv_sec = 0;
    transmitted_count = 0;
    scripted = 0;
    cr_server_poll();
    accepted = accept(listener, NULL, NULL);
    assert(accepted >= 0);
    assert(transmitted_count == 2 * CR_PKT_SIZE);
    packet(0, EVT_READY, NULL);
    packet(1, EVT_RGI_LAYOUT, layout);
    /* Stale FRAME_READY is deliberately absent on a new connection. */
    blocked = 1;
    for (unsigned i = 0; i <= EVENT_QUEUE_SIZE; ++i)
        cr_server_mark_frame_cleared();
    assert(g_server_fd == -1 && cr_server_peer_closed() && !g_event_count);
    close(accepted);
    close(listener);
    cr_server_shutdown();
    puts("V41_TRANSPORT_FRAGMENT_BARRIER_RECONNECT=PASS");
    return 0;
}
