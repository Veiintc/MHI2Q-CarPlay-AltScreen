/* Read-only QNX resource and interface sampler for the CarPlay diagnostics. */
#include <devctl.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <inttypes.h>
#include <net/if.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/procfs.h>
#include <sys/socket.h>
#include <sys/sockio.h>
#include <sys/stat.h>
#include <sys/syspage.h>
#include <time.h>
#include <unistd.h>

#define MAX_MAPS 32768

static const char *const components[] = {
    "smartphone_integrator", "dio_manager", "btstack", "lsd", "j9", "j9vm",
    "mhi2q-wireless-daemon", "wireless-daemon", "wireless_runtime",
    "wireless_dio_supervisor_bin",
    "io-pkt-v6-hc", "mdnsd"
};

static const char *const interfaces[] = {"uap0", "carplay0"};

static uint64_t monotonic_ns(void)
{
    struct timespec stamp;
    if (clock_gettime(CLOCK_MONOTONIC, &stamp) != 0) return 0;
    return (uint64_t)stamp.tv_sec * UINT64_C(1000000000) + stamp.tv_nsec;
}

static uint64_t physical_ram(void)
{
    long pages = sysconf(_SC_PHYS_PAGES);
    long page_size = sysconf(_SC_PAGESIZE);
    if (pages > 0 && page_size > 0) return (uint64_t)pages * (uint64_t)page_size;

    const char *configured = getenv("P1002_TOTAL_RAM_BYTES");
    if (!configured || !*configured) return 0;
    char *end;
    errno = 0;
    uint64_t total = strtoull(configured, &end, 10);
    return !errno && !*end ? total : 0;
}

static void sample_system(uint64_t stamp, int kernel, uint64_t ram)
{
    unsigned cpus = _syspage_ptr->num_cpu;
    uint64_t idle = 0;
    unsigned observed = 0;
    for (pthread_t tid = 1; tid <= (pthread_t)cpus; ++tid) {
        procfs_status thread = {0};
        thread.tid = tid;
        if (kernel < 0 || devctl(kernel, DCMD_PROC_TIDSTATUS, &thread, sizeof(thread), NULL) != 0 ||
            thread.pid != 1 || thread.tid != tid) break;
        idle += thread.sutime;
        ++observed;
    }
    struct stat procfs;
    printf("system\t%" PRIu64 "\t%u\t", stamp, cpus);
    if (cpus && observed == cpus) printf("%" PRIu64, idle);
    else fputs("-", stdout);
    printf("\t%" PRIu64 "\t", ram);
    /* QNX procfs reports available physical memory as the root directory size. */
    if (stat("/proc", &procfs) == 0 && procfs.st_size >= 0 && (uint64_t)procfs.st_size <= ram)
        printf("%" PRIu64, (uint64_t)procfs.st_size);
    else fputs("-", stdout);
    fputc('\n', stdout);
}

static const char *component_name(int fd)
{
    union { procfs_debuginfo header; char buffer[1024]; } executable = {0};
    if (devctl(fd, DCMD_PROC_MAPDEBUG_BASE, &executable, sizeof(executable), NULL) != 0) return NULL;
    executable.buffer[sizeof(executable.buffer) - 1] = '\0';
    const char *path = executable.header.path;
    const char *name = strrchr(path, '/');
    name = name ? name + 1 : path;
    if (strncmp(name, "p1002_usage_probe.", sizeof("p1002_usage_probe.") - 1) == 0 ||
        strcmp(name, "p1002_usage_probe") == 0) return "p1002_usage_probe";
    for (unsigned i = 0; i < sizeof(components) / sizeof(components[0]); ++i)
        if (strcmp(name, components[i]) == 0) return components[i];
    return NULL;
}

static int process_memory(int fd, uint64_t *mapped, uint64_t *private_ram)
{
    int count = 0;
    if (devctl(fd, DCMD_PROC_MAPINFO, NULL, 0, &count) != 0 || count < 1 || count > MAX_MAPS) return -1;
    if (count <= MAX_MAPS - 8) count += 8;
    procfs_mapinfo *maps = malloc((size_t)count * sizeof(*maps));
    if (!maps) return -1;
    int actual = 0;
    int rc = devctl(fd, DCMD_PROC_MAPINFO, maps, (size_t)count * sizeof(*maps), &actual);
    if (rc == 0 && actual > 0 && actual <= count) {
        *mapped = 0;
        *private_ram = 0;
        int has_page_flags = 0;
        for (int i = 0; i < actual; ++i) {
            *mapped += maps[i].size;
            if (maps[i].flags & (PG_HWMAPPED | PG_REFERENCED | PG_MODIFIED)) has_page_flags = 1;
            if (maps[i].dev == 2 && (maps[i].flags & PG_HWMAPPED) &&
                (maps[i].flags & MAP_TYPE) != MAP_SHARED && !(maps[i].flags & MAP_FIXED))
                *private_ram += maps[i].size;
        }
        if (!has_page_flags) *private_ram = UINT64_MAX;
    } else rc = -1;
    free(maps);
    return rc;
}

static void sample_processes(uint64_t stamp)
{
    DIR *dir = opendir("/proc");
    if (!dir) {
        printf("unavailable\t%" PRIu64 "\tprocesses\n", stamp);
        return;
    }
    struct dirent *entry;
    while ((entry = readdir(dir)) != NULL) {
        char *end;
        long pid = strtol(entry->d_name, &end, 10);
        if (*end || pid < 2 || pid > INT32_MAX) continue;
        char path[32];
        snprintf(path, sizeof(path), "/proc/%ld/as", pid);
        int fd = open(path, O_RDONLY);
        if (fd < 0) continue;
        const char *name = component_name(fd);
        procfs_info process;
        if (name && devctl(fd, DCMD_PROC_INFO, &process, sizeof(process), NULL) == 0 && process.pid == pid) {
            uint64_t mapped, private_ram;
            printf("process\t%" PRIu64 "\t%s\t%ld\t%" PRIu64 "\t%" PRIu64 "\t%u\t",
                   stamp, name, pid, process.start_time, process.utime + process.stime, process.num_threads);
            if (process_memory(fd, &mapped, &private_ram) == 0) {
                printf("%" PRIu64 "\t", mapped);
                if (private_ram == UINT64_MAX) puts("-");
                else printf("%" PRIu64 "\n", private_ram);
            } else puts("-\t-");
        }
        close(fd);
    }
    closedir(dir);
}

static void sample_interfaces(uint64_t stamp, int fd)
{
    struct ifaddrs *addresses = NULL;
    int fallback_tried = 0;
    for (unsigned i = 0; i < sizeof(interfaces) / sizeof(interfaces[0]); ++i) {
        struct ifdatareq request = {0};
        const char *name = interfaces[i];
        snprintf(request.ifdr_name, sizeof(request.ifdr_name), "%s", name);
        const struct if_data *data = &request.ifdr_data;
        if (fd < 0 || ioctl(fd, SIOCGIFDATA, &request) != 0) {
            data = NULL;
            if (!fallback_tried) {
                if (getifaddrs(&addresses) != 0) addresses = NULL;
                fallback_tried = 1;
            }
            for (struct ifaddrs *candidate = addresses; candidate; candidate = candidate->ifa_next) {
                if (candidate->ifa_addr && candidate->ifa_addr->sa_family == AF_LINK && candidate->ifa_data &&
                    strcmp(candidate->ifa_name, name) == 0) {
                    data = candidate->ifa_data;
                    break;
                }
            }
        }
        if (!data) {
            printf("unavailable\t%" PRIu64 "\t%s\n", stamp, name);
            continue;
        }
        printf("interface\t%" PRIu64 "\t%s\t%d\t%" PRIu64 "\t%" PRIu64 "\t%" PRIu64
               "\t%" PRIu64 "\t%" PRIu64 "\t%" PRIu64 "\t%" PRIu64 "\t%" PRIu64 "\n",
               stamp, name, data->ifi_link_state, data->ifi_baudrate, data->ifi_ibytes, data->ifi_obytes,
               data->ifi_ipackets, data->ifi_opackets, data->ifi_ierrors, data->ifi_oerrors, data->ifi_iqdrops);
    }
    if (addresses) freeifaddrs(addresses);
}

static long setting(const char *text, long lower, long upper)
{
    char *end;
    long value = strtol(text, &end, 10);
    return end != text && !*end && value >= lower && value <= upper ? value : 0;
}

static int copy_capture(void)
{
    char buffer[4096];
    size_t remaining = 256 * 1024;
    for (;;) {
        ssize_t count = read(STDIN_FILENO, buffer, sizeof(buffer));
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return count != 0;
        if ((size_t)count > remaining) return 1;
        size_t offset = 0;
        while (offset < (size_t)count) {
            ssize_t written = write(STDOUT_FILENO, buffer + offset, (size_t)count - offset);
            if (written < 0 && errno == EINTR) continue;
            if (written <= 0) return 1;
            offset += (size_t)written;
        }
        remaining -= offset;
    }
}

int main(int argc, char **argv)
{
    if (argc == 2 && strcmp(argv[1], "--limit-output") == 0) return copy_capture();
    if (argc != 4 || (strcmp(argv[1], "idle") && strcmp(argv[1], "wired") &&
        strcmp(argv[1], "wireless-pairing") && strcmp(argv[1], "wireless-use") && strcmp(argv[1], "incident"))) {
        fputs("usage: p1002_usage_probe idle|wired|wireless-pairing|wireless-use|incident seconds interval_seconds\n", stderr);
        return 2;
    }
    long duration = setting(argv[2], 2, 600), interval = setting(argv[3], 1, 60);
    if (!duration || !interval || interval > duration || duration % interval != 0) {
        fputs("Use a duration from 2 to 600 seconds divisible by the sampling interval.\n", stderr);
        return 2;
    }

    int socket_fd = socket(AF_INET, SOCK_DGRAM, 0);
    int kernel_fd = open("/proc/1/as", O_RDONLY);
    uint64_t ram = physical_ram();
    printf("P1002_USAGE_V1\t%s\t%ld\t%ld\n", argv[1], duration, interval);
    struct timespec deadline;
    if (clock_gettime(CLOCK_MONOTONIC, &deadline) != 0) return 1;
    for (long elapsed = 0; elapsed <= duration; elapsed += interval) {
        uint64_t stamp = monotonic_ns();
        if (!stamp) return 1;
        sample_system(stamp, kernel_fd, ram);
        sample_interfaces(stamp, socket_fd);
        sample_processes(stamp);
        if (fflush(stdout) != 0 || ferror(stdout)) return 1;
        if (elapsed < duration) {
            deadline.tv_sec += interval;
            int rc = clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &deadline, NULL);
            if (rc != 0) return 1;
        }
    }
    if (kernel_fd >= 0) close(kernel_fd);
    if (socket_fd >= 0) close(socket_fd);
    puts("P1002_USAGE_END");
    return fflush(stdout) != 0 || ferror(stdout);
}
