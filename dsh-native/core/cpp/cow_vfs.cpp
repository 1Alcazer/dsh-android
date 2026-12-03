#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include "../include/dsh_hybrid.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/fs.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/sendfile.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#ifndef FICLONE
#define FICLONE _IOW(0x94, 9, int)
#endif

static uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)(ts.tv_nsec / 1000ULL);
}

static void mkdir_p(const char* path) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", path);
    size_t len = strlen(tmp);
    if (len > 1 && tmp[len - 1] == '/') tmp[len - 1] = '\0';
    for (char* p = tmp + 1; *p; ++p) {
        if (*p == '/') {
            *p = '\0';
            mkdir(tmp, 0755);
            *p = '/';
        }
    }
    mkdir(tmp, 0755);
}

static void ensure_parent_dir(const char* file_path) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", file_path);
    char* slash = strrchr(tmp, '/');
    if (slash && slash != tmp) {
        *slash = '\0';
        mkdir_p(tmp);
    }
}

static int rm_rf(const char* path) {
    struct stat st;
    if (lstat(path, &st) != 0) return 0;
    if (!S_ISDIR(st.st_mode)) return unlink(path);
    DIR* d = opendir(path);
    if (!d) return -1;
    struct dirent* ent;
    while ((ent = readdir(d)) != nullptr) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        char child[PATH_MAX];
        snprintf(child, sizeof(child), "%s/%s", path, ent->d_name);
        rm_rf(child);
    }
    closedir(d);
    return rmdir(path);
}

static int clone_or_copy_file(const char* src, const char* dst, mode_t mode, int allow_hardlink) {
    ensure_parent_dir(dst);
    unlink(dst);
    int in_fd = open(src, O_RDONLY | O_CLOEXEC);
    if (in_fd < 0) return -1;

    struct stat st;
    if (fstat(in_fd, &st) != 0) {
        close(in_fd);
        return -1;
    }

    int out_fd = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode ? (mode & 0777) : 0644);
    if (out_fd < 0) {
        close(in_fd);
        return -1;
    }

    // 1. Try instant O(1) kernel CoW reflink (F2FS / Btrfs / XFS)
    if (ioctl(out_fd, FICLONE, in_fd) == 0) {
        fchmod(out_fd, mode & 0777);
        close(out_fd);
        close(in_fd);
        return 0;
    }

    // 2. If immutable CAS blob creation requested, try hardlink next for O(1) space
    if (allow_hardlink) {
        close(out_fd);
        unlink(dst);
        if (link(src, dst) == 0) {
            close(in_fd);
            return 0;
        }
        out_fd = open(dst, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode ? (mode & 0777) : 0644);
        if (out_fd < 0) {
            close(in_fd);
            return -1;
        }
    }

    // 3. Fast zero-copy kernel sendfile loop
    off_t offset = 0;
    off_t remaining = st.st_size;
    while (remaining > 0) {
        ssize_t sent = sendfile(out_fd, in_fd, &offset, (size_t)remaining);
        if (sent <= 0) {
            if (errno == EINTR) continue;
            // Fallback read/write if filesystem denies sendfile between mounts
            uint8_t buf[32768];
            lseek(in_fd, offset, SEEK_SET);
            ssize_t r;
            while ((r = read(in_fd, buf, sizeof(buf))) > 0) {
                ssize_t w = 0;
                while (w < r) {
                    ssize_t nw = write(out_fd, buf + w, (size_t)(r - w));
                    if (nw <= 0) {
                        if (errno == EINTR) continue;
                        close(out_fd);
                        close(in_fd);
                        return -1;
                    }
                    w += nw;
                }
            }
            break;
        }
        remaining -= sent;
    }
    fchmod(out_fd, mode & 0777);
    close(out_fd);
    close(in_fd);
    return 0;
}

static uint64_t hash_file_fnv64(const char* path, size_t* out_size) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        if (out_size) *out_size = 0;
        return 0;
    }
    uint64_t h = 0xcbf29ce484222325ULL;
    uint8_t buf[32768];
    size_t total = 0;
    ssize_t n;
    while ((n = read(fd, buf, sizeof(buf))) > 0) {
        total += (size_t)n;
        for (ssize_t i = 0; i < n; ++i) {
            h ^= buf[i];
            h *= 0x100000001b3ULL;
        }
    }
    close(fd);
    if (out_size) *out_size = total;
    return h;
}

static void json_escape(const char* in, char* out, size_t out_cap) {
    size_t j = 0;
    for (size_t i = 0; in && in[i] && j + 7 < out_cap; ++i) {
        unsigned char c = (unsigned char)in[i];
        if (c == '"' || c == '\\') {
            out[j++] = '\\';
            out[j++] = (char)c;
        } else if (c == '\n') {
            out[j++] = '\\'; out[j++] = 'n';
        } else if (c == '\r') {
            out[j++] = '\\'; out[j++] = 'r';
        } else if (c == '\t') {
            out[j++] = '\\'; out[j++] = 't';
        } else if (c < 0x20) {
            j += (size_t)snprintf(out + j, out_cap - j, "\\u%04x", c);
        } else {
            out[j++] = (char)c;
        }
    }
    out[j] = '\0';
}

struct WalkEntry {
    char rel[512];
    char type; // 'F' or 'L'
    mode_t mode;
    size_t size;
    int64_t mtime_ns;
    uint64_t hash;
    char link_target[512];
};

struct WalkList {
    WalkEntry* items;
    size_t count;
    size_t cap;
};

static int wl_push(WalkList* wl, const WalkEntry* e) {
    if (wl->count == wl->cap) {
        size_t ncap = wl->cap ? wl->cap * 2 : 128;
        WalkEntry* ni = (WalkEntry*)realloc(wl->items, ncap * sizeof(WalkEntry));
        if (!ni) return -1;
        wl->items = ni;
        wl->cap = ncap;
    }
    wl->items[wl->count++] = *e;
    return 0;
}

static int cmp_walk(const void* a, const void* b) {
    return strcmp(((const WalkEntry*)a)->rel, ((const WalkEntry*)b)->rel);
}

static int should_skip_dir(const char* name) {
    return strcmp(name, ".dsh_worlds") == 0 ||
           strcmp(name, ".git") == 0 ||
           strcmp(name, "node_modules") == 0 ||
           strcmp(name, ".dsh_checkpoints") == 0;
}

static void walk_dir_rec(const char* root, const char* rel_prefix, WalkList* wl, int compute_hash) {
    char dir_path[PATH_MAX];
    if (rel_prefix[0]) snprintf(dir_path, sizeof(dir_path), "%s/%s", root, rel_prefix);
    else snprintf(dir_path, sizeof(dir_path), "%s", root);

    DIR* d = opendir(dir_path);
    if (!d) return;
    struct dirent* ent;
    while ((ent = readdir(d)) != nullptr) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        char rel[512];
        if (rel_prefix[0]) snprintf(rel, sizeof(rel), "%s/%s", rel_prefix, ent->d_name);
        else snprintf(rel, sizeof(rel), "%s", ent->d_name);

        char full[PATH_MAX];
        snprintf(full, sizeof(full), "%s/%s", root, rel);
        struct stat st;
        if (lstat(full, &st) != 0) continue;

        if (S_ISDIR(st.st_mode)) {
            if (!should_skip_dir(ent->d_name)) {
                walk_dir_rec(root, rel, wl, compute_hash);
            }
        } else if (S_ISLNK(st.st_mode)) {
            WalkEntry e{};
            snprintf(e.rel, sizeof(e.rel), "%s", rel);
            e.type = 'L';
            e.mode = st.st_mode;
            ssize_t lr = readlink(full, e.link_target, sizeof(e.link_target) - 1);
            if (lr >= 0) e.link_target[lr] = '\0';
            e.size = (size_t)(lr > 0 ? lr : 0);
            e.hash = zig_fnv1a64((const uint8_t*)e.link_target, strlen(e.link_target));
            wl_push(wl, &e);
        } else if (S_ISREG(st.st_mode)) {
            WalkEntry e{};
            snprintf(e.rel, sizeof(e.rel), "%s", rel);
            e.type = 'F';
            e.mode = st.st_mode;
            e.size = (size_t)st.st_size;
            e.mtime_ns = (int64_t)st.st_mtim.tv_sec * 1000000000LL + (int64_t)st.st_mtim.tv_nsec;
            if (compute_hash) {
                size_t sz = 0;
                e.hash = hash_file_fnv64(full, &sz);
            }
            wl_push(wl, &e);
        }
    }
    closedir(d);
}

static void cas_blob_path(const char* workspace, uint64_t hash, size_t size, char* out, size_t cap) {
    uint8_t shard = (uint8_t)(hash & 0xff);
    snprintf(out, cap, "%s/.dsh_worlds/cas/%02x/%016llx_%zu",
             workspace, shard, (unsigned long long)hash, size);
}

static int parse_manifest(const char* manifest_path, WalkList* out) {
    FILE* f = fopen(manifest_path, "r");
    if (!f) return -1;
    char line[1280];
    while (fgets(line, sizeof(line), f)) {
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) line[--len] = '\0';
        if (!len) continue;
        WalkEntry e{};
        char type_c = 'F';
        unsigned int mode_oct = 0644;
        unsigned long long sz = 0, h = 0;
        long long mt = 0;
        char* p1 = strchr(line, '\t');
        if (!p1) continue;
        *p1 = '\0';
        snprintf(e.rel, sizeof(e.rel), "%s", line);
        char* rest = p1 + 1;
        char link_buf[512] = "";
        int fields = sscanf(rest, "%c\t%o\t%llu\t%lld\t%llx\t%511[^\n]",
                            &type_c, &mode_oct, &sz, &mt, &h, link_buf);
        if (fields < 5) continue;
        e.type = type_c;
        e.mode = (mode_t)mode_oct;
        e.size = (size_t)sz;
        e.mtime_ns = (int64_t)mt;
        e.hash = (uint64_t)h;
        snprintf(e.link_target, sizeof(e.link_target), "%s", link_buf);
        wl_push(out, &e);
    }
    fclose(f);
    return 0;
}

static const WalkEntry* find_entry(const WalkList* wl, const char* rel) {
    // Manifest & walks are sorted alphabetically -> O(log N) binary search
    size_t lo = 0, hi = wl->count;
    while (lo < hi) {
        size_t mid = lo + (hi - lo) / 2;
        int c = strcmp(wl->items[mid].rel, rel);
        if (c == 0) return &wl->items[mid];
        if (c < 0) lo = mid + 1;
        else hi = mid;
    }
    return nullptr;
}

extern "C" int32_t cow_world_begin(
    const char* workspace,
    const char* world_id,
    int32_t parent_step,
    const char* db_path,
    char* out_json,
    int32_t out_cap
) {
    if (!workspace || !world_id) return -1;
    uint64_t t0 = now_us();

    char worlds_dir[PATH_MAX], snap_dir[PATH_MAX], manifest_path[PATH_MAX];
    snprintf(worlds_dir, sizeof(worlds_dir), "%s/.dsh_worlds", workspace);
    snprintf(snap_dir, sizeof(snap_dir), "%s/.dsh_worlds/snapshots/%s", workspace, world_id);
    snprintf(manifest_path, sizeof(manifest_path), "%s/manifest.tsv", snap_dir);
    mkdir_p(snap_dir);

    // Load latest/parent manifest for O(1) mtime+size skip
    WalkList prev{};
    char latest_link[PATH_MAX], latest_manifest[PATH_MAX];
    snprintf(latest_link, sizeof(latest_link), "%s/.dsh_worlds/LATEST", workspace);
    FILE* lf = fopen(latest_link, "r");
    if (lf) {
        char prev_id[128] = "";
        if (fgets(prev_id, sizeof(prev_id), lf)) {
            size_t pl = strlen(prev_id);
            while (pl && (prev_id[pl - 1] == '\n' || prev_id[pl - 1] == '\r')) prev_id[--pl] = '\0';
            if (pl) {
                snprintf(latest_manifest, sizeof(latest_manifest), "%s/.dsh_worlds/snapshots/%s/manifest.tsv", workspace, prev_id);
                parse_manifest(latest_manifest, &prev);
            }
        }
        fclose(lf);
    }

    WalkList cur{};
    walk_dir_rec(workspace, "", &cur, 0);
    if (cur.count > 1) qsort(cur.items, cur.count, sizeof(WalkEntry), cmp_walk);

    size_t cas_hits = 0, cas_new = 0;
    uint64_t total_bytes = 0, stored_bytes = 0;

    FILE* mf = fopen(manifest_path, "w");
    if (!mf) {
        free(prev.items);
        free(cur.items);
        return -2;
    }

    for (size_t i = 0; i < cur.count; ++i) {
        WalkEntry* e = &cur.items[i];
        total_bytes += e->size;
        if (e->type == 'F') {
            const WalkEntry* pe = find_entry(&prev, e->rel);
            char blob[PATH_MAX];
            if (pe && pe->type == 'F' && pe->size == e->size && pe->mtime_ns == e->mtime_ns) {
                e->hash = pe->hash;
                cas_blob_path(workspace, e->hash, e->size, blob, sizeof(blob));
                if (access(blob, F_OK) == 0) {
                    cas_hits++;
                } else {
                    char full[PATH_MAX];
                    snprintf(full, sizeof(full), "%s/%s", workspace, e->rel);
                    clone_or_copy_file(full, blob, 0444, 1);
                    cas_new++;
                    stored_bytes += e->size;
                }
            } else {
                char full[PATH_MAX];
                snprintf(full, sizeof(full), "%s/%s", workspace, e->rel);
                size_t real_sz = 0;
                e->hash = hash_file_fnv64(full, &real_sz);
                cas_blob_path(workspace, e->hash, e->size, blob, sizeof(blob));
                if (access(blob, F_OK) == 0) {
                    cas_hits++;
                } else {
                    clone_or_copy_file(full, blob, 0444, 1);
                    cas_new++;
                    stored_bytes += e->size;
                }
            }
            fprintf(mf, "%s\tF\t%o\t%zu\t%lld\t%016llx\n",
                    e->rel, (unsigned)(e->mode & 0777), e->size, (long long)e->mtime_ns,
                    (unsigned long long)e->hash);
        } else {
            fprintf(mf, "%s\tL\t%o\t%zu\t0\t%016llx\t%s\n",
                    e->rel, (unsigned)(e->mode & 0777), e->size,
                    (unsigned long long)e->hash, e->link_target);
        }
    }
    fclose(mf);

    // Snapshot optional SQLite/WAL DB state cleanly
    int db_copied = 0;
    if (db_path && db_path[0] && access(db_path, F_OK) == 0) {
        char db_snap[PATH_MAX];
        snprintf(db_snap, sizeof(db_snap), "%s/state.db", snap_dir);
        if (clone_or_copy_file(db_path, db_snap, 0644, 0) == 0) db_copied = 1;
        char wal_src[PATH_MAX], wal_dst[PATH_MAX];
        snprintf(wal_src, sizeof(wal_src), "%s-wal", db_path);
        if (access(wal_src, F_OK) == 0) {
            snprintf(wal_dst, sizeof(wal_dst), "%s/state.db-wal", snap_dir);
            clone_or_copy_file(wal_src, wal_dst, 0644, 0);
        }
    }

    // Record latest world id + metadata
    lf = fopen(latest_link, "w");
    if (lf) {
        fprintf(lf, "%s\n", world_id);
        fclose(lf);
    }

    uint64_t elapsed = now_us() - t0;
    if (out_json && out_cap > 0) {
        snprintf(out_json, (size_t)out_cap,
                 "{\"ok\":true,\"world_id\":\"%s\",\"parent_step\":%d,\"files\":%zu,"
                 "\"total_bytes\":%llu,\"cas_hits\":%zu,\"cas_new\":%zu,\"stored_bytes\":%llu,"
                 "\"db_snapshotted\":%s,\"elapsed_us\":%llu}",
                 world_id, parent_step, cur.count,
                 (unsigned long long)total_bytes, cas_hits, cas_new,
                 (unsigned long long)stored_bytes, db_copied ? "true" : "false",
                 (unsigned long long)elapsed);
    }

    free(prev.items);
    free(cur.items);
    return 0;
}

extern "C" int32_t cow_world_restore(
    const char* workspace,
    const char* world_id,
    const char* db_path,
    char* out_json,
    int32_t out_cap
) {
    if (!workspace || !world_id) return -1;
    uint64_t t0 = now_us();

    char snap_dir[PATH_MAX], manifest_path[PATH_MAX];
    snprintf(snap_dir, sizeof(snap_dir), "%s/.dsh_worlds/snapshots/%s", workspace, world_id);
    snprintf(manifest_path, sizeof(manifest_path), "%s/manifest.tsv", snap_dir);

    WalkList target{};
    if (parse_manifest(manifest_path, &target) != 0) {
        if (out_json && out_cap > 0) snprintf(out_json, (size_t)out_cap, "{\"ok\":false,\"error\":\"snapshot not found\"}");
        return -2;
    }
    if (target.count > 1) qsort(target.items, target.count, sizeof(WalkEntry), cmp_walk);

    WalkList cur{};
    walk_dir_rec(workspace, "", &cur, 0);

    size_t removed = 0, restored = 0, unchanged = 0;

    // 1. Remove any files present now that did not exist in target snapshot
    for (size_t i = 0; i < cur.count; ++i) {
        if (!find_entry(&target, cur.items[i].rel)) {
            char full[PATH_MAX];
            snprintf(full, sizeof(full), "%s/%s", workspace, cur.items[i].rel);
            if (unlink(full) == 0) removed++;
        }
    }

    // 2. Restore files from target snapshot
    for (size_t i = 0; i < target.count; ++i) {
        const WalkEntry* te = &target.items[i];
        char full[PATH_MAX];
        snprintf(full, sizeof(full), "%s/%s", workspace, te->rel);

        if (te->type == 'L') {
            ensure_parent_dir(full);
            unlink(full);
            symlink(te->link_target, full);
            restored++;
        } else {
            struct stat st;
            if (lstat(full, &st) == 0 && S_ISREG(st.st_mode)) {
                size_t sz = 0;
                uint64_t cur_h = hash_file_fnv64(full, &sz);
                if (sz == te->size && cur_h == te->hash) {
                    unchanged++;
                    continue;
                }
            }
            char blob[PATH_MAX];
            cas_blob_path(workspace, te->hash, te->size, blob, sizeof(blob));
            if (clone_or_copy_file(blob, full, te->mode, 0) == 0) {
                restored++;
            }
        }
    }

    // 3. Restore DB snapshot atomically if captured
    if (db_path && db_path[0]) {
        char db_snap[PATH_MAX], wal_live[PATH_MAX], wal_snap[PATH_MAX], shm_live[PATH_MAX];
        snprintf(db_snap, sizeof(db_snap), "%s/state.db", snap_dir);
        if (access(db_snap, F_OK) == 0) {
            snprintf(shm_live, sizeof(shm_live), "%s-shm", db_path);
            unlink(shm_live);
            clone_or_copy_file(db_snap, db_path, 0644, 0);
            snprintf(wal_live, sizeof(wal_live), "%s-wal", db_path);
            snprintf(wal_snap, sizeof(wal_snap), "%s/state.db-wal", snap_dir);
            if (access(wal_snap, F_OK) == 0) clone_or_copy_file(wal_snap, wal_live, 0644, 0);
            else unlink(wal_live);
        }
    }

    char latest_link[PATH_MAX];
    snprintf(latest_link, sizeof(latest_link), "%s/.dsh_worlds/LATEST", workspace);
    FILE* lf = fopen(latest_link, "w");
    if (lf) {
        fprintf(lf, "%s\n", world_id);
        fclose(lf);
    }

    uint64_t elapsed = now_us() - t0;
    if (out_json && out_cap > 0) {
        snprintf(out_json, (size_t)out_cap,
                 "{\"ok\":true,\"world_id\":\"%s\",\"restored\":%zu,\"removed\":%zu,\"unchanged\":%zu,\"elapsed_us\":%llu}",
                 world_id, restored, removed, unchanged, (unsigned long long)elapsed);
    }

    free(cur.items);
    free(target.items);
    return 0;
}

extern "C" int32_t cow_world_diff(
    const char* workspace,
    const char* world_id,
    char* out_json,
    int32_t out_cap
) {
    if (!workspace || !world_id || !out_json || out_cap <= 0) return -1;
    char manifest_path[PATH_MAX];
    snprintf(manifest_path, sizeof(manifest_path), "%s/.dsh_worlds/snapshots/%s/manifest.tsv", workspace, world_id);

    WalkList base{};
    if (parse_manifest(manifest_path, &base) != 0) {
        snprintf(out_json, (size_t)out_cap, "{\"ok\":false,\"error\":\"snapshot not found\"}");
        return -2;
    }
    if (base.count > 1) qsort(base.items, base.count, sizeof(WalkEntry), cmp_walk);

    WalkList cur{};
    walk_dir_rec(workspace, "", &cur, 0);
    if (cur.count > 1) qsort(cur.items, cur.count, sizeof(WalkEntry), cmp_walk);

    size_t pos = 0;
    pos += (size_t)snprintf(out_json + pos, (size_t)out_cap - pos, "{\"ok\":true,\"world_id\":\"%s\",\"changes\":[", world_id);
    int first = 1;
    size_t added = 0, modified = 0, deleted = 0;

    for (size_t i = 0; i < cur.count && pos + 600 < (size_t)out_cap; ++i) {
        const WalkEntry* ce = &cur.items[i];
        const WalkEntry* be = find_entry(&base, ce->rel);
        char full[PATH_MAX];
        snprintf(full, sizeof(full), "%s/%s", workspace, ce->rel);
        if (!be) {
            added++;
            char esc[640];
            json_escape(ce->rel, esc, sizeof(esc));
            pos += (size_t)snprintf(out_json + pos, (size_t)out_cap - pos,
                                    "%s{\"op\":\"added\",\"path\":\"%s\",\"bytes\":%zu}",
                                    first ? "" : ",", esc, ce->size);
            first = 0;
        } else if (ce->type == 'F') {
            size_t sz = 0;
            uint64_t ch = hash_file_fnv64(full, &sz);
            if (sz != be->size || ch != be->hash) {
                modified++;
                char esc[640];
                json_escape(ce->rel, esc, sizeof(esc));
                pos += (size_t)snprintf(out_json + pos, (size_t)out_cap - pos,
                                        "%s{\"op\":\"modified\",\"path\":\"%s\",\"old_bytes\":%zu,\"new_bytes\":%zu}",
                                        first ? "" : ",", esc, be->size, sz);
                first = 0;
            }
        }
    }

    for (size_t i = 0; i < base.count && pos + 600 < (size_t)out_cap; ++i) {
        if (!find_entry(&cur, base.items[i].rel)) {
            deleted++;
            char esc[640];
            json_escape(base.items[i].rel, esc, sizeof(esc));
            pos += (size_t)snprintf(out_json + pos, (size_t)out_cap - pos,
                                    "%s{\"op\":\"deleted\",\"path\":\"%s\"}",
                                    first ? "" : ",", esc);
            first = 0;
        }
    }

    snprintf(out_json + pos, (size_t)out_cap - pos,
             "],\"summary\":{\"added\":%zu,\"modified\":%zu,\"deleted\":%zu}}",
             added, modified, deleted);

    free(base.items);
    free(cur.items);
    return 0;
}

// ==================== 4-Way Speculative Parallel Branching ====================

static int run_cmd_in_dir(const char* dir, const char* cmd, int32_t timeout_ms, char* out_buf, size_t out_cap) {
    int pfd[2];
    if (pipe(pfd) != 0) return -1;
    pid_t pid = fork();
    if (pid == 0) {
        close(pfd[0]);
        dup2(pfd[1], STDOUT_FILENO);
        dup2(pfd[1], STDERR_FILENO);
        close(pfd[1]);
        if (dir && chdir(dir) != 0) _exit(126);
        execl("/system/bin/sh", "sh", "-c", cmd, (char*)nullptr);
        execl("/bin/sh", "sh", "-c", cmd, (char*)nullptr);
        _exit(127);
    }
    close(pfd[1]);
    fcntl(pfd[0], F_SETFL, O_NONBLOCK);
    uint64_t deadline = now_us() + (uint64_t)(timeout_ms > 0 ? timeout_ms : 15000) * 1000ULL;
    size_t len = 0;
    int status = -1;
    while (1) {
        char buf[1024];
        ssize_t n = read(pfd[0], buf, sizeof(buf));
        if (n > 0 && len + 1 < out_cap) {
            size_t take = (size_t)n;
            if (len + take >= out_cap) take = out_cap - 1 - len;
            memcpy(out_buf + len, buf, take);
            len += take;
        }
        pid_t w = waitpid(pid, &status, WNOHANG);
        if (w == pid) {
            // Drain tail
            while ((n = read(pfd[0], buf, sizeof(buf))) > 0 && len + 1 < out_cap) {
                size_t take = (size_t)n;
                if (len + take >= out_cap) take = out_cap - 1 - len;
                memcpy(out_buf + len, buf, take);
                len += take;
            }
            break;
        }
        if (now_us() > deadline) {
            kill(pid, SIGKILL);
            waitpid(pid, &status, 0);
            close(pfd[0]);
            out_buf[len] = '\0';
            return 124;
        }
        usleep(1000);
    }
    close(pfd[0]);
    out_buf[len] = '\0';
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128;
}

struct BranchTask {
    int index;
    char branch_dir[PATH_MAX];
    const char* cmd;
    const char* verify_cmd;
    int32_t timeout_ms;
    int cmd_exit;
    int verify_exit;
    uint64_t elapsed_us;
    char output[4096];
};

static void* branch_worker(void* arg) {
    BranchTask* t = (BranchTask*)arg;
    uint64_t t0 = now_us();
    char cmd_out[2048] = "";
    char ver_out[2048] = "";
    t->cmd_exit = run_cmd_in_dir(t->branch_dir, t->cmd, t->timeout_ms, cmd_out, sizeof(cmd_out));
    if (t->cmd_exit == 0 && t->verify_cmd && t->verify_cmd[0]) {
        t->verify_exit = run_cmd_in_dir(t->branch_dir, t->verify_cmd, t->timeout_ms, ver_out, sizeof(ver_out));
    } else if (t->verify_cmd && t->verify_cmd[0]) {
        t->verify_exit = t->cmd_exit;
    } else {
        t->verify_exit = t->cmd_exit;
    }
    t->elapsed_us = now_us() - t0;
    snprintf(t->output, sizeof(t->output), "%s%s%s", cmd_out, (ver_out[0] ? "\n[verify] " : ""), ver_out);
    return nullptr;
}

extern "C" int32_t cow_speculate_parallel(
    const char* workspace,
    const char* const* branch_cmds,
    int32_t branch_count,
    const char* verify_cmd,
    int32_t timeout_ms,
    char* out_json,
    int32_t out_cap
) {
    if (!workspace || !branch_cmds || branch_count <= 0) return -1;
    if (branch_count > 4) branch_count = 4;
    uint64_t total_t0 = now_us();

    // 1. Capture baseline pre-speculation snapshot
    char base_info[512];
    char base_id[64];
    snprintf(base_id, sizeof(base_id), "pre_spec_%llu", (unsigned long long)total_t0);
    cow_world_begin(workspace, base_id, -1, nullptr, base_info, sizeof(base_info));

    WalkList base_files{};
    walk_dir_rec(workspace, "", &base_files, 0);

    char spec_root[PATH_MAX];
    snprintf(spec_root, sizeof(spec_root), "%s/.dsh_worlds/spec_%llu", workspace, (unsigned long long)total_t0);
    rm_rf(spec_root);
    mkdir_p(spec_root);

    BranchTask tasks[4]{};
    pthread_t threads[4]{};

    // 2. Materialize N isolated CoW world clones & launch N concurrent OS threads
    for (int i = 0; i < branch_count; ++i) {
        tasks[i].index = i;
        tasks[i].cmd = branch_cmds[i];
        tasks[i].verify_cmd = verify_cmd;
        tasks[i].timeout_ms = timeout_ms;
        snprintf(tasks[i].branch_dir, sizeof(tasks[i].branch_dir), "%s/b%d", spec_root, i);
        mkdir_p(tasks[i].branch_dir);

        for (size_t fi = 0; fi < base_files.count; ++fi) {
            const WalkEntry* fe = &base_files.items[fi];
            char src[PATH_MAX], dst[PATH_MAX];
            snprintf(src, sizeof(src), "%s/%s", workspace, fe->rel);
            snprintf(dst, sizeof(dst), "%s/%s", tasks[i].branch_dir, fe->rel);
            if (fe->type == 'L') {
                ensure_parent_dir(dst);
                symlink(fe->link_target, dst);
            } else {
                // Full write-isolated clone (FICLONE CoW or sendfile), zero hardlink cross-bleed
                clone_or_copy_file(src, dst, fe->mode, 0);
            }
        }
        pthread_create(&threads[i], nullptr, branch_worker, &tasks[i]);
    }

    for (int i = 0; i < branch_count; ++i) {
        pthread_join(threads[i], nullptr);
    }

    // 3. Pick winning branch: passed verify_exit == 0 & cmd_exit == 0, fastest wins
    int winner = -1;
    for (int i = 0; i < branch_count; ++i) {
        if (tasks[i].cmd_exit == 0 && tasks[i].verify_exit == 0) {
            if (winner < 0 || tasks[i].elapsed_us < tasks[winner].elapsed_us) {
                winner = i;
            }
        }
    }

    // 4. Atomically promote ONLY winner's delta to live workspace
    size_t committed_files = 0;
    if (winner >= 0) {
        WalkList win_files{};
        walk_dir_rec(tasks[winner].branch_dir, "", &win_files, 1);
        if (win_files.count > 1) qsort(win_files.items, win_files.count, sizeof(WalkEntry), cmp_walk);

        for (size_t i = 0; i < base_files.count; ++i) {
            if (!find_entry(&win_files, base_files.items[i].rel)) {
                char live[PATH_MAX];
                snprintf(live, sizeof(live), "%s/%s", workspace, base_files.items[i].rel);
                unlink(live);
                committed_files++;
            }
        }
        for (size_t i = 0; i < win_files.count; ++i) {
            const WalkEntry* we = &win_files.items[i];
            char src[PATH_MAX], dst[PATH_MAX];
            snprintf(src, sizeof(src), "%s/%s", tasks[winner].branch_dir, we->rel);
            snprintf(dst, sizeof(dst), "%s/%s", workspace, we->rel);
            if (we->type == 'L') {
                ensure_parent_dir(dst);
                unlink(dst);
                symlink(we->link_target, dst);
                committed_files++;
            } else {
                size_t lsz = 0;
                uint64_t lh = hash_file_fnv64(dst, &lsz);
                if (lsz != we->size || lh != we->hash || access(dst, F_OK) != 0) {
                    clone_or_copy_file(src, dst, we->mode, 0);
                    committed_files++;
                }
            }
        }
        free(win_files.items);
    }

    // 5. Vaporize ALL temporary branch clones with ZERO residue
    rm_rf(spec_root);
    free(base_files.items);

    uint64_t total_elapsed = now_us() - total_t0;
    if (out_json && out_cap > 0) {
        size_t pos = 0;
        pos += (size_t)snprintf(
            out_json + pos, (size_t)out_cap - pos,
            "{\"ok\":true,\"winner_index\":%d,\"committed\":%s,\"committed_files\":%zu,"
            "\"baseline_snapshot\":\"%s\",\"total_elapsed_us\":%llu,\"branches\":[",
            winner, (winner >= 0 ? "true" : "false"), committed_files, base_id,
            (unsigned long long)total_elapsed
        );
        for (int i = 0; i < branch_count && pos + 512 < (size_t)out_cap; ++i) {
            char esc_out[1024];
            json_escape(tasks[i].output, esc_out, sizeof(esc_out));
            const char* status = (i == winner) ? "committed_winner" : "vaporized";
            pos += (size_t)snprintf(
                out_json + pos, (size_t)out_cap - pos,
                "%s{\"index\":%d,\"status\":\"%s\",\"cmd_exit\":%d,\"verify_exit\":%d,"
                "\"elapsed_us\":%llu,\"output\":\"%s\"}",
                (i == 0 ? "" : ","), i, status, tasks[i].cmd_exit, tasks[i].verify_exit,
                (unsigned long long)tasks[i].elapsed_us, esc_out
            );
        }
        snprintf(out_json + pos, (size_t)out_cap - pos, "]}");
    }
    return winner;
}

extern "C" int32_t cow_world_prune(const char* workspace, int32_t keep_latest) {
    if (!workspace) return -1;
    char snaps[PATH_MAX];
    snprintf(snaps, sizeof(snaps), "%s/.dsh_worlds/snapshots", workspace);
    DIR* d = opendir(snaps);
    if (!d) return 0;

    struct SnapTime { char name[128]; time_t mt; };
    SnapTime list[256];
    int count = 0;
    struct dirent* ent;
    while ((ent = readdir(d)) != nullptr && count < 256) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        char full[PATH_MAX];
        snprintf(full, sizeof(full), "%s/%s", snaps, ent->d_name);
        struct stat st;
        if (stat(full, &st) == 0 && S_ISDIR(st.st_mode)) {
            snprintf(list[count].name, sizeof(list[count].name), "%s", ent->d_name);
            list[count].mt = st.st_mtime;
            count++;
        }
    }
    closedir(d);

    if (count <= keep_latest || keep_latest < 0) return 0;
    // Simple selection sort newest first
    for (int i = 0; i < count; ++i) {
        for (int j = i + 1; j < count; ++j) {
            if (list[j].mt > list[i].mt) {
                SnapTime tmp = list[i]; list[i] = list[j]; list[j] = tmp;
            }
        }
    }
    int removed = 0;
    for (int i = keep_latest; i < count; ++i) {
        char full[PATH_MAX];
        snprintf(full, sizeof(full), "%s/%s", snaps, list[i].name);
        if (rm_rf(full) == 0) removed++;
    }
    return removed;
}
