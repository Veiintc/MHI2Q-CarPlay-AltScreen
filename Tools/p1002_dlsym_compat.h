/* QNX lookup compatibility for the P1002 bridge. */
#ifndef P1002_DLSYM_COMPAT_H
#define P1002_DLSYM_COMPAT_H
#include <dlfcn.h>
__attribute__((visibility("hidden"))) void *p1002_dlsym(void *handle, const char *name);
#define dlsym p1002_dlsym
#endif
