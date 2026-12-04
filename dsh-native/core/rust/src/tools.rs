//! Full DSH 0.2.3-alpha.3 Tool Engine + Mobile Turbo Tools + CoW & WASM JIT Tools.

use crate::cow;
use crate::jit;
use crate::json::Json;
use crate::storage;
use crate::tls_bridge;
use std::collections::BTreeMap;
use std::ffi::{CStr, CString};
use std::fs;
use std::os::raw::c_char;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};

extern "C" {
    fn dsh_sys_exec(
        workdir: *const c_char,
        cmd: *const c_char,
        timeout_ms: i32,
        out_json: *mut c_char,
        out_cap: i32,
    ) -> i32;
    fn dsh_sys_fast_grep(
        root_dir: *const c_char,
        pattern: *const c_char,
        max_matches: i32,
        out_buf: *mut c_char,
        out_cap: i32,
    ) -> i32;
    fn dsh_sys_mobile_stats(out_json: *mut c_char, out_cap: i32) -> i32;
    fn ptc_qjs_eval(workspace: *const c_char, code: *const c_char, out_json: *mut c_char, out_cap: i32) -> i32;
}

pub fn eval_ptc_js(workspace: &str, code: &str) -> Json {
    let Ok(c_ws) = CString::new(workspace) else {
        return Json::parse(r#"{"ok":false,"error":"bad workspace"}"#).unwrap();
    };
    let Ok(c_code) = CString::new(code) else {
        return Json::parse(r#"{"ok":false,"error":"nul byte in js code"}"#).unwrap();
    };
    let mut out = vec![0 as c_char; 131072];
    unsafe { ptc_qjs_eval(c_ws.as_ptr(), c_code.as_ptr(), out.as_mut_ptr(), out.len() as i32); }
    let txt = unsafe { CStr::from_ptr(out.as_ptr()).to_string_lossy().into_owned() };
    Json::parse(&txt).unwrap_or_else(|_| {
        let mut o = Json::obj();
        o.set("ok", Json::Bool(false));
        o.set("error", Json::Str(txt));
        o
    })
}

pub type AndroidHostToolFn = extern "C" fn(
    tool: *const c_char,
    args_json: *const c_char,
    out_ptr: *mut *mut u8,
    out_len: *mut usize,
) -> i32;

static ANDROID_HOST_CB: OnceLock<Mutex<Option<AndroidHostToolFn>>> = OnceLock::new();

#[no_mangle]
pub extern "C" fn dsh_register_android_tool_fn(cb: AndroidHostToolFn) {
    let cell = ANDROID_HOST_CB.get_or_init(|| Mutex::new(None));
    if let Ok(mut g) = cell.lock() {
        *g = Some(cb);
    }
}

pub fn resolve_ws_path(workspace: &str, p: &str) -> PathBuf {
    let path = Path::new(p);
    if path.is_absolute() {
        path.to_path_buf()
    } else {
        Path::new(workspace).join(p)
    }
}

pub fn shell_exec(workdir: &str, cmd: &str, timeout_ms: i32) -> (i32, String) {
    let c_wd = CString::new(workdir).unwrap_or_else(|_| CString::new("/data/local/tmp").unwrap());
    let c_cmd = CString::new(cmd).unwrap_or_else(|_| CString::new("true").unwrap());
    let mut out = vec![0 as c_char; 65536];
    let rc = unsafe { dsh_sys_exec(c_wd.as_ptr(), c_cmd.as_ptr(), timeout_ms, out.as_mut_ptr(), out.len() as i32) };
    let raw = unsafe { CStr::from_ptr(out.as_ptr()).to_string_lossy().into_owned() };
    if let Ok(j) = Json::parse(&raw) {
        let code = j.get("exit_code").and_then(|v| v.as_i64()).unwrap_or(rc as i64) as i32;
        let text = j.get("output").and_then(|v| v.as_str()).unwrap_or("").to_string();
        return (code, text);
    }
    (rc, raw)
}

pub fn mobile_stats_json() -> Json {
    let mut out = vec![0 as c_char; 2048];
    unsafe { dsh_sys_mobile_stats(out.as_mut_ptr(), out.len() as i32); }
    let s = unsafe { CStr::from_ptr(out.as_ptr()).to_string_lossy().into_owned() };
    Json::parse(&s).unwrap_or_else(|_| Json::obj())
}

/// Canonical tool schema definitions exported to Anthropic Messages / OpenAI Chat Completions.
pub fn tool_schemas_json(protocol: &str) -> Vec<Json> {
    let defs: &[(&str, &str, &str)] = &[
        ("bash", "Execute a shell command in the persistent warm ARM64 shell pool (<0.6ms dispatch).",
            r#"{"type":"object","properties":{"command":{"type":"string"},"workdir":{"type":"string"},"description":{"type":"string"}},"required":["command"]}"#),
        ("read", "Read line-numbered UTF-8 file contents.",
            r#"{"type":"object","properties":{"file_path":{"type":"string"},"offset":{"type":"integer"},"limit":{"type":"integer"}},"required":["file_path"]}"#),
        ("write", "Write or replace a file atomically.",
            r#"{"type":"object","properties":{"file_path":{"type":"string"},"content":{"type":"string"}},"required":["file_path","content"]}"#),
        ("str_replace_editor", "Surgical file viewer & editor (`view`, `create`, `str_replace`, `insert`).",
            r#"{"type":"object","properties":{"command":{"type":"string","enum":["view","create","str_replace","insert"]},"path":{"type":"string"},"old_str":{"type":"string"},"new_str":{"type":"string"},"file_text":{"type":"string"},"insert_line":{"type":"integer"}},"required":["command","path"]}"#),
        ("grep", "Fast native C POSIX regex search across workspace.",
            r#"{"type":"object","properties":{"pattern":{"type":"string"},"path":{"type":"string"},"max_results":{"type":"integer"}},"required":["pattern"]}"#),
        ("project_recon", "Single-shot workspace directory tree + key file inventory.",
            r#"{"type":"object","properties":{"max_entries":{"type":"integer"}}}"#),
        ("batch_exec", "Execute up to 12 independent tool calls in 1 LLM turn to slash latency.",
            r#"{"type":"object","properties":{"calls":{"type":"array","items":{"type":"object","properties":{"tool":{"type":"string"},"args":{"type":"object"}},"required":["tool"]}}},"required":["calls"]}"#),
        ("web_fetch", "Fetch an HTTP/HTTPS URL (mutations auto-stage in CoW 2PC proxy when active).",
            r#"{"type":"object","properties":{"url":{"type":"string"},"method":{"type":"string"},"body":{"type":"string"},"stage_2pc":{"type":"boolean"}},"required":["url"]}"#),
        ("cow_speculate", "Fork up to 4 isolated CoW world clones, run candidate strategies in parallel, run verify_cmd, commit winner atomically, vaporize losers.",
            r#"{"type":"object","properties":{"branches":{"type":"array","items":{"type":"string"}},"verify_cmd":{"type":"string"},"timeout_ms":{"type":"integer"}},"required":["branches","verify_cmd"]}"#),
        ("cow_timetravel", "Rewind workspace & state to historical StepWorld N, optionally patch tool output or inject hint.",
            r#"{"type":"object","properties":{"step_index":{"type":"integer"},"patched_output":{"type":"string"},"hint":{"type":"string"}},"required":["step_index"]}"#),
        ("wasm_jit_run", "Execute a compiled zero-token WASM JIT routine by id, auto-deoptimizing if an assertion fails.",
            r#"{"type":"object","properties":{"routine_id":{"type":"string"},"params":{"type":"object"}},"required":["routine_id"]}"#),
        ("ptc_eval", "Programmatic Tool Calling: execute an ES2023 JavaScript script in the embedded QuickJS-NG engine with `dsh.read`, `dsh.write`, `dsh.ls`, `dsh.grep`, `dsh.bash`, and `dsh.readJson` to orchestrate multi-file/shell tasks in 1 LLM turn.",
            r#"{"type":"object","properties":{"code":{"type":"string"}},"required":["code"]}"#),
        ("git", "Run a native ARM64 git command inside the workspace (status, diff, log, branch, commit, clone, push).",
            r#"{"type":"object","properties":{"args":{"type":"string"}},"required":["args"]}"#),
        ("sessions_search", "Full-text BM25 search across all historical DSH sessions using embedded SQLite 3.54 FTS5.",
            r#"{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer"}},"required":["query"]}"#),
        ("todo", "Read or update task checklist items.",
            r#"{"type":"object","properties":{"action":{"type":"string","enum":["list","set"]},"items":{"type":"array"}},"required":["action"]}"#),
    ];

    defs.iter().map(|(name, desc, schema_str)| {
        let schema = Json::parse(schema_str).unwrap_or_else(|_| Json::obj());
        if protocol == "anthropic" {
            let mut t = Json::obj();
            t.set("name", Json::Str((*name).into()));
            t.set("description", Json::Str((*desc).into()));
            t.set("input_schema", schema);
            t
        } else {
            let mut fn_obj = Json::obj();
            fn_obj.set("name", Json::Str((*name).into()));
            fn_obj.set("description", Json::Str((*desc).into()));
            fn_obj.set("parameters", schema);
            let mut wrap = Json::obj();
            wrap.set("type", Json::Str("function".into()));
            wrap.set("function", fn_obj);
            wrap
        }
    }).collect()
}

/// Dispatch one tool call inside a CoW world snapshot + record JIT profiler trace.
pub fn dispatch_tool(workspace: &str, name: &str, args_json: &str, record_cow: bool) -> (i32, String) {
    let args = Json::parse(args_json).unwrap_or_else(|_| Json::obj());
    let (rc, out) = execute_tool_inner(workspace, name, &args);

    let (auto_cow, auto_jit) = storage::store()
        .lock()
        .map(|g| (record_cow && g.config.sandbox_2pc_proxy || record_cow, g.config.auto_jit))
        .unwrap_or((record_cow, true));

    if auto_cow && !matches!(name, "cow_timetravel" | "read" | "grep" | "project_recon" | "todo" | "sessions_search") {
        let dbp = storage::db_path_str();
        let _ = cow::begin_world_step(workspace, dbp.as_deref(), &format!("tool:{}", name), name, &out);
    }
    if auto_jit {
        let _ = jit::profile_tool_call(name, args_json, rc, &out);
    }
    (rc, out)
}

fn execute_tool_inner(workspace: &str, name: &str, args: &Json) -> (i32, String) {
    match name {
        "bash" | "shell" => {
            let cmd = args.get("command").and_then(|v| v.as_str()).unwrap_or("");
            if cmd.trim().is_empty() { return (1, "Error: command required".into()); }
            let wd = args.get("workdir").and_then(|v| v.as_str()).unwrap_or(workspace);
            shell_exec(wd, cmd, 30_000)
        }
        "read" => {
            let fp = args.get("file_path").or_else(|| args.get("path")).and_then(|v| v.as_str()).unwrap_or("");
            if fp.is_empty() { return (1, "Error: file_path required".into()); }
            let target = resolve_ws_path(workspace, fp);
            let Ok(text) = fs::read_to_string(&target) else {
                return (1, format!("Error: cannot read {}", target.display()));
            };
            let offset = args.get("offset").and_then(|v| v.as_i64()).unwrap_or(1).max(1) as usize;
            let limit = args.get("limit").and_then(|v| v.as_i64()).unwrap_or(200).clamp(1, 2000) as usize;
            let mut out = format!("=== {} ===\n", target.display());
            for (idx, line) in text.lines().enumerate().skip(offset - 1).take(limit) {
                out.push_str(&format!("{}: {}\n", idx + 1, line));
            }
            (0, out)
        }
        "write" => {
            let fp = args.get("file_path").or_else(|| args.get("path")).and_then(|v| v.as_str()).unwrap_or("");
            let content = args.get("content").and_then(|v| v.as_str()).unwrap_or("");
            if fp.is_empty() { return (1, "Error: file_path required".into()); }
            let target = resolve_ws_path(workspace, fp);
            if let Some(p) = target.parent() { let _ = fs::create_dir_all(p); }
            match fs::write(&target, content) {
                Ok(_) => (0, format!("Wrote {} bytes to {}", content.len(), target.display())),
                Err(e) => (1, format!("Write failed: {}", e)),
            }
        }
        "str_replace_editor" => handle_str_replace(workspace, args),
        "grep" | "fast_search" => {
            let pat = args.get("pattern").and_then(|v| v.as_str()).unwrap_or("");
            let dir = args.get("path").and_then(|v| v.as_str()).map(|p| resolve_ws_path(workspace, p))
                .unwrap_or_else(|| PathBuf::from(workspace));
            let max_res = args.get("max_results").and_then(|v| v.as_i64()).unwrap_or(80) as i32;
            let Ok(c_dir) = CString::new(dir.to_string_lossy().as_bytes()) else { return (1, "bad path".into()); };
            let Ok(c_pat) = CString::new(pat) else { return (1, "bad pattern".into()); };
            let mut buf = vec![0 as c_char; 32768];
            let hits = unsafe { dsh_sys_fast_grep(c_dir.as_ptr(), c_pat.as_ptr(), max_res, buf.as_mut_ptr(), buf.len() as i32) };
            let txt = unsafe { CStr::from_ptr(buf.as_ptr()).to_string_lossy().into_owned() };
            if hits < 0 { (1, format!("Regex error code {}", hits)) }
            else if hits == 0 { (0, "No matches.".into()) }
            else { (0, format!("Found {} matches:\n{}", hits, txt)) }
        }
        "project_recon" => {
            let max_entries = args.get("max_entries").and_then(|v| v.as_i64()).unwrap_or(120) as usize;
            let mut lines = Vec::new();
            walk_tree(Path::new(workspace), "", 0, 4, max_entries, &mut lines);
            (0, format!("Workspace: {}\nFiles ({}):\n{}", workspace, lines.len(), lines.join("\n")))
        }
        "batch_exec" => {
            let Some(calls) = args.get("calls").and_then(|v| v.as_arr()) else {
                return (1, "Error: calls array required".into());
            };
            let mut combined = Vec::new();
            let mut worst_rc = 0;
            for (i, c) in calls.iter().take(12).enumerate() {
                let tname = c.get("tool").and_then(|v| v.as_str()).unwrap_or("");
                let targs = c.get("args").cloned().unwrap_or_else(Json::obj);
                let (r, o) = execute_tool_inner(workspace, tname, &targs);
                if r != 0 { worst_rc = r; }
                combined.push(format!("--- [{} {} rc={}] ---\n{}", i, tname, r, o));
            }
            (worst_rc, combined.join("\n"))
        }
        "web_fetch" => {
            let url = args.get("url").and_then(|v| v.as_str()).unwrap_or("");
            let method = args.get("method").and_then(|v| v.as_str()).unwrap_or("GET");
            let body = args.get("body").and_then(|v| v.as_str()).unwrap_or("");
            let stage_flag = args.get("stage_2pc").and_then(|v| v.as_bool()).unwrap_or_else(|| {
                cow::state().lock().map(|g| g.staging_proxy_enabled).unwrap_or(false)
            });
            match tls_bridge::http_request(method, url, &BTreeMap::new(), body.as_bytes(), stage_flag, None) {
                Ok(r) => {
                    let s = String::from_utf8_lossy(&r.body);
                    (0, format!("HTTP {}{}\n{}", r.status, if r.staged_2pc { " [STAGED 2PC OUTBOX]" } else { "" }, s.chars().take(12000).collect::<String>()))
                }
                Err(e) => (1, format!("HTTP error: {}", e)),
            }
        }
        "cow_speculate" => {
            let cmds: Vec<String> = args.get("branches").and_then(|v| v.as_arr())
                .map(|a| a.iter().filter_map(|x| x.as_str().map(str::to_string)).collect())
                .unwrap_or_default();
            let verify = args.get("verify_cmd").and_then(|v| v.as_str()).unwrap_or("true");
            let tmo = args.get("timeout_ms").and_then(|v| v.as_i64()).unwrap_or(15000) as i32;
            match cow::speculate_branches(workspace, &cmds, verify, tmo) {
                Ok(json_str) => (0, json_str),
                Err(e) => (1, format!("Speculation error: {}", e)),
            }
        }
        "cow_timetravel" => {
            let idx = args.get("step_index").and_then(|v| v.as_i64()).unwrap_or(0).max(0) as usize;
            let patch = args.get("patched_output").and_then(|v| v.as_str()).map(str::to_string);
            let hint = args.get("hint").and_then(|v| v.as_str()).map(str::to_string);
            match cow::time_travel_to(workspace, idx, patch, hint) {
                Ok(j) => (0, j.to_json()),
                Err(e) => (1, format!("Time-travel error: {}", e)),
            }
        }
        "wasm_jit_run" => {
            let rid = args.get("routine_id").and_then(|v| v.as_str()).unwrap_or("");
            let mut params = BTreeMap::new();
            if let Some(Json::Obj(m)) = args.get("params") {
                for (k, v) in m {
                    if let Some(sv) = v.as_str() { params.insert(k.clone(), sv.to_string()); }
                }
            }
            match jit::execute_wasm_routine(rid, workspace, params, |ws, t, a| {
                let aj = Json::parse(a).unwrap_or_else(|_| Json::obj());
                execute_tool_inner(ws, t, &aj)
            }) {
                Ok(j) => {
                    let ok = j.get("ok").and_then(|v| v.as_bool()).unwrap_or(false);
                    (if ok { 0 } else { 1 }, j.to_json())
                }
                Err(e) => (1, e),
            }
        }
        "ptc_eval" => {
            let code = args.get("code").and_then(|v| v.as_str()).unwrap_or("");
            if code.trim().is_empty() {
                return (1, "Error: code required".into());
            }
            let res = eval_ptc_js(workspace, code);
            let ok = res.get("ok").and_then(|v| v.as_bool()).unwrap_or(false);
            (if ok { 0 } else { 1 }, res.to_json())
        }
        "git" => {
            let git_args = args.get("args").and_then(|v| v.as_str()).unwrap_or("status -sb");
            let cmd = format!("git {}", git_args);
            shell_exec(workspace, &cmd, 30_000)
        }
        "sessions_search" => {
            let q = args.get("query").and_then(|v| v.as_str()).unwrap_or("");
            let lim = args.get("limit").and_then(|v| v.as_i64()).unwrap_or(20) as i32;
            (0, storage::search_sessions_fts(q, lim).to_json())
        }
        "todo" => {
            let act = args.get("action").and_then(|v| v.as_str()).unwrap_or("list");
            if let Ok(mut g) = storage::store().lock() {
                if act == "set" {
                    if let Some(items) = args.get("items").and_then(|v| v.as_arr()) {
                        g.todos = items.iter().enumerate().map(|(i, x)| storage::TodoItem {
                            id: x.get("id").and_then(|v| v.as_str()).unwrap_or(&format!("t{}", i + 1)).to_string(),
                            content: x.get("content").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                            status: x.get("status").and_then(|v| v.as_str()).unwrap_or("pending").to_string(),
                        }).collect();
                    }
                }
                let arr: Vec<Json> = g.todos.iter().map(|t| {
                    let mut o = Json::obj();
                    o.set("id", Json::Str(t.id.clone()));
                    o.set("content", Json::Str(t.content.clone()));
                    o.set("status", Json::Str(t.status.clone()));
                    o
                }).collect();
                return (0, Json::Arr(arr).to_json());
            }
            (1, "lock failed".into())
        }
        other => {
            // Forward Android-specific capabilities (`ui_automate`, `elevated_shell`, `app_manager`, `saf_files`) to Kotlin host when present
            if let Some(cell) = ANDROID_HOST_CB.get() {
                if let Ok(guard) = cell.lock() {
                    if let Some(cb) = *guard {
                        let c_t = CString::new(other).unwrap_or_default();
                        let c_a = CString::new(args.to_json()).unwrap_or_default();
                        let mut ptr: *mut u8 = std::ptr::null_mut();
                        let mut len: usize = 0;
                        let rc = cb(c_t.as_ptr(), c_a.as_ptr(), &mut ptr, &mut len);
                        let res = if !ptr.is_null() && len > 0 {
                            let s = String::from_utf8_lossy(unsafe { std::slice::from_raw_parts(ptr, len) }).into_owned();
                            tls_bridge::dsh_free_rust_buf(ptr, len);
                            s
                        } else {
                            String::new()
                        };
                        return (rc, res);
                    }
                }
            }
            (1, format!("Unknown tool: {}", other))
        }
    }
}

fn handle_str_replace(workspace: &str, args: &Json) -> (i32, String) {
    let sub = args.get("command").and_then(|v| v.as_str()).unwrap_or("view");
    let path_str = args.get("path").and_then(|v| v.as_str()).unwrap_or("");
    if path_str.is_empty() { return (1, "Error: path required".into()); }
    let target = resolve_ws_path(workspace, path_str);

    match sub {
        "view" => {
            if target.is_dir() {
                let mut list = Vec::new();
                walk_tree(&target, "", 0, 2, 100, &mut list);
                return (0, list.join("\n"));
            }
            match fs::read_to_string(&target) {
                Ok(t) => {
                    let numbered: Vec<String> = t.lines().take(250).enumerate().map(|(i, l)| format!("{}: {}", i + 1, l)).collect();
                    (0, numbered.join("\n"))
                }
                Err(e) => (1, format!("View failed: {}", e)),
            }
        }
        "create" => {
            let txt = args.get("file_text").and_then(|v| v.as_str()).unwrap_or("");
            if let Some(p) = target.parent() { let _ = fs::create_dir_all(p); }
            match fs::write(&target, txt) {
                Ok(_) => (0, format!("Created {} ({} bytes)", target.display(), txt.len())),
                Err(e) => (1, format!("Create failed: {}", e)),
            }
        }
        "str_replace" => {
            let old = args.get("old_str").and_then(|v| v.as_str()).unwrap_or("");
            let new = args.get("new_str").and_then(|v| v.as_str()).unwrap_or("");
            let Ok(txt) = fs::read_to_string(&target) else { return (1, "Error: file not found".into()); };
            let count = txt.matches(old).count();
            if count != 1 {
                return (1, format!("Error: old_str matched {} times (expected 1)", count));
            }
            let updated = txt.replacen(old, new, 1);
            match fs::write(&target, updated) {
                Ok(_) => (0, format!("Replaced 1 occurrence in {}", target.display())),
                Err(e) => (1, format!("Replace write failed: {}", e)),
            }
        }
        "insert" => {
            let line_no = args.get("insert_line").and_then(|v| v.as_i64()).unwrap_or(0).max(0) as usize;
            let new = args.get("new_str").and_then(|v| v.as_str()).unwrap_or("");
            let Ok(txt) = fs::read_to_string(&target) else { return (1, "Error: file not found".into()); };
            let mut lines: Vec<&str> = txt.lines().collect();
            let pos = line_no.min(lines.len());
            lines.insert(pos, new);
            match fs::write(&target, lines.join("\n") + "\n") {
                Ok(_) => (0, format!("Inserted at line {} in {}", pos, target.display())),
                Err(e) => (1, format!("Insert failed: {}", e)),
            }
        }
        other => (1, format!("Unknown str_replace_editor command: {}", other)),
    }
}

fn walk_tree(root: &Path, rel: &str, depth: usize, max_depth: usize, max_entries: usize, out: &mut Vec<String>) {
    if depth > max_depth || out.len() >= max_entries { return; }
    let Ok(rd) = fs::read_dir(root) else { return; };
    let mut entries: Vec<_> = rd.flatten().collect();
    entries.sort_by_key(|e| e.file_name());
    for ent in entries {
        if out.len() >= max_entries { break; }
        let name = ent.file_name().to_string_lossy().into_owned();
        if matches!(name.as_str(), ".git" | ".dsh_worlds" | ".dsh_checkpoints" | "node_modules" | "build") {
            continue;
        }
        let child_rel = if rel.is_empty() { name } else { format!("{}/{}", rel, name) };
        let path = ent.path();
        if path.is_dir() {
            out.push(format!("{}/", child_rel));
            walk_tree(&path, &child_rel, depth + 1, max_depth, max_entries, out);
        } else {
            let sz = ent.metadata().map(|m| m.len()).unwrap_or(0);
            out.push(format!("{} ({}B)", child_rel, sz));
        }
    }
}

pub fn list_dir_json(workspace: &str, rel_dir: &str) -> Json {
    let target = resolve_ws_path(workspace, rel_dir);
    let mut entries = Vec::new();
    if let Ok(rd) = fs::read_dir(&target) {
        let mut items: Vec<_> = rd.flatten().collect();
        items.sort_by(|a, b| {
            let ad = a.path().is_dir();
            let bd = b.path().is_dir();
            bd.cmp(&ad).then_with(|| a.file_name().cmp(&b.file_name()))
        });
        for ent in items.into_iter().take(400) {
            let name = ent.file_name().to_string_lossy().into_owned();
            if matches!(name.as_str(), ".dsh_worlds" | ".dsh_checkpoints") {
                continue;
            }
            let p = ent.path();
            let is_dir = p.is_dir();
            let size = ent.metadata().map(|m| m.len()).unwrap_or(0);
            let clean_rel = if rel_dir.is_empty() || rel_dir == "." {
                name.clone()
            } else {
                format!("{}/{}", rel_dir.trim_end_matches('/'), name)
            };
            let mut o = Json::obj();
            o.set("name", Json::Str(name));
            o.set("path", Json::Str(clean_rel));
            o.set("is_dir", Json::Bool(is_dir));
            o.set("size", Json::Num(size as f64));
            entries.push(o);
        }
    }
    let mut root = Json::obj();
    root.set("ok", Json::Bool(true));
    root.set("workspace", Json::Str(workspace.into()));
    root.set("rel", Json::Str(rel_dir.into()));
    root.set("entries", Json::Arr(entries));
    root
}
