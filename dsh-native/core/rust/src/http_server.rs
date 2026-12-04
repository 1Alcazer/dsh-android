//! Zero-Bloat Multi-Threaded Native HTTP/1.1 + SSE + RFC6455 WebSocket Server (`127.0.0.1`).

use crate::cow;
use crate::jit::{self, TraceStep};
use crate::json::Json;
use crate::llm;
use crate::storage;
use crate::tls_bridge;
use crate::tools;
use crate::uploads;
use crate::web_ui;
use std::collections::BTreeMap;
use std::ffi::CString;
use std::fs;
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::os::raw::c_char;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU16, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::Duration;

extern "C" {
    fn dsh_sys_init(shell_path: *const c_char, pool_size: i32) -> i32;
    fn dsh_pty_start(shell_path: *const c_char, cwd: *const c_char, rows: i32, cols: i32, out_pid: *mut i32) -> i32;
    fn dsh_pty_read(fd: i32, buf: *mut u8, max_len: i32, timeout_ms: i32) -> i32;
    fn dsh_pty_write(fd: i32, buf: *const u8, len: i32) -> i32;
    fn dsh_pty_resize(fd: i32, rows: i32, cols: i32) -> i32;
    fn dsh_pty_close(pid: i32, fd: i32);
}

static BOUND_PORT: AtomicU16 = AtomicU16::new(0);
static RUNNING: AtomicBool = AtomicBool::new(false);
static SSE_SUBS: OnceLock<Mutex<Vec<Sender<(String, String)>>>> = OnceLock::new();
static SINK_INIT: OnceLock<()> = OnceLock::new();

fn sse_subs() -> &'static Mutex<Vec<Sender<(String, String)>>> {
    SSE_SUBS.get_or_init(|| Mutex::new(Vec::new()))
}

fn ensure_event_sink() {
    SINK_INIT.get_or_init(|| {
        llm::add_event_sink(Box::new(|kind, payload| {
            if let Ok(mut subs) = sse_subs().lock() {
                subs.retain(|tx| tx.send((kind.to_string(), payload.to_string())).is_ok());
            }
        }));
    });
}

pub fn current_port() -> u16 {
    BOUND_PORT.load(Ordering::SeqCst)
}

pub fn stop_server() {
    RUNNING.store(false, Ordering::SeqCst);
}

pub fn start_server_background(host: &str, port: u16, workspace: &str, data_dir: &str) -> Result<u16, String> {
    if RUNNING.load(Ordering::SeqCst) && BOUND_PORT.load(Ordering::SeqCst) != 0 {
        return Ok(BOUND_PORT.load(Ordering::SeqCst));
    }
    storage::init_store(workspace, data_dir);
    ensure_event_sink();
    let best_shell = detect_best_shell();
    if let Ok(cs) = CString::new(best_shell.as_str()) {
        unsafe { dsh_sys_init(cs.as_ptr(), 2); }
    } else {
        unsafe { dsh_sys_init(std::ptr::null(), 2); }
    }

    let bind_addr = format!("{}:{}", if host.is_empty() { "127.0.0.1" } else { host }, port);
    let listener = TcpListener::bind(&bind_addr).map_err(|e| format!("bind {} failed: {}", bind_addr, e))?;
    let actual_port = listener.local_addr().map(|a| a.port()).unwrap_or(port);
    BOUND_PORT.store(actual_port, Ordering::SeqCst);
    RUNNING.store(true, Ordering::SeqCst);

    thread::Builder::new().name("dsh-http-accept".into()).spawn(move || {
        for conn in listener.incoming() {
            if !RUNNING.load(Ordering::SeqCst) { break; }
            if let Ok(stream) = conn {
                let _ = thread::Builder::new().name("dsh-req".into()).spawn(move || {
                    handle_client(stream);
                });
            }
        }
    }).map_err(|e| format!("spawn failed: {}", e))?;

    Ok(actual_port)
}

fn handle_client(mut stream: TcpStream) {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let _ = stream.set_nodelay(true);

    let mut raw = Vec::with_capacity(4096);
    let mut tmp = [0u8; 4096];
    let hdr_end = loop {
        match stream.read(&mut tmp) {
            Ok(0) => return,
            Ok(n) => {
                raw.extend_from_slice(&tmp[..n]);
                if let Some(p) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                    break p;
                }
                if raw.len() > 64 * 1024 { return; }
            }
            Err(_) => return,
        }
    };

    let hdr_str = String::from_utf8_lossy(&raw[..hdr_end]).into_owned();
    let mut lines = hdr_str.lines();
    let req_line = lines.next().unwrap_or("");
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("GET").to_uppercase();
    let full_target = parts.next().unwrap_or("/");

    let mut headers = BTreeMap::new();
    let mut content_len: usize = 0;
    for l in lines {
        if let Some((k, v)) = l.split_once(':') {
            let kl = k.trim().to_lowercase();
            let vl = v.trim().to_string();
            if kl == "content-length" { content_len = vl.parse().unwrap_or(0); }
            headers.insert(kl, vl);
        }
    }

    let (path, query) = match full_target.split_once('?') {
        Some((p, q)) => (p, q),
        None => (full_target, ""),
    };

    // Handle SSE live stream
    if method == "GET" && path == "/api/events" {
        serve_sse(stream);
        return;
    }

    // Handle RFC6455 WebSocket (/ws/pty, /api/remote.mux, /ws)
    if headers.get("upgrade").map(|v| v.to_lowercase()) == Some("websocket".into()) {
        if let Some(key) = headers.get("sec-websocket-key") {
            if path == "/ws/pty" {
                let qp = parse_query(query);
                let cols = qp.get("cols").and_then(|v| v.parse().ok()).unwrap_or(80);
                let rows = qp.get("rows").and_then(|v| v.parse().ok()).unwrap_or(24);
                serve_pty_ws(stream, key, rows, cols);
                return;
            } else if path == "/api/remote.mux" || path == "/ws" {
                serve_websocket(stream, key);
                return;
            }
        }
    }

    // Read full request body (bounded at 52 MiB)
    let mut body = raw[hdr_end + 4..].to_vec();
    if content_len > 52 * 1024 * 1024 {
        send_resp(&mut stream, 413, "text/plain", b"Payload too large");
        return;
    }
    while body.len() < content_len {
        let mut chunk = vec![0u8; (content_len - body.len()).min(65536)];
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => body.extend_from_slice(&chunk[..n]),
            Err(_) => break,
        }
    }
    if body.len() > content_len && content_len > 0 {
        body.truncate(content_len);
    }

    route_http(&mut stream, &method, path, query, &headers, &body);
}

fn route_http(
    stream: &mut TcpStream,
    method: &str,
    path: &str,
    query: &str,
    headers: &BTreeMap<String, String>,
    body: &[u8],
) {
    let qparams = parse_query(query);
    let workspace = storage::store().lock().map(|g| g.workspace_dir.to_string_lossy().into_owned())
        .unwrap_or_else(|_| "/tmp".into());

    if method == "OPTIONS" {
        send_resp(stream, 204, "text/plain", b"");
        return;
    }

    // 1. UI Index & Official Static Assets (Fonts / SVG / Icons)
    if method == "GET" && (path == "/" || path == "/index.html") {
        send_resp(stream, 200, "text/html; charset=utf-8", web_ui::INDEX_HTML.as_bytes());
        return;
    }
    if method == "GET" && (path.starts_with("/assets/") || matches!(path, "/favicon.svg" | "/favicon-dark.svg" | "/icon-192.png" | "/icon-512.png" | "/apple-touch-icon.png")) {
        if let Some((ctype, bytes)) = read_static_web_asset(path) {
            send_resp(stream, 200, ctype, &bytes);
            return;
        }
    }

    // 2. Native Multimodal File Upload (`application/octet-stream`, `multipart/form-data`, `application/json`)
    if method == "POST" && path == "/api/upload" {
        let sid = qparams.get("sessionId").cloned().unwrap_or_else(|| "default".into());
        let ctype = headers.get("content-type").map(String::as_str).unwrap_or("application/octet-stream");
        let res = if ctype.starts_with("multipart/form-data") {
            match uploads::parse_multipart_file(body, ctype) {
                Some((fname, bytes)) => uploads::save_attachment(&sid, &fname, None, &bytes),
                None => Err("Invalid multipart payload".into()),
            }
        } else if ctype.contains("application/json") {
            let txt = String::from_utf8_lossy(body);
            match Json::parse(&txt) {
                Ok(j) => {
                    let fname = j.get("name").and_then(|v| v.as_str()).unwrap_or("upload.bin");
                    let mime = j.get("media_type").and_then(|v| v.as_str());
                    let b64 = j.get("data_base64").and_then(|v| v.as_str()).unwrap_or("");
                    uploads::decode_base64(b64).and_then(|bytes| uploads::save_attachment(&sid, fname, mime, &bytes))
                }
                Err(e) => Err(e),
            }
        } else {
            let fname = qparams.get("name").map(String::as_str).unwrap_or("upload.bin");
            let mime = qparams.get("mediaType").map(String::as_str);
            uploads::save_attachment(&sid, fname, mime, body)
        };
        let mut resp = Json::obj();
        match res {
            Ok(att) => {
                resp.set("ok", Json::Bool(true));
                resp.set("value", uploads::attachment_to_json(&att));
            }
            Err(e) => {
                resp.set("ok", Json::Bool(false));
                resp.set("error", Json::Str(e));
            }
        }
        send_json(stream, 200, &resp);
        return;
    }

    if method == "GET" && path.starts_with("/api/attachments/") {
        let id = path.trim_start_matches("/api/attachments/");
        let found = uploads::store().lock().ok().and_then(|g| g.items.get(id).cloned());
        if let Some(att) = found {
            if let Ok(bytes) = std::fs::read(&att.stored_path) {
                send_resp(stream, 200, &att.media_type, &bytes);
                return;
            }
        }
        send_resp(stream, 404, "text/plain", b"Attachment not found");
        return;
    }

    // 3. Chat & Agent Execution
    if method == "POST" && path == "/api/chat" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let prompt = j.get("prompt").and_then(|v| v.as_str()).unwrap_or("").to_string();
        let sid = j.get("session_id").and_then(|v| v.as_str()).map(str::to_string)
            .unwrap_or_else(|| storage::store().lock().map(|g| g.active_session_id.clone()).unwrap_or_else(|_| "default".into()));
        let atts: Vec<String> = j.get("attachments").and_then(|v| v.as_arr())
            .map(|a| a.iter().filter_map(|x| x.as_str().map(str::to_string)).collect())
            .unwrap_or_default();

        let _ = thread::Builder::new().name("dsh-agent".into()).spawn(move || {
            llm::run_user_prompt(&sid, &prompt, atts);
        });
        let mut ok = Json::obj();
        ok.set("ok", Json::Bool(true));
        send_json(stream, 200, &ok);
        return;
    }

    if method == "POST" && path == "/api/cancel" {
        llm::cancel_current_turn();
        let mut ok = Json::obj();
        ok.set("ok", Json::Bool(true));
        send_json(stream, 200, &ok);
        return;
    }

    // 4. Sessions CRUD + SQLite 3.54 FTS5 Search + Export
    if method == "GET" && path == "/api/sessions" {
        let mut root = Json::obj();
        if let Ok(g) = storage::store().lock() {
            root.set("active_session_id", Json::Str(g.active_session_id.clone()));
            let list: Vec<Json> = g.sessions.values().map(storage::session_to_json).collect();
            root.set("sessions", Json::Arr(list));
        }
        send_json(stream, 200, &root);
        return;
    }
    if method == "POST" && path == "/api/sessions" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let title = j.get("title").and_then(|v| v.as_str()).unwrap_or("New Session");
        if let Ok(mut g) = storage::store().lock() {
            let sid = storage::create_session_locked(&mut g, title);
            let mut o = Json::obj();
            o.set("ok", Json::Bool(true));
            o.set("session_id", Json::Str(sid));
            send_json(stream, 200, &o);
            return;
        }
    }
    if method == "POST" && path == "/api/sessions/action" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let sid = j.get("session_id").and_then(|v| v.as_str()).unwrap_or("").to_string();
        let action = j.get("action").and_then(|v| v.as_str()).unwrap_or("");
        if let Ok(mut g) = storage::store().lock() {
            let dd = g.data_dir.clone();
            match action {
                "switch" if g.sessions.contains_key(&sid) => {
                    g.active_session_id = sid.clone();
                }
                "rename" => {
                    if let Some(s) = g.sessions.get_mut(&sid) {
                        if let Some(t) = j.get("title").and_then(|v| v.as_str()) {
                            s.title = t.to_string();
                            let snap = s.clone();
                            storage::save_session(&dd, &snap);
                        }
                    }
                }
                "pin" => {
                    if let Some(s) = g.sessions.get_mut(&sid) {
                        s.pinned = !s.pinned;
                        let snap = s.clone();
                        storage::save_session(&dd, &snap);
                    }
                }
                "archive" => {
                    if let Some(s) = g.sessions.get_mut(&sid) {
                        s.archived = !s.archived;
                        let snap = s.clone();
                        storage::save_session(&dd, &snap);
                    }
                }
                "delete" => {
                    g.sessions.remove(&sid);
                    storage::delete_session_file(&dd, &sid);
                    if g.active_session_id == sid {
                        g.active_session_id = g.sessions.keys().next().cloned().unwrap_or_else(|| {
                            storage::create_session_locked(&mut g, "Default Session")
                        });
                    }
                }
                _ => {}
            }
            let mut o = Json::obj();
            o.set("ok", Json::Bool(true));
            o.set("active_session_id", Json::Str(g.active_session_id.clone()));
            send_json(stream, 200, &o);
            return;
        }
    }
    if method == "GET" && path == "/api/sessions/search" {
        let q = qparams.get("q").map(String::as_str).unwrap_or("");
        let lim = qparams.get("limit").and_then(|s| s.parse().ok()).unwrap_or(20);
        send_json(stream, 200, &storage::search_sessions_fts(q, lim));
        return;
    }
    if method == "GET" && path == "/api/sessions/export" {
        let fmt = qparams.get("format").map(String::as_str).unwrap_or("md");
        let found = storage::store().lock().ok().and_then(|g| {
            let sid = qparams.get("session_id").cloned().unwrap_or_else(|| g.active_session_id.clone());
            g.sessions.get(&sid).cloned()
        });
        if let Some(sess) = found {
            if fmt == "json" {
                send_json(stream, 200, &storage::session_to_json(&sess));
            } else {
                send_resp(stream, 200, "text/markdown; charset=utf-8", storage::export_session_markdown(&sess).as_bytes());
            }
            return;
        }
        send_resp(stream, 404, "text/plain", b"Session not found");
        return;
    }

    // 5. Config, Provider Presets, Live OpenCode Catalog & DeepSeek Account OAuth PKCE
    if method == "GET" && path == "/api/config" {
        let j = storage::store().lock().map(|g| storage::config_to_json(&g.config)).unwrap_or_else(|_| Json::obj());
        send_json(stream, 200, &j);
        return;
    }
    if method == "POST" && path == "/api/config" {
        if let Ok(j) = Json::parse(&String::from_utf8_lossy(body)) {
            if let Ok(mut g) = storage::store().lock() {
                if let Some(v) = j.get("provider").and_then(|x| x.as_str()) { g.config.provider = v.into(); }
                if let Some(v) = j.get("protocol").and_then(|x| x.as_str()) { g.config.protocol = v.into(); }
                if let Some(v) = j.get("base_url").and_then(|x| x.as_str()) { g.config.base_url = v.into(); }
                if let Some(v) = j.get("model").and_then(|x| x.as_str()) { g.config.model = v.into(); }
                if let Some(v) = j.get("api_key").and_then(|x| x.as_str()) { g.config.api_key = v.into(); }
                if let Some(v) = j.get("thinking_effort").and_then(|x| x.as_str()) { g.config.thinking_effort = v.into(); }
                if let Some(n) = j.get("max_tokens").and_then(|x| x.as_i64()) { g.config.max_tokens = n.clamp(512, 128000) as u32; }
                if let Some(v) = j.get("demo_mode").and_then(|x| x.as_bool()) { g.config.demo_mode = v; }
                if let Some(v) = j.get("sandbox_2pc_proxy").and_then(|x| x.as_bool()) { g.config.sandbox_2pc_proxy = v; }
                if let Some(v) = j.get("auto_jit").and_then(|x| x.as_bool()) { g.config.auto_jit = v; }
                storage::save_config_locked(&g);
                let res = storage::config_to_json(&g.config);
                send_json(stream, 200, &res);
                return;
            }
        }
        send_resp(stream, 400, "application/json", b"{\"error\":\"invalid json\"}");
        return;
    }
    if method == "GET" && path == "/api/providers/catalog" {
        let mut o = Json::obj();
        o.set("ok", Json::Bool(true));
        o.set("presets", llm::builtin_providers_json());
        send_json(stream, 200, &o);
        return;
    }
    if method == "GET" && path == "/api/providers/models" {
        let (cfg_prov, cfg_base, cfg_key) = storage::store().lock().map(|g| (
            g.config.provider.clone(),
            g.config.base_url.clone(),
            g.config.api_key.clone(),
        )).unwrap_or_default();
        let prov = qparams.get("provider").cloned().unwrap_or(cfg_prov);
        let base = qparams.get("base_url").cloned().unwrap_or(cfg_base);
        let key_opt = if cfg_key.is_empty() { None } else { Some(cfg_key.as_str()) };
        let res = llm::fetch_provider_models(&prov, Some(&base), key_opt);
        send_json(stream, 200, &res);
        return;
    }

    if method == "POST" && path == "/api/oauth/deepseek/start" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let origin = j.get("origin").and_then(|v| v.as_str()).unwrap_or(&format!("http://127.0.0.1:{}", current_port())).to_string();
        match llm::begin_deepseek_oauth(&origin) {
            Ok(out) => send_json(stream, 200, &out),
            Err(e) => {
                let mut err = Json::obj();
                err.set("ok", Json::Bool(false));
                err.set("error", Json::Str(e));
                send_json(stream, 200, &err);
            }
        }
        return;
    }

    if method == "GET" && path == "/oauth/callback" {
        let code = qparams.get("code").map(String::as_str).unwrap_or("");
        let state = qparams.get("state").map(String::as_str).unwrap_or("");
        match llm::finish_deepseek_oauth(code, state) {
            Ok(_) => {
                send_resp(stream, 200, "text/html; charset=utf-8",
                          b"<html><body style='background:#090d14;color:#6ee7b7;font-family:sans-serif;padding:24px'><h2>DeepSeek Account Signed In!</h2><p>Return to DSH Hybrid app.</p></body></html>");
            }
            Err(e) => {
                let html = format!("<html><body><h2>OAuth Error</h2><pre>{}</pre></body></html>", e);
                send_resp(stream, 400, "text/html; charset=utf-8", html.as_bytes());
            }
        }
        return;
    }

    // 6. CoW Transactional Reality APIs
    if method == "GET" && path == "/api/cow/worlds" {
        send_json(stream, 200, &cow::snapshot_timeline_json());
        return;
    }
    if method == "POST" && path == "/api/cow/begin" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let lbl = j.get("label").and_then(|v| v.as_str()).unwrap_or("snapshot");
        match cow::begin_world_step(&workspace, None, lbl, "manual", "") {
            Ok(rec) => {
                let mut o = Json::obj();
                o.set("ok", Json::Bool(true));
                o.set("world_id", Json::Str(rec.world_id));
                o.set("step_index", Json::Num(rec.step_index as f64));
                send_json(stream, 200, &o);
            }
            Err(e) => send_resp(stream, 500, "application/json", format!("{{\"error\":\"{}\"}}", e).as_bytes()),
        }
        return;
    }
    if method == "POST" && path == "/api/cow/proxy" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let en = j.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true);
        if let Ok(mut g) = cow::state().lock() { g.staging_proxy_enabled = en; }
        let mut o = Json::obj();
        o.set("ok", Json::Bool(true));
        o.set("staging_proxy_enabled", Json::Bool(en));
        send_json(stream, 200, &o);
        return;
    }
    if method == "GET" && path == "/api/cow/diff" {
        let idx: usize = qparams.get("step").and_then(|s| s.parse().ok()).unwrap_or(0);
        let wid = cow::state().lock().ok()
            .and_then(|g| g.timeline.get(idx).map(|s| s.world_id.clone()));
        if let Some(w) = wid {
            match cow::diff_world(&workspace, &w) {
                Ok(js) => { send_resp(stream, 200, "application/json", js.as_bytes()); return; }
                Err(e) => { send_resp(stream, 500, "application/json", e.as_bytes()); return; }
            }
        }
        send_resp(stream, 404, "application/json", b"{\"ok\":false,\"error\":\"step not found\"}");
        return;
    }
    if method == "POST" && path == "/api/cow/timetravel" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let idx = j.get("step_index").and_then(|v| v.as_i64()).unwrap_or(0).max(0) as usize;
        let patch = j.get("patched_output").and_then(|v| v.as_str()).map(str::to_string);
        let hint = j.get("hint").and_then(|v| v.as_str()).map(str::to_string);
        match cow::time_travel_to(&workspace, idx, patch, hint) {
            Ok(res) => send_json(stream, 200, &res),
            Err(e) => send_resp(stream, 400, "application/json", format!("{{\"ok\":false,\"error\":\"{}\"}}", e).as_bytes()),
        }
        return;
    }
    if method == "POST" && path == "/api/cow/speculate" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let cmds: Vec<String> = j.get("branches").and_then(|v| v.as_arr())
            .map(|a| a.iter().filter_map(|x| x.as_str().map(str::to_string)).collect())
            .unwrap_or_default();
        let verify = j.get("verify_cmd").and_then(|v| v.as_str()).unwrap_or("true");
        match cow::speculate_branches(&workspace, &cmds, verify, 15000) {
            Ok(js) => send_resp(stream, 200, "application/json", js.as_bytes()),
            Err(e) => send_resp(stream, 400, "application/json", format!("{{\"ok\":false,\"error\":\"{}\"}}", e).as_bytes()),
        }
        return;
    }
    if method == "POST" && path == "/api/cow/outbox/flush" {
        let mut to_flush = Vec::new();
        if let Ok(mut g) = cow::state().lock() {
            for m in g.outbox.iter_mut() {
                if m.status == "staged" {
                    to_flush.push(m.clone());
                    m.status = "committed".into();
                }
            }
        }
        let mut results = Vec::new();
        for m in to_flush {
            let r = tls_bridge::http_request(&m.method, &m.url, &m.headers, m.body.as_bytes(), false, None);
            let mut o = Json::obj();
            o.set("tx_id", Json::Str(m.tx_id));
            o.set("ok", Json::Bool(r.is_ok()));
            if let Ok(resp) = r { o.set("status", Json::Num(resp.status as f64)); }
            results.push(o);
        }
        let mut res = Json::obj();
        res.set("ok", Json::Bool(true));
        res.set("flushed", Json::Arr(results));
        send_json(stream, 200, &res);
        return;
    }

    // 7. Trace-to-WASM JIT Distillation APIs
    if method == "GET" && path == "/api/jit/status" {
        send_json(stream, 200, &jit::jit_status_json());
        return;
    }
    if method == "POST" && path == "/api/jit/compile" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let name = j.get("name").and_then(|v| v.as_str()).unwrap_or("compiled_routine");
        let steps: Vec<TraceStep> = j.get("steps").and_then(|v| v.as_arr()).map(|a| {
            a.iter().map(|x| TraceStep {
                tool: x.get("tool").and_then(|v| v.as_str()).unwrap_or("bash").into(),
                args_json: x.get("args_json").and_then(|v| v.as_str()).unwrap_or("{}").into(),
                assert_mode: x.get("assert_mode").and_then(|v| v.as_i64()).unwrap_or(0) as i32,
                assert_pat: x.get("assert_pat").and_then(|v| v.as_str()).unwrap_or("").into(),
                bind_var: x.get("bind_var").and_then(|v| v.as_str()).unwrap_or("").into(),
            }).collect()
        }).unwrap_or_default();
        match jit::compile_steps(name, &steps) {
            Ok(r) => {
                let mut o = Json::obj();
                o.set("ok", Json::Bool(true));
                o.set("id", Json::Str(r.id.clone()));
                o.set("wasm_bytes", Json::Num(r.wasm_bytes.len() as f64));
                o.set("download_url", Json::Str(format!("/api/jit/wasm/{}.wasm", r.id)));
                send_json(stream, 200, &o);
            }
            Err(e) => send_resp(stream, 400, "application/json", format!("{{\"ok\":false,\"error\":\"{}\"}}", e).as_bytes()),
        }
        return;
    }
    if method == "POST" && path == "/api/jit/run" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let rid = j.get("routine_id").and_then(|v| v.as_str()).unwrap_or("");
        match jit::execute_wasm_routine(rid, &workspace, BTreeMap::new(), |ws, t, a| {
            tools::dispatch_tool(ws, t, a, false)
        }) {
            Ok(res) => send_json(stream, 200, &res),
            Err(e) => send_resp(stream, 400, "application/json", format!("{{\"ok\":false,\"error\":\"{}\"}}", e).as_bytes()),
        }
        return;
    }
    if method == "GET" && path.starts_with("/api/jit/wasm/") {
        let id = path.trim_start_matches("/api/jit/wasm/").trim_end_matches(".wasm");
        let bytes = jit::jit().lock().ok().and_then(|g| g.routines.get(id).map(|r| r.wasm_bytes.clone()));
        if let Some(b) = bytes {
            send_resp(stream, 200, "application/wasm", &b);
            return;
        }
        send_resp(stream, 404, "text/plain", b"WASM module not found");
        return;
    }

    // 8. Native Shell, QuickJS PTC REPL, Files Explorer, Live Git, Todos & Stats
    if method == "POST" && path == "/api/shell" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let cmd = j.get("command").and_then(|v| v.as_str()).unwrap_or("");
        let (rc, out) = tools::shell_exec(&workspace, cmd, 30_000);
        let mut o = Json::obj();
        o.set("exit_code", Json::Num(rc as f64));
        o.set("output", Json::Str(out));
        send_json(stream, 200, &o);
        return;
    }
    if method == "POST" && path == "/api/ptc/run" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let code = j.get("code").and_then(|v| v.as_str()).unwrap_or("");
        send_json(stream, 200, &tools::eval_ptc_js(&workspace, code));
        return;
    }
    if method == "GET" && path == "/api/files/list" {
        let dir = qparams.get("dir").map(String::as_str).unwrap_or(".");
        send_json(stream, 200, &tools::list_dir_json(&workspace, dir));
        return;
    }
    if method == "GET" && path == "/api/files/read" {
        let rel = qparams.get("path").map(String::as_str).unwrap_or("");
        let target = tools::resolve_ws_path(&workspace, rel);
        let mut o = Json::obj();
        match fs::read_to_string(&target) {
            Ok(txt) => {
                o.set("ok", Json::Bool(true));
                o.set("path", Json::Str(rel.into()));
                o.set("content", Json::Str(txt.chars().take(200_000).collect()));
            }
            Err(e) => {
                o.set("ok", Json::Bool(false));
                o.set("error", Json::Str(e.to_string()));
            }
        }
        send_json(stream, 200, &o);
        return;
    }
    if method == "POST" && path == "/api/files/write" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        let rel = j.get("path").and_then(|v| v.as_str()).unwrap_or("");
        let content = j.get("content").and_then(|v| v.as_str()).unwrap_or("");
        let mut o = Json::obj();
        if rel.is_empty() || rel.contains("..") {
            o.set("ok", Json::Bool(false));
            o.set("error", Json::Str("Invalid path".into()));
        } else {
            let target = tools::resolve_ws_path(&workspace, rel);
            if let Some(p) = target.parent() { let _ = fs::create_dir_all(p); }
            match fs::write(&target, content) {
                Ok(_) => { o.set("ok", Json::Bool(true)); o.set("bytes", Json::Num(content.len() as f64)); }
                Err(e) => { o.set("ok", Json::Bool(false)); o.set("error", Json::Str(e.to_string())); }
            }
        }
        send_json(stream, 200, &o);
        return;
    }
    if method == "GET" && path == "/api/git/status" {
        let (_, status_out) = tools::shell_exec(&workspace, "git status --porcelain=v1 -b 2>&1", 8000);
        let (_, log_out) = tools::shell_exec(&workspace, "git log -n 8 --oneline 2>&1", 8000);
        let (_, branch_out) = tools::shell_exec(&workspace, "git branch --show-current 2>/dev/null", 5000);
        let mut o = Json::obj();
        o.set("ok", Json::Bool(true));
        o.set("branch", Json::Str(branch_out.trim().into()));
        o.set("status", Json::Str(status_out));
        o.set("log", Json::Str(log_out));
        send_json(stream, 200, &o);
        return;
    }
    if method == "GET" && path == "/api/git/diff" {
        let p = qparams.get("path").map(String::as_str).unwrap_or("");
        let cmd = if p.is_empty() {
            "git diff 2>&1".to_string()
        } else {
            format!("git diff -- '{}' 2>&1", p.replace('\'', "'\\''"))
        };
        let (_, diff_out) = tools::shell_exec(&workspace, &cmd, 8000);
        let mut o = Json::obj();
        o.set("ok", Json::Bool(true));
        o.set("diff", Json::Str(diff_out));
        send_json(stream, 200, &o);
        return;
    }
    if method == "GET" && path == "/api/todos" {
        let mut o = Json::obj();
        if let Ok(g) = storage::store().lock() {
            let todos: Vec<Json> = g.todos.iter().map(|t| {
                let mut item = Json::obj();
                item.set("id", Json::Str(t.id.clone()));
                item.set("content", Json::Str(t.content.clone()));
                item.set("status", Json::Str(t.status.clone()));
                item
            }).collect();
            let goals: Vec<Json> = g.goals.iter().map(|s| Json::Str(s.clone())).collect();
            o.set("todos", Json::Arr(todos));
            o.set("goals", Json::Arr(goals));
        }
        send_json(stream, 200, &o);
        return;
    }
    if method == "POST" && path == "/api/todos" {
        let j = Json::parse(&String::from_utf8_lossy(body)).unwrap_or_else(|_| Json::obj());
        if let Ok(mut g) = storage::store().lock() {
            if let Some(items) = j.get("todos").and_then(|v| v.as_arr()) {
                g.todos = items.iter().enumerate().map(|(i, x)| storage::TodoItem {
                    id: x.get("id").and_then(|v| v.as_str()).unwrap_or(&format!("t{}", i + 1)).to_string(),
                    content: x.get("content").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                    status: x.get("status").and_then(|v| v.as_str()).unwrap_or("pending").to_string(),
                }).collect();
            }
            if let Some(goals) = j.get("goals").and_then(|v| v.as_arr()) {
                g.goals = goals.iter().filter_map(|x| x.as_str().map(str::to_string)).collect();
            }
        }
        let mut o = Json::obj();
        o.set("ok", Json::Bool(true));
        send_json(stream, 200, &o);
        return;
    }
    if method == "GET" && path == "/api/stats" {
        let mut root = Json::obj();
        root.set("version", Json::Str("0.2.3-hybrid-arm64".into()));
        root.set("port", Json::Num(current_port() as f64));
        root.set("mobile", tools::mobile_stats_json());
        root.set("cow_steps", Json::Num(cow::state().lock().map(|g| g.timeline.len() as f64).unwrap_or(0.0)));
        root.set("jit_routines", Json::Num(jit::jit().lock().map(|g| g.routines.len() as f64).unwrap_or(0.0)));
        root.set("workstation", workstation_inventory_json());
        send_json(stream, 200, &root);
        return;
    }

    send_resp(stream, 404, "application/json", b"{\"error\":\"not found\"}");
}

fn detect_best_shell() -> String {
    let mut cands = Vec::new();
    if let Ok(u) = std::env::var("DSH_USR_DIR") {
        cands.push(format!("{}/bin/bash", u));
    }
    if let Ok(ld) = std::env::var("DSH_LIB_DIR") {
        cands.push(format!("{}/libbash.so", ld));
    }
    cands.push("/data/user/0/com.agy/files/usr/bin/bash".into());
    cands.push("/system/bin/sh".into());
    for c in cands {
        if Path::new(&c).exists() {
            return c;
        }
    }
    "/system/bin/sh".into()
}

fn workstation_inventory_json() -> Json {
    let mut o = Json::obj();
    for tool in ["bash", "git", "rg", "curl", "qjs"] {
        let found = find_tool_on_system(tool);
        o.set(tool, Json::Bool(found));
    }
    o
}

fn find_tool_on_system(name: &str) -> bool {
    if let Ok(u) = std::env::var("DSH_USR_DIR") {
        if Path::new(&format!("{}/bin/{}", u, name)).exists() {
            return true;
        }
    }
    if let Ok(p) = std::env::var("PATH") {
        for dir in p.split(':') {
            if !dir.is_empty() && Path::new(dir).join(name).exists() {
                return true;
            }
        }
    }
    false
}

fn read_static_web_asset(req_path: &str) -> Option<(&'static str, Vec<u8>)> {
    let rel = req_path.trim_start_matches('/');
    if rel.is_empty() || rel.contains("..") {
        return None;
    }
    let mut roots: Vec<PathBuf> = Vec::new();
    if let Ok(w) = std::env::var("DSH_WEB_DIR") {
        roots.push(PathBuf::from(w));
    }
    if let Ok(g) = storage::store().lock() {
        roots.push(g.data_dir.join("web"));
        roots.push(g.data_dir.join("usr/share/dsh-web"));
    }
    roots.push(PathBuf::from("/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/dsh-native/app/src/main/assets/web"));

    let ctype = if rel.ends_with(".woff2") {
        "font/woff2"
    } else if rel.ends_with(".svg") {
        "image/svg+xml"
    } else if rel.ends_with(".png") {
        "image/png"
    } else if rel.ends_with(".css") {
        "text/css; charset=utf-8"
    } else {
        "application/octet-stream"
    };

    for root in roots {
        let p = root.join(rel);
        if let Ok(bytes) = fs::read(&p) {
            return Some((ctype, bytes));
        }
    }
    None
}

fn ws_accept_handshake(stream: &mut TcpStream, key: &str) -> bool {
    let mut input = key.trim().to_string();
    input.push_str("258EAFA5-E914-47DA-95CA-C5AB0DC85B11");
    let digest = sha1(input.as_bytes());
    let accept = uploads::encode_base64(&digest);
    let handshake = format!(
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {}\r\n\r\n",
        accept
    );
    stream.write_all(handshake.as_bytes()).is_ok()
}

fn read_ws_frame(stream: &mut TcpStream) -> Option<(u8, Vec<u8>)> {
    let mut hdr = [0u8; 2];
    stream.read_exact(&mut hdr).ok()?;
    let opcode = hdr[0] & 0x0F;
    let masked = (hdr[1] & 0x80) != 0;
    let mut len = (hdr[1] & 0x7F) as u64;
    if len == 126 {
        let mut b = [0u8; 2];
        stream.read_exact(&mut b).ok()?;
        len = u16::from_be_bytes(b) as u64;
    } else if len == 127 {
        let mut b = [0u8; 8];
        stream.read_exact(&mut b).ok()?;
        len = u64::from_be_bytes(b);
    }
    if len > 2 * 1024 * 1024 {
        return None;
    }
    let mut mask = [0u8; 4];
    if masked {
        stream.read_exact(&mut mask).ok()?;
    }
    let mut data = vec![0u8; len as usize];
    if len > 0 {
        stream.read_exact(&mut data).ok()?;
        if masked {
            for (i, b) in data.iter_mut().enumerate() {
                *b ^= mask[i % 4];
            }
        }
    }
    Some((opcode, data))
}

fn serve_pty_ws(mut stream: TcpStream, key: &str, rows: i32, cols: i32) {
    if !ws_accept_handshake(&mut stream, key) {
        return;
    }
    let _ = stream.set_read_timeout(Some(Duration::from_secs(300)));
    let workspace = storage::store().lock()
        .map(|g| g.workspace_dir.to_string_lossy().into_owned())
        .unwrap_or_else(|_| "/tmp".into());
    let shell = detect_best_shell();
    let Ok(c_sh) = CString::new(shell) else { return; };
    let Ok(c_ws) = CString::new(workspace) else { return; };
    let mut pid: i32 = -1;
    let pty_fd = unsafe { dsh_pty_start(c_sh.as_ptr(), c_ws.as_ptr(), rows, cols, &mut pid) };
    if pty_fd < 0 {
        let _ = write_ws_frame(&mut stream, br#"{"type":"error","message":"forkpty failed"}"#);
        return;
    }

    let alive = Arc::new(AtomicBool::new(true));
    let alive_r = alive.clone();
    let Ok(mut rx_stream) = stream.try_clone() else {
        unsafe { dsh_pty_close(pid, pty_fd); }
        return;
    };
    let tx_lock = Arc::new(Mutex::new(stream));
    let tx_r = tx_lock.clone();

    let _reader_thread = thread::Builder::new().name("dsh-pty-out".into()).spawn(move || {
        let mut buf = [0u8; 4096];
        while alive_r.load(Ordering::SeqCst) {
            let n = unsafe { dsh_pty_read(pty_fd, buf.as_mut_ptr(), buf.len() as i32, 40) };
            if n > 0 {
                let s = String::from_utf8_lossy(&buf[..n as usize]).into_owned();
                let mut o = Json::obj();
                o.set("type", Json::Str("data".into()));
                o.set("data", Json::Str(s));
                if let Ok(mut sock) = tx_r.lock() {
                    if write_ws_frame(&mut sock, o.to_json().as_bytes()).is_err() {
                        break;
                    }
                }
            } else if n < 0 {
                if let Ok(mut sock) = tx_r.lock() {
                    let _ = write_ws_frame(&mut sock, br#"{"type":"exit"}"#);
                }
                break;
            }
        }
        alive_r.store(false, Ordering::SeqCst);
    });

    while alive.load(Ordering::SeqCst) {
        let Some((opcode, data)) = read_ws_frame(&mut rx_stream) else { break; };
        match opcode {
            0x8 => break, // Close
            0x9 => {
                // Ping -> Pong
                if let Ok(mut sock) = tx_lock.lock() {
                    let _ = write_ws_control(&mut sock, 0x8A, &data);
                }
            }
            0x1 | 0x2 => {
                let txt = String::from_utf8_lossy(&data);
                if let Ok(j) = Json::parse(&txt) {
                    match j.get("type").and_then(|v| v.as_str()) {
                        Some("input") => {
                            if let Some(d) = j.get("data").and_then(|v| v.as_str()) {
                                unsafe { dsh_pty_write(pty_fd, d.as_ptr(), d.len() as i32); }
                            }
                        }
                        Some("resize") => {
                            let r = j.get("rows").and_then(|v| v.as_i64()).unwrap_or(24) as i32;
                            let c = j.get("cols").and_then(|v| v.as_i64()).unwrap_or(80) as i32;
                            unsafe { dsh_pty_resize(pty_fd, r, c); }
                        }
                        _ => {}
                    }
                } else {
                    unsafe { dsh_pty_write(pty_fd, data.as_ptr(), data.len() as i32); }
                }
            }
            _ => {}
        }
    }

    alive.store(false, Ordering::SeqCst);
    unsafe { dsh_pty_close(pid, pty_fd); }
}

fn write_ws_control(stream: &mut TcpStream, first_byte: u8, data: &[u8]) -> std::io::Result<()> {
    let take = data.len().min(125);
    stream.write_all(&[first_byte, take as u8])?;
    stream.write_all(&data[..take])
}

fn serve_sse(mut stream: TcpStream) {
    let hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\n\r\n";
    if stream.write_all(hdr.as_bytes()).is_err() { return; }
    let (tx, rx) = mpsc::channel();
    if let Ok(mut subs) = sse_subs().lock() { subs.push(tx); }
    let _ = stream.write_all(b": connected\n\n");
    let _ = stream.flush();

    loop {
        match rx.recv_timeout(Duration::from_secs(15)) {
            Ok((kind, payload)) => {
                let encoded = Json::Str(payload).to_json();
                let frame = format!("event: {}\ndata: {}\n\n", kind, encoded);
                if stream.write_all(frame.as_bytes()).is_err() { break; }
                let _ = stream.flush();
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {
                if stream.write_all(b": keepalive\n\n").is_err() { break; }
                let _ = stream.flush();
            }
            Err(_) => break,
        }
    }
}

fn serve_websocket(mut stream: TcpStream, key: &str) {
    if !ws_accept_handshake(&mut stream, key) { return; }
    let _ = stream.set_read_timeout(Some(Duration::from_secs(300)));

    let (tx, rx) = mpsc::channel();
    if let Ok(mut subs) = sse_subs().lock() { subs.push(tx); }

    let Ok(mut rx_stream) = stream.try_clone() else { return; };
    let tx_lock = Arc::new(Mutex::new(stream));
    let tx_in = tx_lock.clone();

    let _ = thread::Builder::new().name("dsh-ws-in".into()).spawn(move || {
        while let Some((opcode, data)) = read_ws_frame(&mut rx_stream) {
            if opcode == 0x8 { break; }
            if opcode == 0x9 {
                if let Ok(mut s) = tx_in.lock() { let _ = write_ws_control(&mut s, 0x8A, &data); }
            } else if opcode == 0x1 {
                if let Ok(j) = Json::parse(&String::from_utf8_lossy(&data)) {
                    if j.get("type").and_then(|v| v.as_str()) == Some("ping") {
                        if let Ok(mut s) = tx_in.lock() { let _ = write_ws_frame(&mut s, br#"{"type":"pong"}"#); }
                    }
                }
            }
        }
    });

    while let Ok((kind, payload)) = rx.recv() {
        let mut msg = Json::obj();
        msg.set("event", Json::Str(kind));
        msg.set("payload", Json::Str(payload));
        let txt = msg.to_json();
        let Ok(mut sock) = tx_lock.lock() else { break; };
        if write_ws_frame(&mut sock, txt.as_bytes()).is_err() { break; }
    }
}

fn write_ws_frame(stream: &mut TcpStream, data: &[u8]) -> std::io::Result<()> {
    let mut hdr = Vec::with_capacity(10);
    hdr.push(0x81); // FIN + text frame
    if data.len() <= 125 {
        hdr.push(data.len() as u8);
    } else if data.len() <= 65535 {
        hdr.push(126);
        hdr.extend_from_slice(&(data.len() as u16).to_be_bytes());
    } else {
        hdr.push(127);
        hdr.extend_from_slice(&(data.len() as u64).to_be_bytes());
    }
    stream.write_all(&hdr)?;
    stream.write_all(data)
}

fn sha1(data: &[u8]) -> [u8; 20] {
    let mut h: [u32; 5] = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0];
    let mut msg = data.to_vec();
    let bit_len = (data.len() as u64) * 8;
    msg.push(0x80);
    while msg.len() % 64 != 56 { msg.push(0); }
    msg.extend_from_slice(&bit_len.to_be_bytes());
    for chunk in msg.chunks_exact(64) {
        let mut w = [0u32; 80];
        for i in 0..16 { w[i] = u32::from_be_bytes([chunk[4*i], chunk[4*i+1], chunk[4*i+2], chunk[4*i+3]]); }
        for i in 16..80 { w[i] = (w[i-3] ^ w[i-8] ^ w[i-14] ^ w[i-16]).rotate_left(1); }
        let (mut a, mut b, mut c, mut d, mut e) = (h[0], h[1], h[2], h[3], h[4]);
        for i in 0..80 {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5A827999),
                20..=39 => (b ^ c ^ d, 0x6ED9EBA1),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDC),
                _ => (b ^ c ^ d, 0xCA62C1D6),
            };
            let temp = a.rotate_left(5).wrapping_add(f).wrapping_add(e).wrapping_add(k).wrapping_add(w[i]);
            e = d; d = c; c = b.rotate_left(30); b = a; a = temp;
        }
        h[0] = h[0].wrapping_add(a); h[1] = h[1].wrapping_add(b); h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d); h[4] = h[4].wrapping_add(e);
    }
    let mut out = [0u8; 20];
    for i in 0..5 { out[4*i..4*i+4].copy_from_slice(&h[i].to_be_bytes()); }
    out
}

fn parse_query(q: &str) -> BTreeMap<String, String> {
    let mut m = BTreeMap::new();
    for pair in q.split('&') {
        if pair.is_empty() { continue; }
        if let Some((k, v)) = pair.split_once('=') {
            m.insert(url_decode(k), url_decode(v));
        }
    }
    m
}

fn url_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let Ok(hex) = std::str::from_utf8(&bytes[i + 1..i + 3]) {
                if let Ok(b) = u8::from_str_radix(hex, 16) {
                    out.push(b);
                    i += 3;
                    continue;
                }
            }
        } else if bytes[i] == b'+' {
            out.push(b' ');
            i += 1;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn send_json(stream: &mut TcpStream, status: u16, j: &Json) {
    send_resp(stream, status, "application/json; charset=utf-8", j.to_json().as_bytes());
}

fn send_resp(stream: &mut TcpStream, status: u16, ctype: &str, body: &[u8]) {
    let reason = match status {
        200 => "OK", 204 => "No Content", 400 => "Bad Request", 404 => "Not Found",
        413 => "Payload Too Large", _ => "Error",
    };
    let hdr = format!(
        "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nAccess-Control-Allow-Methods: GET,POST,OPTIONS\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
        status, reason, ctype, body.len()
    );
    let _ = stream.write_all(hdr.as_bytes());
    if !body.is_empty() {
        let _ = stream.write_all(body);
    }
    let _ = stream.flush();
}
