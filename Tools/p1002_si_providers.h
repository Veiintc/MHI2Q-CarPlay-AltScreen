#ifndef P1002_SI_PROVIDERS_H
#define P1002_SI_PROVIDERS_H

#include <dlfcn.h>
#include <stdio.h>

static void *p1002_provider_symbol(const char *library, void *volatile *slot,
                                   const char *name)
{
    void *handle = __sync_val_compare_and_swap(slot, NULL, NULL);
    if (!handle) {
        void *opened = dlopen(library, RTLD_NOW | RTLD_LOCAL);
        if (opened) {
            handle = __sync_val_compare_and_swap(slot, NULL, opened);
            if (handle) dlclose(opened);
            else handle = opened;
        }
    }
    void *symbol = handle ? dlsym(handle, name) : NULL;
    if (!symbol) fprintf(stderr, "p1002-si: cannot resolve %s in %s\n", name, library);
    return symbol;
}

static void *p1002_libc_symbol(const char *name)
{
    static void *volatile handle;
    return p1002_provider_symbol("libc.so.3", &handle, name);
}

static void *p1002_servmngt_symbol(const char *name)
{
    static void *volatile handle;
    return p1002_provider_symbol("/mnt/app/eso/lib/libservmngt.so", &handle, name);
}

#endif
