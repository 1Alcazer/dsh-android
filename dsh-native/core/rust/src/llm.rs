//! DSH 0.2.3-alpha.3 Agent Loop + DeepSeek Account PKCE OAuth + Dual Anthropic/OpenAI SSE Streaming + Multimodal Attachments.

use crate::cow;
use crate::jit;
use crate::json::Json;
use crate::storage::{self, StoredMessage};
use crate::tls_bridge;
use crate::tools;
use crate::uploads;
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

extern "C" {
    fn zig_sha256(ptr: *const u8, len: usize, out32: *mut u8);
    fn zig_simd_find_char(ptr: *const u8, len: usize, needle: u8) -> isize;
}

pub type EventSink = Box<dyn Fn(&str, &str) + Send + Sync>;

static EVENT_SINKS: OnceLock<Mutex<Vec<EventSink>>> = OnceLock::new();
static CANCEL_FLAG: AtomicBool = AtomicBool::new(false);
static RUNNING_FLAG: AtomicBool = AtomicBool::new(false);

pub fn add_event_sink(sink: EventSink) {
    let cell = EVENT_SINKS.get_or_init(|| Mutex::new(Vec::new()));
    if let Ok(mut g) = cell.lock() {
        g.push(sink);
    }
}

pub fn emit_event(kind: &str, payload: &str) {
    if let Some(cell) = EVENT_SINKS.get() {
        if let Ok(g) = cell.lock() {
            for s in g.iter() {
                s(kind, payload);
            }
        }
    }
}

pub fn cancel_current_turn() {
    CANCEL_FLAG.store(true, Ordering::SeqCst);
}

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

fn random_bytes_32() -> [u8; 32] {
    let mut buf = [0u8; 32];
    if let Ok(mut f) = std::fs::File::open("/dev/urandom") {
        use std::io::Read;
        let _ = f.read_exact(&mut buf);
    } else {
        let t = now_ms();
        for (i, b) in buf.iter_mut().enumerate() {
            *b = ((t >> ((i % 8) * 8)) ^ (i as u64 * 73)) as u8;
        }
    }
    buf
}

// ==================== DeepSeek Account OAuth PKCE (0.2.3-alpha.3 Protocol) ====================

pub fn begin_deepseek_oauth(local_origin: &str) -> Result<Json, String> {
    let verifier_raw = random_bytes_32();
    let state_raw = random_bytes_32();
    let verifier = uploads::encode_base64url(&verifier_raw);
    let state = uploads::encode_base64url(&state_raw);
    let mut chal_hash = [0u8; 32];
    unsafe { zig_sha256(verifier.as_ptr(), verifier.len(), chal_hash.as_mut_ptr()); }
    let challenge = uploads::encode_base64url(&chal_hash);
    let redirect_uri = format!("{}/oauth/callback", local_origin.trim_end_matches('/'));

    let mut body = Json::obj();
    body.set("code_challenge", Json::Str(challenge));
    body.set("code_challenge_method", Json::Str("S256".into()));
    body.set("state", Json::Str(state.clone()));
    body.set("redirect_uri", Json::Str(redirect_uri.clone()));
    body.set("locale", Json::Str("en_US".into()));
    body.set("login_source", Json::Str("web".into()));

    let mut hdrs = BTreeMap::new();
    hdrs.insert("Content-Type".into(), "application/json".into());
    hdrs.insert("x-client-platform".into(), "web".into());
    hdrs.insert("x-client-version".into(), "0.2.3-alpha.3".into());
    hdrs.insert("x-client-locale".into(), "en_US".into());

    let resp = tls_bridge::http_request(
        "POST",
        "https://platform.deepseek.com/auth-api/v0/dsh/auth_init",
        &hdrs,
        body.to_json().as_bytes(),
        false,
        None,
    )?;

    let text = String::from_utf8_lossy(&resp.body);
    let j = Json::parse(&text).map_err(|_| format!("Invalid auth_init JSON (HTTP {}): {}", resp.status, text))?;
    let biz = j.get("data").and_then(|d| d.get("biz_data")).unwrap_or(&j);
    let auth_url = biz.get("authorize_url").and_then(|v| v.as_str())
        .ok_or_else(|| format!("auth_init failed (HTTP {}): {}", resp.status, text))?;

    if let Ok(mut g) = storage::store().lock() {
        g.pkce_pending = Some((state, verifier, redirect_uri));
    }

    let mut out = Json::obj();
    out.set("ok", Json::Bool(true));
    out.set("authorize_url", Json::Str(auth_url.to_string()));
    Ok(out)
}

pub fn finish_deepseek_oauth(code: &str, state_in: &str) -> Result<String, String> {
    let (expected_state, verifier, redirect_uri) = {
        let mut g = storage::store().lock().map_err(|_| "lock")?;
        g.pkce_pending.take().ok_or("No pending OAuth attempt")?
    };
    if expected_state != state_in {
        return Err("OAuth state mismatch".into());
    }
    let dev_uuid_bytes = random_bytes_32();
    let dev_id = format!(
        "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-4{:01x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
        dev_uuid_bytes[0], dev_uuid_bytes[1], dev_uuid_bytes[2], dev_uuid_bytes[3],
        dev_uuid_bytes[4], dev_uuid_bytes[5], dev_uuid_bytes[6] & 0x0f, dev_uuid_bytes[7],
        (dev_uuid_bytes[8] & 0x3f) | 0x80, dev_uuid_bytes[9],
        dev_uuid_bytes[10], dev_uuid_bytes[11], dev_uuid_bytes[12], dev_uuid_bytes[13], dev_uuid_bytes[14], dev_uuid_bytes[15],
    );

    let mut body = Json::obj();
    body.set("code", Json::Str(code.into()));
    body.set("code_verifier", Json::Str(verifier));
    body.set("redirect_uri", Json::Str(redirect_uri));
    body.set("device_id", Json::Str(dev_id));
    body.set("device_model", Json::Str("linux-arm64-android".into()));
    body.set("os_version", Json::Str("Android".into()));

    let mut hdrs = BTreeMap::new();
    hdrs.insert("Content-Type".into(), "application/json".into());
    hdrs.insert("x-client-platform".into(), "web".into());
    hdrs.insert("x-client-version".into(), "0.2.3-alpha.3".into());

    let resp = tls_bridge::http_request(
        "POST",
        "https://platform.deepseek.com/auth-api/v0/dsh/auth_exchange",
        &hdrs,
        body.to_json().as_bytes(),
        false,
        None,
    )?;
    let text = String::from_utf8_lossy(&resp.body);
    let j = Json::parse(&text).map_err(|_| format!("Bad auth_exchange JSON: {}", text))?;
    let biz = j.get("data").and_then(|d| d.get("biz_data")).unwrap_or(&j);
    let token = biz.get("token").and_then(|v| v.as_str())
        .ok_or_else(|| format!("auth_exchange failed: {}", text))?;

    if let Ok(mut g) = storage::store().lock() {
        g.config.account_token = token.to_string();
        g.config.provider = "deepseek-account".into();
        g.config.protocol = "anthropic".into();
        g.config.base_url = "https://api.deepseek.com/anthropic".into();
        if g.config.model.is_empty() { g.config.model = "deepseek-flash".into(); }
        storage::save_config_locked(&g);
    }
    Ok(biz.get("authorized_url").and_then(|v| v.as_str()).unwrap_or("").to_string())
}

// ==================== Multi-Turn Agent Execution Loop ====================

pub fn run_user_prompt(session_id: &str, prompt: &str, attachment_ids: Vec<String>) {
    if RUNNING_FLAG.swap(true, Ordering::SeqCst) {
        emit_event("error", "An agent turn is already running.");
        return;
    }
    CANCEL_FLAG.store(false, Ordering::SeqCst);

    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        execute_turn_loop(session_id, prompt, attachment_ids);
    }));
    RUNNING_FLAG.store(false, Ordering::SeqCst);
    if result.is_err() {
        emit_event("error", "Internal agent error recovered cleanly.");
    }
    emit_event("turn_complete", "{}");
}

fn execute_turn_loop(session_id: &str, prompt: &str, attachment_ids: Vec<String>) {
    let (workspace, cfg) = {
        let g = storage::store().lock().unwrap();
        (g.workspace_dir.to_string_lossy().into_owned(), g.config.clone())
    };

    // Snapshot StepWorld baseline before any user prompt runs
    let _ = cow::begin_world_step(&workspace, None, &format!("prompt:{}", prompt.chars().take(28).collect::<String>()), "prompt", "");

    // Enrich prompt with non-image attachment text & metadata
    let mut enriched_prompt = prompt.to_string();
    let mut attached_images: Vec<(String, String, Vec<u8>)> = Vec::new();
    if let Ok(up_store) = uploads::store().lock() {
        for aid in &attachment_ids {
            if let Some(att) = up_store.items.get(aid) {
                if att.is_image {
                    if let Ok(bytes) = std::fs::read(&att.stored_path) {
                        attached_images.push((att.media_type.clone(), att.name.clone(), bytes));
                    }
                    enriched_prompt.push_str(&format!("\n[Attached image: {} ({}x{}, {})]", att.name, att.width, att.height, att.stored_path.display()));
                } else {
                    let snippet = if att.is_text {
                        std::fs::read_to_string(&att.stored_path).unwrap_or_else(|_| att.text_preview.clone())
                    } else {
                        format!("Binary file {} ({} bytes) saved at {}", att.media_type, att.size, att.stored_path.display())
                    };
                    enriched_prompt.push_str(&format!("\n\n[Uploaded File `{}` ({} bytes, path `{}`)]\n```\n{}\n```",
                        att.name, att.size, att.stored_path.display(), snippet.chars().take(12000).collect::<String>()));
                }
            }
        }
    }

    storage::append_message(session_id, StoredMessage {
        id: format!("m_{}", now_ms()),
        role: "user".into(),
        content: enriched_prompt.clone(),
        reasoning: String::new(),
        tool_name: String::new(),
        tool_call_id: String::new(),
        attachments: attachment_ids.clone(),
        step_index: Some(cow::state().lock().map(|g| g.timeline.len().saturating_sub(1)).unwrap_or(0)),
        timestamp_ms: now_ms(),
    });

    // Offline Demo Mode OR missing credential helper: execute real local tools cleanly
    let use_demo = cfg.demo_mode || prompt.starts_with("/demo")
        || (cfg.api_key.is_empty() && cfg.account_token.is_empty());

    if use_demo {
        run_offline_demo(&workspace, session_id, prompt, &enriched_prompt);
        return;
    }

    // Build full multi-turn agent loop up to 24 rounds
    let max_rounds = 24usize;
    let mut loop_messages: Vec<(String, String, Option<Vec<(String, String, String)>>)> = Vec::new();
    // (role, text, optional tool_calls: [(id, name, args_json)])
    if let Ok(g) = storage::store().lock() {
        if let Some(s) = g.sessions.get(session_id) {
            for m in s.messages.iter().rev().take(24).collect::<Vec<_>>().into_iter().rev() {
                if m.role == "user" || m.role == "assistant" {
                    loop_messages.push((m.role.clone(), m.content.clone(), None));
                }
            }
        }
    }
    if loop_messages.is_empty() {
        loop_messages.push(("user".into(), enriched_prompt.clone(), None));
    }

    for _round in 0..max_rounds {
        if CANCEL_FLAG.load(Ordering::SeqCst) {
            emit_event("stream_token", "\n[Cancelled by user]");
            break;
        }
        let resp = if cfg.protocol == "anthropic" {
            call_anthropic_stream(&cfg, &workspace, &loop_messages, &attached_images)
        } else {
            call_openai_stream(&cfg, &workspace, &loop_messages, &attached_images)
        };

        let Ok(turn) = resp else {
            let err = resp.err().unwrap_or_default();
            emit_event("error", &err);
            storage::append_message(session_id, StoredMessage {
                id: format!("m_{}", now_ms()),
                role: "assistant".into(),
                content: format!("Error: {}", err),
                reasoning: String::new(),
                tool_name: String::new(),
                tool_call_id: String::new(),
                attachments: Vec::new(),
                step_index: None,
                timestamp_ms: now_ms(),
            });
            break;
        };

        storage::append_message(session_id, StoredMessage {
            id: format!("m_{}", now_ms()),
            role: "assistant".into(),
            content: turn.text.clone(),
            reasoning: turn.reasoning.clone(),
            tool_name: String::new(),
            tool_call_id: String::new(),
            attachments: Vec::new(),
            step_index: Some(cow::state().lock().map(|g| g.timeline.len().saturating_sub(1)).unwrap_or(0)),
            timestamp_ms: now_ms(),
        });

        if turn.tool_calls.is_empty() {
            break;
        }

        loop_messages.push(("assistant".into(), turn.text, Some(turn.tool_calls.clone())));

        let mut tool_summary_for_next = String::new();
        for (tid, tname, targs) in &turn.tool_calls {
            if CANCEL_FLAG.load(Ordering::SeqCst) { break; }
            emit_event("tool_start", &format!("{{\"id\":\"{}\",\"name\":\"{}\"}}", tid, tname));
            let (rc, output) = tools::dispatch_tool(&workspace, tname, targs, true);
            let mut ev = Json::obj();
            ev.set("id", Json::Str(tid.clone()));
            ev.set("name", Json::Str(tname.clone()));
            ev.set("exit_code", Json::Num(rc as f64));
            ev.set("output", Json::Str(output.chars().take(4000).collect()));
            emit_event("tool_result", &ev.to_json());
            emit_event("cow_update", &cow::snapshot_timeline_json().to_json());
            emit_event("jit_update", &jit::jit_status_json().to_json());

            storage::append_message(session_id, StoredMessage {
                id: format!("t_{}", now_ms()),
                role: "tool".into(),
                content: output.clone(),
                reasoning: String::new(),
                tool_name: tname.clone(),
                tool_call_id: tid.clone(),
                attachments: Vec::new(),
                step_index: Some(cow::state().lock().map(|g| g.timeline.len().saturating_sub(1)).unwrap_or(0)),
                timestamp_ms: now_ms(),
            });

            tool_summary_for_next.push_str(&format!("[Tool Result {} (id={}, exit={})]\n{}\n\n", tname, tid, rc, output));
        }
        loop_messages.push(("user".into(), tool_summary_for_next, None));
    }
}

fn run_offline_demo(workspace: &str, session_id: &str, raw_prompt: &str, enriched: &str) {
    let cmd = raw_prompt.strip_prefix("/demo").map(str::trim).filter(|s| !s.is_empty());
    let (tool_name, args_json) = if let Some(c) = cmd {
        ("bash", format!("{{\"command\":{}}}", Json::Str(c.into()).to_json()))
    } else if raw_prompt.to_lowercase().contains("speculate") {
        ("cow_speculate", r#"{"branches":["echo 'impl A' > spec.txt && false","echo 'impl B' > spec.txt && true"],"verify_cmd":"grep -q 'impl B' spec.txt"}"#.into())
    } else if raw_prompt.to_lowercase().contains("recon") || raw_prompt.to_lowercase().contains("workspace") {
        ("project_recon", r#"{"max_entries":40}"#.into())
    } else {
        ("bash", r#"{"command":"uname -a && id && free -m"}"#.into())
    };

    emit_event("reasoning_token", "Running in Native Offline Kernel Mode (zero LLM tokens used). Dispatching direct ARM64 Hybrid C++/Zig/Rust execution...");
    emit_event("tool_start", &format!("{{\"id\":\"demo_1\",\"name\":\"{}\"}}", tool_name));
    let (rc, out) = tools::dispatch_tool(workspace, tool_name, &args_json, true);

    let mut ev = Json::obj();
    ev.set("id", Json::Str("demo_1".into()));
    ev.set("name", Json::Str(tool_name.into()));
    ev.set("exit_code", Json::Num(rc as f64));
    ev.set("output", Json::Str(out.clone()));
    emit_event("tool_result", &ev.to_json());
    emit_event("cow_update", &cow::snapshot_timeline_json().to_json());
    emit_event("jit_update", &jit::jit_status_json().to_json());

    let reply = format!(
        "Executed `{}` natively inside CoW StepWorld (exit `{}`):\n\n```\n{}\n```\n\nPrompt received ({} chars). Configure a DeepSeek API key or sign in with your DeepSeek Account in Settings to enable cloud V4.1-Flash / V4-Pro reasoning.",
        tool_name, rc, out.trim(), enriched.len()
    );
    emit_event("stream_token", &reply);
    storage::append_message(session_id, StoredMessage {
        id: format!("m_{}", now_ms()),
        role: "assistant".into(),
        content: reply,
        reasoning: "Native Offline Kernel".into(),
        tool_name: String::new(),
        tool_call_id: String::new(),
        attachments: Vec::new(),
        step_index: Some(cow::state().lock().map(|g| g.timeline.len().saturating_sub(1)).unwrap_or(0)),
        timestamp_ms: now_ms(),
    });
}

struct LlmTurnResult {
    text: String,
    reasoning: String,
    tool_calls: Vec<(String, String, String)>,
}

fn system_prompt_for(workspace: &str) -> String {
    format!(
        "You are DeepSeek Harness Native (DSH 0.2.3 Hybrid Rust+Zig+C++ ARM64).\n\
         Workspace: {}\n\
         - Prefer `batch_exec`, `project_recon`, `str_replace_editor`, and `grep` to minimize round-trips.\n\
         - You have Transactional Reality Copy-on-Write tools (`cow_speculate` for 4-way parallel branch testing, `cow_timetravel` to rewind & replay) and `wasm_jit_run`.\n",
        workspace
    )
}

fn call_anthropic_stream(
    cfg: &storage::HarnessConfig,
    workspace: &str,
    msgs: &[(String, String, Option<Vec<(String, String, String)>>)],
    images: &[(String, String, Vec<u8>)],
) -> Result<LlmTurnResult, String> {
    let url = format!("{}/v1/messages", cfg.base_url.trim_end_matches('/'));
    let mut body = Json::obj();
    body.set("model", Json::Str(cfg.model.clone()));
    body.set("max_tokens", Json::Num(cfg.max_tokens as f64));
    body.set("stream", Json::Bool(true));
    body.set("system", Json::Str(system_prompt_for(workspace)));
    body.set("tools", Json::Arr(tools::tool_schemas_json("anthropic")));
    if cfg.thinking_effort != "off" {
        let mut th = Json::obj();
        th.set("type", Json::Str("enabled".into()));
        th.set("budget_tokens", Json::Num(if cfg.thinking_effort == "high" { 8192.0 } else { 2048.0 }));
        body.set("thinking", th);
    }

    let mut json_msgs = Vec::new();
    for (idx, (role, content, _)) in msgs.iter().enumerate() {
        let mut m = Json::obj();
        m.set("role", Json::Str(role.clone()));
        if idx == msgs.len() - 1 && role == "user" && !images.is_empty() {
            let mut blocks = Vec::new();
            for (mime, _name, raw) in images {
                let mut src = Json::obj();
                src.set("type", Json::Str("base64".into()));
                src.set("media_type", Json::Str(mime.clone()));
                src.set("data", Json::Str(uploads::encode_base64(raw)));
                let mut blk = Json::obj();
                blk.set("type", Json::Str("image".into()));
                blk.set("source", src);
                blocks.push(blk);
            }
            let mut txt_blk = Json::obj();
            txt_blk.set("type", Json::Str("text".into()));
            txt_blk.set("text", Json::Str(content.clone()));
            blocks.push(txt_blk);
            m.set("content", Json::Arr(blocks));
        } else {
            m.set("content", Json::Str(content.clone()));
        }
        json_msgs.push(m);
    }
    body.set("messages", Json::Arr(json_msgs));

    let mut hdrs = BTreeMap::new();
    hdrs.insert("Content-Type".into(), "application/json".into());
    hdrs.insert("Accept".into(), "text/event-stream".into());
    hdrs.insert("anthropic-version".into(), "2023-06-01".into());
    hdrs.insert("x-deepseek-harness-user-id".into(), "android-arm64-native".into());
    if cfg.provider == "deepseek-account" && !cfg.account_token.is_empty() {
        hdrs.insert("x-dsh-auth-token".into(), cfg.account_token.clone());
    } else if !cfg.api_key.is_empty() {
        hdrs.insert("x-api-key".into(), cfg.api_key.clone());
        hdrs.insert("Authorization".into(), format!("Bearer {}", cfg.api_key));
    }

    let mut sse_buf = Vec::<u8>::new();
    let mut text_out = String::new();
    let mut reason_out = String::new();
    let mut cur_tools: BTreeMap<i64, (String, String, String)> = BTreeMap::new();

    let mut parser = |chunk: &[u8]| {
        sse_buf.extend_from_slice(chunk);
        loop {
            let pos = unsafe { zig_simd_find_char(sse_buf.as_ptr(), sse_buf.len(), b'\n') };
            if pos < 0 { break; }
            let line_bytes: Vec<u8> = sse_buf.drain(0..=(pos as usize)).collect();
            let line = String::from_utf8_lossy(&line_bytes);
            let trimmed = line.trim();
            if let Some(data_str) = trimmed.strip_prefix("data:") {
                let d = data_str.trim();
                if d == "[DONE]" || d.is_empty() { continue; }
                if let Ok(ev) = Json::parse(d) {
                    match ev.get("type").and_then(|v| v.as_str()) {
                        Some("content_block_start") => {
                            let idx = ev.get("index").and_then(|v| v.as_i64()).unwrap_or(0);
                            if let Some(cb) = ev.get("content_block") {
                                if cb.get("type").and_then(|v| v.as_str()) == Some("tool_use") {
                                    let id = cb.get("id").and_then(|v| v.as_str()).unwrap_or("call_0").to_string();
                                    let name = cb.get("name").and_then(|v| v.as_str()).unwrap_or("").to_string();
                                    cur_tools.insert(idx, (id, name, String::new()));
                                }
                            }
                        }
                        Some("content_block_delta") => {
                            let idx = ev.get("index").and_then(|v| v.as_i64()).unwrap_or(0);
                            if let Some(delta) = ev.get("delta") {
                                match delta.get("type").and_then(|v| v.as_str()) {
                                    Some("text_delta") => {
                                        if let Some(t) = delta.get("text").and_then(|v| v.as_str()) {
                                            text_out.push_str(t);
                                            emit_event("stream_token", t);
                                        }
                                    }
                                    Some("thinking_delta") => {
                                        if let Some(t) = delta.get("thinking").and_then(|v| v.as_str()) {
                                            reason_out.push_str(t);
                                            emit_event("reasoning_token", t);
                                        }
                                    }
                                    Some("input_json_delta") => {
                                        if let Some(p) = delta.get("partial_json").and_then(|v| v.as_str()) {
                                            if let Some(entry) = cur_tools.get_mut(&idx) {
                                                entry.2.push_str(p);
                                            }
                                        }
                                    }
                                    _ => {}
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
        }
    };

    let resp = tls_bridge::http_request("POST", &url, &hdrs, body.to_json().as_bytes(), false, Some(&mut parser))?;
    if resp.status >= 400 {
        return Err(format!("HTTP {} from {}: {}", resp.status, url, String::from_utf8_lossy(&resp.body)));
    }
    let tool_calls = cur_tools.into_values()
        .map(|(id, n, a)| (id, n, if a.trim().is_empty() { "{}".into() } else { a }))
        .collect();
    Ok(LlmTurnResult { text: text_out, reasoning: reason_out, tool_calls })
}

fn call_openai_stream(
    cfg: &storage::HarnessConfig,
    workspace: &str,
    msgs: &[(String, String, Option<Vec<(String, String, String)>>)],
    _images: &[(String, String, Vec<u8>)],
) -> Result<LlmTurnResult, String> {
    let base = cfg.base_url.trim_end_matches('/');
    let url = if base.ends_with("/chat/completions") { base.to_string() } else { format!("{}/chat/completions", base) };

    let mut body = Json::obj();
    body.set("model", Json::Str(cfg.model.clone()));
    body.set("max_tokens", Json::Num(cfg.max_tokens as f64));
    body.set("stream", Json::Bool(true));
    body.set("tools", Json::Arr(tools::tool_schemas_json("openai")));

    let mut json_msgs = Vec::new();
    let mut sys = Json::obj();
    sys.set("role", Json::Str("system".into()));
    sys.set("content", Json::Str(system_prompt_for(workspace)));
    json_msgs.push(sys);

    for (role, content, _) in msgs {
        let mut m = Json::obj();
        m.set("role", Json::Str(role.clone()));
        m.set("content", Json::Str(content.clone()));
        json_msgs.push(m);
    }
    body.set("messages", Json::Arr(json_msgs));

    let mut hdrs = BTreeMap::new();
    hdrs.insert("Content-Type".into(), "application/json".into());
    hdrs.insert("Accept".into(), "text/event-stream".into());
    if cfg.provider == "deepseek-account" && !cfg.account_token.is_empty() {
        hdrs.insert("x-dsh-auth-token".into(), cfg.account_token.clone());
    } else if !cfg.api_key.is_empty() {
        hdrs.insert("Authorization".into(), format!("Bearer {}", cfg.api_key));
    }

    let mut sse_buf = Vec::<u8>::new();
    let mut text_out = String::new();
    let mut reason_out = String::new();
    let mut cur_tools: BTreeMap<i64, (String, String, String)> = BTreeMap::new();

    let mut parser = |chunk: &[u8]| {
        sse_buf.extend_from_slice(chunk);
        loop {
            let pos = unsafe { zig_simd_find_char(sse_buf.as_ptr(), sse_buf.len(), b'\n') };
            if pos < 0 { break; }
            let line_bytes: Vec<u8> = sse_buf.drain(0..=(pos as usize)).collect();
            let line = String::from_utf8_lossy(&line_bytes);
            let trimmed = line.trim();
            if let Some(data_str) = trimmed.strip_prefix("data:") {
                let d = data_str.trim();
                if d == "[DONE]" || d.is_empty() { continue; }
                if let Ok(ev) = Json::parse(d) {
                    if let Some(choices) = ev.get("choices").and_then(|v| v.as_arr()) {
                        if let Some(c0) = choices.first() {
                            if let Some(delta) = c0.get("delta") {
                                if let Some(rc) = delta.get("reasoning_content").and_then(|v| v.as_str()) {
                                    reason_out.push_str(rc);
                                    emit_event("reasoning_token", rc);
                                }
                                if let Some(c) = delta.get("content").and_then(|v| v.as_str()) {
                                    text_out.push_str(c);
                                    emit_event("stream_token", c);
                                }
                                if let Some(tcs) = delta.get("tool_calls").and_then(|v| v.as_arr()) {
                                    for tc in tcs {
                                        let idx = tc.get("index").and_then(|v| v.as_i64()).unwrap_or(0);
                                        let entry = cur_tools.entry(idx).or_insert_with(|| (format!("call_{}", idx), String::new(), String::new()));
                                        if let Some(id) = tc.get("id").and_then(|v| v.as_str()) { if !id.is_empty() { entry.0 = id.into(); } }
                                        if let Some(f) = tc.get("function") {
                                            if let Some(n) = f.get("name").and_then(|v| v.as_str()) { entry.1.push_str(n); }
                                            if let Some(a) = f.get("arguments").and_then(|v| v.as_str()) { entry.2.push_str(a); }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    };

    let resp = tls_bridge::http_request("POST", &url, &hdrs, body.to_json().as_bytes(), false, Some(&mut parser))?;
    if resp.status >= 400 {
        return Err(format!("HTTP {} from {}: {}", resp.status, url, String::from_utf8_lossy(&resp.body)));
    }
    let tool_calls = cur_tools.into_values()
        .map(|(id, n, a)| (id, n, if a.trim().is_empty() { "{}".into() } else { a }))
        .collect();
    Ok(LlmTurnResult { text: text_out, reasoning: reason_out, tool_calls })
}
