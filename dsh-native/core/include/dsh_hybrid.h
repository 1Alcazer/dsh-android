#ifndef DSH_HYBRID_H
#define DSH_HYBRID_H

#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ==================== 1. Zig SIMD, Hashing, Deflate & WASM JIT ABI ==================== */

typedef int32_t (*dsh_wasm_step_cb)(
    void* user_ctx,
    const uint8_t* tool_ptr, uint32_t tool_len,
    const uint8_t* arg_ptr, uint32_t arg_len
);

typedef int32_t (*dsh_wasm_assert_cb)(
    void* user_ctx,
    int32_t step_idx,
    int32_t assert_mode,
    const uint8_t* pat_ptr, uint32_t pat_len
);

typedef int32_t (*dsh_wasm_bind_cb)(
    void* user_ctx,
    const uint8_t* var_ptr, uint32_t var_len,
    int32_t mode
);

int64_t zig_simd_find_char(const uint8_t* ptr, size_t len, uint8_t needle);
int64_t zig_simd_find_crlfcrlf(const uint8_t* ptr, size_t len);
size_t zig_simd_count_lines(const uint8_t* ptr, size_t len);
uint64_t zig_fnv1a64(const uint8_t* ptr, size_t len);
void zig_sha256(const uint8_t* ptr, size_t len, uint8_t* out32);

/* Compile TSV trace IR ("tool\targs\tassert_mode\tassert_pat\tbind_var\n") -> genuine .wasm binary */
int32_t zig_wasm_compile(
    const uint8_t* ir_ptr, size_t ir_len,
    uint8_t* out_wasm, size_t out_cap
);

/* Execute a .wasm module in the native deterministic VM.
   Returns 0 on success, >=1000 (1000 + step_idx) on DeoptTrap, <0 on invalid binary/fuel. */
int32_t zig_wasm_exec(
    const uint8_t* wasm_ptr, size_t wasm_len,
    void* user_ctx,
    dsh_wasm_step_cb step_cb,
    dsh_wasm_assert_cb assert_cb,
    dsh_wasm_bind_cb bind_cb,
    uint32_t* out_insns_executed,
    uint32_t* out_fail_pc
);

/* ==================== 2. C++ Copy-on-Write VFS & Shell/PTY ABI ==================== */

/* Snapshot entire workspace into CAS hardlink/FICLONE world (returns json summary in out_json) */
int32_t cow_world_begin(
    const char* workspace,
    const char* world_id,
    int32_t parent_step,
    const char* db_path,
    char* out_json,
    int32_t out_cap
);

/* Restore workspace atomically back to step snapshot `world_id` (Time Travel) */
int32_t cow_world_restore(
    const char* workspace,
    const char* world_id,
    const char* db_path,
    char* out_json,
    int32_t out_cap
);

/* Compute real byte/file diff between `world_id` and current workspace (or parent snapshot) */
int32_t cow_world_diff(
    const char* workspace,
    const char* world_id,
    char* out_json,
    int32_t out_cap
);

/* Speculative 4-Way Parallel Branching:
   Runs up to 4 shell strategies concurrently inside 4 isolated CoW world clones,
   runs `verify_cmd` inside each clone, commits ONLY winning branch to `workspace`,
   and vaporizes losing clones with zero residue. Returns winning branch JSON + index. */
int32_t cow_speculate_parallel(
    const char* workspace,
    const char* const* branch_cmds,
    int32_t branch_count,
    const char* verify_cmd,
    int32_t timeout_ms,
    char* out_json,
    int32_t out_cap
);

/* Prune old CoW world snapshots */
int32_t cow_world_prune(const char* workspace, int32_t keep_latest);

/* Warm shell pool, PTY & system stats */
int32_t dsh_sys_init(const char* shell_path, int32_t pool_size);
int32_t dsh_sys_exec(const char* workdir, const char* cmd, int32_t timeout_ms, char* out_json, int32_t out_cap);
int32_t dsh_sys_fast_grep(const char* root_dir, const char* pattern, int32_t max_matches, char* out_buf, int32_t out_cap);
int32_t dsh_sys_mobile_stats(char* out_json, int32_t out_cap);

/* Native library dir registration (Android nativeLibraryDir for dlopen & PATH) */
void dsh_set_native_lib_dir(const char* dir);

/* Interactive forkpty() native PTY terminal helpers */
int32_t dsh_pty_start(const char* shell_path, const char* cwd, int32_t rows, int32_t cols, int32_t* out_pid);
int32_t dsh_pty_read(int32_t fd, uint8_t* buf, int32_t max_len, int32_t timeout_ms);
int32_t dsh_pty_write(int32_t fd, const uint8_t* buf, int32_t len);
int32_t dsh_pty_resize(int32_t fd, int32_t rows, int32_t cols);
void dsh_pty_close(int32_t pid, int32_t fd);

/* ==================== 2b. Embedded QuickJS-NG PTC & SQLite 3.54 FTS5 ==================== */

int32_t ptc_qjs_eval(const char* workspace, const char* code, char* out_json, int32_t out_cap);
int32_t sqlite_fts_init(const char* db_path);
int32_t sqlite_fts_index(const char* db_path, const char* session_id, const char* msg_id, const char* role, const char* content);
int32_t sqlite_fts_search(const char* db_path, const char* query, int32_t limit, char* out_json, int32_t out_cap);

/* ==================== 3. Rust Server & Harness Entrypoints ==================== */

int32_t dsh_server_start(const char* host, uint16_t port, const char* workspace, const char* data_dir, const char* token);
int32_t dsh_server_port(void);
void dsh_server_stop(void);
void dsh_set_java_tls_callback(void);

#ifdef __cplusplus
}
#endif

#endif
