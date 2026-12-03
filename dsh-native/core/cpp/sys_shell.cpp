#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "../include/dsh_hybrid.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <regex.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/sysinfo.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <jni.h>
#include <android/log.h>
#endif

static uint64_t mono_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)(ts.tv_nsec / 1000ULL);
}

static void json_esc(const char* in, char* out, size_t cap) {
    size_t j = 0;
    for (size_t i = 0; in && in[i] && j + 7 < cap; ++i) {
        unsigned char c = (unsigned char)in[i];
        if (c == '"' || c == '\\') { out[j++] = '\\'; out[j++] = (char)c; }
        else if (c == '\n') { out[j++] = '\\'; out[j++] = 'n'; }
        else if (c == '\r') { out[j++] = '\\'; out[j++] = 'r'; }
        else if (c == '\t') { out[j++] = '\\'; out[j++] = 't'; }
        else if (c < 0x20) { j += (size_t)snprintf(out + j, cap - j, "\\u%04x", c); }
        else out[j++] = (char)c;
    }
    out[j] = '\0';
}

// ==================== Warm Persistent Shell Worker Pool ====================

struct ShellWorker {
    pid_t pid;
    int in_fd;
    int out_fd;
    int alive;
    pthread_mutex_t mu;
    char* io_buf;
    size_t io_cap;
};

static ShellWorker g_workers[4]{};
static int g_pool_size = 0;
static char g_shell_path[256] = "/system/bin/sh";
static pthread_mutex_t g_init_mu = PTHREAD_MUTEX_INITIALIZER;
static uint64_t g_cmd_seq = 0;

static int spawn_worker(ShellWorker* w) {
    int pin[2], pout[2];
    if (pipe(pin) != 0 || pipe(pout) != 0) return -1;
    pid_t pid = fork();
    if (pid == 0) {
        close(pin[1]);
        close(pout[0]);
        dup2(pin[0], STDIN_FILENO);
        dup2(pout[1], STDOUT_FILENO);
        dup2(pout[1], STDERR_FILENO);
        close(pin[0]);
        close(pout[1]);
        setenv("TERM", "xterm-256color", 1);
        execl(g_shell_path, g_shell_path, "-s", (char*)nullptr);
        execl("/system/bin/sh", "sh", "-s", (char*)nullptr);
        execl("/bin/sh", "sh", "-s", (char*)nullptr);
        _exit(127);
    }
    close(pin[0]);
    close(pout[1]);
    fcntl(pout[0], F_SETFL, O_NONBLOCK);
    w->pid = pid;
    w->in_fd = pin[1];
    w->out_fd = pout[0];
    w->alive = 1;
    return 0;
}

extern "C" int32_t dsh_sys_init(const char* shell_path, int32_t pool_size) {
    pthread_mutex_lock(&g_init_mu);
    if (shell_path && access(shell_path, X_OK) == 0) {
        snprintf(g_shell_path, sizeof(g_shell_path), "%s", shell_path);
    } else if (access("/system/bin/sh", X_OK) == 0) {
        snprintf(g_shell_path, sizeof(g_shell_path), "/system/bin/sh");
    } else {
        snprintf(g_shell_path, sizeof(g_shell_path), "/bin/sh");
    }
    if (pool_size < 1) pool_size = 1;
    if (pool_size > 4) pool_size = 4;
    if (g_pool_size == 0) {
        for (int i = 0; i < pool_size; ++i) {
            pthread_mutex_init(&g_workers[i].mu, nullptr);
            g_workers[i].io_cap = 131072;
            g_workers[i].io_buf = (char*)malloc(g_workers[i].io_cap);
            spawn_worker(&g_workers[i]);
        }
        g_pool_size = pool_size;
    }
    pthread_mutex_unlock(&g_init_mu);
    return g_pool_size;
}

extern "C" int32_t dsh_sys_exec(const char* workdir, const char* cmd, int32_t timeout_ms, char* out_json, int32_t out_cap) {
    if (!cmd) return -1;
    if (g_pool_size == 0) dsh_sys_init(nullptr, 2);

    uint64_t seq = __atomic_fetch_add(&g_cmd_seq, 1, __ATOMIC_RELAXED);
    ShellWorker* w = &g_workers[seq % (uint64_t)g_pool_size];
    pthread_mutex_lock(&w->mu);

    uint64_t t0 = mono_us();
    if (!w->alive) {
        spawn_worker(w);
    }

    char sentinel[64];
    snprintf(sentinel, sizeof(sentinel), "__DSH_EOF_%llu__", (unsigned long long)seq);

    // Drain any stale unread bytes cleanly
    char drain[512];
    while (read(w->out_fd, drain, sizeof(drain)) > 0) {}

    size_t cmd_len = strlen(cmd);
    char script_stack[4096];
    size_t slen;
    char* script_heap = nullptr;
    const char* script_ptr = script_stack;

    if (cmd_len + 512 < sizeof(script_stack)) {
        if (workdir && workdir[0]) {
            slen = (size_t)snprintf(script_stack, sizeof(script_stack),
                "cd \"%s\" 2>/dev/null\n%s\n__r=$?\necho \"\"\necho \"%s$__r\"\n",
                workdir, cmd, sentinel);
        } else {
            slen = (size_t)snprintf(script_stack, sizeof(script_stack),
                "%s\n__r=$?\necho \"\"\necho \"%s$__r\"\n",
                cmd, sentinel);
        }
    } else {
        size_t scap = cmd_len + 1024;
        script_heap = (char*)malloc(scap);
        if (!script_heap) { pthread_mutex_unlock(&w->mu); return -2; }
        slen = (size_t)snprintf(script_heap, scap,
            "cd \"%s\" 2>/dev/null\n%s\n__r=$?\necho \"\"\necho \"%s$__r\"\n",
            workdir ? workdir : ".", cmd, sentinel);
        script_ptr = script_heap;
    }

    size_t sent = 0;
    while (sent < slen) {
        ssize_t n = write(w->in_fd, script_ptr + sent, slen - sent);
        if (n <= 0) {
            if (errno == EINTR) continue;
            close(w->in_fd); close(w->out_fd);
            if (w->pid > 0) waitpid(w->pid, nullptr, WNOHANG);
            if (spawn_worker(w) != 0) {
                free(script_heap);
                pthread_mutex_unlock(&w->mu);
                return -3;
            }
            sent = 0;
            continue;
        }
        sent += (size_t)n;
    }
    free(script_heap);

    char* buf = w->io_buf;
    size_t buf_cap = w->io_cap;
    size_t len = 0;
    int exit_code = 0;
    int timed_out = 0;
    uint64_t deadline = t0 + (uint64_t)(timeout_ms > 0 ? timeout_ms : 15000) * 1000ULL;
    size_t sent_len = strlen(sentinel);

    while (1) {
        struct pollfd pfd{ w->out_fd, POLLIN, 0 };
        int wait_ms = (int)((deadline > mono_us()) ? ((deadline - mono_us()) / 1000ULL + 1) : 0);
        if (wait_ms > 100) wait_ms = 100;
        int pr = poll(&pfd, 1, wait_ms);
        if (pr > 0) {
            ssize_t n;
            while (len + 1 < buf_cap && (n = read(w->out_fd, buf + len, buf_cap - 1 - len)) > 0) {
                len += (size_t)n;
            }
            buf[len] = '\0';
            char* mark = strstr(buf, sentinel);
            if (mark) {
                char* nl = strchr(mark + sent_len, '\n');
                if (nl) {
                    exit_code = atoi(mark + sent_len);
                    while (mark > buf && (*(mark - 1) == '\n' || *(mark - 1) == '\r')) mark--;
                    *mark = '\0';
                    break;
                }
            }
        }
        if (mono_us() > deadline) {
            timed_out = 1;
            kill(w->pid, SIGKILL);
            waitpid(w->pid, nullptr, 0);
            close(w->in_fd); close(w->out_fd);
            w->alive = 0;
            buf[len] = '\0';
            exit_code = 124;
            break;
        }
    }

    uint64_t elapsed = mono_us() - t0;
    if (out_json && out_cap > 0) {
        char* esc = (char*)malloc((size_t)out_cap);
        if (esc) {
            json_esc(buf, esc, (size_t)(out_cap > 256 ? out_cap - 256 : out_cap));
            snprintf(out_json, (size_t)out_cap,
                     "{\"exit_code\":%d,\"timed_out\":%s,\"elapsed_us\":%llu,\"output\":\"%s\"}",
                     exit_code, timed_out ? "true" : "false", (unsigned long long)elapsed, esc);
            free(esc);
        }
    }
    pthread_mutex_unlock(&w->mu);
    return exit_code;
}

// ==================== Native Fast POSIX Regex Workspace Search ====================

static void grep_rec(const char* dir, const char* rel, regex_t* re, int32_t max_matches,
                     int32_t* found, char* out_buf, size_t out_cap, size_t* pos) {
    if (*found >= max_matches || *pos + 256 >= out_cap) return;
    DIR* d = opendir(dir);
    if (!d) return;
    struct dirent* ent;
    while ((ent = readdir(d)) != nullptr && *found < max_matches && *pos + 256 < out_cap) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        if (strcmp(ent->d_name, ".git") == 0 || strcmp(ent->d_name, ".dsh_worlds") == 0 ||
            strcmp(ent->d_name, "node_modules") == 0 || strcmp(ent->d_name, "build") == 0) continue;
        char full[PATH_MAX], nrel[512];
        snprintf(full, sizeof(full), "%s/%s", dir, ent->d_name);
        if (rel[0]) snprintf(nrel, sizeof(nrel), "%s/%s", rel, ent->d_name);
        else snprintf(nrel, sizeof(nrel), "%s", ent->d_name);

        struct stat st;
        if (lstat(full, &st) != 0) continue;
        if (S_ISDIR(st.st_mode)) {
            grep_rec(full, nrel, re, max_matches, found, out_buf, out_cap, pos);
        } else if (S_ISREG(st.st_mode) && st.st_size > 0 && st.st_size < 2 * 1024 * 1024) {
            FILE* f = fopen(full, "r");
            if (!f) continue;
            char line[1024];
            int lineno = 0;
            while (fgets(line, sizeof(line), f) && *found < max_matches && *pos + 256 < out_cap) {
                lineno++;
                if (memchr(line, '\0', strlen(line)) && regexec(re, line, 0, nullptr, 0) == 0) {
                    size_t ll = strlen(line);
                    while (ll && (line[ll - 1] == '\n' || line[ll - 1] == '\r')) line[--ll] = '\0';
                    if (ll > 180) { line[180] = '.'; line[181] = '.'; line[182] = '.'; line[183] = '\0'; }
                    *pos += (size_t)snprintf(out_buf + *pos, out_cap - *pos, "%s:%d:%s\n", nrel, lineno, line);
                    (*found)++;
                }
            }
            fclose(f);
        }
    }
    closedir(d);
}

extern "C" int32_t dsh_sys_fast_grep(const char* root_dir, const char* pattern, int32_t max_matches, char* out_buf, int32_t out_cap) {
    if (!root_dir || !pattern || !out_buf || out_cap <= 0) return -1;
    regex_t re;
    if (regcomp(&re, pattern, REG_EXTENDED | REG_NOSUB) != 0) return -2;
    int32_t found = 0;
    size_t pos = 0;
    out_buf[0] = '\0';
    grep_rec(root_dir, "", &re, max_matches > 0 ? max_matches : 100, &found, out_buf, (size_t)out_cap, &pos);
    regfree(&re);
    return found;
}

// ==================== Hardware-Aware Mobile RAM & Thermal Governor ====================

extern "C" int32_t dsh_sys_mobile_stats(char* out_json, int32_t out_cap) {
    if (!out_json || out_cap <= 0) return -1;
    long rss_kb = 0, avail_kb = 0, total_kb = 0;
    FILE* fs = fopen("/proc/self/statm", "r");
    if (fs) {
        long pages = 0, rss_pages = 0;
        if (fscanf(fs, "%ld %ld", &pages, &rss_pages) == 2) {
            rss_kb = (rss_pages * sysconf(_SC_PAGESIZE)) / 1024;
        }
        fclose(fs);
    }
    FILE* fm = fopen("/proc/meminfo", "r");
    if (fm) {
        char k[64];
        long v;
        while (fscanf(fm, "%63[^:]: %ld kB\n", k, &v) == 2) {
            if (strcmp(k, "MemTotal") == 0) total_kb = v;
            else if (strcmp(k, "MemAvailable") == 0) avail_kb = v;
        }
        fclose(fm);
    }
    int temp_mc = -1;
    for (int z = 0; z < 16 && temp_mc < 0; ++z) {
        char tp[96];
        snprintf(tp, sizeof(tp), "/sys/class/thermal/thermal_zone%d/temp", z);
        FILE* ft = fopen(tp, "r");
        if (ft) {
            int tv = 0;
            if (fscanf(ft, "%d", &tv) == 1 && tv > 1000 && tv < 120000) temp_mc = tv;
            fclose(ft);
        }
    }
    int ncpu = (int)sysconf(_SC_NPROCESSORS_ONLN);
    int recommended_branches = 4;
    if ((temp_mc > 45000) || (avail_kb > 0 && avail_kb < 512 * 1024)) recommended_branches = 2;
    if ((temp_mc > 52000) || (avail_kb > 0 && avail_kb < 256 * 1024)) recommended_branches = 1;

    snprintf(out_json, (size_t)out_cap,
             "{\"rss_kb\":%ld,\"mem_avail_kb\":%ld,\"mem_total_kb\":%ld,"
             "\"cpu_online\":%d,\"thermal_mc\":%d,\"recommended_speculative_branches\":%d,"
             "\"pool_workers\":%d}",
             rss_kb, avail_kb, total_kb, ncpu, temp_mc, recommended_branches, g_pool_size);
    return 0;
}
