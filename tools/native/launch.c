#define _GNU_SOURCE
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define REQUIRE(x) do { if (!(x)) { fputs("Agent launcher unavailable\n", stderr); return 126; } } while (0)
#define PATHSTR(dst,...) REQUIRE((unsigned)snprintf(dst,sizeof dst,__VA_ARGS__) < sizeof dst)

/* Installed as a static PIE. bin/{node,python3} are absolute symlinks to this
 * executable. Keep argv and stdio intact, never re-evaluate shell input. */
int main(int argc, char **argv) {
    REQUIRE(argc && getuid() >= 10000 && getuid() == geteuid());
    char path[PATH_MAX], lib[PATH_MAX], home[PATH_MAX], loader[PATH_MAX], app[PATH_MAX];
    const char *prog = strrchr(argv[0], '/');
    prog = prog ? prog + 1 : argv[0];
    int js = !strcmp(prog, "node");
    REQUIRE(js || !strcmp(prog, "python3"));
    if (strchr(argv[0], '/')) {
        PATHSTR(path, "%s", argv[0]);
    } else {
        const char *env = getenv("PATH");
        char *list = env ? strdup(env) : NULL, *dir;
        REQUIRE(list);
        while ((dir = strsep(&list, ":"))) {
            if (!*dir) continue;
            PATHSTR(path, "%s/%s", dir, prog);
            if (!access(path, X_OK)) break;
        }
        REQUIRE(dir);
    }
    ssize_t n = readlink(path, lib, sizeof lib - 1);
    REQUIRE(n > 0 && (size_t)n < sizeof lib - 1 && lib[0] == '/');
    lib[n] = 0;
    char *end = strrchr(lib, '/');
    REQUIRE(end && !strcmp(end, "/libagent_exec.so"));
    *end = 0;
    PATHSTR(loader, "%s/libagent_ld.so", lib);
    PATHSTR(app, "%s/libagent_%s.so", lib, prog);
    PATHSTR(home, "%s", path);
    *strrchr(home, '/') = 0;
    end = strrchr(home, '/');
    REQUIRE(end && !strcmp(end, "/bin"));
    *end = 0;
    PATHSTR(lib, "%s/lib", home);
    unsetenv("LD_LIBRARY_PATH");
    unsetenv("LD_PRELOAD");
    char **args = calloc((size_t)argc + 12, sizeof *args);
    REQUIRE(args);
    int i = 0;
    args[i++] = loader;
    args[i++] = "--library-path";
    args[i++] = lib;
    args[i++] = "--argv0";
    args[i++] = path;
    args[i++] = app;
    if (js) {
        unsetenv("NODE_OPTIONS");
        REQUIRE(!setenv("ICU_DATA", home, 1) && !setenv("NODE_ICU_DATA", home, 1));
        args[i++] = "--jitless";
        args[i++] = "--no-expose-wasm";
    } else {
        unsetenv("PYTHONPATH");
        unsetenv("PYTHONUSERBASE");
        REQUIRE(!setenv("PYTHONHOME", home, 1));
        args[i++] = "-BsuS";
        args[i++] = "-X";
        args[i++] = "utf8";
    }
    memcpy(args+i, argv+1, (size_t)argc * sizeof *argv);
    execv(loader, args);
    perror("Agent runtime");
    return 126;
}
