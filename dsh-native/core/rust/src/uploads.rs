//! Native Multimodal File Upload & Zero-Dependency Binary Media Sniffer.
//! Supports DSH 0.2.3 `application/octet-stream` streaming, `multipart/form-data`, and Base64 JSON uploads.

use crate::json::Json;
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

extern "C" {
    fn zig_sha256(ptr: *const u8, len: usize, out32: *mut u8);
}

#[derive(Clone, Debug)]
pub struct AttachmentRecord {
    pub id: String,
    pub sha256: String,
    pub name: String,
    pub media_type: String,
    pub size: usize,
    pub width: u32,
    pub height: u32,
    pub is_image: bool,
    pub is_text: bool,
    pub text_preview: String,
    pub stored_path: PathBuf,
    pub session_id: String,
    pub created_ms: u64,
}

pub struct UploadStore {
    pub dir: PathBuf,
    pub items: BTreeMap<String, AttachmentRecord>,
}

static UPLOADS: OnceLock<Mutex<UploadStore>> = OnceLock::new();

pub fn store() -> &'static Mutex<UploadStore> {
    UPLOADS.get_or_init(|| {
        Mutex::new(UploadStore {
            dir: PathBuf::from("/tmp/dsh_attachments"),
            items: BTreeMap::new(),
        })
    })
}

pub fn init_uploads_dir(dir: &Path) {
    let _ = fs::create_dir_all(dir);
    if let Ok(mut g) = store().lock() {
        g.dir = dir.to_path_buf();
    }
}

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

fn sha256_hex(data: &[u8]) -> String {
    let mut hash = [0u8; 32];
    unsafe { zig_sha256(data.as_ptr(), data.len(), hash.as_mut_ptr()); }
    let mut s = String::with_capacity(64);
    for b in hash { s.push_str(&format!("{:02x}", b)); }
    s
}

/// Zero-dependency pure native binary header sniffer for PNG, JPEG, GIF, WebP, PDF, ZIP, and UTF-8 text.
pub fn sniff_media(data: &[u8], hinted_name: &str, hinted_mime: Option<&str>) -> (&'static str, u32, u32, bool, bool) {
    // PNG: 89 50 4E 47 ... IHDR at bytes 12..24
    if data.len() >= 24 && &data[0..8] == b"\x89PNG\r\n\x1a\n" && &data[12..16] == b"IHDR" {
        let w = u32::from_be_bytes([data[16], data[17], data[18], data[19]]);
        let h = u32::from_be_bytes([data[20], data[21], data[22], data[23]]);
        return ("image/png", w, h, true, false);
    }
    // GIF: GIF87a / GIF89a
    if data.len() >= 10 && (&data[0..6] == b"GIF87a" || &data[0..6] == b"GIF89a") {
        let w = u16::from_le_bytes([data[6], data[7]]) as u32;
        let h = u16::from_le_bytes([data[8], data[9]]) as u32;
        return ("image/gif", w, h, true, false);
    }
    // WebP: RIFF....WEBP
    if data.len() >= 30 && &data[0..4] == b"RIFF" && &data[8..12] == b"WEBP" {
        let mut w = 0u32;
        let mut h = 0u32;
        if &data[12..16] == b"VP8X" {
            w = 1 + (data[24] as u32 | ((data[25] as u32) << 8) | ((data[26] as u32) << 16));
            h = 1 + (data[27] as u32 | ((data[28] as u32) << 8) | ((data[29] as u32) << 16));
        } else if &data[12..16] == b"VP8 " && data.len() >= 30 {
            w = (u16::from_le_bytes([data[26], data[27]]) & 0x3fff) as u32;
            h = (u16::from_le_bytes([data[28], data[29]]) & 0x3fff) as u32;
        }
        return ("image/webp", w, h, true, false);
    }
    // JPEG: FF D8 FF ... scan SOF0 (C0) / SOF2 (C2)
    if data.len() >= 16 && data[0] == 0xff && data[1] == 0xd8 && data[2] == 0xff {
        let mut i = 2usize;
        let mut w = 0u32;
        let mut h = 0u32;
        while i + 9 < data.len() {
            if data[i] != 0xff { i += 1; continue; }
            let marker = data[i + 1];
            i += 2;
            if marker == 0xd9 || marker == 0xda { break; }
            if matches!(marker, 0xd0..=0xd8 | 0x01) { continue; }
            if i + 2 > data.len() { break; }
            let seg_len = u16::from_be_bytes([data[i], data[i + 1]]) as usize;
            if seg_len < 2 || i + seg_len > data.len() { break; }
            if matches!(marker, 0xc0..=0xc3) && seg_len >= 7 {
                h = u16::from_be_bytes([data[i + 3], data[i + 4]]) as u32;
                w = u16::from_be_bytes([data[i + 5], data[i + 6]]) as u32;
                break;
            }
            i += seg_len;
        }
        return ("image/jpeg", w, h, true, false);
    }
    if data.starts_with(b"%PDF-") {
        return ("application/pdf", 0, 0, false, false);
    }
    if data.starts_with(b"PK\x03\x04") {
        return ("application/zip", 0, 0, false, false);
    }
    // Check UTF-8 text (or source file by extension)
    let ext = hinted_name.rsplit('.').next().unwrap_or("").to_lowercase();
    let sample = &data[..data.len().min(4096)];
    let is_utf8 = !sample.contains(&0) && std::str::from_utf8(sample).is_ok();
    if is_utf8 {
        let mime = match ext.as_str() {
            "json" => "application/json",
            "md" | "markdown" => "text/markdown",
            "html" | "htm" => "text/html",
            "css" => "text/css",
            "js" | "mjs" | "ts" | "tsx" | "rs" | "zig" | "c" | "cpp" | "kt" | "py" | "sh" | "txt" | "yaml" | "yml" | "toml" => "text/plain",
            _ => match hinted_mime {
                Some(m) if m.starts_with("text/") => "text/plain",
                _ => "text/plain",
            }
        };
        return (mime, 0, 0, false, true);
    }
    ("application/octet-stream", 0, 0, false, false)
}

fn sanitize_filename(name: &str) -> String {
    let leaf = name.rsplit(['/', '\\']).next().unwrap_or("upload.bin");
    let clean: String = leaf.chars().map(|c| {
        if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') { c } else { '_' }
    }).take(80).collect();
    if clean.is_empty() { "upload.bin".to_string() } else { clean }
}

pub fn save_attachment(session_id: &str, name: &str, hinted_mime: Option<&str>, data: &[u8]) -> Result<AttachmentRecord, String> {
    if data.len() > 50 * 1024 * 1024 {
        return Err("Attachment exceeds 50 MiB limit".into());
    }
    let clean_name = sanitize_filename(name);
    let sha = sha256_hex(data);
    let id = format!("att_{}", &sha[..16]);
    let (mime, w, h, is_img, is_txt) = sniff_media(data, &clean_name, hinted_mime);
    let preview = if is_txt {
        let text = String::from_utf8_lossy(&data[..data.len().min(2048)]);
        text.chars().take(600).collect()
    } else {
        String::new()
    };

    let dir = store().lock().map(|g| g.dir.clone()).unwrap_or_else(|_| PathBuf::from("/tmp/dsh_attachments"));
    let _ = fs::create_dir_all(&dir);
    let path = dir.join(format!("{}_{}", id, clean_name));
    fs::write(&path, data).map_err(|e| format!("write failed: {}", e))?;

    let rec = AttachmentRecord {
        id: id.clone(),
        sha256: sha,
        name: clean_name,
        media_type: mime.to_string(),
        size: data.len(),
        width: w,
        height: h,
        is_image: is_img,
        is_text: is_txt,
        text_preview: preview,
        stored_path: path,
        session_id: session_id.to_string(),
        created_ms: now_ms(),
    };
    if let Ok(mut g) = store().lock() {
        g.items.insert(id, rec.clone());
    }
    Ok(rec)
}

pub fn decode_base64(input: &str) -> Result<Vec<u8>, String> {
    let table = |c: u8| -> Option<u8> {
        match c {
            b'A'..=b'Z' => Some(c - b'A'),
            b'a'..=b'z' => Some(c - b'a' + 26),
            b'0'..=b'9' => Some(c - b'0' + 52),
            b'+' | b'-' => Some(62),
            b'/' | b'_' => Some(63),
            _ => None,
        }
    };
    let clean: Vec<u8> = input.bytes().filter(|b| !b.is_ascii_whitespace() && *b != b'=').collect();
    let mut out = Vec::with_capacity((clean.len() * 3) / 4);
    let mut buf = 0u32;
    let mut bits = 0u8;
    for b in clean {
        let val = table(b).ok_or_else(|| "invalid base64".to_string())?;
        buf = (buf << 6) | (val as u32);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xff) as u8);
        }
    }
    Ok(out)
}

pub fn encode_base64(data: &[u8]) -> String {
    const ALPHA: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(((data.len() + 2) / 3) * 4);
    for chunk in data.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = if chunk.len() > 1 { chunk[1] as u32 } else { 0 };
        let b2 = if chunk.len() > 2 { chunk[2] as u32 } else { 0 };
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(ALPHA[((n >> 18) & 63) as usize] as char);
        out.push(ALPHA[((n >> 12) & 63) as usize] as char);
        out.push(if chunk.len() > 1 { ALPHA[((n >> 6) & 63) as usize] as char } else { '=' });
        out.push(if chunk.len() > 2 { ALPHA[(n & 63) as usize] as char } else { '=' });
    }
    out
}

pub fn encode_base64url(data: &[u8]) -> String {
    encode_base64(data).replace('+', "-").replace('/', "_").trim_end_matches('=').to_string()
}

pub fn attachment_to_json(rec: &AttachmentRecord) -> Json {
    let mut o = Json::obj();
    o.set("id", Json::Str(rec.id.clone()));
    o.set("sha256", Json::Str(rec.sha256.clone()));
    o.set("name", Json::Str(rec.name.clone()));
    o.set("mediaType", Json::Str(rec.media_type.clone()));
    o.set("size", Json::Num(rec.size as f64));
    o.set("width", Json::Num(rec.width as f64));
    o.set("height", Json::Num(rec.height as f64));
    o.set("isImage", Json::Bool(rec.is_image));
    o.set("isText", Json::Bool(rec.is_text));
    o.set("preview", Json::Str(rec.text_preview.clone()));
    o.set("path", Json::Str(rec.stored_path.to_string_lossy().into_owned()));
    o.set("url", Json::Str(format!("/api/attachments/{}", rec.id)));
    o
}

/// Extract first file part from multipart/form-data body without extra allocations.
pub fn parse_multipart_file(body: &[u8], content_type: &str) -> Option<(String, Vec<u8>)> {
    let bidx = content_type.find("boundary=")?;
    let boundary = content_type[bidx + 9..].split(';').next()?.trim().trim_matches('"');
    let delim = format!("--{}", boundary);
    let delim_bytes = delim.as_bytes();
    let start = body.windows(delim_bytes.len()).position(|w| w == delim_bytes)? + delim_bytes.len();
    let rest = &body[start..];
    let hdr_end = rest.windows(4).position(|w| w == b"\r\n\r\n")?;
    let hdr_str = std::str::from_utf8(&rest[..hdr_end]).ok()?;
    let filename = hdr_str
        .split("filename=\"")
        .nth(1)
        .and_then(|s| s.split('"').next())
        .unwrap_or("upload.bin")
        .to_string();
    let payload_start = hdr_end + 4;
    let payload_slice = &rest[payload_start..];
    let end = payload_slice
        .windows(delim_bytes.len() + 2)
        .position(|w| &w[..2] == b"\r\n" && &w[2..] == delim_bytes)
        .unwrap_or(payload_slice.len());
    Some((filename, payload_slice[..end].to_vec()))
}
