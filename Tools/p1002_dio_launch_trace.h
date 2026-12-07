/* Wireless trial launch markers. The launcher owns creation of the bounded file. */
static void p1002_dio_trace(const char *stage, int value)
{
    int saved_errno = errno;
    const char *enabled = getenv("MHI2Q_P1002_DIO_TRACE");
    if (enabled && strcmp(enabled, "1") == 0) {
        long pid = (long)getpid();
        char path[48];
        char line[96];
        struct stat info;
        snprintf(path, sizeof(path), "/tmp/p1002-r6-dio.%ld", pid % 16);
        int length = snprintf(line, sizeof(line), "%ld %s %d\n", pid, stage, value);
        if (length > 0 && (size_t)length < sizeof(line) &&
            lstat(path, &info) == 0 && S_ISREG(info.st_mode)) {
            int fd = open(path, O_WRONLY | O_APPEND);
            if (fd >= 0) {
                (void)write(fd, line, (size_t)length);
                close(fd);
            }
        }
    }
    errno = saved_errno;
}
