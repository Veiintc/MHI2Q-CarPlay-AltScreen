/* Process-local check of the QNX C++ allocation symbols used by the DIO bridge. */
#include <dlfcn.h>
#include <stdio.h>

typedef void *(*allocate_fn)(unsigned int, const void *);
typedef void (*release_fn)(void *);

int main(int argc, char **argv)
{
    void *library = dlopen("libecpp-ne.so.4", RTLD_NOW | RTLD_GLOBAL);
    if (!library) {
        fprintf(stderr, "CPP_LIBRARY_ERROR %s\n", dlerror());
        return 1;
    }
    allocate_fn direct = (allocate_fn)dlsym(library, "_ZnwjRKSt9nothrow_t");
    void *source = argc > 1 ? dlopen(argv[1], RTLD_NOW | RTLD_GLOBAL) : library;
    allocate_fn visible = source ? (allocate_fn)dlsym(source, "_ZnwjRKSt9nothrow_t") : NULL;
    release_fn release = (release_fn)dlsym(library, "_ZdlPv");
    const void *tag = dlsym(library, "_ZSt7nothrow");
    printf("RESOLVED direct=%d visible=%d release=%d tag=%d\n", direct != NULL,
           visible != NULL, release != NULL, tag != NULL);
    void *scope = dlopen(NULL, RTLD_NOW | RTLD_GLOBAL);
    printf("GLOBAL_LOOKUP default_malloc=%d main_malloc=%d\n",
           dlsym(RTLD_DEFAULT, "malloc") != NULL, scope && dlsym(scope, "malloc") != NULL);
    if (!direct || !visible || !release || !tag) {
        fprintf(stderr, "CPP_SYMBOL_ERROR %s\n", dlerror());
        return 2;
    }
    void *first = direct(16, tag);
    printf("DIRECT_CPP_ALLOC=%s\n", first ? "ok" : "null");
    if (first) release(first);
    void *second = visible(16, tag);
    printf("VISIBLE_CPP_ALLOC=%s\n", second ? "ok" : "null");
    if (second) release(second);
    dlclose(library);
    return first && second ? 0 : 3;
}
