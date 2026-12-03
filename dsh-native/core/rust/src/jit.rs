//! "Intelligence Compiles Down to Code" (Trace-to-WASM JIT Distillation)
//! V8-inspired Tier 0 Profiler -> Tier 1 Dataflow Extractor -> Tier 2 Zig WASM Binary Compiler -> Native WASM VM + DeoptGuard.

use crate::json::Json;
use std::collections::BTreeMap;
use std::fs;
use std::os::raw::c_void;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

extern "C" {
    fn zig_wasm_compile(
        ir_ptr: *const u8,
        ir_len: usize,
        out_wasm: *mut u8,
        out_cap: usize,
    ) -> i32;

    fn zig_wasm_exec(
        wasm_ptr: *const u8,
        wasm_len: usize,
        user_ctx: *mut c_void,
        step_cb: extern "C" fn(*mut c_void, *const u8, u32, *const u8, u32) -> i32,
        assert_cb: extern "C" fn(*mut c_void, i32, i32, *const u8, u32) -> i32,
        bind_cb: extern "C" fn(*mut c_void, *const u8, u32, i32) -> i32,
        out_insns_executed: *mut u32,
        out_fail_pc: *mut u32,
    ) -> i32;

    fn zig_fnv1a64(ptr: *const u8, len: usize) -> u64;
}

#[derive(Clone, Debug)]
pub struct TraceStep {
    pub tool: String,
    pub args_json: String,
    pub assert_mode: i32, // 0 = exit_code == 0, 1 = stdout contains pat, 2 = non-empty
    pub assert_pat: String,
    pub bind_var: String,
}

#[derive(Clone, Debug)]
pub struct WasmRoutine {
    pub id: String,
    pub name: String,
    pub signature_hash: String,
    pub steps: Vec<TraceStep>,
    pub wasm_bytes: Vec<u8>,
    pub runs: u64,
    pub tokens_saved: u64,
    pub avg_us: u64,
    pub deopt_count: u64,
    pub created_ms: u64,
}

#[derive(Clone, Debug)]
pub struct DeoptEvent {
    pub routine_id: String,
    pub step_index: i32,
    pub wasm_pc: u32,
    pub reason: String,
    pub actual_output: String,
    pub timestamp_ms: u64,
}

#[derive(Clone, Debug)]
pub struct HotPattern {
    pub sig: String,
    pub summary: String,
    pub steps: Vec<TraceStep>,
    pub hits: u32,
    pub compiled_id: Option<String>,
}

pub struct JitState {
    pub recent_calls: Vec<TraceStep>,
    pub hot_patterns: BTreeMap<String, HotPattern>,
    pub routines: BTreeMap<String, WasmRoutine>,
    pub deopt_log: Vec<DeoptEvent>,
    pub store_dir: PathBuf,
}

static JIT: OnceLock<Mutex<JitState>> = OnceLock::new();

pub fn jit() -> &'static Mutex<JitState> {
    JIT.get_or_init(|| {
        Mutex::new(JitState {
            recent_calls: Vec::new(),
            hot_patterns: BTreeMap::new(),
            routines: BTreeMap::new(),
            deopt_log: Vec::new(),
            store_dir: PathBuf::from("/tmp/dsh_jit"),
        })
    })
}

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

pub fn init_jit_dir(dir: &Path) {
    let _ = fs::create_dir_all(dir);
    if let Ok(mut g) = jit().lock() {
        g.store_dir = dir.to_path_buf();
    }
}

/// Tier 0 Profiler: records executed tool step, extracts 2..4 step recurring sub-loops,
/// and auto-distills hot repeated workflows at >= 2 hits into genuine compiled WASM.
pub fn profile_tool_call(tool: &str, args_json: &str, exit_code: i32, stdout: &str) -> Option<String> {
    if tool == "wasm_jit_run" || tool == "batch_exec" {
        return None;
    }
    let step = TraceStep {
        tool: tool.to_string(),
        args_json: args_json.to_string(),
        assert_mode: if exit_code == 0 { 0 } else { 2 },
        assert_pat: if !stdout.is_empty() && exit_code == 0 { String::new() } else { String::new() },
        bind_var: format!("step_{}", tool),
    };

    let mut auto_compiled: Option<String> = None;
    if let Ok(mut g) = jit().lock() {
        g.recent_calls.push(step);
        if g.recent_calls.len() > 64 {
            let drain = g.recent_calls.len() - 64;
            g.recent_calls.drain(0..drain);
        }
        // Detect 2-step & 3-step repeated hot sequences
        for win in [2usize, 3] {
            if g.recent_calls.len() >= win {
                let slice: Vec<TraceStep> = g.recent_calls[g.recent_calls.len() - win..].to_vec();
                let sig_str = slice.iter().map(|s| format!("{}({})", s.tool, s.args_json.len().min(32)))
                    .collect::<Vec<_>>().join("->");
                let h = unsafe { zig_fnv1a64(sig_str.as_ptr(), sig_str.len()) };
                let sig = format!("{:016x}", h);
                let hits = {
                    let entry = g.hot_patterns.entry(sig.clone()).or_insert_with(|| HotPattern {
                        sig: sig.clone(),
                        summary: sig_str.clone(),
                        steps: slice.clone(),
                        hits: 0,
                        compiled_id: None,
                    });
                    entry.hits += 1;
                    entry.hits
                };
                if hits >= 2 {
                    let already = g.hot_patterns.get(&sig).and_then(|p| p.compiled_id.clone());
                    if already.is_none() {
                        drop(g);
                        if let Ok(r) = compile_steps(&format!("auto_{}", &sig[..6]), &slice) {
                            if let Ok(mut g2) = jit().lock() {
                                if let Some(p) = g2.hot_patterns.get_mut(&sig) {
                                    p.compiled_id = Some(r.id.clone());
                                }
                            }
                            auto_compiled = Some(r.id);
                        }
                        break;
                    }
                }
            }
        }
    }
    auto_compiled
}

pub fn compile_steps(name: &str, steps: &[TraceStep]) -> Result<WasmRoutine, String> {
    if steps.is_empty() { return Err("cannot compile empty trace".into()); }
    let mut ir = String::new();
    for s in steps {
        let clean_args = s.args_json.replace(['\t', '\n', '\r'], " ");
        let clean_pat = s.assert_pat.replace(['\t', '\n', '\r'], " ");
        let clean_bind = s.bind_var.replace(['\t', '\n', '\r'], "_");
        ir.push_str(&format!("{}\t{}\t{}\t{}\t{}\n",
            s.tool, clean_args, s.assert_mode, clean_pat, clean_bind));
    }

    let mut wasm_buf = vec![0u8; 64 * 1024];
    let nbytes = unsafe {
        zig_wasm_compile(ir.as_ptr(), ir.len(), wasm_buf.as_mut_ptr(), wasm_buf.len())
    };
    if nbytes <= 8 {
        return Err(format!("zig_wasm_compile failed rc={}", nbytes));
    }
    wasm_buf.truncate(nbytes as usize);
    let hash = unsafe { zig_fnv1a64(wasm_buf.as_ptr(), wasm_buf.len()) };
    let id = format!("wasm_{:08x}", (hash & 0xffff_ffff) as u32);

    let store_dir = jit().lock().map(|g| g.store_dir.clone()).unwrap_or_else(|_| PathBuf::from("/tmp/dsh_jit"));
    let _ = fs::create_dir_all(&store_dir);
    let _ = fs::write(store_dir.join(format!("{}.wasm", id)), &wasm_buf);

    let routine = WasmRoutine {
        id: id.clone(),
        name: name.to_string(),
        signature_hash: format!("{:016x}", hash),
        steps: steps.to_vec(),
        wasm_bytes: wasm_buf,
        runs: 0,
        tokens_saved: 0,
        avg_us: 0,
        deopt_count: 0,
        created_ms: now_ms(),
    };

    if let Ok(mut g) = jit().lock() {
        g.routines.insert(id, routine.clone());
    }
    Ok(routine)
}

pub type ToolDispatchFn = dyn FnMut(&str, &str, &str) -> (i32, String);

struct VmExecCtx<'a> {
    workspace: &'a str,
    vars: BTreeMap<String, String>,
    step_outputs: Vec<(i32, String)>,
    params: BTreeMap<String, String>,
    dispatch: Box<dyn FnMut(&str, &str, &str) -> (i32, String) + 'a>,
    deopt_reason: Option<(i32, String, String)>,
}

fn substitute_vars(template: &str, vars: &BTreeMap<String, String>, params: &BTreeMap<String, String>) -> String {
    let mut s = template.to_string();
    for (k, v) in params {
        s = s.replace(&format!("${{{}}}", k), v);
    }
    for (k, v) in vars {
        let compact = v.trim();
        let line0 = compact.lines().next().unwrap_or("");
        s = s.replace(&format!("${}", k), line0);
    }
    s
}

extern "C" fn host_step_trampoline(
    ctx_ptr: *mut c_void,
    tool_ptr: *const u8,
    tool_len: u32,
    arg_ptr: *const u8,
    arg_len: u32,
) -> i32 {
    let ctx = unsafe { &mut *(ctx_ptr as *mut VmExecCtx) };
    let tool = unsafe { std::str::from_utf8_unchecked(std::slice::from_raw_parts(tool_ptr, tool_len as usize)) };
    let raw_arg = unsafe { std::str::from_utf8_unchecked(std::slice::from_raw_parts(arg_ptr, arg_len as usize)) };
    let resolved_arg = substitute_vars(raw_arg, &ctx.vars, &ctx.params);
    let (rc, out) = (ctx.dispatch)(ctx.workspace, tool, &resolved_arg);
    ctx.step_outputs.push((rc, out));
    rc
}

extern "C" fn host_assert_trampoline(
    ctx_ptr: *mut c_void,
    step_idx: i32,
    assert_mode: i32,
    pat_ptr: *const u8,
    pat_len: u32,
) -> i32 {
    let ctx = unsafe { &mut *(ctx_ptr as *mut VmExecCtx) };
    let pat = unsafe { std::str::from_utf8_unchecked(std::slice::from_raw_parts(pat_ptr, pat_len as usize)) };
    let (rc, out) = ctx.step_outputs.last().cloned().unwrap_or((-1, String::new()));

    let ok = match assert_mode {
        0 => rc == 0,
        1 => rc == 0 && (pat.is_empty() || out.contains(pat)),
        2 => !out.trim().is_empty(),
        _ => true,
    };
    if !ok {
        ctx.deopt_reason = Some((
            step_idx,
            format!("Assertion failed at step {} (mode={}, exit={}, expected='{}')", step_idx, assert_mode, rc, pat),
            out,
        ));
        0
    } else {
        1
    }
}

extern "C" fn host_bind_trampoline(
    ctx_ptr: *mut c_void,
    var_ptr: *const u8,
    var_len: u32,
    _mode: i32,
) -> i32 {
    let ctx = unsafe { &mut *(ctx_ptr as *mut VmExecCtx) };
    let var = unsafe { std::str::from_utf8_unchecked(std::slice::from_raw_parts(var_ptr, var_len as usize)) };
    if let Some((_, out)) = ctx.step_outputs.last() {
        ctx.vars.insert(var.to_string(), out.clone());
    }
    0
}

pub fn execute_wasm_routine<'a>(
    routine_id: &str,
    workspace: &'a str,
    params: BTreeMap<String, String>,
    dispatch: impl FnMut(&str, &str, &str) -> (i32, String) + 'a,
) -> Result<Json, String> {
    let routine = {
        let g = jit().lock().map_err(|_| "lock")?;
        g.routines.get(routine_id).cloned().ok_or_else(|| format!("unknown WASM routine: {}", routine_id))?
    };

    let t0 = std::time::Instant::now();
    let mut vm_ctx = VmExecCtx {
        workspace,
        vars: BTreeMap::new(),
        step_outputs: Vec::new(),
        params,
        dispatch: Box::new(dispatch),
        deopt_reason: None,
    };
    let mut insns: u32 = 0;
    let mut fail_pc: u32 = 0;
    let rc = unsafe {
        zig_wasm_exec(
            routine.wasm_bytes.as_ptr(),
            routine.wasm_bytes.len(),
            (&mut vm_ctx as *mut VmExecCtx).cast::<c_void>(),
            host_step_trampoline,
            host_assert_trampoline,
            host_bind_trampoline,
            &mut insns,
            &mut fail_pc,
        )
    };
    let elapsed_us = t0.elapsed().as_micros() as u64;

    let mut out = Json::obj();
    out.set("routine_id", Json::Str(routine.id.clone()));
    out.set("wasm_bytes", Json::Num(routine.wasm_bytes.len() as f64));
    out.set("wasm_insns", Json::Num(insns as f64));
    out.set("elapsed_us", Json::Num(elapsed_us as f64));

    if rc == 0 {
        let est_tokens = (routine.steps.len() as u64) * 950;
        if let Ok(mut g) = jit().lock() {
            if let Some(r) = g.routines.get_mut(&routine.id) {
                r.runs += 1;
                r.tokens_saved += est_tokens;
                r.avg_us = if r.avg_us == 0 { elapsed_us } else { (r.avg_us + elapsed_us) / 2 };
            }
        }
        out.set("ok", Json::Bool(true));
        out.set("deoptimized", Json::Bool(false));
        out.set("llm_tokens_used", Json::Num(0.0));
        out.set("estimated_tokens_saved", Json::Num(est_tokens as f64));
        let outputs: Vec<Json> = vm_ctx.step_outputs.iter().enumerate().map(|(i, (c, s))| {
            let mut o = Json::obj();
            o.set("step", Json::Num(i as f64));
            o.set("exit_code", Json::Num(*c as f64));
            o.set("output", Json::Str(s.chars().take(1500).collect()));
            o
        }).collect();
        out.set("outputs", Json::Arr(outputs));
    } else {
        // Automatic De-optimization on Surprise -> emit DeoptFrame back to LLM
        let (sidx, reason, actual) = vm_ctx.deopt_reason.unwrap_or_else(|| {
            ((rc - 1000).max(0), format!("WASM trap code {}", rc), String::new())
        });
        let ev = DeoptEvent {
            routine_id: routine.id.clone(),
            step_index: sidx,
            wasm_pc: fail_pc,
            reason: reason.clone(),
            actual_output: actual.chars().take(1024).collect(),
            timestamp_ms: now_ms(),
        };
        if let Ok(mut g) = jit().lock() {
            if let Some(r) = g.routines.get_mut(&routine.id) {
                r.deopt_count += 1;
            }
            g.deopt_log.push(ev);
        }
        out.set("ok", Json::Bool(false));
        out.set("deoptimized", Json::Bool(true));
        out.set("deopt_step", Json::Num(sidx as f64));
        out.set("deopt_wasm_pc", Json::Num(fail_pc as f64));
        out.set("deopt_reason", Json::Str(reason));
        out.set("actual_output", Json::Str(actual));
    }
    Ok(out)
}

pub fn jit_status_json() -> Json {
    let mut root = Json::obj();
    if let Ok(g) = jit().lock() {
        let pats: Vec<Json> = g.hot_patterns.values().map(|p| {
            let mut o = Json::obj();
            o.set("sig", Json::Str(p.sig.clone()));
            o.set("summary", Json::Str(p.summary.clone()));
            o.set("hits", Json::Num(p.hits as f64));
            o.set("steps_count", Json::Num(p.steps.len() as f64));
            if let Some(ref c) = p.compiled_id { o.set("compiled_id", Json::Str(c.clone())); }
            o
        }).collect();
        root.set("hot_patterns", Json::Arr(pats));

        let rts: Vec<Json> = g.routines.values().map(|r| {
            let mut o = Json::obj();
            o.set("id", Json::Str(r.id.clone()));
            o.set("name", Json::Str(r.name.clone()));
            o.set("signature_hash", Json::Str(r.signature_hash.clone()));
            o.set("wasm_bytes", Json::Num(r.wasm_bytes.len() as f64));
            o.set("steps_count", Json::Num(r.steps.len() as f64));
            o.set("runs", Json::Num(r.runs as f64));
            o.set("tokens_saved", Json::Num(r.tokens_saved as f64));
            o.set("avg_us", Json::Num(r.avg_us as f64));
            o.set("deopt_count", Json::Num(r.deopt_count as f64));
            o.set("download_url", Json::Str(format!("/api/jit/wasm/{}.wasm", r.id)));
            o
        }).collect();
        root.set("routines", Json::Arr(rts));

        let dl: Vec<Json> = g.deopt_log.iter().map(|d| {
            let mut o = Json::obj();
            o.set("routine_id", Json::Str(d.routine_id.clone()));
            o.set("step_index", Json::Num(d.step_index as f64));
            o.set("wasm_pc", Json::Num(d.wasm_pc as f64));
            o.set("reason", Json::Str(d.reason.clone()));
            o.set("actual_output", Json::Str(d.actual_output.clone()));
            o.set("timestamp_ms", Json::Num(d.timestamp_ms as f64));
            o
        }).collect();
        root.set("deopt_log", Json::Arr(dl));
    }
    root
}
