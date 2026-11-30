#define _GNU_SOURCE
#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <regex.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#define LOG_TAG "DSHNative"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static inline int64_t monotonic_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + (int64_t)ts.tv_nsec;
}

static void set_nonblock_cloexec(int fd) {
    int fl = fcntl(fd, F_GETFL, 0);
    if (fl >= 0) fcntl(fd, F_SETFL, fl | O_NONBLOCK);
    int fdfl = fcntl(fd, F_GETFD, 0);
    if (fdfl >= 0) fcntl(fd, F_SETFD, fdfl | FD_CLOEXEC);
}

typedef struct {
    char *data;
    size_t len;
    size_t cap;
    ssize_t marker_pos;
    ssize_t line_end_pos;
} ByteBuf;

static void buf_init(ByteBuf *b, size_t init_cap) {
    b->cap = init_cap > 0 ? init_cap : 8192;
    b->data = (char *)malloc(b->cap);
    b->len = 0;
    b->marker_pos = -1;
    b->line_end_pos = -1;
}

static void buf_free(ByteBuf *b) {
    free(b->data);
    b->data = NULL;
    b->len = b->cap = 0;
}

static int buf_append(ByteBuf *b, const char *src, size_t n) {
    if (n == 0) return 0;
    if (b->len + n + 1 > b->cap) {
        size_t new_cap = b->cap;
        while (new_cap < b->len + n + 1) new_cap *= 2;
        char *p = (char *)realloc(b->data, new_cap);
        if (!p) return -1;
        b->data = p;
        b->cap = new_cap;
    }
    memcpy(b->data + b->len, src, n);
    b->len += n;
    b->data[b->len] = '\0';
    return 0;
}

static void buf_scan_marker(ByteBuf *b, const char *marker, size_t mlen, size_t scan_start) {
    if (b->marker_pos < 0 && b->len >= mlen) {
        size_t from = scan_start > mlen ? scan_start - mlen : 0;
        const char *found = (const char *)memmem(b->data + from, b->len - from, marker, mlen);
        if (found) {
            b->marker_pos = (ssize_t)(found - b->data);
        }
    }
    if (b->marker_pos >= 0 && b->line_end_pos < 0) {
        size_t after = (size_t)b->marker_pos + mlen;
        if (after < b->len) {
            const char *nl = (const char *)memchr(b->data + after, '\n', b->len - after);
            if (nl) {
                b->line_end_pos = (ssize_t)(nl - b->data);
            }
        }
    }
}

static int write_all_fd(int fd, const char *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t w = write(fd, buf + off, len - off);
        if (w < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd = { fd, POLLOUT, 0 };
                if (poll(&pfd, 1, 1000) <= 0) return -1;
                continue;
            }
            return -1;
        }
        off += (size_t)w;
    }
    return 0;
}

static void drain_fd(int fd, ByteBuf *b) {
    char tmp[16384];
    for (;;) {
        ssize_t r = read(fd, tmp, sizeof(tmp));
        if (r > 0) {
            buf_append(b, tmp, (size_t)r);
        } else {
            break;
        }
    }
}

/*
 * Spawn a persistent non-PTY shell with separate stdin/stdout/stderr pipes and its own
 * process group (pgid == pid) so the entire tree can be killed cleanly without zombies.
 * Returns jlongArray: [pid, stdinFd, stdoutFd, stderrFd] or null on error.
 */
JNIEXPORT jlongArray JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeSpawnPipeShell(
    JNIEnv *env, jclass cls, jstring jShellPath, jstring jCwd, jobjectArray jEnvArr
) {
    (void)cls;
    const char *shell_path = (*env)->GetStringUTFChars(env, jShellPath, NULL);
    const char *cwd = jCwd ? (*env)->GetStringUTFChars(env, jCwd, NULL) : NULL;

    int in_pipe[2], out_pipe[2], err_pipe[2];
    if (pipe2(in_pipe, O_CLOEXEC) != 0 || pipe2(out_pipe, O_CLOEXEC) != 0 || pipe2(err_pipe, O_CLOEXEC) != 0) {
        if (shell_path) (*env)->ReleaseStringUTFChars(env, jShellPath, shell_path);
        if (cwd) (*env)->ReleaseStringUTFChars(env, jCwd, cwd);
        return NULL;
    }

    jsize env_count = jEnvArr ? (*env)->GetArrayLength(env, jEnvArr) : 0;
    char **env_c = NULL;
    if (env_count > 0) {
        env_c = (char **)calloc((size_t)env_count + 1, sizeof(char *));
        for (jsize i = 0; i < env_count; i++) {
            jstring js = (jstring)(*env)->GetObjectArrayElement(env, jEnvArr, i);
            const char *cs = (*env)->GetStringUTFChars(env, js, NULL);
            env_c[i] = strdup(cs);
            (*env)->ReleaseStringUTFChars(env, js, cs);
            (*env)->DeleteLocalRef(env, js);
        }
    }

    pid_t pid = fork();
    if (pid < 0) {
        close(in_pipe[0]); close(in_pipe[1]);
        close(out_pipe[0]); close(out_pipe[1]);
        close(err_pipe[0]); close(err_pipe[1]);
        if (env_c) {
            for (jsize i = 0; i < env_count; i++) free(env_c[i]);
            free(env_c);
        }
        if (shell_path) (*env)->ReleaseStringUTFChars(env, jShellPath, shell_path);
        if (cwd) (*env)->ReleaseStringUTFChars(env, jCwd, cwd);
        return NULL;
    }

    if (pid == 0) {
        /* Child process: create dedicated process group for clean subtree signal delivery */
        setpgid(0, 0);
        dup2(in_pipe[0], STDIN_FILENO);
        dup2(out_pipe[1], STDOUT_FILENO);
        dup2(err_pipe[1], STDERR_FILENO);

        /* Close parent pipe ends (CLOEXEC closes the rest on exec) */
        close(in_pipe[0]); close(in_pipe[1]);
        close(out_pipe[0]); close(out_pipe[1]);
        close(err_pipe[0]); close(err_pipe[1]);

        if (cwd && cwd[0] != '\0') chdir(cwd);
        if (env_c) {
            for (jsize i = 0; i < env_count; i++) {
                putenv(env_c[i]);
            }
        }
        char *argv[] = { (char *)shell_path, NULL };
        execvp(shell_path, argv);
        _exit(127);
    }

    /* Parent */
    setpgid(pid, pid);
    close(in_pipe[0]);
    close(out_pipe[1]);
    close(err_pipe[1]);

    set_nonblock_cloexec(in_pipe[1]);
    set_nonblock_cloexec(out_pipe[0]);
    set_nonblock_cloexec(err_pipe[0]);

    if (env_c) {
        for (jsize i = 0; i < env_count; i++) free(env_c[i]);
        free(env_c);
    }
    if (shell_path) (*env)->ReleaseStringUTFChars(env, jShellPath, shell_path);
    if (cwd) (*env)->ReleaseStringUTFChars(env, jCwd, cwd);

    jlong vals[4] = { (jlong)pid, (jlong)in_pipe[1], (jlong)out_pipe[0], (jlong)err_pipe[0] };
    jlongArray res = (*env)->NewLongArray(env, 4);
    if (res) (*env)->SetLongArrayRegion(env, res, 0, 4, vals);
    return res;
}

/*
 * Zero-polling epoll/poll command execution on a persistent pipe shell.
 * Writes scriptBytes to stdinFd, waits with poll() on stdoutFd & stderrFd until marker appears
 * on both streams or process exits or timeoutMs expires.
 *
 * Returns jobjectArray of length 4:
 *   [0] jbyteArray stdoutBytes
 *   [1] jbyteArray stderrBytes
 *   [2] jlongArray meta [exitCode, elapsedMicros, timedOut (0/1), aliveAfter (0/1)]
 */
JNIEXPORT jobjectArray JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeExecInPipeShell(
    JNIEnv *env, jclass cls, jint pid, jint stdinFd, jint stdoutFd, jint stderrFd,
    jbyteArray jScript, jbyteArray jMarker, jlong timeoutMs
) {
    (void)cls;
    int64_t t0 = monotonic_ns();

    jsize script_len = (*env)->GetArrayLength(env, jScript);
    jsize marker_len = (*env)->GetArrayLength(env, jMarker);
    jbyte *script_bytes = (*env)->GetByteArrayElements(env, jScript, NULL);
    jbyte *marker_bytes = (*env)->GetByteArrayElements(env, jMarker, NULL);

    ByteBuf out_buf, err_buf;
    buf_init(&out_buf, 16384);
    buf_init(&err_buf, 8192);

    /* Drain any leftover bytes before starting */
    drain_fd(stdoutFd, &out_buf);
    drain_fd(stderrFd, &err_buf);
    out_buf.len = 0; err_buf.len = 0;
    out_buf.marker_pos = -1; out_buf.line_end_pos = -1;
    err_buf.marker_pos = -1; err_buf.line_end_pos = -1;

    size_t write_off = 0;
    size_t total_script = (size_t)script_len;
    int exit_code = -1;
    int timed_out = 0;
    int alive_after = 1;
    int write_failed = 0;

    {
        int64_t deadline_ns = (timeoutMs > 0) ? (t0 + timeoutMs * 1000000LL) : INT64_MAX;
        int out_eof = 0, err_eof = 0;
        char io_tmp[32768];

        for (;;) {
            /* Write non-blocking chunks without deadlocking pipe buffers */
            while (write_off < total_script && !write_failed) {
                ssize_t w = write(stdinFd, script_bytes + write_off, total_script - write_off);
                if (w > 0) {
                    write_off += (size_t)w;
                } else if (w < 0 && (errno == EINTR)) {
                    continue;
                } else if (w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                    break;
                } else {
                    write_failed = 1;
                    alive_after = 0;
                    buf_append(&err_buf, "Failed writing to native shell stdin", 36);
                    break;
                }
            }
            if (write_failed) break;

            int out_done = (out_buf.marker_pos >= 0 && out_buf.line_end_pos >= 0);
            int err_done = (err_buf.marker_pos >= 0 && err_buf.line_end_pos >= 0);
            if (write_off >= total_script && out_done && err_done) break;
            if (out_eof && err_eof) break;

            int64_t now = monotonic_ns();
            if (now >= deadline_ns) {
                timed_out = 1;
                alive_after = 0;
                if (pid > 0) {
                    kill(-pid, SIGTERM);
                    usleep(50000);
                    kill(-pid, SIGKILL);
                    waitpid(pid, &exit_code, WNOHANG);
                }
                break;
            }

            int poll_ms = 250;
            if (deadline_ns != INT64_MAX) {
                int64_t rem_ms = (deadline_ns - now) / 1000000LL;
                if (rem_ms < 1) rem_ms = 1;
                if (rem_ms < poll_ms) poll_ms = (int)rem_ms;
            }

            struct pollfd pfds[3];
            nfds_t nfds = 0;
            int in_idx = -1, out_idx = -1, err_idx = -1;
            if (write_off < total_script) {
                in_idx = (int)nfds;
                pfds[nfds].fd = stdinFd;
                pfds[nfds].events = POLLOUT;
                pfds[nfds].revents = 0;
                nfds++;
            }
            if (!out_eof) {
                out_idx = (int)nfds;
                pfds[nfds].fd = stdoutFd;
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                nfds++;
            }
            if (!err_eof) {
                err_idx = (int)nfds;
                pfds[nfds].fd = stderrFd;
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                nfds++;
            }
            if (nfds == 0) break;

            int pr = poll(pfds, nfds, poll_ms);
            if (pr < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (in_idx >= 0 && (pfds[in_idx].revents & (POLLERR | POLLHUP))) {
                write_failed = 1;
                alive_after = 0;
                buf_append(&err_buf, "Shell stdin closed unexpectedly", 31);
                break;
            }

            if (out_idx >= 0 && (pfds[out_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
                for (;;) {
                    ssize_t r = read(stdoutFd, io_tmp, sizeof(io_tmp));
                    if (r > 0) {
                        size_t prev = out_buf.len;
                        buf_append(&out_buf, io_tmp, (size_t)r);
                        buf_scan_marker(&out_buf, (const char *)marker_bytes, (size_t)marker_len, prev);
                    } else if (r == 0) {
                        out_eof = 1;
                        break;
                    } else {
                        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                        out_eof = 1;
                        break;
                    }
                }
            }

            if (err_idx >= 0 && (pfds[err_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
                for (;;) {
                    ssize_t r = read(stderrFd, io_tmp, sizeof(io_tmp));
                    if (r > 0) {
                        size_t prev = err_buf.len;
                        buf_append(&err_buf, io_tmp, (size_t)r);
                        buf_scan_marker(&err_buf, (const char *)marker_bytes, (size_t)marker_len, prev);
                    } else if (r == 0) {
                        err_eof = 1;
                        break;
                    } else {
                        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
                        err_eof = 1;
                        break;
                    }
                }
            }

            if (out_eof || err_eof) {
                int status = 0;
                if (pid > 0 && waitpid(pid, &status, WNOHANG) == pid) {
                    alive_after = 0;
                    if (WIFEXITED(status)) exit_code = WEXITSTATUS(status);
                    else if (WIFSIGNALED(status)) exit_code = 128 + WTERMSIG(status);
                }
            }
        }

        if (!timed_out && !write_failed && out_buf.marker_pos >= 0 && out_buf.line_end_pos >= 0) {
            size_t code_start = (size_t)out_buf.marker_pos + (size_t)marker_len;
            if (code_start < (size_t)out_buf.line_end_pos && out_buf.data[code_start] == ':') {
                exit_code = atoi(out_buf.data + code_start + 1);
            } else {
                exit_code = 0;
            }
        }
    }

    (*env)->ReleaseByteArrayElements(env, jScript, script_bytes, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, jMarker, marker_bytes, JNI_ABORT);

    size_t out_len = (out_buf.marker_pos >= 0) ? (size_t)out_buf.marker_pos : out_buf.len;
    size_t err_len = (err_buf.marker_pos >= 0) ? (size_t)err_buf.marker_pos : err_buf.len;
    int64_t elapsed_us = (monotonic_ns() - t0) / 1000LL;

    jclass obj_cls = (*env)->FindClass(env, "java/lang/Object");
    jobjectArray result = (*env)->NewObjectArray(env, 3, obj_cls, NULL);

    jbyteArray j_out = (*env)->NewByteArray(env, (jsize)out_len);
    if (out_len > 0) (*env)->SetByteArrayRegion(env, j_out, 0, (jsize)out_len, (const jbyte *)out_buf.data);

    jbyteArray j_err = (*env)->NewByteArray(env, (jsize)err_len);
    if (err_len > 0) (*env)->SetByteArrayRegion(env, j_err, 0, (jsize)err_len, (const jbyte *)err_buf.data);

    jlong meta[4] = { (jlong)exit_code, (jlong)elapsed_us, (jlong)timed_out, (jlong)alive_after };
    jlongArray j_meta = (*env)->NewLongArray(env, 4);
    (*env)->SetLongArrayRegion(env, j_meta, 0, 4, meta);

    (*env)->SetObjectArrayElement(env, result, 0, j_out);
    (*env)->SetObjectArrayElement(env, result, 1, j_err);
    (*env)->SetObjectArrayElement(env, result, 2, j_meta);

    buf_free(&out_buf);
    buf_free(&err_buf);
    return result;
}

JNIEXPORT void JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeDestroyShell(
    JNIEnv *env, jclass cls, jint pid, jint stdinFd, jint stdoutFd, jint stderrFd
) {
    (void)env; (void)cls;
    if (stdinFd >= 0) close(stdinFd);
    if (stdoutFd >= 0) close(stdoutFd);
    if (stderrFd >= 0) close(stderrFd);
    if (pid > 0) {
        kill(-pid, SIGTERM);
        int status = 0;
        for (int i = 0; i < 10; i++) {
            if (waitpid(pid, &status, WNOHANG) == pid) return;
            usleep(10000);
        }
        kill(-pid, SIGKILL);
        waitpid(pid, &status, WNOHANG);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeIsAlive(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    if (pid <= 0) return JNI_FALSE;
    int status = 0;
    pid_t r = waitpid(pid, &status, WNOHANG);
    if (r == 0) return (kill(pid, 0) == 0) ? JNI_TRUE : JNI_FALSE;
    return JNI_FALSE;
}

/* ======================== Interactive forkpty() PTY ======================== */

JNIEXPORT jlongArray JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeSpawnPty(
    JNIEnv *env, jclass cls, jstring jShellPath, jstring jCwd, jint rows, jint cols
) {
    (void)cls;
    const char *shell_path = (*env)->GetStringUTFChars(env, jShellPath, NULL);
    const char *cwd = jCwd ? (*env)->GetStringUTFChars(env, jCwd, NULL) : NULL;

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 32);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 90);

    int master_fd = -1;
    pid_t pid = forkpty(&master_fd, NULL, NULL, &ws);
    if (pid < 0) {
        if (shell_path) (*env)->ReleaseStringUTFChars(env, jShellPath, shell_path);
        if (cwd) (*env)->ReleaseStringUTFChars(env, jCwd, cwd);
        return NULL;
    }

    if (pid == 0) {
        if (cwd && cwd[0] != '\0') chdir(cwd);
        setenv("TERM", "xterm-256color", 1);
        setenv("COLORTERM", "truecolor", 1);
        char *argv[] = { (char *)shell_path, "-i", NULL };
        execvp(shell_path, argv);
        _exit(127);
    }

    set_nonblock_cloexec(master_fd);
    if (shell_path) (*env)->ReleaseStringUTFChars(env, jShellPath, shell_path);
    if (cwd) (*env)->ReleaseStringUTFChars(env, jCwd, cwd);

    jlong vals[2] = { (jlong)pid, (jlong)master_fd };
    jlongArray res = (*env)->NewLongArray(env, 2);
    if (res) (*env)->SetLongArrayRegion(env, res, 0, 2, vals);
    return res;
}

JNIEXPORT jbyteArray JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeReadPty(
    JNIEnv *env, jclass cls, jint fd, jint maxBytes, jint timeoutMs
) {
    (void)cls;
    if (fd < 0) return NULL;
    struct pollfd pfd = { fd, POLLIN, 0 };
    int pr = poll(&pfd, 1, timeoutMs);
    if (pr <= 0) return NULL;
    size_t cap = (size_t)(maxBytes > 0 ? maxBytes : 16384);
    char *tmp = (char *)malloc(cap);
    if (!tmp) return NULL;
    ssize_t n = read(fd, tmp, cap);
    if (n <= 0) {
        free(tmp);
        return NULL;
    }
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)n);
    if (arr) (*env)->SetByteArrayRegion(env, arr, 0, (jsize)n, (const jbyte *)tmp);
    free(tmp);
    return arr;
}

JNIEXPORT jint JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeWritePty(
    JNIEnv *env, jclass cls, jint fd, jbyteArray jBytes
) {
    (void)cls;
    if (fd < 0 || !jBytes) return -1;
    jsize len = (*env)->GetArrayLength(env, jBytes);
    jbyte *bytes = (*env)->GetByteArrayElements(env, jBytes, NULL);
    int rc = write_all_fd(fd, (const char *)bytes, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, jBytes, bytes, JNI_ABORT);
    return rc == 0 ? len : -1;
}

JNIEXPORT void JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeResizePty(
    JNIEnv *env, jclass cls, jint fd, jint rows, jint cols
) {
    (void)env; (void)cls;
    if (fd < 0) return;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)rows;
    ws.ws_col = (unsigned short)cols;
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT void JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeClosePty(JNIEnv *env, jclass cls, jint pid, jint fd) {
    (void)env; (void)cls;
    if (fd >= 0) close(fd);
    if (pid > 0) {
        kill(-pid, SIGHUP);
        kill(pid, SIGKILL);
        int st = 0;
        waitpid(pid, &st, WNOHANG);
    }
}

/* ======================== Fast Native C Tree & Grep ======================== */

static int should_skip_dir(const char *name) {
    return strcmp(name, ".") == 0 || strcmp(name, "..") == 0 ||
           strcmp(name, ".git") == 0 || strcmp(name, "node_modules") == 0 ||
           strcmp(name, "build") == 0 || strcmp(name, ".gradle") == 0;
}

static void walk_tree(
    const char *path, int depth, int max_depth, int *count, int max_entries, ByteBuf *out
) {
    if (depth > max_depth || *count >= max_entries) return;
    DIR *d = opendir(path);
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL && *count < max_entries) {
        if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
        char full[4096];
        snprintf(full, sizeof(full), "%s/%s", path, de->d_name);
        struct stat st;
        if (lstat(full, &st) != 0) continue;
        int is_dir = S_ISDIR(st.st_mode);
        for (int i = 0; i < depth; i++) buf_append(out, "  ", 2);
        buf_append(out, de->d_name, strlen(de->d_name));
        if (is_dir) {
            buf_append(out, "/\n", 2);
            (*count)++;
            if (strcmp(de->d_name, ".git") != 0 && strcmp(de->d_name, "node_modules") != 0) {
                walk_tree(full, depth + 1, max_depth, count, max_entries, out);
            }
        } else {
            char sz[32];
            int n = snprintf(sz, sizeof(sz), " (%lldB)\n", (long long)st.st_size);
            if (n > 0) buf_append(out, sz, (size_t)n);
            (*count)++;
        }
    }
    closedir(d);
}

JNIEXPORT jstring JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeTree(
    JNIEnv *env, jclass cls, jstring jRoot, jint maxDepth, jint maxEntries
) {
    (void)cls;
    const char *root = (*env)->GetStringUTFChars(env, jRoot, NULL);
    ByteBuf out;
    buf_init(&out, 16384);
    int count = 0;
    walk_tree(root, 0, maxDepth, &count, maxEntries, &out);
    (*env)->ReleaseStringUTFChars(env, jRoot, root);
    jstring res = (*env)->NewStringUTF(env, out.data ? out.data : "");
    buf_free(&out);
    return res;
}

static void grep_dir(
    const char *dir_path, const char *base_path, regex_t *re, int *matches, int max_matches,
    size_t max_file_bytes, ByteBuf *out
) {
    if (*matches >= max_matches) return;
    DIR *d = opendir(dir_path);
    if (!d) return;
    struct dirent *de;
    while ((de = readdir(d)) != NULL && *matches < max_matches) {
        if (should_skip_dir(de->d_name)) continue;
        char full[4096];
        snprintf(full, sizeof(full), "%s/%s", dir_path, de->d_name);
        struct stat st;
        if (lstat(full, &st) != 0) continue;
        if (S_ISDIR(st.st_mode)) {
            grep_dir(full, base_path, re, matches, max_matches, max_file_bytes, out);
        } else if (S_ISREG(st.st_mode) && st.st_size > 0 && (size_t)st.st_size <= max_file_bytes) {
            int fd = open(full, O_RDONLY);
            if (fd < 0) continue;
            size_t fsz = (size_t)st.st_size;
            char *fbuf = (char *)malloc(fsz + 1);
            if (!fbuf) { close(fd); continue; }
            ssize_t nr = read(fd, fbuf, fsz);
            close(fd);
            if (nr <= 0) { free(fbuf); continue; }
            fbuf[nr] = '\0';
            /* Skip binary files quickly */
            size_t probe = (size_t)nr < 1024 ? (size_t)nr : 1024;
            if (memchr(fbuf, '\0', probe) != NULL) { free(fbuf); continue; }

            const char *rel = full;
            size_t blen = strlen(base_path);
            if (strncmp(full, base_path, blen) == 0 && full[blen] == '/') rel = full + blen + 1;

            int line_no = 1;
            char *line_start = fbuf;
            while (line_start < fbuf + nr && *matches < max_matches) {
                char *nl = (char *)memchr(line_start, '\n', (size_t)((fbuf + nr) - line_start));
                if (nl) *nl = '\0';
                if (regexec(re, line_start, 0, NULL, 0) == 0) {
                    char hdr[4200];
                    int hn = snprintf(hdr, sizeof(hdr), "%s:%d:", rel, line_no);
                    if (hn > 0) buf_append(out, hdr, (size_t)hn);
                    size_t llen = strlen(line_start);
                    if (llen > 240) llen = 240;
                    buf_append(out, line_start, llen);
                    buf_append(out, "\n", 1);
                    (*matches)++;
                }
                if (!nl) break;
                line_start = nl + 1;
                line_no++;
            }
            free(fbuf);
        }
    }
    closedir(d);
}

JNIEXPORT jstring JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeGrep(
    JNIEnv *env, jclass cls, jstring jRoot, jstring jPattern, jint maxResults, jboolean caseInsensitive
) {
    (void)cls;
    const char *root = (*env)->GetStringUTFChars(env, jRoot, NULL);
    const char *pattern = (*env)->GetStringUTFChars(env, jPattern, NULL);

    regex_t re;
    int cflags = REG_EXTENDED | REG_NOSUB | (caseInsensitive ? REG_ICASE : 0);
    if (regcomp(&re, pattern, cflags) != 0) {
        (*env)->ReleaseStringUTFChars(env, jRoot, root);
        (*env)->ReleaseStringUTFChars(env, jPattern, pattern);
        return (*env)->NewStringUTF(env, "Error: invalid regex pattern");
    }

    ByteBuf out;
    buf_init(&out, 16384);
    int matches = 0;
    grep_dir(root, root, &re, &matches, maxResults > 0 ? maxResults : 200, 2 * 1024 * 1024, &out);
    regfree(&re);
    (*env)->ReleaseStringUTFChars(env, jRoot, root);
    (*env)->ReleaseStringUTFChars(env, jPattern, pattern);

    jstring res = (*env)->NewStringUTF(env, out.data ? out.data : "");
    buf_free(&out);
    return res;
}

JNIEXPORT jlong JNICALL
Java_com_dsh_native_1_shell_NativeCore_nativeMonotonicNs(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)monotonic_ns();
}
