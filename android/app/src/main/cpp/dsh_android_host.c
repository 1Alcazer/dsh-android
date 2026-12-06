#define _GNU_SOURCE
#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <unistd.h>

#define LOG_TAG "DshHost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static int mkdir_p(const char *path, mode_t mode) {
    char tmp[PATH_MAX];
    size_t len = strnlen(path, sizeof(tmp));
    if (len == 0 || len >= sizeof(tmp)) return -ENAMETOOLONG;
    memcpy(tmp, path, len + 1);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            if (mkdir(tmp, mode) != 0 && errno != EEXIST) return -errno;
            *p = '/';
        }
    }
    if (mkdir(tmp, mode) != 0 && errno != EEXIST) return -errno;
    return 0;
}

static int ensure_symlink(const char *target, const char *link_path) {
    char existing[PATH_MAX];
    ssize_t n = readlink(link_path, existing, sizeof(existing) - 1);
    if (n >= 0) {
        existing[n] = '\0';
        if (strcmp(existing, target) == 0) return 0;
    }
    if (unlink(link_path) != 0 && errno != ENOENT) {
        /* Proceed to symlink attempt; unlink fails on directory only */
    }
    if (symlink(target, link_path) != 0) {
        return -errno;
    }
    return 0;
}

static void read_meminfo_mb(long *total_mb, long *avail_mb) {
    *total_mb = 2048;
    *avail_mb = 1024;
    FILE *fp = fopen("/proc/meminfo", "r");
    if (!fp) return;
    char line[256];
    long found = 0;
    while (fgets(line, sizeof(line), fp)) {
        long val_kb = 0;
        if (sscanf(line, "MemTotal: %ld kB", &val_kb) == 1) {
            *total_mb = val_kb / 1024;
            found |= 1;
        } else if (sscanf(line, "MemAvailable: %ld kB", &val_kb) == 1) {
            *avail_mb = val_kb / 1024;
            found |= 2;
        }
        if (found == 3) break;
    }
    fclose(fp);
}

static int compute_heap_mb(long total_mb, long avail_mb) {
    long target = total_mb / 4;
    if (avail_mb > 0 && target > avail_mb / 2) {
        target = avail_mb / 2;
    }
    if (target < 512) target = 512;
    if (target > 2048) target = 2048;
    /* Round to multiple of 128 MiB */
    target = ((target + 64) / 128) * 128;
    return (int)target;
}

static int compute_uv_threads(long cores) {
    if (cores < 4) return 4;
    if (cores > 8) return 8;
    return (int)cores;
}

typedef struct {
    char name[128];
} CertSeen;

static int seen_contains(const CertSeen *seen, size_t count, const char *name) {
    for (size_t i = 0; i < count; i++) {
        if (strcmp(seen[i].name, name) == 0) return 1;
    }
    return 0;
}

static int append_pem_certs_from_file(const char *path, FILE *out) {
    FILE *in = fopen(path, "rb");
    if (!in) return 0;
    char line[4096];
    int in_cert = 0;
    int wrote_any = 0;
    while (fgets(line, sizeof(line), in)) {
        if (!in_cert) {
            if (strncmp(line, "-----BEGIN CERTIFICATE-----", 27) == 0) {
                in_cert = 1;
                fputs(line, out);
            }
        } else {
            fputs(line, out);
            if (strncmp(line, "-----END CERTIFICATE-----", 25) == 0) {
                size_t l = strlen(line);
                if (l == 0 || line[l - 1] != '\n') fputc('\n', out);
                in_cert = 0;
                wrote_any++;
            }
        }
    }
    fclose(in);
    return wrote_any;
}

JNIEXPORT jstring JNICALL
Java_dev_dsh_android_NativeBridge_nativeHardwareSummary(JNIEnv *env, jclass clazz) {
    (void)clazz;
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores <= 0) cores = 4;
    long total_mb = 0, avail_mb = 0;
    read_meminfo_mb(&total_mb, &avail_mb);
    int heap_mb = compute_heap_mb(total_mb, avail_mb);
    int uv_threads = compute_uv_threads(cores);

    struct utsname u;
    memset(&u, 0, sizeof(u));
    uname(&u);

    char buf[512];
    snprintf(
        buf,
        sizeof(buf),
        "{\"arch\":\"%s\",\"kernel\":\"%s\",\"cores\":%ld,\"memTotalMb\":%ld,\"memAvailMb\":%ld,\"heapMb\":%d,\"uvThreads\":%d}",
        u.machine[0] ? u.machine : "aarch64",
        u.release[0] ? u.release : "android",
        cores,
        total_mb,
        avail_mb,
        heap_mb,
        uv_threads
    );
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jint JNICALL
Java_dev_dsh_android_NativeBridge_nativeRecommendedHeapMb(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    long total_mb = 0, avail_mb = 0;
    read_meminfo_mb(&total_mb, &avail_mb);
    return compute_heap_mb(total_mb, avail_mb);
}

JNIEXPORT jint JNICALL
Java_dev_dsh_android_NativeBridge_nativeRecommendedThreadPoolSize(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    return compute_uv_threads(cores > 0 ? cores : 4);
}

JNIEXPORT jstring JNICALL
Java_dev_dsh_android_NativeBridge_nativeBuildCaBundle(JNIEnv *env, jclass clazz, jstring jOutPath) {
    (void)clazz;
    if (!jOutPath) return (*env)->NewStringUTF(env, "err:null_path");
    const char *out_path = (*env)->GetStringUTFChars(env, jOutPath, NULL);
    if (!out_path) return (*env)->NewStringUTF(env, "err:oom");

    char tmp_path[PATH_MAX];
    snprintf(tmp_path, sizeof(tmp_path), "%s.tmp.%d", out_path, (int)getpid());

    char parent[PATH_MAX];
    snprintf(parent, sizeof(parent), "%s", out_path);
    char *slash = strrchr(parent, '/');
    if (slash) {
        *slash = '\0';
        mkdir_p(parent, 0755);
    }

    FILE *out = fopen(tmp_path, "wb");
    if (!out) {
        int e = errno;
        (*env)->ReleaseStringUTFChars(env, jOutPath, out_path);
        char msg[128];
        snprintf(msg, sizeof(msg), "err:open:%s", strerror(e));
        return (*env)->NewStringUTF(env, msg);
    }

    const char *dirs[] = {
        "/apex/com.android.conscrypt/cacerts",
        "/system/etc/security/cacerts",
        "/system/etc/security/cacerts_google",
        "/data/misc/keychain/cacerts-added",
    };

    size_t cap = 512;
    size_t seen_count = 0;
    CertSeen *seen = (CertSeen *)calloc(cap, sizeof(CertSeen));
    int cert_count = 0;

    for (size_t d = 0; d < sizeof(dirs) / sizeof(dirs[0]); d++) {
        DIR *dir = opendir(dirs[d]);
        if (!dir) continue;
        struct dirent *ent;
        while ((ent = readdir(dir)) != NULL) {
            if (ent->d_name[0] == '.') continue;
            if (seen && seen_contains(seen, seen_count, ent->d_name)) continue;

            char fpath[PATH_MAX];
            snprintf(fpath, sizeof(fpath), "%s/%s", dirs[d], ent->d_name);
            struct stat st;
            if (stat(fpath, &st) != 0 || !S_ISREG(st.st_mode)) continue;

            int wrote = append_pem_certs_from_file(fpath, out);
            if (wrote > 0) {
                cert_count += wrote;
                if (seen) {
                    if (seen_count == cap) {
                        cap *= 2;
                        CertSeen *grown = (CertSeen *)realloc(seen, cap * sizeof(CertSeen));
                        if (grown) seen = grown;
                    }
                    if (seen_count < cap) {
                        snprintf(seen[seen_count].name, sizeof(seen[seen_count].name), "%s", ent->d_name);
                        seen_count++;
                    }
                }
            }
        }
        closedir(dir);
    }

    free(seen);
    long total_bytes = ftell(out);
    if (fflush(out) != 0 || fclose(out) != 0) {
        unlink(tmp_path);
        (*env)->ReleaseStringUTFChars(env, jOutPath, out_path);
        return (*env)->NewStringUTF(env, "err:flush");
    }

    if (cert_count == 0) {
        unlink(tmp_path);
        (*env)->ReleaseStringUTFChars(env, jOutPath, out_path);
        return (*env)->NewStringUTF(env, "err:no_certs");
    }

    chmod(tmp_path, 0644);
    if (rename(tmp_path, out_path) != 0) {
        int e = errno;
        unlink(tmp_path);
        (*env)->ReleaseStringUTFChars(env, jOutPath, out_path);
        char msg[128];
        snprintf(msg, sizeof(msg), "err:rename:%s", strerror(e));
        return (*env)->NewStringUTF(env, msg);
    }

    (*env)->ReleaseStringUTFChars(env, jOutPath, out_path);
    char ok[128];
    snprintf(ok, sizeof(ok), "ok:%d:%ld", cert_count, total_bytes);
    return (*env)->NewStringUTF(env, ok);
}

JNIEXPORT jint JNICALL
Java_dev_dsh_android_NativeBridge_nativeEnsureSymlinks(
        JNIEnv *env, jclass clazz, jstring jNativeLibDir, jstring jBinDir) {
    (void)clazz;
    if (!jNativeLibDir || !jBinDir) return -EINVAL;
    const char *lib_dir = (*env)->GetStringUTFChars(env, jNativeLibDir, NULL);
    const char *bin_dir = (*env)->GetStringUTFChars(env, jBinDir, NULL);
    if (!lib_dir || !bin_dir) {
        if (lib_dir) (*env)->ReleaseStringUTFChars(env, jNativeLibDir, lib_dir);
        if (bin_dir) (*env)->ReleaseStringUTFChars(env, jBinDir, bin_dir);
        return -ENOMEM;
    }

    int rc = mkdir_p(bin_dir, 0755);
    if (rc != 0) goto done;

    char git_core[PATH_MAX];
    snprintf(git_core, sizeof(git_core), "%s/git-core", bin_dir);
    rc = mkdir_p(git_core, 0755);
    if (rc != 0) goto done;

    struct {
        const char *link_rel;
        const char *lib_name;
        int optional;
    } map[] = {
        {"bash", "libbash.so", 0},
        {"git", "libgit.so", 0},
        {"rg", "librg.so", 0},
        {"qjs", "libqjs_cli.so", 0},
        {"node", "libnode.so", 0},
        {"landlock-run", "libdsh_landlock_run.so", 0},
        {"busybox", "libbusybox_cli.so", 1},
        {"curl", "libcurl_cli.so", 1},
        {"sqlite3", "libsqlite3_cli.so", 1},
        {"jq", "libjq_cli.so", 1},
        {"zip", "libzip_cli.so", 1},
        {"unzip", "libunzip_cli.so", 1},
        {"adb", "libadb.so", 1},
        {"dsh-ctl", "libdsh_ctl.so", 1},
        {"rish", "libdsh_ctl.so", 1},
        {"xdg-open", "libdsh_ctl.so", 1},
        {"open", "libdsh_ctl.so", 1},
        {"gh", "libgh_cli.so", 1},
        {"ssh", "libssh_cli.so", 1},
        {"ssh-keygen", "libssh_keygen.so", 1},
        {"scp", "libscp_cli.so", 1},
        {"sftp", "libsftp_cli.so", 1},
        {"ffmpeg", "libffmpeg_cli.so", 1},
        {"ffprobe", "libffprobe_cli.so", 1},
        {"openscad", "libopenscad_cli.so", 1},
        {"dsh-cad-convert", "libdsh_cad_convert.so", 1},
        {"rizin", "librizin_cli.so", 1},
        {"r2", "librizin_cli.so", 1},
        {"rz-bin", "librz_bin_cli.so", 1},
        {"rz-asm", "librz_asm_cli.so", 1},
        {"rz-diff", "librz_diff_cli.so", 1},
        {"rz-ax", "librz_ax_cli.so", 1},
        {"rz-find", "librz_find_cli.so", 1},
        {"rz-hash", "librz_hash_cli.so", 1},
        {"yara", "libyara_cli.so", 1},
        {"git-core/git", "libgit.so", 0},
        {"git-core/git-upload-pack", "libgit.so", 0},
        {"git-core/git-receive-pack", "libgit.so", 0},
        {"git-core/git-upload-archive", "libgit.so", 0},
        {"git-core/git-remote-http", "libgit-remote-http.so", 0},
        {"git-core/git-remote-https", "libgit-remote-http.so", 0},
        {"git-core/git-remote-ftp", "libgit-remote-http.so", 1},
        {"git-core/git-remote-ftps", "libgit-remote-http.so", 1},
    };

    for (size_t i = 0; i < sizeof(map) / sizeof(map[0]); i++) {
        char target[PATH_MAX];
        char link_path[PATH_MAX];
        snprintf(target, sizeof(target), "%s/%s", lib_dir, map[i].lib_name);
        if (access(target, F_OK) != 0) {
            if (map[i].optional) continue;
            rc = -ENOENT;
            LOGE("missing native binary target: %s", target);
            goto done;
        }
        snprintf(link_path, sizeof(link_path), "%s/%s", bin_dir, map[i].link_rel);
        int r = ensure_symlink(target, link_path);
        if (r != 0) {
            rc = r;
            LOGE("symlink %s -> %s failed: %d", link_path, target, r);
            goto done;
        }
    }

    char bb_target[PATH_MAX];
    snprintf(bb_target, sizeof(bb_target), "%s/libbusybox_cli.so", lib_dir);
    if (access(bb_target, F_OK) == 0) {
        static const char *const applets[] = {
            "arch", "ash", "awk", "base32", "base64", "basename", "bc", "bunzip2", "bzcat",
            "bzip2", "cal", "cat", "chmod", "cksum", "clear", "cmp", "comm", "cp", "cpio",
            "crc32", "cut", "date", "dc", "dd", "df", "diff", "dirname", "dos2unix", "du",
            "echo", "ed", "egrep", "env", "expand", "expr", "factor", "fallocate", "false",
            "fgrep", "find", "flock", "fold", "free", "fsync", "getopt", "grep", "groups",
            "gunzip", "gzip", "hd", "head", "hexdump", "httpd", "id", "install", "kill",
            "killall", "less", "link", "ln", "lsof", "lzcat", "lzma", "md5sum", "mkdir",
            "mkfifo", "mktemp", "more", "mv", "nc", "netcat", "netstat", "nice", "nl",
            "nohup", "nproc", "od", "paste", "patch", "pgrep", "pidof", "ping", "ping6",
            "pkill", "printenv", "printf", "ps", "pstree", "pwd", "readlink", "realpath",
            "reset", "rev", "rm", "rmdir", "sed", "seq", "setsid", "sha1sum", "sha256sum",
            "sha384sum", "sha512sum", "shred", "shuf", "sleep", "sort", "split", "stat",
            "strings", "stty", "sum", "sync", "tac", "tail", "tar", "tee", "telnet",
            "test", "time", "timeout", "top", "touch", "tr", "tree", "true", "truncate",
            "tsort", "tty", "uname", "uncompress", "unexpand", "uniq", "unix2dos",
            "unlink", "unlzma", "unxz", "uptime", "usleep", "uudecode", "uuencode",
            "uuidgen", "vi", "watch", "wc", "wget", "which", "whoami", "whois", "xargs",
            "xxd", "xz", "xzcat", "yes", "zcat"
        };
        for (size_t i = 0; i < sizeof(applets) / sizeof(applets[0]); i++) {
            char link_path[PATH_MAX];
            snprintf(link_path, sizeof(link_path), "%s/%s", bin_dir, applets[i]);
            ensure_symlink(bb_target, link_path);
        }
    }

    if (access("/system/bin/sh", X_OK) == 0) {
        char sh_link[PATH_MAX];
        snprintf(sh_link, sizeof(sh_link), "%s/sh", bin_dir);
        ensure_symlink("/system/bin/sh", sh_link);
    }

done:
    (*env)->ReleaseStringUTFChars(env, jNativeLibDir, lib_dir);
    (*env)->ReleaseStringUTFChars(env, jBinDir, bin_dir);
    return rc;
}

JNIEXPORT jint JNICALL
Java_dev_dsh_android_NativeBridge_nativeKillProcessGroup(JNIEnv *env, jclass clazz, jint pid, jint sig) {
    (void)env;
    (void)clazz;
    if (pid <= 1) return -EINVAL;
    if (kill(-pid, sig) == 0) return 0;
    if (kill(pid, sig) == 0) return 0;
    return -errno;
}
