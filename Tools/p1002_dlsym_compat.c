/* Preserve the factory implementation when QNX special-handle lookup fails. */
#include <dlfcn.h>
#include <string.h>

struct symbol_provider {
    const char *symbol;
    const char *library;
    void *volatile handle;
};

static void *open_cached(void *volatile *slot, const char *path, int mode)
{
    void *handle = __sync_val_compare_and_swap(slot, NULL, NULL);
    if (!handle) {
        void *opened = dlopen(path, mode);
        if (!opened) return NULL;
        void *existing = __sync_val_compare_and_swap(slot, NULL, opened);
        if (existing) {
            dlclose(opened);
            handle = existing;
        } else {
            handle = opened;
        }
    }
    return handle;
}

__attribute__((visibility("hidden")))
void *p1002_dlsym(void *handle, const char *name)
{
    static void *volatile main_scope;
    static struct symbol_provider providers[] = {
        { "_ZnwjRKSt9nothrow_t", "libecpp-ne.so.4", NULL },
        { "_ZdlPv", "libecpp-ne.so.4", NULL },
        { "kill", "libc.so.3", NULL },
        { "bind", "libsocket.so.3", NULL },
        { "CFObjectSetPropertyCString", "libairplay.so", NULL },
        { "AirPlayReceiverServerCreate", "libairplay.so", NULL },
        { "AirPlayReceiverServerSetDelegate", "libairplay.so", NULL },
        { "DNSServiceRegister", "libdns_sd.so.1", NULL },
    };
    if (handle == RTLD_DEFAULT) {
        void *scope = open_cached(&main_scope, NULL, RTLD_NOW | RTLD_GLOBAL);
        return scope ? dlsym(scope, name) : NULL;
    }
    if (handle == RTLD_NEXT) {
        unsigned int index;
        for (index = 0; index < sizeof(providers) / sizeof(providers[0]); ++index) {
            if (strcmp(name, providers[index].symbol) == 0) {
                void *library = open_cached(&providers[index].handle, providers[index].library, RTLD_NOW | RTLD_LOCAL);
                return library ? dlsym(library, name) : NULL;
            }
        }
    }
    return dlsym(handle, name);
}
