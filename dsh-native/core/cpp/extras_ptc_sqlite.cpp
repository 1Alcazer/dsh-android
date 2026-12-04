#ifndef _GNU_SOURCE
#define _GNU_SOURCE 1
#endif
#include "../include/dsh_hybrid.h"

#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <pty.h>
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

extern "C" {

static char g_native_lib_dir[1024] = "";

void dsh_set_native_lib_dir(const char* dir) {
    if (!dir || !*dir) return;
    snprintf(g_native_lib_dir, sizeof(g_native_lib_dir), "%s", dir);
    setenv("DSH_LIB_DIR", g_native_lib_dir, 1);
}

static uint64_t monotonic_us_now(void) {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000ULL + static_cast<uint64_t>(ts.tv_nsec) / 1000ULL;
}

static void* dlopen_multi(const char* soname, const char* fallback_abs) {
    char path[1200];
    const char* env_dir = getenv("DSH_LIB_DIR");
    if (env_dir && *env_dir) {
        snprintf(path, sizeof(path), "%s/%s", env_dir, soname);
        void* h = dlopen(path, RTLD_LAZY);
        if (h) return h;
    }
    if (g_native_lib_dir[0]) {
        snprintf(path, sizeof(path), "%s/%s", g_native_lib_dir, soname);
        void* h = dlopen(path, RTLD_LAZY);
        if (h) return h;
    }
    void* h = dlopen(soname, RTLD_LAZY);
    if (h) return h;
    if (fallback_abs && *fallback_abs) {
        h = dlopen(fallback_abs, RTLD_LAZY);
        if (h) return h;
    }
    return nullptr;
}

struct StrBuf {
    char* data;
    size_t len;
    size_t cap;
};

static void sb_init(StrBuf* b, size_t cap = 4096) {
    b->cap = cap < 256 ? 256 : cap;
    b->data = static_cast<char*>(malloc(b->cap));
    b->len = 0;
    if (b->data) b->data[0] = '\0';
}

static void sb_free(StrBuf* b) {
    free(b->data);
    b->data = nullptr;
    b->len = b->cap = 0;
}

static bool sb_reserve(StrBuf* b, size_t extra) {
    if (!b->data) return false;
    if (b->len + extra + 1 <= b->cap) return true;
    size_t nc = b->cap;
    while (nc < b->len + extra + 1) nc *= 2;
    char* p = static_cast<char*>(realloc(b->data, nc));
    if (!p) return false;
    b->data = p;
    b->cap = nc;
    return true;
}

static void sb_append_n(StrBuf* b, const char* s, size_t n) {
    if (!s || n == 0 || !sb_reserve(b, n)) return;
    memcpy(b->data + b->len, s, n);
    b->len += n;
    b->data[b->len] = '\0';
}

static void sb_append(StrBuf* b, const char* s) {
    if (s) sb_append_n(b, s, strlen(s));
}

static void sb_append_json_str(StrBuf* b, const char* s, size_t n) {
    sb_append_n(b, "\"", 1);
    for (size_t i = 0; i < n; ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        switch (c) {
            case '"':  sb_append_n(b, "\\\"", 2); break;
            case '\\': sb_append_n(b, "\\\\", 2); break;
            case '\n': sb_append_n(b, "\\n", 2); break;
            case '\r': sb_append_n(b, "\\r", 2); break;
            case '\t': sb_append_n(b, "\\t", 2); break;
            default:
                if (c < 0x20) {
                    char esc[8];
                    snprintf(esc, sizeof(esc), "\\u%04x", c);
                    sb_append_n(b, esc, 6);
                } else {
                    sb_append_n(b, reinterpret_cast<const char*>(&c), 1);
                }
        }
    }
    sb_append_n(b, "\"", 1);
}

static int copy_to_out(const StrBuf* b, char* out, int32_t out_cap) {
    if (!out || out_cap <= 0 || !b->data) return -1;
    size_t n = b->len < static_cast<size_t>(out_cap - 1) ? b->len : static_cast<size_t>(out_cap - 1);
    memcpy(out, b->data, n);
    out[n] = '\0';
    return static_cast<int>(n);
}

/* ==================== Workspace Sandbox Path Resolver ==================== */

static bool resolve_workspace_path(const char* workspace, const char* rel, char* out, size_t cap) {
    if (!workspace || !*workspace) return false;
    char ws_real[PATH_MAX];
    if (!realpath(workspace, ws_real)) {
        snprintf(ws_real, sizeof(ws_real), "%s", workspace);
    }
    if (!rel || !*rel || strcmp(rel, ".") == 0) {
        snprintf(out, cap, "%s", ws_real);
        return true;
    }
    char joined[PATH_MAX * 2];
    if (rel[0] == '/') {
        snprintf(joined, sizeof(joined), "%s", rel);
    } else {
        snprintf(joined, sizeof(joined), "%s/%s", ws_real, rel);
    }
    char resolved[PATH_MAX];
    if (realpath(joined, resolved)) {
        size_t wlen = strlen(ws_real);
        if (strncmp(resolved, ws_real, wlen) != 0 || (resolved[wlen] != '/' && resolved[wlen] != '\0')) {
            return false;
        }
        snprintf(out, cap, "%s", resolved);
        return true;
    }
    /* File may not exist yet (e.g. write): verify normalized components stay within ws_real */
    if (rel[0] == '/') {
        size_t wlen = strlen(ws_real);
        if (strncmp(joined, ws_real, wlen) != 0 || (joined[wlen] != '/' && joined[wlen] != '\0')) {
            return false;
        }
    }
    /* Reject explicit parent traversal segments */
    const char* p = rel;
    while (*p) {
        const char* slash = strchr(p, '/');
        size_t slen = slash ? static_cast<size_t>(slash - p) : strlen(p);
        if (slen == 2 && p[0] == '.' && p[1] == '.') return false;
        if (!slash) break;
        p = slash + 1;
    }
    snprintf(out, cap, "%s", joined);
    return true;
}

static void mkdir_p_parent(const char* file_path) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", file_path);
    for (char* p = tmp + 1; *p; ++p) {
        if (*p == '/') {
            *p = '\0';
            mkdir(tmp, 0755);
            *p = '/';
        }
    }
}

/* ==================== SQLite 3.54.1 FTS5 Engine (via dlopen) ==================== */

struct sqlite3;
struct sqlite3_stmt;
typedef void (*sqlite3_destructor_type)(void*);

#define DSH_SQLITE_OK                0
#define DSH_SQLITE_ROW               100
#define DSH_SQLITE_DONE              101
#define DSH_SQLITE_OPEN_READWRITE    0x00000002
#define DSH_SQLITE_OPEN_CREATE       0x00000004
#define DSH_SQLITE_OPEN_FULLMUTEX    0x00010000
#define DSH_SQLITE_CHECKPOINT_PASSIVE 0
#define DSH_SQLITE_TRANSIENT         (reinterpret_cast<sqlite3_destructor_type>(-1))

struct SqliteApi {
    void* handle;
    int (*open_v2)(const char*, sqlite3**, int, const char*);
    int (*close_v2)(sqlite3*);
    int (*exec)(sqlite3*, const char*, int (*)(void*, int, char**, char**), void*, char**);
    int (*prepare_v2)(sqlite3*, const char*, int, sqlite3_stmt**, const char**);
    int (*bind_text)(sqlite3_stmt*, int, const char*, int, sqlite3_destructor_type);
    int (*bind_int)(sqlite3_stmt*, int, int);
    int (*step)(sqlite3_stmt*);
    const unsigned char* (*column_text)(sqlite3_stmt*, int);
    double (*column_double)(sqlite3_stmt*, int);
    int (*finalize)(sqlite3_stmt*);
    int (*wal_checkpoint_v2)(sqlite3*, const char*, int, int*, int*);
    void (*free_mem)(void*);
};

static pthread_mutex_t g_db_mtx = PTHREAD_MUTEX_INITIALIZER;
static SqliteApi g_sql {};
static bool g_sql_tried = false;
static sqlite3* g_db = nullptr;
static char g_db_path[1024] = "";

static bool ensure_sqlite_loaded(void) {
    if (g_sql.handle) return true;
    if (g_sql_tried) return false;
    g_sql_tried = true;
    void* h = dlopen_multi("libsqlite3.so", "/data/user/0/com.agy/files/usr/lib/libsqlite3.so");
    if (!h) return false;
    g_sql.open_v2 = reinterpret_cast<decltype(g_sql.open_v2)>(dlsym(h, "sqlite3_open_v2"));
    g_sql.close_v2 = reinterpret_cast<decltype(g_sql.close_v2)>(dlsym(h, "sqlite3_close_v2"));
    g_sql.exec = reinterpret_cast<decltype(g_sql.exec)>(dlsym(h, "sqlite3_exec"));
    g_sql.prepare_v2 = reinterpret_cast<decltype(g_sql.prepare_v2)>(dlsym(h, "sqlite3_prepare_v2"));
    g_sql.bind_text = reinterpret_cast<decltype(g_sql.bind_text)>(dlsym(h, "sqlite3_bind_text"));
    g_sql.bind_int = reinterpret_cast<decltype(g_sql.bind_int)>(dlsym(h, "sqlite3_bind_int"));
    g_sql.step = reinterpret_cast<decltype(g_sql.step)>(dlsym(h, "sqlite3_step"));
    g_sql.column_text = reinterpret_cast<decltype(g_sql.column_text)>(dlsym(h, "sqlite3_column_text"));
    g_sql.column_double = reinterpret_cast<decltype(g_sql.column_double)>(dlsym(h, "sqlite3_column_double"));
    g_sql.finalize = reinterpret_cast<decltype(g_sql.finalize)>(dlsym(h, "sqlite3_finalize"));
    g_sql.wal_checkpoint_v2 = reinterpret_cast<decltype(g_sql.wal_checkpoint_v2)>(dlsym(h, "sqlite3_wal_checkpoint_v2"));
    g_sql.free_mem = reinterpret_cast<decltype(g_sql.free_mem)>(dlsym(h, "sqlite3_free"));
    if (!g_sql.open_v2 || !g_sql.exec || !g_sql.prepare_v2 || !g_sql.step || !g_sql.finalize) {
        return false;
    }
    g_sql.handle = h;
    return true;
}

static bool ensure_db_open_locked(const char* db_path) {
    if (!ensure_sqlite_loaded() || !db_path || !*db_path) return false;
    if (g_db && strcmp(g_db_path, db_path) == 0) return true;
    if (g_db) {
        g_sql.close_v2(g_db);
        g_db = nullptr;
    }
    mkdir_p_parent(db_path);
    int flags = DSH_SQLITE_OPEN_READWRITE | DSH_SQLITE_OPEN_CREATE | DSH_SQLITE_OPEN_FULLMUTEX;
    if (g_sql.open_v2(db_path, &g_db, flags, nullptr) != DSH_SQLITE_OK || !g_db) {
        g_db = nullptr;
        return false;
    }
    snprintf(g_db_path, sizeof(g_db_path), "%s", db_path);
    const char* ddl =
        "PRAGMA journal_mode=WAL;"
        "PRAGMA synchronous=NORMAL;"
        "PRAGMA busy_timeout=3000;"
        "PRAGMA temp_store=MEMORY;"
        "CREATE TABLE IF NOT EXISTS dsh_messages ("
        "  id INTEGER PRIMARY KEY AUTOINCREMENT,"
        "  session_id TEXT NOT NULL,"
        "  msg_id TEXT NOT NULL,"
        "  role TEXT NOT NULL,"
        "  content TEXT NOT NULL,"
        "  ts INTEGER NOT NULL DEFAULT (strftime('%s','now')),"
        "  UNIQUE(session_id, msg_id)"
        ");"
        "CREATE VIRTUAL TABLE IF NOT EXISTS dsh_fts USING fts5("
        "  session_id, msg_id, role, content, tokenize='porter unicode61'"
        ");"
        "CREATE TABLE IF NOT EXISTS dsh_kv (k TEXT PRIMARY KEY, v TEXT NOT NULL);";
    char* errmsg = nullptr;
    int rc = g_sql.exec(g_db, ddl, nullptr, nullptr, &errmsg);
    if (errmsg && g_sql.free_mem) g_sql.free_mem(errmsg);
    return rc == DSH_SQLITE_OK;
}

int32_t sqlite_fts_init(const char* db_path) {
    pthread_mutex_lock(&g_db_mtx);
    bool ok = ensure_db_open_locked(db_path);
    pthread_mutex_unlock(&g_db_mtx);
    return ok ? 0 : -1;
}

static int exec_bind4(const char* sql, const char* a, const char* b, const char* c, const char* d) {
    sqlite3_stmt* st = nullptr;
    if (g_sql.prepare_v2(g_db, sql, -1, &st, nullptr) != DSH_SQLITE_OK) return -1;
    g_sql.bind_text(st, 1, a ? a : "", -1, DSH_SQLITE_TRANSIENT);
    g_sql.bind_text(st, 2, b ? b : "", -1, DSH_SQLITE_TRANSIENT);
    if (c) g_sql.bind_text(st, 3, c, -1, DSH_SQLITE_TRANSIENT);
    if (d) g_sql.bind_text(st, 4, d, -1, DSH_SQLITE_TRANSIENT);
    int rc = g_sql.step(st);
    g_sql.finalize(st);
    return (rc == DSH_SQLITE_DONE || rc == DSH_SQLITE_ROW) ? 0 : -1;
}

int32_t sqlite_fts_index(
    const char* db_path,
    const char* session_id,
    const char* msg_id,
    const char* role,
    const char* content
) {
    pthread_mutex_lock(&g_db_mtx);
    if (!ensure_db_open_locked(db_path)) {
        pthread_mutex_unlock(&g_db_mtx);
        return -1;
    }
    g_sql.exec(g_db, "BEGIN IMMEDIATE;", nullptr, nullptr, nullptr);
    exec_bind4("DELETE FROM dsh_messages WHERE session_id=?1 AND msg_id=?2;", session_id, msg_id, nullptr, nullptr);
    int rc1 = exec_bind4(
        "INSERT INTO dsh_messages(session_id,msg_id,role,content) VALUES(?1,?2,?3,?4);",
        session_id, msg_id, role ? role : "user", content ? content : ""
    );
    exec_bind4("DELETE FROM dsh_fts WHERE session_id=?1 AND msg_id=?2;", session_id, msg_id, nullptr, nullptr);
    int rc2 = exec_bind4(
        "INSERT INTO dsh_fts(session_id,msg_id,role,content) VALUES(?1,?2,?3,?4);",
        session_id, msg_id, role ? role : "user", content ? content : ""
    );
    g_sql.exec(g_db, "COMMIT;", nullptr, nullptr, nullptr);
    if (g_sql.wal_checkpoint_v2) {
        g_sql.wal_checkpoint_v2(g_db, nullptr, DSH_SQLITE_CHECKPOINT_PASSIVE, nullptr, nullptr);
    }
    pthread_mutex_unlock(&g_db_mtx);
    return (rc1 == 0 && rc2 == 0) ? 0 : -1;
}

static void build_safe_fts_query(const char* raw, StrBuf* out) {
    if (!raw || !*raw) return;
    bool in_tok = false;
    bool first = true;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(raw); *p; ++p) {
        unsigned char c = *p;
        bool is_word = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                       (c >= '0' && c <= '9') || c == '_' || c >= 0x80;
        if (is_word) {
            if (!in_tok) {
                if (!first) sb_append(out, " ");
                sb_append(out, "\"");
                in_tok = true;
                first = false;
            }
            sb_append_n(out, reinterpret_cast<const char*>(&c), 1);
        } else if (in_tok) {
            sb_append(out, "\"*");
            in_tok = false;
        }
    }
    if (in_tok) sb_append(out, "\"*");
}

int32_t sqlite_fts_search(
    const char* db_path,
    const char* query,
    int32_t limit,
    char* out_json,
    int32_t out_cap
) {
    StrBuf res;
    sb_init(&res, 4096);
    if (limit <= 0) limit = 20;
    if (limit > 100) limit = 100;

    pthread_mutex_lock(&g_db_mtx);
    if (!ensure_db_open_locked(db_path)) {
        pthread_mutex_unlock(&g_db_mtx);
        sb_append(&res, "{\"ok\":false,\"engine\":\"unavailable\",\"results\":[]}");
        int n = copy_to_out(&res, out_json, out_cap);
        sb_free(&res);
        return n;
    }

    StrBuf fts_q;
    sb_init(&fts_q, 256);
    build_safe_fts_query(query, &fts_q);

    sb_append(&res, "{\"ok\":true,\"engine\":\"sqlite3-fts5\",\"results\":[");
    int count = 0;

    if (fts_q.len > 0) {
        const char* sql =
            "SELECT session_id, msg_id, role, snippet(dsh_fts, 3, '<<', '>>', '...', 20), bm25(dsh_fts) "
            "FROM dsh_fts WHERE dsh_fts MATCH ?1 ORDER BY bm25(dsh_fts) LIMIT ?2;";
        sqlite3_stmt* st = nullptr;
        if (g_sql.prepare_v2(g_db, sql, -1, &st, nullptr) == DSH_SQLITE_OK) {
            g_sql.bind_text(st, 1, fts_q.data, static_cast<int>(fts_q.len), DSH_SQLITE_TRANSIENT);
            g_sql.bind_int(st, 2, limit);
            while (g_sql.step(st) == DSH_SQLITE_ROW) {
                const char* sid = reinterpret_cast<const char*>(g_sql.column_text(st, 0));
                const char* mid = reinterpret_cast<const char*>(g_sql.column_text(st, 1));
                const char* role = reinterpret_cast<const char*>(g_sql.column_text(st, 2));
                const char* snip = reinterpret_cast<const char*>(g_sql.column_text(st, 3));
                double score = g_sql.column_double ? g_sql.column_double(st, 4) : 0.0;
                if (count > 0) sb_append(&res, ",");
                sb_append(&res, "{\"session_id\":");
                sb_append_json_str(&res, sid ? sid : "", sid ? strlen(sid) : 0);
                sb_append(&res, ",\"msg_id\":");
                sb_append_json_str(&res, mid ? mid : "", mid ? strlen(mid) : 0);
                sb_append(&res, ",\"role\":");
                sb_append_json_str(&res, role ? role : "", role ? strlen(role) : 0);
                sb_append(&res, ",\"snippet\":");
                sb_append_json_str(&res, snip ? snip : "", snip ? strlen(snip) : 0);
                char sc_buf[64];
                snprintf(sc_buf, sizeof(sc_buf), ",\"score\":%.4f}", score);
                sb_append(&res, sc_buf);
                count++;
            }
            g_sql.finalize(st);
        }
    }

    /* Fallback substring query when symbols/punctuation returned 0 FTS tokens */
    if (count == 0 && query && *query) {
        const char* like_sql =
            "SELECT session_id, msg_id, role, substr(content, 1, 200) "
            "FROM dsh_messages WHERE content LIKE '%' || ?1 || '%' ORDER BY id DESC LIMIT ?2;";
        sqlite3_stmt* st = nullptr;
        if (g_sql.prepare_v2(g_db, like_sql, -1, &st, nullptr) == DSH_SQLITE_OK) {
            g_sql.bind_text(st, 1, query, -1, DSH_SQLITE_TRANSIENT);
            g_sql.bind_int(st, 2, limit);
            while (g_sql.step(st) == DSH_SQLITE_ROW) {
                const char* sid = reinterpret_cast<const char*>(g_sql.column_text(st, 0));
                const char* mid = reinterpret_cast<const char*>(g_sql.column_text(st, 1));
                const char* role = reinterpret_cast<const char*>(g_sql.column_text(st, 2));
                const char* snip = reinterpret_cast<const char*>(g_sql.column_text(st, 3));
                if (count > 0) sb_append(&res, ",");
                sb_append(&res, "{\"session_id\":");
                sb_append_json_str(&res, sid ? sid : "", sid ? strlen(sid) : 0);
                sb_append(&res, ",\"msg_id\":");
                sb_append_json_str(&res, mid ? mid : "", mid ? strlen(mid) : 0);
                sb_append(&res, ",\"role\":");
                sb_append_json_str(&res, role ? role : "", role ? strlen(role) : 0);
                sb_append(&res, ",\"snippet\":");
                sb_append_json_str(&res, snip ? snip : "", snip ? strlen(snip) : 0);
                sb_append(&res, ",\"score\":0.0}");
                count++;
            }
            g_sql.finalize(st);
        }
    }

    pthread_mutex_unlock(&g_db_mtx);
    sb_free(&fts_q);
    sb_append(&res, "]}");
    int n = copy_to_out(&res, out_json, out_cap);
    sb_free(&res);
    return n;
}

/* ==================== QuickJS-NG ES2023 PTC Runtime (via dlopen) ==================== */

struct JSRuntime;
struct JSContext;

union DshJsUnion {
    uint64_t uint64;
    double float64;
    void* ptr;
    int32_t short_big_int;
};

struct DshJsValue {
    DshJsUnion u;
    int64_t tag;
};

static_assert(sizeof(DshJsValue) == 16, "LP64 QuickJS JSValue must be 16 bytes");

enum {
    DSH_JS_TAG_STRING      = -7,
    DSH_JS_TAG_STRING_ROPE = -6,
    DSH_JS_TAG_OBJECT      = -1,
    DSH_JS_TAG_INT         = 0,
    DSH_JS_TAG_BOOL        = 1,
    DSH_JS_TAG_NULL        = 2,
    DSH_JS_TAG_UNDEFINED   = 3,
    DSH_JS_TAG_EXCEPTION   = 6,
    DSH_JS_TAG_FLOAT64     = 8
};

static inline DshJsValue dsh_js_mkval(int64_t tag, int32_t v) {
    DshJsValue out;
    out.u.uint64 = static_cast<uint32_t>(v);
    out.tag = tag;
    return out;
}

#define DSH_JS_NULL      dsh_js_mkval(DSH_JS_TAG_NULL, 0)
#define DSH_JS_UNDEFINED dsh_js_mkval(DSH_JS_TAG_UNDEFINED, 0)
#define DSH_JS_TRUE      dsh_js_mkval(DSH_JS_TAG_BOOL, 1)
#define DSH_JS_FALSE     dsh_js_mkval(DSH_JS_TAG_BOOL, 0)
#define DSH_JS_EXCEPTION dsh_js_mkval(DSH_JS_TAG_EXCEPTION, 0)

typedef DshJsValue (*DshJsCFunction)(JSContext* ctx, DshJsValue this_val, int argc, DshJsValue* argv);
typedef int (*DshJsInterruptHandler)(JSContext* ctx, void* opaque);

struct QjsApi {
    void* handle;
    JSRuntime* (*new_runtime)(void);
    void (*free_runtime)(JSRuntime*);
    void (*set_memory_limit)(JSRuntime*, size_t);
    void (*set_max_stack_size)(JSRuntime*, size_t);
    void (*set_interrupt_handler)(JSRuntime*, DshJsInterruptHandler, void*);
    JSContext* (*new_context)(JSRuntime*);
    void (*free_context)(JSContext*);
    DshJsValue (*get_global_object)(JSContext*);
    DshJsValue (*new_object)(JSContext*);
    DshJsValue (*new_string_len)(JSContext*, const char*, size_t);
    DshJsValue (*new_cfunction2)(JSContext*, DshJsCFunction, const char*, int, int, int);
    int (*set_property_str)(JSContext*, DshJsValue, const char*, DshJsValue);
    DshJsValue (*eval)(JSContext*, const char*, size_t, const char*, int);
    DshJsValue (*json_stringify)(JSContext*, DshJsValue, DshJsValue, DshJsValue);
    const char* (*to_cstring_len2)(JSContext*, size_t*, DshJsValue, bool);
    void (*free_cstring)(JSContext*, const char*);
    void (*free_value)(JSContext*, DshJsValue);
    DshJsValue (*get_exception)(JSContext*);
    int (*to_int32)(JSContext*, int32_t*, DshJsValue);
};

static pthread_mutex_t g_qjs_mtx = PTHREAD_MUTEX_INITIALIZER;
static QjsApi g_qjs {};
static bool g_qjs_tried = false;

static bool ensure_qjs_loaded(void) {
    if (g_qjs.handle) return true;
    pthread_mutex_lock(&g_qjs_mtx);
    if (!g_qjs.handle && !g_qjs_tried) {
        g_qjs_tried = true;
        void* h = dlopen_multi("libqjs.so", "/data/user/0/com.agy/files/usr/lib/libqjs.so");
        if (h) {
            g_qjs.new_runtime = reinterpret_cast<decltype(g_qjs.new_runtime)>(dlsym(h, "JS_NewRuntime"));
            g_qjs.free_runtime = reinterpret_cast<decltype(g_qjs.free_runtime)>(dlsym(h, "JS_FreeRuntime"));
            g_qjs.set_memory_limit = reinterpret_cast<decltype(g_qjs.set_memory_limit)>(dlsym(h, "JS_SetMemoryLimit"));
            g_qjs.set_max_stack_size = reinterpret_cast<decltype(g_qjs.set_max_stack_size)>(dlsym(h, "JS_SetMaxStackSize"));
            g_qjs.set_interrupt_handler = reinterpret_cast<decltype(g_qjs.set_interrupt_handler)>(dlsym(h, "JS_SetInterruptHandler"));
            g_qjs.new_context = reinterpret_cast<decltype(g_qjs.new_context)>(dlsym(h, "JS_NewContext"));
            g_qjs.free_context = reinterpret_cast<decltype(g_qjs.free_context)>(dlsym(h, "JS_FreeContext"));
            g_qjs.get_global_object = reinterpret_cast<decltype(g_qjs.get_global_object)>(dlsym(h, "JS_GetGlobalObject"));
            g_qjs.new_object = reinterpret_cast<decltype(g_qjs.new_object)>(dlsym(h, "JS_NewObject"));
            g_qjs.new_string_len = reinterpret_cast<decltype(g_qjs.new_string_len)>(dlsym(h, "JS_NewStringLen"));
            g_qjs.new_cfunction2 = reinterpret_cast<decltype(g_qjs.new_cfunction2)>(dlsym(h, "JS_NewCFunction2"));
            g_qjs.set_property_str = reinterpret_cast<decltype(g_qjs.set_property_str)>(dlsym(h, "JS_SetPropertyStr"));
            g_qjs.eval = reinterpret_cast<decltype(g_qjs.eval)>(dlsym(h, "JS_Eval"));
            g_qjs.json_stringify = reinterpret_cast<decltype(g_qjs.json_stringify)>(dlsym(h, "JS_JSONStringify"));
            g_qjs.to_cstring_len2 = reinterpret_cast<decltype(g_qjs.to_cstring_len2)>(dlsym(h, "JS_ToCStringLen2"));
            g_qjs.free_cstring = reinterpret_cast<decltype(g_qjs.free_cstring)>(dlsym(h, "JS_FreeCString"));
            g_qjs.free_value = reinterpret_cast<decltype(g_qjs.free_value)>(dlsym(h, "JS_FreeValue"));
            g_qjs.get_exception = reinterpret_cast<decltype(g_qjs.get_exception)>(dlsym(h, "JS_GetException"));
            g_qjs.to_int32 = reinterpret_cast<decltype(g_qjs.to_int32)>(dlsym(h, "JS_ToInt32"));
            if (g_qjs.new_runtime && g_qjs.new_context && g_qjs.eval &&
                g_qjs.to_cstring_len2 && g_qjs.free_value && g_qjs.set_property_str) {
                g_qjs.handle = h;
            }
        }
    }
    pthread_mutex_unlock(&g_qjs_mtx);
    return g_qjs.handle != nullptr;
}

struct PtcRunState {
    char workspace[1024];
    StrBuf logs;
    uint64_t deadline_us;
    int calls_made;
};

static thread_local PtcRunState* tls_ptc = nullptr;

static int ptc_interrupt_cb(JSContext*, void* opaque) {
    auto* st = static_cast<PtcRunState*>(opaque);
    return st && monotonic_us_now() > st->deadline_us ? 1 : 0;
}

static DshJsValue ptc_log_fn(JSContext* ctx, DshJsValue, int argc, DshJsValue* argv) {
    if (!tls_ptc) return DSH_JS_UNDEFINED;
    for (int i = 0; i < argc; ++i) {
        if (i > 0) sb_append(&tls_ptc->logs, " ");
        size_t slen = 0;
        const char* s = g_qjs.to_cstring_len2(ctx, &slen, argv[i], false);
        if (s) {
            sb_append_n(&tls_ptc->logs, s, slen);
            g_qjs.free_cstring(ctx, s);
        }
    }
    sb_append(&tls_ptc->logs, "\n");
    return DSH_JS_UNDEFINED;
}

static DshJsValue ptc_read_fn(JSContext* ctx, DshJsValue, int argc, DshJsValue* argv) {
    if (!tls_ptc || argc < 1) return DSH_JS_NULL;
    tls_ptc->calls_made++;
    size_t rlen = 0;
    const char* rel = g_qjs.to_cstring_len2(ctx, &rlen, argv[0], false);
    if (!rel) return DSH_JS_NULL;
    char full[PATH_MAX];
    bool ok = resolve_workspace_path(tls_ptc->workspace, rel, full, sizeof(full));
    g_qjs.free_cstring(ctx, rel);
    if (!ok) return DSH_JS_NULL;

    int32_t start_line = 0, end_line = 0;
    if (argc >= 2 && g_qjs.to_int32) g_qjs.to_int32(ctx, &start_line, argv[1]);
    if (argc >= 3 && g_qjs.to_int32) g_qjs.to_int32(ctx, &end_line, argv[2]);

    FILE* fp = fopen(full, "rb");
    if (!fp) return DSH_JS_NULL;
    StrBuf content;
    sb_init(&content, 8192);
    char chunk[8192];
    const size_t kMaxBytes = 256 * 1024;
    if (start_line <= 1 && end_line <= 0) {
        while (content.len < kMaxBytes) {
            size_t r = fread(chunk, 1, sizeof(chunk), fp);
            if (r == 0) break;
            size_t take = content.len + r > kMaxBytes ? kMaxBytes - content.len : r;
            sb_append_n(&content, chunk, take);
        }
    } else {
        int line = 0;
        while (fgets(chunk, sizeof(chunk), fp)) {
            line++;
            if (line >= start_line && (end_line <= 0 || line <= end_line)) {
                sb_append(&content, chunk);
                if (content.len >= kMaxBytes) break;
            }
            if (end_line > 0 && line >= end_line) break;
        }
    }
    fclose(fp);
    DshJsValue out = g_qjs.new_string_len(ctx, content.data ? content.data : "", content.len);
    sb_free(&content);
    return out;
}

static DshJsValue ptc_write_fn(JSContext* ctx, DshJsValue, int argc, DshJsValue* argv) {
    if (!tls_ptc || argc < 2) return DSH_JS_FALSE;
    tls_ptc->calls_made++;
    size_t rlen = 0, clen = 0;
    const char* rel = g_qjs.to_cstring_len2(ctx, &rlen, argv[0], false);
    const char* txt = g_qjs.to_cstring_len2(ctx, &clen, argv[1], false);
    if (!rel || !txt) {
        if (rel) g_qjs.free_cstring(ctx, rel);
        if (txt) g_qjs.free_cstring(ctx, txt);
        return DSH_JS_FALSE;
    }
    char full[PATH_MAX];
    bool ok = resolve_workspace_path(tls_ptc->workspace, rel, full, sizeof(full));
    g_qjs.free_cstring(ctx, rel);
    if (!ok) {
        g_qjs.free_cstring(ctx, txt);
        return DSH_JS_FALSE;
    }
    mkdir_p_parent(full);
    FILE* fp = fopen(full, "wb");
    bool wrote = false;
    if (fp) {
        wrote = (fwrite(txt, 1, clen, fp) == clen);
        fclose(fp);
    }
    g_qjs.free_cstring(ctx, txt);
    return wrote ? DSH_JS_TRUE : DSH_JS_FALSE;
}

static DshJsValue ptc_ls_raw_fn(JSContext* ctx, DshJsValue, int argc, DshJsValue* argv) {
    if (!tls_ptc) return g_qjs.new_string_len(ctx, "[]", 2);
    tls_ptc->calls_made++;
    const char* rel = ".";
    const char* owned = nullptr;
    if (argc >= 1 && argv[0].tag != DSH_JS_TAG_UNDEFINED && argv[0].tag != DSH_JS_TAG_NULL) {
        size_t l = 0;
        owned = g_qjs.to_cstring_len2(ctx, &l, argv[0], false);
        if (owned && *owned) rel = owned;
    }
    char full[PATH_MAX];
    bool ok = resolve_workspace_path(tls_ptc->workspace, rel, full, sizeof(full));
    if (owned) g_qjs.free_cstring(ctx, owned);
    if (!ok) return g_qjs.new_string_len(ctx, "[]", 2);

    DIR* dp = opendir(full);
    if (!dp) return g_qjs.new_string_len(ctx, "[]", 2);
    StrBuf arr;
    sb_init(&arr, 2048);
    sb_append(&arr, "[");
    struct dirent* ent;
    int count = 0;
    while ((ent = readdir(dp)) != nullptr && count < 400) {
        if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
        char item[PATH_MAX];
        snprintf(item, sizeof(item), "%s/%s", full, ent->d_name);
        struct stat st {};
        bool is_dir = (ent->d_type == DT_DIR);
        int64_t sz = 0;
        if (lstat(item, &st) == 0) {
            is_dir = S_ISDIR(st.st_mode);
            sz = static_cast<int64_t>(st.st_size);
        }
        if (count > 0) sb_append(&arr, ",");
        sb_append(&arr, "{\"name\":");
        sb_append_json_str(&arr, ent->d_name, strlen(ent->d_name));
        char meta[96];
        snprintf(meta, sizeof(meta), ",\"is_dir\":%s,\"size\":%lld}", is_dir ? "true" : "false", static_cast<long long>(sz));
        sb_append(&arr, meta);
        count++;
    }
    closedir(dp);
    sb_append(&arr, "]");
    DshJsValue out = g_qjs.new_string_len(ctx, arr.data ? arr.data : "[]", arr.len);
    sb_free(&arr);
    return out;
}

static DshJsValue ptc_grep_fn(JSContext* ctx, DshJsValue, int argc, DshJsValue* argv) {
    if (!tls_ptc || argc < 1) return g_qjs.new_string_len(ctx, "", 0);
    tls_ptc->calls_made++;
    size_t plen = 0;
    const char* pat = g_qjs.to_cstring_len2(ctx, &plen, argv[0], false);
    if (!pat) return g_qjs.new_string_len(ctx, "", 0);
    int32_t max_m = 60;
    if (argc >= 2 && g_qjs.to_int32) g_qjs.to_int32(ctx, &max_m, argv[1]);
    if (max_m <= 0) max_m = 60;
    char* buf = static_cast<char*>(malloc(65536));
    if (buf) {
        buf[0] = '\0';
        (void)dsh_sys_fast_grep(tls_ptc->workspace, pat, max_m, buf, 65536);
    }
    g_qjs.free_cstring(ctx, pat);
    size_t blen = buf ? strlen(buf) : 0;
    DshJsValue out = g_qjs.new_string_len(ctx, buf ? buf : "", blen);
    free(buf);
    return out;
}

static DshJsValue ptc_bash_raw_fn(JSContext* ctx, DshJsValue, int argc, DshJsValue* argv) {
    if (!tls_ptc || argc < 1) return g_qjs.new_string_len(ctx, "{\"exit_code\":-1}", 16);
    tls_ptc->calls_made++;
    size_t clen = 0;
    const char* cmd = g_qjs.to_cstring_len2(ctx, &clen, argv[0], false);
    if (!cmd) return g_qjs.new_string_len(ctx, "{\"exit_code\":-1}", 16);
    int32_t timeout_ms = 5000;
    if (argc >= 2 && g_qjs.to_int32) g_qjs.to_int32(ctx, &timeout_ms, argv[1]);
    if (timeout_ms <= 0) timeout_ms = 5000;
    char* buf = static_cast<char*>(malloc(131072));
    if (buf) {
        buf[0] = '\0';
        (void)dsh_sys_exec(tls_ptc->workspace, cmd, timeout_ms, buf, 131072);
    }
    g_qjs.free_cstring(ctx, cmd);
    size_t blen = buf ? strlen(buf) : 0;
    DshJsValue out = g_qjs.new_string_len(ctx, (buf && blen > 0) ? buf : "{\"exit_code\":-1,\"output\":\"\"}",
                                          (buf && blen > 0) ? blen : 28);
    free(buf);
    return out;
}

int32_t ptc_qjs_eval(const char* workspace, const char* code, char* out_json, int32_t out_cap) {
    StrBuf out;
    sb_init(&out, 4096);
    if (!code) code = "";
    if (!ensure_qjs_loaded()) {
        sb_append(&out, "{\"ok\":false,\"engine\":\"quickjs-unavailable\",\"error\":\"libqjs.so could not be loaded\"}");
        int n = copy_to_out(&out, out_json, out_cap);
        sb_free(&out);
        return n;
    }

    PtcRunState st {};
    snprintf(st.workspace, sizeof(st.workspace), "%s", workspace && *workspace ? workspace : ".");
    sb_init(&st.logs, 1024);
    uint64_t t0 = monotonic_us_now();
    st.deadline_us = t0 + 8000000ULL;
    st.calls_made = 0;

    PtcRunState* prev = tls_ptc;
    tls_ptc = &st;

    JSRuntime* rt = g_qjs.new_runtime();
    if (!rt) {
        tls_ptc = prev;
        sb_free(&st.logs);
        sb_append(&out, "{\"ok\":false,\"error\":\"JS_NewRuntime failed\"}");
        int n = copy_to_out(&out, out_json, out_cap);
        sb_free(&out);
        return n;
    }
    if (g_qjs.set_memory_limit) g_qjs.set_memory_limit(rt, 48 * 1024 * 1024);
    if (g_qjs.set_max_stack_size) g_qjs.set_max_stack_size(rt, 1024 * 1024);
    if (g_qjs.set_interrupt_handler) g_qjs.set_interrupt_handler(rt, ptc_interrupt_cb, &st);

    JSContext* ctx = g_qjs.new_context(rt);
    DshJsValue global = g_qjs.get_global_object(ctx);
    DshJsValue dsh_obj = g_qjs.new_object(ctx);
    g_qjs.set_property_str(ctx, dsh_obj, "read", g_qjs.new_cfunction2(ctx, ptc_read_fn, "read", 3, 0, 0));
    g_qjs.set_property_str(ctx, dsh_obj, "write", g_qjs.new_cfunction2(ctx, ptc_write_fn, "write", 2, 0, 0));
    g_qjs.set_property_str(ctx, dsh_obj, "__lsRaw", g_qjs.new_cfunction2(ctx, ptc_ls_raw_fn, "__lsRaw", 1, 0, 0));
    g_qjs.set_property_str(ctx, dsh_obj, "grep", g_qjs.new_cfunction2(ctx, ptc_grep_fn, "grep", 2, 0, 0));
    g_qjs.set_property_str(ctx, dsh_obj, "__bashRaw", g_qjs.new_cfunction2(ctx, ptc_bash_raw_fn, "__bashRaw", 2, 0, 0));
    g_qjs.set_property_str(ctx, global, "dsh", dsh_obj);

    DshJsValue cons = g_qjs.new_object(ctx);
    g_qjs.set_property_str(ctx, cons, "log", g_qjs.new_cfunction2(ctx, ptc_log_fn, "log", 1, 0, 0));
    g_qjs.set_property_str(ctx, global, "console", cons);
    g_qjs.free_value(ctx, global);

    const char* prelude =
        "dsh.ls = (p) => JSON.parse(dsh.__lsRaw(p));"
        "dsh.bash = (c, ms) => { const r = JSON.parse(dsh.__bashRaw(c, ms)); r.stdout = r.output || ''; return r; };"
        "dsh.readJson = (p) => JSON.parse(dsh.read(p) || 'null');";
    DshJsValue pv = g_qjs.eval(ctx, prelude, strlen(prelude), "<prelude>", 0);
    g_qjs.free_value(ctx, pv);

    DshJsValue res = g_qjs.eval(ctx, code, strlen(code), "<ptc>", 0);
    uint64_t elapsed_us = monotonic_us_now() - t0;

    bool ok = (res.tag != DSH_JS_TAG_EXCEPTION);
    sb_append(&out, ok ? "{\"ok\":true" : "{\"ok\":false");
    sb_append(&out, ",\"engine\":\"quickjs-ng-es2023\"");
    char stats[128];
    snprintf(stats, sizeof(stats), ",\"elapsed_us\":%llu,\"tool_calls\":%d",
             static_cast<unsigned long long>(elapsed_us), st.calls_made);
    sb_append(&out, stats);

    if (ok) {
        sb_append(&out, ",\"result\":");
        if (res.tag == DSH_JS_TAG_UNDEFINED || res.tag == DSH_JS_TAG_NULL) {
            sb_append(&out, "null");
        } else {
            DshJsValue jv = g_qjs.json_stringify ? g_qjs.json_stringify(ctx, res, DSH_JS_UNDEFINED, DSH_JS_UNDEFINED) : DSH_JS_UNDEFINED;
            if (jv.tag == DSH_JS_TAG_STRING || jv.tag == DSH_JS_TAG_STRING_ROPE) {
                size_t jlen = 0;
                const char* js = g_qjs.to_cstring_len2(ctx, &jlen, jv, false);
                if (js && jlen > 0) sb_append_n(&out, js, jlen);
                else sb_append(&out, "null");
                if (js) g_qjs.free_cstring(ctx, js);
            } else {
                size_t slen = 0;
                const char* sv = g_qjs.to_cstring_len2(ctx, &slen, res, false);
                sb_append_json_str(&out, sv ? sv : "", sv ? slen : 0);
                if (sv) g_qjs.free_cstring(ctx, sv);
            }
            g_qjs.free_value(ctx, jv);
        }
    } else {
        DshJsValue exc = g_qjs.get_exception ? g_qjs.get_exception(ctx) : DSH_JS_UNDEFINED;
        size_t elen = 0;
        const char* es = g_qjs.to_cstring_len2(ctx, &elen, exc, false);
        sb_append(&out, ",\"error\":");
        sb_append_json_str(&out, es ? es : "JS Exception", es ? elen : 12);
        if (es) g_qjs.free_cstring(ctx, es);
        g_qjs.free_value(ctx, exc);
    }

    sb_append(&out, ",\"logs\":");
    sb_append_json_str(&out, st.logs.data ? st.logs.data : "", st.logs.len);
    sb_append(&out, "}");

    g_qjs.free_value(ctx, res);
    g_qjs.free_context(ctx);
    g_qjs.free_runtime(rt);
    tls_ptc = prev;
    sb_free(&st.logs);

    int n = copy_to_out(&out, out_json, out_cap);
    sb_free(&out);
    return n;
}

/* ==================== Interactive forkpty() PTY Engine ==================== */

int32_t dsh_pty_start(
    const char* shell_path,
    const char* cwd,
    int32_t rows,
    int32_t cols,
    int32_t* out_pid
) {
    struct winsize ws {};
    ws.ws_row = rows > 0 ? static_cast<unsigned short>(rows) : 24;
    ws.ws_col = cols > 0 ? static_cast<unsigned short>(cols) : 80;

    int master_fd = -1;
    pid_t pid = forkpty(&master_fd, nullptr, nullptr, &ws);
    if (pid < 0) {
        if (out_pid) *out_pid = -1;
        return -1;
    }
    if (pid == 0) {
        setsid();
        if (cwd && *cwd) {
            if (chdir(cwd) != 0) { /* ignore */ }
        }
        setenv("TERM", "xterm-256color", 1);
        setenv("COLORTERM", "truecolor", 1);
        setenv("PS1", "\\[\\033[36m\\]dsh\\[\\033[0m\\]:\\W$ ", 1);
        const char* sh = (shell_path && *shell_path && access(shell_path, X_OK) == 0)
                             ? shell_path
                             : "/system/bin/sh";
        const char* is_bash = strstr(sh, "bash");
        char* const argv_bash[] = { const_cast<char*>(sh), const_cast<char*>("-i"), nullptr };
        char* const argv_sh[]   = { const_cast<char*>(sh), nullptr };
        execv(sh, is_bash ? argv_bash : argv_sh);
        execv("/system/bin/sh", argv_sh);
        _exit(127);
    }

    int fl = fcntl(master_fd, F_GETFL, 0);
    if (fl >= 0) fcntl(master_fd, F_SETFL, fl | O_NONBLOCK);
    int fdfl = fcntl(master_fd, F_GETFD, 0);
    if (fdfl >= 0) fcntl(master_fd, F_SETFD, fdfl | FD_CLOEXEC);
    if (out_pid) *out_pid = static_cast<int32_t>(pid);
    return static_cast<int32_t>(master_fd);
}

int32_t dsh_pty_read(int32_t fd, uint8_t* buf, int32_t max_len, int32_t timeout_ms) {
    if (fd < 0 || !buf || max_len <= 0) return -1;
    struct pollfd pfd { fd, POLLIN, 0 };
    int pr = poll(&pfd, 1, timeout_ms);
    if (pr == 0) return 0;
    if (pr < 0) return errno == EINTR ? 0 : -1;
    ssize_t n = read(fd, buf, static_cast<size_t>(max_len));
    if (n > 0) return static_cast<int32_t>(n);
    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) return 0;
    return -1; /* EOF / EIO when child exited */
}

int32_t dsh_pty_write(int32_t fd, const uint8_t* buf, int32_t len) {
    if (fd < 0 || !buf || len < 0) return -1;
    size_t off = 0;
    while (off < static_cast<size_t>(len)) {
        ssize_t w = write(fd, buf + off, static_cast<size_t>(len) - off);
        if (w < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                struct pollfd pfd { fd, POLLOUT, 0 };
                if (poll(&pfd, 1, 500) <= 0) return -1;
                continue;
            }
            return -1;
        }
        off += static_cast<size_t>(w);
    }
    return static_cast<int32_t>(off);
}

int32_t dsh_pty_resize(int32_t fd, int32_t rows, int32_t cols) {
    if (fd < 0) return -1;
    struct winsize ws {};
    ws.ws_row = rows > 0 ? static_cast<unsigned short>(rows) : 24;
    ws.ws_col = cols > 0 ? static_cast<unsigned short>(cols) : 80;
    return ioctl(fd, TIOCSWINSZ, &ws) == 0 ? 0 : -1;
}

void dsh_pty_close(int32_t pid, int32_t fd) {
    if (fd >= 0) close(fd);
    if (pid > 0) {
        kill(-pid, SIGHUP);
        kill(pid, SIGKILL);
        int st = 0;
        waitpid(pid, &st, WNOHANG);
    }
}

} /* extern "C" */
