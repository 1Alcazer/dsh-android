//! Native Outbound HTTP/1.1 + TLS 1.3 Bridge (Zero ELF .so.3 NEEDED).
//! Uses either:
//!   1. Dynamic `dlopen("libssl.so.3")` / `dlopen("libssl.so")` (OpenSSL 3.x TLS 1.3 in CLI/daemon)
//!   2. Android JNI Conscrypt HTTPS callback (inside standalone APK on any stock Android device)
//!   3. Raw TCP HTTP/1.1 when URL scheme is `http://` (loopback mocks, Ollama, llama.cpp).

use crate::cow;
use std::collections::BTreeMap;
use std::ffi::CString;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::os::raw::{c_char, c_int, c_long, c_void};
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

#[derive(Clone, Debug)]
pub struct HttpResponse {
    pub status: u16,
    pub body: Vec<u8>,
    pub headers: BTreeMap<String, String>,
    pub staged_2pc: bool,
}

// Optional JVM callback for APK mode (Conscrypt/BoringSSL native Android TLS)
pub type JavaHttpFn = extern "C" fn(
    method: *const c_char,
    url: *const c_char,
    headers_json: *const c_char,
    body_ptr: *const u8,
    body_len: usize,
    stream_ctx: *mut c_void,
    chunk_cb: Option<extern "C" fn(*mut c_void, *const u8, usize)>,
    out_status: *mut i32,
    out_buf: *mut *mut u8,
    out_len: *mut usize,
) -> i32;

static JAVA_HTTP_CB: OnceLock<Mutex<Option<JavaHttpFn>>> = OnceLock::new();

#[no_mangle]
pub extern "C" fn dsh_register_java_http_fn(cb: JavaHttpFn) {
    let cell = JAVA_HTTP_CB.get_or_init(|| Mutex::new(None));
    if let Ok(mut g) = cell.lock() {
        *g = Some(cb);
    }
}

#[no_mangle]
pub extern "C" fn dsh_free_rust_buf(ptr: *mut u8, len: usize) {
    if !ptr.is_null() && len > 0 {
        unsafe { drop(Vec::from_raw_parts(ptr, len, len)); }
    }
}

// Dynamic OpenSSL bindings resolved at runtime via dlopen (zero compile-time .so.3 dep!)
struct OpenSslApi {
    _libssl: *mut c_void,
    _libcrypto: *mut c_void,
    tls_client_method: unsafe extern "C" fn() -> *const c_void,
    ssl_ctx_new: unsafe extern "C" fn(*const c_void) -> *mut c_void,
    ssl_ctx_free: unsafe extern "C" fn(*mut c_void),
    ssl_ctx_set_default_verify_paths: unsafe extern "C" fn(*mut c_void) -> c_int,
    ssl_ctx_load_verify_locations: unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char) -> c_int,
    ssl_new: unsafe extern "C" fn(*mut c_void) -> *mut c_void,
    ssl_free: unsafe extern "C" fn(*mut c_void),
    ssl_set_fd: unsafe extern "C" fn(*mut c_void, c_int) -> c_int,
    ssl_ctrl: unsafe extern "C" fn(*mut c_void, c_int, c_long, *mut c_void) -> c_long,
    ssl_connect: unsafe extern "C" fn(*mut c_void) -> c_int,
    ssl_write: unsafe extern "C" fn(*mut c_void, *const u8, c_int) -> c_int,
    ssl_read: unsafe extern "C" fn(*mut c_void, *mut u8, c_int) -> c_int,
    ssl_shutdown: unsafe extern "C" fn(*mut c_void) -> c_int,
}
unsafe impl Send for OpenSslApi {}
unsafe impl Sync for OpenSslApi {}

extern "C" {
    fn dlopen(filename: *const c_char, flag: c_int) -> *mut c_void;
    fn dlsym(handle: *mut c_void, symbol: *const c_char) -> *mut c_void;
}

static OPENSSL: OnceLock<Option<OpenSslApi>> = OnceLock::new();

fn dlopen_search(names: &[&str], suffix_file: &str) -> *mut c_void {
    const RTLD_LAZY: c_int = 1;
    unsafe {
        if let Ok(lib_dir) = std::env::var("DSH_LIB_DIR") {
            let p = format!("{lib_dir}/{suffix_file}\0");
            let h = dlopen(p.as_ptr().cast(), RTLD_LAZY);
            if !h.is_null() {
                return h;
            }
        }
        for name in names {
            let h = dlopen(name.as_ptr().cast(), RTLD_LAZY);
            if !h.is_null() {
                return h;
            }
        }
        std::ptr::null_mut()
    }
}

fn load_openssl() -> Option<&'static OpenSslApi> {
    OPENSSL.get_or_init(|| unsafe {
        let lssl = dlopen_search(
            &[
                "libssl-3.so\0",
                "libssl.so.3\0",
                "/data/user/0/com.agy/files/usr/lib/libssl.so.3\0",
                "libssl.so\0",
            ],
            "libssl-3.so",
        );
        let lcry = dlopen_search(
            &[
                "libcrypto-3.so\0",
                "libcrypto.so.3\0",
                "/data/user/0/com.agy/files/usr/lib/libcrypto.so.3\0",
                "libcrypto.so\0",
            ],
            "libcrypto-3.so",
        );
        if lssl.is_null() {
            return None;
        }
        macro_rules! sym {
            ($name:literal) => {{
                let p = dlsym(lssl, concat!($name, "\0").as_ptr().cast());
                if p.is_null() { return None; }
                std::mem::transmute(p)
            }};
        }
        Some(OpenSslApi {
            _libssl: lssl,
            _libcrypto: lcry,
            tls_client_method: sym!("TLS_client_method"),
            ssl_ctx_new: sym!("SSL_CTX_new"),
            ssl_ctx_free: sym!("SSL_CTX_free"),
            ssl_ctx_set_default_verify_paths: sym!("SSL_CTX_set_default_verify_paths"),
            ssl_ctx_load_verify_locations: sym!("SSL_CTX_load_verify_locations"),
            ssl_new: sym!("SSL_new"),
            ssl_free: sym!("SSL_free"),
            ssl_set_fd: sym!("SSL_set_fd"),
            ssl_ctrl: sym!("SSL_ctrl"),
            ssl_connect: sym!("SSL_connect"),
            ssl_write: sym!("SSL_write"),
            ssl_read: sym!("SSL_read"),
            ssl_shutdown: sym!("SSL_shutdown"),
        })
    }).as_ref()
}

pub fn parse_url(url: &str) -> Result<(bool, String, u16, String), String> {
    let (is_tls, rest) = if let Some(r) = url.strip_prefix("https://") {
        (true, r)
    } else if let Some(r) = url.strip_prefix("http://") {
        (false, r)
    } else {
        return Err(format!("unsupported URL scheme: {}", url));
    };
    let (authority, path) = match rest.find('/') {
        Some(idx) => (&rest[..idx], &rest[idx..]),
        None => (rest, "/"),
    };
    let (host, port) = if let Some(colon) = authority.rfind(':') {
        let p = authority[colon + 1..].parse::<u16>().map_err(|_| "bad port")?;
        (authority[..colon].to_string(), p)
    } else {
        (authority.to_string(), if is_tls { 443 } else { 80 })
    };
    Ok((is_tls, host, port, path.to_string()))
}

/// Perform HTTP/HTTPS request with optional streaming chunk callback (`on_chunk`) and 2PC CoW Staging support.
pub fn http_request(
    method: &str,
    url: &str,
    headers: &BTreeMap<String, String>,
    body: &[u8],
    stage_if_mutating: bool,
    mut on_chunk: Option<&mut dyn FnMut(&[u8])>,
) -> Result<HttpResponse, String> {
    let upper = method.to_uppercase();
    if stage_if_mutating && matches!(upper.as_str(), "POST" | "PUT" | "PATCH" | "DELETE") {
        let active_wid = cow::state().lock().map(|g| g.active_world_id.clone()).unwrap_or_else(|_| "w_0".into());
        let tx = cow::stage_mutation(&active_wid, &upper, url, headers.clone(), &String::from_utf8_lossy(body));
        let staged_json = format!(
            "{{\"staged_2pc\":true,\"tx_id\":\"{}\",\"world_id\":\"{}\",\"method\":\"{}\",\"url\":\"{}\"}}",
            tx.tx_id, tx.world_id, tx.method, tx.url
        );
        return Ok(HttpResponse {
            status: 202,
            body: staged_json.into_bytes(),
            headers: BTreeMap::new(),
            staged_2pc: true,
        });
    }

    let (is_tls, host, port, path) = parse_url(url)?;

    // Build raw HTTP/1.1 request bytes
    let mut req = Vec::with_capacity(512 + body.len());
    req.extend_from_slice(format!("{} {} HTTP/1.1\r\nHost: {}\r\nConnection: close\r\n", upper, path, host).as_bytes());
    let mut has_ua = false;
    for (k, v) in headers {
        if k.eq_ignore_ascii_case("user-agent") { has_ua = true; }
        if !k.eq_ignore_ascii_case("host") && !k.eq_ignore_ascii_case("content-length") && !k.eq_ignore_ascii_case("connection") {
            req.extend_from_slice(format!("{}: {}\r\n", k, v).as_bytes());
        }
    }
    if !has_ua {
        req.extend_from_slice(b"User-Agent: dsh-native/0.2.3-arm64\r\n");
    }
    if !body.is_empty() || matches!(upper.as_str(), "POST" | "PUT" | "PATCH") {
        req.extend_from_slice(format!("Content-Length: {}\r\n", body.len()).as_bytes());
    }
    req.extend_from_slice(b"\r\n");
    req.extend_from_slice(body);

    if !is_tls {
        let mut stream = TcpStream::connect((host.as_str(), port)).map_err(|e| format!("TCP connect: {}", e))?;
        let _ = stream.set_read_timeout(Some(Duration::from_secs(120)));
        let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
        stream.write_all(&req).map_err(|e| format!("TCP write: {}", e))?;
        return read_http_stream(&mut stream, on_chunk);
    }

    // Check OpenSSL dynamic library first (CLI & Termux)
    if let Some(ssl_api) = load_openssl() {
        return tls_openssl_request(ssl_api, &host, port, &req, on_chunk);
    }

    // Fallback to registered Android Conscrypt JNI HTTPS callback (APK)
    if let Some(cell) = JAVA_HTTP_CB.get() {
        if let Ok(guard) = cell.lock() {
            if let Some(cb) = *guard {
                return tls_java_request(cb, &upper, url, headers, body, &mut on_chunk);
            }
        }
    }

    Err("No TLS backend available (libssl.so.3 not found and Android Conscrypt callback unset)".into())
}

fn read_http_stream<R: Read>(r: &mut R, mut on_chunk: Option<&mut dyn FnMut(&[u8])>) -> Result<HttpResponse, String> {
    let mut raw = Vec::with_capacity(8192);
    let mut tmp = [0u8; 8192];
    let mut header_done = false;
    let mut status: u16 = 200;
    let mut resp_headers = BTreeMap::new();
    let mut is_chunked = false;
    let mut body_out = Vec::new();

    loop {
        let n = match r.read(&mut tmp) {
            Ok(0) => break,
            Ok(k) => k,
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock || e.kind() == std::io::ErrorKind::TimedOut => break,
            Err(e) => return Err(format!("read error: {}", e)),
        };
        if !header_done {
            raw.extend_from_slice(&tmp[..n]);
            if let Some(end) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                let hdr_bytes = &raw[..end];
                let hdr_text = String::from_utf8_lossy(hdr_bytes);
                let mut lines = hdr_text.lines();
                if let Some(status_line) = lines.next() {
                    status = status_line.split_whitespace().nth(1).and_then(|s| s.parse().ok()).unwrap_or(200);
                }
                for line in lines {
                    if let Some((k, v)) = line.split_once(':') {
                        let kl = k.trim().to_lowercase();
                        let vl = v.trim().to_string();
                        if kl == "transfer-encoding" && vl.to_lowercase().contains("chunked") {
                            is_chunked = true;
                        }
                        resp_headers.insert(kl, vl);
                    }
                }
                header_done = true;
                let leftover = raw[end + 4..].to_vec();
                if !leftover.is_empty() {
                    if is_chunked {
                        // Accumulate and dechunk after loop OR stream decoded lines
                        body_out.extend_from_slice(&leftover);
                        if let Some(ref mut cb) = on_chunk { cb(&leftover); }
                    } else {
                        if let Some(ref mut cb) = on_chunk { cb(&leftover); }
                        body_out.extend_from_slice(&leftover);
                    }
                }
                raw.clear();
            }
        } else {
            if let Some(ref mut cb) = on_chunk { cb(&tmp[..n]); }
            body_out.extend_from_slice(&tmp[..n]);
        }
    }

    if is_chunked {
        body_out = decode_chunked(&body_out);
    }

    Ok(HttpResponse {
        status,
        body: body_out,
        headers: resp_headers,
        staged_2pc: false,
    })
}

pub fn decode_chunked(raw: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(raw.len());
    let mut i = 0usize;
    while i < raw.len() {
        let line_end = match raw[i..].windows(2).position(|w| w == b"\r\n") {
            Some(pos) => i + pos,
            None => break,
        };
        let size_hex = std::str::from_utf8(&raw[i..line_end]).unwrap_or("").split(';').next().unwrap_or("").trim();
        let chunk_sz = match usize::from_str_radix(size_hex, 16) {
            Ok(v) => v,
            Err(_) => return raw.to_vec(),
        };
        i = line_end + 2;
        if chunk_sz == 0 { break; }
        let take = chunk_sz.min(raw.len().saturating_sub(i));
        out.extend_from_slice(&raw[i..i + take]);
        i += take;
        if i + 2 <= raw.len() && &raw[i..i + 2] == b"\r\n" { i += 2; }
    }
    out
}

fn tls_openssl_request(
    api: &OpenSslApi,
    host: &str,
    port: u16,
    req: &[u8],
    on_chunk: Option<&mut dyn FnMut(&[u8])>,
) -> Result<HttpResponse, String> {
    use std::os::unix::io::AsRawFd;
    let stream = TcpStream::connect((host, port)).map_err(|e| format!("TCP connect {}:{}: {}", host, port, e))?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(120)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
    let fd = stream.as_raw_fd();

    unsafe {
        let ctx = (api.ssl_ctx_new)((api.tls_client_method)());
        if ctx.is_null() { return Err("SSL_CTX_new failed".into()); }
        (api.ssl_ctx_set_default_verify_paths)(ctx);
        // Load Android Conscrypt + system certs
        let _ = (api.ssl_ctx_load_verify_locations)(
            ctx,
            std::ptr::null(),
            b"/apex/com.android.conscrypt/cacerts\0".as_ptr().cast(),
        );
        let _ = (api.ssl_ctx_load_verify_locations)(
            ctx,
            std::ptr::null(),
            b"/system/etc/security/cacerts\0".as_ptr().cast(),
        );

        let ssl = (api.ssl_new)(ctx);
        if ssl.is_null() {
            (api.ssl_ctx_free)(ctx);
            return Err("SSL_new failed".into());
        }
        (api.ssl_set_fd)(ssl, fd);
        let c_host = CString::new(host).map_err(|_| "bad host")?;
        // SSL_CTRL_SET_TLSEXT_HOSTNAME = 55
        (api.ssl_ctrl)(ssl, 55, 0, c_host.as_ptr() as *mut c_void);

        if (api.ssl_connect)(ssl) != 1 {
            (api.ssl_free)(ssl);
            (api.ssl_ctx_free)(ctx);
            return Err(format!("TLS handshake failed for {}", host));
        }

        let mut sent = 0usize;
        while sent < req.len() {
            let w = (api.ssl_write)(ssl, req[sent..].as_ptr(), (req.len() - sent) as c_int);
            if w <= 0 {
                (api.ssl_free)(ssl);
                (api.ssl_ctx_free)(ctx);
                return Err("SSL_write failed".into());
            }
            sent += w as usize;
        }

        struct SslReader<'a> { api: &'a OpenSslApi, ssl: *mut c_void }
        impl<'a> Read for SslReader<'a> {
            fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
                let n = unsafe { (self.api.ssl_read)(self.ssl, buf.as_mut_ptr(), buf.len() as c_int) };
                if n > 0 { Ok(n as usize) } else { Ok(0) }
            }
        }
        let mut r = SslReader { api, ssl };
        let res = read_http_stream(&mut r, on_chunk);

        (api.ssl_shutdown)(ssl);
        (api.ssl_free)(ssl);
        (api.ssl_ctx_free)(ctx);
        res
    }
}

extern "C" fn chunk_trampoline(ctx: *mut c_void, ptr: *const u8, len: usize) {
    if ctx.is_null() || ptr.is_null() || len == 0 { return; }
    let slice = unsafe { std::slice::from_raw_parts(ptr, len) };
    let cb_ptr = unsafe { &mut *(ctx as *mut &mut dyn FnMut(&[u8])) };
    cb_ptr(slice);
}

fn tls_java_request(
    cb: JavaHttpFn,
    method: &str,
    url: &str,
    headers: &BTreeMap<String, String>,
    body: &[u8],
    on_chunk: &mut Option<&mut dyn FnMut(&[u8])>,
) -> Result<HttpResponse, String> {
    let c_method = CString::new(method).map_err(|_| "method")?;
    let c_url = CString::new(url).map_err(|_| "url")?;
    let mut hdr_json = crate::json::Json::obj();
    for (k, v) in headers { hdr_json.set(k, crate::json::Json::Str(v.clone())); }
    let c_hdrs = CString::new(hdr_json.to_json()).map_err(|_| "hdrs")?;

    let mut out_status: i32 = 0;
    let mut out_ptr: *mut u8 = std::ptr::null_mut();
    let mut out_len: usize = 0;

    let rc = if let Some(ref mut cb_ref) = on_chunk {
        let mut fat: &mut dyn FnMut(&[u8]) = *cb_ref;
        cb(
            c_method.as_ptr(),
            c_url.as_ptr(),
            c_hdrs.as_ptr(),
            body.as_ptr(),
            body.len(),
            (&mut fat as *mut &mut dyn FnMut(&[u8])).cast(),
            Some(chunk_trampoline),
            &mut out_status,
            &mut out_ptr,
            &mut out_len,
        )
    } else {
        cb(
            c_method.as_ptr(),
            c_url.as_ptr(),
            c_hdrs.as_ptr(),
            body.as_ptr(),
            body.len(),
            std::ptr::null_mut(),
            None,
            &mut out_status,
            &mut out_ptr,
            &mut out_len,
        )
    };

    let bytes = if !out_ptr.is_null() && out_len > 0 {
        let slice = unsafe { std::slice::from_raw_parts(out_ptr, out_len) }.to_vec();
        dsh_free_rust_buf(out_ptr, out_len);
        slice
    } else {
        Vec::new()
    };

    if rc != 0 && out_status <= 0 {
        return Err(format!("Android Conscrypt HTTP failed rc={}", rc));
    }
    Ok(HttpResponse {
        status: out_status.max(0) as u16,
        body: bytes,
        headers: BTreeMap::new(),
        staged_2pc: false,
    })
}
