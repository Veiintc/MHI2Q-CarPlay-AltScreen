/* The replaced stock path can still boot v7 if candidate files go missing. */
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "p1002_si_providers.h"

#define STOCK "/mnt/app/eso/bin/apps/smartphone_integrator.stock210-prev"
#define SI_DIR "/mnt/app/root/p1002-wireless/si"
#define ADAPTER SI_DIR "/libsi_adapter.so"
#define CANDIDATE SI_DIR "/smartphone_integrator"

extern char **environ;

static int stock(char **argv, const char *preload)
{
    if ((preload && setenv("LD_PRELOAD", preload, 1)) || (!preload && unsetenv("LD_PRELOAD"))) {
        perror("p1002-si: restore stock preload");
        return 126;
    }
    execve(STOCK, argv, environ);
    perror("p1002-si: exec stock");
    return 127;
}

static int check_providers(void)
{
    if (!p1002_libc_symbol("spawn") || !p1002_libc_symbol("system") ||
        !p1002_libc_symbol("open") || !p1002_libc_symbol("open64") ||
        !p1002_servmngt_symbol("_ZN8servmngt11Application16reportAppRunModeEj") ||
        !p1002_servmngt_symbol("_ZN8servmngt11Application19reportSystemRunModeENS_13SystemRunModeEb") ||
        !p1002_servmngt_symbol("_ZN8servmngt11Application17setWatchdogPeriodEj")) return 78;

    /* QNX execve calls spawn. An inert path exercises the preload without starting SI. */
    const char *missing = "/proc/boot/p1002-si-provider-probe-does-not-exist";
    char *args[] = { (char *)missing, NULL };
    execve(missing, args, environ);
    if (errno != ENOENT) {
        perror("p1002-si: preloaded spawn");
        return 78;
    }
    puts("P1002 SI: QNX provider and preloaded spawn checks passed");
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 1) return 126;
    if (argc == 2 && !strcmp(argv[1], "--check-providers")) return check_providers();
    const char *inherited = getenv("LD_PRELOAD");
    char *preload = inherited ? strdup(inherited) : NULL;
    if (inherited && !preload) {
        execve(STOCK, argv, environ);
        return 127;
    }
    if (!getenv("IPL_CONFIG_DIR_SMARTPHONE_INTEGRATOR") || access(ADAPTER, R_OK) ||
        access(CANDIDATE, R_OK | X_OK)) return stock(argv, preload);

    char *launcher_name = argv[0];
    if (unsetenv("MHI2Q_SI_HOOK_ROOT") || unsetenv("MHI2Q_SI_HOOK_STATUS") ||
        setenv("LD_PRELOAD", ADAPTER, 1) || setenv("MHI2Q_SI_HOOK", "1", 1) ||
        setenv("MHI2Q_SI_HOOK_CHILD", "p1002_wired_launcher.sh", 1) ||
        setenv("MHI2Q_SI_HOOK_TRACK_JOBS", "1", 1) ||
        setenv("MHI2Q_SI_HOOK_VERBOSE", "0", 1) || setenv("MHI2Q_SI_HOOK_WIRELESS", "1", 1)) {
        perror("p1002-si: configure candidate");
        return stock(argv, preload);
    }
    argv[0] = CANDIDATE;
    execve(CANDIDATE, argv, environ);
    perror("p1002-si: exec candidate");
    argv[0] = launcher_name;
    return stock(argv, preload);
}
