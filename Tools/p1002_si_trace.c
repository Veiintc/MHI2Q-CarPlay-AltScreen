/* Numeric, in-memory diagnostics. Only the existing root-only SI socket exposes them. */
#include "p1002_si_trace.h"
#include <errno.h>
#include <inttypes.h>
#include <pthread.h>
#include <stdio.h>
#include <sys/socket.h>
#include <time.h>

#define TRACE_CAPACITY 64u

struct trace_entry {
    uint64_t milliseconds;
    enum p1002_si_event event;
    int32_t first, second, third;
};

static pthread_mutex_t trace_lock = PTHREAD_MUTEX_INITIALIZER;
static struct trace_entry entries[TRACE_CAPACITY];
static struct trace_entry last_state;
static int state_seen;
static unsigned next_entry, entry_count;
static const char *const event_names[] = {
    "state", "activate", "connect", "connector", "prepare", "cleanup",
    "dio_gate", "dio_spawn", "child_event"
};

void p1002_si_record(enum p1002_si_event event, int32_t first, int32_t second, int32_t third)
{
    int saved_errno = errno;
    struct timespec now;
    pthread_mutex_lock(&trace_lock);
    if (event != P1002_SI_STATE || !state_seen || first != last_state.first ||
        second != last_state.second || third != last_state.third) {
        uint64_t ms = clock_gettime(CLOCK_MONOTONIC, &now) == 0 ?
            (uint64_t)now.tv_sec * 1000 + (unsigned)now.tv_nsec / 1000000 : 0;
        struct trace_entry entry = {ms, event, first, second, third};
        entries[next_entry] = entry;
        next_entry = (next_entry + 1) % TRACE_CAPACITY;
        if (entry_count < TRACE_CAPACITY) ++entry_count;
        if (event == P1002_SI_STATE) {
            last_state = entry;
            state_seen = 1;
        }
    }
    pthread_mutex_unlock(&trace_lock);
    errno = saved_errno;
}

void p1002_si_dump(int fd)
{
    struct trace_entry snapshot[TRACE_CAPACITY];
    pthread_mutex_lock(&trace_lock);
    unsigned count = entry_count;
    unsigned first = (next_entry + TRACE_CAPACITY - count) % TRACE_CAPACITY;
    for (unsigned index = 0; index < count; ++index)
        snapshot[index] = entries[(first + index) % TRACE_CAPACITY];
    pthread_mutex_unlock(&trace_lock);

    char output[TRACE_CAPACITY * 80 + 64] = "P1002_SI_TRACE_V1\n";
    size_t used = sizeof("P1002_SI_TRACE_V1\n") - 1;
    for (unsigned index = 0; index < count; ++index) {
        const struct trace_entry *entry = &snapshot[index];
        int written = snprintf(output + used, sizeof(output) - used,
            "%" PRIu64 "\t%s\t%" PRId32 "\t%" PRId32 "\t%" PRId32 "\n",
            entry->milliseconds, event_names[entry->event], entry->first, entry->second, entry->third);
        if (written < 0 || (size_t)written >= sizeof(output) - used) return;
        used += (size_t)written;
    }
    for (size_t sent = 0; sent < used;) {
        ssize_t result = send(fd, output + sent, used - sent, 0);
        if (result < 0 && errno == EINTR) continue;
        if (result <= 0) return;
        sent += (size_t)result;
    }
}
