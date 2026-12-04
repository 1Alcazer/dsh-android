//! Compact Persistent Store for DSH 0.2.3 Sessions, Config, Credentials, Todos, Goals & Jobs.

use crate::json::Json;
use std::collections::BTreeMap;
use std::ffi::{CStr, CString};
use std::fs;
use std::os::raw::c_char;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

extern "C" {
    fn sqlite_fts_init(db_path: *const c_char) -> i32;
    fn sqlite_fts_index(
        db_path: *const c_char,
        session_id: *const c_char,
        msg_id: *const c_char,
        role: *const c_char,
        content: *const c_char,
    ) -> i32;
    fn sqlite_fts_search(
        db_path: *const c_char,
        query: *const c_char,
        limit: i32,
        out_json: *mut c_char,
        out_cap: i32,
    ) -> i32;
}

#[derive(Clone, Debug)]
pub struct StoredMessage {
    pub id: String,
    pub role: String, // user | assistant | tool
    pub content: String,
    pub reasoning: String,
    pub tool_name: String,
    pub tool_call_id: String,
    pub attachments: Vec<String>,
    pub step_index: Option<usize>,
    pub timestamp_ms: u64,
}

#[derive(Clone, Debug)]
pub struct Session {
    pub id: String,
    pub title: String,
    pub archived: bool,
    pub pinned: bool,
    pub messages: Vec<StoredMessage>,
    pub created_ms: u64,
    pub updated_ms: u64,
}

#[derive(Clone, Debug)]
pub struct HarnessConfig {
    pub provider: String, // deepseek-account | deepseek-api | openai-compat | demo
    pub protocol: String, // anthropic | openai
    pub base_url: String,
    pub model: String,
    pub api_key: String,
    pub account_token: String,
    pub thinking_effort: String, // high | low | off
    pub max_tokens: u32,
    pub demo_mode: bool,
    pub sandbox_2pc_proxy: bool,
    pub auto_jit: bool,
}

#[derive(Clone, Debug)]
pub struct TodoItem {
    pub id: String,
    pub content: String,
    pub status: String, // pending | in_progress | completed
}

pub struct AppStore {
    pub data_dir: PathBuf,
    pub workspace_dir: PathBuf,
    pub sessions: BTreeMap<String, Session>,
    pub active_session_id: String,
    pub config: HarnessConfig,
    pub todos: Vec<TodoItem>,
    pub goals: Vec<String>,
    pub pkce_pending: Option<(String, String, String)>, // (state, verifier, redirect_uri)
}

static STORE: OnceLock<Mutex<AppStore>> = OnceLock::new();

pub fn store() -> &'static Mutex<AppStore> {
    STORE.get_or_init(|| {
        Mutex::new(AppStore {
            data_dir: PathBuf::from("/tmp/dsh_data"),
            workspace_dir: PathBuf::from("/tmp/dsh_workspace"),
            sessions: BTreeMap::new(),
            active_session_id: String::new(),
            config: HarnessConfig {
                provider: "deepseek-api".into(),
                protocol: "anthropic".into(),
                base_url: "https://api.deepseek.com/anthropic".into(),
                model: "deepseek-flash".into(),
                api_key: String::new(),
                account_token: String::new(),
                thinking_effort: "high".into(),
                max_tokens: 16384,
                demo_mode: false,
                sandbox_2pc_proxy: false,
                auto_jit: true,
            },
            todos: Vec::new(),
            goals: Vec::new(),
            pkce_pending: None,
        })
    })
}

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

pub fn init_store(workspace: &str, data_dir: &str) {
    let ws = PathBuf::from(workspace);
    let dd = PathBuf::from(data_dir);
    let _ = fs::create_dir_all(&ws);
    let _ = fs::create_dir_all(dd.join("sessions"));
    let _ = fs::create_dir_all(dd.join("attachments"));
    let _ = fs::create_dir_all(dd.join("jit"));

    crate::uploads::init_uploads_dir(&dd.join("attachments"));
    crate::jit::init_jit_dir(&dd.join("jit"));

    if let Ok(mut g) = store().lock() {
        g.workspace_dir = ws;
        g.data_dir = dd.clone();
        // Load saved config if present
        if let Ok(txt) = fs::read_to_string(dd.join("config.json")) {
            if let Ok(j) = Json::parse(&txt) {
                if let Some(s) = j.get("provider").and_then(|v| v.as_str()) { g.config.provider = s.into(); }
                if let Some(s) = j.get("protocol").and_then(|v| v.as_str()) { g.config.protocol = s.into(); }
                if let Some(s) = j.get("base_url").and_then(|v| v.as_str()) { g.config.base_url = s.into(); }
                if let Some(s) = j.get("model").and_then(|v| v.as_str()) { g.config.model = s.into(); }
                if let Some(s) = j.get("api_key").and_then(|v| v.as_str()) { g.config.api_key = s.into(); }
                if let Some(s) = j.get("account_token").and_then(|v| v.as_str()) { g.config.account_token = s.into(); }
                if let Some(s) = j.get("thinking_effort").and_then(|v| v.as_str()) { g.config.thinking_effort = s.into(); }
                if let Some(b) = j.get("demo_mode").and_then(|v| v.as_bool()) { g.config.demo_mode = b; }
                if let Some(b) = j.get("sandbox_2pc_proxy").and_then(|v| v.as_bool()) { g.config.sandbox_2pc_proxy = b; }
                if let Some(b) = j.get("auto_jit").and_then(|v| v.as_bool()) { g.config.auto_jit = b; }
            }
        }
        // Env fallback
        if g.config.api_key.is_empty() {
            if let Ok(k) = std::env::var("DEEPSEEK_API_KEY") {
                if !k.trim().is_empty() { g.config.api_key = k.trim().to_string(); }
            }
        }
        load_sessions_locked(&mut g);
        let db_file = dd.join("dsh_state.db");
        if let Ok(c_db) = CString::new(db_file.to_string_lossy().as_bytes()) {
            let need_backfill = !db_file.exists();
            let rc = unsafe { sqlite_fts_init(c_db.as_ptr()) };
            if rc == 0 && need_backfill {
                for s in g.sessions.values() {
                    for m in &s.messages {
                        if let (Ok(cs), Ok(cm), Ok(cr), Ok(cc)) = (
                            CString::new(s.id.as_str()),
                            CString::new(m.id.as_str()),
                            CString::new(m.role.as_str()),
                            CString::new(m.content.as_str()),
                        ) {
                            unsafe {
                                sqlite_fts_index(c_db.as_ptr(), cs.as_ptr(), cm.as_ptr(), cr.as_ptr(), cc.as_ptr());
                            }
                        }
                    }
                }
            }
        }
        if g.sessions.is_empty() {
            let sid = create_session_locked(&mut g, "Default Session");
            g.active_session_id = sid;
        } else if g.active_session_id.is_empty() {
            g.active_session_id = g.sessions.keys().next().cloned().unwrap_or_default();
        }
    }
}

pub fn db_path_str() -> Option<String> {
    store().lock().ok().map(|g| g.data_dir.join("dsh_state.db").to_string_lossy().into_owned())
}

pub fn search_sessions_fts(query: &str, limit: i32) -> Json {
    let Some(db) = db_path_str() else {
        return Json::parse(r#"{"ok":false,"results":[]}"#).unwrap();
    };
    let (Ok(c_db), Ok(c_q)) = (CString::new(db.as_bytes()), CString::new(query)) else {
        return Json::parse(r#"{"ok":false,"results":[]}"#).unwrap();
    };
    let mut buf = vec![0 as c_char; 32768];
    unsafe { sqlite_fts_search(c_db.as_ptr(), c_q.as_ptr(), limit, buf.as_mut_ptr(), buf.len() as i32); }
    let s = unsafe { CStr::from_ptr(buf.as_ptr()).to_string_lossy().into_owned() };
    Json::parse(&s).unwrap_or_else(|_| Json::parse(r#"{"ok":false,"results":[]}"#).unwrap())
}

pub fn save_config_locked(g: &AppStore) {
    let j = config_to_json(&g.config);
    let _ = fs::write(g.data_dir.join("config.json"), j.to_json());
}

pub fn config_to_json(c: &HarnessConfig) -> Json {
    let mut o = Json::obj();
    o.set("provider", Json::Str(c.provider.clone()));
    o.set("protocol", Json::Str(c.protocol.clone()));
    o.set("base_url", Json::Str(c.base_url.clone()));
    o.set("model", Json::Str(c.model.clone()));
    o.set("api_key", Json::Str(c.api_key.clone()));
    o.set("account_signed_in", Json::Bool(!c.account_token.is_empty()));
    o.set("account_token", Json::Str(if c.account_token.is_empty() { String::new() } else { "***".into() }));
    o.set("thinking_effort", Json::Str(c.thinking_effort.clone()));
    o.set("max_tokens", Json::Num(c.max_tokens as f64));
    o.set("demo_mode", Json::Bool(c.demo_mode));
    o.set("sandbox_2pc_proxy", Json::Bool(c.sandbox_2pc_proxy));
    o.set("auto_jit", Json::Bool(c.auto_jit));
    o
}

pub fn create_session_locked(g: &mut AppStore, title: &str) -> String {
    let id = format!("sess_{}", now_ms());
    let now = now_ms();
    let s = Session {
        id: id.clone(),
        title: title.to_string(),
        archived: false,
        pinned: false,
        messages: Vec::new(),
        created_ms: now,
        updated_ms: now,
    };
    persist_session(&g.data_dir, &s);
    g.sessions.insert(id.clone(), s);
    g.active_session_id = id.clone();
    id
}

pub fn append_message(session_id: &str, msg: StoredMessage) {
    let mut index_payload: Option<(String, String, String, String, String)> = None;
    if let Ok(mut g) = store().lock() {
        let dd = g.data_dir.clone();
        if let Some(s) = g.sessions.get_mut(session_id) {
            if s.title == "Default Session" && msg.role == "user" && !msg.content.is_empty() {
                s.title = msg.content.chars().take(42).collect();
            }
            index_payload = Some((
                dd.join("dsh_state.db").to_string_lossy().into_owned(),
                session_id.to_string(),
                msg.id.clone(),
                msg.role.clone(),
                msg.content.clone(),
            ));
            s.messages.push(msg);
            s.updated_ms = now_ms();
            let snap = s.clone();
            persist_session(&dd, &snap);
        }
    }
    if let Some((db, sid, mid, role, content)) = index_payload {
        if let (Ok(cdb), Ok(cs), Ok(cm), Ok(cr), Ok(cc)) = (
            CString::new(db.as_bytes()),
            CString::new(sid.as_str()),
            CString::new(mid.as_str()),
            CString::new(role.as_str()),
            CString::new(content.as_str()),
        ) {
            unsafe { sqlite_fts_index(cdb.as_ptr(), cs.as_ptr(), cm.as_ptr(), cr.as_ptr(), cc.as_ptr()); }
        }
    }
}

pub fn delete_session_file(data_dir: &Path, session_id: &str) {
    let _ = fs::remove_file(data_dir.join("sessions").join(format!("{}.jsonl", session_id)));
}

pub fn export_session_markdown(s: &Session) -> String {
    let mut out = format!("# {}\n\nSession ID: `{}`\n\n", s.title, s.id);
    for m in &s.messages {
        let heading = match m.role.as_str() {
            "user" => "## User",
            "assistant" => "## Assistant",
            _ => &format!("### Tool `{}`", m.tool_name),
        };
        out.push_str(heading);
        out.push_str("\n\n");
        if !m.reasoning.is_empty() {
            out.push_str("<details><summary>Reasoning</summary>\n\n");
            out.push_str(&m.reasoning);
            out.push_str("\n\n</details>\n\n");
        }
        out.push_str(&m.content);
        out.push_str("\n\n---\n\n");
    }
    out
}

pub fn save_session(data_dir: &Path, s: &Session) {
    persist_session(data_dir, s);
}

fn persist_session(data_dir: &Path, s: &Session) {
    let p = data_dir.join("sessions").join(format!("{}.jsonl", s.id));
    let mut out = String::new();
    let mut hdr = Json::obj();
    hdr.set("type", Json::Str("meta".into()));
    hdr.set("id", Json::Str(s.id.clone()));
    hdr.set("title", Json::Str(s.title.clone()));
    hdr.set("archived", Json::Bool(s.archived));
    hdr.set("pinned", Json::Bool(s.pinned));
    hdr.set("created_ms", Json::Num(s.created_ms as f64));
    hdr.set("updated_ms", Json::Num(s.updated_ms as f64));
    out.push_str(&hdr.to_json());
    out.push('\n');

    for m in &s.messages {
        let mut mj = Json::obj();
        mj.set("type", Json::Str("msg".into()));
        mj.set("id", Json::Str(m.id.clone()));
        mj.set("role", Json::Str(m.role.clone()));
        mj.set("content", Json::Str(m.content.clone()));
        mj.set("reasoning", Json::Str(m.reasoning.clone()));
        mj.set("tool_name", Json::Str(m.tool_name.clone()));
        mj.set("tool_call_id", Json::Str(m.tool_call_id.clone()));
        mj.set("attachments", Json::Arr(m.attachments.iter().map(|a| Json::Str(a.clone())).collect()));
        if let Some(si) = m.step_index { mj.set("step_index", Json::Num(si as f64)); }
        mj.set("timestamp_ms", Json::Num(m.timestamp_ms as f64));
        out.push_str(&mj.to_json());
        out.push('\n');
    }
    let _ = fs::write(p, out);
}

fn load_sessions_locked(g: &mut AppStore) {
    let dir = g.data_dir.join("sessions");
    let Ok(rd) = fs::read_dir(dir) else { return; };
    for ent in rd.flatten() {
        let p = ent.path();
        if p.extension().and_then(|e| e.to_str()) != Some("jsonl") { continue; }
        let Ok(txt) = fs::read_to_string(&p) else { continue; };
        let mut s: Option<Session> = None;
        for line in txt.lines() {
            let Ok(j) = Json::parse(line) else { continue; };
            match j.get("type").and_then(|v| v.as_str()) {
                Some("meta") => {
                    s = Some(Session {
                        id: j.get("id").and_then(|v| v.as_str()).unwrap_or("sess").to_string(),
                        title: j.get("title").and_then(|v| v.as_str()).unwrap_or("Session").to_string(),
                        archived: j.get("archived").and_then(|v| v.as_bool()).unwrap_or(false),
                        pinned: j.get("pinned").and_then(|v| v.as_bool()).unwrap_or(false),
                        messages: Vec::new(),
                        created_ms: j.get("created_ms").and_then(|v| v.as_i64()).unwrap_or(0) as u64,
                        updated_ms: j.get("updated_ms").and_then(|v| v.as_i64()).unwrap_or(0) as u64,
                    });
                }
                Some("msg") => {
                    if let Some(ref mut sess) = s {
                        let atts = j.get("attachments").and_then(|v| v.as_arr()).map(|a| {
                            a.iter().filter_map(|x| x.as_str().map(str::to_string)).collect()
                        }).unwrap_or_default();
                        sess.messages.push(StoredMessage {
                            id: j.get("id").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                            role: j.get("role").and_then(|v| v.as_str()).unwrap_or("user").to_string(),
                            content: j.get("content").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                            reasoning: j.get("reasoning").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                            tool_name: j.get("tool_name").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                            tool_call_id: j.get("tool_call_id").and_then(|v| v.as_str()).unwrap_or("").to_string(),
                            attachments: atts,
                            step_index: j.get("step_index").and_then(|v| v.as_i64()).map(|n| n as usize),
                            timestamp_ms: j.get("timestamp_ms").and_then(|v| v.as_i64()).unwrap_or(0) as u64,
                        });
                    }
                }
                _ => {}
            }
        }
        if let Some(sess) = s {
            g.sessions.insert(sess.id.clone(), sess);
        }
    }
}

pub fn session_to_json(s: &Session) -> Json {
    let mut o = Json::obj();
    o.set("id", Json::Str(s.id.clone()));
    o.set("title", Json::Str(s.title.clone()));
    o.set("archived", Json::Bool(s.archived));
    o.set("pinned", Json::Bool(s.pinned));
    o.set("created_ms", Json::Num(s.created_ms as f64));
    o.set("updated_ms", Json::Num(s.updated_ms as f64));
    let msgs: Vec<Json> = s.messages.iter().map(|m| {
        let mut mj = Json::obj();
        mj.set("id", Json::Str(m.id.clone()));
        mj.set("role", Json::Str(m.role.clone()));
        mj.set("content", Json::Str(m.content.clone()));
        mj.set("reasoning", Json::Str(m.reasoning.clone()));
        mj.set("tool_name", Json::Str(m.tool_name.clone()));
        mj.set("tool_call_id", Json::Str(m.tool_call_id.clone()));
        mj.set("attachments", Json::Arr(m.attachments.iter().map(|a| Json::Str(a.clone())).collect()));
        if let Some(si) = m.step_index { mj.set("step_index", Json::Num(si as f64)); }
        mj.set("timestamp_ms", Json::Num(m.timestamp_ms as f64));
        mj
    }).collect();
    o.set("messages", Json::Arr(msgs));
    o
}
