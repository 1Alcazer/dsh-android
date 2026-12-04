//! Standalone ARM64 Native Server, CLI Runner, and Benchmark Binary (`dshd`).

use dsh_core::cow;
use dsh_core::http_server;
use dsh_core::jit::{self, TraceStep};
use dsh_core::tools;
use dsh_core::uploads;
use std::collections::BTreeMap;
use std::env;
use std::fs;
use std::path::PathBuf;
use std::time::Instant;

fn main() {
    let args: Vec<String> = env::args().collect();
    let mode = args.get(1).map(String::as_str).unwrap_or("serve");

    let mut host = "127.0.0.1".to_string();
    let mut port: u16 = 7331;
    let mut workspace = env::current_dir().unwrap_or_else(|_| PathBuf::from("/tmp")).to_string_lossy().into_owned();
    let mut data_dir = format!("{}/.dsh_data", workspace);

    let mut i = 2;
    while i < args.len() {
        match args[i].as_str() {
            "--host" if i + 1 < args.len() => { host = args[i + 1].clone(); i += 2; }
            "--port" if i + 1 < args.len() => { port = args[i + 1].parse().unwrap_or(7331); i += 2; }
            "--workspace" if i + 1 < args.len() => { workspace = args[i + 1].clone(); i += 2; }
            "--data" if i + 1 < args.len() => { data_dir = args[i + 1].clone(); i += 2; }
            _ => { i += 1; }
        }
    }

    match mode {
        "bench" | "self-test" => run_self_test(&workspace, &data_dir),
        "serve" | _ => {
            let bound = http_server::start_server_background(&host, port, &workspace, &data_dir)
                .expect("Failed to start DSH Hybrid native server");
            println!("DSH Hybrid 0.2.3 (Rust+Zig+C++ ARM64) listening at http://{}:{}/", host, bound);
            println!("Workspace: {}", workspace);
            println!("Upload API: POST http://{}:{}/api/upload", host, bound);
            loop {
                std::thread::sleep(std::time::Duration::from_secs(3600));
            }
        }
    }
}

fn run_self_test(workspace: &str, data_dir: &str) {
    let t0 = Instant::now();
    dsh_core::storage::init_store(workspace, data_dir);

    // 1. Test Warm Shell Latency
    let st = Instant::now();
    for _ in 0..20 {
        let (rc, _) = tools::shell_exec(workspace, "echo ok", 5000);
        assert_eq!(rc, 0);
    }
    let avg_shell_us = st.elapsed().as_micros() / 20;
    println!("PASS: Warm ARM64 pipe shell 20 cmds avg = {} us/cmd", avg_shell_us);

    // 2. Test Copy-on-Write Snapshot + Mutation + Time-Travel Restore
    let ws = PathBuf::from(workspace);
    let _ = fs::write(ws.join("truth.txt"), "step0_clean\n");
    let w0 = cow::begin_world_step(workspace, None, "baseline", "init", "clean").expect("w0");
    let _ = fs::write(ws.join("truth.txt"), "corrupted_mutation\n");
    let _ = fs::write(ws.join("extra_trash.txt"), "trash\n");
    let _w1 = cow::begin_world_step(workspace, None, "corrupt", "write", "bad").expect("w1");
    let diff = cow::diff_world(workspace, &w0.world_id).expect("diff");
    assert!(diff.contains("modified") && diff.contains("extra_trash.txt"), "diff={}", diff);
    let tt = cow::time_travel_to(workspace, w0.step_index, Some("patched_out".into()), Some("retry safely".into())).expect("timetravel");
    assert_eq!(fs::read_to_string(ws.join("truth.txt")).unwrap(), "step0_clean\n");
    assert!(!ws.join("extra_trash.txt").exists());
    println!("PASS: CoW Time-Travel restore + zero-residue verified ({})", tt.to_json());

    // 3. Test 4-Way Speculative Parallel Branching
    let branches = vec![
        "echo 'A' > winner.txt && false".to_string(),
        "echo 'B_GOLD' > winner.txt && true".to_string(),
        "echo 'C' > winner.txt && false".to_string(),
        "echo 'D' > winner.txt && false".to_string(),
    ];
    let spec_res = cow::speculate_branches(workspace, &branches, "grep -q B_GOLD winner.txt", 5000).expect("speculate");
    assert_eq!(fs::read_to_string(ws.join("winner.txt")).unwrap().trim(), "B_GOLD");
    println!("PASS: 4-Way CoW Speculative Branching winner committed atomically ({} bytes)", spec_res.len());

    // 4. Test 2PC Staging HTTP Outbox
    let tx = cow::stage_mutation(&w0.world_id, "POST", "https://api.example.com/deploy", BTreeMap::new(), "{\"v\":1}");
    assert_eq!(tx.status, "staged");
    println!("PASS: 2PC HTTP Staging Outbox buffered tx={}", tx.tx_id);

    // 5. Test Trace-to-WASM JIT Binary Compile + Exec + DeoptGuard
    let steps = vec![
        TraceStep { tool: "bash".into(), args_json: "{\"command\":\"echo HELLO_WASM\"}".into(), assert_mode: 1, assert_pat: "HELLO_WASM".into(), bind_var: "greeting".into() },
        TraceStep { tool: "bash".into(), args_json: "{\"command\":\"echo GOT=$greeting\"}".into(), assert_mode: 1, assert_pat: "GOT=".into(), bind_var: "".into() },
    ];
    let routine = jit::compile_steps("hello_jit", &steps).expect("wasm compile");
    assert!(routine.wasm_bytes.starts_with(b"\x00asm\x01\x00\x00\x00"), "invalid wasm header!");
    let exec_ok = jit::execute_wasm_routine(&routine.id, workspace, BTreeMap::new(), |w, t, a| tools::dispatch_tool(w, t, a, false)).expect("wasm exec");
    assert_eq!(exec_ok.get("ok").and_then(|v| v.as_bool()), Some(true));
    println!("PASS: Trace-to-WASM JIT compiled genuine {}B .wasm & ran 0-token exec: {}", routine.wasm_bytes.len(), exec_ok.to_json());

    // Trigger DeoptGuard on assertion mismatch!
    let bad_steps = vec![
        TraceStep { tool: "bash".into(), args_json: "{\"command\":\"echo UNEXPECTED_SCHEMA\"}".into(), assert_mode: 1, assert_pat: "MUST_MATCH_THIS".into(), bind_var: "".into() },
    ];
    let bad_r = jit::compile_steps("deopt_test", &bad_steps).expect("bad compile");
    let deopt_res = jit::execute_wasm_routine(&bad_r.id, workspace, BTreeMap::new(), |w, t, a| tools::dispatch_tool(w, t, a, false)).expect("wasm deopt");
    assert_eq!(deopt_res.get("deoptimized").and_then(|v| v.as_bool()), Some(true));
    println!("PASS: WASM DeoptGuard trapped anomaly cleanly: {}", deopt_res.to_json());

    // 6. Test PNG Binary Upload Sniffing + Multipart Parse
    let mut fake_png = vec![0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 0,0,0,13, b'I',b'H',b'D',b'R'];
    fake_png.extend_from_slice(&1280u32.to_be_bytes());
    fake_png.extend_from_slice(&720u32.to_be_bytes());
    let att = uploads::save_attachment("s1", "screen.png", None, &fake_png).expect("att");
    assert!(att.is_image && att.width == 1280 && att.height == 720);
    println!("PASS: Upload Binary Sniffer PNG {}x{} sha256={}", att.width, att.height, &att.sha256[..12]);

    // 7. Test QuickJS-NG ES2023 Programmatic Tool Calling (PTC)
    let ptc = tools::eval_ptc_js(
        workspace,
        "dsh.write('ptc_probe.txt', 'quickjs-ptc-verified\\n');\n\
         const txt = dsh.read('ptc_probe.txt');\n\
         const g = dsh.grep('quickjs-ptc-verified', 5);\n\
         const b = dsh.bash('echo ptc_exec_ok');\n\
         console.log('ptc_done');\n\
         ({ ok: g.includes('ptc_probe.txt') && b.output.includes('ptc_exec_ok'), len: txt.length });"
    );
    assert_eq!(ptc.get("ok").and_then(|v| v.as_bool()), Some(true), "ptc={}", ptc.to_json());
    assert_eq!(ptc.get("result").and_then(|r| r.get("ok")).and_then(|v| v.as_bool()), Some(true), "ptc={}", ptc.to_json());
    println!("PASS: QuickJS-NG PTC evaluated ES2023 + native tools: {}", ptc.to_json());

    // 8. Test SQLite 3.54 FTS5 Transcript Search
    let sid_active = dsh_core::storage::store().lock().unwrap().active_session_id.clone();
    dsh_core::storage::append_message(&sid_active, dsh_core::storage::StoredMessage {
        id: "fts_probe_1".into(),
        role: "assistant".into(),
        content: "Hybrid Zig WebAssembly JIT compiler with QuickJS-NG and FTS5".into(),
        reasoning: String::new(),
        tool_name: String::new(),
        tool_call_id: String::new(),
        attachments: Vec::new(),
        step_index: None,
        timestamp_ms: 1,
    });
    let fts = dsh_core::storage::search_sessions_fts("QuickJS WebAssembly", 5);
    assert_eq!(fts.get("ok").and_then(|v| v.as_bool()), Some(true), "fts={}", fts.to_json());
    assert!(!fts.get("results").and_then(|v| v.as_arr()).map(|a| a.is_empty()).unwrap_or(true), "fts={}", fts.to_json());
    println!("PASS: SQLite 3.54 FTS5 indexed & BM25 matched: {}", fts.to_json());

    // 9. Test Provider Presets & OpenCode Catalog Structure
    let provs = dsh_core::llm::builtin_providers_json();
    assert!(!provs.as_arr().map(|a| a.is_empty()).unwrap_or(true));
    println!("PASS: Builtin provider presets count={}", provs.as_arr().map(|a| a.len()).unwrap_or(0));

    // 10. Mobile stats & total time
    println!("MOBILE_STATS: {}", tools::mobile_stats_json().to_json());
    println!("ALL_HYBRID_CORE_TESTS_PASSED in {} ms", t0.elapsed().as_millis());
}
