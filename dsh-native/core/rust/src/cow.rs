//! "Every Step Is a Copy-on-Write World" (Transactional Reality)
//! Wraps C++ CAS/FICLONE CoW filesystem + 2PC HTTP Staging Outbox + 4-Way Speculative Branching + Time-Travel Replay.

use crate::json::Json;
use std::collections::BTreeMap;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int};
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

extern "C" {
    fn cow_world_begin(
        workspace: *const c_char,
        world_id: *const c_char,
        parent_step: i32,
        db_path: *const c_char,
        out_json: *mut c_char,
        out_cap: i32,
    ) -> i32;
    fn cow_world_restore(
        workspace: *const c_char,
        world_id: *const c_char,
        db_path: *const c_char,
        out_json: *mut c_char,
        out_cap: i32,
    ) -> i32;
    fn cow_world_diff(
        workspace: *const c_char,
        world_id: *const c_char,
        out_json: *mut c_char,
        out_cap: i32,
    ) -> i32;
    fn cow_speculate_parallel(
        workspace: *const c_char,
        branch_cmds: *const *const c_char,
        branch_count: i32,
        verify_cmd: *const c_char,
        timeout_ms: i32,
        out_json: *mut c_char,
        out_cap: i32,
    ) -> i32;
    fn cow_world_prune(workspace: *const c_char, keep_latest: i32) -> i32;
}

#[derive(Clone, Debug)]
pub struct StagedApiMutation {
    pub tx_id: String,
    pub world_id: String,
    pub method: String,
    pub url: String,
    pub headers: BTreeMap<String, String>,
    pub body: String,
    pub status: String, // "staged" | "committed" | "discarded"
    pub created_ms: u64,
}

#[derive(Clone, Debug)]
pub struct StepWorldRecord {
    pub step_index: usize,
    pub world_id: String,
    pub parent_step: i32,
    pub label: String,
    pub tool_name: String,
    pub tool_output: String,
    pub user_hint: String,
    pub meta_json: String,
    pub timestamp_ms: u64,
}

pub struct TransactionalState {
    pub timeline: Vec<StepWorldRecord>,
    pub outbox: Vec<StagedApiMutation>,
    pub staging_proxy_enabled: bool,
    pub active_world_id: String,
}

static STATE: OnceLock<Mutex<TransactionalState>> = OnceLock::new();

pub fn state() -> &'static Mutex<TransactionalState> {
    STATE.get_or_init(|| {
        Mutex::new(TransactionalState {
            timeline: Vec::new(),
            outbox: Vec::new(),
            staging_proxy_enabled: true,
            active_world_id: "w_0".to_string(),
        })
    })
}

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

pub fn cbuf_to_string(buf: &[c_char]) -> String {
    let bytes = unsafe { CStr::from_ptr(buf.as_ptr()).to_bytes() };
    String::from_utf8_lossy(bytes).into_owned()
}

pub fn begin_world_step(
    workspace: &str,
    db_path: Option<&str>,
    label: &str,
    tool_name: &str,
    tool_output: &str,
) -> Result<StepWorldRecord, String> {
    let mut guard = state().lock().map_err(|_| "lock poisoned")?;
    let step_idx = guard.timeline.len();
    let parent = if step_idx == 0 { -1 } else { (step_idx - 1) as i32 };
    let world_id = format!("w_{}_{}", step_idx, now_ms());

    let c_ws = CString::new(workspace).map_err(|_| "bad workspace")?;
    let c_wid = CString::new(world_id.as_str()).map_err(|_| "bad world_id")?;
    let c_db = db_path.and_then(|s| CString::new(s).ok());
    let db_ptr = c_db.as_ref().map(|c| c.as_ptr()).unwrap_or(std::ptr::null());
    let mut out = vec![0 as c_char; 8192];

    let rc = unsafe {
        cow_world_begin(c_ws.as_ptr(), c_wid.as_ptr(), parent, db_ptr, out.as_mut_ptr(), out.len() as i32)
    };
    if rc != 0 {
        return Err(format!("cow_world_begin failed rc={}", rc));
    }
    let meta_json = cbuf_to_string(&out);

    let rec = StepWorldRecord {
        step_index: step_idx,
        world_id: world_id.clone(),
        parent_step: parent,
        label: label.to_string(),
        tool_name: tool_name.to_string(),
        tool_output: tool_output.chars().take(4096).collect(),
        user_hint: String::new(),
        meta_json,
        timestamp_ms: now_ms(),
    };
    guard.active_world_id = world_id;
    guard.timeline.push(rec.clone());
    drop(guard);

    // Prune very old snapshots (> 40) to preserve mobile storage
    unsafe { cow_world_prune(c_ws.as_ptr(), 40); }
    Ok(rec)
}

pub fn restore_world(workspace: &str, world_id: &str, db_path: Option<&str>) -> Result<String, String> {
    let c_ws = CString::new(workspace).map_err(|_| "bad ws")?;
    let c_wid = CString::new(world_id).map_err(|_| "bad wid")?;
    let c_db = db_path.and_then(|s| CString::new(s).ok());
    let db_ptr = c_db.as_ref().map(|c| c.as_ptr()).unwrap_or(std::ptr::null());
    let mut out = vec![0 as c_char; 8192];

    let rc = unsafe {
        cow_world_restore(c_ws.as_ptr(), c_wid.as_ptr(), db_ptr, out.as_mut_ptr(), out.len() as i32)
    };
    let txt = cbuf_to_string(&out);
    if rc != 0 {
        return Err(format!("restore failed: {}", txt));
    }
    Ok(txt)
}

pub fn diff_world(workspace: &str, world_id: &str) -> Result<String, String> {
    let c_ws = CString::new(workspace).map_err(|_| "bad ws")?;
    let c_wid = CString::new(world_id).map_err(|_| "bad wid")?;
    let mut out = vec![0 as c_char; 32768];
    let rc = unsafe { cow_world_diff(c_ws.as_ptr(), c_wid.as_ptr(), out.as_mut_ptr(), out.len() as i32) };
    let txt = cbuf_to_string(&out);
    if rc != 0 { return Err(txt); }
    Ok(txt)
}

pub fn speculate_branches(
    workspace: &str,
    cmds: &[String],
    verify_cmd: &str,
    timeout_ms: i32,
) -> Result<String, String> {
    if cmds.is_empty() { return Err("no branches supplied".into()); }
    let n = cmds.len().min(4);
    let c_ws = CString::new(workspace).map_err(|_| "bad ws")?;
    let c_ver = CString::new(verify_cmd).map_err(|_| "bad verify")?;
    let c_cmds: Vec<CString> = cmds.iter().take(n).filter_map(|s| CString::new(s.as_str()).ok()).collect();
    let ptrs: Vec<*const c_char> = c_cmds.iter().map(|s| s.as_ptr()).collect();
    let mut out = vec![0 as c_char; 32768];

    let _winner = unsafe {
        cow_speculate_parallel(
            c_ws.as_ptr(),
            ptrs.as_ptr(),
            ptrs.len() as c_int,
            c_ver.as_ptr(),
            timeout_ms,
            out.as_mut_ptr(),
            out.len() as i32,
        )
    };
    Ok(cbuf_to_string(&out))
}

pub fn stage_mutation(world_id: &str, method: &str, url: &str, headers: BTreeMap<String, String>, body: &str) -> StagedApiMutation {
    let tx_id = format!("tx2pc_{}_{}", now_ms(), url.len());
    let rec = StagedApiMutation {
        tx_id,
        world_id: world_id.to_string(),
        method: method.to_uppercase(),
        url: url.to_string(),
        headers,
        body: body.to_string(),
        status: "staged".to_string(),
        created_ms: now_ms(),
    };
    if let Ok(mut g) = state().lock() {
        g.outbox.push(rec.clone());
    }
    rec
}

pub fn time_travel_to(
    workspace: &str,
    step_index: usize,
    patched_tool_output: Option<String>,
    hint: Option<String>,
) -> Result<Json, String> {
    let (wid, truncated_step) = {
        let mut g = state().lock().map_err(|_| "lock")?;
        if step_index >= g.timeline.len() {
            return Err(format!("step {} out of range ({} steps)", step_index, g.timeline.len()));
        }
        let wid = g.timeline[step_index].world_id.clone();
        if let Some(ref p) = patched_tool_output {
            g.timeline[step_index].tool_output = p.clone();
        }
        if let Some(ref h) = hint {
            g.timeline[step_index].user_hint = h.clone();
        }
        // Discard speculative steps and outbox mutations created AFTER target step
        let cut_ms = g.timeline[step_index].timestamp_ms;
        g.timeline.truncate(step_index + 1);
        for item in g.outbox.iter_mut() {
            if item.created_ms > cut_ms && item.status == "staged" {
                item.status = "discarded".to_string();
            }
        }
        g.active_world_id = wid.clone();
        (wid, g.timeline[step_index].clone())
    };

    let db_path = crate::storage::db_path_str();
    let restore_json = restore_world(workspace, &wid, db_path.as_deref())?;
    let mut res = Json::obj();
    res.set("ok", Json::Bool(true));
    res.set("restored_step", Json::Num(step_index as f64));
    res.set("world_id", Json::Str(wid));
    res.set("label", Json::Str(truncated_step.label));
    res.set("patched_tool_output", Json::Str(truncated_step.tool_output));
    res.set("injected_hint", Json::Str(truncated_step.user_hint));
    if let Ok(rj) = Json::parse(&restore_json) {
        res.set("fs_restore", rj);
    }
    Ok(res)
}

pub fn snapshot_timeline_json() -> Json {
    let mut root = Json::obj();
    if let Ok(g) = state().lock() {
        root.set("active_world_id", Json::Str(g.active_world_id.clone()));
        root.set("staging_proxy_enabled", Json::Bool(g.staging_proxy_enabled));
        let steps: Vec<Json> = g.timeline.iter().map(|s| {
            let mut o = Json::obj();
            o.set("step_index", Json::Num(s.step_index as f64));
            o.set("world_id", Json::Str(s.world_id.clone()));
            o.set("parent_step", Json::Num(s.parent_step as f64));
            o.set("label", Json::Str(s.label.clone()));
            o.set("tool_name", Json::Str(s.tool_name.clone()));
            o.set("tool_output", Json::Str(s.tool_output.clone()));
            o.set("user_hint", Json::Str(s.user_hint.clone()));
            o.set("timestamp_ms", Json::Num(s.timestamp_ms as f64));
            if let Ok(m) = Json::parse(&s.meta_json) { o.set("meta", m); }
            o
        }).collect();
        root.set("timeline", Json::Arr(steps));
        let ob: Vec<Json> = g.outbox.iter().map(|m| {
            let mut o = Json::obj();
            o.set("tx_id", Json::Str(m.tx_id.clone()));
            o.set("world_id", Json::Str(m.world_id.clone()));
            o.set("method", Json::Str(m.method.clone()));
            o.set("url", Json::Str(m.url.clone()));
            o.set("status", Json::Str(m.status.clone()));
            o.set("body_len", Json::Num(m.body.len() as f64));
            o.set("created_ms", Json::Num(m.created_ms as f64));
            o
        }).collect();
        root.set("outbox", Json::Arr(ob));
    }
    root
}
