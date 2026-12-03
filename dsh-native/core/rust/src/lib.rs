//! DSH Hybrid 0.2.3 Core Library Entrypoint (Rust + Zig + C++20 Unified C ABI).

pub mod cow;
pub mod http_server;
pub mod jit;
pub mod json;
pub mod llm;
pub mod storage;
pub mod tls_bridge;
pub mod tools;
pub mod uploads;
pub mod web_ui;

use std::ffi::CStr;
use std::os::raw::c_char;

#[no_mangle]
pub extern "C" fn dsh_server_start(
    host: *const c_char,
    port: u16,
    workspace: *const c_char,
    data_dir: *const c_char,
) -> i32 {
    let h = if host.is_null() { "127.0.0.1" } else { unsafe { CStr::from_ptr(host) }.to_str().unwrap_or("127.0.0.1") };
    let ws = if workspace.is_null() { "/data/local/tmp/dsh_ws" } else { unsafe { CStr::from_ptr(workspace) }.to_str().unwrap_or("/tmp") };
    let dd = if data_dir.is_null() { "/data/local/tmp/dsh_data" } else { unsafe { CStr::from_ptr(data_dir) }.to_str().unwrap_or("/tmp") };
    match http_server::start_server_background(h, port, ws, dd) {
        Ok(p) => p as i32,
        Err(_) => -1,
    }
}

#[no_mangle]
pub extern "C" fn dsh_server_port() -> i32 {
    http_server::current_port() as i32
}

#[no_mangle]
pub extern "C" fn dsh_server_stop() {
    http_server::stop_server();
}
